package com.ol.questshell.scene

import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.SystemBase
import com.meta.spatial.core.Vector3
import com.meta.spatial.isdk.IsdkGrabState
import com.meta.spatial.isdk.IsdkGrabbable
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.sin

class MotionSystem(
    private val entityResolver: (String) -> Entity?,
    private val lightPosUpdater: (String, Vector3) -> Unit,
    private val headPoseProvider: () -> Pose?,
    private val sceneObjectResolver: (String) -> SceneObject? = { null }
) : SystemBase() {

    private data class SmoothTarget(
        val startPos: Vector3,
        val startRot: Quaternion,
        val targetPos: Vector3,
        val targetRot: Quaternion,
        val startNs: Long,
        val durationNs: Long
    )

    private data class NodeSmoothTrack(
        val startPos: Vector3,
        val startRot: Quaternion,
        val targetPos: Vector3,
        val targetRot: Quaternion,
        val startNs: Long,
        val durationNs: Long
    )

    private data class OrbitSpec(
        val centerId: String?,
        val center: Vector3,
        val radius: Float,
        val speed: Float,
        val phase: Float,
        val tilt: Float,
        val yAmp: Float,
        val ySpeed: Float,
        val offset: Vector3,
        val scaleRadiusWithCenter: Boolean
    )

    private data class BobSpec(
        val amplitude: Float,
        val speed: Float,
        val phase: Float,
        var basePosition: Vector3
    )

    private data class EntityMotion(
        val id: String,
        val spin: Vector3?,
        var baseRotation: Quaternion,
        val orbit: OrbitSpec?,
        val bob: BobSpec?,
        var elapsed: Float = 0f,
        var wasGrabbed: Boolean = false
    )

    private data class LightMotion(
        val id: String,
        val followId: String?,
        val centerMode: String?,
        val center: Vector3,
        val radius: Float,
        val speed: Float,
        val phase: Float,
        val yAmp: Float,
        val ySpeed: Float,
        val offset: Vector3,
        var elapsed: Float = 0f
    )

    private val smoothTargets = ConcurrentHashMap<String, SmoothTarget>()
    private val entityMotions = ConcurrentHashMap<String, EntityMotion>()
    private val lightMotions = ConcurrentHashMap<String, LightMotion>()
    private val nodeTracks = ConcurrentHashMap<String, ConcurrentHashMap<Int, NodeSmoothTrack>>()
    private val lastNodePoses = ConcurrentHashMap<String, ConcurrentHashMap<Int, Pose>>()

    @Volatile
    var timeScale: Float = 1.0f
    private var lastNs: Long = 0L

    fun setTimeScale(scale: Float): JSONObject {
        timeScale = scale.coerceIn(0f, 20f)
        return JSONObject().put("timeScale", timeScale.toDouble())
    }

    fun setSmoothTarget(id: String, targetPose: Pose, smoothMs: Double) {
        val ent = entityResolver(id) ?: return
        val cur = ent.tryGetComponent<Transform>()?.transform ?: targetPose
        val durNs = (smoothMs.coerceIn(16.0, 10000.0) * 1_000_000.0).toLong()
        smoothTargets[id] = SmoothTarget(
            startPos = cur.t,
            startRot = cur.q,
            targetPos = targetPose.t,
            targetRot = targetPose.q,
            startNs = System.nanoTime(),
            durationNs = durNs
        )
    }

    fun cancelSmooth(id: String) {
        smoothTargets.remove(id)
    }

    fun setSmoothNodePoses(entityId: String, targets: Map<Int, Pose>, smoothMs: Double) {
        if (targets.isEmpty()) return
        val durNs = (smoothMs.coerceIn(8.0, 500.0) * 1_000_000.0).toLong()
        val nowNs = System.nanoTime()
        val entityTracks = nodeTracks.computeIfAbsent(entityId) { ConcurrentHashMap() }
        val prevMap = lastNodePoses.computeIfAbsent(entityId) { ConcurrentHashMap() }
        for ((idx, tgt) in targets) {
            val prev = prevMap[idx] ?: tgt
            entityTracks[idx] = NodeSmoothTrack(
                startPos = prev.t,
                startRot = prev.q,
                targetPos = tgt.t,
                targetRot = tgt.q,
                startNs = nowNs,
                durationNs = durNs
            )
        }
    }

    fun recordImmediateNodePoses(entityId: String, poses: Map<Int, Pose>) {
        if (poses.isEmpty()) return
        val trackMap = nodeTracks[entityId]
        val prevMap = lastNodePoses.computeIfAbsent(entityId) { ConcurrentHashMap() }
        for ((idx, pose) in poses) {
            trackMap?.remove(idx)
            prevMap[idx] = pose
        }
    }

    fun setEntityMotion(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank {
            throw IllegalArgumentException("Missing 'id' for entity.setMotion")
        }
        val ent = entityResolver(id) ?: throw NoSuchElementException("Entity '$id' not found")
        val curPose = ent.tryGetComponent<Transform>()?.transform ?: Pose()

        val spin = params.optJSONArray("spin")?.let { ProtocolModels.parseVector3(it, Vector3(0f, 0f, 0f)) }
        val baseRot = params.optJSONArray("baseRotation")?.let {
            ProtocolModels.parseQuaternion(it, curPose.q)
        } ?: curPose.q

        val orbit = params.optJSONObject("orbit")?.let { o ->
            OrbitSpec(
                centerId = o.optString("centerId", "").takeIf { it.isNotBlank() },
                center = ProtocolModels.parseVector3(o.optJSONArray("center"), curPose.t),
                radius = o.optDouble("radius", 0.0).toFloat(),
                speed = o.optDouble("speed", 0.5).toFloat(),
                phase = o.optDouble("phase", 0.0).toFloat(),
                tilt = o.optDouble("tilt", 0.0).toFloat(),
                yAmp = o.optDouble("yAmp", 0.0).toFloat(),
                ySpeed = o.optDouble("ySpeed", 1.0).toFloat(),
                offset = ProtocolModels.parseVector3(o.optJSONArray("offset"), Vector3(0f, 0f, 0f)),
                scaleRadiusWithCenter = o.optBoolean("scaleRadiusWithCenter", false)
            )
        }

        val bob = params.optJSONObject("bob")?.let { b ->
            BobSpec(
                amplitude = b.optDouble("amplitude", 0.04).toFloat(),
                speed = b.optDouble("speed", 1.5).toFloat(),
                phase = b.optDouble("phase", 0.0).toFloat(),
                basePosition = ProtocolModels.parseVector3(b.optJSONArray("basePosition"), curPose.t)
            )
        }

        entityMotions[id] = EntityMotion(
            id = id,
            spin = spin,
            baseRotation = baseRot,
            orbit = orbit,
            bob = bob
        )
        return JSONObject().put("id", id).put("motionEnabled", true)
    }

    fun clearEntityMotion(id: String): JSONObject {
        smoothTargets.remove(id)
        nodeTracks.remove(id)
        lastNodePoses.remove(id)
        val removed = entityMotions.remove(id) != null
        return JSONObject().put("id", id).put("cleared", removed)
    }

    fun setLightMotion(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank {
            throw IllegalArgumentException("Missing 'id' for light.setMotion")
        }
        lightMotions[id] = LightMotion(
            id = id,
            followId = params.optString("followId", "").takeIf { it.isNotBlank() },
            centerMode = params.optString("centerMode", "").takeIf { it.isNotBlank() },
            center = ProtocolModels.parseVector3(params.optJSONArray("center"), Vector3(0f, 1.5f, 0f)),
            radius = params.optDouble("radius", 0.0).toFloat(),
            speed = params.optDouble("speed", 0.7).toFloat(),
            phase = params.optDouble("phase", 0.0).toFloat(),
            yAmp = params.optDouble("yAmp", 0.0).toFloat(),
            ySpeed = params.optDouble("ySpeed", 1.0).toFloat(),
            offset = ProtocolModels.parseVector3(params.optJSONArray("offset"), Vector3(0f, 0f, 0f))
        )
        return JSONObject().put("id", id).put("motionEnabled", true)
    }

    fun clearLightMotion(id: String): JSONObject {
        val removed = lightMotions.remove(id) != null
        return JSONObject().put("id", id).put("cleared", removed)
    }

    fun clearLights() {
        lightMotions.clear()
    }

    fun clearAll() {
        smoothTargets.clear()
        entityMotions.clear()
        lightMotions.clear()
        nodeTracks.clear()
        lastNodePoses.clear()
        timeScale = 1.0f
    }

    private fun hierarchyDepth(id: String, depth: Int = 0): Int {
        if (depth >= 4) return depth
        val parent = entityMotions[id]?.orbit?.centerId ?: return depth
        return hierarchyDepth(parent, depth + 1)
    }

    private fun isEntityGrabbed(ent: Entity): Boolean {
        return (ent.tryGetComponent<Grabbable>()?.isGrabbed == true) ||
            (ent.tryGetComponent<IsdkGrabbable>()?.grabState == IsdkGrabState.Grabbed)
    }

    override fun execute() {
        val nowNs = System.nanoTime()
        val dt = if (lastNs == 0L) 0f else ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastNs = nowNs

        // 1. Apply smooth pose interpolations
        val smoothIter = smoothTargets.entries.iterator()
        while (smoothIter.hasNext()) {
            val entry = smoothIter.next()
            val id = entry.key
            val s = entry.value
            val ent = entityResolver(id)
            if (ent == null || isEntityGrabbed(ent)) {
                smoothIter.remove()
                continue
            }
            val rawT = if (s.durationNs <= 0L) 1f else ((nowNs - s.startNs).toFloat() / s.durationNs.toFloat()).coerceIn(0f, 1f)
            val alpha = rawT * rawT * (3f - 2f * rawT) // smoothstep
            val pos = Vector3(
                s.startPos.x + (s.targetPos.x - s.startPos.x) * alpha,
                s.startPos.y + (s.targetPos.y - s.startPos.y) * alpha,
                s.startPos.z + (s.targetPos.z - s.startPos.z) * alpha
            )
            val rot = s.startRot.slerp(s.targetRot, alpha)
            val motion = entityMotions[id]
            if (motion != null) {
                if (motion.bob != null) motion.bob.basePosition = pos
                if (motion.spin == null) motion.baseRotation = rot
            }
            ent.setComponent(Transform(Pose(pos, rot)))
            if (rawT >= 1f) {
                smoothIter.remove()
            }
        }

        // 2. Apply entity orbital / spin / bob motions in parent-first order
        if (entityMotions.isNotEmpty()) {
            val ordered = entityMotions.values.sortedBy { hierarchyDepth(it.id) }
            for (m in ordered) {
                val ent = entityResolver(m.id) ?: continue
                val curPose = ent.tryGetComponent<Transform>()?.transform ?: Pose()
                val grabbed = isEntityGrabbed(ent)
                if (grabbed) {
                    m.wasGrabbed = true
                    continue
                }
                if (m.wasGrabbed) {
                    m.bob?.let { it.basePosition = curPose.t }
                    m.wasGrabbed = false
                }

                m.elapsed += dt * timeScale

                val newPos = when {
                    m.orbit != null -> {
                        val o = m.orbit
                        val centerEnt = o.centerId?.let { entityResolver(it) }
                        val baseCenter = centerEnt?.tryGetComponent<Transform>()?.transform?.t ?: o.center
                        val rScale = if (o.scaleRadiusWithCenter && centerEnt != null) {
                            centerEnt.tryGetComponent<Scale>()?.scale?.x ?: 1f
                        } else 1f
                        val angle = o.phase + m.elapsed * o.speed
                        val r = o.radius * rScale
                        Vector3(
                            baseCenter.x + cos(angle) * r + o.offset.x * rScale,
                            baseCenter.y + sin(angle) * r * o.tilt + sin(m.elapsed * o.ySpeed) * o.yAmp + o.offset.y * rScale,
                            baseCenter.z + sin(angle) * r + o.offset.z * rScale
                        )
                    }
                    m.bob != null -> {
                        val b = m.bob
                        Vector3(
                            b.basePosition.x,
                            b.basePosition.y + sin(b.phase + m.elapsed * b.speed) * b.amplitude,
                            b.basePosition.z
                        )
                    }
                    else -> curPose.t
                }

                val newRot = if (m.spin != null) {
                    val spinQuat = eulerRadToQuat(m.spin.x * m.elapsed, m.spin.y * m.elapsed, m.spin.z * m.elapsed)
                    mulQuat(m.baseRotation, spinQuat)
                } else {
                    curPose.q
                }

                ent.setComponent(Transform(Pose(newPos, newRot)))
            }
        }

        // 3. Apply light tracking / orbital motions
        if (lightMotions.isNotEmpty()) {
            for (lm in lightMotions.values) {
                lm.elapsed += dt * timeScale
                val pos = if (lm.followId != null) {
                    val target = entityResolver(lm.followId)
                    val base = target?.tryGetComponent<Transform>()?.transform?.t
                    if (base != null) {
                        Vector3(base.x + lm.offset.x, base.y + lm.offset.y, base.z + lm.offset.z)
                    } else continue
                } else {
                    val base = if (lm.centerMode == "head") {
                        headPoseProvider()?.t ?: lm.center
                    } else {
                        lm.center
                    }
                    val angle = lm.phase + lm.elapsed * lm.speed
                    Vector3(
                        base.x + cos(angle) * lm.radius + lm.offset.x,
                        base.y + sin(lm.elapsed * lm.ySpeed) * lm.yAmp + lm.offset.y,
                        base.z + sin(angle) * lm.radius + lm.offset.z
                    )
                }
                lightPosUpdater(lm.id, pos)
            }
        }

        // 4. Native 90 Hz skeletal bone pose slerp interpolation
        if (nodeTracks.isNotEmpty()) {
            val entityIter = nodeTracks.entries.iterator()
            while (entityIter.hasNext()) {
                val (entityId, tracks) = entityIter.next()
                if (tracks.isEmpty()) {
                    entityIter.remove()
                    continue
                }
                val sceneObj = sceneObjectResolver(entityId) ?: continue
                val batchMap = HashMap<Int, Pose>(tracks.size)
                val prevMap = lastNodePoses.computeIfAbsent(entityId) { ConcurrentHashMap() }

                val tIter = tracks.entries.iterator()
                while (tIter.hasNext()) {
                    val (idx, tr) = tIter.next()
                    val t = if (tr.durationNs <= 0L) 1f
                    else ((nowNs - tr.startNs).toFloat() / tr.durationNs.toFloat()).coerceIn(0f, 1f)

                    val pos = if (t >= 1f) {
                        tr.targetPos
                    } else {
                        Vector3(
                            tr.startPos.x + (tr.targetPos.x - tr.startPos.x) * t,
                            tr.startPos.y + (tr.targetPos.y - tr.startPos.y) * t,
                            tr.startPos.z + (tr.targetPos.z - tr.startPos.z) * t
                        )
                    }
                    val endRot = if (tr.startRot.dot(tr.targetRot) < 0f) -tr.targetRot else tr.targetRot
                    val rot = if (t >= 1f) tr.targetRot else tr.startRot.slerp(endRot, t).normalize()
                    val pose = Pose(pos, rot)
                    batchMap[idx] = pose
                    prevMap[idx] = pose
                    if (t >= 1f) {
                        tIter.remove()
                    }
                }
                if (batchMap.isNotEmpty()) {
                    sceneObj.setLocalNodePoses(batchMap)
                }
                if (tracks.isEmpty()) {
                    entityIter.remove()
                }
            }
        }
    }

    private fun eulerRadToQuat(rx: Float, ry: Float, rz: Float): Quaternion {
        val hx = rx * 0.5f
        val hy = ry * 0.5f
        val hz = rz * 0.5f
        val cx = cos(hx); val sx = sin(hx)
        val cy = cos(hy); val sy = sin(hy)
        val cz = cos(hz); val sz = sin(hz)
        val w = cx * cy * cz + sx * sy * sz
        val x = sx * cy * cz - cx * sy * sz
        val y = cx * sy * cz + sx * cy * sz
        val z = cx * cy * sz - sx * sy * cz
        return Quaternion(w, x, y, z)
    }

    private fun mulQuat(a: Quaternion, b: Quaternion): Quaternion {
        return Quaternion(
            a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
            a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w
        )
    }
}

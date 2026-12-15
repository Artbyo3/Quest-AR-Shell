package com.ol.questshell.scene

import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Query
import com.meta.spatial.core.SystemBase
import com.meta.spatial.core.Vector3
import com.meta.spatial.physics.Physics
import com.meta.spatial.physics.PhysicsState
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.toolkit.AvatarBody
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.Visible
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native 90 Hz raycast + close-range grab system covering ALL visible grabbable panels
 * (anywhere on the panel, not just corner handles) and grabbable 3D entities.
 *
 * - Controller Grip (SqueezeL / SqueezeR): grabs panels & 3D objects up to 12 m away.
 * - Thumbstick Up/Down while gripping: pushes or pulls distance smoothly.
 * - Two-hand grip on the same panel: smooth proportional scaling.
 * - Hand tracking pinch: direct-touch grab on 3D objects or outer panel frame.
 */
class UniversalGrabSystem(
    private val panelProvider: () -> List<Triple<String, Entity, Pair<Float, Float>>>,
    private val entityProvider: () -> List<Triple<String, Entity, Float>>,
    private val motionSystem: MotionSystem,
    private val hapticsTrigger: (hand: String, amplitude: Float, durationMs: Int) -> Unit
) : SystemBase() {

    companion object {
        private const val MIN_PANEL_RAY_DIST = -0.15f
        private const val MIN_HEAD_DIST = 0.16f
        private const val MAX_PANEL_DIST = 10.0f
        private const val MAX_RAY_DIST = 12.0f
        private const val THUMB_SPEED = 2.4f
    }

    private enum class TargetKind { PANEL, ENTITY }

    private data class GrabLock(
        val kind: TargetKind,
        val id: String,
        val entity: Entity,
        var rayDist: Float,
        var localAnchor: Vector3,
        var relEntityRot: Quaternion,
        var startScale: Vector3,
        var wasDynamicPhysics: Boolean,
        var prevHandHeadDist: Float = 0f,
        var smoothedVel: Vector3 = Vector3(0f, 0f, 0f),
        var prevPos: Vector3 = Vector3(0f, 0f, 0f)
    )

    private val activeGrabs = mutableMapOf<String, GrabLock>()
    private val prevPressed = mutableMapOf("left" to false, "right" to false)
    private var twoHandStartDist: Float = 0f
    private var twoHandStartScale: Vector3 = Vector3(1f, 1f, 1f)
    private var twoHandPanelId: String? = null
    private var lastNs: Long = 0L

    @Volatile var enabled: Boolean = true
    @Volatile var panelsEnabled: Boolean = true
    @Volatile var entitiesEnabled: Boolean = true
    @Volatile var minPanelRayDist: Float = -0.15f
    @Volatile var minHeadDist: Float = 0.16f
    @Volatile var maxDist: Float = 10.0f
    @Volatile var thumbSpeed: Float = 2.4f
    @Volatile var pullReel: Boolean = true
    @Volatile var twoHandScale: Boolean = true
    @Volatile var bareHandPinch: Boolean = true

    fun isGrabbing(side: String): Boolean = activeGrabs.containsKey(side)

    fun configure(params: JSONObject): JSONObject {
        if (params.has("enabled")) {
            enabled = params.optBoolean("enabled", true)
            if (!enabled) {
                for (side in activeGrabs.keys.toList()) {
                    releaseGrab(side)
                }
            }
        }
        if (params.has("panelsEnabled")) panelsEnabled = params.optBoolean("panelsEnabled", true)
        if (params.has("entitiesEnabled")) entitiesEnabled = params.optBoolean("entitiesEnabled", true)
        if (params.has("minPanelRayDist")) minPanelRayDist = params.optDouble("minPanelRayDist", -0.15).toFloat().coerceIn(-1.0f, 3.0f)
        if (params.has("minHeadDist")) minHeadDist = params.optDouble("minHeadDist", 0.16).toFloat().coerceIn(0.05f, 3.0f)
        if (params.has("maxDist")) maxDist = params.optDouble("maxDist", 10.0).toFloat().coerceIn(0.5f, 25.0f)
        if (params.has("thumbSpeed")) thumbSpeed = params.optDouble("thumbSpeed", 2.4).toFloat().coerceIn(0.0f, 10.0f)
        if (params.has("pullReel")) pullReel = params.optBoolean("pullReel", true)
        if (params.has("twoHandScale")) twoHandScale = params.optBoolean("twoHandScale", true)
        if (params.has("bareHandPinch")) bareHandPinch = params.optBoolean("bareHandPinch", true)

        return JSONObject().apply {
            put("enabled", enabled)
            put("panelsEnabled", panelsEnabled)
            put("entitiesEnabled", entitiesEnabled)
            put("minPanelRayDist", minPanelRayDist.toDouble())
            put("minHeadDist", minHeadDist.toDouble())
            put("maxDist", maxDist.toDouble())
            put("thumbSpeed", thumbSpeed.toDouble())
            put("pullReel", pullReel)
            put("twoHandScale", twoHandScale)
            put("bareHandPinch", bareHandPinch)
        }
    }

    override fun execute() {
        if (!enabled) {
            if (activeGrabs.isNotEmpty()) {
                for (side in activeGrabs.keys.toList()) {
                    releaseGrab(side)
                }
            }
            return
        }
        val nowNs = System.nanoTime()
        val dt = if (lastNs == 0L) 1f / 90f else ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.002f, 0.05f)
        lastNs = nowNs

        val body = Query.where { has(AvatarBody.id) }.eval().firstOrNull()?.tryGetComponent<AvatarBody>() ?: return
        val headPose = body.head.tryGetComponent<Transform>()?.transform ?: Pose(Vector3(0f, 1.45f, 0f), Quaternion(1f, 0f, 0f, 0f))

        processSide("left", body.leftHand, headPose, dt)
        processSide("right", body.rightHand, headPose, dt)

        applyGrabUpdates(headPose, dt)
    }

    private fun processSide(side: String, handEntity: Entity, headPose: Pose, dt: Float) {
        val ctrl = handEntity.tryGetComponent<Controller>()
        val handPose = handEntity.tryGetComponent<Transform>()?.transform
        if (ctrl == null || !ctrl.isActive || handPose == null) {
            if (activeGrabs.containsKey(side)) releaseGrab(side)
            prevPressed[side] = false
            return
        }

        val btn = ctrl.buttonState
        val isHand = ctrl.type == ControllerType.HAND
        val squeezeMask = if (side == "left") ButtonBits.ButtonSqueezeL else ButtonBits.ButtonSqueezeR
        val pinchMask = if (side == "left") {
            ButtonBits.ButtonTriggerL or ButtonBits.ButtonSqueezeL
        } else {
            ButtonBits.ButtonTriggerR or ButtonBits.ButtonSqueezeR
        }
        val isDown = if (isHand) (btn and pinchMask) != 0 else (btn and squeezeMask) != 0
        val wasDown = prevPressed[side] == true
        prevPressed[side] = isDown

        if (isDown && !wasDown && !activeGrabs.containsKey(side)) {
            tryAcquireGrab(side, handPose, headPose, isHand)
        } else if (!isDown && activeGrabs.containsKey(side)) {
            releaseGrab(side)
        }

        val lock = activeGrabs[side] ?: return
        val curHandHeadDist = len(handPose.t - headPose.t)
        val dHand = curHandHeadDist - lock.prevHandHeadDist
        lock.prevHandHeadDist = curHandHeadDist

        if (lock.kind == TargetKind.PANEL && pullReel) {
            if (dHand < 0f && lock.rayDist > 0.08f) {
                val mult = (lock.rayDist * 2.2f).coerceIn(0.6f, 3.2f)
                lock.rayDist = (lock.rayDist + dHand * mult).coerceIn(minPanelRayDist, maxDist)
            } else if (dHand > 0f && lock.rayDist > 0.15f) {
                lock.rayDist = (lock.rayDist + dHand * 0.75f).coerceIn(minPanelRayDist, maxDist)
            }
        }

        val upMask = if (side == "left") ButtonBits.ButtonThumbLU else ButtonBits.ButtonThumbRU
        val downMask = if (side == "left") ButtonBits.ButtonThumbLD else ButtonBits.ButtonThumbRD
        val minD = if (lock.kind == TargetKind.PANEL) minPanelRayDist else 0.05f
        val maxD = maxDist
        if ((btn and upMask) != 0) {
            lock.rayDist = (lock.rayDist + dt * thumbSpeed).coerceIn(minD, maxD)
        } else if ((btn and downMask) != 0) {
            lock.rayDist = (lock.rayDist - dt * thumbSpeed).coerceIn(minD, maxD)
        }
    }

    private fun tryAcquireGrab(side: String, handPose: Pose, headPose: Pose, isBareHand: Boolean) {
        val origin = handPose.t
        val rawDir = handPose.q * Vector3(0f, 0f, 1f)
        val dLen = len(rawDir).coerceAtLeast(1e-5f)
        val dir = Vector3(rawDir.x / dLen, rawDir.y / dLen, rawDir.z / dLen)

        var bestDist = Float.MAX_VALUE
        var bestLock: GrabLock? = null

        // 1. Check all visible grabbable panels
        if (panelsEnabled) {
            for ((id, ent, dims) in panelProvider()) {
                if (ent.tryGetComponent<Visible>()?.isVisible == false) continue
                val pose = ent.tryGetComponent<Transform>()?.transform ?: continue
                val scale = ent.tryGetComponent<Scale>()?.scale ?: Vector3(1f, 1f, 1f)
                val hw = dims.first * abs(scale.x) * 0.56f
                val hh = dims.second * abs(scale.y) * 0.56f

                val normal = pose.q * Vector3(0f, 0f, 1f)
                val denom = dot(dir, normal)
                var tHit: Float? = null
                var localHit: Vector3? = null

                if (abs(denom) > 1e-4f) {
                    val t = dot(pose.t - origin, normal) / denom
                    if (t in -0.12f..maxDist) {
                        val worldPt = origin + dir * t
                        val lh = pose.q.inverse() * (worldPt - pose.t)
                        if (abs(lh.x) <= hw && abs(lh.y) <= hh) {
                            if (!isBareHand) {
                                tHit = t
                                localHit = lh
                            } else if (bareHandPinch) {
                                // Bare hand pinch grabs panel edge/frame within direct reach so inner buttons stay clickable
                                val inOuterBand = abs(lh.x) > dims.first * abs(scale.x) * 0.36f ||
                                    abs(lh.y) > dims.second * abs(scale.y) * 0.36f
                                if (abs(t) <= 0.60f && inOuterBand) {
                                    tHit = t
                                    localHit = lh
                                }
                            }
                        }
                    }
                }
                if (tHit == null) {
                    val lhDirect = pose.q.inverse() * (origin - pose.t)
                    if (abs(lhDirect.z) <= 0.18f && abs(lhDirect.x) <= hw && abs(lhDirect.y) <= hh) {
                        val canGrabDirect = !isBareHand || (bareHandPinch && (
                            abs(lhDirect.x) > dims.first * abs(scale.x) * 0.36f ||
                            abs(lhDirect.y) > dims.second * abs(scale.y) * 0.36f
                        ))
                        if (canGrabDirect) {
                            tHit = 0f
                            localHit = Vector3(lhDirect.x, lhDirect.y, 0f)
                        }
                    }
                }

                if (tHit != null && localHit != null && abs(tHit) < bestDist) {
                    bestDist = abs(tHit)
                    bestLock = GrabLock(
                        kind = TargetKind.PANEL,
                        id = id,
                        entity = ent,
                        rayDist = tHit,
                        localAnchor = localHit,
                        relEntityRot = Quaternion(1f, 0f, 0f, 0f),
                        startScale = scale,
                        wasDynamicPhysics = false,
                        prevHandHeadDist = len(origin - headPose.t),
                        prevPos = pose.t
                    )
                }
            }
        }

        // 2. Check all top-level grabbable 3D entities (ray-sphere + close-range direct grasp)
        val otherSide = if (side == "left") "right" else "left"
        val otherGrabId = activeGrabs[otherSide]?.id
        if (entitiesEnabled && (!isBareHand || bareHandPinch)) {
            for ((id, ent, baseRadius) in entityProvider()) {
                if (id == otherGrabId) continue
                if (ent.tryGetComponent<Visible>()?.isVisible == false) continue
                val pose = ent.tryGetComponent<Transform>()?.transform ?: continue
                val scale = ent.tryGetComponent<Scale>()?.scale ?: Vector3(1f, 1f, 1f)
                val maxS = max(abs(scale.x), max(abs(scale.y), abs(scale.z))).coerceAtLeast(0.25f)
                val r = (baseRadius * maxS + 0.09f).coerceAtLeast(0.18f)

                val directDist = len(pose.t - origin)
                var tHit: Float? = null
                if (directDist <= r + 0.16f) {
                    tHit = directDist.coerceAtLeast(0.05f)
                } else if (!isBareHand) {
                    val oc = origin - pose.t
                    val b = dot(oc, dir)
                    val c = dot(oc, oc) - r * r
                    val disc = b * b - c
                    if (disc >= 0f) {
                        val t = -b - sqrt(disc)
                        val tCand = if (t >= 0.04f) t else (-b + sqrt(disc))
                        if (tCand in 0.04f..maxDist) {
                            tHit = tCand
                        }
                    }
                }

                if (tHit != null && tHit < bestDist) {
                    bestDist = tHit
                    val hitWorld = if (directDist <= r + 0.16f) pose.t else (origin + dir * tHit)
                    val anchorOffset = pose.t - hitWorld
                    bestLock = GrabLock(
                        kind = TargetKind.ENTITY,
                        id = id,
                        entity = ent,
                        rayDist = tHit,
                        localAnchor = handPose.q.inverse() * anchorOffset,
                        relEntityRot = handPose.q.inverse() * pose.q,
                        startScale = scale,
                        wasDynamicPhysics = false,
                        prevHandHeadDist = len(origin - headPose.t),
                        prevPos = pose.t
                    )
                }
            }
        }

        val chosen = bestLock ?: return
        motionSystem.cancelSmooth(chosen.id)

        if (chosen.kind == TargetKind.ENTITY) {
            val phys = chosen.entity.tryGetComponent<Physics>()
            if (phys != null && phys.state == PhysicsState.DYNAMIC) {
                chosen.wasDynamicPhysics = true
                phys.state = PhysicsState.KINEMATIC
                phys.linearVelocity = Vector3(0f, 0f, 0f)
                phys.angularVelocity = Vector3(0f, 0f, 0f)
                chosen.entity.setComponent(phys)
            }
        } else {
            val otherLock = activeGrabs[otherSide]
            if (otherLock != null && otherLock.kind == TargetKind.PANEL && otherLock.id == chosen.id) {
                val pA = getHandRayPoint("left", otherLock.rayDist)
                val pB = getHandRayPoint("right", chosen.rayDist)
                if (pA != null && pB != null) {
                    twoHandPanelId = chosen.id
                    twoHandStartDist = len(pA - pB).coerceAtLeast(0.08f)
                    twoHandStartScale = chosen.startScale
                }
            }
        }

        activeGrabs[side] = chosen
        hapticsTrigger(side, 0.45f, 35)
    }

    private fun getHandRayPoint(side: String, dist: Float): Vector3? {
        val body = Query.where { has(AvatarBody.id) }.eval().firstOrNull()?.tryGetComponent<AvatarBody>() ?: return null
        val ent = if (side == "left") body.leftHand else body.rightHand
        val hp = ent.tryGetComponent<Transform>()?.transform ?: return null
        val raw = hp.q * Vector3(0f, 0f, 1f)
        val l = len(raw).coerceAtLeast(1e-5f)
        val dir = Vector3(raw.x / l, raw.y / l, raw.z / l)
        return hp.t + dir * dist
    }

    private fun applyGrabUpdates(headPose: Pose, dt: Float) {
        if (activeGrabs.isEmpty()) return

        val body = Query.where { has(AvatarBody.id) }.eval().firstOrNull()?.tryGetComponent<AvatarBody>() ?: return
        val leftLock = activeGrabs["left"]
        val rightLock = activeGrabs["right"]

        // Two-hand panel resize & center
        if (leftLock != null && rightLock != null &&
            leftLock.kind == TargetKind.PANEL && rightLock.kind == TargetKind.PANEL &&
            leftLock.id == rightLock.id
        ) {
            val lPose = body.leftHand.tryGetComponent<Transform>()?.transform
            val rPose = body.rightHand.tryGetComponent<Transform>()?.transform
            if (lPose != null && rPose != null) {
                val lDir = normalize(lPose.q * Vector3(0f, 0f, 1f))
                val rDir = normalize(rPose.q * Vector3(0f, 0f, 1f))
                val pA = lPose.t + lDir * leftLock.rayDist
                val pB = rPose.t + rDir * rightLock.rayDist
                val curDist = len(pA - pB).coerceAtLeast(0.08f)
                val center = clampPanelFromHead(
                    Vector3((pA.x + pB.x) * 0.5f, (pA.y + pB.y) * 0.5f, (pA.z + pB.z) * 0.5f),
                    headPose
                )
                val rot = uprightFacingRotation(center, headPose.t)
                leftLock.entity.setComponent(Transform(Pose(center, rot)))

                if (twoHandScale && twoHandPanelId == leftLock.id && twoHandStartDist > 0.05f) {
                    val ratio = (curDist / twoHandStartDist).coerceIn(0.25f, 3.5f)
                    val s = Vector3(
                        (twoHandStartScale.x * ratio).coerceIn(0.25f, 3.5f),
                        (twoHandStartScale.y * ratio).coerceIn(0.25f, 3.5f),
                        (twoHandStartScale.z * ratio).coerceIn(0.25f, 3.5f)
                    )
                    leftLock.entity.setComponent(Scale(s))
                }
                return
            }
        } else {
            twoHandPanelId = null
        }

        for ((side, lock) in activeGrabs) {
            val handEnt = if (side == "left") body.leftHand else body.rightHand
            val hp = handEnt.tryGetComponent<Transform>()?.transform ?: continue
            val dir = normalize(hp.q * Vector3(0f, 0f, 1f))
            val rayPoint = hp.t + dir * lock.rayDist

            if (lock.kind == TargetKind.PANEL) {
                val curScale = lock.entity.tryGetComponent<Scale>()?.scale ?: lock.startScale
                val scaleRatio = if (abs(lock.startScale.x) > 1e-4f) curScale.x / lock.startScale.x else 1f
                val roughRot = uprightFacingRotation(rayPoint, headPose.t)
                val rotatedAnchor = roughRot * Vector3(
                    lock.localAnchor.x * scaleRatio,
                    lock.localAnchor.y * scaleRatio,
                    lock.localAnchor.z * scaleRatio
                )
                val rawCenter = rayPoint - rotatedAnchor
                val center = clampPanelFromHead(rawCenter, headPose)
                val finalRot = uprightFacingRotation(center, headPose.t)
                lock.entity.setComponent(Transform(Pose(center, finalRot)))
                lock.prevPos = center
            } else {
                val newPos = rayPoint + (hp.q * lock.localAnchor)
                val newRot = hp.q * lock.relEntityRot
                lock.entity.setComponent(Transform(Pose(newPos, newRot)))

                val instVel = (newPos - lock.prevPos) * (1f / dt)
                val alpha = (1f - kotlin.math.exp(-18f * dt)).coerceIn(0f, 1f)
                lock.smoothedVel = Vector3(
                    lock.smoothedVel.x + (instVel.x - lock.smoothedVel.x) * alpha,
                    lock.smoothedVel.y + (instVel.y - lock.smoothedVel.y) * alpha,
                    lock.smoothedVel.z + (instVel.z - lock.smoothedVel.z) * alpha
                )
                lock.prevPos = newPos
            }
        }
    }

    private fun releaseGrab(side: String) {
        val lock = activeGrabs.remove(side) ?: return
        if (twoHandPanelId == lock.id) {
            twoHandPanelId = null
        }
        if (lock.wasDynamicPhysics) {
            val phys = lock.entity.tryGetComponent<Physics>()
            if (phys != null) {
                phys.state = PhysicsState.DYNAMIC
                val spd = len(lock.smoothedVel)
                val maxSpd = 12.0f
                val v = if (spd > maxSpd) {
                    val f = maxSpd / spd
                    Vector3(lock.smoothedVel.x * f, lock.smoothedVel.y * f, lock.smoothedVel.z * f)
                } else {
                    lock.smoothedVel
                }
                phys.linearVelocity = v
                lock.entity.setComponent(phys)
            }
        }
        hapticsTrigger(side, 0.25f, 22)
    }

    private fun clampPanelFromHead(center: Vector3, headPose: Pose): Vector3 {
        val fromHead = center - headPose.t
        val headDist = len(fromHead)
        if (headDist >= minHeadDist) return center
        val pushDir = if (headDist > 1e-4f) normalize(fromHead) else normalize(headPose.q * Vector3(0f, 0f, 1f))
        return headPose.t + pushDir * minHeadDist
    }

    private fun uprightFacingRotation(panelPos: Vector3, headPos: Vector3): Quaternion {
        val dx = panelPos.x - headPos.x
        val dz = panelPos.z - headPos.z
        val horiz = hypot(dx.toDouble(), dz.toDouble()).toFloat().coerceAtLeast(0.05f)
        val yaw = atan2(dx.toDouble(), dz.toDouble()).toFloat()
        val dy = panelPos.y - headPos.y
        val pitch = atan2(dy.toDouble(), horiz.toDouble()).toFloat().coerceIn(-0.62f, 0.62f)

        val hy = yaw * 0.5f
        val qYaw = Quaternion(cos(hy), 0f, sin(hy), 0f)
        val hp = -pitch * 0.5f
        val qPitch = Quaternion(cos(hp), sin(hp), 0f, 0f)
        return (qYaw * qPitch).normalize()
    }

    private fun dot(a: Vector3, b: Vector3): Float = a.x * b.x + a.y * b.y + a.z * b.z
    private fun len(a: Vector3): Float = sqrt(a.x * a.x + a.y * a.y + a.z * a.z)
    private fun normalize(a: Vector3): Vector3 {
        val l = len(a).coerceAtLeast(1e-5f)
        return Vector3(a.x / l, a.y / l, a.z / l)
    }
}

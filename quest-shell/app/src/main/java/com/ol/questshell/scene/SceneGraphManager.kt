package com.ol.questshell.scene

import android.graphics.Color
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.isdk.IsdkBoxCollider
import com.meta.spatial.isdk.IsdkGrabMovementType
import com.meta.spatial.isdk.IsdkGrabState
import com.meta.spatial.isdk.IsdkGrabbable
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.InputListener
import com.meta.spatial.runtime.MaterialSidedness
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneMesh
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.SceneTexture
import com.meta.spatial.runtime.TriangleMesh
import com.meta.spatial.toolkit.Animated
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.GrabbableType
import com.meta.spatial.toolkit.MeshCreationSystem
import com.meta.spatial.toolkit.PlaybackState
import com.meta.spatial.toolkit.PlaybackType
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.meta.spatial.toolkit.Visible
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class ManagedEntity(
    val id: String,
    val type: String,
    val entity: Entity,
    var mesh: SceneMesh? = null,
    var parentId: String? = null,
    @Volatile var grabbable: Boolean = true,
    @Volatile var grabRadius: Float = 0.25f,
    @Volatile var sceneObject: SceneObject? = null
)

class SceneGraphManager(
    private val bridge: BridgeClient,
    private val runOnMain: (() -> Unit) -> Unit,
    private val meshCreationSystemProvider: () -> MeshCreationSystem?,
    private val sceneObjectSystemProvider: () -> SceneObjectSystem?,
    private val parentEntityResolver: (String) -> Entity?
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val entities = ConcurrentHashMap<String, ManagedEntity>()
    @Volatile var motionSystem: MotionSystem? = null

    fun getEntity(id: String): Entity? = entities[id]?.entity

    fun getSceneObject(id: String): SceneObject? = entities[id]?.sceneObject

    fun getGrabbableEntities(): List<Triple<String, Entity, Float>> {
        val list = mutableListOf<Triple<String, Entity, Float>>()
        for (m in entities.values) {
            if (m.grabbable && m.parentId == null) {
                list.add(Triple(m.id, m.entity, m.grabRadius))
            }
        }
        return list
    }

    fun spawn(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val id = params.optString("id", "").ifBlank { "ent-${UUID.randomUUID().toString().take(8)}" }
        val type = params.optString("type", "box").lowercase()
        val url = params.optString("url", "")
        val matObj = params.optJSONObject("material")
        val textureUrl = matObj?.optString("textureUrl", "")?.takeIf { it.isNotBlank() }

        val needsDownload = (type == "glb" || type == "gltf") || textureUrl != null
        if (!needsDownload) {
            runOnMain {
                try {
                    val res = createEntityOnMain(id, type, null, null, params)
                    onDone(Result.success(res))
                } catch (e: Exception) {
                    onDone(Result.failure(e))
                }
            }
            return
        }

        ioExecutor.execute {
            try {
                val modelPath = if ((type == "glb" || type == "gltf") && url.isNotBlank()) {
                    bridge.downloadToCache(url, forceRefresh = true).absolutePath
                } else null
                val texPath = if (textureUrl != null) {
                    bridge.downloadToCache(textureUrl, forceRefresh = true).absolutePath
                } else null

                runOnMain {
                    try {
                        val res = createEntityOnMain(id, type, modelPath, texPath, params)
                        onDone(Result.success(res))
                    } catch (e: Exception) {
                        onDone(Result.failure(e))
                    }
                }
            } catch (e: Exception) {
                runOnMain { onDone(Result.failure(e)) }
            }
        }
    }

    /**
     * Spawns a raw procedural TriangleMesh directly from vertex/index arrays streamed by the PC.
     */
    fun spawnMesh(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "mesh-${UUID.randomUUID().toString().take(8)}" }
        val posArr = params.optJSONArray("positions") ?: throw IllegalArgumentException("Missing 'positions' array")
        val idxArr = params.optJSONArray("indices") ?: throw IllegalArgumentException("Missing 'indices' array")
        if (posArr.length() < 9 || posArr.length() % 3 != 0) {
            throw IllegalArgumentException("'positions' length must be a multiple of 3 (>= 9)")
        }

        val numVerts = posArr.length() / 3
        val positions = FloatArray(posArr.length()) { i -> posArr.getDouble(i).toFloat() }

        val normalsArr = params.optJSONArray("normals")
        val normals = if (normalsArr != null && normalsArr.length() == positions.size) {
            FloatArray(normalsArr.length()) { i -> normalsArr.getDouble(i).toFloat() }
        } else {
            FloatArray(positions.size) { i -> if (i % 3 == 1) 1f else 0f }
        }

        val uvsArr = params.optJSONArray("uvs")
        val uvs = if (uvsArr != null && uvsArr.length() == numVerts * 2) {
            FloatArray(uvsArr.length()) { i -> uvsArr.getDouble(i).toFloat() }
        } else {
            FloatArray(numVerts * 2) { 0f }
        }

        val indices = IntArray(idxArr.length()) { i -> idxArr.getInt(i) }
        val colors = IntArray(numVerts) { Color.WHITE }

        val mat = buildMaterial(params.optJSONObject("material"), null)
        val triMesh = TriangleMesh(numVerts, indices.size, intArrayOf(0, indices.size), arrayOf(mat))
        triMesh.updateGeometry(0, positions, normals, uvs, colors)
        triMesh.updatePrimitives(0, indices)
        val sceneMesh = SceneMesh.fromTriangleMesh(triMesh, true)

        return attachBuiltMeshOnMain(id, "triangle_mesh", sceneMesh, params)
    }

    private fun createEntityOnMain(
        id: String,
        type: String,
        modelPath: String?,
        texPath: String?,
        params: JSONObject
    ): JSONObject {
        val sceneMesh = buildSceneMesh(type, modelPath, texPath, params)
        return attachBuiltMeshOnMain(id, type, sceneMesh, params)
    }

    private fun computeGrabColliderSize(type: String, params: JSONObject): Vector3 {
        if (params.has("grabSize")) {
            return ProtocolModels.parseVector3(params.optJSONArray("grabSize"), Vector3(0.28f, 0.28f, 0.28f))
        }
        return when (type) {
            "sphere" -> {
                val d = (params.optDouble("radius", 0.2).toFloat() * 2f).coerceAtLeast(0.14f)
                Vector3(d, d, d)
            }
            "box", "cube" -> {
                val s = ProtocolModels.parseVector3(params.optJSONArray("size"), Vector3(0.3f, 0.3f, 0.3f))
                Vector3(s.x.coerceAtLeast(0.12f), s.y.coerceAtLeast(0.12f), s.z.coerceAtLeast(0.12f))
            }
            "cylinder" -> {
                val d = (params.optDouble("radius", 0.15).toFloat() * 2f).coerceAtLeast(0.14f)
                val h = params.optDouble("height", 0.4).toFloat().coerceAtLeast(0.14f)
                Vector3(d, h, d)
            }
            "plane", "quad" -> {
                val sizeArr = params.optJSONArray("size")
                val w = sizeArr?.optDouble(0, 1.0)?.toFloat() ?: params.optDouble("width", 1.0).toFloat()
                val h = sizeArr?.optDouble(1, 1.0)?.toFloat() ?: params.optDouble("height", 1.0).toFloat()
                Vector3(w.coerceAtLeast(0.2f), h.coerceAtLeast(0.2f), 0.08f)
            }
            else -> Vector3(0.30f, 0.30f, 0.30f)
        }
    }

    private fun attachBuiltMeshOnMain(
        id: String,
        type: String,
        sceneMesh: SceneMesh,
        params: JSONObject
    ): JSONObject {
        entities.remove(id)?.entity?.destroy()

        val pose = ProtocolModels.parsePose(params.optJSONObject("pose"))
        val scale = ProtocolModels.parseScale(params.opt("scale"))
        val visible = params.optBoolean("visible", true)
        val grabbable = params.optBoolean("grabbable", true)
        val interactive = params.optBoolean("interactive", false)
        val parentId = params.optString("parentId", "").takeIf { it.isNotBlank() }

        val components = mutableListOf(
            Transform(pose),
            Scale(scale),
            Visible(visible)
        )
        val colSize = computeGrabColliderSize(type, params)
        if (grabbable) {
            components.add(Grabbable(true, GrabbableType.FACE))
            components.add(
                IsdkGrabbable(
                    enabled = true,
                    grabState = IsdkGrabState.NotGrabbed,
                    movementType = IsdkGrabMovementType.Direct
                )
            )
            components.add(IsdkBoxCollider(colSize, Vector3(0f, 0f, 0f)))
        }

        val parentEnt = parentId?.let { entities[it]?.entity ?: parentEntityResolver(it) }
        if (parentEnt != null) {
            components.add(TransformParent(parentEnt))
        }

        val animObj = params.optJSONObject("animate")
        if (animObj != null) {
            val playing = animObj.optBoolean("playing", true)
            val loop = animObj.optBoolean("loop", true)
            val track = animObj.optInt("clip", 0)
            components.add(
                Animated(
                    startTime = System.currentTimeMillis(),
                    pausedTime = 0f,
                    playbackState = if (playing) PlaybackState.PLAYING else PlaybackState.PAUSED,
                    playbackType = if (loop) PlaybackType.LOOP else PlaybackType.CLAMP,
                    track = track,
                    animationName = animObj.optString("clipName", "")
                )
            )
        }

        val entity = Entity.create(components)
        val meshMgr = meshCreationSystemProvider()?.meshManager
            ?: throw IllegalStateException("MeshCreationSystem not ready yet")
        meshMgr.setMeshForEntityDirectly(entity, sceneMesh)

        val estRadius = (kotlin.math.max(colSize.x, kotlin.math.max(colSize.y, colSize.z)) * 0.55f).coerceAtLeast(0.14f)
        val managed = ManagedEntity(
            id = id,
            type = type,
            entity = entity,
            mesh = sceneMesh,
            parentId = parentId,
            grabbable = grabbable,
            grabRadius = estRadius
        )
        entities[id] = managed
        sceneObjectSystemProvider()?.getSceneObject(entity)?.thenAccept { sceneObj ->
            managed.sceneObject = sceneObj
        }

        if (interactive) {
            attachPointerListener(id, entity)
        }

        return JSONObject().apply {
            put("id", id)
            put("entityId", entity.id)
            put("type", type)
            put("pose", ProtocolModels.poseToJson(pose))
        }
    }

    private fun attachPointerListener(id: String, entity: Entity) {
        val sys = sceneObjectSystemProvider() ?: return
        sys.getSceneObject(entity)?.thenAccept { sceneObj ->
            runOnMain {
                sceneObj.addInputListener(object : InputListener {
                    override fun onClick(receiver: SceneObject, hitInfo: HitInfo, sourceOfInput: Entity) {
                        bridge.sendEvent("entity.click", JSONObject().apply {
                            put("id", id)
                            put("distance", hitInfo.distance.toDouble())
                            put("point", ProtocolModels.vector3ToJson(hitInfo.point))
                            put("normal", ProtocolModels.vector3ToJson(hitInfo.normal))
                        })
                    }

                    override fun onHoverStart(receiver: SceneObject, sourceOfInput: Entity) {
                        bridge.sendEvent("entity.hoverStart", JSONObject().put("id", id))
                    }

                    override fun onHoverStop(receiver: SceneObject, sourceOfInput: Entity) {
                        bridge.sendEvent("entity.hoverStop", JSONObject().put("id", id))
                    }

                    override fun onDragMove(receiver: SceneObject, hitInfo: HitInfo, sourceOfInput: Entity, buttons: Int) {
                        bridge.sendEvent("entity.drag", JSONObject().apply {
                            put("id", id)
                            put("point", ProtocolModels.vector3ToJson(hitInfo.point))
                            put("buttons", buttons)
                        })
                    }
                })
            }
        }
    }

    private fun buildSceneMesh(
        type: String,
        modelPath: String?,
        texPath: String?,
        params: JSONObject
    ): SceneMesh {
        if (type == "glb" || type == "gltf") {
            val path = modelPath ?: throw IllegalArgumentException("Missing 'url' for $type")
            return SceneMesh.loadLocalFile(path, "", 0)
        }

        val matObj = params.optJSONObject("material")
        val mat = buildMaterial(matObj, texPath)

        return when (type) {
            "box", "cube" -> {
                val size = ProtocolModels.parseVector3(params.optJSONArray("size"), Vector3(0.3f, 0.3f, 0.3f))
                val hx = size.x * 0.5f
                val hy = size.y * 0.5f
                val hz = size.z * 0.5f
                SceneMesh.box(-hx, -hy, -hz, hx, hy, hz, mat)
            }
            "sphere" -> {
                val radius = params.optDouble("radius", 0.2).toFloat()
                SceneMesh.sphere(radius, mat)
            }
            "cylinder" -> {
                val radius = params.optDouble("radius", 0.15).toFloat()
                val height = params.optDouble("height", 0.4).toFloat()
                SceneMesh.cylinderSurface(radius, height, 1.0f, mat, mat)
            }
            "plane", "quad" -> {
                val sizeArr = params.optJSONArray("size")
                val w = sizeArr?.optDouble(0, 1.0)?.toFloat() ?: params.optDouble("width", 1.0).toFloat()
                val h = sizeArr?.optDouble(1, 1.0)?.toFloat() ?: params.optDouble("height", 1.0).toFloat()
                mat.setSidedness(MaterialSidedness.DOUBLE_SIDED)
                SceneMesh.singleSidedQuad(w * 0.5f, h * 0.5f, mat)
            }
            else -> throw IllegalArgumentException("Unsupported entity type: $type")
        }
    }

    private fun buildMaterial(matObj: JSONObject?, texPath: String?): SceneMaterial {
        val alphaMode = when (matObj?.optString("alphaMode", "opaque")?.lowercase()) {
            "blend", "translucent" -> AlphaMode.TRANSLUCENT
            "mask", "masked" -> AlphaMode.MASKED
            else -> AlphaMode.OPAQUE
        }
        val color = ProtocolModels.parseAndroidColor(matObj?.opt("color"), Color.parseColor("#38bdf8"))
        val tex = if (texPath != null) {
            SceneTexture.loadFile(texPath) ?: throw IllegalStateException("Failed to load texture: $texPath")
        } else {
            SceneTexture(color)
        }
        val mat = SceneMaterial(tex, alphaMode)
        if (texPath == null) {
            mat.setAlbedoColor(color)
        }
        val roughness = matObj?.optDouble("roughness", 0.45)?.toFloat() ?: 0.45f
        val metallic = matObj?.optDouble("metallic", 0.0)?.toFloat() ?: 0.0f
        mat.setRoughnessMetallicness(roughness, metallic)
        if (matObj?.optBoolean("unlit", false) == true) {
            mat.setUnlit(true)
        }
        return mat
    }

    fun update(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities[id] ?: throw NoSuchElementException("Entity '$id' not found")
        val entity = managed.entity

        params.optJSONObject("pose")?.let { poseObj ->
            val current = entity.tryGetComponent<Transform>()?.transform ?: Pose()
            val targetPose = ProtocolModels.parsePose(poseObj, current)
            val smoothMs = params.optDouble("smoothMs", 0.0)
            if (smoothMs > 0.0 && motionSystem != null) {
                motionSystem?.setSmoothTarget(id, targetPose, smoothMs)
            } else {
                motionSystem?.cancelSmooth(id)
                entity.setComponent(Transform(targetPose))
            }
        }
        if (params.has("scale")) {
            entity.setComponent(Scale(ProtocolModels.parseScale(params.opt("scale"))))
        }
        if (params.has("visible")) {
            entity.setComponent(Visible(params.optBoolean("visible", true)))
        }
        if (params.has("grabbable")) {
            val g = params.optBoolean("grabbable", true)
            managed.grabbable = g
            if (g) {
                entity.setComponent(Grabbable(true, GrabbableType.FACE))
                entity.setComponent(IsdkGrabbable(enabled = true, grabState = IsdkGrabState.NotGrabbed, movementType = IsdkGrabMovementType.Direct))
            } else {
                entity.tryRemoveComponent<Grabbable>()
                entity.tryRemoveComponent<IsdkGrabbable>()
                entity.tryRemoveComponent<IsdkBoxCollider>()
            }
        }
        if (params.optBoolean("interactive", false)) {
            attachPointerListener(id, entity)
        }
        if (params.has("parentId")) {
            val pid = params.optString("parentId", "")
            if (pid.isBlank()) {
                entity.tryRemoveComponent<TransformParent>()
                managed.parentId = null
            } else {
                val p = entities[pid]?.entity ?: parentEntityResolver(pid)
                if (p != null) {
                    entity.setComponent(TransformParent(p))
                    managed.parentId = pid
                }
            }
        }
        params.optJSONObject("material")?.let { matObj ->
            val color = if (matObj.has("color")) ProtocolModels.parseAndroidColor(matObj.opt("color")) else null
            val roughness = if (matObj.has("roughness")) matObj.optDouble("roughness").toFloat() else null
            val metallic = if (matObj.has("metallic")) matObj.optDouble("metallic").toFloat() else null
            managed.mesh?.materials?.forEach { m ->
                color?.let { m.setAlbedoColor(it) }
                if (roughness != null || metallic != null) {
                    m.setRoughnessMetallicness(roughness ?: 0.5f, metallic ?: 0.0f)
                }
            }
        }

        val finalPose = entity.tryGetComponent<Transform>()?.transform ?: Pose()
        return JSONObject().put("id", id).put("pose", ProtocolModels.poseToJson(finalPose))
    }

    fun batchUpdate(params: JSONObject): JSONObject {
        val updates = params.optJSONArray("updates") ?: JSONArray()
        var updated = 0
        for (i in 0 until updates.length()) {
            val item = updates.optJSONObject(i) ?: continue
            try {
                update(item)
                updated++
            } catch (_: Exception) {
                // Skip missing or invalid entity without aborting remaining updates
            }
        }
        return JSONObject().put("updated", updated)
    }

    fun setNodePoses(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities[id] ?: throw NoSuchElementException("Entity '$id' not found")
        var sceneObj = managed.sceneObject
        if (sceneObj == null) {
            sceneObjectSystemProvider()?.getSceneObject(managed.entity)?.thenAccept { so ->
                managed.sceneObject = so
            }
            return JSONObject().put("id", id).put("applied", 0).put("ready", false)
        }

        val nodes = params.optJSONArray("nodes") ?: return JSONObject().put("id", id).put("applied", 0).put("ready", true)
        val poseMap = HashMap<Int, Pose>(nodes.length())
        for (i in 0 until nodes.length()) {
            val item = nodes.optJSONArray(i) ?: continue
            if (item.length() < 8) continue
            val idx = item.optInt(0, -1)
            if (idx < 0) continue
            val tx = item.optDouble(1, 0.0).toFloat()
            val ty = item.optDouble(2, 0.0).toFloat()
            val tz = item.optDouble(3, 0.0).toFloat()
            val qx = item.optDouble(4, 0.0).toFloat()
            val qy = item.optDouble(5, 0.0).toFloat()
            val qz = item.optDouble(6, 0.0).toFloat()
            val qw = item.optDouble(7, 1.0).toFloat()
            poseMap[idx] = Pose(Vector3(tx, ty, tz), Quaternion(qw, qx, qy, qz))
        }
        val smoothMs = params.optDouble("smoothMs", 0.0)
        if (poseMap.isNotEmpty()) {
            if (smoothMs > 0.0 && motionSystem != null) {
                motionSystem?.setSmoothNodePoses(id, poseMap, smoothMs)
            } else {
                sceneObj.setLocalNodePoses(poseMap)
                motionSystem?.recordImmediateNodePoses(id, poseMap)
            }
        }
        return JSONObject().put("id", id).put("applied", poseMap.size).put("ready", true)
    }

    fun getNodePoses(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities[id] ?: throw NoSuchElementException("Entity '$id' not found")
        val sceneObj = managed.sceneObject
        if (sceneObj == null) {
            sceneObjectSystemProvider()?.getSceneObject(managed.entity)?.thenAccept { so ->
                managed.sceneObject = so
            }
            return JSONObject().put("id", id).put("ready", false).put("nodes", JSONObject())
        }

        val reqNodes = params.optJSONArray("nodes") ?: JSONArray(
            listOf(
                "Armature", "Hips", "Spine", "Chest", "Neck", "Head",
                "Shoulder.L", "Upper_arm.L", "Lower_arm.L", "Hand.L",
                "Shoulder.R", "Upper_arm.R", "Lower_arm.R", "Hand.R",
                "Upper_leg.L", "Lower_leg.L", "Foot.L", "Toe.L",
                "Upper_leg.R", "Lower_leg.R", "Foot.R", "Toe.R"
            )
        )

        val out = JSONObject()
        for (i in 0 until reqNodes.length()) {
            val raw = reqNodes.opt(i) ?: continue
            val key: String
            val idx: Int
            when (raw) {
                is String -> {
                    key = raw
                    idx = sceneObj.getNodeIndex(raw)
                }
                is Number -> {
                    idx = raw.toInt()
                    key = idx.toString()
                }
                else -> continue
            }
            if (idx < 0) continue
            try {
                val mat = sceneObj.getNodeGlobalMatrix(idx) ?: continue
                val (pose, scale) = mat.decompose()
                out.put(key, JSONObject().apply {
                    put("index", idx)
                    put("pose", ProtocolModels.poseToJson(pose))
                    put("scale", ProtocolModels.vector3ToJson(scale))
                })
            } catch (_: Exception) {
                // Skip invalid or missing node index
            }
        }
        return JSONObject().put("id", id).put("ready", true).put("nodes", out)
    }

    fun setNodePose(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val id = params.optString("id", "")
        val managed = entities[id] ?: run {
            onDone(Result.failure(NoSuchElementException("Entity '$id' not found")))
            return
        }
        val sys = sceneObjectSystemProvider() ?: run {
            onDone(Result.failure(IllegalStateException("SceneObjectSystem unavailable")))
            return
        }
        val pose = ProtocolModels.parsePose(params.optJSONObject("pose"))
        val nodeName = params.optString("nodeName", "")
        val nodeIndex = params.optInt("nodeIndex", -1)

        sys.getSceneObject(managed.entity)?.thenAccept { sceneObj ->
            runOnMain {
                try {
                    val idx = if (nodeName.isNotBlank()) sceneObj.getNodeIndex(nodeName) else nodeIndex
                    if (idx < 0) throw NoSuchElementException("Node not found")
                    sceneObj.setLocalNodePose(idx, pose)
                    onDone(Result.success(JSONObject().put("id", id).put("nodeIndex", idx)))
                } catch (e: Exception) {
                    onDone(Result.failure(e))
                }
            }
        }
    }

    fun listNodes(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities[id] ?: throw NoSuchElementException("Entity '$id' not found")
        val mesh = managed.mesh ?: throw IllegalStateException("Entity '$id' has no SceneMesh")

        val nodes = JSONObject()
        mesh.nodeNameToId.forEach { (k, v) -> nodes.put(k, v) }
        val anims = JSONObject()
        mesh.animationNameToTrack.forEach { (k, v) -> anims.put(k, v) }
        return JSONObject().put("id", id).put("nodes", nodes).put("animations", anims)
    }

    fun animate(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities[id] ?: throw NoSuchElementException("Entity '$id' not found")
        val entity = managed.entity

        val playing = params.optBoolean("playing", true)
        val loop = params.optBoolean("loop", true)
        val track = params.optInt("clip", 0)
        val clipName = params.optString("clipName", "")

        entity.setComponent(
            Animated(
                startTime = System.currentTimeMillis(),
                pausedTime = 0f,
                playbackState = if (playing) PlaybackState.PLAYING else PlaybackState.PAUSED,
                playbackType = if (loop) PlaybackType.LOOP else PlaybackType.CLAMP,
                track = track,
                animationName = clipName
            )
        )
        return JSONObject().put("id", id).put("playing", playing).put("track", track)
    }

    fun destroy(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = entities.remove(id) ?: throw NoSuchElementException("Entity '$id' not found")
        motionSystem?.clearEntityMotion(id)
        managed.entity.destroy()
        return JSONObject().put("id", id).put("destroyed", true)
    }

    fun list(): JSONObject {
        val arr = JSONArray()
        for (m in entities.values) {
            val pose = m.entity.tryGetComponent<Transform>()?.transform ?: Pose()
            val scale = m.entity.tryGetComponent<Scale>()?.scale ?: Vector3(1f, 1f, 1f)
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("type", m.type)
                put("entityId", m.entity.id)
                put("parentId", m.parentId ?: JSONObject.NULL)
                put("pose", ProtocolModels.poseToJson(pose))
                put("scale", ProtocolModels.vector3ToJson(scale))
            })
        }
        return JSONObject().put("entities", arr)
    }

    fun getAllManaged(): Collection<ManagedEntity> = entities.values

    fun clearAll(): Int {
        motionSystem?.clearAll()
        val count = entities.size
        val items = entities.values.toList()
        entities.clear()
        items.forEach { it.entity.destroy() }
        return count
    }

    fun shutdown() {
        ioExecutor.shutdownNow()
    }
}

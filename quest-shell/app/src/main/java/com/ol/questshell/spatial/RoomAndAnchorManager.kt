package com.ol.questshell.spatial

import android.content.Context
import android.graphics.Color
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Query
import com.meta.spatial.core.Vector3
import com.meta.spatial.mruk.AnchorProceduralMesh
import com.meta.spatial.mruk.AnchorProceduralMeshConfig
import com.meta.spatial.mruk.MRUKAnchor
import com.meta.spatial.mruk.MRUKAnchorTexCoordMode
import com.meta.spatial.mruk.MRUKFeature
import com.meta.spatial.mruk.MRUKLabel
import com.meta.spatial.mruk.MRUKLoadDeviceResult
import com.meta.spatial.mruk.MRUKPlane
import com.meta.spatial.mruk.MRUKRoom
import com.meta.spatial.mruk.MRUKSpawnMode
import com.meta.spatial.mruk.MRUKVolume
import com.meta.spatial.mruk.MRUKWallTexCoordModeU
import com.meta.spatial.mruk.MRUKWallTexCoordModeV
import com.meta.spatial.mruk.SceneModel
import com.meta.spatial.mruk.SurfaceType
import com.meta.spatial.mruk.TrackedKeyboard
import com.meta.spatial.mruk.TrackedQrCode
import com.meta.spatial.mruk.Tracker
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneTexture
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class RuntimeAnchor(
    val id: String,
    val label: String,
    val roomUuid: String?,
    val entity: Entity,
    val persist: Boolean,
    val persistenceMode: String,
    val createdAt: Long
)

class RoomAndAnchorManager(
    context: Context,
    private val mrukFeature: MRUKFeature,
    private val bridge: BridgeClient,
    private val runOnMain: (() -> Unit) -> Unit
) {
    private val store = AnchorStore(context)
    private val anchors = ConcurrentHashMap<String, RuntimeAnchor>()
    private var proceduralMesh: AnchorProceduralMesh? = null
    private var envRaycasterActive = false

    fun getAnchorEntity(id: String): Entity? = anchors[id]?.entity

    fun enableWorldLocking() {
        runCatching { mrukFeature.setWorldLockingEnabled(true) }
    }

    fun loadRoom(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val requestCapture = params.optBoolean("requestCaptureIfMissing", false)
        mrukFeature.setWorldLockingEnabled(true)
        mrukFeature.loadSceneFromDevice(
            requestSceneCaptureIfNoDataFound = requestCapture,
            removeMissingRooms = true,
            sceneModel = SceneModel.V2_FALLBACK_V1
        ).whenComplete { result, throwable ->
            runOnMain {
                if (throwable != null) {
                    onDone(Result.failure(throwable))
                } else {
                    val data = queryRoomInternal().apply {
                        put("loadResult", result?.name ?: MRUKLoadDeviceResult.SUCCESS.name)
                    }
                    bridge.sendEvent("room.updated", data)
                    onDone(Result.success(data))
                }
            }
        }
    }

    fun requestCapture(onDone: (Result<JSONObject>) -> Unit) {
        mrukFeature.requestSceneCapture().whenComplete { _, err ->
            runOnMain {
                if (err != null) onDone(Result.failure(err))
                else onDone(Result.success(JSONObject().put("captured", true)))
            }
        }
    }

    fun setProceduralMesh(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        proceduralMesh?.destroy()
        proceduralMesh = null

        if (!enabled) {
            return JSONObject().put("enabled", false)
        }

        val mode = params.optString("mode", "occlusion").lowercase()
        val withPhysics = params.optBoolean("physics", true)
        val cutHoles = params.optBoolean("cutHoles", true)

        val defaultLabels = listOf(
            MRUKLabel.FLOOR, MRUKLabel.CEILING, MRUKLabel.WALL_FACE,
            MRUKLabel.TABLE, MRUKLabel.COUCH, MRUKLabel.BED, MRUKLabel.STORAGE,
            MRUKLabel.SCREEN, MRUKLabel.OTHER
        )
        val wantedLabels = mutableListOf<MRUKLabel>()
        val labelsArr = params.optJSONArray("labels")
        if (labelsArr != null && labelsArr.length() > 0) {
            for (i in 0 until labelsArr.length()) {
                runCatching { MRUKLabel.valueOf(labelsArr.getString(i).uppercase()) }.getOrNull()?.let {
                    wantedLabels.add(it)
                }
            }
        }
        if (wantedLabels.isEmpty()) wantedLabels.addAll(defaultLabels)

        val cfgMap = when (mode) {
            "physics_only" -> wantedLabels.associateWith {
                AnchorProceduralMeshConfig(null as com.meta.spatial.toolkit.Material?, withPhysics)
            }
            "tinted" -> {
                val color = ProtocolModels.parseAndroidColor(params.opt("color"), Color.argb(70, 56, 189, 248))
                val mat = SceneMaterial(SceneTexture(color), AlphaMode.TRANSLUCENT).apply {
                    setAlbedoColor(color)
                    setUnlit(true)
                }
                wantedLabels.associateWith { AnchorProceduralMeshConfig(mat, withPhysics) }
            }
            else -> {
                val mat = SceneMaterial.depthOnly(true)
                wantedLabels.associateWith { AnchorProceduralMeshConfig(mat, withPhysics) }
            }
        }
        val holeLabels = if (cutHoles) listOf(MRUKLabel.WINDOW_FRAME, MRUKLabel.DOOR_FRAME) else emptyList()

        val spawner = AnchorProceduralMesh(
            mrukFeature = mrukFeature,
            labelToConfig = cfgMap,
            spawnMode = MRUKSpawnMode.CURRENT_ROOM_ONLY,
            wallTexCoordModeU = MRUKWallTexCoordModeU.METRIC,
            wallTexCoordModeV = MRUKWallTexCoordModeV.METRIC,
            anchorTexCoordMode = MRUKAnchorTexCoordMode.METRIC,
            cutHoleLabels = holeLabels
        )
        val spawned = spawner.spawnMeshes(mrukFeature.rooms)
        proceduralMesh = spawner

        return JSONObject().apply {
            put("enabled", true)
            put("mode", mode)
            put("physics", withPhysics)
            put("meshCount", spawned.size)
        }
    }

    fun enableEnvironmentRaycaster(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        return if (enabled) {
            val res = mrukFeature.startEnvironmentRaycaster()
            envRaycasterActive = true
            JSONObject().put("enabled", true).put("result", res.name)
        } else {
            mrukFeature.stopEnvironmentRaycaster()
            envRaycasterActive = false
            JSONObject().put("enabled", false)
        }
    }

    fun raycastEnvironment(params: JSONObject): JSONObject {
        if (!envRaycasterActive) {
            runCatching { mrukFeature.startEnvironmentRaycaster() }
            envRaycasterActive = true
        }
        val origin = ProtocolModels.parseVector3(params.optJSONArray("origin"), Vector3(0f, 1.4f, 0f))
        val dir = ProtocolModels.parseVector3(params.optJSONArray("direction"), Vector3(0f, 0f, 1f)).normalize()
        val maxDist = params.optDouble("maxDistance", 10.0).toFloat().coerceIn(0.1f, 50f)

        val envHit = mrukFeature.raycastEnvironment(origin, dir, maxDist)
        return if (envHit != null) {
            JSONObject().apply {
                put("hit", true)
                put("result", envHit.result.name)
                put("position", ProtocolModels.vector3ToJson(envHit.point))
                put("normal", ProtocolModels.vector3ToJson(envHit.normal))
            }
        } else {
            JSONObject().put("hit", false)
        }
    }

    fun isPointInRoom(params: JSONObject): JSONObject {
        val pos = ProtocolModels.parseVector3(params.optJSONArray("position"), Vector3(0f, 1.0f, 0f))
        val testVertical = params.optBoolean("testVertical", true)
        val room = mrukFeature.getCurrentRoom()
        val inside = room?.isPositionInRoom(pos, testVertical) ?: false
        return JSONObject().put("inside", inside).put("hasRoom", room != null)
    }

    fun exportJson(): JSONObject = JSONObject().put("json", mrukFeature.saveSceneToJsonString())

    fun importJson(params: JSONObject): JSONObject {
        val json = params.optString("json", "").ifBlank { throw IllegalArgumentException("Missing 'json'") }
        val clear = params.optBoolean("clearRooms", true)
        mrukFeature.loadSceneFromJsonString(json, clear, SceneModel.V2_FALLBACK_V1)
        return queryRoomInternal()
    }

    fun configureTrackers(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val trackers = mutableSetOf<Tracker>()
        if (params.optBoolean("qrCode", false)) trackers.add(Tracker.QrCode)
        if (params.optBoolean("keyboard", false)) trackers.add(Tracker.Keyboard)
        if (trackers.isEmpty()) {
            mrukFeature.stopTrackers()
            onDone(Result.success(JSONObject().put("enabled", false)))
            return
        }
        mrukFeature.configureTrackers(trackers).whenComplete { res, err ->
            runOnMain {
                if (err != null) onDone(Result.failure(err))
                else onDone(Result.success(JSONObject().put("enabled", true).put("result", res.name)))
            }
        }
    }

    fun listTrackedObjects(): JSONObject {
        val qrs = JSONArray()
        for (ent in Query.where { has(TrackedQrCode.id) }.eval()) {
            val qr = ent.tryGetComponent<TrackedQrCode>() ?: continue
            val pose = ent.tryGetComponent<Transform>()?.transform ?: Pose()
            qrs.put(JSONObject().apply {
                put("entityId", ent.id)
                put("payload", qr.payload)
                put("payloadType", qr.payloadType.name)
                put("pose", ProtocolModels.poseToJson(pose))
            })
        }
        val kbs = JSONArray()
        for (ent in Query.where { has(TrackedKeyboard.id) }.eval()) {
            val pose = ent.tryGetComponent<Transform>()?.transform ?: Pose()
            kbs.put(JSONObject().apply {
                put("entityId", ent.id)
                put("pose", ProtocolModels.poseToJson(pose))
            })
        }
        return JSONObject().put("qrCodes", qrs).put("keyboards", kbs)
    }

    fun queryRoom(): JSONObject = queryRoomInternal()

    private fun queryRoomInternal(): JSONObject {
        val roomsArr = JSONArray()
        val anchorsArr = JSONArray()

        val rooms: List<MRUKRoom> = mrukFeature.rooms
        for (room in rooms) {
            val roomUuid = room.anchor.uuid.toString()
            val roomPose = room.entity?.tryGetComponent<Transform>()?.transform
            roomsArr.put(JSONObject().apply {
                put("uuid", roomUuid)
                put("anchorCount", room.anchors.size)
                put("wallsCount", room.walls.size)
                put("floorsCount", room.floors.size)
                put("ceilingsCount", room.ceilings.size)
                if (roomPose != null) {
                    put("pose", ProtocolModels.poseToJson(roomPose))
                }
                room.roomBounds.let { b ->
                    put("bounds", JSONObject().apply {
                        put("min", ProtocolModels.vector3ToJson(b.min))
                        put("max", ProtocolModels.vector3ToJson(b.max))
                    })
                }
            })

            for (ent in room.anchors) {
                val mrukAnchor = ent.tryGetComponent<MRUKAnchor>() ?: continue
                val pose = ent.tryGetComponent<Transform>()?.transform ?: Pose()
                val plane = ent.tryGetComponent<MRUKPlane>()
                val volume = ent.tryGetComponent<MRUKVolume>()
                val labelsArr = JSONArray()
                for (li in 0 until mrukAnchor.labelsCount) {
                    mrukAnchor.labels.get(li)?.let { labelsArr.put(it) }
                }

                anchorsArr.put(JSONObject().apply {
                    put("uuid", mrukAnchor.uuid.toString())
                    put("roomUuid", roomUuid)
                    put("labels", labelsArr)
                    put("pose", ProtocolModels.poseToJson(pose))
                    if (plane != null) {
                        put("plane2D", JSONObject().apply {
                            put("min", JSONArray().put(plane.min.x.toDouble()).put(plane.min.y.toDouble()))
                            put("max", JSONArray().put(plane.max.x.toDouble()).put(plane.max.y.toDouble()))
                        })
                    }
                    if (volume != null) {
                        put("volume3D", JSONObject().apply {
                            put("min", ProtocolModels.vector3ToJson(volume.min))
                            put("max", ProtocolModels.vector3ToJson(volume.max))
                        })
                    }
                })
            }
        }

        return JSONObject().apply {
            put("rooms", roomsArr)
            put("anchors", anchorsArr)
        }
    }

    fun raycast(params: JSONObject): JSONObject {
        val origin = ProtocolModels.parseVector3(params.optJSONArray("origin"), Vector3(0f, 1.4f, 0f))
        val dir = ProtocolModels.parseVector3(params.optJSONArray("direction"), Vector3(0f, 0f, 1f)).normalize()
        val maxDist = params.optDouble("maxDistance", 10.0).toFloat().coerceIn(0.1f, 50f)

        val currentRoom = mrukFeature.getCurrentRoom()
        if (currentRoom != null) {
            val hit = mrukFeature.raycastRoom(currentRoom.anchor.uuid, origin, dir, maxDist, SurfaceType.ALL)
            if (hit != null) {
                val anchorComp = currentRoom.anchors
                    .firstOrNull { it.tryGetComponent<MRUKAnchor>()?.uuid == hit.sceneAnchorUuid }
                    ?.tryGetComponent<MRUKAnchor>()
                val anchorLabels = mutableListOf<String>()
                if (anchorComp != null) {
                    for (li in 0 until anchorComp.labelsCount) {
                        anchorComp.labels.get(li)?.let { anchorLabels.add(it) }
                    }
                }
                return JSONObject().apply {
                    put("hit", true)
                    put("source", "room")
                    put("distance", hit.hitDistance.toDouble())
                    put("position", ProtocolModels.vector3ToJson(hit.hitPosition))
                    put("normal", ProtocolModels.vector3ToJson(hit.hitNormal))
                    put("roomUuid", hit.roomAnchorUuid.toString())
                    put("anchorUuid", hit.sceneAnchorUuid.toString())
                    put("labels", JSONArray(anchorLabels))
                }
            }
        }

        val envHit = runCatching { mrukFeature.raycastEnvironment(origin, dir, maxDist) }.getOrNull()
        if (envHit != null) {
            return JSONObject().apply {
                put("hit", true)
                put("source", "environment")
                put("position", ProtocolModels.vector3ToJson(envHit.point))
                put("normal", ProtocolModels.vector3ToJson(envHit.normal))
            }
        }

        return JSONObject().put("hit", false)
    }

    fun createAnchor(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "anc-${UUID.randomUUID().toString().take(8)}" }
        val label = params.optString("label", id)
        val persist = params.optBoolean("persist", true)
        val worldPose = ProtocolModels.parsePose(params.optJSONObject("pose"))

        anchors.remove(id)?.entity?.destroy()

        val room = mrukFeature.getCurrentRoom()
        val roomEntity = room?.entity
        val roomUuid = room?.anchor?.uuid?.toString()
        val roomPose = roomEntity?.tryGetComponent<Transform>()?.transform

        val persistenceMode = if (roomEntity != null && roomPose != null) {
            "mruk_room_worldlocked"
        } else {
            "local_floor"
        }

        val localPose = if (roomPose != null) roomPose.inverse() * worldPose else worldPose
        val ent = if (roomEntity != null) {
            Entity.create(listOf(Transform(localPose), TransformParent(roomEntity)))
        } else {
            Entity.create(listOf(Transform(worldPose)))
        }

        val createdAt = System.currentTimeMillis()
        val runtime = RuntimeAnchor(
            id = id,
            label = label,
            roomUuid = roomUuid,
            entity = ent,
            persist = persist,
            persistenceMode = persistenceMode,
            createdAt = createdAt
        )
        anchors[id] = runtime

        if (persist) {
            savePersistedAnchors()
        }

        val res = JSONObject().apply {
            put("id", id)
            put("label", label)
            put("roomUuid", roomUuid ?: JSONObject.NULL)
            put("persist", persist)
            put("persistenceMode", persistenceMode)
            put("pose", ProtocolModels.poseToJson(worldPose))
        }
        bridge.sendEvent("anchor.created", res)
        return res
    }

    fun loadAllAnchors(): JSONObject {
        val saved = store.loadAll()
        val loadedArr = JSONArray()
        val roomMap = mrukFeature.rooms.associateBy { it.anchor.uuid.toString() }

        for ((id, rec) in saved) {
            anchors.remove(id)?.entity?.destroy()
            val room = rec.roomUuid?.let { roomMap[it] } ?: mrukFeature.getCurrentRoom()
            val roomEntity = room?.entity
            val ent = if (roomEntity != null) {
                Entity.create(listOf(Transform(rec.pose), TransformParent(roomEntity)))
            } else {
                Entity.create(listOf(Transform(rec.pose)))
            }
            val runtime = RuntimeAnchor(
                id = id,
                label = rec.label,
                roomUuid = rec.roomUuid,
                entity = ent,
                persist = true,
                persistenceMode = rec.persistenceMode,
                createdAt = rec.createdAt
            )
            anchors[id] = runtime
            loadedArr.put(anchorToJson(runtime))
        }
        return JSONObject().put("anchors", loadedArr)
    }

    fun listAnchors(): JSONObject {
        val arr = JSONArray()
        for (a in anchors.values) {
            arr.put(anchorToJson(a))
        }
        return JSONObject().put("anchors", arr)
    }

    fun eraseAnchor(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val removed = anchors.remove(id)
        removed?.entity?.destroy()

        val saved = store.loadAll()
        val wasPersisted = saved.remove(id) != null
        if (wasPersisted) {
            store.saveAll(saved.values)
        }
        if (removed == null && !wasPersisted) {
            throw NoSuchElementException("Anchor '$id' not found")
        }

        bridge.sendEvent("anchor.erased", JSONObject().put("id", id))
        return JSONObject().put("id", id).put("erased", true)
    }

    fun attachToAnchor(
        params: JSONObject,
        targetResolver: (targetType: String, targetId: String) -> Entity?
    ): JSONObject {
        val targetType = params.optString("targetType", "entity")
        val targetId = params.optString("targetId", "")
        val anchorId = params.optString("anchorId", "")
        val anchor = anchors[anchorId] ?: throw NoSuchElementException("Anchor '$anchorId' not found")
        val target = targetResolver(targetType, targetId)
            ?: throw NoSuchElementException("Target $targetType '$targetId' not found")

        val localPose = if (params.has("localPose")) {
            ProtocolModels.parsePose(params.optJSONObject("localPose"))
        } else {
            Pose()
        }
        target.setComponent(TransformParent(anchor.entity))
        target.setComponent(Transform(localPose))

        return JSONObject().apply {
            put("attached", true)
            put("targetType", targetType)
            put("targetId", targetId)
            put("anchorId", anchorId)
        }
    }

    private fun savePersistedAnchors() {
        val currentMap = store.loadAll()
        for (a in anchors.values) {
            if (!a.persist) continue
            val pose = a.entity.tryGetComponent<Transform>()?.transform ?: Pose()
            currentMap[a.id] = SavedAnchorRecord(
                id = a.id,
                label = a.label,
                roomUuid = a.roomUuid,
                pose = pose,
                persistenceMode = a.persistenceMode,
                createdAt = a.createdAt
            )
        }
        store.saveAll(currentMap.values)
    }

    private fun anchorToJson(a: RuntimeAnchor): JSONObject {
        val pose = a.entity.tryGetComponent<Transform>()?.transform ?: Pose()
        return JSONObject().apply {
            put("id", a.id)
            put("label", a.label)
            put("roomUuid", a.roomUuid ?: JSONObject.NULL)
            put("persist", a.persist)
            put("persistenceMode", a.persistenceMode)
            put("pose", ProtocolModels.poseToJson(pose))
        }
    }

    fun shutdown() {
        proceduralMesh?.destroy()
        proceduralMesh = null
        if (envRaycasterActive) {
            runCatching { mrukFeature.stopEnvironmentRaycaster() }
            envRaycasterActive = false
        }
    }
}

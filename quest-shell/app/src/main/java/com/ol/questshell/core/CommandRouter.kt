package com.ol.questshell.core

import android.util.Log
import com.meta.spatial.core.PerformanceLevel
import com.meta.spatial.core.SpatialInterface
import com.ol.questshell.hardware.DeviceInfoManager
import com.ol.questshell.hardware.HapticsManager
import com.ol.questshell.hardware.PassthroughCameraManager
import com.ol.questshell.hardware.SensorsAndInputManager
import com.ol.questshell.media.AudioEngine
import com.ol.questshell.media.MicStreamer
import com.ol.questshell.physics.PhysicsManager
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import com.ol.questshell.scene.MotionSystem
import com.ol.questshell.scene.PanelManager
import com.ol.questshell.scene.SceneGraphManager
import com.ol.questshell.scene.UniversalGrabSystem
import com.ol.questshell.scene.VideoSurfaceManager
import com.ol.questshell.spatial.RoomAndAnchorManager
import org.json.JSONObject

class CommandRouter(
    private val bridge: BridgeClient,
    private val spatialProvider: () -> SpatialInterface,
    private val envManager: EnvironmentManager,
    private val telemetrySystem: TelemetrySystem,
    private val sceneGraphManager: SceneGraphManager,
    private val motionSystem: MotionSystem,
    private val panelManager: PanelManager,
    private val videoSurfaceManager: VideoSurfaceManager,
    private val roomAndAnchorManager: RoomAndAnchorManager,
    private val physicsManager: PhysicsManager,
    private val audioEngine: AudioEngine,
    private val micStreamer: MicStreamer,
    private val cameraManager: PassthroughCameraManager,
    private val hapticsManager: HapticsManager,
    private val sensorsAndInputManager: SensorsAndInputManager,
    private val deviceInfoManager: DeviceInfoManager,
    private val universalGrabSystem: UniversalGrabSystem,
    private val permissionRequester: (List<String>, (JSONObject) -> Unit) -> Unit,
    private val onSetHomeVisible: ((Boolean, Boolean) -> Unit)? = null,
    private val onSetLocomotion: ((Boolean) -> JSONObject)? = null,
    private val onConfigureIsdk: ((JSONObject) -> JSONObject)? = null
) {
    companion object {
        private const val TAG = "QuestShellRouter"
    }

    fun handle(id: String, action: String, params: JSONObject) {
        try {
            when (action) {
                // --- System ---
                "system.ping" -> replyOk(id, JSONObject().apply {
                    put("ts", System.currentTimeMillis())
                    put("uptimeMs", deviceInfoManager.uptimeMs())
                })
                "system.info" -> replyOk(id, deviceInfoManager.buildInfo())
                "system.requestPermissions" -> {
                    val arr = params.optJSONArray("permissions")
                    val list = mutableListOf<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val p = arr.optString(i, "")
                            if (p.isNotBlank()) list.add(p)
                        }
                    }
                    permissionRequester(list) { result -> replyOk(id, result) }
                }
                "shell.setHomeVisible" -> {
                    val vis = params.optBoolean("visible", true)
                    val recenter = params.optBoolean("recenter", false)
                    onSetHomeVisible?.invoke(vis, recenter)
                    replyOk(id, JSONObject().put("visible", vis))
                }
                "system.setPerformanceLevel" -> {
                    val lvl = when (params.optString("level", "sustained_high").lowercase()) {
                        "low", "sustained_low" -> PerformanceLevel.SUSTAINED_LOW
                        "boost", "boost_hint" -> PerformanceLevel.BOOST_HINT
                        else -> PerformanceLevel.SUSTAINED_HIGH
                    }
                    val ok = spatialProvider().setPerformanceLevel(lvl)
                    replyOk(id, JSONObject().put("level", lvl.name.lowercase()).put("applied", ok))
                }
                "system.setVolume" -> replyOk(id, sensorsAndInputManager.setVolume(params))
                "system.setLocomotion" -> {
                    val enabled = params.optBoolean("enabled", true)
                    replyOk(id, onSetLocomotion?.invoke(enabled) ?: JSONObject().put("available", false))
                }
                "system.configureIsdk" -> replyOk(id, onConfigureIsdk?.invoke(params) ?: JSONObject().put("available", false))
                "grab.configure" -> replyOk(id, universalGrabSystem.configure(params))

                // --- Environment & Lights & Debug ---
                "env.setPassthrough" -> replyOk(id, envManager.setPassthrough(params))
                "env.setDepthOcclusion" -> replyOk(id, envManager.setDepthOcclusion(params))
                "env.setDepthMode" -> replyOk(id, envManager.setDepthMode(params))
                "env.setPassthroughLut" -> replyOk(id, envManager.setPassthroughLut(params))
                "env.setIbl" -> replyOk(id, envManager.setIbl(params))
                "env.setLighting" -> replyOk(id, envManager.setLighting(params))
                "env.setSkybox" -> envManager.setSkybox(params) { res -> replyResult(id, res) }
                "env.setViewOrigin" -> replyOk(id, envManager.setViewOrigin(params))
                "light.create" -> replyOk(id, envManager.createLight(params))
                "light.update" -> replyOk(id, envManager.updateLight(params))
                "light.destroy" -> replyOk(id, envManager.destroyLight(params))
                "light.clearAll" -> {
                    motionSystem.clearLights()
                    replyOk(id, JSONObject().put("clearedLights", envManager.clearAllLights()))
                }
                "light.setMotion" -> replyOk(id, motionSystem.setLightMotion(params))
                "light.clearMotion" -> replyOk(id, motionSystem.clearLightMotion(params.optString("id", "")))
                "motion.setTimeScale" -> replyOk(id, motionSystem.setTimeScale(params.optDouble("scale", 1.0).toFloat()))
                "debug.drawLine" -> replyOk(id, envManager.drawDebugLine(params))

                // --- Telemetry & Input ---
                "telemetry.configure" -> replyOk(id, telemetrySystem.configure(params))
                "input.configure" -> replyOk(id, sensorsAndInputManager.configureInputCapture(params))

                // --- 3D Entities & Procedural Meshes ---
                "entity.spawn" -> sceneGraphManager.spawn(params) { res -> replyResult(id, res) }
                "entity.spawnMesh" -> replyOk(id, sceneGraphManager.spawnMesh(params))
                "entity.update" -> {
                    val res = sceneGraphManager.update(params)
                    if (!params.optBoolean("noReply", false)) {
                        replyOk(id, res)
                    }
                }
                "entity.batchUpdate" -> {
                    val res = sceneGraphManager.batchUpdate(params)
                    if (!params.optBoolean("noReply", false)) {
                        replyOk(id, res)
                    }
                }
                "entity.setMotion" -> replyOk(id, motionSystem.setEntityMotion(params))
                "entity.clearMotion" -> replyOk(id, motionSystem.clearEntityMotion(params.optString("id", "")))
                "entity.animate" -> replyOk(id, sceneGraphManager.animate(params))
                "entity.setNodePose" -> sceneGraphManager.setNodePose(params) { res -> replyResult(id, res) }
                "entity.setNodePoses" -> {
                    val res = sceneGraphManager.setNodePoses(params)
                    if (!params.optBoolean("noReply", false)) {
                        replyOk(id, res)
                    }
                }
                "entity.getNodePoses" -> replyOk(id, sceneGraphManager.getNodePoses(params))
                "entity.listNodes" -> replyOk(id, sceneGraphManager.listNodes(params))
                "entity.destroy" -> replyOk(id, sceneGraphManager.destroy(params))
                "entity.list" -> replyOk(id, sceneGraphManager.list())
                "scene.clear" -> {
                    val keepPanels = params.optBoolean("keepPanels", false)
                    val keepVideos = params.optBoolean("keepVideos", false)
                    val keepLights = params.optBoolean("keepLights", false)
                    val keepRoomMesh = params.optBoolean("keepRoomMesh", true)
                    physicsManager.clearConstraints()
                    motionSystem.clearAll()
                    val clearedEntities = sceneGraphManager.clearAll()
                    val clearedPanels = if (keepPanels) 0 else panelManager.clearAll()
                    val clearedVideos = if (keepVideos) 0 else videoSurfaceManager.clearAll()
                    val clearedLights = if (keepLights) 0 else envManager.clearAllLights()
                    if (!keepRoomMesh) {
                        roomAndAnchorManager.setProceduralMesh(JSONObject().put("enabled", false))
                    }
                    replyOk(id, JSONObject().apply {
                        put("clearedEntities", clearedEntities)
                        put("clearedPanels", clearedPanels)
                        put("clearedVideos", clearedVideos)
                        put("clearedLights", clearedLights)
                    })
                }

                // --- Native Jolt Physics ---
                "physics.configure" -> replyOk(id, physicsManager.configure(params))
                "physics.setBody" -> replyOk(id, physicsManager.setBody(params))
                "physics.removeBody" -> replyOk(id, physicsManager.removeBody(params))
                "physics.addConstraint" -> replyOk(id, physicsManager.addConstraint(params))
                "physics.removeConstraint" -> replyOk(id, physicsManager.removeConstraint(params))
                "physics.clearConstraints" -> replyOk(id, physicsManager.clearConstraints())

                // --- Panels ---
                "panel.create" -> replyOk(id, panelManager.create(params))
                "panel.update" -> replyOk(id, panelManager.update(params))
                "panel.resize" -> replyOk(id, panelManager.resize(params))
                "panel.destroy" -> replyOk(id, panelManager.destroy(params))
                "panel.list" -> replyOk(id, panelManager.list())

                // --- Video ---
                "video.create" -> replyOk(id, videoSurfaceManager.create(params))
                "video.update" -> replyOk(id, videoSurfaceManager.update(params))
                "video.list" -> replyOk(id, videoSurfaceManager.list())
                "video.control" -> replyOk(id, videoSurfaceManager.control(params))
                "video.destroy" -> replyOk(id, videoSurfaceManager.destroy(params))

                // --- Audio, TTS, STT ---
                "audio.play" -> audioEngine.play(params) { res -> replyResult(id, res) }
                "audio.control" -> replyOk(id, audioEngine.control(params))
                "audio.stopAll" -> replyOk(id, audioEngine.stopAll())
                "tts.speak" -> replyOk(id, audioEngine.speak(params))
                "stt.start" -> sensorsAndInputManager.startStt(params) { res -> replyResult(id, res) }
                "stt.stop" -> replyOk(id, sensorsAndInputManager.stopStt())

                // --- Room, Occlusion, Trackers & Anchors ---
                "room.load" -> roomAndAnchorManager.loadRoom(params) { res -> replyResult(id, res) }
                "room.query" -> replyOk(id, roomAndAnchorManager.queryRoom())
                "room.raycast" -> replyOk(id, roomAndAnchorManager.raycast(params))
                "room.requestCapture" -> roomAndAnchorManager.requestCapture { res -> replyResult(id, res) }
                "room.setProceduralMesh" -> replyOk(id, roomAndAnchorManager.setProceduralMesh(params))
                "room.enableEnvironmentRaycaster" -> replyOk(id, roomAndAnchorManager.enableEnvironmentRaycaster(params))
                "room.raycastEnvironment" -> replyOk(id, roomAndAnchorManager.raycastEnvironment(params))
                "room.isPointInRoom" -> replyOk(id, roomAndAnchorManager.isPointInRoom(params))
                "room.exportJson" -> replyOk(id, roomAndAnchorManager.exportJson())
                "room.importJson" -> replyOk(id, roomAndAnchorManager.importJson(params))
                "tracker.configure" -> roomAndAnchorManager.configureTrackers(params) { res -> replyResult(id, res) }
                "tracker.list" -> replyOk(id, roomAndAnchorManager.listTrackedObjects())
                "anchor.create" -> replyOk(id, roomAndAnchorManager.createAnchor(params))
                "anchor.list" -> replyOk(id, roomAndAnchorManager.listAnchors())
                "anchor.loadAll" -> replyOk(id, roomAndAnchorManager.loadAllAnchors())
                "anchor.erase" -> replyOk(id, roomAndAnchorManager.eraseAnchor(params))
                "anchor.attach" -> {
                    val res = roomAndAnchorManager.attachToAnchor(params) { targetType, targetId ->
                        when (targetType.lowercase()) {
                            "entity" -> sceneGraphManager.getEntity(targetId)
                            "panel" -> panelManager.getEntity(targetId)
                            "video" -> videoSurfaceManager.getEntity(targetId)
                            else -> null
                        }
                    }
                    replyOk(id, res)
                }

                // --- Sensors & Body Tracking ---
                "sensors.list" -> replyOk(id, sensorsAndInputManager.listSensors())
                "sensors.start" -> replyOk(id, sensorsAndInputManager.startSensors(params))
                "sensors.stop" -> replyOk(id, sensorsAndInputManager.stopSensors())
                "body.configure" -> replyOk(id, sensorsAndInputManager.configureBodyTracking(params))

                // --- Haptics ---
                "haptics.trigger" -> replyOk(id, hapticsManager.trigger(params))

                // --- Microphone ---
                "mic.start" -> replyOk(id, micStreamer.start(params))
                "mic.stop" -> replyOk(id, micStreamer.stop())

                // --- Camera2 Passthrough ---
                "camera.list" -> replyOk(id, cameraManager.listCameras())
                "camera.snapshot" -> cameraManager.snapshot(params) { res -> replyResult(id, res) }
                "camera.streamStart" -> cameraManager.startStream(params) { res -> replyResult(id, res) }
                "camera.streamStop" -> replyOk(id, cameraManager.stopStream())

                else -> replyError(id, "UNKNOWN_ACTION", "Unsupported command action: $action")
            }
        } catch (e: NoSuchElementException) {
            replyError(id, "NOT_FOUND", e.message ?: "Resource not found")
        } catch (e: SecurityException) {
            replyError(id, "PERMISSION_DENIED", e.message ?: "Missing permission")
        } catch (e: UnsupportedOperationException) {
            replyError(id, "UNSUPPORTED", e.message ?: "Unsupported feature")
        } catch (e: IllegalArgumentException) {
            replyError(id, "INVALID_PARAMS", e.message ?: "Invalid parameters")
        } catch (e: Throwable) {
            if (e is OutOfMemoryError) throw e
            Log.e(TAG, "Error handling $action", e)
            replyError(id, "INTERNAL_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun replyResult(id: String, res: Result<JSONObject>) {
        res.fold(
            onSuccess = { replyOk(id, it) },
            onFailure = { err ->
                val code = when (err) {
                    is SecurityException -> "PERMISSION_DENIED"
                    is NoSuchElementException -> "NOT_FOUND"
                    is UnsupportedOperationException -> "UNSUPPORTED"
                    is IllegalArgumentException -> "INVALID_PARAMS"
                    else -> "INTERNAL_ERROR"
                }
                replyError(id, code, err.message ?: err.javaClass.simpleName)
            }
        )
    }

    private fun replyOk(id: String, data: JSONObject) {
        if (id.isBlank()) return
        bridge.sendText(ProtocolModels.okResponse(id, data))
    }

    private fun replyError(id: String, code: String, message: String) {
        if (id.isBlank()) return
        bridge.sendText(ProtocolModels.errorResponse(id, code, message))
    }
}

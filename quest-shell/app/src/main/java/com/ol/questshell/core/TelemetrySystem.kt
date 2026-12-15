package com.ol.questshell.core

import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Query
import com.meta.spatial.core.SystemBase
import com.meta.spatial.physics.Physics
import com.meta.spatial.toolkit.AvatarBody
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType
import com.meta.spatial.toolkit.Transform
import com.ol.questshell.hardware.SensorsAndInputManager
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import com.ol.questshell.scene.SceneGraphManager
import com.ol.questshell.spatial.RoomAndAnchorManager
import org.json.JSONArray
import org.json.JSONObject

class TelemetrySystem(
    private val bridge: BridgeClient,
    private val sceneGraphProvider: () -> SceneGraphManager?,
    private val roomManagerProvider: () -> RoomAndAnchorManager?,
    private val sensorsProvider: () -> SensorsAndInputManager?
) : SystemBase() {

    @Volatile var rateHz: Int = 20
    @Volatile var includeHead: Boolean = true
    @Volatile var includeControllers: Boolean = true
    @Volatile var includeHands: Boolean = true
    @Volatile var includePhysicsBodies: Boolean = false
    @Volatile var includeTrackers: Boolean = false
    @Volatile var emitInputEvents: Boolean = true

    @Volatile var latestHeadPose: Pose? = null
        private set

    private var lastSentMs: Long = 0L
    private val lastButtonStates = mutableMapOf<Long, Int>()

    fun configure(params: JSONObject): JSONObject {
        if (params.has("rateHz")) rateHz = params.optInt("rateHz", 20).coerceIn(0, 90)
        if (params.has("head")) includeHead = params.optBoolean("head", true)
        if (params.has("controllers")) includeControllers = params.optBoolean("controllers", true)
        if (params.has("hands")) includeHands = params.optBoolean("hands", true)
        if (params.has("physicsBodies")) includePhysicsBodies = params.optBoolean("physicsBodies", false)
        if (params.has("trackers")) includeTrackers = params.optBoolean("trackers", false)
        if (params.has("inputEvents")) emitInputEvents = params.optBoolean("inputEvents", true)
        return JSONObject().apply {
            put("rateHz", rateHz)
            put("head", includeHead)
            put("controllers", includeControllers)
            put("hands", includeHands)
            put("physicsBodies", includePhysicsBodies)
            put("trackers", includeTrackers)
            put("inputEvents", emitInputEvents)
        }
    }

    override fun execute() {
        sensorsProvider()?.pollBodyTrackingTick()

        var headPose: Pose? = null
        var leftHandEntity: Entity? = null
        var rightHandEntity: Entity? = null

        val body = Query.where { has(AvatarBody.id) }.eval().firstOrNull()?.tryGetComponent<AvatarBody>()
        if (body != null) {
            headPose = body.head.tryGetComponent<Transform>()?.transform
            if (headPose != null) latestHeadPose = headPose
            leftHandEntity = body.leftHand
            rightHandEntity = body.rightHand
        }

        val controllers = Query.where { has(Controller.id) }.eval().toList()
        if (emitInputEvents && bridge.isConnected()) {
            for (ent in controllers) {
                val ctrl = ent.tryGetComponent<Controller>() ?: continue
                val prev = lastButtonStates[ent.id]
                if (prev != null && (ctrl.changedButtons != 0 || ctrl.buttonState != prev)) {
                    val handLabel = when (ent.id) {
                        leftHandEntity?.id -> "left"
                        rightHandEntity?.id -> "right"
                        else -> "unknown"
                    }
                    bridge.sendEvent("input.button", JSONObject().apply {
                        put("entityId", ent.id)
                        put("hand", handLabel)
                        put("type", ctrl.type.name)
                        put("buttonState", ctrl.buttonState)
                        put("changedButtons", ctrl.changedButtons)
                        put("isActive", ctrl.isActive)
                    })
                }
                lastButtonStates[ent.id] = ctrl.buttonState
            }
        }

        if (rateHz <= 0 || !bridge.isConnected()) return

        val now = System.currentTimeMillis()
        val intervalMs = (1000L / rateHz.coerceAtLeast(1))
        if (now - lastSentMs < intervalMs) return
        lastSentMs = now

        val frame = JSONObject()
        if (includeHead && headPose != null) {
            frame.put("head", ProtocolModels.poseToJson(headPose))
        }

        if (includeControllers || includeHands) {
            val ctrlJson = JSONObject()
            val handsJson = JSONObject()

            fun serializeHandOrCtrl(entity: Entity?, slotName: String) {
                if (entity == null) return
                val pose = entity.tryGetComponent<Transform>()?.transform
                val ctrl = entity.tryGetComponent<Controller>()
                val entry = JSONObject().apply {
                    if (pose != null) {
                        put("position", ProtocolModels.vector3ToJson(pose.t))
                        put("rotation", JSONArray().apply {
                            put(pose.q.x.toDouble())
                            put(pose.q.y.toDouble())
                            put(pose.q.z.toDouble())
                            put(pose.q.w.toDouble())
                        })
                    }
                    if (ctrl != null) {
                        put("isActive", ctrl.isActive)
                        put("type", ctrl.type.name)
                        put("buttonState", ctrl.buttonState)
                    }
                }
                if (ctrl?.type == ControllerType.HAND) {
                    if (includeHands) handsJson.put(slotName, entry)
                } else {
                    if (includeControllers) ctrlJson.put(slotName, entry)
                }
            }

            serializeHandOrCtrl(leftHandEntity, "left")
            serializeHandOrCtrl(rightHandEntity, "right")

            if (ctrlJson.length() > 0) frame.put("controllers", ctrlJson)
            if (handsJson.length() > 0) frame.put("hands", handsJson)
        }

        if (includePhysicsBodies) {
            val sg = sceneGraphProvider()
            if (sg != null) {
                val pObj = JSONObject()
                for (m in sg.getAllManaged()) {
                    if (m.entity.hasComponent<Physics>()) {
                        val pose = m.entity.tryGetComponent<Transform>()?.transform ?: continue
                        pObj.put(m.id, ProtocolModels.poseToJson(pose))
                    }
                }
                if (pObj.length() > 0) frame.put("physicsBodies", pObj)
            }
        }

        if (includeTrackers) {
            roomManagerProvider()?.listTrackedObjects()?.let { t ->
                frame.put("trackers", t)
            }
        }

        bridge.sendEvent("telemetry.frame", frame, now)
    }
}

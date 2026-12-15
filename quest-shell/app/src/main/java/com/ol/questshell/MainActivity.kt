package com.ol.questshell

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.meta.spatial.core.Entity
import com.meta.spatial.core.PerformanceLevel
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.Vector3
import com.meta.spatial.isdk.IsdkSystem
import com.meta.spatial.mruk.MRUKFeature
import com.meta.spatial.physics.PhysicsFeature
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.MeshCreationSystem
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.vr.LocomotionSystem
import com.meta.spatial.vr.VRFeature
import com.ol.questshell.core.CommandRouter
import com.ol.questshell.core.EnvironmentManager
import com.ol.questshell.core.TelemetrySystem
import com.ol.questshell.hardware.DeviceInfoManager
import com.ol.questshell.hardware.HapticsManager
import com.ol.questshell.hardware.PassthroughCameraManager
import com.ol.questshell.hardware.SensorsAndInputManager
import com.ol.questshell.media.AudioEngine
import com.ol.questshell.media.MicStreamer
import com.ol.questshell.physics.PhysicsManager
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.LanDiscovery
import com.ol.questshell.scene.HomePanelController
import com.ol.questshell.scene.MotionSystem
import com.ol.questshell.scene.PanelManager
import com.ol.questshell.scene.SceneGraphManager
import com.ol.questshell.scene.SurfacePointerSystem
import com.ol.questshell.scene.UniversalGrabSystem
import com.ol.questshell.scene.VideoSurfaceManager
import com.ol.questshell.spatial.RoomAndAnchorManager
import org.json.JSONObject

class MainActivity : AppSystemActivity() {

    companion object {
        private const val TAG = "QuestShell"
        private const val REQ_CODE_PERMS = 4001
    }

    private lateinit var mrukFeature: MRUKFeature
    private var physicsFeature: PhysicsFeature? = null
    private lateinit var lanDiscovery: LanDiscovery
    private lateinit var bridge: BridgeClient
    private lateinit var homePanelController: HomePanelController
    private lateinit var envManager: EnvironmentManager
    private lateinit var telemetrySystem: TelemetrySystem
    private lateinit var sceneGraphManager: SceneGraphManager
    private lateinit var motionSystem: MotionSystem
    private lateinit var panelManager: PanelManager
    private lateinit var videoSurfaceManager: VideoSurfaceManager
    private lateinit var roomAndAnchorManager: RoomAndAnchorManager
    private lateinit var physicsManager: PhysicsManager
    private lateinit var audioEngine: AudioEngine
    private lateinit var micStreamer: MicStreamer
    private lateinit var cameraManager: PassthroughCameraManager
    private lateinit var hapticsManager: HapticsManager
    private lateinit var sensorsAndInputManager: SensorsAndInputManager
    private lateinit var deviceInfoManager: DeviceInfoManager
    private lateinit var commandRouter: CommandRouter
    private lateinit var universalGrabSystem: UniversalGrabSystem
    private lateinit var surfacePointerSystem: SurfacePointerSystem

    private var sceneReady = false
    private var pendingPermCallback: ((JSONObject) -> Unit)? = null

    override fun registerFeatures(): List<SpatialFeature> {
        mrukFeature = MRUKFeature(this, systemManager)
        val pf = PhysicsFeature(spatial = spatial, useGrabbablePhysics = true)
        physicsFeature = pf
        return listOf(
            VRFeature(this),
            mrukFeature,
            pf
        )
    }

    override fun registerPanels(): List<PanelRegistration> {
        ensureManagersPreCreated()
        return homePanelController.createRegistrations() +
            panelManager.createRegistrations() +
            videoSurfaceManager.createRegistrations()
    }

    private fun ensureManagersPreCreated() {
        if (::bridge.isInitialized) return

        val serverHost = intent?.getStringExtra("pc_host")?.takeIf { it.isNotBlank() } ?: "localhost"
        val serverPort = intent?.getIntExtra("pc_port", 8765) ?: 8765

        lanDiscovery = LanDiscovery(
            context = this,
            onHostsChanged = { hosts ->
                if (::bridge.isInitialized) bridge.setDiscoveredHosts(hosts)
                if (::homePanelController.isInitialized && homePanelController.isVisible) {
                    homePanelController.pushState()
                }
            }
        )

        bridge = BridgeClient(
            context = this,
            initialHost = serverHost,
            initialPort = serverPort,
            onCommand = { id, action, params ->
                if (::commandRouter.isInitialized) {
                    commandRouter.handle(id, action, params)
                }
            },
            onConnected = {
                if (sceneReady) {
                    emitReady()
                }
                if (::homePanelController.isInitialized && homePanelController.isVisible) {
                    homePanelController.pushState()
                }
            },
            onDisconnected = {
                if (::micStreamer.isInitialized) micStreamer.stop()
                if (::cameraManager.isInitialized) cameraManager.stopStream()
                if (::sensorsAndInputManager.isInitialized) sensorsAndInputManager.stopSensors()
                if (::homePanelController.isInitialized) {
                    homePanelController.onBridgeDisconnected()
                }
            },
            onStateChanged = { _, _, _ ->
                if (::homePanelController.isInitialized && homePanelController.isVisible) {
                    homePanelController.pushState()
                }
            }
        )
        if (serverHost != "localhost") {
            bridge.connectTo(serverHost, serverPort, persist = true)
        }

        val resolveParent: (String) -> Entity? = { id ->
            sceneGraphManager.getEntity(id)
                ?: panelManager.getEntity(id)
                ?: videoSurfaceManager.getEntity(id)
                ?: roomAndAnchorManager.getAnchorEntity(id)
        }

        homePanelController = HomePanelController(
            context = this,
            bridge = bridge,
            lanDiscovery = lanDiscovery,
            deviceInfoProvider = { if (::deviceInfoManager.isInitialized) deviceInfoManager else null },
            envProvider = { if (::envManager.isInitialized) envManager else null },
            roomProvider = { if (::roomAndAnchorManager.isInitialized) roomAndAnchorManager else null },
            cameraProvider = { if (::cameraManager.isInitialized) cameraManager else null },
            sensorsProvider = { if (::sensorsAndInputManager.isInitialized) sensorsAndInputManager else null },
            telemetryProvider = { if (::telemetrySystem.isInitialized) telemetrySystem else null },
            permissionRequester = { perms, cb ->
                runOnMainThread(Runnable { requestRuntimePermissions(perms, cb) })
            }
        )

        panelManager = PanelManager(bridge, resolveParent) {
            if (::homePanelController.isInitialized) {
                homePanelController.onRemoteWorkspaceActive()
            }
        }
        videoSurfaceManager = VideoSurfaceManager(this, bridge, resolveParent)
        sceneGraphManager = SceneGraphManager(
            bridge = bridge,
            runOnMain = { block -> runOnMainThread(Runnable { block() }) },
            meshCreationSystemProvider = { systemManager.tryFindSystem<MeshCreationSystem>() },
            sceneObjectSystemProvider = { systemManager.tryFindSystem<SceneObjectSystem>() },
            parentEntityResolver = resolveParent
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ensureManagersPreCreated()
        super.onCreate(savedInstanceState)
        requestStartupPermissions()
    }

    override fun onSceneReady() {
        super.onSceneReady()
        Log.i(TAG, "onSceneReady: initializing Quest Universal Shell v2")
        runCatching { spatial.setPerformanceLevel(PerformanceLevel.SUSTAINED_HIGH) }
        runCatching { systemManager.tryFindSystem<IsdkSystem>()?.setScenePointerDistance(12f) }

        envManager = EnvironmentManager(
            scene = scene,
            bridge = bridge,
            runOnMain = { block -> runOnMainThread(Runnable { block() }) },
            meshCreationSystemProvider = { systemManager.tryFindSystem<MeshCreationSystem>() }
        )
        envManager.initDefaults()

        roomAndAnchorManager = RoomAndAnchorManager(
            context = this,
            mrukFeature = mrukFeature,
            bridge = bridge,
            runOnMain = { block -> runOnMainThread(Runnable { block() }) }
        )
        roomAndAnchorManager.enableWorldLocking()

        sensorsAndInputManager = SensorsAndInputManager(
            context = this,
            scene = scene,
            spatialProvider = { spatial },
            bridge = bridge,
            runOnMain = { block -> runOnMainThread(Runnable { block() }) }
        )

        telemetrySystem = TelemetrySystem(
            bridge = bridge,
            sceneGraphProvider = { sceneGraphManager },
            roomManagerProvider = { roomAndAnchorManager },
            sensorsProvider = { sensorsAndInputManager }
        )
        systemManager.registerSystem(telemetrySystem)

        motionSystem = MotionSystem(
            entityResolver = { id ->
                sceneGraphManager.getEntity(id)
                    ?: panelManager.getEntity(id)
                    ?: videoSurfaceManager.getEntity(id)
                    ?: roomAndAnchorManager.getAnchorEntity(id)
            },
            lightPosUpdater = { id, pos -> envManager.setLightPosition(id, pos) },
            headPoseProvider = { telemetrySystem.latestHeadPose },
            sceneObjectResolver = { id -> sceneGraphManager.getSceneObject(id) }
        )
        sceneGraphManager.motionSystem = motionSystem
        panelManager.motionSystem = motionSystem
        videoSurfaceManager.motionSystem = motionSystem
        systemManager.registerSystem(motionSystem)

        physicsManager = PhysicsManager(
            physicsFeatureProvider = { physicsFeature },
            bridge = bridge,
            entityResolver = { id ->
                sceneGraphManager.getEntity(id)
                    ?: panelManager.getEntity(id)
                    ?: videoSurfaceManager.getEntity(id)
            }
        )

        audioEngine = AudioEngine(
            context = this,
            scene = scene,
            bridge = bridge,
            runOnMain = { block -> runOnMainThread(Runnable { block() }) },
            entityResolver = { id -> sceneGraphManager.getEntity(id) ?: roomAndAnchorManager.getAnchorEntity(id) }
        )
        micStreamer = MicStreamer(this, bridge)
        cameraManager = PassthroughCameraManager(this, bridge)
        hapticsManager = HapticsManager { spatial }
        deviceInfoManager = DeviceInfoManager(this, envManager, telemetrySystem)

        universalGrabSystem = UniversalGrabSystem(
            panelProvider = {
                val list = mutableListOf<Triple<String, Entity, Pair<Float, Float>>>()
                if (::panelManager.isInitialized) list.addAll(panelManager.getGrabbablePanels())
                if (::videoSurfaceManager.isInitialized) list.addAll(videoSurfaceManager.getGrabbableVideos())
                if (::homePanelController.isInitialized) {
                    homePanelController.getGrabbablePanel()?.let { list.add(it) }
                }
                list
            },
            entityProvider = {
                if (::sceneGraphManager.isInitialized) sceneGraphManager.getGrabbableEntities() else emptyList()
            },
            motionSystem = motionSystem,
            hapticsTrigger = { handStr, amp, durMs ->
                runCatching {
                    val h = if (handStr == "left") com.meta.spatial.core.Hand.LEFT else com.meta.spatial.core.Hand.RIGHT
                    spatial.applyHapticFeedback(h, amp, durMs * 1_000_000L, 160f)
                }
            }
        )
        systemManager.registerSystem(universalGrabSystem)

        surfacePointerSystem = SurfacePointerSystem(
            videoSurfaceManager = videoSurfaceManager,
            panelManager = panelManager,
            universalGrabSystem = universalGrabSystem,
            hapticsTrigger = { handStr, amp, durMs ->
                runCatching {
                    val h = if (handStr == "left") com.meta.spatial.core.Hand.LEFT else com.meta.spatial.core.Hand.RIGHT
                    spatial.applyHapticFeedback(h, amp, durMs * 1_000_000L, 180f)
                }
            }
        )
        systemManager.registerSystem(surfacePointerSystem)

        commandRouter = CommandRouter(
            bridge = bridge,
            spatialProvider = { spatial },
            envManager = envManager,
            telemetrySystem = telemetrySystem,
            sceneGraphManager = sceneGraphManager,
            motionSystem = motionSystem,
            panelManager = panelManager,
            videoSurfaceManager = videoSurfaceManager,
            roomAndAnchorManager = roomAndAnchorManager,
            physicsManager = physicsManager,
            audioEngine = audioEngine,
            micStreamer = micStreamer,
            cameraManager = cameraManager,
            hapticsManager = hapticsManager,
            sensorsAndInputManager = sensorsAndInputManager,
            deviceInfoManager = deviceInfoManager,
            universalGrabSystem = universalGrabSystem,
            permissionRequester = { perms, cb -> requestRuntimePermissions(perms, cb) },
            onSetHomeVisible = { vis, recenter ->
                if (::homePanelController.isInitialized) {
                    homePanelController.setVisible(vis, recenter)
                }
            },
            onSetLocomotion = { enabled ->
                val loco = systemManager.tryFindSystem<LocomotionSystem>()
                loco?.enableLocomotion(enabled)
                JSONObject()
                    .put("enabled", enabled)
                    .put("available", loco != null)
            },
            onConfigureIsdk = { params ->
                val isdk = systemManager.tryFindSystem<IsdkSystem>()
                if (isdk != null) {
                    if (params.has("active")) isdk.active = params.optBoolean("active", true)
                    if (params.has("pointerDistance")) {
                        isdk.setScenePointerDistance(params.optDouble("pointerDistance", 12.0).toFloat().coerceIn(0.5f, 30f))
                    }
                    if (params.has("transformersEnabled")) isdk.transformersEnabled = params.optBoolean("transformersEnabled", true)
                    if (params.has("debugTools")) isdk.debugToolsEnabled = params.optBoolean("debugTools", false)
                }
                JSONObject().apply {
                    put("available", isdk != null)
                    put("active", isdk?.active ?: false)
                    put("pointerDistance", isdk?.getScenePointerDistance()?.toDouble() ?: 0.0)
                    put("transformersEnabled", isdk?.transformersEnabled ?: false)
                    put("debugTools", isdk?.debugToolsEnabled ?: false)
                }
            }
        )

        sceneReady = true
        lanDiscovery.start()
        homePanelController.spawnIfNeeded()
        bridge.start()
        if (bridge.isConnected()) {
            emitReady()
        }
    }

    override fun onVRReady() {
        super.onVRReady()
        if (::envManager.isInitialized && envManager.passthroughEnabled) {
            scene.enablePassthrough(true)
        }
        emitLifecycle("vr_ready")
    }

    override fun onVRPause() {
        emitLifecycle("vr_pause")
        super.onVRPause()
    }

    override fun onHMDMounted() {
        super.onHMDMounted()
        emitLifecycle("hmd_mounted")
    }

    override fun onHMDUnmounted() {
        super.onHMDUnmounted()
        emitLifecycle("hmd_unmounted")
    }

    override fun onRecenter(isRecenter: Boolean) {
        super.onRecenter(isRecenter)
        if (::bridge.isInitialized && bridge.isConnected()) {
            bridge.sendEvent("system.lifecycle", JSONObject().put("state", "recenter").put("recenter", isRecenter))
        }
    }

    override fun onSessionStateChanged(sessionState: SessionState) {
        super.onSessionStateChanged(sessionState)
        emitLifecycle("session_${sessionState.name.lowercase()}")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::sensorsAndInputManager.isInitialized) {
            sensorsAndInputManager.onKeyInput(
                action = event.action,
                keyCode = event.keyCode,
                unicodeChar = event.unicodeChar,
                deviceName = event.device?.name
            )
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (::sensorsAndInputManager.isInitialized && sensorsAndInputManager.captureKeyboardAndGamepad) {
            sensorsAndInputManager.onGamepadMotion(
                lx = event.getAxisValue(MotionEvent.AXIS_X),
                ly = event.getAxisValue(MotionEvent.AXIS_Y),
                rx = event.getAxisValue(MotionEvent.AXIS_Z),
                ry = event.getAxisValue(MotionEvent.AXIS_RZ),
                lt = event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                rt = event.getAxisValue(MotionEvent.AXIS_RTRIGGER)
            )
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun emitLifecycle(state: String) {
        if (::bridge.isInitialized && bridge.isConnected()) {
            bridge.sendEvent("system.lifecycle", JSONObject().put("state", state))
        }
    }

    private fun emitReady() {
        if (!::deviceInfoManager.isInitialized) return
        bridge.sendEvent("system.ready", deviceInfoManager.buildInfo())
    }

    private fun requestStartupPermissions() {
        val wanted = listOf(
            "com.oculus.permission.USE_SCENE",
            Manifest.permission.RECORD_AUDIO
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, wanted.toTypedArray(), REQ_CODE_PERMS)
        }
    }

    private fun requestRuntimePermissions(perms: List<String>, callback: (JSONObject) -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            callback(JSONObject().put("permissions", deviceInfoManager.permissionsStatus()))
            return
        }
        pendingPermCallback = callback
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_CODE_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CODE_PERMS) {
            pendingPermCallback?.let { cb ->
                pendingPermCallback = null
                if (::deviceInfoManager.isInitialized) {
                    cb(JSONObject().put("permissions", deviceInfoManager.permissionsStatus()))
                }
            }
        }
    }

    override fun onSpatialShutdown() {
        if (::micStreamer.isInitialized) micStreamer.stop()
        if (::cameraManager.isInitialized) cameraManager.shutdown()
        if (::sensorsAndInputManager.isInitialized) sensorsAndInputManager.shutdown()
        if (::audioEngine.isInitialized) audioEngine.shutdown()
        if (::videoSurfaceManager.isInitialized) videoSurfaceManager.clearAll()
        if (::roomAndAnchorManager.isInitialized) roomAndAnchorManager.shutdown()
        if (::sceneGraphManager.isInitialized) sceneGraphManager.shutdown()
        if (::envManager.isInitialized) envManager.shutdown()
        if (::homePanelController.isInitialized) homePanelController.shutdown()
        if (::lanDiscovery.isInitialized) lanDiscovery.stop()
        if (::bridge.isInitialized) bridge.stop()
        super.onSpatialShutdown()
    }
}

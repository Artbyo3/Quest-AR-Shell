package com.ol.questshell.scene

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.isdk.IsdkPanelDimensions
import com.meta.spatial.toolkit.DpPerMeterDisplayOptions
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.ViewPanelRegistration
import com.meta.spatial.toolkit.Visible
import com.ol.questshell.R
import com.ol.questshell.core.EnvironmentManager
import com.ol.questshell.core.TelemetrySystem
import com.ol.questshell.hardware.DeviceInfoManager
import com.ol.questshell.hardware.PassthroughCameraManager
import com.ol.questshell.hardware.SensorsAndInputManager
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.LanDiscovery
import com.ol.questshell.spatial.RoomAndAnchorManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Built-in standalone Spatial Panel controller so the headset always opens to a
 * functional Wi-Fi/USB pairing & live sensor diagnostics UI without requiring a PC.
 */
class HomePanelController(
    private val context: Context,
    private val bridge: BridgeClient,
    private val lanDiscovery: LanDiscovery,
    private val deviceInfoProvider: () -> DeviceInfoManager?,
    private val envProvider: () -> EnvironmentManager?,
    private val roomProvider: () -> RoomAndAnchorManager?,
    private val cameraProvider: () -> PassthroughCameraManager?,
    private val sensorsProvider: () -> SensorsAndInputManager?,
    private val telemetryProvider: () -> TelemetrySystem?,
    private val permissionRequester: (List<String>, (JSONObject) -> Unit) -> Unit
) {
    companion object {
        private const val TAG = "HomePanelController"
        private const val PANEL_WIDTH = 0.88f
        private const val PANEL_HEIGHT = 0.56f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var panelEntity: Entity? = null
    private var webView: WebView? = null
    @Volatile var isVisible: Boolean = true
        private set
    private var hasAutoSeatedWithHead = false
    private var lastStatusText: String = "Grab edges to move or resize. Ready to pair."

    private val micTestRunning = AtomicBoolean(false)
    @Volatile private var micLevel: Float = 0f
    private var micThread: Thread? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (isVisible && panelEntity != null) {
                tryInitialHeadReseatIfVisible()
                pushState()
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    fun createRegistrations(): List<PanelRegistration> {
        return listOf(
            ViewPanelRegistration(
                registrationId = R.id.shell_home_panel,
                dynamicViewCreator = { _, ctx -> createWebView(ctx) },
                settingsCreator = { _ ->
                    UIPanelSettings(
                        shape = QuadShapeOptions(width = PANEL_WIDTH, height = PANEL_HEIGHT),
                        display = DpPerMeterDisplayOptions(dpPerMeter = 1000f, resolutionScale = 1.25f)
                    )
                },
                panelSetupWithRootView = { view, _, _ ->
                    webView = view as? WebView
                    pushState()
                }
            )
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(ctx: Context): View {
        return WebView(ctx).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(object {
                @JavascriptInterface
                fun action(raw: String) {
                    mainHandler.post { handleUiAction(raw) }
                }
            }, "ShellHome")
            loadUrl("file:///android_asset/home.html")
        }
    }

    fun spawnIfNeeded() {
        if (panelEntity != null) return
        val pose = computeFrontPose()
        panelEntity = Entity.create(
            listOf(
                Panel(R.id.shell_home_panel, MeshCollision.LineTest),
                Transform(pose),
                Scale(Vector3(1f, 1f, 1f)),
                Visible(isVisible),
                IsdkPanelDimensions(Vector2(PANEL_WIDTH, PANEL_HEIGHT))
            )
        )
        Log.i(TAG, "Spawned standalone Home Panel")
        if (isVisible) {
            mainHandler.removeCallbacks(ticker)
            mainHandler.postDelayed(ticker, 500L)
        }
    }

    fun tryInitialHeadReseatIfVisible() {
        if (hasAutoSeatedWithHead || !isVisible) return
        val hp = telemetryProvider()?.latestHeadPose ?: return
        val isOrigin = hypot(hp.t.x.toDouble(), hp.t.z.toDouble()) < 0.001 && abs(hp.t.y.toDouble()) < 0.05
        if (isOrigin) return
        hasAutoSeatedWithHead = true
        panelEntity?.setComponent(Transform(computeFrontPose()))
    }

    fun setVisible(visible: Boolean, recenter: Boolean = false) {
        isVisible = visible
        if (!visible) {
            stopMicTest()
        } else {
            spawnIfNeeded()
            if (recenter) {
                panelEntity?.setComponent(Transform(computeFrontPose()))
            }
        }
        panelEntity?.setComponent(Visible(visible))
        mainHandler.removeCallbacks(ticker)
        if (visible) {
            pushState()
            mainHandler.postDelayed(ticker, 500L)
        }
    }

    fun onRemoteWorkspaceActive() {
        if (isVisible) {
            setVisible(false)
        }
    }

    fun onBridgeDisconnected() {
        if (!isVisible) {
            setVisible(true, recenter = true)
        } else {
            pushState()
        }
    }

    fun pushState() {
        val wv = webView ?: return
        val info = deviceInfoProvider()?.buildInfo() ?: JSONObject()
        val room = roomProvider()?.queryRoom()
        val anchors = roomProvider()?.listAnchors()?.optJSONArray("anchors")?.length() ?: 0
        val roomAnchors = room?.optJSONArray("anchors")?.length() ?: 0
        val camList = runCatching { cameraProvider()?.listCameras()?.optJSONArray("cameras")?.length() ?: 0 }.getOrDefault(0)
        val sensorCount = runCatching { sensorsProvider()?.listSensors()?.optJSONArray("sensors")?.length() ?: 0 }.getOrDefault(0)

        val headPose = telemetryProvider()?.latestHeadPose
        val headStr = if (headPose != null) {
            "%.2f, %.2f, %.2f".format(headPose.t.x, headPose.t.y, headPose.t.z)
        } else {
            "initializing"
        }

        val hostsArr = JSONArray()
        for (h in lanDiscovery.getHosts()) {
            hostsArr.put(JSONObject().apply {
                put("host", h.host)
                put("port", h.port)
                put("name", h.name)
                put("version", h.version)
            })
        }

        val payload = JSONObject().apply {
            put("connectionState", bridge.connectionState)
            put("activeHost", bridge.currentHost)
            put("activePort", bridge.currentPort)
            put("savedHost", bridge.getSavedEndpoint()?.first ?: "")
            put("model", info.optString("model", "Meta Quest 3"))
            put("questIp", info.optString("ipAddress", "Offline"))
            put("batteryLevel", info.optInt("batteryLevel", -1))
            put("passthrough", envProvider()?.passthroughEnabled ?: true)
            put("depthOcclusion", envProvider()?.depthOcclusionEnabled ?: false)
            put("roomAnchors", roomAnchors)
            put("savedAnchors", anchors)
            put("micTestOn", micTestRunning.get())
            put("micLevel", micLevel.toDouble())
            put("cameraCount", camList)
            put("sensorCount", sensorCount)
            put("headSummary", headStr)
            put("permissions", info.optJSONObject("permissions") ?: JSONObject())
            put("discoveredHosts", hostsArr)
            put("status", lastStatusText)
        }
        wv.evaluateJavascript("window.onHomeState && window.onHomeState($payload)", null)
    }

    private fun handleUiAction(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (obj.optString("action")) {
            "refresh" -> pushState()
            "scanLan" -> {
                lanDiscovery.probeNow()
                lastStatusText = "Sent Wi-Fi broadcast probe on UDP 8766..."
                pushState()
            }
            "connect" -> {
                val host = obj.optString("host", "").trim()
                val port = obj.optInt("port", 8765)
                if (host.isBlank()) {
                    lastStatusText = "Enter a valid PC IP address first."
                } else {
                    lastStatusText = "Connecting to $host:$port..."
                    bridge.connectTo(host, port, persist = true)
                }
                pushState()
            }
            "connectUsb" -> {
                lastStatusText = "Trying USB ADB localhost:8765..."
                bridge.connectTo("localhost", 8765, persist = false)
                pushState()
            }
            "disconnect" -> {
                bridge.disconnect()
                lastStatusText = "Disconnected from PC."
                pushState()
            }
            "hide" -> setVisible(false)
            "togglePassthrough" -> {
                val next = !(envProvider()?.passthroughEnabled ?: true)
                envProvider()?.setPassthrough(JSONObject().put("enabled", next))
                lastStatusText = "Passthrough ${if (next) "ON" else "OFF"}"
                pushState()
            }
            "toggleDepth" -> {
                val next = !(envProvider()?.depthOcclusionEnabled ?: false)
                envProvider()?.setDepthOcclusion(JSONObject().put("enabled", next))
                lastStatusText = "Depth Occlusion ${if (next) "ON" else "OFF"}"
                pushState()
            }
            "loadRoom" -> {
                lastStatusText = "Loading MRUK Room mesh..."
                pushState()
                roomProvider()?.loadRoom(JSONObject().put("requestCaptureIfMissing", false)) { res ->
                    lastStatusText = res.fold(
                        onSuccess = { data ->
                            roomProvider()?.setProceduralMesh(JSONObject().put("enabled", true).put("mode", "occlusion").put("physics", true))
                            val count = data.optJSONArray("anchors")?.length() ?: 0
                            "Loaded room scene ($count surfaces)."
                        },
                        onFailure = { err -> "Room load: ${err.message}" }
                    )
                    pushState()
                }
            }
            "dropTestAnchor" -> {
                val pose = computeFrontPose(dist = 0.85f)
                runCatching {
                    val created = roomProvider()?.createAnchor(
                        JSONObject().put("label", "home-test").put("persist", true).put("pose", JSONObject().apply {
                            put("position", JSONArray(listOf(pose.t.x, pose.t.y, pose.t.z)))
                            put("rotation", JSONArray(listOf(pose.q.x, pose.q.y, pose.q.z, pose.q.w)))
                        })
                    )
                    lastStatusText = "Saved local room anchor ${created?.optString("id") ?: "ok"}."
                }.onFailure {
                    lastStatusText = "Anchor error: ${it.message}"
                }
                pushState()
            }
            "toggleMicTest" -> {
                if (micTestRunning.get()) stopMicTest() else startMicTest()
                pushState()
            }
            "testCamera" -> {
                val cams = runCatching { cameraProvider()?.listCameras() }.getOrNull()
                val okPerm = cams?.optBoolean("permissionGranted", false) ?: false
                val count = cams?.optJSONArray("cameras")?.length() ?: 0
                if (!okPerm) {
                    permissionRequester(listOf(PassthroughCameraManager.PERMISSION_HEADSET_CAMERA)) {
                        lastStatusText = "Updated headset camera permission."
                        pushState()
                    }
                } else {
                    lastStatusText = "Camera2 ready ($count cameras accessible)."
                    pushState()
                }
            }
            "requestAllPerms" -> {
                permissionRequester(
                    listOf(
                        Manifest.permission.RECORD_AUDIO,
                        "com.oculus.permission.USE_SCENE",
                        "com.oculus.permission.USE_ANCHOR_API",
                        "com.oculus.permission.HAND_TRACKING",
                        "horizonos.permission.HAND_TRACKING",
                        PassthroughCameraManager.PERMISSION_HEADSET_CAMERA,
                        "com.oculus.permission.BODY_TRACKING",
                        "com.oculus.permission.EYE_TRACKING",
                        "com.oculus.permission.FACE_TRACKING",
                        "com.oculus.permission.TRACKED_KEYBOARD"
                    )
                ) {
                    lastStatusText = "Permissions check updated."
                    pushState()
                }
            }
        }
    }

    private fun startMicTest() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionRequester(listOf(Manifest.permission.RECORD_AUDIO)) {
                lastStatusText = "Grant microphone permission to test audio."
                pushState()
            }
            return
        }
        if (!micTestRunning.compareAndSet(false, true)) return
        lastStatusText = "Mic loop meter active (local test only)..."
        micThread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(2048)
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    val buf = ShortArray(minBuf / 2)
                    while (micTestRunning.get()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n > 0) {
                            var sumSq = 0.0
                            for (i in 0 until n) {
                                val s = buf[i] / 32768.0
                                sumSq += s * s
                            }
                            val rms = sqrt(sumSq / n).toFloat()
                            micLevel = (rms * 4.5f).coerceIn(0f, 1f)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Local mic test error: ${e.message}")
            } finally {
                micLevel = 0f
                micTestRunning.set(false)
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
            }
        }, "HomePanel-MicTest").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopMicTest() {
        micTestRunning.set(false)
        micLevel = 0f
        micThread = null
    }

    private fun computeFrontPose(dist: Float = 0.95f): Pose {
        val hp = telemetryProvider()?.latestHeadPose
        if (hp == null || (hypot(hp.t.x.toDouble(), hp.t.z.toDouble()) < 0.001 && abs(hp.t.y.toDouble()) < 0.05)) {
            return Pose(Vector3(0f, 1.35f, dist), Quaternion(1f, 0f, 0f, 0f))
        }
        val qx = hp.q.x
        val qy = hp.q.y
        val qz = hp.q.z
        val qw = hp.q.w
        val fx = 2f * (qx * qz + qw * qy)
        val fz = 1f - 2f * (qx * qx + qy * qy)
        val len = hypot(fx.toDouble(), fz.toDouble()).toFloat().coerceAtLeast(1e-4f)
        val nx = fx / len
        val nz = fz / len
        val yaw = atan2(nx.toDouble(), nz.toDouble()).toFloat()
        val half = yaw * 0.5f
        return Pose(
            Vector3(hp.t.x + nx * dist, (hp.t.y - 0.06f).coerceAtLeast(0.75f), hp.t.z + nz * dist),
            Quaternion(cos(half), 0f, sin(half), 0f)
        )
    }

    fun getGrabbablePanel(): Triple<String, Entity, Pair<Float, Float>>? {
        val ent = panelEntity ?: return null
        if (!isVisible) return null
        return Triple("__shell_home", ent, PANEL_WIDTH to PANEL_HEIGHT)
    }

    fun shutdown() {
        stopMicTest()
        mainHandler.removeCallbacks(ticker)
        panelEntity?.destroy()
        panelEntity = null
        webView = null
    }
}

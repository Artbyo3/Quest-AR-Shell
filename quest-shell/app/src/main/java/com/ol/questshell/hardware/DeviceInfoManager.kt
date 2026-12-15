package com.ol.questshell.hardware

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.ol.questshell.core.EnvironmentManager
import com.ol.questshell.core.TelemetrySystem
import com.ol.questshell.protocol.ProtocolModels
import com.ol.questshell.scene.VideoSurfaceManager
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

class DeviceInfoManager(
    private val context: Context,
    private val envManager: EnvironmentManager,
    private val telemetrySystem: TelemetrySystem
) {
    private val startTimeMs = System.currentTimeMillis()

    private val trackedPermissions = listOf(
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

    fun uptimeMs(): Long = System.currentTimeMillis() - startTimeMs

    fun permissionsStatus(): JSONObject {
        val obj = JSONObject()
        for (p in trackedPermissions) {
            val granted = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
            obj.put(p, granted)
        }
        return obj
    }

    fun capabilitiesManifest(): JSONObject {
        return JSONObject().apply {
            put("protocolVersion", ProtocolModels.PROTOCOL_VERSION)
            put("shellVersion", "2.2.0")
            put("lanDiscovery", true)
            put("nodePoseInterpolation", true)
            put("standaloneHomePanel", true)
            put("passthrough", true)
            put("passthroughLut", true)
            put("environmentDepth", true)
            put("depthOcclusion", true)
            put("mrukRoom", true)
            put("mrukOcclusionMesh", true)
            put("mrukEnvironmentRaycaster", true)
            put("qrAndKeyboardTrackers", true)
            put("persistentAnchors", true)
            put("vrSkybox", true)
            put("dynamicLights", true)
            put("iblEnvironment", true)
            put("glbRuntime", true)
            put("gltfNodePosing", true)
            put("triangleMeshStreaming", true)
            put("primitives", true)
            put("entityPointerEvents", true)
            put("joltPhysics", true)
            put("physicsConstraints", true)
            put("webviewPanels", true)
            put("curvedPanels", true)
            put("videoPanels", true)
            put("nativeH264Surface", true)
            put("nativeSurfacePointer", true)
            put("videoSlots", VideoSurfaceManager.SLOT_IDS.size)
            put("stereoVideo", true)
            put("spatialAudio", true)
            put("tts", true)
            put("stt", true)
            put("haptics", true)
            put("micPcmStream", true)
            put("camera2Snapshot", true)
            put("imuSensors", true)
            put("bodyTracking", true)
            put("gamepadAndKeyboardInput", true)
            put("headControllerHandTelemetry", true)
            put("locomotion", true)
            put("isdkConfiguration", true)
            put("panelGrabModes", true)
            put("universalGrabConfig", true)
        }
    }

    fun getLocalIpAddress(): String? {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress
        }.getOrNull()
    }

    fun buildInfo(): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        return JSONObject().apply {
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("device", Build.DEVICE)
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("display", Build.DISPLAY)
            put("ipAddress", getLocalIpAddress() ?: JSONObject.NULL)
            put("uptimeMs", uptimeMs())
            put("batteryLevel", pct)
            put("passthroughEnabled", envManager.passthroughEnabled)
            put("depthOcclusionEnabled", envManager.depthOcclusionEnabled)
            put("depthMode", envManager.depthMode)
            put("permissions", permissionsStatus())
            put("capabilities", capabilitiesManifest())
            telemetrySystem.latestHeadPose?.let { pose ->
                val isOrigin = kotlin.math.hypot(pose.t.x.toDouble(), pose.t.z.toDouble()) < 0.001 &&
                    kotlin.math.abs(pose.t.y.toDouble()) < 0.05
                if (!isOrigin) {
                    put("headPose", ProtocolModels.poseToJson(pose))
                }
            }
        }
    }
}

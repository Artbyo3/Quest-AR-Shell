package com.ol.questshell.hardware

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialInterface
import com.meta.spatial.runtime.BodyTrackingFidelity
import com.meta.spatial.runtime.ControllerPose
import com.meta.spatial.runtime.JointSet
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SkeletonJoint
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class SensorsAndInputManager(
    private val context: Context,
    private val scene: Scene,
    private val spatialProvider: () -> SpatialInterface,
    private val bridge: BridgeClient,
    private val runOnMain: (() -> Unit) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val activeSensors = ConcurrentHashMap<Int, Long>()
    private var sensorIntervalMs = 50L

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile var sttActive = false
        private set

    @Volatile var bodyTrackingEnabled = false
        private set
    @Volatile var bodyTrackingRateHz = 20
        private set
    private var lastBodySentMs = 0L

    @Volatile var captureKeyboardAndGamepad = false
        private set

    fun listSensors(): JSONObject {
        val arr = JSONArray()
        for (s in sensorManager.getSensorList(Sensor.TYPE_ALL)) {
            arr.put(JSONObject().apply {
                put("type", s.type)
                put("stringType", s.stringType)
                put("name", s.name)
                put("vendor", s.vendor)
                put("maxRange", s.maximumRange.toDouble())
            })
        }
        return JSONObject().put("sensors", arr)
    }

    fun startSensors(params: JSONObject): JSONObject {
        val typesArr = params.optJSONArray("types")
        val rateHz = params.optInt("rateHz", 20).coerceIn(1, 100)
        sensorIntervalMs = 1000L / rateHz
        val delay = when {
            rateHz >= 50 -> SensorManager.SENSOR_DELAY_GAME
            rateHz >= 20 -> SensorManager.SENSOR_DELAY_UI
            else -> SensorManager.SENSOR_DELAY_NORMAL
        }

        val wantedTypes = mutableListOf<Int>()
        if (typesArr != null && typesArr.length() > 0) {
            for (i in 0 until typesArr.length()) {
                val raw = typesArr.opt(i)
                val t = when (raw) {
                    is Number -> raw.toInt()
                    is String -> sensorNameToType(raw)
                    else -> -1
                }
                if (t > 0) wantedTypes.add(t)
            }
        } else {
            wantedTypes.addAll(listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ROTATION_VECTOR))
        }

        val started = JSONArray()
        for (t in wantedTypes) {
            val s = sensorManager.getDefaultSensor(t) ?: continue
            sensorManager.unregisterListener(this, s)
            if (sensorManager.registerListener(this, s, delay)) {
                activeSensors[t] = 0L
                started.put(s.stringType)
            }
        }
        return JSONObject().put("started", started).put("rateHz", rateHz)
    }

    fun stopSensors(): JSONObject {
        sensorManager.unregisterListener(this)
        activeSensors.clear()
        return JSONObject().put("stopped", true)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (!bridge.isConnected()) return
        val now = System.currentTimeMillis()
        val last = activeSensors[event.sensor.type] ?: 0L
        if (now - last < sensorIntervalMs) return
        activeSensors[event.sensor.type] = now

        val vals = JSONArray()
        for (v in event.values) vals.put(v.toDouble())
        bridge.sendEvent("sensors.data", JSONObject().apply {
            put("type", event.sensor.type)
            put("name", event.sensor.stringType)
            put("values", vals)
        }, now)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun sensorNameToType(name: String): Int = when (name.lowercase()) {
        "accelerometer", "accel" -> Sensor.TYPE_ACCELEROMETER
        "gyroscope", "gyro" -> Sensor.TYPE_GYROSCOPE
        "rotation_vector", "rotation" -> Sensor.TYPE_ROTATION_VECTOR
        "linear_acceleration", "linear_accel" -> Sensor.TYPE_LINEAR_ACCELERATION
        "gravity" -> Sensor.TYPE_GRAVITY
        "magnetic_field", "mag" -> Sensor.TYPE_MAGNETIC_FIELD
        "light" -> Sensor.TYPE_LIGHT
        else -> -1
    }

    // --- Body Tracking (dormant until enabled) ---
    fun configureBodyTracking(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", false)
        if (!enabled) {
            bodyTrackingEnabled = false
            runCatching { scene.releaseBodyTrackingBuffers() }
            return JSONObject().put("enabled", false)
        }
        val jointSet = if (params.optString("jointSet", "default").lowercase() == "full_body") {
            JointSet.FULL_BODY
        } else {
            JointSet.DEFAULT
        }
        val fidelity = if (params.optString("fidelity", "high").lowercase() == "low") {
            BodyTrackingFidelity.LOW
        } else {
            BodyTrackingFidelity.HIGH
        }
        bodyTrackingRateHz = params.optInt("rateHz", 20).coerceIn(1, 72)
        scene.setBodyTrackingJointSet(jointSet)
        scene.setBodyTrackingFidelity(fidelity)
        bodyTrackingEnabled = true
        return JSONObject().apply {
            put("enabled", true)
            put("jointSet", jointSet.name.lowercase())
            put("fidelity", fidelity.name.lowercase())
            put("jointCount", runCatching { scene.getBodyJointCount() }.getOrDefault(0))
        }
    }

    fun pollBodyTrackingTick() {
        if (!bodyTrackingEnabled || !bridge.isConnected()) return
        val now = System.currentTimeMillis()
        if (now - lastBodySentMs < (1000L / bodyTrackingRateHz.coerceAtLeast(1))) return
        lastBodySentMs = now

        val controllers = mutableListOf<ControllerPose>()
        val joints = mutableListOf<SkeletonJoint>()
        val updated = runCatching {
            scene.updateBodyTrackingBuffersAtTime(controllers, joints, System.nanoTime())
        }.getOrDefault(false)
        if (!updated || joints.isEmpty()) return

        val jArr = JSONArray()
        for (j in joints) {
            jArr.put(JSONObject().apply {
                put("idx", j.jointIndex)
                put("parent", j.parentJointIndex)
                put("pose", ProtocolModels.poseToJson(j.pose))
            })
        }
        bridge.sendEvent("body.frame", JSONObject().put("joints", jArr), now)
    }

    // --- On-Device Speech-to-Text (dormant until started) ---
    fun startStt(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val lang = params.optString("language", Locale.getDefault().toLanguageTag())
        val partial = params.optBoolean("partialResults", true)
        runOnMain {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onDone(Result.failure(UnsupportedOperationException("SpeechRecognizer service not available on this device")))
                return@runOnMain
            }
            try {
                speechRecognizer?.destroy()
                val sr = SpeechRecognizer.createSpeechRecognizer(context)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(p: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        sttActive = false
                        bridge.sendEvent("stt.error", JSONObject().put("code", error))
                    }
                    override fun onResults(results: Bundle?) {
                        sttActive = false
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                        bridge.sendEvent("stt.result", JSONObject().put("matches", JSONArray(list)))
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                        if (list.isNotEmpty()) {
                            bridge.sendEvent("stt.partial", JSONObject().put("matches", JSONArray(list)))
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partial)
                }
                speechRecognizer = sr
                sttActive = true
                sr.startListening(intent)
                onDone(Result.success(JSONObject().put("listening", true).put("language", lang)))
            } catch (e: Exception) {
                sttActive = false
                onDone(Result.failure(e))
            }
        }
    }

    fun stopStt(): JSONObject {
        sttActive = false
        runOnMain {
            runCatching { speechRecognizer?.stopListening() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
        }
        return JSONObject().put("listening", false)
    }

    fun configureInputCapture(params: JSONObject): JSONObject {
        captureKeyboardAndGamepad = params.optBoolean("captureKeysAndGamepad", false)
        return JSONObject().put("captureKeysAndGamepad", captureKeyboardAndGamepad)
    }

    fun onKeyInput(action: Int, keyCode: Int, unicodeChar: Int, deviceName: String?) {
        if (!captureKeyboardAndGamepad || !bridge.isConnected()) return
        bridge.sendEvent("input.key", JSONObject().apply {
            put("action", if (action == 0) "down" else "up")
            put("keyCode", keyCode)
            put("char", if (unicodeChar > 0) unicodeChar.toChar().toString() else "")
            put("device", deviceName ?: "")
        })
    }

    fun onGamepadMotion(lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float) {
        if (!captureKeyboardAndGamepad || !bridge.isConnected()) return
        if (abs(lx) < 0.05f && abs(ly) < 0.05f && abs(rx) < 0.05f && abs(ry) < 0.05f && lt < 0.02f && rt < 0.02f) return
        bridge.sendEvent("input.gamepad", JSONObject().apply {
            put("lx", lx.toDouble()); put("ly", ly.toDouble())
            put("rx", rx.toDouble()); put("ry", ry.toDouble())
            put("lt", lt.toDouble()); put("rt", rt.toDouble())
        })
    }

    fun setVolume(params: JSONObject): JSONObject {
        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val level = params.optDouble("volume", 0.7).coerceIn(0.0, 1.0)
        val target = (level * maxVol).toInt().coerceIn(0, maxVol)
        audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        return JSONObject().put("volume", target.toDouble() / maxVol.coerceAtLeast(1))
    }

    fun shutdown() {
        stopSensors()
        stopStt()
        if (bodyTrackingEnabled) {
            bodyTrackingEnabled = false
            runCatching { scene.releaseBodyTrackingBuffers() }
        }
    }
}

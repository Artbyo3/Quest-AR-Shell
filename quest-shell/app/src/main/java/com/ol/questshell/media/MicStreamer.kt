package com.ol.questshell.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class MicStreamer(
    private val context: Context,
    private val bridge: BridgeClient
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    fun start(params: JSONObject): JSONObject {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }

        if (running.get()) {
            return JSONObject().put("streaming", true).put("alreadyRunning", true)
        }

        val sampleRate = params.optInt("sampleRate", 16000).coerceIn(8000, 48000)
        val chunkMs = params.optInt("chunkMs", 40).coerceIn(10, 200)
        val vadThreshold = params.optDouble("vadThreshold", 0.025)

        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        val chunkBytes = (sampleRate * chunkMs / 1000) * 2
        val bufferSize = maxOf(minBuf, chunkBytes * 2)

        @Suppress("MissingPermission")
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            encoding,
            bufferSize
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("AudioRecord failed to initialize")
        }

        audioRecord = recorder
        running.set(true)
        recorder.startRecording()

        workerThread = Thread({
            val buf = ByteArray(chunkBytes)
            var speaking = false
            while (running.get()) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    bridge.sendBinary(ProtocolModels.STREAM_MIC_PCM, buf, read)
                    val rms = computeRmsPcm16(buf, read)
                    val nowSpeaking = rms >= vadThreshold
                    if (nowSpeaking != speaking) {
                        speaking = nowSpeaking
                        bridge.sendEvent("mic.vad", JSONObject().apply {
                            put("speaking", speaking)
                            put("rms", rms)
                        })
                    }
                }
            }
        }, "QuestMicStreamer").apply { start() }

        return JSONObject().apply {
            put("streaming", true)
            put("sampleRate", sampleRate)
            put("chunkMs", chunkMs)
        }
    }

    fun stop(): JSONObject {
        running.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        workerThread = null
        return JSONObject().put("streaming", false)
    }

    private fun computeRmsPcm16(buf: ByteArray, len: Int): Double {
        var sumSq = 0.0
        val samples = len / 2
        if (samples == 0) return 0.0
        var i = 0
        while (i + 1 < len) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / samples)
    }
}

package com.ol.questshell.scene

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Dedicated TCP_NODELAY WebSocket + low-latency hardware MediaCodec H.264 decoder
 * rendering directly onto a Meta Spatial SDK OpenXR VideoSurfacePanelRegistration Surface.
 */
class NativeH264StreamDecoder(
    val id: String,
    val wsUrl: String,
    private val surface: Surface,
    val monitorIndex: Int = 0,
    val targetWidth: Int = 1920,
    val targetHeight: Int = 1080,
    val targetFps: Int = 90,
    val bitrateMbps: Int = 14,
    private val onState: (state: String, detail: JSONObject) -> Unit
) {
    companion object {
        private const val TAG = "NativeH264"
        private const val PKT_AVCC_CONFIG: Int = 0x13
        private const val PKT_H264_FRAME: Int = 0x12
        private val ANNEX_B_START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }

    private data class PendingFrame(
        val data: ByteArray,
        val isKey: Boolean,
        val ptsUs: Long
    )

    private class LowLatencySocketFactory : SocketFactory() {
        private val delegate = getDefault()

        private fun tune(sock: Socket): Socket {
            runCatching {
                sock.tcpNoDelay = true
                sock.receiveBufferSize = 512 * 1024
                sock.trafficClass = 0x10
            }
            return sock
        }

        override fun createSocket(): Socket = tune(delegate.createSocket())
        override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(address, port, localAddress, localPort))
    }

    private val client = OkHttpClient.Builder()
        .socketFactory(LowLatencySocketFactory())
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val codecThread = HandlerThread("NativeH264-$id", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(codecThread.looper)

    @Volatile private var stopped = false
    @Volatile private var webSocket: WebSocket? = null

    @Volatile var currentFps: Int = 0
        private set
    @Volatile var framesDecoded: Long = 0L
        private set
    @Volatile var decodedWidth: Int = targetWidth
        private set
    @Volatile var decodedHeight: Int = targetHeight
        private set

    // Accessed strictly on codecThread
    private var codec: MediaCodec? = null
    private var nalLengthSize = 4
    private var configSig = ""
    private val availableInputIndices = ArrayDeque<Int>()
    private val pendingFrames = ArrayDeque<PendingFrame>()
    private var waitingForKey = true
    private var nextPtsUs = 0L
    private var fpsCount = 0
    private var fpsWindowStartMs = System.currentTimeMillis()
    private var lastStatLogMs = 0L
    private var reconnectScheduled = false

    fun start() {
        if (stopped) return
        handler.post { connectInternal() }
    }

    fun sendJson(text: String): Boolean {
        val ws = webSocket ?: return false
        return ws.send(text)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "Stopped") }
        handler.removeCallbacksAndMessages(null)
        handler.post {
            releaseCodecInternal()
            codecThread.quitSafely()
        }
    }

    private fun connectInternal() {
        if (stopped) return
        reconnectScheduled = false
        val req = Request.Builder().url(wsUrl).build()
        Log.i(TAG, "[$id] Connecting WebSocket -> $wsUrl")

        client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (stopped) {
                    ws.close(1000, "Stopped")
                    return
                }
                webSocket = ws
                val caps = JSONObject().apply {
                    put("type", "client.caps")
                    put("h264", true)
                    put("native", true)
                    put("monitorIndex", monitorIndex)
                    put("width", targetWidth)
                    put("height", targetHeight)
                    put("fps", targetFps)
                    put("bitrateMbps", bitrateMbps)
                }
                ws.send(caps.toString())
                Log.i(TAG, "[$id] Connected native stream (${targetWidth}x${targetHeight}@${targetFps}fps, mon=$monitorIndex)")
                onState("connected", JSONObject().put("monitorIndex", monitorIndex))
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (stopped) return
                val data = bytes.toByteArray()
                if (data.size < 6) return
                val pktType = data[0].toInt() and 0xFF
                if (pktType == PKT_AVCC_CONFIG) {
                    handleAvcC(data)
                } else if (pktType == PKT_H264_FRAME) {
                    handleFramePacket(data)
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) webSocket = null
                Log.w(TAG, "[$id] WebSocket closed ($code $reason)")
                scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) webSocket = null
                Log.w(TAG, "[$id] WebSocket failure: ${t.message}")
                onState("reconnecting", JSONObject().put("error", t.message ?: "Socket failure"))
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        handler.post {
            if (!stopped && !reconnectScheduled) {
                reconnectScheduled = true
                handler.postDelayed({ connectInternal() }, 600L)
            }
        }
    }

    private fun readUint16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun handleAvcC(pkt: ByteArray) {
        if (pkt.size < 12) return
        val w = readUint16LE(pkt, 1).coerceAtLeast(16)
        val h = readUint16LE(pkt, 3).coerceAtLeast(16)
        val avcOff = 5
        val lenMinusOne = pkt[avcOff + 4].toInt() and 0x03
        val nalLenBytes = (lenMinusOne + 1).coerceIn(1, 4)

        var pos = avcOff + 5
        if (pos >= pkt.size) return
        val numSps = pkt[pos++].toInt() and 0x1F
        val csd0Out = ByteArrayOutputStream()
        for (i in 0 until numSps) {
            if (pos + 2 > pkt.size) break
            val len = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            pos += 2
            if (len <= 0 || pos + len > pkt.size) break
            csd0Out.write(ANNEX_B_START_CODE)
            csd0Out.write(pkt, pos, len)
            pos += len
        }

        if (pos >= pkt.size) return
        val numPps = pkt[pos++].toInt() and 0xFF
        val csd1Out = ByteArrayOutputStream()
        for (i in 0 until numPps) {
            if (pos + 2 > pkt.size) break
            val len = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            pos += 2
            if (len <= 0 || pos + len > pkt.size) break
            csd1Out.write(ANNEX_B_START_CODE)
            csd1Out.write(pkt, pos, len)
            pos += len
        }

        val csd0 = csd0Out.toByteArray()
        val csd1 = csd1Out.toByteArray()
        val sig = "${w}x${h}:${nalLenBytes}:${csd0.size}:${csd1.size}:${pkt.copyOfRange(avcOff, pkt.size).contentHashCode()}"

        handler.post {
            if (stopped) return@post
            nalLengthSize = nalLenBytes
            if (sig == configSig && codec != null) return@post
            configSig = sig
            configureCodecInternal(w, h, csd0, csd1)
        }
    }

    private fun handleFramePacket(pkt: ByteArray) {
        if (pkt.size <= 6) return
        val isKey = (pkt[1].toInt() and 0xFF) == 1
        val annexB = convertAvccToAnnexB(pkt, 6, pkt.size, nalLengthSize)
        if (annexB.isEmpty()) return

        handler.post {
            if (stopped || codec == null) return@post
            if (waitingForKey) {
                if (!isKey) return@post
                waitingForKey = false
            }

            if (isKey) {
                // Keyframe starts fresh at the head so queued delta frames can't add latency
                pendingFrames.clear()
            } else if (pendingFrames.size >= 2) {
                // Keep at most 1 queued frame so glass-to-glass latency stays minimal
                pendingFrames.removeFirst()
            }

            nextPtsUs += (1_000_000L / targetFps.coerceIn(30, 120))
            pendingFrames.addLast(PendingFrame(annexB, isKey, nextPtsUs))
            drainInputInternal()
        }
    }

    private fun convertAvccToAnnexB(src: ByteArray, start: Int, end: Int, nalLenBytes: Int): ByteArray {
        val out = ByteArrayOutputStream((end - start) + 32)
        var pos = start
        while (pos + nalLenBytes <= end) {
            var nalLen = 0
            for (k in 0 until nalLenBytes) {
                nalLen = (nalLen shl 8) or (src[pos + k].toInt() and 0xFF)
            }
            pos += nalLenBytes
            if (nalLen <= 0 || pos + nalLen > end) {
                break
            }
            out.write(ANNEX_B_START_CODE)
            out.write(src, pos, nalLen)
            pos += nalLen
        }
        return out.toByteArray()
    }

    private fun configureCodecInternal(w: Int, h: Int, csd0: ByteArray, csd1: ByteArray) {
        releaseCodecInternal()
        if (stopped || !surface.isValid) return

        decodedWidth = w
        decodedHeight = h
        waitingForKey = true

        val mc = try {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (e: Exception) {
            Log.e(TAG, "[$id] Failed to create AVC MediaCodec: ${e.message}")
            onState("error", JSONObject().put("error", e.message ?: "createDecoderByType failed"))
            return
        }

        val cb = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                if (c !== codec || stopped) return
                availableInputIndices.addLast(index)
                drainInputInternal()
            }

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (c !== codec) return
                runCatching {
                    c.releaseOutputBuffer(index, !stopped)
                }
                if (stopped) return

                framesDecoded++
                fpsCount++
                val now = System.currentTimeMillis()
                val elapsed = now - fpsWindowStartMs
                if (elapsed >= 1000L) {
                    currentFps = ((fpsCount * 1000L) / elapsed).toInt()
                    fpsCount = 0
                    fpsWindowStartMs = now
                    if (framesDecoded <= 95 || now - lastStatLogMs >= 10_000L) {
                        lastStatLogMs = now
                        Log.i(TAG, "[$id] ${decodedWidth}x${decodedHeight} @ ${currentFps} fps (frames=$framesDecoded)")
                    }
                } else if (framesDecoded == 1L) {
                    Log.i(TAG, "[$id] First native H.264 OpenXR frame decoded (${decodedWidth}x${decodedHeight})")
                    onState("streaming", JSONObject().put("width", decodedWidth).put("height", decodedHeight))
                }
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                if (c !== codec || stopped) return
                Log.e(TAG, "[$id] MediaCodec error: ${e.diagnosticInfo}")
                configSig = ""
                releaseCodecInternal()
                sendJson(JSONObject().apply {
                    put("type", "client.caps")
                    put("h264", true)
                    put("native", true)
                    put("monitorIndex", monitorIndex)
                    put("width", targetWidth)
                    put("height", targetHeight)
                    put("fps", targetFps)
                }.toString())
            }

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
                if (c !== codec) return
                runCatching {
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                        decodedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        decodedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                }
            }
        }

        fun buildFormat(lowLatencyHints: Boolean): MediaFormat {
            return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                if (csd0.isNotEmpty()) setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                if (csd1.isNotEmpty()) setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
                if (lowLatencyHints) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps.coerceIn(30, 120))
                }
            }
        }

        try {
            mc.setCallback(cb, handler)
            try {
                mc.configure(buildFormat(true), surface, null, 0)
            } catch (_: Exception) {
                mc.reset()
                mc.setCallback(cb, handler)
                mc.configure(buildFormat(false), surface, null, 0)
            }
            codec = mc
            mc.start()
            Log.i(TAG, "[$id] Hardware MediaCodec started (${w}x${h}, nalLen=$nalLengthSize, lowLatency=1)")
        } catch (e: Exception) {
            Log.e(TAG, "[$id] MediaCodec configure/start failed: ${e.message}")
            runCatching { mc.release() }
            codec = null
            configSig = ""
            onState("error", JSONObject().put("error", e.message ?: "MediaCodec configure failed"))
        }
    }

    private fun drainInputInternal() {
        val c = codec ?: return
        while (availableInputIndices.isNotEmpty() && pendingFrames.isNotEmpty()) {
            val idx = availableInputIndices.removeFirst()
            val frame = pendingFrames.removeFirst()
            try {
                val buf = c.getInputBuffer(idx) ?: continue
                buf.clear()
                if (frame.data.size > buf.capacity()) {
                    c.queueInputBuffer(idx, 0, 0, frame.ptsUs, 0)
                    waitingForKey = true
                    continue
                }
                buf.put(frame.data)
                val flags = if (frame.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                c.queueInputBuffer(idx, 0, frame.data.size, frame.ptsUs, flags)
            } catch (e: Exception) {
                Log.w(TAG, "[$id] queueInputBuffer failed: ${e.message}")
                waitingForKey = true
            }
        }
    }

    private fun releaseCodecInternal() {
        availableInputIndices.clear()
        pendingFrames.clear()
        val old = codec
        codec = null
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.release() }
        }
    }
}

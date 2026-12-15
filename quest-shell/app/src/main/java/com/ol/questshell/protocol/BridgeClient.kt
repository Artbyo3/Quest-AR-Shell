package com.ol.questshell.protocol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BridgeClient(
    private val context: Context,
    initialHost: String = "localhost",
    initialPort: Int = 8765,
    private val onCommand: (id: String, action: String, params: JSONObject) -> Unit,
    private val onConnected: () -> Unit,
    private val onDisconnected: () -> Unit,
    private val onStateChanged: ((state: String, host: String, port: Int) -> Unit)? = null
) {
    companion object {
        private const val TAG = "QuestShellBridge"
        private const val PREFS_NAME = "quest_shell_prefs"
        private const val KEY_SAVED_HOST = "saved_pc_host"
        private const val KEY_SAVED_PORT = "saved_pc_port"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private val connecting = AtomicBoolean(false)
    private val manualPause = AtomicBoolean(false)

    private val discoveredHosts = CopyOnWriteArrayList<DiscoveredHost>()
    @Volatile private var candidateIndex = 0
    @Volatile private var pinnedEndpoint: Pair<String, Int>? = null

    @Volatile var currentHost: String = initialHost
        private set
    @Volatile var currentPort: Int = initialPort
        private set
    @Volatile var connectionState: String = "disconnected"
        private set

    @Volatile
    private var webSocket: WebSocket? = null
    private var reconnectDelayMs = 800L

    private val cacheDir: File by lazy {
        File(context.cacheDir, "remote_assets").apply { mkdirs() }
    }

    fun getServerBaseUrl(): String = "http://$currentHost:$currentPort"

    fun getSavedEndpoint(): Pair<String, Int>? {
        val h = prefs.getString(KEY_SAVED_HOST, null)?.takeIf { it.isNotBlank() } ?: return null
        val p = prefs.getInt(KEY_SAVED_PORT, 8765)
        return h to p
    }

    fun setDiscoveredHosts(hosts: List<DiscoveredHost>) {
        discoveredHosts.clear()
        discoveredHosts.addAll(hosts)
        // If we're disconnected and idle on a fallback timer, nudge reconnect when a fresh host appears
        if (started.get() && !manualPause.get() && !isConnected() && !connecting.get() && hosts.isNotEmpty()) {
            mainHandler.removeCallbacksAndMessages(null)
            mainHandler.post { connectInternal() }
        }
    }

    fun start() {
        manualPause.set(false)
        if (started.compareAndSet(false, true)) {
            connectInternal()
        } else if (!isConnected() && !connecting.get()) {
            connectInternal()
        }
    }

    fun connectTo(host: String, port: Int = 8765, persist: Boolean = true) {
        val cleanHost = host.trim().ifBlank { "localhost" }
        val cleanPort = port.coerceIn(1, 65535)
        if (persist && cleanHost != "localhost" && cleanHost != "127.0.0.1") {
            prefs.edit().putString(KEY_SAVED_HOST, cleanHost).putInt(KEY_SAVED_PORT, cleanPort).apply()
        }
        pinnedEndpoint = cleanHost to cleanPort
        currentHost = cleanHost
        currentPort = cleanPort
        reconnectDelayMs = 800L
        manualPause.set(false)
        started.set(true)
        mainHandler.removeCallbacksAndMessages(null)

        val prev = webSocket
        webSocket = null
        connecting.set(false)
        prev?.close(1000, "Switching host")
        connectInternal()
    }

    fun disconnect() {
        manualPause.set(true)
        pinnedEndpoint = null
        mainHandler.removeCallbacksAndMessages(null)
        val prev = webSocket
        webSocket = null
        connecting.set(false)
        prev?.close(1000, "User disconnected")
        notifyState("disconnected", currentHost, currentPort)
        mainHandler.post { onDisconnected() }
    }

    fun stop() {
        started.set(false)
        manualPause.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        webSocket?.close(1000, "Shell shutting down")
        webSocket = null
        connecting.set(false)
    }

    fun isConnected(): Boolean = webSocket != null

    private fun buildCandidateList(): List<Pair<String, Int>> {
        val list = mutableListOf<Pair<String, Int>>()
        pinnedEndpoint?.let { list.add(it) }
        val usb = "localhost" to 8765
        if (!list.contains(usb)) list.add(usb)
        getSavedEndpoint()?.let { if (!list.contains(it)) list.add(it) }
        for (d in discoveredHosts) {
            val pair = d.host to d.port
            if (!list.contains(pair)) list.add(pair)
        }
        return list
    }

    private fun connectInternal() {
        if (!started.get() || manualPause.get() || !connecting.compareAndSet(false, true)) return

        val candidates = buildCandidateList()
        val chosen = if (pinnedEndpoint != null) {
            pinnedEndpoint!!
        } else {
            val idx = candidateIndex.coerceAtLeast(0) % candidates.size
            candidates[idx]
        }
        currentHost = chosen.first
        currentPort = chosen.second
        val targetWsUrl = "ws://$currentHost:$currentPort/ws/quest"
        notifyState("connecting", currentHost, currentPort)

        val req = Request.Builder().url(targetWsUrl).build()
        Log.i(TAG, "Connecting to $targetWsUrl")
        client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket connected to $targetWsUrl")
                connecting.set(false)
                reconnectDelayMs = 800L
                webSocket = ws
                pinnedEndpoint = null
                if (currentHost != "localhost" && currentHost != "127.0.0.1") {
                    prefs.edit().putString(KEY_SAVED_HOST, currentHost).putInt(KEY_SAVED_PORT, currentPort).apply()
                }
                notifyState("connected", currentHost, currentPort)
                mainHandler.post { onConnected() }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    if (obj.optString("type") == "cmd") {
                        val id = obj.optString("id", "")
                        val action = obj.optString("action", "")
                        val params = obj.optJSONObject("params") ?: JSONObject()
                        mainHandler.post { onCommand(id, action, params) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Malformed incoming JSON: ${e.message}")
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                handleDisconnect(ws, "closed ($code $reason)")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                handleDisconnect(ws, "failure: ${t.message}")
            }
        })
    }

    private fun handleDisconnect(ws: WebSocket, reason: String) {
        val wasActive = webSocket === ws
        if (wasActive) {
            webSocket = null
        }
        connecting.set(false)
        if (!manualPause.get()) {
            pinnedEndpoint = null
            candidateIndex++
        }
        notifyState("disconnected", currentHost, currentPort)
        Log.w(TAG, "WebSocket $reason")
        if (wasActive) {
            mainHandler.post { onDisconnected() }
        }
        if (started.get() && !manualPause.get()) {
            val candidates = buildCandidateList()
            val delay = if (candidates.size > 1 && reconnectDelayMs > 1200L) 700L else reconnectDelayMs
            reconnectDelayMs = (reconnectDelayMs * 1.5).toLong().coerceAtMost(4000L)
            mainHandler.postDelayed({ connectInternal() }, delay)
        }
    }

    private fun notifyState(state: String, host: String, port: Int) {
        connectionState = state
        onStateChanged?.let { cb ->
            mainHandler.post { cb(state, host, port) }
        }
    }

    fun sendText(text: String): Boolean {
        val ws = webSocket ?: return false
        return ws.send(text)
    }

    fun sendEvent(event: String, data: JSONObject = JSONObject(), ts: Long = System.currentTimeMillis()): Boolean {
        return sendText(ProtocolModels.eventMessage(event, data, ts))
    }

    fun sendBinary(streamType: Byte, payload: ByteArray, length: Int = payload.size): Boolean {
        val ws = webSocket ?: return false
        val frame = ProtocolModels.packBinaryFrame(streamType, System.currentTimeMillis(), payload, length)
        return ws.send(frame.toByteString(0, frame.size))
    }

    /**
     * Resolves relative paths or rewrites loopback `localhost:8765` URLs sent by PC apps
     * onto the active Wi-Fi or USB server host so panels, GLBs, and textures work wirelessly.
     */
    fun resolveUrl(urlOrPath: String): String {
        val base = getServerBaseUrl()
        if (urlOrPath.startsWith("http://localhost:8765")) {
            return base + urlOrPath.removePrefix("http://localhost:8765")
        }
        if (urlOrPath.startsWith("http://127.0.0.1:8765")) {
            return base + urlOrPath.removePrefix("http://127.0.0.1:8765")
        }
        if (urlOrPath.startsWith("http://localhost:$currentPort")) {
            return base + urlOrPath.removePrefix("http://localhost:$currentPort")
        }
        if (urlOrPath.startsWith("http://127.0.0.1:$currentPort")) {
            return base + urlOrPath.removePrefix("http://127.0.0.1:$currentPort")
        }
        return if (urlOrPath.startsWith("http://") || urlOrPath.startsWith("https://") || urlOrPath.startsWith("file://")) {
            urlOrPath
        } else {
            val clean = urlOrPath.trimStart('/')
            "$base/assets/$clean"
        }
    }

    /**
     * Resolves relative WebSocket paths or rewrites loopback `ws://localhost:8765` URLs
     * onto the active USB or Wi-Fi bridge host.
     */
    fun resolveWsUrl(urlOrPath: String): String {
        val wsBase = "ws://$currentHost:$currentPort"
        val trimmed = urlOrPath.trim()
        val prefixes = listOf(
            "ws://localhost:8765",
            "ws://127.0.0.1:8765",
            "ws://localhost:$currentPort",
            "ws://127.0.0.1:$currentPort",
            "http://localhost:8765",
            "http://127.0.0.1:8765",
            "http://localhost:$currentPort",
            "http://127.0.0.1:$currentPort"
        )
        for (p in prefixes) {
            if (trimmed.startsWith(p)) {
                return wsBase + trimmed.removePrefix(p)
            }
        }
        return if (trimmed.startsWith("ws://") || trimmed.startsWith("wss://")) {
            trimmed
        } else {
            val clean = trimmed.trimStart('/')
            "$wsBase/$clean"
        }
    }

    fun downloadToCache(urlOrPath: String, forceRefresh: Boolean = true): File {
        val resolved = resolveUrl(urlOrPath)
        if (resolved.startsWith("file://")) {
            return File(resolved.removePrefix("file://"))
        }

        val cleanName = resolved.substringAfterLast('/').substringBefore('?').ifBlank { "asset.bin" }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(resolved.toByteArray())
            .take(6)
            .joinToString("") { "%02x".format(it) }
        val outFile = File(cacheDir, "${hash}_$cleanName")

        if (!forceRefresh && outFile.exists() && outFile.length() > 0) {
            return outFile
        }

        val req = Request.Builder().url(resolved).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} downloading $resolved")
            }
            val body = resp.body ?: throw IllegalStateException("Empty response downloading $resolved")
            val tmp = File(cacheDir, "${hash}_${cleanName}.part")
            body.byteStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        }
        return outFile
    }
}

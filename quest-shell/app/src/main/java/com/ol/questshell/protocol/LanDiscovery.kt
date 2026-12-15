package com.ol.questshell.protocol

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredHost(
    val host: String,
    val port: Int,
    val name: String,
    val version: String,
    val lastSeenMs: Long
)

/**
 * Listens on UDP port 8766 for PC spatial companion beacons and responds to probes
 * so Quest 3 pairs wirelessly over local Wi-Fi without needing adb reverse.
 */
class LanDiscovery(
    private val context: Context,
    private val discoveryPort: Int = 8766,
    private val onHostsChanged: (List<DiscoveredHost>) -> Unit
) {
    companion object {
        private const val TAG = "QuestShellDiscovery"
        private const val STALE_MS = 12_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val hosts = ConcurrentHashMap<String, DiscoveredHost>()
    @Volatile private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var workerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()

        workerThread = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1500
                    bind(InetSocketAddress(discoveryPort))
                }
                socket = sock
                Log.i(TAG, "LAN discovery listening on UDP port $discoveryPort")
                sendProbe(sock)

                val buf = ByteArray(4096)
                var lastPrune = System.currentTimeMillis()
                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val senderIp = packet.address?.hostAddress ?: continue
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val obj = JSONObject(raw)
                        if (obj.optString("service") != "quest-spatial-bridge") continue

                        val port = obj.optInt("port", 8765)
                        val name = obj.optString("name", senderIp).ifBlank { senderIp }
                        val version = obj.optString("version", "1.0")
                        val ipsArr = obj.optJSONArray("ips")
                        val bestIp = if (!senderIp.startsWith("127.") && senderIp != "0.0.0.0") {
                            senderIp
                        } else {
                            (0 until (ipsArr?.length() ?: 0))
                                .mapNotNull { ipsArr?.optString(it) }
                                .firstOrNull { !it.startsWith("127.") } ?: senderIp
                        }
                        if (bestIp.isBlank() || bestIp.startsWith("127.")) continue

                        val key = "$bestIp:$port"
                        val prev = hosts[key]
                        val updated = DiscoveredHost(bestIp, port, name, version, System.currentTimeMillis())
                        hosts[key] = updated
                        if (prev == null || prev.name != name) {
                            notifyChanged()
                        }
                    } catch (_: SocketTimeoutException) {
                        // periodic wakeup for stale cleanup
                    } catch (e: Exception) {
                        if (running.get()) {
                            Log.w(TAG, "Discovery receive error: ${e.message}")
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastPrune > 3000L) {
                        lastPrune = now
                        if (pruneStale(now)) {
                            notifyChanged()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start LAN discovery on UDP $discoveryPort: ${e.message}")
            } finally {
                try { sock?.close() } catch (_: Exception) {}
                socket = null
            }
        }, "QuestShell-LanDiscovery").apply {
            isDaemon = true
            start()
        }
    }

    fun probeNow() {
        val sock = socket ?: return
        Thread { sendProbe(sock) }.apply {
            isDaemon = true
            start()
        }
    }

    fun getHosts(): List<DiscoveredHost> {
        pruneStale(System.currentTimeMillis())
        return hosts.values.sortedByDescending { it.lastSeenMs }
    }

    fun stop() {
        running.set(false)
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        workerThread = null
        releaseMulticastLock()
    }

    private fun sendProbe(sock: DatagramSocket) {
        try {
            val payload = """{"discover":"quest-spatial-bridge"}""".toByteArray(Charsets.UTF_8)
            val bcast = InetAddress.getByName("255.255.255.255")
            sock.send(DatagramPacket(payload, payload.size, bcast, discoveryPort))
        } catch (_: Exception) {
        }
    }

    private fun pruneStale(now: Long): Boolean {
        var removed = false
        val iter = hosts.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value.lastSeenMs > STALE_MS) {
                iter.remove()
                removed = true
            }
        }
        return removed
    }

    private fun notifyChanged() {
        val list = getHosts()
        mainHandler.post { onHostsChanged(list) }
    }

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("quest_shell_discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
        } catch (_: Exception) {
        }
    }
}

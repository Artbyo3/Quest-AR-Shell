package com.ol.questshell.media

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SceneAudioAsset
import com.meta.spatial.runtime.SceneAudioPlayer
import com.meta.spatial.toolkit.Transform
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

sealed class ManagedAudio {
    abstract val id: String

    data class Spatial(
        override val id: String,
        val asset: SceneAudioAsset,
        val player: SceneAudioPlayer,
        var position: Vector3
    ) : ManagedAudio()

    data class Stream(
        override val id: String,
        val player: ExoPlayer
    ) : ManagedAudio()
}

class AudioEngine(
    private val context: Context,
    private val scene: Scene,
    private val bridge: BridgeClient,
    private val runOnMain: (() -> Unit) -> Unit,
    private val entityResolver: (String) -> Entity?
) : TextToSpeech.OnInitListener {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val tracks = ConcurrentHashMap<String, ManagedAudio>()
    private var tts: TextToSpeech? = TextToSpeech(context, this)
    private var ttsReady = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            ttsReady = true
        }
    }

    fun play(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        val id = params.optString("id", "").ifBlank { "aud-${UUID.randomUUID().toString().take(8)}" }
        val rawUrl = params.optString("url", "").ifBlank {
            onDone(Result.failure(IllegalArgumentException("Missing 'url' for audio.play")))
            return
        }
        val spatial = params.optBoolean("spatial", false)
        val volume = params.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        val loop = params.optBoolean("loop", false)
        val entityId = params.optString("entityId", "").takeIf { it.isNotBlank() }
        val pos = entityId?.let { entityResolver(it)?.tryGetComponent<Transform>()?.transform?.t }
            ?: ProtocolModels.parseVector3(params.optJSONArray("position"), Vector3(0f, 1.4f, -1.5f))

        if (spatial) {
            ioExecutor.execute {
                try {
                    val file = bridge.downloadToCache(rawUrl, forceRefresh = false)
                    runOnMain {
                        try {
                            stopTrack(id)
                            val asset = SceneAudioAsset.loadLocalFile(file.absolutePath)
                            val player = SceneAudioPlayer(scene, asset)
                            player.play(pos, volume, loop)
                            tracks[id] = ManagedAudio.Spatial(id, asset, player, pos)
                            onDone(Result.success(JSONObject().put("id", id).put("spatial", true)))
                        } catch (e: Exception) {
                            onDone(Result.failure(e))
                        }
                    }
                } catch (e: Exception) {
                    runOnMain { onDone(Result.failure(e)) }
                }
            }
        } else {
            val resolved = bridge.resolveUrl(rawUrl)
            stopTrack(id)
            val player = ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(resolved))
                repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                this.volume = volume
                playWhenReady = true
                prepare()
            }
            tracks[id] = ManagedAudio.Stream(id, player)
            onDone(Result.success(JSONObject().put("id", id).put("spatial", false).put("url", resolved)))
        }
    }

    fun control(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val track = tracks[id] ?: throw NoSuchElementException("Audio '$id' not found")
        val action = params.optString("action", "").lowercase()

        when (track) {
            is ManagedAudio.Spatial -> {
                if (action == "stop") {
                    stopTrack(id)
                    return JSONObject().put("id", id).put("stopped", true)
                }
                if (params.has("volume")) {
                    track.player.setVolume(params.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f))
                }
                if (params.has("position")) {
                    val p = ProtocolModels.parseVector3(params.optJSONArray("position"), track.position)
                    track.position = p
                    track.player.setPosition(p)
                }
            }
            is ManagedAudio.Stream -> {
                when (action) {
                    "pause" -> track.player.pause()
                    "resume", "play" -> track.player.play()
                    "stop" -> {
                        stopTrack(id)
                        return JSONObject().put("id", id).put("stopped", true)
                    }
                    "seek" -> track.player.seekTo(params.optLong("positionMs", 0L).coerceAtLeast(0L))
                }
                if (params.has("volume")) {
                    track.player.volume = params.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
                }
            }
        }
        return JSONObject().put("id", id).put("ok", true)
    }

    fun stopAll(): JSONObject {
        val count = tracks.size
        tracks.keys.toList().forEach { stopTrack(it) }
        return JSONObject().put("stoppedCount", count)
    }

    private fun stopTrack(id: String) {
        val prev = tracks.remove(id) ?: return
        when (prev) {
            is ManagedAudio.Spatial -> {
                runCatching { prev.player.stop() }
                runCatching { prev.asset.destroy() }
            }
            is ManagedAudio.Stream -> {
                runCatching { prev.player.release() }
            }
        }
    }

    fun speak(params: JSONObject): JSONObject {
        val text = params.optString("text", "")
        if (text.isBlank()) throw IllegalArgumentException("Missing 'text' for tts.speak")
        if (!ttsReady) throw IllegalStateException("TextToSpeech engine still initializing")

        val rate = params.optDouble("rate", 1.0).toFloat().coerceIn(0.2f, 3.0f)
        val pitch = params.optDouble("pitch", 1.0).toFloat().coerceIn(0.2f, 2.5f)
        val queue = params.optBoolean("queue", false)
        tts?.setSpeechRate(rate)
        tts?.setPitch(pitch)
        val mode = if (queue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        tts?.speak(text, mode, null, UUID.randomUUID().toString())
        return JSONObject().put("speaking", true).put("length", text.length)
    }

    fun shutdown() {
        stopAll()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ioExecutor.shutdownNow()
    }
}

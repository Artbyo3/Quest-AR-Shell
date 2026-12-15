package com.ol.questshell.scene

import android.content.Context
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector2
import com.meta.spatial.isdk.IsdkGrabMovementType
import com.meta.spatial.isdk.IsdkGrabState
import com.meta.spatial.isdk.IsdkGrabbable
import com.meta.spatial.isdk.IsdkPanelDimensions
import com.meta.spatial.isdk.IsdkPanelGrabHandle
import com.meta.spatial.isdk.IsdkPanelResize
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.SamplerConfig
import com.meta.spatial.runtime.StereoMode
import com.meta.spatial.toolkit.CylinderShapeOptions
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.GrabbableType
import com.meta.spatial.toolkit.MediaPanelRenderOptions
import com.meta.spatial.toolkit.MediaPanelSettings
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PixelDisplayOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.meta.spatial.toolkit.VideoSurfacePanelRegistration
import com.meta.spatial.toolkit.Visible
import com.ol.questshell.R
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ManagedVideo(
    val id: String,
    val slotIndex: Int,
    val regId: Int,
    var entity: Entity? = null,
    var sceneObject: PanelSceneObject? = null,
    val mode: String = "exoplayer",
    val width: Float,
    val height: Float,
    val pixelWidth: Int = 1920,
    val pixelHeight: Int = 1080,
    val curved: Boolean,
    val curveRadius: Float,
    val stereoMode: StereoMode,
    var url: String,
    var autoplay: Boolean,
    var loop: Boolean,
    var volume: Float,
    var grabbable: Boolean = false,
    var grabMode: String = "universal",
    var isdkMovementType: String = "direct",
    var resizable: Boolean = true,
    var pointerInput: Boolean = false,
    var monitorIndex: Int = 0,
    var flipX: Boolean = false,
    var streamFps: Int = 90,
    var streamBitrateMbps: Int = 14,
    var player: ExoPlayer? = null,
    var streamDecoder: NativeH264StreamDecoder? = null,
    var surface: Surface? = null
)

class VideoSurfaceManager(
    private val context: Context,
    private val bridge: BridgeClient,
    private val parentEntityResolver: (String) -> Entity?
) {
    companion object {
        val SLOT_IDS = intArrayOf(
            R.id.video_panel_0, R.id.video_panel_1, R.id.video_panel_2, R.id.video_panel_3,
            R.id.video_panel_4, R.id.video_panel_5, R.id.video_panel_6, R.id.video_panel_7
        )
    }

    private val videosById = ConcurrentHashMap<String, ManagedVideo>()
    private val videosByRegId = ConcurrentHashMap<Int, ManagedVideo>()
    private val usedSlots = BooleanArray(SLOT_IDS.size)
    @Volatile var motionSystem: MotionSystem? = null

    fun getEntity(id: String): Entity? = videosById[id]?.entity

    fun getGrabbableVideos(): List<Triple<String, Entity, Pair<Float, Float>>> {
        val list = mutableListOf<Triple<String, Entity, Pair<Float, Float>>>()
        for (v in videosById.values) {
            val ent = v.entity ?: continue
            if (v.grabbable && (v.grabMode == "universal" || v.grabMode == "both")) {
                list.add(Triple(v.id, ent, v.width to v.height))
            }
        }
        return list
    }

    fun getPointerVideos(): List<ManagedVideo> {
        val list = mutableListOf<ManagedVideo>()
        for (v in videosById.values) {
            if (v.pointerInput && v.entity != null) {
                list.add(v)
            }
        }
        return list
    }

    fun sendPointerJson(videoId: String, json: String): Boolean {
        val dec = videosById[videoId]?.streamDecoder ?: return false
        return dec.sendJson(json)
    }

    private fun parseIsdkMovementType(raw: String): IsdkGrabMovementType {
        return when (raw.lowercase()) {
            "billboard" -> IsdkGrabMovementType.Billboard
            "axial_billboard", "axial" -> IsdkGrabMovementType.AxialBillboard
            "none" -> IsdkGrabMovementType.None
            else -> IsdkGrabMovementType.Direct
        }
    }

    private fun applyGrabComponents(entity: Entity, managed: ManagedVideo) {
        val useIsdk = managed.grabbable && (managed.grabMode == "isdk" || managed.grabMode == "both")
        if (useIsdk) {
            entity.setComponent(Grabbable(true, GrabbableType.FACE))
            entity.setComponent(
                IsdkGrabbable(
                    enabled = true,
                    grabState = IsdkGrabState.NotGrabbed,
                    movementType = parseIsdkMovementType(managed.isdkMovementType)
                )
            )
            entity.setComponent(IsdkPanelResize(enabled = managed.resizable))
            entity.setComponent(IsdkPanelGrabHandle())
        } else {
            runCatching { entity.tryRemoveComponent<Grabbable>() }
            runCatching { entity.tryRemoveComponent<IsdkGrabbable>() }
            runCatching { entity.tryRemoveComponent<IsdkPanelResize>() }
            runCatching { entity.tryRemoveComponent<IsdkPanelGrabHandle>() }
        }
    }

    fun createRegistrations(): List<PanelRegistration> {
        return SLOT_IDS.map { regId ->
            VideoSurfacePanelRegistration(
                registrationId = regId,
                surfaceConsumer = { _, surface ->
                    val managed = videosByRegId[regId] ?: return@VideoSurfacePanelRegistration
                    managed.surface = surface
                    attachMediaSource(managed, surface)
                },
                settingsCreator = { _ ->
                    val managed = videosByRegId[regId]
                    val w = managed?.width ?: 2.4f
                    val h = managed?.height ?: 1.35f
                    val pw = managed?.pixelWidth ?: 1920
                    val ph = managed?.pixelHeight ?: 1080
                    val shape = if (managed?.curved == true) {
                        CylinderShapeOptions(radius = managed.curveRadius, width = w, height = h)
                    } else {
                        QuadShapeOptions(width = w, height = h)
                    }
                    val stereo = managed?.stereoMode ?: StereoMode.None
                    MediaPanelSettings(
                        shape = shape,
                        display = PixelDisplayOptions(pw, ph),
                        rendering = MediaPanelRenderOptions(
                            isDRM = false,
                            stereoMode = stereo,
                            samplerConfig = SamplerConfig(),
                            layerFilters = 0,
                            zIndex = 0
                        )
                    )
                },
                panelSetup = { panelSceneObject, _ ->
                    val managed = videosByRegId[regId]
                    if (managed != null) {
                        managed.sceneObject = panelSceneObject
                    }
                }
            )
        }
    }

    private fun attachMediaSource(managed: ManagedVideo, surface: Surface) {
        managed.streamDecoder?.stop()
        managed.streamDecoder = null
        managed.player?.release()
        managed.player = null

        if (managed.mode == "h264_stream") {
            val dec = NativeH264StreamDecoder(
                id = managed.id,
                wsUrl = managed.url,
                surface = surface,
                monitorIndex = managed.monitorIndex,
                targetWidth = managed.pixelWidth,
                targetHeight = managed.pixelHeight,
                targetFps = managed.streamFps,
                bitrateMbps = managed.streamBitrateMbps,
                onState = { stateName, detail ->
                    bridge.sendEvent("video.state", JSONObject().apply {
                        put("id", managed.id)
                        put("mode", managed.mode)
                        put("state", stateName)
                        put("monitorIndex", managed.monitorIndex)
                        put("detail", detail)
                    })
                }
            )
            managed.streamDecoder = dec
            dec.start()
            return
        }

        val player = ExoPlayer.Builder(context).build().apply {
            setVideoSurface(surface)
            setMediaItem(MediaItem.fromUri(managed.url))
            repeatMode = if (managed.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            volume = managed.volume
            playWhenReady = managed.autoplay
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    val stateName = when (playbackState) {
                        Player.STATE_IDLE -> "idle"
                        Player.STATE_BUFFERING -> "buffering"
                        Player.STATE_READY -> "ready"
                        Player.STATE_ENDED -> "ended"
                        else -> "unknown"
                    }
                    bridge.sendEvent("video.state", JSONObject().apply {
                        put("id", managed.id)
                        put("mode", managed.mode)
                        put("state", stateName)
                        put("positionMs", currentPosition)
                        put("durationMs", duration.coerceAtLeast(0L))
                    })
                }

                override fun onPlayerError(error: PlaybackException) {
                    bridge.sendEvent("video.state", JSONObject().apply {
                        put("id", managed.id)
                        put("mode", managed.mode)
                        put("state", "error")
                        put("error", error.message ?: "Playback error")
                    })
                }
            })
            prepare()
        }
        managed.player = player
    }

    fun create(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "video-${UUID.randomUUID().toString().take(8)}" }
        if (videosById.containsKey(id)) {
            destroy(JSONObject().put("id", id))
        }

        val slotIndex = usedSlots.indexOfFirst { !it }
        if (slotIndex < 0) {
            throw IllegalStateException("All ${SLOT_IDS.size} video panel slots are in use")
        }

        val mode = when (params.optString("mode", "exoplayer").lowercase()) {
            "h264_stream", "native_h264", "h264" -> "h264_stream"
            else -> "exoplayer"
        }
        val rawUrl = params.optString("url", params.optString("wsUrl", "")).ifBlank {
            throw IllegalArgumentException("Missing 'url' for video.create")
        }
        val url = if (mode == "h264_stream") bridge.resolveWsUrl(rawUrl) else bridge.resolveUrl(rawUrl)
        val regId = SLOT_IDS[slotIndex]
        val width = params.optDouble("width", 2.4).toFloat().coerceIn(0.2f, 12.0f)
        val height = params.optDouble("height", 1.35).toFloat().coerceIn(0.2f, 8.0f)
        val pixelWidth = params.optInt("pixelWidth", 1920).coerceIn(320, 3840)
        val pixelHeight = params.optInt("pixelHeight", 1080).coerceIn(180, 2160)
        val curved = params.optBoolean("curved", false)
        val curveRadius = params.optDouble("curveRadius", 3.0).toFloat().coerceAtLeast(0.5f)
        val stereoMode = when (params.optString("stereoMode", "none").lowercase()) {
            "left_right", "sbs" -> StereoMode.LeftRight
            "top_bottom", "up_down", "tb" -> StereoMode.UpDown
            "mono_left" -> StereoMode.MonoLeft
            "mono_up" -> StereoMode.MonoUp
            else -> StereoMode.None
        }
        val pose = ProtocolModels.parsePose(params.optJSONObject("pose"))
        val scale = ProtocolModels.parseScale(params.opt("scale"))
        val visible = params.optBoolean("visible", true)
        val grabbable = params.optBoolean("grabbable", false)
        val grabMode = params.optString("grabMode", if (grabbable) "universal" else "none").lowercase()
        val isdkMovementType = params.optString("isdkMovementType", "direct").lowercase()
        val resizable = params.optBoolean("resizable", grabbable)
        val pointerInput = params.optBoolean("pointerInput", false)
        val monitorIndex = params.optInt("monitorIndex", 0).coerceAtLeast(0)
        val flipX = params.optBoolean("flipX", false)
        val streamFps = params.optInt("fps", 90).coerceIn(15, 120)
        val streamBitrateMbps = params.optInt("bitrateMbps", 14).coerceIn(2, 40)
        val autoplay = params.optBoolean("autoplay", true)
        val loop = params.optBoolean("loop", false)
        val volume = params.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        val parentId = params.optString("parentId", "").takeIf { it.isNotBlank() }

        val managed = ManagedVideo(
            id = id,
            slotIndex = slotIndex,
            regId = regId,
            entity = null,
            mode = mode,
            width = width,
            height = height,
            pixelWidth = pixelWidth,
            pixelHeight = pixelHeight,
            curved = curved,
            curveRadius = curveRadius,
            stereoMode = stereoMode,
            url = url,
            autoplay = autoplay,
            loop = loop,
            volume = volume,
            grabbable = grabbable,
            grabMode = grabMode,
            isdkMovementType = isdkMovementType,
            resizable = resizable,
            pointerInput = pointerInput,
            monitorIndex = monitorIndex,
            flipX = flipX,
            streamFps = streamFps,
            streamBitrateMbps = streamBitrateMbps
        )
        usedSlots[slotIndex] = true
        videosByRegId[regId] = managed

        val components = mutableListOf(
            Panel(regId, MeshCollision.LineTest),
            Transform(pose),
            Scale(scale),
            Visible(visible),
            IsdkPanelDimensions(Vector2(width, height))
        )
        val parentEnt = parentId?.let { parentEntityResolver(it) }
        if (parentEnt != null) {
            components.add(TransformParent(parentEnt))
        }

        val entity = Entity.create(components)
        managed.entity = entity
        applyGrabComponents(entity, managed)
        videosById[id] = managed

        return JSONObject().apply {
            put("id", id)
            put("slot", slotIndex)
            put("entityId", entity.id)
            put("mode", mode)
            put("url", url)
            put("grabMode", grabMode)
            put("pointerInput", pointerInput)
            put("monitorIndex", monitorIndex)
        }
    }

    fun update(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = videosById[id] ?: throw NoSuchElementException("Video '$id' not found")
        val ent = managed.entity ?: throw IllegalStateException("Video '$id' has no entity")

        params.optJSONObject("pose")?.let { poseObj ->
            val current = ent.tryGetComponent<Transform>()?.transform ?: Pose()
            val targetPose = ProtocolModels.parsePose(poseObj, current)
            val smoothMs = params.optDouble("smoothMs", 0.0)
            if (smoothMs > 0.0 && motionSystem != null) {
                motionSystem?.setSmoothTarget(id, targetPose, smoothMs)
            } else {
                motionSystem?.cancelSmooth(id)
                ent.setComponent(Transform(targetPose))
            }
        }
        if (params.has("scale")) {
            ent.setComponent(Scale(ProtocolModels.parseScale(params.opt("scale"))))
        }
        if (params.has("visible")) {
            ent.setComponent(Visible(params.optBoolean("visible", true)))
        }

        var grabChanged = false
        if (params.has("grabbable")) {
            managed.grabbable = params.optBoolean("grabbable", false)
            grabChanged = true
        }
        if (params.has("resizable")) {
            managed.resizable = params.optBoolean("resizable", managed.grabbable)
            grabChanged = true
        }
        if (params.has("grabMode")) {
            managed.grabMode = params.optString("grabMode", managed.grabMode).lowercase()
            grabChanged = true
        }
        if (params.has("isdkMovementType")) {
            managed.isdkMovementType = params.optString("isdkMovementType", managed.isdkMovementType).lowercase()
            grabChanged = true
        }
        if (grabChanged) {
            applyGrabComponents(ent, managed)
        }

        if (params.has("pointerInput")) {
            managed.pointerInput = params.optBoolean("pointerInput", managed.pointerInput)
        }
        if (params.has("flipX")) {
            managed.flipX = params.optBoolean("flipX", managed.flipX)
        }
        if (params.has("monitorIndex")) {
            managed.monitorIndex = params.optInt("monitorIndex", managed.monitorIndex).coerceAtLeast(0)
        }
        if (params.has("parentId")) {
            val pid = params.optString("parentId", "")
            if (pid.isBlank()) {
                ent.tryRemoveComponent<TransformParent>()
            } else {
                parentEntityResolver(pid)?.let { ent.setComponent(TransformParent(it)) }
            }
        }

        val rawNewUrl = params.optString("url", params.optString("wsUrl", "")).takeIf { it.isNotBlank() }
        if (rawNewUrl != null) {
            managed.url = if (managed.mode == "h264_stream") bridge.resolveWsUrl(rawNewUrl) else bridge.resolveUrl(rawNewUrl)
            managed.surface?.let { surf -> attachMediaSource(managed, surf) }
        }

        return JSONObject().apply {
            put("id", id)
            put("ok", true)
            put("mode", managed.mode)
            put("monitorIndex", managed.monitorIndex)
            put("pointerInput", managed.pointerInput)
            put("grabMode", managed.grabMode)
        }
    }

    fun list(): JSONObject {
        val arr = JSONArray()
        for (v in videosById.values) {
            val pose = v.entity?.tryGetComponent<Transform>()?.transform ?: Pose()
            val scale = v.entity?.tryGetComponent<Scale>()?.scale
            val visible = v.entity?.tryGetComponent<Visible>()?.isVisible ?: true
            arr.put(JSONObject().apply {
                put("id", v.id)
                put("slot", v.slotIndex)
                put("mode", v.mode)
                put("url", v.url)
                put("width", v.width.toDouble())
                put("height", v.height.toDouble())
                put("pose", ProtocolModels.poseToJson(pose))
                if (scale != null) put("scale", ProtocolModels.vector3ToJson(scale))
                put("visible", visible)
                put("grabbable", v.grabbable)
                put("grabMode", v.grabMode)
                put("pointerInput", v.pointerInput)
                put("monitorIndex", v.monitorIndex)
                put("fps", v.streamDecoder?.currentFps ?: 0)
                put("framesDecoded", v.streamDecoder?.framesDecoded ?: 0L)
            })
        }
        return JSONObject().put("videos", arr)
    }

    fun control(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = videosById[id] ?: throw NoSuchElementException("Video '$id' not found")
        if (managed.mode == "h264_stream") {
            val dec = managed.streamDecoder ?: throw IllegalStateException("Video '$id' stream decoder not initialized yet")
            val forward = JSONObject().apply {
                if (params.has("action")) put("type", params.optString("action"))
                if (params.has("width")) put("width", params.optInt("width"))
                if (params.has("height")) put("height", params.optInt("height"))
                if (params.has("fps")) put("fps", params.optInt("fps"))
                if (params.has("bitrateMbps")) put("bitrateMbps", params.optInt("bitrateMbps"))
                if (params.has("monitorIndex")) {
                    val m = params.optInt("monitorIndex", managed.monitorIndex).coerceAtLeast(0)
                    managed.monitorIndex = m
                    put("monitorIndex", m)
                }
            }
            if (forward.has("type")) {
                dec.sendJson(forward.toString())
            }
            return JSONObject().apply {
                put("id", id)
                put("mode", managed.mode)
                put("fps", dec.currentFps)
                put("framesDecoded", dec.framesDecoded)
                put("width", dec.decodedWidth)
                put("height", dec.decodedHeight)
            }
        }

        val player = managed.player ?: throw IllegalStateException("Video '$id' player not initialized yet")

        when (params.optString("action", "").lowercase()) {
            "play" -> player.play()
            "pause" -> player.pause()
            "stop" -> player.stop()
            "seek" -> player.seekTo(params.optLong("positionMs", 0L).coerceAtLeast(0L))
        }
        if (params.has("volume")) {
            player.volume = params.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        }
        if (params.has("loop")) {
            player.repeatMode = if (params.optBoolean("loop")) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }
        if (params.has("speed")) {
            player.setPlaybackSpeed(params.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 4.0f))
        }
        if (params.has("url")) {
            val url = bridge.resolveUrl(params.optString("url"))
            managed.url = url
            player.setMediaItem(MediaItem.fromUri(url))
            player.prepare()
            player.play()
        }

        return JSONObject().apply {
            put("id", id)
            put("mode", managed.mode)
            put("positionMs", player.currentPosition)
            put("durationMs", player.duration.coerceAtLeast(0L))
            put("isPlaying", player.isPlaying)
        }
    }

    fun destroy(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = videosById.remove(id) ?: throw NoSuchElementException("Video '$id' not found")
        videosByRegId.remove(managed.regId)
        usedSlots[managed.slotIndex] = false
        motionSystem?.clearEntityMotion(id)
        managed.streamDecoder?.stop()
        managed.streamDecoder = null
        managed.player?.release()
        managed.player = null
        managed.entity?.destroy()
        managed.entity = null
        return JSONObject().put("id", id).put("destroyed", true)
    }

    fun clearAll(): Int {
        val ids = videosById.keys.toList()
        ids.forEach { runCatching { destroy(JSONObject().put("id", it)) } }
        return ids.size
    }
}

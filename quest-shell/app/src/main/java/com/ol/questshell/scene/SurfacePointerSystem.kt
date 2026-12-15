package com.ol.questshell.scene

import android.os.SystemClock
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Query
import com.meta.spatial.core.SystemBase
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.toolkit.AvatarBody
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.meta.spatial.toolkit.Visible
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Native 90 Hz raycast pointer, click, drag, right-click, and thumbstick scroll
 * for interactive VideoSurfaceManager OpenXR panels (`pointerInput = true`).
 */
class SurfacePointerSystem(
    private val videoSurfaceManager: VideoSurfaceManager,
    private val panelManager: PanelManager,
    private val universalGrabSystem: UniversalGrabSystem,
    private val hapticsTrigger: (hand: String, amplitude: Float, durationMs: Int) -> Unit
) : SystemBase() {

    private data class SidePointerState(
        var activeVideoId: String? = null,
        var activeMonitorIndex: Int = 0,
        var leftDown: Boolean = false,
        var rightDown: Boolean = false,
        var prevTrigDown: Boolean = false,
        var prevRightDown: Boolean = false,
        var lastU: Float = 0.5f,
        var lastV: Float = 0.5f,
        var lastMoveMs: Long = 0L,
        var lastWheelMs: Long = 0L
    )

    private val sideStates = mapOf(
        "left" to SidePointerState(),
        "right" to SidePointerState()
    )

    override fun execute() {
        val pointerVideos = videoSurfaceManager.getPointerVideos()
        if (pointerVideos.isEmpty()) {
            releaseAllActiveButtons()
            return
        }

        val body = Query.where { has(AvatarBody.id) }.eval().firstOrNull()?.tryGetComponent<AvatarBody>() ?: return
        val visiblePanels = panelManager.getVisiblePanels()
        val nowMs = SystemClock.uptimeMillis()

        processSide("left", body.leftHand, pointerVideos, visiblePanels, nowMs)
        processSide("right", body.rightHand, pointerVideos, visiblePanels, nowMs)
    }

    private fun releaseAllActiveButtons() {
        for (st in sideStates.values) {
            val vidId = st.activeVideoId
            if (vidId != null) {
                if (st.leftDown) {
                    sendMouse(vidId, "mouse.up", st.lastU, st.lastV, st.activeMonitorIndex, "left")
                }
                if (st.rightDown) {
                    sendMouse(vidId, "mouse.up", st.lastU, st.lastV, st.activeMonitorIndex, "right")
                }
            }
            st.leftDown = false
            st.rightDown = false
            st.prevTrigDown = false
            st.prevRightDown = false
            st.activeVideoId = null
        }
    }

    private fun processSide(
        side: String,
        handEntity: Entity,
        videos: List<ManagedVideo>,
        panels: List<Triple<String, Entity, Pair<Float, Float>>>,
        nowMs: Long
    ) {
        val st = sideStates[side] ?: return
        val ctrl = handEntity.tryGetComponent<Controller>()
        val handPose = handEntity.tryGetComponent<Transform>()?.transform
        if (ctrl == null || !ctrl.isActive || handPose == null) {
            releaseSideButtons(st)
            return
        }

        if (universalGrabSystem.isGrabbing(side)) {
            releaseSideButtons(st)
            return
        }

        val origin = handPose.t
        val dir = normalize(handPose.q * Vector3(0f, 0f, 1f))

        // Raycast all pointer-enabled visible video surfaces
        var hitVideo: ManagedVideo? = null
        var hitT = Float.MAX_VALUE
        var hitU = 0.5f
        var hitV = 0.5f

        for (v in videos) {
            val ent = v.entity ?: continue
            if (ent.tryGetComponent<Visible>()?.isVisible == false) continue
            val (wPose, wScale) = worldTransformOf(ent)
            val scaledW = v.width * abs(wScale.x).coerceAtLeast(0.05f)
            val scaledH = v.height * abs(wScale.y).coerceAtLeast(0.05f)

            val normal = wPose.q * Vector3(0f, 0f, 1f)
            val denom = dot(dir, normal)
            if (abs(denom) <= 1e-4f) continue
            val t = dot(wPose.t - origin, normal) / denom
            if (t !in 0.02f..12.0f || t >= hitT) continue

            val worldPt = origin + dir * t
            val lh = wPose.q.inverse() * (worldPt - wPose.t)
            if (abs(lh.x) <= scaledW * 0.5f && abs(lh.y) <= scaledH * 0.5f) {
                hitT = t
                hitVideo = v
                val rawU = (lh.x / scaledW) + 0.5f
                hitU = (if (v.flipX) 1f - rawU else rawU).coerceIn(0f, 1f)
                hitV = (0.5f - (lh.y / scaledH)).coerceIn(0f, 1f)
            }
        }

        // Occlusion test: if a closer WebView panel (e.g., child toolbar or control dock) sits in front, defer to it
        if (hitVideo != null) {
            for ((_, pEnt, dims) in panels) {
                val (pPose, pScale) = worldTransformOf(pEnt)
                val pW = dims.first * abs(pScale.x).coerceAtLeast(0.05f)
                val pH = dims.second * abs(pScale.y).coerceAtLeast(0.05f)
                val pNormal = pPose.q * Vector3(0f, 0f, 1f)
                val denom = dot(dir, pNormal)
                if (abs(denom) <= 1e-4f) continue
                val tPanel = dot(pPose.t - origin, pNormal) / denom
                if (tPanel in 0.02f..(hitT - 0.008f)) {
                    val wPt = origin + dir * tPanel
                    val lh = pPose.q.inverse() * (wPt - pPose.t)
                    if (abs(lh.x) <= pW * 0.5f && abs(lh.y) <= pH * 0.5f) {
                        hitVideo = null
                        break
                    }
                }
            }
        }

        val btn = ctrl.buttonState
        val isHand = ctrl.type == ControllerType.HAND
        val trigMask = if (side == "left") ButtonBits.ButtonTriggerL else ButtonBits.ButtonTriggerR
        val rClickMask = if (side == "left") ButtonBits.ButtonY else ButtonBits.ButtonA
        val trigDown = (btn and trigMask) != 0
        val rClickDown = !isHand && ((btn and rClickMask) != 0)

        val trigPressedEdge = trigDown && !st.prevTrigDown
        val trigReleasedEdge = !trigDown && st.prevTrigDown
        val rightPressedEdge = rClickDown && !st.prevRightDown
        val rightReleasedEdge = !rClickDown && st.prevRightDown
        st.prevTrigDown = trigDown
        st.prevRightDown = rClickDown

        // Hover / drag movement
        if (hitVideo != null) {
            val movedEnough = abs(hitU - st.lastU) > 0.0005f || abs(hitV - st.lastV) > 0.0005f || st.activeVideoId != hitVideo.id
            if (nowMs - st.lastMoveMs >= 8L && (movedEnough || st.leftDown || st.rightDown)) {
                st.lastMoveMs = nowMs
                st.lastU = hitU
                st.lastV = hitV
                if (!st.leftDown && !st.rightDown) {
                    st.activeVideoId = hitVideo.id
                    st.activeMonitorIndex = hitVideo.monitorIndex
                }
                val targetId = st.activeVideoId ?: hitVideo.id
                val targetMon = if (st.leftDown || st.rightDown) st.activeMonitorIndex else hitVideo.monitorIndex
                sendMouse(targetId, "mouse.move", hitU, hitV, targetMon)
            }
        }

        if (trigPressedEdge && hitVideo != null) {
            st.activeVideoId = hitVideo.id
            st.activeMonitorIndex = hitVideo.monitorIndex
            st.lastU = hitU
            st.lastV = hitV
            st.leftDown = true
            sendMouse(hitVideo.id, "mouse.down", hitU, hitV, hitVideo.monitorIndex, "left")
            hapticsTrigger(side, 0.22f, 14)
        } else if (trigReleasedEdge && st.leftDown) {
            val targetId = st.activeVideoId
            val u = if (hitVideo != null && hitVideo.id == targetId) hitU else st.lastU
            val v = if (hitVideo != null && hitVideo.id == targetId) hitV else st.lastV
            if (targetId != null) {
                sendMouse(targetId, "mouse.up", u, v, st.activeMonitorIndex, "left")
            }
            st.leftDown = false
            if (!st.rightDown && hitVideo == null) st.activeVideoId = null
        }

        if (rightPressedEdge && hitVideo != null) {
            st.activeVideoId = hitVideo.id
            st.activeMonitorIndex = hitVideo.monitorIndex
            st.lastU = hitU
            st.lastV = hitV
            st.rightDown = true
            sendMouse(hitVideo.id, "mouse.down", hitU, hitV, hitVideo.monitorIndex, "right")
            hapticsTrigger(side, 0.28f, 18)
        } else if (rightReleasedEdge && st.rightDown) {
            val targetId = st.activeVideoId
            val u = if (hitVideo != null && hitVideo.id == targetId) hitU else st.lastU
            val v = if (hitVideo != null && hitVideo.id == targetId) hitV else st.lastV
            if (targetId != null) {
                sendMouse(targetId, "mouse.up", u, v, st.activeMonitorIndex, "right")
            }
            st.rightDown = false
            if (!st.leftDown && hitVideo == null) st.activeVideoId = null
        }

        // Thumbstick vertical scroll while hovering video surface
        if (hitVideo != null && !isHand) {
            val upMask = if (side == "left") ButtonBits.ButtonThumbLU else ButtonBits.ButtonThumbRU
            val downMask = if (side == "left") ButtonBits.ButtonThumbLD else ButtonBits.ButtonThumbRD
            val delta = when {
                (btn and upMask) != 0 -> 120
                (btn and downMask) != 0 -> -120
                else -> 0
            }
            if (delta != 0 && nowMs - st.lastWheelMs >= 85L) {
                st.lastWheelMs = nowMs
                val json = JSONObject().apply {
                    put("type", "mouse.wheel")
                    put("delta", delta)
                    put("monitorIndex", hitVideo.monitorIndex)
                }.toString()
                videoSurfaceManager.sendPointerJson(hitVideo.id, json)
            }
        }
    }

    private fun releaseSideButtons(st: SidePointerState) {
        val vidId = st.activeVideoId
        if (vidId != null) {
            if (st.leftDown) sendMouse(vidId, "mouse.up", st.lastU, st.lastV, st.activeMonitorIndex, "left")
            if (st.rightDown) sendMouse(vidId, "mouse.up", st.lastU, st.lastV, st.activeMonitorIndex, "right")
        }
        st.leftDown = false
        st.rightDown = false
        st.prevTrigDown = false
        st.prevRightDown = false
        st.activeVideoId = null
    }

    private fun sendMouse(videoId: String, type: String, u: Float, v: Float, monitorIndex: Int, button: String? = null) {
        val json = JSONObject().apply {
            put("type", type)
            put("x", u.toDouble())
            put("y", v.toDouble())
            put("monitorIndex", monitorIndex)
            if (button != null) put("button", button)
        }.toString()
        videoSurfaceManager.sendPointerJson(videoId, json)
    }

    private fun worldTransformOf(entity: Entity): Pair<Pose, Vector3> {
        val chain = ArrayList<Entity>(4)
        var cur: Entity? = entity
        var guard = 0
        while (cur != null && guard < 8) {
            chain.add(cur)
            cur = cur.tryGetComponent<TransformParent>()?.entity
            guard++
        }
        var accPose = Pose(Vector3(0f, 0f, 0f), Quaternion(1f, 0f, 0f, 0f))
        var accScale = Vector3(1f, 1f, 1f)
        for (i in chain.size - 1 downTo 0) {
            val e = chain[i]
            val localPose = e.tryGetComponent<Transform>()?.transform ?: Pose()
            val localScale = e.tryGetComponent<Scale>()?.scale ?: Vector3(1f, 1f, 1f)
            val scaledOffset = Vector3(
                localPose.t.x * accScale.x,
                localPose.t.y * accScale.y,
                localPose.t.z * accScale.z
            )
            accPose = Pose(
                accPose.t + (accPose.q * scaledOffset),
                (accPose.q * localPose.q).normalize()
            )
            accScale = Vector3(
                accScale.x * localScale.x,
                accScale.y * localScale.y,
                accScale.z * localScale.z
            )
        }
        return accPose to accScale
    }

    private fun dot(a: Vector3, b: Vector3): Float = a.x * b.x + a.y * b.y + a.z * b.z
    private fun len(a: Vector3): Float = sqrt(a.x * a.x + a.y * a.y + a.z * a.z)
    private fun normalize(a: Vector3): Vector3 {
        val l = len(a).coerceAtLeast(1e-5f)
        return Vector3(a.x / l, a.y / l, a.z / l)
    }
}

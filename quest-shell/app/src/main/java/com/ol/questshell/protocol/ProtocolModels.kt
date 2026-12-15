package com.ol.questshell.protocol

import android.graphics.Color
import com.meta.spatial.core.Color4
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

object ProtocolModels {
    const val PROTOCOL_VERSION = 1
    const val STREAM_MIC_PCM: Byte = 0x01
    const val STREAM_CAMERA_JPEG: Byte = 0x02

    fun packBinaryFrame(streamType: Byte, timestampMs: Long, payload: ByteArray, length: Int = payload.size): ByteArray {
        val buf = ByteBuffer.allocate(9 + length).order(ByteOrder.BIG_ENDIAN)
        buf.put(streamType)
        buf.putLong(timestampMs)
        buf.put(payload, 0, length)
        return buf.array()
    }

    fun okResponse(id: String, data: JSONObject = JSONObject()): String {
        return JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("type", "res")
            put("id", id)
            put("ok", true)
            put("data", data)
            put("error", JSONObject.NULL)
        }.toString()
    }

    fun errorResponse(id: String, code: String, message: String): String {
        return JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("type", "res")
            put("id", id)
            put("ok", false)
            put("data", JSONObject.NULL)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
        }.toString()
    }

    fun eventMessage(event: String, data: JSONObject = JSONObject(), ts: Long = System.currentTimeMillis()): String {
        return JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("type", "evt")
            put("event", event)
            put("ts", ts)
            put("data", data)
        }.toString()
    }

    fun parseVector3(arr: JSONArray?, default: Vector3 = Vector3(0f, 0f, 0f)): Vector3 {
        if (arr == null || arr.length() < 3) return default
        return Vector3(
            arr.optDouble(0, default.x.toDouble()).toFloat(),
            arr.optDouble(1, default.y.toDouble()).toFloat(),
            arr.optDouble(2, default.z.toDouble()).toFloat()
        )
    }

    /**
     * Parses JSON quaternion [x, y, z, w] into Meta Spatial SDK Quaternion(w, x, y, z).
     */
    fun parseQuaternion(arr: JSONArray?, default: Quaternion = Quaternion(1f, 0f, 0f, 0f)): Quaternion {
        if (arr == null || arr.length() < 4) return default
        val x = arr.optDouble(0, 0.0).toFloat()
        val y = arr.optDouble(1, 0.0).toFloat()
        val z = arr.optDouble(2, 0.0).toFloat()
        val w = arr.optDouble(3, 1.0).toFloat()
        return Quaternion(w, x, y, z).normalize()
    }

    /**
     * Converts Euler angles in degrees [pitch, yaw, roll] to Quaternion(w, x, y, z).
     */
    fun eulerDegToQuaternion(euler: JSONArray): Quaternion {
        val pitchRad = Math.toRadians(euler.optDouble(0, 0.0)) * 0.5
        val yawRad = Math.toRadians(euler.optDouble(1, 0.0)) * 0.5
        val rollRad = Math.toRadians(euler.optDouble(2, 0.0)) * 0.5

        val cx = cos(pitchRad)
        val sx = sin(pitchRad)
        val cy = cos(yawRad)
        val sy = sin(yawRad)
        val cz = cos(rollRad)
        val sz = sin(rollRad)

        val w = (cx * cy * cz + sx * sy * sz).toFloat()
        val x = (sx * cy * cz - cx * sy * sz).toFloat()
        val y = (cx * sy * cz + sx * cy * sz).toFloat()
        val z = (cx * cy * sz - sx * sy * cz).toFloat()
        return Quaternion(w, x, y, z).normalize()
    }

    fun parsePose(obj: JSONObject?, default: Pose = Pose(Vector3(0f, 1.35f, 1.5f), Quaternion(1f, 0f, 0f, 0f))): Pose {
        if (obj == null) return default
        val pos = parseVector3(obj.optJSONArray("position"), default.t)
        val rot = when {
            obj.has("rotation") && obj.optJSONArray("rotation") != null ->
                parseQuaternion(obj.optJSONArray("rotation"), default.q)
            obj.has("euler") && obj.optJSONArray("euler") != null ->
                eulerDegToQuaternion(obj.getJSONArray("euler"))
            else -> default.q
        }
        return Pose(pos, rot)
    }

    fun parseScale(raw: Any?, default: Vector3 = Vector3(1f, 1f, 1f)): Vector3 {
        return when (raw) {
            is Number -> {
                val s = raw.toFloat()
                Vector3(s, s, s)
            }
            is JSONArray -> parseVector3(raw, default)
            else -> default
        }
    }

    fun poseToJson(pose: Pose): JSONObject {
        return JSONObject().apply {
            put("position", vector3ToJson(pose.t))
            put("rotation", JSONArray().apply {
                put(pose.q.x.toDouble())
                put(pose.q.y.toDouble())
                put(pose.q.z.toDouble())
                put(pose.q.w.toDouble())
            })
        }
    }

    fun vector3ToJson(v: Vector3): JSONArray {
        return JSONArray().apply {
            put(v.x.toDouble())
            put(v.y.toDouble())
            put(v.z.toDouble())
        }
    }

    fun parseAndroidColor(raw: Any?, fallback: Int = Color.parseColor("#38bdf8")): Color {
        return when (raw) {
            is String -> Color.valueOf(Color.parseColor(raw))
            is JSONArray -> {
                val r = raw.optDouble(0, 1.0).toFloat().coerceIn(0f, 1f)
                val g = raw.optDouble(1, 1.0).toFloat().coerceIn(0f, 1f)
                val b = raw.optDouble(2, 1.0).toFloat().coerceIn(0f, 1f)
                val a = raw.optDouble(3, 1.0).toFloat().coerceIn(0f, 1f)
                Color.valueOf(r, g, b, a)
            }
            else -> Color.valueOf(fallback)
        }
    }

    fun parseColor4(raw: Any?, fallback: Color4 = Color4(0.22f, 0.74f, 0.97f, 1f)): Color4 {
        val c = parseAndroidColor(raw, Color.argb(
            (fallback.alpha * 255).toInt(),
            (fallback.red * 255).toInt(),
            (fallback.green * 255).toInt(),
            (fallback.blue * 255).toInt()
        ))
        return Color4(c.red(), c.green(), c.blue(), c.alpha())
    }
}

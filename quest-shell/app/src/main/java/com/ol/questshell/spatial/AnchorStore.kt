package com.ol.questshell.spatial

import android.content.Context
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import org.json.JSONArray
import org.json.JSONObject

data class SavedAnchorRecord(
    val id: String,
    val label: String,
    val roomUuid: String?,
    val pose: Pose,
    val persistenceMode: String,
    val createdAt: Long
)

class AnchorStore(context: Context) {
    private val prefs = context.getSharedPreferences("quest_shell_anchors", Context.MODE_PRIVATE)
    private val key = "anchors_v1"

    fun loadAll(): MutableMap<String, SavedAnchorRecord> {
        val raw = prefs.getString(key, "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = linkedMapOf<String, SavedAnchorRecord>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            if (id.isBlank()) continue
            val posArr = obj.optJSONArray("pos")
            val rotArr = obj.optJSONArray("rot")
            val pos = if (posArr != null && posArr.length() >= 3) {
                Vector3(posArr.getDouble(0).toFloat(), posArr.getDouble(1).toFloat(), posArr.getDouble(2).toFloat())
            } else Vector3(0f, 1.4f, -1.5f)
            val rot = if (rotArr != null && rotArr.length() >= 4) {
                Quaternion(
                    rotArr.getDouble(3).toFloat(),
                    rotArr.getDouble(0).toFloat(),
                    rotArr.getDouble(1).toFloat(),
                    rotArr.getDouble(2).toFloat()
                )
            } else Quaternion(1f, 0f, 0f, 0f)

            out[id] = SavedAnchorRecord(
                id = id,
                label = obj.optString("label", id),
                roomUuid = obj.optString("roomUuid", "").takeIf { it.isNotBlank() },
                pose = Pose(pos, rot),
                persistenceMode = obj.optString("persistenceMode", "local_floor"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
        }
        return out
    }

    fun saveAll(records: Collection<SavedAnchorRecord>) {
        val arr = JSONArray()
        for (r in records) {
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("label", r.label)
                put("roomUuid", r.roomUuid ?: "")
                put("persistenceMode", r.persistenceMode)
                put("createdAt", r.createdAt)
                put("pos", JSONArray().apply {
                    put(r.pose.t.x.toDouble())
                    put(r.pose.t.y.toDouble())
                    put(r.pose.t.z.toDouble())
                })
                put("rot", JSONArray().apply {
                    put(r.pose.q.x.toDouble())
                    put(r.pose.q.y.toDouble())
                    put(r.pose.q.z.toDouble())
                    put(r.pose.q.w.toDouble())
                })
            })
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}

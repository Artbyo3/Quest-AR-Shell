package com.ol.questshell.hardware

import com.meta.spatial.core.Hand
import com.meta.spatial.core.SpatialInterface
import org.json.JSONObject

class HapticsManager(
    private val spatialProvider: () -> SpatialInterface
) {
    fun trigger(params: JSONObject): JSONObject {
        val handStr = params.optString("hand", "both").lowercase()
        val amplitude = params.optDouble("amplitude", 0.4).toFloat().coerceIn(0f, 1f)
        val durationMs = params.optLong("durationMs", 50L).coerceIn(5L, 2000L)
        val durationNs = durationMs * 1_000_000L
        val frequency = params.optDouble("frequencyHz", 160.0).toFloat().coerceIn(10f, 500f)

        val spatial = spatialProvider()
        val hands = when (handStr) {
            "left" -> listOf(Hand.LEFT)
            "right" -> listOf(Hand.RIGHT)
            else -> listOf(Hand.LEFT, Hand.RIGHT)
        }
        for (h in hands) {
            spatial.applyHapticFeedback(h, amplitude, durationNs, frequency)
        }

        return JSONObject().apply {
            put("hand", handStr)
            put("amplitude", amplitude.toDouble())
            put("durationMs", durationMs)
            put("frequencyHz", frequency.toDouble())
        }
    }
}

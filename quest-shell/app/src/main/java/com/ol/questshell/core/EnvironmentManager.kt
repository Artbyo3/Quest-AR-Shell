package com.ol.questshell.core

import android.graphics.Color
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Lut
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.EnvironmentDepthMode
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SceneLight
import com.meta.spatial.runtime.SceneLightType
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneMesh
import com.meta.spatial.runtime.SceneTexture
import com.meta.spatial.toolkit.MeshCreationSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.Visible
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class ManagedLight(
    val id: String,
    val light: SceneLight,
    var type: SceneLightType,
    var position: Vector3,
    var direction: Vector3,
    var range: Float,
    var color: Vector3,
    var intensity: Float,
    var spotOuterAngle: Float,
    var spotInnerAngle: Float,
    var castsShadow: Boolean
)

class EnvironmentManager(
    private val scene: Scene,
    private val bridge: BridgeClient,
    private val runOnMain: (() -> Unit) -> Unit,
    private val meshCreationSystemProvider: () -> MeshCreationSystem?
) {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var skyboxEntity: Entity? = null
    private val lights = ConcurrentHashMap<String, ManagedLight>()

    var passthroughEnabled: Boolean = true
        private set
    var depthOcclusionEnabled: Boolean = false
        private set
    var depthMode: String = "off"
        private set

    fun initDefaults() {
        scene.setReferenceSpace(ReferenceSpace.LOCAL_FLOOR)
        scene.enablePassthrough(true)
        passthroughEnabled = true
    }

    fun setPassthrough(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        scene.enablePassthrough(enabled)
        passthroughEnabled = enabled
        skyboxEntity?.setComponent(Visible(!enabled))
        return JSONObject().put("passthrough", passthroughEnabled)
    }

    fun setDepthOcclusion(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", false)
        scene.enableEnvironmentDepth(enabled)
        scene.setEnvironmentDepthMode(if (enabled) EnvironmentDepthMode.OCCLUSION else EnvironmentDepthMode.OFF)
        depthOcclusionEnabled = enabled
        depthMode = if (enabled) "occlusion" else "off"
        return JSONObject().put("depthOcclusion", depthOcclusionEnabled).put("mode", depthMode)
    }

    fun setDepthMode(params: JSONObject): JSONObject {
        val modeStr = params.optString("mode", "off").lowercase()
        val mode = when (modeStr) {
            "occlusion" -> EnvironmentDepthMode.OCCLUSION
            "texture_only" -> EnvironmentDepthMode.TEXTURE_ONLY
            else -> EnvironmentDepthMode.OFF
        }
        scene.enableEnvironmentDepth(mode != EnvironmentDepthMode.OFF)
        scene.setEnvironmentDepthMode(mode)
        depthMode = modeStr
        depthOcclusionEnabled = (mode == EnvironmentDepthMode.OCCLUSION)
        return JSONObject().put("mode", depthMode).put("depthOcclusion", depthOcclusionEnabled)
    }

    fun setPassthroughLut(params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        if (!enabled) {
            // Identity LUT
            val lut = buildLut(floatArrayOf(1f, 1f, 1f), 1.0f, 1.0f)
            scene.setPassthroughLUT(lut)
            return JSONObject().put("lutEnabled", false)
        }
        val tintArr = params.optJSONArray("tint")
        val tint = if (tintArr != null && tintArr.length() >= 3) {
            floatArrayOf(
                tintArr.optDouble(0, 1.0).toFloat(),
                tintArr.optDouble(1, 1.0).toFloat(),
                tintArr.optDouble(2, 1.0).toFloat()
            )
        } else floatArrayOf(1f, 1f, 1f)
        val brightness = params.optDouble("brightness", 1.0).toFloat()
        val contrast = params.optDouble("contrast", 1.0).toFloat()
        val lut = buildLut(tint, brightness, contrast)
        scene.setPassthroughLUT(lut)
        return JSONObject().put("lutEnabled", true)
    }

    private fun buildLut(tint: FloatArray, brightness: Float, contrast: Float): Lut {
        val dim = 16
        val lut = Lut(dim)
        val maxIdx = (dim - 1).toFloat()
        for (r in 0 until dim) {
            for (g in 0 until dim) {
                for (b in 0 until dim) {
                    val nr = (((r / maxIdx) - 0.5f) * contrast + 0.5f) * brightness * tint[0]
                    val ng = (((g / maxIdx) - 0.5f) * contrast + 0.5f) * brightness * tint[1]
                    val nb = (((b / maxIdx) - 0.5f) * contrast + 0.5f) * brightness * tint[2]
                    val or = (nr.coerceIn(0f, 1f) * 255f).toInt()
                    val og = (ng.coerceIn(0f, 1f) * 255f).toInt()
                    val ob = (nb.coerceIn(0f, 1f) * 255f).toInt()
                    lut.setMapping(r, g, b, or, og, ob)
                }
            }
        }
        return lut
    }

    fun setIbl(params: JSONObject): JSONObject {
        val path = params.optString("path", "").ifBlank {
            throw IllegalArgumentException("Missing 'path' for env.setIbl")
        }
        scene.updateIBLEnvironment(path)
        return JSONObject().put("iblPath", path)
    }

    fun setLighting(params: JSONObject): JSONObject {
        val ambient = ProtocolModels.parseVector3(params.optJSONArray("ambientColor"), Vector3(0.4f, 0.4f, 0.4f))
        val sunColor = ProtocolModels.parseVector3(params.optJSONArray("sunColor"), Vector3(1f, 1f, 1f))
        val sunDir = ProtocolModels.parseVector3(params.optJSONArray("sunDirection"), Vector3(0.3f, -1f, -0.4f))
        val envIntensity = params.optDouble("environmentIntensity", 1.0).toFloat()
        scene.setLightingEnvironment(ambient, sunColor, sunDir, envIntensity)
        return JSONObject().put("ok", true)
    }

    fun createLight(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "lgt-${UUID.randomUUID().toString().take(8)}" }
        lights.remove(id)?.light?.destroy()

        val typeStr = params.optString("type", "point").lowercase()
        val pos = ProtocolModels.parseVector3(params.optJSONArray("position"), Vector3(0f, 1.5f, 1.5f))
        val dir = ProtocolModels.parseVector3(params.optJSONArray("direction"), Vector3(0f, -1f, 0f)).normalize()
        val range = params.optDouble("range", 5.0).toFloat().coerceIn(0.2f, 50f)
        val color = ProtocolModels.parseVector3(params.optJSONArray("color"), Vector3(1f, 0.85f, 0.65f))
        val intensity = params.optDouble("intensity", 2.0).toFloat().coerceIn(0f, 20f)
        val spotOuter = params.optDouble("spotOuterAngle", 45.0).toFloat()
        val spotInner = params.optDouble("spotInnerAngle", 25.0).toFloat()
        val castsShadow = params.optBoolean("castsShadow", false)

        val type = if (typeStr == "spot") SceneLightType.Spot else SceneLightType.Point
        val sceneLight = if (type == SceneLightType.Spot) {
            SceneLight.createSpotLight(pos, dir, range, color, intensity, spotOuter, spotInner, castsShadow)
        } else {
            SceneLight.createPointLight(pos, range, color, intensity, castsShadow)
        } ?: throw IllegalStateException("Failed to create $typeStr light")
        lights[id] = ManagedLight(id, sceneLight, type, pos, dir, range, color, intensity, spotOuter, spotInner, castsShadow)
        return JSONObject().put("id", id).put("type", typeStr)
    }

    fun updateLight(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val ml = lights[id] ?: throw NoSuchElementException("Light '$id' not found")
        if (params.has("enabled")) {
            ml.light.setEnabled(params.optBoolean("enabled", true))
        }
        if (params.has("position")) ml.position = ProtocolModels.parseVector3(params.optJSONArray("position"), ml.position)
        if (params.has("direction")) ml.direction = ProtocolModels.parseVector3(params.optJSONArray("direction"), ml.direction).normalize()
        if (params.has("range")) ml.range = params.optDouble("range", ml.range.toDouble()).toFloat()
        if (params.has("color")) ml.color = ProtocolModels.parseVector3(params.optJSONArray("color"), ml.color)
        if (params.has("intensity")) ml.intensity = params.optDouble("intensity", ml.intensity.toDouble()).toFloat()
        if (params.has("castsShadow")) ml.castsShadow = params.optBoolean("castsShadow", ml.castsShadow)

        ml.light.update(ml.position, ml.range, ml.color, ml.intensity, ml.direction, ml.spotOuterAngle, ml.spotInnerAngle, ml.type, ml.castsShadow)
        return JSONObject().put("id", id).put("ok", true)
    }

    fun setLightPosition(id: String, pos: Vector3) {
        val ml = lights[id] ?: return
        ml.position = pos
        ml.light.update(ml.position, ml.range, ml.color, ml.intensity, ml.direction, ml.spotOuterAngle, ml.spotInnerAngle, ml.type, ml.castsShadow)
    }

    fun destroyLight(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val ml = lights.remove(id) ?: throw NoSuchElementException("Light '$id' not found")
        ml.light.destroy()
        return JSONObject().put("id", id).put("destroyed", true)
    }

    fun clearAllLights(): Int {
        val n = lights.size
        lights.values.forEach { runCatching { it.light.destroy() } }
        lights.clear()
        return n
    }

    fun drawDebugLine(params: JSONObject): JSONObject {
        val from = ProtocolModels.parseVector3(params.optJSONArray("from"), Vector3(0f, 1f, 0f))
        val to = ProtocolModels.parseVector3(params.optJSONArray("to"), Vector3(0f, 1f, 1f))
        val color = ProtocolModels.parseAndroidColor(params.opt("color"), Color.CYAN)
        val frames = params.optInt("frames", 30).coerceIn(1, 1000)
        scene.drawDebugLine(from, to, color, frames)
        return JSONObject().put("ok", true)
    }

    fun setSkybox(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        if (params.optBoolean("clear", false)) {
            skyboxEntity?.destroy()
            skyboxEntity = null
            onDone(Result.success(JSONObject().put("cleared", true)))
            return
        }

        val radius = params.optDouble("radius", 80.0).toFloat()
        val textureUrl = params.optString("textureUrl", "").takeIf { it.isNotBlank() }
        val color = ProtocolModels.parseAndroidColor(params.opt("color"), Color.rgb(12, 16, 28))

        if (textureUrl != null) {
            ioExecutor.execute {
                try {
                    val file = bridge.downloadToCache(textureUrl, forceRefresh = false)
                    runOnMain {
                        try {
                            val tex = SceneTexture.loadFile(file.absolutePath)
                                ?: throw IllegalStateException("Failed to load skybox texture: ${file.name}")
                            applySkyboxTexture(tex, radius)
                            onDone(Result.success(JSONObject().put("radius", radius).put("texture", file.name)))
                        } catch (e: Exception) {
                            onDone(Result.failure(e))
                        }
                    }
                } catch (e: Exception) {
                    runOnMain { onDone(Result.failure(e)) }
                }
            }
        } else {
            val tex = SceneTexture(color)
            applySkyboxTexture(tex, radius)
            onDone(Result.success(JSONObject().put("radius", radius)))
        }
    }

    private fun applySkyboxTexture(texture: SceneTexture, radius: Float) {
        skyboxEntity?.destroy()
        val mat = SceneMaterial(texture, AlphaMode.OPAQUE).apply { setUnlit(true) }
        val mesh = SceneMesh.skybox(radius, mat)
        val ent = Entity.create(listOf(Transform(Pose()), Visible(!passthroughEnabled)))
        meshCreationSystemProvider()?.meshManager?.setMeshForEntityDirectly(ent, mesh)
        skyboxEntity = ent
    }

    fun setViewOrigin(params: JSONObject): JSONObject {
        val pos = ProtocolModels.parseVector3(params.optJSONArray("position"), Vector3(0f, 0f, 0f))
        val yawDeg = params.optDouble("yawDeg", 0.0).toFloat()
        scene.setViewOrigin(pos.x, pos.y, pos.z, yawDeg)
        return JSONObject().put("position", ProtocolModels.vector3ToJson(pos)).put("yawDeg", yawDeg)
    }

    fun shutdown() {
        clearAllLights()
        ioExecutor.shutdownNow()
    }
}

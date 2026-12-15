package com.ol.questshell.scene

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import com.meta.spatial.runtime.PanelShapeConfig
import com.meta.spatial.runtime.PanelShapeType
import com.meta.spatial.toolkit.CylinderShapeOptions
import com.meta.spatial.toolkit.DpPerMeterDisplayOptions
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.GrabbableType
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.ViewPanelRegistration
import com.meta.spatial.toolkit.Visible
import com.ol.questshell.R
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ManagedPanel(
    val id: String,
    val slotIndex: Int,
    val regId: Int,
    var entity: Entity? = null,
    var webView: WebView? = null,
    var sceneObject: PanelSceneObject? = null,
    var width: Float = 1.2f,
    var height: Float = 0.8f,
    var curved: Boolean = false,
    var curveRadius: Float = 2.0f,
    var pendingUrl: String? = null,
    var pendingHtml: String? = null,
    var transparent: Boolean = true,
    var grabbable: Boolean = true,
    var grabMode: String = "universal",
    var isdkMovementType: String = "direct",
    var resizable: Boolean = true
)

class PanelManager(
    private val bridge: BridgeClient,
    private val parentEntityResolver: (String) -> Entity?,
    private val onPanelCreated: (() -> Unit)? = null
) {
    companion object {
        val SLOT_IDS = intArrayOf(
            R.id.dynamic_panel_0, R.id.dynamic_panel_1, R.id.dynamic_panel_2, R.id.dynamic_panel_3,
            R.id.dynamic_panel_4, R.id.dynamic_panel_5, R.id.dynamic_panel_6, R.id.dynamic_panel_7,
            R.id.dynamic_panel_8, R.id.dynamic_panel_9, R.id.dynamic_panel_10, R.id.dynamic_panel_11,
            R.id.dynamic_panel_12, R.id.dynamic_panel_13, R.id.dynamic_panel_14, R.id.dynamic_panel_15
        )

        /**
         * Prevents Chromium SelectPopup from opening an Android TYPE_APPLICATION Dialog on the
         * TYPE_PRESENTATION (2037) WebView WindowContext (which throws Window type mismatch).
         * Renders an accessible in-DOM floating dropdown menu instead.
         */
        private val VR_SELECT_SHIM_JS = """
            (function() {
              if (window.__disableVrSelectShim || window.__vrSelectShimInstalled) return;
              window.__vrSelectShimInstalled = true;
              var activeMenu = null;
              var activeSelect = null;
              function closeMenu() {
                if (activeMenu && activeMenu.parentNode) activeMenu.parentNode.removeChild(activeMenu);
                activeMenu = null;
                activeSelect = null;
              }
              function openMenuFor(sel) {
                if (activeSelect === sel) { closeMenu(); return; }
                closeMenu();
                activeSelect = sel;
                var menu = document.createElement('div');
                menu.id = '__vr_select_popup';
                var r = sel.getBoundingClientRect();
                var top = r.bottom + 4;
                var maxH = Math.min(260, Math.max(120, window.innerHeight - 24));
                if (top + 140 > window.innerHeight && r.top > 140) {
                  top = Math.max(8, r.top - Math.min(maxH, sel.options.length * 38 + 12));
                }
                var left = Math.max(8, Math.min(r.left, window.innerWidth - Math.max(r.width, 220) - 8));
                menu.style.cssText = 'position:fixed;left:' + left + 'px;top:' + top + 'px;min-width:' + Math.max(r.width, 200) + 'px;max-width:420px;max-height:' + maxH + 'px;overflow-y:auto;z-index:2147483647;background:#0f172a;border:1px solid #38bdf8;border-radius:10px;padding:6px;box-shadow:0 12px 32px rgba(0,0,0,0.65);display:flex;flex-direction:column;gap:4px;';
                for (var i = 0; i < sel.options.length; i++) {
                  (function(idx) {
                    var o = sel.options[idx];
                    var btn = document.createElement('button');
                    btn.type = 'button';
                    btn.textContent = (idx === sel.selectedIndex ? '✓ ' : '') + o.textContent;
                    btn.style.cssText = 'text-align:left;padding:8px 10px;border-radius:7px;border:1px solid ' + (idx === sel.selectedIndex ? '#38bdf8' : 'rgba(255,255,255,0.14)') + ';background:' + (idx === sel.selectedIndex ? 'rgba(56,189,248,0.24)' : 'rgba(255,255,255,0.06)') + ';color:#f8fafc;font:600 13px/1.3 sans-serif;cursor:pointer;';
                    btn.addEventListener('click', function(ev) {
                      ev.stopPropagation();
                      sel.selectedIndex = idx;
                      sel.value = o.value;
                      closeMenu();
                      sel.dispatchEvent(new Event('input', { bubbles: true }));
                      sel.dispatchEvent(new Event('change', { bubbles: true }));
                    });
                    menu.appendChild(btn);
                  })(i);
                }
                (document.body || document.documentElement).appendChild(menu);
                activeMenu = menu;
              }
              function intercept(ev) {
                var sel = ev.target && ev.target.closest ? ev.target.closest('select') : null;
                if (sel && !sel.disabled) {
                  ev.preventDefault();
                  ev.stopPropagation();
                  if (document.activeElement === sel) sel.blur();
                  if (ev.type === 'click') openMenuFor(sel);
                  return;
                }
                if (ev.type === 'pointerdown' && activeMenu && (!ev.target || !activeMenu.contains(ev.target))) {
                  closeMenu();
                }
              }
              document.addEventListener('touchstart', intercept, true);
              document.addEventListener('touchend', intercept, true);
              document.addEventListener('pointerdown', intercept, true);
              document.addEventListener('mousedown', intercept, true);
              document.addEventListener('click', intercept, true);
            })();
        """.trimIndent()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val panelsById = ConcurrentHashMap<String, ManagedPanel>()
    private val panelsByRegId = ConcurrentHashMap<Int, ManagedPanel>()
    private val usedSlots = BooleanArray(SLOT_IDS.size)
    @Volatile var motionSystem: MotionSystem? = null

    fun getEntity(id: String): Entity? = panelsById[id]?.entity

    fun getGrabbablePanels(): List<Triple<String, Entity, Pair<Float, Float>>> {
        val list = mutableListOf<Triple<String, Entity, Pair<Float, Float>>>()
        for (p in panelsById.values) {
            val ent = p.entity ?: continue
            if (p.grabbable && (p.grabMode == "universal" || p.grabMode == "both")) {
                list.add(Triple(p.id, ent, p.width to p.height))
            }
        }
        return list
    }

    fun getVisiblePanels(): List<Triple<String, Entity, Pair<Float, Float>>> {
        val list = mutableListOf<Triple<String, Entity, Pair<Float, Float>>>()
        for (p in panelsById.values) {
            val ent = p.entity ?: continue
            if (ent.tryGetComponent<Visible>()?.isVisible != false) {
                list.add(Triple(p.id, ent, p.width to p.height))
            }
        }
        return list
    }

    private fun parseIsdkMovementType(raw: String): IsdkGrabMovementType {
        return when (raw.lowercase()) {
            "billboard" -> IsdkGrabMovementType.Billboard
            "axial_billboard", "axial" -> IsdkGrabMovementType.AxialBillboard
            "none" -> IsdkGrabMovementType.None
            else -> IsdkGrabMovementType.Direct
        }
    }

    private fun applyGrabComponents(entity: Entity, managed: ManagedPanel) {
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
        return SLOT_IDS.mapIndexed { idx, regId ->
            ViewPanelRegistration(
                registrationId = regId,
                dynamicViewCreator = { _, ctx -> createConfiguredWebView(ctx, regId) },
                settingsCreator = { _ ->
                    val managed = panelsByRegId[regId]
                    val w = managed?.width ?: 1.2f
                    val h = managed?.height ?: 0.8f
                    val shape = if (managed?.curved == true) {
                        CylinderShapeOptions(radius = managed.curveRadius, width = w, height = h)
                    } else {
                        QuadShapeOptions(width = w, height = h)
                    }
                    UIPanelSettings(
                        shape = shape,
                        display = DpPerMeterDisplayOptions(dpPerMeter = 1000f, resolutionScale = 1.25f)
                    )
                },
                panelSetupWithRootView = { view, panelSceneObject, _ ->
                    val wv = view as? WebView
                    val managed = panelsByRegId[regId]
                    if (managed != null) {
                        managed.webView = wv
                        managed.sceneObject = panelSceneObject
                        applyPendingContent(managed)
                    }
                }
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(context: Context, regId: Int): View {
        return WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.confirm()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.confirm()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    result?.cancel()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    view?.evaluateJavascript(VR_SELECT_SHIM_JS, null)
                }
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun postMessage(raw: String) {
                    mainHandler.post {
                        val managed = panelsByRegId[regId]
                        val panelId = managed?.id ?: "unknown"
                        val payloadVal: Any = try {
                            JSONObject(raw)
                        } catch (_: Exception) {
                            raw
                        }
                        bridge.sendEvent("panel.message", JSONObject().apply {
                            put("panelId", panelId)
                            put("payload", payloadVal)
                        })
                    }
                }
            }, "QuestPanel")
        }
    }

    private fun applyPendingContent(managed: ManagedPanel) {
        val wv = managed.webView ?: return
        wv.setBackgroundColor(if (managed.transparent) Color.TRANSPARENT else Color.rgb(15, 23, 42))
        managed.pendingUrl?.let { url ->
            wv.loadUrl(url)
            managed.pendingUrl = null
        } ?: managed.pendingHtml?.let { html ->
            wv.loadDataWithBaseURL("${bridge.getServerBaseUrl()}/", html, "text/html", "utf-8", null)
            managed.pendingHtml = null
        }
    }

    fun create(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "panel-${UUID.randomUUID().toString().take(8)}" }

        // Destroy previous panel with same ID if any
        if (panelsById.containsKey(id)) {
            destroy(JSONObject().put("id", id))
        }

        val slotIndex = usedSlots.indexOfFirst { !it }
        if (slotIndex < 0) {
            throw IllegalStateException("All ${SLOT_IDS.size} dynamic panel slots are in use")
        }

        val regId = SLOT_IDS[slotIndex]
        val width = params.optDouble("width", 1.2).toFloat().coerceIn(0.1f, 8.0f)
        val height = params.optDouble("height", 0.8).toFloat().coerceIn(0.1f, 8.0f)
        val curved = params.optBoolean("curved", false)
        val curveRadius = params.optDouble("curveRadius", 2.0).toFloat().coerceIn(0.4f, 20.0f)
        val pose = ProtocolModels.parsePose(params.optJSONObject("pose"))
        val scale = ProtocolModels.parseScale(params.opt("scale"))
        val visible = params.optBoolean("visible", true)
        val grabbable = params.optBoolean("grabbable", true)
        val resizable = params.optBoolean("resizable", grabbable)
        val grabMode = params.optString("grabMode", if (grabbable) "universal" else "none").lowercase()
        val isdkMovementType = params.optString("isdkMovementType", "direct").lowercase()
        val transparent = params.optBoolean("transparent", true)
        val url = params.optString("url", "").takeIf { it.isNotBlank() }?.let { bridge.resolveUrl(it) }
        val html = params.optString("html", "").takeIf { it.isNotBlank() }
        val parentId = params.optString("parentId", "").takeIf { it.isNotBlank() }

        val components = mutableListOf(
            Panel(regId, MeshCollision.LineTest),
            Transform(pose),
            Scale(scale),
            Visible(visible),
            IsdkPanelDimensions(Vector2(width, height))
        )
        if (grabbable && (grabMode == "isdk" || grabMode == "both")) {
            components.add(Grabbable(true, GrabbableType.FACE))
            components.add(
                IsdkGrabbable(
                    enabled = true,
                    grabState = IsdkGrabState.NotGrabbed,
                    movementType = parseIsdkMovementType(isdkMovementType)
                )
            )
            components.add(IsdkPanelResize(enabled = resizable))
            components.add(IsdkPanelGrabHandle())
        }
        val parentEnt = parentId?.let { panelsById[it]?.entity ?: parentEntityResolver(it) }
        if (parentEnt != null) {
            components.add(TransformParent(parentEnt))
        }

        val managed = ManagedPanel(
            id = id,
            slotIndex = slotIndex,
            regId = regId,
            entity = null,
            width = width,
            height = height,
            curved = curved,
            curveRadius = curveRadius,
            pendingUrl = url,
            pendingHtml = html,
            transparent = transparent,
            grabbable = grabbable,
            grabMode = grabMode,
            isdkMovementType = isdkMovementType,
            resizable = resizable
        )
        // Register before Entity.create(components) so settingsCreator & viewCustomizer find it synchronously
        usedSlots[slotIndex] = true
        panelsByRegId[regId] = managed

        val entity = Entity.create(components)
        managed.entity = entity
        panelsById[id] = managed
        onPanelCreated?.invoke()

        return JSONObject().apply {
            put("id", id)
            put("slot", slotIndex)
            put("entityId", entity.id)
            put("pose", ProtocolModels.poseToJson(pose))
        }
    }

    fun update(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = panelsById[id] ?: throw NoSuchElementException("Panel '$id' not found")
        val ent = managed.entity ?: throw IllegalStateException("Panel '$id' has no entity")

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
            managed.grabbable = params.optBoolean("grabbable", true)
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
        if (params.has("parentId")) {
            val pid = params.optString("parentId", "")
            if (pid.isBlank()) {
                ent.tryRemoveComponent<TransformParent>()
            } else {
                val p = panelsById[pid]?.entity ?: parentEntityResolver(pid)
                if (p != null) ent.setComponent(TransformParent(p))
            }
        }
        if (params.has("url")) {
            val u = bridge.resolveUrl(params.optString("url"))
            managed.pendingUrl = u
            managed.webView?.loadUrl(u)
        }
        if (params.has("html")) {
            val h = params.optString("html")
            managed.pendingHtml = h
            managed.webView?.loadDataWithBaseURL("${bridge.getServerBaseUrl()}/", h, "text/html", "utf-8", null)
        }
        if (params.has("evalJs")) {
            val js = params.optString("evalJs")
            managed.webView?.evaluateJavascript(js, null)
        }

        return JSONObject().put("id", id).put("ok", true)
    }

    fun resize(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = panelsById[id] ?: throw NoSuchElementException("Panel '$id' not found")
        val width = params.optDouble("width", managed.width.toDouble()).toFloat().coerceIn(0.1f, 8.0f)
        val height = params.optDouble("height", managed.height.toDouble()).toFloat().coerceIn(0.1f, 8.0f)
        val curved = params.optBoolean("curved", managed.curved)
        val curveRadius = params.optDouble("curveRadius", managed.curveRadius.toDouble()).toFloat().coerceIn(0.4f, 20.0f)
        managed.width = width
        managed.height = height
        managed.curved = curved
        managed.curveRadius = curveRadius

        managed.sceneObject?.let { so ->
            val cfg = so.panelShapeConfig ?: PanelShapeConfig()
            cfg.width = width
            cfg.height = height
            cfg.radiusForCylinderOrSphere = curveRadius
            cfg.panelShapeType = if (curved) PanelShapeType.CYLINDER else PanelShapeType.QUAD
            so.reshape(cfg)
        }
        managed.entity?.setComponent(IsdkPanelDimensions(Vector2(width, height)))
        return JSONObject().put("id", id).put("width", width.toDouble()).put("height", height.toDouble())
    }

    fun destroy(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val managed = panelsById.remove(id) ?: throw NoSuchElementException("Panel '$id' not found")
        panelsByRegId.remove(managed.regId)
        usedSlots[managed.slotIndex] = false
        managed.webView?.destroy()
        managed.entity?.destroy()
        return JSONObject().put("id", id).put("destroyed", true)
    }

    fun list(): JSONObject {
        val arr = JSONArray()
        for (p in panelsById.values) {
            val pose = p.entity?.tryGetComponent<Transform>()?.transform ?: Pose()
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("slot", p.slotIndex)
                put("width", p.width)
                put("height", p.height)
                put("grabMode", p.grabMode)
                put("pose", ProtocolModels.poseToJson(pose))
            })
        }
        return JSONObject().put("panels", arr)
    }

    fun clearAll(): Int {
        val ids = panelsById.keys.toList()
        ids.forEach { runCatching { destroy(JSONObject().put("id", it)) } }
        return ids.size
    }
}

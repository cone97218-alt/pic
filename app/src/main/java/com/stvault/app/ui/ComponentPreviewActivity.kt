package com.stvault.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.stvault.app.R
import com.stvault.app.core.BackgroundRepository
import com.stvault.app.core.ImageDownloader
import com.stvault.app.core.ResourceLibraryRepository
import com.stvault.app.core.VaultRepository
import com.stvault.app.databinding.ActivityComponentPreviewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Sandboxed SillyTavern WebView previewer for:
 * 1. Regex Scripts (auto-synthesized sample or custom test input -> live HTML/CSS render)
 * 2. Tavern Helper / JS-Slash-Runner Scripts (with lightweight Mock Bridge for $, TavernHelper, toastr)
 * 3. Character Greetings rendered with embedded/linked Regex Scripts
 */
class ComponentPreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityComponentPreviewBinding
    private lateinit var vaultRepo: VaultRepository
    private lateinit var libRepo: ResourceLibraryRepository

    private var mode: String = MODE_REGEX
    private var titleText: String = "沙盒预览"
    private var findRegex: String = ""
    private var replaceString: String = ""
    private var scriptCode: String = ""
    private var rawSource: String = ""
    private var greetingText: String = ""
    private var greetingItems: List<Pair<String, String>> = emptyList()
    private var greetingIndex: Int = 0
    private var regexListJson: String = ""
    private var charId: String = ""
    private var presetId: String = ""
    private var linkedThemeId: String = ""
    private var showingSource: Boolean = false
    private var sourcePopulated: Boolean = false
    private var previewDark: Boolean = false
    private data class GreetingThemeBundle(
        val rootVars: String,
        val customCss: String,
        val bodyClassAttr: String,
        val asyncLinks: String
    )

    private var activeGreetingThemeId: String = ""
    private var cachedThemeBundlePair: Pair<String, GreetingThemeBundle>? = null
    private var greetingShellLoaded: Boolean = false
    private var renderJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityComponentPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        vaultRepo = VaultRepository.getInstance(this)
        libRepo = ResourceLibraryRepository.getInstance(this)

        val payload = pendingPayload
        mode = payload?.mode ?: intent.getStringExtra(EXTRA_MODE) ?: MODE_REGEX
        titleText = payload?.title ?: intent.getStringExtra(EXTRA_TITLE) ?: "沙盒预览"
        findRegex = payload?.findRegex ?: ""
        replaceString = payload?.replaceString ?: ""
        scriptCode = payload?.scriptCode ?: ""
        rawSource = payload?.rawSource ?: ""
        greetingItems = payload?.greetingItems ?: emptyList()
        greetingIndex = (payload?.greetingIndex ?: 0).coerceIn(0, (greetingItems.size - 1).coerceAtLeast(0))
        greetingText = if (greetingItems.isNotEmpty()) greetingItems[greetingIndex].second else (payload?.greetingText ?: "")
        regexListJson = payload?.regexListJson ?: ""
        charId = payload?.charId ?: ""
        presetId = payload?.presetId ?: ""
        linkedThemeId = payload?.themeId ?: ""

        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        previewDark = (uiMode == Configuration.UI_MODE_NIGHT_YES)
        updateDayNightLabel()

        binding.tvPreviewName.text = titleText
        binding.btnCloseCompPreview.setOnClickListener { finish() }

        binding.btnPreviewDayNight.setOnClickListener {
            previewDark = !previewDark
            updateDayNightLabel()
            renderCurrentMode()
        }

        binding.btnPreviewModeToggle.setOnClickListener {
            showingSource = !showingSource
            if (showingSource && !sourcePopulated) {
                populateSourceTextLazy()
            }
            binding.scrollSourceView.visibility = if (showingSource) View.VISIBLE else View.GONE
            binding.webCompPreview.visibility = if (showingSource) View.GONE else View.VISIBLE
            binding.btnPreviewModeToggle.text = if (showingSource) "渲染" else "源码"
        }

        if (mode == MODE_GREETING_RENDER && greetingItems.size > 1) {
            binding.boxGreetingNav.visibility = View.VISIBLE
            binding.btnGreetingPrev.setOnClickListener { stepGreeting(-1) }
            binding.btnGreetingNext.setOnClickListener { stepGreeting(1) }
            binding.tvGreetingIndicator.setOnClickListener { showGreetingPickerSheet() }
            updateGreetingNavBar()
        }

        if (mode == MODE_REGEX) {
            binding.btnToggleTestBox.visibility = View.VISIBLE
            val initialSample = greetingText.ifBlank { synthesizeSampleInput(findRegex) }
            binding.etTestInput.setText(initialSample)
            binding.btnToggleTestBox.setOnClickListener {
                val show = binding.boxRegexTest.visibility != View.VISIBLE
                binding.boxRegexTest.visibility = if (show) View.VISIBLE else View.GONE
            }
            binding.btnRunRegexTest.setOnClickListener {
                renderCurrentMode()
            }
        }

        setupWebView()
        renderCurrentMode()
    }

    private fun populateSourceTextLazy() {
        sourcePopulated = true
        val fullSource = rawSource.ifBlank {
            when (mode) {
                MODE_REGEX -> "查找正则：\n$findRegex\n\n替换内容：\n$replaceString"
                MODE_HELPER -> scriptCode
                else -> greetingText
            }
        }
        binding.tvSourceCode.text = if (fullSource.length > 60_000) {
            fullSource.take(60_000) + "\n\n...（源码较长，已截断前 60,000 字符）"
        } else {
            fullSource
        }
    }

    private fun updateGreetingNavBar() {
        if (greetingItems.size <= 1) return
        val label = greetingItems[greetingIndex].first
        binding.tvGreetingIndicator.text = "$label · ${greetingIndex + 1} / ${greetingItems.size} ▾"
    }

    private fun stepGreeting(delta: Int) {
        if (greetingItems.size <= 1) return
        greetingIndex = (greetingIndex + delta + greetingItems.size) % greetingItems.size
        greetingText = greetingItems[greetingIndex].second
        sourcePopulated = false
        if (showingSource) populateSourceTextLazy()
        updateGreetingNavBar()
        updateGreetingContentFast()
    }

    private fun updateGreetingContentFast() {
        if (mode == MODE_GREETING_RENDER && greetingShellLoaded) {
            val quoted = JSONObject.quote(greetingText)
            binding.webCompPreview.evaluateJavascript(
                "(function(){ if(typeof window.__stRenderGreeting==='function'){ window.__stRenderGreeting($quoted); window.scrollTo(0,0); var c=document.getElementById('chat'); if(c) c.scrollTop=0; return 'OK'; } return 'RELOAD'; })();"
            ) { res ->
                if (res == null || !res.contains("OK")) {
                    renderCurrentMode()
                }
            }
        } else {
            renderCurrentMode()
        }
    }

    private fun showGreetingPickerSheet() {
        if (greetingItems.size <= 1) return
        VaultSheets.actionList(
            ctx = this,
            title = "切换开场白 (${greetingItems.size})",
            actions = greetingItems.mapIndexed { idx, (label, txt) ->
                SheetAction(
                    label = label,
                    subtitle = txt.take(40).replace('\n', ' '),
                    checked = (idx == greetingIndex)
                ) {
                    if (idx != greetingIndex) {
                        greetingIndex = idx
                        greetingText = txt
                        sourcePopulated = false
                        if (showingSource) populateSourceTextLazy()
                        updateGreetingNavBar()
                        updateGreetingContentFast()
                    }
                }
            }
        )
    }

    override fun onResume() {
        super.onResume()
        binding.webCompPreview.onResume()
        binding.webCompPreview.resumeTimers()
    }

    override fun onPause() {
        binding.webCompPreview.evaluateJavascript(
            "(function(){ document.querySelectorAll('audio,video').forEach(function(m){ try{ m.pause(); m.currentTime=0; }catch(e){} }); })();",
            null
        )
        binding.webCompPreview.onPause()
        binding.webCompPreview.pauseTimers()
        super.onPause()
    }

    override fun onDestroy() {
        try {
            val web = binding.webCompPreview
            web.stopLoading()
            web.loadUrl("about:blank")
            web.onPause()
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.removeAllViews()
            web.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupWebView() {
        val web = binding.webCompPreview
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
        if (mode == MODE_GREETING_RENDER && greetingItems.size > 1) {
            val density = resources.displayMetrics.density
            val minSwipeDist = 64f * density
            val edgeGuardPx = 24f * density
            val swipeDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (greetingItems.size <= 1 || e1 == null) return false
                    val w = web.width.toFloat()
                    if (w > 0f && (e1.x < edgeGuardPx || e1.x > w - edgeGuardPx)) return false
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (abs(dx) > minSwipeDist && abs(dx) > abs(dy) * 1.8f && abs(velocityX) > 250f) {
                        if (dx < 0f) stepGreeting(1) else stepGreeting(-1)
                        return true
                    }
                    return false
                }
            })
            web.setOnTouchListener { _, event ->
                swipeDetector.onTouchEvent(event)
                false
            }
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                binding.pbCompPreviewLoading.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.pbCompPreviewLoading.visibility = View.GONE
                if (mode == MODE_GREETING_RENDER) {
                    greetingShellLoaded = true
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null

                // 0. Bound theme background image for themed greeting preview
                if (url.startsWith("${LOCAL_ORIGIN}__preview__/bound_bg") && activeGreetingThemeId.isNotEmpty()) {
                    val bgRepo = BackgroundRepository.getInstance(this@ComponentPreviewActivity)
                    val bgRec = bgRepo.getBoundBackground(activeGreetingThemeId)
                    val bgFile = bgRec?.let { bgRepo.getFile(it) }
                    if (bgFile != null && bgFile.exists()) {
                        return try {
                            val bytes = bgFile.readBytes()
                            val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
                            WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                        } catch (_: Exception) {
                            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                // 1. Character cover avatar if rendering greeting
                if (url.startsWith("${LOCAL_ORIGIN}__char_avatar__") && charId.isNotEmpty()) {
                    val rec = libRepo.getCharacterById(charId)
                    val f = rec?.let { libRepo.getCharacterFile(it) }
                    if (f != null && f.exists()) {
                        return try {
                            WebResourceResponse("image/png", null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), FileInputStream(f))
                        } catch (_: Exception) {
                            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                // 2. Bundled SillyTavern CSS/fonts (RAM-cached + instant 404 on miss so WebView NEVER stalls on DNS!)
                if (url.startsWith(LOCAL_ORIGIN)) {
                    val assetPath = url.removePrefix(LOCAL_ORIGIN).substringBefore('?').trimStart('/')
                    if (assetPath.isNotEmpty() && !assetPath.startsWith("__")) {
                        return try {
                            val bytes = stAssetRamCache.getOrPut(assetPath) {
                                assets.open("st/$assetPath").use { it.readBytes() }
                            }
                            val mime = guessMime(assetPath)
                            val encoding = if (mime.startsWith("text/") || mime == "application/javascript") "UTF-8" else null
                            val headers = mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "public, max-age=31536000"
                            )
                            WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(bytes))
                        } catch (_: Exception) {
                            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                // 3. Offline cached images & fonts from VaultRepository
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val cached = vaultRepo.getCachedAssetByUrl(url)
                    if (cached != null) {
                        return try {
                            WebResourceResponse(cached.second, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), FileInputStream(cached.first))
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (vaultRepo.isKnownDeadUrl(url)) {
                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(ByteArray(0)))
                    }
                }
                return null
            }
        }
    }

    private fun updateDayNightLabel() {
        binding.btnPreviewDayNight.text = if (previewDark) "深底" else "浅底"
    }

    private fun renderCurrentMode() {
        renderJob?.cancel()
        greetingShellLoaded = false
        binding.webCompPreview.setBackgroundColor(
            android.graphics.Color.parseColor(if (previewDark) "#111114" else "#F7F7F5")
        )
        binding.pbCompPreviewLoading.visibility = View.VISIBLE
        val testInputSnap = if (mode == MODE_REGEX) binding.etTestInput.text?.toString().orEmpty() else ""
        renderJob = lifecycleScope.launch {
            val html = withContext(Dispatchers.Default) {
                when (mode) {
                    MODE_REGEX -> buildRegexPreviewHtml(testInputSnap)
                    MODE_HELPER -> buildHelperPreviewHtml()
                    MODE_GREETING_RENDER -> buildGreetingRenderHtml()
                    else -> ""
                }
            }
            if (!isFinishing && !isDestroyed) {
                binding.webCompPreview.loadDataWithBaseURL(LOCAL_ORIGIN, html, "text/html", "UTF-8", null)
            }
        }
    }

    /**
     * Synthesizes a clean sample input string that matches common SillyTavern regex tag patterns
     * (e.g. `<status>...</status>`, `[状态栏]`, ` ```html...``` `) so preview works with zero manual typing.
     */
    private fun synthesizeSampleInput(rawPattern: String): String {
        val cleaned = stripRegexSlashes(rawPattern).first
        // Look for XML-like tag pair: <tagName>...</tagName>
        val tagMatch = Regex("""<([a-zA-Z0-9_\-\u4e00-\u9fa5]+)[^>]*>""").find(cleaned)
        if (tagMatch != null) {
            val tag = tagMatch.groupValues[1]
            return "<$tag>\n时间：2026-11-22 14:30\n地点：酒馆大厅\n状态：心情愉悦\n好感度：85 / 100\n</$tag>"
        }
        // Look for fenced code block: ```lang
        val fenceMatch = Regex("""```([a-zA-Z0-9_\-]*)""").find(cleaned)
        if (fenceMatch != null) {
            val lang = fenceMatch.groupValues[1]
            return "```$lang\n状态：正常\n好感度：85\n```"
        }
        return "这是一段用于测试正则替换的示例对话内容。\n时间：傍晚 · 地点：星光酒馆 · 好感度：85"
    }

    private fun stripRegexSlashes(raw: String): Pair<String, String> {
        val t = raw.trim()
        if (t.startsWith("/") && t.length > 2) {
            val lastSlash = t.lastIndexOf('/')
            if (lastSlash > 0) {
                val pattern = t.substring(1, lastSlash)
                val flags = t.substring(lastSlash + 1).filter { it in "gimsuy" }
                return pattern to flags.ifEmpty { "gm" }
            }
        }
        return t to "gm"
    }

    private fun buildRegexPreviewHtml(testInput: String): String {
        val (pattern, flags) = stripRegexSlashes(findRegex)
        val inputJson = JSONObject.quote(testInput)
        val patternJson = JSONObject.quote(pattern)
        val flagsJson = JSONObject.quote(flags)
        val replaceJson = JSONObject.quote(replaceString)

        val script = """
            (function() {
                const input = $inputJson;
                const patStr = $patternJson;
                const flags = $flagsJson;
                const rep = $replaceJson;
                let output = '';
                let matched = false;
                try {
                    if (patStr) {
                        const re = new RegExp(patStr, flags || 'gm');
                        matched = re.test(input);
                        re.lastIndex = 0;
                        output = input.replace(re, rep);
                    }
                } catch (e) {
                    output = '<div style="color:#E56B68;font-size:12px;">正则解析异常：' + e.message + '</div>';
                }
                if (!matched && rep) {
                    // Fallback: render replaceString directly with clean placeholder values so HTML/CSS cards preview immediately!
                    output = rep
                        .replace(/\{\{match\}\}/g, '示例内容')
                        .replace(/\$\d+/g, '示例内容');
                }
                // Strip ``` / ```html / ```... wrappers just like SillyTavern
                output = output.replace(/```[a-zA-Z0-9_-]*[ \t]*\r?\n?([\s\S]*?)```/g, '$1');
                output = output.replace(/^\s*```[a-zA-Z0-9_-]*\s*$/gm, '');
                const target = document.getElementById('st-render-slot');
                if (target) {
                    target.innerHTML = output;
                    // Execute any inline <script> tags injected by HTML status bars
                    target.querySelectorAll('script').forEach(old => {
                        const s = document.createElement('script');
                        s.textContent = old.textContent;
                        old.replaceWith(s);
                    });
                }
            })();
        """.trimIndent()

        return wrapInStShell(
            bodyHtml = """<div id="st-render-slot"></div>""",
            extraScript = script,
            charName = titleText,
            hasAvatar = false
        )
    }

    private fun buildHelperPresetContextJson(): String {
        if (presetId.isBlank()) return "null"
        return try {
            val rec = libRepo.getPresetById(presetId) ?: return "null"
            val f = libRepo.getPresetFile(rec)
            if (!f.exists()) return "null"
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val out = JSONObject()
            out.put("name", rec.name)
            val promptsOut = JSONArray()
            val arr = root.optJSONArray("prompts")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    promptsOut.put(JSONObject().apply {
                        put("identifier", p.optString("identifier", "p_$i"))
                        put("name", p.optString("name", p.optString("identifier", "提示词 #${i + 1}")))
                        put("enabled", p.optBoolean("enabled", true))
                        put("role", p.optString("role", "system"))
                        put("marker", p.optBoolean("marker", false))
                        put("injection_position", p.optInt("injection_position", 0))
                        put("injection_depth", p.optInt("injection_depth", 4))
                        put("content", p.optString("content", "").take(2000))
                    })
                }
            }
            out.put("prompts", promptsOut)
            root.optJSONArray("prompt_order")?.let { out.put("prompt_order", it) }
            out.toString()
        } catch (_: Throwable) {
            "null"
        }
    }

    private fun buildHelperPreviewHtml(): String {
        val trimmed = scriptCode.trim()
        val isHtml = trimmed.startsWith("<") &&
            (trimmed.contains("<div", ignoreCase = true) || trimmed.contains("<style", ignoreCase = true) || trimmed.contains("<html", ignoreCase = true))
        if (isHtml) {
            return wrapInStShell(
                bodyHtml = trimmed,
                extraScript = "",
                charName = titleText,
                hasAvatar = false
            )
        }

        val prefs = getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE)
        val renderMode = prefs.getString("greeting_render_mode", "plain") ?: "plain"
        val globalThemeId = prefs.getString("greeting_theme_id", "").orEmpty()
        // 3-tier priority: 1) script's own linked theme -> 2) global preview theme -> 3) clean fallback shell
        val effectiveThemeId = when {
            linkedThemeId.isNotEmpty() -> linkedThemeId
            renderMode == "theme" && globalThemeId.isNotEmpty() -> globalThemeId
            else -> ""
        }
        val themeBundle = if (effectiveThemeId.isNotEmpty()) {
            activeGreetingThemeId = effectiveThemeId
            extractThemeBundleForGreeting(effectiveThemeId)
        } else {
            activeGreetingThemeId = ""
            null
        }
        val hasBoundBg = themeBundle != null &&
            BackgroundRepository.getInstance(this).getBoundBackground(effectiveThemeId) != null

        val bg = if (previewDark) "#18191D" else "#F4F3EF"
        val surface = if (previewDark) "#22242B" else "#FFFFFF"
        val surface2 = if (previewDark) "#2C2F38" else "#ECEBE6"
        val border = if (previewDark) "rgba(255,255,255,0.12)" else "rgba(24,24,27,0.12)"
        val textPrimary = if (previewDark) "#F4F4F5" else "#18181B"
        val textMuted = if (previewDark) "#A1A1AA" else "#71717A"
        val blurTint = if (previewDark) "rgba(28, 30, 36, 0.92)" else "rgba(255, 255, 255, 0.94)"
        val chatTint = if (previewDark) "rgba(20, 21, 26, 0.88)" else "rgba(244, 243, 239, 0.92)"
        val presetJson = buildHelperPresetContextJson()
        val scriptJson = JSONObject.quote(scriptCode)
        val safeTitle = JSONObject.quote(titleText)

        val headThemeLinks = if (themeBundle != null) {
            """
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/backgrounds.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/toggle-dependent.css" />
              ${themeBundle.asyncLinks}
            """.trimIndent()
        } else ""

        val stamp = System.currentTimeMillis()
        val boundBgCss = if (hasBoundBg) {
            """#bg1 { background-image: url("__preview__/bound_bg?t=$stamp") !important; background-size: cover !important; background-position: center !important; background-repeat: no-repeat !important; }"""
        } else ""

        val themeOrFallbackCss = if (themeBundle != null) {
            """
              <style id="st-theme-vars">
                :root {
                  ${themeBundle.rootVars}
                }
                html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; }
                #top-bar { z-index: 50; }
                #sheld { top: 44px !important; height: calc(100vh - 44px) !important; max-height: calc(100vh - 44px) !important; }
                #chat { flex: 1 1 auto !important; overflow-y: auto !important; padding-bottom: 24px !important; }
                #helper-mount { margin-top: 8px; }
                details#sandbox-log-wrap {
                  margin: 10px 8px; background: rgba(24,24,27,0.72); border: 1px solid rgba(255,255,255,0.14);
                  border-radius: 10px; padding: 7px 10px; font-size: 11.5px; color: #E4E4E7;
                  backdrop-filter: blur(8px);
                }
                details#sandbox-log-wrap summary { cursor: pointer; user-select: none; font-weight: 600; }
                #sandbox-console {
                  margin-top: 6px; font-family: monospace; font-size: 11px;
                  white-space: pre-wrap; word-break: break-all; max-height: 220px; overflow-y: auto;
                }
              </style>
              <style id="custom-css">
                ${themeBundle.customCss}
              </style>
              <style>$boundBgCss</style>
            """.trimIndent()
        } else {
            """
              <style>
                :root {
                  --SmartThemeBodyColor: $textPrimary;
                  --SmartThemeEmColor: $textMuted;
                  --SmartThemeQuoteColor: $textPrimary;
                  --SmartThemeUnderlineColor: $textPrimary;
                  --SmartThemeBlurTintColor: $blurTint;
                  --SmartThemeChatTintColor: $chatTint;
                  --SmartThemeUserMesBlurTintColor: $surface;
                  --SmartThemeBotMesBlurTintColor: $surface;
                  --SmartThemeBorderColor: $border;
                  --SmartThemeShadowColor: rgba(0,0,0,0.22);
                  --mainFontSize: 14px;
                }
                html, body {
                  margin: 0 !important; padding: 0 !important;
                  width: 100% !important; min-height: 100vh !important;
                  background: $bg !important; color: $textPrimary !important;
                  overflow-x: hidden !important; overflow-y: auto !important;
                }
                #bg1 { display: none !important; }
                #top-bar {
                  position: sticky !important; top: 0 !important; z-index: 50 !important;
                  width: 100% !important; background: $surface !important;
                  border-bottom: 1px solid $border !important;
                  padding: 6px 10px !important; height: auto !important;
                }
                #top-settings-holder {
                  display: flex !important; align-items: center !important;
                  gap: 10px !important; flex-wrap: wrap !important; width: 100% !important;
                }
                #sheld {
                  position: relative !important; top: 0 !important; left: 0 !important;
                  transform: none !important; width: 100% !important; max-width: 760px !important;
                  height: auto !important; min-height: calc(100vh - 44px) !important;
                  margin: 0 auto !important; padding: 10px 12px 120px !important;
                  background: transparent !important; border: none !important;
                }
                #chat {
                  position: relative !important; height: auto !important; max-height: none !important;
                  overflow: visible !important; display: flex !important;
                  flex-direction: column !important; gap: 8px !important;
                  background: transparent !important; border: none !important; padding: 0 !important;
                }
                .mes {
                  background: $surface !important; border: 1px solid $border !important;
                  border-radius: 12px !important; padding: 10px 12px !important;
                  color: $textPrimary !important;
                }
                .mes .name_text { color: $textPrimary !important; font-weight: 700 !important; }
                .mes .timestamp { color: $textMuted !important; }
                .mes .mes_text { color: $textPrimary !important; }
                #helper-mount { margin-top: 10px; }
                #form_sheld {
                  position: fixed !important; left: 0 !important; right: 0 !important; bottom: 0 !important;
                  z-index: 40 !important; width: 100% !important;
                  background: $surface !important; border-top: 1px solid $border !important;
                  padding: 8px 10px !important;
                }
                #qr--bar { display: flex !important; gap: 6px !important; flex-wrap: wrap !important; margin-bottom: 6px !important; }
                #qr--bar .qr--buttons { display: flex !important; gap: 6px !important; flex-wrap: wrap !important; }
                .qr--button {
                  padding: 4px 10px !important; border-radius: 7px !important; font-size: 12px !important;
                  background: $surface2 !important; color: $textPrimary !important; border: 1px solid $border !important;
                }
                #send_form {
                  display: flex !important; align-items: center !important;
                  background: transparent !important; border: none !important; padding: 0 !important;
                }
                #nonQRFormItems { display: flex !important; align-items: center !important; gap: 8px !important; width: 100% !important; }
                #send_textarea {
                  flex: 1 !important; height: 34px !important; min-height: 34px !important;
                  border-radius: 8px !important; border: 1px solid $border !important;
                  background: $surface2 !important; color: $textPrimary !important;
                  padding: 6px 10px !important; font-size: 13px !important; resize: none !important;
                }
                #send_but, #options_button {
                  width: 32px !important; height: 32px !important; border-radius: 8px !important;
                  background: $surface2 !important; color: $textPrimary !important;
                  display: inline-flex !important; align-items: center !important; justify-content: center !important;
                  cursor: pointer !important;
                }
                details#sandbox-log-wrap {
                  margin-top: 12px; background: $surface; border: 1px solid $border;
                  border-radius: 10px; padding: 7px 10px; font-size: 11.5px; color: $textMuted;
                }
                details#sandbox-log-wrap summary { cursor: pointer; user-select: none; font-weight: 600; }
                #sandbox-console {
                  margin-top: 6px; font-family: monospace; font-size: 11px;
                  white-space: pre-wrap; word-break: break-all; max-height: 220px; overflow-y: auto;
                }
              </style>
            """.trimIndent()
        }
        val bodyClassAttr = themeBundle?.bodyClassAttr ?: ""

        return """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/fontawesome.min.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/solid.min.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/brands.min.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}style.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/st-tailwind.css" />
              <link rel="stylesheet" href="${LOCAL_ORIGIN}css/mobile-styles.css" />
              $headThemeLinks
              $themeOrFallbackCss
            </head>
            <body class="$bodyClassAttr">
              <div id="bg1"></div>
              <div id="bg_custom"></div>
              <div id="top-bar">
                <div id="top-settings-holder">
                  <div class="drawer"><div class="drawer-toggle"><div class="drawer-icon fa-solid fa-sliders fa-fw closedIcon"></div></div></div>
                  <div class="drawer"><div class="drawer-toggle"><div class="drawer-icon fa-solid fa-plug fa-fw closedIcon"></div></div></div>
                  <div class="drawer"><div class="drawer-toggle"><div class="drawer-icon fa-solid fa-cubes fa-fw closedIcon"></div></div></div>
                  <div class="drawer"><div class="drawer-toggle"><div class="drawer-icon fa-solid fa-book-atlas fa-fw closedIcon"></div></div></div>
                  <div class="drawer"><div class="drawer-toggle"><div class="drawer-icon fa-solid fa-address-card fa-fw closedIcon"></div></div></div>
                </div>
              </div>
              <div id="sheld">
                <div id="chat">
                  <div class="mes" mesid="0" ch_name="旅人" is_user="true" is_system="false">
                    <div class="mes_block">
                      <div class="ch_name flex-container justifySpaceBetween">
                        <span class="name_text">旅人</span><small class="timestamp">15:30</small>
                      </div>
                      <div class="mes_text"><p>你好，先测试一下当前脚本在模拟酒馆里的运行效果。</p></div>
                    </div>
                  </div>
                  <div class="mes last_mes" mesid="1" ch_name="酒馆角色" is_user="false" is_system="false">
                    <div class="mes_block">
                      <div class="ch_name flex-container justifySpaceBetween">
                        <span class="name_text">酒馆角色</span><small class="timestamp">15:31</small>
                      </div>
                      <div class="mes_text">
                        <thinking>模拟思维链段落，用于测试预设/渲染脚本效果。</thinking>
                        <p>已进入模拟酒馆环境，顶栏、聊天区、输入栏与预设上下文均已就绪。</p>
                      </div>
                    </div>
                  </div>
                </div>
                <div id="helper-mount"></div>
                <details id="sandbox-log-wrap">
                  <summary id="sandbox-log-summary">沙盒摘要</summary>
                  <div id="sandbox-console"></div>
                </details>
              </div>
              <div id="form_sheld">
                <div id="qr--bar" class="flex-container">
                  <div class="qr--buttons">
                    <div class="qr--button menu_button">继续</div>
                    <div class="qr--button menu_button">重生成</div>
                  </div>
                </div>
                <div id="send_form">
                  <div id="nonQRFormItems">
                    <div id="leftSendForm"><div id="options_button" class="fa-solid fa-bars interactable"></div></div>
                    <textarea id="send_textarea" name="text" class="mdHotkeys" placeholder="模拟酒馆输入栏..."></textarea>
                    <div id="rightSendForm"><div id="send_but" class="fa-solid fa-paper-plane interactable"></div></div>
                  </div>
                </div>
              </div>
              <script>
              (function(){
                var logs = [];
                var errorCount = 0;
                var registeredEvents = [];
                var registeredCommands = [];
                var scriptButtons = [];
                var listeners = {};
                var readyCbs = [];
                var vars = {};
                var globalVars = {};
                var activePreset = $presetJson;
                var mockMessages = [
                  { message_id: 0, name: '旅人', is_user: true, message: '你好，先测试一下当前脚本在模拟酒馆里的运行效果。' },
                  { message_id: 1, name: '酒馆角色', is_user: false, message: '<thinking>模拟思维链段落</thinking>\n已进入模拟酒馆环境，顶栏、聊天区、输入栏与预设上下文均已就绪。' }
                ];
                function updateLogView(){
                  var el = document.getElementById('sandbox-console');
                  var sum = document.getElementById('sandbox-log-summary');
                  if (el) el.textContent = logs.join('\n');
                  if (sum) {
                    var tags = [];
                    if (activePreset && activePreset.name) tags.push('预设: ' + activePreset.name);
                    if (scriptButtons.length) tags.push('按钮 ' + scriptButtons.length);
                    if (registeredEvents.length) tags.push('监听 ' + registeredEvents.length);
                    if (registeredCommands.length) tags.push('命令 ' + registeredCommands.length);
                    if (errorCount > 0) tags.push('异常 ' + errorCount);
                    tags.push('日志 ' + logs.length);
                    sum.textContent = '沙盒摘要 · ' + tags.join(' · ');
                    if (errorCount > 0) {
                      sum.style.color = '#E06C75';
                      var wrapEl = document.getElementById('sandbox-log-wrap');
                      if (wrapEl) wrapEl.open = true;
                    }
                  }
                }
                window.__sandboxLog = function(m){
                  logs.push(String(m || ''));
                  updateLogView();
                };
                window.__sandboxErr = function(m){
                  errorCount++;
                  logs.push('[错误] ' + String(m || ''));
                  updateLogView();
                };
                window.addEventListener('error', function(e){
                  window.__sandboxErr((e && e.message) ? e.message : String(e));
                });
                window.addEventListener('unhandledrejection', function(e){
                  var r = e && e.reason;
                  window.__sandboxErr('Promise: ' + (r && r.message ? r.message : String(r)));
                });
                var origLog = console.log, origWarn = console.warn, origErr = console.error;
                console.log = function(){ try { window.__sandboxLog(Array.prototype.slice.call(arguments).join(' ')); } catch(e){} if (origLog) origLog.apply(console, arguments); };
                console.warn = function(){ try { window.__sandboxLog('[warn] ' + Array.prototype.slice.call(arguments).join(' ')); } catch(e){} if (origWarn) origWarn.apply(console, arguments); };
                console.error = function(){ try { window.__sandboxErr(Array.prototype.slice.call(arguments).join(' ')); } catch(e){} if (origErr) origErr.apply(console, arguments); };
                function renderScriptButtons(){
                  var holder = document.querySelector('#qr--bar .qr--buttons');
                  if (!holder) return;
                  var old = holder.querySelectorAll('.__stvault_script_btn');
                  for (var i = 0; i < old.length; i++) old[i].remove();
                  scriptButtons.forEach(function(b){
                    if (b && b.visible === false) return;
                    var name = typeof b === 'string' ? b : (b.name || b.label || '按钮');
                    var div = document.createElement('div');
                    div.className = 'qr--button menu_button __stvault_script_btn';
                    div.textContent = name;
                    div.style.cursor = 'pointer';
                    div.addEventListener('click', function(){
                      window.__sandboxLog('[点击按钮] ' + name);
                      window.eventEmit(name);
                      window.eventEmit('script_button_clicked', name);
                    });
                    holder.appendChild(div);
                  });
                  updateLogView();
                }
                function showToast(msg){
                  window.__sandboxLog('[toast] ' + msg);
                  try {
                    var box = document.getElementById('__stvault_toast');
                    if (!box) {
                      box = document.createElement('div');
                      box.id = '__stvault_toast';
                      box.style.cssText = 'position:fixed;top:48px;right:12px;z-index:99999;max-width:75vw;padding:7px 11px;border-radius:9px;background:rgba(24,24,27,0.88);color:#fff;font-size:12px;pointer-events:none;transition:opacity .25s;';
                      document.body.appendChild(box);
                    }
                    box.textContent = String(msg || '');
                    box.style.opacity = '1';
                    clearTimeout(box.__t);
                    box.__t = setTimeout(function(){ box.style.opacity = '0'; }, 2200);
                  } catch(e){}
                }
                window.toastr = { info: showToast, success: showToast, warning: showToast, error: showToast, clear: function(){} };
                window.tavern_events = {
                  APP_READY: 'app_ready',
                  CHAT_CHANGED: 'chat_id_changed',
                  MESSAGE_RECEIVED: 'message_received',
                  MESSAGE_SENT: 'message_sent',
                  MESSAGE_RENDERED: 'character_message_rendered',
                  USER_MESSAGE_RENDERED: 'user_message_rendered',
                  SETTINGS_UPDATED: 'settings_updated',
                  GENERATE_BEFORE_COMBINE_PROMPTS: 'generate_before_combine_prompts'
                };
                function getPresetObj(){
                  return activePreset || { name: '模拟预设', prompts: [], prompt_order: [] };
                }
                window.TavernHelper = {
                  eventOn: function(ev, fn){
                    if (registeredEvents.indexOf(ev) < 0) registeredEvents.push(ev);
                    if (typeof fn === 'function') (listeners[ev] = listeners[ev] || []).push(fn);
                    window.__sandboxLog('[eventOn] ' + ev);
                  },
                  eventOnce: function(ev, fn){
                    if (registeredEvents.indexOf(ev) < 0) registeredEvents.push(ev);
                    if (typeof fn === 'function') (listeners[ev] = listeners[ev] || []).push(fn);
                  },
                  eventEmit: function(ev){
                    var args = Array.prototype.slice.call(arguments, 1);
                    (listeners[ev] || []).forEach(function(fn){ try { fn.apply(null, args); } catch(e){} });
                  },
                  eventRemoveListener: function(){},
                  registerSlashCommand: function(name, cb){
                    registeredCommands.push('/' + String(name || '').replace(/^\//, ''));
                    window.__sandboxLog('[command] /' + name);
                  },
                  triggerSlash: function(cmd){ showToast(cmd); return Promise.resolve(''); },
                  getVariables: function(){ return Object.assign({}, vars); },
                  replaceVariables: function(next){ vars = Object.assign({}, next || {}); },
                  insertOrAssignVariables: function(patch){ Object.assign(vars, patch || {}); },
                  deleteVariable: function(k){ delete vars[k]; },
                  getGlobalVariables: function(){ return Object.assign({}, globalVars); },
                  setGlobalVariables: function(next){ globalVars = Object.assign({}, next || {}); },
                  getChatMessages: function(){ return mockMessages.slice(); },
                  getLastMessageId: function(){ return mockMessages.length - 1; },
                  getCurrentMessageId: function(){ return mockMessages.length - 1; },
                  setChatMessage: function(){},
                  createChatMessages: function(){ return Promise.resolve(); },
                  deleteChatMessages: function(){ return Promise.resolve(); },
                  substitudeMacros: function(s){ return String(s || '').replace(/\{\{user\}\}/gi, '旅人').replace(/\{\{char\}\}/gi, '酒馆角色'); },
                  formatAsTavernRegexedString: function(s){ return String(s || ''); },
                  getWorldbookNames: function(){ return []; },
                  getCharWorldbookNames: function(){ return { primary: null, additional: [] }; },
                  getWorldbook: function(){ return Promise.resolve([]); },
                  getScriptButtons: function(){ return scriptButtons.slice(); },
                  replaceScriptButtons: function(btns){ scriptButtons = Array.isArray(btns) ? btns.slice() : []; renderScriptButtons(); },
                  appendInexistentScriptButtons: function(btns){
                    if (!Array.isArray(btns)) return;
                    btns.forEach(function(b){
                      var n = typeof b === 'string' ? b : (b && b.name);
                      if (n && !scriptButtons.some(function(x){ return (typeof x === 'string' ? x : x.name) === n; })) {
                        scriptButtons.push(b);
                      }
                    });
                    renderScriptButtons();
                  },
                  getPresetNames: function(){ return [getPresetObj().name]; },
                  getPreset: function(){ return JSON.parse(JSON.stringify(getPresetObj())); },
                  getPresetPrompts: function(){ return JSON.parse(JSON.stringify(getPresetObj().prompts || [])); },
                  replacePreset: function(name, next){ if (next) activePreset = next; window.__sandboxLog('[replacePreset] ' + (name || '')); },
                  updatePresetWith: function(name, updater){
                    var cur = getPresetObj();
                    if (typeof updater === 'function') {
                      var res = updater(cur);
                      if (res) activePreset = res;
                    }
                    window.__sandboxLog('[updatePresetWith] ' + (name || ''));
                  },
                  setPresetPrompt: function(id, patch){
                    var list = getPresetObj().prompts || [];
                    for (var i = 0; i < list.length; i++) {
                      if (list[i].identifier === id) Object.assign(list[i], patch || {});
                    }
                  },
                  generate: function(){ showToast('沙盒模式：已拦截生成调用'); return Promise.resolve(''); }
                };
                window.eventOn = window.TavernHelper.eventOn;
                window.eventOnce = window.TavernHelper.eventOnce;
                window.eventEmit = window.TavernHelper.eventEmit;
                window.eventMakeLast = window.TavernHelper.eventOn;
                window.eventMakeFirst = window.TavernHelper.eventOn;
                window.eventRemoveListener = window.TavernHelper.eventRemoveListener;
                window.eventClearEvent = function(){};
                window.eventClearListener = function(){};
                window.eventClearAll = function(){};
                window.triggerSlash = window.TavernHelper.triggerSlash;
                window.errorCatched = function(fn){
                  if (typeof fn !== 'function') return fn;
                  return function(){
                    try {
                      var res = fn.apply(this, arguments);
                      if (res && typeof res.catch === 'function') {
                        return res.catch(function(e){ window.__sandboxErr((e && e.message) ? e.message : String(e)); });
                      }
                      return res;
                    } catch(e) {
                      window.__sandboxErr((e && e.message) ? e.message : String(e));
                    }
                  };
                };
                window.initializeGlobal = function(name, val){ window[name] = val; return val; };
                window.waitGlobalInitialized = function(name){ return Promise.resolve(window[name]); };
                window.getScriptId = function(){ return 'stvault_preview_script'; };
                window.getScriptName = function(){ return $safeTitle; };
                window.getIframeName = function(){ return 'stvault_preview_iframe'; };
                window.getLoadedPresetName = function(){ return getPresetObj().name; };
                window.updateVariablesWith = function(updater){ if (typeof updater === 'function') { var r = updater(vars); if (r) vars = r; } return vars; };
                window.getAllVariables = function(){ return Object.assign({}, globalVars, vars); };
                window.injectPrompts = function(){};
                window.uninjectPrompts = function(){};
                window.reloadIframe = function(){};
                window.TavernHelper.errorCatched = window.errorCatched;
                window.TavernHelper.initializeGlobal = window.initializeGlobal;
                window.TavernHelper.waitGlobalInitialized = window.waitGlobalInitialized;
                window.TavernHelper.getScriptId = window.getScriptId;
                window.TavernHelper.getScriptName = window.getScriptName;
                window.TavernHelper.getLoadedPresetName = window.getLoadedPresetName;
                window.TavernHelper.updateVariablesWith = window.updateVariablesWith;
                window.TavernHelper.eventMakeLast = window.eventMakeLast;
                window.TavernHelper.eventMakeFirst = window.eventMakeFirst;
                window.TavernHelper.injectPrompts = window.injectPrompts;
                window.TavernHelper.uninjectPrompts = window.uninjectPrompts;
                window.getPreset = window.TavernHelper.getPreset;
                window.getPresetNames = window.TavernHelper.getPresetNames;
                window.getVariables = window.TavernHelper.getVariables;
                window.replaceVariables = window.TavernHelper.replaceVariables;
                window.insertOrAssignVariables = window.TavernHelper.insertOrAssignVariables;
                window.getGlobalVariables = window.TavernHelper.getGlobalVariables;
                window.getChatMessages = window.TavernHelper.getChatMessages;
                window.getLastMessageId = window.TavernHelper.getLastMessageId;
                window.getCurrentMessageId = window.TavernHelper.getCurrentMessageId;
                window.getScriptButtons = window.TavernHelper.getScriptButtons;
                window.replaceScriptButtons = window.TavernHelper.replaceScriptButtons;
                window.appendInexistentScriptButtons = window.TavernHelper.appendInexistentScriptButtons;
                window.substitudeMacros = window.TavernHelper.substitudeMacros;
                window.getWorldbookNames = window.TavernHelper.getWorldbookNames;
                window.getCharWorldbookNames = window.TavernHelper.getCharWorldbookNames;
                window.getWorldbook = window.TavernHelper.getWorldbook;
                window._ = window._ || {
                  debounce: function(fn, ms){ var t; return function(){ var a=arguments, c=this; clearTimeout(t); t=setTimeout(function(){ fn.apply(c,a); }, ms||100); }; },
                  throttle: function(fn, ms){ var last=0; return function(){ var now=Date.now(); if(now-last>=(ms||100)){ last=now; return fn.apply(this,arguments); } }; },
                  cloneDeep: function(o){ try { return JSON.parse(JSON.stringify(o)); } catch(e){ return o; } },
                  isEqual: function(a,b){ try { return JSON.stringify(a)===JSON.stringify(b); } catch(e){ return a===b; } },
                  isEmpty: function(x){ if(!x) return true; if(Array.isArray(x)||typeof x==='string') return x.length===0; return Object.keys(x).length===0; },
                  get: function(o,p,d){ if(!o) return d; var ks=Array.isArray(p)?p:String(p).split('.'); var cur=o; for(var i=0;i<ks.length;i++){ if(cur==null) return d; cur=cur[ks[i]]; } return cur===undefined?d:cur; },
                  set: function(o,p,v){ if(!o) return o; var ks=Array.isArray(p)?p:String(p).split('.'); var cur=o; for(var i=0;i<ks.length-1;i++){ if(cur[ks[i]]==null) cur[ks[i]]={}; cur=cur[ks[i]]; } cur[ks[ks.length-1]]=v; return o; },
                  merge: function(t){ for(var i=1;i<arguments.length;i++){ Object.assign(t, arguments[i]||{}); } return t; },
                  uniq: function(a){ return Array.isArray(a)?Array.from(new Set(a)):[]; },
                  escape: function(s){ return String(s||'').replace(/[&<>"']/g, function(c){ return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]; }); }
                };
                window.SillyTavern = {
                  getContext: function(){
                    return {
                      name1: '旅人',
                      name2: '酒馆角色',
                      chat: mockMessages,
                      characters: [{ name: '酒馆角色' }],
                      eventSource: { on: window.eventOn, once: window.eventOnce, emit: window.eventEmit },
                      event_types: window.tavern_events,
                      chatCompletionSettings: getPresetObj(),
                      registerSlashCommand: window.TavernHelper.registerSlashCommand
                    };
                  }
                };
                function toNodes(x){
                  if (!x) return [];
                  if (typeof x === 'function') { readyCbs.push(x); return []; }
                  if (typeof x === 'string') {
                    var t = x.trim();
                    if (t.charAt(0) === '<') {
                      var tmp = document.createElement('div');
                      tmp.innerHTML = t;
                      return Array.prototype.slice.call(tmp.childNodes);
                    }
                    try { return Array.prototype.slice.call(document.querySelectorAll(t)); } catch(e){ return []; }
                  }
                  if (x instanceof Node) return [x];
                  if (x.length != null && typeof x !== 'string') return Array.prototype.slice.call(x);
                  return [];
                }
                function wrap(els){
                  var list = els || [];
                  var api = {
                    length: list.length,
                    get: function(i){ return i == null ? list : list[i]; },
                    each: function(fn){ list.forEach(function(el, i){ fn.call(el, i, el); }); return api; },
                    find: function(sel){
                      var res = [];
                      list.forEach(function(el){ if (el.querySelectorAll) res = res.concat(Array.prototype.slice.call(el.querySelectorAll(sel))); });
                      return wrap(res);
                    },
                    parent: function(){ return wrap(list.map(function(el){ return el.parentElement; }).filter(Boolean)); },
                    children: function(){
                      var res = [];
                      list.forEach(function(el){ if (el.children) res = res.concat(Array.prototype.slice.call(el.children)); });
                      return wrap(res);
                    },
                    closest: function(sel){ return wrap(list.map(function(el){ return el.closest ? el.closest(sel) : null; }).filter(Boolean)); },
                    append: function(c){
                      list.forEach(function(el){
                        if (typeof c === 'string') el.insertAdjacentHTML('beforeend', c);
                        else toNodes(c).forEach(function(n){ el.appendChild(n); });
                      });
                      return api;
                    },
                    prepend: function(c){
                      list.forEach(function(el){
                        if (typeof c === 'string') el.insertAdjacentHTML('afterbegin', c);
                        else toNodes(c).reverse().forEach(function(n){ el.insertBefore(n, el.firstChild); });
                      });
                      return api;
                    },
                    after: function(c){
                      list.forEach(function(el){
                        if (typeof c === 'string') el.insertAdjacentHTML('afterend', c);
                        else if (el.parentNode) toNodes(c).forEach(function(n){ el.parentNode.insertBefore(n, el.nextSibling); });
                      });
                      return api;
                    },
                    before: function(c){
                      list.forEach(function(el){
                        if (typeof c === 'string') el.insertAdjacentHTML('beforebegin', c);
                        else if (el.parentNode) toNodes(c).forEach(function(n){ el.parentNode.insertBefore(n, el); });
                      });
                      return api;
                    },
                    appendTo: function(target){ wrap(toNodes(target)).append(list); return api; },
                    html: function(v){
                      if (v === undefined) return list[0] ? list[0].innerHTML : '';
                      list.forEach(function(el){ el.innerHTML = v; }); return api;
                    },
                    text: function(v){
                      if (v === undefined) return list[0] ? list[0].textContent : '';
                      list.forEach(function(el){ el.textContent = v; }); return api;
                    },
                    val: function(v){
                      if (v === undefined) return list[0] ? list[0].value : '';
                      list.forEach(function(el){ el.value = v; }); return api;
                    },
                    css: function(k, v){
                      if (typeof k === 'object') { list.forEach(function(el){ Object.assign(el.style, k); }); return api; }
                      if (v === undefined) return list[0] ? getComputedStyle(list[0])[k] : '';
                      list.forEach(function(el){ el.style[k] = v; }); return api;
                    },
                    attr: function(k, v){
                      if (v === undefined) return list[0] && list[0].getAttribute ? list[0].getAttribute(k) : undefined;
                      list.forEach(function(el){ if (el.setAttribute) el.setAttribute(k, v); }); return api;
                    },
                    prop: function(k, v){
                      if (v === undefined) return list[0] ? list[0][k] : undefined;
                      list.forEach(function(el){ el[k] = v; }); return api;
                    },
                    addClass: function(c){ list.forEach(function(el){ if (el.classList) String(c).split(/\s+/).filter(Boolean).forEach(function(x){ el.classList.add(x); }); }); return api; },
                    removeClass: function(c){ list.forEach(function(el){ if (el.classList) String(c).split(/\s+/).filter(Boolean).forEach(function(x){ el.classList.remove(x); }); }); return api; },
                    toggleClass: function(c){ list.forEach(function(el){ if (el.classList) String(c).split(/\s+/).filter(Boolean).forEach(function(x){ el.classList.toggle(x); }); }); return api; },
                    hasClass: function(c){ return list[0] && list[0].classList ? list[0].classList.contains(c) : false; },
                    show: function(){ list.forEach(function(el){ el.style.display = ''; }); return api; },
                    hide: function(){ list.forEach(function(el){ el.style.display = 'none'; }); return api; },
                    toggle: function(flag){ list.forEach(function(el){ var sh = flag === undefined ? (el.style.display === 'none') : !!flag; el.style.display = sh ? '' : 'none'; }); return api; },
                    fadeIn: function(){ return api.show(); },
                    fadeOut: function(){ return api.hide(); },
                    slideDown: function(){ return api.show(); },
                    slideUp: function(){ return api.hide(); },
                    eq: function(i){ return wrap(list[i] ? [list[i]] : []); },
                    first: function(){ return wrap(list[0] ? [list[0]] : []); },
                    last: function(){ return wrap(list.length ? [list[list.length - 1]] : []); },
                    filter: function(s){ return wrap(list.filter(function(el){ return typeof s === 'function' ? s.call(el) : (el.matches && el.matches(s)); })); },
                    not: function(s){ return wrap(list.filter(function(el){ return !(typeof s === 'function' ? s.call(el) : (el.matches && el.matches(s))); })); },
                    is: function(s){ return list.some(function(el){ return typeof s === 'function' ? s.call(el) : (el.matches && el.matches(s)); }); },
                    data: function(k, v){
                      if (v === undefined) return list[0] && list[0].dataset ? list[0].dataset[k] : undefined;
                      list.forEach(function(el){ if (el.dataset) el.dataset[k] = v; }); return api;
                    },
                    trigger: function(ev){ list.forEach(function(el){ try { el.dispatchEvent(new Event(ev, { bubbles: true })); } catch(e){} }); return api; },
                    width: function(){ return list[0] ? list[0].offsetWidth : 0; },
                    height: function(){ return list[0] ? list[0].offsetHeight : 0; },
                    offset: function(){ var r = list[0] ? list[0].getBoundingClientRect() : { top:0, left:0 }; return { top: r.top + window.scrollY, left: r.left + window.scrollX }; },
                    scrollTop: function(v){ if (v === undefined) return list[0] ? list[0].scrollTop : 0; list.forEach(function(el){ el.scrollTop = v; }); return api; },
                    next: function(){ return wrap(list.map(function(el){ return el.nextElementSibling; }).filter(Boolean)); },
                    prev: function(){ return wrap(list.map(function(el){ return el.previousElementSibling; }).filter(Boolean)); },
                    siblings: function(){
                      var res = [];
                      list.forEach(function(el){ if (el.parentElement) Array.prototype.forEach.call(el.parentElement.children, function(ch){ if (ch !== el && res.indexOf(ch) < 0) res.push(ch); }); });
                      return wrap(res);
                    },
                    clone: function(){ return wrap(list.map(function(el){ return el.cloneNode(true); })); },
                    replaceWith: function(c){ list.forEach(function(el){ if (typeof c === 'string') el.outerHTML = c; else if (el.parentNode) { var ns = toNodes(c); ns.forEach(function(n){ el.parentNode.insertBefore(n, el); }); el.remove(); } }); return api; },
                    insertAfter: function(t){ wrap(toNodes(t)).after(list); return api; },
                    insertBefore: function(t){ wrap(toNodes(t)).before(list); return api; },
                    focus: function(){ if (list[0] && list[0].focus) list[0].focus(); return api; },
                    blur: function(){ if (list[0] && list[0].blur) list[0].blur(); return api; },
                    remove: function(){ list.forEach(function(el){ if (el.parentNode) el.parentNode.removeChild(el); }); return api; },
                    detach: function(){ return api.remove(); },
                    empty: function(){ list.forEach(function(el){ el.innerHTML = ''; }); return api; },
                    on: function(ev, selOrFn, fn){
                      var cb = typeof selOrFn === 'function' ? selOrFn : fn;
                      var sel = typeof selOrFn === 'string' ? selOrFn : null;
                      if (!cb) return api;
                      String(ev).split(/\s+/).forEach(function(eName){
                        var base = eName.split('.')[0];
                        list.forEach(function(el){
                          el.addEventListener(base, function(e){
                            if (!sel) return cb.call(el, e);
                            var m = e.target && e.target.closest ? e.target.closest(sel) : null;
                            if (m && el.contains(m)) cb.call(m, e);
                          });
                        });
                      });
                      return api;
                    },
                    off: function(){ return api; },
                    click: function(fn){ return fn ? api.on('click', fn) : (list.forEach(function(el){ if (el.click) el.click(); }), api); },
                    ready: function(fn){ if (typeof fn === 'function') readyCbs.push(fn); return api; }
                  };
                  list.forEach(function(el, i){ api[i] = el; });
                  return api;
                }
                window.jQuery = window.$ = function(x){ return wrap(toNodes(x)); };
                window.jQuery.fn = {};
                window.jQuery.extend = function(){ var t = arguments[0] || {}; for (var i = 1; i < arguments.length; i++) Object.assign(t, arguments[i] || {}); return t; };
                window.jQuery.each = function(col, fn){
                  if (Array.isArray(col)) col.forEach(function(v, i){ fn.call(v, i, v); });
                  else if (col) Object.keys(col).forEach(function(k){ fn.call(col[k], k, col[k]); });
                };
                window.__stvaultRunReady = function(){
                  while (readyCbs.length) {
                    var fn = readyCbs.shift();
                    try { fn(window.jQuery); } catch(e) { window.__sandboxErr('[ready] ' + (e && e.message ? e.message : e)); }
                  }
                  try { window.eventEmit('app_ready'); } catch(e){}
                  try { window.eventEmit('chat_id_changed'); } catch(e){}
                  try { window.eventEmit('character_message_rendered', 1); } catch(e){}
                };
              })();
              </script>
              <script>
              (async function(){
                var rawCode = $scriptJson;
                // Strip ESM import/export statements so modern Tavern Helper scripts run inside AsyncFunction
                var runnable = String(rawCode || '')
                  .replace(/^\s*import\s+[\s\S]*?from\s+['"][^'"]+['"]\s*;?/gm, '')
                  .replace(/^\s*import\s+['"][^'"]+['"]\s*;?/gm, '')
                  .replace(/^\s*export\s+default\s+/gm, '')
                  .replace(/^\s*export\s+(?=(?:async\s+)?function|const|let|var|class)/gm, '');
                try {
                  var AsyncFunction = Object.getPrototypeOf(async function(){}).constructor;
                  var fn = new AsyncFunction(runnable);
                  await fn();
                  window.__sandboxLog('脚本加载完成');
                } catch (err) {
                  window.__sandboxErr((err && err.message) ? err.message : String(err));
                }
                if (window.__stvaultRunReady) setTimeout(window.__stvaultRunReady, 30);
              })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildGreetingRenderHtml(): String {
        val prefs = getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE)
        val renderMode = prefs.getString("greeting_render_mode", "plain") ?: "plain"
        val themeId = prefs.getString("greeting_theme_id", "").orEmpty()
        activeGreetingThemeId = if (renderMode == "theme") themeId else ""

        val greetingJson = JSONObject.quote(greetingText)
        val regexArrStr = regexListJson.ifBlank { "[]" }

        val script = """
            (function() {
                const rules = $regexArrStr;
                let __iframeSeq = 0;

                function scopeFragmentStyle(styleTag) {
                    return styleTag.replace(/(<style\b[^>]*>)([\s\S]*?)(<\/style>)/i, function(_, open, css, close) {
                        // Scope global body/html/* rules inside regex status-bar fragments so they cannot nuke the ST theme
                        let scoped = css
                            .replace(/(^|[},;\n]\s*)(?:html\s*,\s*body|body\s*,\s*html|html|body)(?=[\s{,:>+~])/gi, '$1#st-render-slot')
                            .replace(/(^|[},;\n]\s*)\*(?=\s*[{,])/g, '$1#st-render-slot *');
                        return open + scoped + close;
                    });
                }

                function buildAutoIframePlaceholder(docHtml, stash) {
                    const id = 'st-iso-frame-' + (++__iframeSeq);
                    const idx = stash.length;
                    stash.push({ type: 'iframe', id: id, html: docHtml });
                    return '@@STASH_' + idx + '@@';
                }

                function formatHybridMarkdownHtml(src) {
                    let s = String(src || '').replace(/\r\n/g, '\n');
                    const stash = [];
                    // 0) Isolate full HTML documents (<!DOCTYPE html>... or <html>...</html>) produced by status-bar regexes
                    //    into auto-resizing sandboxed iframes (just like SillyTavern / JS-Slash-Runner),
                    //    so their global CSS/JS can NEVER break the parent SillyTavern theme or background!
                    s = s.replace(/(?:<!DOCTYPE\s+html[^>]*>\s*)?<html\b[\s\S]*?<\/html>/gi, function(m) {
                        return buildAutoIframePlaceholder(m, stash);
                    });
                    // Also catch stray <body>...</body> documents without <html> wrapper
                    s = s.replace(/<body\b[^>]*>[\s\S]*?<\/body>/gi, function(m) {
                        return buildAutoIframePlaceholder('<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head>' + m + '</html>', stash);
                    });
                    // 1) Protect <style>, <script>, <pre>, <svg> blocks verbatim (scoping global selectors in <style>)
                    s = s.replace(/<(style|script|pre|svg)\b[^>]*>[\s\S]*?<\/\1>/gi, function(m, tag) {
                        const tok = '@@STASH_' + stash.length + '@@';
                        const val = tag.toLowerCase() === 'style' ? scopeFragmentStyle(m) : m;
                        stash.push({ type: 'raw', html: val });
                        return tok;
                    });
                    // 2) Walk HTML tags vs text nodes; ONLY convert \n -> <br> outside HTML container blocks (depth === 0)
                    //    so story paragraphs keep all line breaks while HTML status bars / flex cards stay pixel-perfect!
                    const containerRe = /^<(\/?)(div|section|article|header|footer|aside|nav|main|details|summary|table|thead|tbody|tfoot|tr|td|th|ul|ol|li|figure|form|blockquote|iframe)\b/i;
                    const parts = s.split(/(<[^>]+>)/g);
                    let depth = 0;
                    for (let i = 0; i < parts.length; i++) {
                        const tok = parts[i];
                        if (!tok) continue;
                        if (i % 2 === 1) {
                            const cm = containerRe.exec(tok);
                            if (cm) {
                                const isClose = cm[1] === '/';
                                const isSelf = /\/\s*>$/.test(tok);
                                if (!isSelf) {
                                    if (isClose) depth = Math.max(0, depth - 1);
                                    else depth++;
                                }
                            }
                        } else if (depth === 0) {
                            let chunk = tok;
                            if (i > 0 && /^\s*\n/.test(chunk)) chunk = chunk.replace(/^[ \t]*\n/, '');
                            if (i < parts.length - 1 && /\n[ \t]*$/.test(chunk)) chunk = chunk.replace(/\n[ \t]*$/, '');
                            if (chunk) {
                                // Convert consecutive Markdown blockquote lines ("> ...") into standard <blockquote><p>...</p></blockquote>
                                const lines = chunk.split('\n');
                                const outLines = [];
                                let bqBuf = [];
                                const flushBq = function() {
                                    if (!bqBuf.length) return;
                                    outLines.push('<blockquote><p>' + bqBuf.join('<br>') + '</p></blockquote>');
                                    bqBuf = [];
                                };
                                const fmtInline = function(line) {
                                    return line
                                        .replace(/`([^`\n]+)`/g, '<code>$1</code>')
                                        .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
                                        .replace(/__([^_\n]+)__/g, '<u>$1</u>')
                                        .replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>')
                                        // Wrap dialogue quotes in <q> (keeping original quotation marks, matching SillyTavern style.css)
                                        .replace(/(“[^“”\n]+”|「[^「」\n]+」|『[^『』\n]+』|"[^"\n]+")/g, '<q>$1</q>');
                                };
                                for (let li = 0; li < lines.length; li++) {
                                    const bm = /^[ \t]*>[ \t]?(.*)$/.exec(lines[li]);
                                    if (bm) {
                                        bqBuf.push(fmtInline(bm[1]));
                                    } else {
                                        flushBq();
                                        outLines.push(fmtInline(lines[li]));
                                    }
                                }
                                flushBq();
                                chunk = outLines.join('<br>').replace(/<\/blockquote><br>/g, '</blockquote>').replace(/<br><blockquote>/g, '<blockquote>');
                            }
                            parts[i] = chunk;
                        }
                    }
                    s = parts.join('');
                    // 3) Restore protected blocks (iframe placeholders become real mount points)
                    const iframes = [];
                    for (let k = 0; k < stash.length; k++) {
                        const entry = stash[k];
                        if (entry.type === 'iframe') {
                            iframes.push(entry);
                            s = s.replace('@@STASH_' + k + '@@', '<div class="st-iso-wrap" style="width:100%;margin:8px 0;"><iframe id="' + entry.id + '" sandbox="allow-scripts allow-same-origin" style="width:100%;min-height:120px;border:0;background:transparent;display:block;overflow:hidden;" scrolling="no"></iframe></div>');
                        } else {
                            s = s.replace('@@STASH_' + k + '@@', function() { return entry.html; });
                        }
                    }
                    return { html: s, iframes: iframes };
                }

                function mountIsolatedIframes(iframes) {
                    if (!iframes || !iframes.length) return;
                    for (const item of iframes) {
                        const frame = document.getElementById(item.id);
                        if (!frame) continue;
                        frame.onload = function() {
                            const resize = function() {
                                try {
                                    const d = frame.contentDocument || (frame.contentWindow && frame.contentWindow.document);
                                    if (!d) return;
                                    const h = Math.max(
                                        d.body ? d.body.scrollHeight : 0,
                                        d.documentElement ? d.documentElement.scrollHeight : 0
                                    );
                                    if (h > 40) frame.style.height = (h + 12) + 'px';
                                } catch (e) {}
                            };
                            resize();
                            setTimeout(resize, 180);
                            setTimeout(resize, 600);
                            try {
                                const d = frame.contentDocument;
                                if (d && d.body && typeof ResizeObserver !== 'undefined') {
                                    new ResizeObserver(resize).observe(d.body);
                                }
                            } catch (e) {}
                        };
                        frame.srcdoc = item.html;
                    }
                }

                window.__stRenderGreeting = function(rawInput) {
                    let text = String(rawInput || '');
                    for (const r of rules) {
                        if (r.disabled || !r.findRegex) continue;
                        try {
                            let pat = r.findRegex.trim();
                            let flags = 'gm';
                            if (pat.startsWith('/') && pat.length > 2) {
                                const last = pat.lastIndexOf('/');
                                if (last > 0) {
                                    flags = pat.slice(last + 1).replace(/[^gimsuy]/g, '') || 'gm';
                                    pat = pat.slice(1, last);
                                }
                            }
                            const re = new RegExp(pat, flags);
                            text = text.replace(re, r.replaceString || '');
                        } catch (e) {}
                    }
                    text = text.replace(/```[a-zA-Z0-9_-]*[ \t]*\r?\n?([\s\S]*?)```/g, '$1');
                    text = text.replace(/^\s*```[a-zA-Z0-9_-]*\s*$/gm, '');
                    const rendered = formatHybridMarkdownHtml(text);
                    const target = document.getElementById('st-render-slot');
                    if (target) {
                        target.innerHTML = rendered.html;
                        mountIsolatedIframes(rendered.iframes);
                        target.querySelectorAll('script').forEach(old => {
                            const s = document.createElement('script');
                            s.textContent = old.textContent;
                            old.replaceWith(s);
                        });
                    }
                };
                window.__stRenderGreeting($greetingJson);
            })();
        """.trimIndent()

        if (renderMode == "theme" && themeId.isNotEmpty()) {
            val bundle = extractThemeBundleForGreeting(themeId)
            if (bundle != null) {
                val hasBoundBg = BackgroundRepository.getInstance(this).getBoundBackground(themeId) != null
                return wrapInThemedStShell(
                    bodyHtml = """<div id="st-render-slot"></div>""",
                    extraScript = script,
                    charName = titleText,
                    hasAvatar = charId.isNotEmpty(),
                    theme = bundle,
                    hasBoundBg = hasBoundBg
                )
            }
        }

        // Plain mode: NO chat bubble, NO avatar — clean full-width text + regex render
        return wrapInPlainShell(
            bodyHtml = """<div id="st-render-slot"></div>""",
            extraScript = script
        )
    }

    private fun extractThemeBundleForGreeting(themeId: String): GreetingThemeBundle? {
        cachedThemeBundlePair?.let { (cachedId, cachedBundle) ->
            if (cachedId == themeId) return cachedBundle
        }
        return try {
            val (_, raw) = vaultRepo.readSourceRawText(themeId)
            val trimmed = raw.trim()
            val rootVars = StringBuilder()
            val bodyClasses = mutableListOf("charlist_grid")
            var customCss = ""
            if (trimmed.startsWith("{")) {
                val json = JSONObject(trimmed)
                customCss = json.optString("custom_css", "")
                when (json.optInt("chat_display", 0)) {
                    1 -> bodyClasses.add("bubblechat")
                    2 -> bodyClasses.add("documentstyle")
                }
                when (json.optInt("avatar_style", 0)) {
                    1 -> bodyClasses.add("big-avatars")
                    2 -> bodyClasses.add("square-avatars")
                    3 -> bodyClasses.add("rounded-avatars")
                }
                if (json.optBoolean("waifuMode", false)) bodyClasses.add("waifuMode")
                if (json.optBoolean("noShadows", false)) bodyClasses.add("noShadows")
                if (json.optBoolean("fast_ui_mode", false)) bodyClasses.add("no-blur")
                if (json.optBoolean("reduced_motion", false)) bodyClasses.add("reduced-motion")
                if (json.optBoolean("hideChatAvatars_enabled", false)) bodyClasses.add("hideChatAvatars")

                fun putColor(jsonKey: String, cssVar: String) {
                    val v = json.optString(jsonKey, "").trim()
                    if (v.isNotEmpty()) rootVars.append("  $cssVar: $v;\n")
                }
                putColor("main_text_color", "--SmartThemeBodyColor")
                putColor("italics_text_color", "--SmartThemeEmColor")
                putColor("underline_text_color", "--SmartThemeUnderlineColor")
                putColor("quote_text_color", "--SmartThemeQuoteColor")
                putColor("shadow_color", "--SmartThemeShadowColor")
                putColor("blur_tint_color", "--SmartThemeBlurTintColor")
                putColor("chat_tint_color", "--SmartThemeChatTintColor")
                putColor("user_mes_blur_tint_color", "--SmartThemeUserMesBlurTintColor")
                putColor("bot_mes_blur_tint_color", "--SmartThemeBotMesBlurTintColor")
                putColor("border_color", "--SmartThemeBorderColor")
                putColor("fastui_bg_color", "--SmartThemeFastUIBGColor")

                if (json.has("blur_strength")) rootVars.append("  --blurStrength: ${json.optDouble("blur_strength", 10.0)};\n")
                if (json.has("shadow_width")) rootVars.append("  --shadowWidth: ${json.optDouble("shadow_width", 2.0)};\n")
                if (json.has("font_scale")) rootVars.append("  --fontScale: ${json.optDouble("font_scale", 1.0)};\n")
                if (json.has("chat_width")) {
                    val cw = json.optDouble("chat_width", 50.0)
                    if (cw > 0) rootVars.append("  --sheldWidth: ${cw}vw;\n")
                }
            } else {
                customCss = trimmed
            }
            val (nonBlocking, asyncLinksStr) = StWebViewSandbox.extractNonBlockingCssImports(customCss, vaultRepo)

            val bundle = GreetingThemeBundle(
                rootVars = rootVars.toString(),
                customCss = nonBlocking,
                bodyClassAttr = bodyClasses.joinToString(" "),
                asyncLinks = asyncLinksStr
            )
            cachedThemeBundlePair = themeId to bundle
            bundle
        } catch (_: Exception) {
            null
        }
    }

    private fun wrapInPlainShell(bodyHtml: String, extraScript: String): String {
        val bgCol = if (previewDark) "#0C0C0E" else "#F7F7F5"
        val textCol = if (previewDark) "#E4E4E7" else "#18181B"
        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/fontawesome.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/solid.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/brands.min.css" />
<style>
  * { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 18px 16px 32px 16px;
    background: $bgCol; color: $textCol;
    font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Noto Sans SC", sans-serif;
    font-size: 15px; line-height: 1.75;
    word-break: break-word; overflow-x: hidden;
  }
  img { max-width: 100%; height: auto; border-radius: 8px; }
</style>
</head>
<body>
  $bodyHtml
  <script>$extraScript</script>
</body>
</html>
        """.trimIndent()
    }

    private fun wrapInThemedStShell(
        bodyHtml: String,
        extraScript: String,
        charName: String,
        hasAvatar: Boolean,
        theme: GreetingThemeBundle,
        hasBoundBg: Boolean = false
    ): String {
        val avatarHtml = if (hasAvatar) {
            """<div class="mesAvatarWrapper"><div class="avatar"><img src="${LOCAL_ORIGIN}__char_avatar__" /></div></div>"""
        } else ""
        val stamp = System.currentTimeMillis()
        val boundBgCss = if (hasBoundBg) {
            """#bg1 { background-image: url("__preview__/bound_bg?t=$stamp") !important; background-size: cover !important; background-position: center !important; background-repeat: no-repeat !important; }"""
        } else ""
        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/fontawesome.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/solid.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/brands.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}style.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/st-tailwind.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/backgrounds.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/toggle-dependent.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/mobile-styles.css" />
${theme.asyncLinks}
<style id="st-theme-vars">
:root {
${theme.rootVars}
}
html, body { margin: 0; padding: 0; overflow-x: hidden; }
#sheld { top: 0 !important; height: 100vh !important; max-height: 100vh !important; }
#chat { height: 100% !important; max-height: 100% !important; overflow-y: auto !important; padding-bottom: 48px !important; }
.mes_text img { max-width: 100%; height: auto; }
</style>
<style id="custom-css">
${theme.customCss}
</style>
</head>
<body class="${theme.bodyClassAttr}">
  <style>$boundBgCss</style>
  <div id="bg1"></div>
  <div id="bg_custom"></div>
  <div id="sheld">
    <div id="chat">
      <div class="mes" is_user="false" is_system="false">
        $avatarHtml
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <span class="name_text">${escapeHtml(charName)}</span>
          </div>
          <div class="mes_text">$bodyHtml</div>
        </div>
      </div>
    </div>
  </div>
  <script>$extraScript</script>
</body>
</html>
        """.trimIndent()
    }

    private fun wrapInStShell(
        bodyHtml: String,
        extraScript: String,
        charName: String,
        hasAvatar: Boolean
    ): String {
        val avatarHtml = if (hasAvatar) {
            """<img src="${LOCAL_ORIGIN}__char_avatar__" style="width:42px;height:42px;border-radius:50%;object-fit:cover;margin-right:10px;flex-shrink:0;" />"""
        } else ""

        val bgCol = if (previewDark) "#111114" else "#F7F7F5"
        val mesBg = if (previewDark) "#18181C" else "#FFFFFF"
        val mesBorder = if (previewDark) "#27272C" else "#E6E4DD"
        val textCol = if (previewDark) "#E4E4E7" else "#18181B"
        val mutedBg = if (previewDark) "rgba(255,255,255,0.05)" else "rgba(24,24,27,0.05)"

        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/fontawesome.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/solid.min.css" />
<link rel="stylesheet" href="${LOCAL_ORIGIN}css/brands.min.css" />
<style>
  * { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 0;
    background: $bgCol; color: $textCol;
    font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Noto Sans SC", sans-serif;
    font-size: 14.5px; line-height: 1.65;
  }
  #chat { padding: 14px; max-width: 100%; overflow-x: hidden; }
  .mes {
    display: flex; align-items: flex-start;
    background: $mesBg; border: 1px solid $mesBorder;
    border-radius: 14px; padding: 14px;
  }
  .mes_block { flex: 1; min-width: 0; overflow-x: auto; }
  .name_text { font-weight: 700; font-size: 13.5px; color: $textCol; margin-bottom: 6px; }
  .mes_text { color: $textCol; word-break: break-word; }
  .mes_text img { max-width: 100%; height: auto; border-radius: 8px; }
  #sandbox-console { background: $mutedBg !important; }
  #mock-toast {
    position: fixed; bottom: 18px; left: 50%; transform: translateX(-50%);
    background: #18181B; color: #F4F4F5; border: 1px solid #323238;
    padding: 8px 16px; border-radius: 999px; font-size: 12.5px;
    opacity: 0; pointer-events: none; transition: opacity .2s; z-index: 9999;
  }
</style>
<script>
// Lightweight Tavern Helper & jQuery Mock Bridge for safe offline preview
(function() {
  const logs = [];
  window.__sandboxLog = function(msg) {
    logs.push(String(msg));
    const el = document.getElementById('sandbox-console');
    if (el) el.textContent = logs.slice(-20).join('\n');
  };
  const showToast = function(msg) {
    window.__sandboxLog('[Toast] ' + msg);
    const t = document.getElementById('mock-toast');
    if (t) { t.textContent = String(msg); t.style.opacity = '1'; setTimeout(() => t.style.opacity = '0', 1800); }
  };
  window.toastr = { info: showToast, success: showToast, warning: showToast, error: showToast };

  const memVars = {};
  const listeners = {};
  window.TavernHelper = {
    getVariables: () => Object.assign({}, memVars),
    replaceVariables: (v) => { Object.assign(memVars, v || {}); window.__sandboxLog('replaceVariables'); },
    insertOrAssignVariables: (v) => { Object.assign(memVars, v || {}); window.__sandboxLog('insertOrAssignVariables'); },
    getChatMessages: () => [{ message_id: 0, name: ${JSONObject.quote(charName)}, message: '' }],
    getLastMessageId: () => 0,
    triggerSlash: (cmd) => { window.__sandboxLog('triggerSlash: ' + cmd); return Promise.resolve(''); },
    eventOn: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); window.__sandboxLog('eventOn: ' + ev); },
    eventOnce: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); },
    eventEmit: (ev, ...args) => { (listeners[ev] || []).forEach(fn => { try { fn(...args); } catch(e){} }); },
    generate: () => { showToast('沙盒模式：已拦截大模型生成调用'); return Promise.resolve(''); }
  };
  window.SillyTavern = { getContext: () => ({ chat: [], name1: 'User', name2: ${JSONObject.quote(charName)} }) };
  window.eventOn = window.TavernHelper.eventOn;
  window.triggerSlash = window.TavernHelper.triggerSlash;

  // Minimal jQuery-compatible wrapper ($) if not loaded
  if (!window.jQuery) {
    function wrap(els) {
      const list = Array.isArray(els) ? els : (els ? [els] : []);
      const api = {
        length: list.length,
        get: (i) => i == null ? list : list[i],
        each: (fn) => { list.forEach((el, i) => fn.call(el, i, el)); return api; },
        find: (sel) => wrap(list.flatMap(el => Array.from(el.querySelectorAll(sel)))),
        html: (v) => v === undefined ? (list[0]?.innerHTML || '') : (list.forEach(e => e.innerHTML = v), api),
        text: (v) => v === undefined ? (list[0]?.textContent || '') : (list.forEach(e => e.textContent = v), api),
        val: (v) => v === undefined ? (list[0]?.value || '') : (list.forEach(e => e.value = v), api),
        css: (k, v) => { list.forEach(e => { if (typeof k === 'object') Object.assign(e.style, k); else e.style[k] = v; }); return api; },
        append: (h) => { list.forEach(e => { if (typeof h === 'string') e.insertAdjacentHTML('beforeend', h); else if (h instanceof Node) e.appendChild(h); }); return api; },
        prepend: (h) => { list.forEach(e => { if (typeof h === 'string') e.insertAdjacentHTML('afterbegin', h); else if (h instanceof Node) e.prepend(h); }); return api; },
        addClass: (c) => (list.forEach(e => c.split(/\s+/).forEach(x => x && e.classList.add(x))), api),
        removeClass: (c) => (list.forEach(e => c.split(/\s+/).forEach(x => x && e.classList.remove(x))), api),
        toggleClass: (c) => (list.forEach(e => e.classList.toggle(c)), api),
        on: (ev, fn) => (list.forEach(e => e.addEventListener(ev, fn)), api),
        click: (fn) => fn ? api.on('click', fn) : (list.forEach(e => e.click()), api),
        remove: () => (list.forEach(e => e.remove()), api),
        ready: (fn) => { if (document.readyState !== 'loading') fn(); else document.addEventListener('DOMContentLoaded', fn); return api; }
      };
      return api;
    }
    window.$ = window.jQuery = function(sel) {
      if (typeof sel === 'function') {
        if (document.readyState !== 'loading') sel(); else document.addEventListener('DOMContentLoaded', sel);
        return;
      }
      if (typeof sel === 'string') {
        if (sel.trim().startsWith('<')) {
          const d = document.createElement('div'); d.innerHTML = sel; return wrap(Array.from(d.childNodes));
        }
        return wrap(Array.from(document.querySelectorAll(sel)));
      }
      return wrap(sel);
    };
  }
})();
</script>
</head>
<body>
  <div id="chat">
    <div class="mes">
      $avatarHtml
      <div class="mes_block">
        <div class="name_text">${escapeHtml(charName)}</div>
        <div class="mes_text">$bodyHtml</div>
      </div>
    </div>
  </div>
  <div id="mock-toast"></div>
  <script>
    $extraScript
  </script>
</body>
</html>
        """.trimIndent()
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun guessMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "css" -> "text/css"
        "js" -> "application/javascript"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    private data class PreviewPayload(
        val mode: String,
        val title: String,
        val findRegex: String = "",
        val replaceString: String = "",
        val scriptCode: String = "",
        val rawSource: String = "",
        val greetingText: String = "",
        val greetingItems: List<Pair<String, String>> = emptyList(),
        val greetingIndex: Int = 0,
        val regexListJson: String = "",
        val charId: String = "",
        val presetId: String = "",
        val themeId: String = ""
    )

    companion object {
        private const val LOCAL_ORIGIN = "https://st.local/"
        private val stAssetRamCache = ConcurrentHashMap<String, ByteArray>()
        const val MODE_REGEX = "regex"
        const val MODE_HELPER = "helper"
        const val MODE_GREETING_RENDER = "greeting"

        private const val EXTRA_MODE = "mode"
        private const val EXTRA_TITLE = "title"

        @Volatile
        private var pendingPayload: PreviewPayload? = null

        fun openRegex(
            ctx: Context,
            title: String,
            findRegex: String,
            replaceString: String,
            rawSource: String = "",
            sampleInput: String = ""
        ) {
            pendingPayload = PreviewPayload(
                mode = MODE_REGEX,
                title = title,
                findRegex = findRegex,
                replaceString = replaceString,
                rawSource = rawSource,
                greetingText = sampleInput
            )
            ctx.startActivity(Intent(ctx, ComponentPreviewActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_REGEX)
                putExtra(EXTRA_TITLE, title)
            })
        }

        fun openHelper(
            ctx: Context,
            title: String,
            scriptCode: String,
            rawSource: String = "",
            presetId: String = "",
            themeId: String = ""
        ) {
            pendingPayload = PreviewPayload(
                mode = MODE_HELPER,
                title = title,
                scriptCode = scriptCode,
                rawSource = rawSource,
                presetId = presetId,
                themeId = themeId
            )
            ctx.startActivity(Intent(ctx, ComponentPreviewActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_HELPER)
                putExtra(EXTRA_TITLE, title)
            })
        }

        fun openCharacterGreeting(
            ctx: Context,
            charId: String,
            charName: String,
            greeting: String,
            regexRules: List<Triple<String, String, Boolean>>,
            allGreetings: List<Pair<String, String>> = emptyList(),
            initialIndex: Int = 0
        ) {
            val arr = JSONArray()
            for ((find, rep, dis) in regexRules) {
                arr.put(JSONObject().apply {
                    put("findRegex", find)
                    put("replaceString", rep)
                    put("disabled", dis)
                })
            }
            pendingPayload = PreviewPayload(
                mode = MODE_GREETING_RENDER,
                title = charName,
                charId = charId,
                greetingText = greeting,
                greetingItems = allGreetings,
                greetingIndex = initialIndex,
                regexListJson = arr.toString()
            )
            ctx.startActivity(Intent(ctx, ComponentPreviewActivity::class.java).apply {
                putExtra(EXTRA_MODE, MODE_GREETING_RENDER)
                putExtra(EXTRA_TITLE, charName)
            })
        }
    }
}

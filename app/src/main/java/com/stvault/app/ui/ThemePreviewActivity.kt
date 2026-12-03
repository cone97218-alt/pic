package com.stvault.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.stvault.app.R
import com.stvault.app.core.ImageDownloader
import com.stvault.app.core.VaultRepository
import com.stvault.app.databinding.ActivityThemePreviewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap

class ThemePreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityThemePreviewBinding
    private lateinit var repo: VaultRepository

    private var currentSourceId: String = ""
    private var currentTitle: String = ""
    private var currentRawText: String = ""
    private var currentFileName: String = ""
    private var siblingVariants: List<com.stvault.app.model.SourceRecord> = emptyList()
    private var isRandomDrawMode: Boolean = false
    private var currentRandomBucketIdx: Int = -1
    private var pickingAvatarType: String = "ai" // "ai" | "user"
    private val bgRepo by lazy { com.stvault.app.core.BackgroundRepository.getInstance(this) }
    private val libRepo by lazy { com.stvault.app.core.ResourceLibraryRepository.getInstance(this) }
    private var runLinkedScripts: Boolean = true
    private var currentLinkedScriptCount: Int = 0
    // null = use theme default bound bg; "" = temporarily no bg; non-empty = specific bgId
    private var activePreviewBgId: String? = null

    private val prefs by lazy { getSharedPreferences("st_preview_prefs", Context.MODE_PRIVATE) }
    private val aiAvatarFile by lazy { File(filesDir, "preview_ai_avatar.img") }
    private val userAvatarFile by lazy { File(filesDir, "preview_user_avatar.img") }

    private val codeEditorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK && currentSourceId.isNotEmpty()) {
                loadThemeById(currentSourceId)
            }
        }

    private val pickAvatarLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val dst = if (pickingAvatarType == "ai") aiAvatarFile else userAvatarFile
                        contentResolver.openInputStream(uri)?.use { inp ->
                            dst.outputStream().use { out -> inp.copyTo(out) }
                        }
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (ok) {
                    toast(if (pickingAvatarType == "ai") "AI 头像已更新" else "角色头像已更新")
                    renderPreview()
                } else {
                    toast("头像保存失败")
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityThemePreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = VaultRepository.getInstance(this)
        binding.btnClosePreview.setOnClickListener { finish() }
        binding.btnPreviewSettings.setOnClickListener { showPreviewSettingsDialog() }
        binding.btnPreviewInstall.setOnClickListener { showInstallToTavernSheet() }
        binding.btnPreviewScripts.setOnClickListener {
            runLinkedScripts = !runLinkedScripts
            updateLinkedScriptBtn()
            toast(if (runLinkedScripts) "已启用关联脚本 ($currentLinkedScriptCount)" else "已暂停关联脚本")
            renderPreview()
        }
        isRandomDrawMode = intent.getBooleanExtra(EXTRA_RANDOM_DRAW, false)
        currentRandomBucketIdx = intent.getIntExtra(EXTRA_RANDOM_BUCKET_IDX, -1)
        if (isRandomDrawMode && randomDrawPool.sumOf { it.size } > 1) {
            binding.btnPreviewRedraw.visibility = View.VISIBLE
            binding.btnPreviewRedraw.setOnClickListener { redrawRandomTheme() }
        }
        binding.btnPreviewEditCode.setOnClickListener {
            if (currentSourceId.isNotEmpty()) {
                codeEditorLauncher.launch(
                    CodeEditorActivity.createIntent(this, CodeEditorActivity.MODULE_THEME, currentSourceId, currentTitle)
                )
            }
        }
        binding.btnVariantPrev.setOnClickListener { stepVariant(-1) }
        binding.btnVariantNext.setOnClickListener { stepVariant(1) }
        binding.tvPreviewTitle.setOnClickListener {
            if (siblingVariants.size > 1) showVariantPickerSheet()
        }
        setupDraggableBgFab()
        binding.btnPreviewBgPrev.setOnClickListener { cyclePreviewBackground(-1) }
        binding.btnPreviewBgNext.setOnClickListener { cyclePreviewBackground(1) }

        val web = binding.webPreview
        // Horizontal swipe gesture to switch between series variants (does not interfere with vertical scroll or edge-back)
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
                if (siblingVariants.size <= 1 || e1 == null) return false
                val w = web.width.toFloat()
                if (w > 0f && (e1.x < edgeGuardPx || e1.x > w - edgeGuardPx)) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > minSwipeDist && abs(dx) > abs(dy) * 1.8f && abs(velocityX) > 250f) {
                    if (dx < 0f) stepVariant(1) else stepVariant(-1)
                    return true
                }
                return false
            }
        })
        web.setOnTouchListener { _, event ->
            swipeDetector.onTouchEvent(event)
            false
        }
        // Eliminate white flash on initial load
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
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

        web.webViewClient = object : WebViewClient() {
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                binding.pbPreviewLoading.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.pbPreviewLoading.visibility = View.GONE
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null

                // 1. Custom local preview avatars & bound/trial theme background (with exact detected MIME type)
                if (url.startsWith("${ST_LOCAL_ORIGIN}__preview__/bound_bg")) {
                    val reqId = request?.url?.getQueryParameter("id")?.trim().orEmpty()
                    val resolvedId = when {
                        reqId.isNotEmpty() -> reqId
                        activePreviewBgId != null -> activePreviewBgId.orEmpty()
                        else -> bgRepo.getBoundBgId(currentSourceId)
                    }
                    val bgRec = if (resolvedId.isNotEmpty()) bgRepo.getById(resolvedId) else null
                    val bgFile = bgRec?.let { bgRepo.getFile(it) }
                    if (bgFile != null && bgFile.exists()) {
                        return try {
                            val bytes = bgFile.readBytes()
                            val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
                            WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                        } catch (_: Exception) {
                            null
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
                if (url.startsWith("${ST_LOCAL_ORIGIN}__preview__/ai_avatar") && aiAvatarFile.exists()) {
                    return try {
                        val bytes = aiAvatarFile.readBytes()
                        val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
                        WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                    } catch (_: Exception) {
                        null
                    }
                }
                if (url.startsWith("${ST_LOCAL_ORIGIN}__preview__/user_avatar") && userAvatarFile.exists()) {
                    return try {
                        val bytes = userAvatarFile.readBytes()
                        val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
                        WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
                    } catch (_: Exception) {
                        null
                    }
                }

                // 2. Local bundled SillyTavern frontend assets (served from RAM cache for instant render!)
                if (url.startsWith(ST_LOCAL_ORIGIN)) {
                    val relPath = url.removePrefix(ST_LOCAL_ORIGIN).substringBefore('?').trimStart('/')
                    if (relPath.isNotEmpty() && !relPath.startsWith("__preview__/")) {
                        return try {
                            val bytes = assetRamCache.getOrPut(relPath) {
                                assets.open("st/$relPath").use { it.readBytes() }
                            }
                            val mime = guessLocalAssetMime(relPath)
                            val encoding = if (mime.startsWith("text/") || mime == "application/javascript") "UTF-8" else null
                            val headers = mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "public, max-age=31536000"
                            )
                            WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(bytes))
                        } catch (_: Exception) {
                            // CRITICAL: NEVER return null for sillytavern.local/* or WebView hangs 20s on DNS timeout!
                            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                // 3. Local Vault cached images & fonts
                val cached = repo.getCachedAssetByUrl(url)
                if (cached != null) {
                    return try {
                        val headers = mapOf("Access-Control-Allow-Origin" to "*")
                        WebResourceResponse(
                            cached.second,
                            null,
                            200,
                            "OK",
                            headers,
                            FileInputStream(cached.first)
                        )
                    } catch (_: Exception) {
                        null
                    }
                }

                return null
            }
        }

        val sourceId = intent.getStringExtra(EXTRA_SOURCE_ID)
        if (sourceId.isNullOrBlank()) {
            toast("缺少美化信息")
            finish()
            return
        }

        loadThemeById(sourceId)
    }

    private fun loadThemeById(sourceId: String) {
        currentSourceId = sourceId
        activePreviewBgId = null
        refreshPreviewBgPill()
        binding.pbPreviewLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val src = repo.getSourceById(sourceId)
                    val (fileName, rawText) = repo.readSourceRawText(sourceId)
                    val variants = if (src != null && src.seriesKey.isNotEmpty()) {
                        repo.getVariantsForTheme(src.seriesKey)
                    } else emptyList()
                    Triple(src, fileName to rawText, variants)
                }
                val (src, pair, variants) = data
                currentFileName = pair.first
                currentRawText = pair.second
                currentTitle = src?.name?.ifBlank { pair.first } ?: pair.first
                siblingVariants = variants
                binding.tvPreviewTitle.text = currentTitle
                updateVariantBar()
                renderPreview()
            } catch (e: Exception) {
                binding.pbPreviewLoading.visibility = View.GONE
                toast("无法预览：${e.message}")
                finish()
            }
        }
    }

    private fun updateVariantBar() {
        if (siblingVariants.size <= 1) {
            binding.btnVariantPrev.visibility = View.GONE
            binding.btnVariantNext.visibility = View.GONE
            binding.tvPreviewTitle.text = currentTitle
            return
        }
        binding.btnVariantPrev.visibility = View.VISIBLE
        binding.btnVariantNext.visibility = View.VISIBLE
        val idx = siblingVariants.indexOfFirst { it.id == currentSourceId }.coerceAtLeast(0)
        val cur = siblingVariants[idx]
        val vTag = cur.variantTag.trim()
        val displayTitle = vTag.ifEmpty { cur.name.ifBlank { currentTitle } }
        binding.tvPreviewTitle.text = "$displayTitle (${idx + 1}/${siblingVariants.size}) ▾"
    }

    private fun stepVariant(delta: Int) {
        if (siblingVariants.size <= 1) return
        val curIdx = siblingVariants.indexOfFirst { it.id == currentSourceId }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + siblingVariants.size) % siblingVariants.size
        val next = siblingVariants[nextIdx]
        com.stvault.app.core.ThemeVariantGrouper.setPreferredVariant(this, next.seriesKey, next.id)
        loadThemeById(next.id)
    }

    private fun showVariantPickerSheet() {
        if (siblingVariants.size <= 1) return
        val actions = siblingVariants.map { v ->
            SheetAction(
                label = v.variantTag.ifBlank { v.name },
                subtitle = v.name,
                checked = (v.id == currentSourceId)
            ) {
                if (v.id != currentSourceId) {
                    com.stvault.app.core.ThemeVariantGrouper.setPreferredVariant(this, v.seriesKey, v.id)
                    loadThemeById(v.id)
                }
            }
        }
        VaultSheets.actionList(this, title = "切换配色 / 变体 (${siblingVariants.size})", actions = actions)
    }

    private fun showInstallToTavernSheet() {
        if (currentSourceId.isBlank() || currentRawText.isBlank()) return
        val bridge = com.stvault.app.core.TavernBridgeManager.getInstance(this)
        fun doPush(repaired: Boolean) {
            lifecycleScope.launch {
                try {
                    val (fn, bytes) = withContext(Dispatchers.IO) {
                        val outText = if (repaired) {
                            repo.repairRawText(currentRawText, currentFileName, "base64_webp").repairedText
                        } else currentRawText
                        val preferredBase = currentTitle.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()
                        val safeName = when {
                            preferredBase.isNotEmpty() -> if (preferredBase.endsWith(".json", ignoreCase = true)) preferredBase else "$preferredBase.json"
                            currentFileName.endsWith(".json", ignoreCase = true) -> currentFileName
                            else -> "theme.json"
                        }
                        safeName to outText.toByteArray(Charsets.UTF_8)
                    }
                    if (!bridge.isRunning()) {
                        try { com.stvault.app.service.TavernBridgeService.start(this@ThemePreviewActivity) } catch (_: Exception) {}
                        withContext(Dispatchers.IO) { bridge.startServer() }
                    }
                    val tags = withContext(Dispatchers.IO) {
                        repo.getSourceById(currentSourceId)?.categories ?: emptyList()
                    }
                    bridge.enqueueOutbox("theme", currentTitle, fn, bytes, tags)
                    toast("已加入待装入队列，切回 TT 酒馆自动装入")
                    LinkedComponentPushHelper.promptIfLinked(
                        this@ThemePreviewActivity,
                        "theme",
                        currentSourceId,
                        bridge,
                        com.stvault.app.core.ResourceLibraryRepository.getInstance(this@ThemePreviewActivity)
                    )
                } catch (e: Exception) {
                    toast("推送失败：${e.message}")
                }
            }
        }
        fun confirmAndPush(repaired: Boolean) {
            if (bridge.isThemeInstalled(currentTitle, currentFileName)) {
                VaultSheets.confirm(
                    ctx = this,
                    title = "酒馆中已有同名美化",
                    message = "「$currentTitle」已在酒馆中安装，继续装入将覆盖更新酒馆里的原美化，确定继续吗？",
                    confirmText = "覆盖装入"
                ) { doPush(repaired) }
            } else {
                doPush(repaired)
            }
        }
        VaultSheets.actionList(
            ctx = this,
            title = "装入酒馆 · $currentTitle",
            actions = listOf(
                SheetAction("推送原版", "保持原始代码直接装入 TT 酒馆") { confirmAndPush(false) },
                SheetAction("推送图床修复版", "将已缓存图床离线内嵌后再装入") { confirmAndPush(true) }
            )
        )
    }

    private fun renderPreview() {
        if (currentRawText.isBlank()) return
        binding.pbPreviewLoading.visibility = View.VISIBLE
        val titleSnap = currentTitle
        val rawSnap = currentRawText
        val sourceIdSnap = currentSourceId
        val siblingIdsSnap = siblingVariants.map { it.id }
        val scriptsEnabledSnap = runLinkedScripts
        lifecycleScope.launch {
            val (html, scriptCount) = withContext(Dispatchers.Default) {
                val scripts = collectLinkedHelperScripts(sourceIdSnap, siblingIdsSnap)
                val built = buildRealSillyTavernHtml(
                    titleSnap,
                    rawSnap,
                    if (scriptsEnabledSnap) scripts else emptyList()
                )
                built to scripts.size
            }
            if (!isFinishing && !isDestroyed) {
                currentLinkedScriptCount = scriptCount
                updateLinkedScriptBtn()
                binding.webPreview.loadDataWithBaseURL(ST_LOCAL_ORIGIN, html, "text/html", "UTF-8", null)
            }
        }
    }

    private fun updateLinkedScriptBtn() {
        if (currentLinkedScriptCount <= 0) {
            binding.btnPreviewScripts.visibility = View.GONE
            return
        }
        binding.btnPreviewScripts.visibility = View.VISIBLE
        binding.btnPreviewScripts.text = if (runLinkedScripts) "脚本" else "脚本·关"
        binding.btnPreviewScripts.setTextColor(
            ContextCompat.getColor(this, if (runLinkedScripts) R.color.accent else R.color.text_muted)
        )
    }

    private fun collectLinkedHelperScripts(sourceId: String, siblingIds: List<String>): List<Pair<String, String>> {
        if (sourceId.isBlank()) return emptyList()
        var helpers = libRepo.getComponentsLinkedTo("theme", sourceId).filter { it.type == "helper" }
        if (helpers.isEmpty() && siblingIds.size > 1) {
            val seen = HashSet<String>()
            val merged = mutableListOf<com.stvault.app.model.ComponentRecord>()
            for (sid in siblingIds) {
                for (c in libRepo.getComponentsLinkedTo("theme", sid)) {
                    if (c.type == "helper" && seen.add(c.id)) merged.add(c)
                }
            }
            helpers = merged
        }
        if (helpers.isEmpty()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (h in helpers) {
            val raw = libRepo.readComponentText(h).trim()
            if (raw.isEmpty()) continue
            val extracted = extractHelperJsCodes(raw)
            if (extracted.isNotEmpty()) {
                for ((idx, js) in extracted.withIndex()) {
                    val label = if (extracted.size > 1) "${h.name}#${idx + 1}" else h.name
                    out.add(label to js)
                }
            }
        }
        return out
    }

    private fun extractHelperJsCodes(raw: String): List<String> {
        val t = raw.trim()
        if (t.isEmpty()) return emptyList()
        if (t.startsWith("{")) {
            return try {
                val o = JSONObject(t)
                val res = mutableListOf<String>()
                o.optJSONArray("scripts")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        if (item.has("enabled") && !item.optBoolean("enabled", true)) continue
                        val code = item.optString("content", item.optString("script", "")).trim()
                        if (code.isNotEmpty()) res.add(code)
                    }
                }
                if (res.isEmpty()) {
                    val single = o.optString("content", o.optString("script", "")).trim()
                    if (single.isNotEmpty()) res.add(single)
                }
                res
            } catch (_: Throwable) {
                emptyList()
            }
        }
        if (t.startsWith("[")) {
            return try {
                val arr = org.json.JSONArray(t)
                val res = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.has("enabled") && !item.optBoolean("enabled", true)) continue
                    val code = item.optString("content", item.optString("script", "")).trim()
                    if (code.isNotEmpty()) res.add(code)
                }
                res
            } catch (_: Throwable) {
                emptyList()
            }
        }
        return listOf(t)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableBgFab() {
        val dock = binding.boxPreviewBgFab
        val touchSlop = 8f * resources.displayMetrics.density
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var isDragging = false

        binding.btnPreviewBgSwitch.setOnTouchListener { _, event ->
            val parent = dock.parent as? View ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = dock.x
                    startY = dock.y
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val maxX = (parent.width - dock.width).coerceAtLeast(0).toFloat()
                        val maxY = (parent.height - dock.height).coerceAtLeast(0).toFloat()
                        dock.x = (startX + dx).coerceIn(0f, maxX)
                        dock.y = (startY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) showPreviewBgSwitcherSheet()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun currentEffectiveBgId(): String {
        return activePreviewBgId ?: bgRepo.getBoundBgId(currentSourceId)
    }

    private fun refreshPreviewBgPill() {
        val allBgs = bgRepo.getAll()
        if (allBgs.isEmpty()) {
            binding.boxPreviewBgFab.visibility = View.GONE
            return
        }
        binding.boxPreviewBgFab.visibility = View.VISIBLE
        val boundIds = bgRepo.getBoundBgIds(currentSourceId)
        val effId = currentEffectiveBgId()
        val isTrial = effId.isNotEmpty() && effId !in boundIds
        val canCycle = if (boundIds.size >= 2) true else allBgs.size >= 2
        binding.btnPreviewBgPrev.visibility = if (canCycle) View.VISIBLE else View.GONE
        binding.btnPreviewBgNext.visibility = if (canCycle) View.VISIBLE else View.GONE
        binding.btnPreviewBgSwitch.text = when {
            isTrial -> "背景·试搭"
            boundIds.size > 1 -> {
                val idx = boundIds.indexOf(effId)
                if (idx >= 0) "背景 ${idx + 1}/${boundIds.size}" else "背景"
            }
            else -> "背景"
        }
    }

    private fun applyLiveBackground(bgId: String?) {
        activePreviewBgId = bgId
        val eff = currentEffectiveBgId()
        val url = if (eff.isNotEmpty()) {
            "${ST_LOCAL_ORIGIN}__preview__/bound_bg?id=$eff&t=${System.currentTimeMillis()}"
        } else {
            ""
        }
        val escaped = org.json.JSONObject.quote(url)
        val js = """
            (function(u) {
              var el = document.getElementById('bg1');
              if (!el) return;
              if (u) {
                el.style.setProperty('background-image', 'url("' + u + '")', 'important');
                el.style.setProperty('background-size', 'cover', 'important');
                el.style.setProperty('background-position', 'center', 'important');
                el.style.setProperty('background-repeat', 'no-repeat', 'important');
              } else {
                el.style.removeProperty('background-image');
              }
            })($escaped);
        """.trimIndent()
        binding.webPreview.evaluateJavascript(js, null)
        refreshPreviewBgPill()
    }

    private fun cyclePreviewBackground(delta: Int) {
        val bound = bgRepo.getBoundBackgrounds(currentSourceId)
        val pool = if (bound.size >= 2) bound else bgRepo.getAll()
        if (pool.size < 2) return
        val curId = currentEffectiveBgId()
        val curIdx = pool.indexOfFirst { it.id == curId }
        val nextIdx = if (curIdx < 0) 0 else (curIdx + delta + pool.size) % pool.size
        val nextBg = pool[nextIdx]
        applyLiveBackground(nextBg.id)
        toast("预览背景：${nextBg.name}")
    }

    private fun showPreviewBgSwitcherSheet() {
        val allBgs = bgRepo.getAll()
        if (allBgs.isEmpty()) {
            toast("背景库暂无图片")
            return
        }
        val boundBgs = bgRepo.getBoundBackgrounds(currentSourceId)
        val boundIds = boundBgs.map { it.id }.toSet()
        val effId = currentEffectiveBgId()
        val effBg = if (effId.isNotEmpty()) bgRepo.getById(effId) else null
        val isTrial = effBg != null && effBg.id !in boundIds

        val actions = mutableListOf<SheetAction>()
        if (isTrial && effBg != null) {
            actions.add(SheetAction("绑定当前试搭背景「${effBg.name}」", "追加到此美化的绑定列表") {
                bgRepo.addThemeBinding(currentSourceId, effBg.id, makeDefault = boundBgs.isEmpty())
                toast("已绑定背景：${effBg.name}")
                refreshPreviewBgPill()
            })
            if (boundBgs.isNotEmpty()) {
                actions.add(SheetAction("绑定并设为默认背景", "下次打开预览优先显示这张") {
                    bgRepo.addThemeBinding(currentSourceId, effBg.id, makeDefault = true)
                    toast("已将「${effBg.name}」设为默认背景")
                    refreshPreviewBgPill()
                })
            }
        }

        boundBgs.forEachIndexed { idx, bg ->
            val isCurrent = bg.id == effId
            val sub = when {
                idx == 0 && isCurrent -> "默认背景 · 正在预览"
                idx == 0 -> "默认背景 · 点击切换预览"
                isCurrent -> "已绑 #${idx + 1} · 正在预览（点击设为默认）"
                else -> "已绑 #${idx + 1} · 点击切换预览"
            }
            actions.add(SheetAction(bg.name, sub, checked = isCurrent) {
                if (isCurrent && idx > 0) {
                    bgRepo.setDefaultThemeBinding(currentSourceId, bg.id)
                    toast("已将「${bg.name}」设为默认背景")
                    refreshPreviewBgPill()
                } else {
                    applyLiveBackground(bg.id)
                }
            })
        }

        actions.add(SheetAction("从背景库换图试搭 (${allBgs.size})", "点击即刻生效，满意后再绑定") {
            val items = allBgs.map { bg ->
                val tag = if (bg.id in boundIds) "已绑 · ${bg.fileName}" else bg.fileName
                PickerItem(bg.id, bg.name, tag)
            }
            VaultSheets.searchablePicker(
                ctx = this,
                title = "选择背景试搭",
                items = items,
                selectedId = effId,
                searchHint = "搜索背景名称..."
            ) { picked ->
                applyLiveBackground(picked.id)
                toast("正在试搭：${picked.title}")
            }
        })

        if (effId.isNotEmpty()) {
            actions.add(SheetAction("暂时隐藏背景", "仅本次预览隐藏，不解除绑定") {
                applyLiveBackground("")
            })
        }

        val sheetTitle = if (effBg != null) "换背景 · ${effBg.name}" else "换背景试搭"
        VaultSheets.actionList(ctx = this, title = sheetTitle, actions = actions)
    }

    private fun buildThemeHelperScriptBlock(
        scripts: List<Pair<String, String>>,
        aiName: String,
        userName: String
    ): String {
        if (scripts.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("<script>\n")
        sb.append(
            """
            (function(){
              var listeners = {};
              var readyCbs = [];
              function showToast(msg){
                try {
                  var box = document.getElementById('__stvault_toast');
                  if (!box) {
                    box = document.createElement('div');
                    box.id = '__stvault_toast';
                    box.style.cssText = 'position:fixed;top:54px;right:12px;z-index:99999;max-width:75vw;padding:8px 12px;border-radius:10px;background:rgba(24,24,27,0.88);color:#fff;font-size:12px;pointer-events:none;transition:opacity .25s;';
                    document.body.appendChild(box);
                  }
                  box.textContent = String(msg || '');
                  box.style.opacity = '1';
                  clearTimeout(box.__t);
                  box.__t = setTimeout(function(){ box.style.opacity = '0'; }, 2200);
                } catch(e){}
              }
              window.toastr = window.toastr || {
                info: showToast, success: showToast, warning: showToast, error: showToast, clear: function(){}
              };
              window.tavern_events = window.tavern_events || {
                APP_READY: 'app_ready',
                CHAT_CHANGED: 'chat_id_changed',
                MESSAGE_RECEIVED: 'message_received',
                MESSAGE_SENT: 'message_sent',
                MESSAGE_RENDERED: 'character_message_rendered',
                SETTINGS_UPDATED: 'settings_updated'
              };
              window.TavernHelper = window.TavernHelper || {
                eventOn: function(ev, fn){ if (typeof fn === 'function') { (listeners[ev] = listeners[ev] || []).push(fn); } },
                eventOnce: function(ev, fn){ if (typeof fn === 'function') { (listeners[ev] = listeners[ev] || []).push(fn); } },
                eventEmit: function(ev){
                  var args = Array.prototype.slice.call(arguments, 1);
                  (listeners[ev] || []).forEach(function(fn){ try { fn.apply(null, args); } catch(e){} });
                },
                eventRemoveListener: function(){},
                triggerSlash: function(cmd){ showToast(cmd); return Promise.resolve(''); },
                getVariables: function(){ return {}; },
                replaceVariables: function(){},
                getChatMessages: function(){ return []; },
                getScriptButtons: function(){ return []; },
                replaceScriptButtons: function(btns){
                  var holder = document.querySelector('#qr--bar .qr--buttons');
                  if (!holder || !Array.isArray(btns)) return;
                  btns.forEach(function(b){
                    if (b && b.visible === false) return;
                    var n = typeof b === 'string' ? b : (b.name || '按钮');
                    var d = document.createElement('div');
                    d.className = 'qr--button menu_button';
                    d.textContent = n;
                    d.addEventListener('click', function(){ window.eventEmit(n); });
                    holder.appendChild(d);
                  });
                },
                appendInexistentScriptButtons: function(btns){ window.TavernHelper.replaceScriptButtons(btns); },
                generate: function(){ return Promise.resolve(''); }
              };
              window.eventOn = window.eventOn || window.TavernHelper.eventOn;
              window.eventOnce = window.eventOnce || window.TavernHelper.eventOnce;
              window.eventEmit = window.eventEmit || window.TavernHelper.eventEmit;
              window.eventMakeLast = window.eventMakeLast || window.TavernHelper.eventOn;
              window.eventMakeFirst = window.eventMakeFirst || window.TavernHelper.eventOn;
              window.eventRemoveListener = window.eventRemoveListener || function(){};
              window.eventClearEvent = window.eventClearEvent || function(){};
              window.eventClearListener = window.eventClearListener || function(){};
              window.eventClearAll = window.eventClearAll || function(){};
              window.triggerSlash = window.triggerSlash || window.TavernHelper.triggerSlash;
              window.errorCatched = window.errorCatched || function(fn){
                if (typeof fn !== 'function') return fn;
                return function(){
                  try {
                    var res = fn.apply(this, arguments);
                    if (res && typeof res.catch === 'function') return res.catch(function(e){ console.warn('[STVault errorCatched]', e); });
                    return res;
                  } catch(e) { console.warn('[STVault errorCatched]', e); }
                };
              };
              window.initializeGlobal = window.initializeGlobal || function(n, v){ window[n] = v; return v; };
              window.waitGlobalInitialized = window.waitGlobalInitialized || function(n){ return Promise.resolve(window[n]); };
              window.getScriptId = window.getScriptId || function(){ return 'stvault_theme_script'; };
              window.getScriptName = window.getScriptName || function(){ return 'theme_helper'; };
              window.getIframeName = window.getIframeName || function(){ return 'stvault_theme_iframe'; };
              window.injectPrompts = window.injectPrompts || function(){};
              window.uninjectPrompts = window.uninjectPrompts || function(){};
              window.reloadIframe = window.reloadIframe || function(){};
              window.TavernHelper.errorCatched = window.errorCatched;
              window.TavernHelper.initializeGlobal = window.initializeGlobal;
              window.TavernHelper.waitGlobalInitialized = window.waitGlobalInitialized;
              window.appendInexistentScriptButtons = window.appendInexistentScriptButtons || window.TavernHelper.appendInexistentScriptButtons;
              window.replaceScriptButtons = window.replaceScriptButtons || window.TavernHelper.replaceScriptButtons;
              window._ = window._ || {
                debounce: function(fn, ms){ var t; return function(){ var a=arguments, c=this; clearTimeout(t); t=setTimeout(function(){ fn.apply(c,a); }, ms||100); }; },
                throttle: function(fn, ms){ var last=0; return function(){ var now=Date.now(); if(now-last>=(ms||100)){ last=now; return fn.apply(this,arguments); } }; },
                cloneDeep: function(o){ try { return JSON.parse(JSON.stringify(o)); } catch(e){ return o; } }
              };
              window.SillyTavern = window.SillyTavern || {
                getContext: function(){
                  return {
                    name1: ${JSONObject.quote(userName)},
                    name2: ${JSONObject.quote(aiName)},
                    chat: [],
                    characters: [],
                    eventSource: { on: window.eventOn, once: window.eventOnce, emit: window.eventEmit },
                    event_types: window.tavern_events
                  };
                }
              };
              if (!window.jQuery) {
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
                    remove: function(){ list.forEach(function(el){ if (el.parentNode) el.parentNode.removeChild(el); }); return api; },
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
              }
              window.__stvaultRunReady = function(){
                while (readyCbs.length) {
                  var fn = readyCbs.shift();
                  try { fn(window.jQuery); } catch(e) { console.warn('[STVault Ready]', e); }
                }
                try { window.eventEmit('app_ready'); } catch(e){}
                try { window.eventEmit('chat_id_changed'); } catch(e){}
              };
            })();
            """.trimIndent()
        )
        sb.append("\n</script>\n")
        for ((name, rawJs) in scripts) {
            val quoted = JSONObject.quote(rawJs)
            sb.append("<script>\n")
            sb.append("(async function(){\n")
            sb.append("  var raw = ").append(quoted).append(";\n")
            sb.append("  var runnable = String(raw || '').replace(/^\\s*import\\s+[\\s\\S]*?from\\s+['\"][^'\"]+['\"]\\s*;?/gm, '').replace(/^\\s*import\\s+['\"][^'\"]+['\"]\\s*;?/gm, '').replace(/^\\s*export\\s+default\\s+/gm, '').replace(/^\\s*export\\s+(?=(?:async\\s+)?function|const|let|var|class)/gm, '');\n")
            sb.append("  try {\n")
            sb.append("    var AsyncFunction = Object.getPrototypeOf(async function(){}).constructor;\n")
            sb.append("    await (new AsyncFunction(runnable))();\n")
            sb.append("  } catch(e) { console.warn('[STVault Helper: ").append(name.replace("'", "\\'")).append("]', e); }\n")
            sb.append("})();\n")
            sb.append("</script>\n")
        }
        sb.append("<script>if (window.__stvaultRunReady) setTimeout(window.__stvaultRunReady, 80);</script>\n")
        return sb.toString()
    }

    private fun showPreviewSettingsDialog() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        scroll.addView(root)

        val avatarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnAiAvatar = MaterialButton(this).apply {
            text = "选择 AI 头像"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                pickingAvatarType = "ai"
                pickAvatarLauncher.launch("image/*")
            }
        }
        val btnUserAvatar = MaterialButton(this).apply {
            text = "选择角色头像"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                pickingAvatarType = "user"
                pickAvatarLauncher.launch("image/*")
            }
        }
        avatarRow.addView(btnAiAvatar)
        avatarRow.addView(btnUserAvatar)
        root.addView(avatarRow)

        fun addField(label: String, value: String, multiLine: Boolean = false): EditText {
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setPadding(0, 24, 0, 6)
                setTextColor(ContextCompat.getColor(this@ThemePreviewActivity, R.color.text_muted))
            }
            val et = EditText(this).apply {
                setText(value)
                textSize = 13.5f
                if (multiLine) {
                    minLines = 2
                    maxLines = 4
                } else {
                    isSingleLine = true
                }
            }
            root.addView(tv)
            root.addView(et)
            return et
        }

        val etAiName = addField("AI 名称", prefs.getString("ai_name", DEFAULT_AI_NAME) ?: DEFAULT_AI_NAME)
        val etUserName = addField("角色名称", prefs.getString("user_name", DEFAULT_USER_NAME) ?: DEFAULT_USER_NAME)
        val etAiText = addField("AI 预览文本", prefs.getString("ai_text", DEFAULT_AI_TEXT) ?: DEFAULT_AI_TEXT, multiLine = true)
        val etUserText = addField("角色预览文本", prefs.getString("user_text", DEFAULT_USER_TEXT) ?: DEFAULT_USER_TEXT, multiLine = true)

        AlertDialog.Builder(this)
            .setTitle("预览设置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString("ai_name", etAiName.text.toString().ifBlank { DEFAULT_AI_NAME })
                    .putString("user_name", etUserName.text.toString().ifBlank { DEFAULT_USER_NAME })
                    .putString("ai_text", etAiText.text.toString().ifBlank { DEFAULT_AI_TEXT })
                    .putString("user_text", etUserText.text.toString().ifBlank { DEFAULT_USER_TEXT })
                    .apply()
                renderPreview()
            }
            .setNeutralButton("恢复默认") { _, _ ->
                prefs.edit().clear().apply()
                if (aiAvatarFile.exists()) aiAvatarFile.delete()
                if (userAvatarFile.exists()) userAvatarFile.delete()
                renderPreview()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun guessLocalAssetMime(path: String): String = when {
        path.endsWith(".css", true) -> "text/css"
        path.endsWith(".woff2", true) -> "font/woff2"
        path.endsWith(".ttf", true) -> "font/ttf"
        path.endsWith(".js", true) -> "application/javascript"
        else -> "application/octet-stream"
    }

    private fun formatPreviewRichText(raw: String): String {
        val escaped = escHtml(raw).replace("\r\n", "\n")
        val hasExplicitQuote = Regex("""(“[^“”\n]+”|「[^「」\n]+」|『[^『』\n]+』|&quot;[^&\n]+&quot;)""").containsMatchIn(escaped)
        val lines = escaped.split("\n")
        val out = mutableListOf<String>()
        val bqBuf = mutableListOf<String>()
        fun flushBq() {
            if (bqBuf.isEmpty()) return
            out.add("<blockquote><p>${bqBuf.joinToString("<br>")}</p></blockquote>")
            bqBuf.clear()
        }
        fun fmtLine(l: String): String {
            var s = l
                .replace(Regex("`([^`]+)`"), "<code>$1</code>")
                .replace(Regex("\\*\\*([^*]+)\\*\\*"), "<strong>$1</strong>")
                .replace(Regex("__([^_]+)__"), "<u>$1</u>")
                .replace(Regex("(^|[^*])\\*([^*]+)\\*(?!\\*)"), "$1<em>$2</em>")
            s = if (hasExplicitQuote) {
                s.replace(Regex("""(“[^“”]+”|「[^「」]+」|『[^『』]+』|&quot;.+?&quot;)"""), "<q>$1</q>")
            } else {
                "<q>“$s”</q>"
            }
            return s
        }
        for (line in lines) {
            if (line.trimStart().startsWith("&gt;")) {
                bqBuf.add(fmtLine(line.trimStart().removePrefix("&gt;").trimStart()))
            } else {
                flushBq()
                out.add(fmtLine(line))
            }
        }
        flushBq()
        return out.joinToString("<br>")
            .replace("</blockquote><br>", "</blockquote>")
            .replace("<br><blockquote>", "<blockquote>")
    }

    private fun escHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun buildRealSillyTavernHtml(
        title: String,
        rawText: String,
        linkedScripts: List<Pair<String, String>> = emptyList()
    ): String {
        var customCss = ""
        val bodyClasses = mutableListOf<String>()
        val rootVars = StringBuilder()

        val trimmed = rawText.trim()
        if (trimmed.startsWith("{")) {
            try {
                val json = JSONObject(trimmed)
                customCss = json.optString("custom_css", "")

                when (json.optInt("chat_display", 0)) {
                    1 -> bodyClasses.add("bubblechat")
                    2 -> bodyClasses.add("documentstyle")
                }
                // Match real SillyTavern power-user.js avatar_styles exactly:
                // 0=ROUND, 1=RECTANGULAR(big-avatars), 2=SQUARE(square-avatars), 3=ROUNDED(rounded-avatars)
                when (json.optInt("avatar_style", 0)) {
                    1 -> bodyClasses.add("big-avatars")
                    2 -> bodyClasses.add("square-avatars")
                    3 -> bodyClasses.add("rounded-avatars")
                }
                if (json.optBoolean("waifuMode", false)) bodyClasses.add("waifuMode")
                if (json.optBoolean("noShadows", false)) bodyClasses.add("noShadows")
                if (json.optBoolean("fast_ui_mode", false)) bodyClasses.add("no-blur")
                if (json.optBoolean("reduced_motion", false)) bodyClasses.add("reduced-motion")
                if (json.optBoolean("compact_input_area", false)) bodyClasses.add("compact_input_area")
                if (json.optBoolean("hideChatAvatars_enabled", false)) bodyClasses.add("hideChatAvatars")
                if (json.optBoolean("expand_message_actions", false)) bodyClasses.add("expandMessageActions")
                if (json.has("timer_enabled") && !json.optBoolean("timer_enabled", true)) bodyClasses.add("no-timer")
                if (json.has("timestamps_enabled") && !json.optBoolean("timestamps_enabled", true)) bodyClasses.add("no-timestamps")
                if (json.has("message_token_count_enabled") && !json.optBoolean("message_token_count_enabled", true)) bodyClasses.add("no-tokenCount")
                if (json.has("mesIDDisplay_enabled") && !json.optBoolean("mesIDDisplay_enabled", true)) bodyClasses.add("no-mesIDDisplay")

                fun putColor(jsonKey: String, cssVar: String) {
                    val v = json.optString(jsonKey, "").trim()
                    if (v.isNotEmpty()) rootVars.append("  $cssVar: $v;\n")
                }
                putColor("main_text_color", "--SmartThemeBodyColor")
                val mainColor = json.optString("main_text_color", "").trim()
                val rgbaMatch = Regex("""rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)(?:\s*,\s*([\d.]+))?\s*\)""").find(mainColor)
                if (rgbaMatch != null) {
                    rootVars.append("  --SmartThemeCheckboxBgColorR: ${rgbaMatch.groupValues[1]};\n")
                    rootVars.append("  --SmartThemeCheckboxBgColorG: ${rgbaMatch.groupValues[2]};\n")
                    rootVars.append("  --SmartThemeCheckboxBgColorB: ${rgbaMatch.groupValues[3]};\n")
                    rootVars.append("  --SmartThemeCheckboxBgColorA: ${rgbaMatch.groupValues[4].ifBlank { "1" }};\n")
                }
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

                // Exact unitless CSS variables matching SillyTavern power-user.js!
                if (json.has("blur_strength")) {
                    val blur = json.optDouble("blur_strength", 10.0)
                    rootVars.append("  --blurStrength: $blur;\n")
                }
                if (json.has("shadow_width")) {
                    val sw = json.optDouble("shadow_width", 2.0)
                    rootVars.append("  --shadowWidth: $sw;\n")
                }
                if (json.has("font_scale")) {
                    val fs = json.optDouble("font_scale", 1.0)
                    rootVars.append("  --fontScale: $fs;\n")
                }
                if (json.has("chat_width")) {
                    val cw = json.optDouble("chat_width", 50.0)
                    if (cw > 0) rootVars.append("  --sheldWidth: ${cw}vw;\n")
                }
            } catch (_: Exception) {
                customCss = rawText
            }
        } else {
            customCss = rawText
        }

        val (safeCustomCss, asyncLinksStr) = StWebViewSandbox.extractNonBlockingCssImports(customCss, repo)
        val asyncLinks = StringBuilder(asyncLinksStr)
        val bodyClassAttr = bodyClasses.joinToString(" ")

        val stamp = System.currentTimeMillis()
        val resolvedBgId = activePreviewBgId ?: bgRepo.getBoundBgId(currentSourceId)
        val hasBoundBg = resolvedBgId.isNotEmpty() && bgRepo.getById(resolvedBgId) != null
        val boundBgCss = if (hasBoundBg) {
            """#bg1 { background-image: url("__preview__/bound_bg?id=$resolvedBgId&t=$stamp") !important; background-size: cover !important; background-position: center !important; background-repeat: no-repeat !important; }"""
        } else ""
        val botAvatar = if (aiAvatarFile.exists()) {
            "__preview__/ai_avatar?t=$stamp"
        } else {
            "data:image/svg+xml;utf8," +
                "%3Csvg xmlns='http://www.w3.org/2000/svg' width='300' height='300' viewBox='0 0 100 100' preserveAspectRatio='xMidYMid slice'%3E" +
                "%3Cdefs%3E%3ClinearGradient id='g1' x1='0' y1='0' x2='1' y2='1'%3E" +
                "%3Cstop offset='0%25' stop-color='%237c6cf6'/%3E%3Cstop offset='100%25' stop-color='%2334d399'/%3E" +
                "%3C/linearGradient%3E%3C/defs%3E%3Crect width='100' height='100' fill='url(%23g1)'/%3E" +
                "%3Ctext x='50' y='63' font-size='44' font-family='sans-serif' font-weight='bold' fill='white' text-anchor='middle'%3EA%3C/text%3E%3C/svg%3E"
        }

        val userAvatar = if (userAvatarFile.exists()) {
            "__preview__/user_avatar?t=$stamp"
        } else {
            "data:image/svg+xml;utf8," +
                "%3Csvg xmlns='http://www.w3.org/2000/svg' width='300' height='300' viewBox='0 0 100 100' preserveAspectRatio='xMidYMid slice'%3E" +
                "%3Cdefs%3E%3ClinearGradient id='g2' x1='0' y1='0' x2='1' y2='1'%3E" +
                "%3Cstop offset='0%25' stop-color='%23f59e0b'/%3E%3Cstop offset='100%25' stop-color='%23f43f5e'/%3E" +
                "%3C/linearGradient%3E%3C/defs%3E%3Crect width='100' height='100' fill='url(%23g2)'/%3E" +
                "%3Ctext x='50' y='63' font-size='44' font-family='sans-serif' font-weight='bold' fill='white' text-anchor='middle'%3EU%3C/text%3E%3C/svg%3E"
        }

        val aiName = escHtml(prefs.getString("ai_name", DEFAULT_AI_NAME) ?: DEFAULT_AI_NAME)
        val userName = escHtml(prefs.getString("user_name", DEFAULT_USER_NAME) ?: DEFAULT_USER_NAME)
        val aiText = formatPreviewRichText(prefs.getString("ai_text", DEFAULT_AI_TEXT) ?: DEFAULT_AI_TEXT)
        val userText = formatPreviewRichText(prefs.getString("user_text", DEFAULT_USER_TEXT) ?: DEFAULT_USER_TEXT)

        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<title>${escHtml(title)}</title>
<link rel="stylesheet" href="css/fontawesome.min.css">
<link rel="stylesheet" href="css/solid.min.css">
<link rel="stylesheet" href="css/brands.min.css">
<link rel="stylesheet" href="style.css">
<link rel="stylesheet" href="css/st-tailwind.css">
<link rel="stylesheet" href="css/backgrounds.css">
<link rel="stylesheet" href="css/toggle-dependent.css">
<link rel="stylesheet" href="css/mobile-styles.css">
$asyncLinks
<style id="st-theme-vars">
:root {
$rootVars
}
#top-settings-holder { top: 0; left: 0; right: 0; }
#send_but { display: flex !important; }
#sheldheader { display: none; }
/* Horizontal centered Quick Reply bar */
#qr--bar {
  display: flex;
  flex-direction: row;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 4px 6px;
  overflow-x: auto;
  flex-wrap: nowrap;
}
#qr--bar .qr--buttons {
  display: flex;
  flex-direction: row;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex-wrap: nowrap;
}
#qr--bar .qr--button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  white-space: nowrap;
  flex-shrink: 0;
}
</style>
<style id="custom-css">
$safeCustomCss
</style>
</head>
<body class="$bodyClassAttr">
  <style>$boundBgCss</style>
  <div id="bg1"></div>
  <div id="bg_custom"></div>

  <div id="top-bar"></div>
  <div id="top-settings-holder">
    <div id="ai-config-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="leftNavDrawerIcon" class="drawer-icon fa-solid fa-sliders fa-fw closedIcon" title="AI Response Configuration" data-i18n="[title]AI Response Configuration"></div>
      </div>
    </div>
    <div id="sys-settings-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="API-status-top" class="drawer-icon fa-solid fa-plug-circle-exclamation fa-fw closedIcon" title="API Connections" data-i18n="[title]API Connections;[no_connection_text]api_no_connection"></div>
      </div>
    </div>
    <div id="advanced-formatting-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-font fa-fw closedIcon" title="AI Response Formatting" data-i18n="[title]AI Response Formatting"></div>
      </div>
    </div>
    <div id="WI-SP-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="WIDrawerIcon" class="drawer-icon fa-solid fa-book-atlas fa-fw closedIcon" title="World Info" data-i18n="[title]World Info"></div>
      </div>
    </div>
    <div id="user-settings-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-user-cog fa-fw closedIcon" title="User Settings" data-i18n="[title]User Settings"></div>
      </div>
    </div>
    <div id="backgrounds-button" class="drawer">
      <div id="backgrounds-drawer-toggle" class="drawer-toggle drawer-header" title="Change Background Image" data-i18n="[title]Change Background Image">
        <div class="drawer-icon fa-solid fa-panorama fa-fw closedIcon"></div>
      </div>
    </div>
    <div id="extensions-settings-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-cubes fa-fw closedIcon" title="Extensions" data-i18n="[title]Extensions"></div>
      </div>
    </div>
    <div id="persona-management-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-face-smile fa-fw closedIcon" title="Persona Management" data-i18n="[title]Persona Management"></div>
      </div>
    </div>
    <div id="rightNavHolder" class="drawer">
      <div id="unimportantYes" class="drawer-toggle drawer-header">
        <div id="rightNavDrawerIcon" class="drawer-icon fa-solid fa-address-card fa-fw closedIcon" title="Character Management" data-i18n="[title]Character Management"></div>
      </div>
    </div>
  </div>

  <div id="sheld">
    <div id="sheldheader" class="fa-solid fa-grip drag-grabber"></div>
    <div id="chat">
      <div class="mes" mesid="0" ch_name="$aiName" is_user="false" is_system="false">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$botAvatar" alt="AI"></div>
          <div class="mesIDDisplay">#0</div>
          <div class="mes_timer">1.4s</div>
          <div class="tokenCounterDisplay">52t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$aiName</span>
                <small class="timestamp">15:30</small>
              </div>
            </div>
            <div class="mes_buttons">
              <div class="mes_button extraMesButtonsHint fa-solid fa-ellipsis"></div>
              <div class="mes_button mes_edit fa-solid fa-pencil"></div>
            </div>
          </div>
          <div class="mes_text">
            <p><em>窗外的雨声渐渐小了下来，壁炉里的木柴发出轻微的噼啪声。</em></p>
            <p>$aiText</p>
            <blockquote><p>引用块样式预览 · <code>code</code> 标签样式</p></blockquote>
          </div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter"></div>
        </div>
      </div>

      <div class="mes" mesid="1" ch_name="$userName" is_user="true" is_system="false">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$userAvatar" alt="User"></div>
          <div class="mesIDDisplay">#1</div>
          <div class="tokenCounterDisplay">24t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$userName</span>
                <small class="timestamp">15:31</small>
              </div>
            </div>
            <div class="mes_buttons">
              <div class="mes_button extraMesButtonsHint fa-solid fa-ellipsis"></div>
              <div class="mes_button mes_edit fa-solid fa-pencil"></div>
            </div>
          </div>
          <div class="mes_text">
            <p>$userText</p>
            <p><em>合上手中的笔记本，抬头打量着四周的装潢。</em></p>
          </div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter"></div>
        </div>
      </div>

      <div class="mes last_mes" mesid="2" ch_name="$aiName" is_user="false" is_system="false">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$botAvatar" alt="AI"></div>
          <div class="mesIDDisplay">#2</div>
          <div class="mes_timer">0.9s</div>
          <div class="tokenCounterDisplay">36t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$aiName</span>
                <small class="timestamp">15:32</small>
              </div>
            </div>
            <div class="mes_buttons">
              <div class="mes_button extraMesButtonsHint fa-solid fa-ellipsis"></div>
              <div class="mes_button mes_edit fa-solid fa-pencil"></div>
            </div>
          </div>
          <div class="mes_text">
            <p><strong>加粗文本</strong>、<u>下划线</u> 与 <em>斜体动作</em>。<q>“右上角「设置」可自定义头像与对话文本。”</q></p>
          </div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter">1/1</div>
        </div>
      </div>
    </div>

    <div id="form_sheld">
      <div id="qr--bar" class="flex-container">
        <div class="qr--buttons">
          <div class="qr--button menu_button">继续</div>
          <div class="qr--button menu_button">状态栏</div>
          <div class="qr--button menu_button">总结</div>
          <div class="qr--button menu_button">重生成</div>
        </div>
      </div>
      <div id="send_form">
        <div id="nonQRFormItems">
          <div id="leftSendForm" class="alignContentCenter">
            <div id="options_button" class="fa-solid fa-bars interactable"></div>
          </div>
          <textarea id="send_textarea" name="text" class="mdHotkeys" placeholder="输入消息..." autocomplete="off"></textarea>
          <div id="rightSendForm" class="alignContentCenter">
            <div id="send_but" class="fa-solid fa-paper-plane interactable"></div>
          </div>
        </div>
      </div>
    </div>
  </div>
  ${buildThemeHelperScriptBlock(linkedScripts, aiName, userName)}
</body>
</html>
        """.trimIndent()
    }

    override fun onResume() {
        super.onResume()
        binding.webPreview.onResume()
        binding.webPreview.resumeTimers()
    }

    override fun onPause() {
        binding.webPreview.evaluateJavascript(
            "(function(){ document.querySelectorAll('audio,video').forEach(function(m){ try{ m.pause(); m.currentTime=0; }catch(e){} }); })();",
            null
        )
        binding.webPreview.onPause()
        binding.webPreview.pauseTimers()
        super.onPause()
    }

    override fun onDestroy() {
        try {
            val web = binding.webPreview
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

    private fun redrawRandomTheme() {
        val picked = pickTwoStageRandom(randomDrawPool, currentRandomBucketIdx, currentSourceId)
        if (picked == null) {
            toast("没有更多可抽选的美化")
            return
        }
        currentRandomBucketIdx = picked.first
        loadThemeById(picked.second)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val ST_LOCAL_ORIGIN = "https://sillytavern.local/"
        private const val EXTRA_SOURCE_ID = "source_id"
        private const val EXTRA_RANDOM_DRAW = "random_draw"
        private const val EXTRA_RANDOM_BUCKET_IDX = "random_bucket_idx"
        @Volatile
        private var randomDrawPool: List<List<String>> = emptyList()
        private val assetRamCache = ConcurrentHashMap<String, ByteArray>()
        private const val DEFAULT_AI_NAME = "Seraphina"
        private const val DEFAULT_USER_NAME = "You"
        private const val DEFAULT_AI_TEXT = "欢迎回到酒馆。这是一段基于真实酒馆前端样式渲染的主题预览。"
        private const val DEFAULT_USER_TEXT = "这套美化的顶栏、气泡边框、字体和底栏看起来如何？"

        fun pickTwoStageRandom(
            pool: List<List<String>>,
            excludeBucketIdx: Int = -1,
            excludeId: String = ""
        ): Pair<Int, String>? {
            if (pool.isEmpty()) return null
            val candidateBuckets = if (pool.size > 1 && excludeBucketIdx in pool.indices) {
                pool.indices.filter { it != excludeBucketIdx }
            } else {
                pool.indices.toList()
            }
            val chosenBucketIdx = candidateBuckets[kotlin.random.Random.nextInt(candidateBuckets.size)]
            val bucket = pool[chosenBucketIdx]
            if (bucket.isEmpty()) return null
            val candidateIds = if (bucket.size > 1 && excludeId.isNotEmpty() && excludeId in bucket) {
                bucket.filter { it != excludeId }
            } else {
                bucket
            }
            val chosenId = candidateIds[kotlin.random.Random.nextInt(candidateIds.size)]
            return chosenBucketIdx to chosenId
        }

        fun open(context: Context, sourceId: String) {
            val intent = Intent(context, ThemePreviewActivity::class.java).apply {
                putExtra(EXTRA_SOURCE_ID, sourceId)
            }
            context.startActivity(intent)
        }

        fun openRandomDraw(
            context: Context,
            sourceId: String,
            pool: List<List<String>>,
            bucketIdx: Int
        ) {
            randomDrawPool = pool
            val intent = Intent(context, ThemePreviewActivity::class.java).apply {
                putExtra(EXTRA_SOURCE_ID, sourceId)
                putExtra(EXTRA_RANDOM_DRAW, true)
                putExtra(EXTRA_RANDOM_BUCKET_IDX, bucketIdx)
            }
            context.startActivity(intent)
        }
    }
}

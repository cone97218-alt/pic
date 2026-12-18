package com.stvault.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.stvault.app.R
import com.stvault.app.core.CategoryManager
import com.stvault.app.core.DiscordWatchRepository
import com.stvault.app.core.FeedPost
import com.stvault.app.core.InboxManager
import com.stvault.app.core.ObservedPost
import com.stvault.app.core.SmartImportSummary
import com.stvault.app.core.WatchedChannel
import com.stvault.app.databinding.ActivityDiscordBrowserBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Built-in Discord Web hoarding browser (「囤囤」).
 * Opens official Discord Web inside Android's WebView with persistent login cookies,
 * and provides a 1-tap floating「囤囤」button that collects all currently visible
 * attachments (normal posts, forum threads, Bot DMs, AND ephemeral messages) along
 * with the visible author username — without ever leaving the current page.
 */
class DiscordBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiscordBrowserBinding
    private var busy = false
    private var sidebarHidden = false
    private val zoomSteps = intArrayOf(85, 100, 115, 130)
    private var zoomIndex = 1 // default 100%
    private val watchRepo by lazy { DiscordWatchRepository.getInstance(this) }
    private var watchSweepJob: Job? = null
    private val webFetchPending = ConcurrentHashMap<String, CompletableDeferred<Pair<Int, String>>>()
    private val webFetchSeq = AtomicInteger(0)
    private var cachedHoardedNormalizedNames: Set<String> = emptySet()
    private val probedInternalNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val probeHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2800, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .build()
    }

    private data class PageAttachment(
        val id: String,
        val url: String,
        val fileName: String,
        val author: String,
        val authorUid: String = "",
        val internalName: String = ""
    )

    private data class PageMessage(
        val id: String,
        val author: String,
        val text: String,
        val isOp: Boolean = false
    )

    private data class ScanPayload(
        val opName: String = "",
        val opUid: String = "",
        val selectedText: String = "",
        val attachments: List<PageAttachment> = emptyList(),
        val messages: List<PageMessage> = emptyList()
    )

    private data class HoardStatusLookup(
        val hoardedUrls: Set<String>,
        val hoardedRealNames: Set<String>,
        val hoardedFileNames: Set<String>,
        val bridge: com.stvault.app.core.TavernBridgeManager
    ) {
        fun matchesFilenameCandidate(att: PageAttachment): Boolean {
            val fn = att.fileName.trim()
            val fnLow = fn.lowercase()
            val stem = fn.substringBeforeLast('.').trim()
            val stemLow = stem.lowercase()
            if (fnLow.isNotEmpty() && (fnLow in hoardedFileNames || fnLow in hoardedRealNames)) return true
            if (stemLow.isNotEmpty() && (stemLow in hoardedFileNames || stemLow in hoardedRealNames)) return true
            return bridge.isThemeInstalled(stem, fn) ||
                bridge.isCharacterInstalled(stem, fn) ||
                bridge.isWorldBookInstalled(stem, fn) ||
                bridge.isPresetInstalled(stem, fn)
        }

        fun isHoarded(att: PageAttachment): Boolean {
            // 1. Exact Discord attachment CDN path (channelId/attachmentId/fileName): 100% collision-free
            val urlKey = normalizeCdnPathKey(att.url)
            if (urlKey.isNotEmpty() && urlKey in hoardedUrls) return true

            // 2. When real internal name was probed from the file, trust it exclusively (prevents filename collisions)
            val realLow = att.internalName.trim().lowercase()
            if (realLow.isNotEmpty()) {
                return realLow in hoardedRealNames
            }

            // 3. Default filename/stem check (no arbitrary blacklist blocking)
            val fnLow = att.fileName.trim().lowercase()
            if (fnLow.isNotEmpty() && (fnLow in hoardedFileNames || fnLow in hoardedRealNames)) return true
            val stem = fnLow.substringBeforeLast('.').trim()
            if (stem.isNotEmpty() && (stem in hoardedFileNames || stem in hoardedRealNames)) return true
            return false
        }

        fun isInstalled(att: PageAttachment): Boolean {
            // 1. When real internal name was probed from the file, trust it exclusively
            val real = att.internalName.trim()
            if (real.isNotEmpty()) {
                val realJson = "$real.json"
                val realPng = "$real.png"
                return bridge.isThemeInstalled(real, realJson) ||
                    bridge.isCharacterInstalled(real, realPng) ||
                    bridge.isWorldBookInstalled(real, realJson) ||
                    bridge.isPresetInstalled(real, realJson)
            }
            // 2. Default filename/stem check
            val fn = att.fileName.trim()
            val stem = fn.substringBeforeLast('.').trim()
            return bridge.isThemeInstalled(stem, fn) ||
                bridge.isCharacterInstalled(stem, fn) ||
                bridge.isWorldBookInstalled(stem, fn) ||
                bridge.isPresetInstalled(stem, fn)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiscordBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
        zoomIndex = prefs.getInt("dc_web_zoom_idx", 1).coerceIn(0, zoomSteps.lastIndex)

        // Tap「回库」to switch cleanly to MainActivity without reloading Discord; long-press to fully close & return to MainActivity
        binding.btnWebClose.setOnClickListener {
            bringMainLibraryToFront()
        }
        binding.btnWebClose.setOnLongClickListener {
            toast("已彻底关闭囤囤浏览器")
            bringMainLibraryToFront()
            finishAndRemoveTask()
            true
        }
        binding.btnWebBack.setOnClickListener { handleSmartBack() }
        binding.btnWebWatch.setOnClickListener { openWatchSheet() }
        binding.btnStopProgress.setOnClickListener { cancelWatchSweep() }
        binding.btnWebReload.setOnClickListener { binding.webDiscord.reload() }
        binding.btnWebCommands.setOnClickListener { showQuickCommandsSheet() }
        refreshWatchBadge()
        binding.btnWebSidebar.setOnClickListener {
            binding.webDiscord.evaluateJavascript(
                "(function(){ if(!window.__stSetSidebarHidden) return false; var next = document.documentElement.getAttribute('data-st-hide-sidebar') !== '1'; window.__stSetSidebarHidden(next); return next; })();"
            ) { res ->
                sidebarHidden = res == "true"
                binding.btnWebSidebar.text = if (sidebarHidden) "频道" else "看消息"
            }
        }
        binding.btnWebZoom.setOnClickListener {
            zoomIndex = (zoomIndex + 1) % zoomSteps.size
            prefs.edit().putInt("dc_web_zoom_idx", zoomIndex).apply()
            applyZoom()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleSmartBack()
            }
        })

        val web = binding.webDiscord
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // Desktop Chrome UA ensures discord.com/app opens the real Discord Web client
            // instead of redirecting to the "Get Discord Mobile App" splash screen.
            userAgentString =
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        }
        applyZoom()

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.pbWebLoading.visibility = if (newProgress >= 85) View.GONE else View.VISIBLE
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                // Intercept direct attachment clicks straight into Vault instead of leaving Discord
                if (url.contains("cdn.discordapp.com/attachments/") || url.contains("media.discordapp.net/attachments/")) {
                    hoardSingleDirectUrl(url)
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null && url.contains("discord.com")) {
                    view?.evaluateJavascript(WATCH_NET_HOOK_JS, null)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.pbWebLoading.visibility = View.GONE
                CookieManager.getInstance().flush()
                if (url != null && url.contains("discord.com")) {
                    view?.evaluateJavascript(WATCH_NET_HOOK_JS, null)
                }
                injectMobileLayoutHelper()
            }
        }

        // Also intercept WebView download callbacks straight into Vault!
        web.setDownloadListener { url, _, _, _, _ ->
            if (!url.isNullOrBlank()) {
                hoardSingleDirectUrl(url)
            }
        }

        // Make the floating [⚡ 指令 | 囤囤] pill freely draggable anywhere on screen
        setupDraggableHoardDock()
        refreshActiveQuickCmdLabel()

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun onSidebarStateChanged(hidden: Boolean) {
                runOnUiThread {
                    sidebarHidden = hidden
                    binding.btnWebSidebar.text = if (hidden) "频道" else "看消息"
                }
            }

            @JavascriptInterface
            fun requestNativeEnter(delayMs: Long) {
                runOnUiThread {
                    binding.webDiscord.postDelayed({
                        dispatchNativeKey(KeyEvent.KEYCODE_ENTER)
                    }, delayMs.coerceIn(80L, 1200L))
                }
            }

            @JavascriptInterface
            fun requestNativeSlashType(restCmd: String) {
                runOnUiThread {
                    dispatchNativeKey(KeyEvent.KEYCODE_SLASH)
                    binding.webDiscord.postDelayed({
                        val escapedRest = JSONObject.quote(restCmd)
                        val bare = JSONObject.quote(restCmd.trim().lowercase())
                        binding.webDiscord.evaluateJavascript(
                            "if(window.__stContinueSlashCmd) window.__stContinueSlashCmd($escapedRest, $bare);",
                            null
                        )
                    }, 260L)
                }
            }

            @JavascriptInterface
            fun requestNativeTabThenEnter(tabDelayMs: Long, enterDelayMs: Long) {
                runOnUiThread {
                    binding.webDiscord.postDelayed({
                        dispatchNativeKey(KeyEvent.KEYCODE_TAB)
                        binding.webDiscord.postDelayed({
                            dispatchNativeKey(KeyEvent.KEYCODE_ENTER)
                        }, enterDelayMs.coerceIn(150L, 1200L))
                    }, tabDelayMs.coerceIn(60L, 1000L))
                }
            }

            @JavascriptInterface
            fun onWebFetchResult(reqId: String, statusCode: Int, body: String) {
                webFetchPending.remove(reqId)?.complete(statusCode to body)
            }
        }, "STHoardBridge")

        web.loadUrl("https://discord.com/app")
    }

    private fun dispatchNativeKey(keyCode: Int) {
        try {
            binding.webDiscord.requestFocus()
            hideSoftKeyboard()
            binding.webDiscord.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            binding.webDiscord.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        } catch (_: Exception) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableHoardDock() {
        val dock = binding.fabHoardDock
        val touchSlop = 8f * resources.displayMetrics.density

        fun attachDragAndTap(target: View, onTap: () -> Unit) {
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0f
            var startY = 0f
            var isDragging = false

            target.setOnTouchListener { _, event ->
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
                        if (!isDragging) onTap()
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

        attachDragAndTap(binding.fabHoard) {
            if (busy) {
                toast("正在囤入中，请稍候...")
            } else {
                scanVisibleAttachments()
            }
        }

        attachDragAndTap(binding.btnQuickCmd) {
            when (val active = getActiveQuickCommand()) {
                "" -> showQuickCommandsSheet()
                "__HOARD_SELECTION__" -> triggerHoardTextSelection()
                else -> sendDiscordCommand(active)
            }
        }
    }

    private fun handleSmartBack() {
        val js = """
            (function() {
              try {
                var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                if (layer && layer.getBoundingClientRect().width > 40) {
                  var closeBtn = layer.querySelector('[aria-label="关闭"], [aria-label="Close"], [aria-label="关闭帖子"], [aria-label="Close Thread"], [class*="closeButton_"]');
                  if (!closeBtn) {
                    var btns = layer.querySelectorAll('section[class*="title_"] div[class*="toolbar_"] [role="button"], section[class*="title_"] div[class*="toolbar_"] button');
                    if (btns && btns.length > 0) closeBtn = btns[btns.length - 1];
                  }
                  if (closeBtn) {
                    closeBtn.click();
                    return 'CLOSED_THREAD';
                  }
                  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true }));
                  return 'CLOSED_THREAD';
                }
                return 'NO_THREAD';
              } catch (e) {
                return 'NO_THREAD';
              }
            })();
        """.trimIndent()
        binding.webDiscord.evaluateJavascript(js) { res ->
            if (res?.contains("CLOSED_THREAD") == true) return@evaluateJavascript
            if (binding.webDiscord.canGoBack()) {
                binding.webDiscord.goBack()
            } else {
                bringMainLibraryToFront()
            }
        }
    }

    private fun bringMainLibraryToFront() {
        startActivity(
            android.content.Intent(this, MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
        )
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.webDiscord.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun injectMobileLayoutHelper() {
        // Never overwrite current DOM sidebar state on sub-frame / message onPageFinished!
        binding.webDiscord.evaluateJavascript(MOBILE_LAYOUT_JS) {
            // Prime the scroll-accumulation collector immediately so scrolling from the very top is captured
            binding.webDiscord.evaluateJavascript(DOM_SCAN_JS, null)
        }
    }

    private fun applyZoom() {
        val pct = zoomSteps[zoomIndex]
        binding.btnWebZoom.text = "$pct%"
        binding.webDiscord.settings.textZoom = pct
    }

    private fun enrichPayloadWithTokenOp(payload: ScanPayload, pageUrl: String): ScanPayload {
        if (!watchRepo.hasUserToken()) return payload
        val m = Regex("""/channels/(\d{15,22})/(\d{15,22})""").find(pageUrl) ?: return payload
        val guildId = m.groupValues[1]
        val threadId = m.groupValues[2]
        val resolved = watchRepo.fetchThreadOpViaToken(guildId, threadId) ?: return payload
        val (opName, opUid) = resolved
        if (opName.isBlank()) return payload
        val updatedMsgs = payload.messages.map { msg ->
            val match = msg.author.isNotBlank() && msg.author.equals(opName, ignoreCase = true)
            if (match != msg.isOp) msg.copy(isOp = match) else msg
        }
        return payload.copy(
            opName = opName,
            opUid = opUid.ifBlank { payload.opUid },
            messages = updatedMsgs
        )
    }

    private fun scanVisibleAttachments() {
        val currentUrl = binding.webDiscord.url.orEmpty()
        binding.webDiscord.evaluateJavascript(DOM_SCAN_JS) { rawResult ->
            val rawPayload = parseScanResult(rawResult)
            val hasText = rawPayload.selectedText.isNotBlank()
            val hasAtts = rawPayload.attachments.isNotEmpty()
            val hasMsgs = rawPayload.messages.isNotEmpty()
            if (!hasText && !hasAtts && !hasMsgs) {
                toast("当前屏幕未发现可囤的附件或文字")
                return@evaluateJavascript
            }
            lifecycleScope.launch {
                val payload = withContext(Dispatchers.IO) {
                    enrichPayloadWithTokenOp(rawPayload, currentUrl)
                }
                if (hasText && !hasAtts) {
                    showHoardTextDialog(payload.selectedText, payload.opName, payload.opUid)
                    return@launch
                }
                if (!hasAtts && hasMsgs) {
                    showHoardMessagePicker(payload)
                    return@launch
                }
                if (hasText && hasAtts) {
                    VaultSheets.actionList(
                        ctx = this@DiscordBrowserActivity,
                        title = "选择要囤入的内容",
                        actions = listOf(
                            SheetAction("囤入选中文字", payload.selectedText.take(44).replace('\n', ' ')) {
                                showHoardTextDialog(payload.selectedText, payload.opName, payload.opUid)
                            },
                            SheetAction("囤入页面附件 (${payload.attachments.size})", "选择要导入的文件与文档") {
                                openHoardPickerAsync(payload)
                            },
                            SheetAction("囤入楼层文字 (${payload.messages.size})", "按消息楼层勾选长文本，无需拖动选字") {
                                showHoardMessagePicker(payload)
                            }
                        )
                    )
                    return@launch
                }
                openHoardPickerAsync(payload)
            }
        }
    }

    private fun parseScanResult(raw: String?): ScanPayload {
        if (raw.isNullOrBlank() || raw == "null") return ScanPayload()
        return try {
            val unwrapped = JSONTokener(raw).nextValue() as? String ?: return ScanPayload()
            val t = unwrapped.trim()
            if (t.startsWith("{")) {
                val root = JSONObject(t)
                val opObj = root.optJSONObject("op")
                val opName = opObj?.optString("name", "").orEmpty().trim()
                val opUid = opObj?.optString("uid", "").orEmpty().trim()
                val selText = root.optString("selectedText", "").trim()
                val arr = root.optJSONArray("attachments") ?: JSONArray()
                val list = mutableListOf<PageAttachment>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    val fn = obj.optString("fileName").trim()
                    val author = obj.optString("author").trim()
                    val authorUid = obj.optString("authorUid").trim()
                    if (url.isNotBlank() && fn.isNotBlank()) {
                        list.add(PageAttachment(id = "att_$i", url = url, fileName = fn, author = author, authorUid = authorUid))
                    }
                }
                val msgArr = root.optJSONArray("messages") ?: JSONArray()
                val msgs = mutableListOf<PageMessage>()
                val seenTextIdx = HashMap<String, Int>()
                for (i in 0 until msgArr.length()) {
                    val m = msgArr.optJSONObject(i) ?: continue
                    val mText = m.optString("text", "").trim()
                    if (mText.length >= 20) {
                        val normKey = mText.replace(Regex("\\s+"), " ")
                        val candidate = PageMessage(
                            id = m.optString("id", "msg_$i").ifBlank { "msg_$i" },
                            author = m.optString("author", "").trim(),
                            text = mText,
                            isOp = m.optBoolean("isOp", false)
                        )
                        val prevIdx = seenTextIdx[normKey]
                        if (prevIdx == null) {
                            seenTextIdx[normKey] = msgs.size
                            msgs.add(candidate)
                        } else {
                            val prev = msgs[prevIdx]
                            if ((candidate.isOp && !prev.isOp) || (prev.author.isBlank() && candidate.author.isNotBlank())) {
                                msgs[prevIdx] = candidate
                            }
                        }
                    }
                }
                ScanPayload(opName = opName, opUid = opUid, selectedText = selText, attachments = list, messages = msgs)
            } else {
                val arr = JSONArray(t)
                val list = mutableListOf<PageAttachment>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    val fn = obj.optString("fileName").trim()
                    val author = obj.optString("author").trim()
                    val authorUid = obj.optString("authorUid").trim()
                    if (url.isNotBlank() && fn.isNotBlank()) {
                        list.add(PageAttachment(id = "att_$i", url = url, fileName = fn, author = author, authorUid = authorUid))
                    }
                }
                ScanPayload(attachments = list)
            }
        } catch (_: Exception) {
            ScanPayload()
        }
    }

    private fun loadBlockedTextAuthors(): MutableList<String> {
        val raw = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .getString("dc_blocked_text_authors", "").orEmpty()
        val list = mutableListOf<String>()
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty() && list.none { it.equals(s, ignoreCase = true) }) {
                        list.add(s)
                    }
                }
            } catch (_: Exception) {
            }
        }
        return list
    }

    private fun saveBlockedTextAuthors(list: List<String>) {
        val arr = JSONArray()
        list.forEach { if (it.isNotBlank()) arr.put(it.trim()) }
        getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("dc_blocked_text_authors", arr.toString())
            .apply()
    }

    private fun isTextAuthorBlocked(author: String, blockedLower: Set<String>): Boolean {
        val clean = author.trim().lowercase()
        return clean.isNotEmpty() && clean in blockedLower
    }

    private fun showBlockedTextAuthorsSheet(refreshPayload: ScanPayload? = null) {
        val blocked = loadBlockedTextAuthors()
        val blockedLower = blocked.map { it.lowercase() }.toSet()
        val actions = mutableListOf<SheetAction>()

        if (refreshPayload != null) {
            val authorCounts = LinkedHashMap<String, Int>()
            for (m in refreshPayload.messages) {
                val name = m.author.trim()
                if (name.isNotEmpty() && !isTextAuthorBlocked(name, blockedLower)) {
                    authorCounts[name] = (authorCounts[name] ?: 0) + 1
                }
            }
            if (authorCounts.isNotEmpty()) {
                actions.add(
                    SheetAction("屏蔽当前帖子发言人", "从本帖 ${authorCounts.size} 位发言人中一键屏蔽") {
                        val pickItems = authorCounts.entries.map { (name, cnt) ->
                            PickerItem(id = name, title = name, subtitle = "$cnt 条文字 · 点击屏蔽")
                        }
                        VaultSheets.searchablePicker(
                            ctx = this,
                            title = "选择要屏蔽的发言人",
                            items = pickItems,
                            searchHint = "搜索发言人..."
                        ) { picked ->
                            val cur = loadBlockedTextAuthors()
                            if (cur.none { it.equals(picked.id, ignoreCase = true) }) {
                                cur.add(picked.id)
                                saveBlockedTextAuthors(cur)
                            }
                            toast("已屏蔽「${picked.id}」的文字")
                            showHoardMessagePicker(refreshPayload)
                        }
                    }
                )
            }
        }

        actions.add(
            SheetAction("手动添加屏蔽用户", "输入用户名，该用户的文字将不进入列表") {
                VaultSheets.input(
                    ctx = this,
                    title = "屏蔽用户文字",
                    message = "输入要屏蔽的用户名（与帖子中显示的名称一致）。",
                    hint = "输入用户名...",
                    confirmText = "屏蔽"
                ) { raw ->
                    val clean = raw.trim()
                    if (clean.isEmpty()) return@input
                    val cur = loadBlockedTextAuthors()
                    if (cur.none { it.equals(clean, ignoreCase = true) }) {
                        cur.add(clean)
                        saveBlockedTextAuthors(cur)
                        toast("已屏蔽「$clean」的文字")
                    } else {
                        toast("「$clean」已在屏蔽名单中")
                    }
                    if (refreshPayload != null) showHoardMessagePicker(refreshPayload)
                }
            }
        )

        if (blocked.isNotEmpty()) {
            actions.add(
                SheetAction("解除屏蔽 (${blocked.size})", blocked.joinToString("、").take(40)) {
                    val unItems = blocked.map { PickerItem(id = it, title = it, subtitle = "点击解除屏蔽") }
                    VaultSheets.searchablePicker(
                        ctx = this,
                        title = "已屏蔽用户 (${blocked.size})",
                        items = unItems,
                        searchHint = "搜索已屏蔽用户..."
                    ) { picked ->
                        val cur = loadBlockedTextAuthors()
                        cur.removeAll { it.equals(picked.id, ignoreCase = true) }
                        saveBlockedTextAuthors(cur)
                        toast("已解除屏蔽：${picked.id}")
                        if (refreshPayload != null) showHoardMessagePicker(refreshPayload)
                    }
                }
            )
        }

        VaultSheets.actionList(
            ctx = this,
            title = if (blocked.isEmpty()) "文字屏蔽名单" else "文字屏蔽名单 (${blocked.size})",
            actions = actions
        )
    }

    private fun showHoardMessagePicker(payload: ScanPayload) {
        val allMsgs = payload.messages
        if (allMsgs.isEmpty()) {
            if (payload.selectedText.isNotBlank()) {
                showHoardTextDialog(payload.selectedText, payload.opName, payload.opUid)
            } else {
                toast("当前屏幕未检测到可囤的帖子文字")
            }
            return
        }
        val blocked = loadBlockedTextAuthors()
        val blockedLower = blocked.map { it.lowercase() }.toSet()
        val msgs = allMsgs.filterNot { isTextAuthorBlocked(it.author, blockedLower) }
        val hiddenCount = allMsgs.size - msgs.size
        if (msgs.isEmpty()) {
            VaultSheets.actionList(
                ctx = this,
                title = "当前可见文字均已屏蔽 ($hiddenCount 条)",
                actions = listOf(
                    SheetAction("管理文字屏蔽名单", "查看或解除已屏蔽的发言人") {
                        showBlockedTextAuthorsSheet(payload)
                    }
                )
            )
            return
        }
        val byId = msgs.associateBy { it.id }
        val items = msgs.map { m ->
            val preview = m.text.take(46).replace('\n', ' ')
            val tag = if (m.isOp) "楼主 · " else if (m.author.isNotBlank()) "${m.author} · " else ""
            PickerItem(
                id = m.id,
                title = preview,
                subtitle = "$tag${m.text.length} 字"
            )
        }
        val opIds = msgs.filter { it.isOp }.map { it.id }.toSet()
        val longIds = msgs.filter { it.text.length >= 200 }.map { it.id }.toSet()
        val chips = listOf<Pair<String, (PickerItem) -> Boolean>>(
            "全部" to { true },
            "仅楼主" to { it.id in opIds },
            "长文" to { it.id in longIds }
        )
        val blockLabel = if (blocked.isNotEmpty()) "屏蔽(${blocked.size})" else "屏蔽"
        VaultSheets.multiSelect(
            ctx = this,
            title = if (hiddenCount > 0) "选择楼层文字 (${msgs.size} · 已蔽$hiddenCount)" else "选择要囤入的楼层文字 (${msgs.size})",
            items = items,
            preselectedIds = if (msgs.size == 1) setOf(msgs.first().id) else emptySet(),
            headerAction = blockLabel to { showBlockedTextAuthorsSheet(payload) },
            primaryConfirmText = "囤入文字",
            showSelectionTools = true,
            searchHint = "搜索消息内容...",
            filterChips = chips
        ) { picked ->
            val chosen = picked.mapNotNull { byId[it] }
            if (chosen.isEmpty()) {
                toast("请先勾选要囤入的楼层")
                return@multiSelect
            }
            val mergedText = chosen.joinToString("\n\n---\n\n") { it.text }
            // For hoarded text messages, record the message sender first (fallback to OP only if sender unknown)
            val refAuthor = chosen.first().author.ifBlank { payload.opName }
            val refUid = if (chosen.first().author.isNotBlank() && !chosen.first().isOp) "" else payload.opUid
            showHoardTextDialog(mergedText, refAuthor, refUid)
        }
    }

    private fun buildHoardLookup(): HoardStatusLookup {
        val prefs = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
        val urlSet = HashSet(prefs.getStringSet("dc_hoarded_url_keys", emptySet()) ?: emptySet())
        val realNameSet = HashSet<String>()
        val fileNameSet = HashSet<String>()
        fun addReal(raw: String) {
            val low = raw.trim().lowercase()
            if (low.isNotEmpty()) realNameSet.add(low)
        }
        fun addFile(raw: String) {
            val low = raw.trim().lowercase()
            if (low.isNotEmpty()) {
                fileNameSet.add(low)
                val stem = low.substringBeforeLast('.').trim()
                if (stem.isNotEmpty()) fileNameSet.add(stem)
            }
        }
        val vaultRepo = com.stvault.app.core.VaultRepository.getInstance(this)
        val libRepo = com.stvault.app.core.ResourceLibraryRepository.getInstance(this)
        for (s in vaultRepo.getAllSources()) {
            addReal(s.name)
            addFile(s.fileName)
        }
        for (c in libRepo.getAllCharacters()) {
            addReal(c.name)
            addFile(c.fileName)
        }
        for (w in libRepo.getAllWorldBooks()) {
            addReal(w.name)
            addFile(w.fileName)
        }
        for (p in libRepo.getAllPresets()) {
            addReal(p.name)
            addFile(p.fileName)
        }
        for (comp in libRepo.getAllComponents()) {
            addReal(comp.name)
            addFile(comp.fileName)
        }
        val bridge = com.stvault.app.core.TavernBridgeManager.getInstance(this)
        return HoardStatusLookup(urlSet, realNameSet, fileNameSet, bridge)
    }

    private fun rememberHoardedUrl(url: String) {
        val key = normalizeCdnPathKey(url)
        if (key.isEmpty()) return
        val prefs = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
        val cur = HashSet(prefs.getStringSet("dc_hoarded_url_keys", emptySet()) ?: emptySet())
        if (cur.add(key)) {
            if (cur.size > 4000) {
                val trimmed = cur.toList().takeLast(3500).toSet()
                prefs.edit().putStringSet("dc_hoarded_url_keys", trimmed).apply()
            } else {
                prefs.edit().putStringSet("dc_hoarded_url_keys", cur).apply()
            }
        }
    }

    /**
     * Peeks the real internal name inside a JSON (first 8 KB) or PNG character card (tEXt chara/ccv3
     * chunk, <= 3.5 MB), cached by CDN path so repeated opens inside the same post are instant.
     */
    private fun probeAttachmentInternalName(att: PageAttachment): String {
        val cacheKey = normalizeCdnPathKey(att.url)
        if (cacheKey.isNotEmpty()) {
            probedInternalNameCache[cacheKey]?.let { return it }
        }
        val fnLow = att.fileName.trim().lowercase()
        val isJson = fnLow.endsWith(".json")
        val isPng = fnLow.endsWith(".png")
        if (!isJson && !isPng) return ""
        val found = try {
            if (isJson) {
                val req = Request.Builder()
                    .url(att.url)
                    .get()
                    .header("Range", "bytes=0-8191")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                    .build()
                probeHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) ""
                    else {
                        val snippet = resp.body?.string()?.take(8192).orEmpty()
                        if (snippet.isBlank()) ""
                        else {
                            val patterns = listOf(
                                Regex("\"theme_name\"\\s*:\\s*\"([^\"\\\\]{1,80})\""),
                                Regex("\"scriptName\"\\s*:\\s*\"([^\"\\\\]{1,80})\""),
                                Regex("\"name\"\\s*:\\s*\"([^\"\\\\]{1,80})\"")
                            )
                            patterns.firstNotNullOfOrNull { rx ->
                                rx.find(snippet)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                            }.orEmpty()
                        }
                    }
                }
            } else {
                // PNG character card collision verification (cap at 3.5 MB to stay fast & light)
                val req = Request.Builder()
                    .url(att.url)
                    .get()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                    .build()
                probeHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) ""
                    else {
                        val len = resp.body?.contentLength() ?: -1L
                        if (len > 3_500_000L) ""
                        else {
                            val bytes = resp.body?.bytes()
                            if (bytes == null || bytes.size > 3_500_000) ""
                            else {
                                val cardJson = com.stvault.app.core.CharacterCardParser.extractJsonFromPng(bytes)
                                if (cardJson == null) ""
                                else {
                                    val root = JSONObject(cardJson)
                                    val dataObj = root.optJSONObject("data")
                                    dataObj?.optString("name")?.trim().orEmpty()
                                        .ifEmpty { root.optString("name").trim() }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            ""
        }
        if (cacheKey.isNotEmpty()) {
            if (probedInternalNameCache.size > 300) probedInternalNameCache.clear()
            probedInternalNameCache[cacheKey] = found
        }
        return found
    }

    private fun openHoardPickerAsync(payload: ScanPayload) {
        lifecycleScope.launch {
            val lk = withContext(Dispatchers.IO) { buildHoardLookup() }
            // Apply any already-cached real names immediately so the picker opens in 0ms
            val initialAtts = payload.attachments.map { att ->
                val cacheKey = normalizeCdnPathKey(att.url)
                val cached = if (cacheKey.isNotEmpty()) probedInternalNameCache[cacheKey] else null
                if (!cached.isNullOrBlank()) att.copy(internalName = cached) else att
            }
            val updater = showHoardPicker(payload.copy(attachments = initialAtts), lk)

            // Concurrently probe uncached attachments in the background and silently refresh the open sheet
            val probedAtts = withContext(Dispatchers.IO) {
                var jsonSlots = 0
                var pngSlots = 0
                val updated = coroutineScope {
                    initialAtts.map { att ->
                        val fnLow = att.fileName.trim().lowercase()
                        val urlKey = normalizeCdnPathKey(att.url)
                        val alreadyCached = urlKey.isNotEmpty() && probedInternalNameCache.containsKey(urlKey)
                        val alreadyByUrl = urlKey.isNotEmpty() && urlKey in lk.hoardedUrls
                        val shouldProbeJson = !alreadyCached && fnLow.endsWith(".json") && jsonSlots < 16
                        val shouldProbePng = !alreadyCached && !alreadyByUrl && fnLow.endsWith(".png") && pngSlots < 6 && lk.matchesFilenameCandidate(att)
                        if (shouldProbeJson) jsonSlots++
                        if (shouldProbePng) pngSlots++
                        if (shouldProbeJson || shouldProbePng) {
                            async(Dispatchers.IO) {
                                val realName = probeAttachmentInternalName(att)
                                if (realName.isNotEmpty() && realName != att.internalName) {
                                    att.copy(internalName = realName)
                                } else att
                            }
                        } else {
                            async { att }
                        }
                    }.awaitAll()
                }
                if (updated != initialAtts) updated else null
            }
            if (probedAtts != null && updater.isShowing()) {
                updater.updateAttachments(probedAtts)
            }
        }
    }

    private fun showHoardTextDialog(selectedText: String, opName: String, opUid: String) {
        val firstLine = selectedText.lineSequence().firstOrNull { it.trim().isNotEmpty() }
            ?.trim()?.take(24).orEmpty()
        val defaultTitle = firstLine.ifBlank {
            if (opName.isNotBlank()) "笔记_$opName" else "囤囤笔记_${System.currentTimeMillis() % 10000}"
        }
        VaultSheets.input(
            ctx = this,
            title = "囤入选中文字（${selectedText.length} 字）",
            message = "将以文本笔记存入「组件」模块，支持随时查看、编辑与导出。",
            initialValue = defaultTitle,
            hint = "输入笔记名称",
            confirmText = "保存笔记"
        ) { rawTitle ->
            val title = rawTitle.trim().ifBlank { defaultTitle }
            val safeFile = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60) + ".txt"
            lifecycleScope.launch {
                val (rec, isDup) = withContext(Dispatchers.IO) {
                    val libRepo = com.stvault.app.core.ResourceLibraryRepository.getInstance(this@DiscordBrowserActivity)
                    libRepo.importDocumentBytes(selectedText.toByteArray(Charsets.UTF_8), safeFile, title)
                }
                if (isDup) {
                    toast("该段文字已囤过")
                } else if (rec != null) {
                    com.stvault.app.core.AppLogManager.record(
                        this@DiscordBrowserActivity,
                        com.stvault.app.core.AppLogManager.CAT_INBOX,
                        "入库",
                        title,
                        detail = "选中文字笔记（${selectedText.length} 字）" + if (opName.isNotBlank()) " · 作者：$opName" else "",
                        source = "囤囤网页"
                    )
                    toast("已囤入笔记：$title")
                } else {
                    toast("保存失败")
                }
            }
        }
    }

    private class HoardPickerUpdater(
        private val onUpdate: (List<PageAttachment>) -> Unit,
        private val showingCheck: () -> Boolean
    ) {
        fun updateAttachments(atts: List<PageAttachment>) = onUpdate(atts)
        fun isShowing(): Boolean = showingCheck()
    }

    private fun buildHoardPickerItems(
        attachments: List<PageAttachment>,
        lookup: HoardStatusLookup,
        hoardedIdSet: MutableSet<String>
    ): List<PickerItem> {
        hoardedIdSet.clear()
        return attachments.map { att ->
            val isHoarded = lookup.isHoarded(att)
            val isInstalled = lookup.isInstalled(att)
            if (isHoarded) hoardedIdSet.add(att.id)
            val statusBadges = buildList {
                if (isHoarded) add("已囤")
                if (isInstalled) add("已装")
            }
            val sub = buildString {
                if (statusBadges.isNotEmpty()) append("【${statusBadges.joinToString(" · ")}】")
                if (att.internalName.isNotBlank() && !att.internalName.equals(att.fileName.substringBeforeLast('.'), ignoreCase = true)) {
                    if (isNotEmpty()) append(" ")
                    append("内容：${att.internalName}")
                }
                if (att.author.isNotBlank()) {
                    if (isNotEmpty()) append(" ")
                    append("发件：${att.author}")
                }
            }
            PickerItem(id = att.id, title = att.fileName, subtitle = sub)
        }
    }

    private fun formatHoardSheetTitle(totalCount: Int, hoardedCount: Int): String =
        if (hoardedCount > 0) "发现 $totalCount 个附件（$hoardedCount 个已囤）" else "发现 $totalCount 个附件"

    private fun showHoardPicker(payload: ScanPayload, lookup: HoardStatusLookup): HoardPickerUpdater {
        val found = payload.attachments
        val byId = found.associateBy { it.id }.toMutableMap()
        val hoardedIdSet = HashSet<String>()
        val pickerItems = buildHoardPickerItems(found, lookup, hoardedIdSet)
        val firstWithAuthor = found.firstOrNull { it.author.isNotBlank() || it.authorUid.isNotBlank() }

        val extChips = listOf<Pair<String, (PickerItem) -> Boolean>>(
            "全部" to { true },
            "未囤" to { it.id !in hoardedIdSet },
            "PNG" to { it.title.endsWith(".png", ignoreCase = true) },
            "JSON" to { it.title.endsWith(".json", ignoreCase = true) },
            "文档" to {
                val l = it.title.lowercase()
                l.endsWith(".docx") || l.endsWith(".doc") || l.endsWith(".pdf") ||
                    l.endsWith(".md") || l.endsWith(".txt") || l.endsWith(".rtf")
            },
            "ZIP" to { it.title.endsWith(".zip", ignoreCase = true) }
        )

        val sheetTitle = formatHoardSheetTitle(found.size, hoardedIdSet.size)

        val handle = VaultSheets.multiSelect(
            ctx = this,
            title = sheetTitle,
            items = pickerItems,
            preselectedIds = emptySet(),
            headerAction = if (payload.messages.isNotEmpty()) "囤文字" to { showHoardMessagePicker(payload) } else null,
            primaryConfirmText = "带标签囤入",
            secondaryConfirm = "仅囤入" to { picked ->
                val chosen = picked.mapNotNull { byId[it] }
                if (chosen.isEmpty()) {
                    toast("请先勾选要囤入的附件")
                } else {
                    runBatchHoard(chosen, overrideTags = emptyList())
                }
            },
            showSelectionTools = true,
            searchHint = "搜索文件名...",
            filterChips = extChips
        ) { picked ->
            val chosen = picked.mapNotNull { byId[it] }
            if (chosen.isEmpty()) {
                toast("未勾选任何附件")
                return@multiSelect
            }
            // Prefer verified thread OP for author tag suggestion; fallback to attachment sender
            val refAuthor = payload.opName.ifBlank {
                (chosen.firstOrNull { it.author.isNotBlank() } ?: firstWithAuthor)?.author.orEmpty()
            }
            val refUid = payload.opUid.ifBlank {
                (chosen.firstOrNull { it.authorUid.isNotBlank() } ?: firstWithAuthor)?.authorUid.orEmpty()
            }
            val suggested = suggestAuthorTagPath(refAuthor, refUid)
            VaultSheets.input(
                ctx = this,
                title = "确认分类标签",
                message = "已自动记住楼主对应分类（即使楼主改名也能识别）；多个标签用空格隔开。",
                initialValue = suggested,
                hint = "例如：作者/某某 古风",
                confirmText = "确认囤入"
            ) { raw ->
                val tags = raw.trim()
                    .split(Regex("""[\s,，、;；]+"""))
                    .map { it.trim().trimStart('#').trim('/') }
                    .filter { it.isNotBlank() }
                    .distinct()
                if (tags.isNotEmpty() && (refUid.isNotBlank() || refAuthor.isNotBlank())) {
                    saveAuthorAlias(refUid, refAuthor, tags.first())
                }
                runBatchHoard(chosen, overrideTags = tags)
            }
        }

        return HoardPickerUpdater(
            onUpdate = { updatedAtts ->
                if (!handle.isShowing()) return@HoardPickerUpdater
                byId.clear()
                updatedAtts.forEach { byId[it.id] = it }
                val updatedItems = buildHoardPickerItems(updatedAtts, lookup, hoardedIdSet)
                val updatedTitle = formatHoardSheetTitle(updatedAtts.size, hoardedIdSet.size)
                handle.updateItems(updatedItems, updatedTitle)
            },
            showingCheck = { handle.isShowing() }
        )
    }

    private fun loadAuthorAliasMap(): JSONObject {
        val raw = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .getString("dc_author_aliases", "").orEmpty()
        return try {
            if (raw.isNotBlank()) JSONObject(raw) else JSONObject()
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun saveAuthorAlias(uid: String, name: String, mappedTag: String) {
        if (mappedTag.isBlank()) return
        val map = loadAuthorAliasMap()
        if (uid.isNotBlank()) map.put("uid:$uid", mappedTag)
        if (name.isNotBlank()) map.put("name:${name.lowercase()}", mappedTag)
        getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("dc_author_aliases", map.toString())
            .apply()
    }

    private fun suggestAuthorTagPath(rawAuthor: String, rawUid: String): String {
        val clean = rawAuthor.trim()
        val uid = rawUid.trim()
        val map = loadAuthorAliasMap()
        // 1. Permanent Discord User ID match (survives nickname changes!)
        if (uid.isNotBlank()) {
            val hit = map.optString("uid:$uid", "").trim()
            if (hit.isNotBlank()) return hit
        }
        // 2. Saved nickname alias match
        if (clean.isNotBlank()) {
            val hit = map.optString("name:${clean.lowercase()}", "").trim()
            if (hit.isNotBlank()) return hit
        }
        if (clean.isEmpty()) return ""
        // 3. Existing hierarchical category shorthand match
        val cm = CategoryManager.getInstance(this)
        val themeMatch = cm.resolveTagPath(CategoryManager.SCOPE_THEMES, clean)
        if (themeMatch.contains('/')) return themeMatch
        val charMatch = cm.resolveTagPath(CategoryManager.SCOPE_CHARACTERS, clean)
        if (charMatch.contains('/')) return charMatch
        return "作者/$clean"
    }

    private fun runBatchHoard(items: List<PageAttachment>, overrideTags: List<String>) {
        setBusy(true, "正在囤入 (1/${items.size})：${items.first().fileName}")
        lifecycleScope.launch(Dispatchers.IO) {
            val summary = SmartImportSummary()
            for ((idx, item) in items.withIndex()) {
                runOnUiThread {
                    binding.tvHoardProgress.text = "正在囤入 (${idx + 1}/${items.size})：${item.fileName}"
                }
                val ok = InboxManager.downloadAndImportSingleUrl(
                    context = this@DiscordBrowserActivity,
                    url = item.url,
                    fallbackName = item.fileName,
                    extraTags = overrideTags,
                    summary = summary
                )
                if (ok) rememberHoardedUrl(item.url)
            }
            withContext(Dispatchers.Main) {
                setBusy(false)
                toast(summary.formatMessage())
            }
        }
    }

    // ================== Custom Quick Bot Commands ==================

    private fun loadQuickCommands(): MutableList<String> {
        val prefs = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("dc_quick_commands", "").orEmpty()
        val list = mutableListOf<String>()
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty() && s !in list) list.add(s)
                }
            } catch (_: Exception) {
            }
        }
        return list
    }

    private fun saveQuickCommands(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("dc_quick_commands", arr.toString())
            .apply()
    }

    private fun getActiveQuickCommand(): String {
        val saved = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .getString("dc_active_command", "").orEmpty().trim()
        if (saved.isNotEmpty()) return saved
        return loadQuickCommands().firstOrNull().orEmpty()
    }

    private fun setActiveQuickCommand(cmd: String) {
        getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("dc_active_command", cmd.trim())
            .apply()
        refreshActiveQuickCmdLabel()
    }

    private fun refreshActiveQuickCmdLabel() {
        val active = getActiveQuickCommand()
        binding.btnQuickCmd.text = when {
            active == "__HOARD_SELECTION__" -> "囤文字"
            active.isNotBlank() -> active
            else -> "指令"
        }
    }

    private fun triggerHoardTextSelection() {
        val pageUrl = binding.webDiscord.url.orEmpty()
        binding.webDiscord.evaluateJavascript(DOM_SCAN_JS) { rawResult ->
            val rawPayload = parseScanResult(rawResult)
            lifecycleScope.launch {
                val payload = withContext(Dispatchers.IO) {
                    enrichPayloadWithTokenOp(rawPayload, pageUrl)
                }
                if (payload.selectedText.isNotBlank()) {
                    showHoardTextDialog(payload.selectedText, payload.opName, payload.opUid)
                } else {
                    showHoardMessagePicker(payload)
                }
            }
        }
    }

    private fun showQuickCommandsSheet() {
        val cmds = loadQuickCommands()
        val active = getActiveQuickCommand()
        val hoardTextSub = if (active == "__HOARD_SELECTION__") {
            "当前悬浮快捷键 · 点击立即触发"
        } else {
            "点击立即触发并设为悬浮快捷键"
        }
        val items = mutableListOf(
            PickerItem(id = "__HOARD_SELECTION__", title = "囤文字", subtitle = hoardTextSub),
            PickerItem(id = "__PRESS_ENTER__", title = "发送输入框", subtitle = "发送当前输入框里的已选指令或内容"),
            PickerItem(id = "__SEND_CUSTOM_TEXT__", title = "发送口令", subtitle = "用原生输入框安全发送口令")
        )
        cmds.forEach {
            val sub = if (it == active) "当前悬浮快捷键 · 点击立即触发" else "点击立即触发并设为悬浮快捷键"
            items.add(PickerItem(id = it, title = it, subtitle = sub))
        }
        VaultSheets.searchablePicker(
            ctx = this,
            title = "指令与口令",
            items = items,
            selectedId = active,
            searchHint = "搜索指令...",
            headerAction = "+ 添加 / 管理" to {
                val blockedCount = loadBlockedTextAuthors().size
                VaultSheets.actionList(
                    ctx = this,
                    title = "管理快捷指令",
                    actions = listOf(
                        SheetAction("添加新指令", "例如 /下载、/get、/领卡 等") {
                            showAddQuickCommandDialog()
                        },
                        SheetAction(
                            "文字屏蔽名单",
                            if (blockedCount > 0) "已屏蔽 $blockedCount 位用户，点击管理" else "屏蔽特定发言人，其文字不进入列表"
                        ) {
                            showBlockedTextAuthorsSheet(null)
                        },
                        SheetAction("删除已有指令", "移除不需要的快捷指令", destructive = true) {
                            if (cmds.isEmpty()) {
                                toast("暂无可删除的快捷指令")
                            } else {
                                val delItems = cmds.map { PickerItem(it, it, "点击删除") }
                                VaultSheets.searchablePicker(
                                    ctx = this,
                                    title = "选择要删除的指令",
                                    items = delItems
                                ) { toDel ->
                                    cmds.remove(toDel.id)
                                    saveQuickCommands(cmds)
                                    if (getActiveQuickCommand() == toDel.id) {
                                        setActiveQuickCommand(cmds.firstOrNull().orEmpty())
                                    }
                                    toast("已删除：${toDel.id}")
                                }
                            }
                        }
                    )
                )
            }
        ) { picked ->
            when (picked.id) {
                "__HOARD_SELECTION__" -> {
                    setActiveQuickCommand("__HOARD_SELECTION__")
                    triggerHoardTextSelection()
                }
                "__PRESS_ENTER__" -> {
                    binding.webDiscord.evaluateJavascript(
                        "(function(){ var l=document.querySelector('div[class*=\"chatLayerWrapper_\"]'); var b=(l&&l.querySelector('div[role=\"textbox\"][contenteditable=\"true\"]'))||document.querySelector('div[role=\"textbox\"][contenteditable=\"true\"]'); if(b) b.focus(); })();"
                    ) {
                        binding.webDiscord.postDelayed({ dispatchNativeKey(KeyEvent.KEYCODE_ENTER) }, 120L)
                    }
                }
                "__SEND_CUSTOM_TEXT__" -> showSendPasscodeDialog()
                else -> {
                    setActiveQuickCommand(picked.id)
                    sendDiscordCommand(picked.id)
                }
            }
        }
    }

    private fun showSendPasscodeDialog() {
        VaultSheets.input(
            ctx = this,
            title = "发送口令 / 文字",
            message = "安全填入当前频道并发送，避免网页键盘触发闪退。",
            hint = "输入口令或要发送的文字...",
            confirmText = "发送"
        ) { raw ->
            val clean = raw.trim()
            if (clean.isNotEmpty()) {
                sendDiscordCommand(clean)
            }
        }
    }

    private fun showAddQuickCommandDialog() {
        VaultSheets.input(
            ctx = this,
            title = "添加快捷指令",
            message = "输入社区 Bot 使用的指令（如 /下载、/get），支持一键触发真实斜杠指令。",
            hint = "例如：/下载",
            confirmText = "添加"
        ) { raw ->
            val clean = raw.trim()
            if (clean.isEmpty()) {
                toast("指令不能为空")
                return@input
            }
            val cmds = loadQuickCommands()
            if (clean !in cmds) {
                cmds.add(0, clean)
                saveQuickCommands(cmds)
            }
            setActiveQuickCommand(clean)
            toast("已添加并设为快捷键：$clean")
            showQuickCommandsSheet()
        }
    }

    private fun sendDiscordCommand(cmd: String) {
        hideSoftKeyboard()
        val escaped = JSONObject.quote(cmd)
        val bareName = JSONObject.quote(cmd.trimStart('/').trim().lowercase())
        val js = """
            (function() {
              try {
                function findVisibleBox() {
                  var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                  if (layer) {
                    var lb = layer.querySelector('div[role="textbox"][contenteditable="true"]');
                    if (lb && lb.getBoundingClientRect().width > 40) return lb;
                  }
                  var all = document.querySelectorAll('div[role="textbox"][contenteditable="true"]');
                  for (var i = all.length - 1; i >= 0; i--) {
                    var r = all[i].getBoundingClientRect();
                    if (r.width > 40 && r.height > 10) return all[i];
                  }
                  return null;
                }
                var box = findVisibleBox();
                if (!box) return 'NO_BOX';
                box.setAttribute('inputmode', 'none');
                box.focus();
                var sel = window.getSelection();
                if (sel) {
                  var range = document.createRange();
                  range.selectNodeContents(box);
                  sel.removeAllRanges();
                  sel.addRange(range);
                }
                try {
                  box.dispatchEvent(new InputEvent('beforeinput', { inputType: 'deleteContentBackward', bubbles: true, cancelable: true }));
                } catch (e0) {}
                document.execCommand('delete', false, null);

                function insertSlateText(txt) {
                  var before = (box.textContent || '').trim();
                  try {
                    box.dispatchEvent(new InputEvent('beforeinput', { inputType: 'insertText', data: txt, bubbles: true, cancelable: true }));
                  } catch (e1) {}
                  if ((box.textContent || '').trim() === before) {
                    document.execCommand('insertText', false, txt);
                  }
                }

                var textToInsert = $escaped;
                var isSlash = textToInsert.indexOf('/') === 0;
                if (isSlash) {
                  window.__stContinueSlashCmd = function(rest, targetName) {
                    var b = findVisibleBox();
                    if (!b) return;
                    b.focus();
                    if (rest) {
                      var bef = (b.textContent || '').trim();
                      try {
                        b.dispatchEvent(new InputEvent('beforeinput', { inputType: 'insertText', data: rest, bubbles: true, cancelable: true }));
                      } catch (e2) {}
                      if ((b.textContent || '').trim() === bef) {
                        document.execCommand('insertText', false, rest);
                      }
                    }
                    var tries = 0;
                    var appFallbackTried = false;
                    function clearBoxText() {
                      var bb = findVisibleBox();
                      if (!bb) return;
                      bb.focus();
                      var s = window.getSelection();
                      if (s) {
                        var r = document.createRange();
                        r.selectNodeContents(bb);
                        s.removeAllRanges();
                        s.addRange(r);
                      }
                      try { bb.dispatchEvent(new InputEvent('beforeinput', { inputType: 'deleteContentBackward', bubbles: true, cancelable: true })); } catch (e) {}
                      document.execCommand('delete', false, null);
                    }
                    function tryAppLauncherFlow() {
                      var scope = document.querySelector('div[class*="chatLayerWrapper_"]') || document;
                      var appBtn = scope.querySelector('[aria-label*="应用"], [aria-label*="App"], [class*="appLauncher"] button, button[class*="appLauncher"], [class*="entryPointButton"]');
                      if (!appBtn) return;
                      clearBoxText();
                      appBtn.click();
                      var appTries = 0;
                      var appTimer = setInterval(function() {
                        appTries++;
                        var dlg = document.querySelector('div[role="dialog"], div[class*="drawerSizingWrapper_"], div[class*="appLauncher_"], div[class*="contentWrapper_"]');
                        if (!dlg) {
                          if (appTries >= 20) clearInterval(appTimer);
                          return;
                        }
                        // If a command row matching targetName is already visible, click it directly!
                        var clickables = dlg.querySelectorAll('button, [role="button"], [role="option"], [class*="command_"], [class*="clickable_"]');
                        var cmdHit = null;
                        for (var k = 0; k < clickables.length; k++) {
                          var ct = (clickables[k].textContent || '').trim().toLowerCase();
                          if (targetName && ct && ct.indexOf(targetName) !== -1 && ct.length < 60) {
                            cmdHit = clickables[k];
                            break;
                          }
                        }
                        if (cmdHit) {
                          clearInterval(appTimer);
                          cmdHit.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                          cmdHit.click();
                          setTimeout(function() {
                            var b3 = findVisibleBox();
                            var r3 = b3 ? (b3.textContent || '').trim() : '';
                            var hasPill3 = !!document.querySelector('[class*="optionPill_"], [class*="commandName_"], [class*="pill_"], [data-slate-void="true"]');
                            if (hasPill3 || (r3 && r3.indexOf('/') !== 0)) {
                              if (window.STHoardBridge && window.STHoardBridge.requestNativeEnter) {
                                window.STHoardBridge.requestNativeEnter(200);
                              }
                            }
                          }, 450);
                          return;
                        }
                        // Otherwise, if App Launcher has a search input, type targetName once to filter commands
                        if (appTries === 3 && targetName) {
                          var sInp = dlg.querySelector('input[type="text"], input[type="search"], input');
                          if (sInp) {
                            sInp.focus();
                            var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                            if (setter) setter.call(sInp, targetName); else sInp.value = targetName;
                            sInp.dispatchEvent(new Event('input', { bubbles: true }));
                          }
                        }
                        if (appTries >= 24) clearInterval(appTimer);
                      }, 150);
                    }
                    var timer = setInterval(function() {
                      tries++;
                      // Strictly match Discord's slash-command autocomplete popup
                      var popup = document.querySelector('div[class*="autocomplete_"]');
                      if (!popup || popup.getBoundingClientRect().height < 20) {
                        if (tries >= 9 && !appFallbackTried) {
                          appFallbackTried = true;
                          clearInterval(timer);
                          tryAppLauncherFlow();
                        }
                        return;
                      }
                      var rows = popup.querySelectorAll('[role="option"], div[class*="autocompleteRow_"]');
                      if (!rows || rows.length === 0) {
                        if (tries >= 9 && !appFallbackTried) {
                          appFallbackTried = true;
                          clearInterval(timer);
                          tryAppLauncherFlow();
                        }
                        return;
                      }
                      var matched = null;
                      for (var i = 0; i < rows.length; i++) {
                        var t = (rows[i].textContent || '').toLowerCase();
                        if (targetName && t.indexOf(targetName) !== -1) {
                          matched = rows[i];
                          break;
                        }
                      }
                      if (!matched) {
                        if (tries >= 9 && !appFallbackTried) {
                          appFallbackTried = true;
                          clearInterval(timer);
                          tryAppLauncherFlow();
                        }
                        return;
                      }
                      clearInterval(timer);
                      matched.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                      matched.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                      matched.click();
                      setTimeout(function() {
                        var b2 = findVisibleBox();
                        var rawTxt = b2 ? (b2.textContent || '').trim() : '';
                        var hasSlashPill = !!document.querySelector('[class*="optionPill_"], [class*="commandName_"], [class*="pill_"], [data-slate-void="true"]');
                        if (hasSlashPill || (rawTxt.indexOf('/') !== 0)) {
                          if (window.STHoardBridge && window.STHoardBridge.requestNativeEnter) {
                            window.STHoardBridge.requestNativeEnter(180);
                          }
                        }
                      }, 420);
                    }, 150);
                  };
                  // Trigger '/' via real native KEYCODE_SLASH so Discord's slash command UI opens
                  if (window.STHoardBridge && window.STHoardBridge.requestNativeSlashType) {
                    window.STHoardBridge.requestNativeSlashType(textToInsert.slice(1));
                  }
                } else {
                  insertSlateText(textToInsert);
                  if (window.STHoardBridge && window.STHoardBridge.requestNativeEnter) {
                    window.STHoardBridge.requestNativeEnter(220);
                  }
                }
                return 'OK';
              } catch (e) {
                return 'ERR:' + e.message;
              }
            })();
        """.trimIndent()
        binding.webDiscord.evaluateJavascript(js) { res ->
            hideSoftKeyboard()
            if (res?.contains("NO_BOX") == true) {
                toast("当前页面未找到消息输入框，请先进入频道或帖子")
            } else {
                toast("已触发指令：$cmd")
            }
        }
    }

    private fun hoardSingleDirectUrl(url: String) {
        if (busy) {
            toast("正在囤入中，请稍候...")
            return
        }
        val fn = url.substringBefore('?').substringAfterLast('/')
        setBusy(true, "正在囤入：$fn")
        lifecycleScope.launch(Dispatchers.IO) {
            val lookup = buildHoardLookup()
            val probe = PageAttachment("direct", url, fn, "")
            val alreadyHoarded = lookup.isHoarded(probe)
            val alreadyInstalled = lookup.isInstalled(probe)
            val summary = SmartImportSummary()
            val ok = InboxManager.downloadAndImportSingleUrl(
                context = this@DiscordBrowserActivity,
                url = url,
                fallbackName = fn,
                summary = summary
            )
            if (ok) rememberHoardedUrl(url)
            withContext(Dispatchers.Main) {
                setBusy(false)
                val prefix = when {
                    alreadyHoarded && alreadyInstalled -> "提示：之前已囤过且酒馆已装 · "
                    alreadyHoarded -> "提示：之前已囤过 · "
                    alreadyInstalled -> "提示：酒馆中已装过 · "
                    else -> ""
                }
                toast(prefix + summary.formatMessage())
            }
        }
    }

    private fun refreshWatchBadge() {
        lifecycleScope.launch {
            val unread = withContext(Dispatchers.IO) { watchRepo.getUnreadCount() }
            binding.btnWebWatch.text = if (unread > 0) "追新·$unread" else "追新"
            binding.btnWebWatch.setTextColor(
                ContextCompat.getColor(
                    this@DiscordBrowserActivity,
                    if (unread > 0) R.color.accent else R.color.text_primary
                )
            )
        }
    }

    private fun openWatchSheet(initialTab: Int = -1, initialCategory: String = "全部") {
        if (watchSweepJob?.isActive == true) {
            toast("正在巡检中，点上方「停止」可取消")
            return
        }
        lifecycleScope.launch {
            cachedHoardedNormalizedNames = withContext(Dispatchers.IO) {
                val lookup = buildHoardLookup()
                lookup.hoardedRealNames.mapNotNull { n ->
                    val norm = DiscordWatchRepository.normalizePostTitle(n.substringBeforeLast('.'))
                    if (norm.length >= 3) norm else null
                }.toHashSet()
            }
            DiscordWatchSheet.show(
                ctx = this@DiscordBrowserActivity,
                repo = watchRepo,
                initialTab = initialTab,
                initialCategory = initialCategory,
                callbacks = object : DiscordWatchSheet.Callbacks {
                    override fun onStartSweep(categoryFilter: String) {
                        startWatchSweep(categoryFilter)
                    }

                    override fun onAddCurrentChannel() {
                        addCurrentChannelToWatch()
                    }

                    override fun onOpenPost(post: FeedPost, overrideUrl: String?) {
                        val target = overrideUrl?.takeIf { it.isNotBlank() } ?: post.url
                        navigateDiscordSpa(target, hideSidebar = true)
                    }

                    override fun onOpenChannel(channel: WatchedChannel) {
                        navigateDiscordSpa(channel.url, hideSidebar = true)
                    }

                    override fun onDataChanged() {
                        refreshWatchBadge()
                    }

                    override fun isPostTitleHoarded(title: String): Boolean {
                        val norm = DiscordWatchRepository.normalizePostTitle(title)
                        if (norm.length < 3) return false
                        if (norm in cachedHoardedNormalizedNames) return true
                        return false
                    }
                }
            )
        }
    }

    private fun addCurrentChannelToWatch() {
        lifecycleScope.launch {
            val raw = evaluateJsSuspend(CURRENT_CHANNEL_INFO_JS)
            val json = unwrapJsJsonObject(raw)
            val guildId = json?.optString("guildId", "").orEmpty().trim()
            val channelId = json?.optString("channelId", "").orEmpty().trim()
            val rawName = json?.optString("name", "").orEmpty().trim()
            if (guildId.isEmpty() || channelId.isEmpty()) {
                toast("请先在囤囤里进入一个社区发布频道")
                return@launch
            }
            val already = withContext(Dispatchers.IO) { watchRepo.isChannelWatched(channelId) }
            if (already) {
                toast("这个频道已经在「追新」列表里了")
                openWatchSheet(initialTab = 1)
                return@launch
            }
            val displayName = rawName.ifBlank { "频道 $channelId" }
            val guessedCat = guessWatchCategory(displayName)
            VaultSheets.actionList(
                ctx = this@DiscordBrowserActivity,
                title = "加入追新 · $displayName",
                actions = DiscordWatchRepository.CATEGORIES.map { cat ->
                    SheetAction(
                        label = cat,
                        subtitle = if (cat == guessedCat) "推荐分组" else "",
                        checked = cat == guessedCat
                    ) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                watchRepo.upsertChannel(
                                    channelId = channelId,
                                    guildId = guildId,
                                    name = displayName,
                                    category = cat
                                )
                            }
                            refreshWatchBadge()
                            toast("已加入追新（$cat）：$displayName")
                            openWatchSheet(initialTab = 1, initialCategory = cat)
                        }
                    }
                }
            )
        }
    }

    private fun guessWatchCategory(channelName: String): String {
        val low = channelName.lowercase()
        return when {
            low.contains("美化") || low.contains("主题") || low.contains("皮肤") || low.contains("css") || low.contains("ui") || low.contains("theme") -> "美化"
            low.contains("角色") || low.contains("卡") || low.contains("char") || low.contains("女卡") || low.contains("男卡") -> "角色卡"
            low.contains("世界书") || low.contains("lore") || low.contains("设定") -> "世界书"
            low.contains("预设") || low.contains("preset") || low.contains("破限") || low.contains("正则") -> "预设"
            else -> "其他"
        }
    }

    private fun setSidebarHiddenUi(hidden: Boolean) {
        sidebarHidden = hidden
        binding.btnWebSidebar.text = if (hidden) "频道" else "看消息"
        binding.webDiscord.evaluateJavascript(
            "if(window.__stSetSidebarHidden) window.__stSetSidebarHidden(${if (hidden) "true" else "false"});",
            null
        )
    }

    private fun navigateDiscordSpa(targetUrl: String, hideSidebar: Boolean = false) {
        val path = targetUrl.substringAfter("discord.com", "").ifBlank { targetUrl }
        if (hideSidebar) {
            setSidebarHiddenUi(true)
        }
        if (!path.startsWith("/channels/")) {
            binding.webDiscord.loadUrl(targetUrl)
            if (hideSidebar) binding.webDiscord.postDelayed({ setSidebarHiddenUi(true) }, 650L)
            return
        }
        val escapedPath = JSONObject.quote(path)
        val js = """
            (function(p, hideSb) {
              try {
                if (hideSb && window.__stSetSidebarHidden) window.__stSetSidebarHidden(true);
                if (location.hostname.indexOf('discord.com') !== -1) {
                  // Close any open forum thread side-layer before switching channels
                  var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                  if (layer && layer.getBoundingClientRect().width > 40) {
                    var closeBtn = layer.querySelector('[aria-label="关闭"], [aria-label="Close"], [class*="closeButton_"]');
                    if (closeBtn) closeBtn.click();
                  }
                  if (location.pathname === p) return 'SAME';
                  // Prefer clicking real sidebar link if present (triggers Discord internal router cleanly)
                  var link = document.querySelector('a[href="' + p + '"]');
                  if (link) {
                    link.click();
                    return 'CLICK';
                  }
                  window.history.pushState({}, '', p);
                  window.dispatchEvent(new PopStateEvent('popstate'));
                  return 'SPA';
                }
              } catch (e) {}
              return 'FALLBACK';
            })($escapedPath, ${if (hideSidebar) "true" else "false"});
        """.trimIndent()
        binding.webDiscord.evaluateJavascript(js) { res ->
            if (res == null || res.contains("FALLBACK")) {
                binding.webDiscord.loadUrl(targetUrl)
            }
            if (hideSidebar) {
                binding.webDiscord.postDelayed({ setSidebarHiddenUi(true) }, 550L)
            }
        }
    }

    private suspend fun evaluateJsSuspend(script: String): String? =
        suspendCancellableCoroutine { cont ->
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    if (cont.isActive) cont.resume(null)
                    return@runOnUiThread
                }
                binding.webDiscord.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            }
        }

    private fun unwrapJsJsonObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val unwrapped = JSONTokener(raw).nextValue() as? String ?: return null
            val t = unwrapped.trim()
            if (t.startsWith("{")) JSONObject(t) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun dismissDiscordPopouts() {
        try {
            binding.webDiscord.evaluateJavascript(DISMISS_FORUM_SORT_MENU_JS, null)
        } catch (_: Exception) {
        }
    }

    private fun cancelWatchSweep() {
        watchSweepJob?.cancel()
        watchSweepJob = null
        dismissDiscordPopouts()
        binding.btnStopProgress.visibility = View.GONE
        setBusy(false)
        toast("已停止巡检")
    }

    private suspend fun webViewFetchGet(url: String, token: String): Pair<Int, String> {
        val canUseWebView = withContext(Dispatchers.Main) {
            !isFinishing && !isDestroyed &&
                binding.webDiscord.url.orEmpty().startsWith("https://discord.com")
        }
        if (!canUseWebView) return -2 to "NOT_ON_DISCORD"

        val reqId = "wf_${webFetchSeq.incrementAndGet()}"
        val deferred = CompletableDeferred<Pair<Int, String>>()
        webFetchPending[reqId] = deferred
        val js = """
            (function() {
              var id = ${JSONObject.quote(reqId)};
              try {
                fetch(${JSONObject.quote(url)}, {
                  method: 'GET',
                  credentials: 'include',
                  headers: {
                    'Authorization': ${JSONObject.quote(token)},
                    'Accept': 'application/json'
                  }
                }).then(function(r) {
                  return r.text().then(function(t) {
                    if (window.STHoardBridge && window.STHoardBridge.onWebFetchResult) {
                      window.STHoardBridge.onWebFetchResult(id, r.status, t || '');
                    }
                  });
                }).catch(function(e) {
                  if (window.STHoardBridge && window.STHoardBridge.onWebFetchResult) {
                    window.STHoardBridge.onWebFetchResult(id, -1, String(e && e.message || e || 'fetch failed'));
                  }
                });
              } catch (e) {
                if (window.STHoardBridge && window.STHoardBridge.onWebFetchResult) {
                  window.STHoardBridge.onWebFetchResult(id, -1, String(e && e.message || e || 'js error'));
                }
              }
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            if (!isFinishing && !isDestroyed) {
                binding.webDiscord.evaluateJavascript(js, null)
            } else {
                webFetchPending.remove(reqId)?.complete(-2 to "ACTIVITY_DESTROYED")
            }
        }
        return try {
            withTimeoutOrNull(25_000L) { deferred.await() } ?: (-1 to "WebView 请求超时")
        } finally {
            webFetchPending.remove(reqId)
        }
    }

    private suspend fun sweepChannelViaWebView(ch: WatchedChannel): List<ObservedPost> {
        // Snapshot state BEFORE navigating so we never read stale DOM from previous channel
        val preDomObj = unwrapJsJsonObject(evaluateJsSuspend(CHANNEL_POSTS_SCAN_JS))
        val preChannelId = preDomObj?.optString("channelId", "").orEmpty().trim()
        val preGuildId = preDomObj?.optString("guildId", "").orEmpty().trim()
        val preFirstDomId = preDomObj?.optJSONArray("posts")?.optJSONObject(0)?.optString("id", "").orEmpty()
        val preCapObj = unwrapJsJsonObject(evaluateJsSuspend(readWatchCaptureJs(ch.id)))
        val preSeq = preCapObj?.optInt("seq", 0) ?: 0

        val sameChannel = preChannelId == ch.id
        val crossGuild = preGuildId.isNotEmpty() && ch.guildId.isNotEmpty() && preGuildId != ch.guildId
        var hardReloaded = false
        if (sameChannel || crossGuild) {
            hardReloaded = true
            binding.webDiscord.loadUrl(ch.url)
        } else {
            navigateDiscordSpa(ch.url)
        }

        var collected = emptyList<ObservedPost>()
        var dateSortAttempted = false
        for (attempt in 0 until 22) {
            delay(420L)
            if (hardReloaded && attempt <= 3) {
                evaluateJsSuspend(WATCH_NET_HOOK_JS)
            }

            val capObj = unwrapJsJsonObject(evaluateJsSuspend(readWatchCaptureJs(ch.id)))
            val capSeq = capObj?.optInt("seq", 0) ?: 0
            val capByDate = capObj?.optBoolean("byDate", false) ?: false
            val capPosts = capObj?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
            val hasFreshNet = capSeq > preSeq && capPosts.isNotEmpty()

            val domObj = unwrapJsJsonObject(evaluateJsSuspend(CHANNEL_POSTS_SCAN_JS))
            val curCid = domObj?.optString("channelId", "").orEmpty().trim()
            val mode = domObj?.optString("mode", "loading").orEmpty()
            val domPosts = domObj?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
            val domFirstId = domPosts.firstOrNull()?.postId.orEmpty()
            val domChanged = domFirstId.isNotEmpty() && (sameChannel || domFirstId != preFirstDomId)
            val hasFreshDom = mode != "loading" && curCid == ch.id && domPosts.isNotEmpty() && domChanged

            if (hasFreshNet || hasFreshDom) {
                val isForum = mode == "forum" || (hasFreshNet && capObj?.optString("kind") == "forum")
                if (isForum && !capByDate && !dateSortAttempted) {
                    dateSortAttempted = true
                    val sortRes = evaluateJsSuspend(OPEN_FORUM_SORT_MENU_JS).orEmpty()
                    if (sortRes.contains("OPENED")) {
                        delay(260L)
                        val clickRes = evaluateJsSuspend(CLICK_FORUM_DATE_SORT_OPTION_JS).orEmpty()
                        if (clickRes.contains("CLICKED")) {
                            val seqBeforeSort = capSeq
                            var sortedCapPosts = emptyList<ObservedPost>()
                            for (w in 0 until 7) {
                                delay(400L)
                                val afterSortCap = unwrapJsJsonObject(evaluateJsSuspend(readWatchCaptureJs(ch.id)))
                                val newSeq = afterSortCap?.optInt("seq", 0) ?: 0
                                if (newSeq > seqBeforeSort) {
                                    sortedCapPosts = afterSortCap?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
                                    break
                                }
                            }
                            evaluateJsSuspend(DISMISS_FORUM_SORT_MENU_JS)
                            val sortedDom = unwrapJsJsonObject(evaluateJsSuspend(CHANNEL_POSTS_SCAN_JS))
                                ?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
                            collected = mergeObservedLists(sortedCapPosts, sortedDom, capPosts, domPosts)
                            break
                        } else {
                            evaluateJsSuspend(DISMISS_FORUM_SORT_MENU_JS)
                        }
                    }
                }
                collected = mergeObservedLists(capPosts, domPosts)
                if (collected.size <= 2 && attempt < 6) {
                    delay(450L)
                    val retryCap = unwrapJsJsonObject(evaluateJsSuspend(readWatchCaptureJs(ch.id)))
                        ?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
                    val retryDom = unwrapJsJsonObject(evaluateJsSuspend(CHANNEL_POSTS_SCAN_JS))
                        ?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
                    collected = mergeObservedLists(retryCap, retryDom, collected)
                }
                break
            }

            if (!hardReloaded && attempt == 5) {
                hardReloaded = true
                binding.webDiscord.loadUrl(ch.url)
            }
        }
        if (collected.isEmpty()) {
            val fallbackCap = unwrapJsJsonObject(evaluateJsSuspend(readWatchCaptureJs(ch.id)))
                ?.optJSONArray("posts")?.let { parseObservedPosts(it, ch) }.orEmpty()
            if (fallbackCap.isNotEmpty()) collected = fallbackCap
        }
        return collected
    }

    private fun startWatchSweep(categoryFilter: String) {
        if (busy) {
            toast("当前正在执行其他任务，请稍候")
            return
        }
        watchSweepJob?.cancel()
        watchSweepJob = lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { watchRepo.getChannels() }
            val targets = all.filter { categoryFilter == "全部" || it.category == categoryFilter }
            if (targets.isEmpty()) {
                toast("该分组下暂无追新频道")
                return@launch
            }
            setBusy(true, "追新 0/${targets.size}...")
            binding.btnStopProgress.visibility = View.VISIBLE
            val observedByChannel = LinkedHashMap<String, List<ObservedPost>>(targets.size)
            val userToken = watchRepo.getUserToken()
            var fellBackToWebView = false
            var webHookInstalled = false
            var lastApiError: String? = null
            try {
                if (userToken.isNotEmpty()) {
                    // Fast, exact REST API sweep via same-origin WebView fetch (falls back to WebView DOM sweep on 401)
                    for ((idx, ch) in targets.withIndex()) {
                        if (fellBackToWebView) {
                            binding.tvHoardProgress.text = "网页巡检 ${idx + 1}/${targets.size} · ${ch.name}"
                            val collected = sweepChannelViaWebView(ch)
                            if (collected.isNotEmpty()) {
                                observedByChannel[ch.id] = collected
                            }
                            if (idx < targets.lastIndex) {
                                delay(260L)
                            }
                            continue
                        }

                        binding.tvHoardProgress.text = "追新 ${idx + 1}/${targets.size} · ${ch.name}"
                        val (posts, err) = withContext(Dispatchers.IO) {
                            watchRepo.fetchChannelPostsViaToken(ch, userToken) { url ->
                                runBlocking { webViewFetchGet(url, userToken) }
                            }
                        }
                        if (err == "TOKEN_INVALID") {
                            fellBackToWebView = true
                            if (!webHookInstalled) {
                                evaluateJsSuspend(WATCH_NET_HOOK_JS)
                                webHookInstalled = true
                            }
                            binding.tvHoardProgress.text = "Token 触发 401，改用网页巡检 ${idx + 1}/${targets.size} · ${ch.name}"
                            val collected = sweepChannelViaWebView(ch)
                            if (collected.isNotEmpty()) {
                                observedByChannel[ch.id] = collected
                            }
                            if (idx < targets.lastIndex) {
                                delay(260L)
                            }
                            continue
                        }
                        if (err != null) {
                            lastApiError = err
                        } else if (posts.isNotEmpty()) {
                            observedByChannel[ch.id] = posts
                        }
                        if (idx < targets.lastIndex) {
                            delay((900L..1400L).random())
                        }
                    }
                } else {
                    // Fallback: WebView sweep when no Token is configured
                    evaluateJsSuspend(WATCH_NET_HOOK_JS)

                    for ((idx, ch) in targets.withIndex()) {
                        binding.tvHoardProgress.text = "追新 ${idx + 1}/${targets.size} · ${ch.name}"
                        val collected = sweepChannelViaWebView(ch)
                        if (collected.isNotEmpty()) {
                            observedByChannel[ch.id] = collected
                        }
                        if (idx < targets.lastIndex) {
                            delay(260L)
                        }
                    }
                }

                binding.tvHoardProgress.text = "正在跨社区去重..."
                val summary = withContext(Dispatchers.Default) {
                    watchRepo.ingestSweepResults(observedByChannel)
                }
                refreshWatchBadge()
                var shouldOpenWatchSheet = false
                try {
                    val msg = buildString {
                        if (fellBackToWebView && observedByChannel.isEmpty()) {
                            append("Token 无效或被风控（401），且网页巡检未读取到帖子，请确认已登录网页或重填 Token")
                        } else if (observedByChannel.isEmpty()) {
                            append(lastApiError ?: "未读取到频道帖子，请确认已登录或 Token 有效")
                        } else {
                            if (fellBackToWebView) append("Token 触发 401 已自动改用网页巡检 · ")
                            if (summary.newCount > 0) {
                                append("发现 ${summary.newCount} 条新帖")
                                if (summary.foldedDuplicateCount > 0) {
                                    append("，已折 ${summary.foldedDuplicateCount} 条跨社区重复")
                                }
                            } else if (summary.foldedDuplicateCount > 0) {
                                append("暂无独立新帖（折叠 ${summary.foldedDuplicateCount} 条重复）")
                            } else {
                                append("巡检完成，暂无新帖")
                            }
                        }
                    }
                    toast(msg)
                    shouldOpenWatchSheet = true
                } finally {
                    // Clear watchSweepJob and busy UI before opening watch sheet so it isn't blocked as "still sweeping"
                    dismissDiscordPopouts()
                    binding.btnStopProgress.visibility = View.GONE
                    setBusy(false)
                    watchSweepJob = null
                }
                if (shouldOpenWatchSheet && !isFinishing && !isDestroyed) {
                    openWatchSheet(initialTab = 0, initialCategory = categoryFilter)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                toast("巡检中断：${e.message?.take(40) ?: "请重试"}")
            } finally {
                dismissDiscordPopouts()
                binding.btnStopProgress.visibility = View.GONE
                setBusy(false)
                watchSweepJob = null
            }
        }
    }

    private fun readWatchCaptureJs(channelId: String): String {
        val cid = JSONObject.quote(channelId)
        return "(function(){try{return window.__stGetWatchCapture ? window.__stGetWatchCapture($cid) : '{}';}catch(e){return '{}';}})();"
    }

    private fun mergeObservedLists(vararg lists: List<ObservedPost>): List<ObservedPost> {
        val byId = LinkedHashMap<String, ObservedPost>()
        for (list in lists) {
            for (p in list) {
                if (p.postId.isBlank()) continue
                val prev = byId[p.postId]
                if (prev == null) {
                    byId[p.postId] = p
                } else if (prev.author.isBlank() && p.author.isNotBlank()) {
                    byId[p.postId] = prev.copy(author = p.author)
                }
            }
        }
        return byId.values.sortedByDescending { it.postId.toLongOrNull() ?: 0L }
    }

    private fun parseObservedPosts(arr: JSONArray, ch: WatchedChannel): List<ObservedPost> {
        val out = ArrayList<ObservedPost>(arr.length())
        val now = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pid = o.optString("id", "").trim()
            val title = o.optString("title", "").replace(Regex("\\s+"), " ").trim()
            val author = o.optString("author", "").trim()
            val url = o.optString("url", "").trim()
            if (pid.isEmpty() || title.isEmpty() || url.isEmpty()) continue
            val realTs = DiscordWatchRepository.snowflakeToEpochMs(pid).takeIf { it > 0L } ?: (now - i)
            out.add(
                ObservedPost(
                    postId = pid,
                    channelId = ch.id,
                    channelName = ch.name,
                    category = ch.category,
                    title = title.take(140),
                    author = author.take(40),
                    url = url,
                    discoveredAt = realTs
                )
            )
        }
        return out
    }

    private fun setBusy(isBusy: Boolean, text: String = "") {
        busy = isBusy
        binding.hoardProgressStrip.visibility = if (isBusy) View.VISIBLE else View.GONE
        if (!isBusy) binding.btnStopProgress.visibility = View.GONE
        if (text.isNotBlank()) binding.tvHoardProgress.text = text
        binding.fabHoard.isEnabled = !isBusy
    }

    override fun onResume() {
        super.onResume()
        binding.webDiscord.onResume()
        binding.webDiscord.resumeTimers()
        refreshWatchBadge()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        binding.webDiscord.onPause()
        binding.webDiscord.pauseTimers()
    }

    override fun onDestroy() {
        watchSweepJob?.cancel()
        watchSweepJob = null
        try {
            val web = binding.webDiscord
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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private fun normalizeCdnPathKey(rawUrl: String): String {
            val clean = rawUrl.trim().substringBefore('?').substringBefore('#').lowercase()
            val idx = clean.indexOf("/attachments/")
            return if (idx >= 0) clean.substring(idx) else clean
        }
        /**
         * Injects a lightweight mobile-adaptation CSS layer into Discord Web:
         * - Hides the right-hand online members list to free screen space
         * - Toggles the left server rail + channel sidebar via `html.st-hide-sidebar` so chat/forum gets 100% width
         * - Auto-hides the sidebar when the user clicks a channel or DM link, and lets the top-bar button bring it back
         */
        private val MOBILE_LAYOUT_JS = """
            (function() {
              try {
                var vp = document.querySelector('meta[name="viewport"]');
                if (!vp) {
                  vp = document.createElement('meta');
                  vp.name = 'viewport';
                  document.head.appendChild(vp);
                }
                vp.content = 'width=device-width, initial-scale=1.0, maximum-scale=2.0, user-scalable=yes';
              } catch (e) {}

              if (!document.getElementById('st-mobile-dc-style')) {
                var s = document.createElement('style');
                s.id = 'st-mobile-dc-style';
                s.textContent = [
                  'html, body, #app-mount { width: 100% !important; min-width: 0 !important; max-width: 100% !important; overflow-x: hidden !important; margin: 0 !important; padding: 0 !important; }',
                  'div[class*="membersWrap_"], aside[class*="membersWrap_"] { display: none !important; }',
                  'html[data-st-hide-sidebar="1"] nav[class*="guilds_"], html[data-st-hide-sidebar="1"] div[class*="guilds_"] { display: none !important; width: 0 !important; min-width: 0 !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="base_"] > div[class*="content_"] > div[class*="sidebar_"] { display: none !important; width: 0 !important; min-width: 0 !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="sidebarList_"], html[data-st-hide-sidebar="1"] div[class*="resizeHandle_"] { display: none !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="base_"] { position: relative !important; left: 0 !important; right: 0 !important; margin-left: 0 !important; width: 100% !important; min-width: 0 !important; max-width: 100% !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="base_"] > div[class*="content_"] { width: 100% !important; min-width: 0 !important; max-width: 100% !important; margin: 0 !important; left: 0 !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="chat_"], html[data-st-hide-sidebar="1"] main[class*="chatContent_"], html[data-st-hide-sidebar="1"] div[class*="container_"] { min-width: 0 !important; max-width: 100% !important; margin-left: 0 !important; left: 0 !important; box-sizing: border-box !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="chatLayerWrapper_"] { position: fixed !important; top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important; width: 100% !important; min-width: 0 !important; max-width: 100% !important; margin: 0 !important; padding: 0 !important; transform: none !important; z-index: 200 !important; background: var(--background-primary, #313338) !important; box-sizing: border-box !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="chatLayerWrapper_"] > * { width: 100% !important; min-width: 0 !important; max-width: 100% !important; margin: 0 !important; left: 0 !important; }',
                  'html[data-st-hide-sidebar="1"] section[class*="title_"] { position: relative !important; z-index: 20 !important; flex-shrink: 0 !important; }',
                  'html[data-st-hide-sidebar="1"] section[class*="title_"] div[class*="children_"] { min-width: 0 !important; flex: 1 1 auto !important; overflow: hidden !important; }',
                  'html[data-st-hide-sidebar="1"] section[class*="title_"] h1, html[data-st-hide-sidebar="1"] section[class*="title_"] div[class*="titleWrapper_"] { min-width: 0 !important; overflow: hidden !important; text-overflow: ellipsis !important; white-space: nowrap !important; }',
                  'html[data-st-hide-sidebar="1"] section[class*="title_"] div[class*="toolbar_"] { flex-shrink: 0 !important; position: relative !important; z-index: 25 !important; }',
                  'html[data-st-hide-sidebar="1"] div[class*="headerRow_"], html[data-st-hide-sidebar="1"] div[class*="buttons_"] { position: relative !important; z-index: 15 !important; }',
                  'html[data-st-hide-sidebar="1"] ol[class*="scrollerInner_"], html[data-st-hide-sidebar="1"] li[class*="messageListItem_"] { max-width: 100% !important; box-sizing: border-box !important; }',
                  'html:not([data-st-hide-sidebar="1"]) div[class*="base_"] > div[class*="content_"] > div[class*="sidebar_"] { width: calc(100vw - 72px) !important; min-width: 240px !important; max-width: 100vw !important; }',
                  'html:not([data-st-hide-sidebar="1"]) div[class*="sidebarList_"] { width: calc(100vw - 72px) !important; }'
                ].join('\n');
                document.head.appendChild(s);
              }
              window.__stSetSidebarHidden = function(hidden) {
                if (hidden) {
                  document.documentElement.setAttribute('data-st-hide-sidebar', '1');
                } else {
                  document.documentElement.removeAttribute('data-st-hide-sidebar');
                }
                if (window.STHoardBridge && window.STHoardBridge.onSidebarStateChanged) {
                  window.STHoardBridge.onSidebarStateChanged(!!hidden);
                }
              };
              if (!window.__stSidebarAutoBound) {
                window.__stSidebarAutoBound = true;
                // Suppress Android soft keyboard on Discord chat Slate textboxes via zero-CPU focusin listener
                function lockChatKeyboard(target) {
                  if (location.pathname.indexOf('/channels/') !== 0) return;
                  var el = target && target.closest ? target.closest('div[role="textbox"][contenteditable="true"]') : null;
                  if (el && el.getAttribute('inputmode') !== 'none') {
                    el.setAttribute('inputmode', 'none');
                  }
                }
                document.addEventListener('focusin', function(e) { lockChatKeyboard(e.target); }, true);
                // Passive scroll-triggered collector (throttled to >=2.5s, 0% CPU when idle!)
                var __stScrollTimer = null;
                document.addEventListener('scroll', function() {
                  if (__stScrollTimer) return;
                  __stScrollTimer = setTimeout(function() {
                    __stScrollTimer = null;
                    if (window.__stCollectIntoPool) window.__stCollectIntoPool(false);
                  }, 2500);
                }, true);
                document.addEventListener('click', function(e) {
                  var a = e.target && e.target.closest ? e.target.closest('a[href*="/channels/"]') : null;
                  if (!a) return;
                  var inSidebar = a.closest('div[class*="sidebar_"], div[class*="sidebarList_"]');
                  if (inSidebar && document.documentElement.getAttribute('data-st-hide-sidebar') !== '1') {
                    setTimeout(function() {
                      window.__stSetSidebarHidden(true);
                    }, 180);
                  }
                }, true);
              }
            })();
        """.trimIndent()

        /**
         * Read-only DOM scanner: collects attachment URLs already rendered on the user's screen
         * (including normal messages, forum threads, Bot DMs, and ephemeral messages),
         * converts media.discordapp.net resized preview URLs back to original cdn.discordapp.com
         * lossless URLs so PNG character card metadata is preserved, and reads the visible author name.
         */
        private val DOM_SCAN_JS = """
            (function() {
              try {
                function runCollector(includeMessages) {
                  var exts = /\.(png|jpg|jpeg|webp|gif|json|zip|css|js|html|htm|txt|md|doc|docx|pdf|rtf)(\?|$)/i;
                  var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                  var layerTitle = '';
                  if (layer) {
                    var h = layer.querySelector('section[class*="title_"] h1, section[class*="title_"] [class*="title_"]');
                    if (h && h.textContent) layerTitle = h.textContent.trim();
                  }
                  var ctxKey = location.pathname + '|' + layerTitle;
                  if (!window.__stHoardPool || window.__stHoardPool.ctxKey !== ctxKey) {
                    window.__stHoardPool = { ctxKey: ctxKey, order: [], map: {}, op: null };
                  }
                  var pool = window.__stHoardPool;
                  function cleanCdnUrl(raw) {
                    if (!raw) return '';
                    var u = raw.trim();
                    if (u.indexOf('media.discordapp.net/attachments/') !== -1) {
                      try {
                        var parsed = new URL(u);
                        parsed.hostname = 'cdn.discordapp.com';
                        parsed.searchParams.delete('format');
                        parsed.searchParams.delete('quality');
                        parsed.searchParams.delete('width');
                        parsed.searchParams.delete('height');
                        u = parsed.toString();
                      } catch (e) {}
                    }
                    return u;
                  }
                  function readMsgMeta(msgEl) {
                    if (!msgEl) return { name: '', uid: '', isBot: false, verified: false };
                    var cur = msgEl;
                    for (var steps = 0; steps < 10 && cur; steps++) {
                      var u = cur.querySelector('[id^="message-username-"], span[class*="username_"], h3 [class*="username"]');
                      if (u && u.textContent && u.textContent.trim()) {
                        var name = u.textContent.trim().slice(0, 28);
                        var isBot = !!cur.querySelector('span[class*="botTag"], [class*="botText"]');
                        // Exclude OP tag from being misclassified as a bot tag
                        if (isBot) {
                          var bTxt = (cur.querySelector('span[class*="botText"], span[class*="tagText"]')?.textContent || '').trim().toUpperCase();
                          if (bTxt === 'OP' || bTxt === '楼主') isBot = false;
                        }
                        var uid = '';
                        var av = cur.querySelector('img[class*="avatar_"], img[src*="/avatars/"]');
                        if (av && av.src) {
                          var m = av.src.match(/\/avatars\/(\d+)\//);
                          if (m && m[1]) uid = m[1];
                        }
                        return { name: name, uid: uid, isBot: isBot, verified: false };
                      }
                      cur = cur.previousElementSibling;
                    }
                    return { name: '', uid: '', isBot: false, verified: false };
                  }
                  function findThreadOp() {
                    var root = layer || document;
                    var msgs = root.querySelectorAll('li[id^="chat-messages-"], div[id^="chat-messages-"]');
                    // 1. Explicit Discord OP / 楼主 badge (100% reliable)
                    for (var i = 0; i < msgs.length; i++) {
                      var opBadge = msgs[i].querySelector('[class*="opTag"], [class*="ownerIcon"], [aria-label="OP"], [aria-label="楼主"], [aria-label="Original Poster"]');
                      if (!opBadge) {
                        var tags = msgs[i].querySelectorAll('span[class*="botText"], span[class*="tagText"]');
                        for (var t = 0; t < tags.length; t++) {
                          var tt = (tags[t].textContent || '').trim().toUpperCase();
                          if (tt === 'OP' || tt === '楼主') { opBadge = tags[t]; break; }
                        }
                      }
                      if (opBadge) {
                        var opMeta = readMsgMeta(msgs[i]);
                        if (opMeta.name && !opMeta.isBot) {
                          opMeta.verified = true;
                          return opMeta;
                        }
                      }
                    }
                    // 2. Discord Forum protocol invariant: starter message has messageId === threadId
                    var segs = location.pathname.split('/').filter(Boolean);
                    var threadId = segs.length >= 3 ? segs[segs.length - 1] : '';
                    if (threadId && /^\d{15,22}$/.test(threadId)) {
                      var starter = root.querySelector('[id="chat-messages-' + threadId + '-' + threadId + '"]') ||
                        root.querySelector('[class*="firstMessage_"], [class*="starterMessage_"]');
                      if (starter) {
                        var stMeta = readMsgMeta(starter);
                        if (stMeta.name && !stMeta.isBot) {
                          stMeta.verified = true;
                          return stMeta;
                        }
                      }
                    }
                    // 3. Active forum card in background list: ONLY read author slot, never latest replier in footer/message!
                    var activeCard = document.querySelector('li[class*="card_"][class*="isOpen_"], div[class*="mainCard_"][class*="isOpen_"], [class*="card_"][aria-selected="true"]');
                    if (activeCard) {
                      var authorBox = activeCard.querySelector('[class*="author_"], [class*="postAuthor_"]');
                      var cardAuthor = authorBox ? (authorBox.querySelector('[class*="username"], [class*="userName"]') || authorBox) : null;
                      if (cardAuthor && !cardAuthor.closest('[class*="footer_"]') && cardAuthor.textContent && cardAuthor.textContent.trim()) {
                        var cUid = '';
                        var cAv = (authorBox || activeCard).querySelector('img[src*="/avatars/"]');
                        if (cAv && cAv.src) {
                          var cm = cAv.src.match(/\/avatars\/(\d+)\//);
                          if (cm && cm[1]) cUid = cm[1];
                        }
                        return { name: cardAuthor.textContent.trim().slice(0, 28), uid: cUid, isBot: false, verified: true };
                      }
                    }
                    // 4. Only check msgs[0] if the thread header/welcome container is actually mounted at the very top
                    var hasTopHeader = !!root.querySelector('[class*="container_"] h3, [class*="threadStarter"], [class*="firstMessage_"]');
                    var scroller = root.querySelector('div[class*="scroller_"][class*="managedReactiveScroller_"], div[class*="scroller_"]');
                    if (hasTopHeader && scroller && scroller.scrollTop < 180 && msgs.length > 0) {
                      var firstMeta = readMsgMeta(msgs[0]);
                      if (firstMeta.name && !firstMeta.isBot) return firstMeta;
                    }
                    return { name: '', uid: '', isBot: false, verified: false };
                  }
                  var threadOp = findThreadOp();
                  if (threadOp.name && (threadOp.verified || !pool.op || !pool.op.verified)) {
                    pool.op = threadOp;
                  } else if (pool.op) {
                    threadOp = pool.op;
                  }
                  function findAuthorInfo(el) {
                    var msg = el.closest('li[id^="chat-messages-"], div[id^="chat-messages-"], [class*="messageListItem"]');
                    var meta = readMsgMeta(msg);
                    if (threadOp && threadOp.name && (meta.isBot || !meta.name || (layer && threadOp.verified))) {
                      return threadOp;
                    }
                    return meta;
                  }
                  function extractDomFileName(el, urlFallback) {
                    try {
                      var candidates = [];
                      if (el) {
                        var txt = (el.textContent || '').trim();
                        if (txt && exts.test(txt) && txt.length <= 140) candidates.push(txt);
                        var ttl = (el.getAttribute('title') || '').trim();
                        if (ttl && exts.test(ttl) && ttl.length <= 140) candidates.push(ttl);
                        var alt = (el.getAttribute('alt') || '').trim();
                        if (alt && exts.test(alt) && alt.length <= 140) candidates.push(alt);
                        var box = el.closest('[class*="attachment_"], [class*="nonMediaAttachment_"], [class*="file_"], [class*="mosaicItem_"]');
                        if (box) {
                          var fnEl = box.querySelector('a[class*="fileNameLink_"], div[class*="filename_"], span[class*="filename_"], [class*="fileName_"]');
                          if (fnEl && fnEl.textContent) {
                            var btxt = fnEl.textContent.trim();
                            if (btxt && exts.test(btxt) && btxt.length <= 140) candidates.push(btxt);
                          }
                        }
                      }
                      for (var k = 0; k < candidates.length; k++) {
                        var c = candidates[k].replace(/[\r\n]+/g, ' ').trim();
                        if (c) return c;
                      }
                    } catch (e) {}
                    return urlFallback;
                  }
                  function pushUrl(rawUrl, el) {
                    var u = cleanCdnUrl(rawUrl);
                    if (!u) return;
                    var isDcAtt = u.indexOf('cdn.discordapp.com/attachments/') !== -1;
                    if (!isDcAtt && !exts.test(u)) return;
                    var path = u.split('?')[0].split('#')[0];
                    if (!exts.test(path)) return;
                    var key = path.toLowerCase();
                    var urlFn = path.substring(path.lastIndexOf('/') + 1);
                    try { urlFn = decodeURIComponent(urlFn); } catch (e) {}
                    var fn = extractDomFileName(el, urlFn);
                    var aInfo = findAuthorInfo(el);
                    if (!pool.map[key]) {
                      pool.order.push(key);
                      pool.map[key] = { url: u, fileName: fn, author: aInfo.name, authorUid: aInfo.uid };
                    } else {
                      // Refresh signed URL / better author if newly discovered
                      pool.map[key].url = u;
                      if (!pool.map[key].author && aInfo.name) {
                        pool.map[key].author = aInfo.name;
                        pool.map[key].authorUid = aInfo.uid;
                      }
                    }
                  }
                  var scanRoot = layer || document;
                  var anchors = scanRoot.querySelectorAll('a[href]');
                  for (var i = 0; i < anchors.length; i++) {
                    pushUrl(anchors[i].href, anchors[i]);
                  }
                  var imgs = scanRoot.querySelectorAll('img[src]');
                  for (var j = 0; j < imgs.length; j++) {
                    var src = imgs[j].src || '';
                    if (src.indexOf('/attachments/') !== -1) {
                      pushUrl(src, imgs[j]);
                    }
                  }
                  var selText = '';
                  var collectedMsgs = [];
                  if (includeMessages) {
                    try {
                      var sel = window.getSelection();
                      if (sel) selText = (sel.toString() || '').trim();
                    } catch (e) {}
                    // Collect visible message text blocks only on-demand when user taps 囤囤 (saves battery!)
                    var msgNodes = scanRoot.querySelectorAll('li[id^="chat-messages-"], div[id^="chat-messages-"]');
                    var seenMsgIds = {};
                    var seenContentIds = {};
                    var seenTexts = {};
                    for (var mi = 0; mi < msgNodes.length && collectedMsgs.length < 40; mi++) {
                      var mn = msgNodes[mi];
                      if (mn.parentElement && mn.parentElement.closest('li[id^="chat-messages-"], div[id^="chat-messages-"]')) continue;
                      var mid = mn.id || ('m_' + mi);
                      if (seenMsgIds[mid]) continue;
                      var contentEl = mn.querySelector('div[id^="message-content-"], div[class*="markup_"]');
                      if (!contentEl) continue;
                      var cid = contentEl.id || '';
                      if (cid && seenContentIds[cid]) continue;
                      var mtxt = (contentEl.innerText || contentEl.textContent || '').trim();
                      if (mtxt.length < 20) continue;
                      var normTxt = mtxt.replace(/\s+/g, ' ');
                      if (seenTexts[normTxt]) continue;
                      seenMsgIds[mid] = true;
                      if (cid) seenContentIds[cid] = true;
                      seenTexts[normTxt] = true;
                      var mMeta = readMsgMeta(mn);
                      var isOpMsg = !!(pool.op && pool.op.name && mMeta.name && mMeta.name === pool.op.name);
                      collectedMsgs.push({
                        id: mid,
                        author: mMeta.name || '',
                        text: mtxt.slice(0, 30000),
                        isOp: isOpMsg
                      });
                    }
                  }
                  return {
                    op: pool.op ? { name: pool.op.name || '', uid: pool.op.uid || '' } : null,
                    selectedText: selText,
                    attachments: pool.order.map(function(k) { return pool.map[k]; }),
                    messages: collectedMsgs
                  };
                }
                window.__stCollectIntoPool = runCollector;
                return JSON.stringify(runCollector(true));
              } catch (e) {
                return '{}';
              }
            })();
        """.trimIndent()

        /**
         * Extracts the current Discord channel's guildId, channelId, and clean display name.
         * If the user is currently viewing a forum thread overlay, resolves the parent forum channel.
         */
        private val CURRENT_CHANNEL_INFO_JS = """
            (function() {
              try {
                var path = location.pathname || '';
                var m = /\/channels\/(\d{15,22})\/(\d{15,22})/.exec(path);
                if (!m) return '{}';
                var guildId = m[1];
                var channelId = m[2];

                // If a forum thread side-layer is open, resolve the parent forum channel from sidebar
                var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                if (layer && layer.getBoundingClientRect().width > 40) {
                  var activeLink = document.querySelector('nav a[aria-current="page"][href*="/channels/' + guildId + '/"], [class*="selected_"] a[href*="/channels/' + guildId + '/"]');
                  if (activeLink) {
                    var pm = /\/channels\/(\d{15,22})\/(\d{15,22})/.exec(activeLink.getAttribute('href') || '');
                    if (pm) channelId = pm[2];
                  }
                }

                // Server name
                var serverName = '';
                var srvEl = document.querySelector('header[class*="header_"] h2, h1[class*="name_"], [class*="guildName_"]');
                if (srvEl && srvEl.textContent) serverName = srvEl.textContent.trim();

                // Channel name (strictly outside thread overlay)
                var chName = '';
                var titles = document.querySelectorAll('section[class*="title_"] h1, [class*="titleWrapper_"] h1, [class*="titleWrapper_"] h2');
                for (var i = 0; i < titles.length; i++) {
                  if (layer && layer.contains(titles[i])) continue;
                  var t = (titles[i].textContent || '').trim();
                  if (t) { chName = t; break; }
                }

                // Fallback to document.title ("#channel | Server" or "channel - Discord")
                if (!chName || !serverName) {
                  var dt = (document.title || '').replace(/\s*-\s*Discord\s*$/i, '').replace(/^\(\d+\)\s*/, '').trim();
                  var parts = dt.split(/\s*\|\s*/);
                  if (!chName && parts[0]) chName = parts[0].replace(/^#/, '').trim();
                  if (!serverName && parts[1]) serverName = parts[1].trim();
                }

                chName = chName.replace(/^#/, '').trim();
                var full = '';
                if (serverName && chName && serverName !== chName) {
                  full = serverName.slice(0, 12) + ' · ' + chName.slice(0, 18);
                } else {
                  full = (chName || serverName || ('频道 ' + channelId)).slice(0, 28);
                }

                return JSON.stringify({
                  guildId: guildId,
                  channelId: channelId,
                  name: full
                });
              } catch (e) {
                return '{}';
              }
            })();
        """.trimIndent()

        /**
         * Lightweight one-shot DOM reader for「追新」sweep.
         * Supports both Discord Forum channels and standard Text channels.
         */
        /**
         * Userscript-style read-only fetch/XHR observer:
         * Passively captures full structured thread/message JSON that Discord Web itself fetches
         * (25-50 posts per request), avoiding DOM virtualization limits without touching tokens or sending extra requests.
         */
        private val WATCH_NET_HOOK_JS = """
            (function() {
              try {
                if (window.__stWatchHooked) return 'ALREADY';
                window.__stWatchHooked = true;
                var store = (window.__stWatchStore = window.__stWatchStore || {});
                var globalSeq = 1;

                function ensureBucket(cid) {
                  if (!cid) return null;
                  if (!store[cid]) {
                    store[cid] = { seq: 0, byDate: false, kind: 'forum', updatedAt: 0, map: {} };
                  }
                  return store[cid];
                }

                function currentGuildFromLoc() {
                  var m = /\/channels\/(\d{15,22})/.exec(location.pathname || '');
                  return m ? m[1] : '';
                }

                function pickAuthor(msg) {
                  if (!msg || !msg.author) return '';
                  return String(msg.author.global_name || msg.author.username || '').trim();
                }

                function ingestJson(url, data) {
                  if (!url || !data) return;
                  var u = String(url);
                  if (u.indexOf('/api/') === -1) return;

                  // 1) Forum search: /api/v9/channels/<cid>/threads/search
                  var fm = /\/channels\/(\d{15,22})\/threads\/(search|archived)/.exec(u);
                  if (fm && Array.isArray(data.threads)) {
                    var cid = fm[1];
                    var bucket = ensureBucket(cid);
                    if (!bucket) return;
                    var authorByThread = {};
                    if (Array.isArray(data.first_messages)) {
                      for (var a = 0; a < data.first_messages.length; a++) {
                        var m0 = data.first_messages[a];
                        if (m0 && m0.channel_id) {
                          var an = pickAuthor(m0);
                          if (an) authorByThread[String(m0.channel_id)] = an;
                        }
                      }
                    }
                    var fallbackGuild = currentGuildFromLoc();
                    var added = 0;
                    for (var i = 0; i < data.threads.length; i++) {
                      var t = data.threads[i];
                      if (!t || !t.id || !t.name) continue;
                      var tid = String(t.id);
                      if (!/^\d{15,22}$/.test(tid)) continue;
                      var gid = t.guild_id ? String(t.guild_id) : fallbackGuild;
                      var author = authorByThread[tid] || (bucket.map[tid] && bucket.map[tid].author) || '';
                      bucket.map[tid] = {
                        id: tid,
                        title: String(t.name).replace(/\s+/g, ' ').trim().slice(0, 140),
                        author: author.slice(0, 40),
                        url: gid ? ('https://discord.com/channels/' + gid + '/' + tid) : ('https://discord.com/channels/@me/' + tid)
                      };
                      added++;
                    }
                    if (added > 0) {
                      bucket.kind = 'forum';
                      if (u.indexOf('sort_by=creation_time') !== -1) bucket.byDate = true;
                      bucket.seq = ++globalSeq;
                      bucket.updatedAt = Date.now();
                    }
                    return;
                  }

                  // 2) Guild active threads: /api/v9/guilds/<gid>/threads/active
                  var gm = /\/guilds\/(\d{15,22})\/threads\/active/.exec(u);
                  if (gm && Array.isArray(data.threads)) {
                    var gid2 = gm[1];
                    var touched = {};
                    for (var j = 0; j < data.threads.length; j++) {
                      var t2 = data.threads[j];
                      if (!t2 || !t2.id || !t2.name || !t2.parent_id) continue;
                      var pcid = String(t2.parent_id);
                      var tid2 = String(t2.id);
                      var b2 = ensureBucket(pcid);
                      if (!b2) continue;
                      var prevAuth = (b2.map[tid2] && b2.map[tid2].author) || '';
                      b2.map[tid2] = {
                        id: tid2,
                        title: String(t2.name).replace(/\s+/g, ' ').trim().slice(0, 140),
                        author: prevAuth,
                        url: 'https://discord.com/channels/' + (t2.guild_id ? String(t2.guild_id) : gid2) + '/' + tid2
                      };
                      touched[pcid] = true;
                    }
                    for (var k in touched) {
                      store[k].seq = ++globalSeq;
                      store[k].updatedAt = Date.now();
                    }
                    return;
                  }

                  // 3) Standard text channel messages: /api/v9/channels/<cid>/messages
                  var mm = /\/channels\/(\d{15,22})\/messages(?:\?|$)/.exec(u);
                  if (mm && Array.isArray(data)) {
                    var mcid = mm[1];
                    var mb = ensureBucket(mcid);
                    if (!mb) return;
                    var mgid = currentGuildFromLoc();
                    var mAdded = 0;
                    for (var x = 0; x < data.length; x++) {
                      var msg = data[x];
                      if (!msg || !msg.id) continue;
                      var mid = String(msg.id);
                      var hasAtt = Array.isArray(msg.attachments) && msg.attachments.length > 0;
                      var rawText = msg.content ? String(msg.content).trim() : '';
                      var firstLine = '';
                      if (rawText) {
                        var lines = rawText.split(/\r?\n/);
                        for (var li = 0; li < lines.length; li++) {
                          var lt = lines[li].replace(/\s+/g, ' ').trim();
                          if (lt) { firstLine = lt; break; }
                        }
                      }
                      if (!firstLine && hasAtt) {
                        firstLine = String(msg.attachments[0].filename || '').trim();
                      }
                      if (!firstLine || (!hasAtt && firstLine.length < 18)) continue;
                      mb.map[mid] = {
                        id: mid,
                        title: firstLine.slice(0, 140),
                        author: pickAuthor(msg).slice(0, 40),
                        url: mgid ? ('https://discord.com/channels/' + mgid + '/' + mcid + '/' + mid) : ''
                      };
                      mAdded++;
                    }
                    if (mAdded > 0) {
                      mb.kind = 'text';
                      mb.seq = ++globalSeq;
                      mb.updatedAt = Date.now();
                    }
                  }
                }

                // Wrap window.fetch (read-only clone)
                if (typeof window.fetch === 'function') {
                  var origFetch = window.fetch;
                  window.fetch = function(input, init) {
                    var reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                    var p = origFetch.apply(this, arguments);
                    if (reqUrl && (reqUrl.indexOf('/threads/') !== -1 || reqUrl.indexOf('/messages') !== -1)) {
                      p.then(function(resp) {
                        try {
                          if (resp && resp.ok && typeof resp.clone === 'function') {
                            resp.clone().json().then(function(j) { ingestJson(reqUrl, j); }).catch(function(){});
                          }
                        } catch (e) {}
                      }).catch(function(){});
                    }
                    return p;
                  };
                }

                // Wrap XMLHttpRequest (Discord Web frequently uses XHR for API calls!)
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
                  var origOpen = window.XMLHttpRequest.prototype.open;
                  var origSend = window.XMLHttpRequest.prototype.send;
                  window.XMLHttpRequest.prototype.open = function(method, url) {
                    this.__stUrl = url ? String(url) : '';
                    return origOpen.apply(this, arguments);
                  };
                  window.XMLHttpRequest.prototype.send = function() {
                    var self = this;
                    var u = self.__stUrl || '';
                    if (u && (u.indexOf('/threads/') !== -1 || u.indexOf('/messages') !== -1)) {
                      self.addEventListener('load', function() {
                        try {
                          if (self.status >= 200 && self.status < 300) {
                            var txt = self.responseText;
                            if (txt && (txt[0] === '{' || txt[0] === '[')) {
                              ingestJson(u, JSON.parse(txt));
                            }
                          }
                        } catch (e) {}
                      });
                    }
                    return origSend.apply(this, arguments);
                  };
                }

                window.__stGetWatchCapture = function(cid) {
                  var b = store[cid];
                  if (!b) return JSON.stringify({ seq: 0, byDate: false, kind: '', posts: [] });
                  var arr = [];
                  for (var id in b.map) {
                    if (Object.prototype.hasOwnProperty.call(b.map, id)) arr.push(b.map[id]);
                  }
                  arr.sort(function(a, b2) {
                    if (a.id.length !== b2.id.length) return b2.id.length - a.id.length;
                    return a.id < b2.id ? 1 : (a.id > b2.id ? -1 : 0);
                  });
                  return JSON.stringify({
                    seq: b.seq,
                    byDate: !!b.byDate,
                    kind: b.kind || 'forum',
                    posts: arr.slice(0, 50)
                  });
                };

                return 'HOOKED';
              } catch (e) {
                return 'ERR';
              }
            })();
        """.trimIndent()

        private val CHANNEL_POSTS_SCAN_JS = """
            (function() {
              try {
                var path = location.pathname || '';
                var m = /\/channels\/(\d{15,22})\/(\d{15,22})/.exec(path);
                if (!m) return JSON.stringify({ mode: 'loading', channelId: '', posts: [] });
                var guildId = m[1];
                var channelId = m[2];
                var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                var posts = [];
                var seen = {};

                function extractSnowflake(str) {
                  if (!str) return '';
                  var ms = String(str).match(/\d{17,20}/g);
                  return ms && ms.length ? ms[ms.length - 1] : '';
                }

                function readReactThread(el) {
                  try {
                    if (!el) return null;
                    var keys = Object.keys(el);
                    var fiberKey = '';
                    var propsKey = '';
                    for (var k = 0; k < keys.length; k++) {
                      if (keys[k].indexOf('__reactFiber$') === 0) fiberKey = keys[k];
                      else if (keys[k].indexOf('__reactProps$') === 0) propsKey = keys[k];
                    }
                    function inspectObj(o) {
                      if (!o || typeof o !== 'object') return null;
                      var cand = o.thread || o.channel || o.post || o.item || null;
                      if (cand && cand.id && /^\d{17,20}$/.test(String(cand.id)) && String(cand.id) !== channelId) {
                        return { id: String(cand.id), name: cand.name ? String(cand.name) : '' };
                      }
                      if (o.threadId && /^\d{17,20}$/.test(String(o.threadId)) && String(o.threadId) !== channelId) {
                        return { id: String(o.threadId), name: o.threadName ? String(o.threadName) : '' };
                      }
                      return null;
                    }
                    if (propsKey && el[propsKey]) {
                      var r0 = inspectObj(el[propsKey]);
                      if (r0) return r0;
                    }
                    if (fiberKey && el[fiberKey]) {
                      var f = el[fiberKey];
                      for (var hops = 0; hops < 8 && f; hops++) {
                        var r1 = inspectObj(f.memoizedProps);
                        if (r1) return r1;
                        f = f.return;
                      }
                    }
                  } catch (e) {}
                  return null;
                }

                // 1) Try Forum channel cards first (both List view and Gallery view)
                var forumCards = document.querySelectorAll('li[class*="card_"], div[class*="mainCard_"], [data-list-item-id*="forum-channel-list"], [data-item-id]');
                for (var i = 0; i < forumCards.length && posts.length < 35; i++) {
                  var card = forumCards[i];
                  if (layer && layer.contains(card)) continue;
                  // Skip tiny nested wrappers inside an already-matched li card
                  var outerLi = card.tagName === 'LI' ? card : card.closest('li[class*="card_"]');
                  var targetEl = outerLi || card;

                  var pid = '';
                  var reactTitle = '';

                  // (a) React Fiber / Props (most accurate on Discord Web)
                  var rt = readReactThread(card) || (outerLi && outerLi !== card ? readReactThread(outerLi) : null);
                  if (!rt) {
                    var innerBtn = targetEl.querySelector('[role="button"], [tabindex]');
                    if (innerBtn) rt = readReactThread(innerBtn);
                  }
                  if (rt) {
                    pid = rt.id;
                    reactTitle = rt.name || '';
                  }

                  // (b) Own or child data-list-item-id / data-item-id / href
                  if (!pid) {
                    var idHolder = targetEl.getAttribute('data-list-item-id') || targetEl.getAttribute('data-item-id') || targetEl.id || '';
                    pid = extractSnowflake(idHolder);
                  }
                  if (!pid) {
                    var childIdEl = targetEl.querySelector('[data-list-item-id], [data-item-id]');
                    if (childIdEl) {
                      pid = extractSnowflake(childIdEl.getAttribute('data-list-item-id') || childIdEl.getAttribute('data-item-id') || '');
                    }
                  }
                  if (!pid) {
                    var link = targetEl.querySelector('a[href*="/channels/"]');
                    if (link) {
                      var lm = /\/channels\/\d+\/(\d{17,20})/.exec(link.getAttribute('href') || '');
                      if (lm) pid = lm[1];
                    }
                  }
                  // (c) Forum thumbnail image URL contains /attachments/<threadId>/<attId>/
                  if (!pid) {
                    var img = targetEl.querySelector('img[src*="/attachments/"]');
                    if (img && img.src) {
                      var im = /\/attachments\/(\d{17,20})\//.exec(img.src);
                      if (im && im[1] !== channelId) pid = im[1];
                    }
                  }

                  if (!pid || pid === channelId || seen[pid]) continue;

                  var title = reactTitle.replace(/\s+/g, ' ').trim();
                  if (!title) {
                    var titleEl = targetEl.querySelector('[class*="postTitleText_"], h3[class*="title_"], [class*="headerText_"], [class*="postTitle_"], h3');
                    title = titleEl ? (titleEl.textContent || '').replace(/\s+/g, ' ').trim() : '';
                  }
                  if (!title) {
                    var aria = (targetEl.getAttribute('aria-label') || '').trim();
                    if (aria) title = aria.split(',')[0].trim();
                  }
                  if (!title) continue;

                  var author = '';
                  var aEl = targetEl.querySelector('[class*="author_"] [class*="username_"], [class*="postAuthor_"], [class*="author_"], [class*="header_"] [class*="username_"]');
                  if (aEl && !aEl.closest('[class*="footer_"]') && aEl.textContent) {
                    author = aEl.textContent.replace(/\s+/g, ' ').trim();
                  }
                  seen[pid] = true;
                  posts.push({
                    id: pid,
                    title: title.slice(0, 140),
                    author: author.slice(0, 40),
                    url: 'https://discord.com/channels/' + guildId + '/' + pid
                  });
                }

                if (posts.length > 0) {
                  return JSON.stringify({ mode: 'forum', guildId: guildId, channelId: channelId, posts: posts });
                }

                // 2) Fallback: Standard text channel messages (newest first)
                var msgNodes = document.querySelectorAll('li[id^="chat-messages-"]');
                for (var j = msgNodes.length - 1; j >= 0 && posts.length < 28; j--) {
                  var mn = msgNodes[j];
                  if (layer && layer.contains(mn)) continue;
                  var midMatch = /chat-messages-(\d+)-(\d{17,20})/.exec(mn.id || '');
                  if (!midMatch) continue;
                  var mid = midMatch[2];
                  if (seen[mid]) continue;

                  var hasAtt = !!mn.querySelector('a[href*="/attachments/"], [class*="attachment_"], [class*="fileNameLink_"]');
                  var contentEl = mn.querySelector('div[id^="message-content-"], div[class*="markup_"]');
                  var text = contentEl ? (contentEl.innerText || contentEl.textContent || '').trim() : '';
                  var firstLine = '';
                  if (text) {
                    var lines = text.split(/\r?\n/);
                    for (var li = 0; li < lines.length; li++) {
                      var lt = lines[li].replace(/\s+/g, ' ').trim();
                      if (lt) { firstLine = lt; break; }
                    }
                  }
                  if (!firstLine && hasAtt) {
                    var fnEl = mn.querySelector('a[class*="fileNameLink_"], [class*="filename_"], a[href*="/attachments/"]');
                    if (fnEl && fnEl.textContent) firstLine = fnEl.textContent.trim();
                  }
                  if (!firstLine || (!hasAtt && firstLine.length < 18)) continue;

                  var authorName = '';
                  var cur = mn;
                  for (var step = 0; step < 5 && cur; step++) {
                    var uEl = cur.querySelector('span[class*="username_"], h3 span[class*="username_"]');
                    if (uEl && uEl.textContent && uEl.textContent.trim()) {
                      authorName = uEl.textContent.trim();
                      break;
                    }
                    cur = cur.previousElementSibling;
                  }
                  seen[mid] = true;
                  posts.push({
                    id: mid,
                    title: firstLine.slice(0, 140),
                    author: authorName.slice(0, 40),
                    url: 'https://discord.com/channels/' + guildId + '/' + channelId + '/' + mid
                  });
                }

                var mode = posts.length > 0 ? 'text' : 'loading';
                return JSON.stringify({ mode: mode, guildId: guildId, channelId: channelId, posts: posts });
              } catch (e) {
                return JSON.stringify({ mode: 'loading', channelId: '', posts: [] });
              }
            })();
        """.trimIndent()

        /**
         * Opens Discord Forum channel's Sort dropdown if it is not already sorted by「发帖时间 / Date Posted」.
         */
        private val OPEN_FORUM_SORT_MENU_JS = """
            (function() {
              try {
                var layer = document.querySelector('div[class*="chatLayerWrapper_"]');
                var btn = null;
                var cands = document.querySelectorAll('button[class*="sortDropdown_"], [class*="sortDropdown_"], button[aria-label*="排序"], button[aria-label*="Sort"], [role="button"][aria-label*="排序"], [role="button"][aria-label*="Sort"]');
                for (var i = 0; i < cands.length; i++) {
                  if (layer && layer.contains(cands[i])) continue;
                  var r = cands[i].getBoundingClientRect();
                  if (r.width > 12 && r.height > 12) { btn = cands[i]; break; }
                }
                if (!btn) {
                  var allBtns = document.querySelectorAll('button, [role="button"]');
                  for (var j = 0; j < allBtns.length; j++) {
                    if (layer && layer.contains(allBtns[j])) continue;
                    var t = (allBtns[j].textContent || '').replace(/\s+/g, ' ').trim();
                    if (/^(排序|Sort|最近活跃|Recently Active|发帖时间|发布时间|Date Posted)/i.test(t) && t.length <= 24) {
                      var br = allBtns[j].getBoundingClientRect();
                      if (br.top >= 0 && br.top < 360 && br.width > 20) { btn = allBtns[j]; break; }
                    }
                  }
                }
                if (!btn) return 'NO_BTN';
                var label = ((btn.textContent || '') + ' ' + (btn.getAttribute('aria-label') || '')).trim();
                if (/(发帖时间|发布时间|发布日期|创建时间|最新|Date Posted|Creation Time|Newest)/i.test(label) && !/(最近活跃|Recently Active)/i.test(label)) {
                  return 'ALREADY_DATE';
                }
                btn.click();
                return 'OPENED';
              } catch (e) {
                return 'ERR';
              }
            })();
        """.trimIndent()

        /**
         * Selects the「发帖时间 / Date Posted」radio item inside the open Discord Forum sort menu.
         */
        private val CLICK_FORUM_DATE_SORT_OPTION_JS = """
            (function() {
              try {
                var items = document.querySelectorAll('[role="menuitemradio"], [role="menuitem"], div[class*="menu_"] [class*="item_"], div[class*="popout_"] [role="button"]');
                for (var i = 0; i < items.length; i++) {
                  var txt = (items[i].textContent || '').replace(/\s+/g, ' ').trim();
                  if (/(发帖时间|发布时间|发布日期|创建时间|最新|Date Posted|Creation Time|Newest)/i.test(txt) && !/(最近活跃|Recently Active)/i.test(txt)) {
                    items[i].click();
                    return 'CLICKED';
                  }
                }
                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true }));
                return 'NOT_FOUND';
              } catch (e) {
                return 'ERR';
              }
            })();
        """.trimIndent()

        /**
         * Cleanly closes any lingering Discord sort dropdown / popout menu after sweeping.
         */
        private val DISMISS_FORUM_SORT_MENU_JS = """
            (function() {
              try {
                var openMenu = document.querySelector('[role="menu"], div[class*="popout_"][role="dialog"], div[class*="layer_"] [role="menuitemradio"]');
                if (!openMenu) {
                  var expBtn = document.querySelector('button[class*="sortDropdown_"][aria-expanded="true"], [aria-label*="排序"][aria-expanded="true"], [aria-label*="Sort"][aria-expanded="true"]');
                  if (expBtn) expBtn.click();
                  return 'CLEAN';
                }
                var ev = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true });
                document.dispatchEvent(ev);
                if (document.activeElement && document.activeElement.dispatchEvent) {
                  document.activeElement.dispatchEvent(ev);
                }
                var exp = document.querySelector('button[class*="sortDropdown_"][aria-expanded="true"], [aria-label*="排序"][aria-expanded="true"], [aria-label*="Sort"][aria-expanded="true"]');
                if (exp) exp.click();
                var still = document.querySelector('[role="menu"], div[class*="popout_"][role="dialog"]');
                if (still) {
                  var safeArea = document.querySelector('section[class*="title_"], main');
                  if (safeArea) safeArea.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                }
                return 'DISMISSED';
              } catch (e) {
                return 'ERR';
              }
            })();
        """.trimIndent()
    }
}

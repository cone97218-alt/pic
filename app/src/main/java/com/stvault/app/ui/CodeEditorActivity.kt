package com.stvault.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.stvault.app.R
import com.stvault.app.core.CharacterCardParser
import com.stvault.app.core.ComponentParser
import com.stvault.app.core.PresetParser
import com.stvault.app.core.ResourceLibraryRepository
import com.stvault.app.core.VaultRepository
import com.stvault.app.core.WorldBookParser
import com.stvault.app.databinding.ActivityCodeEditorBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lazy, crash-resistant editor:
 * - JSON is parsed once off the main thread and cached; visual cards only hold lightweight previews.
 * - EditText widgets are created lazily when a card is expanded (never for hundreds of fields at once).
 * - Very large single fields (scripts, giant CSS) are shown as read-only previews, never loaded into an EditText.
 * - Long lists are paged; raw source mode is refused for huge payloads.
 */
class CodeEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCodeEditorBinding
    private lateinit var vaultRepo: VaultRepository
    private lateinit var libRepo: ResourceLibraryRepository

    private var module: String = ""
    private var recordId: String = ""
    private var itemType: String = ""
    private var itemKey: String = ""
    private var itemIndex: Int = -1

    private var parsedRoot: JSONObject? = null
    private var plainText: String = ""
    private var totalChars: Int = 0

    private var dirty: Boolean = false
    private var showingRawMode: Boolean = false
    private var showingMdPreview: Boolean = false
    private var isDocComponent: Boolean = false
    private var suppressRawWatcher: Boolean = false
    private var filterJob: Job? = null

    private var matchIndices: List<Int> = emptyList()
    private var currentMatchPos: Int = 0

    private val visualCommitCallbacks = mutableListOf<() -> Unit>()
    private var lastFocusedMultiEdit: EditText? = null
    private var activeMdEdit: EditText? = null
    private var newlyAddedKey: String? = null
    private var customPreviewAction: (() -> Unit)? = null
    private var visualSectionsBuilt: Boolean = false
    private var mdSplitLevel: Int = 0
    private var mdSplitRelLabel: String = ""
    private val mdSplitSections = mutableListOf<MarkdownEditorSupport.MdSection>()
    private var mdSplitExpandedIdx: Int = 0
    private var mdSplitPendingScrollIdx: Int = -1
    private val mdSplitCardViews = mutableMapOf<Int, View>()
    private var previewRenderJob: Job? = null
    private var cachedPreviewBlocks: List<MarkdownEditorSupport.PreviewBlock> = emptyList()
    private var cachedPreviewTextHash: Int = 0
    private var cachedPreviewTextLen: Int = -1
    private var renderedPreviewBlockCount: Int = 0
    private var previewRenderGen: Int = 0

    private class LazyField(
        val hint: String,
        val get: () -> String,
        val set: (String) -> Unit,
        val single: Boolean = false,
        val mono: Boolean = false,
        val minLines: Int = 5
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCodeEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        vaultRepo = VaultRepository.getInstance(this)
        libRepo = ResourceLibraryRepository.getInstance(this)

        module = intent.getStringExtra(EXTRA_MODULE).orEmpty()
        recordId = intent.getStringExtra(EXTRA_ID).orEmpty()
        itemType = intent.getStringExtra(EXTRA_ITEM_TYPE).orEmpty()
        itemKey = intent.getStringExtra(EXTRA_ITEM_KEY).orEmpty()
        itemIndex = intent.getIntExtra(EXTRA_ITEM_INDEX, -1)
        binding.tvEditorTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "编辑" }

        if (itemType.isNotEmpty()) {
            binding.btnEditorModeToggle.visibility = View.GONE
            binding.btnEditorFormat.visibility = View.GONE
            binding.btnEditorReassign.visibility = View.GONE
            binding.btnEditorAdd.visibility = View.GONE
            if (itemType != ITEM_THEME_CSS) {
                binding.btnEditorPreview.visibility = View.VISIBLE
            }
        } else {
            binding.btnEditorReassign.setOnClickListener { showReassignModuleSheet() }
            binding.btnEditorAdd.setOnClickListener { onMetaAddClicked() }
        }

        binding.btnEditorOutline.setOnClickListener { openMdOutlineSheet() }
        binding.btnEditorClose.setOnClickListener { confirmExit() }
        binding.btnEditorPreview.setOnClickListener {
            val custom = customPreviewAction
            if (custom != null) custom() else toggleMdPreviewMode()
        }
        binding.btnEditorModeToggle.setOnClickListener { toggleVisualRawMode() }
        binding.btnEditorSearchToggle.setOnClickListener {
            if (showingMdPreview) toggleMdPreviewMode()
            val show = binding.layoutEditorFind.visibility != View.VISIBLE
            binding.layoutEditorFind.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                updateFindBarMode()
                binding.etEditorFind.requestFocus()
                if (isTextSearchMode()) recomputeMatches(jump = false)
            } else {
                binding.layoutEditorReplace.visibility = View.GONE
                binding.btnToggleReplace.setTextColor(col(R.color.text_muted))
            }
        }
        binding.btnToggleReplace.setOnClickListener {
            val show = binding.layoutEditorReplace.visibility != View.VISIBLE
            binding.layoutEditorReplace.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleReplace.setTextColor(col(if (show) R.color.accent else R.color.text_muted))
            if (show) binding.etEditorReplace.requestFocus()
        }
        binding.etEditorFind.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) binding.layoutMdToolbar.visibility = View.GONE
        }
        binding.etEditorReplace.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) binding.layoutMdToolbar.visibility = View.GONE
        }
        binding.btnReplaceOne.setOnClickListener { replaceCurrentMatch() }
        binding.btnReplaceAll.setOnClickListener { replaceAllMatches() }
        binding.btnEditorFormat.setOnClickListener { formatCode() }
        binding.btnEditorSave.setOnClickListener { saveCode() }
        setupMdToolbar()

        binding.btnEditorScrollTop.setOnClickListener {
            if (showingMdPreview) {
                binding.scrollMdPreview.smoothScrollTo(0, 0)
            } else if (showingRawMode) {
                binding.scrollRawEditor.smoothScrollTo(0, 0)
                scrollEditTextToTop(binding.etCodeContent)
            } else {
                val targetEt = findActiveMultiEditText()
                if (targetEt != null && (itemType.isNotEmpty() || targetEt.canScrollVertically(-1))) {
                    scrollEditTextToTop(targetEt)
                }
                binding.scrollVisualEditor.smoothScrollTo(0, 0)
            }
        }
        binding.btnEditorScrollBottom.setOnClickListener {
            if (showingMdPreview) {
                binding.scrollMdPreview.post { binding.scrollMdPreview.fullScroll(ScrollView.FOCUS_DOWN) }
            } else if (showingRawMode) {
                binding.scrollRawEditor.post { binding.scrollRawEditor.fullScroll(ScrollView.FOCUS_DOWN) }
                scrollEditTextToBottom(binding.etCodeContent)
            } else {
                val targetEt = findActiveMultiEditText()
                if (targetEt != null && (itemType.isNotEmpty() || targetEt.canScrollVertically(1))) {
                    scrollEditTextToBottom(targetEt)
                }
                binding.scrollVisualEditor.post { binding.scrollVisualEditor.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        binding.etEditorFind.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                filterJob?.cancel()
                if (isTextSearchMode()) {
                    filterJob = lifecycleScope.launch {
                        delay(180)
                        recomputeMatches(jump = false)
                    }
                } else {
                    val q = s?.toString()?.trim().orEmpty()
                    filterJob = lifecycleScope.launch {
                        delay(350)
                        flushVisualEdits()
                        buildVisualSections(q)
                    }
                }
            }
        })
        binding.etEditorFind.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                if (isTextSearchMode()) {
                    recomputeMatches(jump = true)
                }
                true
            } else false
        }
        binding.btnFindPrev.setOnClickListener { if (isTextSearchMode()) jumpMatch(-1) }
        binding.btnFindNext.setOnClickListener { if (isTextSearchMode()) jumpMatch(1) }

        binding.etCodeContent.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressRawWatcher) return
                dirty = true
            }
        })

        binding.tvEditorMeta.text = "正在读取..."
        loadCode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingMdPreview) {
            toggleMdPreviewMode()
            return
        }
        confirmExit()
    }

    private fun confirmExit() {
        if (!dirty) {
            finish()
            return
        }
        VaultSheets.confirm(
            ctx = this,
            title = "放弃未保存的修改？",
            message = "当前有尚未保存的修改，退出将丢失。",
            confirmText = "放弃修改",
            cancelText = "继续编辑",
            destructive = true
        ) { finish() }
    }

    // ==================== LOAD (off main thread, parse once) ====================

    private fun readRawText(): String? {
        return when (module) {
            MODULE_THEME -> vaultRepo.readSourceRawText(recordId).second
            MODULE_CHARACTER -> {
                val rec = libRepo.getCharacterById(recordId) ?: return null
                val f = libRepo.getCharacterFile(rec)
                if (!f.exists()) return null
                if (rec.isPng) CharacterCardParser.extractJsonFromPng(f.readBytes()) else f.readText(Charsets.UTF_8)
            }
            MODULE_WORLDBOOK -> {
                val rec = libRepo.getWorldBookById(recordId) ?: return null
                val f = libRepo.getWorldBookFile(rec)
                if (f.exists()) f.readText(Charsets.UTF_8) else null
            }
            MODULE_PRESET -> {
                val rec = libRepo.getPresetById(recordId) ?: return null
                val f = libRepo.getPresetFile(rec)
                if (f.exists()) f.readText(Charsets.UTF_8) else null
            }
            MODULE_COMPONENT -> {
                val rec = libRepo.getComponentById(recordId) ?: return null
                libRepo.readComponentText(rec)
            }
            else -> null
        }
    }

    private fun loadCode() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val raw = readRawText() ?: return@withContext null
                    val t = raw.trim()
                    val root = if (t.startsWith("{")) {
                        try { JSONObject(t) } catch (_: Exception) { null }
                    } else null
                    val docComp = if (module == MODULE_COMPONENT) {
                        val rec = libRepo.getComponentById(recordId)
                        rec != null && (rec.type == "doc" ||
                            rec.fileName.endsWith(".md", ignoreCase = true) ||
                            rec.fileName.endsWith(".txt", ignoreCase = true))
                    } else false
                    Pair(Triple(raw, root, raw.length), docComp)
                } catch (_: Throwable) {
                    null
                }
            }
            if (result == null) {
                toast("读取失败")
                finish()
                return@launch
            }
            plainText = result.first.first
            parsedRoot = result.first.second
            totalChars = result.first.third
            isDocComponent = result.second
            if (parsedRoot != null) plainText = ""
            dirty = false
            if (isDocComponent && parsedRoot == null) {
                binding.btnEditorPreview.visibility = View.VISIBLE
                binding.btnEditorModeToggle.visibility = View.GONE
            }
            val canMdPreview = customPreviewAction == null &&
                ((isDocComponent && parsedRoot == null) || (itemType.isNotEmpty() && itemType != ITEM_THEME_CSS))
            val defaultPreview = canMdPreview &&
                getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE).getBoolean("md_default_preview", false)
            if (defaultPreview && isDocComponent && parsedRoot == null) {
                // Lazy-skip building huge EditText on open so 140k+ notes jump straight into preview instantly
                visualSectionsBuilt = false
                updateMetaBar()
                toggleMdPreviewMode(preserveScroll = false)
            } else {
                buildVisualSections("")
                visualSectionsBuilt = true
                updateMetaBar()
                if (defaultPreview) {
                    toggleMdPreviewMode(preserveScroll = false)
                }
            }
        }
    }

    private fun serializeCurrent(): String {
        val root = parsedRoot
        return if (root != null) root.toString(2) else plainText
    }

    // ==================== MODE TOGGLE & MD TOOLBAR ====================

    private fun findFirstMultiEditInVisual(): EditText? {
        fun search(v: View): EditText? {
            if (v is EditText && !v.isSingleLine) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    search(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        return search(binding.containerVisualSections)
    }

    private fun updateFindBarMode() {
        val textMode = isTextSearchMode()
        binding.etEditorFind.hint = if (textMode) "查找内容..." else "筛选条目名称或内容..."
        val vis = if (textMode) View.VISIBLE else View.GONE
        binding.tvFindCount.visibility = vis
        binding.btnFindPrev.visibility = vis
        binding.btnFindNext.visibility = vis
        binding.btnToggleReplace.visibility = vis
        if (!textMode) {
            binding.layoutEditorReplace.visibility = View.GONE
            binding.btnToggleReplace.setTextColor(col(R.color.text_muted))
        }
    }

    private fun readScrollRatio(sv: android.widget.ScrollView): Float {
        val child = sv.getChildAt(0) ?: return 0f
        val maxScroll = (child.height - sv.height).coerceAtLeast(0)
        if (maxScroll <= 0) return 0f
        return (sv.scrollY.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
    }

    private fun applyScrollRatio(sv: android.widget.ScrollView, ratio: Float) {
        if (ratio <= 0f) {
            sv.post { sv.scrollTo(0, 0) }
            return
        }
        sv.post {
            val child = sv.getChildAt(0) ?: return@post
            val maxScroll = (child.height - sv.height).coerceAtLeast(0)
            val targetY = (maxScroll * ratio).toInt().coerceIn(0, maxScroll)
            sv.scrollTo(0, targetY)
        }
    }

    private fun renderPreviewAsync(markdown: String, scrollRatio: Float) {
        val hash = markdown.hashCode()
        val len = markdown.length
        if (len == cachedPreviewTextLen && hash == cachedPreviewTextHash && renderedPreviewBlockCount > 0 && binding.containerMdPreview.childCount > 0) {
            // Instant 0ms cache hit when content didn't change
            if (scrollRatio > 0f && renderedPreviewBlockCount < cachedPreviewBlocks.size) {
                val targetBlock = (cachedPreviewBlocks.size * scrollRatio).toInt().coerceIn(0, cachedPreviewBlocks.size)
                ensurePreviewRenderedUpTo((targetBlock + 12).coerceAtMost(cachedPreviewBlocks.size))
            }
            applyScrollRatio(binding.scrollMdPreview, scrollRatio)
            return
        }

        previewRenderJob?.cancel()
        val myGen = ++previewRenderGen
        renderedPreviewBlockCount = 0
        cachedPreviewBlocks = emptyList()
        binding.containerMdPreview.removeAllViews()
        binding.containerMdPreview.addView(TextView(this).apply {
            text = "正在排版预览..."
            setTextColor(col(R.color.text_muted))
            textSize = 13f
            setPadding(0, dp(16), 0, dp(16))
        })

        previewRenderJob = lifecycleScope.launch {
            val blocks = withContext(Dispatchers.Default) {
                MarkdownEditorSupport.parsePreviewBlocks(markdown)
            }
            if (isFinishing || isDestroyed || myGen != previewRenderGen || !showingMdPreview) return@launch
            cachedPreviewBlocks = blocks
            cachedPreviewTextHash = hash
            cachedPreviewTextLen = len
            renderedPreviewBlockCount = 0
            binding.containerMdPreview.removeAllViews()

            val minInit = 20.coerceAtMost(blocks.size)
            val initialCount = if (scrollRatio > 0.05f) {
                ((blocks.size * scrollRatio).toInt() + 14).coerceIn(minInit, blocks.size)
            } else {
                minInit
            }
            MarkdownEditorSupport.appendPreviewBlocks(
                this@CodeEditorActivity,
                binding.containerMdPreview,
                blocks,
                0,
                initialCount
            )
            renderedPreviewBlockCount = initialCount
            applyScrollRatio(binding.scrollMdPreview, scrollRatio)

            if (renderedPreviewBlockCount < blocks.size) {
                scheduleNextPreviewChunk(myGen)
            }
        }
    }

    private fun scheduleNextPreviewChunk(gen: Int) {
        binding.containerMdPreview.post {
            if (isFinishing || isDestroyed || gen != previewRenderGen || !showingMdPreview) return@post
            val blocks = cachedPreviewBlocks
            if (renderedPreviewBlockCount >= blocks.size) return@post
            val nextEnd = (renderedPreviewBlockCount + 24).coerceAtMost(blocks.size)
            MarkdownEditorSupport.appendPreviewBlocks(
                this,
                binding.containerMdPreview,
                blocks,
                renderedPreviewBlockCount,
                nextEnd
            )
            renderedPreviewBlockCount = nextEnd
            if (renderedPreviewBlockCount < blocks.size) {
                scheduleNextPreviewChunk(gen)
            }
        }
    }

    private fun ensurePreviewRenderedUpTo(targetCount: Int) {
        val blocks = cachedPreviewBlocks
        val safeEnd = targetCount.coerceAtMost(blocks.size)
        if (renderedPreviewBlockCount < safeEnd) {
            MarkdownEditorSupport.appendPreviewBlocks(
                this,
                binding.containerMdPreview,
                blocks,
                renderedPreviewBlockCount,
                safeEnd
            )
            renderedPreviewBlockCount = safeEnd
        }
    }

    private fun toggleMdPreviewMode(preserveScroll: Boolean = true) {
        if (!showingMdPreview) {
            val editSv = if (showingRawMode) binding.scrollRawEditor else binding.scrollVisualEditor
            val scrollRatio = if (preserveScroll && visualSectionsBuilt) readScrollRatio(editSv) else 0f
            if (visualSectionsBuilt) flushVisualEdits()
            val text = if (isDocComponent && parsedRoot == null) {
                if (showingRawMode) binding.etCodeContent.text?.toString() ?: plainText else plainText
            } else {
                val targetEt = activeMdEdit ?: findActiveMultiEditText() ?: findFirstMultiEditInVisual()
                targetEt?.text?.toString() ?: plainText
            }
            hideKeyboard()
            binding.layoutMdToolbar.visibility = View.GONE
            binding.layoutEditorFind.visibility = View.GONE
            binding.layoutEditorReplace.visibility = View.GONE
            binding.btnToggleReplace.setTextColor(col(R.color.text_muted))
            showingMdPreview = true
            binding.scrollVisualEditor.visibility = View.GONE
            binding.scrollRawEditor.visibility = View.GONE
            binding.scrollMdPreview.visibility = View.VISIBLE
            binding.btnEditorPreview.text = "编辑"
            updateMetaBar()
            renderPreviewAsync(text, scrollRatio)
        } else {
            val scrollRatio = if (preserveScroll) readScrollRatio(binding.scrollMdPreview) else 0f
            showingMdPreview = false
            previewRenderGen++
            previewRenderJob?.cancel()
            binding.scrollMdPreview.visibility = View.GONE
            val targetSv = if (showingRawMode) binding.scrollRawEditor else binding.scrollVisualEditor
            if (!showingRawMode && !visualSectionsBuilt) {
                buildVisualSections("")
                visualSectionsBuilt = true
            }
            targetSv.visibility = View.VISIBLE
            if (!showingRawMode) {
                val restoreEt = activeMdEdit ?: findFirstMultiEditInVisual()
                if (restoreEt != null && (itemType.isNotEmpty() || isDocComponent)) {
                    activeMdEdit = restoreEt
                    binding.layoutMdToolbar.visibility = View.VISIBLE
                    updateMdToolbarHistoryState()
                }
            }
            applyScrollRatio(targetSv, scrollRatio)
            binding.btnEditorPreview.text = "预览"
            updateMetaBar()
        }
    }

    private fun setupMdToolbar() {
        binding.btnMdUndo.setOnClickListener { v ->
            val et = activeMdEdit ?: return@setOnClickListener
            if (!et.hasFocus()) et.requestFocus()
            if (MarkdownEditorSupport.getController(et)?.history?.undo() == true) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            updateMdToolbarHistoryState()
        }
        binding.btnMdRedo.setOnClickListener { v ->
            val et = activeMdEdit ?: return@setOnClickListener
            if (!et.hasFocus()) et.requestFocus()
            if (MarkdownEditorSupport.getController(et)?.history?.redo() == true) {
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            updateMdToolbarHistoryState()
        }
        binding.btnMdHideKb.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            hideKeyboard()
            currentFocus?.clearFocus()
            binding.layoutMdToolbar.visibility = View.GONE
        }

        data class MdBtn(
            val label: String,
            val bold: Boolean = false,
            val italic: Boolean = false,
            val strike: Boolean = false,
            val mono: Boolean = false,
            val minWidthDp: Int = 36,
            val action: (EditText) -> Unit
        )

        val buttons = listOf(
            MdBtn("H", bold = true) { MarkdownEditorSupport.toggleHeading(it) },
            MdBtn("B", bold = true) { MarkdownEditorSupport.wrapSelection(it, "**") },
            MdBtn("I", italic = true) { MarkdownEditorSupport.wrapSelection(it, "*") },
            MdBtn("S", strike = true) { MarkdownEditorSupport.wrapSelection(it, "~~") },
            MdBtn("•", bold = true) { MarkdownEditorSupport.toggleLinePrefix(it, "- ") },
            MdBtn("1.") { MarkdownEditorSupport.toggleLinePrefix(it, "", numbered = true) },
            MdBtn("☑") { MarkdownEditorSupport.toggleLinePrefix(it, "- [ ] ") },
            MdBtn(">", bold = true) { MarkdownEditorSupport.toggleLinePrefix(it, "> ") },
            MdBtn("`", mono = true) { MarkdownEditorSupport.insertCode(it) },
            MdBtn("```", mono = true, minWidthDp = 42) { MarkdownEditorSupport.insertCodeBlock(it) },
            MdBtn("—") { MarkdownEditorSupport.insertHorizontalRule(it) },
            MdBtn("⇥") { MarkdownEditorSupport.indentLines(it, increase = true) },
            MdBtn("⇤") { MarkdownEditorSupport.indentLines(it, increase = false) },
            MdBtn("<>", mono = true) { MarkdownEditorSupport.insertXmlTag(it) },
            MdBtn("{{char}}", mono = true, minWidthDp = 64) { MarkdownEditorSupport.insertText(it, "{{char}}") },
            MdBtn("{{user}}", mono = true, minWidthDp = 64) { MarkdownEditorSupport.insertText(it, "{{user}}") },
            MdBtn("←") { MarkdownEditorSupport.moveCursor(it, -1) },
            MdBtn("→") { MarkdownEditorSupport.moveCursor(it, 1) }
        )

        val box = binding.containerMdActions
        box.removeAllViews()
        for (btn in buttons) {
            val tv = TextView(this).apply {
                text = btn.label
                setTextColor(col(R.color.text_primary))
                textSize = if (btn.mono && btn.label.length > 3) 11.5f else 14f
                gravity = Gravity.CENTER
                minWidth = dp(btn.minWidthDp)
                setPadding(dp(7), 0, dp(7), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
                ).apply { marginEnd = dp(2) }
                if (btn.mono) {
                    typeface = Typeface.MONOSPACE
                } else {
                    val style = when {
                        btn.bold && btn.italic -> Typeface.BOLD_ITALIC
                        btn.bold -> Typeface.BOLD
                        btn.italic -> Typeface.ITALIC
                        else -> Typeface.NORMAL
                    }
                    setTypeface(null, style)
                }
                if (btn.strike) {
                    paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                }
                val outValue = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
                setBackgroundResource(outValue.resourceId)
                isClickable = true
                isFocusable = false
                setOnClickListener { v ->
                    val et = activeMdEdit ?: return@setOnClickListener
                    if (!et.hasFocus()) et.requestFocus()
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    btn.action(et)
                    updateMdToolbarHistoryState()
                }
            }
            box.addView(tv)
        }
    }

    private fun setActiveMdEdit(et: EditText?) {
        activeMdEdit = et
        val show = et != null && !showingRawMode && !showingMdPreview && et.isAttachedToWindow
        binding.layoutMdToolbar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) updateMdToolbarHistoryState()
    }

    private fun updateMdToolbarHistoryState() {
        val hist = MarkdownEditorSupport.getController(activeMdEdit)?.history
        val canUndo = hist?.canUndo() == true
        val canRedo = hist?.canRedo() == true
        binding.btnMdUndo.alpha = if (canUndo) 1f else 0.30f
        binding.btnMdRedo.alpha = if (canRedo) 1f else 0.30f
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val v = currentFocus ?: window.decorView
        imm.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun toggleVisualRawMode() {
        if (showingMdPreview) toggleMdPreviewMode()
        if (!showingRawMode) {
            flushVisualEdits()
            if (totalChars > RAW_LIMIT) {
                toast("内容过大，源码模式已停用，请使用分段编辑")
                return
            }
            binding.tvEditorMeta.text = "正在生成源码..."
            lifecycleScope.launch {
                val text = withContext(Dispatchers.IO) { serializeCurrent() }
                showingRawMode = true
                setActiveMdEdit(null)
                suppressRawWatcher = true
                binding.etCodeContent.setText(text)
                suppressRawWatcher = false
                binding.scrollVisualEditor.visibility = View.GONE
                binding.scrollRawEditor.visibility = View.VISIBLE
                binding.btnEditorModeToggle.text = "分段"
                binding.btnEditorFormat.visibility = View.VISIBLE
                updateFindBarMode()
                if (binding.layoutEditorFind.visibility == View.VISIBLE) recomputeMatches(jump = false)
                updateMetaBar()
            }
        } else {
            val text = binding.etCodeContent.text?.toString().orEmpty()
            lifecycleScope.launch {
                val parsed = withContext(Dispatchers.IO) {
                    val t = text.trim()
                    if (t.startsWith("{")) {
                        try { JSONObject(t) } catch (_: Exception) { null }
                    } else null
                }
                val t = text.trim()
                if (t.startsWith("{") && parsed == null) {
                    toast("JSON 语法有误，请修正后再切回分段")
                    return@launch
                }
                parsedRoot = parsed
                plainText = if (parsed == null) text else ""
                totalChars = text.length
                showingRawMode = false
                binding.scrollRawEditor.visibility = View.GONE
                binding.scrollVisualEditor.visibility = View.VISIBLE
                binding.btnEditorModeToggle.text = "源码"
                binding.btnEditorFormat.visibility = View.GONE
                updateFindBarMode()
                buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                updateMetaBar()
            }
        }
    }

    private fun flushVisualEdits() {
        if (showingRawMode) return
        for (cb in visualCommitCallbacks) {
            try { cb() } catch (_: Exception) {}
        }
    }

    private fun updateMetaBar() {
        val modLabel = when (module) {
            MODULE_THEME -> "美化"
            MODULE_CHARACTER -> "角色卡"
            MODULE_WORLDBOOK -> "世界书"
            MODULE_PRESET -> "预设"
            MODULE_COMPONENT -> "组件"
            else -> "编辑"
        }
        val size = if (totalChars >= 10_000) "${totalChars / 1000}K 字符" else "$totalChars 字符"
        val mode = when {
            showingMdPreview -> "预览"
            showingRawMode -> "源码"
            isDocComponent -> "文档"
            else -> "分段"
        }
        binding.tvEditorMeta.text = "$modLabel · $mode · $size · ${if (dirty) "未保存" else "已同步"}"
        val root = parsedRoot
        val canAdd = !showingRawMode && !showingMdPreview && itemType.isEmpty() && root != null && (
            module == MODULE_PRESET ||
                module == MODULE_WORLDBOOK ||
                (module == MODULE_CHARACTER && (root.optJSONObject("data") ?: root).optJSONObject("character_book") != null)
            )
        binding.btnEditorAdd.visibility = if (canAdd) View.VISIBLE else View.GONE
        val canOutline = customPreviewAction == null && (
            isDocComponent ||
                (itemType.isNotEmpty() && itemType != ITEM_THEME_CSS) ||
                showingMdPreview
            )
        binding.btnEditorOutline.visibility = if (canOutline) View.VISIBLE else View.GONE
        if (canOutline) {
            binding.btnEditorOutline.text = if (mdSplitLevel > 0 && !showingRawMode && !showingMdPreview) {
                "目录·${mdSplitRelLabel.ifBlank { "分段" }}"
            } else {
                "目录"
            }
        }
    }

    private fun onMetaAddClicked() {
        val root = parsedRoot ?: return
        when (module) {
            MODULE_PRESET -> promptAddPresetPrompt(root)
            MODULE_WORLDBOOK -> promptAddWorldBookEntry(root)
            MODULE_CHARACTER -> {
                val book = (root.optJSONObject("data") ?: root).optJSONObject("character_book") ?: return
                promptAddWorldBookEntry(book)
            }
        }
    }

    // ==================== VISUAL BUILDERS ====================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun col(res: Int): Int = ContextCompat.getColor(this, res)

    private fun buildVisualSections(q0: String) {
        visualCommitCallbacks.clear()
        val box = binding.containerVisualSections
        box.removeAllViews()
        val q = q0.lowercase()
        val root = parsedRoot
        try {
            if (itemType.isNotEmpty()) {
                buildSingleItemVisual(box, root)
                return
            }
            when (module) {
                MODULE_THEME -> if (root != null) buildThemeVisual(box, root, q) else buildPlainVisual(box, "CSS 样式代码")
                MODULE_CHARACTER -> if (root != null) buildCharacterVisual(box, root, q) else buildPlainVisual(box, "角色卡内容")
                MODULE_PRESET -> if (root != null) buildPresetVisual(box, root, q) else buildPlainVisual(box, "预设内容")
                MODULE_WORLDBOOK -> if (root != null) buildWorldEntries(box, root, q, null) else buildPlainVisual(box, "世界书内容")
                MODULE_COMPONENT -> buildComponentVisual(box, root)
                else -> buildPlainVisual(box, "内容")
            }
        } catch (_: Throwable) {
            box.removeAllViews()
            if (root != null) buildPlainRawNotice(box) else buildPlainVisual(box, "内容")
        }
    }

    private fun buildSingleItemVisual(box: LinearLayout, root: JSONObject?) {
        when (itemType) {
            ITEM_CHAR_FIELD -> {
                if (root == null) { buildPlainVisual(box, binding.tvEditorTitle.text.toString()); return }
                val target = root.optJSONObject("data") ?: root
                val key = itemKey
                val label = binding.tvEditorTitle.text?.toString().orEmpty().ifBlank { key }
                val isSingle = key == "name"
                addEntryCard(
                    box, label, "${target.optString(key, root.optString(key, "")).length} 字", null,
                    listOf(LazyField(
                        label,
                        { target.optString(key, root.optString(key, "")) },
                        { v -> target.put(key, v); if (root !== target && root.has(key)) root.put(key, v) },
                        single = isSingle,
                        minLines = if (isSingle) 1 else 18
                    )),
                    expanded = true
                )
            }
            ITEM_CHAR_ALT_GREETING -> {
                if (root == null) { buildPlainVisual(box, "备用开场白"); return }
                val target = root.optJSONObject("data") ?: root
                val alt = target.optJSONArray("alternate_greetings")
                if (alt == null || itemIndex !in 0 until alt.length()) {
                    buildPlainRawNotice(box); return
                }
                val idx = itemIndex
                addEntryCard(
                    box, "备用开场白 #${idx + 1}", "${alt.optString(idx, "").length} 字", null,
                    listOf(LazyField("开场白", { alt.optString(idx, "") }, { alt.put(idx, it) }, minLines = 18)),
                    expanded = true
                )
            }
            ITEM_CHAR_WB_ENTRY, ITEM_WB_ENTRY -> {
                if (root == null) { buildPlainVisual(box, "条目"); return }
                val container = if (itemType == ITEM_CHAR_WB_ENTRY) {
                    (root.optJSONObject("data") ?: root).optJSONObject("character_book")
                } else root
                val entry = container?.let { findWorldEntryObj(it, itemIndex, itemKey) }
                if (entry == null) {
                    buildPlainRawNotice(box); return
                }
                val title = entry.optString("comment", entry.optString("name", "")).ifBlank { "条目" }
                addEntryCard(
                    box, title, "${entry.optString("content", "").length} 字", null,
                    listOf(
                        LazyField("名称", { entry.optString("comment", entry.optString("name", "")) }, {
                            if (entry.has("comment") || !entry.has("name")) entry.put("comment", it.trim()) else entry.put("name", it.trim())
                        }, single = true),
                        LazyField("关键词", {
                            val a = entry.optJSONArray("key") ?: entry.optJSONArray("keys")
                            buildString {
                                if (a != null) for (k in 0 until a.length()) {
                                    if (isNotEmpty()) append(", ")
                                    append(a.optString(k, ""))
                                }
                            }
                        }, { s ->
                            val parts = s.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                            entry.put(if (entry.has("keys") && !entry.has("key")) "keys" else "key", JSONArray(parts))
                        }, single = true),
                        LazyField("正文", { entry.optString("content", "") }, { entry.put("content", it) }, minLines = 16)
                    ),
                    expanded = true,
                    propBarBuilder = { bar, setDot ->
                        populateWorldEntryChips(bar, container, entry, allowDelete = false, onDotChanged = setDot)
                    }
                )
            }
            ITEM_PRESET_PROMPT -> {
                val arr = root?.optJSONArray("prompts")
                if (arr == null) { buildPlainRawNotice(box); return }
                var found: JSONObject? = null
                if (itemKey.isNotEmpty()) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("identifier", "") == itemKey) { found = o; break }
                    }
                }
                if (found == null && itemIndex in 0 until arr.length()) {
                    found = arr.optJSONObject(itemIndex)
                }
                val p = found ?: run { buildPlainRawNotice(box); return }
                val pName = p.optString("name", p.optString("identifier", "提示词"))
                addEntryCard(
                    box, pName, "${p.optString("role", "system")} · ${p.optString("content", "").length} 字", null,
                    listOf(
                        LazyField("名称", { p.optString("name", "") }, { p.put("name", it.trim()) }, single = true),
                        LazyField("正文", { p.optString("content", "") }, { p.put("content", it) }, minLines = 18)
                    ),
                    expanded = true,
                    propBarBuilder = { bar, setDot ->
                        populatePresetPromptChips(bar, root, p, orderPos = -1, totalOrdered = 0, allowManage = false, onDotChanged = setDot)
                    }
                )
            }
            ITEM_THEME_CSS -> {
                if (root == null) {
                    buildPlainVisual(box, "自定义 CSS")
                } else {
                    val css = root.optString("custom_css", "")
                    addEntryCard(
                        box, "自定义 CSS", "${css.length} 字", null,
                        listOf(LazyField("CSS", { root.optString("custom_css", "") }, { root.put("custom_css", it) }, mono = true, minLines = 20)),
                        expanded = true
                    )
                }
            }
            else -> buildPlainVisual(box, "内容")
        }
    }

    private fun findWorldEntryObj(container: JSONObject, uid: Int, fallbackTitle: String): JSONObject? {
        val list = mutableListOf<JSONObject>()
        container.optJSONObject("entries")?.let { o ->
            val it = o.keys()
            while (it.hasNext()) o.optJSONObject(it.next())?.let { e -> list.add(e) }
        } ?: container.optJSONArray("entries")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { e -> list.add(e) }
        }
        if (uid >= 0) {
            list.firstOrNull { it.optInt("uid", it.optInt("id", -1)) == uid }?.let { return it }
        }
        if (fallbackTitle.isNotEmpty()) {
            list.firstOrNull {
                it.optString("comment", it.optString("name", "")) == fallbackTitle
            }?.let { return it }
        }
        return if (uid in list.indices) list[uid] else null
    }

    private fun buildPlainVisual(box: LinearLayout, title: String, isMarkdown: Boolean = false) {
        mdSplitCardViews.clear()
        if (isMarkdown && mdSplitLevel > 0) {
            val split = MarkdownEditorSupport.splitByHeadingLevel(plainText, mdSplitLevel)
            mdSplitSections.clear()
            mdSplitSections.addAll(split)
            if (mdSplitSections.size <= 1) {
                mdSplitLevel = 0
                mdSplitRelLabel = ""
            } else {
                val distinctSecLevels = mdSplitSections.map { it.level }.filter { it > 0 }.distinct().sorted()
                val secRelMap = distinctSecLevels.withIndex().associate { (idx, raw) -> raw to (idx + 1) }
                val expandIdx = mdSplitExpandedIdx.coerceIn(0, mdSplitSections.lastIndex)
                for (i in mdSplitSections.indices) {
                    val sec = mdSplitSections[i]
                    val badge = if (sec.level > 0) {
                        MarkdownEditorSupport.relativeLevelLabel(secRelMap[sec.level] ?: 1)
                    } else "前言"
                    val beforeCount = box.childCount
                    addEntryCard(
                        box,
                        sec.title,
                        "$badge · ${sec.content.length} 字",
                        null,
                        listOf(
                            LazyField(
                                "",
                                { mdSplitSections.getOrNull(i)?.content ?: "" },
                                { next ->
                                    if (i in mdSplitSections.indices) {
                                        mdSplitSections[i].content = next
                                        plainText = mdSplitSections.joinToString("") { it.content }
                                        totalChars = plainText.length
                                    }
                                },
                                mono = false,
                                minLines = 12
                            )
                        ),
                        expanded = (i == expandIdx),
                        preview = sec.content.replace(Regex("^#+\\s*"), "")
                    )
                    if (box.childCount > beforeCount) {
                        mdSplitCardViews[i] = box.getChildAt(box.childCount - 1)
                    }
                }
                val scrollIdx = mdSplitPendingScrollIdx
                if (scrollIdx >= 0) {
                    mdSplitPendingScrollIdx = -1
                    mdSplitCardViews[scrollIdx]?.let { card ->
                        binding.scrollVisualEditor.post {
                            binding.scrollVisualEditor.smoothScrollTo(0, (card.top - dp(8)).coerceAtLeast(0))
                        }
                    }
                }
                return
            }
        }
        addEntryCard(
            box, title, "${plainText.length} 字", null,
            listOf(LazyField("", { plainText }, { plainText = it }, mono = !isMarkdown, minLines = if (isMarkdown) 20 else 16)),
            expanded = true
        )
    }

    private fun getCurrentOutlineText(): Pair<String, EditText?> {
        if (showingMdPreview) {
            val txt = if (isDocComponent && parsedRoot == null) plainText
            else (activeMdEdit ?: findFirstMultiEditInVisual())?.text?.toString() ?: plainText
            return txt to null
        }
        if (showingRawMode) {
            return (binding.etCodeContent.text?.toString() ?: plainText) to binding.etCodeContent
        }
        if (isDocComponent && parsedRoot == null && mdSplitLevel > 0) {
            flushVisualEdits()
            return plainText to null
        }
        val targetEt = activeMdEdit ?: findActiveMultiEditText() ?: findFirstMultiEditInVisual()
        return (targetEt?.text?.toString() ?: plainText) to targetEt
    }

    private fun openMdOutlineSheet() {
        val (text, targetEt) = getCurrentOutlineText()
        val headings = MarkdownEditorSupport.extractHeadings(text)
        val canSplit = isDocComponent && parsedRoot == null && !showingRawMode && !showingMdPreview

        if (headings.isEmpty()) {
            if (mdSplitLevel > 0 && canSplit) {
                mdSplitLevel = 0
                buildVisualSections("")
                updateMetaBar()
            }
            toast("当前文档暂无 # 标题（可用工具栏 H 插入）")
            return
        }

        val distinctLevels = headings.map { it.level }.distinct().sorted()
        val relLevelMap = distinctLevels.withIndex().associate { (idx, rawLv) -> rawLv to (idx + 1) }
        val items = headings.map { h ->
            val relLv = relLevelMap[h.level] ?: 1
            val indent = if (relLv <= 1) "" else "${"  ".repeat(relLv - 1)}· "
            val secChars = (h.endOffset - h.startOffset).coerceAtLeast(0)
            val charLabel = if (secChars >= 1000) String.format("%.1fK 字", secChars / 1000f) else "$secChars 字"
            val lvTag = if (distinctLevels.size > 1) "${MarkdownEditorSupport.relativeLevelLabel(relLv)} · " else ""
            PickerItem(
                id = h.index.toString(),
                title = "$indent${h.title}",
                subtitle = "${lvTag}第 ${h.lineNumber} 行 · 约 $charLabel"
            )
        }
        val byIndex = headings.associateBy { it.index.toString() }
        val chips = mutableListOf<Pair<String, (PickerItem) -> Boolean>>("全部 (${headings.size})" to { true })
        if (distinctLevels.size > 1) {
            for (rawLv in distinctLevels) {
                val relLv = relLevelMap[rawLv] ?: 1
                val cnt = headings.count { it.level == rawLv }
                val label = "${MarkdownEditorSupport.relativeLevelLabel(relLv)} ($cnt)"
                chips.add(label to { item -> byIndex[item.id]?.level == rawLv })
            }
        }

        val headerAct: Pair<String, () -> Unit>? = if (canSplit) {
            if (mdSplitLevel > 0) {
                "恢复全文" to {
                    flushVisualEdits()
                    mdSplitLevel = 0
                    mdSplitRelLabel = ""
                    mdSplitExpandedIdx = 0
                    buildVisualSections("")
                    updateMetaBar()
                    toast("已恢复全文编辑")
                }
            } else {
                "按标题分段" to { showSplitByHeadingSheet(headings, distinctLevels, relLevelMap) }
            }
        } else null

        VaultSheets.searchablePicker(
            ctx = this,
            title = "文档目录 (${headings.size})",
            items = items,
            searchHint = "搜索标题...",
            headerAction = headerAct,
            filterChips = chips
        ) { picked ->
            val h = byIndex[picked.id] ?: return@searchablePicker
            jumpToMdHeading(h, targetEt)
        }
    }

    private fun showSplitByHeadingSheet(
        headings: List<MarkdownEditorSupport.MdHeading>,
        distinctLevels: List<Int>,
        relLevelMap: Map<Int, Int>
    ) {
        val actions = distinctLevels.map { rawLv ->
            val relLv = relLevelMap[rawLv] ?: 1
            val relLabel = MarkdownEditorSupport.relativeLevelLabel(relLv)
            val cnt = headings.count { it.level <= rawLv }
            SheetAction("按${relLabel}标题分段", "将长文档拆为 $cnt 个可折叠章节卡片逐段编辑") {
                flushVisualEdits()
                mdSplitLevel = rawLv
                mdSplitRelLabel = relLabel
                mdSplitExpandedIdx = 0
                mdSplitPendingScrollIdx = 0
                buildVisualSections("")
                updateMetaBar()
                toast("已按${relLabel}标题分段（共 ${mdSplitSections.size} 段）")
            }
        }
        VaultSheets.actionList(
            ctx = this,
            title = "按几级标题分割文档",
            actions = actions
        )
    }

    private fun jumpToMdHeading(h: MarkdownEditorSupport.MdHeading, targetEt: EditText?) {
        if (showingMdPreview) {
            val tag = "md_heading_${h.index}"
            var v = binding.containerMdPreview.findViewWithTag<View>(tag)
            if (v == null && cachedPreviewBlocks.isNotEmpty()) {
                val blockIdx = cachedPreviewBlocks.indexOfFirst {
                    it is MarkdownEditorSupport.PreviewBlock.Heading && it.headingIndex == h.index
                }
                if (blockIdx >= 0) {
                    ensurePreviewRenderedUpTo((blockIdx + 12).coerceAtMost(cachedPreviewBlocks.size))
                    v = binding.containerMdPreview.findViewWithTag<View>(tag)
                }
            }
            val targetView = v
            if (targetView != null) {
                binding.scrollMdPreview.post {
                    binding.scrollMdPreview.smoothScrollTo(0, (targetView.top - dp(12)).coerceAtLeast(0))
                }
            }
            return
        }
        if (isDocComponent && parsedRoot == null && !showingRawMode && mdSplitLevel > 0) {
            var cursor = 0
            var foundIdx = 0
            for (i in mdSplitSections.indices) {
                val end = cursor + mdSplitSections[i].content.length
                if (h.startOffset in cursor until end) {
                    foundIdx = i
                    break
                }
                cursor = end
            }
            flushVisualEdits()
            mdSplitExpandedIdx = foundIdx
            mdSplitPendingScrollIdx = foundIdx
            buildVisualSections("")
            return
        }
        val et = targetEt ?: return
        val maxLen = et.text?.length ?: 0
        val pos = h.startOffset.coerceIn(0, maxLen)
        et.requestFocus()
        et.setSelection(pos)
        scrollMatchIntoView(et, pos)
    }

    /** Theme: CSS first (unescaped), colours collapsed below. */
    private fun buildThemeVisual(box: LinearLayout, root: JSONObject, q: String) {
        addEntryCard(
            box, "美化名称", null, null,
            listOf(LazyField("名称", { root.optString("name", "") }, { root.put("name", it.trim()) }, single = true)),
            expanded = true
        )
        val css = root.optString("custom_css", "")
        addEntryCard(
            box, "自定义 CSS", "${css.length} 字", null,
            listOf(LazyField("CSS", { root.optString("custom_css", "") }, { root.put("custom_css", it) }, mono = true, minLines = 14)),
            expanded = css.length in 1..MAX_EAGER_CHARS,
            preview = css
        )

        val keys = listOf(
            "main_text_color" to "主文字颜色", "italics_text_color" to "斜体颜色",
            "quote_text_color" to "引号颜色", "underline_text_color" to "下划线颜色",
            "blur_tint_color" to "毛玻璃底色", "chat_tint_color" to "聊天区底色",
            "user_mes_blur_tint_color" to "用户气泡色", "bot_mes_blur_tint_color" to "角色气泡色",
            "border_color" to "边框颜色", "shadow_color" to "阴影颜色",
            "blur_strength" to "模糊强度", "font_scale" to "字体缩放", "chat_width" to "聊天宽度"
        )
        val items = mutableListOf<() -> Unit>()
        for ((key, label) in keys) {
            if (!root.has(key)) continue
            val v = root.opt(key)?.toString().orEmpty()
            if (q.isNotEmpty() && !label.contains(q) && !v.lowercase().contains(q)) continue
            items.add {
                addEntryCard(
                    box, label, v.take(24), null,
                    listOf(LazyField(key, { root.opt(key)?.toString().orEmpty() }, { s ->
                        val orig = root.opt(key)
                        if (orig is Number) {
                            val n = s.trim().toDoubleOrNull()
                            if (n != null) { if (s.contains('.')) root.put(key, n) else root.put(key, n.toInt()) }
                        } else root.put(key, s.trim())
                    }, single = true, mono = true))
                )
            }
        }
        addPaged(box, items)
    }

    private fun buildCharacterVisual(box: LinearLayout, root: JSONObject, q: String) {
        val target = root.optJSONObject("data") ?: root
        fun f(key: String, hint: String, single: Boolean = false) = LazyField(
            hint,
            { target.optString(key, root.optString(key, "")) },
            { v -> target.put(key, v); if (root !== target && root.has(key)) root.put(key, v) },
            single = single, minLines = if (single) 1 else 6
        )
        fun matches(label: String, v: String) =
            q.isEmpty() || label.lowercase().contains(q) || v.lowercase().contains(q)

        val name = target.optString("name", root.optString("name", ""))
        addEntryCard(box, "角色名称", null, null, listOf(f("name", "名称", true)), expanded = true)

        val firstMes = target.optString("first_mes", "")
        if (matches("默认开场白", firstMes)) {
            addEntryCard(box, "默认开场白", "${firstMes.length} 字", null, listOf(f("first_mes", "开场白")),
                expanded = firstMes.length in 1..MAX_EAGER_CHARS, preview = firstMes)
        }

        val alt = target.optJSONArray("alternate_greetings")
        if (alt != null && alt.length() > 0) {
            addSectionTitle(box, "备用开场白 (${alt.length()})")
            val items = mutableListOf<() -> Unit>()
            for (i in 0 until alt.length()) {
                val g = alt.optString(i, "")
                if (!matches("备用开场白", g)) continue
                items.add {
                    addEntryCard(box, "备用开场白 #${i + 1}", "${g.length} 字", null,
                        listOf(LazyField("开场白", { alt.optString(i, "") }, { alt.put(i, it) })), preview = g)
                }
            }
            addPaged(box, items)
        }

        val book = target.optJSONObject("character_book")
        if (book != null) {
            val n = (book.optJSONArray("entries")?.length() ?: book.optJSONObject("entries")?.length() ?: 0)
            if (n > 0 || q.isEmpty()) {
                addSectionTitle(box, "内置世界书 ($n)")
                buildWorldEntries(box, book, q, null)
            }
        }

        addSectionTitle(box, "其他设定")
        listOf(
            Triple("description", "角色设定", 0), Triple("personality", "性格摘要", 0),
            Triple("scenario", "情景设定", 0), Triple("system_prompt", "系统提示词", 0),
            Triple("mes_example", "对话示例", 0), Triple("creator_notes", "作者备注", 0)
        ).forEach { (k, label, _) ->
            val v = target.optString(k, root.optString(k, ""))
            if (v.isEmpty() && q.isNotEmpty()) return@forEach
            if (!matches(label, v)) return@forEach
            addEntryCard(box, label, "${v.length} 字", null, listOf(f(k, label)), preview = v)
        }
        if (name.isEmpty()) updateMetaBar()
    }

    private fun getPrimaryPromptOrderArray(root: JSONObject): JSONArray? {
        val groups = root.optJSONArray("prompt_order") ?: return null
        if (groups.length() == 0) return null
        // Prefer character_id == 100001 (SillyTavern default global order), else last non-empty order
        var fallback: JSONArray? = null
        for (i in 0 until groups.length()) {
            val g = groups.optJSONObject(i) ?: continue
            val ord = g.optJSONArray("order") ?: continue
            if (g.optInt("character_id", -1) == 100001) return ord
            if (fallback == null || ord.length() > fallback.length()) fallback = ord
        }
        return fallback
    }

    private fun isPromptLinked(root: JSONObject, identifier: String): Boolean {
        val ord = getPrimaryPromptOrderArray(root) ?: return true
        for (i in 0 until ord.length()) {
            if (ord.optJSONObject(i)?.optString("identifier", "") == identifier) return true
        }
        return false
    }

    private fun isPromptEnabled(root: JSONObject, p: JSONObject): Boolean {
        val id = p.optString("identifier", "")
        val ord = getPrimaryPromptOrderArray(root)
        if (ord != null && id.isNotEmpty()) {
            for (i in 0 until ord.length()) {
                val o = ord.optJSONObject(i) ?: continue
                if (o.optString("identifier", "") == id && o.has("enabled")) {
                    return o.optBoolean("enabled", true)
                }
            }
        }
        return p.optBoolean("enabled", true)
    }

    private fun setPromptEnabled(root: JSONObject, p: JSONObject, enabled: Boolean) {
        p.put("enabled", enabled)
        val id = p.optString("identifier", "")
        val groups = root.optJSONArray("prompt_order")
        if (groups != null && id.isNotEmpty()) {
            for (i in 0 until groups.length()) {
                val ord = groups.optJSONObject(i)?.optJSONArray("order") ?: continue
                for (j in 0 until ord.length()) {
                    val o = ord.optJSONObject(j) ?: continue
                    if (o.optString("identifier", "") == id) o.put("enabled", enabled)
                }
            }
        }
    }

    private fun setPromptLinked(root: JSONObject, p: JSONObject, linked: Boolean) {
        val id = p.optString("identifier", "")
        if (id.isEmpty()) return
        val groups = root.optJSONArray("prompt_order") ?: JSONArray().also {
            val g = JSONObject().put("character_id", 100001).put("order", JSONArray())
            it.put(g)
            root.put("prompt_order", it)
        }
        for (i in 0 until groups.length()) {
            val grp = groups.optJSONObject(i) ?: continue
            val ord = grp.optJSONArray("order") ?: continue
            if (linked) {
                var exists = false
                for (j in 0 until ord.length()) {
                    if (ord.optJSONObject(j)?.optString("identifier", "") == id) {
                        exists = true; break
                    }
                }
                if (!exists) {
                    ord.put(JSONObject().put("identifier", id).put("enabled", p.optBoolean("enabled", true)))
                }
            } else {
                val kept = JSONArray()
                for (j in 0 until ord.length()) {
                    val o = ord.optJSONObject(j) ?: continue
                    if (o.optString("identifier", "") != id) kept.put(o)
                }
                grp.put("order", kept)
            }
        }
    }

    private fun movePromptToPosition(root: JSONObject, identifier: String, targetOneBased: Int) {
        val groups = root.optJSONArray("prompt_order") ?: return
        for (i in 0 until groups.length()) {
            val grp = groups.optJSONObject(i) ?: continue
            val ord = grp.optJSONArray("order") ?: continue
            val list = mutableListOf<JSONObject>()
            var foundIdx = -1
            for (j in 0 until ord.length()) {
                val o = ord.optJSONObject(j) ?: continue
                if (o.optString("identifier", "") == identifier && foundIdx < 0) foundIdx = list.size
                list.add(o)
            }
            if (foundIdx < 0) continue
            val item = list.removeAt(foundIdx)
            val dst = (targetOneBased - 1).coerceIn(0, list.size)
            list.add(dst, item)
            val next = JSONArray()
            list.forEach { next.put(it) }
            grp.put("order", next)
        }
    }

    private fun deletePresetPrompt(root: JSONObject, identifier: String) {
        val arr = root.optJSONArray("prompts") ?: return
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("identifier", "") != identifier) kept.put(o)
        }
        root.put("prompts", kept)
        val groups = root.optJSONArray("prompt_order")
        if (groups != null) {
            for (i in 0 until groups.length()) {
                val grp = groups.optJSONObject(i) ?: continue
                val ord = grp.optJSONArray("order") ?: continue
                val keptOrd = JSONArray()
                for (j in 0 until ord.length()) {
                    val o = ord.optJSONObject(j) ?: continue
                    if (o.optString("identifier", "") != identifier) keptOrd.put(o)
                }
                grp.put("order", keptOrd)
            }
        }
    }

    private fun buildPresetVisual(box: LinearLayout, root: JSONObject, q: String) {
        val arr = root.optJSONArray("prompts")
        if (arr == null || arr.length() == 0) {
            box.addView(TextView(this).apply {
                text = "暂无提示词，点右上角「+ 新增」创建"
                setTextColor(col(R.color.text_muted))
                textSize = 12.5f
                setPadding(dp(4), dp(10), dp(4), dp(10))
            })
            return
        }
        val byId = LinkedHashMap<String, JSONObject>()
        val rawList = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val id = p.optString("identifier", "")
            if (id.isNotEmpty()) byId[id] = p
            rawList.add(p)
        }

        // Order linked prompts by prompt_order, then unlinked prompts
        data class PromptRow(val obj: JSONObject, val orderPos: Int)
        val rows = mutableListOf<PromptRow>()
        val ord = getPrimaryPromptOrderArray(root)
        val seenIds = HashSet<String>()
        var totalOrdered = 0
        if (ord != null && ord.length() > 0) {
            for (i in 0 until ord.length()) {
                val id = ord.optJSONObject(i)?.optString("identifier", "").orEmpty()
                val p = byId[id] ?: continue
                if (seenIds.add(id)) {
                    totalOrdered++
                    rows.add(PromptRow(p, totalOrdered))
                }
            }
            for (p in rawList) {
                val id = p.optString("identifier", "")
                if (id.isEmpty() || seenIds.add(id)) {
                    rows.add(PromptRow(p, -1))
                }
            }
        } else {
            rawList.forEachIndexed { idx, p -> rows.add(PromptRow(p, idx + 1)) }
            totalOrdered = rawList.size
        }

        if (newlyAddedKey != null) {
            val idx = rows.indexOfFirst { it.obj.optString("identifier", "") == newlyAddedKey }
            if (idx > 0) {
                val item = rows.removeAt(idx)
                rows.add(0, item)
            }
        }

        val items = mutableListOf<() -> Unit>()
        for (row in rows) {
            val p = row.obj
            val id = p.optString("identifier", "")
            val isMarker = p.optBoolean("marker", false)
            val pName = p.optString("name", id.ifBlank { "提示词" })
            val content = p.optString("content", "")
            if (q.isNotEmpty() && !pName.lowercase().contains(q) && !content.lowercase().contains(q)) continue
            val enabled = isPromptEnabled(root, p)
            val isNew = newlyAddedKey != null && id == newlyAddedKey
            val posPrefix = if (row.orderPos > 0) "#${row.orderPos}" else "未连接"
            val sub = buildString {
                append("$posPrefix · ${p.optString("role", "system")}")
                if (p.optInt("injection_position", 0) == 1) append(" · @D${p.optInt("injection_depth", 4)}")
                if (!isMarker) append(" · ${content.length} 字") else append(" · 占位")
            }
            val fields = if (isMarker) {
                emptyList()
            } else {
                listOf(
                    LazyField("名称", { p.optString("name", "") }, { p.put("name", it.trim()) }, single = true),
                    LazyField("正文", { p.optString("content", "") }, { p.put("content", it) }, minLines = 6)
                )
            }
            items.add {
                addEntryCard(
                    box, pName.ifBlank { "提示词" },
                    sub,
                    if (enabled) Color.parseColor("#2F7D57") else Color.parseColor("#8E8E98"),
                    fields,
                    expanded = isNew,
                    preview = if (isMarker) null else content,
                    propBarBuilder = { bar, setDot ->
                        populatePresetPromptChips(bar, root, p, row.orderPos, totalOrdered, allowManage = true, onDotChanged = setDot)
                    }
                )
            }
        }
        addPaged(box, items)
    }

    /** Works for both a worldbook root and a character's character_book (entries as object or array). */
    private fun buildWorldEntries(box: LinearLayout, container: JSONObject, q: String, @Suppress("UNUSED_PARAMETER") unused: String?) {
        val list = mutableListOf<JSONObject>()
        container.optJSONObject("entries")?.let { o ->
            val it = o.keys()
            while (it.hasNext()) o.optJSONObject(it.next())?.let { e -> list.add(e) }
        } ?: container.optJSONArray("entries")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { e -> list.add(e) }
        }
        if (list.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "暂无条目，点右上角「+ 新增」创建"
                setTextColor(col(R.color.text_muted))
                textSize = 12.5f
                setPadding(dp(4), dp(10), dp(4), dp(10))
            })
            return
        }
        val ordered = mutableListOf<Pair<Int, JSONObject>>()
        list.forEachIndexed { idx, e ->
            val uidStr = "wb_${e.optInt("uid", e.optInt("id", idx))}"
            if (newlyAddedKey != null && uidStr == newlyAddedKey) {
                ordered.add(0, idx to e)
            } else {
                ordered.add(idx to e)
            }
        }
        val items = mutableListOf<() -> Unit>()
        for ((idx, e) in ordered) {
            val uidStr = "wb_${e.optInt("uid", e.optInt("id", idx))}"
            val comment = e.optString("comment", e.optString("name", ""))
            val keyArr = e.optJSONArray("key") ?: e.optJSONArray("keys")
            val keysJoined = buildString {
                if (keyArr != null) for (k in 0 until minOf(keyArr.length(), 8)) {
                    if (isNotEmpty()) append(", ")
                    append(keyArr.optString(k, ""))
                }
            }
            val content = e.optString("content", "")
            if (q.isNotEmpty() && !comment.lowercase().contains(q) && !keysJoined.lowercase().contains(q) &&
                !content.lowercase().contains(q)) continue
            val dot = computeWorldEntryDot(e)
            val posLabel = formatWorldPosShort(e)
            val ordNum = e.optInt("order", e.optInt("insertion_order", 100))
            val isNew = newlyAddedKey != null && uidStr == newlyAddedKey
            items.add {
                addEntryCard(
                    box, comment.ifBlank { keysJoined.ifBlank { "条目 #${idx + 1}" } },
                    buildString {
                        append("$posLabel · 顺序 $ordNum")
                        if (keysJoined.isNotEmpty()) append(" · $keysJoined")
                        append(" · ${content.length} 字")
                    },
                    dot,
                    listOf(
                        LazyField("名称", { e.optString("comment", e.optString("name", "")) }, {
                            if (e.has("comment") || !e.has("name")) e.put("comment", it.trim()) else e.put("name", it.trim())
                        }, single = true),
                        LazyField("关键词", {
                            val a = e.optJSONArray("key") ?: e.optJSONArray("keys")
                            buildString {
                                if (a != null) for (k in 0 until a.length()) {
                                    if (isNotEmpty()) append(", ")
                                    append(a.optString(k, ""))
                                }
                            }
                        }, { s ->
                            val parts = s.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }
                            e.put(if (e.has("keys") && !e.has("key")) "keys" else "key", JSONArray(parts))
                        }, single = true),
                        LazyField("正文", { e.optString("content", "") }, { e.put("content", it) }, minLines = 6)
                    ),
                    expanded = isNew,
                    preview = content,
                    propBarBuilder = { bar, setDot ->
                        populateWorldEntryChips(bar, container, e, allowDelete = true, onDotChanged = setDot)
                    }
                )
            }
        }
        addPaged(box, items)
    }

    // ==================== COMPACT PROPERTY CHIPS ====================

    private fun makePropChip(
        label: String,
        activeBg: Int? = null,
        activeText: Int? = null,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(activeText ?: col(R.color.text_muted))
            if (activeText != null) setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(activeBg ?: col(R.color.surface_2))
                setStroke(dp(1), if (activeBg != null) Color.TRANSPARENT else col(R.color.border))
                cornerRadius = dp(7).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)
            ).apply { marginEnd = dp(6) }
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun computeWorldEntryDot(e: JSONObject): Int {
        val enabled = if (e.has("disable")) !e.optBoolean("disable", false) else e.optBoolean("enabled", true)
        return when {
            !enabled -> Color.parseColor("#8E8E98")
            e.optBoolean("constant", false) -> Color.parseColor("#4A7EB5")
            else -> Color.parseColor("#2F7D57")
        }
    }

    private fun getWorldPosCode(e: JSONObject): Int {
        val raw = e.opt("position")
        return when (raw) {
            is Number -> raw.toInt()
            is String -> when (raw.lowercase()) {
                "before_char" -> 0
                "after_char" -> 1
                "before_an" -> 2
                "after_an" -> 3
                "at_depth" -> 4
                "before_em" -> 5
                "after_em" -> 6
                else -> raw.toIntOrNull() ?: 0
            }
            else -> 0
        }
    }

    private fun formatWorldPosShort(e: JSONObject): String {
        return when (getWorldPosCode(e)) {
            0 -> "角色前"
            1 -> "角色后"
            2 -> "注释前"
            3 -> "注释后"
            4 -> "@D${e.optInt("depth", 4)}"
            5 -> "示例前"
            6 -> "示例后"
            else -> "角色前"
        }
    }

    private fun setWorldPosCode(e: JSONObject, code: Int) {
        if (e.opt("position") is String && (code == 0 || code == 1)) {
            e.put("position", if (code == 0) "before_char" else "after_char")
        } else {
            e.put("position", code)
        }
    }

    private fun deleteWorldEntry(container: JSONObject, target: JSONObject) {
        val obj = container.optJSONObject("entries")
        if (obj != null) {
            val it = obj.keys()
            var keyToRemove: String? = null
            while (it.hasNext()) {
                val k = it.next()
                if (obj.optJSONObject(k) === target) {
                    keyToRemove = k; break
                }
            }
            if (keyToRemove != null) obj.remove(keyToRemove)
            return
        }
        val arr = container.optJSONArray("entries")
        if (arr != null) {
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item !== target) kept.put(item)
            }
            container.put("entries", kept)
        }
    }

    private fun populateWorldEntryChips(
        bar: LinearLayout,
        container: JSONObject,
        e: JSONObject,
        allowDelete: Boolean,
        onDotChanged: (Int) -> Unit
    ) {
        fun refresh() {
            bar.removeAllViews()
            val enabled = if (e.has("disable")) !e.optBoolean("disable", false) else e.optBoolean("enabled", true)
            val constant = e.optBoolean("constant", false)
            val posCode = getWorldPosCode(e)
            val depth = e.optInt("depth", 4)
            val order = e.optInt("order", e.optInt("insertion_order", 100))

            onDotChanged(computeWorldEntryDot(e))

            // 1. 启用 / 停用
            bar.addView(makePropChip(
                label = if (enabled) "启用" else "停用",
                activeBg = if (enabled) Color.parseColor("#1A2F7D57") else null,
                activeText = if (enabled) Color.parseColor("#2F7D57") else null
            ) {
                val next = !enabled
                e.put("disable", !next)
                if (e.has("enabled")) e.put("enabled", next)
                dirty = true; updateMetaBar(); refresh()
            })

            // 2. 蓝灯 / 绿灯
            bar.addView(makePropChip(
                label = if (constant) "蓝灯" else "绿灯",
                activeBg = if (constant) Color.parseColor("#1A4A7EB5") else Color.parseColor("#1A2F7D57"),
                activeText = if (constant) Color.parseColor("#4A7EB5") else Color.parseColor("#2F7D57")
            ) {
                e.put("constant", !constant)
                dirty = true; updateMetaBar(); refresh()
            })

            // 3. 插入位置
            val posNames = listOf("角色前", "角色后", "注释前", "注释后", "@D", "示例前", "示例后")
            bar.addView(makePropChip("${posNames.getOrElse(posCode) { "角色前" }} ▾") {
                VaultSheets.actionList(
                    this, "插入位置",
                    posNames.mapIndexed { idx, name ->
                        SheetAction(name, checked = idx == posCode) {
                            setWorldPosCode(e, idx)
                            dirty = true; updateMetaBar(); refresh()
                        }
                    }
                )
            })

            // 4. 深度（仅 @D 时显示）
            if (posCode == 4) {
                bar.addView(makePropChip("深度 $depth") {
                    VaultSheets.input(this, "插入深度", hint = "数字，默认 4", initialValue = depth.toString(), confirmText = "确定") { s ->
                        s.trim().toIntOrNull()?.coerceIn(0, 999)?.let { v ->
                            e.put("depth", v)
                            dirty = true; updateMetaBar(); refresh()
                        }
                    }
                })
            }

            // 5. 顺序权重
            bar.addView(makePropChip("顺序 $order") {
                VaultSheets.input(this, "顺序权重", hint = "数字，默认 100", initialValue = order.toString(), confirmText = "确定") { s ->
                    s.trim().toIntOrNull()?.let { v ->
                        e.put("order", v)
                        if (e.has("insertion_order")) e.put("insertion_order", v)
                        dirty = true; updateMetaBar(); refresh()
                    }
                }
            })

            // 6. 删除
            if (allowDelete) {
                bar.addView(makePropChip(
                    label = "删除",
                    activeBg = Color.parseColor("#16C83E3B"),
                    activeText = col(R.color.red)
                ) {
                    val name = e.optString("comment", e.optString("name", "")).ifBlank { "此条目" }
                    VaultSheets.confirm(this, "删除条目", "确定删除「$name」？", "删除", "取消", destructive = true) {
                        flushVisualEdits()
                        deleteWorldEntry(container, e)
                        dirty = true
                        buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                        updateMetaBar()
                    }
                })
            }
        }
        refresh()
    }

    private fun populatePresetPromptChips(
        bar: LinearLayout,
        root: JSONObject,
        p: JSONObject,
        orderPos: Int,
        totalOrdered: Int,
        allowManage: Boolean,
        onDotChanged: (Int) -> Unit
    ) {
        fun refresh() {
            bar.removeAllViews()
            val id = p.optString("identifier", "")
            val isMarker = p.optBoolean("marker", false)
            val enabled = isPromptEnabled(root, p)
            val role = p.optString("role", "system")
            val injPos = p.optInt("injection_position", 0)
            val injDepth = p.optInt("injection_depth", 4)
            val linked = isPromptLinked(root, id)

            onDotChanged(if (enabled) Color.parseColor("#2F7D57") else Color.parseColor("#8E8E98"))

            // 1. 启用 / 停用
            bar.addView(makePropChip(
                label = if (enabled) "启用" else "停用",
                activeBg = if (enabled) Color.parseColor("#1A2F7D57") else null,
                activeText = if (enabled) Color.parseColor("#2F7D57") else null
            ) {
                setPromptEnabled(root, p, !enabled)
                dirty = true; updateMetaBar(); refresh()
            })

            if (!isMarker) {
                // 2. 身份
                bar.addView(makePropChip("$role ▾") {
                    val roles = listOf("system", "user", "assistant")
                    VaultSheets.actionList(
                        this, "身份",
                        roles.map { r ->
                            SheetAction(r, checked = r == role) {
                                p.put("role", r)
                                dirty = true; updateMetaBar(); refresh()
                            }
                        }
                    )
                })

                // 3. 位置（相对 / @D）
                bar.addView(makePropChip(if (injPos == 1) "@D ▾" else "相对 ▾") {
                    VaultSheets.actionList(
                        this, "注入位置",
                        listOf(
                            SheetAction("相对位置", checked = injPos != 1) {
                                p.put("injection_position", 0)
                                dirty = true; updateMetaBar(); refresh()
                            },
                            SheetAction("对话内 @D", checked = injPos == 1) {
                                p.put("injection_position", 1)
                                dirty = true; updateMetaBar(); refresh()
                            }
                        )
                    )
                })

                if (injPos == 1) {
                    bar.addView(makePropChip("深度 $injDepth") {
                        VaultSheets.input(this, "注入深度", hint = "数字，默认 4", initialValue = injDepth.toString(), confirmText = "确定") { s ->
                            s.trim().toIntOrNull()?.coerceIn(0, 999)?.let { v ->
                                p.put("injection_depth", v)
                                dirty = true; updateMetaBar(); refresh()
                            }
                        }
                    })
                }
            }

            // 4. 连接态
            if (id.isNotEmpty()) {
                bar.addView(makePropChip(
                    label = if (linked) "已连接" else "未连接",
                    activeBg = if (linked) Color.parseColor("#1418181B") else null,
                    activeText = if (linked) col(R.color.text_primary) else null
                ) {
                    flushVisualEdits()
                    setPromptLinked(root, p, !linked)
                    dirty = true
                    if (allowManage) {
                        newlyAddedKey = null
                        buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                    } else {
                        refresh()
                    }
                    updateMetaBar()
                })
            }

            // 5. 位序（一步移至指定位置，不需反复上移下移）
            if (allowManage && linked && orderPos > 0 && totalOrdered > 1 && id.isNotEmpty()) {
                bar.addView(makePropChip("#$orderPos ▾") {
                    VaultSheets.actionList(
                        this, "调整位序（当前 #$orderPos / $totalOrdered）",
                        listOf(
                            SheetAction("移至指定位置") {
                                VaultSheets.input(this, "移至第几位", hint = "1 ~ $totalOrdered", initialValue = orderPos.toString(), confirmText = "移动") { s ->
                                    s.trim().toIntOrNull()?.let { targetPos ->
                                        flushVisualEdits()
                                        movePromptToPosition(root, id, targetPos)
                                        newlyAddedKey = null
                                        dirty = true
                                        buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                                        updateMetaBar()
                                    }
                                }
                            },
                            SheetAction("置顶 (#1)") {
                                flushVisualEdits()
                                movePromptToPosition(root, id, 1)
                                newlyAddedKey = null
                                dirty = true
                                buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                                updateMetaBar()
                            },
                            SheetAction("置底 (#$totalOrdered)") {
                                flushVisualEdits()
                                movePromptToPosition(root, id, totalOrdered)
                                newlyAddedKey = null
                                dirty = true
                                buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                                updateMetaBar()
                            }
                        )
                    )
                })
            }

            // 6. 删除
            if (allowManage && !isMarker && id.isNotEmpty()) {
                bar.addView(makePropChip(
                    label = "删除",
                    activeBg = Color.parseColor("#16C83E3B"),
                    activeText = col(R.color.red)
                ) {
                    val name = p.optString("name", id).ifBlank { "此提示词" }
                    VaultSheets.confirm(this, "删除提示词", "确定删除「$name」？", "删除", "取消", destructive = true) {
                        flushVisualEdits()
                        deletePresetPrompt(root, id)
                        newlyAddedKey = null
                        dirty = true
                        buildVisualSections(binding.etEditorFind.text?.toString()?.trim().orEmpty())
                        updateMetaBar()
                    }
                })
            }
        }
        refresh()
    }

    private fun promptAddPresetPrompt(root: JSONObject) {
        VaultSheets.input(
            ctx = this,
            title = "新增提示词",
            hint = "输入提示词标题（可留空）",
            initialValue = "",
            confirmText = "添加"
        ) { rawTitle ->
            flushVisualEdits()
            val arr = root.optJSONArray("prompts") ?: JSONArray().also { root.put("prompts", it) }
            val title = rawTitle.trim().ifBlank { "新提示词 #${arr.length() + 1}" }
            val newId = "custom_${System.currentTimeMillis()}_${(100..999).random()}"
            val obj = JSONObject().apply {
                put("identifier", newId)
                put("name", title)
                put("system_prompt", false)
                put("enabled", true)
                put("marker", false)
                put("role", "system")
                put("content", "")
                put("injection_position", 0)
                put("injection_depth", 4)
                put("forbid_overrides", false)
            }
            arr.put(obj)
            val orderGroups = root.optJSONArray("prompt_order")
            if (orderGroups != null) {
                for (i in 0 until orderGroups.length()) {
                    val grp = orderGroups.optJSONObject(i) ?: continue
                    val ord = grp.optJSONArray("order") ?: continue
                    ord.put(JSONObject().apply {
                        put("identifier", newId)
                        put("enabled", true)
                    })
                }
            }
            newlyAddedKey = newId
            dirty = true
            buildVisualSections("")
            updateMetaBar()
            binding.scrollVisualEditor.post { binding.scrollVisualEditor.smoothScrollTo(0, 0) }
            toast("已添加「$title」，请编辑后保存")
        }
    }

    private fun promptAddWorldBookEntry(container: JSONObject) {
        VaultSheets.input(
            ctx = this,
            title = "新增世界书条目",
            hint = "输入条目名称（可留空）",
            initialValue = "",
            confirmText = "添加"
        ) { rawTitle ->
            flushVisualEdits()
            val entriesObj = container.optJSONObject("entries")
            val entriesArr = container.optJSONArray("entries")
            var maxUid = -1
            if (entriesObj != null) {
                val it = entriesObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    k.toIntOrNull()?.let { if (it > maxUid) maxUid = it }
                    entriesObj.optJSONObject(k)?.let { e ->
                        val u = e.optInt("uid", e.optInt("id", -1))
                        if (u > maxUid) maxUid = u
                    }
                }
            } else if (entriesArr != null) {
                for (i in 0 until entriesArr.length()) {
                    val e = entriesArr.optJSONObject(i) ?: continue
                    val u = e.optInt("uid", e.optInt("id", i))
                    if (u > maxUid) maxUid = u
                }
            }
            val newUid = maxUid + 1
            val title = rawTitle.trim().ifBlank { "新条目 #${newUid + 1}" }

            if (entriesArr != null) {
                val entry = JSONObject().apply {
                    put("id", newUid)
                    put("uid", newUid)
                    put("keys", JSONArray())
                    put("secondary_keys", JSONArray())
                    put("comment", title)
                    put("name", title)
                    put("content", "")
                    put("constant", false)
                    put("selective", true)
                    put("insertion_order", 100)
                    put("order", 100)
                    put("enabled", true)
                    put("disable", false)
                    put("position", "before_char")
                    put("priority", 10)
                    put("extensions", JSONObject())
                }
                entriesArr.put(entry)
            } else {
                val targetObj = entriesObj ?: JSONObject().also { container.put("entries", it) }
                val entry = JSONObject().apply {
                    put("uid", newUid)
                    put("key", JSONArray())
                    put("keysecondary", JSONArray())
                    put("comment", title)
                    put("content", "")
                    put("constant", false)
                    put("selective", true)
                    put("selectiveLogic", 0)
                    put("addMemo", true)
                    put("order", 100)
                    put("position", 0)
                    put("disable", false)
                    put("excludeRecursion", false)
                    put("preventRecursion", false)
                    put("delayUntilRecursion", false)
                    put("probability", 100)
                    put("useProbability", true)
                    put("depth", 4)
                    put("group", "")
                    put("groupOverride", false)
                    put("groupWeight", 100)
                    put("automationId", "")
                    put("vectorized", false)
                    put("sticky", 0)
                    put("cooldown", 0)
                    put("delay", 0)
                }
                targetObj.put(newUid.toString(), entry)
            }

            newlyAddedKey = "wb_$newUid"
            dirty = true
            buildVisualSections("")
            updateMetaBar()
            toast("已添加「$title」，请编辑后保存")
        }
    }

    private fun buildComponentVisual(box: LinearLayout, root: JSONObject?) {
        customPreviewAction = null
        if (root != null) {
            if (root.has("findRegex") && root.has("replaceString")) {
                customPreviewAction = {
                    flushVisualEdits()
                    val title = root.optString("scriptName", binding.tvEditorTitle.text?.toString().orEmpty()).ifBlank { "正则预览" }
                    ComponentPreviewActivity.openRegex(
                        this,
                        title,
                        root.optString("findRegex", ""),
                        root.optString("replaceString", ""),
                        ""
                    )
                }
                binding.btnEditorPreview.text = "预览"
                binding.btnEditorPreview.visibility = View.VISIBLE
                addEntryCard(box, "正则名称", null, null,
                    listOf(LazyField("名称", { root.optString("scriptName", "") }, { root.put("scriptName", it.trim()) }, single = true)),
                    expanded = true)
                addEntryCard(box, "查找正则", null, null,
                    listOf(LazyField("正则", { root.optString("findRegex", "") }, { root.put("findRegex", it) }, mono = true, minLines = 3)),
                    expanded = true)
                val rep = root.optString("replaceString", "")
                addEntryCard(box, "替换内容", "${rep.length} 字", null,
                    listOf(LazyField("替换内容", { root.optString("replaceString", "") }, { root.put("replaceString", it) }, mono = true, minLines = 12)),
                    preview = rep)
                return
            }
            if (root.has("content") || root.has("script")) {
                val key = if (root.has("content")) "content" else "script"
                customPreviewAction = {
                    flushVisualEdits()
                    val title = root.optString("name", binding.tvEditorTitle.text?.toString().orEmpty()).ifBlank { "脚本预览" }
                    ComponentPreviewActivity.openHelper(this, title, root.optString(key, ""), "")
                }
                binding.btnEditorPreview.text = "预览"
                binding.btnEditorPreview.visibility = View.VISIBLE
                addEntryCard(box, "脚本名称", null, null,
                    listOf(LazyField("名称", { root.optString("name", "") }, { root.put("name", it.trim()) }, single = true)),
                    expanded = true)
                val info = root.optString("info", "")
                addEntryCard(box, "脚本备注", if (info.isNotEmpty()) "${info.length} 字" else "无", null,
                    listOf(LazyField("备注", { root.optString("info", "") }, { root.put("info", it) }, minLines = 5)),
                    preview = info)
                val code = root.optString(key, "")
                addEntryCard(box, "脚本代码", "${code.length} 字", null,
                    listOf(LazyField("代码", { root.optString(key, "") }, { root.put(key, it) }, mono = true, minLines = 15)),
                    preview = code)
                return
            }
            buildPlainRawNotice(box)
            return
        }
        if (isDocComponent) {
            buildPlainVisual(box, "文档内容", isMarkdown = true)
        } else {
            buildPlainVisual(box, "组件代码")
        }
    }

    private fun buildPlainRawNotice(box: LinearLayout) {
        box.addView(TextView(this).apply {
            text = "该内容结构较特殊，请点右上角「源码」编辑"
            setTextColor(col(R.color.text_muted))
            textSize = 12.5f
            setPadding(dp(4), dp(12), dp(4), dp(12))
        })
    }

    // ==================== LAZY CARD UI ====================

    private fun addSectionTitle(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextColor(col(R.color.text_primary))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(2), dp(10), dp(2), dp(6))
        })
    }

    /** Adds items in chunks; "show more" appends the next chunk instead of inflating thousands of views at once. */
    private fun addPaged(parent: LinearLayout, items: List<() -> Unit>) {
        var shown = 0
        lateinit var moreBtn: TextView
        fun showNext() {
            val end = minOf(shown + PAGE_SIZE, items.size)
            if (moreBtn.parent != null) parent.removeView(moreBtn)
            for (i in shown until end) items[i]()
            shown = end
            if (shown < items.size) {
                moreBtn.text = "显示更多（剩余 ${items.size - shown}）"
                parent.addView(moreBtn)
            }
        }
        moreBtn = TextView(this).apply {
            setTextColor(col(R.color.text_primary))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_pill_accent)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(4); bottomMargin = dp(10)
            }
            setOnClickListener { showNext() }
        }
        showNext()
    }

    private fun addEntryCard(
        parent: LinearLayout,
        title: String,
        subtitle: String?,
        dotColor: Int?,
        fields: List<LazyField>,
        expanded: Boolean = false,
        preview: String? = null,
        propBarBuilder: ((LinearLayout, (Int) -> Unit) -> Unit)? = null
    ) {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            radius = dp(12).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(col(R.color.surface))
            strokeWidth = dp(1)
            strokeColor = col(R.color.border)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }
        card.addView(inner)
        parent.addView(card)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dotDrawable = if (dotColor != null) {
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dotColor) }
        } else null
        if (dotDrawable != null) {
            header.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
                background = dotDrawable
            })
        }
        header.addView(TextView(this).apply {
            text = title
            setTextColor(col(R.color.text_primary))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnInPreview = TextView(this).apply {
            text = "◉"
            setTextColor(col(R.color.text_muted))
            textSize = 12f
            setBackgroundResource(R.drawable.bg_pill_accent)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) }
            visibility = View.GONE
        }
        val btnInTop = TextView(this).apply {
            text = "顶"
            setTextColor(col(R.color.text_muted))
            textSize = 11f
            setBackgroundResource(R.drawable.bg_pill_accent)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) }
            visibility = View.GONE
        }
        val btnInBottom = TextView(this).apply {
            text = "底"
            setTextColor(col(R.color.text_muted))
            textSize = 11f
            setBackgroundResource(R.drawable.bg_pill_accent)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            visibility = View.GONE
        }
        val tvToggle = TextView(this).apply {
            setTextColor(col(R.color.text_muted))
            textSize = 11f
        }
        header.addView(btnInPreview)
        header.addView(btnInTop)
        header.addView(btnInBottom)
        header.addView(tvToggle)
        inner.addView(header)

        if (!subtitle.isNullOrBlank()) {
            inner.addView(TextView(this).apply {
                text = subtitle
                setTextColor(col(R.color.text_muted))
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
        }

        val tvPreview = if (!preview.isNullOrBlank()) TextView(this).apply {
            text = preview.take(PREVIEW_CHARS).replace('\n', ' ')
            setTextColor(col(R.color.text_muted))
            textSize = 12f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }.also { inner.addView(it) } else null

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        inner.addView(body)

        val inlinePreviewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(4))
            visibility = View.GONE
        }
        inner.addView(inlinePreviewBox)
        var cardPreviewing = false

        val built = mutableListOf<Pair<LazyField, EditText>>()
        val touched = HashSet<EditText>()
        var inflated = false

        fun inflateBody() {
            if (inflated) return
            inflated = true
            if (propBarBuilder != null) {
                val hsv = android.widget.HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                val chipRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                hsv.addView(chipRow)
                body.addView(hsv)
                propBarBuilder(chipRow) { newDot -> dotDrawable?.setColor(newDot) }
            }
            for (fld in fields) {
                val value = fld.get()
                if (value.length > MAX_EDIT_CHARS) {
                    body.addView(TextView(this).apply {
                        text = "内容过大（${value.length / 1000}K 字），仅预览前 3000 字，保持原样不会改动。\n\n" + value.take(3000)
                        setTextColor(col(R.color.text_muted))
                        textSize = 12f
                        typeface = if (fld.mono) Typeface.MONOSPACE else Typeface.DEFAULT
                        setPadding(dp(2), dp(8), dp(2), dp(2))
                    })
                    continue
                }
                val isMdField = !fld.single && !fld.mono
                val et = EditText(this).apply {
                    setText(value)
                    if (fld.hint.isNotEmpty()) hint = fld.hint
                    setBackgroundResource(R.drawable.bg_input)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setTextColor(col(R.color.text_primary))
                    setHintTextColor(col(R.color.text_muted))
                    textSize = if (fld.mono) 12f else 13.5f
                    if (fld.mono) typeface = Typeface.MONOSPACE
                    if (fld.single) {
                        isSingleLine = true
                        setOnFocusChangeListener { _, hasFocus ->
                            if (hasFocus) setActiveMdEdit(null)
                        }
                    } else {
                        val isSinglePageEditor = itemType.isNotEmpty() || isDocComponent
                        isSingleLine = false
                        minLines = fld.minLines
                        if (!isSinglePageEditor) {
                            maxLines = 24
                            isVerticalScrollBarEnabled = true
                        }
                        gravity = Gravity.TOP or Gravity.START
                        setLineSpacing(dp(3).toFloat(), 1.08f)
                        setOnFocusChangeListener { _, hasFocus ->
                            if (hasFocus) {
                                lastFocusedMultiEdit = this
                                if (isMdField) setActiveMdEdit(this) else setActiveMdEdit(null)
                            }
                        }
                        setOnTouchListener { v, event ->
                            lastFocusedMultiEdit = this
                            if (isMdField) setActiveMdEdit(this)
                            if (!isSinglePageEditor && (v.canScrollVertically(1) || v.canScrollVertically(-1))) {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                                if ((event.action and android.view.MotionEvent.ACTION_MASK) == android.view.MotionEvent.ACTION_UP) {
                                    v.parent?.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            false
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                if (isMdField) {
                    MarkdownEditorSupport.attach(
                        editText = et,
                        onDirty = {
                            touched.add(et)
                            if (!dirty) {
                                dirty = true
                                updateMetaBar()
                            }
                        },
                        onHistoryChanged = {
                            if (activeMdEdit === et) updateMdToolbarHistoryState()
                        }
                    )
                } else {
                    et.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                        override fun afterTextChanged(s: Editable?) {
                            touched.add(et)
                            if (!dirty) {
                                dirty = true
                                updateMetaBar()
                            }
                        }
                    })
                }
                body.addView(et)
                built.add(fld to et)
            }
        }

        fun primaryMultiEdit(): EditText? = built.lastOrNull { !it.first.single }?.second
        fun primaryMdEdit(): EditText? = built.lastOrNull { !it.first.single && !it.first.mono }?.second
        val isSinglePageEditor = itemType.isNotEmpty() || isDocComponent
        var isExpanded = false

        btnInPreview.setOnClickListener {
            val mdEt = primaryMdEdit() ?: return@setOnClickListener
            cardPreviewing = !cardPreviewing
            if (cardPreviewing) {
                hideKeyboard()
                if (activeMdEdit === mdEt) setActiveMdEdit(null)
                MarkdownEditorSupport.renderPreview(this, inlinePreviewBox, mdEt.text?.toString().orEmpty())
                body.visibility = View.GONE
                inlinePreviewBox.visibility = View.VISIBLE
                btnInPreview.text = "✎"
                btnInPreview.setTextColor(col(R.color.accent))
            } else {
                inlinePreviewBox.visibility = View.GONE
                body.visibility = View.VISIBLE
                btnInPreview.text = "◉"
                btnInPreview.setTextColor(col(R.color.text_muted))
                setActiveMdEdit(mdEt)
            }
        }

        btnInTop.setOnClickListener {
            primaryMultiEdit()?.let { scrollEditTextToTop(it) }
        }
        btnInBottom.setOnClickListener {
            primaryMultiEdit()?.let { scrollEditTextToBottom(it) }
        }

        fun setExpanded(show: Boolean) {
            isExpanded = show
            if (show) inflateBody()
            if (!show) {
                if (cardPreviewing) {
                    cardPreviewing = false
                    inlinePreviewBox.visibility = View.GONE
                    btnInPreview.text = "◉"
                    btnInPreview.setTextColor(col(R.color.text_muted))
                }
                if (activeMdEdit != null && built.any { it.second === activeMdEdit }) {
                    setActiveMdEdit(null)
                }
            }
            body.visibility = if (show && !cardPreviewing) View.VISIBLE else View.GONE
            tvPreview?.visibility = if (show) View.GONE else View.VISIBLE
            tvToggle.text = if (isSinglePageEditor) "" else if (show) "收起 ▴" else "编辑 ▾"
            val hasMulti = show && primaryMultiEdit() != null
            val hasMd = show && primaryMdEdit() != null && binding.btnEditorPreview.visibility != View.VISIBLE
            btnInPreview.visibility = if (hasMd) View.VISIBLE else View.GONE
            btnInTop.visibility = if (hasMulti && !isSinglePageEditor) View.VISIBLE else View.GONE
            btnInBottom.visibility = if (hasMulti && !isSinglePageEditor) View.VISIBLE else View.GONE
            if (hasMulti && isSinglePageEditor) {
                lastFocusedMultiEdit = primaryMultiEdit()
                primaryMdEdit()?.let { mdEt ->
                    mdEt.post { setActiveMdEdit(mdEt) }
                }
            }
        }
        if (!isSinglePageEditor) {
            header.setOnClickListener { setExpanded(!isExpanded) }
            tvPreview?.setOnClickListener { setExpanded(true) }
        }
        setExpanded(if (isSinglePageEditor) true else expanded)

        visualCommitCallbacks.add {
            for ((fld, et) in built) {
                if (et in touched) fld.set(et.text?.toString().orEmpty())
            }
            touched.clear()
        }
    }

    // ==================== RAW HELPERS & SAVE ====================

    private fun formatCode() {
        val cur = binding.etCodeContent.text?.toString().orEmpty()
        val t = cur.trim()
        if (!t.startsWith("{") && !t.startsWith("[")) {
            toast("当前不是 JSON 格式")
            return
        }
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                try {
                    if (t.startsWith("{")) JSONObject(t).toString(2) else JSONArray(t).toString(2)
                } catch (e: Exception) { null }
            }
            if (out == null) {
                toast("JSON 语法有误")
            } else {
                binding.etCodeContent.setText(out)
                toast("已格式化")
            }
        }
    }

    private fun isTextSearchMode(): Boolean {
        return showingRawMode || itemType.isNotEmpty() || isDocComponent || parsedRoot == null
    }

    private fun getSearchTargetEditText(): EditText? {
        if (showingRawMode) return binding.etCodeContent
        return activeMdEdit?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: findActiveMultiEditText()
            ?: findFirstMultiEditInVisual()
    }

    private fun recomputeMatches(jump: Boolean = false) {
        val query = binding.etEditorFind.text?.toString().orEmpty()
        val target = getSearchTargetEditText()
        val text = target?.text?.toString().orEmpty()
        if (query.isEmpty() || text.isEmpty()) {
            matchIndices = emptyList()
            currentMatchPos = 0
            binding.tvFindCount.text = "0/0"
            return
        }
        val list = mutableListOf<Int>()
        var idx = text.indexOf(query, 0, ignoreCase = true)
        while (idx >= 0 && list.size < 500) {
            list.add(idx)
            idx = text.indexOf(query, idx + query.length.coerceAtLeast(1), ignoreCase = true)
        }
        matchIndices = list
        if (list.isEmpty()) {
            currentMatchPos = 0
            binding.tvFindCount.text = "0/0"
            return
        }
        currentMatchPos = currentMatchPos.coerceIn(0, list.lastIndex)
        binding.tvFindCount.text = "${currentMatchPos + 1}/${list.size}"
        if (jump) focusMatch(currentMatchPos)
    }

    private fun jumpMatch(delta: Int) {
        if (matchIndices.isEmpty()) {
            recomputeMatches(jump = true)
            return
        }
        focusMatch((currentMatchPos + delta + matchIndices.size) % matchIndices.size)
    }

    private fun scrollMatchIntoView(target: EditText, offset: Int) {
        target.post {
            val layout = target.layout ?: return@post
            val safeOffset = offset.coerceIn(0, target.text?.length ?: 0)
            val line = layout.getLineForOffset(safeOffset)
            val lineY = layout.getLineTop(line)
            val sv = if (showingRawMode) binding.scrollRawEditor else binding.scrollVisualEditor
            val loc = IntArray(2)
            val svLoc = IntArray(2)
            target.getLocationInWindow(loc)
            sv.getLocationInWindow(svLoc)
            val relativeTop = (loc[1] - svLoc[1]) + sv.scrollY + target.totalPaddingTop + lineY
            sv.smoothScrollTo(0, (relativeTop - dp(80)).coerceAtLeast(0))
        }
    }

    private fun focusMatch(pos: Int) {
        val target = getSearchTargetEditText() ?: return
        if (matchIndices.isEmpty()) return
        currentMatchPos = pos.coerceIn(0, matchIndices.lastIndex)
        val start = matchIndices[currentMatchPos]
        val len = binding.etEditorFind.text?.length ?: 0
        binding.tvFindCount.text = "${currentMatchPos + 1}/${matchIndices.size}"
        target.requestFocus()
        val maxLen = target.text?.length ?: 0
        target.setSelection(start.coerceIn(0, maxLen), (start + len).coerceIn(0, maxLen))
        scrollMatchIntoView(target, start)
    }

    private fun replaceCurrentMatch() {
        val target = getSearchTargetEditText() ?: return
        val query = binding.etEditorFind.text?.toString().orEmpty()
        if (query.isEmpty()) return
        if (matchIndices.isEmpty()) recomputeMatches(jump = false)
        if (matchIndices.isEmpty()) {
            toast("未找到匹配项")
            return
        }
        val replacement = binding.etEditorReplace.text?.toString().orEmpty()
        val ed = target.text ?: return
        val pos = currentMatchPos.coerceIn(0, matchIndices.lastIndex)
        val start = matchIndices[pos]
        val end = (start + query.length).coerceAtMost(ed.length)
        if (start < 0 || start >= end) return
        MarkdownEditorSupport.getController(target)?.history?.forceCheckpoint()
        ed.replace(start, end, replacement)
        recomputeMatches(jump = false)
        if (matchIndices.isNotEmpty()) {
            scrollMatchIntoView(target, matchIndices[currentMatchPos])
        }
    }

    private fun replaceAllMatches() {
        val target = getSearchTargetEditText() ?: return
        val query = binding.etEditorFind.text?.toString().orEmpty()
        if (query.isEmpty()) return
        val replacement = binding.etEditorReplace.text?.toString().orEmpty()
        val ed = target.text ?: return
        val src = ed.toString()
        var count = 0
        val sb = StringBuilder(src.length)
        var cursor = 0
        while (true) {
            val found = src.indexOf(query, cursor, ignoreCase = true)
            if (found < 0) {
                sb.append(src, cursor, src.length)
                break
            }
            sb.append(src, cursor, found)
            sb.append(replacement)
            cursor = found + query.length
            count++
        }
        if (count == 0) {
            toast("未找到匹配项")
            return
        }
        MarkdownEditorSupport.getController(target)?.history?.forceCheckpoint()
        ed.replace(0, ed.length, sb.toString())
        toast("已替换 $count 处")
        recomputeMatches()
    }

    private fun saveCode() {
        val rawText: String? = if (showingRawMode) binding.etCodeContent.text?.toString().orEmpty() else null
        if (!showingRawMode) flushVisualEdits()
        binding.btnEditorSave.isEnabled = false

        lifecycleScope.launch {
            val (ok, msg, saved) = withContext(Dispatchers.IO) {
                try {
                    val newCode = rawText ?: serializeCurrent()
                    if (newCode.isBlank()) return@withContext Triple(false, "内容不能为空", null as String?)
                    val t = newCode.trim()
                    val needsJson = module == MODULE_CHARACTER || module == MODULE_WORLDBOOK ||
                        module == MODULE_PRESET || (module == MODULE_THEME && t.startsWith("{"))
                    if (needsJson) {
                        try {
                            if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
                        } catch (e: Exception) {
                            return@withContext Triple(false, "JSON 语法有误：${e.message}", null)
                        }
                    }
                    val res: Pair<Boolean, String> = when (module) {
                        MODULE_THEME -> vaultRepo.overwriteSourceContent(recordId, newCode).let { it to "保存美化失败" }
                        MODULE_CHARACTER ->
                            if (!CharacterCardParser.isCharacterCardJson(newCode)) false to "缺少角色卡必要字段"
                            else libRepo.updateCharacterRawJson(recordId, newCode) to "保存角色卡失败"
                        MODULE_WORLDBOOK ->
                            if (!WorldBookParser.isWorldBookJson(newCode)) false to "缺少世界书 entries"
                            else libRepo.updateWorldBookRawJson(recordId, newCode) to "保存世界书失败"
                        MODULE_PRESET ->
                            if (!PresetParser.isPresetJson(newCode)) false to "缺少预设 prompts"
                            else libRepo.updatePresetRawJson(recordId, newCode) to "保存预设失败"
                        MODULE_COMPONENT -> {
                            val rec = libRepo.getComponentById(recordId)
                            if (rec == null) false to "找不到组件"
                            else if (ComponentParser.parse(newCode, rec.fileName) == null) false to "组件代码格式无效"
                            else libRepo.updateComponentRawText(recordId, newCode) to "保存组件失败"
                        }
                        else -> false to "未知模块"
                    }
                    Triple(res.first, if (res.first) "" else res.second, if (res.first) newCode else null)
                } catch (e: Throwable) {
                    Triple(false, e.message ?: "保存异常", null as String?)
                }
            }
            binding.btnEditorSave.isEnabled = true
            if (ok) {
                if (saved != null) totalChars = saved.length
                dirty = false
                updateMetaBar()
                com.stvault.app.core.AppLogManager.record(
                    this@CodeEditorActivity,
                    com.stvault.app.core.AppLogManager.CAT_LIBRARY,
                    "编辑",
                    binding.tvEditorTitle.text?.toString().orEmpty().ifBlank { "编辑内容" },
                    detail = if (itemType.isNotEmpty()) "单条目编辑已保存" else "整文件编辑已保存（$totalChars 字）",
                    source = "代码编辑"
                )
                toast("已保存")
                setResult(RESULT_OK)
            } else {
                toast(msg)
            }
        }
    }

    private fun findActiveMultiEditText(): EditText? {
        val focused = currentFocus as? EditText
        if (focused != null && focused !== binding.etEditorFind && focused !== binding.etEditorReplace && focused.isAttachedToWindow) {
            return focused
        }
        val last = lastFocusedMultiEdit
        if (last != null && last.isAttachedToWindow && last.isShown) {
            return last
        }
        return null
    }

    private fun scrollEditTextToTop(et: EditText) {
        et.post {
            try {
                et.setSelection(0)
            } catch (_: Exception) {
            }
            et.scrollTo(0, 0)
        }
    }

    private fun scrollEditTextToBottom(et: EditText) {
        et.post {
            val len = et.text?.length ?: 0
            try {
                et.setSelection(len)
            } catch (_: Exception) {
            }
            val layout = et.layout
            if (layout != null) {
                val contentHeight = layout.height + et.totalPaddingTop + et.totalPaddingBottom
                val maxScroll = (contentHeight - et.height).coerceAtLeast(0)
                et.scrollTo(0, maxScroll)
            }
        }
    }

    private fun showReassignModuleSheet() {
        val allTargets = listOf(
            Triple(MODULE_PRESET, "预设", "转为提示词 / 参数预设"),
            Triple(MODULE_WORLDBOOK, "世界书", "转为世界书条目集"),
            Triple(MODULE_CHARACTER, "角色卡", "转为 JSON 角色卡"),
            Triple(MODULE_THEME, "美化", "转为界面美化主题"),
            Triple(MODULE_COMPONENT, "组件", "转为正则 / 脚本 / 笔记组件")
        ).filter { it.first != module }

        val actions = allTargets.map { (targetMod, label, sub) ->
            SheetAction("移至「$label」", sub) {
                VaultSheets.confirm(
                    ctx = this,
                    title = "移至「$label」模块？",
                    message = "将使用当前文件内容重新导入「$label」，导入成功后自动移除当前误分条目。",
                    confirmText = "确认移动"
                ) {
                    performReassignModule(targetMod, label)
                }
            }
        }
        VaultSheets.actionList(
            ctx = this,
            title = "重新归类到其他模块",
            actions = actions
        )
    }

    private fun performReassignModule(targetModule: String, targetLabel: String) {
        binding.btnEditorReassign.isEnabled = false
        lifecycleScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                try {
                    val rawOriginal = if (dirty) {
                        if (showingRawMode) binding.etCodeContent.text?.toString().orEmpty() else serializeCurrent()
                    } else {
                        readRawText().orEmpty()
                    }
                    val cleaned = rawOriginal.trimStart('\uFEFF')
                    if (cleaned.isBlank()) {
                        return@withContext false to "文件内容为空，无法移动"
                    }
                    val baseFileName = resolveCurrentFileName()
                    val (imported, isDup) = when (targetModule) {
                        MODULE_PRESET -> {
                            val fn = if (baseFileName.endsWith(".json", true)) baseFileName else "$baseFileName.json"
                            val (rec, dup) = libRepo.importPresetFromText(cleaned, fn)
                            (rec != null || dup) to dup
                        }
                        MODULE_WORLDBOOK -> {
                            val fn = if (baseFileName.endsWith(".json", true)) baseFileName else "$baseFileName.json"
                            val (rec, dup, _) = libRepo.importWorldBookFromText(cleaned, fn)
                            (rec != null || dup) to dup
                        }
                        MODULE_CHARACTER -> {
                            val fn = if (baseFileName.endsWith(".json", true)) baseFileName else "$baseFileName.json"
                            val (rec, dup, _) = libRepo.importCharacterFromBytes(cleaned.toByteArray(Charsets.UTF_8), fn, "reassign")
                            (rec != null || dup) to dup
                        }
                        MODULE_THEME -> {
                            val res = vaultRepo.importRawThemeText(cleaned, baseFileName, "手动改归类")
                            (res != null) to (res?.second == true)
                        }
                        MODULE_COMPONENT -> {
                            val (rec, dup, _) = libRepo.importComponentFromText(cleaned, baseFileName)
                            (rec != null || dup) to dup
                        }
                        else -> false to false
                    }
                    if (!imported) {
                        return@withContext false to "该文件格式不符合「$targetLabel」要求，未做改动"
                    }
                    // Safe delete old misclassified record only after target import succeeded
                    when (module) {
                        MODULE_THEME -> vaultRepo.deleteSource(recordId)
                        MODULE_CHARACTER -> libRepo.deleteCharacter(recordId)
                        MODULE_WORLDBOOK -> libRepo.deleteWorldBook(recordId)
                        MODULE_PRESET -> libRepo.deletePreset(recordId)
                        MODULE_COMPONENT -> libRepo.deleteComponent(recordId)
                    }
                    val doneMsg = if (isDup) {
                        "「$targetLabel」中已存在相同文件，已移除当前误分条目"
                    } else {
                        "已成功移至「$targetLabel」模块"
                    }
                    true to doneMsg
                } catch (e: Exception) {
                    false to "移动失败：${e.message}"
                }
            }
            binding.btnEditorReassign.isEnabled = true
            toast(msg)
            if (ok) {
                dirty = false
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun resolveCurrentFileName(): String {
        val raw = when (module) {
            MODULE_THEME -> vaultRepo.getSourceById(recordId)?.let { it.fileName.ifBlank { it.name } }
            MODULE_CHARACTER -> libRepo.getCharacterById(recordId)?.let { it.fileName.ifBlank { it.name } }
            MODULE_WORLDBOOK -> libRepo.getWorldBookById(recordId)?.let { it.fileName.ifBlank { it.name } }
            MODULE_PRESET -> libRepo.getPresetById(recordId)?.let { it.fileName.ifBlank { it.name } }
            MODULE_COMPONENT -> libRepo.getComponentById(recordId)?.let { it.fileName.ifBlank { it.name } }
            else -> null
        }.orEmpty().trim()
        return raw.ifBlank { binding.tvEditorTitle.text?.toString()?.trim().orEmpty().ifBlank { "resource.json" } }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_MODULE = "module"
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ITEM_TYPE = "item_type"
        const val EXTRA_ITEM_KEY = "item_key"
        const val EXTRA_ITEM_INDEX = "item_index"

        const val MODULE_THEME = "theme"
        const val MODULE_CHARACTER = "character"
        const val MODULE_WORLDBOOK = "worldbook"
        const val MODULE_PRESET = "preset"
        const val MODULE_COMPONENT = "component"

        const val ITEM_CHAR_FIELD = "char_field"
        const val ITEM_CHAR_ALT_GREETING = "char_alt_greeting"
        const val ITEM_CHAR_WB_ENTRY = "char_wb_entry"
        const val ITEM_WB_ENTRY = "wb_entry"
        const val ITEM_PRESET_PROMPT = "preset_prompt"
        const val ITEM_THEME_CSS = "theme_css"

        private const val PAGE_SIZE = 30
        private const val PREVIEW_CHARS = 140
        private const val MAX_EAGER_CHARS = 6_000     // auto-expand only small fields
        private const val MAX_EDIT_CHARS = 150_000    // above this a field is preview-only
        private const val RAW_LIMIT = 400_000         // raw source mode disabled beyond this

        fun createIntent(ctx: Context, module: String, id: String, title: String): Intent {
            return Intent(ctx, CodeEditorActivity::class.java).apply {
                putExtra(EXTRA_MODULE, module)
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_TITLE, title)
            }
        }

        fun createSingleItemIntent(
            ctx: Context,
            module: String,
            id: String,
            title: String,
            itemType: String,
            itemKey: String = "",
            itemIndex: Int = -1
        ): Intent {
            return Intent(ctx, CodeEditorActivity::class.java).apply {
                putExtra(EXTRA_MODULE, module)
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ITEM_TYPE, itemType)
                putExtra(EXTRA_ITEM_KEY, itemKey)
                putExtra(EXTRA_ITEM_INDEX, itemIndex)
            }
        }

        fun open(ctx: Context, module: String, id: String, title: String) {
            ctx.startActivity(createIntent(ctx, module, id, title))
        }
    }
}

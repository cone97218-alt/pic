package com.stvault.app.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.stvault.app.R
import java.util.regex.Pattern

/**
 * Lightweight, zero-dependency Markdown editing toolkit tailored for mobile:
 * - Debounced syntax highlighting (never touches IME composing spans)
 * - Per-EditText undo/redo history with typing coalescing
 * - Smart Enter list continuation & one-tap wrap/prefix/indent/cursor actions
 * - Pure-native Markdown preview renderer (headings, lists, tasks, quotes, code blocks, tables, inline styles, ST macros/XML)
 */
object MarkdownEditorSupport {

    private const val MAX_HIGHLIGHT_CHARS = 30_000
    private const val HIGHLIGHT_DEBOUNCE_MS = 160L
    private const val MAX_HISTORY_STEPS = 60
    private const val COALESCE_WINDOW_MS = 650L

    // Marker interface so we only remove our own highlight spans (preserving IME composing spans)
    private interface MdSpan
    private class MdColorSpan(color: Int) : ForegroundColorSpan(color), MdSpan
    private class MdBgSpan(color: Int) : BackgroundColorSpan(color), MdSpan
    private class MdStyleSpan(style: Int) : StyleSpan(style), MdSpan
    private class MdSizeSpan(prop: Float) : RelativeSizeSpan(prop), MdSpan
    private class MdStrikeSpan : StrikethroughSpan(), MdSpan
    private class MdMonoSpan : TypefaceSpan("monospace"), MdSpan

    private data class Palette(
        val heading: Int,
        val syntaxDim: Int,
        val quote: Int,
        val listBullet: Int,
        val codeText: Int,
        val codeBg: Int,
        val link: Int,
        val macroText: Int,
        val macroBg: Int,
        val xmlTag: Int,
        val hr: Int,
        val tableHeaderBg: Int,
        val tableBorder: Int,
        val quoteBar: Int,
        val quoteBg: Int
    )

    private fun palette(ctx: Context): Palette {
        val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) {
            Palette(
                heading = Color.parseColor("#9DB4D4"),
                syntaxDim = Color.parseColor("#6E737D"),
                quote = Color.parseColor("#9BA4AE"),
                listBullet = Color.parseColor("#C79F7A"),
                codeText = Color.parseColor("#D4B499"),
                codeBg = Color.parseColor("#24FFFFFF"),
                link = Color.parseColor("#8AB4E8"),
                macroText = Color.parseColor("#B5A3D6"),
                macroBg = Color.parseColor("#26B5A3D6"),
                xmlTag = Color.parseColor("#7FB3A8"),
                hr = Color.parseColor("#525864"),
                tableHeaderBg = Color.parseColor("#1AFFFFFF"),
                tableBorder = Color.parseColor("#33FFFFFF"),
                quoteBar = Color.parseColor("#7B8FA6"),
                quoteBg = Color.parseColor("#12FFFFFF")
            )
        } else {
            Palette(
                heading = Color.parseColor("#355070"),
                syntaxDim = Color.parseColor("#A1A1AA"),
                quote = Color.parseColor("#64748B"),
                listBullet = Color.parseColor("#9E6B47"),
                codeText = Color.parseColor("#7C4D3B"),
                codeBg = Color.parseColor("#1218181B"),
                link = Color.parseColor("#3B6B9B"),
                macroText = Color.parseColor("#6B4C8A"),
                macroBg = Color.parseColor("#186B4C8A"),
                xmlTag = Color.parseColor("#3B7A6F"),
                hr = Color.parseColor("#D4D4D8"),
                tableHeaderBg = Color.parseColor("#0D18181B"),
                tableBorder = Color.parseColor("#2618181B"),
                quoteBar = Color.parseColor("#6D8299"),
                quoteBg = Color.parseColor("#0A18181B")
            )
        }
    }

    // ==================== UNDO / REDO HISTORY ====================

    private data class Snapshot(val text: String, val selStart: Int, val selEnd: Int)

    class EditHistory(private val editText: EditText, private val onStateChanged: () -> Unit) {
        private val undoStack = ArrayDeque<Snapshot>()
        private val redoStack = ArrayDeque<Snapshot>()
        private var lastRecordAt = 0L
        private var lastText = editText.text?.toString().orEmpty()
        var restoring = false
            private set

        fun canUndo(): Boolean = undoStack.isNotEmpty()
        fun canRedo(): Boolean = redoStack.isNotEmpty()

        fun forceCheckpoint() {
            lastRecordAt = 0L
        }

        fun onBeforeChange(s: CharSequence?) {
            if (restoring) return
            val cur = s?.toString().orEmpty()
            val now = System.currentTimeMillis()
            val shouldPush = undoStack.isEmpty() || (now - lastRecordAt > COALESCE_WINDOW_MS)
            if (shouldPush && (undoStack.isEmpty() || undoStack.last().text != cur)) {
                val start = editText.selectionStart.coerceIn(0, cur.length)
                val end = editText.selectionEnd.coerceIn(0, cur.length)
                undoStack.addLast(Snapshot(cur, start, end))
                while (undoStack.size > MAX_HISTORY_STEPS) undoStack.removeFirst()
                redoStack.clear()
                onStateChanged()
            }
            lastRecordAt = now
            lastText = cur
        }

        fun onAfterChange(s: Editable?) {
            if (restoring) return
            val cur = s?.toString().orEmpty()
            if (cur.length - lastText.length > 1 || lastText.length - cur.length > 1 || cur.endsWith("\n")) {
                lastRecordAt = 0L
            }
            lastText = cur
            onStateChanged()
        }

        fun undo(): Boolean {
            if (undoStack.isEmpty()) return false
            val curText = editText.text?.toString().orEmpty()
            val curStart = editText.selectionStart.coerceIn(0, curText.length)
            val curEnd = editText.selectionEnd.coerceIn(0, curText.length)
            redoStack.addLast(Snapshot(curText, curStart, curEnd))
            while (redoStack.size > MAX_HISTORY_STEPS) redoStack.removeFirst()
            val prev = undoStack.removeLast()
            applySnapshot(prev)
            return true
        }

        fun redo(): Boolean {
            if (redoStack.isEmpty()) return false
            val curText = editText.text?.toString().orEmpty()
            val curStart = editText.selectionStart.coerceIn(0, curText.length)
            val curEnd = editText.selectionEnd.coerceIn(0, curText.length)
            undoStack.addLast(Snapshot(curText, curStart, curEnd))
            while (undoStack.size > MAX_HISTORY_STEPS) undoStack.removeFirst()
            val next = redoStack.removeLast()
            applySnapshot(next)
            return true
        }

        private fun applySnapshot(snap: Snapshot) {
            restoring = true
            try {
                val ed = editText.text
                if (ed != null) {
                    ed.replace(0, ed.length, snap.text)
                } else {
                    editText.setText(snap.text)
                }
                val len = editText.text?.length ?: snap.text.length
                val s = snap.selStart.coerceIn(0, len)
                val e = snap.selEnd.coerceIn(0, len)
                editText.setSelection(s, e)
                lastText = snap.text
                lastRecordAt = 0L
            } finally {
                restoring = false
            }
            onStateChanged()
        }
    }

    // ==================== CONTROLLER PER EDITTEXT ====================

    class Controller(
        val editText: EditText,
        private val onDirty: () -> Unit,
        private val onHistoryChanged: () -> Unit
    ) {
        val history = EditHistory(editText, onHistoryChanged)
        private val handler = Handler(Looper.getMainLooper())
        private var suppressSmartEnter = false
        private var pendingEnterPos = -1
        private var highlighting = false

        private val highlightRunnable = Runnable {
            val editable = editText.text ?: return@Runnable
            if (editable.length > MAX_HIGHLIGHT_CHARS) return@Runnable
            highlighting = true
            try {
                applySyntaxHighlight(editText.context, editable)
            } catch (_: Throwable) {
            } finally {
                highlighting = false
            }
        }

        init {
            editText.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    if (highlighting) return
                    history.onBeforeChange(s)
                    pendingEnterPos = -1
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (highlighting || history.restoring || suppressSmartEnter) return
                    if (count == 1 && s != null && start in 0 until s.length && s[start] == '\n') {
                        pendingEnterPos = start
                    }
                }

                override fun afterTextChanged(s: Editable?) {
                    if (highlighting) return
                    if (s != null && pendingEnterPos >= 0 && !suppressSmartEnter && !history.restoring) {
                        val nlPos = pendingEnterPos
                        pendingEnterPos = -1
                        handleSmartEnter(s, nlPos)
                    }
                    history.onAfterChange(s)
                    onDirty()
                    scheduleHighlight()
                }
            })
            scheduleHighlight(0L)
        }

        fun scheduleHighlight(delayMs: Long = HIGHLIGHT_DEBOUNCE_MS) {
            handler.removeCallbacks(highlightRunnable)
            if ((editText.text?.length ?: 0) <= MAX_HIGHLIGHT_CHARS) {
                handler.postDelayed(highlightRunnable, delayMs)
            }
        }

        private fun handleSmartEnter(s: Editable, nlPos: Int) {
            if (nlPos <= 0 || nlPos > s.length) return
            val prevLineStart = s.lastIndexOf('\n', nlPos - 1).let { if (it < 0) 0 else it + 1 }
            val prevLine = s.subSequence(prevLineStart, nlPos).toString()

            val taskMatcher = RE_TASK_PREFIX.matcher(prevLine)
            val bulletMatcher = RE_BULLET_PREFIX.matcher(prevLine)
            val numMatcher = RE_NUM_PREFIX.matcher(prevLine)
            val quoteMatcher = RE_QUOTE_PREFIX.matcher(prevLine)

            val (prefix, bodyEmpty) = when {
                taskMatcher.matches() -> {
                    val indent = taskMatcher.group(1).orEmpty()
                    val rest = taskMatcher.group(3).orEmpty()
                    "$indent- [ ] " to rest.isBlank()
                }
                bulletMatcher.matches() -> {
                    val indent = bulletMatcher.group(1).orEmpty()
                    val marker = bulletMatcher.group(2).orEmpty()
                    val rest = bulletMatcher.group(3).orEmpty()
                    "$indent$marker " to rest.isBlank()
                }
                numMatcher.matches() -> {
                    val indent = numMatcher.group(1).orEmpty()
                    val num = numMatcher.group(2)?.toIntOrNull() ?: 1
                    val rest = numMatcher.group(3).orEmpty()
                    "$indent${num + 1}. " to rest.isBlank()
                }
                quoteMatcher.matches() -> {
                    val indent = quoteMatcher.group(1).orEmpty()
                    val rest = quoteMatcher.group(2).orEmpty()
                    "$indent> " to rest.isBlank()
                }
                else -> return
            }

            suppressSmartEnter = true
            try {
                if (bodyEmpty) {
                    // Empty list/quote item -> exit list by clearing the empty prefix and extra newline
                    s.delete(prevLineStart, (nlPos + 1).coerceAtMost(s.length))
                } else {
                    val insertPos = (nlPos + 1).coerceAtMost(s.length)
                    s.insert(insertPos, prefix)
                    editText.setSelection((insertPos + prefix.length).coerceAtMost(s.length))
                }
            } finally {
                suppressSmartEnter = false
            }
        }
    }

    fun attach(editText: EditText, onDirty: () -> Unit, onHistoryChanged: () -> Unit): Controller {
        val existing = editText.getTag(R.id.tag_md_controller) as? Controller
        if (existing != null) return existing
        val ctrl = Controller(editText, onDirty, onHistoryChanged)
        editText.setTag(R.id.tag_md_controller, ctrl)
        return ctrl
    }

    fun getController(editText: EditText?): Controller? {
        return editText?.getTag(R.id.tag_md_controller) as? Controller
    }

    // ==================== EDITING ACTIONS (Markor / Obsidian Mobile style) ====================

    fun toggleHeading(et: EditText) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val cursor = et.selectionStart.coerceIn(0, ed.length)
        val lineStart = ed.lastIndexOf('\n', (cursor - 1).coerceAtLeast(0)).let {
            if (cursor == 0) 0 else if (it < 0) 0 else it + 1
        }
        val lineEnd = ed.indexOf('\n', lineStart).let { if (it < 0) ed.length else it }
        val line = ed.subSequence(lineStart, lineEnd).toString()

        val m = RE_HEADING_PREFIX.matcher(line)
        val (oldLen, newPrefix) = if (m.find()) {
            val hashes = m.group(1).orEmpty()
            val fullLen = m.end()
            when (hashes.length) {
                1 -> fullLen to "## "
                2 -> fullLen to "### "
                3 -> fullLen to "#### "
                else -> fullLen to ""
            }
        } else {
            0 to "# "
        }

        ed.replace(lineStart, lineStart + oldLen, newPrefix)
        val delta = newPrefix.length - oldLen
        et.setSelection((cursor + delta).coerceIn(lineStart, ed.length))
    }

    fun wrapSelection(et: EditText, prefix: String, suffix: String = prefix) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val start = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val end = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)

        if (start == end) {
            ed.insert(start, prefix + suffix)
            et.setSelection((start + prefix.length).coerceAtMost(ed.length))
            return
        }

        // Unwrap if already wrapped right around selection
        val hasOuter = start >= prefix.length &&
            end + suffix.length <= ed.length &&
            ed.subSequence(start - prefix.length, start).toString() == prefix &&
            ed.subSequence(end, end + suffix.length).toString() == suffix

        if (hasOuter) {
            ed.delete(end, end + suffix.length)
            ed.delete(start - prefix.length, start)
            et.setSelection(start - prefix.length, end - prefix.length)
            return
        }

        val selected = ed.subSequence(start, end).toString()
        if (selected.length >= prefix.length + suffix.length &&
            selected.startsWith(prefix) && selected.endsWith(suffix)
        ) {
            val inner = selected.substring(prefix.length, selected.length - suffix.length)
            ed.replace(start, end, inner)
            et.setSelection(start, start + inner.length)
            return
        }

        ed.replace(start, end, prefix + selected + suffix)
        et.setSelection(start + prefix.length, end + prefix.length)
    }

    fun toggleLinePrefix(et: EditText, prefix: String, numbered: Boolean = false) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val selStart = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val selEnd = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)

        val blockStart = if (selStart == 0) 0 else ed.lastIndexOf('\n', selStart - 1).let { if (it < 0) 0 else it + 1 }
        val blockEnd = ed.indexOf('\n', selEnd).let { if (it < 0) ed.length else it }

        val block = ed.subSequence(blockStart, blockEnd).toString()
        val lines = block.split("\n")

        val allHave = if (numbered) {
            lines.all { RE_NUM_PREFIX.matcher(it).matches() }
        } else {
            lines.all { it.startsWith(prefix) }
        }

        val updated = lines.mapIndexed { idx, line ->
            if (allHave) {
                if (numbered) line.replaceFirst(Regex("^(\\s*)\\d+\\.\\s+"), "$1")
                else line.removePrefix(prefix)
            } else {
                if (numbered) "${idx + 1}. $line" else "$prefix$line"
            }
        }.joinToString("\n")

        ed.replace(blockStart, blockEnd, updated)
        val newEnd = (blockStart + updated.length).coerceAtMost(ed.length)
        if (selStart == selEnd) {
            et.setSelection(newEnd)
        } else {
            et.setSelection(blockStart, newEnd)
        }
    }

    fun indentLines(et: EditText, increase: Boolean) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val selStart = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val selEnd = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val blockStart = if (selStart == 0) 0 else ed.lastIndexOf('\n', selStart - 1).let { if (it < 0) 0 else it + 1 }
        val blockEnd = ed.indexOf('\n', selEnd).let { if (it < 0) ed.length else it }

        val lines = ed.subSequence(blockStart, blockEnd).toString().split("\n")
        val updated = lines.map { line ->
            if (increase) {
                "  $line"
            } else {
                when {
                    line.startsWith("  ") -> line.substring(2)
                    line.startsWith("\t") || line.startsWith(" ") -> line.substring(1)
                    else -> line
                }
            }
        }.joinToString("\n")

        ed.replace(blockStart, blockEnd, updated)
        val delta = updated.length - (blockEnd - blockStart)
        if (selStart == selEnd) {
            et.setSelection((selStart + delta).coerceIn(blockStart, ed.length))
        } else {
            et.setSelection(blockStart, (blockStart + updated.length).coerceAtMost(ed.length))
        }
    }

    fun insertCode(et: EditText) {
        val ed = et.text ?: return
        val start = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val end = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val selected = ed.subSequence(start, end).toString()
        if (selected.contains('\n')) {
            wrapSelection(et, "```\n", "\n```")
        } else {
            wrapSelection(et, "`", "`")
        }
    }

    fun insertCodeBlock(et: EditText) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val start = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val end = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val selected = ed.subSequence(start, end).toString()
        val needLeadingNl = start > 0 && ed[start - 1] != '\n'
        val pre = (if (needLeadingNl) "\n" else "") + "```\n"
        val post = "\n```\n"
        ed.replace(start, end, pre + selected + post)
        val cursor = if (selected.isEmpty()) start + pre.length else start + pre.length + selected.length
        et.setSelection(cursor.coerceIn(0, ed.length))
    }

    fun insertHorizontalRule(et: EditText) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val pos = et.selectionStart.coerceIn(0, ed.length)
        val needLeadingNl = pos > 0 && ed[pos - 1] != '\n'
        val ins = (if (needLeadingNl) "\n" else "") + "---\n"
        ed.insert(pos, ins)
        et.setSelection((pos + ins.length).coerceAtMost(ed.length))
    }

    fun insertXmlTag(et: EditText) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val start = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val end = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val selected = ed.subSequence(start, end).toString()
        if (selected.isEmpty()) {
            ed.insert(start, "<></>")
            et.setSelection((start + 1).coerceAtMost(ed.length))
        } else {
            val ins = "<>$selected</>"
            ed.replace(start, end, ins)
            et.setSelection((start + 1).coerceAtMost(ed.length))
        }
    }

    fun insertText(et: EditText, text: String) {
        val ed = et.text ?: return
        getController(et)?.history?.forceCheckpoint()
        val start = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        val end = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, ed.length)
        ed.replace(start, end, text)
        et.setSelection((start + text.length).coerceAtMost(ed.length))
    }

    fun moveCursor(et: EditText, delta: Int) {
        val len = et.text?.length ?: 0
        val pos = (et.selectionStart + delta).coerceIn(0, len)
        et.setSelection(pos)
    }

    // ==================== SYNTAX HIGHLIGHTING ====================

    private fun safePattern(regex: String, flags: Int = 0): Pattern {
        return try {
            Pattern.compile(regex, flags)
        } catch (_: Throwable) {
            Pattern.compile("a^") // never matches, never crashes class init
        }
    }

    private val RE_HEADING_PREFIX = safePattern("^(#{1,6})\\s+")
    private val RE_TASK_PREFIX = safePattern("^(\\s*)-\\s+\\[([ xX])\\]\\s+(.*)$")
    private val RE_BULLET_PREFIX = safePattern("^(\\s*)([-*+])\\s+(.*)$")
    private val RE_NUM_PREFIX = safePattern("^(\\s*)(\\d+)\\.\\s+(.*)$")
    private val RE_QUOTE_PREFIX = safePattern("^(\\s*)>\\s?(.*)$")

    private val RE_HEADING_LINE = safePattern("^(#{1,6})(\\s+.*)$", Pattern.MULTILINE)
    private val RE_FENCED_CODE = safePattern("^```[^\\n]*\\n.*?^```\\s*$", Pattern.MULTILINE or Pattern.DOTALL)
    private val RE_INLINE_CODE = safePattern("`([^`\\n]+)`")
    private val RE_BOLD = safePattern("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1")
    private val RE_ITALIC = safePattern("(?<!\\*)\\*(?!\\*|\\s)([^\\*\\n]+?)(?<!\\s)\\*(?!\\*)")
    private val RE_STRIKE = safePattern("(~~)(?=\\S)(.+?)(?<=\\S)\\1")
    private val RE_QUOTE_LINE = safePattern("^(\\s*>\\s?)(.*)$", Pattern.MULTILINE)
    private val RE_LIST_LINE = safePattern("^(\\s*(?:[-*+]\\s+(?:\\[[ xX]\\]\\s+)?|\\d+\\.\\s+))", Pattern.MULTILINE)
    private val RE_HR_LINE = safePattern("^\\s*(?:---+|\\*\\*\\*+|___+)\\s*$", Pattern.MULTILINE)
    private val RE_LINK = safePattern("\\[([^\\]\\n]+)\\]\\(([^)\\n]+)\\)")
    private val RE_MACRO = safePattern("\\{\\{[^\\}\\n]+\\}\\}")
    private val RE_XML_TAG = safePattern("</?[a-zA-Z_][a-zA-Z0-9_:-]*(?:\\s+[^<>\\n]*)?/?>")

    private fun applySyntaxHighlight(ctx: Context, s: Editable) {
        // Remove only our own MdSpan instances (keeps IME composing spans intact)
        val oldSpans = s.getSpans(0, s.length, MdSpan::class.java)
        for (sp in oldSpans) s.removeSpan(sp)
        if (s.isEmpty()) return
        // Skip expensive full-document regex spans on huge notes (e.g. 100k+ chars) so typing/opening stays instant
        if (s.length > 80_000) return

        val p = palette(ctx)
        val text = s.toString()

        fun span(what: Any, start: Int, end: Int) {
            if (start in 0 until end && end <= s.length) {
                s.setSpan(what, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        // For medium-large notes (35k~80k), highlight headings only for fast navigation without lag
        if (s.length > 35_000) {
            val hm = RE_HEADING_LINE.matcher(text)
            while (hm.find()) {
                val level = hm.group(1)?.length ?: 1
                val scale = when (level) {
                    1 -> 1.16f
                    2 -> 1.10f
                    3 -> 1.05f
                    else -> 1.02f
                }
                span(MdStyleSpan(Typeface.BOLD), hm.start(), hm.end())
                span(MdSizeSpan(scale), hm.start(), hm.end())
                span(MdColorSpan(p.syntaxDim), hm.start(1), hm.end(1))
                span(MdColorSpan(p.heading), hm.start(2), hm.end(2))
            }
            return
        }

        // Track fenced code blocks so we don't highlight markdown inside them
        val codeRanges = mutableListOf<IntRange>()
        val fm = RE_FENCED_CODE.matcher(text)
        while (fm.find()) {
            codeRanges.add(fm.start() until fm.end())
            span(MdMonoSpan(), fm.start(), fm.end())
            span(MdColorSpan(p.codeText), fm.start(), fm.end())
            span(MdBgSpan(p.codeBg), fm.start(), fm.end())
        }
        fun inCodeBlock(pos: Int): Boolean = codeRanges.any { pos in it }

        // Headings
        val hm = RE_HEADING_LINE.matcher(text)
        while (hm.find()) {
            if (inCodeBlock(hm.start())) continue
            val level = hm.group(1)?.length ?: 1
            val scale = when (level) {
                1 -> 1.16f
                2 -> 1.10f
                3 -> 1.05f
                else -> 1.02f
            }
            span(MdStyleSpan(Typeface.BOLD), hm.start(), hm.end())
            span(MdSizeSpan(scale), hm.start(), hm.end())
            span(MdColorSpan(p.syntaxDim), hm.start(1), hm.end(1))
            span(MdColorSpan(p.heading), hm.start(2), hm.end(2))
        }

        // Horizontal rules
        val hrm = RE_HR_LINE.matcher(text)
        while (hrm.find()) {
            if (inCodeBlock(hrm.start())) continue
            span(MdColorSpan(p.hr), hrm.start(), hrm.end())
        }

        // Blockquotes
        val qm = RE_QUOTE_LINE.matcher(text)
        while (qm.find()) {
            if (inCodeBlock(qm.start())) continue
            span(MdColorSpan(p.quoteBar), qm.start(1), qm.end(1))
            span(MdColorSpan(p.quote), qm.start(2), qm.end(2))
        }

        // Lists
        val lm = RE_LIST_LINE.matcher(text)
        while (lm.find()) {
            if (inCodeBlock(lm.start())) continue
            span(MdColorSpan(p.listBullet), lm.start(1), lm.end(1))
            span(MdStyleSpan(Typeface.BOLD), lm.start(1), lm.end(1))
        }

        // Inline code
        val icm = RE_INLINE_CODE.matcher(text)
        while (icm.find()) {
            if (inCodeBlock(icm.start())) continue
            span(MdMonoSpan(), icm.start(), icm.end())
            span(MdColorSpan(p.codeText), icm.start(), icm.end())
            span(MdBgSpan(p.codeBg), icm.start(), icm.end())
        }

        // Bold
        val bm = RE_BOLD.matcher(text)
        while (bm.find()) {
            if (inCodeBlock(bm.start())) continue
            span(MdStyleSpan(Typeface.BOLD), bm.start(2), bm.end(2))
            span(MdColorSpan(p.syntaxDim), bm.start(), bm.start(2))
            span(MdColorSpan(p.syntaxDim), bm.end(2), bm.end())
        }

        // Italic
        val im = RE_ITALIC.matcher(text)
        while (im.find()) {
            if (inCodeBlock(im.start())) continue
            span(MdStyleSpan(Typeface.ITALIC), im.start(1), im.end(1))
            span(MdColorSpan(p.syntaxDim), im.start(), im.start(1))
            span(MdColorSpan(p.syntaxDim), im.end(1), im.end())
        }

        // Strikethrough
        val sm = RE_STRIKE.matcher(text)
        while (sm.find()) {
            if (inCodeBlock(sm.start())) continue
            span(MdStrikeSpan(), sm.start(2), sm.end(2))
            span(MdColorSpan(p.syntaxDim), sm.start(), sm.start(2))
            span(MdColorSpan(p.syntaxDim), sm.end(2), sm.end())
        }

        // Links
        val lkm = RE_LINK.matcher(text)
        while (lkm.find()) {
            if (inCodeBlock(lkm.start())) continue
            span(MdColorSpan(p.link), lkm.start(1), lkm.end(1))
            span(MdColorSpan(p.syntaxDim), lkm.end(1), lkm.end())
        }

        // SillyTavern macros {{char}}, {{user}}, {{...}}
        val mm = RE_MACRO.matcher(text)
        while (mm.find()) {
            span(MdColorSpan(p.macroText), mm.start(), mm.end())
            span(MdBgSpan(p.macroBg), mm.start(), mm.end())
        }

        // XML tags <rules>, </rules>
        val xm = RE_XML_TAG.matcher(text)
        while (xm.find()) {
            if (inCodeBlock(xm.start())) continue
            span(MdColorSpan(p.xmlTag), xm.start(), xm.end())
        }
    }

    // ==================== NATIVE MARKDOWN PREVIEW RENDERER ====================

    data class MdHeading(
        val index: Int,
        val level: Int,
        val title: String,
        val lineNumber: Int,
        val startOffset: Int,
        val endOffset: Int
    )

    data class MdSection(
        val level: Int,
        val title: String,
        var content: String
    )

    /**
     * Extracts all Markdown ATX headings (`#` .. `######`) outside fenced code blocks,
     * with exact character offsets and section end offsets for jumping & splitting.
     */
    fun extractHeadings(markdown: String): List<MdHeading> {
        if (markdown.isEmpty()) return emptyList()
        val rawList = mutableListOf<MdHeading>()
        var offset = 0
        var lineNo = 1
        var inFence = false
        var fenceChar = '`'
        val len = markdown.length
        while (offset <= len) {
            val nl = markdown.indexOf('\n', offset)
            val lineEnd = if (nl < 0) len else nl
            val line = markdown.substring(offset, lineEnd).trimEnd('\r')
            val trimmedStart = line.trimStart()
            if (trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~")) {
                val fc = trimmedStart[0]
                if (!inFence) {
                    inFence = true
                    fenceChar = fc
                } else if (fc == fenceChar) {
                    inFence = false
                }
            } else if (!inFence) {
                val hm = RE_HEADING_PREFIX.matcher(line)
                if (hm.find()) {
                    val level = hm.group(1)?.length ?: 1
                    val cleanTitle = line.substring(hm.end())
                        .trim()
                        .replace(Regex("\\s+#+\\s*$"), "")
                        .ifBlank { "无标题" }
                    rawList.add(
                        MdHeading(
                            index = rawList.size,
                            level = level,
                            title = cleanTitle,
                            lineNumber = lineNo,
                            startOffset = offset,
                            endOffset = len
                        )
                    )
                }
            }
            if (nl < 0) break
            offset = nl + 1
            lineNo++
        }
        if (rawList.isEmpty()) return emptyList()
        return rawList.mapIndexed { idx, h ->
            var end = len
            for (j in idx + 1 until rawList.size) {
                if (rawList[j].level <= h.level) {
                    end = rawList[j].startOffset
                    break
                }
            }
            h.copy(endOffset = end)
        }
    }

    /**
     * Losslessly splits a long Markdown document into editable sections by headings
     * whose level is `<= maxLevel`. Joining all sections with `""` reproduces the exact original text.
     */
    fun splitByHeadingLevel(markdown: String, maxLevel: Int): List<MdSection> {
        val headings = extractHeadings(markdown).filter { it.level <= maxLevel }
        if (headings.isEmpty()) {
            return listOf(MdSection(level = 0, title = "全文", content = markdown))
        }
        val sections = mutableListOf<MdSection>()
        val firstStart = headings.first().startOffset
        if (firstStart > 0) {
            sections.add(MdSection(level = 0, title = "前言 / 开头", content = markdown.substring(0, firstStart)))
        }
        for (i in headings.indices) {
            val h = headings[i]
            val end = if (i + 1 < headings.size) headings[i + 1].startOffset else markdown.length
            sections.add(MdSection(level = h.level, title = h.title, content = markdown.substring(h.startOffset, end)))
        }
        return sections
    }

    fun relativeLevelLabel(relLevel: Int): String = when (relLevel) {
        1 -> "一级"
        2 -> "二级"
        3 -> "三级"
        4 -> "四级"
        5 -> "五级"
        6 -> "六级"
        else -> "${relLevel}级"
    }

    sealed class PreviewBlock {
        data class Empty(val msg: String = "（空白内容）") : PreviewBlock()
        data class Heading(val headingIndex: Int, val level: Int, val text: String) : PreviewBlock()
        data class Paragraph(val text: String) : PreviewBlock()
        data class Code(val lang: String, val code: String) : PreviewBlock()
        data class Quote(val text: String) : PreviewBlock()
        object Hr : PreviewBlock()
        data class Table(val headers: List<String>, val rows: List<List<String>>) : PreviewBlock()
        data class ListItem(val indentSpaces: Int, val marker: String, val text: String) : PreviewBlock()
    }

    /**
     * Pure CPU parser safe to run on `Dispatchers.Default`.
     * Merges consecutive short plain paragraphs into ~1000-char chunks so 140k+ char notes
     * create ~150 TextViews instead of 4000+ Views, dramatically cutting layout time.
     */
    fun parsePreviewBlocks(markdown: String): List<PreviewBlock> {
        if (markdown.isBlank()) return listOf(PreviewBlock.Empty())
        val blocks = mutableListOf<PreviewBlock>()
        val lines = markdown.replace("\r\n", "\n").split("\n")
        var i = 0
        var headingIdx = 0
        val paraBuf = StringBuilder()

        fun flushParagraph() {
            if (paraBuf.isEmpty()) return
            val raw = paraBuf.toString().trim('\n')
            paraBuf.setLength(0)
            if (raw.isNotEmpty()) {
                val prev = blocks.lastOrNull()
                if (prev is PreviewBlock.Paragraph && prev.text.length + raw.length <= 1000) {
                    blocks[blocks.lastIndex] = PreviewBlock.Paragraph(prev.text + "\n\n" + raw)
                } else {
                    blocks.add(PreviewBlock.Paragraph(raw))
                }
            }
        }

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            if (trimmed.isEmpty()) {
                flushParagraph()
                i++
                continue
            }

            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                flushParagraph()
                val fence = if (trimmed.startsWith("```")) "```" else "~~~"
                val lang = trimmed.removePrefix(fence).trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith(fence)) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks.add(PreviewBlock.Code(lang, codeLines.joinToString("\n")))
                continue
            }

            if (RE_HR_LINE.matcher(line).matches()) {
                flushParagraph()
                blocks.add(PreviewBlock.Hr)
                i++
                continue
            }

            val hm = RE_HEADING_PREFIX.matcher(line)
            if (hm.find()) {
                flushParagraph()
                val level = hm.group(1)?.length ?: 1
                val headingText = line.substring(hm.end()).trim()
                blocks.add(PreviewBlock.Heading(headingIdx++, level, headingText))
                i++
                continue
            }

            if (trimmed.startsWith(">")) {
                flushParagraph()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().removePrefix(">").removePrefix(" "))
                    i++
                }
                blocks.add(PreviewBlock.Quote(quoteLines.joinToString("\n")))
                continue
            }

            if (line.contains("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
                flushParagraph()
                val headerCells = splitTableRow(line)
                i += 2
                val bodyRows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].contains("|") && lines[i].trim().isNotEmpty()) {
                    bodyRows.add(splitTableRow(lines[i]))
                    i++
                }
                blocks.add(PreviewBlock.Table(headerCells, bodyRows))
                continue
            }

            val tm = RE_TASK_PREFIX.matcher(line)
            val bm = RE_BULLET_PREFIX.matcher(line)
            val nm = RE_NUM_PREFIX.matcher(line)
            if (tm.matches() || bm.matches() || nm.matches()) {
                flushParagraph()
                val (indentSpaces, marker, content) = when {
                    tm.matches() -> {
                        val checked = tm.group(2)?.equals("x", ignoreCase = true) == true
                        Triple(tm.group(1).orEmpty().length, if (checked) "☑" else "☐", tm.group(3).orEmpty())
                    }
                    bm.matches() -> {
                        val depth = bm.group(1).orEmpty().length / 2
                        val dot = if (depth % 2 == 0) "•" else "◦"
                        Triple(bm.group(1).orEmpty().length, dot, bm.group(3).orEmpty())
                    }
                    else -> {
                        Triple(nm.group(1).orEmpty().length, "${nm.group(2)}.", nm.group(3).orEmpty())
                    }
                }
                blocks.add(PreviewBlock.ListItem(indentSpaces, marker, content))
                i++
                continue
            }

            if (paraBuf.isNotEmpty()) paraBuf.append('\n')
            paraBuf.append(line)
            if (paraBuf.length >= 1000) flushParagraph()
            i++
        }
        flushParagraph()
        return blocks
    }

    /** Appends blocks `[startIdx, endIdx)` into [container] on the UI thread. */
    fun appendPreviewBlocks(
        ctx: Context,
        container: LinearLayout,
        blocks: List<PreviewBlock>,
        startIdx: Int,
        endIdx: Int
    ) {
        val p = palette(ctx)
        val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val textMuted = ContextCompat.getColor(ctx, R.color.text_muted)
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val safeEnd = endIdx.coerceAtMost(blocks.size)
        for (idx in startIdx until safeEnd) {
            when (val b = blocks[idx]) {
                is PreviewBlock.Empty -> {
                    container.addView(TextView(ctx).apply {
                        text = b.msg
                        setTextColor(textMuted)
                        textSize = 13.5f
                        setPadding(0, dp(12), 0, dp(12))
                    })
                }
                is PreviewBlock.Paragraph -> {
                    container.addView(TextView(ctx).apply {
                        text = renderInline(b.text, p)
                        setTextColor(textPrimary)
                        textSize = 14.5f
                        setLineSpacing(dp(4).toFloat(), 1.12f)
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    })
                }
                is PreviewBlock.Code -> {
                    val blockBox = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            setColor(p.codeBg)
                            cornerRadius = dp(10).toFloat()
                        }
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(2); bottomMargin = dp(10) }
                    }
                    if (b.lang.isNotEmpty()) {
                        blockBox.addView(TextView(ctx).apply {
                            text = b.lang
                            setTextColor(textMuted)
                            textSize = 10.5f
                            typeface = Typeface.MONOSPACE
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(4) }
                        })
                    }
                    val hsv = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = true }
                    hsv.addView(TextView(ctx).apply {
                        text = b.code
                        setTextColor(p.codeText)
                        textSize = 12.5f
                        typeface = Typeface.MONOSPACE
                        setLineSpacing(dp(2).toFloat(), 1.05f)
                        setTextIsSelectable(true)
                    })
                    blockBox.addView(hsv)
                    container.addView(blockBox)
                }
                is PreviewBlock.Hr -> {
                    container.addView(View(ctx).apply {
                        setBackgroundColor(p.hr)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                        ).apply { topMargin = dp(8); bottomMargin = dp(10) }
                    })
                }
                is PreviewBlock.Heading -> {
                    val sizeSp = when (b.level) {
                        1 -> 20f
                        2 -> 17.5f
                        3 -> 15.5f
                        4 -> 14.5f
                        else -> 13.5f
                    }
                    container.addView(TextView(ctx).apply {
                        tag = "md_heading_${b.headingIndex}"
                        text = renderInline(b.text, p)
                        setTextColor(p.heading)
                        textSize = sizeSp
                        setTypeface(null, Typeface.BOLD)
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = if (b.level <= 2) dp(12) else dp(8)
                            bottomMargin = dp(5)
                        }
                    })
                    if (b.level == 1) {
                        container.addView(View(ctx).apply {
                            setBackgroundColor(p.tableBorder)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                            ).apply { bottomMargin = dp(8) }
                        })
                    }
                }
                is PreviewBlock.Quote -> {
                    val qRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        background = GradientDrawable().apply {
                            setColor(p.quoteBg)
                            cornerRadius = dp(6).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(2); bottomMargin = dp(8) }
                    }
                    qRow.addView(View(ctx).apply {
                        setBackgroundColor(p.quoteBar)
                        layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT)
                    })
                    qRow.addView(TextView(ctx).apply {
                        text = renderInline(b.text, p)
                        setTextColor(p.quote)
                        textSize = 13.5f
                        setLineSpacing(dp(3).toFloat(), 1.1f)
                        setPadding(dp(10), dp(7), dp(10), dp(7))
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    container.addView(qRow)
                }
                is PreviewBlock.Table -> {
                    container.addView(buildTableView(ctx, b.headers, b.rows, p, textPrimary, ::dp))
                }
                is PreviewBlock.ListItem -> {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.TOP
                        val leftPad = dp((b.indentSpaces / 2).coerceAtMost(4) * 14 + 2)
                        setPadding(leftPad, dp(2), 0, dp(3))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    row.addView(TextView(ctx).apply {
                        text = b.marker
                        setTextColor(p.listBullet)
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(8) }
                    })
                    row.addView(TextView(ctx).apply {
                        text = renderInline(b.text, p)
                        setTextColor(textPrimary)
                        textSize = 14.5f
                        setLineSpacing(dp(3).toFloat(), 1.1f)
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    container.addView(row)
                }
            }
        }
    }

    fun renderPreview(ctx: Context, container: LinearLayout, markdown: String) {
        container.removeAllViews()
        val p = palette(ctx)
        val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val textMuted = ContextCompat.getColor(ctx, R.color.text_muted)
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        if (markdown.isBlank()) {
            container.addView(TextView(ctx).apply {
                text = "（空白内容）"
                setTextColor(textMuted)
                textSize = 13.5f
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }

        val lines = markdown.replace("\r\n", "\n").split("\n")
        var i = 0
        var previewHeadingIdx = 0
        val paraBuf = StringBuilder()

        fun flushParagraph() {
            if (paraBuf.isEmpty()) return
            val raw = paraBuf.toString()
            paraBuf.setLength(0)
            container.addView(TextView(ctx).apply {
                text = renderInline(raw, p)
                setTextColor(textPrimary)
                textSize = 14.5f
                setLineSpacing(dp(4).toFloat(), 1.12f)
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            })
        }

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // Blank line
            if (trimmed.isEmpty()) {
                flushParagraph()
                i++
                continue
            }

            // Fenced code block
            if (trimmed.startsWith("```")) {
                flushParagraph()
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++
                val blockBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        setColor(p.codeBg)
                        cornerRadius = dp(10).toFloat()
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2); bottomMargin = dp(10) }
                }
                if (lang.isNotEmpty()) {
                    blockBox.addView(TextView(ctx).apply {
                        text = lang
                        setTextColor(textMuted)
                        textSize = 10.5f
                        typeface = Typeface.MONOSPACE
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(4) }
                    })
                }
                val hsv = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = true
                }
                hsv.addView(TextView(ctx).apply {
                    text = codeLines.joinToString("\n")
                    setTextColor(p.codeText)
                    textSize = 12.5f
                    typeface = Typeface.MONOSPACE
                    setLineSpacing(dp(2).toFloat(), 1.05f)
                    setTextIsSelectable(true)
                })
                blockBox.addView(hsv)
                container.addView(blockBox)
                continue
            }

            // Horizontal rule
            if (RE_HR_LINE.matcher(line).matches()) {
                flushParagraph()
                container.addView(View(ctx).apply {
                    setBackgroundColor(p.hr)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { topMargin = dp(8); bottomMargin = dp(10) }
                })
                i++
                continue
            }

            // Heading
            val hm = RE_HEADING_PREFIX.matcher(line)
            if (hm.find()) {
                flushParagraph()
                val level = hm.group(1)?.length ?: 1
                val headingText = line.substring(hm.end()).trim()
                val sizeSp = when (level) {
                    1 -> 20f
                    2 -> 17.5f
                    3 -> 15.5f
                    4 -> 14.5f
                    else -> 13.5f
                }
                val hTag = "md_heading_${previewHeadingIdx++}"
                container.addView(TextView(ctx).apply {
                    tag = hTag
                    text = renderInline(headingText, p)
                    setTextColor(p.heading)
                    textSize = sizeSp
                    setTypeface(null, Typeface.BOLD)
                    setTextIsSelectable(true)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = if (level <= 2) dp(12) else dp(8)
                        bottomMargin = dp(5)
                    }
                })
                if (level == 1) {
                    container.addView(View(ctx).apply {
                        setBackgroundColor(p.tableBorder)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                        ).apply { bottomMargin = dp(8) }
                    })
                }
                i++
                continue
            }

            // Blockquote (group consecutive > lines)
            if (trimmed.startsWith(">")) {
                flushParagraph()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().removePrefix(">").removePrefix(" "))
                    i++
                }
                val qRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    background = GradientDrawable().apply {
                        setColor(p.quoteBg)
                        cornerRadius = dp(6).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2); bottomMargin = dp(8) }
                }
                qRow.addView(View(ctx).apply {
                    setBackgroundColor(p.quoteBar)
                    layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT)
                })
                qRow.addView(TextView(ctx).apply {
                    text = renderInline(quoteLines.joinToString("\n"), p)
                    setTextColor(p.quote)
                    textSize = 13.5f
                    setLineSpacing(dp(3).toFloat(), 1.1f)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    setTextIsSelectable(true)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                container.addView(qRow)
                continue
            }

            // Markdown Table (header | separator | rows)
            if (line.contains("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
                flushParagraph()
                val headerCells = splitTableRow(line)
                i += 2
                val bodyRows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].contains("|") && lines[i].trim().isNotEmpty()) {
                    bodyRows.add(splitTableRow(lines[i]))
                    i++
                }
                container.addView(buildTableView(ctx, headerCells, bodyRows, p, textPrimary, ::dp))
                continue
            }

            // Task list / Bullet list / Ordered list
            val tm = RE_TASK_PREFIX.matcher(line)
            val bm = RE_BULLET_PREFIX.matcher(line)
            val nm = RE_NUM_PREFIX.matcher(line)
            if (tm.matches() || bm.matches() || nm.matches()) {
                flushParagraph()
                val (indentSpaces, marker, content) = when {
                    tm.matches() -> {
                        val checked = tm.group(2)?.equals("x", ignoreCase = true) == true
                        Triple(tm.group(1).orEmpty().length, if (checked) "☑" else "☐", tm.group(3).orEmpty())
                    }
                    bm.matches() -> {
                        val depth = bm.group(1).orEmpty().length / 2
                        val dot = if (depth % 2 == 0) "•" else "◦"
                        Triple(bm.group(1).orEmpty().length, dot, bm.group(3).orEmpty())
                    }
                    else -> {
                        Triple(nm.group(1).orEmpty().length, "${nm.group(2)}.", nm.group(3).orEmpty())
                    }
                }
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    val leftPad = dp((indentSpaces / 2).coerceAtMost(4) * 14 + 2)
                    setPadding(leftPad, dp(2), 0, dp(3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                row.addView(TextView(ctx).apply {
                    text = marker
                    setTextColor(p.listBullet)
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                })
                row.addView(TextView(ctx).apply {
                    text = renderInline(content, p)
                    setTextColor(textPrimary)
                    textSize = 14.5f
                    setLineSpacing(dp(3).toFloat(), 1.1f)
                    setTextIsSelectable(true)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                container.addView(row)
                i++
                continue
            }

            // Regular paragraph line
            if (paraBuf.isNotEmpty()) paraBuf.append('\n')
            paraBuf.append(line)
            i++
        }
        flushParagraph()
    }

    private fun isTableSeparator(line: String): Boolean {
        val t = line.trim().removePrefix("|").removeSuffix("|")
        if (!t.contains("-")) return false
        return t.split("|").all { cell ->
            val c = cell.trim()
            c.isNotEmpty() && c.all { it == '-' || it == ':' }
        }
    }

    private fun splitTableRow(line: String): List<String> {
        return line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
    }

    private fun buildTableView(
        ctx: Context,
        headers: List<String>,
        rows: List<List<String>>,
        p: Palette,
        textPrimary: Int,
        dp: (Int) -> Int
    ): View {
        val hsv = HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(10) }
        }
        val table = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setStroke(dp(1), p.tableBorder)
                cornerRadius = dp(8).toFloat()
            }
        }
        val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
        fun makeRow(cells: List<String>, isHeader: Boolean): LinearLayout {
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                if (isHeader) setBackgroundColor(p.tableHeaderBg)
                for (c in 0 until colCount) {
                    val cellText = cells.getOrElse(c) { "" }
                    addView(TextView(ctx).apply {
                        text = renderInline(cellText, p)
                        setTextColor(textPrimary)
                        textSize = 13f
                        if (isHeader) setTypeface(null, Typeface.BOLD)
                        setPadding(dp(10), dp(7), dp(10), dp(7))
                        minWidth = dp(76)
                        setTextIsSelectable(true)
                    })
                    if (c < colCount - 1) {
                        addView(View(ctx).apply {
                            setBackgroundColor(p.tableBorder)
                            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
                        })
                    }
                }
            }
        }
        table.addView(makeRow(headers, true))
        for (r in rows) {
            table.addView(View(ctx).apply {
                setBackgroundColor(p.tableBorder)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            })
            table.addView(makeRow(r, false))
        }
        hsv.addView(table)
        return hsv
    }

    /** Renders inline Markdown (code, bold, italic, strike, link, ST macro, XML) cleanly into a Spannable. */
    private fun renderInline(raw: String, p: Palette): CharSequence {
        val out = SpannableStringBuilder()
        var idx = 0
        val len = raw.length

        while (idx < len) {
            val ch = raw[idx]

            // Inline code `...`
            if (ch == '`') {
                val close = raw.indexOf('`', idx + 1)
                if (close > idx + 1) {
                    val s = out.length
                    out.append(raw.substring(idx + 1, close))
                    out.setSpan(TypefaceSpan("monospace"), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(p.codeText), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(p.codeBg), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 1
                    continue
                }
            }

            // Bold+Italic ***...***
            if (raw.startsWith("***", idx)) {
                val close = raw.indexOf("***", idx + 3)
                if (close > idx + 3) {
                    val s = out.length
                    out.append(renderInline(raw.substring(idx + 3, close), p))
                    out.setSpan(StyleSpan(Typeface.BOLD_ITALIC), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 3
                    continue
                }
            }

            // Bold **...** or __...__
            if (raw.startsWith("**", idx) || raw.startsWith("__", idx)) {
                val delim = raw.substring(idx, idx + 2)
                val close = raw.indexOf(delim, idx + 2)
                if (close > idx + 2) {
                    val s = out.length
                    out.append(renderInline(raw.substring(idx + 2, close), p))
                    out.setSpan(StyleSpan(Typeface.BOLD), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 2
                    continue
                }
            }

            // Strikethrough ~~...~~
            if (raw.startsWith("~~", idx)) {
                val close = raw.indexOf("~~", idx + 2)
                if (close > idx + 2) {
                    val s = out.length
                    out.append(renderInline(raw.substring(idx + 2, close), p))
                    out.setSpan(StrikethroughSpan(), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 2
                    continue
                }
            }

            // Italic *...*
            if (ch == '*' && idx + 1 < len && raw[idx + 1] != ' ' && raw[idx + 1] != '*') {
                val close = raw.indexOf('*', idx + 1)
                if (close > idx + 1 && raw[close - 1] != ' ') {
                    val s = out.length
                    out.append(renderInline(raw.substring(idx + 1, close), p))
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 1
                    continue
                }
            }

            // Link [label](url)
            if (ch == '[') {
                val mid = raw.indexOf("](", idx + 1)
                if (mid > idx + 1) {
                    val close = raw.indexOf(')', mid + 2)
                    if (close > mid + 2) {
                        val s = out.length
                        out.append(raw.substring(idx + 1, mid))
                        out.setSpan(ForegroundColorSpan(p.link), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(UnderlineSpan(), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        idx = close + 1
                        continue
                    }
                }
            }

            // ST macro {{...}}
            if (raw.startsWith("{{", idx)) {
                val close = raw.indexOf("}}", idx + 2)
                if (close > idx + 2) {
                    val s = out.length
                    out.append(raw.substring(idx, close + 2))
                    out.setSpan(ForegroundColorSpan(p.macroText), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(p.macroBg), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    idx = close + 2
                    continue
                }
            }

            // XML tag <tag>
            if (ch == '<') {
                val close = raw.indexOf('>', idx + 1)
                if (close in (idx + 2)..(idx + 48)) {
                    val candidate = raw.substring(idx, close + 1)
                    if (RE_XML_TAG.matcher(candidate).matches()) {
                        val s = out.length
                        out.append(candidate)
                        out.setSpan(ForegroundColorSpan(p.xmlTag), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        idx = close + 1
                        continue
                    }
                }
            }

            out.append(ch)
            idx++
        }
        return out
    }
}

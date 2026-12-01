package com.stvault.app.ui.detail

import com.stvault.app.core.ParsedWorldBook
import com.stvault.app.core.ParsedWorldEntry
import com.stvault.app.model.WorldBookRecord
import com.stvault.app.ui.CodeEditorActivity

/**
 * Dedicated detail list builder for standalone World Books and shared World Info entry formatting.
 */
object WorldBookDetailBuilder {

    fun build(
        rec: WorldBookRecord,
        parsed: ParsedWorldBook,
        activeTabKey: String,
        query: String,
        onOpenSingleItemEditor: (module: String, title: String, itemType: String, itemKey: String, itemIndex: Int) -> Unit
    ): List<DetailItem> {
        val out = mutableListOf<DetailItem>()
        val approxTokens = (rec.totalChars / 2.2).toInt()
        val tokStr = if (approxTokens >= 1000) String.format("%.1fk tokens", approxTokens / 1000.0) else "$approxTokens tokens"
        val meta = buildString {
            append("${rec.entryCount} 条目 · 常驻 ${rec.constantCount} · 约 $tokStr")
            if (rec.originCardName.isNotEmpty()) append(" · 来自 ${rec.originCardName}")
            if (rec.categories.isNotEmpty()) append("\n分类：${rec.categories.joinToString(" / ")}")
        }
        out.add(DetailItem.CompactSummary(meta))

        val filtered = filterWorldEntries(parsed.entries, activeTabKey, query)
        if (filtered.isEmpty()) {
            out.add(DetailItem.CompactSummary("没有匹配的条目"))
        } else {
            out.addAll(filtered.map { e ->
                toEntryItem(e) {
                    onOpenSingleItemEditor(
                        CodeEditorActivity.MODULE_WORLDBOOK,
                        e.title.ifBlank { "世界书条目" },
                        CodeEditorActivity.ITEM_WB_ENTRY,
                        e.title,
                        e.uid
                    )
                }
            })
        }
        return out
    }

    fun filterWorldEntries(entries: List<ParsedWorldEntry>, filter: String, q: String): List<ParsedWorldEntry> {
        return entries.filter { e ->
            val modeOk = when (filter) {
                "constant" -> e.constant
                "selective" -> !e.constant && e.enabled
                "disabled" -> !e.enabled
                else -> true
            }
            if (!modeOk) return@filter false
            if (q.isEmpty()) return@filter true
            e.title.lowercase().contains(q) ||
                e.content.lowercase().contains(q) ||
                e.keys.any { it.lowercase().contains(q) }
        }
    }

    fun toEntryItem(e: ParsedWorldEntry, onEdit: (() -> Unit)? = null): DetailItem.CollapsibleEntry {
        val dot = when {
            !e.enabled -> DetailRenderConstants.DOT_GRAY
            e.constant -> DetailRenderConstants.DOT_BLUE
            else -> DetailRenderConstants.DOT_GREEN
        }
        val posBadge = e.formatPositionBadge()
        val keyLine = buildString {
            append("$posBadge · 顺序 ${e.order}")
            if (e.keys.isNotEmpty()) {
                append(" · ")
                append(e.keys.take(5).joinToString("、"))
            }
        }
        return DetailItem.CollapsibleEntry(
            title = e.title,
            subtitle = keyLine,
            body = e.content.ifBlank { "（空条目）" },
            dotColor = dot,
            dimmed = !e.enabled,
            entryKey = "wb:${e.uid}",
            onEdit = onEdit
        )
    }
}

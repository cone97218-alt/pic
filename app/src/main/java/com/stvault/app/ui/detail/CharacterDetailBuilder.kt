package com.stvault.app.ui.detail

import android.content.Context
import com.stvault.app.core.ParsedCharacterCard
import com.stvault.app.core.ResourceLibraryRepository
import com.stvault.app.core.VaultRepository
import com.stvault.app.model.CacheStatus
import com.stvault.app.model.CharacterRecord
import com.stvault.app.ui.CodeEditorActivity
import com.stvault.app.ui.ComponentPreviewActivity

/**
 * Dedicated detail list builder for Character Cards (overview, greetings, embedded book, scripts, URLs).
 */
object CharacterDetailBuilder {

    fun build(
        ctx: Context,
        rec: CharacterRecord,
        parsed: ParsedCharacterCard?,
        activeTabKey: String,
        query: String,
        libRepo: ResourceLibraryRepository,
        vaultRepo: VaultRepository,
        onExtractEmbeddedWorldBook: () -> Unit,
        onOpenSingleItemEditor: (module: String, title: String, itemType: String, itemKey: String, itemIndex: Int) -> Unit
    ): List<DetailItem> {
        val out = mutableListOf<DetailItem>()

        if (activeTabKey == "overview") {
            val coverFile = if (rec.isPng) libRepo.getCharacterFile(rec).takeIf { it.exists() } else null
            val sub = buildString {
                append(rec.spec.uppercase())
                if (rec.versionTag.isNotEmpty()) append(" · ${rec.versionTag}")
                append(" · ${DetailRenderConstants.formatBytes(rec.fileSize)}")
                if (rec.categories.isNotEmpty()) {
                    append("\n分类：${rec.categories.joinToString(" / ")}")
                }
            }
            out.add(DetailItem.CharHeader(rec.name, sub, rec.tags.take(6), coverFile))
            if (parsed != null) {
                fun editCharField(label: String, key: String) = {
                    onOpenSingleItemEditor(CodeEditorActivity.MODULE_CHARACTER, label, CodeEditorActivity.ITEM_CHAR_FIELD, key, -1)
                }
                if (parsed.description.isNotBlank()) out.add(DetailItem.TextBlock("角色设定", parsed.description, false, onEdit = editCharField("角色设定", "description")))
                if (parsed.personality.isNotBlank()) out.add(DetailItem.TextBlock("性格摘要", parsed.personality, false, onEdit = editCharField("性格摘要", "personality")))
                if (parsed.scenario.isNotBlank()) out.add(DetailItem.TextBlock("情景设定", parsed.scenario, false, onEdit = editCharField("情景设定", "scenario")))
                if (parsed.creatorNotes.isNotBlank()) out.add(DetailItem.TextBlock("说明备注", parsed.creatorNotes, false, onEdit = editCharField("说明备注", "creator_notes")))
                if (parsed.systemPrompt.isNotBlank()) out.add(DetailItem.TextBlock("系统提示词", parsed.systemPrompt, false, onEdit = editCharField("系统提示词", "system_prompt")))
                if (parsed.mesExample.isNotBlank()) out.add(DetailItem.TextBlock("对话示例", parsed.mesExample, false, onEdit = editCharField("对话示例", "mes_example")))
            }
        } else if (activeTabKey == "greetings" && parsed != null) {
            val allGreetings = listOf("默认开场白" to parsed.firstMes) +
                parsed.alternateGreetings.mapIndexed { i, g -> "备用开场白 #${i + 1}" to g }
            val rules = parsed.embeddedRegexScripts.map {
                Triple(it.findRegex, it.replaceString, it.disabled)
            }
            out.add(
                DetailItem.ActionStrip(
                    leftText = "共 ${allGreetings.size} 条开场白",
                    actionLabel = "酒馆渲染预览"
                ) {
                    ComponentPreviewActivity.openCharacterGreeting(
                        ctx, rec.id, rec.name, parsed.firstMes, rules, allGreetings, 0
                    )
                }
            )
            out.add(
                DetailItem.TextBlock(
                    title = "默认开场白",
                    body = parsed.firstMes.ifBlank { "（空）" },
                    compact = false,
                    defaultPreviewChars = DetailRenderConstants.GREETING_PREVIEW_CHARS,
                    onPreview = {
                        ComponentPreviewActivity.openCharacterGreeting(
                            ctx, rec.id, rec.name, parsed.firstMes, rules, allGreetings, 0
                        )
                    },
                    onEdit = {
                        onOpenSingleItemEditor(
                            CodeEditorActivity.MODULE_CHARACTER, "默认开场白",
                            CodeEditorActivity.ITEM_CHAR_FIELD, "first_mes", -1
                        )
                    }
                )
            )
            parsed.alternateGreetings.forEachIndexed { idx, g ->
                out.add(
                    DetailItem.TextBlock(
                        title = "备用开场白 #${idx + 1}",
                        body = g,
                        compact = false,
                        defaultPreviewChars = DetailRenderConstants.GREETING_PREVIEW_CHARS,
                        onPreview = {
                            ComponentPreviewActivity.openCharacterGreeting(
                                ctx, rec.id, rec.name, g, rules, allGreetings, idx + 1
                            )
                        },
                        onEdit = {
                            onOpenSingleItemEditor(
                                CodeEditorActivity.MODULE_CHARACTER, "备用开场白 #${idx + 1}",
                                CodeEditorActivity.ITEM_CHAR_ALT_GREETING, "", idx
                            )
                        }
                    )
                )
            }
        } else if (activeTabKey == "book" && parsed?.embeddedWorldBook != null) {
            val book = parsed.embeddedWorldBook
            out.add(
                DetailItem.ActionStrip(
                    leftText = "${book.name} · ${book.entries.size} 条目",
                    actionLabel = "抽离为独立世界书",
                    onAction = onExtractEmbeddedWorldBook
                )
            )
            val filtered = WorldBookDetailBuilder.filterWorldEntries(book.entries, "all", query)
            out.addAll(filtered.map { e ->
                WorldBookDetailBuilder.toEntryItem(e) {
                    onOpenSingleItemEditor(
                        CodeEditorActivity.MODULE_CHARACTER,
                        e.title.ifBlank { "内置世界书条目" },
                        CodeEditorActivity.ITEM_CHAR_WB_ENTRY,
                        e.title,
                        e.uid
                    )
                }
            })
        } else if (activeTabKey == "scripts" && parsed != null) {
            if (parsed.embeddedRegexScripts.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("内嵌正则 (${parsed.embeddedRegexScripts.size})"))
                for (r in parsed.embeddedRegexScripts) {
                    val dot = if (r.disabled) DetailRenderConstants.DOT_GRAY else DetailRenderConstants.DOT_GREEN
                    out.add(
                        DetailItem.CollapsibleEntry(
                            title = r.name,
                            subtitle = "正则 · ${r.findRegex.take(60)}",
                            body = "查找正则：\n${r.findRegex}\n\n替换内容：\n${r.replaceString}",
                            dotColor = dot,
                            entryKey = "rx:${r.name}",
                            onPreview = {
                                ComponentPreviewActivity.openRegex(
                                    ctx, r.name, r.findRegex, r.replaceString, r.rawJson, parsed.firstMes
                                )
                            }
                        )
                    )
                }
            }
            if (parsed.embeddedHelperScripts.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("内嵌酒馆助手脚本 (${parsed.embeddedHelperScripts.size})"))
                for (h in parsed.embeddedHelperScripts) {
                    val dot = if (h.enabled) DetailRenderConstants.DOT_GREEN else DetailRenderConstants.DOT_GRAY
                    val body = buildString {
                        if (h.info.isNotBlank()) append("${h.info}\n\n")
                        append(h.content)
                    }
                    out.add(
                        DetailItem.CollapsibleEntry(
                            title = h.name,
                            subtitle = h.info.ifBlank { "酒馆助手脚本" },
                            body = body,
                            dotColor = dot,
                            entryKey = "hs:${h.name}",
                            onPreview = {
                                ComponentPreviewActivity.openHelper(ctx, h.name, h.content, h.rawJson)
                            }
                        )
                    )
                }
            }
            val linked = libRepo.getComponentsLinkedTo("character", rec.id)
            if (linked.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("已关联外部组件 (${linked.size})"))
                for (c in linked) {
                    out.add(DetailItem.TextBlock(c.name, c.summary, true))
                }
            }
        } else if (activeTabKey == "urls") {
            val records = vaultRepo.getUrlRecordsForUrls(rec.urls)
            for (u in records) {
                val status = when (u.status) {
                    CacheStatus.OK -> "已缓存 · ${DetailRenderConstants.formatBytes(u.size)}"
                    CacheStatus.ERROR -> "失败 · ${u.error}"
                    CacheStatus.IGNORED -> "已忽略"
                    CacheStatus.PENDING -> "待缓存"
                }
                out.add(DetailItem.TextBlock(status, u.url, true))
            }
        }
        return out
    }
}

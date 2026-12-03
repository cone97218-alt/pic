package com.stvault.app.ui.detail

import android.content.Context
import com.stvault.app.core.ParsedPreset
import com.stvault.app.core.ParsedPresetPrompt
import com.stvault.app.core.ResourceLibraryRepository
import com.stvault.app.model.PresetRecord
import com.stvault.app.ui.CodeEditorActivity
import com.stvault.app.ui.ComponentPreviewActivity

/**
 * Dedicated detail list builder for Presets (parameters, grouped prompts, unlinked entries,
 * simulated sent view with ST macro evaluation, and embedded scripts).
 */
object PresetDetailBuilder {

    fun build(
        ctx: Context,
        rec: PresetRecord,
        parsed: ParsedPreset,
        activeTabKey: String,
        query: String,
        collapsedPresetGroups: MutableSet<String>,
        libRepo: ResourceLibraryRepository,
        onRebuildList: () -> Unit,
        onJumpToPrompt: (identifier: String) -> Unit,
        onOpenSingleItemEditor: (module: String, title: String, itemType: String, itemKey: String, itemIndex: Int) -> Unit
    ): List<DetailItem> {
        val out = mutableListOf<DetailItem>()

        val params = listOfNotNull(
            parsed.temperature?.let { "Temp" to String.format("%.2f", it) },
            parsed.topP?.let { "Top-P" to String.format("%.2f", it) },
            parsed.maxTokens?.let { "MaxTok" to it.toString() },
            parsed.maxContext?.let { "Context" to it.toString() }
        )
        if (params.isNotEmpty()) {
            out.add(DetailItem.ParamRow(params))
        }

        if (activeTabKey == "prompts") {
            val linkedPrompts = parsed.prompts.filter { it.linked }
            val groupById = parsed.promptGroups.associateBy { it.id }
            val hasGroups = groupById.isNotEmpty() && parsed.promptGroupMap.isNotEmpty()
            if (hasGroups) {
                out.add(DetailItem.CompactSummary("已连接 ${linkedPrompts.size} 条 · 分组 ${parsed.promptGroups.size} 组"))
                val membersByGroup = LinkedHashMap<String, MutableList<Pair<Int, ParsedPresetPrompt>>>()
                linkedPrompts.forEachIndexed { idx, p ->
                    val gid = parsed.promptGroupMap[p.identifier]
                    if (gid != null && gid in groupById) {
                        membersByGroup.getOrPut(gid) { mutableListOf() }.add(idx to p)
                    }
                }
                val emittedGroups = HashSet<String>()
                linkedPrompts.forEachIndexed { idx, p ->
                    val gid = parsed.promptGroupMap[p.identifier]
                    if (gid != null && gid in groupById) {
                        if (!emittedGroups.add(gid)) return@forEachIndexed
                        val grp = groupById[gid]!!
                        val allMembers = membersByGroup[gid].orEmpty()
                        val matchedMembers = if (query.isEmpty()) allMembers else allMembers.filter { (_, mp) ->
                            grp.name.lowercase().contains(query) ||
                                mp.name.lowercase().contains(query) ||
                                mp.content.lowercase().contains(query)
                        }
                        if (matchedMembers.isEmpty()) return@forEachIndexed
                        val collapsed = query.isEmpty() && (gid in collapsedPresetGroups)
                        val enabledCount = allMembers.count { it.second.enabled }
                        out.add(
                            DetailItem.GroupHeader(
                                title = grp.name,
                                subtitle = "${enabledCount}/${allMembers.size} 启用" + if (!grp.enabled) " · 组已禁用" else "",
                                enabled = grp.enabled,
                                collapsed = collapsed
                            ) {
                                if (gid in collapsedPresetGroups) collapsedPresetGroups.remove(gid)
                                else collapsedPresetGroups.add(gid)
                                onRebuildList()
                            }
                        )
                        if (!collapsed) {
                            for ((mIdx, mp) in matchedMembers) {
                                out.add(buildPromptItem(mIdx, mp, groupEnabled = grp.enabled, onOpenSingleItemEditor))
                            }
                        }
                    } else {
                        if (query.isNotEmpty() && !p.name.lowercase().contains(query) && !p.content.lowercase().contains(query)) {
                            return@forEachIndexed
                        }
                        out.add(buildPromptItem(idx, p, groupEnabled = true, onOpenSingleItemEditor))
                    }
                }
            } else {
                val list = if (query.isEmpty()) linkedPrompts else linkedPrompts.filter {
                    it.name.lowercase().contains(query) || it.content.lowercase().contains(query)
                }
                list.forEachIndexed { idx, p ->
                    out.add(buildPromptItem(idx, p, groupEnabled = true, onOpenSingleItemEditor))
                }
            }
        } else if (activeTabKey == "unlinked") {
            val unlinkedPrompts = parsed.prompts.filter { !it.linked }
            out.add(DetailItem.CompactSummary("未连接条目（${unlinkedPrompts.size} 条）不在酒馆发送队列中，不会随对话发送"))
            val list = if (query.isEmpty()) unlinkedPrompts else unlinkedPrompts.filter {
                it.name.lowercase().contains(query) || it.content.lowercase().contains(query)
            }
            if (list.isEmpty()) {
                out.add(DetailItem.CompactSummary("没有匹配的未连接条目"))
            } else {
                list.forEachIndexed { idx, p ->
                    val editCb: (() -> Unit)? = if (!p.isMarker) {
                        {
                            onOpenSingleItemEditor(
                                CodeEditorActivity.MODULE_PRESET,
                                p.name.ifBlank { "未连接条目 #${idx + 1}" },
                                CodeEditorActivity.ITEM_PRESET_PROMPT,
                                p.identifier,
                                idx
                            )
                        }
                    } else null
                    out.add(
                        DetailItem.CollapsibleEntry(
                            title = p.name.ifBlank { p.identifier },
                            subtitle = "未连接 · ${p.role} · ${p.content.length} 字",
                            body = p.content.ifBlank { "（空内容）" },
                            dotColor = DetailRenderConstants.DOT_GRAY,
                            dimmed = true,
                            onEdit = editCb,
                            entryKey = p.identifier
                        )
                    )
                }
            }
        } else if (activeTabKey == "sent") {
            val sent = computeSentPrompts(parsed)
            val localVars = HashMap<String, String>()
            val globalVars = HashMap<String, String>()
            val renderedList = mutableListOf<Triple<ParsedPresetPrompt, String, Boolean>>()
            var silentVarEntries = 0
            for (p in sent) {
                if (p.isMarker) {
                    renderedList.add(Triple(p, markerLabel(p.identifier), true))
                } else {
                    val evaluated = evaluateStMacros(p.content, localVars, globalVars)
                    if (evaluated.isBlank()) {
                        silentVarEntries++
                    } else {
                        renderedList.add(Triple(p, evaluated, false))
                    }
                }
            }
            val totalChars = renderedList.filter { !it.third }.sumOf { it.second.length }
            val approxTokens = (totalChars / 2.2).toInt()
            val tokStr = if (approxTokens >= 1000) String.format("%.1fk", approxTokens / 1000.0) else "$approxTokens"
            val summaryNote = buildString {
                append("模拟实际发送 · 有效 ${renderedList.size} 段 · 约 $totalChars 字（≈ $tokStr tokens）")
                if (silentVarEntries > 0) append(" · 已求值 $silentVarEntries 个变量/注释条目")
            }
            out.add(DetailItem.CompactSummary(summaryNote))

            val filtered = if (query.isEmpty()) renderedList else renderedList.filter { (p, txt, _) ->
                p.name.lowercase().contains(query) || txt.lowercase().contains(query)
            }
            if (filtered.isEmpty()) {
                out.add(DetailItem.CompactSummary("没有匹配的发送内容"))
            } else {
                filtered.forEachIndexed { idx, (p, evaluatedText, isMarker) ->
                    out.add(
                        DetailItem.SentSegment(
                            index = idx + 1,
                            identifier = p.identifier,
                            role = if (isMarker) "INJECT" else p.role.uppercase(),
                            sourceName = if (isMarker) markerLabel(p.identifier) else p.name.ifBlank { p.identifier },
                            content = evaluatedText,
                            isMarker = isMarker,
                            onJumpToEntry = { onJumpToPrompt(p.identifier) },
                            onEdit = if (!isMarker) {
                                {
                                    onOpenSingleItemEditor(
                                        CodeEditorActivity.MODULE_PRESET,
                                        p.name.ifBlank { "提示词" },
                                        CodeEditorActivity.ITEM_PRESET_PROMPT,
                                        p.identifier,
                                        idx
                                    )
                                }
                            } else null
                        )
                    )
                }
            }
        } else {
            if (parsed.embeddedRegexScripts.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("预设自带正则 (${parsed.embeddedRegexScripts.size})"))
                for (r in parsed.embeddedRegexScripts) {
                    val dot = if (r.disabled) DetailRenderConstants.DOT_GRAY else DetailRenderConstants.DOT_GREEN
                    out.add(
                        DetailItem.CollapsibleEntry(
                            title = r.name,
                            subtitle = r.findRegex.take(70),
                            body = "查找正则：\n${r.findRegex}\n\n替换内容：\n${r.replaceString}",
                            dotColor = dot,
                            entryKey = "rx:${r.name}",
                            onPreview = {
                                ComponentPreviewActivity.openRegex(ctx, r.name, r.findRegex, r.replaceString, r.rawJson)
                            }
                        )
                    )
                }
            }
            if (parsed.embeddedHelperScripts.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("预设自带酒馆助手脚本 (${parsed.embeddedHelperScripts.size})"))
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
                                ComponentPreviewActivity.openHelper(ctx, h.name, h.content, h.rawJson, presetId = rec.id)
                            }
                        )
                    )
                }
            }
            val linked = libRepo.getComponentsLinkedTo("preset", rec.id)
            if (linked.isNotEmpty()) {
                out.add(DetailItem.SectionTitle("外部关联组件 (${linked.size})"))
                for (c in linked) {
                    out.add(DetailItem.TextBlock(c.name, c.summary, true))
                }
            }
        }
        return out
    }

    private fun buildPromptItem(
        idx: Int,
        p: ParsedPresetPrompt,
        groupEnabled: Boolean,
        onOpenSingleItemEditor: (module: String, title: String, itemType: String, itemKey: String, itemIndex: Int) -> Unit
    ): DetailItem.CollapsibleEntry {
        val active = p.enabled && groupEnabled
        val dot = if (active) DetailRenderConstants.DOT_GREEN else DetailRenderConstants.DOT_GRAY
        val sub = buildString {
            append("#${idx + 1} · ${p.role}")
            if (p.isMarker) append(" · 系统占位")
            if (!groupEnabled) append(" · 组已禁用")
        }
        val body = if (p.isMarker && p.content.isBlank()) markerLabel(p.identifier) else p.content.ifBlank { "（空内容）" }
        val editCb: (() -> Unit)? = if (!p.isMarker) {
            {
                onOpenSingleItemEditor(
                    CodeEditorActivity.MODULE_PRESET,
                    p.name.ifBlank { "提示词 #${idx + 1}" },
                    CodeEditorActivity.ITEM_PRESET_PROMPT,
                    p.identifier,
                    idx
                )
            }
        } else null
        return DetailItem.CollapsibleEntry(
            title = p.name,
            subtitle = sub,
            body = body,
            dotColor = dot,
            dimmed = !active || p.isMarker,
            onEdit = editCb,
            entryKey = p.identifier
        )
    }

    fun evaluateStMacros(
        raw: String,
        localVars: MutableMap<String, String>,
        globalVars: MutableMap<String, String>
    ): String {
        var s = raw
        s = Regex("""\{\{//[\s\S]*?\}\}""").replace(s, "")
        s = Regex("""\{\{setvar::([^:}]+)::([\s\S]*?)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            localVars[m.groupValues[1].trim()] = m.groupValues[2]
            ""
        }
        s = Regex("""\{\{setglobalvar::([^:}]+)::([\s\S]*?)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            globalVars[m.groupValues[1].trim()] = m.groupValues[2]
            ""
        }
        s = Regex("""\{\{addvar::([^:}]+)::([\s\S]*?)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            val k = m.groupValues[1].trim()
            val v = m.groupValues[2]
            val prev = localVars[k].orEmpty()
            val pNum = prev.toDoubleOrNull()
            val vNum = v.toDoubleOrNull()
            localVars[k] = if (pNum != null && vNum != null) {
                val sum = pNum + vNum
                if (sum % 1.0 == 0.0) sum.toLong().toString() else sum.toString()
            } else prev + v
            ""
        }
        s = Regex("""\{\{getvar::([^}]+)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            localVars[m.groupValues[1].trim()].orEmpty()
        }
        s = Regex("""\{\{getglobalvar::([^}]+)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            globalVars[m.groupValues[1].trim()].orEmpty()
        }
        s = Regex("""\{\{random::([^}]+)\}\}""", RegexOption.IGNORE_CASE).replace(s) { m ->
            m.groupValues[1].split("::").firstOrNull().orEmpty()
        }
        s = s.replace("{{newline}}", "\n", ignoreCase = true)
            .replace("{{user}}", "User", ignoreCase = true)
            .replace("{{char}}", "Char", ignoreCase = true)
        s = Regex("""[ \t]*\r?\n?\{\{trim\}\}\r?\n?[ \t]*""", RegexOption.IGNORE_CASE).replace(s, "")
        return s.trim()
    }

    fun computeSentPrompts(parsed: ParsedPreset): List<ParsedPresetPrompt> {
        val groupEnabledMap = parsed.promptGroups.associate { it.id to it.enabled }
        return parsed.prompts.filter { p ->
            if (!p.linked || !p.enabled) return@filter false
            val gid = parsed.promptGroupMap[p.identifier]
            if (gid != null && groupEnabledMap[gid] == false) return@filter false
            p.isMarker || p.content.isNotBlank()
        }
    }

    fun markerLabel(identifier: String): String = when (identifier) {
        "worldInfoBefore" -> "【世界书 · 角色前】"
        "worldInfoAfter" -> "【世界书 · 角色后】"
        "personaDescription" -> "【用户人设】"
        "charDescription" -> "【角色设定】"
        "charPersonality" -> "【角色性格】"
        "scenario" -> "【情景设定】"
        "dialogueExamples" -> "【对话示例】"
        "chatHistory" -> "【聊天记录】"
        "enhanceDefinitions" -> "【增强定义】"
        else -> "【系统占位 · $identifier】"
    }
}

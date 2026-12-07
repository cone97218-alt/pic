package com.stvault.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.stvault.app.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ResourceLibraryRepository private constructor(private val appContext: Context) {

    private val lock = Any()
    private val vaultRepo = VaultRepository.getInstance(appContext)
    private val vaultDir: File = vaultRepo.getVaultRootDir()

    val charactersDir: File = File(vaultDir, "characters")
    private val charThumbsDir: File = File(charactersDir, "thumbs")
    private val charsIndexFile: File = File(charactersDir, "index.json")

    val worldBooksDir: File = File(vaultDir, "worldbooks")
    private val booksIndexFile: File = File(worldBooksDir, "index.json")

    val presetsDir: File = File(vaultDir, "presets")
    private val presetsIndexFile: File = File(presetsDir, "index.json")

    val componentsDir: File = File(vaultDir, "components")
    private val compsIndexFile: File = File(componentsDir, "index.json")

    private val charactersMap = LinkedHashMap<String, CharacterRecord>()
    private val worldBooksMap = LinkedHashMap<String, WorldBookRecord>()
    private val presetsMap = LinkedHashMap<String, PresetRecord>()
    private val componentsMap = LinkedHashMap<String, ComponentRecord>()

    private val _countsFlow = MutableStateFlow(LibraryCounts())
    val countsFlow: StateFlow<LibraryCounts> = _countsFlow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    init {
        scope.launch {
            charactersDir.mkdirs()
            charThumbsDir.mkdirs()
            worldBooksDir.mkdirs()
            presetsDir.mkdirs()
            componentsDir.mkdirs()
            loadAllIndexes()
        }
    }

    private fun healTruncatedVersionTag(saved: String, autoVer: String): String {
        if (saved.isBlank()) return autoVer
        if (saved.startsWith("ST&", ignoreCase = true)) return saved
        if (autoVer.isNotBlank() && autoVer.startsWith("$saved.")) return autoVer
        return saved
    }

    private fun sha256Short(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).take(10).joinToString("") { "%02x".format(it) }
    }

    private fun loadAllIndexes() {
        synchronized(lock) {
            loadCharactersLocked()
            loadWorldBooksLocked()
            loadPresetsLocked()
            loadComponentsLocked()
            refreshCountsLocked()
            scheduleSqlSyncLocked()
        }
    }

    private fun scheduleSqlSyncLocked() {
        val chars = charactersMap.values.toList()
        val books = worldBooksMap.values.toList()
        val presets = presetsMap.values.toList()
        val comps = componentsMap.values.toList()
        AsyncDiskWriter.runSerialized {
            val db = VaultDatabase.getInstance(appContext)
            db.replaceModuleCharacters(chars)
            db.replaceModuleWorldBooks(books)
            db.replaceModulePresets(presets)
            db.replaceModuleComponents(comps)
        }
    }

    private fun refreshCountsLocked() {
        val charBytes = charactersMap.values.sumOf { it.fileSize }
        val bookBytes = worldBooksMap.values.sumOf { it.fileSize }
        val presetBytes = presetsMap.values.sumOf { it.fileSize }
        val compBytes = componentsMap.values.sumOf { it.fileSize }
        val assetBytes = vaultRepo.statsFlow.value.totalBytes
        _countsFlow.value = LibraryCounts(
            themes = vaultRepo.statsFlow.value.totalSources,
            characters = charactersMap.size,
            worldBooks = worldBooksMap.size,
            presets = presetsMap.size,
            components = componentsMap.size,
            totalStorageBytes = charBytes + bookBytes + presetBytes + compBytes + assetBytes
        )
    }

    fun refreshCounts() {
        synchronized(lock) { refreshCountsLocked() }
    }

    fun reloadFromDisk() {
        synchronized(lock) {
            charactersMap.clear()
            worldBooksMap.clear()
            presetsMap.clear()
            componentsMap.clear()
            charactersDir.mkdirs()
            charThumbsDir.mkdirs()
            worldBooksDir.mkdirs()
            presetsDir.mkdirs()
            componentsDir.mkdirs()
            loadCharactersLocked()
            loadWorldBooksLocked()
            loadPresetsLocked()
            loadComponentsLocked()
            refreshCountsLocked()
            scheduleSqlSyncLocked()
        }
    }

    // ==================== CHARACTERS MODULE ====================

    private fun loadCharactersLocked() {
        if (!charsIndexFile.exists()) return
        try {
            val arr = JSONArray(charsIndexFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cName = o.optString("name", "未命名角色")
                val cFileName = o.optString("fileName", "")
                val (autoSeries, autoVer) = VersionGrouper.extractSeriesAndVersion(cName.ifBlank { cFileName })
                val rec = CharacterRecord(
                    id = o.optString("id"),
                    name = cName,
                    fileName = cFileName,
                    creator = o.optString("creator", ""),
                    tags = readJsonStringList(o.optJSONArray("tags")),
                    categories = readJsonStringList(o.optJSONArray("categories")),
                    spec = o.optString("spec", "v2"),
                    isPng = o.optBoolean("isPng", true),
                    cardFile = o.optString("cardFile", ""),
                    thumbFile = o.optString("thumbFile", ""),
                    fileSize = o.optLong("fileSize", 0L),
                    hasEmbeddedBook = o.optBoolean("hasEmbeddedBook", false),
                    embeddedBookEntryCount = o.optInt("embeddedBookEntryCount", 0),
                    embeddedRegexCount = o.optInt("embeddedRegexCount", 0),
                    embeddedHelperCount = o.optInt("embeddedHelperCount", 0),
                    urls = readJsonStringList(o.optJSONArray("urls")),
                    contentHash = o.optString("contentHash", ""),
                    sourceType = o.optString("sourceType", "local"),
                    sourceRef = o.optString("sourceRef", ""),
                    seriesKey = o.optString("seriesKey", "").ifBlank { autoSeries },
                    seriesName = o.optString("seriesName", ""),
                    versionTag = healTruncatedVersionTag(o.optString("versionTag", ""), autoVer),
                    addedAt = o.optLong("addedAt", 0L)
                )
                if (rec.id.isNotEmpty()) charactersMap[rec.id] = rec
            }
        } catch (_: Exception) {
        }
    }

    private fun saveCharactersIndex() {
        val json = synchronized(lock) {
            val arr = JSONArray()
            for (c in charactersMap.values) {
                arr.put(JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("fileName", c.fileName)
                    put("creator", c.creator)
                    put("tags", JSONArray(c.tags))
                    put("categories", JSONArray(c.categories))
                    put("spec", c.spec)
                    put("isPng", c.isPng)
                    put("cardFile", c.cardFile)
                    put("thumbFile", c.thumbFile)
                    put("fileSize", c.fileSize)
                    put("hasEmbeddedBook", c.hasEmbeddedBook)
                    put("embeddedBookEntryCount", c.embeddedBookEntryCount)
                    put("embeddedRegexCount", c.embeddedRegexCount)
                    put("embeddedHelperCount", c.embeddedHelperCount)
                    put("urls", JSONArray(c.urls))
                    put("contentHash", c.contentHash)
                    put("sourceType", c.sourceType)
                    put("sourceRef", c.sourceRef)
                    put("seriesKey", c.seriesKey)
                    if (c.seriesName.isNotEmpty()) put("seriesName", c.seriesName)
                    put("versionTag", c.versionTag)
                    put("addedAt", c.addedAt)
                })
            }
            refreshCountsLocked()
            arr.toString()
        }
        atomicWrite(charsIndexFile, json)
        val snap = synchronized(lock) { charactersMap.values.toList() }
        AsyncDiskWriter.runSerialized { VaultDatabase.getInstance(appContext).replaceModuleCharacters(snap) }
    }

    fun getCharacterFile(rec: CharacterRecord): File = File(charactersDir, rec.cardFile)
    fun getCharacterThumbFile(rec: CharacterRecord): File? {
        if (rec.thumbFile.isBlank()) return null
        val f = File(charThumbsDir, rec.thumbFile)
        return if (f.exists()) f else null
    }

    fun getCharacterById(id: String): CharacterRecord? = synchronized(lock) { charactersMap[id] }

    fun parseCharacterDetail(rec: CharacterRecord): ParsedCharacterCard? {
        val file = getCharacterFile(rec)
        if (!file.exists()) return null
        return try {
            val rawJson = if (rec.isPng) {
                CharacterCardParser.extractJsonFromPng(file.readBytes()) ?: return null
            } else {
                file.readText(Charsets.UTF_8)
            }
            CharacterCardParser.parseJson(rawJson, rec.name)
        } catch (_: Exception) {
            null
        }
    }

    fun setCharacterCategories(charId: String, categories: List<String>) {
        synchronized(lock) {
            val cur = charactersMap[charId] ?: return
            charactersMap[charId] = cur.copy(categories = categories.distinct())
        }
        saveCharactersIndex()
    }

    fun getCharactersInSeries(seriesKey: String): List<CharacterRecord> = synchronized(lock) {
        if (seriesKey.isBlank()) return emptyList()
        charactersMap.values.filter { it.seriesKey == seriesKey }
    }

    fun deltaUpdateCharacterSeriesCategories(seriesKey: String, added: Set<String>, removed: Set<String>): Int {
        if (seriesKey.isBlank()) return 0
        var count = 0
        synchronized(lock) {
            for ((id, cur) in charactersMap) {
                if (cur.seriesKey == seriesKey) {
                    val next = ((cur.categories - removed) + added).distinct()
                    charactersMap[id] = cur.copy(categories = next)
                    count++
                }
            }
        }
        if (count > 0) saveCharactersIndex()
        return count
    }

    fun batchDeltaUpdateCharacterCategories(ids: List<String>, added: Set<String>, removed: Set<String>) {
        if (ids.isEmpty() || (added.isEmpty() && removed.isEmpty())) return
        synchronized(lock) {
            for (id in ids) {
                val cur = charactersMap[id] ?: continue
                val next = ((cur.categories - removed) + added).distinct()
                charactersMap[id] = cur.copy(categories = next)
            }
        }
        saveCharactersIndex()
    }

    fun renameCharacterCategoryPrefix(oldPath: String, newPath: String): Int {
        if (oldPath.isBlank() || newPath.isBlank() || oldPath == newPath) return 0
        var changed = 0
        synchronized(lock) {
            for ((id, cur) in charactersMap) {
                if (cur.categories.any { it == oldPath || it.startsWith("$oldPath/") }) {
                    val next = cur.categories.map { cat ->
                        when {
                            cat == oldPath -> newPath
                            cat.startsWith("$oldPath/") -> (newPath + cat.removePrefix(oldPath))
                                .split("/").filter { it.isNotBlank() }.take(3).joinToString("/")
                            else -> cat
                        }
                    }.distinct()
                    charactersMap[id] = cur.copy(categories = next)
                    changed++
                }
            }
        }
        if (changed > 0) saveCharactersIndex()
        return changed
    }

    fun removeCharacterCategoryPrefix(oldPath: String): Int {
        if (oldPath.isBlank()) return 0
        var changed = 0
        synchronized(lock) {
            for ((id, cur) in charactersMap) {
                val next = cur.categories.filterNot { it == oldPath || it.startsWith("$oldPath/") }
                if (next.size != cur.categories.size) {
                    charactersMap[id] = cur.copy(categories = next)
                    changed++
                }
            }
        }
        if (changed > 0) saveCharactersIndex()
        return changed
    }

    fun batchSetCharacterCategories(ids: List<String>, categories: List<String>, append: Boolean) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            for (id in ids) {
                val cur = charactersMap[id] ?: continue
                val next = if (append) (cur.categories + categories).distinct() else categories.distinct()
                charactersMap[id] = cur.copy(categories = next)
            }
        }
        saveCharactersIndex()
    }

    fun mergeCharacterVersions(ids: List<String>, seriesName: String) {
        if (ids.size < 2) return
        val clean = seriesName.trim()
        val key = VersionGrouper.extractSeriesAndVersion(clean).first
        synchronized(lock) {
            for (id in ids) {
                val cur = charactersMap[id] ?: continue
                charactersMap[id] = cur.copy(seriesKey = key, seriesName = clean)
            }
        }
        saveCharactersIndex()
    }

    fun mergeWorldBookVersions(ids: List<String>, seriesName: String) {
        if (ids.size < 2) return
        val clean = seriesName.trim()
        val key = VersionGrouper.extractSeriesAndVersion(clean).first
        synchronized(lock) {
            for (id in ids) {
                val cur = worldBooksMap[id] ?: continue
                worldBooksMap[id] = cur.copy(seriesKey = key, seriesName = clean)
            }
        }
        saveWorldBooksIndex()
    }

    fun mergePresetVersions(ids: List<String>, seriesName: String) {
        if (ids.size < 2) return
        val clean = seriesName.trim()
        val key = VersionGrouper.extractSeriesAndVersion(clean).first
        synchronized(lock) {
            for (id in ids) {
                val cur = presetsMap[id] ?: continue
                presetsMap[id] = cur.copy(seriesKey = key, seriesName = clean)
            }
        }
        savePresetsIndex()
    }

    fun mergeComponentVersions(ids: List<String>, seriesName: String) {
        if (ids.size < 2) return
        val clean = seriesName.trim()
        val key = VersionGrouper.extractSeriesAndVersion(clean).first
        synchronized(lock) {
            for (id in ids) {
                val cur = componentsMap[id] ?: continue
                componentsMap[id] = cur.copy(seriesKey = key, seriesName = clean)
            }
        }
        saveComponentsIndex()
    }

    fun renameSeries(module: String, seriesKey: String, newSeriesName: String): Boolean {
        val clean = newSeriesName.trim()
        if (seriesKey.isBlank() || clean.isEmpty()) return false
        when (module) {
            "characters" -> {
                synchronized(lock) {
                    charactersMap.entries.forEach { (id, cur) ->
                        if (cur.seriesKey == seriesKey) charactersMap[id] = cur.copy(seriesName = clean)
                    }
                }
                saveCharactersIndex()
            }
            "worldbooks" -> {
                synchronized(lock) {
                    worldBooksMap.entries.forEach { (id, cur) ->
                        if (cur.seriesKey == seriesKey) worldBooksMap[id] = cur.copy(seriesName = clean)
                    }
                }
                saveWorldBooksIndex()
            }
            "presets" -> {
                synchronized(lock) {
                    presetsMap.entries.forEach { (id, cur) ->
                        if (cur.seriesKey == seriesKey) presetsMap[id] = cur.copy(seriesName = clean)
                    }
                }
                savePresetsIndex()
            }
            "components" -> {
                synchronized(lock) {
                    componentsMap.entries.forEach { (id, cur) ->
                        if (cur.seriesKey == seriesKey) componentsMap[id] = cur.copy(seriesName = clean)
                    }
                }
                saveComponentsIndex()
            }
            else -> return false
        }
        return true
    }

    // ==================== RENAME & GLOBAL ACCESS ====================

    fun renameCharacter(id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            val cur = charactersMap[id] ?: return false
            charactersMap[id] = cur.copy(name = clean)
        }
        saveCharactersIndex()
        return true
    }

    private fun renamedFileName(oldFileName: String, cleanName: String, defaultExt: String = ""): String {
        val ext = oldFileName.substringAfterLast('.', "").takeIf { oldFileName.contains('.') && it.length <= 8 }
            ?: defaultExt
        val safeStem = cleanName.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "item" }
        return if (ext.isNotEmpty()) "$safeStem.$ext" else safeStem
    }

    fun renameWorldBook(id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            val cur = worldBooksMap[id] ?: return false
            worldBooksMap[id] = cur.copy(
                name = clean,
                fileName = renamedFileName(cur.fileName, clean, "json")
            )
        }
        saveWorldBooksIndex()
        return true
    }

    fun renamePreset(id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            val cur = presetsMap[id] ?: return false
            presetsMap[id] = cur.copy(
                name = clean,
                fileName = renamedFileName(cur.fileName, clean, "json")
            )
        }
        savePresetsIndex()
        return true
    }

    fun renameComponent(id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            val cur = componentsMap[id] ?: return false
            componentsMap[id] = cur.copy(
                name = clean,
                fileName = renamedFileName(cur.fileName, clean)
            )
        }
        saveComponentsIndex()
        return true
    }

    fun updateCharacterVersionTag(id: String, newTag: String): Boolean {
        synchronized(lock) {
            val cur = charactersMap[id] ?: return false
            charactersMap[id] = cur.copy(versionTag = newTag.trim())
        }
        saveCharactersIndex()
        return true
    }

    fun updateWorldBookVersionTag(id: String, newTag: String): Boolean {
        synchronized(lock) {
            val cur = worldBooksMap[id] ?: return false
            worldBooksMap[id] = cur.copy(versionTag = newTag.trim())
        }
        saveWorldBooksIndex()
        return true
    }

    fun updatePresetVersionTag(id: String, newTag: String): Boolean {
        synchronized(lock) {
            val cur = presetsMap[id] ?: return false
            presetsMap[id] = cur.copy(versionTag = newTag.trim())
        }
        savePresetsIndex()
        return true
    }

    fun updateComponentVersionTag(id: String, newTag: String): Boolean {
        synchronized(lock) {
            val cur = componentsMap[id] ?: return false
            componentsMap[id] = cur.copy(versionTag = newTag.trim())
        }
        saveComponentsIndex()
        return true
    }

    fun getAllCharacters(): List<CharacterRecord> = synchronized(lock) {
        charactersMap.values.sortedByDescending { it.addedAt }
    }

    fun getAllWorldBooks(): List<WorldBookRecord> = synchronized(lock) {
        worldBooksMap.values.sortedByDescending { it.addedAt }
    }

    fun getAllPresets(): List<PresetRecord> = synchronized(lock) {
        presetsMap.values.sortedByDescending { it.addedAt }
    }

    fun getComponentById(id: String): ComponentRecord? = synchronized(lock) { componentsMap[id] }

    fun getAllComponents(): List<ComponentRecord> = synchronized(lock) {
        componentsMap.values.sortedByDescending { it.addedAt }
    }

    data class GlobalSearchHit(
        val module: String, // "themes" | "backgrounds" | "characters" | "worldbooks" | "presets" | "components"
        val id: String,
        val title: String,
        val subtitle: String,
        val badge: String,
        val targetTab: String = "",
        val targetKey: String = ""
    )

    data class ContentMatchResult(
        val reason: String,
        val targetTab: String,
        val targetKey: String
    )

    private data class SearchSection(
        val label: String,
        val text: String,
        val lower: String,
        val nameOnly: Boolean = false,
        val targetTab: String = "",
        val targetKey: String = ""
    )

    private data class CachedSearchDoc(
        val lastModified: Long,
        val sections: List<SearchSection>
    )

    private val searchDocCache = ConcurrentHashMap<String, CachedSearchDoc>()

    private fun trimSearchCacheIfNeeded() {
        if (searchDocCache.size > 450) {
            val keys = searchDocCache.keys.take(150)
            for (k in keys) searchDocCache.remove(k)
        }
    }

    private fun addSection(
        list: MutableList<SearchSection>,
        label: String,
        raw: String?,
        nameOnly: Boolean = false,
        targetTab: String = "",
        targetKey: String = ""
    ) {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return
        list.add(SearchSection(label, text, text.lowercase(), nameOnly, targetTab, targetKey))
    }

    private fun extractSnippet(text: String, lower: String, q: String): String {
        val idx = lower.indexOf(q)
        if (idx < 0) return ""
        val start = (idx - 12).coerceAtLeast(0)
        val end = (idx + q.length + 22).coerceAtMost(text.length)
        val raw = text.substring(start, end).replace(Regex("\\s+"), " ").trim()
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < text.length) "…" else ""
        return "$prefix$raw$suffix"
    }

    private fun matchSectionsWithTarget(sections: List<SearchSection>, q: String): ContentMatchResult? {
        for (sec in sections) {
            if (sec.lower.contains(q)) {
                val reason = if (sec.nameOnly) {
                    "${sec.label}：${sec.text.take(36)}"
                } else {
                    val snip = extractSnippet(sec.text, sec.lower, q)
                    if (snip.isNotEmpty()) "${sec.label}：$snip" else sec.label
                }
                return ContentMatchResult(reason, sec.targetTab, sec.targetKey)
            }
        }
        return null
    }

    private fun matchSections(sections: List<SearchSection>, q: String): String? =
        matchSectionsWithTarget(sections, q)?.reason

    fun findFirstMatchInResource(module: String, id: String, query: String): ContentMatchResult? {
        val q = query.trim().lowercase()
        if (q.length < 2) return null
        return when (module) {
            "preset" -> getPresetById(id)?.let { matchSectionsWithTarget(getPresetSearchDoc(it), q) }
            "worldbook" -> getWorldBookById(id)?.let { matchSectionsWithTarget(getWorldBookSearchDoc(it), q) }
            "character" -> getCharacterById(id)?.let { matchSectionsWithTarget(getCharacterSearchDoc(it), q) }
            else -> null
        }
    }

    fun isSearchIncludeCodeEnabled(): Boolean =
        appContext.getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE)
            .getBoolean("search_include_code", false)

    private fun getCharacterSearchDoc(c: CharacterRecord): List<SearchSection> {
        val f = getCharacterFile(c)
        if (!f.exists()) return emptyList()
        val lm = f.lastModified()
        val includeCode = isSearchIncludeCodeEnabled()
        val key = "char:${c.id}:$includeCode"
        searchDocCache[key]?.let { if (it.lastModified == lm) return it.sections }
        val parsed = parseCharacterDetail(c) ?: return emptyList()
        val secs = mutableListOf<SearchSection>()
        addSection(secs, "命中人设", parsed.description, targetTab = "overview")
        addSection(secs, "命中性格", parsed.personality, targetTab = "overview")
        addSection(secs, "命中场景", parsed.scenario, targetTab = "overview")
        addSection(secs, "命中开场白", parsed.firstMes, targetTab = "greetings", targetKey = "greet:0")
        parsed.alternateGreetings.forEachIndexed { idx, g ->
            addSection(secs, "命中备用开场白#${idx + 1}", g, targetTab = "greetings", targetKey = "greet:${idx + 1}")
        }
        addSection(secs, "命中对话示例", parsed.mesExample, targetTab = "overview")
        addSection(secs, "命中作者备注", parsed.creatorNotes, targetTab = "overview")
        addSection(secs, "命中系统提示词", parsed.systemPrompt, targetTab = "overview")
        parsed.embeddedWorldBook?.entries?.forEach { e ->
            val eName = e.title.ifBlank { e.keys.firstOrNull().orEmpty() }.take(18)
            val tag = if (eName.isNotEmpty()) "命中内嵌世界书「$eName」" else "命中内嵌世界书"
            val eKey = "wb:${e.uid}"
            addSection(secs, tag, e.title, nameOnly = true, targetTab = "book", targetKey = eKey)
            if (e.keys.isNotEmpty()) addSection(secs, tag, e.keys.joinToString(", "), targetTab = "book", targetKey = eKey)
            addSection(secs, tag, e.content, targetTab = "book", targetKey = eKey)
        }
        parsed.embeddedRegexScripts.forEach { rx ->
            addSection(secs, "命中内置正则", rx.name, nameOnly = true, targetTab = "scripts", targetKey = "rx:${rx.name}")
            if (includeCode) {
                val rxTag = if (rx.name.isNotBlank()) "命中内置正则代码「${rx.name.take(16)}」" else "命中内置正则代码"
                addSection(secs, rxTag, rx.findRegex, targetTab = "scripts", targetKey = "rx:${rx.name}")
                addSection(secs, rxTag, rx.replaceString, targetTab = "scripts", targetKey = "rx:${rx.name}")
            }
        }
        parsed.embeddedHelperScripts.forEach { hs ->
            addSection(secs, "命中内置脚本", hs.name, nameOnly = true, targetTab = "scripts", targetKey = "hs:${hs.name}")
            if (includeCode) {
                val hsTag = if (hs.name.isNotBlank()) "命中内置脚本代码「${hs.name.take(16)}」" else "命中内置脚本代码"
                addSection(secs, hsTag, hs.info, targetTab = "scripts", targetKey = "hs:${hs.name}")
                addSection(secs, hsTag, hs.content, targetTab = "scripts", targetKey = "hs:${hs.name}")
            }
        }
        trimSearchCacheIfNeeded()
        searchDocCache[key] = CachedSearchDoc(lm, secs)
        return secs
    }

    private fun getWorldBookSearchDoc(w: WorldBookRecord): List<SearchSection> {
        val f = getWorldBookFile(w)
        if (!f.exists()) return emptyList()
        val lm = f.lastModified()
        val key = "wb:${w.id}"
        searchDocCache[key]?.let { if (it.lastModified == lm) return it.sections }
        val parsed = parseWorldBookDetail(w) ?: return emptyList()
        val secs = mutableListOf<SearchSection>()
        parsed.entries.forEach { e ->
            val eName = e.title.ifBlank { e.keys.firstOrNull().orEmpty() }.take(18)
            val tag = if (eName.isNotEmpty()) "命中条目「$eName」" else "命中条目"
            val eKey = "wb:${e.uid}"
            addSection(secs, tag, e.title, nameOnly = true, targetTab = "all", targetKey = eKey)
            if (e.keys.isNotEmpty()) addSection(secs, tag, e.keys.joinToString(", "), targetTab = "all", targetKey = eKey)
            addSection(secs, tag, e.content, targetTab = "all", targetKey = eKey)
        }
        trimSearchCacheIfNeeded()
        searchDocCache[key] = CachedSearchDoc(lm, secs)
        return secs
    }

    private fun getPresetSearchDoc(p: PresetRecord): List<SearchSection> {
        val f = getPresetFile(p)
        if (!f.exists()) return emptyList()
        val lm = f.lastModified()
        val includeCode = isSearchIncludeCodeEnabled()
        val key = "preset:${p.id}:$includeCode"
        searchDocCache[key]?.let { if (it.lastModified == lm) return it.sections }
        val parsed = parsePresetDetail(p) ?: return emptyList()
        val secs = mutableListOf<SearchSection>()
        parsed.prompts.forEach { pr ->
            val pName = pr.name.take(18)
            val tag = if (pName.isNotEmpty()) "命中提示词「$pName」" else "命中提示词"
            val tab = if (pr.linked) "prompts" else "unlinked"
            addSection(secs, tag, pr.name, nameOnly = true, targetTab = tab, targetKey = pr.identifier)
            addSection(secs, tag, pr.content, targetTab = tab, targetKey = pr.identifier)
        }
        parsed.embeddedRegexScripts.forEach { rx ->
            addSection(secs, "命中内置正则", rx.name, nameOnly = true, targetTab = "scripts", targetKey = "rx:${rx.name}")
            if (includeCode) {
                val rxTag = if (rx.name.isNotBlank()) "命中内置正则代码「${rx.name.take(16)}」" else "命中内置正则代码"
                addSection(secs, rxTag, rx.findRegex, targetTab = "scripts", targetKey = "rx:${rx.name}")
                addSection(secs, rxTag, rx.replaceString, targetTab = "scripts", targetKey = "rx:${rx.name}")
            }
        }
        parsed.embeddedHelperScripts.forEach { hs ->
            addSection(secs, "命中内置脚本", hs.name, nameOnly = true, targetTab = "scripts", targetKey = "hs:${hs.name}")
            if (includeCode) {
                val hsTag = if (hs.name.isNotBlank()) "命中内置脚本代码「${hs.name.take(16)}」" else "命中内置脚本代码"
                addSection(secs, hsTag, hs.info, targetTab = "scripts", targetKey = "hs:${hs.name}")
                addSection(secs, hsTag, hs.content, targetTab = "scripts", targetKey = "hs:${hs.name}")
            }
        }
        trimSearchCacheIfNeeded()
        searchDocCache[key] = CachedSearchDoc(lm, secs)
        return secs
    }

    private fun getComponentSearchDoc(comp: ComponentRecord): List<SearchSection> {
        val includeCode = isSearchIncludeCodeEnabled()
        if (!includeCode && comp.type != "doc" && comp.type != "qr") return emptyList()
        val f = getComponentFile(comp)
        if (!f.exists()) return emptyList()
        val lm = f.lastModified()
        val key = "comp:${comp.id}:$includeCode"
        searchDocCache[key]?.let { if (it.lastModified == lm) return it.sections }
        val raw = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
        if (raw.isBlank()) return emptyList()
        val secs = mutableListOf<SearchSection>()
        when (comp.type) {
            "doc" -> addSection(secs, "命中文档", raw)
            "qr" -> {
                // QR: parse qrList label/title/message; fallback to raw text if non-standard
                val parsedOk = try {
                    val root = JSONObject(raw)
                    val arr = root.optJSONArray("qrList")
                    if (arr != null && arr.length() > 0) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val lbl = item.optString("label", "").ifBlank { item.optString("title", "") }.take(18)
                            val tag = if (lbl.isNotEmpty()) "命中QR「$lbl」" else "命中QR"
                            addSection(secs, tag, item.optString("label", ""), nameOnly = true)
                            addSection(secs, tag, item.optString("title", ""))
                            addSection(secs, tag, item.optString("message", ""))
                        }
                        true
                    } else false
                } catch (_: Exception) {
                    false
                }
                if (!parsedOk) addSection(secs, "命中QR", raw)
            }
            "regex" -> addSection(secs, "命中正则代码", raw)
            "helper" -> addSection(secs, "命中脚本代码", raw)
            else -> addSection(secs, "命中源码", raw)
        }
        trimSearchCacheIfNeeded()
        searchDocCache[key] = CachedSearchDoc(lm, secs)
        return secs
    }

    private fun componentBadge(type: String): String = when (type) {
        "helper" -> "酒馆助手"
        "qr" -> "QR"
        "doc" -> "文档"
        else -> "正则"
    }

    /**
     * Phase 1 (instant, <5ms, pure memory): matches titles, authors, categories, and theme image-host URLs.
     */
    fun searchGlobalFast(
        query: String,
        vaultRepo: VaultRepository,
        bgRepo: BackgroundRepository? = null
    ): List<GlobalSearchHit> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()

        // Fast path: query native SQLite WAL + FTS4 index first (sub-millisecond on 10k+ items)
        val db = VaultDatabase.getInstance(appContext)
        if (!q.startsWith("http://") && !q.startsWith("https://") && db.getTotalItemCount() > 0) {
            val ftsHits = db.searchGlobal(q, limit = 60)
            if (ftsHits.isNotEmpty()) {
                return ftsHits.map { h ->
                    val badge = when (h.module) {
                        "themes" -> "美化"
                        "characters" -> "角色卡"
                        "worldbooks" -> "世界书"
                        "presets" -> "预设"
                        "components" -> "组件"
                        "backgrounds" -> "背景"
                        else -> h.module
                    }
                    GlobalSearchHit(h.module, h.id, h.name, h.subtitle, badge)
                }
            }
        }

        val hits = mutableListOf<GlobalSearchHit>()
        val urlHits = mutableListOf<GlobalSearchHit>()

        // 1. Themes (title/category first; external image-host URL hits appended after)
        for (s in vaultRepo.getAllSources()) {
            val titleMatch = s.name.lowercase().contains(q) ||
                s.seriesName.lowercase().contains(q) ||
                s.fileName.lowercase().contains(q) ||
                s.categories.any { it.lowercase().contains(q) }
            if (titleMatch) {
                hits.add(GlobalSearchHit("themes", s.id, s.name, "外链图 ${s.urls.size}", "美化"))
                if (hits.size >= 60) return hits
            } else {
                val matchedUrl = s.urls.firstOrNull { it.lowercase().contains(q) }
                if (matchedUrl != null) {
                    val host = try { Uri.parse(matchedUrl).host.orEmpty() } catch (_: Exception) { "" }
                    val sub = if (host.isNotBlank()) "命中外链：$host" else "命中外链：${matchedUrl.take(36)}"
                    urlHits.add(GlobalSearchHit("themes", s.id, s.name, sub, "美化"))
                }
            }
        }

        // 2. Backgrounds
        if (bgRepo != null) {
            for (bg in bgRepo.getAll()) {
                if (bg.name.lowercase().contains(q) ||
                    bg.fileName.lowercase().contains(q) ||
                    bg.categories.any { it.lowercase().contains(q) }
                ) {
                    val sub = if (bg.categories.isNotEmpty()) bg.categories.joinToString(" · ") else bg.fileName
                    hits.add(GlobalSearchHit("backgrounds", bg.id, bg.name, sub, "背景"))
                    if (hits.size >= 60) return hits
                }
            }
        }

        // 3. Characters
        for (c in getAllCharacters()) {
            if (c.name.lowercase().contains(q) ||
                c.fileName.lowercase().contains(q) ||
                c.creator.lowercase().contains(q) ||
                c.tags.any { it.lowercase().contains(q) } ||
                c.categories.any { it.lowercase().contains(q) }
            ) {
                val sub = c.creator.ifBlank { c.fileName }
                hits.add(GlobalSearchHit("characters", c.id, c.name, sub, "角色卡"))
                if (hits.size >= 60) return hits
            }
        }

        // 4. WorldBooks
        for (w in getAllWorldBooks()) {
            if (w.name.lowercase().contains(q) ||
                w.fileName.lowercase().contains(q) ||
                w.originCardName.lowercase().contains(q) ||
                w.categories.any { it.lowercase().contains(q) }
            ) {
                hits.add(GlobalSearchHit("worldbooks", w.id, w.name, "${w.entryCount} 条目", "世界书"))
                if (hits.size >= 60) return hits
            }
        }

        // 5. Presets
        for (p in getAllPresets()) {
            if (p.name.lowercase().contains(q) || p.fileName.lowercase().contains(q)) {
                hits.add(GlobalSearchHit("presets", p.id, p.name, "启用 ${p.enabledPromptCount}/${p.promptCount}", "预设"))
                if (hits.size >= 60) return hits
            }
        }

        // 6. Components
        for (comp in getAllComponents()) {
            if (comp.name.lowercase().contains(q) ||
                comp.fileName.lowercase().contains(q) ||
                comp.summary.lowercase().contains(q) ||
                comp.linkedTargetName.lowercase().contains(q) ||
                comp.categories.any { it.lowercase().contains(q) }
            ) {
                hits.add(GlobalSearchHit("components", comp.id, comp.name, comp.summary, componentBadge(comp.type)))
                if (hits.size >= 60) return hits
            }
        }

        for (uh in urlHits) {
            if (hits.size >= 60) break
            hits.add(uh)
        }
        return hits
    }

    /**
     * Phase 2 (background IO with in-memory mtime cache, triggers when query >= 2 chars):
     * Deep-searches presets (prompts + embedded regex/helper names), worldbooks (entries),
     * characters (profile/greetings/embedded WB + embedded regex/helper names), and Doc/QR full text.
     */
    fun searchGlobalDeep(
        query: String,
        alreadyHitKeys: Set<String>,
        isActiveCheck: () -> Boolean = { true },
        maxAdded: Int = 50
    ): List<GlobalSearchHit> {
        val q = query.trim().lowercase()
        if (q.length < 2) return emptyList()
        val includeCode = isSearchIncludeCodeEnabled()
        val extra = mutableListOf<GlobalSearchHit>()

        // 1. Presets
        for (p in getAllPresets()) {
            if (!isActiveCheck() || extra.size >= maxAdded) return extra
            if ("presets:${p.id}" in alreadyHitKeys) continue
            val m = matchSectionsWithTarget(getPresetSearchDoc(p), q)
            if (m != null) {
                extra.add(GlobalSearchHit("presets", p.id, p.name, m.reason, "预设", m.targetTab, m.targetKey))
            }
        }

        // 2. WorldBooks
        for (w in getAllWorldBooks()) {
            if (!isActiveCheck() || extra.size >= maxAdded) return extra
            if ("worldbooks:${w.id}" in alreadyHitKeys) continue
            val m = matchSectionsWithTarget(getWorldBookSearchDoc(w), q)
            if (m != null) {
                extra.add(GlobalSearchHit("worldbooks", w.id, w.name, m.reason, "世界书", m.targetTab, m.targetKey))
            }
        }

        // 3. Components (Doc & QR by default; also regex & helper when includeCode is enabled)
        for (comp in getAllComponents()) {
            if (!isActiveCheck() || extra.size >= maxAdded) return extra
            if (!includeCode && comp.type != "doc" && comp.type != "qr") continue
            if ("components:${comp.id}" in alreadyHitKeys) continue
            val m = matchSectionsWithTarget(getComponentSearchDoc(comp), q)
            if (m != null) {
                extra.add(GlobalSearchHit("components", comp.id, comp.name, m.reason, componentBadge(comp.type)))
            }
        }

        // 4. Characters
        for (c in getAllCharacters()) {
            if (!isActiveCheck() || extra.size >= maxAdded) return extra
            if ("characters:${c.id}" in alreadyHitKeys) continue
            val m = matchSectionsWithTarget(getCharacterSearchDoc(c), q)
            if (m != null) {
                extra.add(GlobalSearchHit("characters", c.id, c.name, m.reason, "角色卡", m.targetTab, m.targetKey))
            }
        }

        // 5. Themes raw CSS/JSON source (only when includeCode is enabled)
        if (includeCode) {
            for (s in vaultRepo.searchSources("")) {
                if (!isActiveCheck() || extra.size >= maxAdded) return extra
                if ("themes:${s.id}" in alreadyHitKeys) continue
                val raw = vaultRepo.readCachedSourceTextForSearch(s)
                if (raw.isNotEmpty() && raw.lowercase().contains(q)) {
                    extra.add(GlobalSearchHit("themes", s.id, s.name, "命中美化源码", "美化"))
                }
            }
        }

        return extra
    }

    fun searchGlobal(
        query: String,
        vaultRepo: VaultRepository,
        bgRepo: BackgroundRepository? = null
    ): List<GlobalSearchHit> {
        val fast = searchGlobalFast(query, vaultRepo, bgRepo)
        if (query.trim().length < 2 || fast.size >= 60) return fast
        val keys = fast.mapTo(HashSet()) { "${it.module}:${it.id}" }
        val deep = searchGlobalDeep(query, keys, maxAdded = (60 - fast.size).coerceAtLeast(0))
        return fast + deep
    }

    fun getVersionsForCharacter(seriesKey: String): List<CharacterRecord> = synchronized(lock) {
        if (seriesKey.isBlank()) return emptyList()
        charactersMap.values.filter { it.seriesKey == seriesKey }.sortedByDescending { it.addedAt }
    }

    fun searchCharacters(
        query: String,
        filter: String = "all",
        categoryFilter: String = ""
    ): List<CharacterRecord> {
        val q = query.trim().lowercase()
        val base = synchronized(lock) {
            var list = charactersMap.values.toList()
            if (categoryFilter.isNotBlank()) {
                list = if (categoryFilter == CategoryManager.FILTER_UNCATEGORIZED) {
                    list.filter { c -> c.categories.none { it.isNotBlank() } }
                } else {
                    list.filter { c ->
                        c.categories.any { cat -> cat == categoryFilter || cat.startsWith("$categoryFilter/") }
                    }
                }
            }
            list = when (filter) {
                "has_book" -> list.filter { it.hasEmbeddedBook }
                "has_script" -> list.filter { it.embeddedRegexCount > 0 || it.embeddedHelperCount > 0 }
                "has_urls" -> list.filter { it.urls.isNotEmpty() }
                else -> list
            }
            list.sortedByDescending { it.addedAt }
        }
        if (q.isEmpty()) return base
        val primary = mutableListOf<CharacterRecord>()
        val secondary = mutableListOf<CharacterRecord>()
        for (c in base) {
            val metaMatch = c.name.lowercase().contains(q) ||
                c.fileName.lowercase().contains(q) ||
                c.creator.lowercase().contains(q) ||
                c.tags.any { it.lowercase().contains(q) } ||
                c.categories.any { it.lowercase().contains(q) }
            if (metaMatch) {
                primary.add(c)
            } else if (q.length >= 2 && matchSections(getCharacterSearchDoc(c), q) != null) {
                secondary.add(c)
            }
        }
        return primary + secondary
    }

    fun getAllCharacterUrls(): List<String> = synchronized(lock) {
        charactersMap.values.flatMap { it.urls }.distinct()
    }

    /**
     * Imports a character card directly from a remote URL (PNG or JSON).
     */
    fun importCharacterFromUrl(rawUrl: String): Pair<CharacterRecord?, String> {
        val url = rawUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null to "请输入有效的 http/https 链接"
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            .build()

        val bytes: ByteArray
        val guessedName: String
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                return null to "下载失败 (HTTP ${resp.code})"
            }
            val body = resp.body ?: return null to "空响应"
            bytes = body.bytes()
            if (bytes.isEmpty()) return null to "文件内容为空"
            if (bytes.size > 40 * 1024 * 1024) return null to "文件超过 40MB 上限"

            val cd = resp.header("Content-Disposition")
            val fromCd = cd?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1) }
            val fromPath = Uri.parse(url).lastPathSegment?.substringBefore('?')
            guessedName = (fromCd ?: fromPath ?: "remote_card.png").ifBlank { "remote_card.png" }
        }

        val (rec, isDup, newUrls) = importCharacterBytes(bytes, guessedName, "url", url)
        return when {
            isDup -> rec to "该角色卡已在库中"
            rec != null -> rec to "已导入「${rec.name}」" + if (newUrls > 0) "，提取 $newUrls 个图床" else ""
            else -> null to "该链接不是有效的酒馆角色卡（未检测到 chara/ccv3 数据）"
        }
    }

    fun importCharacterUris(uris: List<Uri>): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(appContext, uri)
            val name = doc?.name ?: "card_${System.currentTimeMillis()}.png"
            scanned++
            try {
                val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: continue
                val (rec, isDup, addedUrls) = importCharacterBytes(bytes, name, "local", uri.toString())
                if (isDup) dups++
                else if (rec != null) {
                    matched++
                    newUrls += addedUrls
                }
            } catch (_: Exception) {
            }
        }
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun scanCharactersTreeUri(
        treeUri: Uri,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法读取所选目录")
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0

        fun walk(dir: DocumentFile) {
            val children = try { dir.listFiles() } catch (_: Exception) { return }
            for (child in children) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git" && name != "thumbs") walk(child)
                    continue
                }
                if (!child.isFile) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "png" && ext != "json") continue
                if (child.length() <= 0L || child.length() > 40L * 1024L * 1024L) continue
                scanned++
                if (scanned % 5 == 0) onProgress(scanned, matched)
                try {
                    val bytes = appContext.contentResolver.openInputStream(child.uri)?.use { it.readBytes() } ?: continue
                    val (rec, isDup, addedUrls) = importCharacterBytes(bytes, name, "local", child.uri.toString())
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(root)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun importCharacterFromBytes(
        bytes: ByteArray,
        fileName: String,
        sourceRef: String = ""
    ): Triple<CharacterRecord?, Boolean, Int> = importCharacterBytes(bytes, fileName, "local", sourceRef)

    fun scanCharactersLocalDir(
        rootDir: File,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git" && name != "thumbs") walk(child)
                    continue
                }
                if (!child.isFile) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "png" && ext != "json") continue
                if (child.length() <= 0L || child.length() > 40L * 1024L * 1024L) continue
                scanned++
                if (scanned % 5 == 0) onProgress(scanned, matched)
                try {
                    val (rec, isDup, addedUrls) = importCharacterBytes(child.readBytes(), name, "local", "file://${child.absolutePath}")
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(rootDir)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    private fun importCharacterBytes(
        bytes: ByteArray,
        fileName: String,
        sourceType: String,
        sourceRef: String
    ): Triple<CharacterRecord?, Boolean, Int> {
        val isPng = CharacterCardParser.isPng(bytes)
        val rawJson = if (isPng) {
            CharacterCardParser.extractJsonFromPng(bytes) ?: return Triple(null, false, 0)
        } else {
            val text = try { String(bytes, Charsets.UTF_8) } catch (_: Exception) { return Triple(null, false, 0) }
            if (!CharacterCardParser.isCharacterCardJson(text)) return Triple(null, false, 0)
            text
        }
        val parsed = CharacterCardParser.parseJson(rawJson, fileName.substringBeforeLast('.'))
            ?: return Triple(null, false, 0)

        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val existing = charactersMap.values.firstOrNull { it.contentHash == contentHash }
            if (existing != null) return Triple(existing, true, 0)
        }

        val id = "char_$contentHash"
        val ext = if (isPng) "png" else "json"
        val cardFileName = "$id.$ext"
        val cardFile = File(charactersDir, cardFileName)
        cardFile.parentFile?.mkdirs()
        cardFile.writeBytes(bytes)

        var thumbFileName = ""
        if (isPng) {
            thumbFileName = "${id}_thumb.jpg"
            generateThumbnail(bytes, File(charThumbsDir, thumbFileName))
        }

        val (urls, _) = UrlExtractor.extract(rawJson)
        val newUrls = vaultRepo.registerExternalUrls("char:$id", urls)

        val (seriesKey, versionTag) = VersionGrouper.extractSeriesAndVersion(
            rawName = parsed.name.ifBlank { fileName },
            explicitVersion = parsed.characterVersion
        )
        val rec = CharacterRecord(
            id = id,
            name = parsed.name,
            fileName = fileName,
            creator = parsed.creator,
            tags = parsed.tags,
            spec = parsed.spec,
            isPng = isPng,
            cardFile = cardFileName,
            thumbFile = thumbFileName,
            fileSize = cardFile.length(),
            hasEmbeddedBook = parsed.embeddedWorldBook != null,
            embeddedBookEntryCount = parsed.embeddedWorldBook?.entries?.size ?: 0,
            embeddedRegexCount = parsed.embeddedRegexScripts.size,
            embeddedHelperCount = parsed.embeddedHelperScripts.size,
            urls = urls,
            contentHash = contentHash,
            sourceType = sourceType,
            sourceRef = sourceRef,
            seriesKey = seriesKey,
            versionTag = versionTag,
            addedAt = System.currentTimeMillis()
        )
        synchronized(lock) {
            charactersMap[id] = rec
        }
        saveCharactersIndex()
        return Triple(rec, false, newUrls)
    }

    private fun generateThumbnail(pngBytes: ByteArray, outFile: File) {
        try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > 480 || opts.outHeight / sample > 640) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, decodeOpts) ?: return
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos)
            }
            bmp.recycle()
        } catch (_: Exception) {
        }
    }

    fun deleteCharacter(id: String): VaultRepository.DeleteSourceResult? {
        val removed = synchronized(lock) { charactersMap.remove(id) } ?: return null
        try { getCharacterFile(removed).delete() } catch (_: Exception) {}
        try { getCharacterThumbFile(removed)?.delete() } catch (_: Exception) {}
        val assetRes = vaultRepo.unregisterExternalOwner("char:$id")
        saveCharactersIndex()
        return assetRes
    }

    /**
     * Extracts a character card's embedded `character_book` into the standalone WorldBook module.
     */
    fun extractEmbeddedWorldBook(characterId: String): Pair<WorldBookRecord?, String> {
        val charRec = getCharacterById(characterId) ?: return null to "找不到该角色卡"
        val parsed = parseCharacterDetail(charRec) ?: return null to "解析角色卡失败"
        val book = parsed.embeddedWorldBook ?: return null to "该角色卡不含内嵌世界书"
        val fileName = "${book.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")}.json"
        val (wb, isDup, _) = importWorldBookText(
            rawText = book.rawJson,
            fileName = fileName,
            originCardId = charRec.id,
            originCardName = charRec.name
        )
        return if (isDup) wb to "该世界书已存在于独立世界书库中"
        else wb to "已抽离到独立世界书「${wb?.name ?: book.name}」"
    }

    /**
     * Repairs dead image URLs inside a character card and returns (suggestedFileName, fileBytes).
     * For PNG cards, preserves original cover image pixels losslessly!
     */
    fun repairCharacterCard(
        characterId: String,
        mode: String = "catbox",
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Triple<String, ByteArray, RepairResult> {
        val rec = getCharacterById(characterId) ?: throw IllegalArgumentException("找不到角色卡")
        val file = getCharacterFile(rec)
        if (!file.exists()) throw IllegalStateException("原角色卡文件缺失")

        val rawBytes = file.readBytes()
        val rawJson = if (rec.isPng) {
            CharacterCardParser.extractJsonFromPng(rawBytes)
                ?: throw IllegalStateException("无法读取角色卡数据块")
        } else {
            String(rawBytes, Charsets.UTF_8)
        }

        val repairRes = vaultRepo.repairRawText(rawJson, rec.fileName, mode, onProgress = onProgress)
        val outBytes = if (rec.isPng) {
            CharacterCardParser.rewritePngCardJson(rawBytes, repairRes.repairedText)
        } else {
            repairRes.repairedText.toByteArray(Charsets.UTF_8)
        }
        val base = rec.fileName.substringBeforeLast('.')
        val ext = if (rec.isPng) "png" else "json"
        return Triple("${base}_已复活.$ext", outBytes, repairRes)
    }

    /**
     * In-place updates a Character Card's JSON (losslessly rewriting PNG tEXt chunks if PNG)
     * while preserving its ID, categories, series metadata, and thumbnail.
     */
    fun updateCharacterRawJson(id: String, newRawJson: String): Boolean {
        val cur = synchronized(lock) { charactersMap[id] } ?: return false
        val parsed = CharacterCardParser.parseJson(newRawJson, cur.name) ?: return false
        val file = getCharacterFile(cur)
        if (!file.exists()) return false
        val outBytes = if (cur.isPng) {
            val origBytes = file.readBytes()
            CharacterCardParser.rewritePngCardJson(origBytes, newRawJson)
        } else {
            newRawJson.trim().toByteArray(Charsets.UTF_8)
        }
        file.writeBytes(outBytes)
        val (urls, _) = UrlExtractor.extract(newRawJson)
        vaultRepo.registerExternalUrls("char:$id", urls)
        val contentHash = sha256Short(outBytes)
        synchronized(lock) {
            val latest = charactersMap[id] ?: return false
            charactersMap[id] = latest.copy(
                name = parsed.name.ifBlank { latest.name },
                creator = parsed.creator,
                tags = parsed.tags,
                spec = parsed.spec,
                fileSize = file.length(),
                hasEmbeddedBook = parsed.embeddedWorldBook != null,
                embeddedBookEntryCount = parsed.embeddedWorldBook?.entries?.size ?: 0,
                embeddedRegexCount = parsed.embeddedRegexScripts.size,
                embeddedHelperCount = parsed.embeddedHelperScripts.size,
                urls = urls,
                contentHash = contentHash
            )
        }
        saveCharactersIndex()
        return true
    }

    // ==================== WORLD BOOKS MODULE ====================

    private fun loadWorldBooksLocked() {
        if (!booksIndexFile.exists()) return
        try {
            val arr = JSONArray(booksIndexFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val wName = o.optString("name", "未命名世界书")
                val wFileName = o.optString("fileName", "")
                val (autoSeries, autoVer) = VersionGrouper.extractSeriesAndVersion(wName.ifBlank { wFileName })
                val rec = WorldBookRecord(
                    id = o.optString("id"),
                    name = wName,
                    fileName = wFileName,
                    entryCount = o.optInt("entryCount", 0),
                    constantCount = o.optInt("constantCount", 0),
                    totalChars = o.optInt("totalChars", 0),
                    urls = readJsonStringList(o.optJSONArray("urls")),
                    bookFile = o.optString("bookFile", ""),
                    fileSize = o.optLong("fileSize", 0L),
                    contentHash = o.optString("contentHash", ""),
                    originCardId = o.optString("originCardId", ""),
                    originCardName = o.optString("originCardName", ""),
                    seriesKey = o.optString("seriesKey", "").ifBlank { autoSeries },
                    seriesName = o.optString("seriesName", ""),
                    versionTag = healTruncatedVersionTag(o.optString("versionTag", ""), autoVer),
                    categories = readJsonStringList(o.optJSONArray("categories")),
                    addedAt = o.optLong("addedAt", 0L)
                )
                if (rec.id.isNotEmpty()) worldBooksMap[rec.id] = rec
            }
        } catch (_: Exception) {
        }
    }

    private fun saveWorldBooksIndex() {
        val json = synchronized(lock) {
            val arr = JSONArray()
            for (b in worldBooksMap.values) {
                arr.put(JSONObject().apply {
                    put("id", b.id)
                    put("name", b.name)
                    put("fileName", b.fileName)
                    put("entryCount", b.entryCount)
                    put("constantCount", b.constantCount)
                    put("totalChars", b.totalChars)
                    put("urls", JSONArray(b.urls))
                    put("bookFile", b.bookFile)
                    put("fileSize", b.fileSize)
                    put("contentHash", b.contentHash)
                    put("originCardId", b.originCardId)
                    put("originCardName", b.originCardName)
                    put("seriesKey", b.seriesKey)
                    if (b.seriesName.isNotEmpty()) put("seriesName", b.seriesName)
                    if (b.categories.isNotEmpty()) put("categories", JSONArray(b.categories))
                    put("versionTag", b.versionTag)
                    put("addedAt", b.addedAt)
                })
            }
            refreshCountsLocked()
            arr.toString()
        }
        atomicWrite(booksIndexFile, json)
        val snap = synchronized(lock) { worldBooksMap.values.toList() }
        AsyncDiskWriter.runSerialized { VaultDatabase.getInstance(appContext).replaceModuleWorldBooks(snap) }
    }

    fun getWorldBookFile(rec: WorldBookRecord): File = File(worldBooksDir, rec.bookFile)
    fun getWorldBookById(id: String): WorldBookRecord? = synchronized(lock) { worldBooksMap[id] }
    fun getVersionsForWorldBook(seriesKey: String): List<WorldBookRecord> = synchronized(lock) {
        if (seriesKey.isBlank()) return emptyList()
        worldBooksMap.values.filter { it.seriesKey == seriesKey }.sortedByDescending { it.addedAt }
    }

    fun parseWorldBookDetail(rec: WorldBookRecord): ParsedWorldBook? {
        val f = getWorldBookFile(rec)
        if (!f.exists()) return null
        return try {
            WorldBookParser.parse(f.readText(Charsets.UTF_8), rec.name)
        } catch (_: Exception) {
            null
        }
    }

    fun setWorldBookCategories(id: String, categories: List<String>) {
        val clean = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            val cur = worldBooksMap[id] ?: return
            worldBooksMap[id] = cur.copy(categories = clean)
        }
        saveWorldBooksIndex()
    }

    fun renameWorldBookCategoryPrefix(oldPrefix: String, newPrefix: String): Int {
        var changed = 0
        synchronized(lock) {
            for ((id, cur) in worldBooksMap.entries.toList()) {
                if (cur.categories.isEmpty()) continue
                val updated = cur.categories.map { c ->
                    when {
                        c == oldPrefix -> newPrefix
                        c.startsWith("$oldPrefix/") -> newPrefix + c.removePrefix(oldPrefix)
                        else -> c
                    }
                }.distinct()
                if (updated != cur.categories) {
                    worldBooksMap[id] = cur.copy(categories = updated)
                    changed++
                }
            }
        }
        if (changed > 0) saveWorldBooksIndex()
        return changed
    }

    fun removeWorldBookCategoryPrefix(prefix: String): Int {
        var changed = 0
        synchronized(lock) {
            for ((id, cur) in worldBooksMap.entries.toList()) {
                if (cur.categories.isEmpty()) continue
                val updated = cur.categories.filterNot { c ->
                    c == prefix || c.startsWith("$prefix/")
                }
                if (updated != cur.categories) {
                    worldBooksMap[id] = cur.copy(categories = updated)
                    changed++
                }
            }
        }
        if (changed > 0) saveWorldBooksIndex()
        return changed
    }

    fun searchWorldBooks(query: String, filter: String = "all", categoryFilter: String = ""): List<WorldBookRecord> {
        val q = query.trim().lowercase()
        val catMgr = CategoryManager.getInstance(appContext)
        val base = synchronized(lock) {
            var list = worldBooksMap.values.toList()
            if (categoryFilter.isNotBlank()) {
                list = list.filter { catMgr.matchesFilter(it.categories, categoryFilter) }
            }
            list = when (filter) {
                "standalone" -> list.filter { it.originCardId.isEmpty() }
                "from_card" -> list.filter { it.originCardId.isNotEmpty() }
                "has_urls" -> list.filter { it.urls.isNotEmpty() }
                else -> list
            }
            list.sortedByDescending { it.addedAt }
        }
        if (q.isEmpty()) return base
        val primary = mutableListOf<WorldBookRecord>()
        val secondary = mutableListOf<WorldBookRecord>()
        for (w in base) {
            val metaMatch = w.name.lowercase().contains(q) ||
                w.fileName.lowercase().contains(q) ||
                w.originCardName.lowercase().contains(q) ||
                w.categories.any { c -> c.lowercase().contains(q) }
            if (metaMatch) {
                primary.add(w)
            } else if (q.length >= 2 && matchSections(getWorldBookSearchDoc(w), q) != null) {
                secondary.add(w)
            }
        }
        return primary + secondary
    }

    fun getAllWorldBookUrls(): List<String> = synchronized(lock) {
        worldBooksMap.values.flatMap { it.urls }.distinct()
    }

    fun importWorldBookUris(uris: List<Uri>): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(appContext, uri)
            val name = doc?.name ?: "worldbook_${System.currentTimeMillis()}.json"
            scanned++
            try {
                val text = appContext.contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: continue
                val (rec, isDup, addedUrls) = importWorldBookText(text, name)
                if (isDup) dups++
                else if (rec != null) {
                    matched++
                    newUrls += addedUrls
                }
            } catch (_: Exception) {
            }
        }
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun scanWorldBooksTreeUri(
        treeUri: Uri,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法读取所选目录")
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0

        fun walk(dir: DocumentFile) {
            val children = try { dir.listFiles() } catch (_: Exception) { return }
            for (child in children) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile || !name.endsWith(".json", ignoreCase = true)) continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val text = appContext.contentResolver.openInputStream(child.uri)?.use {
                        it.bufferedReader(Charsets.UTF_8).readText()
                    } ?: continue
                    val (rec, isDup, addedUrls) = importWorldBookText(text, name)
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(root)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun importWorldBookFromText(
        rawText: String,
        fileName: String,
        allowEmpty: Boolean = false
    ): Triple<WorldBookRecord?, Boolean, Int> =
        importWorldBookText(rawText, fileName, allowEmpty = allowEmpty)

    fun scanWorldBooksLocalDir(
        rootDir: File,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile || !name.endsWith(".json", ignoreCase = true)) continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val (rec, isDup, addedUrls) = importWorldBookText(child.readText(Charsets.UTF_8), name)
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(rootDir)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    private fun importWorldBookText(
        rawText: String,
        fileName: String,
        originCardId: String = "",
        originCardName: String = "",
        allowEmpty: Boolean = false
    ): Triple<WorldBookRecord?, Boolean, Int> {
        if (!WorldBookParser.isWorldBookJson(rawText, allowEmpty = allowEmpty)) return Triple(null, false, 0)
        val parsed = WorldBookParser.parse(rawText, fileName.substringBeforeLast('.'), allowEmpty = allowEmpty)
            ?: return Triple(null, false, 0)
        val bytes = rawText.trim().toByteArray(Charsets.UTF_8)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val existing = worldBooksMap.values.firstOrNull { it.contentHash == contentHash }
            if (existing != null) return Triple(existing, true, 0)
        }

        val id = "wb_$contentHash"
        val bookFileName = "$id.json"
        val file = File(worldBooksDir, bookFileName)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)

        val (urls, _) = UrlExtractor.extract(rawText)
        val newUrls = vaultRepo.registerExternalUrls("wb:$id", urls)

        val (seriesKey, versionTag) = VersionGrouper.extractSeriesAndVersion(parsed.name.ifBlank { fileName })
        val rec = WorldBookRecord(
            id = id,
            name = parsed.name,
            fileName = fileName,
            entryCount = parsed.entries.size,
            constantCount = parsed.entries.count { it.constant },
            totalChars = parsed.entries.sumOf { it.content.length },
            urls = urls,
            bookFile = bookFileName,
            fileSize = file.length(),
            contentHash = contentHash,
            originCardId = originCardId,
            originCardName = originCardName,
            seriesKey = seriesKey,
            versionTag = versionTag,
            addedAt = System.currentTimeMillis()
        )
        synchronized(lock) { worldBooksMap[id] = rec }
        saveWorldBooksIndex()
        return Triple(rec, false, newUrls)
    }

    fun deleteWorldBook(id: String): VaultRepository.DeleteSourceResult? {
        val removed = synchronized(lock) { worldBooksMap.remove(id) } ?: return null
        try { getWorldBookFile(removed).delete() } catch (_: Exception) {}
        val assetRes = vaultRepo.unregisterExternalOwner("wb:$id")
        saveWorldBooksIndex()
        return assetRes
    }

    fun updateWorldBookRawJson(id: String, newRawJson: String): Boolean {
        val cur = synchronized(lock) { worldBooksMap[id] } ?: return false
        val parsed = WorldBookParser.parse(newRawJson, cur.name) ?: return false
        val bytes = newRawJson.trim().toByteArray(Charsets.UTF_8)
        val file = getWorldBookFile(cur)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        val (urls, _) = UrlExtractor.extract(newRawJson)
        vaultRepo.registerExternalUrls("wb:$id", urls)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val latest = worldBooksMap[id] ?: return false
            worldBooksMap[id] = latest.copy(
                name = latest.name.ifBlank { parsed.name },
                entryCount = parsed.entries.size,
                constantCount = parsed.entries.count { it.constant },
                totalChars = parsed.entries.sumOf { it.content.length },
                urls = urls,
                fileSize = file.length(),
                contentHash = contentHash
            )
        }
        saveWorldBooksIndex()
        return true
    }

    // ==================== PRESETS MODULE ====================

    private fun loadPresetsLocked() {
        if (!presetsIndexFile.exists()) return
        try {
            val arr = JSONArray(presetsIndexFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pName = o.optString("name", "未命名预设")
                val pFileName = o.optString("fileName", "")
                val (autoSeries, autoVer) = VersionGrouper.extractSeriesAndVersion(pName.ifBlank { pFileName })
                val rec = PresetRecord(
                    id = o.optString("id"),
                    name = pName,
                    fileName = pFileName,
                    promptCount = o.optInt("promptCount", 0),
                    enabledPromptCount = o.optInt("enabledPromptCount", 0),
                    embeddedRegexCount = o.optInt("embeddedRegexCount", 0),
                    embeddedHelperCount = o.optInt("embeddedHelperCount", 0),
                    temperature = if (o.has("temperature") && !o.isNull("temperature")) o.optDouble("temperature") else null,
                    topP = if (o.has("topP") && !o.isNull("topP")) o.optDouble("topP") else null,
                    maxTokens = if (o.has("maxTokens") && !o.isNull("maxTokens")) o.optInt("maxTokens") else null,
                    presetFile = o.optString("presetFile", ""),
                    fileSize = o.optLong("fileSize", 0L),
                    contentHash = o.optString("contentHash", ""),
                    seriesKey = o.optString("seriesKey", "").ifBlank { autoSeries },
                    seriesName = o.optString("seriesName", ""),
                    versionTag = healTruncatedVersionTag(o.optString("versionTag", ""), autoVer),
                    addedAt = o.optLong("addedAt", 0L)
                )
                if (rec.id.isNotEmpty()) presetsMap[rec.id] = rec
            }
        } catch (_: Exception) {
        }
    }

    private fun savePresetsIndex() {
        val json = synchronized(lock) {
            val arr = JSONArray()
            for (p in presetsMap.values) {
                arr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("fileName", p.fileName)
                    put("promptCount", p.promptCount)
                    put("enabledPromptCount", p.enabledPromptCount)
                    put("embeddedRegexCount", p.embeddedRegexCount)
                    put("embeddedHelperCount", p.embeddedHelperCount)
                    put("temperature", p.temperature ?: JSONObject.NULL)
                    put("topP", p.topP ?: JSONObject.NULL)
                    put("maxTokens", p.maxTokens ?: JSONObject.NULL)
                    put("presetFile", p.presetFile)
                    put("fileSize", p.fileSize)
                    put("contentHash", p.contentHash)
                    put("seriesKey", p.seriesKey)
                    if (p.seriesName.isNotEmpty()) put("seriesName", p.seriesName)
                    put("versionTag", p.versionTag)
                    put("addedAt", p.addedAt)
                })
            }
            refreshCountsLocked()
            arr.toString()
        }
        atomicWrite(presetsIndexFile, json)
        val snap = synchronized(lock) { presetsMap.values.toList() }
        AsyncDiskWriter.runSerialized { VaultDatabase.getInstance(appContext).replaceModulePresets(snap) }
    }

    fun getPresetFile(rec: PresetRecord): File = File(presetsDir, rec.presetFile)
    fun getPresetById(id: String): PresetRecord? = synchronized(lock) { presetsMap[id] }
    fun getVersionsForPreset(seriesKey: String): List<PresetRecord> = synchronized(lock) {
        if (seriesKey.isBlank()) return emptyList()
        presetsMap.values.filter { it.seriesKey == seriesKey }.sortedByDescending { it.addedAt }
    }

    fun parsePresetDetail(rec: PresetRecord): ParsedPreset? {
        val f = getPresetFile(rec)
        if (!f.exists()) return null
        return try {
            PresetParser.parse(f.readText(Charsets.UTF_8), rec.fileName)
        } catch (_: Exception) {
            null
        }
    }

    fun searchPresets(query: String): List<PresetRecord> {
        val q = query.trim().lowercase()
        val base = synchronized(lock) {
            presetsMap.values.sortedByDescending { it.addedAt }
        }
        if (q.isEmpty()) return base
        val primary = mutableListOf<PresetRecord>()
        val secondary = mutableListOf<PresetRecord>()
        for (p in base) {
            if (p.name.lowercase().contains(q) || p.fileName.lowercase().contains(q)) {
                primary.add(p)
            } else if (q.length >= 2 && matchSections(getPresetSearchDoc(p), q) != null) {
                secondary.add(p)
            }
        }
        return primary + secondary
    }

    fun importPresetUris(uris: List<Uri>): ScanResult {
        var scanned = 0
        var matched = 0
        var dups = 0
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(appContext, uri)
            val name = doc?.name ?: "preset_${System.currentTimeMillis()}.json"
            scanned++
            try {
                val text = appContext.contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: continue
                val (rec, isDup) = importPresetText(text, name)
                if (isDup) dups++
                else if (rec != null) matched++
            } catch (_: Exception) {
            }
        }
        return ScanResult(scanned, matched, 0, dups)
    }

    fun scanPresetsTreeUri(
        treeUri: Uri,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法读取所选目录")
        var scanned = 0
        var matched = 0
        var dups = 0

        fun walk(dir: DocumentFile) {
            val children = try { dir.listFiles() } catch (_: Exception) { return }
            for (child in children) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile || !name.endsWith(".json", ignoreCase = true)) continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val text = appContext.contentResolver.openInputStream(child.uri)?.use {
                        it.bufferedReader(Charsets.UTF_8).readText()
                    } ?: continue
                    val (rec, isDup) = importPresetText(text, name)
                    if (isDup) dups++
                    else if (rec != null) matched++
                } catch (_: Exception) {
                }
            }
        }
        walk(root)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, 0, dups)
    }

    fun importPresetFromText(rawText: String, fileName: String): Pair<PresetRecord?, Boolean> =
        importPresetText(rawText, fileName)

    fun scanPresetsLocalDir(
        rootDir: File,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        var scanned = 0
        var matched = 0
        var dups = 0
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile || !name.endsWith(".json", ignoreCase = true)) continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val (rec, isDup) = importPresetText(child.readText(Charsets.UTF_8), name)
                    if (isDup) dups++
                    else if (rec != null) matched++
                } catch (_: Exception) {
                }
            }
        }
        walk(rootDir)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, 0, dups)
    }

    private fun importPresetText(rawText: String, fileName: String): Pair<PresetRecord?, Boolean> {
        if (!PresetParser.isPresetJson(rawText)) return null to false
        val parsed = PresetParser.parse(rawText, fileName) ?: return null to false
        val bytes = rawText.trim().toByteArray(Charsets.UTF_8)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val existing = presetsMap.values.firstOrNull { it.contentHash == contentHash }
            if (existing != null) return existing to true
        }
        val id = "preset_$contentHash"
        val presetFileName = "$id.json"
        val file = File(presetsDir, presetFileName)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)

        val (seriesKey, versionTag) = VersionGrouper.extractSeriesAndVersion(parsed.name.ifBlank { fileName })
        val rec = PresetRecord(
            id = id,
            name = parsed.name,
            fileName = fileName,
            promptCount = parsed.prompts.size,
            enabledPromptCount = parsed.prompts.count { it.enabled },
            embeddedRegexCount = parsed.embeddedRegexScripts.size,
            embeddedHelperCount = parsed.embeddedHelperScripts.size,
            temperature = parsed.temperature,
            topP = parsed.topP,
            maxTokens = parsed.maxTokens,
            presetFile = presetFileName,
            fileSize = file.length(),
            contentHash = contentHash,
            seriesKey = seriesKey,
            versionTag = versionTag,
            addedAt = System.currentTimeMillis()
        )
        synchronized(lock) { presetsMap[id] = rec }
        savePresetsIndex()
        return rec to false
    }

    fun deletePreset(id: String): Boolean {
        val removed = synchronized(lock) { presetsMap.remove(id) } ?: return false
        try { getPresetFile(removed).delete() } catch (_: Exception) {}
        savePresetsIndex()
        return true
    }

    fun updatePresetRawJson(id: String, newRawJson: String): Boolean {
        val cur = synchronized(lock) { presetsMap[id] } ?: return false
        val parsed = PresetParser.parse(newRawJson, cur.fileName.ifBlank { cur.name }) ?: return false
        val bytes = newRawJson.trim().toByteArray(Charsets.UTF_8)
        val file = getPresetFile(cur)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val latest = presetsMap[id] ?: return false
            presetsMap[id] = latest.copy(
                promptCount = parsed.prompts.size,
                enabledPromptCount = parsed.prompts.count { it.enabled },
                embeddedRegexCount = parsed.embeddedRegexScripts.size,
                embeddedHelperCount = parsed.embeddedHelperScripts.size,
                temperature = parsed.temperature,
                topP = parsed.topP,
                maxTokens = parsed.maxTokens,
                fileSize = file.length(),
                contentHash = contentHash
            )
        }
        savePresetsIndex()
        return true
    }

    // ==================== COMPONENTS MODULE (Regex / Helper / QR) ====================

    private fun loadComponentsLocked() {
        if (!compsIndexFile.exists()) return
        try {
            val arr = JSONArray(compsIndexFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val compName = o.optString("name", "未命名组件")
                val compFileName = o.optString("fileName", "")
                val (autoSeries, autoVer) = VersionGrouper.extractSeriesAndVersion(compName.ifBlank { compFileName })
                val rec = ComponentRecord(
                    id = o.optString("id"),
                    name = compName,
                    fileName = compFileName,
                    type = o.optString("type", "regex"),
                    summary = o.optString("summary", ""),
                    urls = readJsonStringList(o.optJSONArray("urls")),
                    linkedTargetType = o.optString("linkedTargetType", ""),
                    linkedTargetId = o.optString("linkedTargetId", ""),
                    linkedTargetName = o.optString("linkedTargetName", ""),
                    compFile = o.optString("compFile", ""),
                    fileSize = o.optLong("fileSize", 0L),
                    contentHash = o.optString("contentHash", ""),
                    seriesKey = o.optString("seriesKey", "").ifBlank { autoSeries },
                    seriesName = o.optString("seriesName", ""),
                    versionTag = healTruncatedVersionTag(o.optString("versionTag", ""), autoVer),
                    categories = readJsonStringList(o.optJSONArray("categories")),
                    addedAt = o.optLong("addedAt", 0L)
                )
                if (rec.id.isNotEmpty()) componentsMap[rec.id] = rec
            }
        } catch (_: Exception) {
        }
    }

    private fun saveComponentsIndex() {
        val json = synchronized(lock) {
            val arr = JSONArray()
            for (c in componentsMap.values) {
                arr.put(JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("fileName", c.fileName)
                    put("type", c.type)
                    put("summary", c.summary)
                    put("urls", JSONArray(c.urls))
                    put("linkedTargetType", c.linkedTargetType)
                    put("linkedTargetId", c.linkedTargetId)
                    put("linkedTargetName", c.linkedTargetName)
                    put("compFile", c.compFile)
                    put("fileSize", c.fileSize)
                    put("contentHash", c.contentHash)
                    put("seriesKey", c.seriesKey)
                    if (c.seriesName.isNotEmpty()) put("seriesName", c.seriesName)
                    put("versionTag", c.versionTag)
                    if (c.categories.isNotEmpty()) put("categories", JSONArray(c.categories))
                    put("addedAt", c.addedAt)
                })
            }
            refreshCountsLocked()
            arr.toString()
        }
        atomicWrite(compsIndexFile, json)
        val snap = synchronized(lock) { componentsMap.values.toList() }
        AsyncDiskWriter.runSerialized { VaultDatabase.getInstance(appContext).replaceModuleComponents(snap) }
    }

    fun getComponentFile(rec: ComponentRecord): File = File(componentsDir, rec.compFile)
    fun getVersionsForComponent(seriesKey: String): List<ComponentRecord> = synchronized(lock) {
        if (seriesKey.isBlank()) return emptyList()
        componentsMap.values.filter { it.seriesKey == seriesKey }.sortedByDescending { it.addedAt }
    }

    fun readComponentText(rec: ComponentRecord): String {
        val f = getComponentFile(rec)
        if (!f.exists()) return ""
        val lower = rec.fileName.ifBlank { rec.compFile }.lowercase()
        if (lower.endsWith(".docx")) {
            return extractDocxPlainText(f).ifBlank { "Word 文档（${formatBytesSimple(f.length())}），可点击「导出」保存原文件。" }
        }
        if (lower.endsWith(".doc") || lower.endsWith(".pdf") || lower.endsWith(".rtf")) {
            return "文档原件（${formatBytesSimple(f.length())}），请点击「导出」保存后用系统阅读器打开。"
        }
        return f.readText(Charsets.UTF_8)
    }

    private fun extractDocxPlainText(file: File): String {
        return try {
            java.util.zip.ZipInputStream(file.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == "word/document.xml") {
                        val xml = zis.readBytes().toString(Charsets.UTF_8)
                        val text = xml
                            .replace(Regex("</w:p>"), "\n")
                            .replace(Regex("<w:br[^>]*/?>"), "\n")
                            .replace(Regex("<w:tab[^>]*/?>"), "\t")
                            .replace(Regex("<[^>]+>"), "")
                            .replace("&amp;", "&")
                            .replace("&lt;", "<")
                            .replace("&gt;", ">")
                            .replace("&quot;", "\"")
                            .replace("&apos;", "'")
                            .replace(Regex("\n{3,}"), "\n\n")
                            .trim()
                        return text
                    }
                    zis.closeEntry()
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatBytesSimple(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }

    fun importDocumentBytes(
        bytes: ByteArray,
        fileName: String,
        displayName: String = ""
    ): Pair<ComponentRecord?, Boolean> {
        if (bytes.isEmpty()) return null to false
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val existing = componentsMap.values.firstOrNull { it.contentHash == contentHash }
            if (existing != null) return existing to true
        }
        val ext = fileName.substringAfterLast('.', "txt").lowercase()
            .filter { it.isLetterOrDigit() }.ifBlank { "txt" }
        val id = "comp_$contentHash"
        val compFileName = "$id.$ext"
        val file = File(componentsDir, compFileName)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)

        val cleanName = displayName.trim().ifBlank { fileName.substringBeforeLast('.').ifBlank { fileName } }
        val summary = when (ext) {
            "docx", "doc" -> "Word 文档 · ${formatBytesSimple(file.length())}"
            "pdf" -> "PDF 文档 · ${formatBytesSimple(file.length())}"
            "md" -> "Markdown · ${formatBytesSimple(file.length())}"
            "rtf" -> "RTF 文档 · ${formatBytesSimple(file.length())}"
            else -> "文本笔记 · ${bytes.toString(Charsets.UTF_8).length} 字"
        }
        val (seriesKey, versionTag) = VersionGrouper.extractSeriesAndVersion(cleanName)
        val rec = ComponentRecord(
            id = id,
            name = cleanName,
            fileName = fileName,
            type = "doc",
            summary = summary,
            urls = emptyList(),
            compFile = compFileName,
            fileSize = file.length(),
            contentHash = contentHash,
            seriesKey = seriesKey,
            versionTag = versionTag,
            addedAt = System.currentTimeMillis()
        )
        synchronized(lock) { componentsMap[id] = rec }
        saveComponentsIndex()
        return rec to false
    }

    fun searchComponents(
        query: String,
        filter: String = "all",
        categoryFilter: String = "",
        catMgr: CategoryManager? = null
    ): List<ComponentRecord> {
        val q = query.trim().lowercase()
        val base = synchronized(lock) {
            var list = componentsMap.values.toList()
            if (categoryFilter.isNotBlank() && catMgr != null) {
                list = list.filter { catMgr.matchesFilter(it.categories, categoryFilter) }
            }
            list = when (filter) {
                "regex" -> list.filter { it.type == "regex" }
                "helper" -> list.filter { it.type == "helper" }
                "qr" -> list.filter { it.type == "qr" }
                "doc" -> list.filter { it.type == "doc" }
                "global" -> list.filter { it.linkedTargetId.isEmpty() }
                "linked" -> list.filter { it.linkedTargetId.isNotEmpty() }
                else -> list
            }
            list.sortedByDescending { it.addedAt }
        }
        if (q.isEmpty()) return base
        val primary = mutableListOf<ComponentRecord>()
        val secondary = mutableListOf<ComponentRecord>()
        val includeCode = isSearchIncludeCodeEnabled()
        for (comp in base) {
            val metaMatch = comp.name.lowercase().contains(q) ||
                comp.fileName.lowercase().contains(q) ||
                comp.summary.lowercase().contains(q) ||
                comp.linkedTargetName.lowercase().contains(q) ||
                comp.categories.any { c -> c.lowercase().contains(q) }
            if (metaMatch) {
                primary.add(comp)
            } else if (q.length >= 2 && (includeCode || comp.type == "doc" || comp.type == "qr") &&
                matchSections(getComponentSearchDoc(comp), q) != null
            ) {
                secondary.add(comp)
            }
        }
        return primary + secondary
    }

    fun setComponentCategories(id: String, categories: List<String>) {
        val clean = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            val cur = componentsMap[id] ?: return
            componentsMap[id] = cur.copy(categories = clean)
        }
        saveComponentsIndex()
    }

    fun batchDeltaUpdateComponentCategories(ids: List<String>, added: Set<String>, removed: Set<String>) {
        if (ids.isEmpty() || (added.isEmpty() && removed.isEmpty())) return
        var changed = false
        synchronized(lock) {
            for (id in ids) {
                val cur = componentsMap[id] ?: continue
                val next = (cur.categories.toSet() + added - removed).toList()
                if (next != cur.categories) {
                    componentsMap[id] = cur.copy(categories = next)
                    changed = true
                }
            }
        }
        if (changed) saveComponentsIndex()
    }

    fun renameComponentCategoryPrefix(oldPrefix: String, newPrefix: String): Int {
        if (oldPrefix.isBlank() || newPrefix.isBlank() || oldPrefix == newPrefix) return 0
        var migrated = 0
        synchronized(lock) {
            for ((id, rec) in componentsMap.entries.toList()) {
                if (rec.categories.isEmpty()) continue
                val updated = rec.categories.map { cat ->
                    when {
                        cat == oldPrefix -> newPrefix
                        cat.startsWith("$oldPrefix/") -> newPrefix + cat.removePrefix(oldPrefix)
                        else -> cat
                    }
                }.distinct()
                if (updated != rec.categories) {
                    componentsMap[id] = rec.copy(categories = updated)
                    migrated++
                }
            }
        }
        if (migrated > 0) saveComponentsIndex()
        return migrated
    }

    fun removeComponentCategoryPrefix(prefix: String): Int {
        if (prefix.isBlank()) return 0
        var cleaned = 0
        synchronized(lock) {
            for ((id, rec) in componentsMap.entries.toList()) {
                if (rec.categories.isEmpty()) continue
                val updated = rec.categories.filterNot { it == prefix || it.startsWith("$prefix/") }
                if (updated.size != rec.categories.size) {
                    componentsMap[id] = rec.copy(categories = updated)
                    cleaned++
                }
            }
        }
        if (cleaned > 0) saveComponentsIndex()
        return cleaned
    }

    fun getComponentsLinkedTo(targetType: String, targetId: String): List<ComponentRecord> {
        synchronized(lock) {
            return componentsMap.values.filter {
                it.linkedTargetType == targetType && it.linkedTargetId == targetId
            }
        }
    }

    fun linkComponent(componentId: String, targetType: String, targetId: String, targetName: String) {
        synchronized(lock) {
            val cur = componentsMap[componentId] ?: return
            componentsMap[componentId] = cur.copy(
                linkedTargetType = targetType,
                linkedTargetId = targetId,
                linkedTargetName = targetName
            )
        }
        saveComponentsIndex()
    }

    fun importComponentUris(uris: List<Uri>): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(appContext, uri)
            val name = doc?.name ?: "component_${System.currentTimeMillis()}.json"
            scanned++
            try {
                val text = appContext.contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: continue
                val (rec, isDup, addedUrls) = importComponentText(text, name)
                if (isDup) dups++
                else if (rec != null) {
                    matched++
                    newUrls += addedUrls
                }
            } catch (_: Exception) {
            }
        }
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun scanComponentsTreeUri(
        treeUri: Uri,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IllegalStateException("无法读取所选目录")
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0

        fun walk(dir: DocumentFile) {
            val children = try { dir.listFiles() } catch (_: Exception) { return }
            for (child in children) {
                val name = child.name ?: continue
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "json" && ext != "js") continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val text = appContext.contentResolver.openInputStream(child.uri)?.use {
                        it.bufferedReader(Charsets.UTF_8).readText()
                    } ?: continue
                    val (rec, isDup, addedUrls) = importComponentText(text, name)
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(root)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    fun importComponentFromText(rawText: String, fileName: String): Triple<ComponentRecord?, Boolean, Int> =
        importComponentText(rawText, fileName)

    fun scanComponentsLocalDir(
        rootDir: File,
        onProgress: (scanned: Int, matched: Int) -> Unit = { _, _ -> }
    ): ScanResult {
        var scanned = 0
        var matched = 0
        var newUrls = 0
        var dups = 0
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (child.isDirectory) {
                    if (name != "vault" && name != ".git") walk(child)
                    continue
                }
                if (!child.isFile) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "json" && ext != "js") continue
                scanned++
                if (scanned % 10 == 0) onProgress(scanned, matched)
                try {
                    val (rec, isDup, addedUrls) = importComponentText(child.readText(Charsets.UTF_8), name)
                    if (isDup) dups++
                    else if (rec != null) {
                        matched++
                        newUrls += addedUrls
                    }
                } catch (_: Exception) {
                }
            }
        }
        walk(rootDir)
        onProgress(scanned, matched)
        return ScanResult(scanned, matched, newUrls, dups)
    }

    private fun importComponentText(rawText: String, fileName: String): Triple<ComponentRecord?, Boolean, Int> {
        val parsed = ComponentParser.parse(rawText, fileName) ?: return Triple(null, false, 0)
        val bytes = rawText.trim().toByteArray(Charsets.UTF_8)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val existing = componentsMap.values.firstOrNull { it.contentHash == contentHash }
            if (existing != null) return Triple(existing, true, 0)
        }
        val id = "comp_$contentHash"
        val ext = if (fileName.endsWith(".js", ignoreCase = true)) "js" else "json"
        val compFileName = "$id.$ext"
        val file = File(componentsDir, compFileName)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)

        val (urls, _) = UrlExtractor.extract(rawText)
        val newUrls = vaultRepo.registerExternalUrls("comp:$id", urls)

        val (seriesKey, versionTag) = VersionGrouper.extractSeriesAndVersion(parsed.name.ifBlank { fileName })
        val rec = ComponentRecord(
            id = id,
            name = parsed.name,
            fileName = fileName,
            type = parsed.type,
            summary = parsed.summary,
            urls = urls,
            compFile = compFileName,
            fileSize = file.length(),
            contentHash = contentHash,
            seriesKey = seriesKey,
            versionTag = versionTag,
            addedAt = System.currentTimeMillis()
        )
        synchronized(lock) { componentsMap[id] = rec }
        saveComponentsIndex()
        return Triple(rec, false, newUrls)
    }

    fun deleteComponent(id: String): VaultRepository.DeleteSourceResult? {
        val removed = synchronized(lock) { componentsMap.remove(id) } ?: return null
        try { getComponentFile(removed).delete() } catch (_: Exception) {}
        val assetRes = vaultRepo.unregisterExternalOwner("comp:$id")
        saveComponentsIndex()
        return assetRes
    }

    fun updateComponentRawText(id: String, newRawText: String): Boolean {
        val cur = synchronized(lock) { componentsMap[id] } ?: return false
        val parseFileName = if (cur.name.isNotBlank()) {
            renamedFileName(cur.fileName, cur.name)
        } else {
            cur.fileName.ifBlank { cur.name }
        }
        val parsed = ComponentParser.parse(newRawText, parseFileName) ?: return false
        val bytes = newRawText.trim().toByteArray(Charsets.UTF_8)
        val file = getComponentFile(cur)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        val (urls, _) = UrlExtractor.extract(newRawText)
        vaultRepo.registerExternalUrls("comp:$id", urls)
        val contentHash = sha256Short(bytes)
        synchronized(lock) {
            val latest = componentsMap[id] ?: return false
            componentsMap[id] = latest.copy(
                name = latest.name.ifBlank { parsed.name },
                type = parsed.type,
                summary = parsed.summary,
                urls = urls,
                fileSize = file.length(),
                contentHash = contentHash
            )
        }
        saveComponentsIndex()
        return true
    }

    // ==================== HELPERS ====================

    private fun readJsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun atomicWrite(target: File, content: String) {
        AsyncDiskWriter.schedule("res_${target.absolutePath}", target, delayMs = 240L) { content }
    }

    companion object {
        @Volatile
        private var INSTANCE: ResourceLibraryRepository? = null

        fun getInstance(context: Context): ResourceLibraryRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ResourceLibraryRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

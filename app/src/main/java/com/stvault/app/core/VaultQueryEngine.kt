package com.stvault.app.core

import android.content.Context
import com.stvault.app.model.CharacterRecord
import com.stvault.app.model.ComponentRecord
import com.stvault.app.model.GroupedItem
import com.stvault.app.model.PresetRecord
import com.stvault.app.model.SourceRowUi
import com.stvault.app.model.UrlRecord
import com.stvault.app.model.WorldBookRecord
import com.stvault.app.ui.ResourceDetailActivity
import java.text.Collator
import java.util.Locale

/**
 * Pure, UI-free query, filtering, version-grouping, and sorting engine for all 6 Vault workspaces.
 * Designed to run exclusively on [kotlinx.coroutines.Dispatchers.Default] with zero main-thread work.
 */
object VaultQueryEngine {

    fun queryBackgrounds(
        ctx: Context,
        bgRepo: BackgroundRepository,
        catManager: CategoryManager,
        query: String,
        category: String,
        filter: String
    ): List<BackgroundRecord> {
        val bridge = TavernBridgeManager.getInstance(ctx)
        return bgRepo.getAll(query, category, catManager).filter { rec ->
            when (filter) {
                "bound" -> bgRepo.countThemesBoundTo(rec.id) > 0
                "unbound" -> bgRepo.countThemesBoundTo(rec.id) == 0
                "installed" -> bridge.isBackgroundInstalled(rec.name, rec.fileName)
                "not_installed" -> !bridge.isBackgroundInstalled(rec.name, rec.fileName)
                else -> true
            }
        }
    }

    fun queryThemes(
        repo: VaultRepository,
        query: String,
        filter: String,
        category: String,
        groupVariants: Boolean,
        sort: String,
        libRepo: ResourceLibraryRepository? = null
    ): List<SourceRowUi> {
        if (filter != "has_comp" || libRepo == null) {
            return repo.searchSourceRows(query, filter, category, groupVariants, sort)
        }
        val linkedThemeIds = libRepo.searchComponents("", "all")
            .asSequence()
            .filter { it.linkedHostType == "theme" && it.linkedHostId.isNotEmpty() }
            .map { it.linkedHostId }
            .toHashSet()
        if (linkedThemeIds.isEmpty()) return emptyList()
        val linkedSeriesKeys = repo.getAllSources()
            .asSequence()
            .filter { it.id in linkedThemeIds && it.seriesKey.isNotEmpty() }
            .map { it.seriesKey }
            .toHashSet()
        return repo.searchSourceRows(query, "all", category, groupVariants, sort).filter { row ->
            row.source.id in linkedThemeIds ||
                (row.source.seriesKey.isNotEmpty() && row.source.seriesKey in linkedSeriesKeys)
        }
    }

    fun queryUrls(
        repo: VaultRepository,
        query: String,
        filter: String
    ): List<UrlRecord> = repo.searchUrls(query, filter)

    fun queryCharacters(
        ctx: Context,
        libRepo: ResourceLibraryRepository,
        query: String,
        filter: String,
        category: String,
        groupVersions: Boolean,
        sort: String
    ): Pair<List<GroupedItem<CharacterRecord>>, Int> {
        val baseFilter = if (filter == "multi_version") "all" else filter
        val chars = libRepo.searchCharacters(query, baseFilter, category)
        val rawG = VersionGrouper.groupBySeries(
            chars, groupVersions, { it.seriesKey }, { it.addedAt }, { it.id },
            { key -> VersionGrouper.getPreferredVersion(ctx, ResourceDetailActivity.TYPE_CHARACTER, key) }
        )
        val filtered = if (filter == "multi_version") rawG.filter { it.versionCount > 1 } else rawG
        val sorted = sortGroupedItems(
            filtered,
            sort,
            getDisplayName = { if (it.versionCount > 1) it.primary.seriesName.ifBlank { it.primary.name } else it.primary.name },
            getTime = { it.addedAt },
            getMetric = { it.fileSize }
        )
        return sorted to chars.size
    }

    fun queryWorldBooks(
        ctx: Context,
        libRepo: ResourceLibraryRepository,
        query: String,
        filter: String,
        category: String,
        groupVersions: Boolean,
        sort: String
    ): Pair<List<GroupedItem<WorldBookRecord>>, Int> {
        val baseFilter = if (filter == "multi_version") "all" else filter
        val books = libRepo.searchWorldBooks(query, baseFilter, category)
        val rawG = VersionGrouper.groupBySeries(
            books, groupVersions, { it.seriesKey }, { it.addedAt }, { it.id },
            { key -> VersionGrouper.getPreferredVersion(ctx, ResourceDetailActivity.TYPE_WORLDBOOK, key) }
        )
        val filtered = if (filter == "multi_version") rawG.filter { it.versionCount > 1 } else rawG
        val sorted = sortGroupedItems(
            filtered,
            sort,
            getDisplayName = { if (it.versionCount > 1) it.primary.seriesName.ifBlank { it.primary.name } else it.primary.name },
            getTime = { it.addedAt },
            getMetric = { it.entryCount.toLong() }
        )
        return sorted to books.size
    }

    fun queryPresets(
        ctx: Context,
        libRepo: ResourceLibraryRepository,
        query: String,
        groupVersions: Boolean,
        sort: String
    ): Pair<List<GroupedItem<PresetRecord>>, Int> {
        val presets = libRepo.searchPresets(query)
        val rawG = VersionGrouper.groupBySeries(
            presets, groupVersions, { it.seriesKey }, { it.addedAt }, { it.id },
            { key -> VersionGrouper.getPreferredVersion(ctx, ResourceDetailActivity.TYPE_PRESET, key) }
        )
        val sorted = sortGroupedItems(
            rawG,
            sort,
            getDisplayName = { if (it.versionCount > 1) it.primary.seriesName.ifBlank { it.primary.name } else it.primary.name },
            getTime = { it.addedAt },
            getMetric = { it.promptCount.toLong() }
        )
        return sorted to presets.size
    }

    fun queryComponents(
        ctx: Context,
        libRepo: ResourceLibraryRepository,
        catManager: CategoryManager,
        query: String,
        filter: String,
        category: String,
        groupVersions: Boolean
    ): Pair<List<GroupedItem<ComponentRecord>>, Int> {
        val list = libRepo.searchComponents(query, filter, category, catManager)
        val grouped = VersionGrouper.groupBySeries(
            list, groupVersions, { it.seriesKey }, { it.addedAt }, { it.id },
            { key -> VersionGrouper.getPreferredVersion(ctx, "component", key) }
        )
        return grouped to list.size
    }

    fun <T> sortGroupedItems(
        list: List<GroupedItem<T>>,
        sort: String,
        getDisplayName: (GroupedItem<T>) -> String,
        getTime: (T) -> Long,
        getMetric: (T) -> Long
    ): List<GroupedItem<T>> {
        val zhCollator = Collator.getInstance(Locale.CHINA)
        return when (sort) {
            "oldest" -> list.sortedBy { getTime(it.primary) }
            "name_asc" -> list.sortedWith { a, b -> zhCollator.compare(getDisplayName(a), getDisplayName(b)) }
            "name_desc" -> list.sortedWith { a, b -> zhCollator.compare(getDisplayName(b), getDisplayName(a)) }
            "size_desc" -> list.sortedByDescending { getMetric(it.primary) }
            else -> list.sortedByDescending { getTime(it.primary) }
        }
    }
}

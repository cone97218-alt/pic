package com.stvault.app.ui.detail

import android.graphics.Color
import java.io.File

/**
 * Shared UI item models for [com.stvault.app.ui.ResourceDetailActivity] and its per-module builders.
 */
sealed class DetailItem {
    data class CharHeader(val name: String, val subtitle: String, val tags: List<String>, val coverFile: File?) : DetailItem()
    data class ParamRow(val params: List<Pair<String, String>>) : DetailItem()
    data class CompactSummary(val text: String) : DetailItem()
    data class SectionTitle(val title: String) : DetailItem()
    data class ActionStrip(val leftText: String, val actionLabel: String, val onAction: () -> Unit) : DetailItem()
    data class TextBlock(
        val title: String,
        val body: String,
        val compact: Boolean,
        val defaultPreviewChars: Int? = null,
        val onPreview: (() -> Unit)? = null,
        val onEdit: (() -> Unit)? = null
    ) : DetailItem()
    data class GroupHeader(
        val title: String,
        val subtitle: String,
        val enabled: Boolean,
        val collapsed: Boolean,
        val onToggle: () -> Unit
    ) : DetailItem()
    data class SentSegment(
        val index: Int,
        val identifier: String,
        val role: String,
        val sourceName: String,
        val content: String,
        val isMarker: Boolean,
        val onJumpToEntry: () -> Unit,
        val onEdit: (() -> Unit)? = null
    ) : DetailItem()
    data class CollapsibleEntry(
        val title: String,
        val subtitle: String,
        val body: String,
        val dotColor: Int,
        val dimmed: Boolean = false,
        val onPreview: (() -> Unit)? = null,
        val onEdit: (() -> Unit)? = null,
        val entryKey: String = ""
    ) : DetailItem()
}

object DetailRenderConstants {
    val DOT_GREEN = Color.parseColor("#10B981")
    val DOT_BLUE = Color.parseColor("#3B82F6")
    val DOT_GRAY = Color.parseColor("#A1A1AA")
    const val GREETING_PREVIEW_CHARS = 180

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes} B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }
}

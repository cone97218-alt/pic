package com.stvault.app.ui

import android.content.Context
import android.os.Looper
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import com.stvault.app.core.ImageDownloader
import com.stvault.app.core.VaultRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified WebView rendering sandbox helpers shared by [ThemePreviewActivity]
 * and [ComponentPreviewActivity]:
 *  - Single source of truth for CSS `@import` extraction (preserving semicolons in Google Fonts CSS2 URLs)
 *  - Offline Vault asset & APK asset interception + fast-404 for known dead URLs
 *  - MIME type detection & CORS headers
 *  - Idle-time Chromium engine warmup to eliminate first-open preview stutter
 */
object StWebViewSandbox {

    const val ST_LOCAL_ORIGIN = "https://st-preview.local/"

    private val warmedUp = AtomicBoolean(false)

    private val IMPORT_REGEX = Regex(
        """@import\s+(?:url\(\s*(?:"(https?://[^"]+)"|'(https?://[^']+)'|(https?://[^)\s]+))\s*\)|"(https?://[^"]+)"|'(https?://[^']+)')[^;\r\n]*;?""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Pre-warms Android's Chromium WebView engine on main-thread idle so the first
     * Theme / Component preview opens noticeably faster without leaking any Activity context.
     */
    fun warmupEngineOnIdle(appContext: Context) {
        if (!warmedUp.compareAndSet(false, true)) return
        try {
            Looper.getMainLooper().queue.addIdleHandler {
                try {
                    WebSettings.getDefaultUserAgent(appContext.applicationContext)
                } catch (_: Exception) {
                }
                false
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Moves render-blocking `@import url(...)` statements out of `<style>` into non-blocking
     * `<link rel="stylesheet" media="print" onload="this.media='all'">` tags.
     * Returns Pair(safeCustomCss, asyncLinksHtml).
     */
    fun extractNonBlockingCssImports(
        customCss: String,
        vaultRepo: VaultRepository
    ): Pair<String, String> {
        val asyncLinks = StringBuilder()
        val nonBlocking = IMPORT_REGEX.replace(customCss) { m ->
            val importUrl = (1..5).firstNotNullOfOrNull { idx ->
                m.groupValues.getOrNull(idx)?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            if (importUrl.isNotEmpty() && !vaultRepo.isKnownDeadUrl(importUrl)) {
                asyncLinks.append(
                    """<link rel="stylesheet" href="${escapeHtml(importUrl)}" media="print" onload="this.media='all'">""" + "\n"
                )
            }
            ""
        }.replace("</style>", "<\\/style>", ignoreCase = true)
        return nonBlocking to asyncLinks.toString()
    }

    /** Builds a CORS-enabled image response with exact magic-byte MIME detection. */
    fun buildImageResponse(file: File): WebResourceResponse? {
        if (!file.exists()) return null
        return try {
            val bytes = file.readBytes()
            val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
            WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(bytes)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun buildNotFoundResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "UTF-8",
            404,
            "Not Found",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )

    /**
     * Intercepts bundled `st_preview/` APK assets and offline cached HTTP/HTTPS URLs from [VaultRepository].
     * Returns null if WebView should proceed with the default network request.
     */
    fun interceptSharedResources(
        context: Context,
        vaultRepo: VaultRepository,
        url: String,
        localOrigin: String = ST_LOCAL_ORIGIN
    ): WebResourceResponse? {
        if (url.startsWith(localOrigin)) {
            val relPath = url.removePrefix(localOrigin).substringBefore('?').substringBefore('#')
            if (relPath.isNotEmpty() && !relPath.contains("..")) {
                return try {
                    val bytes = context.assets.open("st_preview/$relPath").use { it.readBytes() }
                    val mime = guessMime(relPath)
                    val encoding = if (mime.startsWith("text/") || mime == "application/javascript") "UTF-8" else null
                    val headers = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "public, max-age=31536000"
                    )
                    WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(bytes))
                } catch (_: Exception) {
                    buildNotFoundResponse()
                }
            }
            return buildNotFoundResponse()
        }

        if (url.startsWith("http://") || url.startsWith("https://")) {
            val cached = vaultRepo.findCachedFileForUrl(url)
            if (cached != null) {
                return try {
                    WebResourceResponse(
                        cached.second,
                        null,
                        200,
                        "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        FileInputStream(cached.first)
                    )
                } catch (_: Exception) {
                    null
                }
            }
            if (vaultRepo.isKnownDeadUrl(url)) {
                return buildNotFoundResponse()
            }
        }
        return null
    }

    fun guessMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "css" -> "text/css"
        "js" -> "application/javascript"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "html", "htm" -> "text/html"
        else -> "application/octet-stream"
    }

    fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}

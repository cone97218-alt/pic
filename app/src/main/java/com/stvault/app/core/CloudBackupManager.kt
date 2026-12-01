package com.stvault.app.core

import android.content.Context
import android.os.Build
import android.util.Base64
import com.stvault.app.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * GitHub Private Repository incremental cloud backup & restore engine.
 *
 * Uses GitHub Git Data API (Trees + Blobs + Commits) so:
 *  - Unchanged files incur 0 bytes uploaded (compared via standard Git blob SHA-1).
 *  - Each backup produces a single atomic commit ("时光机" version history).
 *  - Strictly enforces `private == true` on the target repo; refuses to upload to public repos.
 *  - Never uploads sensitive tokens/credentials.
 */
class CloudBackupManager private constructor(private val appContext: Context) {

    data class Config(
        val token: String = "",
        val owner: String = "",
        val repo: String = DEFAULT_REPO_NAME,
        val branch: String = "main",
        val autoIntervalHours: Int = INTERVAL_OFF, // 0=off, 6, 12, 24
        val wifiOnly: Boolean = true,
        val includeAssetsCache: Boolean = false
    ) {
        val fullRepo: String get() = if (owner.isNotBlank() && repo.isNotBlank()) "$owner/$repo" else repo
        val isConfigured: Boolean get() = token.isNotBlank() && repo.isNotBlank()
    }

    data class Progress(
        val stage: String,
        val current: Int = 0,
        val total: Int = 0,
        val detail: String = "",
        val isRunning: Boolean = false,
        val trigger: String = ""
    )

    data class BackupResult(
        val success: Boolean,
        val upToDate: Boolean = false,
        val message: String,
        val commitSha: String = "",
        val addedCount: Int = 0,
        val updatedCount: Int = 0,
        val deletedCount: Int = 0,
        val uploadedBytes: Long = 0L,
        val skippedOversize: Int = 0,
        val totalFiles: Int = 0
    )

    data class RestoreResult(
        val success: Boolean,
        val message: String,
        val downloadedCount: Int = 0,
        val skippedSameCount: Int = 0,
        val deletedLocalCount: Int = 0,
        val downloadedBytes: Long = 0L
    )

    data class CommitRecord(
        val sha: String,
        val shortSha: String,
        val message: String,
        val timestampMs: Long
    )

    data class SnapshotItem(
        val module: String,      // "themes" | "characters" | "worldbooks" | "presets" | "components" | "backgrounds"
        val moduleLabel: String, // "美化" | "角色卡" | "世界书" | "预设" | "组件" | "背景"
        val name: String,
        val fileName: String,
        val repoPath: String,
        val blobSha: String,
        val subtitle: String
    )

    data class SyncLogEntry(
        val timestampMs: Long,
        val trigger: String, // "手动存档" / "定时存档" / "云端恢复"
        val success: Boolean,
        val summary: String
    )

    data class LocalStats(
        val fileCount: Int,
        val totalBytes: Long,
        val coreCount: Int = 0,
        val coreBytes: Long = 0L,
        val assetsCacheCount: Int = 0,
        val assetsCacheBytes: Long = 0L,
        val hasSyncCache: Boolean = false,
        val pendingNewCount: Int = 0,
        val pendingModifiedCount: Int = 0,
        val pendingBytes: Long = 0L
    )

    private data class LocalItem(
        val repoPath: String,
        val file: File?,           // non-null for disk files
        val inlineBytes: ByteArray?, // non-null for synthesized meta json
        val size: Long,
        val gitSha: String
    )

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val syncedCacheFile: File by lazy {
        File(appContext.filesDir, "cloud_backup_synced_cache.json")
    }

    private data class CachedEntry(val size: Long, val mtime: Long, val sha: String)

    private fun loadSyncedCache(): MutableMap<String, CachedEntry> {
        val map = HashMap<String, CachedEntry>()
        if (!syncedCacheFile.isFile) return map
        try {
            val root = JSONObject(syncedCacheFile.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val p = keys.next()
                val raw = root.optString(p, "")
                val parts = raw.split('|')
                if (parts.size == 3) {
                    val sz = parts[0].toLongOrNull() ?: continue
                    val mt = parts[1].toLongOrNull() ?: continue
                    val sha = parts[2]
                    if (sha.isNotEmpty()) map[p] = CachedEntry(sz, mt, sha)
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun saveSyncedCache(map: Map<String, CachedEntry>) {
        try {
            val root = JSONObject()
            for ((p, e) in map) {
                root.put(p, "${e.size}|${e.mtime}|${e.sha}")
            }
            val tmp = File(syncedCacheFile.parentFile, "${syncedCacheFile.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (syncedCacheFile.exists()) syncedCacheFile.delete()
            if (!tmp.renameTo(syncedCacheFile)) {
                tmp.copyTo(syncedCacheFile, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private val running = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val _progressFlow = MutableStateFlow(Progress(stage = "", isRunning = false))
    val progressFlow: StateFlow<Progress> = _progressFlow.asStateFlow()

    fun cancelCurrentTask() {
        if (running.get()) {
            cancelRequested.set(true)
            val cur = _progressFlow.value
            _progressFlow.value = cur.copy(stage = "正在取消任务...")
        }
    }

    private fun emitProgress(
        trigger: String,
        stage: String,
        current: Int = 0,
        total: Int = 0,
        detail: String = "",
        onProgress: ((Progress) -> Unit)? = null
    ) {
        val p = Progress(stage = stage, current = current, total = total, detail = detail, isRunning = true, trigger = trigger)
        _progressFlow.value = p
        onProgress?.invoke(p)
    }

    private fun clearProgress() {
        _progressFlow.value = Progress(stage = "", isRunning = false)
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun isRunning(): Boolean = running.get()

    fun getConfig(): Config = Config(
        token = prefs.getString(KEY_TOKEN, "").orEmpty().trim(),
        owner = prefs.getString(KEY_OWNER, "").orEmpty().trim(),
        repo = prefs.getString(KEY_REPO, DEFAULT_REPO_NAME).orEmpty().trim().ifEmpty { DEFAULT_REPO_NAME },
        branch = prefs.getString(KEY_BRANCH, "main").orEmpty().trim().ifEmpty { "main" },
        autoIntervalHours = prefs.getInt(KEY_INTERVAL_HOURS, INTERVAL_OFF),
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
        includeAssetsCache = prefs.getBoolean(KEY_INCLUDE_ASSETS, false)
    )

    fun saveConfig(
        token: String? = null,
        owner: String? = null,
        repo: String? = null,
        branch: String? = null,
        autoIntervalHours: Int? = null,
        wifiOnly: Boolean? = null,
        includeAssetsCache: Boolean? = null
    ) {
        val editor = prefs.edit()
        if (token != null) editor.putString(KEY_TOKEN, token.trim())
        if (owner != null) editor.putString(KEY_OWNER, owner.trim())
        if (repo != null) editor.putString(KEY_REPO, repo.trim().ifEmpty { DEFAULT_REPO_NAME })
        if (branch != null) editor.putString(KEY_BRANCH, branch.trim().ifEmpty { "main" })
        if (autoIntervalHours != null) editor.putInt(KEY_INTERVAL_HOURS, autoIntervalHours)
        if (wifiOnly != null) editor.putBoolean(KEY_WIFI_ONLY, wifiOnly)
        if (includeAssetsCache != null) editor.putBoolean(KEY_INCLUDE_ASSETS, includeAssetsCache)
        editor.apply()
    }

    fun getLastSyncAt(): Long = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
    fun getLastSyncSummary(): String = prefs.getString(KEY_LAST_SYNC_SUMMARY, "").orEmpty()

    fun getSyncLogs(): List<SyncLogEntry> {
        val raw = prefs.getString(KEY_SYNC_LOGS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<SyncLogEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    SyncLogEntry(
                        timestampMs = o.optLong("ts", 0L),
                        trigger = o.optString("trigger", ""),
                        success = o.optBoolean("ok", false),
                        summary = o.optString("summary", "")
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun appendSyncLog(trigger: String, success: Boolean, summary: String) {
        val now = System.currentTimeMillis()
        val list = getSyncLogs().toMutableList()
        list.add(0, SyncLogEntry(now, trigger, success, summary))
        while (list.size > 12) list.removeAt(list.lastIndex)
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject()
                    .put("ts", e.timestampMs)
                    .put("trigger", e.trigger)
                    .put("ok", e.success)
                    .put("summary", e.summary)
            )
        }
        prefs.edit()
            .putLong(KEY_LAST_SYNC_AT, now)
            .putString(KEY_LAST_SYNC_SUMMARY, summary)
            .putString(KEY_SYNC_LOGS, arr.toString())
            .apply()
    }

    /** Quickly counts local files split into core vs assets cache, and diffs against local synced cache. */
    fun computeLocalStats(): LocalStats {
        val vaultDir = VaultRepository.getInstance(appContext).getVaultRootDir()
        val includeAssets = getConfig().includeAssetsCache
        val syncedCache = loadSyncedCache()
        val hasCache = syncedCache.isNotEmpty()

        var coreCount = 0
        var coreBytes = 0L
        var assetsCount = 0
        var assetsBytes = 0L
        var pendingNew = 0
        var pendingMod = 0
        var pendingBytes = 0L

        fun checkFile(repoPath: String, f: File) {
            if (!hasCache) return
            val c = syncedCache[repoPath]
            val len = f.length()
            if (c == null) {
                pendingNew++
                pendingBytes += len
            } else if (c.size != len || c.mtime != f.lastModified()) {
                val sha = try { computeGitBlobSha(f) } catch (_: Exception) { "" }
                if (sha != c.sha) {
                    pendingMod++
                    pendingBytes += len
                }
            }
        }

        if (vaultDir.exists()) {
            vaultDir.walkTopDown().forEach { f ->
                if (f.isFile && !shouldIgnoreVaultFile(f)) {
                    val rel = f.relativeTo(vaultDir).invariantSeparatorsPath
                    val isAssets = isAssetsCacheRelPath(rel)
                    if (isAssets) {
                        assetsCount++
                        assetsBytes += f.length()
                        if (includeAssets) checkFile("vault/$rel", f)
                    } else {
                        coreCount++
                        coreBytes += f.length()
                        checkFile("vault/$rel", f)
                    }
                }
            }
        }
        val watchFile = File(appContext.filesDir, "discord_watch_v1.json")
        if (watchFile.isFile && watchFile.length() > 0L) {
            coreCount++
            coreBytes += watchFile.length()
            checkFile(WATCH_REPO_PATH, watchFile)
        }
        val activeCount = if (includeAssets) coreCount + assetsCount else coreCount
        val activeBytes = if (includeAssets) coreBytes + assetsBytes else coreBytes
        return LocalStats(
            fileCount = activeCount,
            totalBytes = activeBytes,
            coreCount = coreCount,
            coreBytes = coreBytes,
            assetsCacheCount = assetsCount,
            assetsCacheBytes = assetsBytes,
            hasSyncCache = hasCache,
            pendingNewCount = pendingNew,
            pendingModifiedCount = pendingMod,
            pendingBytes = pendingBytes
        )
    }

    private fun isAssetsCacheRelPath(rel: String): Boolean =
        rel.startsWith("assets/") || rel.startsWith("images/") || rel.startsWith("backgrounds/thumbs/")

    /**
     * Validates GitHub token and ensures the target PRIVATE repository exists.
     * If the repository does not exist yet, automatically creates it with `private = true`.
     * Refuses if an existing repository is public.
     */
    fun verifyAndEnsurePrivateRepo(rawToken: String, rawRepoInput: String): Pair<Boolean, String> {
        val token = rawToken.trim()
        if (token.isEmpty()) return false to "请先填写 GitHub Token"

        val parsedInput = rawRepoInput.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')
            .ifEmpty { DEFAULT_REPO_NAME }

        val inputParts = parsedInput.split('/').filter { it.isNotBlank() }
        val (explicitOwner, repoName) = when {
            inputParts.size >= 2 -> inputParts[0] to inputParts[1]
            else -> "" to inputParts.firstOrNull().orEmpty().ifEmpty { DEFAULT_REPO_NAME }
        }

        // 1. Verify token & fetch authenticated username
        val userResp = ghRequest("GET", "/user", token)
        if (!userResp.ok) {
            return false to "Token 验证失败（${userResp.code}）：${userResp.errorMessage}"
        }
        val userJson = try { JSONObject(userResp.body) } catch (_: Exception) { null }
        val login = userJson?.optString("login", "").orEmpty().trim()
        if (login.isEmpty()) return false to "无法获取 GitHub 用户名，请检查 Token"

        val owner = explicitOwner.ifEmpty { login }

        // 2. Check if repo exists
        val repoResp = ghRequest("GET", "/repos/$owner/$repoName", token)
        if (repoResp.ok) {
            val repoJson = try { JSONObject(repoResp.body) } catch (_: Exception) { null }
            val isPrivate = repoJson?.optBoolean("private", false) == true
            if (!isPrivate) {
                return false to "安全拦截：$owner/$repoName 是公开仓库！请改用私有仓库或换一个新仓库名让 App 自动创建。"
            }
            val defaultBranch = repoJson?.optString("default_branch", "main").orEmpty().ifEmpty { "main" }
            saveConfig(token = token, owner = owner, repo = repoName, branch = defaultBranch)
            return true to "已连接私有仓库：$owner/$repoName（分支 $defaultBranch）"
        }

        if (repoResp.code != 404) {
            return false to "查询仓库失败（${repoResp.code}）：${repoResp.errorMessage}"
        }

        // 3. Repo not found -> auto-create PRIVATE repo under authenticated user
        if (!owner.equals(login, ignoreCase = true)) {
            return false to "仓库 $owner/$repoName 不存在，且所属账号不是当前登录用户（$login）"
        }

        val createBody = JSONObject()
            .put("name", repoName)
            .put("private", true)
            .put("auto_init", true)
            .put("description", "ST Theme Vault (酒馆匣) Cloud Backup")
        val createResp = ghRequest("POST", "/user/repos", token, createBody.toString())
        if (!createResp.ok) {
            val hint = if (createResp.code == 403 || createResp.code == 404) {
                "请确认 Token 勾选了新建/管理仓库权限（Classic 选 repo，Fine-grained 选 Administration + Contents 读写）"
            } else {
                createResp.errorMessage
            }
            return false to "自动创建私有仓库失败（${createResp.code}）：$hint"
        }

        val createdJson = try { JSONObject(createResp.body) } catch (_: Exception) { null }
        val defaultBranch = createdJson?.optString("default_branch", "main").orEmpty().ifEmpty { "main" }
        saveConfig(token = token, owner = login, repo = repoName, branch = defaultBranch)
        // Give GitHub a brief moment to finalize auto_init commit
        try { Thread.sleep(800) } catch (_: InterruptedException) {}
        return true to "已自动创建私有仓库：$login/$repoName"
    }

    /**
     * Performs an incremental backup to the configured GitHub private repository.
     */
    fun backupNow(
        trigger: String = "手动存档",
        onProgress: ((Progress) -> Unit)? = null
    ): BackupResult {
        if (!running.compareAndSet(false, true)) {
            return BackupResult(false, message = "已有云端任务正在执行中，请稍候")
        }
        cancelRequested.set(false)
        try {
            // Ensure all pending debounced repository writes hit disk before scanning
            AsyncDiskWriter.flushAllBlocking()
            val cfg = getConfig()
            if (!cfg.isConfigured) {
                return BackupResult(false, message = "尚未配置 GitHub 私有仓库")
            }

            emitProgress(trigger, "正在校验私有仓库权限...", onProgress = onProgress)
            val (owner, repo, branch) = resolveAndVerifyPrivateRepo(cfg)
                ?: return failAndLog(trigger, "仓库校验失败：请先在上方点击「测试并连接」确认私有仓库有效")
            if (cancelRequested.get()) return failAndLog(trigger, "已取消存档")

            // 1. Ensure branch HEAD exists (handles completely empty repos)
            val headCommitSha = ensureBranchHead(cfg.token, owner, repo, branch)
                ?: return failAndLog(trigger, "无法读取或初始化远端分支 $branch")

            // 2. Fetch remote HEAD tree (recursive)
            emitProgress(trigger, "正在拉取云端文件清单...", onProgress = onProgress)
            val headCommitResp = ghRequest("GET", "/repos/$owner/$repo/git/commits/$headCommitSha", cfg.token)
            if (!headCommitResp.ok) {
                return failAndLog(trigger, "读取远端提交失败（${headCommitResp.code}）：${headCommitResp.errorMessage}")
            }
            val baseTreeSha = JSONObject(headCommitResp.body).getJSONObject("tree").getString("sha")

            val treeResp = ghRequest("GET", "/repos/$owner/$repo/git/trees/$baseTreeSha?recursive=1", cfg.token)
            if (!treeResp.ok) {
                return failAndLog(trigger, "读取云端目录树失败（${treeResp.code}）：${treeResp.errorMessage}")
            }
            val treeJson = JSONObject(treeResp.body)
            val remoteBlobs = LinkedHashMap<String, String>() // path -> sha
            val treeArr = treeJson.optJSONArray("tree") ?: JSONArray()
            for (i in 0 until treeArr.length()) {
                val entry = treeArr.optJSONObject(i) ?: continue
                if (entry.optString("type") == "blob") {
                    remoteBlobs[entry.getString("path")] = entry.getString("sha")
                }
            }

            // 3. Scan local files & compute standard Git blob SHA-1
            emitProgress(trigger, "正在扫描本地资源并计算指纹...", onProgress = onProgress)
            val (localItems, skippedOversize) = collectLocalItems(cfg.includeAssetsCache)
            if (cancelRequested.get()) return failAndLog(trigger, "已取消存档")

            val localMap = LinkedHashMap<String, LocalItem>()
            for (item in localItems) {
                localMap[item.repoPath] = item
            }

            // 4. Diff local vs remote (ignoring manifest for up-to-date check)
            val toUpload = mutableListOf<LocalItem>()
            var addedCount = 0
            var updatedCount = 0
            for (item in localItems) {
                val remoteSha = remoteBlobs[item.repoPath]
                if (remoteSha == null) {
                    toUpload.add(item)
                    addedCount++
                } else if (remoteSha != item.gitSha) {
                    toUpload.add(item)
                    updatedCount++
                }
            }

            val deletedPaths = remoteBlobs.keys.filter { p ->
                isManagedRepoPath(p) && p != MANIFEST_REPO_PATH && !localMap.containsKey(p) &&
                    (cfg.includeAssetsCache || (!p.startsWith("vault/assets/") && !p.startsWith("vault/images/")))
            }
            val deletedCount = deletedPaths.size

            // Seed/update local synced cache with all items already matching remoteBlobs
            val syncedCache = loadSyncedCache()
            for (item in localItems) {
                if (remoteBlobs[item.repoPath] == item.gitSha && item.file != null) {
                    syncedCache[item.repoPath] = CachedEntry(item.size, item.file.lastModified(), item.gitSha)
                }
            }

            val catalogMissing = !remoteBlobs.containsKey(CATALOG_REPO_PATH)
            if (toUpload.isEmpty() && deletedCount == 0 && !catalogMissing) {
                saveSyncedCache(syncedCache)
                val msg = if (skippedOversize > 0) {
                    "云端已是最新（已跳过 $skippedOversize 个超 95MB 文件）"
                } else {
                    "云端已是最新，无需上传"
                }
                appendSyncLog(trigger, true, msg)
                return BackupResult(
                    success = true,
                    upToDate = true,
                    message = msg,
                    commitSha = headCommitSha,
                    skippedOversize = skippedOversize,
                    totalFiles = localItems.size
                )
            }

            // Build backup manifest JSON and human-readable CATALOG.md (clickable index on GitHub web)
            val totalBytes = localItems.sumOf { it.size }
            val manifestBytes = buildManifestJson(localItems.size, totalBytes)
            val manifestItem = LocalItem(
                repoPath = MANIFEST_REPO_PATH,
                file = null,
                inlineBytes = manifestBytes,
                size = manifestBytes.size.toLong(),
                gitSha = computeGitBlobSha(manifestBytes)
            )
            localMap[MANIFEST_REPO_PATH] = manifestItem
            if (remoteBlobs[MANIFEST_REPO_PATH] != manifestItem.gitSha) {
                toUpload.add(manifestItem)
            }

            val catalogBytes = buildCatalogMarkdown()
            val catalogItem = LocalItem(
                repoPath = CATALOG_REPO_PATH,
                file = null,
                inlineBytes = catalogBytes,
                size = catalogBytes.size.toLong(),
                gitSha = computeGitBlobSha(catalogBytes)
            )
            localMap[CATALOG_REPO_PATH] = catalogItem
            if (remoteBlobs[CATALOG_REPO_PATH] != catalogItem.gitSha) {
                toUpload.add(catalogItem)
            }

            // 5. Upload changed/new blobs in checkpoint batches (every 200 files committed to GitHub!)
            //    - Single-file failures are skipped & counted instead of aborting the whole run
            //    - Hitting GitHub's hourly rate limit or user cancel immediately commits already-uploaded blobs
            var currentCommitSha = headCommitSha
            var currentTreeSha = baseTreeSha
            val totalUploadedBytes = AtomicLong(0L)
            val totalSucceededCount = AtomicInteger(0)
            val totalFailedCount = AtomicInteger(0)
            val processedCount = AtomicInteger(0)
            val rateLimited = AtomicBoolean(false)
            val rateResetAtSec = AtomicLong(0L)

            val batches = toUpload.chunked(CHECKPOINT_BATCH_SIZE)
            val totalBatches = batches.size
            val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())

            for ((batchIdx, batch) in batches.withIndex()) {
                if (cancelRequested.get() || rateLimited.get()) break

                val batchUploadedShas = ConcurrentHashMap<String, String>()
                val pool = Executors.newFixedThreadPool(UPLOAD_CONCURRENCY)
                try {
                    val futures = batch.map { item ->
                        pool.submit {
                            if (cancelRequested.get() || rateLimited.get()) return@submit
                            val res = uploadBlobWithRetry(cfg.token, owner, repo, item)
                            if (res.rateLimited) {
                                rateLimited.set(true)
                                if (res.resetAtSec > 0L) rateResetAtSec.set(res.resetAtSec)
                                return@submit
                            }
                            if (res.sha != null) {
                                batchUploadedShas[item.repoPath] = res.sha
                                totalUploadedBytes.addAndGet(item.size)
                                totalSucceededCount.incrementAndGet()
                            } else {
                                totalFailedCount.incrementAndGet()
                            }
                            val done = processedCount.incrementAndGet()
                            val displayName = item.repoPath.substringAfterLast('/')
                            val failHint = if (totalFailedCount.get() > 0) " · 失败${totalFailedCount.get()}" else ""
                            emitProgress(
                                trigger = trigger,
                                stage = "[$trigger] 分批上传 (${batchIdx + 1}/$totalBatches)$failHint",
                                current = done,
                                total = toUpload.size,
                                detail = "$displayName (${formatBytes(item.size)})",
                                onProgress = onProgress
                            )
                        }
                    }
                    for (f in futures) {
                        try { f.get() } catch (_: Exception) {}
                    }
                } finally {
                    pool.shutdownNow()
                }

                // Commit this batch as an atomic checkpoint using base_tree (never loses progress!)
                if (batchUploadedShas.isNotEmpty()) {
                    emitProgress(
                        trigger = trigger,
                        stage = "[$trigger] 正在保存断点 (${batchIdx + 1}/$totalBatches)...",
                        current = processedCount.get(),
                        total = toUpload.size,
                        detail = "本批落盘 ${batchUploadedShas.size} 个文件",
                        onProgress = onProgress
                    )
                    val isLastBatch = (batchIdx == totalBatches - 1) && !cancelRequested.get() && !rateLimited.get()
                    val deleteNow = if (isLastBatch) deletedPaths else emptyList()
                    val commitLabel = if (totalBatches == 1 && !cancelRequested.get() && !rateLimited.get()) {
                        "$trigger $timeStr (+$addedCount ~$updatedCount -${deleteNow.size})"
                    } else {
                        "$trigger $timeStr [分批 ${batchIdx + 1}/$totalBatches · +${batchUploadedShas.size}]"
                    }
                    val committed = commitDeltaBatch(
                        token = cfg.token,
                        owner = owner,
                        repo = repo,
                        branch = branch,
                        parentCommitSha = currentCommitSha,
                        baseTreeSha = currentTreeSha,
                        uploadedShas = batchUploadedShas,
                        deletedPaths = deleteNow,
                        commitMessage = commitLabel
                    )
                    if (committed != null) {
                        currentCommitSha = committed.first
                        currentTreeSha = committed.second
                        for ((p, sha) in batchUploadedShas) {
                            val li = localMap[p]
                            if (li?.file != null) {
                                syncedCache[p] = CachedEntry(li.size, li.file.lastModified(), sha)
                            }
                        }
                        for (delP in deleteNow) syncedCache.remove(delP)
                        saveSyncedCache(syncedCache)
                    } else if (!rateLimited.get()) {
                        return failAndLog(
                            trigger,
                            "保存断点失败（已成功落盘 ${totalSucceededCount.get() - batchUploadedShas.size} 个，可重试续传）"
                        )
                    }
                }
            }

            // If there were only deletions (no uploads), commit the deletions cleanly
            if (toUpload.isEmpty() && deletedPaths.isNotEmpty() && !cancelRequested.get() && !rateLimited.get()) {
                val committed = commitDeltaBatch(
                    token = cfg.token,
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    parentCommitSha = currentCommitSha,
                    baseTreeSha = currentTreeSha,
                    uploadedShas = emptyMap(),
                    deletedPaths = deletedPaths,
                    commitMessage = "$trigger $timeStr (-${deletedPaths.size})"
                )
                if (committed != null) {
                    currentCommitSha = committed.first
                    currentTreeSha = committed.second
                }
            }

            val okCount = totalSucceededCount.get()
            val failCount = totalFailedCount.get()
            val uploadedBytesVal = totalUploadedBytes.get()
            val sizeText = formatBytes(uploadedBytesVal)

            if (rateLimited.get()) {
                val waitMin = if (rateResetAtSec.get() > 0L) {
                    ((rateResetAtSec.get() - System.currentTimeMillis() / 1000L).coerceAtLeast(60L) / 60L).toInt()
                } else 30
                val msg = "已保存断点（本轮落盘 $okCount 个 / $sizeText）；触发 GitHub 每小时限额，约 ${waitMin} 分钟后再点「立即存档」即可无缝续传"
                appendSyncLog(trigger, okCount > 0, msg)
                return BackupResult(
                    success = okCount > 0,
                    message = msg,
                    commitSha = currentCommitSha,
                    addedCount = okCount,
                    uploadedBytes = uploadedBytesVal,
                    skippedOversize = skippedOversize,
                    totalFiles = localItems.size
                )
            }

            if (cancelRequested.get()) {
                val msg = "已取消（已安全保存断点 $okCount 个 / $sizeText，下次点存档自动续传）"
                appendSyncLog(trigger, okCount > 0, msg)
                return BackupResult(
                    success = false,
                    message = msg,
                    commitSha = currentCommitSha,
                    addedCount = okCount,
                    uploadedBytes = uploadedBytesVal,
                    skippedOversize = skippedOversize,
                    totalFiles = localItems.size
                )
            }

            val summary = buildString {
                append("存档完成：已上传 $okCount 个（$sizeText）")
                if (deletedCount > 0) append("，清理 $deletedCount")
                if (failCount > 0) append("，跳过失败 $failCount 个（下次再点自动补传）")
                if (skippedOversize > 0) append("，跳过 $skippedOversize 个超大文件")
            }
            appendSyncLog(trigger, true, summary)
            return BackupResult(
                success = true,
                upToDate = false,
                message = summary,
                commitSha = currentCommitSha,
                addedCount = addedCount,
                updatedCount = updatedCount,
                deletedCount = deletedCount,
                uploadedBytes = uploadedBytesVal,
                skippedOversize = skippedOversize,
                totalFiles = localItems.size
            )
        } catch (e: Exception) {
            return failAndLog(trigger, "存档异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            cancelRequested.set(false)
            clearProgress()
            running.set(false)
        }
    }

    /** Lists recent cloud backup commits ("历史存档时光机"). */
    fun listHistory(limit: Int = 20): Pair<List<CommitRecord>, String?> {
        val cfg = getConfig()
        if (!cfg.isConfigured) return emptyList<CommitRecord>() to "尚未配置 GitHub 私有仓库"
        val owner = cfg.owner
        val repo = cfg.repo
        if (owner.isBlank()) return emptyList<CommitRecord>() to "请先点击「测试并连接」完成初始化"

        val resp = ghRequest(
            "GET",
            "/repos/$owner/$repo/commits?sha=${urlEncode(cfg.branch)}&per_page=$limit",
            cfg.token
        )
        if (!resp.ok) {
            return emptyList<CommitRecord>() to "获取历史存档失败（${resp.code}）：${resp.errorMessage}"
        }
        return try {
            val arr = JSONArray(resp.body)
            val list = mutableListOf<CommitRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sha = o.optString("sha", "")
                val commit = o.optJSONObject("commit") ?: continue
                val msg = commit.optString("message", "").lineSequence().firstOrNull().orEmpty()
                val dateIso = commit.optJSONObject("committer")?.optString("date", "").orEmpty()
                    .ifEmpty { commit.optJSONObject("author")?.optString("date", "").orEmpty() }
                list.add(
                    CommitRecord(
                        sha = sha,
                        shortSha = sha.take(7),
                        message = msg,
                        timestampMs = parseIso8601(dateIso)
                    )
                )
            }
            list to null
        } catch (e: Exception) {
            emptyList<CommitRecord>() to "解析历史存档失败：${e.message}"
        }
    }

    /**
     * Lists all human-readable entries (themes, characters, worldbooks, presets, components, backgrounds)
     * inside a specific historical commit by downloading only the lightweight index.json files.
     */
    fun listSnapshotEntries(commitSha: String): Pair<List<SnapshotItem>, String?> {
        val cfg = getConfig()
        if (!cfg.isConfigured || cfg.owner.isBlank()) {
            return emptyList<SnapshotItem>() to "尚未连接 GitHub 私有仓库"
        }
        val owner = cfg.owner
        val repo = cfg.repo

        val commitResp = ghRequest("GET", "/repos/$owner/$repo/git/commits/$commitSha", cfg.token)
        if (!commitResp.ok) {
            return emptyList<SnapshotItem>() to "读取历史存档失败（${commitResp.code}）：${commitResp.errorMessage}"
        }
        val treeSha = try {
            JSONObject(commitResp.body).getJSONObject("tree").getString("sha")
        } catch (_: Exception) {
            return emptyList<SnapshotItem>() to "解析存档目录树失败"
        }

        val treeResp = ghRequest("GET", "/repos/$owner/$repo/git/trees/$treeSha?recursive=1", cfg.token)
        if (!treeResp.ok) {
            return emptyList<SnapshotItem>() to "读取存档文件清单失败（${treeResp.code}）：${treeResp.errorMessage}"
        }
        val treeArr = try { JSONObject(treeResp.body).optJSONArray("tree") ?: JSONArray() } catch (_: Exception) { JSONArray() }
        val blobMap = HashMap<String, String>()
        for (i in 0 until treeArr.length()) {
            val e = treeArr.optJSONObject(i) ?: continue
            if (e.optString("type") == "blob") {
                blobMap[e.getString("path")] = e.getString("sha")
            }
        }

        val out = mutableListOf<SnapshotItem>()
        fun fetchJsonText(path: String): String? {
            val sha = blobMap[path] ?: return null
            val bytes = downloadBlobBytesWithRetry(cfg.token, owner, repo, sha) ?: return null
            return String(bytes, Charsets.UTF_8)
        }

        // 1. Themes (vault/index.json)
        fetchJsonText("vault/index.json")?.let { text ->
            try {
                val sourcesObj = JSONObject(text).optJSONObject("sources")
                if (sourcesObj != null) {
                    val keys = sourcesObj.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        val o = sourcesObj.optJSONObject(id) ?: continue
                        val name = o.optString("name", id).ifBlank { id }
                        val repoPath = "vault/themes/$id.txt"
                        val sha = blobMap[repoPath] ?: continue
                        val variant = o.optString("variantTag", "")
                        val sub = buildString {
                            append("美化")
                            if (variant.isNotBlank()) append(" · $variant")
                        }
                        out.add(SnapshotItem("themes", "美化", name, "$name.json", repoPath, sha, sub))
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. Characters (vault/characters/index.json)
        fetchJsonText("vault/characters/index.json")?.let { text ->
            try {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val cardFile = o.optString("cardFile", "")
                    if (cardFile.isBlank()) continue
                    val repoPath = "vault/characters/$cardFile"
                    val sha = blobMap[repoPath] ?: continue
                    val name = o.optString("name", cardFile).ifBlank { cardFile }
                    val fn = o.optString("fileName", cardFile).ifBlank { cardFile }
                    val ver = o.optString("versionTag", "")
                    val sub = if (ver.isNotBlank()) "角色卡 · $ver" else "角色卡"
                    out.add(SnapshotItem("characters", "角色卡", name, fn, repoPath, sha, sub))
                }
            } catch (_: Exception) {}
        }

        // 3. WorldBooks (vault/worldbooks/index.json)
        fetchJsonText("vault/worldbooks/index.json")?.let { text ->
            try {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val bookFile = o.optString("bookFile", "")
                    if (bookFile.isBlank()) continue
                    val repoPath = "vault/worldbooks/$bookFile"
                    val sha = blobMap[repoPath] ?: continue
                    val name = o.optString("name", bookFile).ifBlank { bookFile }
                    val fn = o.optString("fileName", "$name.json").ifBlank { "$name.json" }
                    val ver = o.optString("versionTag", "")
                    val sub = if (ver.isNotBlank()) "世界书 · $ver" else "世界书"
                    out.add(SnapshotItem("worldbooks", "世界书", name, fn, repoPath, sha, sub))
                }
            } catch (_: Exception) {}
        }

        // 4. Presets (vault/presets/index.json)
        fetchJsonText("vault/presets/index.json")?.let { text ->
            try {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val presetFile = o.optString("presetFile", "")
                    if (presetFile.isBlank()) continue
                    val repoPath = "vault/presets/$presetFile"
                    val sha = blobMap[repoPath] ?: continue
                    val name = o.optString("name", presetFile).ifBlank { presetFile }
                    val fn = o.optString("fileName", "$name.json").ifBlank { "$name.json" }
                    val ver = o.optString("versionTag", "")
                    val sub = if (ver.isNotBlank()) "预设 · $ver" else "预设"
                    out.add(SnapshotItem("presets", "预设", name, fn, repoPath, sha, sub))
                }
            } catch (_: Exception) {}
        }

        // 5. Components (vault/components/index.json)
        fetchJsonText("vault/components/index.json")?.let { text ->
            try {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val compFile = o.optString("compFile", "")
                    if (compFile.isBlank()) continue
                    val repoPath = "vault/components/$compFile"
                    val sha = blobMap[repoPath] ?: continue
                    val name = o.optString("name", compFile).ifBlank { compFile }
                    val fn = o.optString("fileName", "$name.json").ifBlank { "$name.json" }
                    val ver = o.optString("versionTag", "")
                    val sub = if (ver.isNotBlank()) "组件 · $ver" else "组件"
                    out.add(SnapshotItem("components", "组件", name, fn, repoPath, sha, sub))
                }
            } catch (_: Exception) {}
        }

        // 6. Backgrounds (vault/backgrounds/backgrounds_index.json)
        fetchJsonText("vault/backgrounds/backgrounds_index.json")?.let { text ->
            try {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val imgFile = o.optString("imageFile", "")
                    if (imgFile.isBlank()) continue
                    val repoPath = "vault/backgrounds/$imgFile"
                    val sha = blobMap[repoPath] ?: continue
                    val name = o.optString("name", imgFile).ifBlank { imgFile }
                    val fn = o.optString("fileName", imgFile).ifBlank { imgFile }
                    out.add(SnapshotItem("backgrounds", "背景", name, fn, repoPath, sha, "背景图"))
                }
            } catch (_: Exception) {}
        }

        return out to null
    }

    /** Downloads and imports a single item from a historical commit into the local vault. */
    fun restoreSingleItem(item: SnapshotItem): Pair<Boolean, String> {
        val cfg = getConfig()
        if (!cfg.isConfigured || cfg.owner.isBlank()) return false to "尚未连接 GitHub 私有仓库"
        val bytes = downloadBlobBytesWithRetry(cfg.token, cfg.owner, cfg.repo, item.blobSha)
            ?: return false to "下载文件失败，请检查网络"

        return try {
            val vaultRepo = VaultRepository.getInstance(appContext)
            val libRepo = ResourceLibraryRepository.getInstance(appContext)
            val bgRepo = BackgroundRepository.getInstance(appContext)

            val ok = when (item.module) {
                "themes" -> {
                    val text = String(bytes, Charsets.UTF_8)
                    vaultRepo.importRawThemeText(text, item.fileName, folderName = "云端找回") != null
                }
                "characters" -> {
                    libRepo.importCharacterFromBytes(bytes, item.fileName).first != null
                }
                "worldbooks" -> {
                    libRepo.importWorldBookFromText(String(bytes, Charsets.UTF_8), item.fileName).first != null
                }
                "presets" -> {
                    libRepo.importPresetFromText(String(bytes, Charsets.UTF_8), item.fileName).first != null
                }
                "components" -> {
                    libRepo.importComponentFromText(String(bytes, Charsets.UTF_8), item.fileName).first != null
                }
                "backgrounds" -> {
                    bgRepo.importBytes(bytes, item.fileName, item.name).first != null
                }
                else -> false
            }
            if (ok) {
                val msg = "已找回 [${item.moduleLabel}] ${item.name}"
                appendSyncLog("单条找回", true, msg)
                true to msg
            } else {
                false to "导入失败：文件格式异常"
            }
        } catch (e: Exception) {
            false to "找回失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * Restores the vault from a given commit (or latest branch HEAD when commitSha is null/blank).
     * Performs incremental download: local files whose Git blob SHA already matches are skipped.
     */
    fun restoreFromCommit(
        commitSha: String? = null,
        fullOverwrite: Boolean = false,
        onProgress: ((Progress) -> Unit)? = null
    ): RestoreResult {
        if (!running.compareAndSet(false, true)) {
            return RestoreResult(false, "已有云端任务正在执行中，请稍候")
        }
        cancelRequested.set(false)
        try {
            // Ensure all pending debounced repository writes hit disk before scanning
            AsyncDiskWriter.flushAllBlocking()
            val cfg = getConfig()
            if (!cfg.isConfigured) return RestoreResult(false, "尚未配置 GitHub 私有仓库")
            val (owner, repo, branch) = resolveAndVerifyPrivateRepo(cfg)
                ?: return RestoreResult(false, "仓库校验失败，请先点击「测试并连接」")

            emitProgress("云端恢复", "正在读取云端存档清单...", onProgress = onProgress)
            val targetCommitSha = if (!commitSha.isNullOrBlank()) {
                commitSha
            } else {
                val refResp = ghRequest("GET", "/repos/$owner/$repo/git/ref/heads/$branch", cfg.token)
                if (!refResp.ok) return RestoreResult(false, "读取云端分支失败（${refResp.code}）：${refResp.errorMessage}")
                JSONObject(refResp.body).getJSONObject("object").getString("sha")
            }

            val commitResp = ghRequest("GET", "/repos/$owner/$repo/git/commits/$targetCommitSha", cfg.token)
            if (!commitResp.ok) return RestoreResult(false, "读取存档信息失败（${commitResp.code}）：${commitResp.errorMessage}")
            val treeSha = JSONObject(commitResp.body).getJSONObject("tree").getString("sha")

            val treeResp = ghRequest("GET", "/repos/$owner/$repo/git/trees/$treeSha?recursive=1", cfg.token)
            if (!treeResp.ok) return RestoreResult(false, "读取存档目录树失败（${treeResp.code}）：${treeResp.errorMessage}")
            val treeArr = JSONObject(treeResp.body).optJSONArray("tree") ?: JSONArray()

            val remoteFiles = LinkedHashMap<String, String>() // repoPath -> blobSha
            for (i in 0 until treeArr.length()) {
                val e = treeArr.optJSONObject(i) ?: continue
                if (e.optString("type") == "blob") {
                    val path = e.getString("path")
                    if (isManagedRepoPath(path) && path != MANIFEST_REPO_PATH) {
                        remoteFiles[path] = e.getString("sha")
                    }
                }
            }

            if (remoteFiles.isEmpty()) {
                return RestoreResult(false, "该存档不包含酒馆匣数据文件")
            }

            val vaultDir = VaultRepository.getInstance(appContext).getVaultRootDir()
            vaultDir.mkdirs()

            // Determine which files actually need downloading
            val toDownload = mutableListOf<Pair<String, String>>()
            var skippedSame = 0
            for ((path, blobSha) in remoteFiles) {
                val localFile = mapRepoPathToLocalFile(path, vaultDir)
                if (localFile != null && localFile.isFile) {
                    val localSha = try { computeGitBlobSha(localFile) } catch (_: Exception) { "" }
                    if (localSha == blobSha) {
                        skippedSame++
                        continue
                    }
                }
                toDownload.add(path to blobSha)
            }

            val downloadedBytes = AtomicLong(0L)
            val prefsJsonBytesRef = AtomicReference<ByteArray?>(null)
            val doneCount = AtomicInteger(0)
            val firstError = AtomicReference<String?>(null)
            val pool = Executors.newFixedThreadPool(UPLOAD_CONCURRENCY)
            try {
                val futures = toDownload.map { (path, blobSha) ->
                    pool.submit {
                        if (cancelRequested.get() || firstError.get() != null) return@submit
                        if (path == PREFS_REPO_PATH) {
                            val bytes = downloadBlobBytesWithRetry(cfg.token, owner, repo, blobSha)
                            if (bytes == null) {
                                firstError.compareAndSet(null, "下载配置文件失败")
                                return@submit
                            }
                            prefsJsonBytesRef.set(bytes)
                            downloadedBytes.addAndGet(bytes.size.toLong())
                        } else {
                            val dst = mapRepoPathToLocalFile(path, vaultDir) ?: return@submit
                            val n = downloadBlobToFileWithRetry(cfg.token, owner, repo, blobSha, dst)
                            if (n < 0L) {
                                firstError.compareAndSet(null, "下载文件失败：$path")
                                return@submit
                            }
                            downloadedBytes.addAndGet(n)
                        }
                        val done = doneCount.incrementAndGet()
                        val displayName = path.substringAfterLast('/')
                        emitProgress(
                            trigger = "云端恢复",
                            stage = "[云端恢复] 正在 4 线程下载文件...",
                            current = done,
                            total = toDownload.size,
                            detail = displayName,
                            onProgress = onProgress
                        )
                    }
                }
                for (f in futures) {
                    try { f.get() } catch (_: Exception) {}
                }
            } finally {
                pool.shutdownNow()
            }
            if (cancelRequested.get()) {
                return restoreFailAndLog("已手动取消恢复（已下载 ${doneCount.get()}/${toDownload.size}）")
            }
            firstError.get()?.let { errMsg ->
                return restoreFailAndLog(errMsg)
            }
            val downloadedBytesVal = downloadedBytes.get()
            val prefsJsonBytes = prefsJsonBytesRef.get()

            // Optional full overwrite: remove local vault files absent from this snapshot
            var deletedLocal = 0
            if (fullOverwrite) {
                onProgress?.invoke(Progress("正在清理多余的本地文件..."))
                val remoteVaultRelPaths = remoteFiles.keys
                    .filter { it.startsWith("vault/") }
                    .map { it.removePrefix("vault/") }
                    .toHashSet()
                vaultDir.walkTopDown().forEach { f ->
                    if (f.isFile && !shouldIgnoreVaultFile(f)) {
                        val rel = f.relativeTo(vaultDir).invariantSeparatorsPath
                        if (rel !in remoteVaultRelPaths) {
                            if (f.delete()) deletedLocal++
                        }
                    }
                }
            }

            // Apply backed-up non-sensitive preferences
            if (prefsJsonBytes != null) {
                applyPrefsBackup(prefsJsonBytes)
            }

            // Hot-reload all in-memory repositories so UI reflects restored data immediately
            onProgress?.invoke(Progress("正在刷新本地索引..."))
            reloadAllRepositories()

            val summary = buildString {
                append("恢复完成：下载 ${toDownload.size} 个文件（${formatBytes(downloadedBytesVal)}），跳过相同 $skippedSame 个")
                if (deletedLocal > 0) append("，清理 $deletedLocal 个")
            }
            appendSyncLog("云端恢复", true, summary)
            return RestoreResult(
                success = true,
                message = summary,
                downloadedCount = toDownload.size,
                skippedSameCount = skippedSame,
                deletedLocalCount = deletedLocal,
                downloadedBytes = downloadedBytesVal
            )
        } catch (e: Exception) {
            return restoreFailAndLog("恢复异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            cancelRequested.set(false)
            clearProgress()
            running.set(false)
        }
    }

    private fun reloadAllRepositories() {
        try { CategoryManager.getInstance(appContext).reloadFromDisk() } catch (_: Exception) {}
        try { VaultRepository.getInstance(appContext).reloadFromDisk() } catch (_: Exception) {}
        try { ResourceLibraryRepository.getInstance(appContext).reloadFromDisk() } catch (_: Exception) {}
        try { BackgroundRepository.getInstance(appContext).reloadFromDisk() } catch (_: Exception) {}
        try { DiscordWatchRepository.getInstance(appContext).reloadFromDisk() } catch (_: Exception) {}
    }

    // ==================== Local Collection & Prefs Serialization ====================

    private fun collectLocalItems(includeAssetsCache: Boolean): Pair<List<LocalItem>, Int> {
        val list = mutableListOf<LocalItem>()
        var skippedOversize = 0

        val vaultDir = VaultRepository.getInstance(appContext).getVaultRootDir()
        if (vaultDir.exists()) {
            vaultDir.walkTopDown().forEach { f ->
                if (f.isFile && !shouldIgnoreVaultFile(f)) {
                    val rel = f.relativeTo(vaultDir).invariantSeparatorsPath
                    if (!includeAssetsCache && isAssetsCacheRelPath(rel)) return@forEach
                    val len = f.length()
                    if (len > MAX_GITHUB_BLOB_BYTES) {
                        skippedOversize++
                    } else {
                        val repoPath = "vault/$rel"
                        val sha = computeGitBlobSha(f)
                        list.add(LocalItem(repoPath, f, null, len, sha))
                    }
                }
            }
        }

        // Discord Watch channels & read state (no tokens)
        val watchFile = File(appContext.filesDir, "discord_watch_v1.json")
        if (watchFile.isFile && watchFile.length() in 1L..MAX_GITHUB_BLOB_BYTES) {
            list.add(
                LocalItem(
                    repoPath = WATCH_REPO_PATH,
                    file = watchFile,
                    inlineBytes = null,
                    size = watchFile.length(),
                    gitSha = computeGitBlobSha(watchFile)
                )
            )
        }

        // Non-sensitive preferences snapshot
        val prefsBytes = serializePrefsBackup()
        list.add(
            LocalItem(
                repoPath = PREFS_REPO_PATH,
                file = null,
                inlineBytes = prefsBytes,
                size = prefsBytes.size.toLong(),
                gitSha = computeGitBlobSha(prefsBytes)
            )
        )

        return list to skippedOversize
    }

    private fun shouldIgnoreVaultFile(f: File): Boolean {
        val name = f.name
        if (name.endsWith(".tmp") || name.endsWith(".part") || name == ".nomedia") return true
        return false
    }

    private fun isManagedRepoPath(path: String): Boolean =
        path.startsWith("vault/") || path.startsWith("meta/")

    private fun mapRepoPathToLocalFile(repoPath: String, vaultDir: File): File? {
        return when {
            repoPath.startsWith("vault/") -> {
                val rel = repoPath.removePrefix("vault/")
                if (rel.contains("..")) return null // path traversal guard
                File(vaultDir, rel)
            }
            repoPath == WATCH_REPO_PATH -> File(appContext.filesDir, "discord_watch_v1.json")
            else -> null
        }
    }

    private fun serializePrefsBackup(): ByteArray {
        val root = JSONObject()
        val safePrefNames = listOf(
            "st_vault_prefs",
            "st_vault_version_prefs",
            "st_vault_theme_variant_prefs",
            "st_vault_dedup"
        )
        for (name in safePrefNames) {
            val sp = appContext.getSharedPreferences(name, Context.MODE_PRIVATE)
            val all = sp.all
            if (all.isEmpty()) continue
            val obj = JSONObject()
            for ((k, v) in all.toSortedMap()) {
                obj.put(k, encodePrefValue(v))
            }
            root.put(name, obj)
        }
        // Only export non-sensitive author aliases from st_inbox_prefs (never tokens)
        val inboxPrefs = appContext.getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
        val aliases = inboxPrefs.getString("dc_author_aliases", null)
        if (!aliases.isNullOrBlank()) {
            val obj = JSONObject().put("dc_author_aliases", encodePrefValue(aliases))
            root.put("st_inbox_prefs", obj)
        }
        return root.toString(2).toByteArray(Charsets.UTF_8)
    }

    private fun encodePrefValue(v: Any?): JSONObject {
        val o = JSONObject()
        when (v) {
            is Boolean -> { o.put("t", "bool"); o.put("v", v) }
            is Int -> { o.put("t", "int"); o.put("v", v) }
            is Long -> { o.put("t", "long"); o.put("v", v) }
            is Float -> { o.put("t", "float"); o.put("v", v.toDouble()) }
            is String -> { o.put("t", "str"); o.put("v", v) }
            is Set<*> -> {
                o.put("t", "strset")
                val arr = JSONArray()
                v.filterIsInstance<String>().sorted().forEach { arr.put(it) }
                o.put("v", arr)
            }
            else -> { o.put("t", "str"); o.put("v", v?.toString().orEmpty()) }
        }
        return o
    }

    private fun applyPrefsBackup(bytes: ByteArray) {
        try {
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            val allowedPrefs = setOf(
                "st_vault_prefs",
                "st_vault_version_prefs",
                "st_vault_theme_variant_prefs",
                "st_vault_dedup",
                "st_inbox_prefs"
            )
            val names = root.keys()
            while (names.hasNext()) {
                val prefName = names.next()
                if (prefName !in allowedPrefs) continue
                val obj = root.optJSONObject(prefName) ?: continue
                val editor = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    // Extra guard: never touch tokens even if a backup was hand-edited
                    if (prefName == "st_inbox_prefs" && k != "dc_author_aliases") continue
                    val entry = obj.optJSONObject(k) ?: continue
                    when (entry.optString("t")) {
                        "bool" -> editor.putBoolean(k, entry.optBoolean("v"))
                        "int" -> editor.putInt(k, entry.optInt("v"))
                        "long" -> editor.putLong(k, entry.optLong("v"))
                        "float" -> editor.putFloat(k, entry.optDouble("v").toFloat())
                        "str" -> editor.putString(k, entry.optString("v"))
                        "strset" -> {
                            val arr = entry.optJSONArray("v")
                            val set = HashSet<String>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) set.add(arr.optString(i))
                            }
                            editor.putStringSet(k, set)
                        }
                    }
                }
                editor.apply()
            }
        } catch (_: Exception) {
        }
    }

    private fun buildCatalogMarkdown(): ByteArray {
        val vaultRepo = VaultRepository.getInstance(appContext)
        val libRepo = ResourceLibraryRepository.getInstance(appContext)
        val bgRepo = BackgroundRepository.getInstance(appContext)

        fun esc(s: String): String = s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim()
        fun encPath(p: String): String = p.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        sb.append("# 酒馆匣云端存档目录\n\n")
        sb.append("> 在 GitHub 网页按 `Ctrl+F` 搜索资源名称，点击右侧链接即可直达原文件查看或下载。\n")
        sb.append("> 最近生成：$now\n\n")

        val themes = vaultRepo.getAllSources().sortedBy { it.name.lowercase() }
        if (themes.isNotEmpty()) {
            sb.append("## 美化主题 (${themes.size})\n\n")
            sb.append("| 名称 | 分类 | 变体/版本 | 文件 |\n| --- | --- | --- | --- |\n")
            for (t in themes) {
                val path = "vault/themes/${t.id}.txt"
                val cats = t.categories.joinToString(", ")
                sb.append("| ${esc(t.name)} | ${esc(cats)} | ${esc(t.variantTag)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        val chars = libRepo.getAllCharacters().sortedBy { it.name.lowercase() }
        if (chars.isNotEmpty()) {
            sb.append("## 角色卡 (${chars.size})\n\n")
            sb.append("| 名称 | 分类 | 版本 | 文件 |\n| --- | --- | --- | --- |\n")
            for (c in chars) {
                val path = "vault/characters/${c.cardFile}"
                val cats = c.categories.joinToString(", ")
                sb.append("| ${esc(c.name)} | ${esc(cats)} | ${esc(c.versionTag)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        val wbs = libRepo.getAllWorldBooks().sortedBy { it.name.lowercase() }
        if (wbs.isNotEmpty()) {
            sb.append("## 世界书 (${wbs.size})\n\n")
            sb.append("| 名称 | 分类 | 版本 | 文件 |\n| --- | --- | --- | --- |\n")
            for (w in wbs) {
                val path = "vault/worldbooks/${w.bookFile}"
                val cats = w.categories.joinToString(", ")
                sb.append("| ${esc(w.name)} | ${esc(cats)} | ${esc(w.versionTag)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        val presets = libRepo.getAllPresets().sortedBy { it.name.lowercase() }
        if (presets.isNotEmpty()) {
            sb.append("## 预设 (${presets.size})\n\n")
            sb.append("| 名称 | 条目数 | 版本 | 文件 |\n| --- | --- | --- | --- |\n")
            for (p in presets) {
                val path = "vault/presets/${p.presetFile}"
                sb.append("| ${esc(p.name)} | ${p.promptCount} | ${esc(p.versionTag)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        val comps = libRepo.getAllComponents().sortedBy { it.name.lowercase() }
        if (comps.isNotEmpty()) {
            sb.append("## 样式组件 / 正则 (${comps.size})\n\n")
            sb.append("| 名称 | 类型 | 版本 | 文件 |\n| --- | --- | --- | --- |\n")
            for (c in comps) {
                val path = "vault/components/${c.compFile}"
                sb.append("| ${esc(c.name)} | ${esc(c.type)} | ${esc(c.versionTag)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        val bgs = bgRepo.getAll().sortedBy { it.name.lowercase() }
        if (bgs.isNotEmpty()) {
            sb.append("## 背景图 (${bgs.size})\n\n")
            sb.append("| 名称 | 分类 | 文件 |\n| --- | --- | --- |\n")
            for (b in bgs) {
                val path = "vault/backgrounds/${b.imageFile}"
                val cats = b.categories.joinToString(", ")
                sb.append("| ${esc(b.name)} | ${esc(cats)} | [查看/下载](${encPath(path)}) |\n")
            }
            sb.append("\n")
        }

        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildManifestJson(fileCount: Int, totalBytes: Long): ByteArray {
        val obj = JSONObject()
            .put("formatVersion", 1)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("savedAt", System.currentTimeMillis())
            .put("fileCount", fileCount)
            .put("totalBytes", totalBytes)
        return obj.toString(2).toByteArray(Charsets.UTF_8)
    }

    // ==================== GitHub Git Data API Helpers ====================

    private fun resolveAndVerifyPrivateRepo(cfg: Config): Triple<String, String, String>? {
        var owner = cfg.owner
        val repo = cfg.repo
        if (owner.isBlank()) {
            val u = ghRequest("GET", "/user", cfg.token)
            if (!u.ok) return null
            owner = try { JSONObject(u.body).optString("login", "").trim() } catch (_: Exception) { "" }
            if (owner.isBlank()) return null
            saveConfig(owner = owner)
        }
        val r = ghRequest("GET", "/repos/$owner/$repo", cfg.token)
        if (!r.ok) return null
        val j = try { JSONObject(r.body) } catch (_: Exception) { return null }
        // Hard privacy guard: NEVER upload to a public repository
        if (!j.optBoolean("private", false)) return null
        val branch = j.optString("default_branch", cfg.branch).ifEmpty { "main" }
        if (branch != cfg.branch) saveConfig(branch = branch)
        return Triple(owner, repo, branch)
    }

    private fun ensureBranchHead(token: String, owner: String, repo: String, branch: String): String? {
        val refResp = ghRequest("GET", "/repos/$owner/$repo/git/ref/heads/$branch", token)
        if (refResp.ok) {
            return try {
                JSONObject(refResp.body).getJSONObject("object").getString("sha")
            } catch (_: Exception) {
                null
            }
        }
        if (refResp.code == 404 || refResp.code == 409) {
            // Empty repository: initialize via Contents API with a tiny README
            val readmeB64 = Base64.encodeToString(
                "# ST Theme Vault Backup\n\nPrivate cloud backup managed by 酒馆匣.\n".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            val initBody = JSONObject()
                .put("message", "Initialize backup repository")
                .put("content", readmeB64)
                .put("branch", branch)
            val initResp = ghRequest("PUT", "/repos/$owner/$repo/contents/README.md", token, initBody.toString())
            if (initResp.ok) {
                return try {
                    JSONObject(initResp.body).getJSONObject("commit").getString("sha")
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    private data class BlobUploadRes(
        val sha: String? = null,
        val rateLimited: Boolean = false,
        val resetAtSec: Long = 0L
    )

    private fun commitDeltaBatch(
        token: String,
        owner: String,
        repo: String,
        branch: String,
        parentCommitSha: String,
        baseTreeSha: String,
        uploadedShas: Map<String, String>,
        deletedPaths: List<String>,
        commitMessage: String
    ): Pair<String, String>? {
        val treeArr = JSONArray()
        for ((path, sha) in uploadedShas) {
            treeArr.put(
                JSONObject()
                    .put("path", path)
                    .put("mode", "100644")
                    .put("type", "blob")
                    .put("sha", sha)
            )
        }
        for (delPath in deletedPaths) {
            treeArr.put(
                JSONObject()
                    .put("path", delPath)
                    .put("mode", "100644")
                    .put("type", "blob")
                    .put("sha", JSONObject.NULL)
            )
        }
        val treeBody = JSONObject()
            .put("base_tree", baseTreeSha)
            .put("tree", treeArr)
        val treeResp = ghRequest("POST", "/repos/$owner/$repo/git/trees", token, treeBody.toString())
        if (!treeResp.ok) return null
        val newTreeSha = try { JSONObject(treeResp.body).getString("sha") } catch (_: Exception) { return null }

        val commitBody = JSONObject()
            .put("message", commitMessage)
            .put("tree", newTreeSha)
            .put("parents", JSONArray().put(parentCommitSha))
        val commitResp = ghRequest("POST", "/repos/$owner/$repo/git/commits", token, commitBody.toString())
        if (!commitResp.ok) return null
        val newCommitSha = try { JSONObject(commitResp.body).getString("sha") } catch (_: Exception) { return null }

        val refBody = JSONObject().put("sha", newCommitSha).put("force", false)
        val refResp = ghRequest("PATCH", "/repos/$owner/$repo/git/refs/heads/$branch", token, refBody.toString())
        if (!refResp.ok) return null
        return newCommitSha to newTreeSha
    }

    private fun uploadBlobWithRetry(token: String, owner: String, repo: String, item: LocalItem): BlobUploadRes {
        val rawBytes = try {
            item.inlineBytes ?: item.file?.readBytes()
        } catch (_: Exception) {
            null
        } ?: return BlobUploadRes()
        val b64 = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
        val body = JSONObject()
            .put("content", b64)
            .put("encoding", "base64")
            .toString()

        var delayMs = 800L
        repeat(4) { attempt ->
            if (cancelRequested.get()) return BlobUploadRes()
            val resp = ghRequest("POST", "/repos/$owner/$repo/git/blobs", token, body)
            if (resp.ok) {
                val sha = try { JSONObject(resp.body).getString("sha") } catch (_: Exception) { null }
                return BlobUploadRes(sha = sha)
            }
            // Primary hourly rate limit exhausted -> stop immediately so caller can save checkpoint!
            if (resp.rateLimitRemaining == 0 ||
                (resp.code == 403 && resp.errorMessage.contains("rate limit", ignoreCase = true) &&
                    !resp.errorMessage.contains("secondary", ignoreCase = true))
            ) {
                return BlobUploadRes(rateLimited = true, resetAtSec = resp.rateLimitResetSec)
            }
            // Retry on transient network errors, 5xx, or secondary rate limit (429/403)
            if (attempt < 3 && (resp.code == 0 || resp.code >= 500 || resp.code == 429 || resp.code == 403)) {
                try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                delayMs *= 2
            } else {
                return BlobUploadRes()
            }
        }
        return BlobUploadRes()
    }

    private fun downloadBlobBytesWithRetry(token: String, owner: String, repo: String, blobSha: String): ByteArray? {
        var delayMs = 600L
        repeat(3) { attempt ->
            try {
                val req = Request.Builder()
                    .url("$GITHUB_API/repos/$owner/$repo/git/blobs/$blobSha")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github.raw")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "STThemeVault-Android")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        return resp.body?.bytes()
                    }
                    if (attempt < 2 && (resp.code >= 500 || resp.code == 429)) {
                        Thread.sleep(delayMs)
                        delayMs *= 2
                    } else {
                        return null
                    }
                }
            } catch (_: Exception) {
                if (attempt < 2) {
                    try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                    delayMs *= 2
                }
            }
        }
        return null
    }

    private fun downloadBlobToFileWithRetry(
        token: String,
        owner: String,
        repo: String,
        blobSha: String,
        dst: File
    ): Long {
        var delayMs = 600L
        repeat(3) { attempt ->
            try {
                val req = Request.Builder()
                    .url("$GITHUB_API/repos/$owner/$repo/git/blobs/$blobSha")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/vnd.github.raw")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "STThemeVault-Android")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body ?: return -1L
                        dst.parentFile?.mkdirs()
                        val tmp = File(dst.parentFile, "${dst.name}.tmp")
                        var total = 0L
                        body.byteStream().use { ins ->
                            FileOutputStream(tmp).use { out ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    total += n
                                }
                            }
                        }
                        if (dst.exists()) dst.delete()
                        if (!tmp.renameTo(dst)) {
                            tmp.copyTo(dst, overwrite = true)
                            tmp.delete()
                        }
                        return total
                    }
                    if (attempt < 2 && (resp.code >= 500 || resp.code == 429)) {
                        Thread.sleep(delayMs)
                        delayMs *= 2
                    } else {
                        return -1L
                    }
                }
            } catch (_: Exception) {
                if (attempt < 2) {
                    try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                    delayMs *= 2
                }
            }
        }
        return -1L
    }

    private data class GhResp(
        val ok: Boolean,
        val code: Int,
        val body: String,
        val errorMessage: String,
        val rateLimitRemaining: Int = -1,
        val rateLimitResetSec: Long = 0L
    )

    private fun ghRequest(method: String, path: String, token: String, jsonBody: String? = null): GhResp {
        return try {
            val builder = Request.Builder()
                .url("$GITHUB_API$path")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "STThemeVault-Android")

            val reqBody = jsonBody?.toRequestBody("application/json; charset=utf-8".toMediaType())
            when (method) {
                "GET" -> builder.get()
                "POST" -> builder.post(reqBody ?: "{}".toRequestBody("application/json".toMediaType()))
                "PUT" -> builder.put(reqBody ?: "{}".toRequestBody("application/json".toMediaType()))
                "PATCH" -> builder.patch(reqBody ?: "{}".toRequestBody("application/json".toMediaType()))
                else -> builder.method(method, reqBody)
            }

            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val rem = resp.header("X-RateLimit-Remaining")?.toIntOrNull() ?: -1
                val reset = resp.header("X-RateLimit-Reset")?.toLongOrNull() ?: 0L
                val errMsg = if (!resp.isSuccessful) {
                    try {
                        JSONObject(text).optString("message", "").ifEmpty { resp.message }
                    } catch (_: Exception) {
                        resp.message
                    }
                } else ""
                GhResp(resp.isSuccessful, resp.code, text, errMsg, rem, reset)
            }
        } catch (e: Exception) {
            GhResp(false, 0, "", e.message ?: "网络连接失败（请检查梯子/网络）")
        }
    }

    private fun failAndLog(trigger: String, msg: String): BackupResult {
        appendSyncLog(trigger, false, msg)
        return BackupResult(false, message = msg)
    }

    private fun restoreFailAndLog(msg: String): RestoreResult {
        appendSyncLog("云端恢复", false, msg)
        return RestoreResult(false, msg)
    }

    // ==================== Utility Helpers ====================

    private fun computeGitBlobSha(file: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        val header = "blob ${file.length()}\u0000".toByteArray(Charsets.UTF_8)
        md.update(header)
        FileInputStream(file).use { ins ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeGitBlobSha(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8)
        md.update(header)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun parseIso8601(iso: String): Long {
        if (iso.isBlank()) return 0L
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            sdf.parse(iso)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    companion object {
        private const val GITHUB_API = "https://api.github.com"
        private const val PREFS_NAME = "st_cloud_backup_prefs"
        private const val KEY_TOKEN = "gh_token"
        private const val KEY_OWNER = "gh_owner"
        private const val KEY_REPO = "gh_repo"
        private const val KEY_BRANCH = "gh_branch"
        private const val KEY_INTERVAL_HOURS = "auto_interval_hours"
        private const val KEY_WIFI_ONLY = "auto_wifi_only"
        private const val KEY_INCLUDE_ASSETS = "include_assets_cache"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_SUMMARY = "last_sync_summary"
        private const val KEY_SYNC_LOGS = "sync_logs_json"

        private const val WATCH_REPO_PATH = "meta/discord_watch_v1.json"
        private const val PREFS_REPO_PATH = "meta/prefs_backup.json"
        private const val MANIFEST_REPO_PATH = "meta/backup_manifest.json"
        private const val CATALOG_REPO_PATH = "CATALOG.md"
        private const val MAX_GITHUB_BLOB_BYTES = 95L * 1024L * 1024L
        private const val UPLOAD_CONCURRENCY = 4
        private const val CHECKPOINT_BATCH_SIZE = 200

        const val DEFAULT_REPO_NAME = "st-vault-backup"
        const val INTERVAL_OFF = 0
        const val INTERVAL_6H = 6
        const val INTERVAL_12H = 12
        const val INTERVAL_24H = 24

        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024 -> "${bytes} B"
                bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            }
        }

        @Volatile
        private var INSTANCE: CloudBackupManager? = null

        fun getInstance(context: Context): CloudBackupManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: CloudBackupManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

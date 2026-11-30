package com.stvault.app.core

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class QqLoginInfo(
    val userId: Long,
    val nickname: String
)

data class QqGroup(
    val groupId: Long,
    val groupName: String,
    val memberCount: Int = 0
)

data class QqFolderItem(
    val folderId: String,
    val folderName: String,
    val totalFileCount: Int = 0,
    val createTimeSec: Long = 0L,
    val creatorName: String = ""
)

data class QqFileItem(
    val groupId: Long,
    val groupName: String,
    val fileId: String,
    val busid: Int,
    val fileName: String,
    val fileSize: Long,
    val uploadTimeSec: Long,
    val uploaderUid: String,
    val uploaderName: String,
    val folderName: String = "",
    val directUrl: String = "",
    val internalName: String = "",
    val fromMessage: Boolean = false
) {
    val uniqueKey: String get() = "${groupId}:${fileId.ifBlank { directUrl.ifBlank { fileName } }}"
}

data class QqFolderListing(
    val folders: List<QqFolderItem>,
    val files: List<QqFileItem>
)

data class QqWatchedGroup(
    val groupId: Long,
    val groupName: String,
    val lastCheckedSec: Long = 0L
)

data class QqFeedFile(
    val key: String,
    val groupId: Long,
    val groupName: String,
    val fileId: String,
    val busid: Int,
    val fileName: String,
    val fileSize: Long,
    val uploadTimeSec: Long,
    val uploaderUid: String,
    val uploaderName: String,
    val folderName: String = "",
    val read: Boolean = false
) {
    fun toFileItem(): QqFileItem = QqFileItem(
        groupId = groupId,
        groupName = groupName,
        fileId = fileId,
        busid = busid,
        fileName = fileName,
        fileSize = fileSize,
        uploadTimeSec = uploadTimeSec,
        uploaderUid = uploaderUid,
        uploaderName = uploaderName,
        folderName = folderName
    )
}

data class QqSweepSummary(
    val checkedGroups: Int,
    val newCount: Int,
    val failedGroups: Int,
    val errorHint: String? = null
)

/**
 * OneBot v11 HTTP client & local repository for QQ hoarding (compatible with PC NapCat & Termux NapCat).
 */
class QqOneBotRepository private constructor(private val appContext: Context) {

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // ================== Connection Profiles (PC / Termux / Custom) ==================

    fun getActiveProfile(): String = prefs.getString(KEY_ACTIVE_PROFILE, PROFILE_PC) ?: PROFILE_PC

    fun setActiveProfile(profile: String) {
        val p = when (profile) {
            PROFILE_TERMUX, PROFILE_PC, PROFILE_CUSTOM -> profile
            else -> PROFILE_PC
        }
        prefs.edit().putString(KEY_ACTIVE_PROFILE, p).apply()
    }

    fun getProfileUrl(profile: String = getActiveProfile()): String {
        val def = when (profile) {
            PROFILE_TERMUX -> "http://127.0.0.1:3000"
            PROFILE_PC -> "http://192.168.1.100:3000"
            else -> ""
        }
        return prefs.getString("url_$profile", def)?.trim().orEmpty()
    }

    fun getProfileToken(profile: String = getActiveProfile()): String {
        return prefs.getString("token_$profile", "")?.trim().orEmpty()
    }

    fun saveProfileConfig(profile: String, url: String, token: String) {
        val cleanUrl = url.trim().trimEnd('/')
        prefs.edit()
            .putString(KEY_ACTIVE_PROFILE, profile)
            .putString("url_$profile", cleanUrl)
            .putString("token_$profile", token.trim())
            .apply()
    }

    fun getProfileDisplayName(profile: String = getActiveProfile()): String = when (profile) {
        PROFILE_TERMUX -> "本机 Termux"
        PROFILE_PC -> "电脑端"
        else -> "自定义"
    }

    fun isConfigured(): Boolean = getProfileUrl().startsWith("http", ignoreCase = true)

    fun getLastLoginDisplay(): String {
        val nick = prefs.getString(KEY_LAST_NICK, "").orEmpty()
        val uin = prefs.getLong(KEY_LAST_UIN, 0L)
        return when {
            nick.isNotBlank() && uin > 0L -> "$nick ($uin)"
            nick.isNotBlank() -> nick
            uin > 0L -> "$uin"
            else -> ""
        }
    }

    // ================== OneBot v11 HTTP Calls ==================

    private fun callApi(action: String, payload: JSONObject = JSONObject()): Result<JSONObject> {
        val baseUrl = getProfileUrl().trimEnd('/')
        if (!baseUrl.startsWith("http://", true) && !baseUrl.startsWith("https://", true)) {
            return Result.failure(IllegalStateException("请先点击右上角「连接」填写 OneBot HTTP 地址"))
        }
        val token = getProfileToken()
        val url = "$baseUrl/$action"
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
        if (token.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }
        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return Result.failure(IllegalStateException("Token 鉴权失败 (${resp.code})，请检查 OneBot Token"))
                }
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("接口请求失败 (HTTP ${resp.code})"))
                }
                val root = JSONObject(bodyStr)
                val status = root.optString("status", "")
                val retcode = root.optInt("retcode", 0)
                if (status.equals("failed", true) || (retcode != 0 && retcode != 1)) {
                    val msg = root.optString("message", "").ifBlank { root.optString("wording", "retcode=$retcode") }
                    return Result.failure(IllegalStateException("OneBot 返回错误：$msg"))
                }
                Result.success(root)
            }
        } catch (e: Exception) {
            val hint = when {
                e.message?.contains("Failed to connect", true) == true || e.message?.contains("ECONNREFUSED", true) == true ->
                    "连不上 OneBot（请确认电脑或 Termux 里的 NapCat 已启动）"
                e.message?.contains("timeout", true) == true ->
                    "连接超时（请确认手机和电脑在同一 Wi-Fi，且防火墙放行端口）"
                else -> e.message ?: "网络异常"
            }
            Result.failure(IllegalStateException(hint))
        }
    }

    fun testConnection(): Result<QqLoginInfo> {
        return callApi("get_login_info").map { root ->
            val data = root.optJSONObject("data") ?: JSONObject()
            val uid = data.optLong("user_id", 0L)
            val nick = data.optString("nickname", "").trim()
            prefs.edit()
                .putLong(KEY_LAST_UIN, uid)
                .putString(KEY_LAST_NICK, nick)
                .apply()
            QqLoginInfo(uid, nick)
        }
    }

    fun fetchGroupList(): Result<List<QqGroup>> {
        return callApi("get_group_list").map { root ->
            val arr = root.optJSONArray("data") ?: JSONArray()
            val out = ArrayList<QqGroup>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val gid = o.optLong("group_id", 0L)
                if (gid <= 0L) continue
                val name = o.optString("group_name", "").trim().ifBlank { "群 $gid" }
                val cnt = o.optInt("member_count", 0)
                out.add(QqGroup(gid, name, cnt))
            }
            out
        }
    }

    fun fetchGroupFiles(
        groupId: Long,
        groupName: String,
        folderId: String = "",
        folderName: String = ""
    ): Result<QqFolderListing> {
        val action = if (folderId.isBlank()) "get_group_root_files" else "get_group_files_by_folder"
        val body = JSONObject().apply {
            put("group_id", groupId)
            if (folderId.isNotBlank()) put("folder_id", folderId)
        }
        return callApi(action, body).map { root ->
            val data = root.optJSONObject("data") ?: JSONObject()
            val foldersArr = data.optJSONArray("folders") ?: JSONArray()
            val filesArr = data.optJSONArray("files") ?: JSONArray()

            val folders = ArrayList<QqFolderItem>(foldersArr.length())
            for (i in 0 until foldersArr.length()) {
                val fo = foldersArr.optJSONObject(i) ?: continue
                val fid = fo.optString("folder_id", "").trim()
                if (fid.isEmpty()) continue
                folders.add(
                    QqFolderItem(
                        folderId = fid,
                        folderName = fo.optString("folder_name", "").trim().ifBlank { "未命名文件夹" },
                        totalFileCount = fo.optInt("total_file_count", 0),
                        createTimeSec = fo.optLong("create_time", 0L),
                        creatorName = fo.optString("creator_name", "").trim()
                    )
                )
            }

            val files = ArrayList<QqFileItem>(filesArr.length())
            for (i in 0 until filesArr.length()) {
                val f = filesArr.optJSONObject(i) ?: continue
                val fid = f.optString("file_id", "").trim()
                val fname = f.optString("file_name", "").trim()
                if (fid.isEmpty() || fname.isEmpty()) continue
                val uploaderId = f.optLong("uploader", 0L)
                files.add(
                    QqFileItem(
                        groupId = groupId,
                        groupName = groupName,
                        fileId = fid,
                        busid = f.optInt("busid", 102),
                        fileName = fname,
                        fileSize = f.optLong("file_size", 0L),
                        uploadTimeSec = f.optLong("upload_time", 0L),
                        uploaderUid = if (uploaderId > 0L) uploaderId.toString() else "",
                        uploaderName = f.optString("uploader_name", "").trim(),
                        folderName = folderName
                    )
                )
            }
            files.sortByDescending { it.uploadTimeSec }
            folders.sortByDescending { it.createTimeSec }
            QqFolderListing(folders, files)
        }
    }

    fun resolveFileDownloadUrl(item: QqFileItem): String? {
        if (item.directUrl.startsWith("http://", true) || item.directUrl.startsWith("https://", true)) {
            return item.directUrl
        }
        if (item.fileId.isNotBlank() && item.groupId > 0L) {
            val body = JSONObject().apply {
                put("group_id", item.groupId)
                put("file_id", item.fileId)
                put("busid", if (item.busid > 0) item.busid else 102)
            }
            val res = callApi("get_group_file_url", body).getOrNull()
            val url = res?.optJSONObject("data")?.optString("url", "")?.trim().orEmpty()
            if (url.startsWith("http", true)) return url
        }
        if (item.fileId.isNotBlank()) {
            val body = JSONObject().apply { put("file_id", item.fileId) }
            val res = callApi("get_file", body).getOrNull()
            val data = res?.optJSONObject("data")
            val url = data?.optString("url", "")?.trim().orEmpty()
                .ifBlank { data?.optString("file", "")?.trim().orEmpty() }
            if (url.startsWith("http", true)) return url
        }
        return null
    }

    /**
     * Fetches recent group chat messages and extracts JSON / text-based resource file attachments
     * (intentionally skipping regular chat PNG images per user preference).
     */
    fun fetchGroupJsonMessages(groupId: Long, groupName: String, count: Int = 80): Result<List<QqFileItem>> {
        val body = JSONObject().apply {
            put("group_id", groupId)
            put("count", count.coerceIn(20, 150))
        }
        return callApi("get_group_msg_history", body).map { root ->
            val data = root.optJSONObject("data") ?: JSONObject()
            val msgs = data.optJSONArray("messages") ?: JSONArray()
            val seenKeys = HashSet<String>()
            val out = ArrayList<QqFileItem>()
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                val msgTime = m.optLong("time", 0L)
                val sender = m.optJSONObject("sender")
                val senderUid = sender?.optLong("user_id", 0L)?.takeIf { it > 0L }?.toString()
                    ?: m.optLong("user_id", 0L).takeIf { it > 0L }?.toString().orEmpty()
                val senderName = sender?.optString("card", "")?.trim().orEmpty()
                    .ifBlank { sender?.optString("nickname", "")?.trim().orEmpty() }

                val segs = m.optJSONArray("message") ?: continue
                for (j in 0 until segs.length()) {
                    val seg = segs.optJSONObject(j) ?: continue
                    val type = seg.optString("type", "").lowercase()
                    if (type != "file") continue
                    val d = seg.optJSONObject("data") ?: continue
                    val fname = d.optString("file", "").trim()
                        .ifBlank { d.optString("name", "").trim() }
                    if (fname.isBlank()) continue
                    // Only focus on JSON (and optional zip/txt/html/css) files; skip chat PNG images
                    val low = fname.lowercase()
                    if (!low.endsWith(".json")) continue
                    val fid = d.optString("file_id", "").trim()
                    val directUrl = d.optString("url", "").trim()
                    if (fid.isEmpty() && directUrl.isEmpty()) continue
                    val fsize = d.optString("file_size", "").toLongOrNull()
                        ?: d.optLong("file_size", 0L)
                    val busid = d.optInt("busid", 102)
                    val item = QqFileItem(
                        groupId = groupId,
                        groupName = groupName,
                        fileId = fid,
                        busid = busid,
                        fileName = fname,
                        fileSize = fsize,
                        uploadTimeSec = msgTime,
                        uploaderUid = senderUid,
                        uploaderName = senderName,
                        folderName = "群消息",
                        directUrl = directUrl,
                        fromMessage = true
                    )
                    if (seenKeys.add(item.uniqueKey)) {
                        out.add(item)
                    }
                }
            }
            out.sortByDescending { it.uploadTimeSec }
            out
        }
    }

    // ================== Starred Groups & Feed Sweep ==================

    fun getWatchedGroups(): List<QqWatchedGroup> = synchronized(lock) {
        val raw = prefs.getString(KEY_WATCHED_GROUPS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<QqWatchedGroup>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val gid = o.optLong("groupId", 0L)
                if (gid <= 0L) continue
                list.add(
                    QqWatchedGroup(
                        groupId = gid,
                        groupName = o.optString("groupName", "群 $gid"),
                        lastCheckedSec = o.optLong("lastCheckedSec", 0L)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveWatchedGroupsLocked(list: List<QqWatchedGroup>) {
        val arr = JSONArray()
        for (g in list) {
            arr.put(JSONObject().apply {
                put("groupId", g.groupId)
                put("groupName", g.groupName)
                put("lastCheckedSec", g.lastCheckedSec)
            })
        }
        prefs.edit().putString(KEY_WATCHED_GROUPS, arr.toString()).apply()
    }

    fun isGroupWatched(groupId: Long): Boolean = getWatchedGroups().any { it.groupId == groupId }

    fun toggleWatchGroup(group: QqGroup): Boolean = synchronized(lock) {
        val list = getWatchedGroups().toMutableList()
        val idx = list.indexOfFirst { it.groupId == group.groupId }
        val nowWatched = if (idx >= 0) {
            list.removeAt(idx)
            false
        } else {
            list.add(0, QqWatchedGroup(group.groupId, group.groupName, 0L))
            true
        }
        saveWatchedGroupsLocked(list)
        nowWatched
    }

    fun resetGroupLastChecked(groupId: Long) = synchronized(lock) {
        val list = getWatchedGroups().map {
            if (it.groupId == groupId) it.copy(lastCheckedSec = 0L) else it
        }
        saveWatchedGroupsLocked(list)
    }

    fun getFeed(): List<QqFeedFile> = synchronized(lock) {
        val raw = prefs.getString(KEY_FEED, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<QqFeedFile>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("key", "")
                if (key.isBlank()) continue
                list.add(
                    QqFeedFile(
                        key = key,
                        groupId = o.optLong("groupId", 0L),
                        groupName = o.optString("groupName", ""),
                        fileId = o.optString("fileId", ""),
                        busid = o.optInt("busid", 102),
                        fileName = o.optString("fileName", ""),
                        fileSize = o.optLong("fileSize", 0L),
                        uploadTimeSec = o.optLong("uploadTimeSec", 0L),
                        uploaderUid = o.optString("uploaderUid", ""),
                        uploaderName = o.optString("uploaderName", ""),
                        folderName = o.optString("folderName", ""),
                        read = o.optBoolean("read", false)
                    )
                )
            }
            list.sortByDescending { it.uploadTimeSec }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveFeedLocked(list: List<QqFeedFile>) {
        val trimmed = list.sortedByDescending { it.uploadTimeSec }.take(MAX_FEED_ITEMS)
        val arr = JSONArray()
        for (f in trimmed) {
            arr.put(JSONObject().apply {
                put("key", f.key)
                put("groupId", f.groupId)
                put("groupName", f.groupName)
                put("fileId", f.fileId)
                put("busid", f.busid)
                put("fileName", f.fileName)
                put("fileSize", f.fileSize)
                put("uploadTimeSec", f.uploadTimeSec)
                put("uploaderUid", f.uploaderUid)
                put("uploaderName", f.uploaderName)
                put("folderName", f.folderName)
                put("read", f.read)
            })
        }
        prefs.edit().putString(KEY_FEED, arr.toString()).apply()
    }

    fun getUnreadCount(): Int = getFeed().count { !it.read }

    fun markFeedRead(key: String) = synchronized(lock) {
        val list = getFeed().map { if (it.key == key) it.copy(read = true) else it }
        saveFeedLocked(list)
    }

    fun markAllFeedRead() = synchronized(lock) {
        val list = getFeed().map { it.copy(read = true) }
        saveFeedLocked(list)
    }

    fun clearReadFeed(): Int = synchronized(lock) {
        val all = getFeed()
        val kept = all.filter { !it.read }
        val removed = all.size - kept.size
        if (removed > 0) saveFeedLocked(kept)
        removed
    }

    /**
     * Sweeps all starred QQ groups for newly uploaded files (root + up to 5 recent subfolders).
     */
    fun sweepWatchedGroups(onProgress: (String) -> Unit = {}): QqSweepSummary {
        val watched = getWatchedGroups()
        if (watched.isEmpty()) {
            return QqSweepSummary(0, 0, 0, "请先在群列表里收藏要追新的 QQ 群")
        }
        val existingFeed = getFeed().toMutableList()
        val existingKeys = existingFeed.map { it.key }.toHashSet()
        val updatedGroups = watched.toMutableList()
        var totalNew = 0
        var failed = 0
        var lastErr: String? = null
        val nowSec = System.currentTimeMillis() / 1000L

        for ((idx, wg) in watched.withIndex()) {
            onProgress("正在巡检 (${idx + 1}/${watched.size})：${wg.groupName}")
            val rootRes = fetchGroupFiles(wg.groupId, wg.groupName)
            if (rootRes.isFailure) {
                failed++
                lastErr = rootRes.exceptionOrNull()?.message
                continue
            }
            val listing = rootRes.getOrThrow()
            val allFiles = ArrayList<QqFileItem>(listing.files)
            // Also check up to 5 most recent subfolders
            for (folder in listing.folders.take(5)) {
                val sub = fetchGroupFiles(wg.groupId, wg.groupName, folder.folderId, folder.folderName).getOrNull()
                if (sub != null) allFiles.addAll(sub.files)
            }

            // First sweep for a group: take files from the last 7 days (up to 15) as baseline
            val cutoffSec = if (wg.lastCheckedSec > 0L) {
                wg.lastCheckedSec - 60L
            } else {
                nowSec - 7L * 86400L
            }

            val candidates = allFiles
                .filter { it.uploadTimeSec > cutoffSec && isSupportedResourceFile(it.fileName) }
                .sortedByDescending { it.uploadTimeSec }
                .let { if (wg.lastCheckedSec <= 0L) it.take(15) else it }

            var maxSeenTime = wg.lastCheckedSec
            for (f in allFiles) {
                if (f.uploadTimeSec > maxSeenTime) maxSeenTime = f.uploadTimeSec
            }

            for (f in candidates) {
                if (existingKeys.add(f.uniqueKey)) {
                    existingFeed.add(
                        QqFeedFile(
                            key = f.uniqueKey,
                            groupId = f.groupId,
                            groupName = f.groupName,
                            fileId = f.fileId,
                            busid = f.busid,
                            fileName = f.fileName,
                            fileSize = f.fileSize,
                            uploadTimeSec = f.uploadTimeSec,
                            uploaderUid = f.uploaderUid,
                            uploaderName = f.uploaderName,
                            folderName = f.folderName,
                            read = false
                        )
                    )
                    totalNew++
                }
            }
            updatedGroups[idx] = wg.copy(lastCheckedSec = maxOf(nowSec, maxSeenTime))
        }

        synchronized(lock) {
            saveWatchedGroupsLocked(updatedGroups)
            saveFeedLocked(existingFeed)
        }
        return QqSweepSummary(
            checkedGroups = watched.size - failed,
            newCount = totalNew,
            failedGroups = failed,
            errorHint = if (failed == watched.size) lastErr else null
        )
    }

    // ================== Hoarded File Memory ==================

    fun getHoardedFileKeys(): Set<String> = prefs.getStringSet(KEY_HOARDED_KEYS, emptySet()) ?: emptySet()

    fun rememberHoardedFileKey(key: String) {
        if (key.isBlank()) return
        synchronized(lock) {
            val cur = getHoardedFileKeys().toMutableSet()
            if (cur.add(key)) {
                val trimmed = if (cur.size > 4000) cur.toList().takeLast(3000).toSet() else cur
                prefs.edit().putStringSet(KEY_HOARDED_KEYS, trimmed).apply()
            }
        }
    }

    companion object {
        const val PROFILE_PC = "pc"
        const val PROFILE_TERMUX = "termux"
        const val PROFILE_CUSTOM = "custom"

        private const val PREFS_NAME = "st_qq_onebot_prefs"
        private const val KEY_ACTIVE_PROFILE = "active_profile"
        private const val KEY_LAST_UIN = "last_login_uin"
        private const val KEY_LAST_NICK = "last_login_nick"
        private const val KEY_WATCHED_GROUPS = "watched_groups_json"
        private const val KEY_FEED = "feed_files_json"
        private const val KEY_HOARDED_KEYS = "hoarded_file_keys"
        private const val MAX_FEED_ITEMS = 300

        private val SUPPORTED_EXTS = setOf("json", "zip", "txt", "html", "htm", "css", "js", "png", "docx")

        fun isSupportedResourceFile(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext in SUPPORTED_EXTS
        }

        @Volatile
        private var instance: QqOneBotRepository? = null

        fun getInstance(context: Context): QqOneBotRepository {
            return instance ?: synchronized(this) {
                instance ?: QqOneBotRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

package com.stvault.app.core

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Persists watched Discord channels (「追新」), per-channel seen post watermarks,
 * and cross-community deduplicated new-post feed items.
 *
 * All heavy operations are pure/in-memory or fast local JSON I/O; zero background
 * polling timers and zero network calls.
 */
data class WatchedChannel(
    val id: String,
    val guildId: String,
    val url: String,
    val name: String,
    val category: String = "其他",
    val priority: Int = 0,
    val seenPostIds: List<String> = emptyList(),
    val lastMaxPostId: Long = 0L,
    val lastCheckedAt: Long = 0L,
    val lastTopPostTitle: String = "",
    val lastTopPostAt: Long = 0L
)

data class ObservedPost(
    val postId: String,
    val channelId: String,
    val channelName: String,
    val category: String,
    val title: String,
    val author: String,
    val url: String,
    val discoveredAt: Long = System.currentTimeMillis()
)

data class PostMirror(
    val postId: String,
    val channelId: String,
    val channelName: String,
    val url: String
)

data class FeedPost(
    val id: String,
    val primaryChannelId: String,
    val primaryChannelName: String,
    val category: String,
    val title: String,
    val author: String,
    val url: String,
    val discoveredAt: Long,
    val read: Boolean = false,
    val mirrors: List<PostMirror> = emptyList()
)

data class SweepIngestSummary(
    val newCount: Int,
    val foldedDuplicateCount: Int,
    val initializedChannels: Int
)

class DiscordWatchRepository private constructor(private val appContext: Context) {

    private val lock = Any()
    private val file: File = File(appContext.filesDir, "discord_watch_v1.json")
    private val tokenPrefs by lazy { appContext.getSharedPreferences("st_vault_watch_token", Context.MODE_PRIVATE) }
    private val opCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    private var loaded = false
    private val channels = mutableListOf<WatchedChannel>()
    private val feed = mutableListOf<FeedPost>()

    fun reloadFromDisk() = synchronized(lock) {
        loaded = false
        channels.clear()
        feed.clear()
        ensureLoadedLocked()
    }

    fun getUserToken(): String = tokenPrefs.getString("dc_user_token", "").orEmpty().trim()

    fun hasUserToken(): Boolean = getUserToken().isNotEmpty()

    fun setUserToken(raw: String) {
        var clean = raw.trim()
            .removePrefix("\"")
            .removeSuffix("\"")
            .removePrefix("'")
            .removeSuffix("'")
            .trim()
        if (clean.startsWith("Authorization:", ignoreCase = true)) {
            clean = clean.substringAfter(':').trim()
        }
        if (clean.startsWith("Bearer ", ignoreCase = true)) {
            clean = clean.substring(7).trim()
        } else if (clean.startsWith("Bot ", ignoreCase = true)) {
            clean = clean.substring(4).trim()
        }
        clean = clean.replace(Regex("[\\r\\n\\s]+"), "")
        tokenPrefs.edit().putString("dc_user_token", clean).apply()
    }

    fun resetChannelSeen(channelId: String? = null) = synchronized(lock) {
        ensureLoadedLocked()
        var changed = false
        for (i in channels.indices) {
            val ch = channels[i]
            if (channelId == null || ch.id == channelId) {
                channels[i] = ch.copy(seenPostIds = emptyList(), lastMaxPostId = 0L, lastCheckedAt = 0L)
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    /**
     * Accurately resolves the real thread OP (owner) via Discord REST API when a user token is configured.
     * Cached in memory per threadId so repeated opens inside the same post cost zero requests.
     */
    fun fetchThreadOpViaToken(guildId: String, threadId: String): Pair<String, String>? {
        val tid = threadId.trim()
        if (tid.isEmpty()) return null
        opCache[tid]?.let { return it }
        val cleanToken = getUserToken()
        if (cleanToken.isEmpty()) return null

        fun getJson(url: String): JSONObject? {
            return try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Authorization", cleanToken)
                    .header("Accept", "application/json")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val body = resp.body?.string().orEmpty()
                    if (body.startsWith("{")) JSONObject(body) else null
                }
            } catch (_: Exception) {
                null
            }
        }

        // 1) In Discord Forum threads, the starter message ID equals the thread ID!
        val starter = getJson("https://discord.com/api/v9/channels/$tid/messages/$tid")
        if (starter != null) {
            val author = starter.optJSONObject("author")
            val uid = author?.optString("id").orEmpty().trim()
            val name = author?.optString("global_name").orEmpty().trim()
                .ifEmpty { author?.optString("username").orEmpty().trim() }
            if (name.isNotEmpty()) {
                val res = name to uid
                opCache[tid] = res
                return res
            }
        }

        // 2) Fallback: fetch channel object -> owner_id -> guild member nick or user profile
        val chObj = getJson("https://discord.com/api/v9/channels/$tid")
        val ownerId = chObj?.optString("owner_id").orEmpty().trim()
        if (ownerId.isEmpty()) return null

        val gid = guildId.trim().ifEmpty { chObj?.optString("guild_id").orEmpty().trim() }
        if (gid.isNotEmpty()) {
            val mem = getJson("https://discord.com/api/v9/guilds/$gid/members/$ownerId")
            if (mem != null) {
                val nick = mem.optString("nick").trim()
                val uObj = mem.optJSONObject("user")
                val name = nick.ifEmpty {
                    uObj?.optString("global_name").orEmpty().trim()
                        .ifEmpty { uObj?.optString("username").orEmpty().trim() }
                }
                if (name.isNotEmpty()) {
                    val res = name to ownerId
                    opCache[tid] = res
                    return res
                }
            }
        }
        val userObj = getJson("https://discord.com/api/v9/users/$ownerId")
        val uName = userObj?.optString("global_name").orEmpty().trim()
            .ifEmpty { userObj?.optString("username").orEmpty().trim() }
        if (uName.isNotEmpty()) {
            val res = uName to ownerId
            opCache[tid] = res
            return res
        }
        return null
    }

    /**
     * Fetches the latest posts for a watched channel directly via Discord REST API using the user's
     * self-supplied token. Tries Forum thread search sorted by creation_time DESC first, and falls
     * back to standard text-channel messages if the channel is not a Forum.
     *
     * When [httpGet] is supplied (e.g. same-origin WebView fetch), it is used first so requests share
     * the real Chromium TLS/cookie/header stack; returning code `-2` falls back to OkHttp.
     */
    fun fetchChannelPostsViaToken(
        ch: WatchedChannel,
        token: String,
        httpGet: ((url: String) -> Pair<Int, String>)? = null
    ): Pair<List<ObservedPost>, String?> {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) return emptyList<ObservedPost>() to "未配置 Token"

        fun executeGet(url: String, allowRetry429: Boolean = true): Pair<Int, String> {
            val pair = if (httpGet != null) {
                val res = httpGet(url)
                if (res.first == -2) null else res
            } else {
                null
            }
            val (code, body) = if (pair != null) {
                if (pair.first < 0) {
                    throw java.io.IOException(pair.second.ifEmpty { "WebView 请求失败" })
                }
                pair
            } else {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Authorization", cleanToken)
                    .header("Accept", "application/json")
                    .header("Origin", "https://discord.com")
                    .header("Referer", "https://discord.com/channels/@me")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
            }
            if (code == 429 && allowRetry429) {
                val waitSec = try {
                    JSONObject(body).optDouble("retry_after", 2.0).coerceIn(0.8, 6.0)
                } catch (_: Exception) {
                    2.0
                }
                try { Thread.sleep((waitSec * 1000).toLong() + 200L) } catch (_: InterruptedException) {}
                return executeGet(url, allowRetry429 = false)
            }
            return code to body
        }

        // Determine stop boundary: catch up to already-seen posts OR last sweep time (minus 15m safety margin).
        // Brand-new channels (no seen history yet) only fetch 1 page to avoid flooding old threads.
        val seenSet = ch.seenPostIds.toHashSet()
        val isFirstTime = seenSet.isEmpty() && ch.lastMaxPostId == 0L
        val maxPages = if (isFirstTime) 1 else 6 // up to 150 new posts per channel per sweep
        val nowMs = System.currentTimeMillis()
        val recentCutoff = if (!isFirstTime && ch.lastCheckedAt > 0L) {
            max(nowMs - RECENT_POST_WINDOW_MS, ch.lastCheckedAt - LAST_CHECK_GRACE_MS)
        } else {
            nowMs - RECENT_POST_WINDOW_MS
        }

        // 1) Try Forum channel search sorted strictly by publish time DESC, auto-paginating until caught up
        val forumCollected = LinkedHashMap<String, ObservedPost>()
        var forumOk = false
        for (page in 0 until maxPages) {
            val offset = page * 25
            val forumUrl = "https://discord.com/api/v9/channels/${ch.id}/threads/search?archived=false&sort_by=creation_time&sort_order=desc&limit=25&offset=$offset"
            val (fCode, fBody) = try {
                executeGet(forumUrl)
            } catch (e: Exception) {
                if (forumCollected.isNotEmpty()) break
                return emptyList<ObservedPost>() to "网络异常：${e.message ?: "连接失败"}"
            }

            if (fCode == 401) return emptyList<ObservedPost>() to "TOKEN_INVALID"
            if (fCode == 403) return emptyList<ObservedPost>() to "无权限访问频道「${ch.name}」(403)"
            if (fCode != 200 || !fBody.startsWith("{")) {
                if (page == 0) break // not a forum channel -> fall through to text messages
                else break
            }

            forumOk = true
            try {
                val root = JSONObject(fBody)
                val threads = root.optJSONArray("threads") ?: JSONArray()
                val firstMsgs = root.optJSONArray("first_messages") ?: JSONArray()
                val hasMore = root.optBoolean("has_more", false)
                val authorByThread = HashMap<String, String>(firstMsgs.length())
                for (i in 0 until firstMsgs.length()) {
                    val m = firstMsgs.optJSONObject(i) ?: continue
                    val tid = m.optString("channel_id").trim()
                    val aObj = m.optJSONObject("author") ?: continue
                    val aName = aObj.optString("global_name").trim().ifEmpty { aObj.optString("username").trim() }
                    if (tid.isNotEmpty() && aName.isNotEmpty()) authorByThread[tid] = aName
                }
                val now = System.currentTimeMillis()
                var reachedBoundary = false
                for (i in 0 until threads.length()) {
                    val t = threads.optJSONObject(i) ?: continue
                    val tid = t.optString("id").trim()
                    val title = t.optString("name").replace(Regex("\\s+"), " ").trim()
                    if (tid.isEmpty() || title.isEmpty()) continue
                    val gid = t.optString("guild_id").trim().ifEmpty { ch.guildId }
                    val isPinned = (t.optInt("flags", 0) and 2) != 0 // Discord ChannelFlags.PINNED = 1 << 1
                    val author = authorByThread[tid].orEmpty()
                    val createIso = t.optJSONObject("thread_metadata")?.optString("create_timestamp").orEmpty().trim()
                    val realTs = parseIso8601ToEpochMs(createIso)
                        .takeIf { it > 0L }
                        ?: snowflakeToEpochMs(tid).takeIf { it > 0L }
                        ?: (now - i)
                    val postUrl = if (gid.isNotEmpty()) {
                        "https://discord.com/channels/$gid/$tid"
                    } else {
                        "https://discord.com/channels/@me/$tid"
                    }
                    forumCollected[tid] = ObservedPost(
                        postId = tid,
                        channelId = ch.id,
                        channelName = ch.name,
                        category = ch.category,
                        title = title.take(140),
                        author = author.take(40),
                        url = postUrl,
                        discoveredAt = realTs
                    )
                    // Never let old pinned threads at the top of page 1 prematurely halt pagination
                    if (!isFirstTime && !isPinned && (tid in seenSet || (realTs > 0L && realTs < recentCutoff))) {
                        reachedBoundary = true
                    }
                }
                if (reachedBoundary || !hasMore || threads.length() < 25) break
                if (page < maxPages - 1) {
                    try { Thread.sleep(700L) } catch (_: InterruptedException) { break }
                }
            } catch (_: Exception) {
                break
            }
        }
        if (forumOk) {
            return forumCollected.values.sortedByDescending { it.postId.toLongOrNull() ?: 0L } to null
        }

        // 2) Fallback: standard text / announcement channel messages with `before` pagination until caught up
        val msgCollected = LinkedHashMap<String, ObservedPost>()
        var beforeId = ""
        val maxMsgPages = if (isFirstTime) 1 else 5
        for (page in 0 until maxMsgPages) {
            val msgUrl = buildString {
                append("https://discord.com/api/v9/channels/${ch.id}/messages?limit=30")
                if (beforeId.isNotEmpty()) append("&before=$beforeId")
            }
            val (mCode, mBody) = try {
                executeGet(msgUrl)
            } catch (e: Exception) {
                if (msgCollected.isNotEmpty()) break
                return emptyList<ObservedPost>() to "网络异常：${e.message ?: "连接失败"}"
            }
            if (mCode == 401) return emptyList<ObservedPost>() to "TOKEN_INVALID"
            if (mCode == 403) return emptyList<ObservedPost>() to "无权限访问频道「${ch.name}」(403)"
            if (mCode != 200 || !mBody.startsWith("[")) {
                if (page == 0) return emptyList<ObservedPost>() to "拉取失败（HTTP $mCode）"
                break
            }
            try {
                val arr = JSONArray(mBody)
                if (arr.length() == 0) break
                val now = System.currentTimeMillis()
                var reachedBoundary = false
                var oldestInPage = ""
                for (i in 0 until arr.length()) {
                    val msg = arr.optJSONObject(i) ?: continue
                    val mid = msg.optString("id").trim()
                    if (mid.isEmpty()) continue
                    oldestInPage = mid
                    val realTs = snowflakeToEpochMs(mid).takeIf { it > 0L } ?: (now - i)
                    if (!isFirstTime && (mid in seenSet || (realTs > 0L && realTs < recentCutoff))) {
                        reachedBoundary = true
                    }
                    val atts = msg.optJSONArray("attachments")
                    val hasAtt = atts != null && atts.length() > 0
                    val rawText = msg.optString("content").trim()
                    val firstLine = rawText.lineSequence()
                        .map { it.replace(Regex("\\s+"), " ").trim() }
                        .firstOrNull { it.isNotEmpty() }
                        .orEmpty()
                        .ifEmpty {
                            if (hasAtt) atts!!.optJSONObject(0)?.optString("filename").orEmpty().trim() else ""
                        }
                    if (firstLine.isEmpty() || (!hasAtt && firstLine.length < 18)) continue
                    val aObj = msg.optJSONObject("author")
                    val author = aObj?.optString("global_name")?.trim().orEmpty()
                        .ifEmpty { aObj?.optString("username")?.trim().orEmpty() }
                    val postUrl = if (ch.guildId.isNotEmpty()) {
                        "https://discord.com/channels/${ch.guildId}/${ch.id}/$mid"
                    } else {
                        ch.url
                    }
                    msgCollected[mid] = ObservedPost(
                        postId = mid,
                        channelId = ch.id,
                        channelName = ch.name,
                        category = ch.category,
                        title = firstLine.take(140),
                        author = author.take(40),
                        url = postUrl,
                        discoveredAt = realTs
                    )
                }
                if (reachedBoundary || arr.length() < 30 || oldestInPage.isEmpty() || oldestInPage == beforeId) break
                beforeId = oldestInPage
                if (page < maxMsgPages - 1) {
                    try { Thread.sleep(700L) } catch (_: InterruptedException) { break }
                }
            } catch (e: Exception) {
                if (page == 0) return emptyList<ObservedPost>() to "解析失败：${e.message}"
                break
            }
        }
        return msgCollected.values.sortedByDescending { it.postId.toLongOrNull() ?: 0L } to null
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val chArr = root.optJSONArray("channels") ?: JSONArray()
            channels.clear()
            for (i in 0 until chArr.length()) {
                val o = chArr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val url = o.optString("url").trim()
                if (id.isEmpty() || url.isEmpty()) continue
                val seenArr = o.optJSONArray("seenPostIds") ?: JSONArray()
                val seen = ArrayList<String>(seenArr.length())
                for (j in 0 until seenArr.length()) {
                    val sid = seenArr.optString(j).trim()
                    if (sid.isNotEmpty()) seen.add(sid)
                }
                val savedMaxId = o.optLong("lastMaxPostId", 0L)
                val derivedMaxId = if (savedMaxId > 0L) savedMaxId else seen.mapNotNull { it.toLongOrNull() }.maxOrNull() ?: 0L
                channels.add(
                    WatchedChannel(
                        id = id,
                        guildId = o.optString("guildId").trim(),
                        url = url,
                        name = o.optString("name").trim().ifEmpty { "频道 $id" },
                        category = normalizeCategory(o.optString("category")),
                        priority = o.optInt("priority", i),
                        seenPostIds = seen,
                        lastMaxPostId = derivedMaxId,
                        lastCheckedAt = o.optLong("lastCheckedAt", 0L),
                        lastTopPostTitle = o.optString("lastTopPostTitle", "").trim(),
                        lastTopPostAt = o.optLong("lastTopPostAt", 0L)
                    )
                )
            }
            reindexPrioritiesLocked()

            val feedArr = root.optJSONArray("feed") ?: JSONArray()
            feed.clear()
            for (i in 0 until feedArr.length()) {
                val o = feedArr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val url = o.optString("url").trim()
                val title = o.optString("title").trim()
                if (id.isEmpty() || url.isEmpty() || title.isEmpty()) continue
                val mArr = o.optJSONArray("mirrors") ?: JSONArray()
                val mirrors = ArrayList<PostMirror>(mArr.length())
                for (j in 0 until mArr.length()) {
                    val mo = mArr.optJSONObject(j) ?: continue
                    val mUrl = mo.optString("url").trim()
                    if (mUrl.isNotEmpty()) {
                        mirrors.add(
                            PostMirror(
                                postId = mo.optString("postId").trim(),
                                channelId = mo.optString("channelId").trim(),
                                channelName = mo.optString("channelName").trim(),
                                url = mUrl
                            )
                        )
                    }
                }
                feed.add(
                    FeedPost(
                        id = id,
                        primaryChannelId = o.optString("primaryChannelId").trim(),
                        primaryChannelName = o.optString("primaryChannelName").trim(),
                        category = normalizeCategory(o.optString("category")),
                        title = title,
                        author = o.optString("author").trim(),
                        url = url,
                        discoveredAt = o.optLong("discoveredAt", 0L),
                        read = o.optBoolean("read", false),
                        mirrors = mirrors
                    )
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun reindexPrioritiesLocked() {
        channels.sortBy { it.priority }
        for (i in channels.indices) {
            if (channels[i].priority != i) {
                channels[i] = channels[i].copy(priority = i)
            }
        }
    }

    private fun saveLocked() {
        try {
            val root = JSONObject()
            val chArr = JSONArray()
            for (c in channels) {
                val seenArr = JSONArray()
                for (s in c.seenPostIds.takeLast(MAX_SEEN_PER_CHANNEL)) seenArr.put(s)
                chArr.put(
                    JSONObject().apply {
                        put("id", c.id)
                        put("guildId", c.guildId)
                        put("url", c.url)
                        put("name", c.name)
                        put("category", c.category)
                        put("priority", c.priority)
                        put("seenPostIds", seenArr)
                        put("lastMaxPostId", c.lastMaxPostId)
                        put("lastCheckedAt", c.lastCheckedAt)
                        if (c.lastTopPostTitle.isNotEmpty()) put("lastTopPostTitle", c.lastTopPostTitle)
                        if (c.lastTopPostAt > 0L) put("lastTopPostAt", c.lastTopPostAt)
                    }
                )
            }
            root.put("channels", chArr)

            val feedArr = JSONArray()
            for (f in feed.take(MAX_FEED_ITEMS)) {
                val mArr = JSONArray()
                for (m in f.mirrors) {
                    mArr.put(
                        JSONObject().apply {
                            put("postId", m.postId)
                            put("channelId", m.channelId)
                            put("channelName", m.channelName)
                            put("url", m.url)
                        }
                    )
                }
                feedArr.put(
                    JSONObject().apply {
                        put("id", f.id)
                        put("primaryChannelId", f.primaryChannelId)
                        put("primaryChannelName", f.primaryChannelName)
                        put("category", f.category)
                        put("title", f.title)
                        put("author", f.author)
                        put("url", f.url)
                        put("discoveredAt", f.discoveredAt)
                        put("read", f.read)
                        put("mirrors", mArr)
                    }
                )
            }
            root.put("feed", feedArr)

            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun getChannels(): List<WatchedChannel> = synchronized(lock) {
        ensureLoadedLocked()
        channels.toList()
    }

    fun getFeed(): List<FeedPost> = synchronized(lock) {
        ensureLoadedLocked()
        feed.toList()
    }

    fun getUnreadCount(): Int = synchronized(lock) {
        ensureLoadedLocked()
        feed.count { !it.read }
    }

    fun isChannelWatched(channelId: String): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        channels.any { it.id == channelId }
    }

    fun upsertChannel(
        channelId: String,
        guildId: String,
        name: String,
        category: String,
        initialSeenIds: List<String> = emptyList()
    ): WatchedChannel = synchronized(lock) {
        ensureLoadedLocked()
        val normCat = normalizeCategory(category)
        val cleanUrl = "https://discord.com/channels/$guildId/$channelId"
        val cleanName = name.trim().ifEmpty { "频道 $channelId" }
        val existingIdx = channels.indexOfFirst { it.id == channelId }
        val result = if (existingIdx >= 0) {
            val old = channels[existingIdx]
            val mergedSeen = if (old.seenPostIds.isEmpty() && initialSeenIds.isNotEmpty()) {
                initialSeenIds.distinct().takeLast(MAX_SEEN_PER_CHANNEL)
            } else {
                old.seenPostIds
            }
            val updated = old.copy(
                guildId = guildId.ifBlank { old.guildId },
                url = cleanUrl,
                name = cleanName,
                category = normCat,
                seenPostIds = mergedSeen
            )
            channels[existingIdx] = updated
            updated
        } else {
            val created = WatchedChannel(
                id = channelId,
                guildId = guildId,
                url = cleanUrl,
                name = cleanName,
                category = normCat,
                priority = channels.size,
                seenPostIds = initialSeenIds.distinct().takeLast(MAX_SEEN_PER_CHANNEL),
                lastCheckedAt = if (initialSeenIds.isNotEmpty()) System.currentTimeMillis() else 0L
            )
            channels.add(created)
            created
        }
        reindexPrioritiesLocked()
        saveLocked()
        result
    }

    fun updateChannelMeta(channelId: String, name: String, category: String) = synchronized(lock) {
        ensureLoadedLocked()
        val idx = channels.indexOfFirst { it.id == channelId }
        if (idx >= 0) {
            val old = channels[idx]
            channels[idx] = old.copy(
                name = name.trim().ifEmpty { old.name },
                category = normalizeCategory(category)
            )
            saveLocked()
        }
    }

    fun moveChannelToTop(channelId: String) = synchronized(lock) {
        ensureLoadedLocked()
        val idx = channels.indexOfFirst { it.id == channelId }
        if (idx > 0) {
            val item = channels.removeAt(idx)
            channels.add(0, item)
            for (i in channels.indices) {
                channels[i] = channels[i].copy(priority = i)
            }
            saveLocked()
        }
    }

    fun moveChannelUp(channelId: String) = synchronized(lock) {
        ensureLoadedLocked()
        val idx = channels.indexOfFirst { it.id == channelId }
        if (idx > 0) {
            val item = channels.removeAt(idx)
            channels.add(idx - 1, item)
            for (i in channels.indices) {
                channels[i] = channels[i].copy(priority = i)
            }
            saveLocked()
        }
    }

    fun removeChannel(channelId: String) = synchronized(lock) {
        ensureLoadedLocked()
        val removed = channels.removeAll { it.id == channelId }
        if (removed) {
            reindexPrioritiesLocked()
            saveLocked()
        }
    }

    fun markPostRead(postId: String) = synchronized(lock) {
        ensureLoadedLocked()
        var changed = false
        for (i in feed.indices) {
            val f = feed[i]
            if (f.id == postId && !f.read) {
                feed[i] = f.copy(read = true)
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    fun markAllRead(categoryFilter: String? = null) = synchronized(lock) {
        ensureLoadedLocked()
        var changed = false
        for (i in feed.indices) {
            val f = feed[i]
            val matchCat = categoryFilter.isNullOrBlank() || categoryFilter == "全部" || f.category == categoryFilter
            if (matchCat && !f.read) {
                feed[i] = f.copy(read = true)
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    fun clearReadPosts() = synchronized(lock) {
        ensureLoadedLocked()
        if (feed.removeAll { it.read }) {
            saveLocked()
        }
    }

    fun removeFeedPost(postId: String) = synchronized(lock) {
        ensureLoadedLocked()
        if (feed.removeAll { it.id == postId }) {
            saveLocked()
        }
    }

    /**
     * Ingests scraped posts from a sweep across one or more channels.
     *
     * - For a brand-new channel with no prior watermark (seenPostIds empty), only the top
     *   [FIRST_SWEEP_KEEP_TOP] posts are surfaced (so the user isn't flooded with months-old posts),
     *   while all observed IDs are recorded into the channel watermark.
     * - For established channels, only unseen postIds are surfaced as new.
     * - Cross-community duplicates are collapsed according to channel priority (lower index wins),
     *   recording alternate communities in [FeedPost.mirrors].
     */
    fun ingestSweepResults(observedByChannel: Map<String, List<ObservedPost>>): SweepIngestSummary = synchronized(lock) {
        ensureLoadedLocked()
        val now = System.currentTimeMillis()
        val priorityByChannel = channels.associate { it.id to it.priority }
        val candidates = mutableListOf<ObservedPost>()
        var initializedChannels = 0

        for (i in channels.indices) {
            val ch = channels[i]
            val rawObs = observedByChannel[ch.id] ?: continue
            // Sort by TRUE post publish time DESC (prefer thread_metadata.create_timestamp, fallback to Snowflake)
            val obs = rawObs
                .filter { it.postId.isNotBlank() }
                .map { p ->
                    val realTs = p.discoveredAt.takeIf { it > 1_420_070_400_000L }
                        ?: snowflakeToEpochMs(p.postId)
                    if (realTs > 0L) p.copy(discoveredAt = realTs) else p
                }
                .sortedWith(compareByDescending<ObservedPost> { it.discoveredAt }.thenByDescending { it.postId.toLongOrNull() ?: 0L })

            val oldSeen = ch.seenPostIds.toHashSet()
            val prevMaxId = ch.lastMaxPostId.takeIf { it > 0L }
                ?: oldSeen.mapNotNull { it.toLongOrNull() }.maxOrNull() ?: 0L
            val isFirstTime = prevMaxId == 0L && oldSeen.isEmpty()

            // For established channels, only accept posts published at/after the previous sweep (minus 15m grace)
            // so older threads from previous pages or bumped threads NEVER resurface as "new".
            val sevenDayCutoff = now - RECENT_POST_WINDOW_MS
            val strictCutoff = if (!isFirstTime && ch.lastCheckedAt > 0L) {
                max(sevenDayCutoff, ch.lastCheckedAt - LAST_CHECK_GRACE_MS)
            } else {
                sevenDayCutoff
            }
            val fresh = if (isFirstTime) {
                val recentOnly = obs.filter { it.discoveredAt == 0L || it.discoveredAt >= sevenDayCutoff }
                if (recentOnly.isNotEmpty()) recentOnly else obs.take(3)
            } else {
                obs.filter { p ->
                    val realTs = p.discoveredAt.takeIf { it > 0L } ?: snowflakeToEpochMs(p.postId)
                    p.postId !in oldSeen && (realTs == 0L || realTs >= strictCutoff)
                }
            }

            val toSurface = if (isFirstTime) {
                initializedChannels++
                fresh.take(FIRST_SWEEP_KEEP_TOP)
            } else {
                fresh
            }
            candidates.addAll(toSurface)

            val maxObservedId = obs.mapNotNull { it.postId.toLongOrNull() }.maxOrNull() ?: 0L
            val nextMaxId = max(prevMaxId, maxObservedId)
            val topObs = obs.firstOrNull()
            val updatedSeen = LinkedHashSet<String>(oldSeen.size + obs.size)
            updatedSeen.addAll(ch.seenPostIds)
            for (p in obs) updatedSeen.add(p.postId)
            channels[i] = ch.copy(
                seenPostIds = updatedSeen.toList().takeLast(MAX_SEEN_PER_CHANNEL),
                lastMaxPostId = nextMaxId,
                lastCheckedAt = now,
                lastTopPostTitle = topObs?.title?.take(50) ?: ch.lastTopPostTitle,
                lastTopPostAt = topObs?.discoveredAt?.takeIf { it > 0L } ?: ch.lastTopPostAt
            )
        }

        // Sort candidates by channel priority ASC so preferred communities always become primary
        val sortedCandidates = candidates.sortedWith(
            compareBy<ObservedPost> { priorityByChannel[it.channelId] ?: Int.MAX_VALUE }
                .thenByDescending { it.discoveredAt }
        )

        var newAdded = 0
        var foldedDups = 0
        val newlyCreated = mutableListOf<FeedPost>()

        fun findMatchingIndex(list: List<FeedPost>, cand: ObservedPost): Int {
            val candNorm = normalizePostTitle(cand.title)
            for (idx in list.indices) {
                val existing = list[idx]
                if (existing.id == cand.postId) return idx
                if (existing.mirrors.any { it.postId == cand.postId }) return idx
                // Never merge two distinct posts from the exact same channel
                if (existing.primaryChannelId == cand.channelId) continue
                if (existing.mirrors.any { it.channelId == cand.channelId }) continue
                if (isCrossServerDuplicate(existing.title, existing.author, cand.title, cand.author, candNorm)) {
                    return idx
                }
            }
            return -1
        }

        for (cand in sortedCandidates) {
            // 1) Check against already-created items in this sweep
            val newIdx = findMatchingIndex(newlyCreated, cand)
            if (newIdx >= 0) {
                val primary = newlyCreated[newIdx]
                if (primary.id != cand.postId && primary.mirrors.none { it.channelId == cand.channelId }) {
                    newlyCreated[newIdx] = primary.copy(
                        mirrors = primary.mirrors + PostMirror(
                            postId = cand.postId,
                            channelId = cand.channelId,
                            channelName = cand.channelName,
                            url = cand.url
                        )
                    )
                    foldedDups++
                }
                continue
            }

            // 2) Check against existing persisted feed (unread or recent read)
            val existIdx = findMatchingIndex(feed, cand)
            if (existIdx >= 0) {
                val existing = feed[existIdx]
                if (existing.id != cand.postId && existing.mirrors.none { it.channelId == cand.channelId }) {
                    val existPri = priorityByChannel[existing.primaryChannelId] ?: Int.MAX_VALUE
                    val candPri = priorityByChannel[cand.channelId] ?: Int.MAX_VALUE
                    feed[existIdx] = if (candPri < existPri && !existing.read) {
                        // Higher-priority community arrived later: promote it to primary
                        val oldAsMirror = PostMirror(
                            postId = existing.id,
                            channelId = existing.primaryChannelId,
                            channelName = existing.primaryChannelName,
                            url = existing.url
                        )
                        existing.copy(
                            id = cand.postId,
                            primaryChannelId = cand.channelId,
                            primaryChannelName = cand.channelName,
                            url = cand.url,
                            mirrors = (existing.mirrors + oldAsMirror).distinctBy { it.channelId }
                        )
                    } else {
                        existing.copy(
                            mirrors = existing.mirrors + PostMirror(
                                postId = cand.postId,
                                channelId = cand.channelId,
                                channelName = cand.channelName,
                                url = cand.url
                            )
                        )
                    }
                    foldedDups++
                }
                continue
            }

            // 3) Brand-new unique post
            newlyCreated.add(
                FeedPost(
                    id = cand.postId,
                    primaryChannelId = cand.channelId,
                    primaryChannelName = cand.channelName,
                    category = cand.category,
                    title = cand.title,
                    author = cand.author,
                    url = cand.url,
                    discoveredAt = cand.discoveredAt,
                    read = false,
                    mirrors = emptyList()
                )
            )
            newAdded++
        }

        if (newlyCreated.isNotEmpty()) {
            feed.addAll(0, newlyCreated)
            feed.sortByDescending { it.discoveredAt }
            if (feed.size > MAX_FEED_ITEMS) {
                val trimmed = feed.take(MAX_FEED_ITEMS)
                feed.clear()
                feed.addAll(trimmed)
            }
        }

        saveLocked()
        SweepIngestSummary(
            newCount = newAdded,
            foldedDuplicateCount = foldedDups,
            initializedChannels = initializedChannels
        )
    }

    companion object {
        val CATEGORIES = listOf("美化", "角色卡", "世界书", "预设", "其他")
        private const val MAX_SEEN_PER_CHANNEL = 300
        private const val MAX_FEED_ITEMS = 200
        private const val FIRST_SWEEP_KEEP_TOP = 15
        private const val RECENT_POST_WINDOW_MS = 7L * 24 * 60 * 60 * 1000L // 7 days
        private const val LAST_CHECK_GRACE_MS = 15L * 60 * 1000L // 15 min clock/delay grace

        fun parseIso8601ToEpochMs(iso: String): Long {
            if (iso.isBlank()) return 0L
            return try {
                java.time.Instant.parse(iso).toEpochMilli()
            } catch (_: Exception) {
                try {
                    java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
                } catch (_: Exception) {
                    0L
                }
            }
        }

        private val BRACKET_TAG_RE = Regex("(【[^】]{1,14}】|\\[[^\\]]{1,14}]|「[^」]{1,14}」|（[^）]{1,10}）|\\([^)]{1,10}\\))")
        private val HASH_TAG_RE = Regex("#[^\\s#]{1,16}")
        private val NON_ALNUM_CJK_RE = Regex("[^a-z0-9\\u4e00-\\u9fff]")

        @Volatile
        private var instance: DiscordWatchRepository? = null

        fun getInstance(context: Context): DiscordWatchRepository {
            return instance ?: synchronized(this) {
                instance ?: DiscordWatchRepository(context.applicationContext).also { instance = it }
            }
        }

        fun normalizeCategory(raw: String?): String {
            val t = raw?.trim().orEmpty()
            return if (t in CATEGORIES) t else "其他"
        }

        /** Decodes a Discord Snowflake ID into its exact UTC creation timestamp in epoch milliseconds. */
        fun snowflakeToEpochMs(id: String?): Long {
            val num = id?.trim()?.toLongOrNull() ?: return 0L
            if (num < 4_194_304L) return 0L
            return (num ushr 22) + 1_420_070_400_000L
        }

        fun normalizePostTitle(raw: String): String {
            var s = raw.trim().lowercase()
            val strippedTags = s.replace(BRACKET_TAG_RE, " ").replace(HASH_TAG_RE, " ")
            val strippedClean = strippedTags.replace(NON_ALNUM_CJK_RE, "")
            if (strippedClean.length >= 3) {
                return strippedClean
            }
            return s.replace(NON_ALNUM_CJK_RE, "")
        }

        fun isCrossServerDuplicate(
            titleA: String,
            authorA: String,
            titleB: String,
            authorB: String,
            preNormB: String? = null
        ): Boolean {
            val normA = normalizePostTitle(titleA)
            val normB = preNormB ?: normalizePostTitle(titleB)
            if (normA.length < 3 || normB.length < 3) return false
            if (normA == normB) return true

            val sameAuthor = authorA.isNotBlank() && authorB.isNotBlank() &&
                authorA.trim().equals(authorB.trim(), ignoreCase = true)

            val minLen = min(normA.length, normB.length)
            val maxLen = max(normA.length, normB.length)
            if (minLen >= 5 && minLen.toFloat() / maxLen.toFloat() >= 0.65f) {
                if (normA.contains(normB) || normB.contains(normA)) return true
            }

            if (minLen < 4) return false
            val sim = bigramDice(normA, normB)
            return if (sameAuthor) sim >= 0.62f else sim >= 0.78f
        }

        private fun bigramDice(a: String, b: String): Float {
            if (a.length < 2 || b.length < 2) return 0f
            val counts = HashMap<String, Int>(a.length)
            for (i in 0 until a.length - 1) {
                val bg = a.substring(i, i + 2)
                counts[bg] = (counts[bg] ?: 0) + 1
            }
            var overlap = 0
            for (i in 0 until b.length - 1) {
                val bg = b.substring(i, i + 2)
                val c = counts[bg] ?: 0
                if (c > 0) {
                    overlap++
                    counts[bg] = c - 1
                }
            }
            return (2f * overlap) / ((a.length - 1) + (b.length - 1)).toFloat()
        }
    }
}

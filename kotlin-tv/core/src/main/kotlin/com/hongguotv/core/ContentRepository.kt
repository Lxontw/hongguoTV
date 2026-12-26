// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()
internal fun cleanUrl(s: String) = s.replace("\\/","/").replace("\\u002F","/",ignoreCase=true).replace("\\u0026","&").replace("&amp;","&")
internal fun normalizeCoverUrl(raw: String): String {
    val cleaned = cleanUrl(raw).trim()
    if (cleaned.isEmpty()) return ""
    return runCatching {
        val uri = java.net.URI(cleaned)
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.rawPath.orEmpty()
        if (scheme in setOf("http", "https") &&
            path.endsWith(".heic", ignoreCase = true) &&
            (host == "fqnovelpic.com" || host.endsWith(".fqnovelpic.com") || host == "byteimg.com" || host.endsWith(".byteimg.com")) &&
            path.startsWith("/novel-pic/") &&
            path.contains('~')
        ) {
            val prefix = path.substringBefore('~')
            "https://p3-novel.byteimg.com$prefix~tplv-shrink:640:0.image"
        } else {
            cleaned
        }
    }.getOrDefault(cleaned)
}
data class Series(val id: String, val title: String, val cover: String = "", val description: String = "", val badge: String = "", val tags: String = "", val isAi: Boolean? = null, val isLandscape: Boolean? = null) {
    fun toJson() = JSONObject().put("id",id).put("title",title).put("cover",cover).put("description",description).put("badge",badge).put("tags",tags)
        .apply {
            if(isAi != null) put("isAi", isAi)
            if(isLandscape != null) put("isLandscape", isLandscape)
        }
    companion object {
        fun fromJson(o: JSONObject) = Series(
            o.str("id"), o.str("title"), o.str("cover"), o.str("description"), o.str("badge"), o.str("tags"),
            if (o.has("isAi")) o.optBoolean("isAi") else null,
            if (o.has("isLandscape")) o.optBoolean("isLandscape") else null
        )
    }
}
data class Detail(val series: Series, val episodes: List<String>)
data class RankPosition(val rank: Int?, val heat: String)
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null, val genres: List<GenreFilter> = emptyList())
data class StreamInfo(val url: String, val key: ByteArray?, val quality: String, val width: Int = 0, val height: Int = 0, val referer: String = "https://novel.snssdk.com/", val userAgent: String = VendorConstants.VIDEO_UA, val hls: Boolean = false, val backupUrls: List<String> = emptyList())
class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")

class ContentRepository(
    val http: OkHttpClient = OkHttpClient.Builder()
        .withModernTls()
        .dns(MediaUrlGuard.PublicDns)
        .connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(30,TimeUnit.SECONDS)
        .callTimeout(45,TimeUnit.SECONDS)
        .build(),
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val signer = Signer(clock)
    private val v5Signer = Signer(clock, mobileV5 = true)
    @Volatile private var playbackCdid: String = java.util.UUID.randomUUID().toString()
    private val site = "https://hongguoduanju.com"
    private val xifan = XifanRepository(http)
    private val hema = HemaRepository(http)
    private val reelshort = OverseasRepository(http, MediaSource.REELSHORT)
    private val dramabox = OverseasRepository(http, MediaSource.DRAMABOX)
    private data class SearchCursor(val searchId: String, val passback: String, val offset: Int?, val updatedAt: Long, val channel: String = "app")
    private val searchCursors=linkedMapOf<Triple<ContentType,String,Int>,SearchCursor>()
    private data class CategoryCursor(val offset: Int, val sessionId: String, val genres: List<GenreFilter>, val updatedAt: Long)
    private val categoryCursors=linkedMapOf<Triple<ContentType,String,Int>,CategoryCursor>()
    private val genreCache=java.util.concurrent.ConcurrentHashMap<ContentType,Pair<Long,List<GenreFilter>>>()
    private val newReleaseCacheLock = Any()
    @Volatile private var newReleaseCache: Pair<Long, List<Series>>? = null
    private data class SearchCacheKey(val source: MediaSource, val type: ContentType, val query: String, val page: Int)
    private val searchCache = linkedMapOf<SearchCacheKey, Pair<Long, CatalogPage>>()
    private val siblingsCache = linkedMapOf<String, Pair<Long, List<Series>>>()
    private val parallelSearchExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "hongguotv-search-parallel").apply { isDaemon = true }
    }
    private val pendingSearches = java.util.concurrent.ConcurrentHashMap<SearchCacheKey, java.util.concurrent.CompletableFuture<CatalogPage>>()
    private val appSearchRoutes = linkedSetOf<Pair<ContentType, String>>()
    private val searchHttp: OkHttpClient by lazy {
        http.newBuilder()
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }
    var parallelSearch: Boolean = true
    private val registrationBackoffMs = listOf(10_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L)
    private val registrationCooldownLock = Any()
    @Volatile private var registrationCooldownUntil = 0L
    @Volatile private var registrationFailures = 0
    private val v5PostEmptyCooldownMs = 30_000L
    @Volatile private var v5PostCooldownUntil = 0L
    private val webSearchCooldownMs = 60_000L
    @Volatile private var webSearchCooldownUntil = 0L
    @Volatile private var preferredRegisterHost: String? = null

    @Volatile var deviceIdentity: Map<String,String> = emptyMap()
        set(value) { field=value.filterValues { it.isNotBlank() }; signer.updateDevice(deviceProfile()) }

    fun inheritDevice(from: ContentRepository) {
        deviceIdentity=from.deviceIdentity
        registrationCookies=from.registrationCookies
        v5PostCooldownUntil=from.v5PostCooldownUntil
        preferredRegisterHost=from.preferredRegisterHost
    }

    @Volatile var registerProfile: Map<String,String> = emptyMap()
    @Volatile var onDeviceRegistered: ((DeviceRegister.Registered) -> Unit)? = null

    private fun executeDeviceRegistration(throwOnRefusal: Boolean): DeviceRegister.Registered? {
        synchronized(registrationCooldownLock) {
            val now = clock()
            if (now < registrationCooldownUntil) {
                if (throwOnRefusal) throw DeviceRegistrationRefusedException("设备注册冷却中，请稍后重试")
                return null
            }
        }
        val cdid = deviceIdentity["cdid"]?.takeIf { it.isNotBlank() }
            ?: registerProfile["cdid"]?.takeIf { it.isNotBlank() }
            ?: playbackCdid
        val device=LinkedHashMap(registerProfile).apply {
            putAll(deviceIdentity)
            put("cdid", cdid)
        }
        val body=DeviceRegister.payload(device)
        val headers=DeviceRegister.headers(body,device)
        var lastError: Throwable? = null
        var registered: DeviceRegister.Registered? = null
        for (registerUrl in DeviceRegister.urls(preferredRegisterHost)) {
            val attempt = runCatching {
                val request=Request.Builder().url(registerUrl)
                headers.forEach { (key,value) -> request.header(key,value) }
                request.post(body.toRequestBody("application/octet-stream".toMediaType()))
                RequestScope.execute(http.newCall(request.build())) { response ->
                    if(!response.isSuccessful) {
                        if (response.code in listOf(403, 429)) {
                            throw DeviceRegistrationRefusedException("设备注册被限制（HTTP ${response.code}）")
                        }
                        throw IOException("设备注册失败（HTTP ${response.code}）")
                    }
                    val bytes=response.body?.bytes() ?: throw IOException("设备注册响应为空")
                    val raw = String(bytes,Charsets.UTF_8)
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (json != null && json.optInt("code", json.optInt("Code", 0)) != 0) {
                        throw DeviceRegistrationRefusedException("设备注册被服务端拒绝")
                    }
                    DeviceRegister.parse(raw,response.headers("Set-Cookie"))
                        ?: throw IOException("设备注册被服务端拒绝")
                }
            }
            val parsed = attempt.getOrNull()
            if (parsed != null) {
                preferredRegisterHost = registerUrl.substringBefore("/service/")
                registered = parsed
                break
            }
            val err = attempt.exceptionOrNull()
            lastError = err
            if (err is DeviceRegistrationRefusedException) break
        }
        if(registered!=null) {
            synchronized(registrationCooldownLock) {
                registrationFailures = 0
                registrationCooldownUntil = 0L
            }
            playbackCdid = cdid
            deviceIdentity=linkedMapOf("device_id" to registered.deviceId,"iid" to registered.installId,"cdid" to cdid)
            registrationCookies=LinkedHashMap(registrationCookies).apply { putAll(registered.cookies) }
            onDeviceRegistered?.invoke(registered)
            return registered
        }
        synchronized(registrationCooldownLock) {
            val delayMs = registrationBackoffMs[registrationFailures.coerceAtMost(registrationBackoffMs.lastIndex)]
            registrationFailures++
            registrationCooldownUntil = clock() + delayMs
        }
        if (throwOnRefusal && lastError is DeviceRegistrationRefusedException) throw lastError
        return null
    }

    fun registerDevice(): DeviceRegister.Registered? = executeDeviceRegistration(throwOnRefusal = false)

    @Volatile var registrationCookies: Map<String,String> = emptyMap()
        set(value) { field=LinkedHashMap(value) }

    private fun deviceProfile(): Map<String,String> =
        LinkedHashMap(VendorConstants.device).apply {
            putAll(deviceIdentity)
        }
    private val rankCache = java.util.concurrent.ConcurrentHashMap<Pair<RankBoard, Int>, Pair<Long, CatalogPage>>()
    private fun text(url: String, signed: Signer.Request? = null, extraHeaders: Map<String, String> = emptyMap()): String {
        val isWeb = url.startsWith(site)
        val defaultUa = if (isWeb) VendorConstants.WEB_UA else VendorConstants.VIDEO_UA
        val maxAttempts = if (isWeb && signed == null) 2 else 1
        var lastException: IOException? = null

        for (attempt in 1..maxAttempts) {
            try {
                val request = Request.Builder().url(url).header("User-Agent", defaultUa)
                extraHeaders.forEach { (k, v) -> request.header(k, v) }
                signed?.headers?.forEach { (k, v) -> request.header(k, v) }
                signed?.body?.let { request.post(it.toRequestBody("application/json; charset=utf-8".toMediaType())) }

                val client = if (isWeb && attempt > 1) {
                    http.newBuilder().readTimeout(4, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
                } else if (isWeb) {
                    http.newBuilder().readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
                } else {
                    http
                }

                return RequestScope.execute(client.newCall(request.build())) { response ->
                    if (!response.isSuccessful) throw IOException("内容请求失败（HTTP ${response.code}）")
                    val body = response.body ?: throw IOException("内容响应为空")
                    if (body.contentLength() > 16 * 1024 * 1024) throw IOException("内容响应过大")
                    val input = body.byteStream()
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (out.size() <= 16 * 1024 * 1024) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    val bytes = out.toByteArray()
                    if (bytes.size > 16 * 1024 * 1024) throw IOException("内容响应过大")
                    String(bytes, Charsets.UTF_8)
                }
            } catch (e: IOException) {
                lastException = e
                if (attempt == maxAttempts) throw e
                try {
                    Thread.sleep(200L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("请求已取消")
                }
            }
        }
        throw lastException ?: IOException("内容请求失败")
    }
    private fun router(url: String) = extractRouter(text(url)).getJSONObject("loaderData")
    private fun card(item: JSONObject): Series {
        val o=item.optJSONObject("video_data")?.takeIf { it.length() > 0 } ?: item
        val count=o.optInt("episode_cnt",o.optJSONObject("series_episode_info")?.optInt("episode_cnt",0) ?: 0)
        val tags=o.optJSONArray("tags") ?: o.optJSONArray("category_list") ?: JSONArray()
        val vertical = if(o.has("vertical")) o.optBoolean("vertical") else null
        val isLandscape = if(vertical != null) !vertical else null
        val detailObj = o.optJSONObject("video_detail")
        val aiUsage = o.optInt("ai_usage_type", detailObj?.optInt("ai_usage_type", 0) ?: 0)
        val isAi = if(aiUsage > 0) true else null
        val id = o.str("series_id").ifEmpty { item.str("series_id").ifEmpty { item.str("keyword") } }
        val title = cleanSearchTitle(o.str("series_name").ifEmpty { o.str("series_title").ifEmpty { item.str("name").ifEmpty { o.str("title") } } })
        return Series(
            id,
            title,
            normalizeCoverUrl(o.str("series_cover").ifEmpty { o.str("cover") }),
            cleanSearchTitle(o.str("series_intro")),
            o.str("episode_right_text").ifEmpty { if(count>0) "全 ${count} 集" else "" },
            (0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) },
            isAi = isAi,
            isLandscape = isLandscape
        ).also(SeriesMediaTrait::recordSeriesMetadata)
    }
    private fun valid(rows: List<Series>) = rows.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }.distinctBy { it.id }
    fun clearCaches() {
        rankCache.clear()
        genreCache.clear()
        synchronized(categoryCursors) { categoryCursors.clear() }
        synchronized(searchCursors) { searchCursors.clear() }
        synchronized(searchCache) { searchCache.clear() }
        synchronized(siblingsCache) { siblingsCache.clear() }
        synchronized(newReleaseCacheLock) { newReleaseCache = null }
    }
    fun ranking(board: RankBoard = RankBoard.HOT_COMIC, page: Int = 1): CatalogPage {
        require(page in 1..100)
        val key = board to page
        val cached = rankCache[key]
        val now = clock()
        if (cached != null && now - cached.first < 300_000L) {
            return cached.second
        }
        val url = if (page > 1) "$site${board.path}?page=$page" else "$site${board.path}"
        val res = ComicRank.parse(text(url), page, board)
        rankCache[key] = Pair(now, res)
        return res
    }
    fun comicRanking(page: Int = 1): CatalogPage = ranking(RankBoard.HOT_COMIC, page)
    fun categoryCatalog(page: Int = 1, type: ContentType = ContentType.COMIC, genreId: String = ""): CatalogPage {
        require(page in 1..100)
        val normalizedGenre = genreId.trim()
        val now = clock()
        val prevCursor = synchronized(categoryCursors) {
            categoryCursors.entries.removeAll { now - it.value.updatedAt > 300_000L || (page == 1 && it.key.first == type && it.key.second == normalizedGenre) }
            categoryCursors[Triple(type, normalizedGenre, page - 1)]
        }
        if (page > 1 && prevCursor == null) {
            return CatalogPage(emptyList(), false, genres = genreCache[type]?.second ?: emptyList())
        }
        val offset = if (page == 1) 0 else prevCursor!!.offset
        val sessionId = if (page == 1) "" else prevCursor!!.sessionId
        val previousGenres = prevCursor?.genres ?: genreCache[type]?.second ?: emptyList()

        val values = LinkedHashMap(deviceProfile())
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) values[k] = "73532"
        values["version_name"] = "7.3.5.32"

        val payloadBytes = AppCategoryCatalog.buildPayload(type, normalizedGenre, offset, sessionId, page)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val hosts = listOf(
            "https://api5-normal-lf.fqnovel.com",
            "https://api5-normal-lq.fqnovel.com"
        )
        var lastError: IOException? = null
        for (host in hosts) {
            val attempt = runCatching {
                val signed = signer.sign(host + AppCategoryCatalog.CATEGORY_PATH, values, payloadBytes)
                val rawText = text(signed.url, signed)
                AppCategoryCatalog.parseResponse(rawText, type, offset, previousGenres)
            }
            val parsed = attempt.getOrNull()
            if (parsed != null) {
                if (parsed.genres.size > 2) {
                    genreCache[type] = now to parsed.genres
                }
                if (parsed.hasMore && parsed.nextOffset != null) {
                    synchronized(categoryCursors) {
                        categoryCursors[Triple(type, normalizedGenre, page)] = CategoryCursor(
                            offset = parsed.nextOffset,
                            sessionId = parsed.sessionId,
                            genres = parsed.genres,
                            updatedAt = now
                        )
                        while (categoryCursors.size > 100) categoryCursors.remove(categoryCursors.keys.first())
                    }
                }
                return CatalogPage(parsed.items, parsed.hasMore && page < 100, genres = parsed.genres)
            }
            val ex = attempt.exceptionOrNull()
            lastError = ex as? IOException ?: IOException(ex?.message ?: "App 分类接口暂不可用", ex)
        }
        throw lastError ?: IOException("App 分类接口暂不可用")
    }
    fun defaultGenres(type: ContentType = ContentType.COMIC): List<GenreFilter> {
        genreCache[type]?.second?.takeIf { it.isNotEmpty() }?.let { return it }
        return AppCategoryCatalog.defaultGenresFor(type)
    }
    fun home(page: Int = 1, type: ContentType = ContentType.SHORT, genreId: String = "", source: MediaSource = MediaSource.HONGGUO): CatalogPage {
        require(page in 1..100)
        when (source) {
            MediaSource.XIFAN -> return xifan.home(page, genreId)
            MediaSource.HEMA -> return hema.home(page, genreId)
            MediaSource.REELSHORT -> return reelshort.home(page)
            MediaSource.DRAMABOX -> return dramabox.home(page)
            MediaSource.HONGGUO -> {}
        }
        if (genreId.isNotBlank()) {
            return categoryCatalog(page, type, genreId)
        }
        if(type==ContentType.COMIC) {
            val res = comicRanking(page)
            return if (res.genres.isNotEmpty()) res else res.copy(genres = defaultGenres(type))
        }
        val data=router("$site/category?tab=1&sort_type=1"+if(page>1) "&page=$page" else "")
        val section=data.optJSONObject("category_page") ?: data.optJSONObject("category_$") ?: throw IOException("首页数据结构已变化")
        val rows=section.optJSONArray("recommendList") ?: section.optJSONObject("categoryData")?.optJSONArray("recommendList") ?: throw IOException("首页数据暂不可用")
        val items=valid(rows.objects().map(::card))
        val lastPage=section.optJSONObject("pagination")?.optInt("totalPages",100) ?: 100
        return CatalogPage(items,items.isNotEmpty() && page<minOf(lastPage,100), genres = defaultGenres(type))
    }

    internal fun cleanSearchTitle(value: String): String = value
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#039;", "'")
        .replace(Regex("\\s+"), " ")
        .trim()

    internal fun normalizeSearchText(value: String): String =
        java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT)
            .replace(Regex("[\\s\\p{P}\\p{S}]+"), "")

    internal fun tokenizeSearchQuery(keyword: String): List<String> =
        java.text.Normalizer.normalize(keyword, java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT)
            .split(Regex("[\\s\\p{P}\\p{S}]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun charOverlapScore(titleNorm: String, queryChars: Set<Char>): Int {
        if (titleNorm.isEmpty() || queryChars.isEmpty()) return 0
        var hits = 0
        for (ch in queryChars) {
            if (titleNorm.indexOf(ch) >= 0) hits++
        }
        return hits
    }

    internal fun relaxedSearchQueries(keyword: String): List<String> {
        val text = java.text.Normalizer.normalize(keyword, java.text.Normalizer.Form.NFKC).trim()
        val tokens = tokenizeSearchQuery(text)
        val stripped = text.replace(Regex("[\\s\\p{P}\\p{S}]+"), "")
        val candidates = mutableListOf<String>()
        if (tokens.size >= 2) {
            // Prioritize trailing / longer tokens so a typo in the first word won't kill recall.
            if (tokens.size >= 3) {
                val withoutFirst = tokens.drop(1).joinToString("")
                if (withoutFirst.length >= 2 && withoutFirst != text && withoutFirst != stripped) {
                    candidates += withoutFirst
                }
            }
            for (token in tokens.filter { it.length >= 2 }.sortedWith(compareByDescending<String> { it.length }.thenByDescending { tokens.indexOf(it) })) {
                if (token != text && token !in candidates) candidates += token
            }
        }
        if (stripped.isNotEmpty() && stripped != text && stripped !in candidates) {
            candidates.add(0, stripped)
        }
        return candidates.take(3)
    }

    private fun fuzzyTierAndScore(series: Series, queryNorm: String, tokens: List<String>, queryChars: Set<Char>): Pair<Int, Int> {
        val titleNorm = normalizeSearchText(series.title)
        if (titleNorm == queryNorm) return 0 to -1000
        if (titleNorm.contains(queryNorm)) return 1 to -(queryNorm.length * 10)
        if (tokens.size >= 2) {
            val hitTokens = tokens.count { titleNorm.contains(it) }
            val charHits = charOverlapScore(titleNorm, queryChars)
            if (hitTokens == tokens.size) return 2 to -(hitTokens * 100 + charHits * 10)
            if (hitTokens > 0 || (queryChars.size >= 3 && charHits * 10 >= queryChars.size * 6)) {
                return 3 to -(hitTokens * 100 + charHits * 10)
            }
        } else if (queryChars.size >= 3) {
            val charHits = charOverlapScore(titleNorm, queryChars)
            if (charHits * 10 >= queryChars.size * 7) {
                return 3 to -(charHits * 10)
            }
        }
        val descNorm = normalizeSearchText(series.description)
        if (descNorm.contains(queryNorm) || (tokens.size >= 2 && tokens.all { descNorm.contains(it) })) {
            return 4 to 0
        }
        return 5 to 0
    }

    fun rankSearchResults(items: List<Series>, keyword: String, newReleaseIds: Set<String> = emptySet()): List<Series> {
        val queryNorm = normalizeSearchText(keyword)
        val tokens = tokenizeSearchQuery(keyword)
        val queryChars = queryNorm.toSet()
        val deduped = mergeSeries(items, emptyList())
        if (queryNorm.isEmpty()) return deduped
        return deduped.sortedWith(
            compareBy<Series>(
                { s ->
                    val (tier, _) = fuzzyTierAndScore(s, queryNorm, tokens, queryChars)
                    if (tier > 1 && s.id in newReleaseIds) {
                        val titleNorm = normalizeSearchText(s.title)
                        if (titleNorm.length >= 2 && queryNorm.contains(titleNorm)) 1 else tier
                    } else tier
                },
                { s ->
                    val (tier, score) = fuzzyTierAndScore(s, queryNorm, tokens, queryChars)
                    if (tier > 1 && s.id in newReleaseIds) 0 else score
                }
            )
        )
    }

    fun fuzzyMatchLocal(keyword: String, candidates: List<Series>, limit: Int = 24): List<Series> {
        val simplified = ChineseConverter.toSimplified(keyword).trim().ifEmpty { keyword.trim() }
        val queryNorm = normalizeSearchText(simplified)
        if (queryNorm.isEmpty() || candidates.isEmpty()) return emptyList()
        val tokens = tokenizeSearchQuery(simplified)
        val queryChars = queryNorm.toSet()
        val matched = candidates.distinctBy { it.id }.mapNotNull { series ->
            val candSimple = ChineseConverter.toSimplified(series.title)
            val normSeries = if (candSimple != series.title) series.copy(title = candSimple) else series
            val (tier, score) = fuzzyTierAndScore(normSeries, queryNorm, tokens, queryChars)
            if (tier <= 3) Triple(series, tier, score) else null
        }
        return matched.sortedWith(compareBy({ it.second }, { it.third })).take(limit).map { it.first }
    }

    private fun hasTitleMatch(items: List<Series>, keyword: String): Boolean {
        val q = normalizeSearchText(keyword)
        if (q.isEmpty()) return false
        val tokens = tokenizeSearchQuery(keyword)
        return items.any {
            val t = normalizeSearchText(it.title)
            t.contains(q) || (tokens.size >= 2 && tokens.all { tok -> t.contains(tok) })
        }
    }

    private fun hasExactTitleMatch(items: List<Series>, keyword: String): Boolean {
        val q = normalizeSearchText(keyword)
        return q.isNotEmpty() && items.any { normalizeSearchText(it.title) == q }
    }

    private fun mergeSeries(primary: List<Series>, secondary: List<Series>): List<Series> {
        val map = linkedMapOf<String, Series>()
        for (item in primary + secondary) {
            val existing = map[item.id]
            if (existing == null) {
                map[item.id] = item
            } else {
                map[item.id] = existing.copy(
                    cover = existing.cover.ifBlank { item.cover },
                    description = existing.description.ifBlank { item.description },
                    badge = existing.badge.ifBlank { item.badge },
                    tags = existing.tags.ifBlank { item.tags },
                    isAi = existing.isAi ?: item.isAi,
                    isLandscape = existing.isLandscape ?: item.isLandscape
                )
            }
        }
        return map.values.toList()
    }

    private class WebSearchBlockedException(message: String) : IOException(message)

    internal fun webSearch(query: String, page: Int): CatalogPage {
        val headers = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Referer" to "$site/"
        )
        val url = "$site/api/search/result?aid=8662&query=${Signer.encode(query)}&page=$page"
        val request = Request.Builder().url(url).header("User-Agent", VendorConstants.WEB_UA)
        headers.forEach { (k, v) -> request.header(k, v) }
        val raw = RequestScope.execute(searchHttp.newCall(request.build())) { response ->
            if (response.code == 403 || response.code == 444 || response.code == 429) {
                throw WebSearchBlockedException("官网搜索受限（HTTP ${response.code}）")
            }
            if (!response.isSuccessful) throw IOException("内容请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("内容响应为空")
            if (body.contentLength() > 8 * 1024 * 1024) throw IOException("内容响应过大")
            String(body.bytes(), Charsets.UTF_8)
        }.trim()
        if (raw.isEmpty()) throw WebSearchBlockedException("官网搜索响应为空")
        if (raw.startsWith("{")) {
            val json = JSONObject(raw)
            if (json.opt("code") is String) {
                val msg = json.str("message").ifEmpty { json.str("code") }
                throw WebSearchBlockedException("官网搜索暂不可用（$msg）")
            }
            val rows = json.optJSONArray("searchList") ?: throw IOException("官网搜索数据格式异常")
            val items = valid(rows.objects().map(::card))
            if (rows.length() > 0 && items.isEmpty()) throw IOException("官网搜索条目无法识别")
            val hasMore = json.optBoolean("hasMore", false) && page < 100
            return CatalogPage(items, hasMore)
        }
        if (raw.contains("_ROUTER_DATA")) {
            val data = extractRouter(raw).getJSONObject("loaderData")
            val section = data.optJSONObject("search_(keyword)/page")
                ?: data.optJSONObject("search_page")
                ?: throw WebSearchBlockedException("官网搜索页面缺少数据")
            val rows = section.optJSONArray("searchList") ?: throw WebSearchBlockedException("官网搜索数据缺失")
            val items = valid(rows.objects().map(::card))
            return CatalogPage(items, items.isNotEmpty() && page < 100)
        }
        throw WebSearchBlockedException("官网搜索返回了非数据网页")
    }

    private fun loadNewReleasePool(): List<Series> {
        val now = clock()
        synchronized(newReleaseCacheLock) {
            newReleaseCache?.takeIf { now - it.first < 300_000L }?.let { return it.second }
        }
        val values = LinkedHashMap(deviceProfile())
        for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) values[k] = "73532"
        values["version_name"] = "7.3.5.32"
        val configs = listOf(
            Triple("default", "short_play", ContentType.SHORT),
            Triple("ai_series", "ai_series", ContentType.SHORT),
            Triple("comic_series", "comic_series", ContentType.COMIC)
        )
        val hosts = listOf("https://api5-normal-lf.fqnovel.com", "https://api5-normal-lq.fqnovel.com")
        val futures = configs.map { (reqScene, genre, cType) ->
            parallelSearchExecutor.submit<List<Series>> {
                val basePayload = AppCategoryCatalog.buildPayload(cType, AppCategoryCatalog.NEW_TODAY_ID, 0, "", 1)
                basePayload.put("req_scene", reqScene)
                basePayload.getJSONObject("select_items").put("genre", JSONArray().put(genre))
                val payloadBytes = basePayload.toString().toByteArray(Charsets.UTF_8)
                for (host in hosts) {
                    val parsed = runCatching {
                        val signed = signer.sign(host + AppCategoryCatalog.CATEGORY_PATH, values, payloadBytes)
                        AppCategoryCatalog.parseResponse(text(signed.url, signed), cType, 0, emptyList())
                    }.getOrNull()
                    if (parsed != null) return@submit parsed.items
                }
                emptyList()
            }
        }
        val collected = mutableListOf<Series>()
        for (future in futures) {
            runCatching { future.get(8, TimeUnit.SECONDS) }.getOrNull()?.let { collected += it }
        }
        val merged = mergeSeries(collected, emptyList())
        if (merged.isNotEmpty()) {
            synchronized(newReleaseCacheLock) {
                newReleaseCache = now to merged
            }
        }
        return merged
    }

    internal fun searchNewReleases(query: String): List<Series> {
        val queryNorm = normalizeSearchText(query)
        if (queryNorm.length < 2) return emptyList()
        val pool = runCatching { loadNewReleasePool() }.getOrDefault(emptyList())
        val scored = mutableListOf<Pair<Int, Series>>()
        for (item in pool) {
            val titleNorm = normalizeSearchText(item.title)
            if (titleNorm.isEmpty()) continue
            val score = when {
                titleNorm == queryNorm -> 0
                titleNorm.contains(queryNorm) -> 1
                titleNorm.length >= 2 && queryNorm.contains(titleNorm) -> 2
                else -> -1
            }
            if (score >= 0) scored += score to item
        }
        return scored.sortedWith(compareBy<Pair<Int, Series>> { it.first }
            .thenByDescending { it.second.badge.contains("今日上新") })
            .map { it.second }
            .take(20)
    }

    private fun getSearchCursor(type: ContentType, keyword: String, page: Int): SearchCursor? =
        synchronized(searchCursors) {
            val now = clock()
            searchCursors.entries.removeAll { now - it.value.updatedAt > 300_000L || (page == 1 && it.key.first == type && it.key.second == keyword) }
            searchCursors[Triple(type, keyword, page - 1)]
        }

    private fun saveSearchCursor(type: ContentType, keyword: String, page: Int, cursor: SearchCursor) {
        synchronized(searchCursors) {
            searchCursors[Triple(type, keyword, page)] = cursor
            while (searchCursors.size > 100) searchCursors.remove(searchCursors.keys.first())
        }
    }

    private fun getCachedSearch(key: SearchCacheKey): CatalogPage? = synchronized(searchCache) {
        val now = clock()
        searchCache.entries.removeAll { now - it.value.first > 120_000L }
        searchCache[key]?.second
    }

    private fun putCachedSearch(key: SearchCacheKey, value: CatalogPage) {
        if (value.items.isEmpty()) return
        synchronized(searchCache) {
            searchCache[key] = clock() to value
            while (searchCache.size > 60) searchCache.remove(searchCache.keys.first())
        }
    }

    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT, source: MediaSource = MediaSource.HONGGUO): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        val normalized = ChineseConverter.toSimplified(keyword).trim()
        val query = if(normalized.isNotBlank()) normalized else keyword.trim()
        val cacheKey = SearchCacheKey(source, type, query, page)
        getCachedSearch(cacheKey)?.let { return it }
        if (parallelSearch) {
            val mine = java.util.concurrent.CompletableFuture<CatalogPage>()
            val existing = pendingSearches.putIfAbsent(cacheKey, mine)
            if (existing != null) {
                return try {
                    existing.get(15, TimeUnit.SECONDS)
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw (e.cause as? IOException ?: IOException(e.cause?.message ?: "搜索暂不可用", e.cause))
                } catch (e: Exception) {
                    throw IOException("搜索超时，请稍后重试", e)
                }
            }
            try {
                val result = executeSearch(query, page, type, source)
                putCachedSearch(cacheKey, result)
                mine.complete(result)
                return result
            } catch (t: Throwable) {
                mine.completeExceptionally(t)
                throw t
            } finally {
                pendingSearches.remove(cacheKey, mine)
            }
        }
        val result = executeSearch(query, page, type, source)
        putCachedSearch(cacheKey, result)
        return result
    }

    private fun executeSearch(query: String, page: Int, type: ContentType, source: MediaSource): CatalogPage = when (source) {
        MediaSource.XIFAN -> xifan.search(query, page)
        MediaSource.HEMA -> hema.search(query, page)
        MediaSource.REELSHORT -> reelshort.search(query, page)
        MediaSource.DRAMABOX -> dramabox.search(query, page)
        MediaSource.HONGGUO -> hongguoSearch(query, page, type)
    }

    private fun hongguoSearch(query: String, page: Int, type: ContentType): CatalogPage {
        val routeKey = type to query
        if (page > 1) {
            val cursor = getSearchCursor(type, query, page)
            val forceApp = synchronized(appSearchRoutes) { routeKey in appSearchRoutes }
            if (!forceApp && cursor?.channel == "web") {
                try {
                    val webRes = webSearch(query, page)
                    if (webRes.hasMore) saveSearchCursor(type, query, page, SearchCursor("", "", null, clock(), "web"))
                    return webRes
                } catch (_: WebSearchBlockedException) {
                    synchronized(appSearchRoutes) {
                        appSearchRoutes += routeKey
                        while (appSearchRoutes.size > 100) appSearchRoutes.remove(appSearchRoutes.first())
                    }
                    return appSearchWithRenewal(query, page, type)
                }
            }
            if (cursor == null && type == ContentType.COMIC) throw SearchSessionExpiredException()
            val appAttempt = runCatching { appSearchWithRenewal(query, page, type) }
            appAttempt.getOrNull()?.let { return it }
            val ex = appAttempt.exceptionOrNull()
            if (ex is SearchSessionExpiredException) throw ex
            return webSearch(query, page)
        }

        val webCoolingDown = clock() < webSearchCooldownUntil
        val skipWeb = webCoolingDown || synchronized(appSearchRoutes) { routeKey in appSearchRoutes }
        val webFuture = if (parallelSearch && !skipWeb) {
            parallelSearchExecutor.submit<Result<CatalogPage>> {
                runCatching { webSearch(query, 1) }
            }
        } else {
            null
        }
        val appAttempt = runCatching { appSearchWithRenewal(query, 1, type) }
        val appResult = appAttempt.getOrNull()
        val appError = appAttempt.exceptionOrNull()
        val appItems = appResult?.items.orEmpty()

        var webResult: CatalogPage? = null
        var webError: Throwable? = null
        if (!skipWeb && (appResult == null || appItems.isEmpty() || !hasExactTitleMatch(appItems, query))) {
            val webAttempt = if (webFuture != null) {
                runCatching { webFuture.get(10, TimeUnit.SECONDS) }.getOrElse { Result.failure(it) }
            } else {
                runCatching { webSearch(query, 1) }
            }
            webResult = webAttempt.getOrNull()
            webError = webAttempt.exceptionOrNull()
            if (webResult != null) {
                webSearchCooldownUntil = 0L
            } else if (webError != null) {
                webSearchCooldownUntil = clock() + webSearchCooldownMs
            }
            if (webError is WebSearchBlockedException) {
                synchronized(appSearchRoutes) {
                    appSearchRoutes += routeKey
                    while (appSearchRoutes.size > 100) appSearchRoutes.remove(appSearchRoutes.first())
                }
            }
        } else if (webFuture != null && webFuture.isDone) {
            val webAttempt = runCatching { webFuture.get() }.getOrNull()
            webResult = webAttempt?.getOrNull()
            if (webResult != null) webSearchCooldownUntil = 0L
        } else {
            webFuture?.cancel(true)
        }

        if (appResult == null && webResult == null) {
            throw (webError as? IOException
                ?: appError as? IOException
                ?: IOException(webError?.message ?: appError?.message ?: "搜索暂不可用"))
        }

        var combined = mergeSeries(webResult?.items.orEmpty(), appItems)

        if (!hasTitleMatch(combined, query) && clock() >= webSearchCooldownUntil) {
            for (relaxed in relaxedSearchQueries(query)) {
                val extraAttempt = runCatching { webSearch(relaxed, 1) }
                val extra = extraAttempt.getOrNull()
                if (extra == null) {
                    webSearchCooldownUntil = clock() + webSearchCooldownMs
                    break
                }
                combined = mergeSeries(combined, extra.items)
                if (hasTitleMatch(combined, query)) break
            }
        }

        val newReleaseIds = hashSetOf<String>()
        if (normalizeSearchText(query).length >= 2 && !hasExactTitleMatch(combined, query)) {
            val extras = searchNewReleases(query)
            if (extras.isNotEmpty()) {
                extras.forEach { newReleaseIds += it.id }
                combined = mergeSeries(combined, extras)
            }
        }

        val ranked = rankSearchResults(combined, query, newReleaseIds)
        val hasMore = webResult?.hasMore ?: appResult?.hasMore ?: false
        if (webResult != null && webResult.hasMore) {
            saveSearchCursor(type, query, 1, SearchCursor("", "", null, clock(), "web"))
        }
        return CatalogPage(ranked, hasMore)
    }
    fun hotSearches(): List<String> = listOf(
        "短剧最热榜前十名", "都市逆袭", "战神归来", "甜宠", "神医下山", "穿越剧大全",
        "萌宝助攻", "豪门千金", "玄幻修仙", "赘婿逆袭", "古装穿越", "重生复仇"
    )

    fun searchSiblings(series: Series): List<Series> {
        val source = MediaSource.fromSeriesOrEpisodeId(series.id)
        if (source != MediaSource.HONGGUO) return listOf(series)
        synchronized(siblingsCache) {
            val now = clock()
            siblingsCache.entries.removeAll { now - it.value.first > 300_000L }
            siblingsCache[series.id]?.second?.let { return it }
        }
        val parsed = SeriesSeasons.parse(series.title)
        val base = if (!parsed.matched && (series.title.contains('：') || series.title.contains(':'))) {
            series.title.substringBefore('：').substringBefore(':').trim().ifEmpty { parsed.base }
        } else {
            parsed.base
        }
        val list = mutableListOf<Series>()
        try {
            val page1 = search(base, 1, ContentType.SHORT)
            list.addAll(page1.items)
        } catch (_: Exception) {
        }
        val initialSiblings = SeriesSeasons.siblings(series.title, (list + series).distinctBy { it.id }, series.isAi)
        val matchedSeasons = initialSiblings.mapNotNull { s ->
            SeriesSeasons.parse(s.title).takeIf { it.matched }?.season
        }.toSet()
        // At most 2 targeted follow-up searches (aligned with jackotom/hongguo-drama series-search.js).
        if (parsed.matched || matchedSeasons.size > 1 || (matchedSeasons.maxOrNull() ?: 1) > 1) {
            val knownSeasons = matchedSeasons.toMutableSet()
            if (parsed.matched) knownSeasons += parsed.season
            val anchor = if (parsed.matched) parsed.season else (matchedSeasons.maxOrNull() ?: 1)
            var nextSeason = anchor + 1
            while (nextSeason <= 99 && nextSeason in knownSeasons) nextSeason++
            val queries = mutableListOf<String>()
            if (nextSeason in 2..99) {
                queries += "${base}第${SeriesSeasons.toChineseNumber(nextSeason)}季".take(80)
                queries += "${base}第${nextSeason}季".take(80)
            }
            for (q in queries.distinct().take(2)) {
                runCatching { search(q, 1, ContentType.SHORT).items }.getOrNull()?.let { list.addAll(it) }
            }
        }
        val all = (list + series).distinctBy { it.id }
        val result = SeriesSeasons.siblings(series.title, all, series.isAi)
        synchronized(siblingsCache) {
            siblingsCache[series.id] = clock() to result
            while (siblingsCache.size > 100) siblingsCache.remove(siblingsCache.keys.first())
        }
        return result
    }

    private class EmptySearchResponseException : IOException("搜索接口暂不可用")
    private class ComicTabUnavailableException : IOException("漫剧搜索暂不可用")

    private fun appSearchWithRenewal(keyword: String, page: Int, type: ContentType): CatalogPage {
        fun call(targetType: ContentType): CatalogPage {
            return try {
                appSearch(keyword, page, targetType)
            } catch (_: EmptySearchResponseException) {
                registerDevice()
                appSearch(keyword, page, targetType)
            }
        }
        if (type != ContentType.COMIC) return call(type)
        return try {
            val res = call(ContentType.COMIC)
            if (res.items.isNotEmpty() || page > 1) res else call(ContentType.SHORT)
        } catch (_: ComicTabUnavailableException) {
            call(ContentType.SHORT)
        }
    }

    private fun formatHeatCount(num: Double): String {
        if (!num.isFinite() || num <= 0.0) return ""
        return when {
            num >= 1e8 -> "%.1f".format(num / 1e8).removeSuffix(".0") + "亿热度"
            num >= 1e4 -> "%.1f".format(num / 1e4).removeSuffix(".0") + "万热度"
            else -> "${Math.round(num)}热度"
        }
    }

    private fun normalizeHeatText(raw: Any?): String {
        if (raw == null || raw === JSONObject.NULL) return ""
        if (raw is Number) return formatHeatCount(raw.toDouble())
        val text = cleanSearchTitle(raw.toString())
        if (text.isEmpty()) return ""
        if (text.matches(Regex("\\d+(?:\\.\\d+)?"))) return text.toDoubleOrNull()?.let(::formatHeatCount).orEmpty()
        if (text.matches(Regex("[\\d.,]+\\s*[万亿]"))) return text.replace(Regex("\\s+"), "") + "热度"
        if (Regex("[\\d.,]+\\s*[万亿]?\\s*(?:热度|在看|播放|人看|赞|收藏)").containsMatchIn(text)) return text.take(20)
        return ""
    }

    private fun extractRatingAndHeat(vararg sources: JSONObject?): String {
        var rating = ""
        var heat = ""
        for (src in sources) {
            if (src == null) continue
            if (rating.isEmpty()) {
                for (key in listOf("rating", "score", "series_score", "book_score", "score_text")) {
                    val raw = src.opt(key)
                    if (raw == null || raw === JSONObject.NULL) continue
                    val match = Regex("^(\\d+(?:\\.\\d+)?)\\s*分?$").matchEntire(raw.toString().trim()) ?: continue
                    val num = match.groupValues[1].toDoubleOrNull() ?: continue
                    if (num in 0.1..10.0) {
                        val rounded = Math.round(num * 10.0) / 10.0
                        rating = if (rounded % 1.0 == 0.0) "${rounded.toInt()}分" else "${rounded}分"
                        break
                    }
                }
            }
            if (heat.isEmpty()) {
                for (key in listOf("heat_text", "heatText", "hot_text", "hotText", "heat", "popularity_text", "read_count_text", "play_count_text", "hot_score", "popularity", "heat_value", "heat_num", "play_count", "watch_count", "read_count")) {
                    val candidate = normalizeHeatText(src.opt(key))
                    if (candidate.isNotEmpty()) { heat = candidate; break }
                }
            }
            if (rating.isEmpty() || heat.isEmpty()) {
                src.optJSONArray("sub_title_list")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val entry = arr.opt(i)
                        val txt = cleanSearchTitle(when (entry) {
                            is String -> entry
                            is JSONObject -> entry.str("content").ifEmpty { entry.str("text") }
                            else -> ""
                        })
                        if (rating.isEmpty()) {
                            Regex("^(\\d+(?:\\.\\d+)?)\\s*分$").matchEntire(txt)?.let { rating = "${it.groupValues[1]}分" }
                        }
                        if (heat.isEmpty()) {
                            val h = normalizeHeatText(txt)
                            if (h.isNotEmpty()) heat = h
                        }
                    }
                }
            }
        }
        return listOf(rating, heat).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private fun isPlayableSearchVideo(item: JSONObject): Boolean {
        val ct = if (item.has("content_type") && !item.isNull("content_type")) item.optInt("content_type", 1004) else 1004
        if (ct != 1003 && ct != 1004) return false
        val sid = item.str("series_id")
        if (ct == 1003) {
            val album = item.optJSONObject("album_info") ?: return false
            val albumId = album.str("album_id_str").ifEmpty { album.str("album_id") }
            return albumId.matches(Regex("\\d{1,30}")) && albumId == sid && album.optInt("episode_cnt", 0) > 0
        }
        return sid.isEmpty() || sid.matches(Regex("\\d{1,30}"))
    }

    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        val values=LinkedHashMap(deviceProfile())
        for(k in listOf("version_code","manifest_version_code","update_version_code","pv_player")) values[k]="72232"
        values["version_name"]="7.2.2.32"
        values.putAll(linkedMapOf("query" to keyword,"count" to "20","offset" to ((page-1)*20).toString(),"tab_type" to type.searchTab.toString(),"bookshelf_search_plan" to "4","use_correct" to "true","user_is_login" to "0"))
        val cursor = getSearchCursor(type, keyword, page)
        if(type==ContentType.COMIC && page>1 && cursor==null) throw SearchSessionExpiredException()
        cursor?.let {
            if(it.searchId.isNotBlank()) values["search_id"]=it.searchId
            if(it.passback.isNotBlank()) values["passback"]=it.passback
            it.offset?.takeIf { offset -> offset>=0 }?.let { offset -> values["offset"]=offset.toString() }
        }
        val signed=signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",values)
        val rawText=text(signed.url,signed).trim()
        if(rawText.isEmpty()) throw EmptySearchResponseException()
        if(!rawText.startsWith("{")) throw IOException("搜索接口暂不可用")
        val data=JSONObject(rawText)
        if(data.optInt("code",-1)!=0) throw IOException("搜索接口暂不可用")
        val tabs=data.optJSONArray("search_tabs") ?: data.optJSONObject("data")?.optJSONArray("search_tabs") ?: throw IOException("搜索格式异常")
        val tab=tabs.objects().firstOrNull { it.optInt("tab_type")==type.searchTab }
            ?: if (type == ContentType.COMIC) throw ComicTabUnavailableException() else throw IOException("${type.label}搜索暂不可用")
        val list=mutableListOf<Series>()
        for(cell in (tab.optJSONArray("data") ?: JSONArray()).objects()) {
            val cells=mutableListOf(cell)
            runCatching { JSONObject(cell.str("lynx_data")).optJSONArray("cell_data")?.objects() }.getOrNull()?.let { cells.addAll(it) }
            for(row in cells) {
                val video=row.optJSONArray("video_data")?.objects()?.firstOrNull(::isPlayableSearchVideo) ?: continue
                val isAlbum=video.optInt("content_type",1004)==1003
                val album=if(isAlbum) video.optJSONObject("album_info") else null
                val id=if(isAlbum && album!=null) album.str("album_id_str").ifEmpty { album.str("album_id") } else video.str("series_id").ifEmpty { row.str("book_id").ifEmpty { row.str("search_result_id") } }
                val title=cleanSearchTitle(row.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty().ifEmpty { album?.str("title").orEmpty() }.ifEmpty { video.str("title").ifEmpty { row.str("cell_name") } })
                val count=album?.optInt("episode_cnt",0)?.takeIf { it>0 } ?: video.optInt("episode_cnt")
                val vertical=if(video.has("vertical")) video.optBoolean("vertical") else null
                val isLandscape=if(vertical!=null) !vertical else null
                val detailObj=video.optJSONObject("video_detail")
                val aiUsage=video.optInt("ai_usage_type",detailObj?.optInt("ai_usage_type",0) ?: 0)
                val isAi=if(aiUsage>0) true else null
                val parsedTags=runCatching {
                    val schemaStr=video.str("category_schema").ifEmpty { detailObj?.str("category_schema").orEmpty() }
                    if(schemaStr.startsWith("[")) {
                        val arr=JSONArray(schemaStr)
                        (0 until minOf(arr.length(),5)).mapNotNull { arr.optJSONObject(it)?.str("name")?.takeIf(String::isNotBlank) }.joinToString(" · ")
                    } else ""
                }.getOrDefault("")
                val epLabel=if(count>0) "全 $count 集" else video.str("rec_text")
                val metric=extractRatingAndHeat(album, video, row)
                val badge=listOf(epLabel, metric).filter { it.isNotBlank() }.joinToString(" · ")
                list+=Series(
                    id,title,normalizeCoverUrl(album?.str("cover").orEmpty().ifEmpty { video.str("cover").ifEmpty { video.str("cover_url") } }),
                    cleanSearchTitle(album?.str("intro").orEmpty().ifEmpty { video.str("video_desc").ifEmpty { detailObj?.str("series_intro").orEmpty() } }),
                    badge,
                    video.str("sub_title").ifEmpty { parsedTags },isAi=isAi,isLandscape=isLandscape
                ).also(SeriesMediaTrait::recordSeriesMetadata)
            }
        }
        saveSearchCursor(type, keyword, page, SearchCursor(tab.str("search_id"),tab.str("passback"),tab.str("next_offset").toIntOrNull(),clock(), "app"))
        return CatalogPage(valid(list),tab.optBoolean("has_more",false) && page<100)
    }
    fun detail(id: String): Detail {
        when (MediaSource.fromSeriesOrEpisodeId(id)) {
            MediaSource.XIFAN -> return xifan.detail(id)
            MediaSource.HEMA -> return hema.detail(id)
            MediaSource.REELSHORT -> return reelshort.detail(id)
            MediaSource.DRAMABOX -> return dramabox.detail(id)
            MediaSource.HONGGUO -> {}
        }
        require(id.matches(Regex("[0-9]{1,30}")))
        val candidates = listOf(
            "$site/detail?series_id=$id" to listOf("detail_page"),
            "$site/player/$id" to listOf("player_(series_id)/page", "player_(series_id)/(vid)/page", "detail_page")
        )
        var lastError: IOException? = null
        var webSeriesDetail: JSONObject? = null
        for ((url, keys) in candidates) {
            try {
                val loaderData = router(url)
                val o = keys.asSequence().mapNotNull { loaderData.optJSONObject(it)?.optJSONObject("seriesDetail") }.firstOrNull()
                    ?: throw IOException("剧集详情暂不可用")
                EpisodeDirectory.fromWeb(o)?.let { webEpisodes ->
                    return Detail(card(o).copy(id = id), webEpisodes)
                }
                webSeriesDetail = o
                break
            } catch (e: IOException) {
                lastError = e
            }
        }
        val expectedCount = webSeriesDetail?.let(EpisodeDirectory::expectedCount) ?: 0
        val webCard = webSeriesDetail?.let { card(it).copy(id = id) }

        if (webCard != null) {
            val dirAttempt = runCatching { directoryEpisodes(id, expectedCount) }
            dirAttempt.getOrNull()?.let { episodes ->
                return Detail(webCard, episodes)
            }
            lastError = dirAttempt.exceptionOrNull() as? IOException ?: lastError
        }

        val appDetailAttempt = runCatching { appVideoDetail(id, expectedCount) }
        appDetailAttempt.getOrNull()?.let { appDetail ->
            val mergedSeries = if (webCard != null && webCard.title.isNotBlank()) {
                webCard.copy(
                    cover = webCard.cover.ifEmpty { appDetail.series.cover },
                    description = webCard.description.ifEmpty { appDetail.series.description },
                    badge = webCard.badge.ifEmpty { appDetail.series.badge }
                )
            } else {
                appDetail.series
            }
            return Detail(mergedSeries, appDetail.episodes)
        }
        val appErr = appDetailAttempt.exceptionOrNull() as? IOException
        throw appErr ?: lastError ?: IOException("剧集详情暂不可用")
    }

    private fun directoryEpisodes(id: String, expectedCount: Int): List<String> {
        var failure: IOException? = null
        val values = LinkedHashMap(deviceProfile()).apply {
            put("book_id", id)
            put("need_version", "true")
        }
        for (host in listOf("https://api5-normal-sinfonlinea.fqnovel.com", "https://api5-normal-sinfonlineb.fqnovel.com")) {
            try {
                val signed = signer.sign("$host/reading/bookapi/directory/all_items/v/", values)
                return EpisodeDirectory.parseDirectoryAllItems(text(signed.url, signed), expectedCount)
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("完整分集暂不可用，请稍后重试")
    }

    private fun appVideoDetail(id: String, expectedCount: Int): Detail {
        if (deviceIdentity["device_id"].isNullOrBlank() || deviceIdentity["iid"].isNullOrBlank()) {
            registerDeviceOrThrowRefusal()
        }
        val payload = """{"series_id":"$id","biz_param":{"caller_scene":"single_col","detail_page_version":0,"from_video_id":"","need_all_video_definition":false,"need_mp4_align":false,"source":4,"video_id_type":1}}"""
        val bodyBytes = PlayerSigner.gzip(payload.toByteArray(Charsets.UTF_8))
        var failure: IOException? = null
        var renewed = false
        for (host in listOf("https://api5-normal-sinfonlineb.fqnovel.com", "https://api5-normal-sinfonlinea.fqnovel.com")) {
            try {
                val signed = v5Signer.signPlayback("$host/novel/player/video_detail/v1/", buildV5DeviceValues(), bodyBytes, clock())
                val headers = LinkedHashMap(signed.headers).apply {
                    put("User-Agent", VendorConstants.PLAYER_UA)
                    put("Accept", "application/json")
                    put("Content-Encoding", "gzip")
                    put("Content-Type", "application/json; charset=UTF-8")
                    put("x-ss-stub", digest("MD5", bodyBytes).hex().uppercase())
                }
                val raw = text(signed.url, Signer.Request(signed.url, headers, bodyBytes))
                if (raw.isBlank() && !renewed) {
                    renewed = true
                    registerDeviceOrThrowRefusal()
                    continue
                }
                return EpisodeDirectory.parseAppVideoDetail(raw, id, expectedCount)
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("完整分集暂不可用，请稍后重试")
    }
    private class EmptyModelResponseException : IOException("播放接口暂不可用（空响应）")
    private class DeviceRegistrationRefusedException(message: String) : IOException(message)

    private fun registerDeviceOrThrowRefusal(): DeviceRegister.Registered? =
        executeDeviceRegistration(throwOnRefusal = true)

    internal fun buildPlaybackRequest(
        id: String,
        useVideoTab: Boolean,
        host: String = "https://api5-normal-sinfonlineb.fqnovel.com",
        stampMs: Long = clock()
    ): Signer.Request {
        val khronos = stampMs / 1000L
        val versionCode = if (useVideoTab) "73932" else "74332"
        val versionName = if (useVideoTab) "7.3.9.32" else "7.4.3.32"
        val values = LinkedHashMap(deviceProfile()).apply {
            for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
                put(key, versionCode)
            }
            put("version_name", versionName)
            if (useVideoTab) {
                put("video_id", id)
                put("video_id_type", "0")
                put("device_level", "1")
                put("need_all_video_definition", "1")
                put("need_mp4_align", "0")
                put("use_os_player", "0")
                put("video_platform", "1024")
                put("source", "0")
                put("from_video_id", "")
            }
            put("ts", khronos.toString())
            put("_rticket", stampMs.toString())
        }
        val bodyBytes = if (useVideoTab) {
            null
        } else {
            val biz = """{"detail_page_version":0,"device_level":3,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024}"""
            val payload = """{"biz_param":$biz,"mixed_video_id_map":{"1004":["$id"]}}"""
            PlayerSigner.gzip(payload.toByteArray(Charsets.UTF_8))
        }
        val query = PlayerSigner.pythonUrlEncode(values)
        val path = if (useVideoTab) {
            "/reading/bookapi/video_tab/multi_video_model/v1/"
        } else {
            "/novel/player/multi_video_model/v1/"
        }
        val url = "$host$path?$query"
        val signature = PlayerSigner.signPlayer(query = query, body = bodyBytes, ts = khronos)
        val aid = values["aid"]?.takeIf { it.isNotBlank() } ?: "8662"
        val headers = linkedMapOf(
            "User-Agent" to VendorConstants.VIDEO_UA.replace("71332", versionCode),
            "Accept" to "application/json; charset=utf-8,application/x-protobuf",
            "x-ss-req-ticket" to signature.getValue("x-ss-req-ticket"),
            "sdk-version" to "2",
            "x-xs-from-web" to "0",
            "passport-sdk-version" to if (useVideoTab) "50561" else "5051452",
            "x-ss-dp" to aid,
            "x-khronos" to signature.getValue("x-khronos"),
            "x-ladon" to signature.getValue("x-ladon"),
            "x-argus" to signature.getValue("x-argus"),
            "x-tt-dt" to "",
            "x-tt-store-region" to "cn",
            "x-tt-store-region-src" to "did"
        )
        if (bodyBytes != null) {
            headers["Content-Type"] = "application/json; charset=UTF-8"
            headers["Content-Encoding"] = "gzip"
            headers["Connection"] = "close"
            signature["x-ss-stub"]?.let { headers["x-ss-stub"] = it }
        } else {
            headers["x-tt-request-tag"] = "t=0;n=0"
        }
        return Signer.Request(url, headers, bodyBytes)
    }

    private fun buildV5DeviceValues(extra: Map<String, String> = emptyMap()): LinkedHashMap<String, String> {
        val profile = deviceProfile()
        val cdid = profile["cdid"]?.takeIf { it.isNotBlank() } ?: playbackCdid
        return linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to "74532",
            "version_name" to "7.4.5.32",
            "update_version_code" to "74532",
            "manifest_version_code" to "74532",
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to profile.getValue("iid"),
            "cdid" to cdid,
            "device_id" to profile.getValue("device_id")
        ).apply { putAll(extra) }
    }

    internal fun buildV5PlaybackRequest(
        id: String,
        host: String = "https://api5-normal-sinfonlinea.fqnovel.com",
        stampMs: Long = clock()
    ): Signer.Request {
        val values = buildV5DeviceValues()
        val payload = """{"biz_param":{"detail_page_version":0,"device_level":4,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"player"}"""
        val bodyBytes = PlayerSigner.gzip(payload.toByteArray(Charsets.UTF_8))
        val signed = v5Signer.signPlayback("$host/novel/player/multi_video_model/player/v1", values, bodyBytes, stampMs)
        val headers = LinkedHashMap(signed.headers).apply {
            put("User-Agent", VendorConstants.PLAYER_UA)
            put("Accept", "application/json")
            put("Content-Encoding", "gzip")
            put("Content-Type", "application/json; charset=UTF-8")
            put("x-ss-stub", digest("MD5", bodyBytes).hex().uppercase())
        }
        return Signer.Request(signed.url, headers, bodyBytes)
    }

    internal fun buildV5VideoTabRequest(
        id: String,
        host: String = "https://api5-normal-sinfonlineb.fqnovel.com",
        stampMs: Long = clock()
    ): Signer.Request {
        val values = buildV5DeviceValues(
            linkedMapOf(
                "video_id" to id,
                "video_id_type" to "0",
                "device_level" to "1",
                "need_all_video_definition" to "1",
                "need_mp4_align" to "0",
                "use_os_player" to "0",
                "video_platform" to "1024",
                "source" to "0",
                "from_video_id" to ""
            )
        )
        val signed = v5Signer.signPlayback(
            "$host/reading/bookapi/video_tab/multi_video_model/v1/",
            values,
            null,
            stampMs
        )
        val headers = LinkedHashMap(signed.headers).apply {
            put("User-Agent", VendorConstants.PLAYER_UA)
            put("Accept", "application/json")
        }
        return Signer.Request(signed.url, headers, null)
    }

    private fun executePlaybackCandidate(request: Signer.Request, id: String): JSONObject {
        val response = text(request.url, request)
        if (response.isBlank()) throw EmptyModelResponseException()
        val data = JSONObject(response)
        val code = data.optInt("Code", data.optInt("code", 0))
        if (code != 0) throw IOException("播放接口暂不可用（${code}）")
        return videoModelOf(data, id) ?: throw IOException("播放接口暂不可用（没有播放模型）")
    }

    private fun executeV5VideoTabWithFailover(id: String): JSONObject {
        val hosts = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com",
            "https://api5-normal-hl.fqnovel.com",
            "https://api5-normal-lf.fqnovel.com"
        )
        var lastTransient: IOException? = null
        for (host in hosts) {
            try {
                return executePlaybackCandidate(buildV5VideoTabRequest(id, host), id)
            } catch (empty: EmptyModelResponseException) {
                throw empty
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                val isBusinessOrAuthReject = msg.startsWith("播放接口暂不可用") ||
                    msg.contains("HTTP 401") || msg.contains("HTTP 403") || msg.contains("HTTP 429")
                if (isBusinessOrAuthReject) throw e
                lastTransient = e
            }
        }
        throw lastTransient ?: IOException("播放接口暂不可用")
    }

    private fun trySameIdentityPlayback(id: String, preferVideoTab: Boolean): JSONObject? {
        val doors: List<Pair<String, () -> JSONObject>> = if (preferVideoTab) {
            listOf(
                "v5-tab" to { executeV5VideoTabWithFailover(id) },
                "v5-post" to { executePlaybackCandidate(buildV5PlaybackRequest(id), id) }
            )
        } else {
            listOf(
                "v5-post" to { executePlaybackCandidate(buildV5PlaybackRequest(id), id) },
                "v5-tab" to { executeV5VideoTabWithFailover(id) }
            )
        }
        for ((doorName, invokeDoor) in doors) {
            val attempt = runCatching { invokeDoor() }
            attempt.getOrNull()?.let { model ->
                if (doorName == "v5-post") v5PostCooldownUntil = 0L
                return model
            }
            val err = attempt.exceptionOrNull()
            System.err.println("ContentRepository.videoModel $doorName failed: ${err?.javaClass?.name}: ${err?.message}")
            if (err !is EmptyModelResponseException) {
                throw (err as? IOException ?: IOException(err?.message ?: "播放接口暂不可用", err))
            }
            if (doorName == "v5-post") {
                v5PostCooldownUntil = clock() + v5PostEmptyCooldownMs
            }
        }
        return null
    }

    private fun videoModel(id: String): JSONObject {
        if (deviceIdentity["device_id"].isNullOrBlank() || deviceIdentity["iid"].isNullOrBlank()) {
            registerDeviceOrThrowRefusal()
        }
        val preferVideoTab = clock() < v5PostCooldownUntil
        trySameIdentityPlayback(id, preferVideoTab)?.let { return it }

        registerDeviceOrThrowRefusal()
        trySameIdentityPlayback(id, preferVideoTab = false)?.let { return it }

        val legacyAttempt = runCatching {
            val signed = buildPlaybackRequest(id, useVideoTab = true, host = "https://api5-normal-sinfonlineb.fqnovel.com")
            executePlaybackCandidate(signed, id)
        }
        legacyAttempt.getOrNull()?.let { return it }
        val legacyError = legacyAttempt.exceptionOrNull()
        System.err.println("ContentRepository.videoModel legacy video_tab fallback failed: ${legacyError?.javaClass?.name}: ${legacyError?.message}")
        throw (legacyError as? IOException ?: IOException(legacyError?.message ?: "播放接口暂不可用", legacyError))
    }

    private fun videoModelOf(data: JSONObject, expectedId: String = ""): JSONObject? {
        val root = data.optJSONObject("data") ?: return null
        model(root.opt("video_model"))?.let { return it }
        val container = root.optJSONObject("video_model_data") ?: root.optJSONObject("1004") ?: root
        if (expectedId.isNotEmpty()) {
            container.optJSONObject(expectedId)?.let { entry ->
                model(entry.opt("video_model"))?.let { return it }
            }
            if (root.has("video_model_data") || root.has("1004")) return null
        }
        val entry = container.keys().asSequence().mapNotNull { container.optJSONObject(it) }.firstOrNull() ?: return null
        return model(entry.opt("video_model"))
    }

    private fun model(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    private fun stripFallbackLockoutParams(url: String): String {
        return url
            .replace(Regex("([?&])force_fids=[^&]*&?"), "$1")
            .replace(Regex("([?&])encode_user_tag=[^&]*&?"), "$1")
            .replace("?&", "?")
            .replace("&&", "&")
            .trimEnd('&', '?')
    }

    internal fun fallbackApiCandidates(fallback: String): List<String> {
        val urls = linkedSetOf<String>()
        val stripped = stripFallbackLockoutParams(fallback)
        val anyCodecRegex = Regex("([?&]codec_type=)[0-9]+\\b")
        val incompatibleCodecRegex = Regex("([?&]codec_type=)(?:4|2)\\b")
        if (stripped != fallback && anyCodecRegex.containsMatchIn(stripped)) {
            urls += anyCodecRegex.replace(stripped, "$10")
            urls += anyCodecRegex.replace(stripped, "$13")
            urls += anyCodecRegex.replace(stripped, "$11")
            urls += stripped
        }
        if (incompatibleCodecRegex.containsMatchIn(fallback)) {
            urls += incompatibleCodecRegex.replace(fallback, "$13")
            urls += incompatibleCodecRegex.replace(fallback, "$11")
            urls += incompatibleCodecRegex.replace(fallback, "$10")
            urls += fallback
        } else {
            urls += fallback
            if (anyCodecRegex.containsMatchIn(fallback)) {
                urls += anyCodecRegex.replace(fallback, "$13")
                urls += anyCodecRegex.replace(fallback, "$11")
                urls += anyCodecRegex.replace(fallback, "$10")
            }
        }
        return urls.toList()
    }

    private fun codecRank(codec: String): Int = when (codec.lowercase()) {
        "h264", "avc", "avc1", "" -> 0
        "hevc", "h265", "hvc1", "hev1", "bytevc1" -> 1
        "bytevc2", "bvc2" -> 2
        else -> 1
    }

    private fun collectStreamUrls(obj: JSONObject, seed: ByteArray? = null): List<String> {
        val rawCandidates = mutableListOf<String>()
        for (key in listOf("main_url", "backup_url", "backup_url_1")) {
            obj.str(key).takeIf { it.isNotEmpty() }?.let { rawCandidates += it }
        }
        obj.optJSONArray("backup_url_list")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { rawCandidates += it }
            }
        }
        val urls = linkedSetOf<String>()
        for (raw in rawCandidates) {
            val cleaned = cleanUrl(raw)
            val resolved = if (seed != null && seed.isNotEmpty()) {
                runCatching { MediaCrypto.decryptUrl(cleaned, seed) }.getOrNull().orEmpty()
            } else {
                cleaned
            }
            if (resolved.startsWith("https://") || resolved.startsWith("http://")) {
                urls += resolved
            }
        }
        return urls.toList()
    }

    private fun parseModelStreams(model: JSONObject, maxQuality: Int): StreamInfo? {
        var hasIncompatible = false
        val rawVideoList = model.opt("video_list")
        val inlineObjects: List<JSONObject> = when (rawVideoList) {
            is JSONArray -> rawVideoList.objects()
            is JSONObject -> rawVideoList.keys().asSequence().mapNotNull { rawVideoList.optJSONObject(it) }.toList()
            else -> emptyList()
        }
        if (inlineObjects.isNotEmpty()) {
            data class PreloadRow(val quality: Int, val codecRank: Int, val urls: List<String>, val spadeA: String, val width: Int = 0, val height: Int = 0, val referer: String = "https://novel.snssdk.com/", val userAgent: String = VendorConstants.VIDEO_UA, val hls: Boolean = false)
            val rows = mutableListOf<PreloadRow>()
            for (v in inlineObjects) {
                val urls = collectStreamUrls(v)
                if (urls.isEmpty()) continue
                val meta = v.optJSONObject("video_meta") ?: v
                val codec = meta.str("codec_type").ifEmpty { v.str("codec_type") }.lowercase()
                if (codec in setOf("bytevc2", "bvc2")) {
                    hasIncompatible = true
                    continue
                }
                val ei = v.optJSONObject("encrypt_info")
                val spadeA = ei?.str("spade_a").orEmpty().ifEmpty { v.str("spade_a") }
                val encryptFlag = ei?.opt("encrypt") ?: v.opt("encrypt")
                val explicitlyUnencrypted = encryptFlag == false || encryptFlag == 0 || encryptFlag == "0" || encryptFlag == "false"
                // PR #92 defense: if inline video_list omits spade_a without explicitly marking encrypt=false, skip to fallback_api
                if (spadeA.isEmpty() && !explicitlyUnencrypted && model.has("fallback_api")) {
                    continue
                }
                val height = meta.optInt("vheight", v.optInt("vheight", 0))
                val width = meta.optInt("vwidth", v.optInt("vwidth", 0))
                val defStr = meta.str("definition")
                    .ifEmpty { meta.str("quality_desc") }
                    .ifEmpty { meta.str("quality") }
                    .ifEmpty { v.str("quality_desc") }
                    .ifEmpty { v.str("definition") }
                val qNum = if (height > 0) height else qualityNumber(defStr)
                rows += PreloadRow(qNum, codecRank(codec), urls, spadeA, width, height)
            }
            if (rows.isNotEmpty()) {
                val sorted = rows.sortedWith(compareByDescending<PreloadRow> { it.quality }.thenBy { it.codecRank })
                val selected = sorted.firstOrNull { it.quality <= maxQuality } ?: sorted.last()
                val key = selected.spadeA.takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey)
                val qualityDesc = if (selected.quality > 0) "${selected.quality}P" + (if (selected.quality > maxQuality) "（兼容资源）" else "") else "自动"
                return StreamInfo(selected.urls.first(), key, qualityDesc, selected.width, selected.height, backupUrls = selected.urls.drop(1))
            }
        }

        val raw = model.opt("fallback_api")
        val fallback = if (raw == null) "" else when (raw) {
            is JSONObject -> raw.str("fallback_api")
            is JSONArray -> raw.optString(0)
            else -> runCatching { JSONObject(raw.toString()).str("fallback_api") }.getOrDefault(raw.toString())
        }
        if (fallback.startsWith("https://")) {
            val expectedVideoId = model.str("video_id")
            val expectedDuration = model.optDouble("video_duration", -1.0)
            for (candidateUrl in fallbackApiCandidates(fallback)) {
                val info = try { JSONObject(text(candidateUrl)).optJSONObject("video_info")?.optJSONObject("data") } catch (_: Exception) { null } ?: continue
                val fallbackVideoId = info.str("video_id")
                if (expectedVideoId.isNotEmpty() && fallbackVideoId.isNotEmpty() && fallbackVideoId != expectedVideoId) continue
                val fallbackDuration = info.optDouble("video_duration", -1.0)
                if (expectedDuration > 0 && fallbackDuration > 0 && kotlin.math.abs(fallbackDuration - expectedDuration) > 1.5) continue
                val videoList = info.optJSONObject("video_list") ?: continue
                val rows = videoList.keys().asSequence().mapNotNull { k -> videoList.optJSONObject(k)?.let { k to it } }.filter {
                    val codec = it.second.str("codec_type").lowercase()
                    if (codec in setOf("bytevc2", "bvc2")) {
                        hasIncompatible = true
                        false
                    } else {
                        it.second.str("main_url").isNotEmpty() || it.second.str("backup_url").isNotEmpty()
                    }
                }.map { (k, o) ->
                    val qNum = qualityNumber(o.str("quality_desc").ifEmpty { o.str("height").ifEmpty { o.str("vheight").ifEmpty { o.str("quality").ifEmpty { k } } } })
                    Triple(qNum, codecRank(o.str("codec_type")), o)
                }.sortedWith(compareByDescending<Triple<Int, Int, JSONObject>> { it.first }.thenBy { it.second }).toList()
                val selected = rows.firstOrNull { it.first <= maxQuality } ?: rows.lastOrNull() ?: continue
                val item = selected.third
                val seed = info.str("key_seed")
                val seedBytes = if (seed.isNotEmpty()) decode64(seed) else null
                val urls = collectStreamUrls(item, seedBytes)
                if (urls.isEmpty()) throw IOException("播放地址无效")
                val key = item.str("spade_a").takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey)
                val quality = if (selected.first > 0) "${selected.first}P" + (if (selected.first > maxQuality) "（兼容资源）" else "") else "自动"
                val width = item.optInt("vwidth", 0)
                val height = item.optInt("vheight", 0)
                return StreamInfo(urls.first(), key, quality, width, height, backupUrls = urls.drop(1))
            }
        }
        if (hasIncompatible) {
            throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }
        return null
    }

    fun stream(id: String, maxQuality: Int = 1080): StreamInfo {
        when (MediaSource.fromSeriesOrEpisodeId(id)) {
            MediaSource.XIFAN -> return xifan.stream(id)
            MediaSource.HEMA -> return hema.stream(id)
            MediaSource.REELSHORT -> return reelshort.stream(id)
            MediaSource.DRAMABOX -> return dramabox.stream(id)
            MediaSource.HONGGUO -> {}
        }
        require(id.matches(Regex("[0-9]{1,30}")))
        val model = try {
            videoModel(id)
        } catch (e: IOException) {
            System.err.println("ContentRepository.stream: videoModel failed for $id: ${e.message}")
            if (e.message?.contains("没有电视可播放的清晰度") == true) throw e
            throw e
        } catch (e: Exception) {
            System.err.println("ContentRepository.stream: videoModel exception for $id: ${e.message}")
            throw IOException(e.message ?: "获取视频播放地址异常", e)
        }
        val stream = parseModelStreams(model, maxQuality)
        if (stream != null) return stream
        throw IOException("未找到可播放的视频流")
    }

    fun danmaku(videoId: String, seriesId: String = ""): List<DanmakuItem> {
        if (!videoId.matches(Regex("[0-9]{1,30}"))) return emptyList()
        val bookId = seriesId.trim().takeIf { it.matches(Regex("[0-9]{1,30}")) } ?: videoId
        return runCatching {
            val rawItems = mutableListOf<DanmakuRaw>()
            var startMs = 0L
            var durationMs = DanmakuRepository.EFFECTIVE_DURATION_MS
            var emptyPages = 0
            val profile = deviceProfile()
            val devId = profile["device_id"].orEmpty()
            val iid = profile["iid"].orEmpty()
            for (pageIdx in 0 until DanmakuRepository.MAX_PAGES) {
                val signed = DanmakuRepository.buildSignedCommentRequest(
                    vid = videoId,
                    bookId = bookId,
                    startMs = startMs,
                    durationMs = durationMs,
                    deviceId = devId,
                    installId = iid,
                    stampMs = clock()
                )
                val rawText = text(signed.url, signed)
                val (pageItems, hasMore, nextOffset) = DanmakuRepository.parsePage(rawText, videoId)
                if (pageItems.isNotEmpty()) {
                    rawItems += pageItems
                    emptyPages = 0
                } else {
                    emptyPages++
                }
                if (rawItems.size >= DanmakuRepository.MAX_ITEMS_PER_EPISODE || !hasMore || emptyPages >= 2) break
                val next = nextOffset?.toLong() ?: break
                if (next <= startMs || next > DanmakuRepository.MAX_OFFSET_MS) break
                startMs = next
                durationMs = minOf(maxOf(durationMs, startMs + DanmakuRepository.EFFECTIVE_DURATION_MS), DanmakuRepository.MAX_DURATION_MS)
            }
            DanmakuRepository.mergeAndSort(rawItems)
        }.getOrDefault(emptyList())
    }
    companion object {
        fun extractRouter(html: String): JSONObject {
            val marker=html.indexOf("_ROUTER_DATA"); if(marker<0) throw IOException("页面没有内容数据")
            val first=html.indexOf('{',marker); if(first<0) throw IOException("页面数据格式错误")
            var depth=0; var quoted=false; var escaped=false
            for(i in first until html.length) {
                val ch=html[i]
                if(quoted) { if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false; continue }
                when(ch) { '"' -> quoted=true; '{','[' -> depth++; '}',']' -> { depth--; if(depth==0) return JSONObject(html.substring(first,i+1)) } }
            }
            throw IOException("页面数据不完整")
        }
        fun qualityNumber(value: String): Int = Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt() ?: mapOf("1920" to 1080,"1280" to 720,"1024" to 576,"854" to 480,"640" to 360)[value] ?: value.toIntOrNull() ?: 0
    }
}

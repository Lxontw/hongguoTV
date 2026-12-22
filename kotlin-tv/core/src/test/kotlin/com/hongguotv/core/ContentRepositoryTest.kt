package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ContentRepositoryTest {
    private fun streamRepository(vararg variants: Triple<Int,String,String>) = repository { request ->
        if(request.url.host=="example.com") {
            val rows=JSONObject()
            variants.forEachIndexed { index,(height,codec,url) -> rows.put("video_$index",JSONObject().put("vheight",height).put("codec_type",codec).put("main_url",url)) }
            JSONObject().put("video_info",JSONObject().put("data",JSONObject().put("video_list",rows))).toString()
        } else """{"data":{"123":{"video_model":{"fallback_api":"https://example.com/stream"}}}}"""
    }

    @Test fun incompatibleByteVc2DoesNotBecomeAudioOnlyPlayback() {
        val repo=streamRepository(Triple(720,"bytevc2","https://example.com/unsupported"),Triple(1080,"bytevc1","https://example.com/hevc"))
        val result=repo.stream("123",720)
        assertEquals("https://example.com/hevc",result.url)
        assertEquals("1080P（兼容资源）",result.quality)
    }

    @Test fun compatibleLowerQualityWinsBeforeHigherResolutionFallback() {
        val repo=streamRepository(Triple(720,"bytevc2","https://example.com/unsupported"),Triple(480,"h264","https://example.com/avc"),Triple(1080,"bytevc1","https://example.com/hevc"))
        assertEquals("480P",repo.stream("123",720).quality)
    }

    @Test fun entirelyIncompatibleSourceFailsBeforeStartingAudio() {
        val repo=streamRepository(Triple(720,"ByteVC2","https://example.com/unsupported"),Triple(480,"bvc2","https://example.com/unsupported2"))
        assertThrows(IOException::class.java) { repo.stream("123",720) }
    }

    @Test fun legacyMissingCodecLabelKeepsQualityLimit() {
        val repo=streamRepository(Triple(720,"","https://example.com/legacy"),Triple(1080,"bytevc1","https://example.com/hevc"))
        assertEquals("720P",repo.stream("123",720).quality)
    }

    @Test fun byteVc2VideoListFallsBackToCodecType3InFallbackApi() {
        val requestedUrls = mutableListOf<String>()
        val repo = repository { request ->
            requestedUrls += request.url.toString()
            if (request.url.host == "example.com") {
                val codecType = request.url.queryParameter("codec_type")
                val rows = JSONObject()
                if (codecType == "3") {
                    rows.put("video_1", JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc720.mp4"))
                } else {
                    rows.put("video_1", JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "bytevc2").put("main_url", "https://example.com/bvc2.mp4"))
                }
                JSONObject().put("video_info", JSONObject().put("data", JSONObject().put("video_list", rows))).toString()
            } else {
                val preloadList = JSONArray().put(
                    JSONObject()
                        .put("main_url", "https://example.com/preload_bvc2.mp4")
                        .put("video_meta", JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "bytevc2").put("definition", "720p"))
                )
                val vm = JSONObject()
                    .put("video_list", preloadList)
                    .put("fallback_api", "https://example.com/video/fplay?Version=2022-01-01&codec_type=4&v_id=123")
                JSONObject().put("data", JSONObject().put("123", JSONObject().put("video_model", vm))).toString()
            }
        }
        val result = repo.stream("123", 720)
        assertEquals("https://example.com/hevc720.mp4", result.url)
        assertEquals("720P", result.quality)
        assertEquals(720, result.width)
        assertEquals(1280, result.height)
        assertTrue(requestedUrls.any { it.contains("codec_type=3") })
    }

    @Test fun inlineVideoListMissingSpadeAFallsBackToFallbackApi() {
        val validSpadeA = "MTIzNDU2Nzg5MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDEyMzQ1Njc4OTA="
        val repo = repository { request ->
            if (request.url.host == "example.com") {
                val rows = JSONObject().put(
                    "video_1",
                    JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "h264").put("main_url", "https://example.com/fallback_h264.mp4").put("encrypt", false)
                )
                JSONObject().put("video_info", JSONObject().put("data", JSONObject().put("video_id", "123").put("video_duration", 60.0).put("video_list", rows))).toString()
            } else {
                val preloadList = JSONArray().put(
                    JSONObject()
                        .put("main_url", "https://example.com/inline_missing_spade.mp4")
                        .put("video_meta", JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "bytevc1").put("definition", "720p"))
                        // No encrypt_info / spade_a and no encrypt=false!
                )
                val vm = JSONObject()
                    .put("video_id", "123")
                    .put("video_duration", 60.0)
                    .put("video_list", preloadList)
                    .put("fallback_api", "https://example.com/video/fplay?v_id=123")
                JSONObject().put("data", JSONObject().put("123", JSONObject().put("video_model", vm))).toString()
            }
        }
        val result = repo.stream("123", 720)
        assertEquals("https://example.com/fallback_h264.mp4", result.url)
    }

    @Test fun sameResolutionPrefersH264OverHevc() {
        val repo = streamRepository(
            Triple(720, "bytevc1", "https://example.com/hevc720.mp4"),
            Triple(720, "h264", "https://example.com/avc720.mp4")
        )
        val result = repo.stream("123", 720)
        assertEquals("https://example.com/avc720.mp4", result.url)
        assertEquals("720P", result.quality)
    }

    @Test fun heicNovelPicCoverUrlIsNormalizedToPublic640Jpeg() {
        val raw = "https:\\u002F\\u002Fp3-novel.fqnovelpic.com\\u002Fnovel-pic\\u002Fabc123def~tplv-resize:300:0.heic?rk3s=123&amp;x-expires=999"
        assertEquals(
            "https://p3-novel.byteimg.com/novel-pic/abc123def~tplv-shrink:640:0.image",
            normalizeCoverUrl(raw)
        )
    }

    @Test fun nonHeicOrExternalCoverUrlRemainsUnchangedAfterClean() {
        val raw = "https:\\/\\/example.com\\/cover.jpg?a=1&amp;b=2"
        assertEquals("https://example.com/cover.jpg?a=1&b=2", normalizeCoverUrl(raw))
        val otherHeic = "https://example.com/novel-pic/abc~123.heic"
        assertEquals(otherHeic, normalizeCoverUrl(otherHeic))
    }

    private fun repository(clock: () -> Long = System::currentTimeMillis, respond: (Request) -> String) = ContentRepository(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(respond(chain.request()).toResponseBody()).build()
        }.build(),clock
    )

    private fun rankPayload(page: Int = 1, totalPages: Int = 2) = JSONObject()
        .put("isSuccess",true)
        .put("rankList",JSONArray().put(JSONObject().put("seriesId","123").put("title","测试漫剧")
            .put("cover","https:\\u002F\\u002Fexample.com\\u002Fcover.jpg")
            .put("episodeCount",12).put("tags",JSONArray().put("玄幻"))))
        .put("pagination",JSONObject().put("pageNum",page).put("totalPages",totalPages))

    private fun script(name: String, args: JSONArray) =
        "<script data-fn-name=\"$name\" data-fn-args=\"${args.toString().replace("&","&amp;").replace("\"","&quot;")}\"></script>"

    private fun currentRank(payload: JSONObject) = script("mergeLoaderData",JSONArray()
        .put("rank_hot-comic-drama/page").put(JSONArray().put(JSONObject().put("key","content")
            .put("routerDataFnName","p").put("routerDataFnArgs",JSONArray().put(payload.toString())))))

    @Test fun comicRankingPreservesSourceRankHeatAndUpdateRatherThanRenumbering() {
        val payload=rankPayload(2,5)
        payload.getJSONArray("rankList").getJSONObject(0).put("rank",23).put("heatText","5746万热度")
        val repo=repository { request ->
            assertEquals("/rank/hot-comic-drama",request.url.encodedPath)
            assertEquals("2",request.url.queryParameter("page"))
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2,"updatedText":"9月22日已更新"}}};</script>"""+currentRank(payload)
        }
        val result=repo.comicRanking(2)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(23,"5746万热度"),result.ranking!!.positions["123"])
        assertEquals(5,result.ranking.totalPages)
        assertEquals("9月22日已更新",result.ranking.updatedText)
        assertTrue(result.hasMore)
        assertFalse(result.items.single().toJson().has("rank"))
    }

    @Test fun missingRankIsNotInventedAndLastPageStops() {
        val result=repository { currentRank(rankPayload(5,5)) }.comicRanking(5)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(null,""),result.ranking!!.positions["123"])
        assertFalse(result.hasMore)
    }

    @Test fun renderedRankingPreservesPageTwoRankAndHeat() {
        val repo=repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2,"updatedText":"今日已更新"}}};</script>
                <article aria-labelledby="rank-title-123"><span class="pc-badge-number-example">21</span>
                <h2 id="rank-title-123">漫剧</h2><p class="pc-metrics-example"><span>5746万热度</span></p></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama">1</a><span aria-current="page">2</span><a href="/rank/hot-comic-drama?page=5">5</a></nav>"""
        }
        val result=repo.comicRanking(2)
        assertNotNull(result.ranking)
        assertEquals(RankPosition(21,"5746万热度"),result.ranking!!.positions["123"])
        assertEquals(5,result.ranking.totalPages)
        assertEquals("今日已更新",result.ranking.updatedText)
    }

    @Test fun rankingRejectsUnexpectedPageInsteadOfShowingWrongRanks() {
        val repo=repository { currentRank(rankPayload(1,5)) }
        assertThrows(IOException::class.java) { repo.comicRanking(2) }
        assertThrows(IllegalArgumentException::class.java) { repo.comicRanking(0) }
    }

    @Test fun renderedLastPageCountsCurrentPageWithoutAnAnchor() {
        val repo=repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":5}}};</script>
                <article aria-labelledby="rank-title-123"><span class="pc-badge-number-example">81</span><h2 id="rank-title-123">漫剧</h2></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama?page=4">4</a><span aria-current="page">5</span></nav>"""
        }
        val result=repo.comicRanking(5)
        assertEquals(5,result.ranking!!.totalPages)
        assertFalse(result.hasMore)
    }

    @Test fun comicHomeUsesDedicatedRankAndRealPagination() {
        val repo=repository { request ->
            assertEquals("/rank/hot-comic-drama",request.url.encodedPath)
            assertEquals("2",request.url.queryParameter("page"))
            currentRank(rankPayload(2,2))
        }
        val page=repo.home(2,ContentType.COMIC)
        assertEquals("测试漫剧",page.items.single().title)
        assertEquals("https://example.com/cover.jpg",page.items.single().cover)
        assertEquals("全 12 集",page.items.single().badge)
        assertFalse(page.hasMore)
    }

    @Test fun legacyRankIsStillSupported() {
        val repo=repository { script("r",JSONArray().put("rank_hot-comic-drama/page").put("content").put(rankPayload())) }
        assertTrue(repo.home(1,ContentType.COMIC).hasMore)
    }

    @Test fun comicHomeDoesNotUseUnrelatedRankData() {
        val repo=repository { script("r",JSONArray().put("rank_hot-real-drama/page").put("content").put(rankPayload())) }
        assertThrows(IOException::class.java) { repo.home(1,ContentType.COMIC) }
    }

    @Test fun rejectedComicRankRemainsAnError() {
        val repo=repository { currentRank(rankPayload().put("isSuccess",false)) }
        assertThrows(IOException::class.java) { repo.home(1,ContentType.COMIC) }
    }

    @Test fun renderedComicRankWorksWhenStreamedPayloadIsMissing() {
        val repo=repository {
            """<script>_ROUTER_DATA={"loaderData":{"rank_hot-comic-drama/page":{"rankKey":"comic","pageNum":2}}};</script>
                <article aria-labelledby="rank-title-123"><a href="/detail?series_id=123"><img src="https://example.com/a.jpg"></a>
                <h2 id="rank-title-123">测试 &amp; 漫剧</h2><p class="pc-description-example">简介</p><p class="pc-metrics-example">123万热度</p></article>
                <nav aria-label="榜单分页"><a href="/rank/hot-comic-drama?page=1">1</a><span aria-current="page">2</span><a href="/rank/hot-comic-drama?page=3">3</a></nav>"""
        }
        val page=repo.home(2,ContentType.COMIC)
        assertEquals("测试 & 漫剧",page.items.single().title)
        assertEquals("https://example.com/a.jpg",page.items.single().cover)
        assertTrue(page.hasMore)
    }

    @Test fun comicSearchCarriesCursorAndKeepsTypesAndQueriesSeparate() {
        val requests=mutableListOf<Request>()
        val repo=repository { request ->
            requests+=request
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(19,"999","修仙")
                .put("search_id","comic-session").put("passback","comic-cursor").put("next_offset",25))).toString()
        }.apply { parallelSearch = false }
        repo.search("修仙",1,ContentType.COMIC)
        repo.search("修仙",2,ContentType.COMIC)
        assertEquals("comic-session",requests[1].url.queryParameter("search_id"))
        assertEquals("comic-cursor",requests[1].url.queryParameter("passback"))
        assertEquals("25",requests[1].url.queryParameter("offset"))
        assertThrows(SearchSessionExpiredException::class.java) { repo.search("重生",2,ContentType.COMIC) }
        assertEquals(2,requests.size)
    }

    @Test fun expiredCursorRequestsFreshSearchInsteadOfDuplicateOffsetPage() {
        var now=0L
        var requests=0
        val repo=repository(clock={ now }) {
            requests++
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(19,"999","修仙")
                .put("search_id","session").put("passback","cursor"))).toString()
        }.apply { parallelSearch = false }
        repo.search("修仙",1,ContentType.COMIC)
        now=300001L
        assertThrows(SearchSessionExpiredException::class.java) { repo.search("修仙",2,ContentType.COMIC) }
        assertEquals(1,requests)
        repo.search("修仙",1,ContentType.COMIC)
        repo.search("修仙",2,ContentType.COMIC)
        assertEquals(3,requests)
    }

    @Test fun shortHomeStillUsesCategoryAndStopsOnLastPage() {
        val repo=repository { request ->
            assertEquals("1",request.url.queryParameter("tab"))
            """<script>_ROUTER_DATA={"loaderData":{"category_$":{"recommendList":[{"series_id":"456","series_name":"测试短剧"}],"pagination":{"totalPages":1}}}};</script>"""
        }
        val result=repo.home(1,ContentType.SHORT)
        assertEquals("456",result.items.single().id)
        assertFalse(result.hasMore)
    }

    private fun searchTab(type: Int,id: String,title: String = "测试剧集") = JSONObject().put("tab_type",type).put("has_more",true)
        .put("data",JSONArray().put(JSONObject().put("video_data",JSONArray().put(JSONObject()
            .put("series_id",id).put("title",title).put("episode_cnt",8)))))

    @Test fun comicSearchRequestsAndSelectsOnlyComicTab() {
        var requests=0
        val repo=repository { request ->
            requests++
            assertEquals("19",request.url.queryParameter("tab_type"))
            assertEquals(if(requests==1) "0" else "20",request.url.queryParameter("offset"))
            assertEquals("修仙",request.url.queryParameter("query"))
            JSONObject().put("code",0).put("search_tabs",JSONArray()
                .put(searchTab(11,"111")).put(searchTab(19,"999","修仙"))).toString()
        }.apply { parallelSearch = false }
        repo.search("修仙",1,ContentType.COMIC)
        assertEquals(listOf("999"),repo.search("修仙",2,ContentType.COMIC).items.map { it.id })
    }

    @Test fun emptyComicSearchFallsBackToShortTabAndWebSearch() {
        val paths = mutableListOf<String>()
        val repo = repository { req ->
            paths += "${req.url.encodedPath}?tab=${req.url.queryParameter("tab_type")}"
            when (req.url.encodedPath) {
                "/reading/bookapi/search/tab/v" -> {
                    if (req.url.queryParameter("tab_type") == "19") {
                        """{"code":0,"search_tabs":[{"tab_type":19,"data":[],"has_more":false}]}"""
                    } else {
                        JSONObject().put("code", 0).put("search_tabs", JSONArray().put(searchTab(11, "777", "遮天"))).toString()
                    }
                }
                else -> """{"searchList":[],"hasMore":false}"""
            }
        }
        val res = repo.search("遮天", 1, ContentType.COMIC)
        assertEquals(listOf("777"), res.items.map { it.id })
        assertTrue(paths.any { it.contains("tab=19") })
        assertTrue(paths.any { it.contains("tab=11") })
    }

    @Test fun missingComicTabFallsBackToShortTabAndWebSearch() {
        val repo = repository { req ->
            when (req.url.encodedPath) {
                "/reading/bookapi/search/tab/v" -> """{"code":0,"search_tabs":[{"tab_type":11,"data":[]}]}"""
                "/api/search/result" -> """{"searchList":[{"name":"遮天","keyword":"888","video_data":{"series_id":"888","series_title":"遮天"}}],"hasMore":false}"""
                else -> "{}"
            }
        }
        val res = repo.search("遮天", 1, ContentType.COMIC)
        assertEquals(listOf("888"), res.items.map { it.id })
    }

    @Test fun shortSearchKeepsWebsiteFallback() {
        val paths=mutableListOf<String>()
        val repo=repository { request ->
            paths+=request.url.encodedPath
            if(paths.size==1) throw IOException("offline")
            """<script>_ROUTER_DATA={"loaderData":{"search_page":{"searchList":[{"series_id":"456","series_name":"短剧"}]}}}};</script>"""
        }.apply { parallelSearch = false }
        assertEquals("456",repo.search("短剧",1,ContentType.SHORT).items.single().id)
        assertEquals(2,paths.size)
    }

    @Test fun traditionalChineseSearchIsConvertedToSimplified() {
        var queryReceived=""
        val repo=repository { request ->
            if (request.url.queryParameter("query") != null && queryReceived.isEmpty()) {
                queryReceived = request.url.queryParameter("query").orEmpty()
            }
            JSONObject().put("code",0).put("search_tabs",JSONArray().put(searchTab(11,"123","战神总裁开局神医"))).toString()
        }
        repo.search("戰神總裁開局神醫",1,ContentType.SHORT)
        assertEquals("战神总裁开局神医",queryReceived)
    }

    @Test fun emptyAppSearchPayloadThrowsIOExceptionNotJSONExceptionAtZero() {
        val repo=repository { "" }
        val problem=assertThrows(IOException::class.java) { repo.search("修仙",1,ContentType.COMIC) }
        assertFalse(problem is org.json.JSONException)
        assertTrue(problem.message!!.isNotBlank())
    }

    @Test fun fallbackApiCandidatesStripsForceFidsAndEncodeUserTagLockoutParams() {
        val repo = ContentRepository()
        val raw = "https://vas-lf-x.snssdk.com/video/fplay/1/abc/v02d0fg10004dblb1ti7dld1u0irj1o0?aid=8662&codec_type=4&device_id=123&encode_user_tag=only_roi_vcube_improve_1&force_fids=NDYzOTsyMmQx&format_type=mp4&ssl=1"
        val candidates = repo.fallbackApiCandidates(raw)
        assertTrue(candidates.isNotEmpty())
        assertEquals(
            "https://vas-lf-x.snssdk.com/video/fplay/1/abc/v02d0fg10004dblb1ti7dld1u0irj1o0?aid=8662&codec_type=0&device_id=123&format_type=mp4&ssl=1",
            candidates[0]
        )
        assertEquals(
            "https://vas-lf-x.snssdk.com/video/fplay/1/abc/v02d0fg10004dblb1ti7dld1u0irj1o0?aid=8662&codec_type=3&device_id=123&format_type=mp4&ssl=1",
            candidates[1]
        )
        assertFalse(candidates[0].contains("force_fids"))
        assertFalse(candidates[0].contains("encode_user_tag"))
    }

    @Test fun primaryVideoTabPlaybackUsesPlayerSignerAndRecoversViaGzippedLegacyMultiVideoModel() {
        val requests = mutableListOf<Request>()
        val repo = repository { request ->
            requests += request
            when (request.url.encodedPath) {
                "/novel/player/multi_video_model/player/v1" -> {
                    assertEquals("POST", request.method)
                    assertEquals("74532", request.url.queryParameter("version_code"))
                    assertEquals("7.4.5.32", request.url.queryParameter("version_name"))
                    assertEquals("74532", request.url.queryParameter("manifest_version_code"))
                    assertEquals("update_64", request.url.queryParameter("channel"))
                    assertEquals("25053RT47C", request.url.queryParameter("device_type"))
                    assertEquals("16", request.url.queryParameter("os_version"))
                    assertTrue(request.url.queryParameter("cdid").orEmpty().isNotBlank())
                    assertNull(request.header("x-gorgon"))
                    assertNull(request.header("x-argus"))
                    assertNull(request.header("x-ladon"))
                    assertTrue(request.header("x-khronos").orEmpty().isNotBlank())
                    assertTrue(request.header("x-helios").orEmpty().isNotBlank())
                    assertTrue(request.header("x-medusa").orEmpty().isNotBlank())
                    assertEquals("gzip", request.header("Content-Encoding"))
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    val rawGzip = buffer.readByteArray()
                    assertEquals(digest("MD5", rawGzip).hex().uppercase(), request.header("x-ss-stub"))
                    val gunzipped = java.util.zip.GZIPInputStream(rawGzip.inputStream()).readBytes().toString(Charsets.UTF_8)
                    val payload = JSONObject(gunzipped)
                    assertEquals("player", payload.getString("dr_scene"))
                    assertEquals(4, payload.getJSONObject("biz_param").getInt("device_level"))
                    assertEquals("7700946421087751193", payload.getJSONObject("mixed_video_id_map").getJSONArray("1004").getString(0))
                    if (request.url.queryParameter("device_id") == "111222333") {
                        ""
                    } else {
                        assertEquals("9007199254740993", request.url.queryParameter("device_id"))
                        JSONObject().put("code", 0).put("data", JSONObject().put(
                            "1004", JSONObject().put(
                                "7700946421087751193", JSONObject().put(
                                    "video_model", JSONObject()
                                        .put("video_id", "vid-770")
                                        .put("video_duration", 60.0)
                                        .put("video_list", JSONObject().put(
                                            "hd", JSONObject()
                                                .put("codec_type", "h264")
                                                .put("vwidth", 1080)
                                                .put("vheight", 1920)
                                                .put("quality_desc", "1080p")
                                                .put("main_url", "https://qznovelvod.com/synthetic-tab.mp4")
                                                .put("encrypt_info", JSONObject().put("encrypt", false))
                                        ))
                                )
                            )
                        )).toString()
                    }
                }
                "/reading/bookapi/video_tab/multi_video_model/v1/" -> ""
                "/service/2/device_register/" -> {
                    JSONObject().put("device_id_str", "9007199254740993").put("install_id_str", "9007199254741993").toString()
                }
                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666")
        val stream = repo.stream("7700946421087751193", 1080)
        assertEquals("https://qznovelvod.com/synthetic-tab.mp4", stream.url)
        assertEquals("1920P（兼容资源）", stream.quality)
        assertEquals(1080, stream.width)
        assertEquals(1920, stream.height)
        assertEquals(
            listOf(
                "/novel/player/multi_video_model/player/v1",
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/service/2/device_register/",
                "/novel/player/multi_video_model/player/v1"
            ),
            requests.map { it.url.encodedPath }
        )
    }

    @Test fun renewalRefusalStopsLegacyRecovery() {
        val requests = mutableListOf<Request>()
        val repo = ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                requests += req
                if (req.url.encodedPath == "/service/2/device_register/") {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(429).message("Too Many Requests").body("".toResponseBody()).build()
                } else {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body("".toResponseBody()).build()
                }
            }.build()
        )
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666")
        assertThrows(IOException::class.java) { repo.stream("7700946421087751193", 1080) }
        assertEquals(
            listOf(
                "/novel/player/multi_video_model/player/v1",
                "/reading/bookapi/video_tab/multi_video_model/v1/",
                "/service/2/device_register/"
            ),
            requests.map { it.url.encodedPath }
        )
    }

    @Test fun v5PostEmptyFallsBackToBodylessV5VideoTabAndCoolsDownFor30Seconds() {
        var now = 1_700_000_000_000L
        var v5PostShouldRecover = false
        val requests = mutableListOf<Request>()
        val modelJson = JSONObject()
            .put("video_id", "vid-770")
            .put("video_duration", 60.0)
            .put(
                "video_list",
                JSONObject().put(
                    "hd",
                    JSONObject()
                        .put("codec_type", "h264")
                        .put("vwidth", 1080)
                        .put("vheight", 1920)
                        .put("quality_desc", "1080p")
                        .put("main_url", "https://qznovelvod.com/video-tab-ok.mp4")
                        .put("encrypt_info", JSONObject().put("encrypt", false))
                )
            )
        val repo = repository({ now }) { request ->
            requests += request
            when (request.url.encodedPath) {
                "/novel/player/multi_video_model/player/v1" -> {
                    if (v5PostShouldRecover) {
                        JSONObject().put(
                            "code",
                            0
                        ).put(
                            "data",
                            JSONObject().put(
                                "1004",
                                JSONObject().put("7700946421087751193", JSONObject().put("video_model", modelJson))
                            )
                        ).toString()
                    } else {
                        ""
                    }
                }
                "/reading/bookapi/video_tab/multi_video_model/v1/" -> {
                    assertEquals("GET", request.method)
                    assertNull(request.body)
                    assertTrue(request.header("x-khronos").orEmpty().isNotBlank())
                    assertTrue(request.header("x-helios").orEmpty().isNotBlank())
                    assertTrue(request.header("x-medusa").orEmpty().isNotBlank())
                    assertNull(request.header("Content-Type"))
                    assertNull(request.header("Content-Encoding"))
                    assertNull(request.header("x-ss-stub"))
                    assertNull(request.header("x-ss-req-ticket"))
                    assertNull(request.header("x-argus"))
                    assertNull(request.header("x-ladon"))
                    assertNull(request.header("x-gorgon"))
                    assertEquals("7700946421087751193", request.url.queryParameter("video_id"))
                    assertEquals("0", request.url.queryParameter("video_id_type"))
                    assertEquals("1", request.url.queryParameter("device_level"))
                    assertEquals("1", request.url.queryParameter("need_all_video_definition"))
                    assertEquals("0", request.url.queryParameter("need_mp4_align"))
                    assertEquals("0", request.url.queryParameter("use_os_player"))
                    assertEquals("1024", request.url.queryParameter("video_platform"))
                    assertEquals("0", request.url.queryParameter("source"))
                    assertEquals("", request.url.queryParameter("from_video_id"))
                    JSONObject().put(
                        "code",
                        0
                    ).put(
                        "data",
                        JSONObject().put(
                            "video_model_data",
                            JSONObject().put(
                                "7700946421087751193",
                                JSONObject().put("video_model", modelJson.toString())
                            )
                        )
                    ).toString()
                }
                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666", "cdid" to "cdid-test-1")

        // 1st call: V5 POST returns empty -> falls back to bodyless V5 video_tab GET (no registration)
        val stream1 = repo.stream("7700946421087751193", 1080)
        assertEquals("https://qznovelvod.com/video-tab-ok.mp4", stream1.url)
        assertEquals(
            listOf("/novel/player/multi_video_model/player/v1", "/reading/bookapi/video_tab/multi_video_model/v1/"),
            requests.map { it.url.encodedPath }
        )

        // 2nd call within 30s cooldown: skips V5 POST and hits video_tab directly in 1 request
        requests.clear()
        now += 10_000L
        val stream2 = repo.stream("7700946421087751193", 1080)
        assertEquals("https://qznovelvod.com/video-tab-ok.mp4", stream2.url)
        assertEquals(listOf("/reading/bookapi/video_tab/multi_video_model/v1/"), requests.map { it.url.encodedPath })

        // 3rd call after 30s cooldown: probes V5 POST again, recovers, and clears cooldown
        requests.clear()
        now += 25_000L
        v5PostShouldRecover = true
        val stream3 = repo.stream("7700946421087751193", 1080)
        assertEquals("https://qznovelvod.com/video-tab-ok.mp4", stream3.url)
        assertEquals(listOf("/novel/player/multi_video_model/player/v1"), requests.map { it.url.encodedPath })
    }

    @Test fun v5BusinessRejectionDoesNotFallbackOrReregister() {
        val requests = mutableListOf<Request>()
        val repo = repository { request ->
            requests += request
            when (request.url.encodedPath) {
                "/novel/player/multi_video_model/player/v1" ->
                    JSONObject().put("code", 110001).put("message", "rejected").toString()
                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666")
        assertThrows(IOException::class.java) { repo.stream("7700946421087751193", 1080) }
        assertEquals(listOf("/novel/player/multi_video_model/player/v1"), requests.map { it.url.encodedPath })
    }

    @Test fun appCategoryCatalogExtractsThemesNewTodayBadgeAndCursor() {
        val requests = mutableListOf<Request>()
        val repo = repository { request ->
            requests += request
            assertEquals("/reading/distribution/category/landpage/v/", request.url.encodedPath)
            assertEquals("73532", request.url.queryParameter("version_code"))
            assertEquals("7.3.5.32", request.url.queryParameter("version_name"))
            if (requests.size == 1) {
                JSONObject().put("code", 0).put("data", JSONObject()
                    .put("has_more", true)
                    .put("next_offset", 20)
                    .put("session_id", "cat-sess-1")
                    .put("selector_rows", JSONArray().put(
                        JSONObject().put("type", "category_dim_theme").put("items", JSONArray()
                            .put(JSONObject().put("selector_item_id", "cate_14000018").put("show_name", "奇幻玄幻"))
                            .put(JSONObject().put("selector_item_id", "invalid_slug").put("show_name", "非法项")))
                    ))
                    .put("video_data", JSONArray().put(
                        JSONObject()
                            .put("series_id", "888")
                            .put("title", "新番漫剧")
                            .put("content_type", 1004)
                            .put("episode_cnt", 36)
                            .put("cover", "https://p3-novel.fqnovelpic.com/novel-pic/xyz~tplv-resize:300:0.heic")
                            .put("tag_info", JSONObject().put("text", "今日上新"))
                            .put("sub_title_list", JSONArray().put(JSONObject().put("content", "玄幻")).put(JSONObject().put("content", "系统")))
                    ))
                ).toString()
            } else {
                JSONObject().put("code", 0).put("data", JSONObject()
                    .put("has_more", false)
                    .put("next_offset", 20)
                    .put("session_id", "cat-sess-1")
                    .put("video_data", JSONArray().put(
                        JSONObject().put("series_id", "889").put("title", "第二页漫剧").put("content_type", 1004).put("episode_cnt", 10)
                    ))
                ).toString()
            }
        }
        val page1 = repo.home(1, ContentType.COMIC, "cate_14000018")
        assertEquals(3, page1.genres.size)
        assertEquals("cate_14000018", page1.genres[2].id)
        assertEquals("奇幻玄幻", page1.genres[2].label)
        val item = page1.items.single()
        assertEquals("888", item.id)
        assertEquals("今日上新 · 全 36 集", item.badge)
        assertEquals("玄幻 · 系统", item.tags)
        assertEquals("https://p3-novel.byteimg.com/novel-pic/xyz~tplv-shrink:640:0.image", item.cover)
        assertTrue(page1.hasMore)

        val page2 = repo.home(2, ContentType.COMIC, "cate_14000018")
        assertEquals("889", page2.items.single().id)
        assertFalse(page2.hasMore)
        assertEquals(3, page2.genres.size)
    }

    @Test fun webSearchParsesJsonApiAndFallsBackToItemKeywordAndName() {
        var capturedHeaders: okhttp3.Headers? = null
        val repo = repository { req ->
            when (req.url.encodedPath) {
                "/api/search/result" -> {
                    capturedHeaders = req.headers
                    assertEquals("8662", req.url.queryParameter("aid"))
                    JSONObject().put("searchList", JSONArray()
                        .put(JSONObject().put("doc_type", 23).put("name", "谁说纨绔不能当状元").put("keyword", "7673067074104593432").put("video_data", JSONObject()))
                        .put(JSONObject().put("doc_type", 23).put("video_data", JSONObject().put("series_id", "123456").put("series_title", "测试好剧").put("episode_cnt", 42)))
                    ).put("hasMore", true).toString()
                }
                else -> """{"code":0,"search_tabs":[{"tab_type":11,"data":[]}]}"""
            }
        }
        val res = repo.webSearch("谁说纨绔不能当状元", 1)
        assertEquals(listOf("7673067074104593432", "123456"), res.items.map { it.id })
        assertEquals("谁说纨绔不能当状元", res.items[0].title)
        assertEquals("全 42 集", res.items[1].badge)
        assertTrue(res.hasMore)
        assertEquals("https://hongguoduanju.com/", capturedHeaders?.get("Referer"))
        assertEquals("zh-CN,zh;q=0.9", capturedHeaders?.get("Accept-Language"))
    }

    @Test fun appSearchEmptyResponseTriggersDeviceRenewalAndRespectsCooldown() {
        var regCalls = 0
        var now = 1000L
        val repo = ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/reading/bookapi/search/tab/v" -> {
                        val did = req.url.queryParameter("device_id")
                        if (did == "999000111222") {
                            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                                .body(JSONObject().put("code", 0).put("search_tabs", JSONArray().put(searchTab(11, "555", "续期成功剧"))).toString().toResponseBody()).build()
                        } else {
                            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("".toResponseBody()).build()
                        }
                    }
                    "/service/2/device_register/" -> {
                        regCalls++
                        if (regCalls == 1) {
                            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(429).message("Too Many").body("".toResponseBody()).build()
                        } else {
                            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                                .body("""{"device_id_str":"999000111222","install_id_str":"999000111333"}""".toResponseBody()).build()
                        }
                    }
                    else -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("""{"searchList":[]}""".toResponseBody()).build()
                }
            }.build(),
            clock = { now }
        )

        // First attempt triggers regCalls=1 (429), entering 10s cooldown
        assertNull(repo.registerDevice())
        assertEquals(1, regCalls)
        // Within cooldown window, registerDevice does not hit network
        now += 3000L
        assertNull(repo.registerDevice())
        assertEquals(1, regCalls)
        // After cooldown expires, search empty response triggers regCalls=2 and retries search
        now += 10000L
        val res = repo.search("续期成功剧", 1, ContentType.SHORT)
        assertEquals(2, regCalls)
        assertEquals(listOf("555"), res.items.map { it.id })
    }

    @Test fun relaxedQueriesNewReleasesAndRelevanceRankingWorkTogether() {
        val queriesSeen = mutableListOf<String>()
        val repo = repository { req ->
            when (req.url.encodedPath) {
                "/reading/bookapi/search/tab/v" -> """{"code":0,"search_tabs":[{"tab_type":11,"data":[]}]}"""
                "/api/search/result" -> {
                    val q = req.url.queryParameter("query").orEmpty()
                    queriesSeen += q
                    when (q) {
                        "言出法随，诸天万界" -> JSONObject().put("searchList", JSONArray()
                            .put(JSONObject().put("video_data", JSONObject().put("series_id", "10").put("series_title", "无关剧集").put("series_intro", "讲述言出法随诸天万界的故事")))
                        ).toString()
                        "言出法随诸天万界" -> JSONObject().put("searchList", JSONArray()
                            .put(JSONObject().put("video_data", JSONObject().put("series_id", "11").put("series_title", "全新言出法随诸天万界前传")))
                        ).toString()
                        "绝世神豪" -> JSONObject().put("searchList", JSONArray()
                            .put(JSONObject().put("video_data", JSONObject().put("series_id", "20").put("series_title", "普通都市").put("series_intro", "绝世神豪传奇")))
                            .put(JSONObject().put("video_data", JSONObject().put("series_id", "21").put("series_title", "全新绝世神豪前传")))
                            .put(JSONObject().put("video_data", JSONObject().put("series_id", "22").put("series_title", "绝世神豪")))
                        ).toString()
                        else -> """{"searchList":[]}"""
                    }
                }
                AppCategoryCatalog.CATEGORY_PATH -> JSONObject().put("code", 0).put("data", JSONObject()
                    .put("has_more", false)
                    .put("video_data", JSONArray().put(JSONObject()
                        .put("series_id", "13").put("title", "言出法随").put("content_type", 1)
                        .put("tag_info", JSONObject().put("text", "今日上新"))
                    ))).toString()
                else -> "{}"
            }
        }
        val res = repo.search("言出法随，诸天万界", 1, ContentType.SHORT)
        assertTrue("言出法随诸天万界" in queriesSeen)
        // Contains match ("11") + new-release reverse-match ("13") before intro match ("10")
        assertEquals(listOf("11", "13", "10"), res.items.map { it.id })

        val exactRes = repo.search("绝世神豪", 1, ContentType.SHORT)
        // Exact match ("22") > contains match ("21") > intro match ("20")
        assertEquals(listOf("22", "21", "20"), exactRes.items.map { it.id })
    }

    @Test fun detailFallsBackToPlayerRouteWhenDetailRouteFails() {
        val paths = mutableListOf<String>()
        val repo = repository { req ->
            paths += req.url.encodedPath
            when (req.url.encodedPath) {
                "/detail" -> throw IOException("detail edge hung")
                "/player/777" -> """<script>_ROUTER_DATA={"loaderData":{"player_(series_id)/page":{"seriesDetail":{"series_id":"777","series_name":"备用详情剧","vid_list":["1001","1002"]}}}};</script>"""
                else -> ""
            }
        }
        val detail = repo.detail("777")
        assertEquals("备用详情剧", detail.series.title)
        assertEquals(listOf("1001", "1002"), detail.episodes)
        assertTrue("/detail" in paths && "/player/777" in paths)
    }

    @Test fun parseModelStreamsExpandsBackupUrlsAndRemoteVideoFailsOver() {
        val repo = repository { req ->
            val model = JSONObject().put("video_list", JSONArray().put(
                JSONObject()
                    .put("main_url", "https://cdn-fail.example/video.mp4")
                    .put("backup_url", "https://cdn-backup1.example/video.mp4")
                    .put("backup_url_list", JSONArray().put("https://cdn-backup2.example/video.mp4"))
                    .put("video_meta", JSONObject().put("vwidth", 720).put("vheight", 1280).put("codec_type", "h264").put("definition", "720p"))
                    .put("encrypt_info", JSONObject().put("encrypt", false))
            ))
            JSONObject().put("code", 0).put("data", JSONObject().put("video_model", model)).toString()
        }
        val stream = repo.stream("123", 1080)
        assertEquals("https://cdn-fail.example/video.mp4", stream.url)
        assertEquals(listOf("https://cdn-backup1.example/video.mp4", "https://cdn-backup2.example/video.mp4"), stream.backupUrls)

        val mp4Stub = be32(16) + "ftypisom0000".toByteArray() + be32(8) + "moov".toByteArray()
        val hostsHit = mutableListOf<String>()
        val failoverHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            hostsHit += req.url.host
            if (req.url.host == "cdn-fail.example") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                    .header("Content-Range", "bytes 0-${mp4Stub.size - 1}/${mp4Stub.size}")
                    .body(mp4Stub.toResponseBody()).build()
            }
        }.build()
        RemoteVideo(failoverHttp, stream).use { rv ->
            rv.prepare()
            assertEquals(mp4Stub.size.toLong(), rv.total)
            assertArrayEquals(mp4Stub, rv.read(0, mp4Stub.size))
        }
        assertEquals(listOf("cdn-fail.example", "cdn-backup1.example"), hostsHit)
    }

    @Test fun mediaUrlGuardBlocksPrivateAndFakeIpAddresses() {
        assertTrue(MediaUrlGuard.isPublicInetAddress(java.net.InetAddress.getByName("8.8.8.8")))
        assertTrue(MediaUrlGuard.isPublicInetAddress(java.net.InetAddress.getByName("2400:3200::1")))
        for (privateIp in listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "100.64.0.1", "169.254.169.254", "198.18.0.1", "::1", "fc00::1")) {
            assertFalse("Expected $privateIp to be blocked", MediaUrlGuard.isPublicInetAddress(java.net.InetAddress.getByName(privateIp)))
        }
        assertTrue(MediaUrlGuard.isFakeIpAddress(java.net.InetAddress.getByName("198.18.0.1")))
        assertTrue(MediaUrlGuard.isFakeIpAddress(java.net.InetAddress.getByName("fc00::1234")))
        assertTrue(MediaUrlGuard.isFakeIpAddress(java.net.InetAddress.getByName("::ffff:198.18.0.1")))
        assertFalse(MediaUrlGuard.isFakeIpAddress(java.net.InetAddress.getByName("fd12:3456::1")))
        assertFalse(MediaUrlGuard.isFakeIpAddress(java.net.InetAddress.getByName("8.8.8.8")))
        assertNotNull(TlsCompat.trustConfig)
        assertEquals(5, TlsCompat.bundledCertificateCount())
    }

    @Test fun detailRecoversFullEpisodesFromDirectoryAndAppVideoDetailWhenWebReturnsObfuscatedPreview() {
        var failDirectory = false
        val repo = repository { req ->
            when (req.url.encodedPath) {
                "/detail" -> """<script>_ROUTER_DATA={"loaderData":{"detail_page":{"seriesDetail":{"series_id":"7710082607840496665","series_name":"测试混淆剧","episode_cnt":5,"accessible_episode_cnt":3,"vid_list":["v1_aaa","v1_bbb","v1_ccc"]}}}};</script>"""
                "/reading/bookapi/directory/all_items/v/" -> {
                    if (failDirectory) {
                        JSONObject().put("code", 100001).put("message", "not available").toString()
                    } else {
                        JSONObject().put("code", 0).put(
                            "data",
                            JSONObject().put(
                                "item_data_list",
                                JSONArray()
                                    .put(JSONObject().put("item_id", "7710082607840496701"))
                                    .put(JSONObject().put("item_id", "7710082607840496702"))
                                    .put(JSONObject().put("item_id", "7710082607840496703"))
                                    .put(JSONObject().put("item_id", "7710082607840496704"))
                                    .put(JSONObject().put("item_id", "7710082607840496705"))
                            )
                        ).toString()
                    }
                }
                "/novel/player/video_detail/v1/" -> {
                    assertEquals("POST", req.method)
                    assertEquals("74532", req.url.queryParameter("manifest_version_code"))
                    JSONObject().put("code", 0).put(
                        "data",
                        JSONObject().put(
                            "video_data",
                            JSONObject()
                                .put("series_id", "7710082607840496665")
                                .put("series_title", "测试混淆剧")
                                .put("episode_cnt", 5)
                                .put(
                                    "video_list",
                                    JSONArray()
                                        .put(JSONObject().put("vid", "7710082607840496802").put("vid_index", 2))
                                        .put(JSONObject().put("vid", "7710082607840496801").put("vid_index", 1))
                                        .put(JSONObject().put("vid", "7710082607840496803").put("vid_index", 3))
                                        .put(JSONObject().put("vid", "7710082607840496804").put("vid_index", 4))
                                        .put(JSONObject().put("vid", "7710082607840496805").put("vid_index", 5))
                                )
                        )
                    ).toString()
                }
                else -> error("Unexpected path: ${req.url.encodedPath}")
            }
        }
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666", "cdid" to "cdid-1")

        // Case 1: directory/all_items succeeds
        val d1 = repo.detail("7710082607840496665")
        assertEquals("测试混淆剧", d1.series.title)
        assertEquals(5, d1.episodes.size)
        assertEquals("7710082607840496701", d1.episodes.first())

        // Case 2: directory/all_items returns non-zero code (Issue #159) -> falls back to POST /novel/player/video_detail/v1/
        failDirectory = true
        val d2 = repo.detail("7710082607840496665")
        assertEquals("测试混淆剧", d2.series.title)
        assertEquals(
            listOf(
                "7710082607840496801",
                "7710082607840496802",
                "7710082607840496803",
                "7710082607840496804",
                "7710082607840496805"
            ),
            d2.episodes
        )
    }

    @Test fun v5VideoTabRetriesBackupHostOnNetworkTimeout() {
        val hostsHit = mutableListOf<String>()
        val modelJson = JSONObject()
            .put("video_id", "vid-1")
            .put("video_duration", 60.0)
            .put(
                "video_list",
                JSONObject().put(
                    "hd",
                    JSONObject()
                        .put("codec_type", "h264")
                        .put("vwidth", 1080)
                        .put("vheight", 1920)
                        .put("quality_desc", "1080p")
                        .put("main_url", "https://qznovelvod.com/hl-backup.mp4")
                        .put("encrypt_info", JSONObject().put("encrypt", false))
                )
            )
        val repo = ContentRepository(
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                hostsHit += "${req.url.host}${req.url.encodedPath}"
                when {
                    req.url.encodedPath == "/novel/player/multi_video_model/player/v1" ->
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("".toResponseBody()).build()
                    req.url.host == "api5-normal-sinfonlineb.fqnovel.com" ->
                        throw java.net.SocketTimeoutException("sinfonlineb timeout")
                    req.url.host == "api5-normal-hl.fqnovel.com" -> {
                        val body = JSONObject().put("code", 0).put(
                            "data",
                            JSONObject().put("video_model_data", JSONObject().put("7700946421087751193", JSONObject().put("video_model", modelJson)))
                        ).toString()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
                    }
                    else -> error("Unexpected request: ${req.url}")
                }
            }.build()
        )
        repo.deviceIdentity = mapOf("device_id" to "111222333", "iid" to "444555666", "cdid" to "cdid-1")
        val stream = repo.stream("7700946421087751193", 1080)
        assertEquals("https://qznovelvod.com/hl-backup.mp4", stream.url)
        assertEquals(
            listOf(
                "api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1",
                "api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/",
                "api5-normal-hl.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/"
            ),
            hostsHit
        )
    }
}

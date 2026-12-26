// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicRankTest {
    @Test
    fun parsesRouterDataEmbeddedContent() {
        val html = """
            <html><head><script>
            window._ROUTER_DATA = {
              "loaderData": {
                "rank_hot-comic-drama/page": {
                  "rankKey": "comic",
                  "pageNum": 1,
                  "updatedText": "12月26日已更新",
                  "content": {
                    "isSuccess": true,
                    "pagination": { "pageNum": 1, "totalPages": 5 },
                    "rankList": [
                      {
                        "id": "7717711678774709310",
                        "seriesId": "7717711678774709310",
                        "rank": 1,
                        "title": "天物觉醒",
                        "cover": "https://p6-novel.byteimg.com/cover.image",
                        "heatText": "8453万热度",
                        "description": "少年觉醒高阶天赋",
                        "tags": ["奇幻", "热血"],
                        "episodeCount": 80
                      },
                      {
                        "id": "7719756167643155480",
                        "seriesId": "7719756167643155480",
                        "rank": 2,
                        "title": "万妖图录传",
                        "cover": "https://p6-novel.byteimg.com/cover2.image",
                        "primaryMetricText": "7120万热度",
                        "description": "妖界风云",
                        "tags": ["玄幻"],
                        "episodeCount": 60
                      }
                    ]
                  }
                }
              }
            };
            </script></head><body></body></html>
        """.trimIndent()

        val result = ComicRank.parse(html, 1)
        assertEquals(2, result.items.size)
        assertTrue(result.hasMore)
        val ranking = result.ranking
        assertNotNull(ranking)
        ranking!!
        assertEquals(5, ranking.totalPages)
        assertEquals("12月26日已更新", ranking.updatedText)
        assertEquals(1, ranking.positions["7717711678774709310"]?.rank)
        assertEquals("8453万热度", ranking.positions["7717711678774709310"]?.heat)
        assertEquals(2, ranking.positions["7719756167643155480"]?.rank)
        assertEquals("7120万热度", ranking.positions["7719756167643155480"]?.heat)
    }

    @Test
    fun parsesHashedCssFallbackCards() {
        val html = """
            <html><body>
            <article class="pc-5Gz9ss" aria-labelledby="rank-title-7717711678774709310">
              <a class="pc-XzzP6b" href="/detail?series_id=7717711678774709310">
                <img src="https://p6-novel.byteimg.com/cover.image" />
                <span class="pc-JWrLXd"><svg></svg><span class="pc-msORRW">1</span></span>
              </a>
              <div class="pc-Dk9-ui">
                <h2 id="rank-title-7717711678774709310">天物觉醒</h2>
                <p class="pc-7bG7M3"><span><svg><use href="#rank-comic-heat"></use></svg>8453万热度</span></p>
                <p class="pc-pGzcqz">奇幻 · 热血</p>
                <p class="pc-SEAg3u">在人人觉醒本命天赋的奇幻世界里，少年踏上征途。</p>
              </div>
            </article>
            <nav aria-label="榜单分页">
              <span aria-current="page">1</span>
              <a href="/rank/hot-comic-drama?page=2">2</a>
            </nav>
            </body></html>
        """.trimIndent()

        val result = ComicRank.parse(html, 1)
        assertEquals(1, result.items.size)
        assertTrue(result.hasMore)
        val pos = result.ranking?.positions?.get("7717711678774709310")
        assertNotNull(pos)
        pos!!
        assertEquals(1, pos.rank)
        assertEquals("8453万热度", pos.heat)
        assertEquals("奇幻 · 热血", result.items.first().tags)
    }

    @Test
    fun parsesRealDramaBoardWithCorrectMetadata() {
        val html = """
            <html><head><script>
            window._ROUTER_DATA = {
              "loaderData": {
                "rank_hot-real-drama/page": {
                  "updatedText": "12月26日已更新",
                  "content": {
                    "isSuccess": true,
                    "pagination": { "pageNum": 1, "totalPages": 5 },
                    "rankList": [
                      {
                        "seriesId": "7710000000000000001",
                        "rank": 1,
                        "title": "不过尔尔",
                        "cover": "https://p6-novel.byteimg.com/real.image",
                        "heatText": "5824万热度",
                        "tags": ["都市", "情感"],
                        "episodeCount": 70
                      }
                    ]
                  }
                }
              }
            };
            </script></head><body></body></html>
        """.trimIndent()

        val result = ComicRank.parse(html, 1, RankBoard.HOT_REAL)
        assertEquals(1, result.items.size)
        assertEquals(false, result.items.first().isAi)
        assertEquals(false, result.items.first().isLandscape)
        assertEquals(1, result.ranking?.positions?.get("7710000000000000001")?.rank)
        assertEquals("5824万热度", result.ranking?.positions?.get("7710000000000000001")?.heat)
    }
}

// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException

enum class RankBoard(
    val slug: String,
    val labelTrad: String,
    val labelSimp: String,
    val isAi: Boolean?,
    val isLandscape: Boolean?,
    val officialNature: DramaNature?
) {
    HOT_DRAMA("hot-drama", "綜合熱播榜", "综合热播榜", null, null, null),
    NEW_DRAMA("new-drama", "新劇榜", "新剧榜", null, null, null),
    HOT_REAL("hot-real-drama", "真人熱播榜", "真人热播榜", false, false, DramaNature.REAL),
    HOT_COMIC("hot-comic-drama", "漫劇熱播榜", "漫剧热播榜", true, true, DramaNature.COMIC),
    HOT_AI("hot-ai-drama", "AI 熱播榜", "AI 热播榜", true, null, DramaNature.AI),
    NEW_COMIC("new-comic-drama", "新漫劇榜", "新漫剧榜", true, true, DramaNature.COMIC),
    HOT_SEARCH_COMIC("hot-search-comic-drama", "漫劇熱搜榜", "漫剧热搜榜", true, true, DramaNature.COMIC);

    val path: String get() = "/rank/$slug"
    val routeKey: String get() = "rank_$slug/page"
}

/** Read the website's serialized data only; never execute its scripts. */
internal object ComicRank {
    fun parse(html: String, page: Int, board: RankBoard = RankBoard.HOT_COMIC): CatalogPage {
        try {
            val routerRank = runCatching {
                ContentRepository.extractRouter(html)
                    .optJSONObject("loaderData")
                    ?.optJSONObject(board.routeKey)
            }.getOrNull()
            val updatedText = routerRank?.str("updatedText").orEmpty()

            // Current official site embeds the resolved payload directly inside _ROUTER_DATA.
            routerRank?.optJSONObject("content")?.let { content ->
                if (content.has("rankList") || content.has("isSuccess")) {
                    return parsePayload(content, page, updatedText, board)
                }
            }

            val document = Jsoup.parse(html)
            for (tag in document.select("script[data-fn-name][data-fn-args]")) {
                val name = tag.attr("data-fn-name")
                if (name != "r" && name != "mergeLoaderData") continue
                val args = JSONArray(tag.attr("data-fn-args"))
                if (args.optString(0) != board.routeKey) continue
                val raw = if (name == "r" && args.optString(1) == "content") args.opt(2) else if (name == "mergeLoaderData") {
                    args.optJSONArray(1)?.objects()?.firstOrNull { it.str("key") == "content" && it.str("routerDataFnName") == "p" }
                        ?.optJSONArray("routerDataFnArgs")?.opt(0)
                } else null
                val payload = when (raw) { is JSONObject -> raw; is String -> JSONObject(raw); else -> continue }
                return parsePayload(payload, page, updatedText, board)
            }
            return renderedPage(document, routerRank, page, board)
        } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("${board.labelSimp}格式已变化", e) }
    }

    private fun parsePayload(payload: JSONObject, page: Int, updatedText: String, board: RankBoard): CatalogPage {
        if (!payload.optBoolean("isSuccess")) throw IOException("${board.labelSimp}暂不可用")
        val rows = payload.optJSONArray("rankList") ?: throw IOException("${board.labelSimp}格式已变化")
        val pagination = payload.optJSONObject("pagination") ?: throw IOException("榜单分页信息缺失")
        val totalPages = pagination.optInt("totalPages", 0)
        if (totalPages < 1 || pagination.optInt("pageNum", page) != page) throw IOException("榜单分页信息异常")
        val positions = linkedMapOf<String, RankPosition>()
        val items = rows.objects().map { row ->
            val count = row.optInt("episodeCount", row.optJSONArray("episodeVids")?.length() ?: 0)
            val tags = row.optJSONArray("tags") ?: JSONArray()
            val id = row.str("seriesId").ifEmpty { row.str("id") }
            val heat = row.str("heatText").ifBlank { row.str("primaryMetricText") }
            if (id !in positions) positions[id] = RankPosition(row.optInt("rank").takeIf { it > 0 }, heat)
            Series(
                id,
                row.str("title"),
                normalizeCoverUrl(row.str("cover")),
                row.str("description"),
                if (count > 0) "全 $count 集" else heat,
                (0 until minOf(tags.length(), 5)).joinToString(" · ") { tags.optString(it) },
                isAi = board.isAi,
                isLandscape = board.isLandscape
            ).also { series ->
                SeriesMediaTrait.recordSeriesMetadata(series)
                board.officialNature?.let { SeriesMediaTrait.recordNature(series.id, it) }
            }
        }.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }.distinctBy { it.id }
        return CatalogPage(
            items,
            items.isNotEmpty() && page < minOf(totalPages, 100),
            ComicRanking(positions.filterKeys { id -> items.any { it.id == id } }, minOf(totalPages, 100), updatedText)
        )
    }

    private fun renderedPage(document: Document, route: JSONObject?, page: Int, board: RankBoard): CatalogPage {
        // Fallback when serialized JSON is unresolved; support both semantic and hashed CSS class names.
        if (route != null && route.optInt("pageNum", page) != page) throw IOException("榜单分页信息异常")
        val positions = linkedMapOf<String, RankPosition>()
        val items = document.select("article[aria-labelledby^=rank-title-]").mapNotNull { article ->
            val heading = article.attr("aria-labelledby")
            val id = heading.removePrefix("rank-title-")
            val title = article.getElementById(heading)?.text().orEmpty()
            if (!id.matches(Regex("[0-9]{1,30}")) || title.isBlank()) return@mapNotNull null

            val rankNumber = article.selectFirst("[class*=badge-number-]")?.text()?.toIntOrNull()?.takeIf { it > 0 }
                ?: article.selectFirst("a[href*=/detail] > span span")?.text()?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                ?: article.selectFirst("a[href*=/detail] span")?.text()?.trim()?.toIntOrNull()?.takeIf { it > 0 }

            val heatText = article.selectFirst("p[class*=metrics-]")?.text()?.trim().orEmpty()
                .ifBlank {
                    article.selectFirst("use[href*=heat]")?.closest("p")?.text()?.trim().orEmpty()
                }
                .ifBlank {
                    article.select("p").firstOrNull { it.text().contains("热度") || it.text().contains("熱度") }?.text()?.trim().orEmpty()
                }

            val description = article.selectFirst("p[class*=description-]")?.text()?.trim().orEmpty()
                .ifBlank {
                    article.select("p").firstOrNull { p ->
                        val t = p.text().trim()
                        t.length >= 20 && !t.contains("热度") && !t.contains("熱度")
                    }?.text()?.trim().orEmpty()
                }

            val tagsText = article.select("p[class*=categories-] > span").take(5).joinToString(" · ") { it.text() }
                .ifBlank {
                    article.select("p").firstOrNull { p ->
                        val t = p.text().trim()
                        t.contains(" · ") && t.length < 40 && !t.contains("热度") && !t.contains("熱度")
                    }?.text()?.trim().orEmpty()
                }

            if (id !in positions) positions[id] = RankPosition(rankNumber, heatText)
            Series(
                id,
                title,
                normalizeCoverUrl(article.selectFirst("img[src]")?.attr("src").orEmpty()),
                description,
                heatText,
                tagsText,
                isAi = board.isAi,
                isLandscape = board.isLandscape
            ).also { series ->
                SeriesMediaTrait.recordSeriesMetadata(series)
                board.officialNature?.let { SeriesMediaTrait.recordNature(series.id, it) }
            }
        }.distinctBy { it.id }
        if (items.isEmpty()) throw IOException("页面没有榜单数据")
        val paging = document.selectFirst("nav[aria-label=榜单分页]") ?: throw IOException("榜单分页信息缺失")
        if (paging.selectFirst("[aria-current=page]")?.text()?.toIntOrNull() != page) throw IOException("榜单分页信息异常")
        val lastPage = maxOf(page, paging.select("a[href]").mapNotNull { it.attr("href").substringAfter("?page=", "").substringBefore('&').toIntOrNull() }.maxOrNull() ?: page)
        return CatalogPage(items, page < minOf(lastPage, 100), ComicRanking(positions, minOf(lastPage, 100), route?.str("updatedText").orEmpty()))
    }
}

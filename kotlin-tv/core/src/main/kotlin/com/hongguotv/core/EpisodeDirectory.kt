// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Resolves full ordered numeric episode lists when website pages return
 * truncated or obfuscated preview IDs (e.g. "v1_...").
 */
internal object EpisodeDirectory {
    private val numericId = Regex("[0-9]{1,30}")
    // Quote large bare integers for vid / series_id before JSONObject parsing as extra safety
    private val largeIntegerField = Regex("""("(?:vid|series_id|item_id)"\s*:\s*)([0-9]{15,30})\b""")

    fun expectedCount(detail: JSONObject): Int = maxOf(
        0,
        detail.optInt("episode_cnt", 0),
        detail.optInt("episode_total_cnt", 0),
        detail.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0
    )

    fun fromWeb(detail: JSONObject): List<String>? {
        val raw = detail.optJSONArray("vid_list") ?: return null
        val ids = (0 until raw.length()).map { raw.optString(it).trim() }
        return ids.takeIf { valid(it, expectedCount(detail)) }
    }

    fun parseDirectoryAllItems(body: String, expectedCount: Int): List<String> {
        val safeBody = largeIntegerField.replace(body, """$1"$2"""")
        val root = try {
            JSONObject(safeBody)
        } catch (_: Exception) {
            throw IOException("完整分集响应格式异常")
        }
        val success = when {
            root.has("code") -> root.optInt("code", -1) == 0
            root.has("Code") -> root.optInt("Code", -1) == 0
            else -> root.optString("message").equals("SUCCESS", ignoreCase = true)
        }
        if (!success) throw IOException("完整分集接口暂不可用")
        val rows = root.optJSONObject("data")?.optJSONArray("item_data_list") ?: JSONArray()
        val ids = (0 until rows.length()).map { rows.optJSONObject(it)?.str("item_id").orEmpty() }
        if (!valid(ids, expectedCount)) throw IOException("完整分集数据缺失或异常")
        return ids
    }

    fun parseAppVideoDetail(body: String, expectedSeriesId: String, expectedCount: Int = 0): Detail {
        if (body.isBlank()) throw IOException("详情接口返回空响应")
        val safeBody = largeIntegerField.replace(body, """$1"$2"""")
        val root = try {
            JSONObject(safeBody)
        } catch (_: Exception) {
            throw IOException("详情响应格式异常")
        }
        val code = root.optInt("code", root.optInt("Code", -1))
        if (code != 0) throw IOException("详情接口暂不可用（$code）")
        val vd = root.optJSONObject("data")?.optJSONObject("video_data")
            ?: throw IOException("详情数据缺失")
        val actualSeriesId = vd.str("series_id")
        if (actualSeriesId.isNotEmpty() && actualSeriesId != expectedSeriesId) {
            throw IOException("详情剧集编号不匹配")
        }
        val list = vd.optJSONArray("video_list") ?: throw IOException("详情分集列表为空")
        val indexed = mutableListOf<Pair<Int, String>>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val itemSeries = item.str("series_id")
            if (itemSeries.isNotEmpty() && itemSeries != expectedSeriesId) {
                throw IOException("详情分集归属异常")
            }
            val vid = item.str("vid")
            if (!vid.matches(numericId)) throw IOException("详情分集编号异常")
            val idx = item.optInt("vid_index", i + 1).let { if (it > 0) it else i + 1 }
            indexed += idx to vid
        }
        val episodes = indexed.sortedBy { it.first }.map { it.second }
        val minCount = maxOf(expectedCount, vd.optInt("episode_cnt", 0))
        if (!valid(episodes, minCount)) throw IOException("详情分集列表不完整")

        val title = vd.str("series_title").ifEmpty { vd.str("series_name") }.ifEmpty { "未命名短剧" }
        val cover = normalizeCoverUrl(vd.str("series_cover").ifEmpty { vd.str("cover_url") })
        val intro = vd.str("series_intro").ifEmpty { vd.str("video_desc") }
        val totalCnt = vd.optInt("episode_cnt", episodes.size).coerceAtLeast(episodes.size)
        val vertical = if (vd.has("vertical")) vd.optBoolean("vertical") else null
        val isLandscape = if (vertical != null) !vertical else null
        val aiUsage = vd.optInt("ai_usage_type", 0)
        val isAi = if (aiUsage > 0) true else null
        val series = Series(
            id = expectedSeriesId,
            title = title,
            cover = cover,
            description = intro,
            badge = "全 $totalCnt 集",
            tags = vd.str("sub_title"),
            isAi = isAi,
            isLandscape = isLandscape
        ).also(SeriesMediaTrait::recordSeriesMetadata)
        return Detail(series, episodes)
    }

    private fun valid(ids: List<String>, expectedCount: Int): Boolean =
        ids.isNotEmpty() &&
            ids.size >= expectedCount &&
            ids.all { it.matches(numericId) } &&
            ids.distinct().size == ids.size
}

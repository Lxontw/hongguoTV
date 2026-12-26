// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.URI

/**
 * 智慧自檢與修復引擎（參考桌面版 AI 自檢修復流程，針對 Android TV 簡化為免設定、可一鍵執行的多輪探測）。
 */
object PlaybackDoctor {
    enum class Status { OK, WARN, FAIL }

    enum class RepairAction(val labelTrad: String, val labelSimp: String) {
        CLEAR_CACHES("清除目錄與排行榜快取", "清除目录与排行榜缓存"),
        REREGISTER_DEVICE("重新註冊裝置身份", "重新注册设备身份"),
        REFRESH_RANKING("強制重新抓取排行榜", "强制重新抓取排行榜"),
        ENABLE_IPV4_ONLY("切換為僅 IPv4 出口", "切换为仅 IPv4 出口")
    }

    data class CheckStep(
        val id: String,
        val titleTrad: String,
        val titleSimp: String,
        val status: Status,
        val detailTrad: String,
        val detailSimp: String,
        val durationMs: Long,
        val suggestedAction: RepairAction? = null
    )

    data class DoctorReport(
        val steps: List<CheckStep>,
        val overallStatus: Status,
        val suggestedActions: List<RepairAction>,
        val sanitizedText: String
    )

    data class Probes(
        val deviceRegistered: () -> Boolean,
        val checkRanking: () -> CatalogPage,
        val checkCategory: () -> CatalogPage,
        val ipv4Only: Boolean,
        val mediaSourceLabel: String,
        val appVersion: String,
        val clock: () -> Long = { System.currentTimeMillis() }
    )

    fun run(probes: Probes, onStep: (CheckStep) -> Unit = {}): DoctorReport {
        val steps = mutableListOf<CheckStep>()
        val actions = linkedSetOf<RepairAction>()

        fun record(
            id: String,
            titleTrad: String,
            titleSimp: String,
            block: () -> Triple<Status, Pair<String, String>, RepairAction?>
        ) {
            val start = probes.clock()
            val (status, details, action) = try {
                block()
            } catch (e: Throwable) {
                val msg = sanitizeError(e.message)
                Triple(Status.FAIL, ("檢查失敗：$msg" to "检查失败：$msg"), RepairAction.CLEAR_CACHES)
            }
            val elapsed = (probes.clock() - start).coerceAtLeast(0L)
            val step = CheckStep(id, titleTrad, titleSimp, status, details.first, details.second, elapsed, action)
            steps += step
            if (action != null && status != Status.OK) actions += action
            onStep(step)
        }

        // 第 1 輪：裝置註冊狀態
        record("device", "裝置身份註冊", "设备身份注册") {
            val registered = probes.deviceRegistered()
            if (registered) {
                Triple(
                    Status.OK,
                    "已取得有效裝置身份" to "已取得有效设备身份",
                    null
                )
            } else {
                Triple(
                    Status.WARN,
                    "尚未註冊裝置身份，部分 App 線路可能受限" to "尚未注册设备身份，部分 App 线路可能受限",
                    RepairAction.REREGISTER_DEVICE
                )
            }
        }

        // 第 2 輪：漫劇排行榜與名次/熱度解析驗證
        record("ranking", "排行榜與熱度解析", "排行榜与热度解析") {
            val page = probes.checkRanking()
            val positions = page.ranking?.positions.orEmpty()
            val total = page.items.size
            val withRank = page.items.count { positions[it.id]?.rank != null }
            val withHeat = page.items.count { !positions[it.id]?.heat.isNullOrBlank() }
            when {
                total == 0 -> Triple(
                    Status.FAIL,
                    "排行榜未回傳任何劇集" to "排行榜未返回任何剧集",
                    RepairAction.REFRESH_RANKING
                )
                withRank < total || withHeat < total -> Triple(
                    Status.WARN,
                    "共 $total 部（名次 $withRank / 熱度 $withHeat），建議清除快取後重試" to "共 $total 部（名次 $withRank / 热度 $withHeat），建议清除缓存后重试",
                    RepairAction.CLEAR_CACHES
                )
                else -> Triple(
                    Status.OK,
                    "正常：共 $total 部，名次與熱度皆完整" to "正常：共 $total 部，名次与热度均完整",
                    null
                )
            }
        }

        // 第 3 輪：App 分類主備線路連通性
        record("category", "App 主備線路", "App 主备线路") {
            val page = probes.checkCategory()
            if (page.items.isNotEmpty()) {
                Triple(
                    Status.OK,
                    "正常：已取得 ${page.items.size} 部內容" to "正常：已获取 ${page.items.size} 部内容",
                    null
                )
            } else {
                Triple(
                    Status.FAIL,
                    "分類介面回傳空內容" to "分类接口返回空内容",
                    if (probes.ipv4Only) RepairAction.CLEAR_CACHES else RepairAction.ENABLE_IPV4_ONLY
                )
            }
        }

        // 第 4 輪：網路出口與片源狀態
        val netAction = if (!probes.ipv4Only && steps.any { it.status == Status.FAIL }) {
            RepairAction.ENABLE_IPV4_ONLY
        } else {
            null
        }
        val netStatus = if (netAction != null) Status.WARN else Status.OK
        val netDetailTrad = if (probes.ipv4Only) {
            "目前片源：${probes.mediaSourceLabel} · 網路出口：僅 IPv4"
        } else if (netAction != null) {
            "目前片源：${probes.mediaSourceLabel} · 偵測到連線失敗，可嘗試切換僅 IPv4"
        } else {
            "目前片源：${probes.mediaSourceLabel} · 網路出口：自動"
        }
        val netDetailSimp = if (probes.ipv4Only) {
            "当前片源：${probes.mediaSourceLabel} · 网络出口：仅 IPv4"
        } else if (netAction != null) {
            "当前片源：${probes.mediaSourceLabel} · 检测到连接失败，可尝试切换仅 IPv4"
        } else {
            "当前片源：${probes.mediaSourceLabel} · 网络出口：自动"
        }
        val netStep = CheckStep("network", "片源與網路出口", "片源与网络出口", netStatus, netDetailTrad, netDetailSimp, 0L, netAction)
        steps += netStep
        if (netAction != null) actions += netAction
        onStep(netStep)

        val overall = when {
            steps.any { it.status == Status.FAIL } -> Status.FAIL
            steps.any { it.status == Status.WARN } -> Status.WARN
            else -> Status.OK
        }

        val sanitized = buildSanitizedReport(probes.appVersion, probes.mediaSourceLabel, probes.ipv4Only, steps)
        return DoctorReport(steps, overall, actions.toList(), sanitized)
    }

    fun buildSanitizedReport(
        appVersion: String,
        mediaSourceLabel: String,
        ipv4Only: Boolean,
        steps: List<CheckStep>
    ): String = buildString {
        appendLine("HongguoTV 自檢報告 v$appVersion")
        appendLine("片源：$mediaSourceLabel | 出口：${if (ipv4Only) "僅 IPv4" else "自動"}")
        steps.forEach { s ->
            appendLine("[${s.status.name}] ${s.titleTrad} (${s.durationMs}ms)：${s.detailTrad}")
        }
    }.trim()

    /**
     * 去除可能出現在錯誤訊息中的敏感欄位（Cookie、Token、Device ID、查詢參數等）。
     */
    fun sanitizeError(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "未知錯誤"
        return text
            .replace(Regex("(?i)(token|cookie|authorization|apikey|api_key|device_id|install_id|cdid)=([^&\\s]+)"), "$1=***")
            .replace(Regex("\\b\\d{14,}\\b"), "[ID]")
            .take(160)
    }

    /**
     * 驗證可選外部 AI 端點：僅允許 HTTPS 或本機迴環 HTTP（避免明文外洩與私網 SSRF）。
     */
    fun isSafeEndpoint(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        val host = parsed.host?.lowercase() ?: return false
        if (scheme == "https") return host.isNotBlank() && !isPrivateNonLoopback(host)
        if (scheme == "http") return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        return false
    }

    private fun isPrivateNonLoopback(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]") return false
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 10 || a == 127 || (a == 169 && b == 254) || (a == 192 && b == 168) || (a == 172 && b in 16..31)) {
                return true
            }
        }
        return false
    }
}

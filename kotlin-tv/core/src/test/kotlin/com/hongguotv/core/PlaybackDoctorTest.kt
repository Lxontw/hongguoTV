// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDoctorTest {
    private val sampleSeries = Series("1234567890", "測試劇", "", "", "全 10 集", "奇幻")

    @Test
    fun reportsOkWhenAllProbesHealthy() {
        val page = CatalogPage(
            listOf(sampleSeries),
            true,
            ComicRanking(mapOf(sampleSeries.id to RankPosition(1, "500万热度")), 5, "今日更新")
        )
        val report = PlaybackDoctor.run(
            PlaybackDoctor.Probes(
                deviceRegistered = { true },
                checkRanking = { page },
                checkCategory = { page },
                ipv4Only = false,
                mediaSourceLabel = "紅果",
                appVersion = "0.9.18"
            )
        )
        assertEquals(PlaybackDoctor.Status.OK, report.overallStatus)
        assertTrue(report.suggestedActions.isEmpty())
        assertTrue(report.sanitizedText.contains("v0.9.18"))
    }

    @Test
    fun suggestsRepairActionsWhenRankingMissingRankOrDeviceUnregistered() {
        val brokenRanking = CatalogPage(
            listOf(sampleSeries),
            false,
            ComicRanking(mapOf(sampleSeries.id to RankPosition(null, "")), 1, "")
        )
        val report = PlaybackDoctor.run(
            PlaybackDoctor.Probes(
                deviceRegistered = { false },
                checkRanking = { brokenRanking },
                checkCategory = { CatalogPage(emptyList(), false) },
                ipv4Only = false,
                mediaSourceLabel = "紅果",
                appVersion = "0.9.18"
            )
        )
        assertEquals(PlaybackDoctor.Status.FAIL, report.overallStatus)
        assertTrue(PlaybackDoctor.RepairAction.REREGISTER_DEVICE in report.suggestedActions)
        assertTrue(PlaybackDoctor.RepairAction.CLEAR_CACHES in report.suggestedActions)
        assertTrue(PlaybackDoctor.RepairAction.ENABLE_IPV4_ONLY in report.suggestedActions)
    }

    @Test
    fun sanitizesSensitiveFieldsAndValidatesEndpoints() {
        val cleaned = PlaybackDoctor.sanitizeError("HTTP 403 token=secret123 device_id=987654321012345")
        assertFalse(cleaned.contains("secret123"))
        assertTrue(cleaned.contains("token=***"))
        assertTrue(cleaned.contains("device_id=***"))

        assertTrue(PlaybackDoctor.isSafeEndpoint("https://api.deepseek.com/v1/chat/completions"))
        assertTrue(PlaybackDoctor.isSafeEndpoint("http://127.0.0.1:11434/v1/chat/completions"))
        assertFalse(PlaybackDoctor.isSafeEndpoint("http://example.com/v1/chat/completions"))
        assertFalse(PlaybackDoctor.isSafeEndpoint("https://192.168.1.1/api"))
    }
}

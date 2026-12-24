package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzySearchTest {
    @Test
    fun relaxedQueriesKeepCorrectTrailingTokensWhenFirstWordHasTypo() {
        val repo = ContentRepository()
        val relaxed = repo.relaxedSearchQueries("合离 女儿 魔域")
        assertTrue("Expected 女儿魔域 or 女儿/魔域 in $relaxed", relaxed.any { it.contains("女儿") } && relaxed.any { it.contains("魔域") })
    }

    @Test
    fun ranksFuzzyMultiTokenAndTypoMatchAtTop() {
        val repo = ContentRepository()
        val target = Series("1", "和离后我带女儿横扫魔域第三季完结篇")
        val partial = Series("2", "霸道总裁的女儿")
        val noise = Series("3", "都市战神归来")

        val ranked = repo.rankSearchResults(listOf(noise, partial, target), "合离 女儿 魔域")
        assertEquals("1", ranked.first().id)

        val local = repo.fuzzyMatchLocal("合離 女兒 魔域", listOf(noise, partial, target))
        assertEquals("1", local.first().id)
    }

    @Test
    fun matchesAllTokensRegardlessOfOrder() {
        val repo = ContentRepository()
        val target = Series("1", "和离后我带女儿横扫魔域第三季完结篇")
        val other = Series("2", "魔法学院的女儿")
        val ranked = repo.rankSearchResults(listOf(other, target), "魔域 女儿 和离")
        assertEquals("1", ranked.first().id)
    }
}

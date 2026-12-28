package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinovelibRecentPagesTest {
    @Test
    fun `entries expire thirty seconds after parsing finishes regardless of reads`() = runBlocking {
        var now = 0L
        val cache = LinovelibRecentPages<String> { now }
        assertEquals("parsed page", cache.load("url") {
            now = 10_000L
            "parsed page"
        })

        now = 39_999L
        assertEquals("parsed page", cache.load("url") { error("Recent page must be reused") })
        now = 40_000L
        assertEquals("refreshed page", cache.load("url") { "refreshed page" })
    }

    @Test
    fun `explore entries expire after five minutes without extending on reads`() = runBlocking {
        var now = 0L
        val cache = LinovelibRecentPages<String>(LinovelibDataSourceConfiguration.exploreTabCacheMillis) { now }
        assertEquals("parsed ranking", cache.load("top") { "parsed ranking" })

        now = 299_999L
        assertEquals("parsed ranking", cache.load("top") { error("Recent ranking must be reused") })
        now = 300_000L
        assertEquals("refreshed ranking", cache.load("top") { "refreshed ranking" })
    }

    @Test
    fun `retains only eight completed pages`() {
        val cache = LinovelibRecentPages<Int> { 0L }
        repeat(9) { cache.remember("url $it", it) }

        assertNull(cache.get("url 0"))
        (1..8).forEach { assertEquals(it, cache.get("url $it")) }
    }

    @Test
    fun `taking a snapshot consumes it and honors expiration`() {
        var now = 0L
        val cache = LinovelibRecentPages<String> { now }
        cache.remember("recent", "parsed page")
        cache.remember("expires", "old page")

        now = 29_999L
        assertEquals("parsed page", cache.take("recent"))
        assertNull(cache.take("recent"))

        now = 30_000L
        assertNull(cache.take("expires"))
    }

    @Test
    fun `load with allowCached false bypasses cache and updates it on success`() = runBlocking {
        var now = 0L
        val cache = LinovelibRecentPages<String>(LinovelibDataSourceConfiguration.exploreTabCacheMillis) { now }
        assertEquals("v1", cache.load("top") { "v1" })

        now = 10_000L
        assertEquals("v1", cache.load("top", allowCached = true) { error("Cached entry must be reused") })
        assertEquals("v2", cache.load("top", allowCached = false) { "v2" })
        assertEquals("v2", cache.load("top", allowCached = true) { error("Updated entry must be reused") })

        assertNull(cache.load("top", allowCached = false) { null })
        assertEquals("v2", cache.load("top", allowCached = true) { error("Null refresh must not erase entry") })
    }
}

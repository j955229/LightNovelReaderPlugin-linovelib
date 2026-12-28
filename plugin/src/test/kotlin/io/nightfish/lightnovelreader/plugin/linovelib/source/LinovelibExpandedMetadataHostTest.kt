package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinovelibExpandedMetadataHostTest {
    @Test
    fun expandedPagesDeduplicateResultsAndAdvancePastAllDuplicatePages() = runBlocking {
        withTimeout(5_000) {
            val metadata = LinovelibMetadataStore()
            val requested = mutableListOf<String>()
            val first = CompletableDeferred<Unit>()
            val page = LinovelibLinkedExpandedPageDataSource(
                "Books", "${LinovelibUrls.HOST}/wenku/lastupdate_0_0_0_0_0_0_0_1_0.html",
                loadPage = testListPageLoader { url ->
                    requested += url
                    val (id, title) = when {
                        url.endsWith("_2_0.html") -> "1" to "Updated duplicate"
                        url.endsWith("_3_0.html") -> "2" to "Second"
                        else -> "1" to "First"
                    }
                    """<a class="book-layout" href="/novel/$id.html"><span class="book-title">$title</span></a><div id="pagelink"><a class="last">3</a></div>"""
                }, metadata = metadata
            )
            val cards = mutableListOf<Pair<String, String>>()
            val collector = launch {
                page.getResultFlow().collect {
                    if (it is SearchResult.MultipleBook) {
                        cards += it.bookInformation.id to it.bookInformation.title
                        first.complete(Unit)
                    }
                }
            }
            first.await()
            page.loadMore()
            collector.join()
            assertEquals(listOf("1" to "First", "2" to "Second"), cards)
            assertEquals(3, requested.size)
            assertNull(metadata.bookInformation("1"))
            assertNull(metadata.bookInformation("2"))
        }
    }

    @Test
    fun evictedTargetsLeaveRegisteredPageDefinitionsUsableButUnknownTagsUseSearch() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val requested = mutableListOf<String>()
        val searched = mutableListOf<String>()
        val provider = LinovelibExplorePageProvider(
            htmlLoader = { requested += it; "<ol class=\"book-ol\"></ol>" },
            parser = LinovelibHtmlParser(),
            searchRelated = { searched += it; flowOf(SearchResult.End()) },
            metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") }
        )
        val book = ParsedExploreBook("1", "Book", "", "").toParsedBookInformation()
        metadata.rememberBook(book.copy(relatedLinks = mapOf("Tag" to "${LinovelibUrls.HOST}/wenku/known/1.html")))
        val id = provider.registerRelatedPage("Tag")
        val oldPage = provider.exploreExpandedPageDataSourceMap.getValue(id)
        (1..256).forEach { metadata.rememberBook(book.copy(relatedLinks = mapOf("Other$it" to "/other/$it"))) }
        assertNull(metadata.relatedTarget("Tag"))
        assertEquals(id, provider.registerRelatedPage("Tag"))
        oldPage.getResultFlow().toList()
        provider.exploreExpandedPageDataSourceMap.getValue(id).getResultFlow().toList()
        val unknownId = provider.registerRelatedPage("Unknown")
        provider.exploreExpandedPageDataSourceMap.getValue(unknownId).getResultFlow().toList()
        assertEquals(listOf("${LinovelibUrls.HOST}/wenku/known/1.html"), requested)
        assertEquals(listOf("Unknown"), searched)
    }

    @Test
    fun evictedStaticThemeKeepsItsRegisteredDynamicTargetWithoutRevertingToStaticUrl() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val requested = mutableListOf<String>()
        val provider = LinovelibExplorePageProvider(
            htmlLoader = { requested += it; "<ol class=\"book-ol\"></ol>" },
            parser = LinovelibHtmlParser(),
            searchRelated = { error("Registered theme link must not fall back to keyword search") },
            metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") }
        )
        val book = ParsedExploreBook("1", "Book", "", "").toParsedBookInformation()
        val dynamicUrl = "${LinovelibUrls.HOST}/wenku/goodnum_56_0_0_0_0_0_0_1_0.html"
        metadata.rememberBook(book.copy(relatedLinks = mapOf("科幻" to dynamicUrl)))
        val id = provider.registerRelatedPage("科幻")
        (1..256).forEach { metadata.rememberBook(book.copy(relatedLinks = mapOf("Other$it" to "/other/$it"))) }
        assertNull(metadata.relatedTarget("科幻"))

        assertEquals(id, provider.registerRelatedPage("科幻"))
        provider.exploreExpandedPageDataSourceMap.getValue(id).getResultFlow().toList()
        assertEquals(listOf(dynamicUrl), requested)
    }
}

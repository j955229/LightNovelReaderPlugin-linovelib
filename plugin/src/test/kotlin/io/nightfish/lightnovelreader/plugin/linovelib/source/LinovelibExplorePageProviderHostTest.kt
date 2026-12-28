package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.explore.ExploreBooksRow
import io.nightfish.lightnovelreader.api.web.explore.ExplorePageProvider
import io.nightfish.lightnovelreader.api.web.explore.filter.SingleChoiceFilter
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LinovelibExplorePageProviderHostTest {
    @Test
    fun eachHostPageGetsIndependentFiltersWhileAMapSnapshotKeepsStableInstances() {
        val provider: ExplorePageProvider.DefaultExplorePageProvider = provider {
            error("Obtaining a page must not load HTML")
        }
        val firstMap = provider.exploreExpandedPageDataSourceMap
        val first = firstMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)
        val firstRegion = first.filters.first() as SingleChoiceFilter
        firstRegion.value = "日本轻小说"
        var firstPageChanges = 0
        firstRegion.addOnChangeListener { firstPageChanges++ }

        val secondMap = provider.exploreExpandedPageDataSourceMap
        val second = secondMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)

        assertSame(first, firstMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID))
        assertNotSame(firstMap, secondMap)
        assertNotSame(first, second)
        assertEquals(9, second.filters.size)
        first.filters.zip(second.filters).forEach { (a, b) -> assertNotSame(a, b) }
        val secondRegion = second.filters.first() as SingleChoiceFilter
        assertEquals("不限", secondRegion.value)
        secondRegion.value = "华文轻小说"
        assertEquals("日本轻小说", firstRegion.value)
        assertEquals(0, firstPageChanges)
    }

    @Test
    fun registrationAndMutationsOfOneMapDoNotChangeOtherSnapshots() {
        val provider = provider { error("Creating a snapshot must not load HTML") }
        val before = provider.exploreExpandedPageDataSourceMap
        val relatedId = provider.registerRelatedPage("未知标签")
        val after = provider.exploreExpandedPageDataSourceMap

        assertFalse(before.containsKey(relatedId))
        assertTrue(after.containsKey(relatedId))
        assertEquals(relatedId, provider.registerRelatedPage("  未知标签  "))
        assertNotSame(after.getValue(relatedId), provider.exploreExpandedPageDataSourceMap.getValue(relatedId))

        after.clear()
        val latest = provider.exploreExpandedPageDataSourceMap
        assertEquals(setOf(LinovelibExplorePageProvider.WENKU_PAGE_ID, relatedId), latest.keys)
        assertEquals(setOf(LinovelibExplorePageProvider.WENKU_PAGE_ID), before.keys)
    }

    @Test
    fun learnedRelatedURLsKeepTheIdAndLeaveExistingPagesOnTheirOriginalTarget() = runBlocking {
        val parser = LinovelibHtmlParser()
        val metadata = LinovelibMetadataStore()
        val requested = mutableListOf<String>()
        val searched = mutableListOf<String>()
        val provider = LinovelibExplorePageProvider(
            htmlLoader = { url ->
                requested += url
                """<a class="book-layout" href="/novel/100.html"><span class="book-title">Book</span></a>"""
            },
            parser = parser,
            searchRelated = { keyword -> searched += keyword; flowOf(SearchResult.End()) },
            metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") }
        )
        val id = provider.registerRelatedPage("原创标签")
        val fallbackMap = provider.exploreExpandedPageDataSourceMap
        val fallback = fallbackMap.getValue(id)
        fun learnTarget(path: String) {
            parser.parseBookInformation("100", """
                <h1 class="book-title">Book</h1>
                <span class="tag-small-group"><em class="tag-small red"><a href="$path">原创标签</a></em></span>
            """).also(metadata::rememberBook)
            assertEquals(id, provider.registerRelatedPage("原创标签"))
        }
        learnTarget("/wenku/lastupdate_56_0_0_0_0_0_0_1_0.html")
        val firstLinkedMap = provider.exploreExpandedPageDataSourceMap
        val firstLinked = firstLinkedMap.getValue(id)
        learnTarget("/wenku/goodnum_56_0_0_0_0_0_0_1_0.html")
        val latest = provider.exploreExpandedPageDataSourceMap.getValue(id)

        assertSame(fallback, fallbackMap.getValue(id))
        assertSame(firstLinked, firstLinkedMap.getValue(id))
        fallback.getResultFlow().toList()
        firstLinked.getResultFlow().toList()
        latest.getResultFlow().toList()

        assertEquals(listOf("原创标签"), searched)
        assertEquals(listOf(
            "${LinovelibUrls.HOST}/wenku/lastupdate_56_0_0_0_0_0_0_1_0.html",
            "${LinovelibUrls.HOST}/wenku/goodnum_56_0_0_0_0_0_0_1_0.html"
        ), requested)
    }

    @Test
    fun staticThemeLinksResolveDirectlyWithoutMetadataAndYieldToLearnedTargets() = runBlocking {
        val parser = LinovelibHtmlParser()
        val metadata = LinovelibMetadataStore()
        val requested = mutableListOf<String>()
        val provider = LinovelibExplorePageProvider(
            htmlLoader = { url ->
                requested += url
                """<a class="book-layout" href="/novel/100.html"><span class="book-title">Book</span></a>"""
            },
            parser = parser,
            searchRelated = { error("Known static theme must not fall back to keyword search") },
            metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") }
        )

        val inferenceId = provider.registerRelatedPage("推理")
        provider.exploreExpandedPageDataSourceMap.getValue(inferenceId).getResultFlow().toList()

        // 详情页动态学到的链接优先覆盖静态映射。
        parser.parseBookInformation("100", """
            <h1 class="book-title">Book</h1>
            <span class="tag-small-group"><em class="tag-small red"><a href="/wenku/goodnum_97_0_0_0_0_0_0_1_0.html">推理</a></em></span>
        """).also(metadata::rememberBook)
        assertEquals(inferenceId, provider.registerRelatedPage("推理"))
        provider.exploreExpandedPageDataSourceMap.getValue(inferenceId).getResultFlow().toList()

        assertEquals(
            listOf(
                "${LinovelibUrls.HOST}/wenku/lastupdate_97_0_0_0_0_0_0_1_0.html",
                "${LinovelibUrls.HOST}/wenku/goodnum_97_0_0_0_0_0_0_1_0.html"
            ),
            requested
        )
    }

    @Test
    fun authorTagAndPublisherLinksAllCreateIndependentPages() = runBlocking {
        val parser = LinovelibHtmlParser()
        val metadata = LinovelibMetadataStore()
        parser.parseBookInformation("100", """
            <h1 class="book-title">Book</h1>
            <span class="authorname"><a href="/author/123.html">Author</a></span>
            <span class="tag-small-group">
              <em class="tag-small red"><a href="/wenku/lastupdate_56_0_0_0_0_0_0_1_0.html">科幻</a></em>
              <em class="tag-small orange"><a href="/wenku/lastupdate_0_0_0_0_0_1_0_1_0.html">文库出版社</a></em>
            </span>
        """).also(metadata::rememberBook)
        val requested = mutableListOf<String>()
        val provider = LinovelibExplorePageProvider(
            { url -> requested += url; "<ol class=\"book-ol\"></ol>" }, parser,
            { error("Known related links must not fall back to keyword search") }, metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") }
        )
        val ids = listOf("作者：Author", "科幻", "文库出版社").map(provider::registerRelatedPage)
        val first = provider.exploreExpandedPageDataSourceMap
        val second = provider.exploreExpandedPageDataSourceMap
        ids.forEach { id ->
            assertNotSame(first.getValue(id), second.getValue(id))
            second.getValue(id).getResultFlow().toList()
        }
        assertEquals(listOf(
            "${LinovelibUrls.HOST}/author/123.html",
            "${LinovelibUrls.HOST}/wenku/lastupdate_56_0_0_0_0_0_0_1_0.html",
            "${LinovelibUrls.HOST}/wenku/lastupdate_0_0_0_0_0_1_0_1_0.html"
        ), requested)
    }

    @Test
    fun concurrentRegistrationsKeepCollidingTitlesOnSeparateStableIds() = runBlocking {
        withTimeout(5_000) {
            assertEquals("FB".hashCode(), "Ea".hashCode())
            val provider = provider { error("Registration must not load HTML") }
            val start = CompletableDeferred<Unit>()
            val registrations = List(8) { worker ->
                async(Dispatchers.Default) {
                    start.await()
                    List(50) { iteration ->
                        val title = if ((worker + iteration) % 2 == 0) "FB" else "Ea"
                        val id = provider.registerRelatedPage(title)
                        assertEquals(title, provider.exploreExpandedPageDataSourceMap.getValue(id).title)
                        title to id
                    }
                }
            }
            start.complete(Unit)
            val idsByTitle = registrations.awaitAll().flatten().groupBy({ it.first }, { it.second })
            assertEquals(setOf("FB", "Ea"), idsByTitle.keys)
            assertTrue(idsByTitle.values.all { it.distinct().size == 1 })
            assertEquals(2, idsByTitle.values.flatten().distinct().size)
            assertEquals(3, provider.exploreExpandedPageDataSourceMap.size)
        }
    }

    @Test
    fun tabNetworkErrorsShowARetryHintAndDoNotBlockRefresh() = runBlocking {
        var offline = true
        val tabs = provider { url ->
            if (offline) throw LinovelibHttpStatusException(503, url)
            javaClass.getResource("/html/home-modules-20261027.html")!!.readText()
        }.exploreTapPageDataSourceMap.values
        for (tab in tabs) {
            assertRetryHint(tab.title, tab.getRowsFlow().last().single())
        }
        offline = false
        val rows = tabs.single { it.title == "推荐" }.getRowsFlow().last()
        assertEquals(listOf(10, 6, 6), rows.map { it.bookList.size })
        val wenku = tabs.single { it.title == "文库" }.getRowsFlow().last().single()
        assertEquals("全部轻小说", wenku.title)
        assertTrue(wenku.bookList.isNotEmpty())
    }

    @Test
    fun emptyOrRuntimeFailedTabsShowRetryHintWhilePropagatingCancellation() = runBlocking {
        val emptyTabs = provider { "<html><body><p>Interstitial</p></body></html>" }.exploreTapPageDataSourceMap.values
        for (tab in emptyTabs) {
            assertRetryHint(tab.title, tab.getRowsFlow().last().single())
        }

        val loggedErrors = mutableListOf<String>()
        val parser = LinovelibHtmlParser()
        val crashedProvider = LinovelibExplorePageProvider(
            htmlLoader = { error("Unexpected parse failure") },
            parser = parser,
            searchRelated = { flowOf(SearchResult.End()) },
            metadata = LinovelibMetadataStore(),
            loadHomepageRows = { error("Unexpected parse failure") },
            diagnostics = LinovelibDiagnostics { _, _, message, _ -> loggedErrors += message }
        )
        for (tab in crashedProvider.exploreTapPageDataSourceMap.values) {
            assertRetryHint(tab.title, tab.getRowsFlow().last().single())
        }
        assertEquals(3, loggedErrors.count { it.startsWith("EXPLORE_TAB_ERROR ") })

        val cancelled = CancellationException("cancelled")
        for (tab in provider { throw cancelled }.exploreTapPageDataSourceMap.values) {
            assertSame(cancelled, runCatching { tab.getRowsFlow().last() }.exceptionOrNull())
        }
    }

    @Test
    fun wenkuRefreshRestoresThePreviewAndExpandedEntryAfterFailure() = runBlocking {
        var requests = 0
        val provider = provider {
            if (++requests == 1) "<html>Unavailable</html>"
            else """<a class="book-layout" href="/novel/100.html"><span class="book-title">Book</span></a>"""
        }
        val wenku = provider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }
        val hint = wenku.getRowsFlow().last().single()
        assertRetryHint(wenku.title, hint)

        val restored = wenku.getRowsFlow().last().single()
        assertEquals("全部轻小说", restored.title)
        assertEquals("100", restored.bookList.single().id)
        assertTrue(restored.expandable)
        assertEquals(LinovelibExplorePageProvider.WENKU_PAGE_ID, restored.expandedPageDataSourceId)
        val expanded = provider.exploreExpandedPageDataSourceMap.getValue(requireNotNull(restored.expandedPageDataSourceId))
        val books = expanded.getResultFlow().toList().filterIsInstance<SearchResult.MultipleBook>()
        assertEquals("100", books.single().bookInformation.id)
        assertEquals(2, requests)
    }

    @Test
    fun everyTabClearsPreviouslyDisplayedRowsBeforeItsHtmlRequestCompletes() = runBlocking {
        for (tabTitle in listOf("推荐", "排行", "文库")) {
            val requestStarted = CompletableDeferred<Unit>()
            val htmlResponse = CompletableDeferred<String>()
            val provider = provider {
                requestStarted.complete(Unit)
                htmlResponse.await()
            }
            val pageId = provider.explorePageIdList.single {
                provider.exploreTapPageDataSourceMap.getValue(it).title == tabTitle
            }
            var displayedRows = listOf(ExploreBooksRow("Previous tab", emptyList()))
            val collection = launch {
                provider.exploreTapPageDataSourceMap.getValue(pageId).getRowsFlow()
                    .collect { displayedRows = it }
            }

            try {
                withTimeout(1_000) { requestStarted.await() }

                assertFalse("$tabTitle request should still be pending", htmlResponse.isCompleted)
                assertTrue("$tabTitle collection should still be loading", collection.isActive)
                assertTrue("$tabTitle must clear the previous tab before waiting for HTML", displayedRows.isEmpty())
            } finally {
                withTimeout(1_000) { collection.cancelAndJoin() }
            }
        }
    }

    @Test
    fun expandingTopfullRankingPassesUrlToListParserAndMarksBlankStatusBooksComplete() = runBlocking {
        withTimeout(2_000) {
            val topUrl = LinovelibUrls.top(LinovelibUrls.HOST)
            val topfullPage1Url = "${LinovelibUrls.HOST}/topfull/allvisit/1.html"
            val topfullPage2Url = "${LinovelibUrls.HOST}/topfull/allvisit/2.html"
            val regularTopUrl = "${LinovelibUrls.HOST}/top/allvisit/1.html"
            val requested = mutableListOf<String>()
            val metadata = LinovelibMetadataStore()
            val parser = LinovelibHtmlParser()
            val provider = LinovelibExplorePageProvider(
                htmlLoader = { url ->
                    requested += url
                    when (url) {
                        topUrl -> """
                            <div class="category-list">
                              <a class="fl-header" href="/topfull/allvisit/1.html"><div class="fl-header-l">完本榜</div></a>
                              <ul class="fl-content">
                                <li><a href="/novel/101.html">Completed Preview</a></li>
                              </ul>
                            </div>
                            <div class="category-list">
                              <a class="fl-header" href="/top/allvisit/1.html"><div class="fl-header-l">总点击榜</div></a>
                              <ul class="fl-content">
                                <li><a href="/novel/201.html">Ongoing Preview</a></li>
                              </ul>
                            </div>
                        """.trimIndent()
                        topfullPage1Url -> """
                            <ol class="book-ol">
                              <li class="book-li"><a class="book-layout" href="/novel/101.html">
                                <h4 class="book-title">Completed Blank</h4>
                              </a></li>
                              <li class="book-li"><a class="book-layout" href="/novel/102.html">
                                <h4 class="book-title">Explicit Ongoing</h4>
                                <div class="book-meta-r"><span class="tag-small-group">
                                  <em class="tag-small red">连载中</em>
                                </span></div>
                              </a></li>
                            </ol>
                            <div id="pagelink"><a class="last" href="/topfull/allvisit/2.html">2</a></div>
                        """.trimIndent()
                        topfullPage2Url -> """
                            <ol class="book-ol">
                              <li class="book-li"><a class="book-layout" href="/novel/103.html">
                                <h4 class="book-title">Completed Page Two</h4>
                              </a></li>
                            </ol>
                            <div id="pagelink"><a class="last" href="/topfull/allvisit/2.html">2</a></div>
                        """.trimIndent()
                        regularTopUrl -> """
                            <ol class="book-ol">
                              <li class="book-li"><a class="book-layout" href="/novel/201.html">
                                <h4 class="book-title">Regular Blank</h4>
                              </a></li>
                            </ol>
                        """.trimIndent()
                        else -> error("Unexpected URL: $url")
                    }
                },
                parser = parser,
                searchRelated = { error("Expanded rankings must not fall back to search") },
                metadata = metadata,
                loadHomepageRows = { error("Unexpected homepage load") }
            )

            val rankingTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            val rows = rankingTab.getRowsFlow().last()
            assertEquals(listOf("完本榜", "总点击榜"), rows.map { it.title })
            assertEquals(listOf("101"), rows[0].bookList.map { it.id })
            assertEquals(listOf("201"), rows[1].bookList.map { it.id })

            val topfullPage = provider.exploreExpandedPageDataSourceMap
                .getValue(requireNotNull(rows[0].expandedPageDataSourceId))
            val topfullBooks = mutableListOf<SearchResult.MultipleBook>()
            topfullPage.getResultFlow().collect { result ->
                if (result is SearchResult.MultipleBook) {
                    topfullBooks += result
                    if (result.bookInformation.id == "102") {
                        topfullPage.loadMore()
                    }
                }
            }
            assertEquals(
                listOf("101" to true, "102" to false, "103" to true),
                topfullBooks.map { it.bookInformation.id to it.bookInformation.isComplete }
            )

            val regularTopPage = provider.exploreExpandedPageDataSourceMap
                .getValue(requireNotNull(rows[1].expandedPageDataSourceId))
            val regularBooks = regularTopPage.getResultFlow().toList()
                .filterIsInstance<SearchResult.MultipleBook>()
            assertEquals(
                listOf("201" to false),
                regularBooks.map { it.bookInformation.id to it.bookInformation.isComplete }
            )
            assertEquals(listOf(topUrl, topfullPage1Url, topfullPage2Url, regularTopUrl), requested)
        }
    }

    @Test
    fun pullToRefreshBypassesFiveMinuteCacheOnAllExploreTabsAndUpdatesSharedCache() = runBlocking {
        withTimeout(5_000) {
            val topUrl = LinovelibUrls.top(LinovelibUrls.HOST)
            val wenkuUrl = LinovelibUrls.wenku(LinovelibUrls.HOST, "lastupdate", 1)
            val parser = LinovelibHtmlParser()
            var homeFetches = 0
            var topFetches = 0
            var wenkuFetches = 0
            val homeCache = LinovelibSharedPage<List<ParsedExploreRow>>(
                cacheMillis = LinovelibDataSourceConfiguration.exploreTabCacheMillis,
                accepts = { rows -> rows.any { it.title in LinovelibDataSourceConfiguration.recommendationTitles } }
            )
            suspend fun fetchHome(allowCached: Boolean): List<ParsedExploreRow> =
                homeCache.load(allowCached = allowCached) {
                    val v = ++homeFetches
                    parser.parseExploreRows(
                        """
                        <section class="module">
                          <h2 class="module-title">勇者新推</h2>
                          <a class="book-layout" href="/novel/${100 + v}.html"><span class="book-title">Home V$v</span></a>
                        </section>
                        """.trimIndent()
                    )
                }

            val provider = LinovelibExplorePageProvider(
                htmlLoader = { url ->
                    when (url) {
                        topUrl -> {
                            val v = ++topFetches
                            """
                            <div class="category-list">
                              <h3 class="fl-header-l">月点击榜</h3>
                              <div class="fl-content">
                                <a class="book-layout" href="/novel/${200 + v}.html"><span class="book-title">Top V$v</span></a>
                              </div>
                            </div>
                            """.trimIndent()
                        }
                        wenkuUrl -> {
                            val v = ++wenkuFetches
                            """<a class="book-layout" href="/novel/${300 + v}.html"><span class="book-title">Wenku V$v</span></a>"""
                        }
                        else -> error("Unexpected URL: $url")
                    }
                },
                parser = parser,
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = { fetchHome(allowCached = true) },
                refreshHomepageRows = { fetchHome(allowCached = false) },
                minRefreshEmptyMillis = 0L
            )
            val homeTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "推荐" }
            val topTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            val wenkuTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }

            // 推荐: initial load -> same-tab refresh updates cache -> switch away & back reuses refreshed cache.
            assertEquals("101", homeTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("102", homeTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(2, homeFetches)

            // 排行: initial load -> same-tab refresh updates cache.
            assertEquals("201", topTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("202", topTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(2, topFetches)

            // Return to 推荐 hits refreshed cache (no 3rd fetch).
            assertEquals("102", homeTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(2, homeFetches)

            // 文库: initial load -> same-tab refresh updates shared defaultWenku cache.
            assertEquals("301", wenkuTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("302", wenkuTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(2, wenkuFetches)

            // Expanded 文库 immediately reuses freshly refreshed cache with 0 extra requests.
            val expandedBooks = provider.exploreExpandedPageDataSourceMap
                .getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)
                .getResultFlow().toList()
                .filterIsInstance<SearchResult.MultipleBook>()
            assertEquals(listOf("302"), expandedBooks.map { it.bookInformation.id })
            assertEquals(2, wenkuFetches)

            // Switching to 排行 and back to 文库 reuses both refreshed caches with 0 extra requests.
            assertEquals("202", topTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("302", wenkuTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(2, topFetches)
            assertEquals(2, wenkuFetches)
        }
    }

    @Test
    fun switchingExploreTabsReusesFiveMinuteCacheWithoutRefreshDelay() = runBlocking {
        withTimeout(2_000) {
            val topUrl = LinovelibUrls.top(LinovelibUrls.HOST)
            val wenkuUrl = LinovelibUrls.wenku(LinovelibUrls.HOST, "lastupdate", 1)
            val parser = LinovelibHtmlParser()
            var homeFetches = 0
            var topFetches = 0
            var wenkuFetches = 0
            val homeCache = LinovelibSharedPage<List<ParsedExploreRow>>(
                cacheMillis = LinovelibDataSourceConfiguration.exploreTabCacheMillis,
                accepts = { rows -> rows.any { it.title in LinovelibDataSourceConfiguration.recommendationTitles } }
            )
            val provider = LinovelibExplorePageProvider(
                htmlLoader = { url ->
                    when (url) {
                        topUrl -> {
                            topFetches++
                            """
                            <div class="category-list">
                              <h3 class="fl-header-l">月点击榜</h3>
                              <div class="fl-content">
                                <a class="book-layout" href="/novel/201.html"><span class="book-title">Top</span></a>
                              </div>
                            </div>
                            """.trimIndent()
                        }
                        wenkuUrl -> {
                            wenkuFetches++
                            """<a class="book-layout" href="/novel/301.html"><span class="book-title">Wenku</span></a>"""
                        }
                        else -> error("Unexpected URL: $url")
                    }
                },
                parser = parser,
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = {
                    homeCache.load(allowCached = true) {
                        homeFetches++
                        parser.parseExploreRows(
                            """
                            <section class="module">
                              <h2 class="module-title">勇者新推</h2>
                              <a class="book-layout" href="/novel/101.html"><span class="book-title">Home</span></a>
                            </section>
                            """.trimIndent()
                        )
                    }
                },
                refreshHomepageRows = { error("Tab switching must not call refreshHomepageRows") },
                // Deliberately larger than the 2s test timeout: any accidental wait fails immediately.
                minRefreshEmptyMillis = 5_000L
            )
            val homeTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "推荐" }
            val topTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            val wenkuTab = provider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }

            assertEquals("101", homeTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("201", topTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("301", wenkuTab.getRowsFlow().last().single().bookList.single().id)

            // Returning across tabs reuses every 5-minute cache with 0 extra requests and 0 refresh delay.
            assertEquals("101", homeTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("201", topTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals("301", wenkuTab.getRowsFlow().last().single().bookList.single().id)
            assertEquals(1, homeFetches)
            assertEquals(1, topFetches)
            assertEquals(1, wenkuFetches)
        }
    }

    @Test
    fun sameTabRefreshHonorsMinimumEmptyWindowAndSupportsSlowLoadAndCancellation() = runBlocking {
        withTimeout(5_000) {
            val topUrl = LinovelibUrls.top(LinovelibUrls.HOST)
            val wenkuUrl = LinovelibUrls.wenku(LinovelibUrls.HOST, "lastupdate", 1)
            val parser = LinovelibHtmlParser()
            val rankingHtml: (Int) -> String = { id ->
                """
                <div class="category-list">
                  <h3 class="fl-header-l">月点击榜</h3>
                  <div class="fl-content">
                    <a class="book-layout" href="/novel/$id.html"><span class="book-title">Book $id</span></a>
                  </div>
                </div>
                """.trimIndent()
            }

            // 1. Fast success & fast failure both hold emptyList() for at least minRefreshEmptyMillis.
            var fastCalls = 0
            val monotonicClock = { System.nanoTime() / 1_000_000 }
            val fastProvider = LinovelibExplorePageProvider(
                htmlLoader = {
                    when (++fastCalls) {
                        1 -> rankingHtml(1)
                        2 -> rankingHtml(2)
                        else -> throw IOException("Fast failure")
                    }
                },
                parser = parser,
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = { error("Unexpected homepage load") },
                nowMillis = monotonicClock,
                minRefreshEmptyMillis = LinovelibExplorePageProvider.MIN_REFRESH_EMPTY_MILLIS
            )
            val fastRanking = fastProvider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            assertEquals("1", fastRanking.getRowsFlow().last().single().bookList.single().id)

            suspend fun collectAndMeasureGap(): Pair<Long, List<ExploreBooksRow>> {
                var emptyAt = -1L
                var populatedAt = -1L
                var finalRows: List<ExploreBooksRow> = emptyList()
                fastRanking.getRowsFlow().collect { rows ->
                    if (rows.isEmpty()) {
                        emptyAt = monotonicClock()
                    } else {
                        populatedAt = monotonicClock()
                        finalRows = rows
                    }
                }
                assertTrue("Expected emptyList() emission before rows", emptyAt >= 0L && populatedAt >= emptyAt)
                return (populatedAt - emptyAt) to finalRows
            }

            val (successGapMs, refreshedRows) = collectAndMeasureGap()
            assertEquals("2", refreshedRows.single().bookList.single().id)
            assertTrue(
                "Fast refresh gap ${successGapMs}ms should be >= ${LinovelibExplorePageProvider.MIN_REFRESH_EMPTY_MILLIS}ms",
                successGapMs >= LinovelibExplorePageProvider.MIN_REFRESH_EMPTY_MILLIS
            )

            val (failureGapMs, hintRows) = collectAndMeasureGap()
            assertRetryHint("排行", hintRows.single())
            assertTrue(
                "Fast failure refresh gap ${failureGapMs}ms should be >= ${LinovelibExplorePageProvider.MIN_REFRESH_EMPTY_MILLIS}ms",
                failureGapMs >= LinovelibExplorePageProvider.MIN_REFRESH_EMPTY_MILLIS
            )

            // 2. Slow network refresh (>= minRefreshEmptyMillis) adds zero extra delay.
            var virtualNow = 1_000L
            var slowCalls = 0
            val slowProvider = LinovelibExplorePageProvider(
                htmlLoader = {
                    if (++slowCalls == 2) virtualNow += 5_000L
                    rankingHtml(slowCalls)
                },
                parser = parser,
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = { error("Unexpected homepage load") },
                nowMillis = { virtualNow },
                minRefreshEmptyMillis = 5_000L
            )
            val slowRanking = slowProvider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            assertEquals("1", slowRanking.getRowsFlow().last().single().bookList.single().id)
            withTimeout(1_000) {
                assertEquals("2", slowRanking.getRowsFlow().last().single().bookList.single().id)
            }

            // 3. Cancellation during refresh delay propagates CancellationException promptly, and
            //    cancelling a tab switch does not mark the cancelled tab as displayed.
            val refreshLoaderFinished = CompletableDeferred<Unit>()
            val wenkuStarted = CompletableDeferred<Unit>()
            var topCancelCalls = 0
            var wenkuCancelCalls = 0
            val cancelProvider = LinovelibExplorePageProvider(
                htmlLoader = { url ->
                    when (url) {
                        topUrl -> {
                            val call = ++topCancelCalls
                            if (call == 2) refreshLoaderFinished.complete(Unit)
                            rankingHtml(call)
                        }
                        wenkuUrl -> {
                            if (++wenkuCancelCalls == 1) {
                                wenkuStarted.complete(Unit)
                                awaitCancellation()
                            }
                            """<a class="book-layout" href="/novel/900.html"><span class="book-title">Wenku</span></a>"""
                        }
                        else -> error("Unexpected URL: $url")
                    }
                },
                parser = parser,
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = { error("Unexpected homepage load") },
                minRefreshEmptyMillis = 5_000L
            )
            val cancelRanking = cancelProvider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
            val cancelWenku = cancelProvider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }
            assertEquals("1", cancelRanking.getRowsFlow().last().single().bookList.single().id)

            val emissions = mutableListOf<List<ExploreBooksRow>>()
            var caughtCancellation: Throwable? = null
            val refreshJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    cancelRanking.getRowsFlow().collect { emissions += it }
                } catch (e: CancellationException) {
                    caughtCancellation = e
                    throw e
                }
            }
            withTimeout(1_000) { refreshLoaderFinished.await() }
            withTimeout(1_000) { refreshJob.cancelAndJoin() }
            assertTrue(caughtCancellation is CancellationException)
            assertEquals(listOf(emptyList<ExploreBooksRow>()), emissions)

            // Cancelling a switch to 文库 must NOT mark 文库 as displayed; retrying 文库 completes immediately.
            val wenkuSwitchJob = launch(start = CoroutineStart.UNDISPATCHED) {
                cancelWenku.getRowsFlow().collect()
            }
            withTimeout(1_000) { wenkuStarted.await() }
            withTimeout(1_000) { wenkuSwitchJob.cancelAndJoin() }
            withTimeout(1_000) {
                assertEquals("900", cancelWenku.getRowsFlow().last().single().bookList.single().id)
            }
        }
    }

    private fun assertRetryHint(tab: String, hint: ExploreBooksRow) {
        assertEquals(tab, "加载失败，请下拉刷新", hint.title)
        assertTrue(tab, hint.bookList.isEmpty())
        assertFalse(tab, hint.expandable)
        assertNull(tab, hint.expandedPageDataSourceId)
    }

    private fun provider(htmlLoader: suspend (String) -> String): LinovelibExplorePageProvider {
        val parser = LinovelibHtmlParser()
        return LinovelibExplorePageProvider(
            htmlLoader = htmlLoader,
            parser = parser,
            searchRelated = { flowOf(SearchResult.End()) },
            metadata = LinovelibMetadataStore(),
            loadHomepageRows = { parser.parseExploreRows(htmlLoader(LinovelibUrls.HOST)) }
        )
    }
}

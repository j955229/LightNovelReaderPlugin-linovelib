package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.net.Uri
import io.nightfish.lightnovelreader.api.explore.ExploreBooksRow
import io.nightfish.lightnovelreader.api.explore.ExploreDisplayBook
import io.nightfish.lightnovelreader.api.web.explore.AbstractDefaultExplorePageProvider
import io.nightfish.lightnovelreader.api.web.explore.ExploreExpandedPageDataSource
import io.nightfish.lightnovelreader.api.web.explore.ExploreTapPageDataSource
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal class LinovelibExplorePageProvider(
    private val htmlLoader: suspend (String) -> String,
    private val parser: LinovelibHtmlParser,
    private val searchRelated: (String) -> Flow<SearchResult>,
    private val host: String = LinovelibUrls.HOST,
    private val metadata: LinovelibMetadataStore,
    private val loadHomepageRows: suspend () -> List<ParsedExploreRow>,
    private val reenabledPages: () -> Map<String, ExploreExpandedPageDataSource> = { emptyMap() },
    private val listPageParser: (html: String, baseUrl: String) -> ParsedListPage? = parser::parseListPage,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics { _, _, _, _ -> },
    private val refreshHomepageRows: suspend () -> List<ParsedExploreRow> = loadHomepageRows,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val minRefreshEmptyMillis: Long = MIN_REFRESH_EMPTY_MILLIS
) : AbstractDefaultExplorePageProvider() {
    private data class ExpandedPageDefinition(
        val title: String,
        val targetUrl: String?,
        val isStaticFallback: Boolean = false
    )

    private val definitionLock = Any()
    private val expandedPageDefinitions = linkedMapOf<String, ExpandedPageDefinition>()
    private val defaultWenkuUrl = LinovelibUrls.wenku(host, "lastupdate", 1)
    private val defaultWenku = LinovelibSharedPage<ParsedListPage?>(
        cacheMillis = LinovelibDataSourceConfiguration.exploreTabCacheMillis,
        accepts = { it != null }
    )
    private val booklists = LinovelibRecentPages<ParsedListPage>()
    private val rankings = LinovelibRecentPages<List<ParsedExploreRow>>(
        cacheMillis = LinovelibDataSourceConfiguration.exploreTabCacheMillis
    )
    @Volatile
    private var lastDisplayedTab: String? = null

    override val exploreExpandedPageDataSourceMap: MutableMap<String, ExploreExpandedPageDataSource>
        get() {
            val definitions = synchronized(definitionLock) { expandedPageDefinitions.toMap() }
            // ponytail: API 3 exposes a Map, so each read creates O(definitions) lightweight pages.
            // The host keeps one page per ViewModel; construction must never start I/O.
            val pages = reenabledPages().toMutableMap()
            for ((id, definition) in definitions) {
                if ((definition.targetUrl != null && !definition.isStaticFallback) || id !in pages) {
                    pages[id] = createExpandedPage(id, definition)
                }
            }
            return pages
        }

    init {
        registerExpandedPageDefinition(WENKU_PAGE_ID, ExpandedPageDefinition("文库", defaultWenkuUrl))
        registerTapPage(
            LinovelibRowsExploreTapPage(
                title = "推荐",
                diagnostics = diagnostics,
                isRefresh = { lastDisplayedTab == "推荐" },
                markDisplayed = { lastDisplayedTab = "推荐" },
                nowMillis = nowMillis,
                minRefreshEmptyMillis = minRefreshEmptyMillis
            ) { allowCached ->
                val rows = if (allowCached) loadHomepageRows() else refreshHomepageRows()
                LinovelibDataSourceConfiguration.recommendationTitles
                    .mapNotNull { title -> rows.firstOrNull { it.title == title } }
                    .map { displayRow(it) }
            }
        )
        registerTapPage(
            LinovelibRowsExploreTapPage(
                title = "排行",
                diagnostics = diagnostics,
                isRefresh = { lastDisplayedTab == "排行" },
                markDisplayed = { lastDisplayedTab = "排行" },
                nowMillis = nowMillis,
                minRefreshEmptyMillis = minRefreshEmptyMillis
            ) { allowCached ->
                val url = LinovelibUrls.top(host)
                rankings.load(url, allowCached = allowCached) {
                    parser.parseRankingRows(htmlLoader(url)).takeIf { it.isNotEmpty() }
                }.orEmpty().map { displayRow(it) }
            }
        )
        registerTapPage(
            LinovelibRowsExploreTapPage(
                title = "文库",
                diagnostics = diagnostics,
                isRefresh = { lastDisplayedTab == "文库" },
                markDisplayed = { lastDisplayedTab = "文库" },
                nowMillis = nowMillis,
                minRefreshEmptyMillis = minRefreshEmptyMillis
            ) { allowCached ->
                val page = loadListPage(defaultWenkuUrl, allowCached = allowCached)
                    ?: return@LinovelibRowsExploreTapPage emptyList()
                val row = ParsedExploreRow("全部轻小说", page.books.take(MAX_WENKU_PREVIEW_BOOKS))
                listOf(displayRow(row, WENKU_PAGE_ID))
            }
        )
    }

    private suspend fun loadListPage(url: String, allowCached: Boolean = true): ParsedListPage? {
        val fetch: suspend () -> ParsedListPage? = { listPageParser(htmlLoader(url), url) }
        return if (url == defaultWenkuUrl) {
            defaultWenku.load(allowCached = allowCached, fetch = fetch)
        } else {
            booklists.load(url, allowCached = allowCached, parse = fetch)
        }
    }

    private fun displayRow(row: ParsedExploreRow, fixedExpandedPageId: String? = null): ExploreBooksRow {
        val pageId = fixedExpandedPageId ?: row.expandedUrl?.let { url ->
            "linovelib-list-${url.removePrefix(host)}".also { id ->
                registerExpandedPageDefinition(id, ExpandedPageDefinition(row.title, url))
            }
        }
        return ExploreBooksRow(
            title = row.title,
            expandable = pageId != null,
            expandedPageDataSourceId = pageId,
            bookList = row.books.map { book ->
                ExploreDisplayBook(
                    id = book.id,
                    title = book.title,
                    author = book.author,
                    coverUri = Uri.parse(book.coverUrl)
                )
            }
        )
    }

    private fun registerExpandedPageDefinition(id: String, definition: ExpandedPageDefinition) {
        // Do not use the inherited registration method: it would write into a disposable snapshot.
        synchronized(definitionLock) {
            if (id !in expandedPageDefinitions) expandedPageDefinitions[id] = definition
        }
    }

    fun registerRelatedPage(tag: String): String {
        val displayTag = tag.trim()
        val baseId = "$RELATED_PAGE_ID-${Integer.toHexString(displayTag.hashCode())}"
        synchronized(definitionLock) {
            val learnedTarget = metadata.relatedTarget(displayTag)
            val staticTarget = if (learnedTarget == null) LinovelibWenkuFilters.staticThemeUrl(host, displayTag) else null
            val fallbackTarget = learnedTarget ?: staticTarget
            var pageId = baseId
            var suffix = 2
            while (true) {
                val existing = expandedPageDefinitions[pageId]
                if (existing == null) {
                    expandedPageDefinitions[pageId] = ExpandedPageDefinition(
                        title = displayTag,
                        targetUrl = fallbackTarget,
                        isStaticFallback = learnedTarget == null && staticTarget != null
                    )
                    return pageId
                }
                if (existing.title == displayTag) {
                    // 已登记的动态链接在元数据淘汰后仍应保留，不被静态主题链接覆盖。
                    val updated = when {
                        learnedTarget != null -> existing.copy(targetUrl = learnedTarget, isStaticFallback = false)
                        existing.targetUrl == null && staticTarget != null ->
                            existing.copy(targetUrl = staticTarget, isStaticFallback = true)
                        else -> existing
                    }
                    if (updated != existing) {
                        expandedPageDefinitions[pageId] = updated
                    }
                    return pageId
                }
                pageId = "$baseId-${suffix++}"
            }
        }
    }

    private fun createExpandedPage(id: String, definition: ExpandedPageDefinition): ExploreExpandedPageDataSource {
        val targetUrl = definition.targetUrl
            ?: return LinovelibRelatedExpandedPageDataSource(searchRelated, definition.title)
        val wenkuFilters = if (id == WENKU_PAGE_ID) LinovelibWenkuFilters(host) else null
        return LinovelibLinkedExpandedPageDataSource(
            displayTag = definition.title,
            targetUrl = targetUrl,
            loadPage = { loadListPage(it) },
            filters = wenkuFilters?.filters.orEmpty(),
            filteredUrl = wenkuFilters?.let { filters -> { filters.url() } },
            metadata = metadata
        )
    }

    companion object {
        private const val MAX_WENKU_PREVIEW_BOOKS = 12
        internal const val MIN_REFRESH_EMPTY_MILLIS = 80L
        const val RELATED_PAGE_ID = "linovelib-related"
        const val WENKU_PAGE_ID = "linovelib-wenku"
    }
}

private class LinovelibRowsExploreTapPage(
    override val title: String,
    private val diagnostics: LinovelibDiagnostics,
    private val isRefresh: () -> Boolean,
    private val markDisplayed: () -> Unit,
    private val nowMillis: () -> Long,
    private val minRefreshEmptyMillis: Long,
    private val rowsLoader: suspend (allowCached: Boolean) -> List<ExploreBooksRow>
) : ExploreTapPageDataSource {
    override fun getRowsFlow(): Flow<List<ExploreBooksRow>> = flow {
        val refreshing = isRefresh()
        // API 3 hosts retain the previous tab's rows until this flow emits.
        emit(emptyList())
        val emptyEmittedAt = nowMillis()
        val rows = try {
            rowsLoader(!refreshing)
        } catch (failure: Exception) {
            failure.rethrowIfCancellation()
            diagnostics.error("EXPLORE_TAB_ERROR", failure, mapOf("tab" to title))
            emptyList()
        }
        if (refreshing && minRefreshEmptyMillis > 0L) {
            val remaining = minRefreshEmptyMillis - (nowMillis() - emptyEmittedAt)
            if (remaining > 0L) delay(remaining)
        }
        markDisplayed()
        // API 3 宿主把空列表视为加载中，失败时统一显示不可展开的重试提示。
        emit(rows.ifEmpty { listOf(ExploreBooksRow("加载失败，请下拉刷新", emptyList())) })
    }
}

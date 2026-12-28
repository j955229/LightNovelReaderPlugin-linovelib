package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.util.local
import io.nightfish.lightnovelreader.api.web.search.SearchProvider
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import io.nightfish.lightnovelreader.api.web.search.SearchType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import java.net.URI
import java.net.URISyntaxException

private val relatedType = SearchType("related", "关联书单".local(), "".local())

internal fun SearchProvider.searchRelated(keyword: String) = search(relatedType, keyword)

// API 3 的普通搜索没有翻页回调。宿主准备书卡时会读 ID 判断收藏状态。
private class LastSearchCard(private val card: BookInformation) : BookInformation by card {
    private val viewed = CompletableDeferred<Unit>()

    override val id: String
        get() {
            viewed.complete(Unit)
            return card.id
        }

    suspend fun awaitView() = viewed.await()
}

internal class LinovelibSearchProvider(
    private val searchHtmlLoader: suspend (String) -> LinovelibHtmlResponse,
    private val parser: LinovelibHtmlParser,
    private val diagnostics: LinovelibDiagnostics,
    private val metadata: LinovelibMetadataStore,
    private val details: LinovelibBookDetails,
    private val host: String = LinovelibUrls.HOST,
    private val onPartialPageError: (String) -> Unit = {}
) : SearchProvider {
    private val cache = LinovelibRecentPages<List<ParsedExploreBook>>()
    private val origin = URI(host)

    override val searchTypes: List<SearchType> = listOf(
        SearchType(
            type = "book",
            name = "综合".local(),
            tip = "搜索书名、作者、标签".local()
        )
    )

    override fun search(searchType: SearchType, keyword: String): Flow<SearchResult> {
        val query = keyword.trim()
        val demand = if (searchType.type == relatedType.type) ExpandedPageDemand() else null
        val results = flow {
            emitResults(searchType, query, demand)
            emit(SearchResult.End())
        }
        return if (demand == null) results else RelatedSearchResults(query, demand, results)
    }

    private suspend fun FlowCollector<SearchResult>.emitResults(
        searchType: SearchType, query: String, demand: ExpandedPageDemand?
    ) {
        diagnostics.info("SEARCH_START", mapOf("type" to searchType.type))
        if (query.isEmpty()) return emit(SearchResult.Empty())

        val searchUrl = LinovelibUrls.search(host, query)
        val cachedBooks = cache.get(searchUrl)
        if (cachedBooks != null) {
            emitBooks(if (demand == null) cachedBooks else cachedBooks.distinctBy { it.id })
            if (cachedBooks.isEmpty()) emit(SearchResult.Empty())
            logResults("cache", cachedBooks.size)
            return
        }
        emitPages(searchUrl, demand)
    }

    private suspend fun FlowCollector<SearchResult>.emitPages(
        searchUrl: String, demand: ExpandedPageDemand?
    ) {
        val books = mutableListOf<ParsedExploreBook>()
        val relatedIds = demand?.let { mutableSetOf<String>() }
        val visitedPageUrls = mutableSetOf<String>()
        var pagesLoaded = 0
        var declaredLastPage = 1
        var pageUrl: String? = searchUrl
        var pageError: String? = null
        var repeatedPage = false
        while (pageUrl != null) {
            currentCoroutineContext().ensureActive()
            val url = pageUrl
            val requestedPage = pageIdentity(url)
            if (!visitedPageUrls.add(requestedPage)) {
                repeatedPage = true
                break
            }
            val searchResponse = try {
                searchHtmlLoader(url)
            } catch (_: SearchVerificationCancelled) {
                // 宿主收到 Error 会隐藏已显示的书籍。取消只结束本次搜索，不缓存部分结果。
                diagnostics.info("SEARCH_CANCELLED", mapOf("pages" to pagesLoaded))
                return
            } catch (failure: Throwable) {
                failure.rethrowIfCancellation()
                diagnostics.searchError("SEARCH_REQUEST_ERROR", failure, mapOf("page" to pagesLoaded + 1))
                pageError = "Linovelib 搜索请求失败，请稍后重试"
                break
            }

            val finalPage = pageIdentity(searchResponse.finalUrl)
            if (finalPage != requestedPage && !visitedPageUrls.add(finalPage)) {
                repeatedPage = true
                break
            }

            val redirectedBookId = parser.bookIdFromUrl(searchResponse.finalUrl)
            if (redirectedBookId != null) {
                return emitRedirect(redirectedBookId, searchResponse, relatedIds)
            }

            val page = searchResponse.listPage(parser)
            if (page == null) {
                pageError = "无法识别 Linovelib 搜索结果，请稍后重试"
                break
            }
            diagnostics.info("SEARCH_SOURCE", mapOf("page" to pagesLoaded + 1, "books" to page.books.size))
            val next = page.nextPageUrl
            if (next != null && !isValidNextPage(next)) {
                pageError = "无法识别 Linovelib 搜索分页链接，请稍后重试"
            }
            val hasNext = pageError == null && next != null && pageIdentity(next) !in visitedPageUrls
            // 关联书单按 ID 去重。只有重复书的页面不等待，完整缓存仍保留原始顺序和重复项。
            val visible = if (relatedIds == null) page.books else page.books.filter { relatedIds.add(it.id) }
            emitBooks(visible, hasNext, demand)
            books += page.books
            pagesLoaded++
            declaredLastPage = maxOf(declaredLastPage, page.lastPage)
            if (pageError != null) break
            pageUrl = next
        }
        if (repeatedPage) {
            diagnostics.info("SEARCH_PAGINATION_LOOP", mapOf("pages" to pagesLoaded))
            pageError = "Linovelib 搜索分页出现循环，请稍后重试"
        }
        if (pageError != null) {
            currentCoroutineContext().ensureActive()
            // 官方阅读器收到 Error 会隐藏整张列表。后续页失败时保留已展示的书并给出轻量提示。
            if (books.isEmpty()) emit(SearchResult.Error(pageError))
            else onPartialPageError(partialPageErrorMessage(demand != null))
        } else {
            currentCoroutineContext().ensureActive()
            // A missing next link on a page that advertises more results is not cacheable.
            if (pagesLoaded >= declaredLastPage) cache.remember(searchUrl, books.toList())
            if (books.isEmpty()) emit(SearchResult.Empty())
        }
        logResults("text", books.size)
    }

    private suspend fun FlowCollector<SearchResult>.emitRedirect(
        bookId: String, response: LinovelibHtmlResponse, relatedIds: Set<String>?
    ) {
        val book = runCatching {
            val canonical = pageIdentity(response.finalUrl) == LinovelibUrls.book(host, bookId)
            details.acceptHtml(bookId, response.html, fromSearchRedirect = canonical)?.toMutableBookInformation()
        }.onFailure {
            it.rethrowIfCancellation()
            diagnostics.searchError("SEARCH_REDIRECT_ERROR", it, emptyMap())
        }.getOrNull()
        when {
            book != null -> if (relatedIds?.contains(bookId) != true) emit(SearchResult.MultipleBook(book))
            relatedIds == null -> emit(SearchResult.SingleBook(bookId))
            relatedIds.isEmpty() -> emit(SearchResult.Error("无法识别 Linovelib 搜索结果，请稍后重试"))
        }
        logResults("redirect", 1)
    }

    private fun partialPageErrorMessage(isRelated: Boolean): String =
        if (isRelated) "书单后续页加载失败，已保留当前列表"
        else "后续结果加载失败，已保留当前列表，可重新搜索重试"

    private fun logResults(mode: String, count: Int) =
        diagnostics.info("SEARCH_DONE", mapOf("mode" to mode, "results" to count))

    private fun pageIdentity(url: String): String = url.substringBefore('#')

    private fun isValidNextPage(url: String): Boolean = try {
        URI(url).hasSameSearchOrigin(origin)
    } catch (_: URISyntaxException) {
        false
    }

    private suspend fun FlowCollector<SearchResult>.emitBooks(
        books: List<ParsedExploreBook>, hasNext: Boolean = false, demand: ExpandedPageDemand? = null
    ) {
        books.forEachIndexed { index, book ->
            val card = metadata.createListCard(book)
            when {
                !hasNext || index != books.lastIndex -> emit(SearchResult.MultipleBook(card))
                demand != null -> demand.emitLastAndAwaitMore { emit(SearchResult.MultipleBook(card)) }
                else -> {
                    val last = LastSearchCard(card)
                    emit(SearchResult.MultipleBook(last))
                    last.awaitView()
                }
            }
        }
    }
}

package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.web.explore.ExploreExpandedPageDataSource
import io.nightfish.lightnovelreader.api.web.explore.filter.Filter
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal object LinovelibRelatedSearch {
    private const val AUTHOR_PREFIX = "\u4f5c\u8005\uff1a"

    fun authorDisplayTag(author: String): String = "$AUTHOR_PREFIX$author"

    fun displayTags(author: String, tags: List<String>): List<String> = buildList {
        if (author.isNotBlank()) add(authorDisplayTag(author))
        addAll(tags)
    }.distinct()

    fun keyword(displayTag: String): String = displayTag.removePrefix(AUTHOR_PREFIX)
}

/** 一页只接收一次通知。交付末项前就准备好，加载下一页时没有可积压的通知。 */
internal class ExpandedPageDemand {
    private var pending: CompletableDeferred<Unit>? = null

    fun loadMore() {
        val page = synchronized(this) { pending }
        page?.complete(Unit)
    }

    suspend fun emitLastAndAwaitMore(emitLast: suspend () -> Unit) {
        val page = CompletableDeferred<Unit>()
        val context = currentCoroutineContext()
        synchronized(this) {
            context.ensureActive()
            pending = page
        }
        try {
            emitLast()
            page.await()
        } finally {
            synchronized(this) {
                if (pending === page) pending = null
            }
        }
    }
}

internal class LinovelibLinkedExpandedPageDataSource(
    displayTag: String,
    private val targetUrl: String,
    private val loadPage: suspend (String) -> ParsedListPage?,
    override val filters: List<Filter<*>> = emptyList(),
    private val filteredUrl: (() -> String)? = null,
    private val metadata: LinovelibMetadataStore
) : ExploreExpandedPageDataSource {
    override val title: String = displayTag
    private val demand = ExpandedPageDemand()

    override fun loadMore() = demand.loadMore()

    override fun getResultFlow(): Flow<SearchResult> = flow {
        val firstPageUrl = filteredUrl?.invoke() ?: targetUrl
        val context = currentCoroutineContext()
        val emittedBookIds = mutableSetOf<String>()
        var currentPage = 1
        var lastPage = 1
        do {
            context.ensureActive()
            val page = runCatching {
                loadPage(LinovelibUrls.listPage(firstPageUrl, currentPage)
                    ?: error("Unsupported Linovelib pagination URL: $firstPageUrl"))
            }.onFailure(Throwable::rethrowIfCancellation).getOrElse {
                emit(SearchResult.Error("书单加载失败，请稍后重试"))
                emit(SearchResult.End())
                return@flow
            }
            context.ensureActive()
            if (page == null) {
                emit(SearchResult.Error("未能识别书单页面，请稍后重试"))
                emit(SearchResult.End())
                return@flow
            }
            if (currentPage == 1) {
                lastPage = if (LinovelibUrls.listPage(firstPageUrl, 2) == null) 1 else page.lastPage
            }
            val books = page.books.filter { emittedBookIds.add(it.id) }
            books.forEachIndexed { index, book ->
                val result = SearchResult.MultipleBook(metadata.createListCard(book))
                if (currentPage < lastPage && index == books.lastIndex) {
                    demand.emitLastAndAwaitMore { emit(result) }
                } else {
                    emit(result)
                }
            }
            if (currentPage == 1 && books.isEmpty()) break
            if (currentPage >= lastPage) break
            currentPage++
        } while (true)
        if (emittedBookIds.isEmpty()) emit(SearchResult.Empty())
        emit(SearchResult.End())
    }
}

// 重新启用插件后，旧书单和新搜索可能来自不同的类加载器。两边只通过宿主接口传递翻页通知。
internal class RelatedSearchResults(
    override val title: String,
    private val demand: ExpandedPageDemand,
    private val results: Flow<SearchResult>
) : Flow<SearchResult> by results, ExploreExpandedPageDataSource {
    override val filters: List<Filter<*>> = emptyList()
    override fun loadMore() = demand.loadMore()
    override fun getResultFlow() = results
}

internal class LinovelibRelatedExpandedPageDataSource(
    private val searchRelated: (String) -> Flow<SearchResult>,
    displayTag: String
) : ExploreExpandedPageDataSource {
    override val title: String = displayTag
    override val filters: List<Filter<*>> = emptyList()

    private var active: ExploreExpandedPageDataSource? = null

    override fun loadMore() {
        val current = synchronized(this) { active }
        current?.loadMore()
    }

    override fun getResultFlow(): Flow<SearchResult> = flow {
        val results = searchRelated(LinovelibRelatedSearch.keyword(title))
        // 旧版搜索只返回普通结果流，没有在分页前去重。
        if (results !is ExploreExpandedPageDataSource) {
            val ids = mutableSetOf<String>()
            results.collect { result ->
                if (result !is SearchResult.MultipleBook || ids.add(result.bookInformation.id)) emit(result)
            }
            return@flow
        }
        val context = currentCoroutineContext()
        synchronized(this@LinovelibRelatedExpandedPageDataSource) {
            context.ensureActive()
            active = results
        }
        try {
            results.collect { emit(it) }
        } finally {
            synchronized(this@LinovelibRelatedExpandedPageDataSource) {
                if (active === results) active = null
            }
        }
    }
}

internal object LinovelibRelatedNavigation {
    private val navigateMethod by lazy {
        val controllerType = LinovelibHostDataSource.tagClickMethod.parameterTypes[1]
        // Official API 3's built-in Wenku8 tag callback uses this same route entry point.
        // Match the verified descriptor instead of hard-coding an R8 class or method name.
        controllerType.methods.single {
            java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(controllerType, Any::class.java))
        }
    }

    fun navigate(controller: Any, pageId: String) {
        val route = createExpandedRoute(checkNotNull(controller.javaClass.classLoader), pageId)
        invokeHostMethod { navigateMethod.invoke(null, controller, route) }
    }

    fun createExpandedRoute(classLoader: ClassLoader, pageId: String): Any {
        return Class.forName("io.nightfish.lightnovelreader.api.Route\$Main\$Explore\$Expanded", true, classLoader)
            .getConstructor(String::class.java)
            .newInstance(pageId)
    }
}

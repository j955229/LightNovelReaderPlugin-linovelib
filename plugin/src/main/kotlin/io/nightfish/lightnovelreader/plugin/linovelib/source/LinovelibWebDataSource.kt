package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.book.BookVolumes
import io.nightfish.lightnovelreader.api.book.ChapterContent
import io.nightfish.lightnovelreader.api.book.MutableChapterContent
import io.nightfish.lightnovelreader.api.book.Volume
import io.nightfish.lightnovelreader.api.content.builder.ContentBuilder
import io.nightfish.lightnovelreader.api.content.builder.image
import io.nightfish.lightnovelreader.api.content.builder.simpleText
import io.nightfish.lightnovelreader.api.util.Cache
import io.nightfish.lightnovelreader.api.web.WebBookDataSource
import io.nightfish.lightnovelreader.api.web.explore.ExplorePageProvider
import io.nightfish.lightnovelreader.api.web.search.SearchProvider
import io.nightfish.lightnovelreader.compat.linovelib.attachApi30ToastHiddenCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

internal val LINOVELIB_SOURCE_ID = "linovelib".hashCode()

@OptIn(ExperimentalCoroutinesApi::class)
internal fun currentRequestOwner(context: CoroutineContext): Job? = try {
    context[Job]?.parent
} catch (_: NoSuchMethodError) {
    null
} catch (_: AbstractMethodError) {
    null
}

@Suppress("unused")
class LinovelibWebDataSource internal constructor(
    private val context: Context,
    private val metadata: LinovelibMetadataStore,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics(),
    htmlLoader: (suspend (String) -> String)? = null,
    searchHtmlLoader: (suspend (String) -> LinovelibHtmlResponse)? = null,
    private val host: String = LinovelibUrls.HOST,
    readerPrompt: LinovelibSearchPrompt? = null,
    autoRecognizeReaderCaptcha: Boolean = LinovelibDataSourceConfiguration.autoRecognizeCaptcha,
    chapterResumeNowMillis: () -> Long = { System.nanoTime() / 1_000_000 }
) : WebBookDataSource {
    // Keep the host's public injection constructor unchanged.
    constructor(context: Context) : this(context, LinovelibMetadataStore())

    private val parser = LinovelibHtmlParser(host = host)
    private val scope = CoroutineScope(Dispatchers.IO)
    internal val searchDialog = LinovelibSearchDialog(context)
    // 搜索与阅读共用同一个本地识别入口；两个验证会话各自持有识别尝试与熔断状态。
    private val captchaRecognizer: ((ByteArray) -> String?)? =
        if (LinovelibDataSourceConfiguration.autoRecognizeCaptcha) ::recognizeLinovelibCaptcha else null
    private val httpClient = LinovelibHttpClient(
        host = host,
        diagnostics = diagnostics,
        searchPrompt = searchDialog,
        searchNowMillis = SystemClock::elapsedRealtime,
        searchCaptchaRecognizer = captchaRecognizer,
        readerPrompt = readerPrompt ?: searchDialog.readerPrompt,
        readerCaptchaRecognizer = if (autoRecognizeReaderCaptcha) captchaRecognizer else null
    )
    private val paragraphOrderRules = LinovelibParagraphOrderRuleStore(
        host = host,
        diagnostics = diagnostics,
        cacheFile = File(context.filesDir, "linovelib/paragraph-order-rules.tsv"),
        fetchScript = httpClient::loadScript
    )
    private val notifyUser: (String) -> Unit = { message ->
        showNotification(message)
    }
    private val unsupportedOrderNotifier = LinovelibUnsupportedOrderNotifier(
        showMessage = { message, onHidden -> showNotification(message, onHidden) }
    )
    private val chapters = LinovelibChapterLoader(
        parser = parser,
        diagnostics = diagnostics,
        loadPage = httpClient::loadChapterPage,
        host = host,
        paragraphOrderRules = paragraphOrderRules,
        isReaderVerificationCancelled = httpClient::isReaderVerificationCancelled,
        loadChapterPage = { url, attempts, owner, chapter ->
            httpClient.loadChapterPage(url, attempts, owner, chapter)
        },
        interruptedNowMillis = chapterResumeNowMillis
    )

    init {
        searchDialog.onUnloadListener = {
            httpClient.clearCancelledReaderOwners()
            unsupportedOrderNotifier.clearOwners()
        }
    }

    private fun showNotification(message: String, onHidden: (() -> Unit)? = null) {
        val hiddenFired = AtomicBoolean(false)
        val notifyHidden: () -> Unit = {
            if (onHidden != null && hiddenFired.compareAndSet(false, true)) {
                onHidden()
            }
        }
        val posted = runCatching {
            val appContext = context.applicationContext ?: context
            Handler(Looper.getMainLooper()).post {
                val shown = runCatching {
                    val toast = Toast.makeText(appContext, message, Toast.LENGTH_LONG)
                    if (onHidden != null && Build.VERSION.SDK_INT >= 30) {
                        attachApi30ToastHiddenCallback(toast, notifyHidden)
                    }
                    toast.show()
                }.isSuccess
                if (!shown) {
                    notifyHidden()
                }
            }
        }.onFailure(Throwable::rethrowIfCancellation).getOrDefault(false)
        if (!posted) {
            notifyHidden()
        }
    }

    internal fun cancelledReaderOwnerCount(): Int = httpClient.cancelledReaderOwnerCount()

    internal fun hasCancelledReaderOwner(owner: Job): Boolean = httpClient.hasCancelledReaderOwner(owner)
    private val loadHtml = htmlLoader ?: httpClient::loadHtml
    private val details = LinovelibBookDetails(
        loadHtml, parser, host = host, metadata = metadata
    )
    private var offlineProbeJob: Job? = null
    override val permits: Int = 1
    override val cache: Cache = Cache(
        maxCountEachType = LinovelibDataSourceConfiguration.cacheEntriesPerType,
        timeout = LinovelibDataSourceConfiguration.cacheTimeoutMillis
    )
    override val id: Int = LINOVELIB_SOURCE_ID
    // 阅读器按 ID 分别缓存首页和详情入口，重新启用后两者可能来自不同实例。
    @Volatile internal var reenabledSource: (() -> WebBookDataSource?)? = null
    private val currentSource get() = reenabledSource?.invoke()?.takeIf { it !== this && it.id == id }
    override val offLine: Boolean get() = currentSource?.offLine ?: httpClient.isOffLineFlow.value
    override val isOffLineFlow: StateFlow<Boolean> get() = currentSource?.isOffLineFlow ?: httpClient.isOffLineFlow
    private val linovelibSearchProvider = LinovelibSearchProvider(
        searchHtmlLoader ?: httpClient::loadSearchPage,
        parser,
        diagnostics,
        metadata,
        details,
        host = host,
        onPartialPageError = notifyUser
    )
    override val searchProvider: SearchProvider
        get() = currentSource?.searchProvider ?: linovelibSearchProvider
    private val linovelibExplorePageProvider = LinovelibExplorePageProvider(
        loadHtml,
        parser,
        { searchProvider.searchRelated(it) },
        host,
        metadata,
        loadHomepageRows = { httpClient.loadHomepageRows(allowCached = true) },
        reenabledPages = {
            val current = currentSource?.explorePageProvider as? ExplorePageProvider.DefaultExplorePageProvider
            current?.exploreExpandedPageDataSourceMap.orEmpty()
        },
        diagnostics = diagnostics,
        refreshHomepageRows = { httpClient.loadHomepageRows(allowCached = false) }
    )
    override val explorePageProvider: ExplorePageProvider get() = linovelibExplorePageProvider
    private val imageStore = LinovelibImageStore(
        directory = File(context.filesDir, "linovelib/chapter-images"),
        diagnostics = diagnostics
    )
    override val imageHeader: Map<String, String> = mapOf(
        "User-Agent" to LINOVELIB_CONTENT_USER_AGENT,
        "Referer" to host,
        "Accept" to "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
    )

    @Synchronized
    override fun onLoad() {
        if (offlineProbeJob?.isActive == true) return
        offlineProbeJob = scope.launch {
            httpClient.checkStartupOffline()
        }
    }

    override suspend fun isOffLine(): Boolean {
        currentSource?.let { return it.isOffLine() }
        return httpClient.checkOffline()
    }

    override suspend fun getBookInformation(id: String): BookInformation {
        currentSource?.let { return it.getBookInformation(id) }
        return withContext(Dispatchers.IO) {
            runCatching {
                val redirected = metadata.takeSearchRedirect(id)
                if (redirected != null) {
                    diagnostics.info("BOOK_DETAIL_REUSE", mapOf("source" to "search-redirect", "bookId" to id))
                }
                (redirected ?: details.fetch(id))?.toMutableBookInformation()
            }.onFailure { error ->
                error.rethrowIfCancellation()
                diagnostics.error("BOOK_ERROR", error, mapOf("bookId" to id))
            }.getOrNull()?.takeUnless(BookInformation::isEmpty)
                ?: BookInformation.empty(id)
        }
    }

    override suspend fun getBookVolumes(id: String): BookVolumes {
        currentSource?.let { return it.getBookVolumes(id) }
        return withContext(Dispatchers.IO) {
            runCatching {
                parser.parseCatalog(id, loadHtml(LinovelibUrls.catalog(host, id)))
                    .also(metadata::rememberCatalog)
                    .toBookVolumes()
            }.getOrElse { error ->
                error.rethrowIfCancellation()
                diagnostics.error("CATALOG_ERROR", error, mapOf("bookId" to id))
                BookVolumes.empty(id)
            }
        }
    }

    override suspend fun getChapterContent(
        chapterId: String,
        bookId: String
    ): ChapterContent {
        currentSource?.let { return it.getChapterContent(chapterId, bookId) }
        val websiteChapterId = LinovelibChapterIds.forWebsite(chapterId)
        if (bookId.isBlank() || websiteChapterId.isBlank()) {
            currentCoroutineContext().ensureActive()
            return ChapterContent.empty(LinovelibChapterIds.forApp(chapterId))
        }
        val requestOwner = currentRequestOwner(currentCoroutineContext())
        return withContext(Dispatchers.IO) {
            runCatching {
                imageStore.withBatch { batch ->
                    chapters.load(
                        chapterId = chapterId,
                        bookId = bookId,
                        onPageBlocks = batch::prefetch,
                        requestOwner = requestOwner
                    ) { it.toChapterContent { blocks -> batch.localize(blocks, failOnTemporaryFailure = true) } }
                }
            }.getOrElse { error ->
                error.rethrowIfCancellation()
                if (error is UnsupportedParagraphOrderScriptException) {
                    val chapterKey = ReaderChapterKey(bookId, LinovelibChapterIds.forWebsite(chapterId))
                    unsupportedOrderNotifier.notify(error, requestOwner, chapterKey)
                }
                if (error !is ReaderVerificationCancelled || !error.suppressed) {
                    diagnostics.error(
                        "CHAPTER_ERROR",
                        error,
                        mapOf("bookId" to bookId, "chapterId" to chapterId)
                    )
                }
                ChapterContent.empty(LinovelibChapterIds.forApp(chapterId))
            }
        }
    }

    override suspend fun getCoverUriInVolume(
        bookId: String,
        volume: Volume,
        volumeChapterContentMap: MutableMap<String, ChapterContent>,
        context: Context
    ): Uri? {
        currentSource?.let {
            return it.getCoverUriInVolume(bookId, volume, volumeChapterContentMap, context)
        }
        return withContext(Dispatchers.IO) {
            val firstChapter = volume.chapters.firstOrNull() ?: return@withContext null
            val coverUrl = metadata.volumeCover(bookId, firstChapter.id) ?: return@withContext null
            val startedAt = System.nanoTime()
            val cover = runCatching {
                imageStore.localize(listOf(ParsedContentBlock.Image(coverUrl)), failOnTemporaryFailure = false)
            }.onFailure(Throwable::rethrowIfCancellation).getOrNull()?.firstOrNull()
                ?: return@withContext null
            diagnostics.info(
                "VOLUME_COVER",
                linkedMapOf(
                    "bookId" to bookId,
                    "firstChapterId" to firstChapter.id,
                    "url" to coverUrl,
                    "elapsedMs" to elapsedMilliseconds(startedAt)
                )
            )
            Uri.parse((cover as ParsedContentBlock.Image).url)
        }
    }

    internal fun openRelatedPage(tag: String, navController: Any?) {
        if (tag.isBlank()) return
        val current = currentSource
        if (current != null && metadata.relatedTarget(tag.trim()) == null) {
            invokeHostMethod { LinovelibHostDataSource.tagClickMethod.invoke(current, tag, navController) }
            return
        }
        val pageId = linovelibExplorePageProvider.registerRelatedPage(tag)
        diagnostics.info("RELATED_NAV_START", mapOf("pageId" to pageId))
        LinovelibRelatedNavigation.navigate(checkNotNull(navController), pageId)
        diagnostics.info("RELATED_NAV_DONE", mapOf("mode" to "route", "pageId" to pageId))
    }

    private suspend fun ParsedChapterContent.toChapterContent(
        localizeImages: suspend (List<ParsedContentBlock>) -> List<ParsedContentBlock>
    ): ChapterContent {
        val localizedBlocks = localizeImages(LinovelibContentFormatter.format(blocks))
        val content = ContentBuilder().apply {
            localizedBlocks.forEach { block ->
                when (block) {
                    is ParsedContentBlock.Text -> simpleText(block.text)
                    is ParsedContentBlock.Image -> image(Uri.parse(block.url))
                }
            }
        }.build()

        return MutableChapterContent(
            id = id,
            title = title,
            content = content,
            lastChapter = previousChapterId,
            nextChapter = nextChapterId
        )
    }
}

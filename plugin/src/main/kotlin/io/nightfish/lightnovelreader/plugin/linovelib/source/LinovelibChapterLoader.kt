package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.URI

private const val MAX_CHAPTER_PAGES = 100

internal class LinovelibChapterLoader(
    private val parser: LinovelibHtmlParser,
    private val diagnostics: LinovelibDiagnostics,
    private val loadPage: suspend (String, Int) -> LinovelibHttpResponse,
    private val host: String = LinovelibUrls.HOST,
    private val paragraphOrderRules: LinovelibParagraphOrderRuleStore = LinovelibParagraphOrderRuleStore(
        host = host,
        diagnostics = diagnostics
    ),
    private val isReaderVerificationCancelled: (Job?, ReaderChapterKey) -> Boolean = { _, _ -> false },
    private val loadChapterPage: (suspend (String, Int, Job?, ReaderChapterKey?) -> LinovelibHttpResponse)? = null,
    interruptedNowMillis: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private enum class Recovery { AVAILABLE, RETRYING, USED }

    private sealed interface Progress {
        val pageCount: Int
    }

    private data class PendingPages(
        val pages: List<ParsedChapterContent>,
        val visitedUrls: Set<URI>,
        val nextUrl: URI,
        val recovery: Recovery
    ) : Progress {
        override val pageCount get() = pages.size
    }

    private data class PendingImages(
        val chapter: ParsedChapterContent,
        override val pageCount: Int,
        val reachedEnd: Boolean
    ) : Progress

    private val interrupted = LinovelibRecentPages<Progress>(nowMillis = interruptedNowMillis)

    private fun canResume(
        error: Exception,
        expected: LinovelibUrls.ChapterPath,
        isScriptFetch: Boolean = false
    ): Boolean = when (error) {
        is CancellationException,
        is ReaderVerificationCancelled,
        is ReaderVerificationRequiredException -> true
        is LinovelibHttpStatusException ->
            LinovelibRequestPolicy.isTemporaryHttpFailure(error.statusCode) && (
                isScriptFetch ||
                    if (error.isReaderVerification) {
                        runCatching { LinovelibUrls.chapterPath(URI(error.actualFinalUrl)) }
                            .getOrNull()
                            ?.let { it == expected }
                            ?: true
                    } else {
                        runCatching { LinovelibUrls.chapterPath(URI(error.finalUrl)) }.getOrNull() == expected
                    }
                )
        is MalformedURLException, is ProtocolException -> false
        else -> error is IOException
    }

    suspend fun <T> load(
        chapterId: String,
        bookId: String,
        onPageBlocks: ((List<ParsedContentBlock>) -> Unit)? = null,
        requestOwner: Job? = null,
        finish: suspend (ParsedChapterContent) -> T
    ): T {
        currentCoroutineContext().ensureActive()
        val startedAt = System.nanoTime()
        val websiteChapterId = LinovelibChapterIds.forWebsite(chapterId)
        val chapterKey = ReaderChapterKey(bookId, websiteChapterId)
        if (isReaderVerificationCancelled(requestOwner, chapterKey)) {
            diagnostics.info("READER_VERIFICATION", linkedMapOf("outcome" to "suppressed"))
            throw ReaderVerificationCancelled(suppressed = true)
        }
        // 首页地址同时包含书号和原站章号，新旧格式的章节编号共用进度。
        val firstUrl = LinovelibUrls.chapter(host, bookId, websiteChapterId)
        val saved = interrupted.take(firstUrl)
        if (saved != null) {
            diagnostics.info(
                "CHAPTER_RESUME",
                linkedMapOf(
                    "bookId" to bookId,
                    "chapterId" to chapterId,
                    "stage" to if (saved is PendingImages) "images" else "pages",
                    "pages" to saved.pageCount
                )
            )
        }
        val ready = when (saved) {
            is PendingImages -> saved
            is PendingPages -> readPages(firstUrl, bookId, websiteChapterId, chapterKey, requestOwner, saved, startedAt, onPageBlocks)
            null -> readPages(firstUrl, bookId, websiteChapterId, chapterKey, requestOwner, null, startedAt, onPageBlocks)
        }
        try {
            currentCoroutineContext().ensureActive()
            val result = finish(ready.chapter)
            currentCoroutineContext().ensureActive()
            return result
        } catch (cancelled: CancellationException) {
            // 只保留解析结果，已落盘的插图由图片存储自己复用。触顶或循环不算正常结束。
            if (ready.reachedEnd) interrupted.remember(firstUrl, ready)
            diagnostics.info(
                "CHAPTER_CANCEL",
                linkedMapOf(
                    "bookId" to bookId,
                    "chapterId" to LinovelibChapterIds.forApp(websiteChapterId),
                    "stage" to "images",
                    "pages" to ready.pageCount,
                    "resumable" to ready.reachedEnd,
                    "elapsedMs" to elapsedMilliseconds(startedAt)
                )
            )
            throw cancelled
        } catch (failure: TemporaryImageDownloadException) {
            // 临时插图失败保留已取齐的网页正文；已成功的插图已落盘，30 秒内重试只补失败图。
            if (ready.reachedEnd) interrupted.remember(firstUrl, ready)
            diagnostics.info(
                "CHAPTER_IMAGE_FAILURE",
                linkedMapOf(
                    "bookId" to bookId,
                    "chapterId" to LinovelibChapterIds.forApp(websiteChapterId),
                    "failed" to failure.failedCount,
                    "pages" to ready.pageCount,
                    "resumable" to ready.reachedEnd,
                    "elapsedMs" to elapsedMilliseconds(startedAt)
                )
            )
            throw failure
        }
    }

    private suspend fun readPages(
        firstUrl: String,
        bookId: String,
        websiteChapterId: String,
        chapterKey: ReaderChapterKey,
        requestOwner: Job?,
        saved: PendingPages?,
        startedAt: Long,
        onPageBlocks: ((List<ParsedContentBlock>) -> Unit)?
    ): PendingImages {
        val chapterId = LinovelibChapterIds.forApp(websiteChapterId)
        val expectedChapter = LinovelibUrls.ChapterPath(bookId, websiteChapterId)
        val pages = saved?.pages?.toMutableList() ?: mutableListOf()
        val visitedUrls = saved?.visitedUrls?.toMutableSet() ?: mutableSetOf()
        var nextUrl = saved?.nextUrl ?: LinovelibUrls.chapterPageUri(firstUrl)
        var recovery = saved?.recovery ?: Recovery.AVAILABLE
        var reachedEnd = false
        // 新调用有独立的 HTTP 尝试次数。原站的补取标记跟随整章，冷却仍由请求队列保留。
        var previousAttempts = 0
        // 续取剩余网页期间同步预下已解析前页中的插图，缩短整章末尾等待。
        if (onPageBlocks != null) {
            pages.forEach { onPageBlocks(it.blocks) }
        }
        diagnostics.info(
            "CHAPTER_START",
            linkedMapOf(
                "bookId" to bookId,
                "chapterId" to chapterId,
                "websiteChapterId" to websiteChapterId,
                "url" to nextUrl
            )
        )

        fun handleInterruptedFetch(error: Exception, isScriptFetch: Boolean): Nothing {
            // 只在取网页或规则脚本的临时失败与取消时保留进度。解析异常、错误跳转、不支持规则和明确缺页都不能变成缓存。
            val resumable = pages.isNotEmpty() && canResume(error, expectedChapter, isScriptFetch)
            if (resumable) {
                interrupted.remember(firstUrl, PendingPages(pages.toList(), visitedUrls.toSet(), nextUrl, recovery))
            }
            if (error is CancellationException) {
                diagnostics.info(
                    "CHAPTER_CANCEL",
                    linkedMapOf(
                        "bookId" to bookId,
                        "chapterId" to chapterId,
                        "stage" to "pages",
                        "pages" to pages.size,
                        "resumable" to resumable,
                        "elapsedMs" to elapsedMilliseconds(startedAt)
                    )
                )
            }
            throw error
        }

        while (true) {
            if (pages.size >= MAX_CHAPTER_PAGES) {
                diagnostics.info("CHAPTER_STOP", mapOf("reason" to "page-limit", "pages" to pages.size))
                break
            }
            if (nextUrl in visitedUrls) {
                diagnostics.info(
                    "CHAPTER_STOP",
                    mapOf("reason" to "repeated-url", "pages" to pages.size, "url" to nextUrl)
                )
                break
            }
            val response = try {
                currentCoroutineContext().ensureActive()
                val loadWithOwner = loadChapterPage
                if (loadWithOwner != null) {
                    loadWithOwner(nextUrl.toString(), previousAttempts, requestOwner, chapterKey)
                } else {
                    loadPage(nextUrl.toString(), previousAttempts)
                }
            } catch (error: Exception) {
                handleInterruptedFetch(error, isScriptFetch = false)
            }
            val finalUrl = LinovelibUrls.chapterPageUri(response.finalUrl)
            require(LinovelibUrls.chapterPath(finalUrl) == expectedChapter) {
                "Unexpected Linovelib chapter page: $finalUrl"
            }
            if (finalUrl in visitedUrls) {
                // 补取或续取时跳回之前保存的页面，不能把已知不完整的内容交给宿主。
                require(recovery != Recovery.RETRYING && finalUrl !in saved?.visitedUrls.orEmpty()) {
                    "Incomplete Linovelib chapter page: $nextUrl"
                }
                diagnostics.info(
                    "CHAPTER_STOP",
                    mapOf("reason" to "repeated-url", "pages" to pages.size, "url" to finalUrl)
                )
                break
            }
            val prepared = parser.prepareChapterContent(websiteChapterId, response.html, finalUrl.toString())
            if (prepared.loadFailed) {
                // 仅在原站明确提示正文加载失败时补一次，沿用本页已消耗的 HTTP 尝试次数。
                require(recovery == Recovery.AVAILABLE && response.attempts < LinovelibRequestPolicy.maxPageAttempts) {
                    "Incomplete Linovelib chapter page: $finalUrl"
                }
                recovery = Recovery.RETRYING
                previousAttempts = response.attempts
                diagnostics.info("CHAPTER_PAGE_RETRY", mapOf("page" to pages.size + 1, "attempts" to previousAttempts))
                continue
            }
            val orderRule = try {
                paragraphOrderRules.resolve(prepared, finalUrl.toString())
            } catch (error: Exception) {
                handleInterruptedFetch(error, isScriptFetch = true)
            }
            val page = prepared.finish(orderRule)
            if (recovery == Recovery.RETRYING) recovery = Recovery.USED
            previousAttempts = 0
            visitedUrls.add(nextUrl)
            visitedUrls.add(finalUrl)
            pages.add(page)
            val candidate = LinovelibUrls.resolveChapterLink(finalUrl, page.nextPageUrl)
            val candidateChapterId = page.nextChapterId
            val isSameChapterPage = candidate != null && candidateChapterId == websiteChapterId
            val textBlocks = page.blocks.filterIsInstance<ParsedContentBlock.Text>()
            diagnostics.info(
                "CHAPTER_PAGE",
                linkedMapOf(
                    "page" to pages.size,
                    "url" to nextUrl,
                    "blocks" to page.blocks.size,
                    "textBlocks" to textBlocks.size,
                    "textChars" to textBlocks.sumOf { it.text.length },
                    "images" to page.blocks.count { it is ParsedContentBlock.Image },
                    "nextUrl" to candidate,
                    "nextId" to candidateChapterId,
                    "sameChapterPage" to isSameChapterPage
                )
            )
            if (!isSameChapterPage) {
                reachedEnd = true
                diagnostics.info(
                    "CHAPTER_STOP",
                    mapOf(
                        "reason" to if (candidate == null) "no-next-url" else "next-chapter",
                        "pages" to pages.size,
                        "nextUrl" to candidate,
                        "nextId" to candidateChapterId
                    )
                )
                break
            }
            // 本章还有后续网页时提前异步下本页插图，与下一页 HTTP 请求重叠。
            onPageBlocks?.invoke(page.blocks)
            nextUrl = candidate
        }

        val first = pages.first()
        val last = pages.last()
        val previousId = first.previousChapterId.takeUnless { it == websiteChapterId }.orEmpty()
        val nextId = last.nextChapterId.takeUnless { it == websiteChapterId }.orEmpty()
        diagnostics.info(
            "CHAPTER_DONE",
            linkedMapOf(
                "bookId" to bookId,
                "chapterId" to chapterId,
                "websiteChapterId" to websiteChapterId,
                "pages" to pages.size,
                "blocks" to pages.sumOf { it.blocks.size },
                "textChars" to pages.sumOf { page ->
                    page.blocks.filterIsInstance<ParsedContentBlock.Text>().sumOf { it.text.length }
                },
                "images" to pages.sumOf { page -> page.blocks.count { it is ParsedContentBlock.Image } },
                "previousId" to previousId,
                "nextId" to nextId,
                "elapsedMs" to elapsedMilliseconds(startedAt)
            )
        )
        val chapter = ParsedChapterContent(
            id = chapterId,
            title = first.title,
            previousChapterId = LinovelibChapterIds.forApp(previousId),
            nextChapterId = LinovelibChapterIds.forApp(nextId),
            nextPageUrl = last.nextPageUrl,
            blocks = pages.flatMap { it.blocks }
        )
        return PendingImages(chapter, pages.size, reachedEnd)
    }
}

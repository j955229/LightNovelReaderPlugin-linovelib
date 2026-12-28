package io.nightfish.lightnovelreader.plugin.linovelib.source

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URI
import java.time.LocalDate
import java.util.Locale

internal data class ParsedBookInformation(
    val id: String,
    val title: String,
    val subtitle: String,
    val coverUrl: String,
    val author: String,
    val description: String,
    val tags: List<String>,
    val publishingHouse: String,
    val wordCount: Int,
    val lastUpdated: LocalDate,
    val isComplete: Boolean,
    val authorUrl: String = "",
    val relatedLinks: Map<String, String> = emptyMap()
)

internal data class ParsedCatalog(
    val bookId: String,
    val volumes: List<ParsedVolume>
)

internal data class ParsedVolume(
    val title: String,
    val chapters: List<ParsedChapter>,
    val coverUrl: String? = null
)

internal data class ParsedChapter(
    val id: String,
    val title: String
)

internal data class ParsedChapterContent(
    val id: String,
    val title: String,
    val previousChapterId: String,
    val nextChapterId: String,
    val nextPageUrl: String,
    val blocks: List<ParsedContentBlock>,
    val loadFailed: Boolean = false
)

internal data class ParsedExploreRow(
    val title: String,
    val books: List<ParsedExploreBook>,
    val expandedUrl: String? = null
)

internal data class ParsedExploreBook(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val publishingHouse: String = "",
    val wordCount: Int = 0,
    val isComplete: Boolean = false
)

internal data class ParsedListPage(
    val books: List<ParsedExploreBook>,
    val lastPage: Int,
    val nextPageUrl: String?
)

internal sealed class ParsedContentBlock {
    data class Text(val text: String) : ParsedContentBlock()
    data class Image(val url: String) : ParsedContentBlock()
}

internal class PreparedChapterPage(
    val loadFailed: Boolean,
    val nonEmptyParagraphCount: Int,
    val inlineRuleScript: String?,
    val candidateScriptUrls: List<String>,
    val hasExternalScripts: Boolean,
    private val buildContent: (LinovelibParagraphOrderRule) -> ParsedChapterContent
) {
    fun finish(rule: LinovelibParagraphOrderRule = LinovelibParagraphOrder.BUILTIN_RULE): ParsedChapterContent =
        buildContent(rule)
}

internal class LinovelibHtmlParser(
    private val host: String = LinovelibUrls.HOST
) {
    fun parseBookInformation(id: String, html: String): ParsedBookInformation {
        val document = Jsoup.parse(html, host)
        val metaText = document.select(".book-detail-info .book-meta.book-layout-inline")
            .joinToString(" ") { it.text() }
        val tagElements = document.select(".tag-small-group .tag-small")
        val relatedTagElements = tagElements.filterNot { it.hasClass("gray") }
        val tags = mutableListOf<String>()
        val publishingHouse = tagElements
            .firstOrNull { it.hasClass("orange") }
            ?.text()
            .orEmpty()

        val authorElement = document.selectFirst(".authorname a")
        val author = authorElement?.text().orEmpty()
        val authorUrl = authorElement?.absUrl("href").orEmpty()
            .let(::normalizeUrl)
        val relatedLinks = buildMap {
            relatedTagElements.forEach { element ->
                val tag = element.text().trim()
                if (tag.isEmpty()) return@forEach
                if (!element.hasClass("orange")) tags += tag
                val link = element.selectFirst("a[href]") ?: return@forEach
                val target = link.absUrl("href").let(::normalizeUrl)
                if (target.isNotEmpty()) put(tag, target)
            }
        }

        return ParsedBookInformation(
            id = id,
            title = document.selectFirst(".book-title")?.text().orEmpty(),
            subtitle = document.selectFirst(".backupname span")?.text().orEmpty(),
            coverUrl = normalizeUrl(document.selectFirst("meta[property=\"og:image\"]")?.attr("content").orEmpty()),
            author = author,
            description = document.selectFirst("#bookSummary content")
                ?.let(::htmlWithBreaksToText)
                .orEmpty(),
            tags = tags,
            publishingHouse = publishingHouse,
            wordCount = parseWordCount(metaText),
            lastUpdated = parseLastUpdated(
                document.selectFirst(".book-status")?.text().orEmpty()
            ),
            isComplete = STATUS_COMPLETE.containsMatchIn(metaText),
            authorUrl = authorUrl,
            relatedLinks = relatedLinks
        )
    }

    fun parseCatalog(bookId: String, html: String): ParsedCatalog {
        val document = Jsoup.parse(html, host)
        val volumes = document.select("#volumes .catalog-volume")
            .mapNotNull { volume ->
                val title = volume.selectFirst(".chapter-bar h3")?.text().orEmpty()
                if (title.isEmpty()) return@mapNotNull null
                val chapters = volume.select(".jsChapter a")
                    .mapNotNull { chapter ->
                        val href = chapter.attr("href")
                        val chapterId = chapterIdFromHref(href) ?: return@mapNotNull null
                        val chapterTitle = chapter.selectFirst(".chapter-index")?.text().orEmpty()
                        ParsedChapter(chapterId, chapterTitle)
                    }
                val coverUrl = volume.selectFirst(".volume-cover img[data-src]")
                    ?.attr("data-src")
                    ?.let(::normalizeUrl)
                    ?.takeIf(String::isNotEmpty)
                ParsedVolume(title, chapters, coverUrl)
            }
        return ParsedCatalog(bookId, volumes)
    }

    fun parseChapterContent(
        chapterId: String,
        html: String,
        baseUrl: String,
        rule: LinovelibParagraphOrderRule = LinovelibParagraphOrder.BUILTIN_RULE
    ): ParsedChapterContent = prepareChapterContent(chapterId, html, baseUrl).finish(rule)

    fun prepareChapterContent(
        chapterId: String,
        html: String,
        baseUrl: String
    ): PreparedChapterPage {
        val document = Jsoup.parse(html, baseUrl)
        val content = requireNotNull(document.selectFirst("#acontent")) {
            "Unrecognized Linovelib chapter page: $baseUrl"
        }
        val base = LinovelibUrls.chapterPageUri(baseUrl)
        val scripts = document.select("script")
        val inlineRuleScript = scripts
            .firstOrNull { script ->
                !script.hasAttr("src") &&
                    script.data().contains(LinovelibParagraphOrderScriptParser.RULES_BEGIN_MARKER)
            }
            ?.data()
        val (candidateScriptUrls, hasExternalScripts) = extractCandidateRuleScripts(scripts, base)
        val readParams = scripts.joinToString("\n") { it.data() }
        val orderChapterId = readParamChapterId(readParams) ?: chapterId
        val rawElements = content.children()
        // 原站会用 HTTP 200 返回截断的正文。按网页原顺序检查末段，避免误判脚本和页脚。
        // 提示后可能还有空段落或 &nbsp;。纯插图段落仍是有效内容。
        val lastParagraph = rawElements.lastOrNull {
            it.normalName() == "p" && !it.hasClass("cgo") &&
                (it.text().isNotBlank() || it.selectFirst("img") != null)
        }?.text().orEmpty().trimEnd()
        val loadFailed = lastParagraph.endsWith("（內容加載失敗！請刷新或更換瀏覽器）") ||
            lastParagraph.endsWith("（内容加载失败！请刷新或更换浏览器）")
        val paragraphPositions = rawElements.indices.filter { index ->
            isReorderableParagraph(rawElements[index])
        }

        return PreparedChapterPage(
            loadFailed = loadFailed,
            nonEmptyParagraphCount = paragraphPositions.size,
            inlineRuleScript = inlineRuleScript,
            candidateScriptUrls = candidateScriptUrls,
            hasExternalScripts = hasExternalScripts
        ) { rule ->
            // 先按浏览器原始 #acontent 子节点恢复段落顺序，再移除广告与脚本节点，避免计数偏差。
            val orderedElements = restoreParagraphs(orderChapterId, rawElements, paragraphPositions, rule)
            val blocks = orderedElements
                .filterNot(::isRemovedChapterElement)
                .flatMap { element ->
                    element.select(REMOVED_CHAPTER_SELECTOR).remove()
                    parseContentBlocks(element)
                }
            val previousUrl = readParamUrl(readParams, PREVIOUS_URL)
            val nextUrl = readParamUrl(readParams, NEXT_URL)
            val bookId = LinovelibUrls.chapterPath(base)?.bookId
            fun linkedChapterId(href: String): String {
                // 邻章编号允许缺失。正文通过完整性检查后，取章循环会严格解析下一页地址。
                val link = runCatching { LinovelibUrls.resolveChapterLink(base, href) }.getOrNull() ?: return ""
                val target = LinovelibUrls.chapterPath(link) ?: return ""
                return target.chapterId.takeIf { target.bookId == bookId }.orEmpty()
            }

            ParsedChapterContent(
                id = chapterId,
                title = document.selectFirst("#atitle")?.text().orEmpty(),
                previousChapterId = linkedChapterId(previousUrl),
                nextChapterId = linkedChapterId(nextUrl),
                nextPageUrl = nextUrl,
                blocks = blocks,
                loadFailed = loadFailed
            )
        }
    }

    private fun restoreParagraphs(
        chapterId: String,
        elements: List<Element>,
        positions: List<Int>,
        rule: LinovelibParagraphOrderRule
    ): List<Element> {
        val restoredParagraphs = LinovelibParagraphOrder.restore(
            chapterId = chapterId,
            shuffled = positions.map(elements::get),
            rule = rule
        )
        return elements.toMutableList().apply {
            positions.forEachIndexed { paragraphIndex, elementIndex ->
                this[elementIndex] = restoredParagraphs[paragraphIndex]
            }
        }
    }

    private fun isReorderableParagraph(element: Element): Boolean =
        element.normalName() == "p" && element.html().any { !it.isJsWhitespace() }

    private fun isRemovedChapterElement(element: Element): Boolean =
        element.hasClass("cgo") || element.normalName() in REMOVED_CHAPTER_TAGS

    private fun extractCandidateRuleScripts(
        scripts: List<Element>,
        base: URI
    ): Pair<List<String>, Boolean> {
        val primary = mutableListOf<String>()
        val secondary = mutableListOf<String>()
        var hasExternalSameOrigin = false
        for (script in scripts) {
            val src = script.attr("src").trim()
            if (src.isEmpty()) continue
            val resolved = runCatching { LinovelibUrls.resolveChapterLink(base, src) }.getOrNull() ?: continue
            hasExternalSameOrigin = true
            val path = resolved.rawPath.orEmpty().lowercase(Locale.ROOT)
            val fileName = path.substringAfterLast('/')
            if (!fileName.endsWith(".js")) continue
            if (path.startsWith("/cdn-cgi/") || path.startsWith("/comment/")) continue
            if (isKnownStaticScript(fileName)) continue
            val url = resolved.toString()
            if (path.startsWith("/themes/") && !fileName.startsWith("readtools")) {
                primary += url
            } else {
                secondary += url
            }
        }
        return (primary + secondary).distinct() to hasExternalSameOrigin
    }

    private fun isKnownStaticScript(fileName: String): Boolean =
        fileName.startsWith("jquery") ||
            fileName.startsWith("lazysizes") ||
            fileName in KNOWN_STATIC_SCRIPTS

    private fun readParamChapterId(script: String): String? =
        READ_PARAM_CHAPTER_ID.find(script)?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }

    private fun Char.isJsWhitespace(): Boolean = when (this) {
        '\t', '\n', '\u000B', '\u000C', '\r', ' ',
        '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF' -> true
        in '\u2000'..'\u200A' -> true
        else -> false
    }

    fun parseExploreRows(html: String): List<ParsedExploreRow> {
        val document = Jsoup.parse(html, host)
        return document.select(".module")
            .flatMap { module ->
                val rankingTabs = module.selectFirst(".module-tab.rank")
                val wenkuTabs = module.select(
                    ".module-tab.sort, .module-tab.sort1, .module-tab.sort2, .module-tab.sort3"
                )
                val sections = when {
                    rankingTabs != null -> rankingTabs.select(".btn-tab")
                        .zip(module.select(".module-slide.rank > .module-slide-ol"))
                    wenkuTabs.isNotEmpty() -> wenkuTabs.flatMap { tabs ->
                        tabs.select(".btn-tab")
                            .zip(tabs.nextElementSibling()?.select(".module-slide-ol").orEmpty())
                    }
                    else -> listOf(module.selectFirst(".module-title") to module)
                }
                sections.mapNotNull { (heading, content) ->
                    val title = heading?.text()?.trim().orEmpty()
                    if (title.isEmpty()) return@mapNotNull null
                    // Rankings share one More link; the wenku /sort/ link is a category index.
                    val expandedUrl = if (rankingTabs == null || heading?.hasClass("active") == true) {
                        expandedListUrl(module, ".module-header a.module-header-btn[href]")
                    } else null
                    val defaultComplete = isCompletedListUrl(expandedUrl)
                    val books = content
                        .select("a.module-slide-a[href], a.book-layout[href]")
                        .mapNotNull { parseExploreBook(it, defaultComplete) }
                        .distinctBy { it.id }
                    if (books.isEmpty()) null else ParsedExploreRow(title, books, expandedUrl)
                }
            }
    }

    fun parseRankingRows(html: String): List<ParsedExploreRow> {
        val document = Jsoup.parse(html, host)
        return document.select(".category-list")
            .mapNotNull { category ->
                val title = category.selectFirst(".fl-header-l")?.text()?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null
                val expandedUrl = expandedListUrl(category, "a.fl-header[href], a.fl-content-li-more[href]")
                val defaultComplete = isCompletedListUrl(expandedUrl)
                val books = category.select(".fl-content a[href*=/novel/]")
                    .mapNotNull { parseExploreBook(it, defaultComplete) }
                    .distinctBy { it.id }
                if (books.isEmpty()) null else ParsedExploreRow(title, books, expandedUrl)
            }
    }

    /** Null means unrecognized; an empty book list means a recognized empty page. */
    fun parseListPage(html: String, baseUrl: String = host): ParsedListPage? {
        val document = Jsoup.parse(html, baseUrl)
        val defaultComplete = isCompletedListUrl(baseUrl)
        val books = document.select("a.book-layout[href]")
            .mapNotNull { parseExploreBook(it, defaultComplete) }
            .distinctBy { it.id }
        if (books.isEmpty()) {
            val list = document.selectFirst("ol.book-ol") ?: return null
            // Candidate rows without usable book information are not an empty result.
            if (list.select(".book-li, a[href*=/novel/]").isNotEmpty()) return null
        }
        val nextPageUrl = document.selectFirst("#pagelink a.next[href]")
            ?.takeIf { link ->
                val href = link.attr("href").trim()
                href.isNotEmpty() && !href.startsWith("#")
            }
            ?.absUrl("href")
            ?.takeIf { it.isNotEmpty() }
        return ParsedListPage(books, parseLastPage(document), nextPageUrl)
    }

    private fun expandedListUrl(element: Element, selector: String): String? {
        val candidates = element.select(selector).asSequence()
            .mapNotNull { link -> runCatching { URI(link.absUrl("href")) }.getOrNull() }
            .iterator()
        if (!candidates.hasNext()) return null
        val expectedOrigin = URI(host)
        return candidates.asSequence().firstOrNull { url ->
            val rawPath = url.rawPath ?: return@firstOrNull false
            isSameOrigin(url, expectedOrigin) &&
                (isValidWenkuPath(rawPath) || rawTopPagePath(url) != null)
        }?.toString()
    }

    private fun isCompletedListUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val rawPath = rawTopPagePath(uri) ?: return false
        if (!rawPath.startsWith("/topfull/")) return false
        val origin = runCatching { URI(host) }.getOrNull() ?: return false
        return isSameOrigin(uri, origin)
    }

    private fun isValidWenkuPath(rawPath: String): Boolean =
        rawPath.startsWith("/wenku/") &&
            !ENCODED_PATH_TRAVERSAL.containsMatchIn(rawPath) &&
            rawPath.split('/').none { it == "." || it == ".." }

    private fun rawTopPagePath(uri: URI): String? {
        val rawPath = uri.rawPath ?: return null
        if (!TOP_PAGE.matches(rawPath)) return null
        if (ENCODED_PATH_TRAVERSAL.containsMatchIn(rawPath)) return null
        if (rawPath.split('/').any { it == "." || it == ".." }) return null
        return rawPath
    }

    private fun isSameOrigin(uri: URI, origin: URI): Boolean {
        val uriScheme = uri.scheme ?: return false
        val originScheme = origin.scheme ?: return false
        if (!originScheme.equals("https", ignoreCase = true) && !originScheme.equals("http", ignoreCase = true)) {
            return false
        }
        val uriHost = uri.host ?: return false
        val originHost = origin.host ?: return false
        return uri.rawUserInfo == null &&
            origin.rawUserInfo == null &&
            uriScheme.equals(originScheme, ignoreCase = true) &&
            uriHost.equals(originHost, ignoreCase = true) &&
            effectivePort(uri) == effectivePort(origin)
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun parseLastPage(document: Element): Int {
        document.selectFirst("#pagelink a.last")
            ?.text()
            ?.toIntOrNull()
            ?.let { return it }
        return PAGE_COUNT
            .find(document.selectFirst("#pagelink")?.text().orEmpty())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?: 1
    }

    // 搜索响应的查询参数可能含有用户粘贴的书籍网址，只从最终地址的路径判断是否跳转到详情。
    fun bookIdFromUrl(url: String): String? = bookIdFromHref(url.substringBefore('?').substringBefore('#'))

    private fun bookIdFromHref(href: String): String? {
        return BOOK_ID
            .find(href)
            ?.groupValues
            ?.get(1)
    }

    private fun parseExploreBook(element: Element, defaultComplete: Boolean = false): ParsedExploreBook? {
        val id = bookIdFromHref(element.attr("href")) ?: return null
        val image = element.selectFirst("img")
        val visibleTitle = element.selectFirst(".module-slide-caption, .book-title")
            ?.text()
            ?.trim()
            ?.ifEmpty { null }
        val imageTitle = image?.attr("alt")?.trim()?.ifEmpty { null }
        val title = visibleTitle ?: imageTitle ?: element.text()
        if (title.isBlank()) return null

        val author = element.selectFirst(".module-slide-author .gray")?.text()
            ?: element.selectFirst(".book-author")?.ownText().orEmpty()
        val coverUrl = image
            ?.attr("data-src")
            ?.ifBlank { image.attr("src") }
            ?.let(::normalizeUrl)
            .orEmpty()
            .ifEmpty { LinovelibUrls.cover(host, id) }

        val metadata = element.selectFirst(".book-meta-r .tag-small-group")
        val searchStatus = metadata?.selectFirst(".tag-small.gray")
        // Search uses gray for status and yellow for the publisher. Library and author lists
        // use red for status, yellow for themes, and blue for the compact word count.
        val status = (searchStatus ?: metadata?.selectFirst(".tag-small.red"))?.text().orEmpty()
        val themeSelector = if (searchStatus != null) ".tag-small.red" else ".tag-small.yellow"
        val themes = metadata?.selectFirst(themeSelector)?.text().orEmpty()
        val publisher = if (searchStatus != null) metadata.selectFirst(".tag-small.yellow")?.text().orEmpty() else ""
        val wordCountText = metadata?.selectFirst(".tag-small.blue")?.text().orEmpty()

        return ParsedExploreBook(
            id = id,
            title = title,
            author = author,
            coverUrl = coverUrl,
            description = element.selectFirst(".book-desc, .book-intro")?.let(::htmlWithBreaksToText).orEmpty(),
            tags = themes.split(' ').filter(String::isNotBlank),
            publishingHouse = publisher,
            wordCount = parseWordCount(LIST_WORD_COUNT.matchEntire(wordCountText)),
            isComplete = if (status.isNotBlank()) STATUS_COMPLETE.matches(status) else defaultComplete
        )
    }

    private fun parseContentBlocks(element: Element): List<ParsedContentBlock> {
        if (element.normalName() == "img") {
            val sourceAttribute = if (element.attr("data-src").isNotBlank()) "data-src" else "src"
            // 空属性经 absUrl 解析后会变成章节自身的地址。
            if (element.attr(sourceAttribute).isBlank()) return emptyList()
            val url = normalizeUrl(element.absUrl(sourceAttribute))
            return if (url.isEmpty()) emptyList() else listOf(ParsedContentBlock.Image(url))
        }
        if (element.selectFirst("img") == null) {
            val text = cleanContentText(element.textWithNewLines())
            if (text.isEmpty()) return emptyList()
            return listOf(ParsedContentBlock.Text(text))
        }
        val blocks = mutableListOf<ParsedContentBlock>()
        val text = StringBuilder()

        fun flushText() {
            val cleaned = cleanContentText(normalizeNewLines(text.toString()))
            if (cleaned.isNotEmpty()) blocks += ParsedContentBlock.Text(cleaned)
            text.clear()
        }

        element.childNodes().forEach { node ->
            when (node) {
                is TextNode -> text.append(node.text())
                is Element -> when {
                    node.normalName() == "br" -> text.append('\n')
                    node.normalName() == "img" || node.selectFirst("img") != null -> {
                        val nested = parseContentBlocks(node)
                        if (nested.isEmpty()) return@forEach
                        flushText()
                        blocks += nested
                    }
                    else -> appendElementWithNewLines(node, text)
                }
            }
        }
        flushText()
        return blocks
    }

    private fun parseWordCount(text: String): Int = parseWordCount(WORD_COUNT.find(text))

    private fun parseWordCount(match: MatchResult?): Int {
        val (value, unit) = match?.destructured ?: return 0
        val number = value.toDoubleOrNull() ?: return 0
        return if (unit.isNotEmpty()) (number * 10_000).toInt() else number.toInt()
    }

    private fun parseLastUpdated(text: String): LocalDate {
        val match = LAST_UPDATED.find(text)
        return match?.value?.let(LocalDate::parse) ?: LinovelibDates.unknownLocalDate
    }

    private fun readParamUrl(script: String, pattern: Regex): String =
        pattern.find(script)?.groupValues?.get(2).orEmpty()

    private fun chapterIdFromHref(href: String): String? =
        CHAPTER_ID.find(href)?.groupValues?.get(1)

    private fun normalizeUrl(raw: String): String {
        val url = raw.substringBefore('?').trim()
        return when {
            url.isEmpty() -> ""
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> url
            url.startsWith("/") -> host + url
            ':' in url.substringBefore('/') -> ""
            else -> "$host/$url"
        }
    }

    private fun Element.textWithNewLines(): String {
        val builder = StringBuilder()
        appendChildrenWithNewLines(builder)
        return normalizeNewLines(builder.toString())
    }

    private fun Element.appendChildrenWithNewLines(target: StringBuilder) {
        childNodes().forEach { node ->
            when (node) {
                is TextNode -> target.append(node.text())
                is Element -> appendElementWithNewLines(node, target)
            }
        }
    }

    private fun appendElementWithNewLines(element: Element, target: StringBuilder) {
        when {
            element.normalName() == "br" -> target.append('\n')
            element.normalName() == "rt" -> {
                val rubyText = StringBuilder()
                element.appendChildrenWithNewLines(rubyText)
                val normalized = normalizeNewLines(rubyText.toString())
                if (normalized.isNotEmpty()) {
                    val parentHasRp = element.parent()?.let { parent ->
                        parent.normalName() == "ruby" && parent.children().any { it.normalName() == "rp" }
                    } == true
                    if (parentHasRp) target.append(normalized)
                    else target.append('(').append(normalized).append(')')
                }
            }
            element.isBlock -> {
                if (target.isNotEmpty() && target.last() != '\n') target.append('\n')
                element.appendChildrenWithNewLines(target)
                if (target.isNotEmpty() && target.last() != '\n') target.append('\n')
            }
            else -> element.appendChildrenWithNewLines(target)
        }
    }

    private fun normalizeNewLines(text: String): String = text
        .replace(REPEATED_INLINE_SPACES, " ")
        .replace(SPACES_AROUND_NEW_LINE, "\n")
        .replace(REPEATED_NEW_LINES, "\n")
        .trim()

    private fun cleanContentText(text: String): String {
        val failureMarkerIndex = listOf(CONTENT_LOAD_FAILED, SIMPLIFIED_CONTENT_LOAD_FAILED)
            .map(text::indexOf)
            .filter { it >= 0 }
            .minOrNull()
        val mobileWarningIndex = text.indexOf(MOBILE_PAGE_WARNING).takeIf { it >= 0 }
        val cutIndex = listOfNotNull(failureMarkerIndex, mobileWarningIndex).minOrNull()
        val visibleText = cutIndex?.let { text.substring(0, it) } ?: text
        return if (failureMarkerIndex != null) {
            trimLoadFailureTail(visibleText)
        } else {
            visibleText.trim()
        }
    }

    private fun trimLoadFailureTail(text: String): String =
        text.trim()
            .replace(LOAD_FAILURE_TAIL, "")
            .trim()

    private fun htmlWithBreaksToText(element: Element): String =
        Jsoup.parseBodyFragment(
            element.html().replace(HTML_BREAK, "\n")
        ).body().wholeText()
            .replace(SPACES_AROUND_NEW_LINE, "\n")
            .replace(REPEATED_NEW_LINES, "\n")
            .trim()

    private companion object {
        val STATUS_COMPLETE = Regex("完[结結]")
        val TOP_PAGE = Regex("""/top(?:full)?/[^/]+/\d+\.html""")
        val ENCODED_PATH_TRAVERSAL = Regex("""%(?:2[eEfF]|5[cC])""")
        val PAGE_COUNT = Regex("""\u7b2c\d+/(\d+)\u9875""")
        val BOOK_ID = Regex("""/novel/(\d+)(?=$|[./?#])""")
        val CHAPTER_ID = Regex("""/novel/\d+/(\d+)(?:_\d+)?\.html""")
        val WORD_COUNT = Regex("""([\d.]+)\s*([\u842c\u4e07]?)\u5b57""")
        val LIST_WORD_COUNT = Regex("""(\d+(?:\.\d+)?)\s*([万萬]?)字?""")
        val LAST_UPDATED = Regex("""\d{4}-\d{2}-\d{2}""")
        val PREVIOUS_URL = Regex("""url_previous\s*:\s*(['"])(.*?)\1""")
        val NEXT_URL = Regex("""url_next\s*:\s*(['"])(.*?)\1""")
        val READ_PARAM_CHAPTER_ID = Regex("""chapterid\s*:\s*(['"]?)(\d+)\1""")
        val REPEATED_NEW_LINES = Regex("\n{2,}")
        val LOAD_FAILURE_TAIL = Regex("""(?:…|．){1,}[（(]?$|\.{3,}[（(]?$""")
        val HTML_BREAK = Regex("""(?i)<br\s*/?>""")
        val REPEATED_INLINE_SPACES = Regex("[ \t]{2,}")
        val SPACES_AROUND_NEW_LINE = Regex("[ \t]*\n[ \t]*")
        const val REMOVED_CHAPTER_SELECTOR = ".cgo, center, script, style, ins"
        val REMOVED_CHAPTER_TAGS = setOf("center", "script", "style", "ins")
        val KNOWN_STATIC_SCRIPTS = setOf("json2.js", "darkmode.js", "common.js", "zation.js")
        const val CONTENT_LOAD_FAILED = "\u5167\u5bb9\u52a0\u8f09\u5931\u6557"
        const val SIMPLIFIED_CONTENT_LOAD_FAILED = "\u5185\u5bb9\u52a0\u8f7d\u5931\u8d25"
        const val MOBILE_PAGE_WARNING = "\u624b\u6a5f\u7248\u9801\u9762"
    }
}

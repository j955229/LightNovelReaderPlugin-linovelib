package io.nightfish.lightnovelreader.plugin.linovelib.source

import java.net.URI

internal object LinovelibUrls {
    const val HOST = "https://www.bilinovel.net"

    fun search(host: String, keyword: String): String =
        "$host/search.html?searchkey=${java.net.URLEncoder.encode(keyword, "UTF-8")}"

    fun top(host: String): String = "$host/top.html"

    fun wenku(host: String, order: String, page: Int): String =
        wenku(host, order, page, "0", "0", "0", "0", "0")

    fun wenku(
        host: String,
        order: String,
        page: Int,
        theme: String,
        status: String,
        animation: String,
        region: String,
        words: String,
        publisher: String = "0"
    ): String = "$host/wenku/${order}_${theme}_${status}_${animation}_${region}_${publisher}_0_${words}_${page}_0.html"

    internal fun listPage(targetUrl: String, page: Int): String? {
        if (page == 1) return targetUrl
        if ("/wenku/" in targetUrl) {
            if (targetUrl.endsWith("/wenku/")) {
                return wenku(targetUrl.removeSuffix("/wenku/"), "lastupdate", page)
            }
            WENKU_PAGE.find(targetUrl)?.let { match ->
                return targetUrl.replaceRange(match.range, "_${page}_0${match.groupValues[1]}")
            }
        }
        if (listOf("/wenku/", "/top/", "/topfull/").none { it in targetUrl }) return null
        return PATH_PAGE.find(targetUrl)?.let { match ->
            targetUrl.replaceRange(match.range, "/$page${match.groupValues[1]}")
        }
    }

    fun book(host: String, bookId: String): String = "$host/novel/$bookId.html"

    fun catalog(host: String, bookId: String): String = "$host/novel/$bookId/catalog"

    fun chapter(host: String, bookId: String, chapterId: String): String =
        "$host/novel/$bookId/$chapterId.html"

    data class ChapterPath(val bookId: String, val chapterId: String)

    fun chapterPageUri(url: String): URI = normalizeChapterPort(URI(url.substringBefore('#')))

    // 同一章节链接可能交替省略和写出默认端口。保留原始路径和查询串，避免重复编码。
    private fun normalizeChapterPort(uri: URI): URI {
        val isDefault = when (uri.port) {
            443 -> uri.scheme.equals("https", ignoreCase = true)
            80 -> uri.scheme.equals("http", ignoreCase = true)
            else -> false
        }
        if (!isDefault || uri.rawUserInfo != null || uri.host == null) return uri
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return URI("${uri.scheme}://${uri.host}${uri.rawPath}$query")
    }

    fun resolveChapterLink(base: URI, href: String): URI? {
        if (href.isBlank()) return null
        val link = href.trim().substringBefore('#')
        // 网页锚点不改变正文。只有查询串时，URI.resolve 会丢掉当前文件名。
        val target = when {
            link.isEmpty() -> base
            link.startsWith('?') -> URI(base.toString().substringBefore('?') + link)
            else -> base.resolve(link)
        }
        val origin = normalizeChapterPort(base)
        return normalizeChapterPort(target).takeIf {
            it.scheme.equals(origin.scheme, ignoreCase = true) &&
                it.rawAuthority.equals(origin.rawAuthority, ignoreCase = true)
        }
    }

    fun chapterPath(uri: URI): ChapterPath? {
        val match = CHAPTER_PATH.find(uri.rawPath.orEmpty()) ?: return null
        return ChapterPath(match.groupValues[1], match.groupValues[2])
    }

    fun cover(host: String, bookId: String): String {
        val directory = bookId.toIntOrNull()?.div(1_000) ?: 0
        return "$host/files/article/image/$directory/$bookId/${bookId}s.jpg"
    }

    private val CHAPTER_PATH = Regex("""/novel/(\d+)/(\d+)(?:_\d+)?\.html$""")
    private val WENKU_PAGE = Regex("""_\d+_0(\.html(?:\?.*)?)$""")
    private val PATH_PAGE = Regex("""/\d+(\.html(?:\?.*)?)$""")
}

package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.book.MutableBookInformation
import io.nightfish.lightnovelreader.api.book.WordCount
import java.time.LocalDateTime
import java.util.WeakHashMap

private val unknownUpdated = LinovelibDates.unknownLocalDate.atStartOfDay()

/** 单个书源实例的临时数据，本地查询结果用于补全列表书卡。 */
internal class LinovelibMetadataStore(
    private val readLocalBook: (suspend (String) -> BookInformation?)? = null
) {
    private class CardFields(private val lastUpdated: LocalDateTime, private val wordCount: WordCount) {
        constructor(book: ParsedBookInformation) : this(book.lastUpdated.atStartOfDay(), WordCount(book.wordCount))

        fun applyTo(card: MutableBookInformation, needsWordCount: Boolean) {
            if (lastUpdated != LocalDateTime.MIN && lastUpdated != unknownUpdated) card.lastUpdated = lastUpdated
            if (needsWordCount && wordCount.count > 0) card.wordCount = wordCount
        }
    }

    private val books = linkedMapOf<String, ParsedBookInformation>()
    private val savedFields = linkedMapOf<String, CardFields?>()
    private val relatedTargets = linkedMapOf<String, String>()
    private val volumeCovers = linkedMapOf<String, Map<String, String>>()
    private val searchRedirects = LinovelibRecentPages<ParsedBookInformation>()
    // The host retains each card for as long as its list needs it, even after the flow ends.
    private val activeCards = WeakHashMap<MutableBookInformation, Boolean>()

    @Synchronized
    fun rememberCatalog(catalog: ParsedCatalog) {
        volumeCovers.remember(catalog.bookId, buildMap {
            catalog.volumes.forEach { volume ->
                val firstChapter = volume.chapters.firstOrNull() ?: return@forEach
                volume.coverUrl?.let { put(firstChapter.id, it) }
            }
        })
    }

    @Synchronized
    fun volumeCover(bookId: String, firstChapterId: String): String? =
        volumeCovers[bookId]?.get(LinovelibChapterIds.forWebsite(firstChapterId))

    @Synchronized
    fun rememberBook(book: ParsedBookInformation) {
        books.remember(book.id, book)
        savedFields.remove(book.id)
        if (book.author.isNotBlank() && book.authorUrl.isNotBlank()) {
            relatedTargets.remember(LinovelibRelatedSearch.authorDisplayTag(book.author), book.authorUrl)
        }
        book.relatedLinks.forEach { (tag, target) ->
            relatedTargets.remember(tag, target)
        }
        val fields = CardFields(book)
        activeCards.forEach { (card, needsWordCount) ->
            if (card.id == book.id) fields.applyTo(card, needsWordCount)
        }
    }

    @Synchronized
    fun rememberSearchRedirect(book: ParsedBookInformation) {
        rememberBook(book)
        searchRedirects.remember(book.id, book)
    }

    @Synchronized
    fun discardSearchRedirect(id: String) {
        searchRedirects.take(id)
    }

    @Synchronized
    fun takeSearchRedirect(id: String): ParsedBookInformation? =
        searchRedirects.take(id)?.takeIf { books[id] === it }

    suspend fun createListCard(book: ParsedExploreBook): MutableBookInformation {
        val card = book.toParsedBookInformation().toMutableBookInformation()
        val needsWordCount = book.wordCount == 0
        loadSavedFields(book.id)?.applyTo(card, needsWordCount)
        synchronized(this) {
            books[book.id]?.let { CardFields(it).applyTo(card, needsWordCount) }
            activeCards[card] = needsWordCount
        }
        return card
    }

    private suspend fun loadSavedFields(id: String): CardFields? {
        val read = readLocalBook ?: return null
        synchronized(this) {
            if (id in books) return null
            // 查不到也记住，避免重复搜索或展开书单时再次查库。
            if (id in savedFields) return savedFields[id]
        }
        val saved = try {
            read(id)?.takeUnless(BookInformation::isEmpty)?.let { CardFields(it.lastUpdated, it.wordCount) }
        } catch (failure: Exception) {
            failure.rethrowIfCancellation()
            return null
        }
        synchronized(this) {
            if (id in books) return null
            savedFields.remember(id, saved)
        }
        return saved
    }

    @Synchronized
    fun bookInformation(id: String): ParsedBookInformation? = books[id]

    @Synchronized
    fun relatedTarget(displayTag: String): String? = relatedTargets[displayTag]

    // Refresh write order explicitly. Reads must not prolong retention.
    private fun <T> LinkedHashMap<String, T>.remember(key: String, value: T) {
        remove(key)
        put(key, value)
        if (size > LinovelibDataSourceConfiguration.cacheEntriesPerType) {
            val oldest = entries.iterator()
            oldest.next()
            oldest.remove()
        }
    }
}

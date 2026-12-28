package io.nightfish.lightnovelreader.plugin.linovelib.source

internal const val READER_VERIFICATION_COOKIE = "jieqiReaderVerified"

internal data class ReaderChapterKey(
    val bookId: String,
    val chapterId: String
) {
    internal fun normalized(): ReaderChapterKey {
        val normalizedChapterId = LinovelibChapterIds.forWebsite(chapterId)
        return if (normalizedChapterId == chapterId) this else copy(chapterId = normalizedChapterId)
    }
}

internal class ReaderVerificationCancelled : Exception("Linovelib reader verification cancelled")

internal class ReaderVerificationRequiredException(url: String) :
    IllegalStateException("Linovelib reader verification required: $url")

package io.nightfish.lightnovelreader.plugin.linovelib.source

internal data class LinovelibParagraphOrderRule(
    val fixedParagraphs: Int,
    val multiplier: Long,
    val increment: Long,
    val modulus: Long,
    val chapterMultiplier: Long,
    val chapterIncrement: Long,
    val chapterLog: String? = null
) {
    init {
        require(fixedParagraphs >= 0) { "fixedParagraphs must be non-negative: $fixedParagraphs" }
        require(multiplier > 0L) { "multiplier must be positive: $multiplier" }
        require(modulus in 1L..MAX_SAFE_MODULUS) { "modulus out of safe range: $modulus" }
        require(chapterMultiplier > 0L) { "chapterMultiplier must be positive: $chapterMultiplier" }
    }

    companion object {
        // 保持 (modulus - 1).toDouble() / modulus < 1.0，避免浮点舍入把 swapIndex 推到上界之外。
        const val MAX_SAFE_MODULUS = 1L shl 50
    }
}

internal object LinovelibParagraphOrder {
    // Synced with bilinovel read script (0k7t7iag.js, chapterlog: ab-0079235808711881320c6862).
    const val BUILTIN_SCRIPT_PATH = "/themes/zhmb/js/0k7t7iag.js"
    val BUILTIN_RULE = LinovelibParagraphOrderRule(
        fixedParagraphs = 20,
        multiplier = 9302L,
        increment = 49397L,
        modulus = 233280L,
        chapterMultiplier = 872L,
        chapterIncrement = 255L,
        chapterLog = "ab-0079235808711881320c6862"
    )

    fun <T> restore(
        chapterId: String,
        shuffled: List<T>,
        rule: LinovelibParagraphOrderRule = BUILTIN_RULE
    ): List<T> {
        val fixed = rule.fixedParagraphs
        if (shuffled.size <= fixed) return shuffled
        val numericChapterId = chapterId.toLongOrNull() ?: return shuffled
        val permutation = (shuffled.indices).toMutableList()
        var seed = Math.addExact(Math.multiplyExact(numericChapterId, rule.chapterMultiplier), rule.chapterIncrement)

        for (index in shuffled.lastIndex downTo fixed + 1) {
            seed = Math.addExact(Math.multiplyExact(seed, rule.multiplier), rule.increment) % rule.modulus
            require(seed >= 0L) { "Paragraph order LCG produced negative seed: $seed" }
            val swapIndex = fixed +
                ((seed.toDouble() / rule.modulus) * (index - fixed + 1)).toInt()
            require(swapIndex in fixed..index) {
                "Paragraph order swapIndex $swapIndex out of range [$fixed, $index]"
            }
            val value = permutation[index]
            permutation[index] = permutation[swapIndex]
            permutation[swapIndex] = value
        }

        val restored = shuffled.toMutableList()
        shuffled.indices.forEach { rawIndex ->
            restored[permutation[rawIndex]] = shuffled[rawIndex]
        }
        return restored
    }
}

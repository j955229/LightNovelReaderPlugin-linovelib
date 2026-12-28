package io.nightfish.lightnovelreader.plugin.linovelib.source

import java.math.BigInteger

internal sealed class ParagraphOrderScriptInspection {
    data object NoRules : ParagraphOrderScriptInspection()
    data class Supported(val rule: LinovelibParagraphOrderRule) : ParagraphOrderScriptInspection()
    data class Unsupported(val reason: String, val chapterLog: String? = null) : ParagraphOrderScriptInspection()
    data class Incomplete(val reason: String, val chapterLog: String? = null) : ParagraphOrderScriptInspection()
}

internal object LinovelibParagraphOrderScriptParser {
    const val RULES_BEGIN_MARKER = "JIEQI_READER_RULES_BEGIN"
    const val RULES_END_MARKER = "JIEQI_READER_RULES_END"

    private const val IDENT = """[A-Za-z_$][A-Za-z0-9_$]*"""
    private const val PROP = """(?:\.[A-Za-z_$][A-Za-z0-9_$]*|\[[^\[\]]+\])"""
    private const val MAX_FIXED_PARAGRAPHS = 10_000L

    private val CHAPTER_LOG = Regex("""/\*\s*chapterlog\s*:\s*([A-Za-z0-9._-]+)\s*\*/""")
    private val READ_PARAMS_CID = Regex(
        """($IDENT)\s*=\s*typeof\s+ReadParams\s*!==?\s*['"]undefined['"]\s*&&\s*ReadParams$PROP\s*\?\s*parseInt\s*\(\s*ReadParams$PROP\s*,"""
    )
    private val QUERY_SELECTOR = Regex("""document\s*(?:\.\s*querySelector|\[\s*['"]querySelector['"]\s*\])""")
    private val PARAGRAPH_TAG = Regex("""===?\s*['"]p['"]""")
    private val WHITESPACE_STRIP = Regex("""/\\s\+/g""")
    private val PUSH_NODE = Regex("""($IDENT)$PROP\s*\(\s*\{\s*['"]?node['"]?\s*:""")
    private val FIXED_AND_SHUFFLE = Regex(
        """(?:var\s+|,\s*)($IDENT)\s*=\s*([^;,]+);\s*function\s+($IDENT)\s*\(\s*($IDENT)\s*,\s*($IDENT)\s*\)\s*\{"""
    )

    private val LONG_MIN_BIG = BigInteger.valueOf(Long.MIN_VALUE)
    private val LONG_MAX_BIG = BigInteger.valueOf(Long.MAX_VALUE)

    fun inspect(script: String): ParagraphOrderScriptInspection {
        val beginIndex = script.indexOf(RULES_BEGIN_MARKER)
        if (beginIndex < 0) return ParagraphOrderScriptInspection.NoRules
        val endIndex = script.indexOf(RULES_END_MARKER, beginIndex + RULES_BEGIN_MARKER.length)
        if (endIndex < 0) {
            return ParagraphOrderScriptInspection.Incomplete("missing $RULES_END_MARKER marker")
        }
        val block = script.substring(beginIndex, endIndex)
        val chapterLog = CHAPTER_LOG.find(block)?.groupValues?.get(1)
        return parseRulesBlock(block, chapterLog)
    }

    private fun parseRulesBlock(block: String, chapterLog: String?): ParagraphOrderScriptInspection {
        fun unsupported(reason: String) = ParagraphOrderScriptInspection.Unsupported(reason, chapterLog)

        // 1. 核对从 ReadParams.chapterid 读取十进制章号，拿到章号变量名。
        val cidMatch = READ_PARAMS_CID.find(block)
            ?: return unsupported("unrecognized ReadParams chapterId lookup")
        val cidVar = cidMatch.groupValues[1]
        val radixSlice = readUntilMatchingCloseParen(block, cidMatch.range.last + 1)
            ?: return unsupported("unbalanced parseInt call")
        if (evalIntExpr(radixSlice.content) != 10L) {
            return unsupported("unexpected chapterId parseInt radix")
        }
        val afterCid = block.substring(radixSlice.nextIndex)

        // 2. 核对 #acontent 非空白 <p> 收集流程与计数变量。
        if (!QUERY_SELECTOR.containsMatchIn(afterCid)) {
            return unsupported("missing document.querySelector anchor")
        }
        if (!PARAGRAPH_TAG.containsMatchIn(afterCid) || !WHITESPACE_STRIP.containsMatchIn(afterCid)) {
            return unsupported("missing paragraph whitespace filter anchor")
        }
        val pushMatch = PUSH_NODE.find(afterCid)
            ?: return unsupported("missing paragraph list collection")
        val pListVar = pushMatch.groupValues[1]
        val countRegex = Regex("""(?:var\s+|,\s*)($IDENT)\s*=\s*${Regex.escape(pListVar)}$PROP\s*[;,]""")
        val countMatch = countRegex.find(afterCid, pushMatch.range.last + 1)
            ?: return unsupported("missing paragraph count variable")
        val countVar = countMatch.groupValues[1]

        // 3. 定位固定段数 fixedVar 与紧随其后的洗牌函数 shuffleFn(arrParam, seedParam)。
        val fixedShuffleMatch = FIXED_AND_SHUFFLE.find(afterCid, countMatch.range.last + 1)
            ?: return unsupported("missing fixed paragraph count or shuffle function")
        val fixedVar = fixedShuffleMatch.groupValues[1]
        val fixedValue = evalIntExpr(fixedShuffleMatch.groupValues[2])
            ?: return unsupported("unparseable fixed paragraph expression")
        if (fixedValue !in 0L..MAX_FIXED_PARAGRAPHS) {
            return unsupported("fixed paragraph count out of range: $fixedValue")
        }
        val shuffleFn = fixedShuffleMatch.groupValues[3]
        val arrParam = fixedShuffleMatch.groupValues[4]
        val seedParam = fixedShuffleMatch.groupValues[5]
        val shuffleBodySlice = readBalancedBlock(afterCid, fixedShuffleMatch.range.last)
            ?: return unsupported("unbalanced shuffle function body")

        // 4. 严格校验洗牌函数内部结构（倒序 Fisher-Yates + LCG + Math.floor + 原地交换 + return）。
        val lcg = parseShuffleBody(shuffleBodySlice.content, arrParam, seedParam)
            ?: return unsupported("shuffle function structure mismatch")

        // 5. 提取章节种子公式：var seed = Number(cidVar) * CH_MULT (+|-) CH_INC
        val afterShuffle = afterCid.substring(shuffleBodySlice.nextIndex)
        val seedFormula = parseChapterSeed(afterShuffle, cidVar)
            ?: return unsupported("chapter seed formula mismatch")

        // 6. 核对按 fixedVar 切分、调用 shuffleFn(tail, initSeed) 并拼接置换数组。
        val permVar = verifySplitAndConcat(
            afterShuffle = afterShuffle,
            startOffset = seedFormula.nextIndex,
            countVar = countVar,
            fixedVar = fixedVar,
            shuffleFn = shuffleFn,
            initSeedVar = seedFormula.seedVar
        ) ?: return unsupported("paragraph split or concat structure mismatch")

        // 7. 核对逆置换回填方向：restored[permVar[i]] = pListVar[i][...]
        val inverseWriteRegex = Regex(
            """($IDENT)\s*\[\s*${Regex.escape(permVar)}\s*\[\s*($IDENT)\s*\]\s*\]\s*=\s*${Regex.escape(pListVar)}\s*\[\s*\2\s*\]$PROP"""
        )
        if (!inverseWriteRegex.containsMatchIn(afterShuffle.substring(seedFormula.nextIndex))) {
            return unsupported("inverse permutation assignment mismatch")
        }

        return ParagraphOrderScriptInspection.Supported(
            LinovelibParagraphOrderRule(
                fixedParagraphs = fixedValue.toInt(),
                multiplier = lcg.multiplier,
                increment = lcg.increment,
                modulus = lcg.modulus,
                chapterMultiplier = seedFormula.chapterMultiplier,
                chapterIncrement = seedFormula.chapterIncrement,
                chapterLog = chapterLog
            )
        )
    }

    private data class LcgParams(val multiplier: Long, val increment: Long, val modulus: Long)

    private fun parseShuffleBody(body: String, arrParam: String, seedParam: String): LcgParams? {
        val escArr = Regex.escape(arrParam)
        val escSeed = Regex.escape(seedParam)

        // for (var idx = arr.length - 1; idx > 0; idx--)
        val forRegex = Regex(
            """for\s*\(\s*var\s+($IDENT)\s*=\s*$escArr$PROP\s*-\s*([^;]+);\s*\1\s*>\s*([^;]+);\s*(?:\1\s*--|--\s*\1)\s*\)"""
        )
        val forMatch = forRegex.find(body) ?: return null
        val loopIdx = forMatch.groupValues[1]
        if (evalIntExpr(forMatch.groupValues[2]) != 1L) return null
        if (evalIntExpr(forMatch.groupValues[3]) != 0L) return null

        // seed = (seed * MULT (+|-) INC) % MOD
        val lcgStart = Regex("""$escSeed\s*=\s*\(\s*$escSeed\s*\*""").find(body, forMatch.range.last + 1)
            ?: return null
        val multTerm = readMultiplicativeTerm(body, lcgStart.range.last + 1) ?: return null
        val multiplier = evalIntExpr(multTerm.content) ?: return null
        if (multiplier <= 0L) return null

        var cursor = skipWhitespace(body, multTerm.nextIndex)
        if (cursor >= body.length || (body[cursor] != '+' && body[cursor] != '-')) return null
        val incSlice = readUntilMatchingCloseParen(body, cursor) ?: return null
        val increment = evalIntExpr(incSlice.content) ?: return null

        cursor = skipWhitespace(body, incSlice.nextIndex)
        if (cursor >= body.length || body[cursor] != '%') return null
        val modSlice = readExprUntilDelimiter(body, cursor + 1, setOf(';', ',')) ?: return null
        val modulus = evalIntExpr(modSlice.content) ?: return null
        if (modulus !in 1L..LinovelibParagraphOrderRule.MAX_SAFE_MODULUS) return null

        // var swapIdx = Math[floor](seed / MOD * (loopIdx + 1))
        val mathRegex = Regex(
            """(?:var\s+|,\s*)($IDENT)\s*=\s*Math$PROP\s*\(\s*$escSeed\s*/"""
        )
        val mathMatch = mathRegex.find(body, modSlice.nextIndex) ?: return null
        val swapVar = mathMatch.groupValues[1]
        val mathArgSlice = readUntilMatchingCloseParen(body, mathMatch.range.last + 1) ?: return null
        val divParts = splitTopLevelMultiply(mathArgSlice.content) ?: return null
        if (evalIntExpr(divParts.first) != modulus) return null
        val escLoop = Regex.escape(loopIdx)
        val plusOneMatch = Regex("""^\(\s*$escLoop\s*\+\s*(.+)\)$""").matchEntire(divParts.second.trim())
            ?: return null
        if (evalIntExpr(plusOneMatch.groupValues[1]) != 1L) return null

        // tmp = arr[loopIdx], arr[loopIdx] = arr[swapVar], arr[swapVar] = tmp
        val escSwap = Regex.escape(swapVar)
        val swapRegex = Regex(
            """(?:var\s+|[,;]\s*)($IDENT)\s*=\s*$escArr\s*\[\s*$escLoop\s*\]\s*[;,]\s*$escArr\s*\[\s*$escLoop\s*\]\s*=\s*$escArr\s*\[\s*$escSwap\s*\]\s*[;,]\s*$escArr\s*\[\s*$escSwap\s*\]\s*=\s*\1\s*[;,}\s]"""
        )
        val swapMatch = swapRegex.find(body, mathArgSlice.nextIndex) ?: return null

        // return arr;
        val returnRegex = Regex("""return\s+$escArr\s*[;}\s]""")
        if (!returnRegex.containsMatchIn(body.substring(swapMatch.range.last + 1))) return null

        return LcgParams(multiplier = multiplier, increment = increment, modulus = modulus)
    }

    private data class ChapterSeedFormula(
        val seedVar: String,
        val chapterMultiplier: Long,
        val chapterIncrement: Long,
        val nextIndex: Int
    )

    private fun parseChapterSeed(afterShuffle: String, cidVar: String): ChapterSeedFormula? {
        val escCid = Regex.escape(cidVar)
        val seedStart = Regex(
            """(?:var\s+|,\s*)($IDENT)\s*=\s*(?:Number\s*\(\s*$escCid\s*\)|$escCid)\s*\*"""
        ).find(afterShuffle) ?: return null
        val seedVar = seedStart.groupValues[1]
        val multTerm = readMultiplicativeTerm(afterShuffle, seedStart.range.last + 1) ?: return null
        val chapterMultiplier = evalIntExpr(multTerm.content) ?: return null
        if (chapterMultiplier <= 0L) return null

        var cursor = skipWhitespace(afterShuffle, multTerm.nextIndex)
        if (cursor >= afterShuffle.length) return null
        val (chapterIncrement, endIndex) = when (afterShuffle[cursor]) {
            ',', ';' -> 0L to cursor
            '+', '-' -> {
                val incSlice = readExprUntilDelimiter(afterShuffle, cursor, setOf(',', ';')) ?: return null
                val increment = evalIntExpr(incSlice.content) ?: return null
                increment to incSlice.nextIndex
            }
            else -> return null
        }
        return ChapterSeedFormula(seedVar, chapterMultiplier, chapterIncrement, endIndex)
    }

    private fun verifySplitAndConcat(
        afterShuffle: String,
        startOffset: Int,
        countVar: String,
        fixedVar: String,
        shuffleFn: String,
        initSeedVar: String
    ): String? {
        val ifRegex = Regex(
            """if\s*\(\s*${Regex.escape(countVar)}\s*>\s*${Regex.escape(fixedVar)}\s*\)\s*\{"""
        )
        val ifMatch = ifRegex.find(afterShuffle, startOffset) ?: return null
        val ifBody = readBalancedBlock(afterShuffle, ifMatch.range.last)?.content ?: return null

        val callRegex = Regex(
            """${Regex.escape(shuffleFn)}\s*\(\s*($IDENT)\s*,\s*${Regex.escape(initSeedVar)}\s*\)"""
        )
        val callMatch = callRegex.find(ifBody) ?: return null
        val tailVar = callMatch.groupValues[1]

        val concatRegex = Regex(
            """($IDENT)\s*=\s*($IDENT)$PROP\s*\(\s*${Regex.escape(tailVar)}\s*\)"""
        )
        val concatMatch = concatRegex.find(ifBody, callMatch.range.last + 1) ?: return null
        return concatMatch.groupValues[1]
    }

    private data class Slice(val content: String, val nextIndex: Int)

    private fun skipWhitespace(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    private fun readBalancedBlock(text: String, openBraceIndex: Int): Slice? {
        if (openBraceIndex !in text.indices || text[openBraceIndex] != '{') return null
        var depth = 0
        var i = openBraceIndex
        while (i < text.length) {
            when (text[i]) {
                '{', -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return Slice(text.substring(openBraceIndex + 1, i), i + 1)
                }
                '\'', '"' -> i = skipQuotedString(text, i) ?: return null
            }
            i++
        }
        return null
    }

    private fun readUntilMatchingCloseParen(text: String, start: Int): Slice? {
        var depth = 0
        var i = start
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    if (depth == 0) return Slice(text.substring(start, i), i + 1)
                    depth--
                }
                '\'', '"' -> i = skipQuotedString(text, i) ?: return null
            }
            i++
        }
        return null
    }

    private fun readMultiplicativeTerm(text: String, start: Int): Slice? {
        var i = skipWhitespace(text, start)
        val termStart = i
        if (i >= text.length) return null
        while (true) {
            i = skipWhitespace(text, i)
            while (i < text.length && (text[i] == '+' || text[i] == '-')) {
                i = skipWhitespace(text, i + 1)
            }
            if (i >= text.length) return null
            if (text[i] == '(') {
                val inner = readUntilMatchingCloseParen(text, i + 1) ?: return null
                i = inner.nextIndex
            } else {
                val litEnd = readNumberLiteralEnd(text, i) ?: return null
                i = litEnd
            }
            val after = skipWhitespace(text, i)
            if (after < text.length && text[after] == '*') {
                i = after + 1
            } else {
                return Slice(text.substring(termStart, i), i)
            }
        }
    }

    private fun readExprUntilDelimiter(text: String, start: Int, delimiters: Set<Char>): Slice? {
        var depth = 0
        var i = start
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '(' -> depth++
                ch == ')' -> {
                    if (depth == 0) return null
                    depth--
                }
                depth == 0 && ch in delimiters -> return Slice(text.substring(start, i), i)
            }
            i++
        }
        return if (depth == 0 && start < text.length) Slice(text.substring(start), text.length) else null
    }

    private fun splitTopLevelMultiply(text: String): Pair<String, String>? {
        var depth = 0
        for (i in text.indices) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth < 0) return null
                '*' -> if (depth == 0) return text.substring(0, i) to text.substring(i + 1)
            }
        }
        return null
    }

    private fun skipQuotedString(text: String, quoteIndex: Int): Int? {
        val quote = text[quoteIndex]
        var i = quoteIndex + 1
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == quote) return i
            i++
        }
        return null
    }

    private fun readNumberLiteralEnd(text: String, start: Int): Int? {
        if (start >= text.length) return null
        if (text[start] == '0' && start + 1 < text.length && (text[start + 1] == 'x' || text[start + 1] == 'X')) {
            var i = start + 2
            while (i < text.length && text[i].isHexDigit()) i++
            return i.takeIf { it > start + 2 }
        }
        var i = start
        while (i < text.length && text[i] in '0'..'9') i++
        return i.takeIf { it > start }
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    internal fun evalIntExpr(expression: String): Long? {
        val parser = IntExpressionParser(expression)
        val value = parser.parse() ?: return null
        if (value < LONG_MIN_BIG || value > LONG_MAX_BIG) return null
        return value.toLong()
    }

    private class IntExpressionParser(private val input: String) {
        private var pos = 0

        fun parse(): BigInteger? {
            val result = parseAddSub() ?: return null
            skipWs()
            return if (pos == input.length) result else null
        }

        private fun parseAddSub(): BigInteger? {
            var left = parseMul() ?: return null
            while (true) {
                skipWs()
                val op = peek()
                if (op != '+' && op != '-') return left
                pos++
                val right = parseMul() ?: return null
                left = if (op == '+') left.add(right) else left.subtract(right)
            }
        }

        private fun parseMul(): BigInteger? {
            var left = parseUnary() ?: return null
            while (true) {
                skipWs()
                if (peek() != '*') return left
                pos++
                val right = parseUnary() ?: return null
                left = left.multiply(right)
            }
        }

        private fun parseUnary(): BigInteger? {
            skipWs()
            return when (peek()) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    parseUnary()?.negate()
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): BigInteger? {
            skipWs()
            if (pos >= input.length) return null
            if (input[pos] == '(') {
                pos++
                val inner = parseAddSub() ?: return null
                skipWs()
                if (peek() != ')') return null
                pos++
                return inner
            }
            if (input[pos] == '0' && pos + 1 < input.length && (input[pos + 1] == 'x' || input[pos + 1] == 'X')) {
                val start = pos + 2
                pos = start
                while (pos < input.length && input[pos].isHexDigit()) pos++
                if (pos == start) return null
                return BigInteger(input.substring(start, pos), 16)
            }
            if (input[pos] in '0'..'9') {
                val start = pos
                while (pos < input.length && input[pos] in '0'..'9') pos++
                return BigInteger(input.substring(start, pos), 10)
            }
            return null
        }

        private fun skipWs() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }

        private fun peek(): Char? = if (pos < input.length) input[pos] else null

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}

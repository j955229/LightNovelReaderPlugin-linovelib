package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

internal class UnsupportedParagraphOrderScriptException(
    val scriptKey: String,
    message: String
) : IllegalStateException(message)

internal class IncompleteParagraphOrderScriptException(
    val scriptKey: String,
    message: String
) : IOException(message)

internal class LinovelibUnsupportedOrderNotifier(
    private val showMessage: (message: String, onHidden: () -> Unit) -> Unit,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val fallbackTimeoutMillis: Long = DEFAULT_FALLBACK_TIMEOUT_MILLIS
) {
    constructor(
        showMessage: (String) -> Unit,
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        fallbackTimeoutMillis: Long = DEFAULT_FALLBACK_TIMEOUT_MILLIS
    ) : this(
        showMessage = { message, _ -> showMessage(message) },
        nowMillis = nowMillis,
        fallbackTimeoutMillis = fallbackTimeoutMillis
    )

    private class NotifiedOwnerEntry {
        val chapters = mutableSetOf<ReaderChapterKey>()
        var completionHandle: DisposableHandle? = null
    }

    private val lock = Any()
    private var showingToken = 0L
    private var shownAtMillis = 0L
    private var nextToken = 0L
    private var lifecycleGeneration = 0L
    private val notifiedByOwner = IdentityHashMap<Job, NotifiedOwnerEntry>()

    fun notify(
        @Suppress("UNUSED_PARAMETER") error: UnsupportedParagraphOrderScriptException,
        owner: Job? = null,
        chapter: ReaderChapterKey? = null
    ) {
        val normalizedChapter = chapter?.normalized()
        var token = 0L
        var seenLifecycleGeneration = 0L
        var createdEntry: NotifiedOwnerEntry? = null
        synchronized(lock) {
            if (owner != null && normalizedChapter != null &&
                notifiedByOwner[owner]?.chapters?.contains(normalizedChapter) == true
            ) {
                return
            }
            val now = nowMillis()
            if (showingToken != 0L && (now - shownAtMillis) < fallbackTimeoutMillis) {
                return
            }
            token = ++nextToken
            showingToken = token
            shownAtMillis = now
            seenLifecycleGeneration = lifecycleGeneration
            if (owner != null && normalizedChapter != null && !owner.isCompleted) {
                val existing = notifiedByOwner[owner]
                if (existing != null) {
                    existing.chapters += normalizedChapter
                } else {
                    val entry = NotifiedOwnerEntry().apply { chapters += normalizedChapter }
                    notifiedByOwner[owner] = entry
                    createdEntry = entry
                }
            }
        }

        val entry = createdEntry
        if (entry != null && owner != null) {
            val handle = owner.invokeOnCompletion {
                synchronized(lock) {
                    if (notifiedByOwner[owner] === entry) {
                        notifiedByOwner.remove(owner)
                    }
                }
            }
            var disposeHandle = false
            synchronized(lock) {
                if (lifecycleGeneration == seenLifecycleGeneration && notifiedByOwner[owner] === entry) {
                    if (owner.isCompleted) {
                        notifiedByOwner.remove(owner)
                        disposeHandle = true
                    } else {
                        entry.completionHandle = handle
                    }
                } else {
                    if (notifiedByOwner[owner] === entry) {
                        notifiedByOwner.remove(owner)
                    }
                    disposeHandle = true
                }
            }
            if (disposeHandle) {
                handle.dispose()
            }
        }

        val activeToken = token
        try {
            showMessage(MESSAGE) { clearShowing(activeToken) }
        } catch (throwable: Throwable) {
            clearShowing(activeToken)
            throw throwable
        }
    }

    fun clearOwners() {
        val handles = synchronized(lock) {
            lifecycleGeneration++
            if (notifiedByOwner.isEmpty()) {
                emptyList()
            } else {
                val collected = notifiedByOwner.values.mapNotNull { it.completionHandle }
                notifiedByOwner.clear()
                collected
            }
        }
        handles.forEach(DisposableHandle::dispose)
    }

    internal fun trackedOwnerCount(): Int = synchronized(lock) { notifiedByOwner.size }

    internal fun hasTrackedOwner(owner: Job): Boolean = synchronized(lock) {
        notifiedByOwner.containsKey(owner)
    }

    private fun clearShowing(token: Long) {
        synchronized(lock) {
            if (showingToken == token) {
                showingToken = 0L
            }
        }
    }

    companion object {
        private const val MESSAGE = "无法正确解析正文，请检查插件是否有更新"
        internal const val DEFAULT_FALLBACK_TIMEOUT_MILLIS = 4_000L
    }
}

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

internal class LinovelibParagraphOrderRuleStore(
    private val host: String = LinovelibUrls.HOST,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics(),
    private val cacheFile: File? = null,
    private val builtinScripts: Map<String, LinovelibParagraphOrderRule> = defaultBuiltinScripts(host),
    private val fetchScript: (suspend (url: String, referrer: String) -> String)? = null,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val unsupportedCacheTtlMillis: Long = UNSUPPORTED_CACHE_TTL_MILLIS
) {
    private data class CachedInspection(
        val inspection: ParagraphOrderScriptInspection,
        val expiresAtMillis: Long
    )

    private val builtins: Map<String, ParagraphOrderScriptInspection.Supported> =
        builtinScripts.entries.associate { (url, rule) ->
            normalizeKey(url) to ParagraphOrderScriptInspection.Supported(rule)
        }
    private val memoryLock = Any()
    private val memory = LinkedHashMap<String, CachedInspection>()
    private val inlineLock = Any()
    private val inlineCache = LinkedHashMap<String, ParagraphOrderScriptInspection.Supported>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ParagraphOrderScriptInspection>>()
    private val diskLock = Any()
    @Volatile
    private var diskLoaded = false

    internal fun inlineCacheSize(): Int = synchronized(inlineLock) { inlineCache.size }

    suspend fun resolve(page: PreparedChapterPage, pageUrl: String): LinovelibParagraphOrderRule {
        // 0 或 1 个非空段落无法被置换，跳过规则校验以免阻断插图页或空页。
        if (page.nonEmptyParagraphCount <= 1) return LinovelibParagraphOrder.BUILTIN_RULE

        val inline = page.inlineRuleScript
        if (inline != null) {
            return when (val inspection = inspectInline(inline)) {
                is ParagraphOrderScriptInspection.Supported -> inspection.rule
                is ParagraphOrderScriptInspection.Incomplete -> {
                    diagnostics.info(
                        "CHAPTER_RULES_INCOMPLETE",
                        linkedMapOf(
                            "source" to "inline",
                            "url" to pageUrl,
                            "chapterlog" to inspection.chapterLog,
                            "reason" to inspection.reason
                        )
                    )
                    throw IncompleteParagraphOrderScriptException(
                        scriptKey = "inline",
                        message = "Incomplete inline Linovelib paragraph order script ($pageUrl): ${inspection.reason}"
                    )
                }
                is ParagraphOrderScriptInspection.Unsupported -> {
                    diagnostics.info(
                        "CHAPTER_RULES_UNSUPPORTED",
                        linkedMapOf(
                            "source" to "inline",
                            "url" to pageUrl,
                            "chapterlog" to inspection.chapterLog,
                            "reason" to inspection.reason
                        )
                    )
                    throw UnsupportedParagraphOrderScriptException(
                        scriptKey = "inline:${inspection.chapterLog ?: "unknown"}",
                        message = "Unsupported inline Linovelib paragraph order script ($pageUrl): ${inspection.reason}"
                    )
                }
                ParagraphOrderScriptInspection.NoRules -> throw UnsupportedParagraphOrderScriptException(
                    scriptKey = "inline:missing",
                    message = "Missing Linovelib paragraph order rules in inline script ($pageUrl)"
                )
            }
        }

        if (page.candidateScriptUrls.isEmpty()) {
            if (page.hasExternalScripts) {
                diagnostics.info(
                    "CHAPTER_RULES_UNSUPPORTED",
                    linkedMapOf("source" to "missing", "url" to pageUrl)
                )
                throw UnsupportedParagraphOrderScriptException(
                    scriptKey = "missing",
                    message = "No candidate Linovelib paragraph order script found on $pageUrl"
                )
            }
            return LinovelibParagraphOrder.BUILTIN_RULE
        }

        // 先检查内置表和内存缓存，再按需读一次磁盘缓存，避免已知规则脚本排在无关脚本之后时多余联网或被阻断。
        resolveCachedExternal(page.candidateScriptUrls)?.let { return it }
        if (cacheFile != null && !diskLoaded) {
            ensureDiskCacheLoaded()
            resolveCachedExternal(page.candidateScriptUrls)?.let { return it }
        }

        val noRulesKeys = mutableListOf<String>()
        for (scriptUrl in page.candidateScriptUrls) {
            when (val inspection = inspectExternal(scriptUrl, pageUrl)) {
                is ParagraphOrderScriptInspection.Supported -> {
                    // 同页已确认存在有效规则脚本后，才缓存前序非规则静态脚本，避免 CDN 瞬时 200 脏页被永久锁死。
                    noRulesKeys.forEach { rememberInMemory(it, ParagraphOrderScriptInspection.NoRules) }
                    return inspection.rule
                }
                ParagraphOrderScriptInspection.NoRules -> {
                    noRulesKeys += normalizeKey(scriptUrl)
                }
                is ParagraphOrderScriptInspection.Incomplete -> {
                    throwIncompleteExternal(scriptUrl, inspection)
                }
                is ParagraphOrderScriptInspection.Unsupported -> {
                    throwUnsupportedExternal(scriptUrl, inspection)
                }
            }
        }

        diagnostics.info(
            "CHAPTER_RULES_UNSUPPORTED",
            linkedMapOf(
                "source" to "not-found",
                "url" to pageUrl,
                "scripts" to page.candidateScriptUrls.joinToString(",")
            )
        )
        throw UnsupportedParagraphOrderScriptException(
            scriptKey = "not-found:${page.candidateScriptUrls.joinToString(",") { normalizeKey(it) }}",
            message = "Linovelib paragraph order rules not found in scripts for $pageUrl"
        )
    }

    private fun resolveCachedExternal(candidateScriptUrls: List<String>): LinovelibParagraphOrderRule? {
        for (scriptUrl in candidateScriptUrls) {
            when (val cached = lookupCached(normalizeKey(scriptUrl))) {
                is ParagraphOrderScriptInspection.Supported -> return cached.rule
                is ParagraphOrderScriptInspection.Incomplete -> throwIncompleteExternal(scriptUrl, cached)
                is ParagraphOrderScriptInspection.Unsupported -> throwUnsupportedExternal(scriptUrl, cached)
                ParagraphOrderScriptInspection.NoRules, null -> Unit
            }
        }
        return null
    }

    private fun throwIncompleteExternal(
        scriptUrl: String,
        inspection: ParagraphOrderScriptInspection.Incomplete
    ): Nothing {
        diagnostics.info(
            "CHAPTER_RULES_INCOMPLETE",
            linkedMapOf(
                "source" to "script",
                "script" to scriptUrl,
                "chapterlog" to inspection.chapterLog,
                "reason" to inspection.reason
            )
        )
        throw IncompleteParagraphOrderScriptException(
            scriptKey = normalizeKey(scriptUrl),
            message = "Incomplete Linovelib paragraph order script ($scriptUrl): ${inspection.reason}"
        )
    }

    private fun throwUnsupportedExternal(
        scriptUrl: String,
        inspection: ParagraphOrderScriptInspection.Unsupported
    ): Nothing {
        diagnostics.info(
            "CHAPTER_RULES_UNSUPPORTED",
            linkedMapOf(
                "source" to "script",
                "script" to scriptUrl,
                "chapterlog" to inspection.chapterLog,
                "reason" to inspection.reason
            )
        )
        throw UnsupportedParagraphOrderScriptException(
            scriptKey = normalizeKey(scriptUrl),
            message = "Unsupported Linovelib paragraph order script ($scriptUrl): ${inspection.reason}"
        )
    }

    private fun lookupCached(key: String): ParagraphOrderScriptInspection? {
        builtins[key]?.let { return it }
        val now = nowMillis()
        return synchronized(memoryLock) {
            val entry = memory[key] ?: return@synchronized null
            if (entry.expiresAtMillis != Long.MAX_VALUE && entry.expiresAtMillis <= now) {
                memory.remove(key)
                return@synchronized null
            }
            entry.inspection
        }
    }

    private fun rememberInMemory(key: String, inspection: ParagraphOrderScriptInspection) {
        if (key in builtins) return
        val expiresAtMillis = when (inspection) {
            is ParagraphOrderScriptInspection.Incomplete -> return
            is ParagraphOrderScriptInspection.Unsupported -> {
                if (unsupportedCacheTtlMillis <= 0L) return
                val now = nowMillis()
                if (now > Long.MAX_VALUE - unsupportedCacheTtlMillis) {
                    Long.MAX_VALUE - 1L
                } else {
                    now + unsupportedCacheTtlMillis
                }
            }
            is ParagraphOrderScriptInspection.Supported,
            ParagraphOrderScriptInspection.NoRules -> Long.MAX_VALUE
        }
        synchronized(memoryLock) {
            memory.remove(key)
            memory[key] = CachedInspection(inspection, expiresAtMillis)
            while (memory.size > MAX_MEMORY_CACHE_ENTRIES) {
                val oldest = memory.keys.firstOrNull() ?: break
                memory.remove(oldest)
            }
        }
    }

    private fun inspectInline(script: String): ParagraphOrderScriptInspection {
        synchronized(inlineLock) {
            inlineCache[script]?.let { return it }
        }
        val result = LinovelibParagraphOrderScriptParser.inspect(script)
        if (result is ParagraphOrderScriptInspection.Supported) {
            diagnostics.info(
                "CHAPTER_RULES_SYNCED",
                linkedMapOf(
                    "source" to "inline",
                    "chapterlog" to result.rule.chapterLog,
                    "fixed" to result.rule.fixedParagraphs
                )
            )
            synchronized(inlineLock) {
                inlineCache.remove(script)
                inlineCache[script] = result
                while (inlineCache.size > MAX_INLINE_CACHE_ENTRIES) {
                    val oldest = inlineCache.keys.firstOrNull() ?: break
                    inlineCache.remove(oldest)
                }
            }
        }
        return result
    }

    private suspend fun inspectExternal(scriptUrl: String, referrer: String): ParagraphOrderScriptInspection {
        val key = normalizeKey(scriptUrl)
        lookupCached(key)?.let { return it }
        ensureDiskCacheLoaded()
        lookupCached(key)?.let { return it }

        val loader = fetchScript ?: throw UnsupportedParagraphOrderScriptException(
            scriptKey = key,
            message = "Cannot fetch unknown Linovelib paragraph order script without loader: $scriptUrl"
        )

        while (true) {
            currentCoroutineContext().ensureActive()
            lookupCached(key)?.let { return it }

            val created = CompletableDeferred<ParagraphOrderScriptInspection>()
            val existing = inFlight.putIfAbsent(key, created)
            if (existing != null) {
                try {
                    return existing.await()
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw cancelled
                    // 发起方被取消，当前仍在等待的调用接管拉取。
                    continue
                }
            }

            try {
                val scriptBody = loader(scriptUrl, referrer)
                val inspection = LinovelibParagraphOrderScriptParser.inspect(scriptBody)
                when (inspection) {
                    is ParagraphOrderScriptInspection.Supported -> {
                        rememberInMemory(key, inspection)
                        withContext(Dispatchers.IO) { persistRule(key, inspection.rule) }
                        diagnostics.info(
                            "CHAPTER_RULES_SYNCED",
                            linkedMapOf(
                                "source" to "network",
                                "script" to key,
                                "chapterlog" to inspection.rule.chapterLog,
                                "fixed" to inspection.rule.fixedParagraphs
                            )
                        )
                    }
                    is ParagraphOrderScriptInspection.Unsupported -> {
                        rememberInMemory(key, inspection)
                    }
                    ParagraphOrderScriptInspection.NoRules,
                    is ParagraphOrderScriptInspection.Incomplete -> Unit
                }
                inFlight.remove(key, created)
                created.complete(inspection)
                return inspection
            } catch (throwable: Throwable) {
                inFlight.remove(key, created)
                created.completeExceptionally(throwable)
                throw throwable
            }
        }
    }

    private suspend fun ensureDiskCacheLoaded() {
        if (diskLoaded || cacheFile == null) return
        withContext(Dispatchers.IO) {
            synchronized(diskLock) {
                if (diskLoaded) return@synchronized
                loadDiskCacheLocked()
                diskLoaded = true
            }
        }
    }

    private fun loadDiskCacheLocked() {
        val file = cacheFile ?: return
        if (!file.isFile) return
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        lines.forEach { line ->
            val (key, rule) = parseRuleLine(line) ?: return@forEach
            if (lookupCached(key) == null) {
                rememberInMemory(key, ParagraphOrderScriptInspection.Supported(rule))
            }
        }
    }

    private fun persistRule(key: String, rule: LinovelibParagraphOrderRule) {
        val file = cacheFile ?: return
        synchronized(diskLock) {
            runCatching {
                val existing = linkedMapOf<String, LinovelibParagraphOrderRule>()
                if (file.isFile) {
                    file.readLines(Charsets.UTF_8).forEach { line ->
                        val (url, parsed) = parseRuleLine(line) ?: return@forEach
                        existing[url] = parsed
                    }
                }
                existing.remove(key)
                existing[key] = rule
                while (existing.size > MAX_DISK_CACHE_ENTRIES) {
                    val oldest = existing.keys.firstOrNull() ?: break
                    existing.remove(oldest)
                }

                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                val serialized = existing.entries.joinToString("\n") { (url, entry) ->
                    listOf(
                        url,
                        entry.fixedParagraphs.toString(),
                        entry.multiplier.toString(),
                        entry.increment.toString(),
                        entry.modulus.toString(),
                        entry.chapterMultiplier.toString(),
                        entry.chapterIncrement.toString(),
                        entry.chapterLog.orEmpty()
                    ).joinToString("\t")
                }
                tmp.writeText(serialized, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(serialized, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun parseRuleLine(line: String): Pair<String, LinovelibParagraphOrderRule>? {
        val parts = line.split('\t')
        if (parts.size < 7) return null
        val url = parts[0].takeIf { it.isNotBlank() } ?: return null
        val rule = runCatching {
            LinovelibParagraphOrderRule(
                fixedParagraphs = parts[1].toInt(),
                multiplier = parts[2].toLong(),
                increment = parts[3].toLong(),
                modulus = parts[4].toLong(),
                chapterMultiplier = parts[5].toLong(),
                chapterIncrement = parts[6].toLong(),
                chapterLog = parts.getOrNull(7)?.takeIf { it.isNotBlank() }
            )
        }.getOrNull() ?: return null
        return normalizeKey(url) to rule
    }

    private fun normalizeKey(url: String): String =
        runCatching { LinovelibUrls.chapterPageUri(url).toString() }.getOrDefault(url)

    companion object {
        private const val MAX_MEMORY_CACHE_ENTRIES = 64
        private const val MAX_DISK_CACHE_ENTRIES = 8
        private const val MAX_INLINE_CACHE_ENTRIES = 16
        internal const val UNSUPPORTED_CACHE_TTL_MILLIS = 60_000L

        fun defaultBuiltinScripts(host: String): Map<String, LinovelibParagraphOrderRule> =
            mapOf("${host.trimEnd('/')}${LinovelibParagraphOrder.BUILTIN_SCRIPT_PATH}" to LinovelibParagraphOrder.BUILTIN_RULE)
    }
}

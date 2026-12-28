package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LinovelibParagraphOrderRulesTest {
    private fun capturedProductionRules(): String =
        requireNotNull(javaClass.getResource("/js/0k7t7iag-rules.js")).readText()

    private fun shuffleWithRule(chapterId: String, ordered: List<String>, rule: LinovelibParagraphOrderRule): List<String> {
        val fixed = rule.fixedParagraphs
        if (ordered.size <= fixed) return ordered
        val numericChapterId = chapterId.toLong()
        val permutation = ordered.indices.toMutableList()
        var seed = numericChapterId * rule.chapterMultiplier + rule.chapterIncrement
        for (index in ordered.lastIndex downTo fixed + 1) {
            seed = (seed * rule.multiplier + rule.increment) % rule.modulus
            val swapIndex = fixed +
                ((seed.toDouble() / rule.modulus) * (index - fixed + 1)).toInt()
            val value = permutation[index]
            permutation[index] = permutation[swapIndex]
            permutation[swapIndex] = value
        }
        return ordered.indices.map { rawIndex -> ordered[permutation[rawIndex]] }
    }

    private fun cleanRulesScript(
        rule: LinovelibParagraphOrderRule,
        chapterLog: String? = rule.chapterLog,
        seedOp: String = if (rule.chapterIncrement >= 0) "+ ${rule.chapterIncrement}" else "- ${-rule.chapterIncrement}",
        lcgIncOp: String = if (rule.increment >= 0) "+ ${rule.increment}" else "- ${-rule.increment}",
        modulusInFloor: Long = rule.modulus,
        radixExpr: String = "10",
        loopDirection: String = "for(var i=arr.length-1;i>0;i--)",
        inverseWrite: String = "restored[perm[k]]=pList[k].node;"
    ): String = buildString {
        appendLine("/* JIEQI_READER_RULES_BEGIN */")
        if (chapterLog != null) appendLine("/* chapterlog: $chapterLog */")
        append(
            """
            (function(){
              function run(){
                var cid = typeof ReadParams !== 'undefined' && ReadParams['chapterid'] ? parseInt(ReadParams['chapterid'], $radixExpr) : null;
                if(!cid) return;
                var box = document.querySelector('#acontent');
                if(!box) return;
                var nodes = Array.prototype.slice.call(box.childNodes), pList = [];
                for(var k=0;k<nodes.length;k++){
                  var n = nodes[k];
                  if(n.nodeType===1 && n.tagName.toLowerCase()==='p' && n.innerHTML.replace(/\s+/g,'').length>0)
                    pList.push({node:n, idx:k});
                }
                var count = pList.length;
                if(!count) return;
                var fixed = ${rule.fixedParagraphs};
                function shuffle(arr, seed){
                  seed = Number(seed);
                  $loopDirection{
                    seed = (seed * (${rule.multiplier}) $lcgIncOp) % (${rule.modulus});
                    var swap = Math.floor(seed / ($modulusInFloor) * (i + 1)), tmp = arr[i];
                    arr[i] = arr[swap]; arr[swap] = tmp;
                  }
                  return arr;
                }
                var initSeed = Number(cid) * (${rule.chapterMultiplier}) $seedOp, perm = [];
                if(count > fixed){
                  var head = [], tail = [];
                  for(var k=0;k<count;k++) (k<fixed?head:tail).push(k);
                  shuffle(tail, initSeed); perm = head.concat(tail);
                }
                var restored = [];
                for(var k=0;k<count;k++) $inverseWrite
              }
              setTimeout(run, 0);
            })();
            /* JIEQI_READER_RULES_END */
            """.trimIndent()
        )
    }

    @Test
    fun inspectParsesCapturedProductionScript0k7t7iag() {
        val inspection = LinovelibParagraphOrderScriptParser.inspect(capturedProductionRules())

        assertEquals(
            ParagraphOrderScriptInspection.Supported(LinovelibParagraphOrder.BUILTIN_RULE),
            inspection
        )
    }

    @Test
    fun inspectParsesRotatedParametersInObfuscatedScript() {
        // 复用真实混淆脚本结构，替换 chapterlog、固定段数、LCG 与种子算式表达式。
        val rotatedJs = capturedProductionRules()
            .replace("ab-0079235808711881320c6862", "ab-rotated-20270101")
            // fixed: 20 -> 12
            .replace("0xb3c+0x1*0x2641+0x3cd*-0xd", "0x20-0x14")
            // chapter multiplier: 872 -> 513, increment: 255 -> -17
            .replace("0xd*-0x18e+-0xb8*0x26+0x32ee", "0x200+0x1")
            .replace("-0x1b49+0x1a2c+-0x3*-0xb4", "-0x11")

        val inspection = LinovelibParagraphOrderScriptParser.inspect(rotatedJs)

        assertEquals(
            ParagraphOrderScriptInspection.Supported(
                LinovelibParagraphOrderRule(
                    fixedParagraphs = 12,
                    multiplier = 9302L,
                    increment = 49397L,
                    modulus = 233280L,
                    chapterMultiplier = 513L,
                    chapterIncrement = -17L,
                    chapterLog = "ab-rotated-20270101"
                )
            ),
            inspection
        )
    }

    @Test
    fun inspectParsesUnobfuscatedRulesScript() {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 8,
            multiplier = 11035L,
            increment = 12345L,
            modulus = 65536L,
            chapterMultiplier = 317L,
            chapterIncrement = -29L,
            chapterLog = "clean-v1"
        )
        val inspection = LinovelibParagraphOrderScriptParser.inspect(cleanRulesScript(rule))

        assertEquals(ParagraphOrderScriptInspection.Supported(rule), inspection)
    }

    @Test
    fun inspectReturnsNoRulesWhenMarkerIsAbsent() {
        val plainScript = "var jieqiUserView = { jieqiUserId: 0 }; console.log('readtools');"

        assertEquals(
            ParagraphOrderScriptInspection.NoRules,
            LinovelibParagraphOrderScriptParser.inspect(plainScript)
        )
    }

    @Test
    fun inspectReturnsIncompleteWhenEndMarkerIsMissing() {
        val truncated = cleanRulesScript(LinovelibParagraphOrder.BUILTIN_RULE)
            .substringBefore("/* JIEQI_READER_RULES_END */")

        val inspection = LinovelibParagraphOrderScriptParser.inspect(truncated)
        assertEquals(
            ParagraphOrderScriptInspection.Incomplete("missing JIEQI_READER_RULES_END marker"),
            inspection
        )
        assertFalse(inspection is ParagraphOrderScriptInspection.Unsupported)
    }

    @Test
    fun inspectRejectsModifiedAlgorithmVariantsToFailClosed() {
        val baseRule = LinovelibParagraphOrder.BUILTIN_RULE
        assertEquals(
            ParagraphOrderScriptInspection.Supported(baseRule),
            LinovelibParagraphOrderScriptParser.inspect(cleanRulesScript(baseRule))
        )
        val variants = listOf(
            Triple("reversed-write", cleanRulesScript(baseRule, inverseWrite = "restored[k]=pList[perm[k]].node;"), "inverse permutation"),
            Triple("forward-loop", cleanRulesScript(baseRule, loopDirection = "for(var i=0;i<arr.length-1;i++)"), "shuffle function"),
            Triple("xor-seed", cleanRulesScript(baseRule, seedOp = "+ 255 ^ 17"), "chapter seed"),
            Triple("mismatched-modulus", cleanRulesScript(baseRule, modulusInFloor = baseRule.modulus + 1), "shuffle function"),
            Triple("non-decimal-radix", cleanRulesScript(baseRule, radixExpr = "16"), "radix")
        )

        variants.forEach { (name, script, expectedReason) ->
            val inspection = LinovelibParagraphOrderScriptParser.inspect(script)
            assertTrue("$name should be Unsupported, got $inspection", inspection is ParagraphOrderScriptInspection.Unsupported)
            val reason = (inspection as ParagraphOrderScriptInspection.Unsupported).reason
            assertTrue("$name expected reason containing '$expectedReason', got '$reason'", expectedReason in reason)
        }
    }

    @Test
    fun builtinScriptUrlSkipsNetworkFetch() = runBlocking {
        val ordered = (1..30).map { "Para $it" }
        val shuffled = shuffleWithRule("101", ordered, LinovelibParagraphOrder.BUILTIN_RULE)
        val bodyHtml = shuffled.joinToString("") { "<p>$it</p>" }

        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent">$bodyHtml</div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/jquery-3.3.1.js"></script>
                    <script src="/themes/zhmb/js/readtools.js?few8a0"></script>
                    <script src="${LinovelibParagraphOrder.BUILTIN_SCRIPT_PATH}"></script>
                    """.trimIndent()
                )
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val rules = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                parser = LinovelibHtmlParser(site.host),
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                loadPage = client::loadChapterPage,
                host = site.host,
                paragraphOrderRules = rules
            )

            val chapter = loader.load("101", "100") { it }

            assertEquals(ordered.map(ParsedContentBlock::Text), chapter.blocks)
            assertEquals(listOf("/novel/100/101.html"), site.requests.map { it.path })
        }
    }

    @Test
    fun rotatedScriptIsFetchedOnceCachedAcrossPagesAndPersistedToDisk() = runBlocking {
        val cacheDir = Files.createTempDirectory("linovelib-rules-cache").toFile()
        try {
            val cacheFile = File(cacheDir, "paragraph-order-rules.tsv")
            val rotatedRule = LinovelibParagraphOrderRule(
                fixedParagraphs = 5,
                multiplier = 9302L,
                increment = 49397L,
                modulus = 233280L,
                chapterMultiplier = 513L,
                chapterIncrement = 91L,
                chapterLog = "ab-rotated-disk-test"
            )
            val page1Ordered = (1..15).map { "P1-$it" }
            val page2Ordered = (1..12).map { "P2-$it" }
            val page1Shuffled = shuffleWithRule("101", page1Ordered, rotatedRule)
            val page2Shuffled = shuffleWithRule("101", page2Ordered, rotatedRule)
            val scriptRequests = AtomicInteger()
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }

            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${page1Shuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'101_2.html'};</script>
                        <script src="https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js"></script>
                        <script src="/themes/zhmb/js/readtools.js?few8a0"></script>
                        <script src="/themes/zhmb/js/x9k2m4p1.js"></script>
                        """.trimIndent()
                    )
                    "/novel/100/101_2.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${page2Shuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                        <script src="/themes/zhmb/js/readtools.js?few8a0"></script>
                        <script src="/themes/zhmb/js/x9k2m4p1.js"></script>
                        """.trimIndent()
                    )
                    "/themes/zhmb/js/x9k2m4p1.js" -> {
                        scriptRequests.incrementAndGet()
                        exchange.respond(200, cleanRulesScript(rotatedRule))
                    }
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client(diagnostics)
                val firstStore = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = diagnostics,
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript
                )
                val firstLoader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host, firstStore
                )
                val firstChapter = firstLoader.load("101", "100") { it }

                assertEquals((page1Ordered + page2Ordered).map(ParsedContentBlock::Text), firstChapter.blocks)
                assertEquals(1, scriptRequests.get())
                assertTrue(site.requests.none { it.path.contains("readtools") })
                assertTrue(events.any { it.startsWith("CHAPTER_RULES_SYNCED ") && it.contains("chapterlog=ab-rotated-disk-test") })

                // 模拟应用重启：新建 RuleStore 读取磁盘缓存，不再请求原站脚本。
                val restartedStore = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = diagnostics,
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript
                )
                val restartedLoader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host, restartedStore
                )
                val secondChapter = restartedLoader.load("101", "100") { it }

                assertEquals((page1Ordered + page2Ordered).map(ParsedContentBlock::Text), secondChapter.blocks)
                assertEquals(1, scriptRequests.get())
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToSecondarySameOriginScriptWhenPrimaryAbsent() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 4,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 641L,
            chapterIncrement = 33L,
            chapterLog = "readtools-merged"
        )
        val ordered = (1..12).map { "Line $it" }
        val shuffled = shuffleWithRule("101", ordered, rule)

        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/readtools.js?v2"></script>
                    """.trimIndent()
                )
                "/themes/zhmb/js/readtools.js" -> exchange.respond(200, cleanRulesScript(rule))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host, store
            )

            val chapter = loader.load("101", "100") { it }
            assertEquals(ordered.map(ParsedContentBlock::Text), chapter.blocks)
        }
    }

    @Test
    fun inlineRulesScriptWorksWithoutExternalFetch() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 3,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 997L,
            chapterIncrement = 13L,
            chapterLog = "inline-v1"
        )
        val ordered = (1..10).map { "Inline $it" }
        val shuffled = shuffleWithRule("101", ordered, rule)

        LinovelibHttpTestSite { exchange ->
            exchange.respond(
                200,
                """
                <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                <script>${cleanRulesScript(rule)}</script>
                """.trimIndent()
            )
        }.use { site ->
            val client = site.client()
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host,
                LinovelibParagraphOrderRuleStore(site.host, LinovelibDiagnostics { _, _, _, _ -> }, fetchScript = client::loadScript)
            )

            val chapter = loader.load("101", "100") { it }
            assertEquals(ordered.map(ParsedContentBlock::Text), chapter.blocks)
            assertEquals(1, site.requests.size)
        }
    }

    @Test
    fun unsupportedRotatedScriptFailsClosedForTextPagesButAllowsIllustrationPages() = runBlocking {
        val brokenScript = cleanRulesScript(
            LinovelibParagraphOrder.BUILTIN_RULE,
            chapterLog = "ab-unsupported-algo",
            inverseWrite = "restored[k]=pList[perm[k]].node;"
        )
        val scriptRequests = AtomicInteger()

        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent"><p>One</p><p>Two</p><p>Three</p></div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/broken99.js"></script>
                    """.trimIndent()
                )
                "/novel/100/102.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent"><img src="/files/pic.jpg"></div>
                    <script>var ReadParams={chapterid:'102',url_next:'/novel/100/103.html'};</script>
                    <script src="/themes/zhmb/js/broken99.js"></script>
                    """.trimIndent()
                )
                "/themes/zhmb/js/broken99.js" -> {
                    scriptRequests.incrementAndGet()
                    exchange.respond(200, brokenScript)
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host, store
            )

            val firstFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(firstFailure is UnsupportedParagraphOrderScriptException)
            // 不支持的脚本结果在内存中记住，后续章节不会重复拉取同一脚本，仍保持 Fail-Closed。
            val secondFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(secondFailure is UnsupportedParagraphOrderScriptException)
            assertEquals(1, scriptRequests.get())

            // 纯插图页（0 或 1 段）不受影响。
            val illustration = loader.load("102", "100") { it }
            assertEquals(listOf(ParsedContentBlock.Image("${site.host}/files/pic.jpg")), illustration.blocks)
        }
    }

    @Test
    fun missingRulesScriptOnPageWithExternalScriptsFailsClosed() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent"><p>One</p><p>Two</p></div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/readtools.js?few8a0"></script>
                    """.trimIndent()
                )
                "/themes/zhmb/js/readtools.js" -> exchange.respond(200, "var readtools = true;")
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host, store
            )

            val failure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(failure is UnsupportedParagraphOrderScriptException)
        }
    }

    @Test
    fun transientScriptFetchErrorIsNotCachedAndRecoversOnRetry() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 2,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 419L,
            chapterIncrement = 7L,
            chapterLog = "ab-flaky-ok"
        )
        val ordered = (1..8).map { "P$it" }
        val shuffled = shuffleWithRule("101", ordered, rule)
        val attempts = AtomicInteger()

        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/flaky123.js"></script>
                    """.trimIndent()
                )
                "/themes/zhmb/js/flaky123.js" -> {
                    if (attempts.incrementAndGet() == 1) exchange.respond(404)
                    else exchange.respond(200, cleanRulesScript(rule))
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host, store
            )

            assertTrue(runCatching { loader.load("101", "100") { it } }.exceptionOrNull() is LinovelibHttpStatusException)
            val recovered = loader.load("101", "100") { it }
            assertEquals(ordered.map(ParsedContentBlock::Text), recovered.blocks)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun waiterTakesOverScriptFetchWhenOwnerCoroutineIsCancelled() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 2,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 311L,
            chapterIncrement = 5L,
            chapterLog = "ab-takeover"
        )
        val firstStarted = CompletableDeferred<Unit>()
        val fetchCount = AtomicInteger()
        val store = LinovelibParagraphOrderRuleStore(
            host = LinovelibUrls.HOST,
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
            fetchScript = { _, _ ->
                if (fetchCount.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    awaitCancellation()
                }
                cleanRulesScript(rule)
            }
        )
        val parser = LinovelibHtmlParser()
        val html = """
            <div id="acontent"><p>A</p><p>B</p><p>C</p></div>
            <script src="/themes/zhmb/js/takeover1.js"></script>
        """.trimIndent()
        val url = LinovelibUrls.chapter(LinovelibUrls.HOST, "1", "101")

        val owner = async { store.resolve(parser.prepareChapterContent("101", html, url), url) }
        withTimeout(5_000) { firstStarted.await() }
        val waiter = async { store.resolve(parser.prepareChapterContent("101", html, url), url) }
        kotlinx.coroutines.yield()
        owner.cancelAndJoin()

        val resolved = withTimeout(5_000) { waiter.await() }
        assertEquals(rule, resolved)
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun inspectEvaluatesUnparenthesizedMinusLeadingMultiTermExpressionsCorrectly() {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 6,
            multiplier = 9302L,
            increment = 256L,
            modulus = 233280L,
            chapterMultiplier = 872L,
            chapterIncrement = 256L,
            chapterLog = "minus-multi-term"
        )
        val script = cleanRulesScript(
            rule = rule,
            lcgIncOp = "- 0x100 + 0x200",
            seedOp = "- 0x100 + 0x200"
        )

        assertEquals(
            ParagraphOrderScriptInspection.Supported(rule),
            LinovelibParagraphOrderScriptParser.inspect(script)
        )
    }

    @Test
    fun inspectAndRestoreRejectUnsafeNegativeMultipliersOversizedModulusAndNegativeSeed() {
        val baseRule = LinovelibParagraphOrder.BUILTIN_RULE
        val negativeChapterMultScript = cleanRulesScript(baseRule)
            .replace("Number(cid) * (${baseRule.chapterMultiplier})", "Number(cid) * (-872)")
        assertTrue(
            LinovelibParagraphOrderScriptParser.inspect(negativeChapterMultScript)
                is ParagraphOrderScriptInspection.Unsupported
        )

        val oversizedMod = LinovelibParagraphOrderRule.MAX_SAFE_MODULUS + 1L
        val oversizedModScript = cleanRulesScript(baseRule)
            .replace("(${baseRule.modulus})", "($oversizedMod)")
        assertTrue(
            LinovelibParagraphOrderScriptParser.inspect(oversizedModScript)
                is ParagraphOrderScriptInspection.Unsupported
        )

        val negativeSeedRule = LinovelibParagraphOrderRule(
            fixedParagraphs = 2,
            multiplier = 10L,
            increment = -1_000L,
            modulus = 233280L,
            chapterMultiplier = 5L,
            chapterIncrement = -20L
        )
        val failure = runCatching {
            LinovelibParagraphOrder.restore("1", listOf("A", "B", "C", "D"), negativeSeedRule)
        }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException on negative seed, got $failure", failure is IllegalArgumentException)
    }

    @Test
    fun transient200NonRuleResponseDoesNotPoisonCacheWhileConfirmedStaticSiblingIsCached() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 2,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 419L,
            chapterIncrement = 7L,
            chapterLog = "cdn-recover"
        )
        val ordered = (1..8).map { "P$it" }
        val shuffled = shuffleWithRule("101", ordered, rule)
        val helperRequests = AtomicInteger()
        val rotatedRequests = AtomicInteger()

        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(
                    200,
                    """
                    <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                    <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                    <script src="/themes/zhmb/js/helper.js"></script>
                    <script src="/themes/zhmb/js/cdn-rotated.js"></script>
                    """.trimIndent()
                )
                "/themes/zhmb/js/helper.js" -> {
                    helperRequests.incrementAndGet()
                    exchange.respond(200, "var helper = 1;")
                }
                "/themes/zhmb/js/cdn-rotated.js" -> {
                    if (rotatedRequests.incrementAndGet() == 1) {
                        exchange.respond(200, "<html>temporary cdn hiccup</html>")
                    } else {
                        exchange.respond(200, cleanRulesScript(rule))
                    }
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client()
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                client::loadChapterPage, site.host, store
            )

            // 首次拉取遇到瞬时 HTTP 200 非规则响应，失败但不把 cdn-rotated.js 永久缓存为 NoRules。
            assertTrue(runCatching { loader.load("101", "100") { it } }.exceptionOrNull() is UnsupportedParagraphOrderScriptException)
            // 第二次恢复后加载成功，并缓存已确认非规则的 sibling helper.js。
            assertEquals(ordered.map(ParsedContentBlock::Text), loader.load("101", "100") { it }.blocks)
            assertEquals(2, rotatedRequests.get())
            assertEquals(2, helperRequests.get())
            // 第三次命中缓存，helper.js 与 cdn-rotated.js 均不再请求网络。
            assertEquals(ordered.map(ParsedContentBlock::Text), loader.load("101", "100") { it }.blocks)
            assertEquals(2, rotatedRequests.get())
            assertEquals(2, helperRequests.get())
        }
    }

    @Test
    fun corruptedLineInDiskCacheDoesNotBlockLoadingSubsequentValidRules() = runBlocking {
        val cacheDir = Files.createTempDirectory("linovelib-rules-badline").toFile()
        try {
            val cacheFile = File(cacheDir, "paragraph-order-rules.tsv")
            val validRule = LinovelibParagraphOrderRule(
                fixedParagraphs = 3,
                multiplier = 9302L,
                increment = 49397L,
                modulus = 233280L,
                chapterMultiplier = 513L,
                chapterIncrement = 11L,
                chapterLog = "valid-after-corrupt"
            )
            val ordered = (1..8).map { "Line $it" }
            val shuffled = shuffleWithRule("101", ordered, validRule)
            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                        <script src="/themes/zhmb/js/good.js"></script>
                        """.trimIndent()
                    )
                    else -> exchange.respond(404)
                }
            }.use { site ->
                cacheFile.writeText(
                    listOf(
                        "${site.host}/themes/zhmb/js/corrupt.js\t-5\t9302\t49397\t233280\t872\t255\tbad",
                        "${site.host}/themes/zhmb/js/good.js\t3\t9302\t49397\t233280\t513\t11\tvalid-after-corrupt"
                    ).joinToString("\n"),
                    Charsets.UTF_8
                )
                var fetched = 0
                val store = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    cacheFile = cacheFile,
                    fetchScript = { _, _ -> fetched++; error("Should hit disk cache") }
                )
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                    site.client()::loadChapterPage, site.host, store
                )
                assertEquals(ordered.map(ParsedContentBlock::Text), loader.load("101", "100") { it }.blocks)
                assertEquals(0, fetched)
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun cachedOrBuiltinRuleScriptWinsBeforeFetchingPrecedingUnknownThemeScripts() = runBlocking {
        val cacheDir = Files.createTempDirectory("linovelib-rules-preflight").toFile()
        try {
            val cacheFile = File(cacheDir, "paragraph-order-rules.tsv")
            val rotatedRule = LinovelibParagraphOrderRule(
                fixedParagraphs = 4,
                multiplier = 9302L,
                increment = 49397L,
                modulus = 233280L,
                chapterMultiplier = 577L,
                chapterIncrement = 19L,
                chapterLog = "ab-preflight-disk"
            )
            val builtinOrdered = (1..26).map { "B-$it" }
            val builtinShuffled = shuffleWithRule("101", builtinOrdered, LinovelibParagraphOrder.BUILTIN_RULE)
            val rotatedOrdered = (1..12).map { "R-$it" }
            val rotatedShuffled = shuffleWithRule("102", rotatedOrdered, rotatedRule)
            val helperRequests = AtomicInteger()

            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${builtinShuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                        <script src="/themes/zhmb/js/widget-broken.js"></script>
                        <script src="${LinovelibParagraphOrder.BUILTIN_SCRIPT_PATH}"></script>
                        """.trimIndent()
                    )
                    "/novel/100/102.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${rotatedShuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'102',url_next:'/novel/100/103.html'};</script>
                        <script src="/themes/zhmb/js/helper-before.js"></script>
                        <script src="/themes/zhmb/js/disk-rotated.js"></script>
                        """.trimIndent()
                    )
                    "/themes/zhmb/js/helper-before.js" -> {
                        helperRequests.incrementAndGet()
                        exchange.respond(200, "var helper = 1;")
                    }
                    "/themes/zhmb/js/disk-rotated.js" -> exchange.respond(200, cleanRulesScript(rotatedRule))
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client()
                val firstStore = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript
                )
                val firstLoader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                    client::loadChapterPage, site.host, firstStore
                )

                // 内置脚本前存在返回 404 的未知 /themes/*.js 时，直接命中内置表而不联网请求前序脚本。
                val builtinChapter = firstLoader.load("101", "100") { it }
                assertEquals(builtinOrdered.map(ParsedContentBlock::Text), builtinChapter.blocks)
                assertTrue(site.requests.none { it.path.endsWith("widget-broken.js") })

                // 首次加载轮换脚本后落盘；重启后即使前序 helper-before.js 不在磁盘缓存，也不应再次联网拉取。
                val rotatedChapter = firstLoader.load("102", "100") { it }
                assertEquals(rotatedOrdered.map(ParsedContentBlock::Text), rotatedChapter.blocks)
                assertEquals(1, helperRequests.get())

                val restartedStore = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript
                )
                val restartedLoader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                    client::loadChapterPage, site.host, restartedStore
                )
                val restartedChapter = restartedLoader.load("102", "100") { it }
                assertEquals(rotatedOrdered.map(ParsedContentBlock::Text), restartedChapter.blocks)
                assertEquals(1, helperRequests.get())
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun incompleteExternalRulesScriptThrowsIoExceptionPreservesResumeAndRecoversWithoutCaching() = runBlocking {
        val cacheDir = Files.createTempDirectory("linovelib-rules-incomplete-ext").toFile()
        try {
            val cacheFile = File(cacheDir, "paragraph-order-rules.tsv")
            val rotatedRule = LinovelibParagraphOrderRule(
                fixedParagraphs = 3,
                multiplier = 9302L,
                increment = 49397L,
                modulus = 233280L,
                chapterMultiplier = 521L,
                chapterIncrement = 19L,
                chapterLog = "ab-incomplete-recover"
            )
            val completeScript = cleanRulesScript(rotatedRule)
            val truncatedScript = completeScript.substringBefore("/* JIEQI_READER_RULES_END */")
            val page2Ordered = (1..10).map { "P2-$it" }
            val page2Shuffled = shuffleWithRule("101", page2Ordered, rotatedRule)
            val scriptRequests = AtomicInteger()
            val page1Requests = AtomicInteger()
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }

            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> {
                        page1Requests.incrementAndGet()
                        exchange.respond(
                            200,
                            """
                            <div id="acontent"><p>Page1</p></div>
                            <script>var ReadParams={chapterid:'101',url_next:'101_2.html'};</script>
                            """.trimIndent()
                        )
                    }
                    "/novel/100/101_2.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${page2Shuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                        <script src="/themes/zhmb/js/trunc01.js"></script>
                        """.trimIndent()
                    )
                    "/themes/zhmb/js/trunc01.js" -> {
                        if (scriptRequests.incrementAndGet() == 1) exchange.respond(200, truncatedScript)
                        else exchange.respond(200, completeScript)
                    }
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client(diagnostics)
                val store = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = diagnostics,
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript
                )
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host, store
                )

                val failure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
                assertTrue("Expected IncompleteParagraphOrderScriptException, got $failure", failure is IncompleteParagraphOrderScriptException)
                assertTrue(failure is IOException)
                assertFalse(failure is UnsupportedParagraphOrderScriptException)
                assertEquals("${site.host}/themes/zhmb/js/trunc01.js", (failure as IncompleteParagraphOrderScriptException).scriptKey)
                assertTrue(events.any { it.startsWith("CHAPTER_RULES_INCOMPLETE ") && it.contains("source=script") })
                assertTrue(events.none { it.startsWith("CHAPTER_RULES_UNSUPPORTED ") })
                assertFalse(cacheFile.exists())

                // 截断脚本不写入缓存，且 Incomplete 属于可续取 IOException，重试时保留第 1 页进度并自动恢复。
                val recovered = loader.load("101", "100") { it }
                assertEquals((listOf("Page1") + page2Ordered).map(ParsedContentBlock::Text), recovered.blocks)
                assertEquals(2, scriptRequests.get())
                assertEquals(1, page1Requests.get())
                assertTrue(events.any { it.startsWith("CHAPTER_RESUME ") && it.contains("pages=1") })
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun concurrentIncompleteExternalScriptCoalescesInFlightWithoutCachingSubsequentRetry() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 2,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 409L,
            chapterIncrement = 13L,
            chapterLog = "ab-incomplete-coalesce"
        )
        val completeScript = cleanRulesScript(rule)
        val truncatedScript = completeScript.substringBefore("/* JIEQI_READER_RULES_END */")
        val firstFetchStarted = CompletableDeferred<Unit>()
        val releaseFirstFetch = CompletableDeferred<Unit>()
        val fetchCount = AtomicInteger()
        val store = LinovelibParagraphOrderRuleStore(
            host = LinovelibUrls.HOST,
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
            fetchScript = { _, _ ->
                if (fetchCount.incrementAndGet() == 1) {
                    firstFetchStarted.complete(Unit)
                    releaseFirstFetch.await()
                    truncatedScript
                } else {
                    completeScript
                }
            }
        )
        val parser = LinovelibHtmlParser()
        val html = """
            <div id="acontent"><p>A</p><p>B</p><p>C</p></div>
            <script src="/themes/zhmb/js/coalesce-trunc.js"></script>
        """.trimIndent()
        val url = LinovelibUrls.chapter(LinovelibUrls.HOST, "1", "101")

        val first = async { runCatching { store.resolve(parser.prepareChapterContent("101", html, url), url) } }
        withTimeout(5_000) { firstFetchStarted.await() }
        val second = async { runCatching { store.resolve(parser.prepareChapterContent("101", html, url), url) } }
        kotlinx.coroutines.yield()
        releaseFirstFetch.complete(Unit)

        assertTrue(first.await().exceptionOrNull() is IncompleteParagraphOrderScriptException)
        assertTrue(second.await().exceptionOrNull() is IncompleteParagraphOrderScriptException)
        assertEquals(1, fetchCount.get())

        val recovered = store.resolve(parser.prepareChapterContent("101", html, url), url)
        assertEquals(rule, recovered)
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun incompleteInlineRulesScriptThrowsIoExceptionWithoutCachingAndRecovers() = runBlocking {
        val rule = LinovelibParagraphOrderRule(
            fixedParagraphs = 3,
            multiplier = 9302L,
            increment = 49397L,
            modulus = 233280L,
            chapterMultiplier = 733L,
            chapterIncrement = 29L,
            chapterLog = "inline-incomplete-recover"
        )
        val completeScript = cleanRulesScript(rule)
        val truncatedScript = completeScript.substringBefore("/* JIEQI_READER_RULES_END */")
        val unsupportedScript = cleanRulesScript(
            rule,
            chapterLog = "inline-unsupported-uncached",
            inverseWrite = "restored[k]=pList[perm[k]].node;"
        )
        val ordered = (1..10).map { "Inline-$it" }
        val shuffled = shuffleWithRule("101", ordered, rule)
        val pageRequests = AtomicInteger()
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }

        LinovelibHttpTestSite { exchange ->
            val script = when (pageRequests.incrementAndGet()) {
                1 -> truncatedScript
                2 -> unsupportedScript
                else -> completeScript
            }
            exchange.respond(
                200,
                """
                <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                <script>$script</script>
                """.trimIndent()
            )
        }.use { site ->
            val client = site.client(diagnostics)
            val store = LinovelibParagraphOrderRuleStore(
                host = site.host,
                diagnostics = diagnostics,
                fetchScript = client::loadScript
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host, store
            )

            val failure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue("Expected IncompleteParagraphOrderScriptException, got $failure", failure is IncompleteParagraphOrderScriptException)
            assertTrue(failure is IOException)
            assertFalse(failure is UnsupportedParagraphOrderScriptException)
            assertEquals("inline", (failure as IncompleteParagraphOrderScriptException).scriptKey)
            assertEquals(0, store.inlineCacheSize())
            assertTrue(events.any { it.startsWith("CHAPTER_RULES_INCOMPLETE ") && it.contains("source=inline") })
            assertTrue(events.none { it.startsWith("CHAPTER_RULES_UNSUPPORTED ") })

            val unsupportedFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue("Expected UnsupportedParagraphOrderScriptException, got $unsupportedFailure", unsupportedFailure is UnsupportedParagraphOrderScriptException)
            assertEquals(0, store.inlineCacheSize())

            val recovered = loader.load("101", "100") { it }
            assertEquals(ordered.map(ParsedContentBlock::Text), recovered.blocks)
            assertEquals(1, store.inlineCacheSize())
            assertEquals(3, pageRequests.get())
        }
    }

    @Test
    fun unsupportedExternalScriptCachesForTtlNeverPersistsToDiskAndRecoversAfterExpiry() = runBlocking {
        val cacheDir = Files.createTempDirectory("linovelib-rules-unsupported-ttl").toFile()
        try {
            val cacheFile = File(cacheDir, "paragraph-order-rules.tsv")
            val fixedRule = LinovelibParagraphOrderRule(
                fixedParagraphs = 4,
                multiplier = 9302L,
                increment = 49397L,
                modulus = 233280L,
                chapterMultiplier = 613L,
                chapterIncrement = 41L,
                chapterLog = "ab-fixed-after-ttl"
            )
            val brokenScript = cleanRulesScript(
                LinovelibParagraphOrder.BUILTIN_RULE,
                chapterLog = "ab-unsupported-ttl",
                inverseWrite = "restored[k]=pList[perm[k]].node;"
            )
            val fixedScript = cleanRulesScript(fixedRule)
            val ordered = (1..12).map { "Ttl-$it" }
            val shuffled = shuffleWithRule("101", ordered, fixedRule)
            val scriptRequests = AtomicInteger()
            var serveFixed = false
            var now = 1_000L

            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(
                        200,
                        """
                        <div id="acontent">${shuffled.joinToString("") { "<p>$it</p>" }}</div>
                        <script>var ReadParams={chapterid:'101',url_next:'/novel/100/102.html'};</script>
                        <script src="/themes/zhmb/js/ttl-broken.js"></script>
                        """.trimIndent()
                    )
                    "/themes/zhmb/js/ttl-broken.js" -> {
                        scriptRequests.incrementAndGet()
                        exchange.respond(200, if (serveFixed) fixedScript else brokenScript)
                    }
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client()
                val store = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript,
                    nowMillis = { now }
                )
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                    client::loadChapterPage, site.host, store
                )

                val firstFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
                assertTrue(firstFailure is UnsupportedParagraphOrderScriptException)
                assertEquals(1, scriptRequests.get())
                assertFalse(cacheFile.exists())

                // 60 秒 TTL 内保持内存缓存，不重复拉取，且永不落盘。
                serveFixed = true
                now = 1_000L + LinovelibParagraphOrderRuleStore.UNSUPPORTED_CACHE_TTL_MILLIS - 1L
                val cachedFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
                assertTrue(cachedFailure is UnsupportedParagraphOrderScriptException)
                assertEquals(1, scriptRequests.get())
                assertFalse(cacheFile.exists())

                // 满 60 秒 TTL 后过期重拉，服务端恢复后自动加载成功并落盘有效规则。
                now = 1_000L + LinovelibParagraphOrderRuleStore.UNSUPPORTED_CACHE_TTL_MILLIS
                val recovered = loader.load("101", "100") { it }
                assertEquals(ordered.map(ParsedContentBlock::Text), recovered.blocks)
                assertEquals(2, scriptRequests.get())
                assertTrue(cacheFile.isFile)

                val restartedStore = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    cacheFile = cacheFile,
                    fetchScript = client::loadScript,
                    nowMillis = { now }
                )
                val restartedLoader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> },
                    client::loadChapterPage, site.host, restartedStore
                )
                val fromDisk = restartedLoader.load("101", "100") { it }
                assertEquals(ordered.map(ParsedContentBlock::Text), fromDisk.blocks)
                assertEquals(2, scriptRequests.get())
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun unsupportedOrderNotifierSuppressesWhileActiveAndUnlocksAfterFallbackTimeoutWithoutResettingTimer() {
        var now = 10_000L
        val shown = mutableListOf<String>()
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { message, _ -> shown += message },
            nowMillis = { now }
        )
        val error = UnsupportedParagraphOrderScriptException("broken.js", "chapter failed")
        val expected = "无法正确解析正文，请检查插件是否有更新"

        // 首次失败立即弹出；未收到 onHidden 回调（如 API 24-29 或 ROM 吞回调）时，4 秒内抑制重弹且不刷新计时器。
        notifier.notify(error)
        assertEquals(listOf(expected), shown)

        now = 12_500L
        notifier.notify(UnsupportedParagraphOrderScriptException("missing", "different key"))
        assertEquals(1, shown.size)

        now = 13_999L
        notifier.notify(error)
        assertEquals(1, shown.size)

        // 满 4 秒兜底超时后立即允许再次弹出（证明 12.5s 与 13.999s 的抑制没有重置计时器）。
        now = 14_000L
        notifier.notify(error)
        assertEquals(listOf(expected, expected), shown)
    }

    @Test
    fun unsupportedOrderNotifierUnlocksImmediatelyOnHiddenCallbackAndIgnoresStaleCallbacks() {
        var now = 10_000L
        val shown = mutableListOf<String>()
        val callbacks = mutableListOf<() -> Unit>()
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { message, onHidden ->
                shown += message
                callbacks += onHidden
            },
            nowMillis = { now }
        )
        val error = UnsupportedParagraphOrderScriptException("broken.js", "chapter failed")

        notifier.notify(error)
        assertEquals(1, shown.size)

        now = 10_100L
        notifier.notify(error)
        assertEquals(1, shown.size)

        // API 30+ Toast.Callback.onToastHidden 触发后，即使未满 4 秒也立刻解锁下一次提示。
        now = 10_200L
        callbacks[0]()
        now = 10_201L
        notifier.notify(error)
        assertEquals(2, shown.size)

        // 兜底超时后弹出第 3 条；第 2 条迟到的旧回调不得误清除第 3 条的显示中状态。
        now = 14_201L
        notifier.notify(error)
        assertEquals(3, shown.size)

        now = 14_300L
        callbacks[1]()
        now = 14_400L
        notifier.notify(error)
        assertEquals(3, shown.size)

        callbacks[2]()
        notifier.notify(error)
        assertEquals(4, shown.size)
    }

    @Test
    fun unsupportedOrderNotifierDeduplicatesSameOwnerAndChapterWhileAllowingNewOwnerOrChapter() {
        var now = 1_000L
        val shown = mutableListOf<String>()
        var latestHidden: (() -> Unit)? = null
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { message, onHidden ->
                shown += message
                latestHidden = onHidden
            },
            nowMillis = { now }
        )
        val error = UnsupportedParagraphOrderScriptException("broken.js", "chapter failed")
        val ownerA = Job()
        val ownerB = Job()
        val ownerC = Job()
        try {
            notifier.notify(error, ownerA, ReaderChapterKey("100", "101"))
            assertEquals(1, shown.size)

            // ownerC 在 Toast 显示期间被活性去重抑制，不应提前消耗 ownerC 的章节去重名额。
            notifier.notify(error, ownerC, ReaderChapterKey("100", "101"))
            assertEquals(1, shown.size)
            assertFalse(notifier.hasTrackedOwner(ownerC))

            latestHidden?.invoke()
            now += 10_000L

            // 同一 owner 重试同一章（含 linovelib-v3: 前缀规范化写法）不再重复弹，防止后台下载/导出刷屏。
            notifier.notify(error, ownerA, ReaderChapterKey("100", "101"))
            notifier.notify(error, ownerA, ReaderChapterKey("100", LinovelibChapterIds.forApp("101")))
            assertEquals(1, shown.size)

            // 同一 owner 换章节可立即弹出。
            notifier.notify(error, ownerA, ReaderChapterKey("100", "102"))
            assertEquals(2, shown.size)

            latestHidden?.invoke()
            // 新 owner 打开同一章节可立即弹出。
            notifier.notify(error, ownerB, ReaderChapterKey("100", "101"))
            assertEquals(3, shown.size)

            latestHidden?.invoke()
            // 此前因屏幕已有 Toast 而被抑制的 ownerC 现在可以正常弹出一次。
            notifier.notify(error, ownerC, ReaderChapterKey("100", "101"))
            assertEquals(4, shown.size)
        } finally {
            ownerA.cancel()
            ownerB.cancel()
            ownerC.cancel()
        }
    }

    @Test
    fun unsupportedOrderNotifierReleasesOwnersOnCompletionAndClearOwnersWithoutLeaks() {
        val now = 1_000L
        val shown = mutableListOf<String>()
        var latestHidden: (() -> Unit)? = null
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { message, onHidden ->
                shown += message
                latestHidden = onHidden
            },
            nowMillis = { now }
        )
        val error = UnsupportedParagraphOrderScriptException("broken.js", "chapter failed")
        val chapter = ReaderChapterKey("100", "101")

        // 已完成的 owner 不写入登记表。
        val completedOwner = Job().apply { complete() }
        notifier.notify(error, completedOwner, chapter)
        assertEquals(1, shown.size)
        assertEquals(0, notifier.trackedOwnerCount())
        latestHidden?.invoke()

        // 活跃 owner 完成后自动清理，无残留。
        val owner1 = Job()
        notifier.notify(error, owner1, chapter)
        assertEquals(2, shown.size)
        assertEquals(1, notifier.trackedOwnerCount())
        assertTrue(notifier.hasTrackedOwner(owner1))
        owner1.complete()
        assertEquals(0, notifier.trackedOwnerCount())
        assertFalse(notifier.hasTrackedOwner(owner1))
        latestHidden?.invoke()

        // 迟到的完成回调必须按条目身份校验，不得误删 clearOwners 后重新登记的条目，且句柄会被及时释放。
        val capturedHandlers = mutableListOf<(Throwable?) -> Unit>()
        var disposedCount = 0
        var clearDuringRegistration = false
        var completeDuringRegistration = false
        var completed = false
        val proxyOwner = Proxy.newProxyInstance(
            Job::class.java.classLoader,
            arrayOf(Job::class.java)
        ) { proxy, method, args ->
            when {
                method.name == "isCompleted" -> completed
                method.name == "invokeOnCompletion" && args?.size == 1 -> {
                    @Suppress("UNCHECKED_CAST")
                    capturedHandlers += args[0] as (Throwable?) -> Unit
                    if (clearDuringRegistration) {
                        clearDuringRegistration = false
                        notifier.clearOwners()
                    }
                    if (completeDuringRegistration) {
                        completeDuringRegistration = false
                        completed = true
                    }
                    DisposableHandle { disposedCount++ }
                }
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === args?.firstOrNull()
                method.name == "toString" -> "TestJobProxy"
                else -> error("Unexpected Job method: ${method.name}")
            }
        } as Job

        notifier.notify(error, proxyOwner, chapter)
        assertEquals(3, shown.size)
        assertEquals(1, notifier.trackedOwnerCount())
        assertEquals(0, disposedCount)

        notifier.clearOwners()
        assertEquals(0, notifier.trackedOwnerCount())
        assertFalse(notifier.hasTrackedOwner(proxyOwner))
        assertEquals(1, disposedCount)
        latestHidden?.invoke()

        // clearOwners 后重新登记；旧回调迟到触发时不得误删新条目。
        notifier.notify(error, proxyOwner, chapter)
        assertEquals(4, shown.size)
        assertEquals(1, notifier.trackedOwnerCount())
        capturedHandlers[0](null)
        assertEquals(1, notifier.trackedOwnerCount())
        assertTrue(notifier.hasTrackedOwner(proxyOwner))

        // 当前条目的完成回调触发后正常移除。
        capturedHandlers[1](null)
        assertEquals(0, notifier.trackedOwnerCount())
        assertFalse(notifier.hasTrackedOwner(proxyOwner))
        latestHidden?.invoke()

        // 注册完成回调期间若并发发生 clearOwners，句柄应立即释放且不残留条目。
        clearDuringRegistration = true
        notifier.notify(error, proxyOwner, chapter)
        assertEquals(5, shown.size)
        assertEquals(0, notifier.trackedOwnerCount())
        assertEquals(2, disposedCount)
        latestHidden?.invoke()

        // 注册完成回调期间若 owner 恰好完成，条目应立即移除并释放句柄。
        completeDuringRegistration = true
        notifier.notify(error, proxyOwner, chapter)
        assertEquals(6, shown.size)
        assertEquals(0, notifier.trackedOwnerCount())
        assertEquals(3, disposedCount)
    }

    @Test
    fun unsupportedOrderNotifierClearsShowingStateWhenShowMessageThrowsSynchronously() {
        val now = 1_000L
        val attempts = AtomicInteger()
        val shown = mutableListOf<String>()
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { message, _ ->
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("toast failed")
                }
                shown += message
            },
            nowMillis = { now }
        )
        val error = UnsupportedParagraphOrderScriptException("broken.js", "chapter failed")

        assertTrue(runCatching { notifier.notify(error) }.exceptionOrNull() is IllegalStateException)
        notifier.notify(error)
        assertEquals(listOf("无法正确解析正文，请检查插件是否有更新"), shown)
    }

    @Test
    fun concurrentChaptersWithTheSameUnsupportedScriptShowOneMessage() = runBlocking {
        val shown = AtomicInteger()
        val notifier = LinovelibUnsupportedOrderNotifier(
            showMessage = { _ -> shown.incrementAndGet() },
            nowMillis = { 0L }
        )
        val start = CompletableDeferred<Unit>()
        val chapters = List(8) { chapter ->
            async(Dispatchers.Default) {
                start.await()
                notifier.notify(UnsupportedParagraphOrderScriptException("broken.js", "chapter $chapter"))
            }
        }
        start.complete(Unit)
        chapters.forEach { it.await() }
        assertEquals(1, shown.get())
    }
}

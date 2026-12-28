package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal class UnsupportedParagraphOrderScriptException(
    val scriptKey: String,
    message: String
) : IllegalStateException(message)

internal class IncompleteParagraphOrderScriptException(
    val scriptKey: String,
    message: String
) : IOException(message)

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

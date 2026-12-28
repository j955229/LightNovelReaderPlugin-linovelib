package io.nightfish.lightnovelreader.plugin.linovelib.source

internal object LinovelibDataSourceConfiguration {
    const val cacheEntriesPerType = 256
    const val cacheTimeoutMillis = 21_600_000
    const val exploreTabCacheMillis = 5 * 60_000L
    // 搜索与阅读共用同一份本地识别实现；发版时可一键关闭，不是运行时应急开关。
    const val autoRecognizeCaptcha = true
    val recommendationTitles = listOf("勇者新推", "新书抢鲜", "人气完本")
}

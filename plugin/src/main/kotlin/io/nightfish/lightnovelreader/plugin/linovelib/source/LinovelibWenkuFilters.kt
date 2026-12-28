package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.bookshelf.MutableBookshelf
import io.nightfish.lightnovelreader.api.util.LocalString
import io.nightfish.lightnovelreader.api.util.local
import io.nightfish.lightnovelreader.api.web.explore.filter.Filter
import io.nightfish.lightnovelreader.api.web.explore.filter.SingleChoiceFilter

internal class LinovelibWenkuFilters(private val host: String) {
    // Values follow the public wenku page's data-filter-type / data-filter-value controls.
    private val region = WenkuChoice("地区", linkedMapOf(
        "不限" to "0", "日本轻小说" to "1", "华文轻小说" to "2", "Web轻小说" to "3",
        "韩国轻小说" to "5"
    ))
    private val themeMenus = THEME_GROUPS.mapIndexed { index, codes ->
        WenkuThemeChoice("主题${index + 1}", codes)
    }
    private val order = WenkuChoice("排序", linkedMapOf(
        "最近更新" to "lastupdate", "最新入库" to "postdate", "周点击" to "weekvisit",
        "月点击" to "monthvisit", "周推荐" to "weekvote", "月推荐" to "monthvote",
        "周鲜花" to "weekflower", "月鲜花" to "monthflower", "字数" to "words", "收藏数" to "goodnum"
    ))
    private val animation = WenkuChoice("动画", linkedMapOf(
        "不限" to "0", "已动画化" to "1", "未动画化" to "2"
    ))
    private val words = WenkuChoice("字数", linkedMapOf(
        "不限" to "0", "30万以下" to "1", "30-50万" to "2", "50-100万" to "3",
        "100-200万" to "4", "200万以上" to "5"
    ))
    private val status = WenkuChoice("状态", linkedMapOf(
        "不限" to "0", "新书上传" to "1", "情节展开" to "2", "精彩纷呈" to "3",
        "接近尾声" to "4", "已经完本" to "5"
    ))
    private val publisher = WenkuChoice("出版社", linkedMapOf(
        "不限" to "0", "电击文库" to "1", "富士见文库" to "2", "角川文库" to "3",
        "MF文库J" to "4", "Fami通文库" to "5", "GA文库" to "6", "HJ文库" to "7",
        "一迅社" to "8", "集英社" to "9", "小学馆" to "10", "讲谈社" to "11",
        "少女文库" to "12", "其他文库" to "13"
    ))

    val filters: List<Filter<*>> = listOf(region, publisher) + themeMenus + listOf(order, animation, words, status)

    init {
        // 宿主以最低优先级刷新列表。先清除其余组，保证各组的刷新都只看到新主题。
        themeMenus.forEach { menu ->
            menu.addOnChangeListener { selected ->
                if (selected != menu.getDefaultChoice()) {
                    themeMenus.forEach { other ->
                        if (other !== menu) other.resetIfSelected()
                    }
                }
            }
        }
    }

    fun url(): String {
        val themeCode = themeMenus.firstNotNullOfOrNull { it.code.takeUnless { code -> code == "0" } } ?: "0"
        return LinovelibUrls.wenku(
            host, order.code, 1, themeCode,
            status.code, animation.code, region.code, words.code, publisher.code
        )
    }

    companion object {
        // 保留全部 60 个原站主题编码，供详情页标签在进程重启后静态直达文库书单。
        internal val ALL_THEME_CODES: Map<String, String> = linkedMapOf(
            "恋爱" to "64", "后宫" to "48", "校园" to "63", "百合" to "27", "转生" to "26",
            "异世界" to "47", "奇幻" to "15", "冒险" to "61", "欢乐向" to "222", "女性视角" to "231",
            "龙傲天" to "219", "魔法" to "96", "青春" to "67", "性转" to "31", "病娇" to "198",
            "妹妹" to "217", "青梅竹马" to "225", "战斗" to "18", "NTR" to "256", "人外" to "223",
            "大小姐" to "227", "黑暗" to "189", "悬疑" to "68", "科幻" to "56", "伪娘" to "201",
            "战争" to "55", "萝莉" to "185", "复仇" to "229", "斗智" to "199", "异能" to "131",
            "猎奇" to "241", "轻文学" to "191", "职场" to "60", "经营" to "226", "JK" to "246",
            "机战" to "135", "女儿" to "261", "末日" to "221", "犯罪" to "220", "旅行" to "239",
            "惊悚" to "124", "治愈" to "98", "推理" to "97", "日本文学" to "205", "游戏" to "248",
            "耽美" to "228", "美食" to "211", "群像" to "245", "大逃杀" to "249", "音乐" to "233",
            "格斗" to "132", "热血" to "28", "温馨" to "180", "脑洞" to "224", "恶役" to "328",
            "JC" to "304", "间谍" to "254", "竞技" to "146", "宅文化" to "263", "同人" to "333"
        )

        // 官方 1.2.4 的单选弹窗不能滚动，按原站顺序把 60 个主题拆成三组（每组 20 项加“不限”）。
        private val THEME_GROUPS = ALL_THEME_CODES.toList().chunked(20).map { themes ->
            themes.toMap(linkedMapOf("不限" to "0"))
        }

        internal fun staticThemeUrl(host: String, tag: String): String? {
            val code = ALL_THEME_CODES[tag] ?: return null
            return LinovelibUrls.wenku(host, "lastupdate", 1, code, "0", "0", "0", "0")
        }
    }
}

private open class WenkuChoice(
    title: String,
    private val codes: Map<String, String>
) : SingleChoiceFilter(title.local(), title.local(), "".local(), codes.keys.toList(), codes.keys.first()) {
    val code: String get() = codes.getValue(value)
}

private class WenkuThemeChoice(title: String, codes: Map<String, String>) : WenkuChoice(title, codes) {
    // API 3 的 Filter.value 不是可观察状态，官方包的 Compose 运行时又与插件隔离。
    // 只借用宿主公开的可观察名称保存本页选项，不读写用户书架。
    private val selection = MutableBookshelf()

    init {
        addOnChangeListener { selection.name = it }
    }

    override fun getTitle(): LocalString {
        // 让宿主在其余组清空本组时重新读取 value，及时更新按钮文字和勾选。
        selection.name
        return super.getTitle()
    }

    fun resetIfSelected() {
        if (value != getDefaultChoice()) value = getDefaultChoice()
    }
}

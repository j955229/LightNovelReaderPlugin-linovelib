# LightNovelReaderPlugin-linovelib

面向 [LightNovelReader](https://github.com/dmzz-yyhyy/LightNovelReader) API 3 的 Linovelib 数据源插件，使用 `https://www.bilinovel.net` 简体入口。繁体显示由阅读器的“简繁转换”设置提供。

[![License](https://img.shields.io/badge/license-Apache--2.0-green)](LICENSE)
[![LightNovelReader](https://img.shields.io/badge/LightNovelReader-plugin-blue)](https://github.com/dmzz-yyhyy/LightNovelReader)
[![Plugin API](https://img.shields.io/badge/Plugin%20API-3-orange)](#兼容性)
[![Android](https://img.shields.io/badge/Android-7%2B-3DDC84?logo=android&logoColor=white)](#兼容性)
[![Release](https://img.shields.io/github/v/release/Maker-Wen/LightNovelReaderPlugin-linovelib?include_prereleases&label=release)](https://github.com/Maker-Wen/LightNovelReaderPlugin-linovelib/releases)
[![Downloads](https://img.shields.io/github/downloads/Maker-Wen/LightNovelReaderPlugin-linovelib/total?label=downloads)](https://github.com/Maker-Wen/LightNovelReaderPlugin-linovelib/releases)

## 功能

- 推荐、排行、文库三个栏目，沿用宿主默认布局及实际书单的更多入口。
- 推荐仅展示勇者新推、新书抢鲜、人气完本，保留各组来源的完整书目和顺序；排行保留网站原始顺序及完整书目，含完本榜（`/topfull/` 完本榜及对应列表在网页无显式状态标记时按完结状态展示）；文库保留最多 12 本预览。
- 文库展开页可按地区、出版社、主题、排序、动画、字数和状态组合筛选。地区提供四类轻小说和“不限”，不含轻改漫画。出版社紧跟地区，提供 13 项和“不限”。
- “主题1”“主题2”“主题3”按原站顺序各列出 20 个主题，合计 60 个（每组含“不限”共 21 项）。一次只能选一个主题。选中并应用后，其余两组自动恢复“不限”，其他筛选条件保留，书单从第一页重新加载。要清除主题，在当前选中的那组应用“不限”。
- 支持按书名、作者、标签搜索。纯数字和网址也会作为关键词提交给原站。搜索先显示第一页，滑到本页最后一本附近再加载下一页。后续页失败时保留已找到的书。搜索结果和展开书单显示网页摘要，进入书籍后再加载完整详情。
- 原站要求验证时，插件会先在本地自动识别 4 位字母数字验证码并提交；未识别或自动提交未通过时会回退到手动弹窗，按图输入后点“验证并搜索”即可接着查原来的关键词，看不清可以换图。若自动提交被原站拒绝，本次会话会停止自动识别并直接弹出手动框，直至阅读器重启或插件重载。换词和翻页都能复用验证，免验证时长由原站决定；若原站要求重验或阅读器重启，可能需要再次验证。
- 阅读章节遇到原站“人机阅读验证”时，插件会先在本地识别，识别成功后自动提交并继续加载本章。未识别、出错或已停止自动识别时，按图输入后点“继续阅读”。自动提交被原站拒绝一次后，本次运行内的阅读验证都改用手动输入。
- 点“取消”后，已经在同时加载的章节，以及同一后台缓存或导出任务对该章的后续重试都不会继续弹出验证框。你可以立即手动重新打开本章、切到其他章节或启动新任务进行验证，在其他位置验证通过后也会清除此前的取消抑制。
- 如果无法确定正文的段落顺序，插件会停止加载该章，避免保存乱序正文。脚本拉取残缺时不写入缓存，确认不兼容的规则仅在内存中短时缓存（60 秒）；提示弹窗在当前提示仍在显示期间或同一任务与章节的重复触发内去重，提示消失后再次触发会重新提示。
- 搜索和阅读的验证码都可以带空格输入。提交时插件会去掉空白字符，保留其余内容交给原站判断。原站返回新验证码时，按新图重新输入即可。
- 等待验证码时可以切到桌面，回到阅读器后继续验证；旋转屏幕时保留已输入的验证码文本和光标选区。刚启用插件时，如果看到切回桌面的提示，按提示离开再回来一次即可，无需重新搜索。
- 完整章节、文内插图、离线缓存和 EPUB 导出。
- 作者和作品标签可进入关联书单；没有已知链接时回退到关键词搜索。
- 当前代码支持一次性本地迁入上游 TW 数据，详见 [迁入规则](docs/tw-data-migration.md)。

## 兼容性

| 项目 | 约定 |
| --- | --- |
| 宿主 | LightNovelReader API 3；编译契约为 `api:0.3`，API 4 适配另行处理 |
| 系统 | Android 7 / API 24 及以上 |
| 插件包名 | `io.nightfish.lightnovelreader.plugin.linovelib` |
| 数据源 ID | `"linovelib".hashCode()`，即 `-1488977864` |
| 升级身份 | 沿用本项目 `2.0.0` 的包名、源 ID、章节编号和图片目录；覆盖升级还要求签名一致 |

本项目与上游 Linovelib TW 使用相同包名，不能同时安装。TW 的源 ID 为 `282781674`，与本项目不同；其本地数据按 [TW 数据迁入](docs/tw-data-migration.md) 处理。

仓库代码的版本字段见 [构建配置](plugin/build.gradle.kts)，已发布版本以 [Releases](https://github.com/Maker-Wen/LightNovelReaderPlugin-linovelib/releases) 为准。分支中的改动不代表已包含在发行包中。

## 下载与安装

1. 从 [Releases](https://github.com/Maker-Wen/LightNovelReaderPlugin-linovelib/releases) 下载 `*.apk.lnrp`。
2. 使用支持 API 3 的 LightNovelReader 打开该文件。
3. 在“扩展插件”中启用 `Linovelib`。
4. 在数据源中选择 `Linovelib`。
5. 如需繁体显示，在阅读设置中开启“简繁转换”。

从本项目 `2.0.0` 升级时直接导入同签名的新包，不要先卸载。覆盖安装后，请确认插件已重新启用，再彻底退出并重开阅读器。官方阅读器 1.2.4 在同一进程中可能继续使用旧版搜索逻辑。自行构建见 [开发与验证](docs/development.md)。搜索词和站点返回内容均保持原文，插件不做繁简转换。

## 已知限制

| 场景 | 已知表现与证据范围 |
| --- | --- |
| 主题筛选 | 官方 `1.2.4` 的单选弹窗不可滚动。60 个主题按原站顺序拆成三组，每组 21 项（含“不限”）以适配常规手机竖屏；极小屏或特大字号下仍可能放不下 |
| 取消筛选 | 官方 `1.2.4` 中，点选新选项再取消，按钮可能仍显示勾选。原筛选文字和书单保持不变，重新打开弹窗可查看实际选项 |
| 空结果展示 | 官方 `1.2.4 / 10204004` 在有效空列表返回后仍显示加载条；已确认插件发出 `Empty`、`End` 并结束请求，本轮保留该宿主行为 |
| 连续加载多页 | 预读相邻章节或批量缓存时，原站仍可能要求等待。同一插件客户端的搜索、详情和正文请求也会一起等，已显示的正文可继续阅读。详见 [请求调度与按需分页](docs/request-scheduling.md) |
| 详情页出版社关联入口 | 保留 `publishingHouse` 字段，未额外生成出版社标签；官方 `1.2.3c` 的原生出版社回调为空，2026-10-18 模拟器确认点击仍停留在详情，本轮按要求保持现状 |

## 致谢

- [LightNovelReader](https://github.com/dmzz-yyhyy/LightNovelReader)
- [j955229/LightNovelReaderPlugin-linovelib](https://github.com/j955229/LightNovelReaderPlugin-linovelib)

## License

Apache License 2.0，详见 [LICENSE](LICENSE)。

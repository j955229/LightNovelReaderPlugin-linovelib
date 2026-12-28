# 验证码自动识别方案（搜索与阅读）

[文档索引](README.md) · [当前架构](architecture.md) · [开发与验证](development.md)

> 本文记录 2026 年 12 月 23 日的可行性验证和实现方案，以及 12 月 25 日将同一识别实现接入阅读验证的改动。均在工作区实现，尚未发布。12 月 24 日补测了 `connectedUiAndroidTest` 与模拟器原站搜索，详见 [请求调度与按需分页验证](development.md#2026-年-12-月-24-日请求调度与按需分页)。阅读验证只有本地匹配与图片规格的抽样验证，尚未做原站真实提交。

## 结论

原站搜索验证码可以做成自动识别。验证码是固定点阵字体的 4 位字母数字图，字形每次完全相同，只有颜色、位置和干扰线随机。用 36 个字形模板逐像素匹配即可，不需要模型、外部打码服务或新依赖。

原型验证表明方案可行：92 张集中样本（来自 4 个 challenge）全部 4 个字形精确匹配模板；字形标签修正后向原站实际提交 12/12 通过（修正前 10 次中 7 次通过、3 次因 `g` / `9` / `q` 标签错位被拒）。样本量与时间跨度尚不足以证明长期稳定性，因此接入侧采用严格门槛与会话级内存熔断。

**搜索与阅读共用同一份识别实现。** 两类验证码都来自 `/checkcode.php`，提交字段同为 `search_code`，图片规格与点阵字形相同，识别只依赖图片字节。代码分为三层：

1. **识别**：[LinovelibCaptchaRecognizer](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaRecognizer.kt)（纯 Kotlin 模板匹配）与 [LinovelibCaptchaImage](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaImage.kt)（Android 解码入口 `recognizeLinovelibCaptcha`，原名 `recognizeSearchCaptcha`）。不按验证来源复制。
2. **自动识别规则**：[LinovelibCaptchaAuto](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaAuto.kt)。只尝试一次、严格校验 4 位、切后台线程、捕获非取消异常、记录脱敏日志，并维护本会话的自动识别停用标记。搜索与阅读的两个验证会话各持有一个实例，互不共享状态。
3. **提交与回退流程**：仍留在 [LinovelibSearchSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchSession.kt) 与 [LinovelibReaderSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibReaderSession.kt) 中，因为两者的成功判据、Cookie 与取消语义不同。

## 验证码结构

2026-12-23 对 `https://www.bilinovel.net` 实测：

- 触发入口：`/search.html?searchkey=...` 返回验证表单，图片地址为 `/checkcode.php?scope=search&module=article&id=<challenge>`；同一个 challenge 可通过 `refresh` 参数换图。
- 图片：61 × 22 PNG，RGB，无抗锯齿，字形与干扰都是纯色像素。
- 背景：横向线性渐变，每一列一个固定颜色，纵向不变。
- 字符：4 位，字符集为 `a-z` 和 `0-9` 共 36 个，固定点阵字体；字形大小在 4–8 像素宽、7–12 像素高之间（`l` 为 4 × 10，`j` 为 7 × 12）。
- 大小写假设：实测模板全部为小写；修正后原站提交 12/12 通过，表明原站仅生成小写或校验时不区分大小写。
- 绘制顺序：背景 → 1–2 条随机颜色细线和随机单像素噪点 → 每个字符的投影（字形右移下移 (1, 1)，与主字形同形）→ 主字形。字形覆盖在干扰之上，主字形的颜色块完整；投影可见部分等于位移后的字形减去主字形。
- 颜色：每个字符的主字形和投影各用一种随机纯色，不同字符颜色不同（实测未出现同色）。即使未来偶然出现两字同色，合并后的包围盒宽度会超过筛选上限并回退手动，不会误认。
- 位置：4 个字形横向排列，间距约 11–12 像素，纵向位置有少量随机偏移。

## 原型验证与模板核验

以下把“离线模板匹配率”和“原站提交通过率”分开统计，不合并剔除早期失败记录：

| 项目 | 结果 | 说明 |
| --- | --- | --- |
| 离线样本 | 4 个 challenge 共 92 张图片（含 `refresh` 换图） | 样本来源较集中 |
| 离线模板匹配 | 92/92 张 4 个字形全部精确匹配模板（覆盖率 1.0） | 仅说明当前样本能匹配模板，不等价于原站通过率 |
| 原站提交（标签修正前） | 10 次中 7 次通过、3 次被拒 | 3 次被拒因 `g`、`9`、`q` 标签对调；证明离线命中也可能提交失败 |
| 原站提交（标签修正后） | 12/12 通过 | 修正后的原型在这批小样本请求中有效，尚不足以证明长期稳定性 |
| 模板核验 | 36 个模板均行宽一致、紧致无多余留白（宽 4–8、高 7–12、像素数 21–42） | 任意平移下最近真子集对为 `n ⊂ h`（多 6 像素）与 `u ⊂ y`（多 9 像素），`coverage = 1.0` 且 `extra ≤ 1` 无跨字符歧义 |
| 投影核验 | 各字形 `(1, 1)` 投影可见像素为 12–28 | 均严格少于主字形，且无投影能以 `score ≥ 0.9` 匹配任何模板 |
| 运行成本 | 36 个模板，纯 Kotlin 计算 | 无模型、无新依赖、无外部网络请求 |

原站提交验证只提交识别出的 4 位字符，没有记录验证码图片、地址或 Cookie。

## 识别算法

0. 输入校验：要求 `width` 在 `1..256`、`height` 在 `1..128` 且 `argb.size ≥ width × height`（防止尺寸异常或乘法溢出）；读取像素时统一屏蔽 alpha（`and 0x00FFFFFF`）。
1. 背景梯度拟合：对每一列统计 RGB 颜色直方图，取出现次数最多的颜色作为候选。出现次数不少于 `maxOf(12, height / 2 + 1)` 的列视为可靠列（图片高 22 行时即不少于 12）；对可靠列的候选颜色按互不相同的列号逐通道做最小二乘拟合，得到四舍五入并限制在 `0..255` 的 `bg(x)`，不可靠列用拟合值补齐。可靠列不足 2 列或拟合分母为 0 时直接返回失败。前景判定为三个通道差值绝对值之和大于 15。注意：不能只用每列众数当背景，字形覆盖较多的列会让众数失真，把字形误当成背景。
2. 前景分组：按屏蔽 alpha 后的精确 RGB 值把前景像素分组，保留原图绝对坐标。字形、投影、干扰都是纯色，同色即同一组。
3. 候选字形：包围盒宽 `3..10`、高 `6..12`、像素数不少于 8 的组。细线和噪点也会进入候选，交给模板匹配过滤。
4. 模板匹配：先将候选像素归一化到自身包围盒左上角 `(x - minX, y - minY)`，再对每个候选和 36 个模板尝试 `dx, dy ∈ {-1, 0, 1}` 的平移；`coverage = hits / |模板|`、`extra = |候选| - hits`、`score = coverage - 0.02 × extra`，取最高分，并仅保留 `score ≥ 0.9` 的匹配。
5. 投影过滤：在原图绝对坐标下，仅在已通过 `score ≥ 0.9` 的候选之间比较（避免非字形的大面积噪点误删真实字形）。若候选 B 的像素有至少 75%（整数判定 `overlap × 4 ≥ |B| × 3`）落在另一个像素更多的候选 A 的 `(1, 1)` 平移内，则 B 视为投影丢弃。
6. 严格判定与排序：过滤后必须恰好剩下 4 个候选（多于 4 个时整图拒识，fail-closed），且 4 个候选均满足 `hits == |模板|`（即 `coverage = 1.0`）且 `extra ≤ 1`（容忍极罕见的 1 像素同色噪点，且模板间无歧义）。按包围盒 `minX` 升序（相同则按 `minY`）拼成 4 位小写字符串，否则返回 `null`。

## 字形模板

编码：每行一个字符，`/` 分隔行，`#` 表示字形像素，`.` 表示空；行数即字高，列数即字宽。模板来自 2026-12-23 的实测字形，36 个字符各一份。

```text
a ..#####./.##...##/......##/.#######/##....##/##...###/.####.##
b ##....../##....../##....../##.###../###..##./##....##/##....##/##....##/###..##./##.###..
c ..#####./.##...##/##....../##....../##....../.##...##/..#####.
d ......##/......##/......##/..###.##/.##..###/##....##/##....##/##....##/.##..###/..###.##
e ..####../.##..##./##....##/########/##....../.##...##/..#####.
f ...####./..##..##/..##..##/..##..../..##..../######../..##..../..##..../..##..../..##....
g .#####.#/##...###/##...##./##...##./.#####../##....../.######./##....##/.######.
h ##....../##....../##....../##.###../###..##./##....##/##....##/##....##/##....##/##....##
i ..##../..##../....../.###../..##../..##../..##../..##../..##../######
j .....##/.....##/......./....###/.....##/.....##/.....##/.....##/.....##/##...##/##...##/.#####.
k ##...../##...../##...../##..##./##.##../####.../####.../##.##../##..##./##...##
l ###./.##./.##./.##./.##./.##./.##./.##./.##./####
m #.##.##./##.##.##/##.##.##/##.##.##/##.##.##/##.##.##/##.##.##
n ##.###../###..##./##....##/##....##/##....##/##....##/##....##
o ..####../.##..##./##....##/##....##/##....##/.##..##./..####..
p ##.###../###..##./##....##/##....##/##....##/###..##./##.###../##....../##......
q ..###.##/.##..###/##....##/##....##/##....##/.##..###/..###.##/......##/......##
r ##.####./.###..##/.##...../.##...../.##...../.##...../.##.....
s .######./##....##/##....../.######./......##/##....##/.######.
t ..##..../..##..../######../..##..../..##..../..##..../..##..../..##..##/...####.
u ##....##/##....##/##....##/##....##/##....##/.##..###/..###.##
v ##....##/##....##/.##..##./.##..##./..####../..####../...##...
w ##....##/##....##/##.##.##/##.##.##/##.##.##/########/.##..##.
x ##....##/.##..##./..####../...##.../..####../.##..##./##....##
y ##....##/##....##/##....##/##....##/##....##/.##..###/..###.##/#.....##/.######.
z ######/....##/...##./..##../.##.../##..../######
0 ...##.../..####../.##..##./##....##/##....##/##....##/##....##/.##..##./..####../...##...
1 ..##../.###../####../..##../..##../..##../..##../..##../..##../######
2 ..####../.##..##./##....##/......##/.....##./....##../...##.../..##..../.##...../########
3 .#####../##...##./......##/.....##./...###../.....##./......##/......##/##...##./.#####..
4 .....##./....###./...####./..##.##./.##..##./##...##./########/.....##./.....##./.....##.
5 #######./##....../##....../##.###../###..##./......##/......##/##....##/.##..##./..####..
6 ..####../.##..##./##....#./##....../##.###../###..##./##....##/##....##/.##..##./..####..
7 ########/......##/......##/.....##./....##../...##.../..##..../.##...../##....../##......
8 ..####../.##..##./##....##/.##..##./..####../.##..##./##....##/##....##/.##..##./..####..
9 ..####../.##..##./##....##/##....##/.##..###/..###.##/......##/.#....##/.##..##./..####..
```

## 接入设计

### 流程概览

```mermaid
flowchart TD
    A["收到搜索验证表单（单次 load）"] --> B["拉取验证码图片"]
    B --> C{"内存熔断已触发？"}
    C -- "是（记录 outcome=disabled）" --> G["弹出手动框（首次提示）"]
    C -- "否" --> D{"首次挑战且当前 load 首图？"}
    D -- "否（重试或已换图）" --> G
    D -- "是" --> E["切到 Dispatchers.Default 解码并匹配"]
    E --> F{"严格命中 4 位？"}
    F -- "是（记录 outcome=matched）" --> H["自动 POST 一次"]
    F -- "否（记录 outcome=miss 或 error）" --> G
    H --> I{"响应结果"}
    I -- "搜索结果或书籍跳转" --> J["继续搜索并缓存 Cookie"]
    I -- "返回新验证表单（记录 outcome=rejected）" --> K["置 autoDisabled = true，关闭至重启或重载"]
    K --> L["弹出手动框（自动识别未通过）"]
    I -- "429/503/307/超时/不可解析" --> M["按现有规则直接报错失败，不重放表单"]
    G --> N{"用户操作"}
    N -- "换一张" --> O["拉新图，保持纯手动"]
    O --> G
    N -- "提交" --> P["POST 用户输入"]
    N -- "取消" --> Q["结束本次搜索"]
```

### 模块与改动点

| 位置 | 改动 |
| --- | --- |
| [LinovelibCaptchaRecognizer](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaRecognizer.kt) | 纯 Kotlin，不依赖 Android；包含 36 个字形模板、`MAX_WIDTH = 256`、`MAX_HEIGHT = 128` 和 `recognize(width, height, argb: IntArray): String?` |
| [LinovelibCaptchaImage](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaImage.kt) | 共用解码入口 `recognizeLinovelibCaptcha`（原 `recognizeSearchCaptcha`）。先用 `inJustDecodeBounds` 检查尺寸。解码时关闭缩放和预乘，API 26 及以上指定 sRGB。必要时复制为 `ARGB_8888`，在 `finally` 中回收位图。空数据、尺寸超限、解码器返回空值或未匹配时返回 `null`。运行时异常交给共用规则 `LinovelibCaptchaAuto` 处理。 |
| [LinovelibCaptchaAuto](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaAuto.kt) | `attempt(image)`：有识别器且未停用时切到 `Dispatchers.Default` 调一次；命中 `CAPTCHA_CODE` 返回 4 位字符串并记 `matched`，返回空或非法格式记 `miss`，非取消的 `RuntimeException` 记 `error`（`searchError` 只留异常类名）；已停用记 `disabled` 并返回 `null`；未配置识别器不记事件。`onAutoSubmissionRejected()` 置停用并记 `rejected`。不持有 Cookie、提交、弹窗或取消状态。 |
| [LinovelibSearchSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchSession.kt) | `answer()` 通过 `SearchPromptReason.INITIAL` 判断是否首次验证。每次 `load()` 只在首图调用一次 `auto.attempt`，仅命中合法 4 位码时自动提交。其余情况都用原图转入手动验证。自动提交后响应仍是新验证表单时调用 `onAutoSubmissionRejected()`，当前会话停用自动识别。 |
| [LinovelibReaderSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibReaderSession.kt) | `promptUser()` 在本次验证的首图调用同一个 `auto.attempt`（事件名为 `READER_VERIFICATION`）。命中合法 4 位码时直接返回 `challenge.fields + search_code` 并记录 `automatic = true`；后续提交后若仍返回验证表单，先调用 `onAutoSubmissionRejected()` 再以 `AUTO_REJECTED` 提示走手动。`Retry`、手动换图或 `AUTO_REJECTED` 的新图都不再调用识别器。只装配识别器、没有手动弹窗（`prompt = null`）时也允许纯自动完成；两者都没有时保持原 `unavailable` 行为。另支持按 `Job.parent` 将显式取消限定到 `(requestOwner, chapterKey)`（附带 `lifecycleGeneration` 卸载代际保护，避免卸载期间迟到取消重新写回），隔离验证期间被删除的 Cookie 而不污染全局会话 Cookie，并在普通章节重定向链中传播中间跳下发的 `jieqiReaderVerified` 续期或撤销。 |
| [LinovelibSearchDialog](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchDialog.kt) | 搜索与阅读共用手动输入框。输入时保留空格，不截断到 4 位。`SearchAnswer.Submit` 在提交时移除空白字符，格式和对错由原站判断。4 位字母数字的校验只用于自动识别。原站返回新表单时，`RETRY` 提示按新图重试，`AUTO_REJECTED` 提示“自动识别未通过，请按新图手动输入。”通过三态 `CaptchaDialogOutcome`（`Answered` / `RebuildForConfigChange` / `PassiveDismiss`）在屏幕旋转或配置变更重建时保留输入草稿与光标选区，区分显式取消与被动关闭，并在 `onUnloadListener` 中清理归属状态。 |
| [LinovelibHttpClient](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHttpClient.kt) | 增加可选参数 `searchCaptchaRecognizer` 与 `readerCaptchaRecognizer: ((ByteArray) -> String?)? = null`（默认 `null`，避免 JVM 单测触碰未 mock 的 `BitmapFactory`），分别传入对应会话 |
| [LinovelibWebDataSource](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibWebDataSource.kt) | 装配时按 `LinovelibDataSourceConfiguration.autoRecognizeCaptcha` 取同一个 `::recognizeLinovelibCaptcha` 或 `null`，同时传给搜索与阅读；公开构造签名保持不变 |
| [LinovelibDataSourceConfiguration](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibDataSourceConfiguration.kt) | 编译期开关 `const val autoRecognizeCaptcha = true`（原 `autoRecognizeSearchCaptcha`，一个开关同时管搜索与阅读；发版时可一键关闭，不是运行时应急开关） |

### 自动提交、熔断与回退规则

| 情况 | 实际行为 |
| --- | --- |
| 未熔断，单次 `load()` 首次遇到 challenge 且首图严格命中 4 位 | 自动 POST 一次 |
| 自动提交返回搜索结果或书籍跳转 | 继续搜索并按原规则缓存验证 Cookie |
| 自动提交后原站返回新的有效验证表单 | 立即置 `autoDisabled = true`（直至重启或重载）；不重试自动提交，用新图片走手动弹窗，提示 `自动识别未通过，请按新图手动输入。` |
| 已触发内存熔断（`autoDisabled = true`） | 后续 `load()`（含翻页重验与新搜索）跳过识别器，记录 `outcome=disabled`，直接用首次提示走手动弹窗 |
| 首图本地识别失败、返回非法结果或抛非取消异常 | 不计入熔断计数，不发额外网络请求，用同一份图片字节走手动弹窗，保持首次提示 `验证通过后自动继续搜索，免验证时长由原站决定。` |
| 首图识别失败后用户在弹窗点击“换一张” | 当前 `load()` 的 `allowAuto` 已置为 `false`，新图保持纯手动展示，不再自动识别 |
| 手动提交后原站返回新验证表单 | 与现有逻辑一致，提示 `验证未通过，请按新图重新输入。` |
| 自动 POST 返回 HTTP `429` / `503` / `307` 或网络超时 | 不回退手动弹窗；按现有禁止重放规则使该次 `load()` 失败（分页第 2 页失败时保留第 1 页已展示书籍） |
| 自动 POST 返回无法解析的页面 | 不回退手动弹窗；按现有规则报错“无法识别 Linovelib 搜索结果” |
| 验证码图片损坏或超过自动识别的尺寸限制 | 转入手动验证。手动弹窗独立检查尺寸并解码，只有超过手动上限或仍无法解码时才因图片报错。 |
| 用户取消、并发搜索、Cookie 生命周期、同源校验、请求排队 | 与现有逻辑完全一致 |

关于次数上限：
- 单次 `load()` 最多自动提交 1 次。
- [LinovelibSearchProvider](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchProvider.kt) 翻页时会为每一页分别调用一次 `load()`；若后续分页再次触发验证，在未熔断前也会再进入一次 `load()` 的首图流程。
- 不为此修改 `searchHtmlLoader` 签名；依靠会话级内存熔断（被原站拒绝 1 次即关闭至重启或重载），即可在翻页重验或连续搜索时自动止损，无需发版干预。

### 阅读验证

阅读验证（章节页返回 `module=reader` 的验证表单）与搜索走同一套本地识别与门槛，差异只在接入点与状态范围：

| 情况 | 实际行为 |
| --- | --- |
| 未熔断，本次验证首图识别严格命中 4 位 | 自动 POST 一次；成功后按原规则检查正文、写回 `jieqiReaderVerified`、复用已解析前页；请求次数与手动流程相同 |
| 识别 `miss` / `error` | 不熔断，不额外发请求，用同一张图、保持首次提示转手动弹窗 |
| 首图失败后用户点“换一张”或手动提交被拒 | 当前验证内保持纯手动，不再调用识别器；手动被拒仍提示“验证未通过，请按新图重新输入。” |
| 自动提交后原站仍返回验证表单 | 立即停用本会话的自动识别（重启或重载前不再自动提交），用**新表单的新图**走手动，提示“自动识别未通过，请按新图手动输入。” |
| 已停用的会话再次遇到阅读验证 | 跳过识别器，记录 `READER_VERIFICATION outcome=disabled`，直接用首次提示弹出手动框 |
| 自动提交遇到 429 / 503 / 307 / 超时 | 按原规则直接失败，不重放表单、不转手动；章节续取与已解析页保留规则不变 |
| 用户取消阅读验证 | 显式点“取消”后，同批已发起的请求以及同一后台任务（按 `Job.parent` 识别）对同一章节的后续重试均直接抑制（不发额外网络请求、不消耗续取缓存、不重复记录 `CHAPTER_ERROR`）；被动关闭弹窗不记入任务级取消。用户手动重开本章、切换其他章节或新任务仍可立即验证，验证在其他位置通过或插件卸载会清空抑制状态 |
| 宿主取消协程 | 继续向上传递取消异常 |
| 多章并发撞上验证 | 仍由一个会话串行处理一次，其他请求复用结果 |
| 后续章节再次要求验证（凭据过期或被撤销） | 在未熔断时再次尝试首图自动识别；与搜索不同，阅读验证的 Cookie 有效期由原站下发，每次新挑战都是新的一轮 |

诊断仍只用 `LinovelibDiagnostic` 本地日志：自动识别结果写成 `READER_VERIFICATION outcome=matched|miss|error|rejected|disabled`，成功后另有 `outcome=verified`；不记录图片、识别结果、challenge 或 Cookie。

**阅读验证的验证范围。** 只验证到本地识别：对阅读验证图片入口做了有限次数的只读抽样（不触发章节验证、不提交答案），7 张样本（6 张新取 + 1 张遗留）全部为 61×22、8 位 RGB、无抗锯齿 PNG，按本文算法解析时 4 个字形全部精确命中且无投影误认。**尚未**向原站提交过真实阅读验证码，因此「自动提交能通过」尚未证实；首次原站联测若被拒，会话会自动转入手动，不会反复提交。

### 线程、耗时与等待时间

- 线程切换：[LinovelibSearchProvider](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchProvider.kt) 的 `flow {}` 不切换调度器，而 [LinovelibHttpClient](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHttpClient.kt) 的 `withContext(Dispatchers.IO)` 仅包裹网络请求执行与读体。因此 `LinovelibSearchSession` 调用解码与匹配时必须显式切到 `withContext(Dispatchers.Default)`，避免阻塞主线程。
- 原型按 61 × 22 共 1,342 像素估算解码与匹配耗时约 1 至 5 毫秒。12 月 24 日在 Pixel 9 模拟器上实测一次匹配耗时 7 毫秒。网络等待另计，取图与提交按 [共享令牌桶](request-scheduling.md#同一客户端共用-3-个令牌) 分别计入额度。
- 整体等待时间：
  - 识别成功且通过：单次 `load()` 请求次数不变（3 次），省去弹窗与人工输入时间。
  - 识别失败或已熔断直接走手动：不增加网络请求，体感与原流程一致。
  - 自动提交被拒后，额外发送 1 次 `POST` 并请求 1 张新图。多等多久取决于网络、剩余请求额度和服务器要求的等待时间。

### 诊断、隐私与安全约束

- 只请求原站验证码图片并提交到原站，不新增外部域名、打码服务或依赖。
- 诊断事件仅写入本地 Android `Logcat`（复用现有标签 `LinovelibDiagnostic`，不联网上报），搜索事件名为 `SEARCH_CAPTCHA_AUTO`，阅读事件名为 `READER_VERIFICATION`：
  - `outcome`：`matched` / `miss` / `error` / `rejected` / `disabled`
  - `elapsedMs`：识别步骤耗时（毫秒，可选）
  - `reason`：仅在 `error` 时记录异常类名（`simpleName`），不记录异常消息
- 严禁将验证码图片、图片 URL、识别出的 4 位字符、提交表单或 Cookie 写入日志或文件。
- 模板数据约 1–2 KB 源码，不涉及 ABI 检查禁止的 API（`Route`、`kotlinx.coroutines.sync`、`java.util.Base64` 等）。
- 保持现有请求节流、`Retry-After` 冷却、失败不重放提交和 30 分钟免验证规则。

## 测试计划

| 层次 | 内容 |
| --- | --- |
| JVM 单测（`LinovelibCaptchaRecognizerTest`） | 模板表 36 个字符唯一且紧致裁剪；任意 `(-1, 0, 1)` 平移下无严格匹配歧义；合成 61 × 22 渐变图（含投影、细线、噪点、`0xFF` / `0x00` alpha）识别等于输入；`extra == 1` 通过且 `extra == 2` 拒识；仅投影不误认；字形数量不是 4、损坏字形、可靠列不足、空白图、异常尺寸与短缓冲区返回 `null`。合成图不包含真实站点图片 |
| JVM 集成测试（扩展 [LinovelibSearchVerificationTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchVerificationTest.kt)） | 识别成功不弹手动框、只 POST 一次、Cookie 正常复用、日志记录 `outcome=matched` 且无敏感内容；`prompt = null` 时自动识别成功仍可通过；自动提交被拒后不再调用识别器、以“自动识别未通过”状态收到新图并记录 `outcome=rejected`；被拒 1 次即熔断，后续 `load()` 跳过识别器直接走首次手动弹窗并记录 `outcome=disabled`；识别返回 `null` / 非法字符串 / 抛非取消异常时用同一份字节以首次提示进入手动弹窗，不触发熔断，日志记录 `outcome=miss` 或 `error` 且不含异常消息；首图失败后点“换一张”不再触发自动识别；自动 POST 遇到 `429` / `503` / `307` 仍按原有规则直接失败不重放；原有取消、换图、重验、并发、同源校验用例保持通过 |
| Android `androidTest`（`ui` buildType，`LinovelibCaptchaImageTest`） | 使用 `Bitmap.compress(PNG)` 在内存中合成 61 × 22 PNG，端到端覆盖 `BitmapFactory` 解码 → 像素提取 → `recognizeLinovelibCaptcha` 识别；校验损坏字节与超限尺寸返回 `null`。搜索与阅读共用该入口。不包含真实站点图片、不联网、不需安装宿主 |
| 构建与静态检查 | `./gradlew :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease`；有设备时运行 `./gradlew :plugin:connectedUiAndroidTest`（无设备时至少验证 `:plugin:compileUiAndroidTestKotlin`） |
| 模拟器与原站联测 | 模拟器真实搜索一次，确认真实 PNG 格式能自动通过，通过 `adb logcat -s LinovelibDiagnostic` 核对 `SEARCH_CAPTCHA_AUTO` 事件且不含验证码内容；构造换字体本地测试站确认回退手动；确认 30 分钟免验证与 Cookie 行为不变 |

## 已确认决策

| 编号 | 决策 |
| --- | --- |
| A1 | 首图识别失败进入手动弹窗后，点“换一张”保持纯手动，不再自动识别 |
| A2 | 保留原有两句文案，自动提交被拒后新增第三句文案：`自动识别未通过，请按新图手动输入。` |
| A3 | 自动提交门槛保持 `coverage = 1.0 && extra ≤ 1` |
| A4 | 增加会话级内存熔断：自动提交被原站返回新验证表单拒绝 1 次后，即置 `autoDisabled = true` 关闭自动识别直至重启或重载；本地 `miss` / `error` 不触发熔断 |
| A5 | 增加脱敏的本地 `Logcat` 事件 `SEARCH_CAPTCHA_AUTO`（含 `disabled`）；`LinovelibDataSourceConfiguration` 保留编译期开关（发版时可关闭，默认开启，非运行时应急开关）；实现并验证通过后同步更新本文件状态与 `README.md` |
| 测试 | 将合成 PNG 的 `BitmapFactory` 解码测试写入 `ui` buildType 的 `androidTest` 计划 |

## 风险与边界

- 原站随时可能更换字体、尺寸、配色、加入 ICC 色彩配置或改为抗锯齿图片。若本地匹配失败，不发额外 POST 直接进手动弹窗；若匹配后被原站返回新验证表单拒绝，即由内存熔断停止自动识别直至重启或重载。
- 自动 POST 若遭遇 HTTP `429` / `503` / `307`、网络超时或返回无法解析的页面，不会回退手动弹窗，而是按现有规则直接使该次 `load()` 失败（且一次被拒的自动 POST 可能消耗原站限流额度）。
- 自动识别的图片上限为 256 × 128 像素。手动弹窗允许宽度不超过 2,048 像素、高度不超过 1,024 像素，仍需能正常解码。
- 验证码是原站的反自动化措施。自动识别会减少人工验证；方案保留手动入口、请求节流、失败不重放和内存熔断，不做批量猜测。
- 模板来自 2026-12-23 的实测字形，样本集中在 4 个 challenge，尚不足以证明长期稳定性。站点更新后需要重新采集字形并更新模板表，采集脚本不随插件运行。
- 自动识别的停用状态只保存在内存中。重启应用或重载插件后可以再次尝试。若原站再次拒绝自动提交，当前会话就会再次停用自动识别。
- `androidTest` 使用合成 PNG 校验解码链路。模拟器已用原站返回的图片完成搜索，未逐一验证所有 PNG 编码格式。
- 未验证：其他域名或语言站点、API 4、其他宿主版本。

## 后续维护事项

- 站点更新字形后的维护流程：采集方式、模板版本记录和回退确认。
- 宿主或站点变更后复测 `./gradlew :plugin:connectedUiAndroidTest` 和模拟器原站搜索。

## 参考

- 现有手动验证：[LinovelibSearchSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchSession.kt)、[LinovelibSearchDialog](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchDialog.kt)、[LinovelibSearchProvider](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchProvider.kt)
- 请求、节流与诊断：[LinovelibHttpClient](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHttpClient.kt)、[LinovelibRequestCoordinator](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRequestCoordinator.kt)、[LinovelibRequestPolicy](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRequestPolicy.kt)、[LinovelibDiagnostics](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibDiagnostics.kt)
- 现有验证测试：[LinovelibSearchVerificationTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchVerificationTest.kt)、[LinovelibSearchDialogTest](../plugin/src/androidTest/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchDialogTest.kt)
- 架构说明：[HTTP 会话与离线状态](architecture.md#http-会话与离线状态)

# 开发与验证

[文档索引](README.md) · [当前架构](architecture.md)

以下命令均在插件仓库根目录执行。依赖版本以 [版本目录](../gradle/libs.versions.toml) 为准，Android 与签名配置见 [plugin/build.gradle.kts](../plugin/build.gradle.kts)。

## 环境

- JDK 17，设置 `JAVA_HOME` 指向可用 JDK；项目的 Java / Kotlin 编译目标为 17。
- Android SDK Platform 36、Build Tools 36.0.0 和 Platform Tools；设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT`。
- 使用仓库自带 `./gradlew`，无需另装全局 Gradle。
- Python 3 和 ADB 用于宿主测试；设备上需已安装官方包名的 API 3 LightNovelReader。

首次构建需要解析并下载依赖。依赖缓存完整后可追加 `--offline`；宿主测试脚本内部默认使用离线构建。

## 构建与本地检查

构建可安装的 Debug 插件：

```bash
./gradlew :plugin:assembleDebug
```

运行 JVM 测试、两种构建和完整 Release lint：

```bash
./gradlew :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease
```

| 内容 | 位置 |
| --- | --- |
| Debug 插件 | `plugin/build/outputs/apk/debug/plugin-debug.apk.lnrp` |
| 已签名 Release 插件 | `plugin/build/outputs/apk/release/plugin-release.apk.lnrp` |
| 未签名 Release 插件 | `plugin/build/outputs/apk/release/plugin-release-unsigned.apk.lnrp` |
| JVM 测试报告 | `plugin/build/reports/tests/testDebugUnitTest/index.html` |
| JVM 测试 XML | `plugin/build/test-results/testDebugUnitTest/` |
| Release lint 报告 | `plugin/build/reports/lint-results-release.html` |

`assembleDebug` 和 `assembleRelease` 自动执行对应的 `verifyDebugHostClassAbi` / `verifyReleaseHostClassAbi`（类阶段）和 `verifyDebugHostAbi` / `verifyReleaseHostAbi`（DEX 阶段）。这些任务检查插件类和打包 DEX 中的已知不兼容引用（包括 `Route`、`kotlinx.coroutines.sync` 与部分 Base64 API），并专项校验宿主注解扫描前缀（`io.nightfish.lightnovelreader.plugin.linovelib`）下的类不直接引用 `Toast.Callback`、对应的兼容助手类保留在 `io.nightfish.lightnovelreader.compat.linovelib` 且已打入打包 DEX；它们不检查所有其他 API 30+ 平台类，也不读取实际宿主 APK 或证明全部运行时接口兼容。

APK 校验通过 AGP 的当前变体产物元数据取得全部输出，不按文件修改时间挑选 APK。缺少元数据、输出为空或任一所列产物无法通过校验时，构建失败；输出目录中的其他旧文件不参与选择。

修改公开插件回调或其参数类型时，另核对实际发行宿主与插件 DEX 的方法描述符，并验证调用结果。宿主 R8 混淆可能改变参数描述符，仅存在同名类或源码方法不足以证明覆盖了宿主入口。当前插件没有站点设置页；ABI 验收应覆盖实际存在的入口，如作者与标签导航。

### 发布工作流

[构建工作流](../.github/workflows/build.yml) 的手动运行必须指定已经存在的 tag，检出并构建该 tag 指向的提交，并核对 tag 与 `versionName`。发布资产从 Release 产物元数据选择，要求单个已签名输出；不会从目录中的旧 APK 取包。

上传 Release 前会再次核对远端 tag 是否仍指向已构建提交。工作流只创建或更新草稿 Release，拒绝覆盖已公开版本的资产；`publish=false` 只生成工作流产物。工作流配置的本地验证不代表已经执行 CI、签名或发布。

## 行为测试

| 测试 | 入口 | 覆盖范围 |
| --- | --- | --- |
| JVM 测试 | `:plugin:testDebugUnitTest` | 解析、分页取消和隔离、本地 HTTP 服务、元数据淘汰、迁入规则等 |
| Android 宿主测试 | [run-host-tests.py](../scripts/run-host-tests.py) | 实际 Android / API 3 类型下的回调分发、书籍映射、搜索与元数据组合、插图连接取消，以及迁入正文和日期兼容 |
| Android 控件测试 | `./gradlew :plugin:connectedUiAndroidTest` | 在连接的设备上检查验证码框和输入法的文本类型、自动填充提示和输入法学习标记 |

`*HostTest` 与普通单测一起编译，但从 Gradle 的 JVM 测试执行中排除，因为它们需要真实 Android `Uri` 和宿主类型。只运行 JVM 测试不会执行这部分用例。

控件测试使用包名带 `.ui` 后缀的独立 APK，无需安装阅读器或访问原站。插件仍按原流程生成 `.apk.lnrp`。

### 运行宿主测试

先启动测试设备或模拟器，安装官方包名 `indi.dmzz_yyhyy.lightnovelreader` 的 API 3 宿主。用实际设备序列号替换示例：

```bash
adb devices
python3 scripts/run-host-tests.py --serial emulator-5556
```

默认会离线构建 Debug 插件和测试类。确认已有产物与当前源码一致时，可以跳过构建：

```bash
python3 scripts/run-host-tests.py --serial emulator-5556 --no-build
```

脚本把 `*HostTest` 和 JUnit 打包为临时 DEX，通过 `app_process` 从设备上实际的宿主 APK 和本次插件 APK 加载运行时类型。脚本不安装插件、不启动宿主、不修改宿主业务数据，结束时清理自己的设备临时目录。

测试使用固定网页输入，验证实际类加载及组件组合；真实站点、插件界面与签名覆盖升级需要另外验收。某一宿主版本通过也不能推导全部 API 3 发行包都通过。

### 定位测试入口

- 标签回调：`LinovelibHostDataSourceHostTest` 从实际宿主接口反射调用作者／标签回调，覆盖委托对象、暂停函数结果、取消传播及空标签；真实导航图与书单展示仍需 UI 点击验证。
- 分页由 `LinovelibExplorePageProviderHostTest`、`LinovelibPaginationSessionHostTest`、`LinovelibRelatedSearchHostTest`、`LinovelibSearchPaginationHostTest` 和 `LinovelibSearchLoopHostTest` 覆盖。多页普通搜索需要像宿主一样读取末张书卡 ID，可用 `readAllSearchPages()` 模拟。展开书单应在收到本页书卡后调用 `loadMore()`。
- `LinovelibListPageTest` 覆盖列表解析与分页信息。`LinovelibListPageHostTest` 验证搜索和展开页对列表结果的处理，`LinovelibMetadataFlowHostTest` 覆盖栏目投影。
- `LinovelibSearchVerificationTest` 使用本地 HTTP 服务和可控时钟，覆盖手动提交、换图、重验、并发、跳转、过期和 Cookie 隔离。`LinovelibSearchResponseHostTest` 检查取消、部分结果和错误日志。
- `LinovelibSearchWindowTest` 覆盖前后台切换、刚启用时的窗口复用、取消和停用。`LinovelibHostDataSourceHostTest` 与 `LinovelibVolumeCoverHostTest` 覆盖同 ID 热重启用后的全入口委托（含链式重启用、异 ID 隔离、离线状态与检查委托、阅读验证转发、目录与卷封面无旧缓存回退、异常与取消原样传播）以及空 `bookId`/`chapterId` 的快速空返回保护。
- 发起搜索后立即按 Home，等原站图片返回再切回阅读器。确认自动弹窗，旋转屏幕后仍可验证且没有重新取图。取消后再切一次，确认不会重新弹窗。保持阅读器进程不变，在设置里停用并启用插件，检查已加载的首页“更多”、搜索验证和关键词搜索。分别在停用前和重新启用后首次打开详情，检查两种顺序下的作者书单。
- 原站联测时，用同签名插件覆盖安装，启用后彻底重开阅读器。搜索第一个关键词并手动验证，确认不用再次点击搜索即可出结果。换一个关键词检查实际分页和免验证，避开相同关键词的 30 秒结果缓存。到期后再次搜索，确认可以重验或取消。只记录页面类型和结果数量，不记录验证码、验证图片地址或 Cookie。
- `LinovelibRequestCoordinatorTest` 验证共享额度、冷却、取消和队列顺序。`LinovelibHttpClientRequestTest`、`LinovelibSearchVerificationTest` 和 `LinovelibChapterHttpTest` 用本地 HTTP 服务验证不同入口和重试共用额度。另见 `LinovelibHttpClientTest`、`LinovelibChapterRedirectTest`。
- [LinovelibChapterResumeTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibChapterResumeTest.kt) 覆盖章节续取、书号隔离、补取次数和异常跳转。`LinovelibStoredImageTest` 验证慢图取消和图床冷却，[LinovelibImageCancellationHostTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibImageCancellationHostTest.kt) 在 Android 上通过本机服务确认下载连接断开。
- 段落排序规则同步由 [LinovelibParagraphOrderRulesTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibParagraphOrderRulesTest.kt)（使用实测脚本夹具 [0k7t7iag-rules.js](../plugin/src/test/resources/js/0k7t7iag-rules.js)）与 `LinovelibParagraphOrderTest` 覆盖；验证码识别与阅读验证由 [LinovelibCaptchaRecognizerTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaRecognizerTest.kt)、[LinovelibReaderVerificationTest](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibReaderVerificationTest.kt) 与 `ui` 变体的 [LinovelibCaptchaImageTest](../plugin/src/androidTest/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaImageTest.kt) 覆盖。
- 元数据与映射：`LinovelibMetadataStoreTest`、`LinovelibBookDetailsTest`、`LinovelibBookDetailsHostTest`、`LinovelibBookMappingHostTest`、`LinovelibMetadataFlowHostTest`。
- 迁入：`MigrationPlannerTest`、`MigrationSnapshotCodecTest`、`MigrationReceiptTest`、`MigrationMessagesTest`、`LinovelibMigrationSessionTest` 等覆盖规则、归属、凭据、用户提示与会话；`MigrationBodyHostTest` 覆盖实际宿主正文及日期。快照夹具位于 `plugin/src/test/resources/migration/`。

JVM 和宿主测试位于 [plugin/src/test](../plugin/src/test)，控件测试位于 [plugin/src/androidTest](../plugin/src/androidTest)。已核对的执行结果见 [最近验收基线](#最近验收基线)。

### 设备迁入验收

上述宿主测试不执行实际迁入事务或界面流程。修改迁入逻辑后，另在明确指定的可丢弃模拟器中验收，使用合成输入或历史备份副本；保留原备份和日常设备状态。记录宿主版本、官方 APK 哈希、实际加载的插件哈希、Android API 和 schema，测试结果仅对应这些基线。

| 场景 | 核对内容 |
| --- | --- |
| TW 或当前源为活动源 | 只使用活动数据库和另一源的权威快照；成功后选中当前源，业务结果与完成凭据一起生效 |
| 部分损坏与快照归属 | 验证可恢复字段、当前个人记录保护、标准 TW 与 `-1` 的选择；输入不可安全使用时保持原数据 |
| 完成凭据与重复启动 | 已完成、不可信凭据、无可恢复数据及非活动目标已完成分别按规则处理；重开不重复累计 |
| 保存失败与进程中断 | 在合成数据库副本中注入 SQL 失败或延迟，比较事务前后业务表、选中源、凭据、快照和共享图片；不向原备份或日常数据库注入故障 |
| 前后台与页面重建 | 检查旧回调过滤、同一在途尝试及实际事务结果；按迁入规则验证确认未提交后的手动重试与结果不明时重启的区别 |
| 重开与离线阅读 | 核对书架、阅读位置、统计及正文可读性，不以出现成功弹窗代替数据核验 |

每轮使用独立证据目录，保存实际报告、必要日志及数据摘要。设备专用实验脚本和原始数据库不作为公开构建依赖；已有结果与未覆盖范围见 [最近验收基线](#最近验收基线) 和 [已知验证边界](#已知验证边界)。

## 请求调度与分页实验

以下是 2026 年 12 月 23 至 24 日在 [网页请求调度与按需分页方案](request-scheduling.md) 实现前的对照实验。实验环境为 Pixel 9 模拟器、Android 17（API 37）、官方阅读器 `1.2.4 / 10204004`（插件 API 3）。宿主源码以 `upstream/release/1.2.4` 的 `b54c1ab` 为准。插件基于 `2fc5e56` 及当时工作区的搜索验证码改动。下文用 SHA-256 前 12 位区分包。实现后的结果见 [本轮验证](#2026-年-12-月-24-日请求调度与按需分页)。

### 原站搜索对照

在官方阅读器中分别点一次搜索，不滚动，观察到 `Re` 仍自动取完三页。另用官方宿主 APK（`ca687aa400ee`）和同一 Debug 插件（`5430d30c30b8`）在独立测试进程对照固定间隔与零间隔，两组均保留串行和冷却。每词每组一次，计时到插件交付首本为止，不包括封面显示。

| 场景 | 搜索相关请求 | 固定间隔 1,200 毫秒 | 零间隔 |
| --- | --- | ---: | ---: |
| `Fate` 首次验证 | 搜索页、验证图、提交表单 | 3.136 秒 | 2.199 秒 |
| `SAO` 跳转 | 搜索页、详情页 | 1.909 秒 | 1.458 秒 |
| `Re` 多页搜索 | 三页共 89 本，首本来自第一页 | 0.710 秒 | 0.756 秒 |

每组各 8 次搜索相关请求，无重试、429 或 503。`Re` 取完三页分别用时 3.122 秒和 2.234 秒，首本未观察到提速。样本不足以确定原站限流阈值，也不能把零间隔耗时当作令牌桶上线后的实测结果。

### 令牌容量与补充速度推算

用零间隔组的相邻请求开始时间差回放，假设每次搜索开始时额度充足，且无其他任务。`Fate` 的两段间隔约为 711 和 720 毫秒，`Re` 两段约为 755 和 718 毫秒，`SAO` 只有两次请求。分别按 1,000 和 1,200 毫秒的补充周期回放时，容量为 2 就能让三个样本各自完成搜索，无需额外等待。

下表是 **限速额外增加的等待时间** 的离线推算结果。每个场景从满额开始，串行请求每次耗时 700 毫秒，期间没有后台任务、缓存命中或重试。

搜书后打开章节时，搜索页、验证图、表单提交、简介和目录各占 1 次请求，随后逐页取正文。选书和选章前各停留 500 毫秒，全程共用额度。直接打开章节时只计算正文请求。假设原站把短章分成 2 页、长章分成 6 页。

| 容量 | 补充周期 | 搜书后开短章（7 次） | 直接开长章（6 次） | 搜书后开长章（11 次） |
| ---: | ---: | ---: | ---: | ---: |
| 2 | 1,200 毫秒 | 800 毫秒 | 1,300 毫秒 | 2,800 毫秒 |
| 3 | 1,200 毫秒 | 0 | 100 毫秒 | 1,600 毫秒 |
| 2 | 1,000 毫秒 | 0 | 500 毫秒 | 1,000 毫秒 |
| 3 | 1,000 毫秒 | 0 | 0 | 0 |

首轮选择 **容量 3，每秒补 1 个** 的方案。以最后一列为例，前 10 次联网和两次停留共用时 8 秒。期间补回 8 个令牌，加上初始的 3 个，正好够发出全部 11 次请求。若每 1,200 毫秒补 1 个，第 11 次请求要到第 9.6 秒才能开始。实际等待还会随网速、停留时间和其他任务变化。

### 离线分页与宿主行为

- **普通搜索。** 独立测试应用（`f826f54a1990`）复用官方搜索列表逻辑，使用等高简化书卡，每页 30 本，后续页延迟 700 毫秒。三种手势、两种触发位置各测 3 次。以第 30 本触发时，可见末项常为第 29 本。慢滑到页尾未停顿，分段快滑停顿 463 至 489 毫秒。第 27 本触发可减少停顿，但停在第 27 本就退出时也会多取一页。原型只对至少 12 本的页面启用等待，短页仍需单独验证。
- **展开书单。** 独立测试应用（`673599e2cc6e`）保留宿主的两个列表头和页尾判断，使用插件的展开书单数据源。从相同位置滑动 1,500 像素，用时 540 毫秒，第二页延迟 700 毫秒。两组都收到两次通知。原逻辑共加载 90 本，合并同页通知后共 60 本。继续滑到第二页末尾仍能加载第三页。实验只验证重复通知的影响，实际触发频率取决于布局和滑动速度。
- **书架和关联书单。** 使用官方 APK 的运行时类型及本地样本，按宿主缓存逻辑模拟 12 本书，其中 3 本要查目录。首次调用网页加载器 15 次，立即重复为 0 次。两份详情样本的作者和标签均有直链。人为移除直链后，关联搜索在没有翻页通知时也取完三页。计数不含封面，未使用真实书架访问原站。
- **章节。** 本地 HTTP 服务每页延迟 150 毫秒，第一章一页、第二章两页，模拟宿主章间等待 1.5 秒。固定间隔和零间隔各测两轮。等待结束后 3 至 8 毫秒内服务收到下一章请求。章内两页的请求到达间隔分别为 1,207 至 1,208 毫秒和 165 至 167 毫秒。两层等待不能简单相加。

## 最近验收基线

### 2026 年 12 月 28 日体验修复、结构拆分与实机复验

使用 Pixel 9 模拟器、Android 17（API 37）与官方阅读器 `1.2.4 / 10204004`（插件 API 3），覆盖本轮文库三组主题筛选、`/topfull/` 完结状态推断、详情失败直出、三阶段可取消 HTTP 传输与冷却上限、阅读/搜索验证统一及取消归属、热重启用全入口委托、探索页下拉刷新空窗防卡死，以及 HTTP 传输层与段落排序解析器的结构拆分与内部边界整理。未发布正式签名包。

- **自动化检查**：`./gradlew :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease` 通过（482 项 JVM 单测 0 失败、0 编译告警，4 项类/DEX 阶段 Host ABI 守卫通过，Release lint 0 错误）；`python3 scripts/run-host-tests.py --serial emulator-5554 --no-build` 通过 151 项实际宿主测试；`./gradlew :plugin:connectedUiAndroidTest` 在同台模拟器通过 5 项控件测试。
- **实机原站复验**：在官方阅读器 `1.2.4 / 10204004` 中导入并启用 Debug 包后，核对 `/topfull/` 完本榜与展开列表默认显示已完结状态；推荐 / 排行 / 文库三栏下拉刷新均正常回弹不卡死，且栏位切换继续命中缓存；文库“主题1 / 主题2 / 主题3”弹窗均完整展示 21 项并正确三向互斥；关键词搜索自动验证通过；正文与插图章节正常阅读；同进程停用并热重启用插件后各入口正常恢复。
- **未覆盖边界**：未在 Android 7–10（API 24–29）实体机或模拟器上执行安装与 Toast 回调实测（低版本类扫描隔离仅由编译期类/DEX ABI 守卫覆盖），也未在原站实机触发并提交真实阅读验证码表单（阅读验证与取消归属逻辑由本地 HTTP 桩与宿主测试覆盖）。

### 2026 年 12 月 27 日网页请求限速

保留[共享令牌桶和服务器冷却](request-scheduling.md#同一客户端共用-3-个令牌)。改动前在模拟器读取两章各 9 页的正文，额外的预测等待都出现在最后一页。把四组实测网络耗时分别交给两种方案在本机回放，每组做 4 次配对，去掉预测等待后各组整章耗时中位数缩短约 2.5 至 4.6 秒。模拟批量缓存时，提前等待有时能减少重试。原站样本不足以估计批量缓存的限流频率。

- 修改后用本机 HTTP 服务连续取 12 页，每页延迟 550 毫秒。两次均在约第 6 秒发出第 9 页请求，约 9.56 秒取齐正文。另按本章 9 页、上一章 2 页、下一章 4 页的顺序取页，下一章第 3 页返回 HTTP 429 并要求等待 10 秒。两次均等满后只重试该页，正文完整且没有重复。
- 使用 Pixel 9 模拟器、Android 17（API 37）、官方阅读器 `1.2.4 / 10204004` 和 Debug 插件 `2.2.4 / 40`（SHA-256 前缀 `78e4dce22f44`）在独立宿主测试进程读取书号 `3338` 的章节 `169312`。9 页均返回 HTTP 200，调度等待共 0 毫秒，正文与改动前的校验值一致。未计入插图下载和界面绘制，未替换已安装的插件。

### 2026 年 12 月 27 日文库主题分组

使用 Pixel 9 模拟器、Android 17（API 37）和官方阅读器 `1.2.4 / 10204004`。通过插件管理页覆盖安装 Debug `2.2.4 / 40`（SHA-256 前缀 `c2bfda302c5b`），重新启用并冷启动阅读器。未发布。

- Debug 构建、宿主兼容性检查、428 项 JVM 测试和 128 项实际宿主测试通过。筛选测试覆盖 60 项顺序、两组互斥、恢复“不限”、保留出版社和排序、详情页主题直链。
- 竖屏下，两组各 30 个主题和“不限”均可见，取消和应用按钮都能点击。依次应用“恋爱”“推理”“异能”“同人”，每次另一组都显示“不限”，书单请求的主题编码依次为 `64`、`97`、`131`、`333`。在“主题2”应用“不限”后恢复默认书单。未覆盖小屏、横屏和大字号。
- 在“主题1”已选“异能”时，进入“主题2”点“同人”再取消。书单和文字保持原值，但“主题2”仍带勾。重新打开弹窗时实际选中“不限”。在出版社选择“讲谈社”再取消也能复现多余的勾选。

### 2026 年 12 月 24 日正文截断识别与详情刷新

版本仍为 `2.2.3 / 39`。Debug 包 SHA-256 前缀为 `8880d0e96c3e`，未签名 Release 为 `e3f3435bcc0b`。在 Pixel 9 模拟器、Android 17（API 37）上用独立测试进程加载官方阅读器 `1.2.4 / 10204004` 和 Debug 插件。未替换阅读器中已安装的插件，未发布。

- `./gradlew --offline --console=plain :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease` 通过。363 项 JVM 测试全部通过，两个构建的宿主兼容性检查通过，Release lint 有 15 条警告、无错误。Debug 包通过 `apksigner verify`。`python3 scripts/run-host-tests.py --serial emulator-5554 --no-build` 通过 119 项。
- [章节补取测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibChapterHttpTest.kt) 和 [解析测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHtmlParserTest.kt) 覆盖简繁体提示、尾部空段、换行和空格。提示后还有普通文字段或插图段时不会误补。[详情回退测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibBookDetailsHostTest.kt) 覆盖本地有记录、确认无记录、查询异常、取消，以及列表查过后才保存详情的情况。
- 另通过官方宿主的缓存入口对照旧包 `6cbaad9b1f1a` 和新包。本地服务让正文第 2 页先返回失败提示和空段，再返回完整结尾。旧包重开仍是残章。新包只补第 2 页，重开命中完整章节。两次都给残页时，新包返回空章，恢复后重开能拿到完整正文。
- 用测试数据使一条详情缓存提前过期，保留 6 小时配置。刷新失败后，旧包在网络恢复时仍命中旧值。新包在断网、详情页无效或本地读取异常时均返回空结果，下一次能取到新详情并正常缓存。实验使用内存中的本地记录，未操作阅读器数据库或界面。
- 另做 1 次原站正常访问。书号 `3338` 的详情和序章 `169311` 均成功，正文 4 页，合计 13,916 个文本字符和 1 个图片块。重开未增加网页请求。此次没有重试、补取或图片下载错误，原站未触发上述故障。

### 2026 年 12 月 24 日网页重试

版本仍为 `2.2.3 / 39`。Debug 包 SHA-256 前缀为 `6cbaad9b1f1a`，未签名 Release 为 `19fbbfe53a50`。在 Pixel 9 模拟器、Android 17（API 37）的独立测试进程中加载官方阅读器 `1.2.4 / 10204004` 和 Debug 插件。未替换阅读器里的插件，未发布。[重试次数与等待规则](request-scheduling.md#每个请求的尝试次数) 按每个请求计算，包含首次发送。

- `./gradlew --offline --console=plain :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease` 通过。JVM 测试 361 项通过，两个构建的宿主兼容性检查通过，Release lint 有 19 条警告、无错误。Debug 包通过 `apksigner verify`。`python3 scripts/run-host-tests.py --serial emulator-5554 --no-build` 通过 116 项。
- 另用临时用例在模拟器上回放 10 项。搜索第 2 页先返回 503 再成功时，收到 60 本书，第一页只请求一次。第 2 页连续两次失败时，保留前 30 本。重新搜索能取齐 60 本，再搜命中完整缓存。详情和目录连续两次失败后都能在第三次恢复。
- 本地服务在搜索最后一次尝试分别返回 429、503 和 1 秒等待指令。下一次网页请求分别在 1,004 和 1,006 毫秒后发出。章节第 2 页遇到无等待指令的 429 时只请求一次，重新打开能从第 2 页继续。另测第 5 页有 10 秒等待指令的 429，取消后续取，两次请求相隔 10,004 毫秒，前 4 页没有重取。
- 对保留域名 `.invalid` 的解析失败，旧包 `e419e6178181` 尝试 4 次，新包只尝试 1 次。普通网页失败不影响在线状态，主动检查失败标记离线。此项只核对重试次数和状态，未用域名解析耗时估算原站速度。
- 另做 1 次原站正常访问检查。搜索 `Re` 取到首屏 30 本，涉及 3 次成功请求。书号 `3338` 的详情和目录均非空，合计 5 次成功请求、无重试。没有对原站施压触发 429，也未用该包操作阅读器界面或执行整书下载。

### 2026 年 12 月 24 日章节续取与插图取消

版本仍为 `2.2.3 / 39`。Debug 包 SHA-256 前缀为 `e419e6178181`，未签名 Release 为 `16e81a18a982`。使用 Pixel 9 模拟器、Android 17（API 37）和官方阅读器 `1.2.4 / 10204004`。通过独立测试进程加载官方 APK 和 Debug 插件，未替换阅读器里的插件，未发布。

- `./gradlew --offline --console=plain :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease` 通过。JVM 测试 354 项通过，两个构建的宿主兼容性检查通过，Release lint 有 19 条警告、无错误。Debug 包通过 `apksigner verify`。
- `python3 scripts/run-host-tests.py --serial emulator-5554 --no-build` 通过 116 项。在等待图片响应头和只收到半张图片时分别取消，取章方在 1 秒内退出，本地服务确认连接关闭。
- 另用临时测试在模拟器上回放 5 个场景。通过官方宿主的默认优先级入口请求一章，在第 2 页前取消，穿插另一章后再读，只补第 2 页。两张插图中第一张已保存、第二张卡住时取消，排队的另一章能在慢图发完前返回。恢复后只请求第二张图，宿主拿到顺序正确的正文、图片和前后章编号，再读能命中宿主缓存。
- 在 9 页样本的第 5 页返回 429 和 `Retry-After: 10`，冷却期间取消并重新打开。第 5 页两次请求实际相隔 10,003 毫秒，其余 8 页各请求一次。另用 9 本书的相同章号验证最早一条进度被淘汰，其余进度相互独立，超过 30 秒后重新取首页。

以上请求来自本地服务。此次没有测原站耗时、阅读界面手势、整书缓存或 EPUB 导出。正文网页仍使用原有的阻塞请求，插图的取消响应时间不能套用到正在收取的网页。

### 2026 年 12 月 24 日正文分页、单页补取与插图下载

版本仍为 `2.2.3 / 39`，未发布。Debug 包 SHA-256 前缀为 `a59e87d4179a`，未签名 Release 为 `4359a6100ac0`。在 Pixel 9 模拟器上使用 Android 17（API 37）和官方阅读器 `1.2.4 / 10204004`（`ca687aa400ee`），通过插件管理页安装并启用最终 Debug 包。

- `./gradlew --offline --console=plain :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:assembleRelease :plugin:lintRelease` 通过。JVM 测试 344 项全部通过，包含本轮新增的 15 项。两种构建的宿主兼容性检查通过，Release lint 有 19 条警告，无错误。
- `python3 scripts/run-host-tests.py --serial emulator-5554 --no-build` 使用官方 APK 的运行时类型，115 项全部通过。
- `apksigner verify --print-certs` 校验最终 Debug 包通过。官方阅读器在加载旧包和最终包时都记录了公钥编码警告，两次均能启用插件。本轮没有验证正式签名覆盖升级。
- [分页与补取测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibChapterHttpTest.kt) 覆盖相对链接、重定向、循环、跨书链接和损坏的导航地址。用本地 HTTP 服务模拟正文末段的加载失败提示，确认只补出错页。该轮旧包的补取与 429 等重试合计每页最多尝试 4 次，[网页重试调整后](#2026-年-12-月-24-日网页重试) 为 3 次。另用同一组 4 章共 23 页的模拟数据对照，完整路径下修改前后的正文与前后章编号一致。只给文件名时，修改前丢失前后章编号，修改后与完整路径一致。
- 在本地重放 9 页章节时，正常情况两版均请求 9 次。第 6 页仅首次出现加载失败提示时，旧版失败后由测试程序重新取整章，合计 15 次。新版只重复第 6 页，共 10 次。第 6 页持续返回该提示时，新版第 7 次请求后停止，本次取章失败。该对照没有运行宿主的后台补章任务。
- [插图测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibStoredImageTest.kt) 让第一张图保持等待，确认第三张能先开始，同时最多下载两张。另用本机模拟下载器，每轮 6 张图、7 处引用，检查顺序和去重。第一张等待 360 毫秒、其余各等 60 毫秒时，5 轮耗时中位数由 498 降到 367 毫秒。全部等待 60 毫秒时，两版中位数均为 200 毫秒。这些数据只反映本机模拟的图片处理时间。

最终包在《魔女与猎犬》（书号 `3338`）中显示插图，连续滚动可进入序章正文。插图章、序章、预读的第一章分别取到 1、4、9 个网页，记录了 12、1、1 个图片块，前后章编号连续。这次 14 个正文网页均返回 HTTP 200，未遇到原站正文加载失败提示。设备上已有图片缓存，未测冷启动下载提速、整书缓存或 EPUB 导出。

滚动阅读时，本轮较早的测试包 `455a31368e9c` 在插图章中段点“下一章”未见切换。通过目录选第一章后先停在序章末尾，继续滑动能进入第一章。旧包 `039f15e61148` 从第一章点“下一章”也先停在原章的 100%，继续滑动能进入第二章。两次所在章节和阅读进度不同，尚未确定按钮表现的原因。旧包预读第二章时遇到两次 429，均记录了 10 秒等待，最终取齐 9 页。

### 2026 年 12 月 24 日插图冷却与队列交接

在下方请求调度与按需分页的工作区上继续修改，版本仍为 `2.2.3 / 39`。Debug 包 SHA-256 前缀为 `ce273729b141`，未签名 Release 为 `2bcfa9a0dafb`。使用 Pixel 9 模拟器、Android 17（API 37）和官方阅读器 1.2.4 的运行时类型。未覆盖安装阅读器内的插件，未访问原站或发布。

- `:plugin:testDebugUnitTest` 通过 329 项，官方 APK 宿主测试通过 115 项，独立 `:plugin:connectedUiAndroidTest` 通过 3 项验证码相关检查。Debug、Release 构建与宿主兼容性检查通过，Release lint 有 19 条警告，无错误。
- [插图下载测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibStoredImageTest.kt)覆盖 429 和 503 的 HTTP 日期、重定向目标等待以及最后一次失败后的同域名冷却。另用本机服务检查，取消等待没有清除同图床的截止时间，换域名不受该冷却影响。
- [队列测试](../plugin/src/test/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRequestCoordinatorTest.kt)验证释放后不等计时器就能交接，下一位在恢复前取消也不占用令牌。原有顺序、串行、令牌补充和冷却测试继续通过。

另在官方 APK 与新 Debug 包上跑了 20 项独立对照和回归，包含上述队列测试的设备复跑，不累加到仓库测试总数。

| 本机对照 | 修改前 | 修改后 |
| --- | --- | --- |
| 图床首次返回 503 并指定等待 2 秒，两次请求到达的间隔 | 503 毫秒 | 2,002 毫秒 |
| 关闭令牌等待，首个请求占用 1 至 25 毫秒，75 次交接的中位数 | 15.514 毫秒 | 0.039 毫秒 |
| 使用当前令牌规则，8 个请求同时排队，每个占用 100 毫秒 | 5.102 秒 | 5.108 秒 |

503 缺少或给出无效等待值时，实测间隔分别为 503 和 517 毫秒。明确给出 0 秒时为 1 毫秒。队列另测了 3,200 个有序排队任务和 2,000 个交接时取消的任务，均保持串行并能继续处理后续请求。计时只代表本机样本。整批耗时仍受令牌限制，未测耗电量、原站图片恢复率或真实 EPUB 导出。

**章节与缓存的设计依据。** 先前在同一官方宿主类型环境中用构造网页验证过，101 页章节只返回前 100 页时仍被缓存。用外层循环模拟 8 轮补章，若只改为空章，共调用取页器 800 次。另用测试时间戳模拟缓存过期，详情失败回退后立刻重查，仍命中旧值。未运行完整的后台任务或写入用户数据库。处理建议见[章节触顶处理方案](request-scheduling.md#章节触顶处理方案)和[追更与缓存](request-scheduling.md#追更与缓存)。

### 2026 年 12 月 24 日请求调度与按需分页

插件基于 `2fc5e56` 及工作区已有的搜索验证码改动，版本仍为 `2.2.3 / 39`，未发布。实测使用 Pixel 9 模拟器、Android 17（API 37）和官方阅读器 `1.2.4 / 10204004`（`ca687aa400ee`）。网页请求串行，令牌上限 3 个，每 1,000 毫秒补 1 个。

**阅读器实测**

- 最终 Debug 包 `039f15e61148` 经文件选择器覆盖安装，启用并重启阅读器。搜索 `Re`，从插件开始搜索到识别首批 30 本耗时 1.671 秒，含 3 次请求，不含封面和界面绘制。首屏停留约 25 秒未取第二页。两次滑到页尾分别显示 60 本和 89 本，继续滑动没有新请求。约 19 秒后重搜命中完整缓存，直接显示 89 本。
- 前一轮 Debug 包 `f86f98468e80` 使用相同调度参数。文库展开后第一次滑到页尾只取第二页，停留约 7 秒未继续请求，再滑才取第三页。普通搜索点进书籍、打开章节再返回列表，仍能从 30 本追加到 60 本。最终包另修正了无效分页链接和关联书单重复项等边界情况。
- 该轮打开的章节共 9 个网页，插件耗时 6.563 秒，合并 34,063 个文本字符。宿主随后预取上一章 2 页、下一章 4 页。下一章第 3 页收到一次 HTTP 429，日志记录等待 10 秒，约 10.56 秒后该页重试成功，下一章最终取齐 4 页。未记录响应头原文。单次样本无法判断原站阈值或限流概率变化。冷却会影响同一客户端后续的前台请求。

**自动化与离线检查**

- `:plugin:testDebugUnitTest` 通过 327 项，`python3 scripts/run-host-tests.py --serial emulator-5554` 在官方 APK 类型环境中通过 115 项，`:plugin:connectedUiAndroidTest` 通过 3 项验证码相关检查。Debug 和未签名 Release 构建通过，`:plugin:lintRelease` 有 19 条警告，无错误。
- 本地 HTTP 服务按每次 700 毫秒回放搜索、详情、目录和 6 页正文，两次停留各 500 毫秒。前 11 次请求无额外等待，下一次需等 300 毫秒。另按上面的 9、2、4 页顺序模拟 429 和 10 秒冷却，重试后每页正文只出现一次。
- 独立样本用官方 API 3 缓存类型和插件协调器模拟 12 本书刷新，其中 3 本查目录。冷启动调用 15 次，立即重开为 0 次。第 4 本开始加载时加入搜索，虚拟时钟经过 700 毫秒后开始搜索。搜索等待翻页时书架仍能刷完。这是固定调用顺序下的本地回放。
- 另用 3 章纯文本样本测试缓存和补章。首章 9 页已缓存，后两章共 6 页，含一次 429 重试共请求 7 次，再次读取没有新增请求。将插件合并排版后的文本交给宿主 `b54c1ab` 的 EPUB 构建库，解包并按阅读顺序检查，15 个页面标记均按顺序出现一次。未在阅读器里执行整书缓存或导出，未覆盖宿主后台任务、数据库落盘、插图和阅读位置恢复。独立样本不计入上述自动化用例数。

### 2026 年 12 月 22 日原站搜索验证

使用官方阅读器 `1.2.4 / 10204004` 和外置插件 Debug `2.2.1 / 37`。各版在 API 37 测试，前后台修复版另测了 Android 9（API 28）。下表按 SHA-256 前缀区分测试包。

| 测试包 | 验收结果 |
| --- | --- |
| 原站联测包 `8da2f6c0dac0` | 手动验证后 `Fate` 自动返回 12 本。换词 `Re` 免验证得到三页，共 89 本。验证后第 29 分钟重新请求 `Fate` 得到 12 本。第 30 分 11 秒搜索 `Re` 再次弹出验证码，取消后正常结束。 |
| 首版交付包 `f9b9f31262ae` | 覆盖安装、重新启用和冷启动后，原站弹窗、换图、取消和书号 `3095` 直达通过。随后在 API 37 复现了取图期间切后台、同一进程停用再启用两种搜索被取消的情况。 |
| 前后台修复包 `e2ec0c62f90b` | 两台设备覆盖安装后，原站取图时回桌面再返回会显示验证码，取消后可再次搜索。同一进程停用再启用后，API 37 直接显示验证码，API 28 切回桌面再返回后继续验证。API 37 的书号 `3095` 直达、作者和标签书单通过。两台设备另用本机模拟站验证表单提交、303 跳转、29 分 59.999 秒复用和满 30 分钟重验。 |
| 复审修复包 `4c8eb03337c9` | 在官方阅读器中核对了已加载插件的哈希。停用再启用后“新书抢鲜”的“更多”正常。先打开书号 `3095` 再重新启用，以及连续重新启用两次后首次打开这本书，点作者均直接看到两本作品。校园标签书单正常。原站取图时切后台再返回、换图、横竖屏切换沿用原图、取消均通过。模拟站复测了提交、303 跳转和 30 分钟边界。 |

仅原站联测包手动提交了真实验证码。复审修复包通过 302 项 JVM 测试和 API 37 上 101 项宿主测试。第二页失败、重搜补全及完整缓存由固定网页用例验证。Debug 和未签名 Release 构建及 ABI 检查通过，Release lint 有 19 条警告、0 个错误。本次未发布正式签名包。

### 2026 年 10 月 28 日探索页调整

本轮验证使用 Debug `2.2.0 / 36`。探索页改为推荐、排行、文库三栏；推荐保留勇者新推、新书抢鲜、人气完本的来源书目，排行保留全部来源预览；文库新增出版社筛选，主题 61 项保持原状。

已执行以下检查：

- `./gradlew --offline :plugin:testDebugUnitTest :plugin:assembleDebug :plugin:compileDebugUnitTestKotlin`：297 项 JVM 测试、Debug 构建和随构建执行的 ABI 检查通过。
- `python3 scripts/run-host-tests.py --serial emulator-5556`：43 项实际宿主测试通过，覆盖真实首页样本的三栏投影、出版社编码与组合条件、切换后的第一页和后续分页参数。组合分页测试使用固定 HTML，不能代替真实站点及界面验收。

| 项目 | 本轮基线 |
| --- | --- |
| 插件 APK SHA-256 | `f83c7ca0e11884b2939ae41511c1cd032d033a3fb7bfb0cb9bd652cf31dfaf71` |
| 宿主 | 未修改的官方 API 3 `1.2.3c`，Android 显示版本 `1.2.3 / 10203003` |
| 宿主 APK SHA-256 | `10b49335ff81f066451b2ca6a329fe950f5443854cc9559bdc9185ddc4418854` |
| HostTest 环境 | `Linovelib_Migration_API3_20261012` 隔离模拟器，Android API 37 |
| UI 环境 | 全新 `Linovelib_Explore_UI_20261028` 隔离模拟器，Android API 37；原样安装同一官方宿主 APK |

实际通过 Files 的 `.lnrp` 入口导入并启用插件，宿主加载文件的 SHA-256 与本轮包一致。真实站点和界面验证结果如下：

| 场景 | 实际结果 |
| --- | --- |
| 三栏和推荐 | 显示推荐、排行、文库；推荐仅有三组，勇者新推无更多，另两组保留更多 |
| 排行 | 六榜原序为鲜花、点击、推荐、收藏、新书、完本 |
| 文库与出版社 | 更多进入完整列表；七项筛选可访问；出版社的 13 项及“不限”在正常手机界面全部可见，确认按钮可操作 |
| 出版社与完本组合 | 电击文库与已经完本实际应用成功；请求 `lastupdate_0_5_0_0_1_0_0_1_0.html`，稳定后显示 5480、1892、5409 等来源作品 |
| 出版社分页 | 电击文库、状态不限时，向下滚动实际请求第一页、第二页和第三页，并显示后续书籍；组合条件的跨页参数另由 HostTest 覆盖 |
| 主题已知限制 | 61 项弹窗的确认按钮仍不可达；选择恋爱后返回未应用，本轮未修改，也不计为主题 UI 验收通过 |

筛选后的骨架过渡在详情填充完成后正常显示，不作为空结果故障。旧隔离机的合成源快照曾阻挡切源，出现 `CborDecodingException`；保留旧数据，另用上述干净环境完成界面验收，未为此增加插件兜底。本轮不包含旧数据迁入、Release 构建、正式签名覆盖升级或发布验收。

#### 出版社筛选前移

同日将出版社移到地区之后，七项筛选依次为地区、出版社、主题、排序、动画、字数、状态，仅改变展示顺序。重新执行 Debug 构建及 ABI 检查、297 项 JVM 测试、43 项实际宿主测试，均通过；实际宿主测试命令为 `python3 scripts/run-host-tests.py --serial emulator-5560 --no-build`。

此时模拟器中的宿主已为 `1.2.4 / 10204004`，APK SHA-256 为 `ca687aa400ee5ff1b638d04f2e55efa5ce954008a955960260d5fc78463ed93f`，与前述 `1.2.3c` 完整流程基线分开记录。新插件 APK SHA-256 为 `353dbc1d47c069b712a0b74a74051fee4cdc8daf28d21faf47c6e35957e0a990`。

经 Files 导入并核对实际加载文件后，确认筛选栏最左直接显示地区、出版社、主题，出版社弹窗仍能正常打开，14 项及确认按钮完整可见。该次 UI 复验仅针对顺序和出版社弹窗，未重复前述全部组合及分页场景。

#### 地区筛选收敛与最终复验

同日从地区筛选中删除轻改漫画，保留“不限”、日本轻小说、华文轻小说、Web 轻小说、韩国轻小说五项。韩国轻小说仍使用站点编码 `5`，本次只删除一个筛选映射，不接入漫画站。

最终插件 APK SHA-256 为 `4585a0d333063a70bc0b9a09a7a1531d88bd809132b6f4aa461a7f421e235bd3`。重新执行前述 Gradle 命令及 `python3 scripts/run-host-tests.py --serial emulator-5560 --no-build`，297 项 JVM 测试、43 项实际宿主测试、Debug 构建及 ABI 检查均通过。宿主仍为上述官方 `1.2.4 / 10204004`。

经 Files 导入、重新启用并冷启动后，宿主实际加载文件的 SHA-256 与最终包一致；地区弹窗确认仅有上述五项，选项和确认按钮可见。本次 UI 复验仅针对地区弹窗，未重复前述完整组合及分页场景。

另核对韩国轻小说与电击文库组合：网站返回 HTTP 200 空列表，日志中该查询只请求一次，插件以 `Empty`、`End` 结束；宿主仍显示加载条，按已知宿主行为保留。该项不包含宿主修复。

### 2.2.0 正式签名覆盖升级

2026-10-15，正式 Release `2.1.1 / 35` 覆盖升级到 `2.2.0 / 36` 的四个场景通过。候选包来自提交 `8458c38967c49502ab0e61a92b6cc6036bef9ea0` 的 GitHub Actions 构建 `38698841673`；新旧包均通过签名校验且不可调试，使用相同正式签名证书。

| 项目 | 实际基线 |
| --- | --- |
| 旧正式包 SHA-256 | `903e053759e04408d03f6344607e28d5d275c0d9bd67ca980bc786264b2313f6` |
| 2.2.0 候选包 SHA-256 | `1039c28ecc345dfafd3822cf949e79f57d2bbd96f912a392201687c5a404dd76` |
| 正式签名证书 SHA-256 | `3fed37373f36b973255b35efbdc0f655f84537811241fb96851041330a7c63ac` |
| 宿主 | 未修改的官方 API 3 `1.2.3c`，schema 17 |
| 宿主 APK SHA-256 | `10b49335ff81f066451b2ca6a329fe950f5443854cc9559bdc9185ddc4418854` |
| 运行环境 | Android API 37 隔离模拟器，仅使用合成数据 |

四案均从 Files 内部存储的 Download 目录实际打开 `.lnrp`，由宿主安装流程读取旧插件 metadata、版本与签名后覆盖。验证时没有安装可被宿主重新发现的 Android 插件 APK；实际宿主插件文件核对为上述正式候选包。

| 旧版状态与输入 | 实际结果 |
| --- | --- |
| 已启用，当前源无 TW 数据 | 覆盖接受正式旧签名；重新启用后不发生迁入，冷启动及再次启动的 14 张表严格不变 |
| 已禁用，当前源无 TW 数据 | 覆盖后仍禁用；冷启动没有意外迁入，14 张表和源快照保留 |
| 已启用，当前源有 TW 快照 | 覆盖前后旧业务数据保留；热启用不迁入，冷启动确认后精确合并一次，第二次冷启动的 14 张表严格不变 |
| 已启用，TW 为当前活动源 | 冷启动确认后精确合并到当前 Linovelib；完成凭据与业务数据一致，第二次冷启动不重复累计 |

已启用插件覆盖时，官方宿主会卸载旧实例并将其禁用；本轮通过 Settings → Plugins → Linovelib 的真实开关重新启用，再冷启动验证迁入。安装前后比较单独识别该预期的启用状态变化；重新启用时 `enabledPlugins` 可能出现前导逗号，按包名集合核对。迁入完成后的重复启动则对全部 14 张表逐字段严格比较。

四案的源快照均保持原字节，非空共享图片 canary 在旧版与升级后均存在且 SHA-256 相同；图片文件保留不等于已验证界面图片渲染。

正式候选包另通过两项补验：关闭 Wi-Fi 和移动数据后，真实阅读界面打开迁入的章节 `5016` 并显示缓存正文 `tw body 5016`，实际插件文件仍为上述候选 SHA-256；Android 包管理独立安装旧正式 APK 后，通过 `install -r` 覆盖到新正式 APK，应用 UID `10232` 不变，系统安装包 SHA-256 与候选一致。宿主 `.lnrp` 覆盖与 Android APK 包管理覆盖是两层流程，本轮分别验收。离线阅读发生在 14 张表的重复启动严格比较之后，阅读计时可产生正常写入，不将阅读后的数据声明为逐字段不变。

原始材料保留在本地 `release-2.2.0` 证据目录，不随仓库附带；包校验入口为 `package-verification.json`，SHA-256 为 `6f3010ebaec07ff50886b3b9f4905f4784f1dc0d1e5e2494c1059ce753784fca`；四案结果位于 `upgrade/cases/*/proof.json`，补验入口为 `upgrade/offline-reading/proof.json` 和 `upgrade/android-package-upgrade/proof.json`。用户发布说明见 [2.2.0 发布说明](releases/v2.2.0.md)。

### 此前 Debug 数据迁入验收

此前完整的可恢复数据迁入验收对应 `a86c0a1`，插件为 API 3、Debug `2.1.1 / 35`，运行于 Android API 37 隔离模拟器和未修改的官方宿主 `1.2.3c`。该轮用于覆盖更多恢复输入和故障分支，不能与正式签名升级四案合并统计。最终插件 APK SHA-256：

```text
f1edbf032b746d053e7788ac6d31f93ba638ffc3f4e311259032d31acd6a9c31
```

该轮整理时已核对原始报告及有效设备断言；冻结的 75 个源码与测试文件摘要全部与 `a86c0a1` 一致。当前文档整理引用该历史执行结果，没有重跑整套 Debug 设备矩阵。

| 层次 | 已有结果 |
| --- | --- |
| JVM | 242 项通过，0 failure / error / skipped |
| 实际官方宿主 | 19 项通过，包含迁入正文与损坏日期兼容回归 |
| Debug 构建与 Host ABI | 通过 |
| 隔离设备 | 17 个不同合成场景、原始备份副本及离线正文验证，合计 23 个计划检查点；加 3 个专项补验，共 26 个实际执行检查点，包含 5 次实际冷启动 |

26 个检查点包含冷启动重复检查和补验，不表示 26 个不同场景。设备覆盖快照优先与归属、局部损坏恢复、当前个人记录和 SQL 原始值保护、无有效内容、不可信凭据、原子提交、凭据失败回滚及冷启动幂等。原始备份只验证了一个样本的隔离副本，原文件保持未修改；逐表结果、10 份源归档和 17 条全局设置核对通过。离线验证通过真实界面打开已有缓存目录和正文，未验证原始图片。

更早的 `580cb39` 会话改造在 Android 30 / 37、部分官方 `1.2.1` 至 `1.2.3c` 组合上取得 73 项设备场景结果，覆盖后台撤权、Activity 重建、SQL 失败与进程中断恢复；这套矩阵没有在 `a86c0a1` 上完整重跑，不能代替当前版本的多宿主、生命周期和交互重测。

本地原始报告不随仓库附带。需要定位该轮材料时，核对 `final-build-evidence.json` 的 SHA-256 `fb9fb1c7d73a811b1c1be47ba829868cd3af7ff6d03604ce744485226f51b7d8` 和 `summary.json` 的 SHA-256 `95dd4e38b0670ac4cf893b5810cad239cc2a91fdac52569c73422c07c39c8cbf`。

### 迁入中的外部入口补验

2026-10-15，提交 `2ccd0b7290cc23c8ab7004c6e1783424f8145190` 的 Debug `2.1.1 / 35` 在 Android API 37 / 官方 `1.2.3c` 上完成三个真实外部入口场景。APK SHA-256 与此前 Debug 迁入基线相同；该结果仍属于 Debug 在途交互补验，正式签名升级四案没有重跑这些时序。

| 外部操作 | 实际结算与数据结果 |
| --- | --- |
| Files 打开有效同包插件后取消安装 | 安装窗口覆盖在途迁入；取消后原事务自然完成，14 张表与正常合并对照一致，冷启动无重复累计 |
| Chrome 打开离线商店错误窗口后关闭 | 外部窗口可操作；关闭后原事务自然完成，14 张表与正常合并对照一致，冷启动无重复累计 |
| Files 确认同包覆盖安装 | 旧实例卸载，原事务自然回滚；排除宿主预期的启用状态变化后，14 张表与输入一致；重新启用并冷启动后迁入一次，再次启动不重复累计 |

外部案例均留存同一进程的 SQLite 写入线程栈与独立已提交视图；等待事务自然结算后再冷启动，未通过杀进程制造通过结果。源快照保留；正常合并对照之间只存在每次提交的 `receipt.commitId` 差异。三个入口加无外部入口对照共四个有效场景，完成六个结果或恢复阶段的实际冷启动检查。本地证据入口为 `external-entry-validation/report.md`。

## 已知验证边界

- 最新设备结果限于上述 Android API 37 / 官方 `1.2.3c` 基线；真实设备、旧宿主矩阵重跑、低内存和 64 MiB 临界输入仍未覆盖。正式签名升级只覆盖上述四案，单一样本的备份副本通过也不代表全部历史备份都可恢复。
- 2026-10-15 外部入口补验覆盖 Files 取消、Files 同包安装及 Chrome 离线错误窗口关闭；未发现所测路径的数据损坏或重复累计，但外部窗口仍可覆盖迁入进度并接受操作。没有增加新 Intent 拦截或窗口焦点隔离策略，不宣称排他隔离、所有外部 Intent 或全部时序已覆盖；Chrome 商店联网下载与成功商店安装尚未验证。
- Activity 为 resumed、迁入弹窗存在，不能单独证明后续窗口受排他限制。事务最后一次准入检查与生命周期变化不是原子操作；检查后发生 pause / unload 不保证回滚，会话按权威存储结果结算。
- 未知事务退出、调度拒绝和弹窗显示失败的部分分支由可控 JVM 测试覆盖，不等同于真实设备故障注入。结果不明时按 [当前迁入规则](tw-data-migration.md) 要求重启，不将其记为未提交。
- 宿主整包 `.lnr` 的 Overwrite / Merge 导入是另一条流程，需要单独验收；插件迁入事务及备份副本的结果不能证明整包导入安全。正式候选包已验证一个迁入章节的离线正文界面和非空图片文件保留，尚未验证图片渲染、全部章节及真实站点联网行为。

## 签名与发行

本地 Release 签名读取四个环境变量：

```bash
export SIGNING_KEYSTORE_PATH=/path/to/release.keystore
export SIGNING_STORE_PASSWORD='your-store-password'
export SIGNING_KEY_ALIAS='your-key-alias'
export SIGNING_KEY_PASSWORD='your-key-password'
./gradlew :plugin:assembleRelease
```

四项全部提供才启用 Release 签名；未配齐时生成 unsigned 产物，不能直接安装。Debug 签名也不能替代正式发行签名做覆盖升级验证。

[GitHub Actions](../.github/workflows/build.yml) 的现有行为：

- 推送 `v*` 标签会触发构建；手动运行需要指定已经存在的标签。
- 流水线使用仓库 Secrets 签名，执行 JVM 测试、Release 构建及完整 `lintRelease`，上传工作流产物；不运行 Android 宿主测试或设备升级验收。
- 标签推送或手动启用 `publish` 时会进入 Release 步骤；手动选项默认开启。说明读取版本专用的 `docs/releases/<标签>.md`，文件缺失即失败，并附加最终包 SHA-256。
- 不存在的 Release 创建为草稿；已有草稿可更新说明并替换同名附件。已有公开 Release 拒绝覆盖附件或说明，避免重跑构建替换已经发布的包。
- 标签去掉 `v` 后必须与 `versionName` 一致。正式覆盖升级还需要递增 `versionCode`、保持包名和签名，并单独验证旧数据。

## AI 协作的验证选择与完成标准

先根据改动选择验证层次，涉及多个范围时合并对应检查。改动迁入归属、数据保护、事务或提示前，读取 [当前迁入规则](tw-data-migration.md)；修改接口、职责或依赖前，读取 [当前架构](architecture.md)。

| 改动范围 | 应执行的检查 |
| --- | --- |
| 纯文档 | [文档改动检查](#文档改动检查) |
| 解析、分页、HTTP、元数据或迁入计算 | 对应 JVM 用例与 Debug 构建；测试入口见 [定位测试入口](#定位测试入口) |
| 宿主类型、正文组件、日期或类加载适配 | JVM / Debug 检查，加 [实际宿主测试](#运行宿主测试) |
| 迁入事务、会话生命周期或交互 | 计算与宿主检查，加 [设备迁入验收](#设备迁入验收) 中受影响的场景 |
| 网络行为或真实站点兼容 | 对应自动测试，加目标环境的真实请求与界面验证 |
| 签名、构建配置或发行 | JVM、Debug / Release 构建、完整 Release lint；涉及覆盖升级时另验签名、版本和旧数据 |

完成报告应列出本轮实际执行的命令与结果；设备结果附宿主、Android API、插件 APK 摘要及数据核验范围。历史通过结果按 [最近验收基线](#最近验收基线) 引用，未执行的必要层次明确列为待验收，并说明原因。每项改动都应能对应到已通过的检查或具体待验收项，不能用构建成功代替运行结果。

## 文档改动检查

检查相对链接、标题锚点及引用的命令和规则是否与当前源码一致；调整目录后清理旧路径。纯文档改动执行 Markdown 规范检查和下列检查，不重跑 Android 构建或设备测试。

```bash
git diff --check
```

# 当前架构

[文档索引](README.md) · [开发与验证](development.md) · [TW 数据迁入](tw-data-migration.md)

本文件说明当前模块边界、状态归属和必须保留的设计理由。修改前按任务查对应章节和源码入口；迁入的输入、合并、凭据及失败规则以 [TW 数据迁入](tw-data-migration.md) 为准，测试结果以 [最近验收基线](development.md#最近验收基线) 为准。

## 模块与入口

工程只有一个 `plugin` Gradle 模块，面向 API 3。宿主 API 使用 `compileOnly`，由实际阅读器提供，避免插件打包第二份宿主类型；KSP 生成插件入口清单；插件 `onLoad()` 通过公开 API 注册适配后的数据源，`onUnload()` 显式注销。只注册一个可见的 Linovelib 数据源；TW 是本地迁入输入，不另注册兼容源，以免用户数据继续分散在两个源中。

当前单源工程按请求、解析、页面会话和宿主适配等具体职责拆分，足以明确状态归属并验证调用边界。增加多模块、Repository / UseCase 或通用网络、分页、缓存框架，应先说明现有结构无法处理的实际复杂度或复用需求；仅为了增加层次而重建结构，会扩大迁移和回归范围。

| 代码入口 | 负责什么 | 状态归属 |
| --- | --- | --- |
| [LinovelibPlugin](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/LinovelibPlugin.kt) | 插件生命周期、数据源注册与注销，接入 TW 迁入控制器 | 插件实例 |
| [LinovelibHostDataSource](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHostDataSource.kt) | 按真实宿主接口分发标签回调，其余调用原样委托 | 同一数据源的动态代理 |
| [LinovelibWebDataSource](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibWebDataSource.kt) | 装配组件，适配宿主接口，构建正文组件 | 数据源实例的宿主 Cache、加载检查任务 |
| [LinovelibChapterLoader](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibChapterLoader.kt) | 校验分页、补取残缺页、续取中断的章节 | 每个数据源独立保留最近 30 秒内最多 8 章的进度 |
| [LinovelibParagraphOrderRules](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibParagraphOrderRules.kt) / [LinovelibParagraphOrderScriptParser](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibParagraphOrderScriptParser.kt) / [LinovelibUnsupportedOrderNotifier](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibUnsupportedOrderNotifier.kt) / [LinovelibParagraphOrder](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibParagraphOrder.kt) | 校验并同步原站 `JIEQI_READER_RULES` 段落排序参数，还原正文顺序；脚本残缺不缓存、不兼容规则内存缓存 60 秒，提示按活跃 Toast 与 `(owner, chapter)` 去重 | 源内内存缓存、在途请求合并、本地 `linovelib/paragraph-order-rules.tsv`（最多 8 条已支持规则）与提示去重状态 |
| [LinovelibHttpClient](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHttpClient.kt) / [LinovelibHttpTransport](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHttpTransport.kt) | 网页、规则脚本和验证码图片请求编排、重试、可用性检查与三阶段可取消 `HttpURLConnection` 传输 | 一个数据源的 HTTP 会话 |
| [LinovelibSearchSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchSession.kt) | 处理站点搜索验证表单、搜索 Cookie 和同站跳转 | 一个数据源的搜索会话 |
| [LinovelibReaderSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibReaderSession.kt) | 处理章节阅读验证、`jieqiReaderVerified` 有效期、验证期间删除 Cookie 隔离、普通重定向中间跳验证 Cookie 续期/撤销传播，以及按 `Job.parent` 归属 `(requestOwner, chapterKey)` 的取消抑制与 `lifecycleGeneration` 卸载保护 | 一个数据源的阅读验证会话 |
| [LinovelibCaptchaAuto](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaAuto.kt) | 搜索与阅读共用的自动识别规则：单次尝试、严格校验、脱敏日志、自动提交被拒后的会话级停用 | 由各验证会话持有，不跨会话共享熔断状态 |
| [LinovelibCaptchaImage](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaImage.kt) / [LinovelibCaptchaRecognizer](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibCaptchaRecognizer.kt) | 原站验证码图片解码与纯 Kotlin 模板匹配 | 只依赖图片字节，不区分搜索或阅读来源 |
| [LinovelibSearchDialog](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchDialog.kt) | 串行展示搜索或阅读验证图片，通过三态结果（`Answered` / `RebuildForConfigChange` / `PassiveDismiss`）在配置变更重建时保留输入草稿与光标选区，并在卸载回调中清理归属跟踪状态 | 插件监听当前阅读器窗口，卸载时注销 |
| [LinovelibSearchProvider](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchProvider.kt) | 识别搜索输入，逐页输出列表摘要 | 单次搜索的分页状态 |
| [LinovelibBookDetails](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibBookDetails.kt) | 详情获取、解析与接纳 | 复用一个源的 MetadataStore |
| [LinovelibExplorePageProvider](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibExplorePageProvider.kt) | 三个栏目、展开页定义登记、创建页面实例 | 源内稳定页面定义，不持有页面会话 |
| [LinovelibLinkedExpandedPageDataSource](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRelatedSearch.kt) | 筛选、分页、加载更多和取消 | 页面持有筛选和当前翻页通知，每次 Flow 收集持有页码、URL 快照及去重集合 |
| [LinovelibHtmlParser](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibHtmlParser.kt) | HTML 转为 `Parsed*` 数据，包括原始关联链接 | 无跨调用可变状态 |
| [LinovelibMetadataStore](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibMetadataStore.kt) | 最近成功详情、本地日期与字数记录、关联目标、卷封面与搜索重定向 | 一个源实例共享的有界临时数据 |
| [LinovelibBookMapping](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibBookMapping.kt) | 摘要、详情、目录转换成 API 3 类型 | 无状态 |
| [LinovelibImageStore](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibStoredImage.kt) | 插图下载、校验和本地文件引用 | 既有图片下载与磁盘缓存 |
| [migration 包](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/migration) | TW 本地数据读取、合并、事务与重复保护 | 见 [迁入规则](tw-data-migration.md) |

调用由宿主入口或 Provider 发起：HTTP 获取网页，Parser 产出 `Parsed*` 数据，BookDetails 接纳有效详情，列表调用方按需复用本地日期与字数并映射为宿主卡片，详情失败直接返回空对象而不回退到列表摘要。Parser 不访问宿主导航或临时存储；HttpClient 不解释书籍和目录。图片下载使用独立链路，不并入 HTML 会话。

同一数据源内，相同图片 URL 的并发调用共享一次文件读取或下载。下载方负责验证图片和原子落盘，等待方复用已保存的文件。失败后允许再次加载，下载方取消时仍在等待的调用可以接管。磁盘缓存继续使用 URL 的 SHA-256 作为文件名。

每次处理章节插图时，按原文顺序去重并在单章批次内使用最多 4 个并发任务取图；多页章节会在继续拉取后续网页的同时，通过同一有界并发池预取前面已解析页面的插图。一个任务完成或处理单图失败后立即领取下一张，全部结束后按原文位置替换地址，重复引用的图片仍在各自位置显示。单图首轮尝试采用较短的连接/读取超时与总耗时预算（5s / 8s / 12s，末轮放宽为 8s / 12s / 30s，不含图床冷却等待），以尽快切断慢流连接并重试。并发上限只适用于本次调用，图片仍须遵守下述图床冷却。

在等响应头或读图片时取消，下载方会在 IO 线程调用 `disconnect()`，取章协程可以先退出。读取每段数据前都检查取消，取消后不重试，也不再领取下一张。已保存的有效文件可继续使用，未完成的图下次从头下载。

插图响应声明的长度超过 15 MiB 时，插件在读取正文前结束下载。读取过程中发现超限时也立即结束，这两种情况都跳过本次自动重试。发现重定向循环或超过跳转上限时同样结束本次下载。

每张图最多尝试 2 次。图片下载收到 HTTP 429 或 503 时，按实际响应域名共享 `Retry-After` 冷却。有效值可以是秒数或 HTTP 日期（HTTP 日期优先按响应 `Date` 头校准，减轻本机时钟偏移影响），明确给出 0 时不再额外等半秒。冷却时长上限为 1 小时（保护窗口）；若需要等待超过 30 秒，直接以 `LinovelibCooldownActiveException` 快速失败而不阻塞交互。429 缺少有效指令或域名解析失败时结束本次下载。其他允许重试的错误（包括没有有效指令的 503）只让本图等 500 毫秒，不影响同域名的其他图片。

新请求、重试和同协议重定向在发送前检查目标域名。已发出的请求正常结束。冷却保留最晚截止时间，最后一次失败也会登记有效的等待指令。取消一张图的下载不会清除其他请求应遵守的冷却。图片冷却与网页请求队列独立，章节仍需等图片处理结束后交付。

## 分页会话

已核对的 API 3 宿主调用契约（历史提交 `6ea57a9`）中，每个展开页 ViewModel 从 `exploreExpandedPageDataSourceMap` 取得并保留一个数据源实例。Provider 每次读取该属性时复制定义表，创建一份普通 Map。同一份 Map 内对象稳定，不同读取之间的页面和 Filter 独立。共享页面单例会让多个页面互相修改筛选、页码或翻页通知，因此共享的只能是页面定义。

- 固定文库、普通更多、排行及关联入口都使用这条创建路径。
- 每个文库页面创建自己的 `LinovelibWenkuFilters`。新开页面使用默认筛选，返回旧页面保留旧筛选。
- 每次收集先保存筛选 URL，页码和去重集合只在本次收集中使用。修改筛选后从第一页重收集。
- 有下一页时，`ExpandedPageDemand` 在发出本页最后一本新书前准备接收一次 `loadMore()`。取页期间收到的重复通知不会留给下一页。发布前检查取消状态，清理时核对通知对象的身份，避免旧任务清空新通知。联网、发送结果和等待通知都在锁外进行。
- 页面定义不按临时元数据的容量上限淘汰。已打开页面保留 URL 快照；新登记目标影响后续实例。

Map getter 的成本是 O(已登记定义数)，只创建轻量对象，不启动请求或协程。不能调用父类注册方法向 getter 返回的临时 Map 写入定义，否则下次读取就会丢失。页面定义支撑已登记导航入口，与可淘汰的元数据分开保存；动态定义仍只在内存中，进程死亡后的完整动态路由恢复不在当前能力内。

同一展开页实例只有一个当前订阅者。页面之间互相隔离，收集级状态用于切换筛选和取消交接。无直链的关联搜索用宿主的 `ExploreExpandedPageDataSource` 接口转发翻页通知。即使重新启用后搜索入口与原页面来自不同插件类加载器，也无需互相转换插件内部类型。

普通搜索没有 `loadMore()`。当下一页链接有效且未访问过时，`LastSearchCard` 在宿主首次读取本页末张书卡的 ID 时通知搜索协程继续取页。其余属性委托给原书卡，详情刷新仍然生效。等待时不占用搜索会话或 HTTP 队列。详见 [分页由谁触发](request-scheduling.md#分页由谁触发)。

上述历史宿主的展开页下拉刷新调用 `ExploreViewModel.refresh()`，只重新检查离线状态，没有调用结果重收集；筛选回调才调用 `ExpandedPageViewModel.loadBookResult()`。当前插件的分页重构没有扩展宿主刷新行为，不能以页面隔离或分页测试通过推定下拉刷新已修复。其他宿主发行版需按实际调用链和设备行为核对。

## HTTP 会话与离线状态

`LinovelibHttpClient` 提供普通页面、章节、关键词搜索和首页探活入口，底层采用可取消的三阶段 `HttpURLConnection` 传输：单次尝试总预算 12 秒，连接/发送请求体、等待响应头（上限 6 秒）与读取解压响应体分阶段受控；协程取消或超时立即在 IO 线程调用 `disconnect()`。普通页面在单次尝试内显式跟随同源安全重定向（最多 5 跳，拒绝降级、跨站、循环及空 `Location`），支持 `gzip` 解压并限制响应体上限（网页 2 MiB、验证码图片 256 KiB）。章节与搜索返回最终 URL 和 HTML。`LinovelibSearchProvider` 将所有非空输入（包括纯数字和网址）作为关键词搜索。只有原站响应的最终地址指向书籍详情时，才按详情页处理。列表页识别由 Parser 统一处理。

[RequestPolicy](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRequestPolicy.kt) 定义令牌容量、补充周期、重试条件和服务器等待时间的解析规则。[RequestCoordinator](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRequestCoordinator.kt) 按排队顺序串行放行，同一客户端的前后台网页请求共用最多 3 个令牌，每秒补 1 个。每次发送消耗 1 个令牌，重试也计入。补充令牌与服务器要求的等待同时进行，两项条件都满足后才发送请求。普通请求的 Cookie 合并、连接执行与写回都在该执行区间内，避免并发请求丢失或覆盖会话 Cookie。

协调器用 `CompletableDeferred` 通知下一位，只有队首检查令牌和冷却。等待者退出时按当前队列位置决定是否交接，规则见[放行顺序与失败处理](request-scheduling.md#放行顺序与失败处理)。网页请求和零间隔的搜索会话各自使用同一套排队实现。

搜索 GET 最多尝试 2 次，其他网页最多 3 次，验证码 POST 只发 1 次，都包含首次请求。域名解析失败直接结束。超时、连接中断和可重试的 HTTP 错误重新排队，不额外定时等待。详见[每个请求的尝试次数](request-scheduling.md#每个请求的尝试次数)。

网页请求收到 429 或 503 时，按 `Retry-After` 指定的秒数或 HTTP 日期设置冷却（HTTP 日期优先按响应 `Date` 头校准），使用单调时钟计时。单次保护冷却上限为 1 小时；交互等待上限为 30 秒，若响应或当前剩余冷却超过 30 秒，跳过可能阻塞的错误正文读取，不继续等待或重试，直接抛出 `LinovelibCooldownActiveException`（或带 `cooldownExceeded` 标记的 `LinovelibHttpStatusException`）快速失败。即使是最后一次尝试，冷却也适用于同一客户端后续的网页请求。指令缺失或无效时，429 直接失败，503 按普通 5xx 处理。错误响应的正文中途断开时，仍按已收到的状态码和等待指令处理，丢弃未收完的正文和本次 Cookie。

启动探活和推荐共享首页请求及解析结果。HTTP 层合并首页在途请求，至少有一个可展示的推荐栏目时才缓存结果，有效期为 5 分钟。显式离线重试跳过已有缓存，可以等待同 URL 的在途请求。

关键词搜索直接请求原站。若返回搜索验证表单，插件用同一个搜索会话请求图片，按 [验证码自动识别规则](search-captcha-auto.md) 调用共享的识别模块尝试本地识别，必要时在阅读器窗口等待用户输入。点击换图时重新请求原站图片。提交时保留原搜索地址和隐藏字段，每次提交发送一次 POST。返回列表或详情时直接继续处理，返回新表单时提示重试。请求失败不自动重放验证码。图片、提交和跳转都限定在原站。

同一数据源的搜索请求按页排队，避免并发弹出多份验证码。等待输入期间不持有普通 HTTP 请求的执行权。用户取消时结束本次搜索，保留已展示的书，不缓存部分结果。宿主取消协程时关闭弹窗并传播取消。

[LinovelibSearchWindow](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibSearchWindow.kt) 在主线程弱引用前台 Activity。切到后台后等恢复再弹窗，旋转屏幕或配置变更导致窗口重建时通过三态 `CaptchaDialogOutcome` 沿用原图并保留已输入的草稿文本与光标选区（不触发显式取消）。刚启用插件且尚未收到生命周期通知时，Android 10 及以上可查找有焦点的阅读器窗口，换图时复用该窗口。找不到窗口时提示用户切到桌面再回来。停用插件会结束等待、关闭弹窗，并通过 `onUnloadListener` 清理阅读验证取消归属与段落排序提示归属表。

官方阅读器 1.2.4 按书源 ID 分别缓存首页和详情入口。停用再启用后，旧实例对同 ID 且非自身的最新活跃实例委托全部 `WebBookDataSource` 入口（`offLine`、`isOffLineFlow`、`isOffLine`、`getBookInformation`、`getBookVolumes`、`getChapterContent`、`getCoverUriInVolume`、`searchProvider` 及 `explorePageProvider` 展开页映射），不再回退到旧实例的过期元数据或卷封面，并原样传播委托产生的异常与取消。点击作者或标签时，旧入口有链接就直接打开，缺少链接时交给当前实例登记；两边都没有链接时按关键词搜索，数字作者名也按文字处理。首次覆盖升级后建议重开阅读器。

验证页本身也可能下发 `jieqiSearchVerified_article`。只有提交后拿到可识别的结果页或书籍跳转，才在内存里复用这枚 Cookie。每次请求前检查原站给出的有效期。原站重新下发时更新期限，未指定期限的 Cookie 随本次插件会话结束而失效。换词和翻页本身不续期。站点撤销或要求重验时立即丢弃旧值，取图和提交只用本轮收到的 Cookie。临时 Cookie 与普通页面及章节分开。验证码、图片和验证凭据均不写入文件。

| 请求结果 | 当前操作 | 全源离线状态 |
| --- | --- | --- |
| 成功 HTTP 响应 | 返回内容，交给业务层识别 | 更新为在线 |
| 普通请求的 HTTP 错误或传输失败 | 满足条件且次数有余时重试，最终失败时抛出错误 | 保持之前状态 |
| 主动首页检查因长冷却（超过 30 秒）快速失败 | 返回此前状态，避免将限流误判为离线 | 保持之前状态 |
| 主动首页检查最终失败（非长冷却） | 返回不可用 | 更新为离线 |
| 协程取消 | 原样传播 | 不修改状态 |

状态在请求释放协调器之前发布，避免旧检查的外层回调覆盖较新的成功结果。普通单页失败不把整个源判为离线；在线也不保证页面可解析。宿主入口继续使用 API 3 已有回退和结果类型，`onLoad` 只启动当前加载检查，不增加后台轮询。

## 解析、元数据与映射

Parser 返回原始作者、作者 URL、标签和出版社链接，不生成作者展示标签，也不隐式写缓存。相同输入的解析不应因先前请求或页面展示而改变；显示限额和元数据写入由调用方决定，不能放进 Parser。正文选择器、段落还原、日期解析和目录算法保持独立。

解析图片时跳过空地址和 `data:` 占位图。正文相对地址按章节最终地址解析，列表缺图时沿用书号推导的封面，卷封面缺失时留空。

列表页由 `parseListPage(html)` 一次解析同一份 DOM，返回 `ParsedListPage?`，包含完整书目摘要、末页和下一页链接。下一页取 `#pagelink a.next` 的实际地址，`href="#"` 或没有该链接表示结束。按书籍 ID 保留第一条有效摘要，顺序与网页一致；没有有效书目时，只有明确为空的列表才返回空书目，验证页、未知页面和损坏书目候选返回 `null`。书目、空列表及末页共用这一识别入口，避免调用方分别判断而将验证页误报成空结果。

搜索按网页顺序追加各页摘要，保留跨页重复条目。验证通过时解析出的列表直接用于展示。完整的空列表返回 Empty。请求失败、空响应或页面无法识别时，若尚无书目则发出 Error 和 End，已有书目时只发出 End 并给用户弹出轻量失败提示，避免阅读器隐藏列表。失败的搜索不写入结果缓存，协程取消直接传播。

搜索以响应的最终 URL 为基准解析相对分页链接，并在本次收集中记录请求地址和最终地址。遇到无效、跨站或已访问的下一页链接时直接结束，不等待末张书卡，也不缓存已取到的部分结果。已有书目时发出 End 并弹出轻量失败提示，让官方 API 3 宿主继续显示已找到的书。无书目时报告分页错误。

同一数据源实例按去除首尾空白后的搜索 URL 缓存完整关键词列表，最多保留 8 条，写入后有效 30 秒。只有成功拉到末页的列表会写入缓存，合法空列表也可缓存。网页仍标有未加载的页码时，即使缺少下一页链接也不写入缓存。缓存保留网页摘要和顺序，每次命中重新构造宿主卡片对象。原站重定向返回的书籍详情不写入列表缓存。

展开页仍使用第一页的末页信息；分页 URL、筛选、跨页去重和加载更多属于页面会话，空的中间页可继续向后扫描。

API 3 宿主把空的栏目行列表视为仍在加载。请求异常、推荐或排行没有可展示的栏目、文库页面无法识别时，三个栏目统一显示“加载失败，请下拉刷新”，不显示展开箭头。原站明确返回空书单时，文库照常显示可展开的“全部轻小说”。失败提示不写入缓存，协程取消继续传给调用方。

文库预览和默认展开首屏共用一份完整的解析结果。并发加载时由首个调用请求并解析，发起方取消后仍在等待的调用可接管。解析结果保留 5 分钟，预览在展示时截取前 12 本。排行首页的榜单也缓存 5 分钟。同一探索栏目上的下拉刷新（连续重复收集当前栏目）会跳过 5 分钟栏目缓存重新请求并更新缓存，同时保留至少 80 毫秒的空列表窗口（低于官方宿主 140 毫秒全屏加载阈值），在常规帧调度下为 API 3 `ExplorePage` 的 `PullToRefreshBox` 留出空帧观测窗口，大幅降低快速失败时同帧吞空态导致 `isRefreshing` 卡住的概率。其他展开页按 URL 保留最多 8 个解析结果，有效 30 秒。合法空书单可缓存，未识别页面和请求异常会在下次加载时重新请求。

详情、目录和正文的加载失败均由宿主入口处理，返回保留对应 ID 的空对象。搜索和展开页沿用 `SearchResult.Error`、`Empty`、`End`。历史官方宿主 `6ea57a9` 的 `ExpandedPageViewModel` 只处理书籍结果，忽略这些状态事件。2026-10-28 核对的官方 `1.2.4 / 10204004` 也保留这一处理方式，并直接用书目为空作为进度条显示条件，因此有效空结果结束后仍会显示加载条。当前重构沿用这些接口边界，保留该宿主展示行为；其他宿主版本的展示能力需单独核对。

探索解析保留 HTML 中全部有效行与书籍，按原顺序过滤无效项并在每行内按书籍 ID 去重。ExplorePageProvider 沿用宿主默认布局，按推荐、排行、文库注册三个栏目：推荐只选勇者新推、新书抢鲜、人气完本三组，保留各组完整书目和来源顺序；排行保留全部有效行及完整书目，不重排榜单；文库展示一行，最多 12 本预览。独立完结栏目已取消，推荐的人气完本和排行的完本榜继续保留。同源 `/topfull/` 完本榜与展开列表在条目缺少显式状态标记时默认按完结解析，已有显式“连载中”等标记仍优先保留。只为实际返回给宿主的展示行登记展开页，未展示的行不登记展开页。

文库展开页依次显示地区、出版社、主题1、主题2、主题3、排序、动画、字数和状态。地区只提供“不限”、日本轻小说、华文轻小说、Web 轻小说、韩国轻小说，保留站点原有编码 `0 / 1 / 2 / 3 / 5`，不提供轻改漫画选项。出版社使用站点真实 `sortid` 编码，提供 13 项及“不限”。切换出版社不改变地区。

“主题1”“主题2”“主题3”共用 URL 中的一个主题参数。三个菜单按原站顺序各取 20 项（含“不限”共 21 项），沿用详情页标签直链使用的同一份编码表。应用具体主题时，插件先将其余两组已选的主题清为“不限”，再由宿主刷新列表。清除旧值也会触发宿主回调，各次回调读取的都是新主题。应用“不限”只影响当前组。其他筛选条件和第一页重载、后续分页逻辑不变。

官方 `1.2.4` 的筛选按钮缓存了显示文字和勾选状态。仅修改其余组的 `Filter.value`，书单会刷新，但旧按钮不会立即更新。每个 `WenkuThemeChoice` 用宿主 API 中独立的 `MutableBookshelf.name` 在内存中记录当前选项，让宿主在读取标题时观察选项变化并重新绘制。该对象只用于界面通知，不接入书架仓库，不保存到数据库。取消弹窗时宿主不回写 `Filter.value`，相关显示限制见 [README](../README.md#已知限制)。

MetadataStore 按书籍 ID 保存最近成功的完整详情、本地日期与字数查询结果、活跃列表卡片、卷封面及一次性搜索重定向，按展示文本保存关联目标。每个索引最多保留 256 项，按最近写入顺序淘汰，重写旧键会更新顺序，不设 TTL。操作使用短同步方法，不在锁内执行 I/O，不持久化索引。丢失或淘汰后仍能走正常请求路径。

| 调用路径 | 元数据行为 |
| --- | --- |
| 普通详情、搜索重定向带回的详情 | 标题非空时记录完整详情和有效关联目标，并刷新关联的活跃列表卡片 |
| 探索三个栏目 | 推荐选择三组、排行保留全量、文库截取预览后直接构造宿主展示书卡，不写入详情回退摘要 |
| 搜索列表、展开分页 | 按网页解析结果直接构造宿主书卡并按需补全本地日期与字数；不写入详情回退摘要 |
| 普通详情失败或解析无效 | `getBookInformation` 直接返回 `BookInformation.empty(id)`，不回退到列表摘要或内存中的旧详情，也不额外查本地存储，避免不完整或过期数据污染宿主 6 小时缓存与本地库；已有本地资料继续由宿主保留 |
| 关联索引缺失 | 已登记定义保留原 URL；首次登记且无已知动态目标时，先查 60 项静态主题直链，仍未命中再回退到关键词搜索 |

`LinovelibBookDetails.fetch(id)` 获取详情 HTML 并调用 `acceptHtml(id, html)` 解析。普通关键词搜索和展开书单以 `MultipleBook` 返回当前网页的摘要，宿主可直接显示列表。打开书籍后，宿主通过 `getBookInformation` 获取完整详情。

列表优先保留网页字数，用本次打开过的详情补全日期和缺失的字数。没有内存详情时，插件按展示顺序逐本调用宿主的 `LocalBookDataSourceApi.getBookInformation`，只取上次保存的日期和字数，不额外访问原站。查不到也会暂存该结果，读取异常时保留网页摘要并允许下次重试。打开详情取得新数据后，清除该书的本地查询记录并刷新已有卡片。

详情请求失败或返回无法解析的页面时，不再回退到列表摘要或内存旧详情，而是直接返回 `BookInformation.empty(id)`，从而避免宿主把残缺信息或旧数据写回本地数据库及 6 小时内存缓存；网络恢复后再次打开即可重新请求并缓存完整详情，取消操作仍向上传递。

关键词搜索重定向到本站详情时，复用响应中已有的详情 HTML。成功解析的详情按书籍 ID 暂存 30 秒，最多 8 条，供同一本书的下一次详情调用取用一次。取用时已有更新的详情则重新请求。关联书单回退到关键词搜索时按宿主通知翻页，按书籍 ID 去重。仅含重复项或为空的中间页直接继续，不改动普通搜索共用的完整缓存。若重定向的详情无法解析，普通搜索发出 `SingleBook` 让宿主直达书籍，关联书单无结果时报告错误，已有结果时保留列表。

WebDataSource 让搜索、书单和详情共用同一个 MetadataStore，搜索与详情还共用同一个 BookDetails。测试可以分别提供普通网页和搜索响应，通过同一个书源验证搜索、打开详情和列表刷新。生产使用数据源自己的 HTTP 会话。

新的有效详情缺少某链接时，不抹掉先前已知目标，避免一次不完整页面破坏已知关联。API 3 的标签回调只传展示文本，同名标签采用最近有效解析到的关联；不能声称能精确区分同名标签的来源书籍。

`LinovelibBookMapping.kt` 是摘要、详情和目录到宿主数据的统一转换入口：

- 搜索与列表卡片摘要均生成 `作者：姓名` 标签，过滤空标签并去重。
- 更新日期使用当天零点，缺失时保留默认日期 `0001-01-01`。未知字数保留 `0`。日期格式和字数单位由宿主决定。
- 当前出版社只写入 `publishingHouse` 字段，关联 URL 保存在元数据中，没有加入可点击的 `tags`。官方 `1.2.3c` 的 `DetailScreen` 对原生出版社使用空点击回调；2026-10-18 模拟器确认点击不跳转，本轮保持现状，见 [README 已知限制](../README.md#已知限制)。

宿主 Cache 与 MetadataStore 各自独立：前者配置为每类 256 项、6 小时，后者按每个索引最多 256 项、最近写入顺序淘汰。后续详情、关联目标或本地查询写入仍可按最近写入顺序淘汰旧记录，不保证单条元数据长期保留。配置入口是 [LinovelibDataSourceConfiguration](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibDataSourceConfiguration.kt)，不能把两个存储的时效语义混为一谈。

## 迁入会话

迁入只处理本地数据，不参与网站请求和正文解析。API 3 没有公开满足本次完整迁入要求的事务接口，因此宿主私有存储访问收口在 Adapter 中；只能在实际宿主与存储契约通过检查时启用写入，识别失败时停用迁入并保留正常阅读。

| 层 | 唯一职责 | 不应承担的职责 |
| --- | --- | --- |
| [LinovelibMigrationController](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/migration/LinovelibMigrationController.kt) | Android 生命周期、Activity / Dialog 绑定、同步渲染 Session 输出 | 决定合并结果或断言事务结果 |
| [LinovelibMigrationSession](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/migration/LinovelibMigrationSession.kt) | 冷启动资格、一个在途尝试、30 秒准入等待、结果与迟到回调 | 持有 Activity、Dialog、快照或数据库 |
| [Api3StartupGate](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/migration/Api3StartupGate.kt) | 核对普通冷启动、初始化和冲突任务条件 | 暂停或取消宿主任务 |
| [Api3HostAdapter](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/migration/Api3HostAdapter.kt) | 宿主识别、输入重查、共享连接上的原子写入、提交事实核对 | 依赖 UI 是否成功显示来推断数据库结果 |
| Codec / Normalizer / Planner / Receipt | 快照归属与读取、数据归一、合并计划、凭据分类 | 控制生命周期或自行提交数据库 |

`MigrationHost` 只暴露 `inspectOnLoad` 与 `executeAttempt`。Session 接收已完成、无工作、确认未提交或需要重启的权威结果，不自行补查凭据。30 秒期限只限制启动准入等待，不是事务超时。`MigrationRuntime` 收口单一工作线程、主线程投递和单调时钟；测试可以控制调度，无需通用工作流框架。

准入绑定 Activity、弹窗身份与尝试 ID；只有 resumed 页面中确实显示的本次进度弹窗授予准入。检查前后核对同一份绑定，并验证同一个实际页面的 StartupGate，防止旧页面、旧弹窗或旧尝试借用新绑定。初始 Gate 证据在插件早期构造时捕获，不能在重试或页面重建时重新采样，否则可能把宿主已取消但尚未停止的任务误判为安全。

前后台切换撤销页面准入；前台渲染失败还会撤销本次冷启动资格。在途事务都要自然结算，页面重建不创建新会话、不自动启动第二次尝试。手动重试只接受已确认未开始写入或正常回滚、原因可恢复且冷启动会话仍有效的结果，每次重新准备输入；在途工作不能仅凭 UI 错误、卸载或结果不明判为“未提交”。这一边界用于防止重复累加阅读统计。

完整业务数据、选中源和完成凭据必须由 Adapter 在同一事务内写入；不能先写数据再异步补凭据。事务结果不明时，需要权威存储证据或重启，不能凭页面状态、一次未读到凭据或合并计划推断失败后重放。快照选择、坏数据保护、合并与三态凭据的完整规则只维护在 [TW 数据迁入](tw-data-migration.md)。

当前准入不观察同一 Activity 实例的新 Intent，也不保证对后来窗口的输入独占；外部安装入口尚无额外监听或拦截。此缺口不能通过已有生命周期测试推定已解决，具体实测范围和后续验收要求见 [已知验证边界](development.md#已知验证边界)。

## 正文与兼容边界

正文分页由 [取章循环](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibChapterLoader.kt) 编排。`LinovelibWebDataSource.getChapterContent` 在进入网络请求前会先校验 `bookId` 与去除前缀后的原站章号：任一为空白时先执行 `ensureActive()` 再直接返回保留对应 ID 的空章节，避免发出无效 404 请求或误记 `CHAPTER_ERROR`。前后章和同章分页都以响应最终地址为基准，保留查询串、去掉锚点。只跟随同源、同书、同章的下一页。请求地址和跳转后的地址都参加去重。若最终路径与请求的书号或章号不符，本次取章失败。交给宿主的前后章编号排除本章自身。

原站有时会在 HTTP 200 正文中明确提示加载失败。解析器在还原段落顺序前，从后往前找最后一个有内容的 `<p>`，跳过空段、空格、`&nbsp;` 和只含换行的段落。含插图的段落也算有内容。只有末段以原站简体或繁体失败提示结尾时才触发补取。

非空白 `<p>` 超过 1 段时，取章循环通过 [LinovelibParagraphOrderRuleStore](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibParagraphOrderRules.kt) 解析页面声明的排序规则。优先命中内置脚本（`/themes/zhmb/js/0k7t7iag.js`）与内存／磁盘缓存（`linovelib/paragraph-order-rules.tsv`，仅持久化已支持的规则，最多 8 条），未命中时通过 `httpClient.loadScript` 合并拉取同源脚本并严格校验结构。脚本不完整（截断、缺少闭合结构等）时不写入缓存，允许下次重新拉取；明确不兼容的规则仅在内存中负缓存 60 秒（不落盘）。规则不兼容、不完整或缺失时停止取章，避免交付乱序正文。0 或 1 段的插图页不受影响。

同一数据源实例内，`LinovelibUnsupportedOrderNotifier` 对“无法正确解析正文，请检查插件是否有更新”提示采用两层去重：当前 Toast 仍在显示期间全局去重，同时按 `(requestOwner, chapterKey)` 记录同一任务与章节的重复失败（关联任务结束时自动清理）；Toast 隐藏且换任务或重新打开章节后可再次提示。为兼容低版本宿主注解扫描，API 30+ 的 `Toast.Callback` 隔离在宿主扫描前缀之外的 [LinovelibApi30ToastCompat](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/compat/linovelib/LinovelibApi30ToastCompat.kt)（`io.nightfish.lightnovelreader.compat.linovelib`），API 24–29 回退使用 4 秒计时窗口释放活跃状态。

只有原站在正文末段明确提示加载失败时，插件才会补取当前页，每章最多一次。残缺正文不参与拼接。补取仍失败、补取时跳回已读页或同章再遇到明确提示时，整章按失败处理。完成格式化和图片本地化后再构建宿主正文组件。

取页被取消或因临时网络错误中断时，按书号和去掉 `linovelib-v3:` 前缀的原站章号保存已校验的页面、访问过的地址、待取地址和补取状态。网页正常取齐后若在处理插图时取消或遭遇临时图片下载失败，只保留合并后的正文和原始图片地址（已落盘图片由磁盘缓存复用）。进度使用 [LinovelibRecentPages](../plugin/src/main/kotlin/io/nightfish/lightnovelreader/plugin/linovelib/source/LinovelibRecentPages.kt) 在内存中保存，取出即移除。取消仍传回宿主，插件不会把中断进度交给宿主缓存或写入书库。详见[续取规则](request-scheduling.md#章节中断后继续加载)。

单章目前最多取 100 个原站网页。到达上限时即使仍有同章新页，现有实现也会合并并返回已取内容。宿主可能缓存残章，后续保护设计见[章节触顶处理方案](request-scheduling.md#章节触顶处理方案)。

公开的 `LinovelibPlugin` 注入构造、`LinovelibWebDataSource(Context)` 构造和官方快照格式保持兼容。包名、源 ID、书籍与卷 ID、`linovelib-v3:` 章节编号及 `linovelib/chapter-images` 目录保持既有规则；这些标识关联插件发现和已有用户数据，内部重构不能顺带改名。

官方 API 3 会混淆导航参数类型，直接实现 Maven API 的 `progressBookTagClick(String, NavController)` 无法覆盖发行包回调。`LinovelibHostDataSource` 以宿主实际接口创建动态代理，标签调用转交同一 `LinovelibWebDataSource` 的关联页逻辑，其余方法委托原实例并解包反射异常；数据源不再使用 `@WebDataSource` 自动注册，避免绕过代理。

导航保留 API 3 的 Route 反射适配，并从真实回调的第二参数类型中唯一匹配 `static void(Controller, Object)`，这是官方内置 Wenku8 标签入口实际使用的导航方法。`1.2.2a`、`1.2.3`、`1.2.3c` 发行包均已核对该描述符；不依赖混淆后的类名或方法名，也不猜测其他签名。[构建配置](../plugin/build.gradle.kts) 在编译类阶段（`verifyDebugHostClassAbi` / `verifyReleaseHostClassAbi`）和打包 DEX 阶段（`verifyDebugHostAbi` / `verifyReleaseHostAbi`）检查已知不兼容的宿主 API，并禁止宿主注解扫描前缀（`io.nightfish.lightnovelreader.plugin.linovelib`）下的类直接引用或继承高版本平台类（如 API 30+ `Toast.Callback`），同时验证兼容助手已被打入最终 DEX。编译和插件自身的 ABI 检查不替代实际宿主设备验收，新增依赖尤其要检查最终 DEX 与实际宿主运行结果。

宿主刷新与结果展示的历史调用边界见本文的 [分页会话](#分页会话) 和 [解析、元数据与映射](#解析元数据与映射)。主题弹窗与出版社入口的已知问题及作者／标签导航验证范围见 [README 已知限制](../README.md#已知限制)。已验证和未覆盖的范围统一见 [开发与验证](development.md#最近验收基线)。

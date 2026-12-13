# 代码原理与架构文档（ARCHITECTURE）

> **维护约定**：本文件记录项目的整体架构、核心算法与通信协议。**后续每次修改程序功能、通信协议或模块结构时，必须同步更新本文件**，确保文档与代码始终一致。

---

## 一、整体架构设计

本项目采用 **桌面控制端（JavaFX） + 浏览器执行端（Chrome/Edge Manifest V3 扩展）** 分离架构，通过本机回环地址 `ws://127.0.0.1:<port>` 上经过配对认证的 WebSocket 长连接实现双向联动。

```mermaid
flowchart LR
    subgraph Browser["浏览器 (Chrome / Edge)"]
        TopFrame["content.js (Top Frame)<br/>目录 / 下一集 / 弹窗 / 点选 / DOM摘要"]
        SubFrame["content.js (跨域 iframe)<br/>视频状态 / 弹窗检测"]
        BG["background.js (Service Worker)<br/>多Frame状态聚合 & WebSocket 客户端"]
        Popup["popup.html / popup.js<br/>绑定标签页 & 端口设置"]
        TopFrame --> BG
        SubFrame --> BG
        Popup <--> BG
    end

    subgraph Desktop["Java 桌面软件 (Java 21 + JavaFX 21)"]
        WS["BridgeWebSocketServer<br/>127.0.0.1:18765"]
        Monitor["PlaybackMonitorService<br/>播放健康度状态机 & 联动调度"]
        Alert["AlertService<br/>音频合成提示音"]
        AI["AiSelectorService<br/>OpenAI 兼容 API 兜底"]
        Store["ConfigStore<br/>config.json & rules.json"]
        UI["MainView (JavaFX)<br/>监控面板 / 站点规则 / 设置"]

        WS <--> Monitor
        Monitor --> Alert
        Monitor <--> AI
        Monitor <--> Store
        Monitor <--> UI
    end

    BG <-->|"WebSocket JSON 信封"| WS
    AI -.->|"仅兜底时按需请求"| LLM["外部/本地 OpenAI 兼容 LLM API"]
```

### 为什么采用“Java 桌面软件 + 浏览器扩展”架构？
1. **免重复登录与低风控**：直接运行在用户日常登录好的浏览器中，不注入 `navigator.webdriver` 自动化标记。
2. **穿透跨域 `iframe` 与 Shadow DOM**：扩展配置了 `"all_frames": true`，可同时注入外层课程页面和嵌套的跨域视频播放器 `iframe`，由 `background.js` 聚合为完整状态。
3. **复杂逻辑与持久化留在 Java**：状态机、防抖切集、本地声音提醒、站点规则 JSON 存储、AI API 密钥管理与 HTTP 调用全部由 Java 桌面端统一管理，浏览器插件保持轻量。

---

## 二、模块与核心文件职责

### 1. Java 桌面端（`desktop-app/src/main/java/com/coursehelper/`）

| 文件 | 职责说明 |
| :--- | :--- |
| `Launcher.java` | 独立 `main` 入口，不继承 `Application`，避免直接启动时触发 JavaFX 模块路径限制。 |
| `MainApp.java` | 初始化 `ConfigStore`、`AlertService`、`AiSelectorService`、`PlaybackMonitorService` 与 `MainView`，管理窗口生命周期并随窗口启动/关闭 WebSocket 服务。 |
| `model/AppConfig.java` | 全局配置模型（WebSocket 端口、自动切集开关、卡顿阈值、提示音开关、AI API 配置）。 |
| `model/SiteRule.java` | 单域名选择器规则模型（`videoSelector`、`videoEntrySelector`、`catalogItemSelector`、`activeItemSelector`、`nextButtonSelector`、`quizModalSelector`、来源与更新时间）。 |
| `model/PlaybackStatus.java` | 浏览器上报的实时状态快照及桌面端计算出的健康度状态 `healthState`。 |
| `model/WsMessage.java` | WebSocket 统一 JSON 消息信封 `{ type, payload, requestId }`。 |
| `config/ConfigStore.java` | 管理 `~/.video-course-assistant/` 下的 `config.json`、`rules.json` 和 `pairing.key`，独立读取配置与规则，在保存 AI 结果时保留手动选择器。 |
| `server/BridgeWebSocketServer.java` | 基于 `Java-WebSocket` 的本地服务端，绑定 `127.0.0.1`，校验扩展来源、执行双向配对认证并发送指令。 |
| `service/PlaybackMonitorService.java` | 核心状态机与业务中枢：评估播放是否正常、检测卡顿与播完、处理答题弹窗阻塞与恢复、防抖下发切集指令、处理点选录制保存与 AI 兜底调度。 |
| `service/AiSelectorService.java` | 使用 JDK 21 内置 `java.net.http.HttpClient` 调用 OpenAI 兼容 `/chat/completions` 接口，根据精简 DOM 摘要推断 CSS 选择器并解析为 `SiteRule`。 |
| `service/AlertService.java` | 使用 `javax.sound.sampled` 在后台线程合成正弦波双音提示音（异常时回退 `Toolkit.beep()`），不阻塞 JavaFX UI 线程。 |
| `ui/MainView.java` | JavaFX 主界面，包含「实时监控」「站点规则」「AI API 与设置」三个标签页以及顶部联动状态栏和答题弹窗醒目横幅。 |

### 2. 浏览器扩展端（`browser-extension/`）

| 文件 | 职责说明 |
| :--- | :--- |
| `manifest.json` | Manifest V3 清单，要求 Chromium 120 或更新版本，声明 `storage`、`tabs`、`alarms`、`webNavigation` 权限，并以 `all_frames: true` 注入 `content.js`。 |
| `background.js` | Service Worker：维护到 `ws://127.0.0.1:<port>` 的自动重连连接与 `chrome.alarms` 保活；维护标签页锁定逻辑；聚合 `top frame` 与子 `iframe` 的状态上报；转发桌面端指令。 |
| `content.js` | 注入每个页面与 `iframe`：查找 `<video>`（含开放 Shadow DOM）、执行目录与下一集识别、监听答题弹窗（`MutationObserver` + 定时轮询）、执行切集与恢复播放、提供可视化“点选录制”覆盖层及精简 DOM 摘要采集。 |
| `popup.html` / `popup.js` | 展示配对和连接状态、绑定或解绑当前标签页、设置配对密钥及 WebSocket 端口。 |

---

## 三、WebSocket 通信协议

消息使用 UTF-8 JSON，信封包含 `type`、`payload` 和可选的 `requestId`。切集指令与回执使用同一个 `requestId`。

桌面端首次启动生成 256 位随机配对密钥，保存在 `~/.video-course-assistant/pairing.key`。在「AI API 与设置」中复制密钥，在扩展弹窗中粘贴并保存。扩展将密钥存入本地扩展存储。

桌面端仅接受 Chromium 扩展来源的 WebSocket 握手，连接后发送包含随机服务端 nonce 的 `AUTH_CHALLENGE`。扩展生成客户端 nonce，通过 `AUTH_RESPONSE` 返回客户端 nonce 和 `extension:<服务端 nonce>:<客户端 nonce>` 的 HMAC-SHA256 证明。桌面端验证后通过 `AUTH_OK` 返回以 `desktop:` 为前缀计算的证明。扩展验证对端后显示已连接。密钥保存在本地，握手只传输 nonce 和证明。业务消息与规则同步仅对已认证连接开放。

### 1. 浏览器扩展 -> Java 桌面端

| `type` | 触发时机 | `payload` 核心字段 |
| :--- | :--- | :--- |
| `STATUS_REPORT` | 帧上报或移除时汇总 | `tabId`、顶层 `documentId`、`url`、`host`、`title`、`videoFrameId`、`videoDocumentId`、`videoUrl`、`videoId`、播放状态、答题状态和目录位置。只有手动绑定的同源课程页可附带 `quizBindingId`、`quizDocumentId` 和 `quizQuestion`。 |
| `QUIZ_BINDING_CLEARED` | 手动答题授权被撤销或替换 | 使桌面端清除该连接的待答题目 |
| `PICK_RESULT` | 用户完成网页元素点选 | `host`, `targetType` (`video`/`catalog`/`nextButton`/`quizModal`), `selector` |
| `DOM_SNAPSHOT_FOR_AI` | 响应桌面端 AI 识别请求 | `host`, `url`, `domSummary`（<= 6000 字符精简结构） |
| `ACTION_RESULT` | 执行切集或恢复播放后回执 | `action`、`ok`、`message`，切集失败时附带 `retryable` |

### 2. Java 桌面端 -> 浏览器扩展

| `type` | 作用 | `payload` 核心字段 |
| :--- | :--- | :--- |
| `SYNC_RULES` | 配对成功或规则变更时同步全量规则 | `rules` |
| `SWITCH_NEXT` | 在指定课程页尝试切集 | `tabId`、顶层 `documentId` 和 `url`、`automatic`、视频身份及目录位置 |
| `RESUME_VIDEO` | 向选定视频发送恢复指令 | 有监控快照时附带 `tabId`、`videoFrameId`、`videoDocumentId` |
| `PAGE_FLOW` | 点选、执行或停止网页流程 | 桌面端单播到最近上报的已配对连接，携带标签、文档、URL、会话绑定 ID 和操作。扩展用 `FLOW_STEP` 单播每个点击或滚动，点选复用 `START_PICK`、`PICK_RESULT`，运行结果通过 `ACTION_RESULT` 返回。 |
| `LOCATE_AND_PLAY` | 打开视频入口或上下滚动查找视频并尝试播放 | 有监控快照时附带 `tabId`、`documentId`、`videoFrameId`、`videoDocumentId`。桌面端手动操作附带 `userInitiated`。 |
| `START_PICK` | 在顶层页开启元素点选 | `targetType`，有监控快照时附带标签页及文档标识 |
| `REQUEST_DOM_SNAPSHOT` | 请求顶层页采集 DOM 摘要 | 有监控快照时附带标签页及文档标识 |
| `ANSWER_QUIZ` | 在原答题弹窗勾选并点击提交 | `tabId`、顶层 `documentId` 和 `url`、`quizBindingId`、`quizDocumentId`、`quizId`、`choices`（从 1 开始的选项编号） |

规则同步可以广播。自动操作只向状态来源的已认证连接发送。切集指令必须指定实际标签页和文档。

---

## 四、核心原理详解

### 1. 跨域 `iframe` 与 Shadow DOM 状态聚合
许多企业/高校培训平台的目录列表位于顶层页面（Top Frame），而 `<video>` 播放器嵌套在第三方跨域 `iframe` 中：
* `content.js` 以 `all_frames: true` 同时注入顶层和子 `iframe`。
* 子帧也上报视频或弹窗消失后的空状态。Service Worker 以 `tabId`、`frameId` 和 `documentId` 区分各帧，顶层提供页面和目录信息，选定的视频帧提供播放进度。任一有效帧检测到答题弹窗即阻止切集。
* 页面离开、导航提交和标签页关闭会清理相应状态。超过 8 秒未更新的帧会在汇总时过期。执行切集前还会用 `webNavigation.getAllFrames` 核实存活文档，并向可通信的子帧查询最新答题状态。
* 自动监控保留仍有视频的当前标签页，手动绑定优先。
* 视频查找器 `queryAllVideos()` 会递归遍历开放的 `el.shadowRoot`，并按“正在播放 > 时长大于 5 秒 > 可视面积最大”打分选出主视频。

### 2. 三层元素定位策略（优先 0 AI）
对于目录列表、下一集按钮和答题弹窗，`content.js` 按以下优先级定位：
1. **已保存的站点规则（`SiteRule`）**：按当前页面顶层域名匹配，命中即直接使用。
2. **内置启发式规则**：
   * 下一集按钮：匹配可见按钮/链接的文本、`title`、`aria-label`（正则匹配 `下一节/下一集/下一个/下一课/Next`）。
   * 目录列表：扫描含 `catalog` / `chapter` / `playlist` / `course-list` / `lesson` 等语义类名的列表容器，并寻找含 `active` / `current` / `playing` / `selected` 类名或 `aria-current="true"` 的当前播放项。
   * 答题弹窗：扫描可见浮层（`position: fixed/absolute` 或 `z-index >= 10`），匹配答题关键词且包含单选/多选/提交控件的弹窗。
3. **人工点选录制 / AI API 兜底**：
   * **点选录制**：用户点选页面元素时，`generateSelector()` 会过滤掉动态状态类名（如 `active`、`hover`）；若点选目标是目录项（`catalog`），会自动向上寻找 `li` 或同类兄弟节点并生成能匹配整组目录项的通用选择器（例如 `.chapter-list > li.item`），而不是单个元素的精确路径。
   * **AI API 兜底**：仅在用户主动触发时，`collectCompactDomSummary()` 提取页面中视频、候选按钮、列表容器与可见弹窗的精简标签摘要（跳过脚本、样式和敏感表单内容，限制 6000 字符内），由 Java 端 `AiSelectorService` 请求一次 LLM 返回 JSON 选择器并写入 `rules.json`，之后完全回退到第 1 层本地规则运行。

### 3. 播放健康度状态机与防抖切集
`PlaybackMonitorService.handleStatusReport()` 每次收到状态上报后按以下优先级判定 `healthState`：
1. **`QUIZ_BLOCKED`（最高优先级）**：若 `quizDetected == true`，立即阻断自动切集，触发桌面横幅和提示音；当弹窗消失（`quizDetected` 从 `true` 变为 `false`）时，自动清除横幅并尝试恢复播放。
2. **`NO_VIDEO`**：当前页面未检测到 `<video>`。
3. **`ENDED`**：以播放器的 `video.ended` 为准。自动切集绑定来源连接、标签页、顶层文档和视频身份，扩展执行前确认目标仍有效、视频确实播完且没有答题弹窗。可重试失败至少间隔 6 秒再次尝试，10 秒收不到回执时可由后续状态触发重试。同一个视频最多尝试三次，重试沿用同一请求 ID。内容脚本缓存已点击请求的回执，避免回执丢失后重复点击。成功回执表示已点击控件。
4. **`PAUSED`**：`paused == true`，若用户开启了“意外暂停自动恢复”则发送 `RESUME_VIDEO`。
5. **`STALLED` vs `PLAYING`**：处于播放态时比较 `currentTime` 与 `lastObservedTime`；若推进幅度 `> 0.15s` 则刷新推进时间戳判定为 `PLAYING`；若连续超过 `stallTimeoutSeconds`（默认 12 秒）未推进则判定为 `STALLED` 并触发卡顿提示音（20 秒冷却防刷屏）。

### 4. 底端/懒加载视频的上下滚动查找与自动点击播放
当新页面开启或切集后出现 `NO_VIDEO`（视频在页面底端或尚未懒加载）或 `PAUSED`（`currentTime < 1.5s` 且未自动开播）时，若开启了 `autoLocateAndPlay`（默认开启），桌面端对同一页面文档自动下发一次 `LOCATE_AND_PLAY`（也可在界面手动点击「查找并播放视频」）：
* **情况 A（当前帧已找到 `<video>`）**：调用 `scrollIntoView({ behavior: 'smooth', block: 'center' })` 将视频滚动至屏幕中央，依次尝试：① 点击播放器容器内常见的大播放按钮（如 `.vjs-big-play-button`、`.plyr__control--overlaid`、含 `play-btn` / `播放` 语义的按钮）；② 直接调用 `video.play()`；③ 若触发浏览器有声自动播放策略拦截，先点击视频本体，仍暂停则自动静音（`video.muted = true`）后兜底起播并上报日志。
* **情况 B（Top Frame 暂未找到 `<video>`）**：以视口高度 75% 为步长分段向下滚动到底部、再向上回扫（单向最多 25 步防止无限滚动死循环），每步停顿 350ms 等待懒加载组件挂载，一旦发现 `<video>` 立即停止滚动并执行起播。
* **情况 C（视频在底端跨域 `iframe` 内）**：已知视频文档时直接单播。需要查找时，顶层滚动到选中的 `iframe`，向该窗口发出带随机标识的文档查询，并只接受该窗口的应答。Service Worker 核对返回的文档仍是顶层的活动直接子帧，然后只向该文档发送 `LOCATE_AND_PLAY`。同 URL 的其他帧也各有独立文档标识。
* **视频藏在页签或按钮后**：页面没有可见视频时优先查找点选保存的 `videoEntrySelector`。手动触发查找或在已手动绑定的同源课程页中，扩展也会识别「课程视频」「视频学习」等名称明确的控件。多个候选无法区分时由用户点选。点击后等待当前文档出现视频或新的播放器 iframe。同源整页跳转由 Service Worker 接续，登记有效期为 15 秒，只向符合目标的新文档发送一次播放指令。同一流程不再尝试打开第二层入口，避免循环。

* **超星章节详情**：手动查找或绑定后自动查找时，最多等待 4 秒加载 `#mainid .prev_ul` 下的课件选项，去掉编号后匹配视频名称。仅点击唯一且未选中的视频项，跳过右侧目录。复用课件 iframe 时先等待加载，再由课件定位唯一可见的视频 iframe。后台校验超星站点、章节页和课件路径、活动文档及直接父子关系，拒绝转发给其他课件或 PDF。

### 自定义网页流程

* HTML 解析依赖随源码放在 `desktop-app/libs/jsoup-1.21.2.jar`，来自 Maven Central 的 `org.jsoup:jsoup:1.21.2`，许可证在 JAR 内的 `META-INF/jsoup/LICENSE`。Gradle 编译、VS Code 导入和便携版打包共用此文件，不依赖临时打包目录。升级时同时更新文件和构建脚本。

* JavaFX 的 `FlowEditor` 负责排序、编辑、点选和运行。`HtmlButtons` 用 jsoup 在本地解析最大 8 MB 的 HTML，最多列出 500 个候选，不运行脚本或加载远端资源。截图只在编辑时留在内存，标点转换为网页可视区宽高百分比。
* `ConfigStore` 将 `PageFlow` 独立保存到用户配置目录的 `flows.json`。每个 HTTP(S) 来源和路径一份，忽略查询和片段，最多 30 步。流程不参与 AI 规则合并。手动运行可使用未保存的草稿。自动运行默认关闭，启用后由 `PlaybackMonitorService` 在已绑定页触发自动查找时优先派发，沿用原有查找去重机制。
* 扩展后台在每一步核对连接、会话绑定、活动顶层文档、完整 URL 和答题状态。等待范围为 100 至 15000 毫秒，滚动限每步 5000 像素。点击须由 CSS 和文字唯一匹配，或由坐标命中并核对文字，目标未出现时最多重试约 3 秒。表单、对话框、跨站链接等受限。停止会使执行令牌失效，已发出的操作不回滚。完成后可按需调用原有的播放定位，跳过再次打开视频入口。

### 5. AI 自动答题与提交

独立的 `aiQuizEnabled` 设置默认关闭，与选择器识别共用 OpenAI 兼容接口。用户在扩展弹窗点击「绑定当前标签页」时授予该标签页当前站点的自动答题权限。授权保存在浏览器会话存储中，解除绑定、重新绑定、顶层跨源导航、关闭标签页、重启浏览器或重载扩展会使原授权失效。未授权页面仍可显示答题提醒。

扩展从可见弹窗提取题干及选项，跳过不可见控件，保留带可见标签的原生输入。同一文档中，观测到弹窗关闭或地址、题干、选项变化后才会为下一份快照生成新 ID。只有授权页上恰有一个可答题帧时才上报题干和选项。

桌面端分别按来源连接追踪当前题目，按连接、标签页、文档、授权及题目 ID 去重。仅模型请求的临时错误会在后续有效状态上报时重试，首轮失败后至少等待 2 秒，第二次失败后至少等待 4 秒，包含首次请求最多三次。模型放弃作答、答案无效和浏览器提交失败会结束该题的自动请求。

模型输出经校验后按原连接、标签页和文档发回。扩展转发前和实际点击提交前都会核对绑定与文档，内容脚本同时复核题目和已选选项。切集继续等待弹窗关闭。答题回执中的成功表示已在页面发出点击操作。

### 6. 规则合并与配置恢复

AI 结果与站点规则在本地存储中合并，已有的有效手动选择器优先，AI 可补齐空字段。纯 AI 规则保留本次未返回的字段。全局配置和站点规则各自读取，读取错误记入 stderr，另一文件中的有效数据继续生效。

---

## 五、变更记录

| 日期 | 变更摘要 |
| :--- | :--- |
| 2026-12-11 | 初始版本：完成 Java 21 + JavaFX 21 桌面端、Chrome/Edge MV3 扩展、本地 WebSocket 联动、三层元素识别（启发式/点选/AI 兜底）、播放状态机与答题弹窗提醒闭环。 |
| 2026-12-11 | 增加双向配对认证、切集目标绑定、按帧聚合、按播放器结束状态切集、限次重试、保留手动规则及独立读取配置。 |
| 2026-12-11 | 新增底端/懒加载视频上下滚动查找与自动点击播放（`LOCATE_AND_PLAY`）、跨 `iframe` 滚动协同、大播放按钮与静音自动播放兜底策略，以及桌面端快捷按钮与开关。 |
| 2026-12-11 | 新增可选的 AI 自动答题与提交，按题目及答题文档核对结果。 |
| 2026-12-11 | 自动提交限于手动绑定的同源课程页，隔离各浏览器连接的答题状态，增加模型临时故障限次重试，并修复隐藏选项和 iframe 播放目标。 |
| 2026-12-11 | 查找播放支持识别和点选视频入口、等待播放器挂载及同源导航接续。 |
| 2026-12-13 | 超星章节页支持从 PPT 切换到带编号的视频页签，并定位课件内嵌播放器。 |

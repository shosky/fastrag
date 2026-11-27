# 来源预览前端（source-preview）— 测试设计

> 契约接口：SourcePreviewPanel（双栏抽屉容器：锚定拉取聚合/预览路由/降级状态机）与 OnlyOfficePreviewLite（OO 只读嵌入+插件下行高亮）——modules/source-preview-frontend.md `## Contract` 双组件；数据面按 ui.md「source-preview 链」四节与 interfaces.md v1.3.0 API-018 页码标注。
> **mock 边界（只落在真缝）**：api 模块（锚定查询=API-018 封装、getOnlyOfficeConfig——组件测试 mock 模块函数）；`window.DocsAPI` 全局 mock（OO 生命周期：onAppReady/onDocumentReady/onError 时序）；iframe `postMessage` 与 `MessageChannel`（插件下行/上行回报）；BroadcastChannel mock。Document Server 真容器与 preview-highlight 插件真执行**不进单测**——归 S8 HITL 浏览器走查。禁 mock 项：转换器（toSourceAnchor）、降级状态机、路由分发、失败原因映射——一律真实现直测。
> **本文件为测试设计，红绿循环未执行**（由 /idd-implement 按本设计执行；vitest + @vue/test-utils，widget-frontend 链 24 文件 200 用例同基建）。

## 1. 切片规划

| 切片 | 接口组 | AFK/HITL | 说明 |
|---|---|---|---|
| S0 产品裁决前置 | — | **无阻塞** | 快照 #1-15 锁定；通道 spike 已实证；失败四类呈现已契约钉（API-018 合并呈现）；无 HITL 项 |
| S1 面板骨架与旧抽屉收编 | SourcePreviewPanel 开合状态机 | AFK | 两处入口同开一面板、420px 独立抽屉不再出现、单例受控、Esc/遮罩关闭 |
| S2 锚定拉取聚合 | useSourceAnchors（内联） | AFK | 并发上限 4、逐条失败隔离（STATE-303）、ChunkDto→SourceAnchor 转换、空页码容忍 |
| S3 预览路由 | 按扩展名分发 | AFK | Office→OO Lite、PDF→PdfPageViewer（pageNumber 透传）、md/txt→DocumentPreviewPanel、图片→imageKeys、长尾→跳分片页引导 |
| S4 OO 只读覆盖 | OnlyOfficePreviewLite config 转换点 | AFK | view 模式 + permissions.edit=false 强制覆盖（快照 #10）；customization 精简清单平移 |
| S5 高亮通道与降级链 | 下发/回报协议 + STATE-306 | AFK | postMessage 载荷形状、锚文本优先级（流内快照>现拉）、着色→滚动→missed 逐级回报、focusIndex 定位 |
| S6 失败卡片矩阵 | STATE-305 五因四呈 | AFK | 403/500 合并/503/网络失败映射文案、跳分片页出口、切换条目恢复、权限类不可自愈文案 |
| S7 双形态与既有行为回归 | SourcesBlock 改造面 | AFK | 流内/历史同按钮同行为；既有「全文/原文/跳 chunks」行为零漂移（回归） |
| S8 HITL 浏览器走查 | 真实 DS + 插件 | **HITL** | 真高亮/滚动效果、docx 表格分片降级、历史消息重分片漂移、响应式三档、键盘路径（与后端 tdd S7 同批） |

选择原则：组件测试经 props/events 与渲染结果观察（不探私有 state）；期望值取自 spec STATE/TASK 与 ui.md source-preview 四节；唯一异步外部依赖（锚定 API、OO config、postMessage）全部 mock。

## 2. 测试用例（逐切片）

### S1 面板骨架与旧抽屉收编（contract: SourcePreviewPanel；TASK-301/303；STATE-301；快照 #1/#2）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [入口] 折叠块来源行点击时 [开同一面板] | 消息含 3 来源 | 点来源行「预览原文」 | 面板 visible=true 且定位该来源；update:visible 事件上抛 | #1/TASK-301 | 无 |
| [入口] 「查看全部」点击时 [开面板列表态] | 同上 | 点块尾按钮 | 面板开、右栏空态或首条预览、左栏 3 条 | #2/TASK-301 | 无 |
| [收编] 任意路径开预览时 [无 420px 独立抽屉] | 同上 | 两入口分别触发 | DOM 中不存在旧独立列表抽屉（结构断言） | #2 | 无 |
| [单例] 多气泡消息时 [仅激活消息面板开] | 两条消息各有来源 | 角标点击消息 A | 仅 A 的面板开（sourcesDrawerVisible 受控合取） | PAGE-301 | 无 |
| [关闭] Esc/遮罩/关闭钮时 [visible=false 上抛] | 面板开 | 三种关闭各触发一次 | update:visible(false) ×3 | STATE-301 | 无 |
| [切换] 点另一条目时 [右栏切换且定位] | 面板开在条目 1 | 点条目 2 | 右栏换文件预览、focusIndex=条目 2 锚序 | TASK-303 | OO/api |

### S2 锚定拉取聚合（contract: useSourceAnchors；STATE-302/303；interfaces API-018 v1.3.0）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [并发] 5 条来源时 [同时在途 ≤4] | 5 条来源 | 触发拉取 | 断言任一时刻在途请求 ≤4（mock 计数） | 契约约束 | api.getChunk |
| [隔离] 单条 500 时 [其余照常+该条失效标记] | 5 条中 1 条 500 | 拉取完成 | 4 条 anchors 就绪；1 条标记失效（STATE-303 渲染） | STATE-303 | api.getChunk |
| [转换] ChunkDto 时 [SourceAnchor 三元组] | mock 200+ChunkDto（含 content/pageNumber/title） | 拉取完成 | anchorsBySource 值={content, pageNumber, title} | ui 数据映射 | api.getChunk |
| [容忍] pageNumber 缺省时 [可空常态] | mock ChunkDto 无 pageNumber 字段 | 同上 | SourceAnchor.pageNumber=null；不报错；路由降级仅文本高亮 | API-018 语义 | api.getChunk |
| [快照] 流内来源时 [锚文本取快照 content] | variant='stream' 且 SourceItem.content 非空 | 拉取完成 | anchors 文本=流内 content（非现拉） | #9 锚文本优先级 | api.getChunk |

### S3 预览路由（contract: 路由分发；TASK-302；快照 #7/#8）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [路由] docx 时 [渲染 OnlyOfficePreviewLite] | 条目文件=报告.docx | 选中 | 渲染 OO Lite 且 props 传对 kbId/file/anchors | #7 例外表 | OO |
| [路由] pdf 时 [渲染 PdfPageViewer 并传页码] | 条目=手册.pdf pageNumber=5 | 选中 | PdfPageViewer props.page=5 | #7 | 无 |
| [路由] md/txt 时 [渲染 DocumentPreviewPanel 定位分片] | 条目=笔记.md | 选中 | 渲染既有面板且定位该 chunkIndex | #8 | 无 |
| [路由] 图片分片时 [渲染切片图片网格] | 条目 imageKeys 非空 | 选中 | 图片网格渲染、鉴权 URL 逻辑触发 | #8 | fetch |
| [路由] 长尾（csv）时 [跳分片页引导] | 条目=数据.csv | 选中 | 引导卡片 + 跳分片页按钮 | #8 | 无 |

### S4 OO 只读覆盖（contract: OnlyOfficePreviewLite；快照 #10/#11）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [只读] 任一角色 config 时 [view+edit=false 强制] | mock config editor 角色返回 edit | OO Lite 组装 config | editorConfig.mode==='view' 且 permissions.edit===false | #10 | getOnlyOfficeConfig |
| [精简] customization 时 [既有清单平移] | 同上 | 同上 | autosave/forcesave=false、compactHeader 等 key 与 OnlyOfficeViewer 现行覆盖集一致 | #11 复用边界 | 同上 |
| [实例] 文件切换时 [destroy 后重建] | OO 开 → 切另一 docx | 顺序断言 | 先 destroyEditor 旧实例再 new DocEditor；无并存 | STATE-301 | DocsAPI mock |

### S5 高亮通道与降级链（contract: 下发/回报协议；STATE-306；快照 #5/#6/#9）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [下发] onDocumentReady 时 [postMessage 锚集合] | 3 锚 OO 就绪 | 加载完成 | 编辑器 iframe 收到 {type:'oo-preview-highlight', anchors:[3]} | #5 | postMessage mock |
| [回报] 逐锚三种结果时 [anchorResult 逐条上抛] | 插件回报 highlighted/scrolled/missed | 依次收 3 消息 | emit anchorResult ×3 且状态对应 | STATE-306 | postMessage mock |
| [降级] 全部 missed 且无页码时 [提示卡片] | docx 无页码 + 3 missed | 回报完成 | 「未能定位参考段落」提示 + 跳分片页引导；预览本体不崩 | STATE-306 | 同上 |
| [聚焦] 点列表条目时 [focusIndex=N 下发] | 面板开 | 点条目 2 | 下发消息 focusIndex=2（或等价重发锚序） | TASK-303/#6 | 同上 |
| [优先级] 历史无快照时 [回退现拉 content] | variant='history' | 拉取完成 | anchors=现拉 content | #9 | api |

### S6 失败卡片矩阵（STATE-305；ui.md 数据映射四类呈现）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [映射] config 返回 503 时 [「仅预览模式未开启」] | enabled=false 场景 mock | 打开 Office 预览 | 失败卡片文案=仅预览模式未开启；出口按钮存在 | ui 映射 | api |
| [映射] 锚定 403 时 [「无知识库权限」] | mock 403 | 同上 | 文案=无知识库权限；含「联系知识库管理者」不可自愈提示 | ui 映射 | api |
| [映射] 锚定 500 时 [「文件已删除或分片已失效」合并文案] | mock 200+500 | 同上 | 合并文案（**现状契约**，API-018 不可区分）；不出现两因拆分 | ui 映射/interfaces 标注 | api |
| [映射] api.js 加载失败时 [「服务不可达」] | DocsAPI load reject | 同上 | 文案=服务不可达 | ui 映射 | DocsAPI |
| [恢复] 失败后点其他条目时 [面板恢复可用] | 条目 1 失败卡片 | 点条目 2 | 条目 2 正常预览；条目 1 失败卡片不传染 | STATE-305 | api |
| [聚合] 全部条目失效时 [STATE-307 空态] | 3 条全 500 | 打开 | 聚合卡片「该文件引用的分片均已失效」 | STATE-307 | api |

### S7 双形态与既有行为回归（SourcesBlock 改造面；TASK-302/304；快照 #1/#3）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [回归] 流内「全文」按钮时 [行为与改造前一致] | 流内长 content | 点全文 | 展开/收起行为不变（既有断言平移 MessageBubble.test） | #1 回归 | 无 |
| [回归] 「原文/跳 chunks」时 [路由目标不变] | 任意来源 | 点原文 | push /knowledge/{kbId}/chunks/{fileId}?chunkId=… | #1/TASK-304 | router |
| [双形态] 历史消息来源行时 [「预览原文」在且可开] | 历史会话加载 | 点预览 | 与流内同面板同行为 | #3 | api |
| [回归] 引用角标时 [开面板列表态] | 消息带 references | 点角标 | 面板开（受控链路平移） | PAGE-301 | 无 |

### S8 HITL 浏览器走查（真实 Document Server + preview-highlight 插件；与后端 tdd S7 同批）

| 确认项 | 方法 | 通过判据 |
|---|---|---|
| 真高亮效果 | 真实对话→docx 来源预览 | 全部参考段落可见高亮；点条目滚动到对应段（STATE-304） |
| docx 表格分片降级 | 引用含表格分片的会话 | 搜不到文本时降级滚动或提示，无错位高亮（STATE-306） |
| 历史漂移体验 | 重分片后重开历史会话预览 | 失效条目隔离、失败卡片合并文案、其余来源照常 |
| OO 编辑构建不可得 | editor 角色账号预览 | 无工具栏、无法编辑（#10 纯只读端到端） |
| 插件失联兜底 | 手动关插件窗口 | 桥超时→降级链→卡片提示，不白屏 |
| 响应式三档 | 1280/900/600 视口 | 70%→92%+左栏折叠→全屏+顶部下拉（视觉节断点） |
| 键盘路径 | 纯键盘操作 | Tab 顺序=列表条目→预览区→关闭；Enter 等价点击；Esc 关闭 |

## 3. 测试基建与守护

- 前端测试落位：`src/views/conversation/components/source-preview/__tests__/`（vitest + @vue/test-utils，widget 渲染器测试同模式）；DocsAPI/postMessage/BroadcastChannel mock 封装为可复用测试工具（OO 生命周期时序可复现）。
- 回归守护：SourcesBlock 既有断言（MessageBubble.test.ts）平移保留，S7 全绿即「既有行为零漂移」验收（spec 验收第 11 项）。
- 结构守护：单测断言「无旧 420px 抽屉 DOM」（S1 收编项）防回归复辟。

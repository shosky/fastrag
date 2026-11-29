---
name: Source Preview Frontend
summary: 来源预览前端域：双栏面板 SourcePreviewPanel 与 OO 只读嵌入+插件下行高亮 OnlyOfficePreviewLite 两个深组件。
type: module
id: MOD-SOURCE-PREVIEW-FRONTEND
profile: frontend
status: draft
updated: 2026-11-19
satisfies: [SPEC-SOURCE-PREVIEW-FRONTEND]
decisions: []  # 高亮通道为 spike 实证裁决（非 ADR 级）：宿主 SearchAndHighlight 0 命中、Builder API 未打包 → 插件下行通道
hash: "eddb13545972"
summaryHash: "eddb13545972"
---

## 职责 {#responsibility}

来源预览前端域两个深组件：SourcePreviewPanel（双栏抽屉容器）与 OnlyOfficePreviewLite（OO 只读嵌入+插件下行高亮）。预览路由复用既有组件，不新建模块。

## 契约 {#contract}
**属性：**
```ts
// com.fastrag 前端：views/conversation/components/source-preview/
// ── SourcePreviewPanel：面板容器（定义站点，供 ui.md 契约引用）──
interface SourcePreviewPanelProps {
  visible: boolean                                   // v-model:visible，宿主页受控单例
  sources: (SourceItem | MessageReference)[]         // 消息自带来源，零新字段
  variant?: 'stream' | 'history'                     // 默认 'stream'；锚文本优先级依据（流内快照 content > 现拉 content）
}
```
**事件：** `update:visible(v: boolean)` · `jumpToChunks(ref: SourceRef)`（宿主页执行既有 jumpToChunk 路由）
**类型：**
```ts
// ── OnlyOfficePreviewLite：OO 只读嵌入 + 高亮 ──
interface OnlyOfficePreviewLiteProps {
  kbId: string
  file: { id: string; name: string }                 // Office 六格式文件
  anchors: string[]                                  // 该文件全部参考段落锚文本（按来源条目序）
  focusIndex?: number | null                         // 点列表条目：定位第 N 个锚；null=仅全部高亮
}
// 高亮逐锚回报状态（STATE-306 降级链的可观测结果）
type AnchorHitState = 'highlighted' | 'scrolled' | 'missed'
```
**事件：** `ready()` · `error(reason: PreviewFailReason)`（五类失败原因，映射 STATE-305）· `anchorResult(index: number, state: AnchorHitState)`
**插槽：** 无
**不变量：**
- 面板单例：同一时刻仅一个文件预览；关闭即销毁 OO 实例与 iframe postMessage 监听（STATE-301）
- OO 一律覆盖 view 模式 + permissions.edit=false（纯只读，快照 #10），编辑者角色打开同样只读
- 高亮按降级链执行：着色→命中滚动→missed 回报（STATE-306），锚文本优先级由 variant 决定（快照 #9）

## 接口 {#interface}

### useSourceAnchors (S) — 浅，建议内联

**用途：** 锚定拉取聚合（并发上限 4、逐条失败隔离、部分缺失标记）。
**签名：**
```ts
function useSourceAnchors(sources: Ref<SourceRef[]>): { anchorsBySource: Map<string, SourceAnchor>; loading: Ref<boolean> }
```
删除测试不过：删除后逻辑平移进 SourcePreviewPanel setup，无独立演化方向——不设独立契约单元，实现期直接内联。

## 页面 {#page}

- PAGE-301（声明见 [spec/source-preview-frontend.md](../spec/source-preview-frontend.md)）—— 会话中心对话页 `/conversation`（既有路由，零新增）；权限：登录会话属主（既有页面门禁）；入口：折叠块来源行「预览原文」/ 面板列表条目 / 引用角标；退出：抽屉关闭按钮 / Esc / 遮罩点击。

## 布局 {#layout}

```
┌─ SourcePreviewPanel (el-drawer rtl 70%|92%|全屏) ─────────────────────┐
│ ┌── 左栏 320px（来源列表） ──┐  ┌── 右栏 flex-1（预览区） ────────────┐ │
│ │ 📄 分组头：文件名（N 条）    │  │  Office → OnlyOfficePreviewLite    │ │
│ │ ├ 条目：✔得分 · 类型 · 预览 │  │  PDF    → PdfPageViewer(pdfjs)     │ │
│ │ ├ 条目：✘分片已失效         │  │  md/txt → DocumentPreviewPanel     │ │
│ │ └ 条目：…                  │  │  图片   → 切片图片网格(imageKeys)    │ │
│ │ [查看全部 N 条来源收编于此]   │  │  长尾   → 跳分片页引导卡片           │ │
│ └───────────────────────────┘  │  失败   → 失败卡片(五类)+跳分片页    │ │
│                                └────────────────────────────────────┘ │
└──────────────────────────────────────────────────────────────────────┘
```

组件映射：SourcePreviewPanel（容器/状态机）· SourceListPane（左栏列表，内联子组件）· OnlyOfficePreviewLite（OO 嵌入+高亮）· PdfPageViewer（PDF.js 薄封装）。PdfPageViewer 复用 AiChunkPdfOverlay 加载模式；FailureCard 为内联失败卡片。

## 状态 {#states}

- STATE-301 面板关闭 — 所有者：client（面板组件 unmount 语义）；OO 实例与监听销毁。
- STATE-302 锚定加载中 — 所有者：server（锚定请求在途）+ client（骨架屏）；逐条并发、逐条完成。
- STATE-303 锚定部分缺失 — 所有者：server（单条 404/业务错误）→ client 标记；失效条目隔离不传染。
- STATE-304 OO 加载→就绪 — 所有者：client（OO 生命周期）+ server（config 签发）；加载完成触发高亮。
- STATE-305 预览失败卡片 — 所有者：server（失败原因五类）→ client 渲染；原因映射见数据节。
- STATE-306 高亮降级链 — 所有者：client（降级决策）+ OO 插件（执行回报）；anchorResult 事件驱动。
- STATE-307 全失效空态 — 所有者：client（聚合 STATE-303）；聚合失败卡片。

## 数据 {#data}

- 消息自带 `MessageReference`/`SourceItem`（kbId/fileId/fileName/chunkIndex/chunkType/score）→ SourceListRow（直映射，零变换）。
- 锚定：按引用现拉单分片（API-* 待契约钉住 **TBD — pending API Contract**）→ `SourceAnchor{content, pageNumber, title}` → OnlyOfficePreviewLite.anchors / PdfPageViewer 初始页 / DocumentPreviewPanel 定位分片。
- OO 配置：既有 `getOnlyOfficeConfig(kbId, fileId)` → 前端覆盖 view 模式 + permissions.edit=false → DocsAPI.DocEditor。
- 失败原因映射：业务错误码/HTTP 状态 → PreviewFailReason 五类（码值 **TBD — pending API Contract**，沿用既有业务错误语义）。
- 切片图片：imageKeys → 既有鉴权图片接口 blob URL（SourcesBlock 现行逻辑平移）。

## 视觉 {#visual}

- 设计令牌沿用会话中心既有 scss 变量（SourcesBlock 同源：$primary #046a82、$border #eef0f0、$bg-hover #f5f7f7）；高亮呈现由 OO 编辑器内部渲染（宿主不自绘，无自绘高亮 token）。
- 断点：>1024 抽屉 70%；≤1024 抽屉 92% + 左栏可折叠窄条；≤768 全屏 + 左栏顶部下拉。
- 反馈：右栏骨架屏（锚定加载）、失败卡片 el-alert 语义色、条目点击 150ms 过渡；`prefers-reduced-motion` 降静态。

## 边界设计 {#seam}

**What varies:** OO 高亮通道的实现载体（插件内部用编辑器搜索/着色能力，随 OO 版本演化）。
**Adapters:** spike 实证后通道唯一——**preview-highlight 插件下行**（宿主 `SearchAndHighlight` 0 命中、Builder API 未随编辑器打包，宿主侧无双实现）；插件落 `public/onlyoffice-plugin/preview-highlight/`（chunk-boundary 同模式：docker-compose 服务端挂载 autostart），宿主经编辑器 iframe `postMessage({type:'oo-preview-highlight', anchors})` 下发（api.js `_onMessage → _sendCommand` 实证路由），回报经 `onExternalPluginMessageCallback`/BroadcastChannel 上行。深挖机会：PDF 文本高亮（升级项）可挂同一 anchors 协议成为第二 adapter，届时再正式化缝。
**Stable side:** SourcePreviewPanel 与 OnlyOfficePreviewLite 的 props/events 契约；插件协议（下发锚文本集合、回报逐锚状态）。
**Placement rationale:** 高亮桥逻辑收在新插件内部而非宿主组件——OO 版本脆弱点集中隔离在服务端托管的小插件里；宿主侧 OnlyOfficePreviewLite 只做下发/回报/降级决策，通道替换不动面板契约。

## 追溯 {#trace}

- SourcePreviewPanel → TASK-301/303、STATE-301/302/303/307（快照 #1/#2/#3）
- OnlyOfficePreviewLite → TASK-302、STATE-304/305/306（快照 #5/#9/#10/#11；通道 spike 实证裁决）
- 预览路由 pdf/md/图片/长尾 → 快照 #7/#8（helpers.previewRouteOf 单测覆盖五路分发）

### 实现注记（Deviations & Interactions）

- **插件下行通道实现**：preview-highlight 经 callCommand + Document Builder API（`ApiDocument.Search` 命中范围 `SetHighlight` 着色）——与 spike「sdk-all.js 静态 grep 无 ApiRange」不矛盾：Builder API 在编辑器 iframe 运行时可用，静态 grep 只扫宿主 bundle。运行时真实可用性由插件内三级降级兜底（着色→命中滚动→missed），任何路径绝不打断编辑器。
- **DocumentPreviewPanel 最小侵入**：knowledge 域既有文件，仅为 chunks 视图补定位参数，无行为变化。
- **锚定并发上限 4**：面板侧信号量（ui.md 数据映射口径）；无批量端点、无缓存（快照 #15）。
- **改造宿主登记**：SourcesBlock/ConversationChat/DocumentPreviewPanel 为既有文件增量宿主（conversation/index.vue 所有权在 widget-frontend.md #code）（所有权 conversation / knowledge 链，#code 登记为 trace 可达）；MessageBubble.vue 所有权在 widget-frontend.md #code（本链仅引用角标回归）。
- **SW cache-first 缓存陷阱（2026-11-22 三次诊断实证）**：DS 的 `document_editor_service_worker.js` 以 **cache-first** 策略拦截 `/{version}/(web-apps|sdkjs|sdkjs-plugins|...)` 子资源——SW 缓存独立于 HTTP 缓存，**Ctrl+F5 只绕过导航请求，插件子资源仍命中 SW 旧缓存**（用户三次复测稳定失败而服务端文件/探针均正常的最终根因）。清理唯一途径：DevTools → Application → 对 localhost:8082 **Clear site data**（或换 URL——已将挂载路径改名 `-v2` 双保险）。oo-plugin-probe.mjs 为插件装载验证的反馈回路（判据已适配 [OO]/[OO-PH] 双前缀；探针环境无 DS 服务端 autostart 注入、偶发不装载，仅作文件服务/时序参考，最终以真实 SPA+清站点数据为准）。
- **/plugins.json 启发式缓存（2026-11-23 三次诊断·最终根因）**：编辑器经根路径 `/plugins.json` 拿服务端插件清单，DS（Express）对该端点**不发任何 Cache-Control**——Chrome 按启发式策略缓存旧清单（guid2 注册前的版本），导致编辑器始终「只解析到 chunk-boundary、preview-highlight 静默无帧」。修复：nginx fastrag 覆盖片段增 `location = /plugins.json`（proxy 到 docservice + no-cache 头），reload 即时生效；旧缓存条目因带 ETag，普通刷新一次即 revalidate 到新清单+新头。同诊断还破案：宿主 curl 全线 503 = 本机代理劫持（http_proxy 127.0.0.1:10808，--noproxy 排除）；自动化 E2E 的 LLM 11434 拒连 = 脚本漏选模型落默认本地端点（非用户环境问题）。
- **init 引导竞态终解（2026-11-22 二次诊断）**：plugin.js 顶部的 init 定义仍会输竞速——消息事件可插在「harness 与 plugin.js」两个 script 之间；终解 = index.html **内联首个 script**（早于 harness 监听器存在）无条件定义 init，两个 autostart 插件同改，nginx 缓存策略已覆盖（sdkjs-plugins 全径 no-cache）。首修版本（plugin.js 顶部定义）为过渡态，保留作双保险。
- **init 引导竞态修复（2026-11-20 诊断）**：编辑器的 init 消息事件可插在「harness 与插件脚本」两个 script 标签的解析间隙派发，`Asc.plugin.init` 定义若藏在重试循环内即抛 `TypeError: init is not a function`（chunk-boundary 既有隐患，被面板新编辑器实例首次实测触发）——两个 autostart 插件的 init 定义已提至 IIFE 顶部无条件同步执行，并以结构守护测试锁定（ooPluginBootstrap.test.ts 5 用例：命名空间补齐位置/init 无守卫/早于重试循环/通道对偶）。
- **S8 HITL 项**：真容器高亮效果 / docx 表格降级 / 历史漂移 / 编辑构建只读 / 插件失联兜底 / 响应式三档 / 键盘路径——待用户走查（与后端 S7 同批）。

## 代码 {#code}

```yaml
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/SourcePreviewPanel.vue
  description: 双栏抽屉容器——左栏来源列表（分组/失效标记）、右栏预览路由分发、锚定拉取聚合（并发上限4）与 STATE-301~307 降级状态机
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/OnlyOfficePreviewLite.vue
  description: OO 只读嵌入（view 模式+permissions.edit=false 强制覆盖）与 preview-highlight 插件下行高亮宿主（postMessage 下发/回报监听）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/PdfPageViewer.vue
  description: PDF.js 页级定位薄封装（pdfjs-dist 动态加载，AiChunkPdfOverlay 模式；无文本高亮）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/helpers.ts
  description: 纯函数集——previewRouteOf 扩展名路由 / toSourceAnchor 锚定转换 / classify*Error 失败四类映射 / failReasonText 文案
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/__tests__/SourcePreviewPanel.test.ts
  description: S1/S2/S3/S6 面板族——骨架收编/锚定聚合并发与隔离/预览路由分发/失败卡片矩阵（22 用例）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/__tests__/OnlyOfficePreviewLite.test.ts
  description: S4/S5 OO 族——只读覆盖断言/实例销毁重建/postMessage 载荷与逐锚回报降级链（11 用例）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/__tests__/SourcesBlock.test.ts
  description: S7 来源块改造回归——预览入口/420px 收编/既有按钮零漂移（8 用例）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/__tests__/ConversationChat.test.ts
  description: S7 接线回归——受控单例合取与角标开面板（3 用例）
- path: ../fastrag-frontend/src/views/conversation/components/source-preview/__tests__/helpers.test.ts
  description: helpers 纯函数族——路由映射/锚定转换/失败文案逐分支
- path: ../fastrag-frontend/public/onlyoffice-plugin/preview-highlight/plugin.js
  description: 高亮桥插件（服务端托管 autostart）——callCommand+Builder API 搜索着色，三级降级（着色→滚动→missed）逐锚回报
- path: ../fastrag-frontend/public/onlyoffice-plugin/preview-highlight/plugin.json
  description: 插件清单（GUID asc.{C7E5A9D1-4B2F-4E38-9A61-0D5C8B7E4F12} 与 local.json autostart 同源）
- path: ../fastrag-frontend/public/onlyoffice-plugin/preview-highlight/config.json
  description: 插件服务端清单配置（chunk-boundary 同构）
- path: ../fastrag-frontend/src/views/conversation/components/SourcesBlock.vue
  description: 来源块改造宿主（conversation 链既有文件）——新增「预览原文」动作、420px 抽屉收编为面板入口、既有按钮零漂移
- path: ../fastrag-frontend/src/views/conversation/components/ConversationChat.vue
  description: 对话区接线宿主——面板单例受控合取透传与 jumpToChunks 事件上抛
- path: ../fastrag-frontend/src/views/knowledge/detail/components/DocumentPreviewPanel.vue
  description: md/txt 预览复用宿主（knowledge 域既有文件）——最小侵入补 chunks 视图定位参数
```

注：MessageBubble.vue 所有权在 modules/widget-frontend.md #code（本链仅引用角标回归）；docker-compose.yml 插件挂载与 docker-data/onlyoffice/config/local.json autostart 为部署面配套（工作区根，不入模块 #code）。

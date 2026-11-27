---
name: Source Preview
summary: 来源预览——会话中心知识来源的原文件就地预览与参考段落高亮：锚定数据现拉、解析管线页码富化（pptx 序号/docx 转换借页）、预览服务只读语义与失败降级。
type: spec
id: SPEC-SOURCE-PREVIEW
status: draft
updated: 2026-11-19
hash: "c46477e32f04"
summaryHash: "c46477e32f04"
---

# 来源预览（source-preview）— 需求规格

> 2026-11-19 由 idd-spec 依据根 CONTEXT.md「知识来源预览决策快照」#1-15（2026-11-19 五批裁决）编写。
> 事实基线：OnlyOffice 在线编辑链已有 config 签发/raw/callback/JWT 全套（onlyoffice-editing）；消息引用落库与流内 sources 事件已有（new-conversation 特性）；分片实体已有 pageNumber/pageRange（PDF 页感知，KbChunk.java:49-50）与既有单分片查询能力；docx 解析走 POI 流式路径无页码（DocumentParserImpl.java:689）。本链**零新后端端点、零 DDL、零新免登录面**——后端面 = 锚定数据消费语义 + 解析管线页码富化。
> 前端页面、元素、状态矩阵与高亮通道见 [source-preview-frontend.md](./source-preview-frontend.md)；本档只约束业务行为与可观测结果。

## 范围 {#scope}

来源预览是会话中心消息知识来源的原文件就地预览与参考段落高亮：用户对消息来源区的任一来源发起预览，前端在右侧双栏面板中按文件类型路由到 OnlyOffice（六格式）或 PDF/Markdown/图片视图。面板打开即高亮该文件的全部参考段落，并支持条目级滚动定位。本档覆盖三块能力：①**锚定数据语义**——参考段落的定位依据（分片全文+页码）不随消息引用落库，预览发起时按引用索引现拉，流内与历史消息同源同能力；②**解析管线页码富化**——PDF 页码维持现状，pptx 补幻灯片序号，docx 经 OnlyOffice Document Server 转换借分页（失败降级页码留空、摄入不中断），其余格式留空；③**预览服务语义**——复用 onlyoffice-editing 既有鉴权与配置面，预览为纯只读消费，零新端点。解析器既有实现归 file-ingestion，本链只声明转换借页的新增行为与降级语义。

## 排除范围 {#out-of-scope}

- **预览面板内编辑**：预览纯只读（前端覆盖 view 模式），面板不设编辑入口；编辑走知识库文件域在线编辑页（office-edit）。〔快照 #10〕
- **mammoth/xlsx/pptx-preview 降级渲染**：预览失败统一降级为失败卡片 + 跳转分片页；前端降级渲染链留在文件域 FilePreviewDialog 不动。〔快照 #9〕
- **PDF 文本搜索高亮**：PDF 预览一期仅页级滚动定位；文本高亮为升级项（与 OO 高亮是两套技术栈）。〔快照 #7〕
- **按条目分色高亮**：全部参考段落同色高亮；分色为升级项，挂插件下行通道成立后。〔快照 #6〕
- **存量文件页码回填**：页码富化仅对新摄入与重新分片生效，不提供批量回填。〔快照 #4〕
- **应用调试对话（runtime.vue）接入**：一期仅会话中心对话页；runtime.vue 来源块为独立内联实现，接入登记后续。〔快照 #12〕
- **会话分享/协作的预览权限**：本项目无会话分享功能，不存在该面。〔快照 #15〕
- **高亮锚定持久化**：每次预览现拉，无缓存表、无预计算。〔快照 #15〕
- **sources 事件与消息引用落库结构变更**：references 投影与流内 sources 载荷零改动（两者本就无页码，锚定数据走现拉）。〔快照 #4〕
- **解析器既有实现**：DocumentParser 解析主路径、切分器归 file-ingestion——本链只声明 docx 转换借页的新增行为与降级语义。〔快照 #13〕
- **前端面板、元素清单、状态矩阵与高亮通道**：归 [source-preview-frontend.md](./source-preview-frontend.md)。

## 术语 {#terms}

- **知识来源预览（Source Preview）**、**来源预览面板（Source Preview Panel）**、**参考段落锚定（Reference Anchor）**：见根 CONTEXT.md「来源预览术语」节（仓库根目录 CONTEXT.md）。
- **会话中心（Session Center）**、**消息引用（Message References）**、**知识分片（Chunk）**、**按行切片（excel_row）**：见 fastrag-backend/CONTEXT.md。
- **Document Server**、**document.key**、**免登录面**：onlyoffice-editing 集成术语，见 [spec/onlyoffice-editing.md](./onlyoffice-editing.md)。
- **统一响应（ApiResponse）**：业务错误 = HTTP 200 + body.code，调用方必须判断 body.code。〔CONTEXT.md 技术术语〕

## 功能需求 {#requirements}

### A 锚定数据（Reference Anchor）

参考段落的定位依据是分片全文与页码，随分片体存在而非随消息引用落库——这保证流内消息与历史消息（重开会话回看）同一能力、同一数据源，且存量历史消息立即受益、零迁移。预览发起时前端按引用的分片标识逐条现拉，每条来源一次小查询、可并发；查不到（重分片后索引漂移、父分片格式不适用）与无权限（用户已非被引知识库成员）是两处必然失败的降级入口。

- **REQ-A01**：预览发起时，系统应按消息引用携带的知识库标识、文件标识与分片索引返回参考分片的全文、页码（无页码时为空值）与所属标题，作为前端高亮与滚动定位的锚定数据。〔快照 #4；复用既有分片查询能力，零新端点〕
- **REQ-A02**：在引用的分片索引已失效（重分片漂移、父分片格式不适用、分片被删）状态下，当锚定查询取不到对应分片时，系统应返回业务错误（HTTP 200 + body.code）且不影响同文件其他来源的锚定查询，前端按「分片已失效」失败态降级。〔快照 #9〕
- **REQ-A03**：在用户对被引知识库无任何角色或文件已删除（含回收站）状态下，锚定查询应与预览配置签发一并拒绝，失败语义与 onlyoffice-editing 既有 viewer 门槛一致（REQ-E05 同源），前端按对应失败态降级。〔快照 #9〕

### B 解析管线页码富化（Pipeline Page Enrichment）

页码在解析分片时记录、随分片体落库，是锚定数据中「页级定位」的来源。PDF 已有页感知管线（解析期页标记 → 分片 pageNumber）维持不变；本链为 pptx 补幻灯片序号（天然页码，零新依赖），为 docx 经 Document Server 转换服务借分页（转换与 OO 预览同渲染引擎，分页一致性以此为准）。转换借页是本链唯一新增的管线行为，也是摄入管线对 OO 容器可用性的显式耦合点，降级语义必须硬性成立。

- **REQ-B01**：系统应对 pptx 文件在解析分片时以幻灯片序号填充分片 pageNumber（一页=一页码），pageRange 同值。〔快照 #4〕
- **REQ-B02**：当摄入 docx 文件时，系统应经 OnlyOffice Document Server 转换服务将原文件转为 PDF，再按转换结果的分页把各分片文本映射到页码。映射结果填充分片 pageNumber（转换与 OO 预览同渲染引擎，分页一致性以此为准）。〔快照 #4〕
- **REQ-B03**：如果 docx 转换失败或未在预算时间内完成，系统应将受影响分片的 pageNumber 留空且解析与分片流程不中断（页码缺失永不阻塞摄入主流程）。〔快照 #4，降级语义硬性〕
- **REQ-B04**：PDF 文件的分片页码行为应维持现状（既有页标记管线零改动），作为本链回归基线。〔快照 #4〕
- **REQ-B05**：xls/xlsx/md/txt/html/csv 等无页概念格式的分片 pageNumber 应保持为空；xlsx 按行切片以 Sheet 序号占位 pageNumber 的既有行为不变。〔快照 #4〕
- **REQ-B06**：页码富化应仅对新摄入与重新分片生效；系统不提供存量文件页码的批量回填（重分片是用户显式动作，存量经重新分片自然补齐）。〔快照 #4〕
- **REQ-B07**：本特性应零 DDL——页码落既有 pageNumber/pageRange 字段，`init-scripts/schema.sql` 与 SchemaInitializer 均无变更。〔快照 #4〕

### C 预览服务语义（Preview Serving）

预览是 onlyoffice-editing 既有面的只读消费：config 签发按 KB 角色与 viewer 门槛鉴权、raw/callback 免登录面与双向信任全部维持既有契约，本链不新增任何端点、免登录面或保存入口。预览会话的只读语义由前端以 view 模式打开实现；后端可观测约束是本特性不产生新的落盘路径——防止「对话里顺手改文件 → 触发重分片 → 旧消息引用漂移」的隐式耦合。

- **REQ-C01**：预览对 Office 六格式的编辑器配置签发应复用 onlyoffice-editing 既有 config 能力与鉴权（@KbAuth viewer 门槛 + 权限近似角色映射），本链零新端点、零新免登录面。〔快照 #10/#13〕
- **REQ-C02**：在 onlyoffice.enabled=false 或 Document Server 不可达状态下，Office 格式预览应不可用，前端按失败卡片降级并以跳转分片页兜底。〔快照 #9〕
- **REQ-C03**：本特性不得新增 forcesave 入口或改变保存回调契约——预览会话为纯只读消费，任何落盘仍仅经 onlyoffice-editing 既有编辑链发生。〔快照 #10〕
- **REQ-C04**：非 Office 格式（PDF/Markdown/图片等）的预览数据应全部来自既有文件与分片查询能力（原文件下载、分片查询、切片图片），本链不新增文件读取面。〔快照 #7/#8〕

## 约束 {#constraints}

- **转换耦合（已裁决的对价）**：docx 转换借页使摄入管线的 docx 路径运行时依赖 Document Server 可用性；REQ-B03 的降级语义为硬性约束，任何实现不得让转换故障升级为摄入失败。转换调用的超时预算与启停配置在契约/设计钉住（本档不锁数值）。〔快照 #4〕
- **锚定查询形态**：锚定数据按来源逐条现拉（每条一次小查询，面板并发数上限归前端档），不做批量端点、不做缓存。〔快照 #4/#15〕

## 验收清单 {#acceptance}

- [ ] pptx 新摄入后各分片 pageNumber = 幻灯片序号、pageRange 同值（REQ-B01）
- [ ] docx 新摄入（Document Server 可用）后分片 pageNumber 按转换分页填充（REQ-B02）
- [ ] docx 转换失败/超时：受影响分片 pageNumber 为空、摄入成功完成、流程无中断（REQ-B03）
- [ ] PDF 分片页码与现状一致（回归基线零漂移）（REQ-B04）
- [ ] 无页概念格式 pageNumber 为空；excel_row 以 Sheet 序号占位的行为不变（REQ-B05）
- [ ] 重新分片后新分片获得页码；对存量文件无任何批量回填行为（REQ-B06）
- [ ] 本链 git diff 中 schema.sql 与 SchemaInitializer 零变更（REQ-B07）
- [ ] 锚定查询返回全文/页码/标题三要素，无页码文件返回空值不报错（REQ-A01）
- [ ] 失效索引查询得业务错误，同文件其他来源查询不受影响（REQ-A02）
- [ ] 非 KB 成员与文件已删场景拒绝语义与 onlyoffice-editing viewer 门槛一致（REQ-A03/C01）
- [ ] enabled=false 时 Office 预览不可用且为业务错误形态（REQ-C02）
- [ ] 全链检索无新端点、无新 permitAll 白名单项（REQ-C01）
- [ ] 全链检索无新 forcesave 入口、保存回调契约零变更（REQ-C03）
- [ ] 非 Office 预览数据全部来自既有文件/分片/图片查询（REQ-C04）

## 测试策略 {#testing}

经公共接口测试（分片查询、摄入管线产物、OnlyOffice 既有端点行为），优先级：

1. **docx 转换借页与降级族**（最高价值，本链唯一新增管线行为）：mock Document Server 转换边界——转换成功分页映射正确、转换 HTTP 失败页码留空且摄入完成、超时留空且摄入完成、大文件转换不阻塞队列；验证pageNumber/pageRange 落库值。
2. **pptx 幻灯片序号落库**：多页 pptx 各分片页码与幻灯片序号一致；单页与空文件边界。
3. **页码回归族**：PDF 分片页码与既有行为逐字段一致；excel_row Sheet 序号占位不变；md/txt 分片页码恒空。
4. **锚定查询失败族**：失效索引（重分片后旧索引/父分片格式/已删分片）业务错误；非成员/文件已删拒绝语义与 viewer 门槛对齐。
5. **HITL 人工确认**：真实 Document Server 面板中 docx 高亮与滚动定位的端到端效果；docx 转换分页与 OO 预览渲染分页的一致性抽样（超长表格文档重点）；历史消息（重分片漂移后）的降级体验。

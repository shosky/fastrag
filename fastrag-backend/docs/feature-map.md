# Feature Map — FastRAG 后端特性地图（fastrag-backend）

> 由 idd-onboard 于 2026-09-21 初始化（范围 = `fastrag-backend/` 目录，Role: backend）。
> 证据来源：同日对当前 HEAD（d8f30cd）的两路实测调研（控制器全量计数 / 逐模块 LOC / 4ed27bb→HEAD 漂移归因 / git 60 天热度），特性聚类沿用 2026-09-16 全仓接入时经确认的 18 项决议（2026-09-21 刷新复核维持成立）。
> Chain status 取值：`shape → spec → design → contract → tdd → implement`，暂停时标 `blocked`。
> 证据分层：CERTAIN = 代码直接可观测；INFERRED = 由结构强推断，需阶段末向用户确认；GAP = 代码外信息，不臆造。
> 上位地图：~~[../../docs/feature-map.md](../../docs/feature-map.md)~~（⚠ 根 `docs/` 树已于 2026-09-21 被并行活动删除——legacy 99 篇、上位 feature-map/README/conventions、iam-frontend.md、根会话归档随之丢失，回收站无记录，恢复线索仅 IDEA Local History 或外部备份；链内 ADR/上位文档一律只引要点编号）。
>
> **链产出（2026-09-21 起，idd-onboard 批量链构建，2026-09-24 完成）：** **全部 18 项特性**五阶链文档产出完毕，落本目录 `{spec,design,contract,tdd,implement}/` + 契约共享文件（`contract/interfaces.md` 1709 行 18 章 / `contract/data.md` 1451 行 18 章）；tdd 均为测试设计，**红绿循环未实施**（执行待用户指令）。链构建过程核实登记代码缺陷/债务 **40+ 项**（含多项「必失败 DDL」「零消费死表」「占位引擎」级发现），并勘误地图多处记载（详见各特性条目 ⚠ 标注与 implement 文档 Deviations、会话归档）。

## 模块地图（实测，~68.9k LOC / 15 Maven 模块 / 55 控制器）

```
fastrag-backend
├── fastrag-common      公共：ApiResponse/PageResult、BusinessException、GlobalExceptionHandler、@Loggable（1.1k）
├── fastrag-security    JwtAuthFilter、ApiTokenAuthFilter、@KbAuth KB 级 ACL 切面、KbAccessChecker、OnlyOfficeJwtUtil（0.9k）
├── fastrag-infra       Milvus / MinIO / Neo4j(GraphStore 唯一实现，启动 fail-fast) / RabbitMQ / 邮件（2.5k；Redis 无封装，各模块直连）
├── fastrag-ai          AI 能力层：LLM / Embedding / Rerank / ASR / OCR / Layout（Ollama 兼容网关 WebClient）（2.4k）
├── fastrag-modules/
│   ├── fastrag-iam         2.6k  认证/用户/角色/权限/组织/API Token（7 控制器）
│   ├── fastrag-knowledge   23.6k 知识库核心：文件/解析/分片/AI分片/OnlyOffice/问答对/发布管理（14 控制器，最大）
│   ├── fastrag-retrieval   3.5k  检索 + 查询增强 + 检索日志 + 更新提醒（1 控制器）
│   ├── fastrag-graph-eval  5.0k  图谱 + 基准 + 评测（3 控制器）
│   ├── fastrag-publish     1.0k  版本流转 + 审核工作流（2 控制器）
│   ├── fastrag-application 3.4k  应用/应用配置/对话/工作流（4 控制器）
│   ├── fastrag-agent       8.8k  智能体运行时：Engine+Middleware+State+Docker 沙箱（3 控制器）
│   ├── fastrag-tools       8.9k  工具 / 技能(文件化) / MCP / 外部数据库（4 控制器）
│   ├── fastrag-platform    2.8k  模型管理/系统配置/字典/敏感词/术语/查询规则/上传（8 控制器，含 UploadController）
│   └── fastrag-operation   2.1k  运营分析/审计/反馈/数据挖掘（9 控制器）
└── fastrag-bootstrap   启动 + SchemaInitializer（幂等增量 DDL，替代 Flyway）（0.5k）
```

---

# 特性清单（26 项 = 2026-09-16 决议 18 项 + 2026-09-25 新增 #19 new-conversation + 2026-09-26 新增 #20 qa-generation + 2026-10-14 新增 #21 conversation-trace + 2026-10-30 新增 #22 widget + 2026-11-19 新增 #23 source-preview + 2026-11-28 新增 #24 scan-chunking + 2026-11-29 新增 #25 ingest-resilience）

## 1. IAM 认证与账号权限 — iam

- **代码证据：** `fastrag-modules/fastrag-iam`（7 控制器：Auth、ApiToken、KbAcl、Org、Permission、Personnel、Role，端点 ~40）+ `fastrag-security`（JwtAuthFilter、ApiTokenAuthFilter、KbAuthAspect、KbAccessChecker、OnlyOfficeJwtUtil）；表 sys_user/sys_role/sys_permission/sys_org/sys_api_token/kb_acl 等 13+
- **可能 REQ 区域：** 密码+验证码+微信扫码登录、注册/重置密码、RBAC（角色-权限-菜单/API 三层，权限页勾选驱动）、组织树、人员管理、KB 级 ACL（owner>editor>viewer）、API Token
- **Depends on:** 无（全系统前提）
- **Shared by:** 全部其余 17 项特性（JwtAuthFilter + @KbAuth 两层消费）
- **Depth signal:** 2.6k LOC + security 0.9k；60 天热度 70 次变更（第 2 位；根仓 09-16 版记 87，原口径不明 ‹GAP›）；登录方式 3 种
- **Priority:** 高（依赖根）
- **Chain status:** implement（文档链齐，2026-09-21）— spec（由上位仓搬入；上位副本已随根 docs/ 树删除丢失）/ design / contract（共享文件 `## iam` 节，6 接口）/ tdd / implement 五阶齐备；tdd 为测试设计，红绿循环未执行。前端链另起（iam-frontend.md 已丢失，待前端文档树重建）。pending：14 条 INFERRED 已全部代裁闭环（2026-09-24：R1 深证/R2 现状/R3 实证/R4 决议；搬入复核差异清单已逐条裁决，均在 `spec/iam.md`）

## 2. 知识库管理 — kb-core

- **代码证据：** KbController(`/api/kb`)、KbCategoryController、KbTagController（均在 fastrag-knowledge）；表 kb/kb_category/kb_tag/kb_tag_relation/kb_listener*；kb_* 表 38 张的主干
- **可能 REQ 区域：** 知识库 CRUD 与分类/标签、知识库列表分页、工作台聚合入口
- **Depends on:** iam（KbAcl）
- **Shared by:** 其余全部知识域特性
- **Depth signal:** knowledge 模块 23.6k 中的 CRUD 基座
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：5 INFERRED + 2 GAP 已代裁闭环（2026-09-24）；登记缺陷 3 项：usage_count 虚增 / data.sql:535 种子引用不存在列 / graph_auto_build 双源不一致）

## 3. 解析策略 — parse-strategy

- **代码证据：** ParseStrategyController(`/api/kb/{kbId}/parse-strategies` + resolve/conflicts)、ParseStrategyMetaController、ParseStrategyTemplateController；表 kb_parse_strategy/kb_compliance_rule；测试 StrategyConfigResolverTest、ParseStrategyServiceImplTest；上位文档 ADR-0001（绑定变更必须重切）
- **可能 REQ 区域：** 策略 CRUD/设默认/模板、扩展名自动匹配（Auto Match）、文档级覆盖、绑定-重切一致性（ADR-0001）、冲突检测；已知缺陷信号：字段必填性三层不一致、死配置
- **Depends on:** kb-core
- **Shared by:** file-ingestion、chunk-management、ai-chunking（advanced JSON 参数链）
- **Depth signal:** 3 控制器 + 2 篇研究文档指出契约不一致
- **Priority:** 高（摄取前置）
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：4 INFERRED + 5 GAP 已代裁闭环（2026-09-24）；已证实「三层必填不一致」「死配置 kb_compliance_rule」两项缺陷信号，另登记 javadoc 四层 vs 实现两层）
- **excel_row 增量链（2026-11-03~04）**：Excel 按行切片五阶贯通且红绿循环已执行——grill 裁决 14 项落 CONTEXT.md 四词条 → spec §4.8 REQ-H01~H13 → design 新建 [modules/parse-strategy.md](modules/parse-strategy.md)（IF-006~008 + 缝 4 表格切片方式）+ [adr/0012](adr/0012-excel-row-slice-at-parse.md)（解析期装配、豁免原子溢出）→ contract 深化三单元 + [interfaces.md](../interfaces.md) v1.1.0（API-013~015 + ERR-PS-* 四码）→ [tdd §5](tdd/parse-strategy.md) 增量切片 S7~S11 → implement（2026-11-04）：ExcelRowSlicer + parseExcelContent excel_row 分支 + validateExcelRowParams 三入口 + structuralChunk excelRowMode（忽略 tableMode/切片独占/零 overlap/豁免溢出）+ parse() REQ-H09 守卫，新增/扩展测试 7 类 39 例；**knowledge 模块全量回归 217/217 零失败（BUILD SUCCESS）**；实现偏差 7 条记录于模块 Logic 节；前端交付（2026-11-10，fastrag-frontend 3 文件，vue-tsc 全绿零新增错误）：types/knowledge.ts（第六类型 excel_row + ExcelRowConfig + 卡片元信息/默认值）、parse-strategy.vue（第六张「按行切片」卡片 + 表头三参/切分行数表单 + 提交前置校验 + excel_row 下隐藏 tableMode + normalize 空守卫）、StrategyChangeDialog.vue（文件级面板 excel_row 选项按文件扩展名守卫 + 四参面板 + 保存校验 + 漂移回落 rule_fixed）；遗留：QA 回退通道守护与零 DDL 对账未自动化（理由见模块 Logic Deviations）、真实环境联调待执行

## 4. 文件上传与摄取流水线 — file-ingestion

- **代码证据：** FileController(`/api/kb/{kbId}/files`，**26 个端点**：上传/处理/重试/回收站/复制/移动/下载/markdown 读写/metadata/tags/preview/strategy)、UploadController(`/api/upload`，实际位于 platform 模块)、IngestionConsumer（RabbitMQ `fastrag.ingestion.queue`）、`parser/`（DocumentParserImpl、MediaExtractor/FFmpeg、8 格式解析：PDF/DOCX/PPTX/XLSX/文本/图片 OCR/音频 ASR/视频双路）、StorageServiceImpl(MinIO)；近期漂移：IngestionConsumer 接入 OcrNoiseFilter（嵌入图片 OCR 文本行级清洗）；测试 19 个（parser/ 为主）
- **可能 REQ 区域：** 两阶段上传（MinIO+pending→MQ 异步）、8 格式解析、降级策略、回收站、Markdown 持久化、OCR 噪声清洗
- **Depends on:** kb-core、parse-strategy、fastrag-ai（ASR/OCR）、infra（MinIO/MQ）
- **Shared by:** chunk-management、ai-chunking、onlyoffice-editing、knowledge-graph、retrieval
- **Depth signal:** 全仓第一热度（knowledge 模块 60 天 218 次变更）；26 端点最大控制器
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：8 INFERRED + 6 GAP 已代裁闭环（2026-09-24）；登记 enableGraphBuild javadoc 失真、kb_file 4 个无写入方字段）

## 5. 分片管理 — chunk-management

- **代码证据：** ChunkController(`/api/kb/{kbId}/chunks` CRUD+batch-delete+count)、`chunking/`（ChunkingServiceImpl、ParentChunkAssembler、TableModeIgnore）；表 kb_chunk（父子两级，含 title/heading_path 结构感知字段）；测试 ChunkingServiceImplTest、ParentChunkAssemblerTest
- **可能 REQ 区域：** 分片 CRUD/批量删除、父子分片装配（子片召回/父片上下文）、分片查看与手工编辑、重新分片（Re-chunk）
- **Depends on:** file-ingestion、parse-strategy（ADR-0001 绑定一致性）
- **Shared by:** retrieval（向量源）、knowledge-graph（抽取源，经 ExtractionUnitAssembler 重组）、ai-chunking（落库目标）
- **Depth signal:** kb_chunk 为检索最小单元；上位文档 rag-chunk-recall-enhance.md 指出截断召回问题
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：4 INFERRED + 2 GAP 已代裁闭环（2026-09-24）；新登记 DDL 双处漂移：idx_content_fulltext 仅在 SchemaInitializer、schema.sql 缺失）；**2026-11-29 增补 REQ-CT-* 表格整片阈值（grill 批次 1 → implement ✅）**；**2026-11-30 增补 REQ-CR-01~08 LLM 合理性审查（解析产物级 3.5 步：预筛四类 + LLM 批审 + 允许删改留痕 + 双层开关 + 失败不阻断 + 载荷 v4，implement ✅：SanityReviewServiceImplTest 9 例 RED→GREEN，全量 348→374 零回归）**；**2026-11-30 增补 REQ-CT-05~07 跨页续表合并 + 表格行豁免页眉脚清理 + 载荷 v3（implement ✅：CrossPageTableMergeTest 7 例 RED 6→GREEN，全量 348/348 零回归；设计自裁记 modules Deviations，可推翻）**——spec §4.8 REQ-CT-01~04（快照见根 CONTEXT.md，ADR-0012 豁免维持）+ 代码三落点（ParseStrategyConfig chunk.tableKeepWholeChars 默认 5000 零 DDL / StrategyConfigResolver setIfPresent 映射 / ChunkingServiceImpl handleAtomicOverflow min(阈值,护栏20000) 判定，splitTableByRow 行组边界丢行顺手修复守恒登记 Deviations）+ TableKeepWholeTest 9 例 + ExcelRowChunkingTest 对照口径更新；knowledge 全量回归 334/334 BUILD SUCCESS 零回归（基线 325 + 新增 9）；owner 双档 hash/check/budget/index 门禁自跑；**2026-12-01/02 增补（扫描件表格质量治理，诊断增量 + grill 全链，用户「idd完整走完」链授权）**——REQ-CT-08 overlap 表格豁免（flushWithOverlap 文本↔文本播种，TableOverlapExemptionTest 2 例）+ REQ-CT-09 合并容噪（页码残迹越过+删除，CrossPageTableMergeTest 11 例含容噪 4 例）+ REQ-SC-E05 E04 反斜杠残缺门放宽（OcrMarkdownArtifactTest 7 例）+ REQ-SC-G01~G04 灰区 LLM 边界裁决（BoundaryMergeJudge/advisor 织入，GrayZoneBoundaryMergeTest 8 例）+ REQ-SC-H01/H02 采样确定性（temperature=0）与引擎槽位排查（OcrServiceBodyTest 2 例）+ REQ-CR-09~12 残渣表格重构（SanityReviewServiceImplTest 14 例）+ sanity-enabled/llm-merge-boundary-enabled yml 双开 + 载荷 v6/v7（REQ-SC-D10 第四/五次执行）；**knowledge 全量 397/397 BUILD SUCCESS 零回归**；MinerU llm_cell_merge 蓝图与四层管线对照归档（design/chunk-management.md 2026-12-02 自裁节）；低置信检索侧处置/HTML 硬识别/表名单位入片登记 backlog

## 6. OnlyOffice 在线编辑 — onlyoffice-editing

- **代码证据：** OnlyOfficeController(`/api/kb/{kbId}/files/{id}/onlyoffice/` config/forcesave/raw/callback)、OnlyOfficeService(+Impl)、fastrag-security 侧 OnlyOfficeJwtUtil（callback 免鉴权面）；docker-compose `onlyoffice-docserver:8.3.3`（:8082）
- **可能 REQ 区域：** 文档在线渲染/编辑、强制保存回调→重分片、JWT 回调鉴权、OO 插件选区桥（插件源码在前端仓 `public/onlyoffice-plugin/`）
- **Depends on:** file-ingestion（MinIO 原文件）、iam（回调 JWT）
- **Shared by:** ai-chunking（选区桥是其分片输入手段）
- **Depth signal:** 独立外部集成（Document Server）+ 安全敏感（callback 免鉴权面）
- **Priority:** 中高
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：5 INFERRED + 7 GAP 已代裁闭环（2026-09-24）；登记安全债务 5 项：callback key=null 容忍通过、raw 不校验 url key、角色解析近似、下载 URL 无 SSRF 白名单、jwt-enabled 开发态 false）

## 7. AI 分片 — ai-chunking

- **代码证据：** AiChunkController（`/api/kb/{kbId}/files/{id}/ai-chunk/` stream(SSE)/layout(SSE)/ai-chunk-preview/ai-chunk-apply/image-ocr）、AiChunkServiceImpl；近期漂移：PDF 段落装配改进（PdfLayoutAnalyzer +49 / DocumentParserImpl +40，新增 PdfParagraphAssemblyTest +88）；上位文档 design/ai-chunk-preview-semantic.md、pdf-overlay-box-accuracy.md 等
- **可能 REQ 区域：** OCR 解析→结构级跨页合并→段落对齐模型→LLM 自动/手动分片→应用落库；区域框选（跨页拖拽/自动翻页/扫描件 OCR/图片直达分片）；以用户确认边界为唯一事实源替换落库
- **Depends on:** file-ingestion、chunk-management（替换目标）、onlyoffice-editing（INFERRED：office 文档选区桥）、fastrag-ai（OCR/LLM）
- **Shared by:** 无下游（末端加工流）
- **Depth signal:** **全仓最热单一目录**（前端 detail/components 60 天 45 次变更）；最近有效 commit 均为此特性
- **Priority:** 高（最高热度）
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：6 INFERRED + 2 GAP 已代裁闭环（2026-09-24）；一处旧设计与实现冲突已按代码仲裁——表格原子不可切）

## 8. 问答对管理 — qa-pairs

- **代码证据：** QaPairController(`/api/kb/{kbId}/qa-pairs` CRUD+confirm+import)、QaImportController（模板下载）；表 kb_qa_pair
- **可能 REQ 区域：** QA 对 CRUD、Excel 批量导入、确认生效
- **Depends on:** kb-core
- **Shared by:** retrieval（INFERRED：QA 对是否参与召回未见独立端点，需确认）
- **Depth signal:** 小（2 控制器）
- **Priority:** 低
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：4 INFERRED + 3 GAP；裁决历史疑问——QA 对参与召回（检索链 qa 通道加权 0.3）；登记 6 债务含孤儿 QA 对缺陷）

## 9. 检索与查询增强 — retrieval

- **代码证据：** RetrievalController（15 端点：search/kb chunks count/query suggest/expand-synonyms/query-rules apply/graph expand/logs CRUD/update-remind 全套）、RetrievalServiceImpl（Milvus+MySQL LIKE 混合+Rerank；graph 通道降级容错 `graphHits` 空回退 + `graphChannelDegraded` 记账）、QueryEnhanceServiceImpl；测试 RetrievalServiceImplTest、QueryEnhanceServiceImplTest；已知 stub 缺陷：查询改写执行引擎（上位文档 research/query-rewrite-analysis.md 指出字段契约断裂）
- **可能 REQ 区域：** 混合检索（向量+关键词+重排）、查询改写/同义扩展（仅消费启用词条）/规则应用、检索日志与分析、更新提醒
- **Depends on:** chunk-management（向量）、fastrag-ai（Embedding/Rerank）、platform-config（query_rule 表、term 启用状态）
- **Shared by:** app-center（对话检索，真实注入消费方）、knowledge-graph（expand）；~~benchmark-evaluation~~（⚠ 2026-09-24 裁决勘误：评测自带精简检索管线直连 Embedding/Milvus/Rerank，不经本特性——见 #11）
- **Depth signal:** 3.5k LOC；上位质量提升系列文档 5 篇聚焦于此
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-21；红绿循环未执行；pending：8 INFERRED + 7 GAP 已代裁闭环（2026-09-24）；stub 债务代码实证 8 项：query_rule 零消费、LLM 重排=topK 截断、suggest 占位、更新提醒无调度器等）

## 10. 知识图谱 — knowledge-graph

- **代码证据：** GraphController(`/api/kb/{kbId}/graph` 15 端点：data/stats/search/labels/index build+retry+replay/rank/settings/merge-candidates/merge)、GraphBuildConsumer（MQ `fastrag.graph-build.queue` 并发 5；2026-09 重写：单元化抽取/端点确定性 ID/实体向量回填）、infra GraphStore 接口 + Neo4jGraphStore（**唯一实现，ADR-0002 已落地**：MysqlGraphStore 已删，`neo4j.enabled` 开关移除，Neo4j 启动 fail-fast；接口含 mergeEntity/findMergeCandidates/孤儿清理/实体向量检索与跨分片框架关系补边）；表 kb_graph_* **4 张**（index/stitch/unit/merge_audit——后 3 张为 ADR-0002 后新增，DDL 已于 2026-09-21 补入 init-scripts/schema.sql 与 SchemaInitializer 一致；⚠ 旧记 11 张含已删除的 MySQL 图表 4 张与不存在表，链构建时实测勘误）；`chunking/ExtractionUnitAssembler`（~500 字分片→~2000 字符抽取单元）；`EntityNameGuard` 实体名清洗闸门 + `EntitySimilarity` 向量余弦合并候选；`graph_auto_build` 默认 1；测试 13+（6 个 util 测试 + GraphBuildConsumerPromptTest/UnitTest + GraphServiceImplOrphanFilterTest 等）
- **可能 REQ 区域：** 三元组抽取（单元化）→Neo4j 构建（异步 MQ）、图谱查询/扩展/PPR rank、实体合并与审计、索引重建/replay 零成本重建、mention 三表质量防线、OCR 噪声过滤入图防线
- **Depends on:** chunk-management、fastrag-ai（LLM 抽取/Embedding）、infra（Neo4j/MQ）
- **Shared by:** retrieval（graph expand）、benchmark-evaluation
- **Depth signal:** 5.0k LOC；60 天 74 次变更（第 3 位）；文档最密集的特性（上位 9 篇）；**4ed27bb→HEAD 漂移主战场**（ADR-0002 收尾 + 单元化抽取 v1.2 + 合并治理）；已知历史质量问题（59% 孤立节点）→ 治理线已落地
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：2 INFERRED + 4 GAP；⚠ 勘误：kb_graph_* MySQL 表实测 **4 张**（index/stitch/unit/merge_audit），本条目旧记 11 张含已删/不存在表；新登记：GraphController 15 端点无 @KbAuth、合并审计表零消费（REQ-D05 契约先行欠账）、kb_graph_index.settings 升级库漂移；⚠ 2026-09-27 新登记缺陷（已修复待随下次重启生效）：upsertUnitRow 的 INSERT 不防同槽位竞态（构建内重试复用旧 row 引用或重切后自动重建并发时，二次 INSERT 撞 kb_graph_unit.uk_unit 中断整文件构建）——已改为撞键降级按槽位更新；当日诱因=重切触发自动重建 + 图谱 LLM 未配置（解析策略 LLM 不在线）致单元批量失败进入重试路径）

## 11. 评测与基准 — benchmark-evaluation

- **代码证据：** BenchmarkController(`/api/kb/{kbId}/benchmarks` CRUD+generate)、EvaluationController(list/get/status/run/delete)、EvaluationExecutionHelper(@Async)；表 kb_benchmark*/kb_evaluation*；测试 BenchmarkResponseParserTest 等 6 个 util 测试
- **可能 REQ 区域：** 基准集管理 + LLM 生成问题、评测运行（异步）、评测结果
- **Depends on:** retrieval、knowledge-graph
- **Shared by:** 无明显下游
- **Depth signal:** graph-eval 模块一半；@Async 异步执行
- **Priority:** 中
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：5 INFERRED + 4 GAP；⚠ 仲裁：评测不走 RetrievalService，自带精简检索管线直连 Embedding/Milvus/Rerank；新登记 schema.sql 4 表同文件双份 DDL、retrieval_metrics JSON/TEXT 双处漂移）

## 12. 发布、版本与知识审核 — publish-review

- **代码证据：** PublishController（版本 CRUD+transition、reviews 提交/approve/reject）与 LogController 在 fastrag-publish（含 aspect）；PublishManageController（publish history/plans/strategy-effect/online+offline-version/reset-configs/reset/update-logs）在 fastrag-knowledge；表 kb_version/kb_publish_history/kb_publish_plan/kb_reset_config/kb_review_* 4 张/kb_update_log；platform 侧 ConfigManageController 的 review-flow/publish-settings 配置端点
- **可能 REQ 区域：** 版本快照与流转（草稿→发布→下线→回滚）、定时发布计划、审核工作流（提交/批准/驳回）、知识库重置
- **Depends on:** kb-core、file-ingestion（INFERRED：版本快照粒度）、platform-config（审核开关）
- **Shared by:** app-center（INFERRED：应用发布记录 app_publish_record）
- **Depth signal:** 后端分散在 2 模块 3 控制器（1.0k）；前端 7 页成族但为孤儿路由（完成度存疑，见上位地图）
- **Priority:** 中
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：3 INFERRED + 5 GAP；两项遗留 INFERRED 升 CERTAIN：版本快照=纯元数据计数不快照内容、审核开关后端零消费无 gate；登记 8 债务：10 端点无 @KbAuth、流转无状态机校验、版本号并发重号、定时发布无执行器、scheduledAt/scheduledTime 字段名失配（前端 PublishPanel.vue:239 vs KbPublishPlan.java:29）致 scheduled_time 亦恒 NULL——2026-09-24 裁决新证）

## 13. 工具 / 技能 / MCP / 外部数据库 — tools-skills-mcp

- **代码证据：** ToolController（CRUD+toggle+test-proxy+api-config+upload+import-json）、SkillController（**18 端点**：文件树/文件 CRUD/依赖/作用域/分享）、McpController（**17 端点**：parse-url/refresh/tools 增删改测）、DbInstanceController（tables/test-conn/**query 直接执行 SQL**/sync）、`executor/`(HttpToolExecutor 等)、`mcp/McpProtocolClient`、`skill/`（AccessManager/DependencyValidator/MarkdownParser）；表 tool*/skill*/mcp_*/db_* 10 张；测试 **14 个（全仓最多）**
- **可能 REQ 区域：** HTTP 工具注册与代理测试、文件化技能（Markdown+frontmatter）、MCP 服务（stdio/SSE）与工具发现、外部 DB 挂载与 SQL 查询（安全面：直接执行）
- **Depends on:** iam
- **Shared by:** app-center（四类绑定 app_tool/skill/mcp/db_binding）、agent（工具执行）
- **Depth signal:** 8.9k LOC；测试最全（⚠ 勘误：实测 16 测试类 137 用例，旧记 14）；SkillController 实数 24 端点（javadoc 记 18）
- **Priority:** 高（是应用/智能体的能力底座）
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：8 INFERRED + 3 GAP；登记：SkillAccessManager 零生产调用（可见性未接线）、SkillMapper 查错列名静默失效、MCP 客户端注释失真（实为 Streamable HTTP）、stdio 仅拒绝桩；⚠ 2026-10-06 技能域专项 grill 新登记 14 项缺陷（运行时断链 D1/D6/D7/D12、安全 D3/D4/D5、未接线 D2/D9/D14、一致性/性能 D8/D10/D11/D13），四批 16 项裁决全部 resolved，修复方案见 [docs/plan/skill-runtime-remediation.md](./plan/skill-runtime-remediation.md)；✅ **修复已实施（同日 /idd-implement M1~M3 TDD）**：14 项缺陷全部修复 + 3 死代码删除（AgentExecutor/SkillToolExecutor/SkillReadonlyBackend 族）+ DDL 双处对齐（新增 SkillDdlParityTest 守护）+ 审计 12 埋点；质量门 = 全仓 16 模块 mvn test BUILD SUCCESS（tools 19 类 226 用例 / agent 160+11skip / application 76，修复前基线全绿零回归）；实现记录见 [implement/tools-skills-mcp.md](./implement/tools-skills-mcp.md) 与 [implement/agent.md](./implement/agent.md) 2026-10-06 增量节；契约偏离（REQ-B05/E01/E02/E04）已登记 implement 文档待下次契约同步。注：SkillAccessManager 零调用与 Mapper 错列名两项旧登记已随 M3-1 消解）

## 14. 模型与平台配置 — platform-config

- **代码证据：** ModelController（CRUD+test-chat/embedding/rerank+import+presets）、ConfigManageController（**~30 端点**：系统 config CRUD/默认值/导入导出/发布与审核开关/安全策略/发布策略/模型训练）、DictionaryController、SensitiveWordController（+模板+批量导入+`checkInput/filterOutput`）、TermController（术语库+启用状态+updateLib）、QueryRuleController、NotificationController、UploadController（`/api/upload`）；表 model/model_training/model_test_report/model_call_log/sys_config(+history)/sys_dictionary/sensitive_word/term_*/query_rule/sys_notification/sys_security_policy/sys_publish_strategy；测试 4 个；近期漂移（数据治理三族）：term_record.status（expandSynonyms 仅消费启用词条）、字典真实字段落库（label/enabled/remark/sort_order，自述此前为硬编码假值）
- **可能 REQ 区域：** 模型接入与连通性测试、系统参数配置、字典/敏感词/术语/查询规则四类数据治理、通知中心
- **Depends on:** iam
- **Shared by:** retrieval（query_rule、term）、fastrag-ai（model 表动态路由）、publish-review（审核配置）、app-center（敏感词过滤）、file-ingestion（上传端点）
- **Depth signal:** 2.8k LOC；64 次变更（60 天第 4）；上位已知缺陷文档 1 篇（假成功缺陷部分修复）
- **Priority:** 中高
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：10 INFERRED + 9 GAP；⚠ 勘误：UploadController 实为单阶段品牌图上传非两阶段；新登记重磅缺陷：model_call_log DDL status 列重复定义（该 CREATE 在 MySQL 必失败）、model 表 context_window/enable_thinking DDL 双处漂移、resetToDefault 死逻辑、train/test 假成功族未修）

## 15. 应用中心 — app-center

- **代码证据：** AppController（CRUD+templates+run）、**AppConfigController（~60 端点，全后端最大配置面**：basic/memory/output/dialog/background/prompt/summary/max-steps/max-turns/retry/max-tokens/triggers+test+run/global-policy 三类/五类绑定/发布记录/dialog-tests CRUD+export/optimizations CRUD+apply+analyze）、AppChatController（**SSE chatStream** + sessions/messages/feedback）；AppServiceImpl 对话输入/输出接敏感词安全过滤（`isSafetyEnabled` 应用级开关，消费 platform 敏感词服务）；表 app_* 22 张；测试 AppConfigIntegrationTest、AppConfigServiceTest 等 3 个
- **可能 REQ 区域：** 应用 CRUD/模板、对话配置全家桶、知识库/工具/技能/MCP/数据库五类绑定、触发器与全局策略、对话测试与优化建议、SSE 对话与会话管理、应用发布、输入/输出安全过滤
- **Depends on:** iam、retrieval、tools-skills-mcp、platform-config、workflow、agent（⚠ 2026-09-24 裁决：耦合度已由 agent/app-center 两链实证厘清——AppServiceImpl:665 经 fakeRun 走 AgentEngine、AppConfigServiceImpl 触发器为占位不调引擎；此句保留为依赖表述）
- **Shared by:** agent（运行入口之一）、operation（chat_session 分析）
- **Depth signal:** 3.4k LOC + 60 端点配置面；50 次变更（60 天）
- **Priority:** 高
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：13 INFERRED + 3 GAP；登记：listConversations 违反 PageResult 宪法（返 {total,items,page,size}）、tokenCount 全链无生产者恒 0、AppDialogOrchestrator ~600 行零测试覆盖、触发器 test/run 为命中计数占位、app.org_id 仅 SchemaInitializer 运行时增补）

## 16. 工作流编排 — workflow

- **代码证据：** WorkflowController（**~35 端点**：CRUD+publish、nodes 增删改移/properties/dimension/test、execute、test-cases、templates、debug、optimizations、migrations、monitor）；表 workflow/wf_node/wf_template/wf_test_case/wf_debug_log/wf_monitor_data/wf_optimization 7 张；上位文档 bpm-design.md（85KB：画布编排/状态机/NodeExecutor）
- **可能 REQ 区域：** 工作流 CRUD/发布、画布节点编排（LLM/检索/重排/模板/代码/条件/起止）、执行与调试、测试用例、监控
- **Depends on:** platform-config（模型）
- **Shared by:** app-center（绑定）
- **Depth signal:** 35 端点 vs 前端仅 1 页（**API 明显超前于 UI**）；⚠ 链已定性（CERTAIN）：执行引擎/调试/监控为**占位**（execute 恒返回硬编码完成态），管理面真实落库；~~`fastrag-bpm` 无 pom 死目录~~（已删除，2026-09-24）
- **Priority:** 中
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：0 INFERRED + 6 GAP——已代裁闭环（2026-09-24）；新登记：data.sql:581 wf_optimization 种子列错位必失败、九权限键种子无消费方、读端点要求 edit 权限）

## 17. 智能体运行时 — agent

- **代码证据：** AgentController（CRUD+default）、AgentConfigController、AgentRunController（runs 创建/取消/**SSE events**/active_run）、`executor/AgentEngine+AgentExecutor`、`backend/`、`context/`、`middleware/`（链式中间件）、`state/`、`event/RunEventPublisher`（⚠ 链勘误：实为本地内存 Map+TODO，非 Redis pub/sub；getEvents 零消费方）；表 agent/agent_run/sandbox_config（⚠ agent/agent_run DDL 仅 SchemaInitializer，schema.sql 缺失；sandbox_config 已双处同步）；测试 20+ 个类 148 用例
- **沙箱实装（2026-09-28，五环链闭环）：** ~~`sandbox/SandboxService` 降级桩~~已删除，实装为沙箱模块族——`sandbox/config/`（SandboxConfigStore：sandbox_config 表 CRUD/校验链/凭据引用/指纹/验证/库存/总开关三级取值）+ `sandbox/SandboxLifecycleService`（(userId,sessionId)→实例绑定落 Redis 无 TTL、acquire 四路径、空闲回收 TTL 1800s、孤儿对账 grace 600s）+ `sandbox/SandboxExecutionService`（7 动作+附件暂存+技能物化+降级三分支）+ `sandbox/provider/`（三适配器缝：Docker=Engine API 直连〔ADR-0006〕、Cube/E2B 预留 UNSUPPORTED）+ `SandboxWorkspaceLayout`（/workspace 布局）+ `EndpointDialGuard`（SSRF 防护）；旧容器内 HTTP 协议废止；集成用例需 Docker daemon（无环境守护跳过 11 条）；遗留：Cube/E2B 控制面接线、app.sandbox_config_id 注入（app-center 链）、fastrag-tools Mcp/Skill 两个测试类既有失配（requireManage 无安全上下文，非沙箱引入）
- **可能 REQ 区域：** 智能体 CRUD/默认智能体、运行（创建/取消/事件流）、中间件链（总结/技能/数据库）、多后端沙箱（配置/绑定/生命周期/降级）、上下文构建
- **Depends on:** tools-skills-mcp（工具/技能执行）、fastrag-ai、platform-config（模型）、Docker daemon（沙箱后端，运行期可选降级）
- **Shared by:** app-center（INFERRED：应用↔智能体调用关系）
- **Depth signal:** 8.8k LOC；架构最独立（Backend+Graph+Middleware+State）；39 次变更（60 天）；前端管理面缺失（INFERRED，见上位地图）
- **Priority:** 中高
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：8 INFERRED + 6 GAP；⚠ 勘误：RunEventPublisher 实为本地内存 Map+TODO 非 Redis pub/sub；⚠ **agent/agent_run 表 DDL 完全缺失于 schema.sql**（仅 SchemaInitializer，硬约定违规）；「应用↔智能体」升 CERTAIN：AppServiceImpl:665 以 fakeRun 走引擎；登记编排层仍用 @Deprecated 旧执行器）

## 18. 运营分析与系统监控 — operation-analytics

- **代码证据：** 9 控制器：HomeController(工作台聚合)、AnalyticsController(kb 分析)、AuditLogController、SysLoginLogController、UnifiedLogController、ChatSessionController、FeedbackController（CRUD+statistics+overview+reply）、DataMiningController（CRUD+run）、ModelMonitorController(overview)；表 chat_session/data_mining_task/user_feedback/sys_audit_log/sys_operation_log/sys_login_log；@Loggable+AOP（common）、SysAuditLogEventListener
- **可能 REQ 区域：** 工作台/主页聚合、知识资产分析、模型监控、用户反馈管理、问答明细、检索日志分析、FAQ/多轮/意图分析、数据挖掘任务、审计三日志
- **Depends on:** 全域（只读消费各域日志与业务表）
- **Shared by:** 无
- **Depth signal:** 2.1k LOC + 9 控制器；52 次变更（60 天）；上位已知缺陷：分页违规 + SQL 拼接 bug（research-operation-pages.md）
- **Priority:** 中低
- **Chain status:** implement（文档链齐，2026-09-23；红绿循环未执行；pending：8 INFERRED + 4 GAP；缺陷信号核实：分页违规=UnifiedLogService 返 IPage 全后端唯一、SQL 拼接=org_id 裸拼+LIMIT 拼接；⚠ 勘误：sys_operation_log 表不存在（三日志=audit/login/kb_log）；chat_session 零写入方为死表；DataMining run 为模拟执行）

## 19. 会话中心与新建对话 — new-conversation

- **代码证据（复用面）**：AppChatController / AppServiceImpl 对话编排与会话账本（app-center 域，旧通道废弃保留）、app_conversation / app_conversation_message 表、model 表路由；对齐目标 WeKnora v0.8.2 sessions 体系（internal/types/session.go SessionLastRequestState:334-347、routes_chat.go:53-82 会话路由组）——本特性为新增行为面（直聊/请求态/会话中心/消息引用），非既有代码重写
- **可能 REQ 区域：** 新建对话与会话中心（按用户全量+置顶+来源标记）、会话请求态（最后输入范围持久化与恢复）、知识库直聊（不挂应用对话、内置缺省、敏感词默认开）、应用预设挂载（App 降级为会话旋钮、范围来源互斥）、LLM 起标题、停止生成、清空/批量删除、消息引用落库（历史可回看）
- **Depends on:** iam（JWT/API Token）、kb-core（KB ACL viewer 逐 KB 校验）、app-center（编排器/会话账本复用）、platform-config（model 路由）、retrieval（检索消费）
- **Shared by:** 无（终端消费特性；fork/rewind、会话附件为其登记的后续扩展）
- **Depth signal:** 2026-09-25 grill 全 5 批 resolved（21 项裁决，`fastrag/.tmp/idd-new-conversation-grill-decisions.md`）；对比调研 [docs/research/weknora-vs-fastrag.md](./research/weknora-vs-fastrag.md)
- **Priority:** 高
- **Chain status:** implement ✅（后端 2026-09-25 M1+M2 全量落地：**模块测试 71/71 绿**（新增 38），[implement/new-conversation.md](./implement/new-conversation.md) 含双入口执行核/解析器/会话中心/控制器与 Deviations 5 条；Tracer Bullet 全链断言零检索/固化/引用投影。遗留：tools 模块 13 个存量测试失败与本特性无关。前端：代码交付 ✅（vue-tsc 零新增错误），contract/ui.md 与 tdd 未做；**联调待启**）

## 20. 问答对提炼 — qa-generation

- **代码证据（复用面）**：kb_qa_pair 表（source=ai/status=draft 预留，QaPairController `/api/kb/{kbId}/qa-pairs`）、qa 召回通道（RetrievalServiceImpl.java:798-839，权重 0.3）、kb_file.processing_mode=qa 预留枚举（KbFile.java:58，消费端无实现 = qa-pairs spec REQ-E03 GAP，本特性清偿）、IngestionConsumer 解析后自动触发先例（:495-510 graph-build）、LLM 生成完整 QA + 防御解析先例（BenchmarkGenerationHelper/BenchmarkResponseParser）、任务状态表先例 kb_graph_index（schema.sql:219-233）
- **可能 REQ 区域**：手动触发（单文件/列表/批量三入口共用参数对话框：条数/自定义指令/replace·append/模型）、qa 模式摄入后自动触发（上传时参数文件级持久化）、父分片粒度 LLM 提炼（prompt 三约束锚定原文）、质量闸门（归一化去重+长度护栏，零额外 LLM 成本）、审核与召回准入（AI draft 确认后才召回——修订 qa-pairs REQ-D04 为 `source='manual' OR status='confirmed'`）、任务状态轮询（每文件一份最新记录）、源分片溯源与悬空降级
- **Depends on:** chunk-management（父分片）、qa-pairs（kb_qa_pair 与确认状态机）、file-ingestion（qa 模式摄入挂钩）、fastrag-ai（LLM）、platform-config（model 表路由）
- **Shared by:** retrieval（召回准入规则变更）、operation（INFERRED：提炼量统计）
- **Depth signal:** 2026-09-26 grill 四批 14 裁决（D1-D14）+ 配置入口 P1-P6 全部已决，落 `fastrag/.tmp/idd-qa-generation-grill-decisions.md`；对比调研 WeKnora——其 Doc2Query 只生成问题不生成答案，本项目做完整问答对
- **Priority:** 中高
- **Chain status:** implement ✅（2026-09-26 spec→design→contract→tdd→implement 五阶同日贯通，2026-09-27 前端 P1-P6 补齐：**模块测试 38/38 绿**（QaGenerationServiceImplTest 27 / QaGenerationConsumerTest 5 / IngestionQaHookTest 3 / QaRecallAdmissionTest 3）+ knowledge/retrieval/bootstrap 全量回归 65 测试类零失败；前端 7 文件（api×2 函数 / QaGenerateDialog 新组件 / chunks·FileTable·FileManager·FileUploader·QaPanel 接线），vue-tsc 触碰文件零新增错误；[implement/qa-generation.md](./implement/qa-generation.md) 含代码文件树/逻辑流/7 条 Deviations/前端交付表；DDL 双处同步（kb_qa_generation_task + kb_qa_pair.source_chunk_id + kb_file.qa_generation_config）。遗留：真库行为级验收 5 项（事务回滚/三分支行级/级联/DDL 对账/真实时钟清扫）与前后端联调待执行）

## 21. 对话审计 — conversation-trace

- **代码证据（复用面）**：LLM 调用单点 LlmService（全系统 12 入口收敛；对话主路径 streamChatWithTools，LlmService.java:283；现状仅 SLF4J debug 级打印零落库）、工具执行单点 AgentEngine.executeTool（:929，toolCallRecords :243/:473 已就地收集参数/输出/耗时——agent REQ-E08）、双对话入口汇聚 AppServiceImpl.executeDialog（:471）、app_conversation_message 已有 content/thinking_content/tool_calls JSON 列、RunEventPublisher 事件易失 60s 清理（agent REQ-D01/D02）、审计范式先例 @Loggable→AOP→异步落表→UnifiedLog、model_call_log 半死表（读端 ModelMonitor 活跃零写方）
- **可能 REQ 区域**：引擎级逐步埋点（每 LLM 调用/工具调用一行落表 agent_step_log）、traceId 关联与助手消息 trace_id 列回填、内容增量存+双截断护栏（工具原始输出 32KB/LLM 增量 64KB）、run 终态批量写+失败吞错（对齐 NFR02）、operation 只读三级查询（审计列表/会话多轮/步骤时间线）、管理端权限+org 过滤、180 天留存+定时清理任务交付
- **Depends on:** agent（引擎埋点+实体）、new-conversation/app-center（会话账本关联+编排器传会话标识）、iam（管理端鉴权）、operation（只读查询端）
- **Shared by:** 无（终端可观测性特性；会话属主自看、辅助 LLM 调用留痕为其登记的后置扩展）
- **Depth signal:** 2026-10-14 grill 四批 17 项代裁（D1-D17），落 `fastrag/.tmp/idd-conversation-trace-grill-decisions.md`；已知边界：query_kb 占位桩断链（KbOperationServiceImpl.java:49）不归本特性修，审计如实记录
- **Priority:** 中高
- **Chain status:** design（2026-10-15：design 成稿 [modules/conversation-trace.md](./modules/conversation-trace.md)（新布局 docs/modules/，IF-001 采集器/IF-002 重放组装）+ [adr/0008-trace-engine-capture-batch-persist](./adr/0008-trace-engine-capture-batch-persist.md) + [adr/0009-trace-incremental-step-protocol](./adr/0009-trace-incremental-step-protocol.md)；contract.md Modules 图建立；strict 零新增。待 /idd-contract）

## 22. 应用对话 Widget — widget

- **代码证据（复用面，绿地特性零存量）**：`tool_result.data` 结构化通道（AgentEngine.java:438-441 structured→SSE data 键、:470-478 toolCallRecords 落库——历史回放零新列）、前端 toolDisplay.ts 工具名→专用渲染器路由先例（DatabaseQueryTable/KnowledgeChunksList）、renderMarkdown 单源消毒渲染（markdown.ts:26 DOMPurify）、五类绑定表惯例（app_*_binding + AppConfigController `/{appId}/<type>` 四动词 :90-130、权限 app:edit）、条件工具注册双先例（query_kb 经 KnowledgeBaseMiddleware:59-92 中间件 add / install_skill 恒注入+条件剔除 AgentEngine:995-1014）、ToolExecutorFactory 四型含 builtin（ToolExecutorFactory.java:32-37）、SkillDataInitializer.java:49 / McpBuiltinSeeder.java:38 启动幂等播种先例、Skill.java:32-104 JSON 列 JacksonTypeHandler 惯例、sandbox_config 属主隔离范式、双通道 SSE 单执行核（AppChatController.java:49 + SessionCenterController.java:89 → AppServiceImpl.executeDialog:471）、AppChatRequest 仅 query+sessionId（AppChatRequest.java:15-21）
- **可能 REQ 区域**：Widget 资产 CRUD（widget 表三件套 JSON + 三档结构校验 + 属主隔离 + 内置模板播种/复制）、第六类绑定（app_widget_binding + 候选口径 + 上限 10 + enabled 开关）、对话协议（render_widget 内置工具 + WidgetMiddleware 清单注入 + tool_result.data 传输 + widgetAction 回传合成可见消息 + 交互窗口/alwaysEnabled + 快照内嵌历史回显 + widgetId∈绑定集合 fail-closed）、组件子集 19 个 + 模板 DSL（JSON 树 + {{var}} 插值）+ 渲染器架构（toolDisplay 路由 + fail-soft + 消毒三闸）+ 动作三枚举、工作台三页（列表双 tab/新建/编辑三 tab+预览）+ 状态矩阵
- **Depends on:** app-center（绑定面与编排链复用）、agent（工具执行缝与 middleware）、iam（登录/权限/属主）；前端复用 conversation 渲染链（MessageBubble/ToolCallRenderer/toolDisplay/markdown 单源）
- **Shared by:** 无（终端交互特性；工作流通道、可视化拖拽编辑器、自然语言生成 Widget、文件导入导出、组件扩展、分享治理为其登记的后续扩展）
- **Depth signal:** 2026-10-30/31 grill 六批 29 项裁决 + 批次 7 授权代裁 5 项，共 34 项全部锁定，决策快照落根 CONTEXT.md「Widget 特性决策快照」#1-34；对标腾讯云 ADP Widget（用户提供的官方需求文档）；四场景 = 澄清询问/过程反馈/信息确认/结果展示
- **Priority:** 中高
- **Chain status:** contract（2026-10-31：design 成稿 [modules/widget.md](./modules/widget.md)（IF-004/IF-005，widget 包落 fastrag-application、WidgetMiddleware 落 fastrag-agent order=14、render_widget 独立 type="widget"）+ [modules/widget-frontend.md](./modules/widget-frontend.md)（WidgetCardRenderer 唯一渲染入口）+ [adr/0010](./adr/0010-widget-tool-channel-snapshot-protocol.md) + [adr/0011](./adr/0011-widget-template-dsl.md)；contract 成稿 [interfaces.md](./interfaces.md)（API-001~012 + ERR-WG-* 六码声明 + 共享类型 TS IDL）+ [ui/ui.md](../ui/ui.md) widget 三节 + IF-004/005 深化（边界/并发/生命周期语义）；widget 范围 check 零 error。tdd 成稿（2026-10-31）：[tdd/widget.md](./tdd/widget.md)（后端 S1~S9 切片 ~45 用例：三档校验逐档/生命周期/播种幂等/绑定上限/协议装配/render_widget 执行链/回传推进/快照守恒/双处双端守护，全 AFK）+ [tdd/widget-frontend.md](./tdd/widget-frontend.md)（前端 S1~S9 切片：转换点/守护与降级/交互窗口/回传链路/工作台/绑定面板/历史同构/浏览器条件/HITL 走查）；红绿循环已执行（2026-10-31 /idd-implement）：后端 widget 包 20 文件 + 集成 9 处 + DDL 双处 + 测试 8 类 50 断言（application+agent 全量回归 BUILD SUCCESS 零回归）；前端 28 文件（19 组件/渲染器/三页/绑定面板/回传链路/导航接线）+ 测试 9 文件（vitest 24 文件 200/200、vue-tsc 零错误）；module 双档 logic/trace/code 落档（Deviations 5 条含 resolveSnapshot 签名修订）。遗留：真实联调（后端 8081+模型+绑定资产，前端 S8 浏览器路径/S9 走查同批）。链状态：implement ✅（联调待启））

## 23. 来源预览 — source-preview

- **代码证据（复用面）**：会话中心来源折叠块与 420px 抽屉（SourcesBlock.vue 双形态：流内 SourceItem 含 content / 历史 MessageReference 投影 conversation.ts:47-55）、jumpToChunk 分片定位约定（SourcesBlock.vue:88-93，chunkId={fileId}_chunk_{index}）、OnlyOffice config 签发/raw/callback/JWT 全套（onlyoffice-editing 链，REQ-A01~E06）、useOnlyOffice composable（scrollToPage/highlightText 封装）与 OnlyOfficeViewer.vue 精简覆盖清单（选区桥不复用）、DocumentPreviewPanel chunks 视图、pdfjs-dist 依赖 + AiChunkPdfOverlay.vue PDF.js 先例、KbChunk pageNumber/pageRange（PDF 页感知 KbChunk.java:49-50）、PDF 页标记管线（DocumentParserImpl.java:143-155 → ChunkingServiceImpl.java:784-804）、docx POI 流式解析无页码（DocumentParserImpl.java:689）、流内 sources 提取与 references 落库（AppServiceImpl.java:866-920/972）
- **可能 REQ 区域**：锚定数据（参考段落锚定=分片全文+页码，预览按引用索引现拉、流内/历史同源、零新端点）、解析管线页码富化（PDF 现状保留 / pptx 幻灯片序号 / docx 经 Document Server 转换服务借分页+失败留空降级 / 其余格式留空 / 存量不回填 / 零 DDL）、预览服务语义（复用 OO config 鉴权面、预览纯只读、零新端点零新免登录面零新保存入口）
- **Depends on:** new-conversation（消息引用与流内 sources 数据源）、onlyoffice-editing（config 签发与免登录面复用）、file-ingestion（解析管线与转换借页落点）、chunk-management（分片查询与重分片语义）
- **Shared by:** 无（登记后续：runtime.vue 接入、PDF 文本搜索高亮、按条目分色高亮）
- **Depth signal:** 2026-11-19 grill 五批 15 项裁决全部锁定，决策快照落根 CONTEXT.md「知识来源预览决策快照」#1-15；对标 WeKnora 知识来源溯源预览
- **Priority:** 中
- **Chain status:** implement ✅（2026-11-19/20 五阶段连推 grill→spec→design→contract→tdd→implement：文档链见上；红绿循环已执行——后端 IF-012 PageAnchorEnricher（OO 转换借页客户端+PDFBox 逐页文本+窗口评分保守映射+硬降级）落 fastrag-knowledge parser 包、IngestionConsumer「4.8 页码富化」步接入、ChunkingServiceImpl REQ-B05 页码 Integer 化修正、application.yml onlyoffice.convert.* 四键；测试 S1~S6 全绿 33 用例（转换四分支降级/pptx 页码/回归族/管线装配真库/锚定现状断言/零面守护），**knowledge 模块全量 254/254 BUILD SUCCESS 零回归**；前端 SourcePreviewPanel/OnlyOfficePreviewLite/PdfPageViewer/helpers + preview-highlight 插件（callCommand+Builder API 着色，三级降级）+ SourcesBlock 收编改造与接线，vitest S1~S7 全绿 65 用例，**全仓前端 281 用例仅 2 失败且为 widget 链基线既有**（stash 对照实证）、vue-tsc 零错误；实现记录见 modules/source-preview.md 与 modules/source-preview-frontend.md #logic/#trace/#code（Deviations：窗口评分替代前缀探针/REQ-B05 历史偏差修正/pptx 页码为既有行为仅补锁定测试/宿主 curl 转换 503 异常登记）。遗留：**S7/S8 HITL 人工项**（真转换端到端+转换分页与 OO 渲染一致性抽样+DS 停机降级体验+真面板高亮走查+响应式/键盘走查，需起 DS 容器与真实文档同批执行）；真实联调（后端 8081+前端 3000+真文档）待用户启动）

## 24. 扫描件分片治理 — scan-chunking

- **代码证据（落点）**：MediaExtractor.extractPdfImages 过滤链与 collectImageBoxes 渲染位置采集（MediaExtractor.java:353-470，底图规则追加位；既有过滤规则 :389-425）、parsePdf 双遍解析/扫描页 OCR 兜底/页眉脚双链路清理（DocumentParserImpl.java:140-249，OCR 装配 :229 / 几何装配 :231 / OCR 清理分支 :192-209）、assemblePageNodes 行装配与 flushParagraph（:384-506，续行合并落点）、stripHeadersFooters 跨页频次法 n<2 跳过（:551-553，位置兜底落点）、stripRowHeaderFooters 几何行序+12%/87% 双口径（:328-371，同源阈值出处）、终结符标点集合同族 isPdfTitleLikeLine（:617-630）、IngestionConsumer parse 调用点与 4.5 音频切片/4.6 PDF 图片/4.8 页码富化步编号惯例（IngestionConsumer.java:182-186/:293-316/:318-392/:505-537）、FileServiceImpl 永久删除 MinIO 清理链（:582-616，缓存 purge 前置位）与 replaceOriginalFile（:290-324，内容替换自然换键）、ParseOptions 八字段（ParseOptions.java:19-34）、ParseResult 白名单字段形态（ParseResult.java——pdf 无 images/segments、video/audio 仅 segments、docx/pptx ParseImage.data 携带 byte[] 故不入白名单）、ai-chunking 扫描底图 ≥85% 同源先例（AiChunkServiceImpl.java:368）、MinIO JSON 缓存先例 layout.json 版本门禁（AiChunkServiceImpl.java:580-583/:713-716/:744-760）
- **可能 REQ 区域**：扫描底图跳过（≥85% 渲染覆盖率、判定失败放行不阻断、真实内容图口径不变、四行为仅新摄入与重分片）、OCR 续行合并（终结符宽集合/无终结符页内并入/连字符无空格拼接/几何链路 paraGap 不动）、扫描页页眉脚位置兜底（<2 页启用 12%/87% 口径、≥2 页频次法不变）、解析产物缓存（键=SHA256+八字段+llmModel、命中跳过解析、旁路降级永不阻断、pdf/video/audio 白名单、内容替换自然失效、删除 best-effort 清理、零 DDL）
- **Depends on:** file-ingestion（解析管线落点）、chunk-management（分片消费）、parse-strategy（ParseOptions 与策略配置）
- **Shared by:** 无（重分片编排 chunk-management 与 AI分片为其受益者，本体不改）
- **Depth signal:** 2026-11-27 grill 四批 14 项裁决锁定，决策快照落根 CONTEXT.md「扫描件分片治理决策快照」#1-14；对标 Docling 段落重建与扫描件治理业界口径
- **Priority:** 中
- **Chain status:** verify ✅（2026-11-28：全链 grill→spec→design→contract→tdd→implement→verify 收口，verify 阶段 fresh evidence 全部自跑——红绿循环产物按 [tdd/scan-chunking.md](tdd/scan-chunking.md) 重跑：S1 底图跳过（ScanBaseImageFilterTest 7 用例）、S2 续行合并（LineJoiningTest 8 用例，S2.6 joinSep 双样本钉住）、S3 页眉脚兜底（HeaderFooterFallbackTest 6 用例）、S4+S5 缓存三态与键矩阵（ParseArtifactCacheTest 14 用例）、S6 管线装配+零面守护（IngestionScanChunkingPipelineTest 8 + ScanChunkingZeroSurfaceGuardTest 3）——**46 用例全绿**；**knowledge 模块全量 303/303 BUILD SUCCESS 零回归**（既有 257 + 新增 46；implement 期记录 304 为多记 1 口径误差，@Test 静态计数 303 实证，测试面本身零回归）。门禁自跑：owner 四档 scoped strict+baseline 0 error（spec/modules/adr 三档路径 0、tdd 仅 DOC001 注册债）+ budget exit 0 + hash 三档现值校验 0 change；raw strict 全仓 819 error（133 文件，ID002/SSOT001/FMT001/FMT006/COV001/COV006 等存量环境债）中链文档路径仅 tdd DOC001 ×1、spec/modules/adr 三档 0 error、COV 链债 0。链一致性走查 PASS：REQ-SC-A02 判定失败放行（MediaExtractor.isScanBaseImage catch→warn+false）、REQ-SC-D05 写失败不置错误终态（IngestionConsumer 双重 try/catch warn）、joinSep 双样本与 design 规则一致（LineJoiningTest :192-210）、ADR-0014 五条决策↔ParseArtifactCacheImpl 逐项对齐（键 parse-cache/{fileSha256}/{optionsModelHash}.json/白名单 pdf+video+audio 类扩展名/v1 版本门禁/三操作恒不抛出/purge 回源前缀清理）；tdd S2.6 样例已回改对齐 design joinSep（断词样本补空格可观测+完整词样本，吞词修复 Out-of-scope 标注）。实现记录见 [modules/scan-chunking.md](./modules/scan-chunking.md) #logic Deviations 与 #code（12 文件映射）。遗留：**S7 HITL 3 项**（真实扫描件端到端——双重入库观感/续行合并语义/页眉脚准确率抽检，需真 OCR 引擎与真件同批执行，待用户环境，source-preview #23 同款口径不阻塞链验收）；全仓 raw strict 存量债挂账（819 项，strict+baseline 口径 179 项 baselineable:no——ID002 76/SSOT001 76/FMT001 26/DOC001 1，非本链引入，待用户裁决）；tdd DOC001 注册债（docs/tdd 不在 idd 注册宇宙，随全仓债一并裁决）；测试环境需 JDK 17（JAVA_HOME 默认 JDK 8 时 surefire fork class 版本不匹配失败，环境项非产品缺陷）；2026-11-29 **S7 HITL 部分执行 + /idd-diagnose 增量**——用户实跑 20 页部令扫描件重分片（生产日志 + 27 分片实证）：REQ-SC-A01 双重入库修复生产生效（baseImage=20 全跳过、零图片分片），降级语义全线成立（RabbitMQ 超时 sync 兜底/缓存 miss 回退/无错误终态）；同时暴露三联缺陷（DeepSeek-OCR Markdown/LaTeX 伪影穿透→真标题漏判+文本污染、条级硬换行段首行假标题×5 进 headingPath、标题栈塌陷→第三/五章嵌套为第二章之子）→ /idd-diagnose 修复（stripOcrMarkdown 归一化 / isOcrTitleRow 编号白名单收窄 / titleLevel 中文映射，主循环与合并豁免两处同断）+ spec 增补 REQ-SC-E01~E03 + 反馈环 OcrMarkdownArtifactTest（生产同款 OCR 文本 RED 3/3→GREEN 3/3，7s 确定性）+ knowledge 全量 306/306 零回归。S7 计分：双重入库 ✓；段落语义/页眉脚待修复后重跑同件复验。跨页断句不合并的设计代价显性化，选择性跨页合并登记后续复盘）；2026-11-29 **批次 5 增量闭环（WP1，两份真件 S7 证据 → 快照 #15-18）**——spec 增补 REQ-SC-E04（多行 LaTeX array 归一化：跨行 \[...\] 解包 + \begin{array}/\end{array}/\hline 剥离 + \\→换行 + underline 解包，保守门防误伤）/REQ-SC-B05（选择性跨页合并：前页末行无终结符且后页首行非结构行 → 后页前导行并入前页、页号归前页，修订快照 #5 页内边界）/F 组 REQ-SC-F01~F03（previewChunks 接入解析产物缓存——白名单格式且文件绑定策略时 load/store、键参数与摄取对齐、processing_config 覆盖项异键属正确 miss；缓存日志可判别——对象不存在 INFO/真故障 WARN/store 成功 INFO；OCR 表格分片低置信标记 {"ocrTableLowConfidence":true} 经 kb_chunk.extraction_result 既有列零 DDL）；代码落点 DocumentParserImpl（stripOcrMarkdown E04 扩展 + mergeOcrPagesAcrossPageBoundary + ocrPageNumbers 填充）/ParseArtifactCache（supports 白名单外露 + F02 日志判别 + 载荷 ocrPageNumbers 投影）/FileServiceImpl.previewChunks（缓存接入）/IngestionConsumer 4.2（标记）/ChunkData+StorageServiceImpl（extractionResult 内存承载与透传）；新增用例 OcrMarkdownArtifactTest E04/B05 ×2 + ParseArtifactCacheTest 载荷往返 ×2 + FileServicePreviewCacheTest ×4；定向 49/49 全绿 + knowledge 全量回归 314/314 零回归（基线 306 + 新增 8）+ 门禁 hash/check/budget/index 自跑）

## 25. 摄取编排韧性 — ingest-resilience

- **代码证据（落点）**：MessagePublisher.isRabbitMqAvailable（MessagePublisher.java:66-78，createConnection 检查）/publishIngestion 内联兜底两分支（:80-103，卸载落点）/publishGraphBuild 同模式（:105-134，范围外——消费端线程非 HTTP 关键路径）/publishQaGeneration 无兜底（:143-153，qa-generation 链既有裁决）；RabbitMQConfig 队列/模板 bean（RabbitMQConfig.java:32-85，执行器 bean 落点）；application.yml spring.rabbitmq 块现状无 connection-timeout（application.yml:30-42，A01 配置落点）；IngestionConsumer 起跑软删检查（:147-150，只拦新消息）/存储段（:596-600，C02 落点）/异常置 failed 对照面（:692-699）；DocumentParserImpl.parsePdf 逐页循环（DocumentParserImpl.java:155-186，C01 单页粒度落点）；DocumentParser 三 overload（DocumentParser.java:16-22，abort 谓词 overload 增补位）；FileServiceImpl 触发链 process（:160-213）/saveFileStrategy 原子保存重切（:576-580，ADR-0001 对照面）/reChunkFile 触发（:820）与 getProcessingStatus（:830-840 + FileController.java:345-347）；执行器歧义证据：fastrag-agent AsyncConfig agentTaskExecutor（AsyncConfig.java:32-41）+ Spring Boot 默认 applicationTaskExecutor/taskScheduler 并存——显式限定 bean 依据
- **可能 REQ 区域**：连接检查快速失败（connection-timeout 3s 生效面：检查+监听重连、健康 MQ 零影响回归）、sync 兜底卸载（兜底提交执行器、触发接口受理返回、拒绝/异常不丢任务终态可观测、processing-status 复用零新端点）、僵尸摄取止损（解析页循环单页粒度 deleted_at 检查、存储前检查、「已删除-跳过」终态不置错误）
- **Depends on:** file-ingestion（消费/编排宿主）、scan-chunking（IngestionConsumer 双链宿主；IF-013 解析产物缓存与其正交无关）
- **Shared by:** 无（publishGraphBuild / publishQaGeneration 不改）
- **Depth signal:** 2026-11-29 grill 批次 1 五项裁决锁定（用户应答全按推荐），决策快照落根 CONTEXT.md「摄取编排韧性术语与决策快照」#1-5；触发证据 2026-11-29 生产日志——MQ 不可达期 POST /strategy 67s（21s 连接检查 + 46s 内联摄取）超前端 30s 超时 + 僵尸摄取实证（软删后 OCR ~19 页白烧）
- **Priority:** 中
- **Chain status:** implement（2026-11-29 红绿循环完成：SPEC-INGEST-RESILIENCE REQ-IR-A01~A02/B01~B03/C01~C03 八条 + ADR-0015 受理语义新篇；落点 application.yml connection-timeout=3000 单键、MessagePublisher.publishIngestion 两兜底分支卸载 offloadIngestion（受理返回，ADR-0015 执行面）、RabbitMQConfig ingestionFallbackExecutor bean（core=1/max=2/queue=8 + CallerRunsOrThrowOnShutdownPolicy——implement 修补：JDK 原生 CallerRunsPolicy 在 executor shutdown 时静默丢任务违反 B02，S2.4 判别面实证抓出后落子类，饱和回退内联行为零变化）、DocumentParser 5 参 BooleanSupplier overload + ParseAbortedException + parsePdf 页循环单页粒度止损、IngestionConsumer 两阶段 deleted_at 检查 + skipped 终态（progress=0 + stage="file deleted, ingestion skipped"）；publishGraphBuild/publishQaGeneration 零变更。测试：infra 新建测试树（pom 补 spring-boot-starter-test）MessagePublisherResilienceTest 11 用例（1 用例 @Tag("integration") @Disabled 随 S5 HITL）全绿 + knowledge IngestionResilienceTest 7 用例/IngestionResilienceZeroSurfaceGuardTest 4 用例全绿；回归 knowledge 325 全绿（基线 314 + 新增 11，零回归）+ 整仓 test-compile 零错误；tdd 预估 stub 补桩面实况为零（三测试类均真 DocumentParserImpl 或不触达 parser，Deviations 记录）；**verify ✅（2026-11-29，WP2c，链验收 PASS）**：fresh evidence 全自跑——测试重跑 infra `Tests run: 11, Failures: 0, Errors: 0, Skipped: 1`（1 用例 @Disabled 为 S1 黑地址 SYN 实测，随 S5 HITL）+ knowledge `Tests run: 325, Failures: 0, Errors: 0` BUILD SUCCESS 零回归（IngestionResilienceTest 7 + IngestionResilienceZeroSurfaceGuardTest 4 在位全绿）；门禁：owner 三档 scoped strict+baseline 0 error（spec/modules/adr；tdd 仅 DOC001 注册债豁免）+ hash dry-run 0 change + budget exit 0；raw strict 全仓 820 error（134 文件，ID002 76/SSOT001 76/FMT001 26/FMT006 85/COV001 168/COV006 172 等存量环境债）中 #25 链路径仅 tdd DOC001×1、spec/modules/adr 三档 0、COV 链债 0（触链 COV001/003/005/006 均为零）。链一致性走查 PASS（file:line）：REQ-IR-A01↔application.yml:39 connection-timeout: 3000；B01/B02↔MessagePublisher.java:101-136 offloadIngestion 两兜底分支（MQ 不可达 + 发布失败）执行器提交受理返回、拒绝族 catch 回退内联 + RabbitMQConfig.java:107-135 ingestionFallbackExecutor core=1/max=2/queue=8 + CallerRunsOrThrowOnShutdownPolicy（shutdown 抛 REE 同径收口）；B03↔FileController.java:345-347 processing-status 既有端点复用零变更（守护用例 4 绿：零 DDL/零新端点/配置单键/四键结构）；C01↔DocumentParserImpl.java:180-183 页循环单页粒度谓词 + dispatch :144 直通重抛 + DocumentParser.java:39-42 default 委托 overload + IngestionConsumer.java:206-219 就地捕获（先于重试环）；C02↔IngestionConsumer.java:610-615 存储前二次检查零写入；C03↔markSkipped :946-950 skipped 终态非错误族（progress=0/stage 字面值）+ 谓词自身故障降级 :925-938（conventions §3）；ADR-0015 五项裁决（卸载受理返回/执行器显式限定 bean/饱和与 shutdown 拒绝回退内联不落错误终态/MQ 健康路径零变更/publishGraphBuild 同模式不改）逐项对齐实现。E04 检查点（scan-chunking 域遗留验证，单列不影响本链判定）：stripOcrMarkdown 直探生产 array 形态 2/2 绿——\begin{array}/\end{array}/\hline/\\/\[/\]/列 spec 零残留、数据行与正文保留、保守门零误伤，第三份真件疑点不复现（probe 档案 .idd/verify/2026-11-29-ingest-resilience/evidence/e04-probe.log，临时探测类已删）。遗留：**S5 HITL 4 项**（真 MQ 抖动演练——停 MQ 受理返回/3s 快速失败观感/恢复重连/饱和退化，scan-chunking S7 同款口径不阻塞链验收）、S1 黑地址集成用例 @Disabled（随 S5）、全仓 raw strict 存量债挂账（非本链引入，待用户裁决））

---

# 跨特性共享代码

| 共享层 | 位置 | 消费方 |
|---|---|---|
| 统一响应/异常/分页 | fastrag-common（ApiResponse、PageResult、GlobalExceptionHandler：业务错误=HTTP 200 + body.code） | 全部 55 控制器 |
| JWT + KB ACL | fastrag-security（JwtAuthFilter、ApiTokenAuthFilter、@KbAuth 切面、KbAccessChecker） | 全部 /api/kb/** 端点 |
| AI 能力层 | fastrag-ai（Llm/Embedding/Rerank/Asr/Ocr/Layout，Ollama 兼容网关 WebClient；EmbeddingService 含瞬态错误 3 次重试） | file-ingestion、ai-chunking、retrieval、graph、benchmark-eval、agent、tools |
| 存储抽象 | infra MilvusService/MinioService/GraphStore(Neo4j 唯一实现，fail-fast)/RabbitMQConfig/MessagePublisher | file-ingestion、chunk、retrieval、graph |
| Redis 直连 | 无 infra 封装，散布 8 处（security/iam/retrieval；⚠ agent RunEventPublisher 经链勘误为本地内存 Map，不计入） | 会话、ACL 缓存 |
| SchemaInitializer | fastrag-bootstrap（幂等增量 DDL）+ init-scripts/schema.sql 全量 | 全部表结构（2026-09-21 已对齐图谱表） |

# 孤儿代码（不隶属任何特性，链外）

- ~~`fastrag-modules/fastrag-bpm/`（无 pom 空目录 + target 残留 137 个陈旧 .class）、`infra/redis|mysql`、`retrieval/engine`、`common/dto|model`、`common/resources`、`security/{handler,resolver}`、`security/src/test` 空包链、`application|platform|publish|tools/model`、`knowledge/{event,manager}` 等 **16 个空目录**~~ **已清理（2026-09-24，A 类纯死物处置）**：bpm 整目录删除（0 git 追踪、0 pom 引用）、空包全删（`fastrag-security/src/test/java` 按 Maven 惯例保留空壳）；`scripts/dbg-pdf-render.mjs`（0 字节）与 `scripts/merge-mapping.cjs`（引用已删文档）一并删除
- init-scripts 中 user_favorite/user_follow/user_recent_visit/user_workspace_layout 4 表**无 Java 实体**（DDL-only 预留，未清理——随下一批迁移脚本处理）
- ~~schema.sql 尾部 4 张已废弃 MySQL 图表 CREATE 与迁移脚本矛盾~~ **已修复（2026-09-21）**：死表 DDL 已删，3 张运行时图谱表已补入

# 优先级与建议构建顺序（依赖前置 × 热度）

```
第 1 批（依赖根）:   1 iam
第 2 批（知识基座）: 2 kb-core → 3 parse-strategy → 4 file-ingestion → 5 chunk-management
第 3 批（当前热点）: 6 onlyoffice-editing → 7 ai-chunking
第 4 批（检索质量）: 9 retrieval → 10 knowledge-graph → 11 benchmark-evaluation
第 5 批（发布治理）: 8 qa-pairs → 20 qa-generation → 12 publish-review
第 6 批（能力底座）: 14 platform-config → 13 tools-skills-mcp
第 7 批（应用层）:   16 workflow → 17 agent → 15 app-center
第 8 批（消费端）:   18 operation-analytics
第 9 批（对话交互增强）: 22 widget（依赖 15 app-center / 17 agent 前置）
第 10 批（溯源体验）:   23 source-preview（依赖 19 new-conversation / 6 onlyoffice-editing / 4 file-ingestion 前置）
第 11 批（扫描治理）:   24 scan-chunking（依赖 4 file-ingestion / 5 chunk-management / 3 parse-strategy 前置）
第 12 批（编排韧性）:   25 ingest-resilience（依赖 4 file-ingestion / 24 scan-chunking 前置）
```

规则：特性 X 的链在其依赖特性链完成前不启动（共享依赖先行）；链编排沿用上位决议（核心 8 项完整链 + 其余 shape-only），如需在普通 commit 信息中追溯：本地图证据基准为 HEAD d8f30cd。

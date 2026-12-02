---
name: Chunk Management
summary: 分片管理——五族分片算法、父子装配、分片 CRUD 与三库同步、表格整片阈值、跨页续表合并与容噪、LLM 合理性审查与残渣表格重构。
type: spec
id: SPEC-CHUNK-MANAGEMENT
status: draft
updated: 2026-12-02
hash: "30d7f393374e"
summaryHash: "30d7f393374e"
---

# 分片管理（chunk-management）— 需求规格

## 1. 特性与范围 {#scope}

分片管理特性覆盖「文档变成可检索分片」之后的全生命周期。五族分片算法（规则 / 递归 / 语义 / 时间分段 / 结构感知）把解析产物切分为知识分片。父子装配器把子分片按标题层级聚合为父分片。摄取管线把分片落库并向量化。用户通过分片接口查看、手工创建、编辑、删除（单个/批量）分片，或在策略绑定变更后对整文件重新分片（Re-chunk）。

显式排除：解析产物如何产生（归 file-ingestion 的 DocumentParser）。策略绑定与换绑校验（归 parse-strategy.ParseStrategyBindingGuard，ADR-0001）。分片向量如何被检索消费（归 retrieval）。从分片抽取图谱（归 knowledge-graph，经 ExtractionUnitAssembler 重组，本链仅在共享文件关系上交叉引用）。AI 分片的选段落库交互面（归 ai-chunking，本链只约定其写 kb_chunk 的口径）。

## 2. Out of Scope {#out-of-scope}

- **解析与格式**：PDF/DOCX/音视频等 8 类格式如何解析出文本/结构节点/时间分段——归 file-ingestion（DocumentParser）。本链只消费 `ParseResult{text, nodes, segments}`（ChunkingServiceImpl.java:31-33 输入类型 ‹CERTAIN›）。
- **策略配置的存储与合并**：chunkLength/overlap/delimiters/tableMode 等参数如何从策略 advanced JSON 合并——归 parse-strategy（StrategyConfigResolver）。本链只声明「分片算法经其读取参数」这一依赖（ChunkingServiceImpl.java:49 ‹CERTAIN›）。
- **换绑合法性**：re-chunk 请求携带 strategyId 时的归属校验、元数据接口拒绝改绑——归 parse-strategy.ParseStrategyBindingGuard（已登记于 contract/interfaces.md `## parse-strategy` 节）。本链只负责重切的物理执行（删旧分片/向量→重跑管线）。
- **检索消费**：子分片向量召回、父分片上下文组装（parent_document / window）的检索侧行为——归 retrieval（KbChunkMapper.java:40-45 的 selectByFileId 注释注明消费方为上下文组装 ‹CERTAIN›）。
- **图谱构建本身**：抽取单元重组、三元组抽取、实体合并——归 knowledge-graph。本链只负责编辑/删除分片时的图谱数据清理与增量构建消息触发（ChunkServiceImpl.java:249-269、531-553 ‹CERTAIN›）。
- **AI 分片交互面**：预览/选区/应用落库的 SSE 流程——归 ai-chunking。本链只约束其应用落库时对既有 auto 分片的替换口径与手工分片保留（AiChunkServiceImpl.java:804-835 与重分片同款清理模式 ‹CERTAIN›）。
- **QA 对**：kb_qa_pair 与分片无外键关系，QA 模式文件拒绝重切（FileServiceImpl.java:382-384 ‹CERTAIN›），QA 管理归 qa-pairs。
- **权限体系**：@KbAuth 判定协议归 iam（复用，不重新定义）。
- **parent_child 超阈值双粒度聚合（登记后续）**：TABLE 原子单元 > tableKeepWholeChars 时「子行组 + 父整表」双粒度需扩展 ParentChunkAssembler 映射语义——本链阈值变更在 parent_child 下仅达成「子片=整表 ≤ 阈值」（REQ-CT-03），双粒度聚合登记后续（2026-11-29 grill 批次 1：样本最大表 ~3K 未触发）。
- **嵌入窗口感知（v1 不做）**：按绑定嵌入模型的窗口自动适配 tableKeepWholeChars 需跨层传递 kbId/模型上下文（分片服务无此依赖），登记后续；**绑定小窗口嵌入模型时须同步调低该阈值**。
- **续页无表头的续表（登记后续）**：REQ-CT-05 要求表头一致才并，续页首行即数据（无重复表头）的表 v1 不并——需列对齐校验才能可靠判定，本链不做。
- **行组子分片的页码精度（登记后续）**：合并表超阈值行组切后，各子分片继承整表的 pageRange（如 13-15），不细化到行组所在页——行到页映射不在 DocNode 内，本链不做。
- **巨型文本未切（独立诊断）**：chunk_13 型巨型文本单片未切（同文件 ChunkingServiceImpl 的文本切分保守保留面）与表格整片阈值同文件不同行为面，走独立 /idd-diagnose，不在 REQ-CT 范围。

## 3. 领域术语 {#terms}

术语引用 `fastrag-backend/CONTEXT.md`。本特性是以下四个术语的定义主体：父子两级的语义（子分片向量召回、父分片按标题聚合作上下文）由本链的算法与装配行为落实。

- 定义主体：**知识分片（Chunk）**、**父分片（Parent Chunk）**、**子分片（Child Chunk）**、**重新分片（Re-chunk）**
- 其余引用：**解析策略（Parse Strategy）**、**策略绑定（Strategy Binding）**、**自动匹配（Auto Match）**、**AI分片（AI Chunking）**、**向量检索（Vector Retrieval）**、**抽取单元（Extraction Unit）**（交叉引用）、**Ingestion Pipeline**、**表格整片阈值（Table Keep-Whole Threshold）**（2026-11-29 增补，词条定义主体为根 CONTEXT.md，行为语义由本链 §4.8 落实）

## 4. 功能需求 {#requirements}

本特性需求统一遵循绑定-重切一致性底线：**当解析策略绑定变更时，系统必须对整文件重新分片，不允许只改绑定不重切的漂移态**（见重切编排分节）。以下按读取、生命周期、算法、编排分节。

### 4.1 分片查看与查询

分片管理页的读取面：按知识库（可选按文件过滤）分页浏览分片。系统自动探测该库处于「父子模式」还是「单层模式」——存在父分片行时按父分片分页并在行内嵌其子分片，无父分片时按扁平列表分页。同时返回整库叶分片字符总量与父分片数两个聚合指标，供管理页展示规模。单分片详情与总量计数是同域的轻量读取。

- **REQ-A01**：列表接口在知识库内存在 chunkType='parent' 行时进入父子模式（mode=parent），按父分片与「无父归属的孤立子分片」混合分页，父分片行内嵌按 chunkIndex 升序的全部子分片。〔证据：ChunkServiceImpl.java:49-87 ‹CERTAIN›〕
- **REQ-A02**：父子模式下，孤立子分片（chunkType≠parent 且 parent_id 为空，单分片章节产物）与父分片按 chunkIndex 升序混排，保持文档顺序。〔证据：ChunkServiceImpl.java:61-66 ‹CERTAIN›〕
- **REQ-A03**：列表响应携带 parentCount（父分片总数）与 tokenTotal（指定库/文件全部叶分片的字符总数，排除父分片防重复统计）。〔证据：ChunkServiceImpl.java:53-59、KbChunkMapper.java:57-60 ‹CERTAIN›；「tokenTotal 实为字符数非 token 数」——命名口径为字符长度求和 ‹CERTAIN›〕
- **REQ-A04**：计数接口返回知识库分片总数且排除父分片（父分片是上下文聚合非独立分片）。〔证据：ChunkServiceImpl.java:103-107 ‹CERTAIN›〕
- **REQ-A05**：详情接口按 id 返回单个分片；分片不存在或不属于该知识库时拒绝。〔证据：ChunkServiceImpl.java:110-119 ‹CERTAIN›；拒绝实现为 RuntimeException 走全局兜底 500 语义而非 404——登记债务，见 §5〕

### 4.2 分片 CRUD 与批量操作

用户（editor+）可手工创建分片补充内容、删除错误分片或批量清理。手工创建的分片以独立 ID 段命名并与管线自动分片区分来源，使重新分片时能识别保留；删除父分片必须级联其全部子分片；删除后其余分片的索引保持文档顺序连续。

- **REQ-B01**：手工创建分片必填文件 ID 与内容，可指定插入位置（insertAfterIndex：在该索引后插入并把后续分片索引 +1）或追加到末尾（当前最大索引 +1）。〔证据：ChunkCreateRequest.java:11-18、ChunkServiceImpl.java:133-142 ‹CERTAIN›〕
- **REQ-B02**：手工创建的分片 ID 为 `{fileId}_manual_{n}`（n 为文件内递增序号），origin=manual——与管线自动分片 `{fileId}_chunk_{index}` 隔离，避免重分片重新编号时撞车。〔证据：ChunkServiceImpl.java:144-147,163 ‹CERTAIN›〕
- **REQ-B03**：删除分片时，若为父分片则级联删除其全部子分片（MySQL 行 + Milvus 向量 + 图谱数据三处同步清理）。〔证据：ChunkServiceImpl.java:289-315 ‹CERTAIN›〕
- **REQ-B04**：删除分片后，同文件中索引大于被删索引的分片索引一律 -1 保持连续；父分片索引取首个子分片位置、不参与移位。〔证据：ChunkServiceImpl.java:317-318,395-401 ‹CERTAIN›〕
- **REQ-B05**：批量删除时仅对属于本知识库的分片生效（跨库 id 静默忽略），父分片同样级联子分片，涉及文件的 chunkCount 逐一重算。〔证据：ChunkServiceImpl.java:336-344,347-359,382-385 ‹CERTAIN›；批量删除**不**做索引重排——与 REQ-B04 不对称 ‹CERTAIN›〕〔决议 2026-09-24：按现状为准——batchDelete 全路径实读无 shiftChunkIndices 调用、无解释性注释、无测试断言，「有意保留」意图不可考，现状即事实源：批量删除后允许索引空洞，列表按 chunk_index 排序不受影响；该不对称已在契约登记为已知偏离（代裁，用户可推翻）〕
- **REQ-B06**：任一写操作（创建/更新/删除/批量删除）后，所属文件的 chunkCount 重算为该文件非父分片行数。〔证据：ChunkServiceImpl.java:188,320-321,382-385,490-500 ‹CERTAIN›〕

### 4.3 手工编辑与父子联动

分片内容与附属元数据（时间戳/页码/类型/图片键）可被手工修正；内容变化是向量重嵌入与图谱重建的触发器；父子模式下编辑子分片必须同步刷新其父分片内容，保证「父分片内容 = 子分片拼接」的一致性。

- **REQ-C01**：编辑接口按字段部分更新：content、startTime、endTime、pageNumber、chunkType、imageKeys 六个字段。〔证据：ChunkServiceImpl.java:209-220 ‹CERTAIN›〕
- **REQ-C02**：content 变更时重新生成向量并「删旧插新」替换 Milvus 中的向量；embedding 不可用时置 vectorStored=0 降级为纯文本分片，不阻断编辑。〔证据：ChunkServiceImpl.java:222-240、453-477 ‹CERTAIN›〕
- **REQ-C03**：子分片内容变更后，其所属父分片内容立即重拼（子分片内容按 "\n\n" 拼接，与装配规则一致）。〔证据：ChunkServiceImpl.java:244-247,506-524 ‹CERTAIN›〕
- **REQ-C04**：content 变更时清理该分片的图谱数据（deleteChunkGraph）、重置 graphIndexed=0 与 extractionResult，并在文件图谱开关开启时触发增量图谱构建。〔证据：ChunkServiceImpl.java:249-269、531-553 ‹CERTAIN›〕

### 4.4 分片算法族

解析产物按策略 chunk.strategy 分发到五族算法：结构感知（默认兜底）、时间分段（音视频）、递归字符、语义切片、规则分块。算法只决定「怎么切」，参数一律来自策略配置（经 StrategyConfigResolver 三层合并）；任何算法失败都不得中断摄取。结构感知算法承载结构感知细节：不可切分单元整体保留、标题层级栈、tableMode=ignore 及纯表格文档豁免。

- **REQ-D01**：策略 chunk.strategy 分发：parent_child / rule_recursive / semantic / structure_aware / rule_fixed（默认）五值；音视频时间分段优先于策略值。无节点可结构切分时回退纯文本规则分块。〔证据：IngestionConsumer.java:184-236 ‹CERTAIN›〕
- **REQ-D02**：结构感知分片将不可切分单元（表格/代码块/行内与独立公式/图片）整体保留不切断，可切分段落按 chunkLength 累积切分；超长表格按行拆分且每个子片复制表头，超长代码按函数/类边界拆分（无法按边界时按行均分），公式与图片超长保持完整。〔证据：ChunkingServiceImpl.java:851-861,957-962,1005-1039,1045-1099,1125-1216 ‹CERTAIN›〕
- **REQ-D03**：结构感知分片维护 H1-H6 标题栈（headingPath）：同级替换、更深压栈、遇浅级截断子级；分片携带所属最近标题 title 与层级路径 headingPath（"第一章 > 1.1 背景"），titlePrefix 开启时把 content 未包含的祖先标题作为 Markdown 前缀注入，使分片自包含上下文。〔证据：ChunkingServiceImpl.java:916-952,1278-1414、测试 ChunkingServiceImplTest.java:142-157 ‹CERTAIN›〕
- **REQ-D04**：标题永不独占成片（延迟合并）：标题行挂起等待下一个正文节点合并；文档以标题结尾时挂起标题独立成片输出，连续标题不丢失。〔证据：ChunkingServiceImpl.java:529-536,623-629,818-835,881-887 ‹CERTAIN›〕
- **REQ-D05**：tableMode=ignore 时跳过表格节点，但纯表格文档（Excel 类，仅 HEADING+TABLE 或含表格标题型短段落）自动豁免该配置保留表格，避免数据静默丢失。〔证据：ChunkingServiceImpl.java:794-802,839-841,968-997、TableModeIgnoreTest.java:41-94 ‹CERTAIN›〕
- **REQ-D06**：落盘的相邻分片携带 overlap 尾部延续（overlap 字符），且防 overlap≥chunkLength 死循环。〔证据：ChunkingServiceImpl.java:596-608,758-770,899-912 ‹CERTAIN›〕
- **REQ-D07**：递归字符切分按分隔符优先级逐级降级，分隔符用尽回退句子边界，最后按 chunkLength 硬切；短片段贪心合并。〔证据：ChunkingServiceImpl.java:89-130,138-226 ‹CERTAIN›〕
- **REQ-D08**：语义切片拆句后批量向量化，相邻句余弦相似度低于阈值（semanticThreshold/100）断开新片、chunkLength 为硬上限；策略级模型缺省回退 KB 级模型，无模型/embedding 失败/数量不符一律回退规则分片，不中断摄入。〔证据：ChunkingServiceImpl.java:250-346 ‹CERTAIN›〕
- **REQ-D09**：音视频 ASR 时间分段按文本长度比例线性分配每片 startTime/endTime，单段超长按句边界二次拆分。〔证据：ChunkingServiceImpl.java:363-445 ‹CERTAIN›〕
- **REQ-D10**：规则分块支持 PDF 页感知（PAGE_BREAK 标记解析页码）、图片占位符 [IMAGE:key] 提取入 imageKeys、代码围栏内不识别标题。〔证据：ChunkingServiceImpl.java:455-476,558-569,646-680 ‹CERTAIN›〕

### 4.5 父子分片装配

仅当策略为 parent_child 且解析产出结构节点时启用：子分片由结构感知分片生成，父分片在**存储层**（而非分片算法层）按标题层级聚合——因为摄取管线在分片后还会按页归并图片 OCR 分片，存储层聚合保证图片分片同样进入所属章节父分片。父分片不向量化、不参与召回，仅作命中后的上下文。

- **REQ-E01**：聚合按文档顺序扫描、连续且 headingPath（可截断到聚合层级 H1/H2/H3；auto=完整路径）相同的子分片归为同一组；headingPath 为空（文档前言）视为同一组。〔证据：ParentChunkAssembler.java:56-113 ‹CERTAIN›〕
- **REQ-E02**：每组至少生成一个父分片：内容 = 组内子分片内容按 "\n\n" 拼接；组总长超 maxParentLength 时按子分片边界二次切分为多个父分片，共享标题上下文。〔证据：ParentChunkAssembler.java:121-143,146-166 ‹CERTAIN›〕
- **REQ-E03**：父分片 id = `{fileId}_parent_{n}`，chunkIndex 取组内首个子分片位置（保证列表按文档顺序）；子分片回填 parentId；父分片 vector_stored=0、不写入 Milvus。〔证据：ParentChunkAssembler.java:146-166、StorageServiceImpl.java:282-298 ‹CERTAIN›〕
- **REQ-E04**：单分片文档（<2 片）不聚合。〔证据：ParentChunkAssembler.java:60-63 ‹CERTAIN›〕
- **REQ-E05**：图片 OCR 分片与所属章节子分片聚合进同一父分片（聚合发生在存储层的理由）。〔证据：ParentChunkAssembler.java:15-17、ParentChunkAssemblerTest.java:137-152 ‹CERTAIN›〕

### 4.6 重新分片（Re-chunk）编排

策略绑定变更（ADR-0001）后的物理执行：删除该文件既有 auto 分片及其向量 → 清空文件图谱 → 文件重置为 pending → 重发摄取消息走标准「解析→分片→向量化→存储」流水线。用户手工创建（manual）的分片跨重分片保留，保留分片在管线完成后统一对账。绑定裁决（换绑校验、元数据改绑拒绝）归 parse-strategy 守卫，本域只定义物理编排与保留语义。

- **REQ-F01**：重切前校验文件状态：回收站中 / 处理中 / QA 模式的文件拒绝重切。〔证据：FileServiceImpl.java:375-384 ‹CERTAIN›〕
- **REQ-F02**：重切删除该文件全部 origin≠manual 的分片行，并按其 embeddingId 选择性删除 Milvus 向量（不按 fileId 全删，避免误删保留的 manual 分片向量）。〔证据：FileServiceImpl.java:421-449 ‹CERTAIN›〕
- **REQ-F03**：重切保留 manual 分片：行、ID、向量原地保留不重建；文件图谱数据清空后保留分片的 graphIndexed 重置为 0，随增量构建全量重建。〔证据：FileServiceImpl.java:421-469 ‹CERTAIN›〕
- **REQ-F04**：重切把文件重置 pending/progress=0/chunkCount=0 后复用原处理配置重发摄取消息（含引擎配置快照重建）；chunkCount 先由流水线写 auto 数，完成后按 auto+manual 对账修正。〔证据：FileServiceImpl.java:471-482、IngestionConsumer.java:458-461,744-782 ‹CERTAIN›〕
- **REQ-F05**：对账把保留 manual 分片的 chunkIndex 重排到本次 auto 分片之后，避免与管线从 0 重新编号的 auto 索引交错。〔证据：IngestionConsumer.java:753-778 ‹CERTAIN›〕
- **REQ-F06**：AI 分片应用落库时对既有 auto 分片采用同款「删 auto 留 manual」替换口径（以用户确认边界为唯一事实源）。〔证据：AiChunkServiceImpl.java:804-835 ‹CERTAIN›；「唯一事实源」语义引自 CONTEXT.md AI分片词条〕

### 4.7 向量与图谱同步

分片是「MySQL 行 + Milvus 向量 + 图谱 mention」三位一体的聚合：任何产生、修改、删除分片的操作必须维持三处一致，且任何一处外部系统失败都不阻断 MySQL 主流程（降级记账）。Milvus collection 按知识库隔离（`kb_{kbId}`，连字符转下划线），向量主键与 MySQL 行主键同源（embedding_id）。

- **REQ-G01**：分片落库时向量写入按知识库隔离 collection `kb_{kbId}`（连字符转下划线），向量 id 与分片 id 一致；库不存在时幂等创建（维度取 KB 配置，缺省 1024）。〔证据：ChunkServiceImpl.java:172-175、StorageServiceImpl.java:75-81、MilvusService.java:120-204、ChunkServiceImpl.java:482-485 ‹CERTAIN›〕
- **REQ-G02**：Milvus/Embedding/图谱任一外部依赖失败：warn 记账后继续（向量缺失以 vector_stored=0 落库、图谱清理失败不回滚 DB 删除），不产生部分失败回滚。〔证据：ChunkServiceImpl.java:177-181,299-315、StorageServiceImpl.java:162-164 ‹CERTAIN›〕
- **REQ-G03**：分片索引位移导致 auto 分片 id 变化时，图谱中的 chunk 节点 id 同步改名（防 MENTIONS 悬空），向量按新 id 重嵌入重插。〔证据：ChunkServiceImpl.java:410-447 ‹CERTAIN›〕
- **REQ-G04**：新增分片（graphIndexed 未提取）在文件图谱开关开启时自动触发增量图谱构建补齐；编辑内容时清理旧图谱数据后同样触发。〔证据：ChunkServiceImpl.java:190-191,249-269,531-553 ‹CERTAIN›〕
- **REQ-G05**：摄取落库时向量化输入固定为 content + headingPath + fileName 拼接（结构层级与文件名进入向量语义），embedding 失败按批重试 3 次（指数退避）后以纯文本落库。〔证据：StorageServiceImpl.java:323-360,366-378 ‹CERTAIN›〕

### 4.8 表格整片阈值（2026-11-29 增补）

> 链增补形态（grill 批次 1，决策快照见根 CONTEXT.md「表格整片阈值术语与决策快照」）：域归属分片算法本体（本节），增量先例同 ADR-0012-EXCEL-ROW-SLICE-AT-PARSE（parse-strategy REQ-H08，excel_row）。触发证据：两份法规真件附件对照表（1~3K 字符）被 chunkLength=512 劈碎——表头复制维持列语义但行组碎片化，品种↔别名映射需跨行对照，整表检索语义优先于分片长度均匀性。与 excel_row 的关系见 ADR-0012-EXCEL-ROW-SLICE-AT-PARSE（`adr/0012-excel-row-slice-at-parse.md`）：excel_row 切片自包含、豁免本节阈值路径。

- **REQ-CT-01**：TABLE 原子单元长度 ≤ tableKeepWholeChars（默认 5000，advanced.chunk 可配，未配置/显式 null 回退默认）时应整片保留，不受 chunkLength 约束——单表检索语义（跨行对照）优先于分片长度均匀性；整片保留设 20000 字符护栏上限（TABLE_KEEP_WHOLE_HARD_CAP 设计常量，可调不开放配置），tableKeepWholeChars 误设超大值时超限表强制行组切，防嵌入窗口溢出与单片无限膨胀。〔证据：ChunkingServiceImpl.java:1117-1119 null 回退、1359-1365 min(阈值,护栏) 判定、93 护栏常量；ParseStrategyConfig.java:21,76 字段与默认；测试 TableKeepWholeTest.java:119-164 三档边界 ‹CERTAIN›〕
- **REQ-CT-02**：TABLE 原子单元 > tableKeepWholeChars 时按既有 splitTableByRow 行组切分且每个子片复制表头，行组长度仍为 chunkLength（阈值来源变为独立配置，机制不变）；行组边界的溢出触发行并入下一行组（内容守恒）——原实现在每个行组边界丢弃一行数据，增补时修复并以此处记录偏离：「行为与现状一致」按机制口径理解，不含数据丢失（代裁，用户可推翻）。〔证据：ChunkingServiceImpl.java:1373-1377 行组切分派、1443-1447 边界行并入；测试 TableKeepWholeTest.java:145-164 全量守恒断言 ‹CERTAIN›〕
- **REQ-CT-03**：excel_row 策略豁免维持（ADR-0012-EXCEL-ROW-SLICE-AT-PARSE 切片自包含，handleAtomicOverflow 在调用点整体跳过，整片阈值不触达）；阈值变更对 parent_child 策略自动生效（parent_child 经 structuralChunk 同路径，子片=整表 ≤ 阈值）。适用策略：rule_fixed / structure_aware / parent_child。〔证据：ChunkingServiceImpl.java:1226-1230 excel_row 豁免与调用点；测试 TableKeepWholeTest.java:181-206、ExcelRowChunkingTest.java:101-114 对照 ‹CERTAIN›〕
- **REQ-CT-04**：阈值对所有适用策略零 DDL——advanced JSON 字段承载（chunk.tableKeepWholeChars），StrategyConfigResolver 三层合并按既有惯例映射，未配置回退默认 5000；前端策略表单暴露该字段登记后续（不入本链）。〔证据：ParseStrategyConfig.java:68-76、StrategyConfigResolver.java:124 ‹CERTAIN›〕

### 4.9 跨页续表合并与表格行豁免（2026-11-30 增补）

> 动因（2026-11-29 鲜活农产品通知，通用文档策略）：附件对照表跨 3~4 页，每页各自成片且各带一份重复表头，同一张表被切成多片，检索命中后拿不到全表。业界八个主流解析工具中仅 MinerU 默认合并跨页表，续表判定三要素（页相邻 + 两表之间仅隔页眉/页脚 + 列数一致）三方一致，本增补据此落地于标准摄入管线。

- **REQ-CT-05**：parsePdf 逐页装配后、序列化前，应对跨页续表合并为一张表——判定条件四者同时成立：两 TABLE 节点在节点序列上相邻（页眉/页脚/页码已先剥离，相邻即两表之间无正文）、续表页码大于前表末页、列数一致、表头归一化后一致（去空白含全角空格、全角冒号归一、统一大小写；扫描件 OCR 续页通常重复表头）。命中则续表行并入前表并丢弃重复表头，链式可并多页；合并表以 `DocNode.pageEnd` 记末页，分片 pageRange 输出「首页-末页」。合并后的表仍受 REQ-CT-01/02 约束（≤ 阈值整片、> 阈值行组切且每片带表头）。保守不并：表头不一致（列数相同不等于同一张表，同列数的两张不同表不得误并）。〔证据：DocumentParserImpl.java:280 调用点、803-821 mergeCrossPageTables、823-831 判定；DocNode.java:28 pageEnd；ChunkingServiceImpl.java:1776 updatePage 页范围；测试 CrossPageTableMergeTest.java:102-176 ‹CERTAIN›〕
- **REQ-CT-06**：页眉/页脚清理应对表格形态行豁免——markdown 表行（竖线开头）与 tab 列行既不计入页眉页脚频次，也不因位于页首/页尾带而被剥离；三条清理路径（几何链路频次法、OCR 多页频次法、OCR 单页位置兜底）一致。理由：续表的表头与分隔行每页都在页首区，按频次或位置会被误判为页眉——表头被数据行顶替甚至整张表消失（增补前反馈环实证：位于页首带的表 0 个 TABLE 节点存活）。已知代价：本身即 tab 分隔的真页眉不再被剥离（极罕见）。〔证据：DocumentParserImpl.java:786 isTableRowLine、410/860/942/958 三路径豁免点；测试 CrossPageTableMergeTest.java:179-200 ‹CERTAIN›〕
- **REQ-CT-07**：本增补改变 ParseResult 产物，解析产物载荷版本须同步升版至 v3（REQ-SC-D10 首次执行）——旧条目是未合并的逐页表，不升版则同字节文件命中旧产物、合并对其不生效。〔证据：ParseArtifactCacheImpl.java:58 PAYLOAD_VERSION = 3；ParseArtifactCacheTest pageEnd 往返 ‹CERTAIN›〕

### 4.10 LLM 合理性审查（2026-11-30 增补）

> 动因（2026-11-29 两份法规真件 S7 证据）：幻觉表格（information 填充行）、退化重复（菜头×数千次）、
公章误识别为图片链接（![xx seal](...)）、孤立残段直接入库污染检索；既有 4.1 边界审查（禁删字、输入截断 800 字、
图片片晚于审查、仅 structure_aware）结构上无法承担产物级合理性判定，独立新增审查面。

- **REQ-CR-01**：摄取管线应在解析（3）完成之后、切片（4）之前执行 LLM 合理性审查步（3.5 步），
审查单元为 DocNode 节点（含合并后的跨页 TABLE），全格式全节点触发；审查位于解析产物缓存 store 之前——
缓存语义为「审查后产物」，命中缓存即跳过审查。〔证据：IngestionConsumer.java 3.5 步接线（updateStatus 60 chunking 前）‹CERTAIN›〕
- **REQ-CR-02**：审查对象四类及识别特征——①幻觉表格与退化重复段（同 token 序列重复 ≥5 次；
TABLE 行 filler 词占比 ≥1/3 且 ≥3 行）②公章/印章幻觉链接（![...seal/印章...](...) 模式）
③残余 LaTeX 命令（begin/end{tabular|table|array}/hline/textbf/multirow/cline/underline——E04 兜底）
④孤立残段（非表格节点内容 ≤2 字符）。规则预筛命中才进 LLM 队列，无命中零 LLM 成本。
〔证据：SanityReviewServiceImpl.isSuspicious/degenerateRepeatCount ‹CERTAIN›〕
- **REQ-CR-03**：处置三态 keep/delete/rewrite——删除移除节点、改写替换 content；
与 4.1 边界审查「守恒禁删字」的根本差异即允许删除与改写。保守原则：判定不了一律 keep。
〔证据：SanityReviewServiceImpl 处置循环 ‹CERTAIN›〕
- **REQ-CR-04**：删除与改写必须留痕——DocNode.sanityNote JSON 摘要（动作/理由/模型名），
零 DDL、序列化忽略；审计可回溯。〔证据：DocNode.java sanityNote 字段 + note() ‹CERTAIN›〕
- **REQ-CR-05**：节点级按批聚合（≤10 节点/批）、单篇 MAX_CALLS=3 封顶、JSON 不可解析自纠重试一次
（对齐 4.1 既有模式）。〔证据：SanityReviewServiceImpl BATCH_SIZE/MAX_CALLS/parseDisposition ‹CERTAIN›〕
- **REQ-CR-06**：双层开关——策略级 advanced chunk.llmReview.sanity.enabled（默认 false）
+ yml 全局 fastrag.chunk.llm-review.sanity-enabled（默认 false，强制）；模型走既有回退链
（策略 llmModel → kb.llmModel → kb.graphLlmModel，须 online）。〔证据：LlmReview.sanityEnabled +
SanityReviewServiceImpl 开关判定/resolveModel ‹CERTAIN›〕
- **REQ-CR-07**：LLM 不可用/超时/JSON 失败一律保留原节点继续分片——硬性降级条款；——不阻断、不置错误终态
（对齐 REQ-SC-A02/D05 与 conventions §3）。〔证据：SanityReviewServiceImpl 异常分支 +
SanityReviewServiceImplTest LLM调用异常用例 ‹CERTAIN›〕
- **REQ-CR-08**：载荷版本随审查步上线升 v4（REQ-SC-D10 第二次执行）——v4 语义 = 审查后产物，
v3 及更早条目命中按未命中回退。〔证据：ParseArtifactCacheImpl.PAYLOAD_VERSION=4 版本史 +
ParseArtifactCacheTest v4 断言 ‹CERTAIN›〕

### 4.11 表格分片治理与残渣重构（2026-12-02 增补）

> 动因（鲜活农产品通知两次重摄真件证据）：① structuralChunk 的 overlap 尾部播种对 TABLE 片无豁免，
> 相邻分片边界系统性重复（表尾行进邻片、正文尾进表格片、附件标题双写，6/6 边界逐字复现）；② 跨页续表
> 合并被页码残迹节点打断（OCR 把页脚「—10—」读成 `_10`，附件2 断为 9-10/11-12 两段）；③ 附件3 被
> DS-OCR 发射为 LaTeX 残迹与 HTML `<table>` 文本两种形态，无识别路径成垃圾分片。治理蓝图参照 MinerU
> llm_cell_merge（确定性先行、LLM 只裁灰区、规则补齐只认 LLM 原始标记、单候选降级）。

- **REQ-CT-08**：overlap 表格豁免——structuralChunk flush 的 overlap 尾部播种仅在文本↔文本边界延续：
  被 flush 分片以 TABLE 结尾（表尾行不得泄入邻片）或 flush 后下一节点为 TABLE（正文尾不得进表格片）时
  均不播种；文本↔文本边界的 overlap 行为不变（既有 REQ-D06 语义保持）。〔证据：ChunkingServiceImpl
  flushWithOverlap seedTail 参数、ChunkBuilder.endsWithTable；TableOverlapExemptionTest 2 例
  （真件形态 + 文本对照） ‹CERTAIN›〕
- **REQ-CT-09**：跨页续表合并容噪——两表之间夹页码残迹节点（定义见 CONTEXT.md「页码残迹节点」：无 CJK
  短残迹如 `_10`/`9 \quad —`，或「共16页/第3页」页脚形态）时越过残迹判定续表，命中续表判定则删除残迹并
  合并，残迹上限连续 2 个；含 CJK 的真实间隔文本（小节标签等）不是残迹，维持保守不并；合并成功才删残迹。
  〔证据：DocumentParserImpl isPageResidueNode/mergeInto；CrossPageTableMergeTest 新增 4 例
  （_10 容噪/共16页容噪/CJK 标签不并/超界不并） ‹CERTAIN›〕
- **REQ-CR-09**：残渣预筛特征扩展（第五类）——预筛新增：HTML `<table>` 片段（≥1 行 `<tr>`）；
  LaTeX 数组残迹（含反斜杠残缺与 `l|c|c|}` 裸列spec变体）；代码围栏内表样内容（≥3 行且含多列分隔样式）。
  〔证据：重摄真件附件3 node（2085 字 HTML+LaTeX 混杂）与围栏形态 ‹CERTAIN›〕
- **REQ-CR-10**：残渣表格重构（rewrite 态扩展）——预筛命中第五类时 LLM 将残渣重写为规范 markdown 表：
  输入残渣文本截断 2000 字，输出仅 markdown 表；校验（含表头分隔行、列数一致、数据行数 ≥ 输入有效行一半）
  通过后替换节点 content 并按 REQ-CR-04 sanityNote 留痕（动作/理由/模型名）。
- **REQ-CR-11**：重构降级链——重构失败/LLM 异常/校验不过 → 同节点命中幻觉与退化特征（REQ-CR-02①②）
  则 delete，否则 keep 原样；不阻断摄入（REQ-CR-07 伞），保守原则不变。
- **REQ-CR-12**：开关与成本——特性级 advanced chunk.llmReview.tableRecover.enabled（默认 false），
  随 sanity 总开关生效；批内成本沿用 ≤10 节点/批与 MAX_CALLS 封顶（REQ-CR-05 同构）。
- **载荷（已生效）**：REQ-CT-08/09 已随 v6 生效（REQ-SC-D10 第四次执行）。
- **载荷（随 v7）**：残渣重构四条（REQ-CR-09~12）与灰区裁决族同批升版（REQ-SC-D10 纪律：
  改变 ParseResult 产物的变更必须升版）。

## 5. 非功能约束（仅代码/配置可证） {#constraints}

- **NFR-1（鉴权门槛）**：分片读操作要求 KB 角色 viewer+，写操作（创建/更新/删除/批量删除）要求 editor+，由 @KbAuth 切面统一判定（判定协议归 iam）。〔证据：ChunkController.java:42,51,57,63,70,77,85 ‹CERTAIN›〕
- **NFR-2（操作审计）**：创建/更新/删除/批量删除四个写端点均有 @Loggable 审计埋点。〔证据：ChunkController.java:64,71,78,86 ‹CERTAIN›〕
- **NFR-3（外部依赖降级）**：Milvus 客户端连接不可用时降级为空实现（跳过写入并 warn），不阻塞应用启动与分片操作。〔证据：MilvusService.java:71-103,120-124 ‹CERTAIN›〕
- **NFR-4（批量写入性能手段）**：摄取路径分片落库使用 MyBatis BATCH Executor 批量插入（禁用 Spring @Transactional 混用），embedding 按 32 片分批。〔证据：StorageServiceImpl.java:42,48-49,232-234 ‹CERTAIN›〕
- **NFR-5（错误语义登记债务）**：分片不存在/不属该库/文件不存在均抛 RuntimeException → 全局兜底「服务异常」500 语义，而非 404/BusinessException——与 kb-core 的 E_KB_NOT_FOUND 同款已登记债务，契约以现状为准。〔证据：ChunkServiceImpl.java:113,116,129 + GlobalExceptionHandler 兜底语义（conventions.md §5）‹CERTAIN›〕
- **NFR-6（列表响应形态）**：列表返回 Map（键 list/total/page/pageSize 与 PageResult 同名兼容，另有 mode/parentCount/tokenTotal 三个扩展键），非标准 PageResult 类型——扩展聚合指标导致，登记为形态偏离。〔证据：ChunkServiceImpl.java:57-99 ‹CERTAIN›〕
- **性能阈值**：分片列表/重切的时延与吞吐预算〔决议 2026-09-24：取「分片列表 p95 ≤ 500ms（单文件 ≤1000 分片、分页返回）；重切提交受理 p95 ≤ 2s（执行异步，HTTP 只承担入队）；单文件 1000 分片全流水线 < 10min（嵌入服务限速主导）」。理由：列表为分页查询、重切为受理式异步（入队即返回），与业界管理面读接口/异步任务受理预算一致；现状差距：已登记债务——无性能监控埋点与压测数据，阈值未经实测标定（代裁，用户可推翻）〕。
- **手工内容上限**：单分片内容业务上限〔决议 2026-09-24：取「content ≤ 50,000 字符」（手工创建与编辑同限）——覆盖常用嵌入模型单条输入的上下文安全裕度（约 8k token），远低于 DDL MEDIUMTEXT 16MB，兼顾前端编辑器渲染；现状差距：已登记债务——create/update 直写入无业务校验（ChunkServiceImpl.java:156、213），需在入口补校验（代裁，用户可推翻）〕。

## 6. 验收清单 {#acceptance}

- [ ] 存在父分片的库列表返回 mode=parent 且父分片行内嵌子分片，无父分片的库返回 mode=single（REQ-A01）
- [ ] count 与 tokenTotal 均不含父分片贡献（REQ-A03、REQ-A04）
- [ ] 手工创建的分片 id 形如 `{fileId}_manual_{n}` 且 origin=manual，自动分片 id 形如 `{fileId}_chunk_{index}`（REQ-B02）
- [ ] 指定 insertAfterIndex 创建后，后续分片索引整体 +1 且 auto 分片 id/向量/图谱 chunkId 同步重建（REQ-B01）
- [ ] 删除父分片时其全部子分片的 MySQL 行、Milvus 向量、图谱 mention 一并消失（REQ-B03）
- [ ] 批量删除跨库 id 被静默忽略，不误删他库分片（REQ-B05）
- [ ] 编辑 content 后 Milvus 中该分片向量被替换（删旧插新），父分片内容等于新子分片拼接（REQ-C02、REQ-C03）
- [ ] 编辑 content 且文件图谱开关开启后，该分片图谱数据被清理、graphIndexed 归零并收到增量图谱构建消息（REQ-C04）
- [ ] tableMode=ignore 的混合文档不含表格内容，同配置的纯表格文档（Excel 类）表格数据完整保留（REQ-D05）
- [ ] 标题行永不单独成片（文档以标题结尾的场景除外，此时挂起标题独立成片）（REQ-D04）
- [ ] parent_child 策略 + 结构节点输入时，子分片 parentId 指向 `{fileId}_parent_{n}`，父分片 vector_stored=0 且不在 Milvus 中（REQ-E01、REQ-E03）
- [ ] 超长章节按 maxParentLength 在子分片边界切成多个父分片，共享同一 headingPath（REQ-E02）
- [ ] 重切后 auto 分片全部换新，manual 分片行与向量原样保留，且其 chunkIndex 重排到 auto 之后、chunkCount=auto+manual（REQ-F02、REQ-F03、REQ-F04、REQ-F05）
- [ ] 回收站/处理中/QA 模式文件请求重切被拒绝（REQ-F01）
- [ ] Milvus 不可用时创建/编辑/删除分片仍成功（MySQL 主流程不回滚），vector_stored 如实反映（REQ-G02）
- [ ] 父子模式下孤立子分片与父分片按 chunkIndex 升序混排保持文档顺序（REQ-A02）
- [ ] 分片不存在或不属于该库时详情请求被拒（REQ-A05 现状为全局兜底 500 语义）
- [ ] 删除中间索引分片后其后分片索引一律 -1 保持连续，父分片索引不参与移位（REQ-B04）
- [ ] 任一写操作（创建/更新/删除/批量删除）后所属文件 chunkCount 重算为非父分片行数（REQ-B06）
- [ ] 编辑接口仅 content/startTime/endTime/pageNumber/chunkType/imageKeys 六字段部分更新（REQ-C01）
- [ ] chunk.strategy 五值分发正确，音视频时间分段优先于策略值，无节点可结构切分时回退规则分块（REQ-D01）
- [ ] 表格/代码块/公式/图片等不可切分单元整体保留，超长表格按行拆分且每个子片复制表头（REQ-D02）
- [ ] 分片携带最近标题 title 与 headingPath，titlePrefix 开启时祖先标题注入 Markdown 前缀（REQ-D03）
- [ ] 相邻分片携带 overlap 尾部延续，overlap≥chunkLength 不产生死循环（REQ-D06）
- [ ] 递归切分按分隔符优先级逐级降级，用尽后回退句界再硬切，短片段贪心合并（REQ-D07）
- [ ] 语义切片在无模型/embedding 失败/数量不符时回退规则分片，不中断摄入（REQ-D08）
- [ ] ASR 时间分段按文本长度比例分配每片起止时间，单段超长按句边界二次拆分（REQ-D09）
- [ ] 规则分块的 PDF 页感知、[IMAGE:key] 提取入 imageKeys、代码围栏内不识别标题均生效（REQ-D10）
- [ ] 单分片文档（<2 片）不聚合产生父分片（REQ-E04）
- [ ] 图片 OCR 分片与所属章节子分片聚合进同一父分片（REQ-E05）
- [ ] AI 分片应用落库对既有 auto 分片采用同款「删 auto 留 manual」替换口径（REQ-F06）
- [ ] 分片向量写入按 `kb_{kbId}` 隔离 collection、向量 id 与分片 id 一致，库不存在时幂等创建（REQ-G01）
- [ ] 索引位移导致 auto 分片 id 变化时，图谱 chunk 节点 id 同步改名、向量按新 id 重嵌入重插（REQ-G03）
- [ ] 新增分片在文件图谱开关开启时自动触发增量图谱构建补齐（REQ-G04）
- [ ] 向量化输入固定为 content+headingPath+fileName 拼接，embedding 失败按批重试 3 次后纯文本落库（REQ-G05）
- [ ] TABLE 原子单元 ≤ tableKeepWholeChars（默认 5000，4999/5000 边界整片保留、5001 行组切）时整片保留不受 chunkLength 约束，超阈值行组切每子片复制表头且数据行全量守恒（REQ-CT-01、REQ-CT-02）
- [ ] 3.5 步位于切片前且缓存命中跳过审查（审查后产物语义）（REQ-CR-01、REQ-CR-08）
- [ ] 规则预筛四类各命中且正常节点不误伤（零 LLM 成本）；开关关闭零 LLM 调用（REQ-CR-02、REQ-CR-06）
- [ ] 处置三态（keep/delete/rewrite）生效且删除/改写留痕 sanityNote（REQ-CR-03、REQ-CR-04）
- [ ] LLM 失败/超时/JSON 异常保留原样不阻断摄入（REQ-CR-07）
- [ ] 批量聚合 ≤10 节点/批、MAX_CALLS 封顶、JSON 自纠一次（REQ-CR-05）
- [ ] v3 及更早载荷命中按未命中回退（审查后产物语义），缓存往返 pageEnd 不丢（REQ-CR-08）
- [ ] excel_row 策略切片不被整片阈值路径触达（豁免维持），parent_child 策略整表子片自动达成 ≤ 阈值（REQ-CT-03）
- [ ] 未配置 tableKeepWholeChars 回退默认 5000（零 DDL，advanced JSON 承载），阈值误设超大值时 20000 护栏强制行组切，CODE/公式分支行为不变（REQ-CT-01、REQ-CT-04）
- [ ] 五页同表头续表合并为一张表（行数守恒、重复表头不重复、pageRange 覆盖全跨页范围），表头不一致/同页相邻/中间隔正文的表不误并，合并表超阈值时行组切且每片带表头（REQ-CT-05）
- [ ] 页首/页尾带内的表格行不被页眉脚清理剥离（多页频次法与单页位置兜底），表头不被数据行顶替、表不消失（REQ-CT-06）
- [ ] v2 及更早的载荷条目命中时按未命中回退，跨页合并后的节点 pageEnd 经缓存往返不丢（REQ-CT-07）
- [ ] overlap 只在文本↔文本边界延续：表格尾行不泄入邻片、正文尾不进表格片、附件标题不双写，文本间 overlap 行为不变（REQ-CT-08，TableOverlapExemptionTest）
- [ ] 两表间页码残迹节点不打断合并链：命中续表判定则删除残迹并合并（≤2 个），CJK 标签与超界残迹保守不并（REQ-CT-09，CrossPageTableMergeTest）
- [ ] 预筛第五类（HTML 表/LaTeX 残迹/围栏表样）命中且正常节点零误伤（REQ-CR-09）
- [ ] 残渣重构成功替换节点内容并留痕 sanityNote；重构失败按降级链（退化特征命中 delete、否则 keep）、不阻断摄入（REQ-CR-10、REQ-CR-11）
- [ ] tableRecover 开关关闭时第五类残渣走既有 keep/delete、零重构调用（REQ-CR-12）
- [ ] v6 及更早载荷命中按未命中回退（REQ-SC-D10 v7 执行）

## 7. 测试策略 {#testing}

经由公共接口（ChunkService 七方法、ChunkingService 五算法、ParentChunkAssembler.assemble、re-chunk 编排入口）测试，优先级：

1. **父子装配语义**（ParentChunkAssembler 纯函数，无外部依赖，最高性价比）：连续同路径聚合、超长二次切分、aggLevel 截断、空路径归组、单分片不聚合。现有 7 个单测已覆盖主干（ParentChunkAssemblerTest.java:16-153），补 aggLevel=H1/H2/H3 用例。
2. **算法族边界**（ChunkingServiceImpl + mock StrategyConfigResolver/EmbeddingService，mock 仅在系统边界）：tableMode 豁免、标题延迟合并、overlap 死循环防护、语义切片三重回退、时间比例分配。现有 ChunkingServiceImplTest（21 例）+ TableModeIgnoreTest（5 例）+ ExcelRowChunkingTest（5 例，REQ-CT 后对照口径 >5000 阈值）+ TableKeepWholeTest（9 例，整片阈值三档边界/配置覆盖/豁免/护栏/守恒）覆盖主干。
3. **三库一致性**（ChunkService，mock Milvus/Embedding/GraphStore/MessagePublisher——均为真缝/系统边界）：删除级联三分区清理、编辑重嵌入删旧插新、索引位移的图谱改名、向量失败降级记账。**现状无测试，为最大缺口**（ChunkServiceImpl 无对应测试类）。
4. **重切编排**（FileServiceImpl.reChunkFile + reconcileManualChunks）：manual 保留、向量选择性删除、对账重排、状态守卫——现状无测试，缺口。
5. **HITL 人工确认**：父分片聚合层级的产品语义（H1/H2/H3 截断观感）、纯表格文档判定的字符阈值（100/1000，ChunkingServiceImpl.java:983-987）是否符合真实 Excel 解析样本。
6. **表格治理族**（2026-12-02 增补）：TableOverlapExemptionTest（真件形态相邻分片边界唯一性 + 文本 overlap 对照）、CrossPageTableMergeTest 容噪 4 例、SanityReviewServiceImplTest 第五类预筛与 rewrite 降级链、ParseArtifactCacheTest v7 门禁；灰区 LLM 裁决族归 scan-chunking（REQ-SC-G01~G04）。

---
name: Scan Chunking
summary: 扫描件分片治理域：底图跳过/续行合并（含跨页）/页眉脚兜底/OCR 归一化 + 解析产物缓存（IF-013，preview 接入）+ 表格低置信标记。
type: module
id: MOD-SCAN-CHUNKING
profile: backend
status: draft
updated: 2026-11-29
satisfies: [SPEC-SCAN-CHUNKING]
decisions: [ADR-0014-PARSE-ARTIFACT-CACHE]
declares: []  # 无新错误码：缓存/判定故障全部走降级 warn（conventions.md §3），不新增线上码
hash: "3cc2e295ed91"
summaryHash: "3cc2e295ed91"
---

## 职责 {#responsibility}

本档承载扫描件分片治理链（第 24 项特性）的后端面：三项解析器内部治理行为——**扫描底图跳过**（≥85% 渲染覆盖率过滤，修复纯扫描件「页 OCR 文本分片 + 底图 OCR 图片分片」双重入库）、**OCR 续行合并**（终结符驱动的页内段落重建）、**扫描页页眉脚位置兜底**（跨页频次法不可用时的 12%/87% 位置口径）——与唯一深接口 **解析产物缓存**（IF-013，MinIO 内容寻址旁路，重试/重分片命中免重跑解析与 OCR/ASR）。前三者是 `MediaExtractor`/`DocumentParserImpl` 的内部行为，不立缝、不升 IF（防过度暴露，source-preview 选区桥同款判断）；管线编排与既有解析/提取/归并归 file-ingestion，本档仅声明新行为与降级语义。

## 契约 {#contract}
### IF-013 — ParseArtifactCache {#if-013}

**用途：** 管线只见「文件字节 + 解析选项 + 策略 id 进，ParseResult 出（或 null 回退）」——键派生（哈希构成）、载荷序列化与版本门禁、白名单判定、MinIO 命名空间、回源清理全部隐藏（REQ-SC-D01/D06/D08）。旁路硬性：三个操作恒不抛出，任何缓存故障降级为无缓存路径，摄入主流程无感（REQ-SC-D02/D05）。
**签名：**
```java
// com.fastrag.module.knowledge.parser
public interface ParseArtifactCache {
    /**
     * 查询解析产物缓存。白名单格式（pdf/video/audio）按内容寻址键查询；
     * 未命中/产物不可读/任何缓存故障一律返回 null（调用方回退完整解析）。
     * 幂等：同字节 + 同选项 + 同策略侧参数必得相同查询结果。
     */
    ParseResult load(byte[] fileBytes, ParseOptions options, String strategyId, String extension);
    /** 解析成功后 best-effort 写入；非白名单格式 no-op；任何失败仅 warn 记账，不改变解析与分片主流程结果。 */
    void store(byte[] fileBytes, ParseOptions options, String strategyId, String extension, ParseResult result);

    /**
     * 格式白名单判定（REQ-SC-D06/F01）：extension 是否在缓存白名单（pdf/video/audio 族）内。
     * 白名单外格式 load/store 零往返；调用方可据此跳过缓存交互（preview 接入判定复用，
     * REQ-SC-F01——白名单唯一事实源在本实现）。
     */
    boolean supports(String extension);
    /** 文件永久删除时的关联产物清理：按对象键回源哈希 → 内容前缀批量删除；失败仅记账，不阻断删除。 */
    void purge(String objectKey);
}
```
**类型：**
```java
// com.fastrag.module.knowledge.parser
record CacheKey(String fileSha256, String optionsModelHash) {}
// optionsModelHash = SHA-256(ParseOptions 八字段规范化 JSON + "|" + llmModel + "|" + 有效解析方法)
// llmModel = 策略侧增强模型（KbParseStrategy.llmModel，null 归一为 "-"）；有效解析方法 = strategy.parseMethod
//   或按扩展名派发（与 DocumentParserImpl.parse 同规则）——任一构成项变化 → 不同键，无跨参数命中
// ParseResult / ParseOptions 为既有 parser 包类型；缓存载荷为其白名单字段投影（JSON schema 见 ## 实体 节）
```
**错误模式：**
- 缓存读故障（内部降级路径，不产生线上错误码）— 触发：MinIO 下载失败 / JSON 解析失败 / 载荷版本不符 / 投影字段缺失；恢复：load 返回 null 回退完整解析（REQ-SC-D02），摄入不中断
- 缓存写失败 — 触发：序列化/上传异常；恢复：warn 记账并继续分片主流程，摄入不得失败、中断或置错误终态（REQ-SC-D05 硬性）
- 清理失败 — 触发：回源下载失败 / 前缀删除异常；恢复：warn 记账、永久删除主流程继续，未清理孤儿对象登记后续处置（REQ-SC-D08）
- 非白名单格式 — 触发：extension ∉ {pdf, video, audio}；恢复：load 返回 null / store no-op，解析维持现状零缓存往返（REQ-SC-D06）
**不变量：**
- Pre: fileBytes 与解析输入同字节源（消费端下载缓存字节后同 byte[] 供键派生与解析，IngestionConsumer.java:175-176 既有形态）
- Pre: 仅白名单格式产生缓存读写；其余格式零 MinIO 往返（REQ-SC-D06）
- Post: load 恒不抛出；返回 null 时管线行为与无缓存完全一致（旁路语义，REQ-SC-D02）
- Post: store 不改变解析结果与分片主流程（best-effort，REQ-SC-D04）；键构成项（内容字节/八字段任一/llmModel/解析方法）任一变化即不同条目（REQ-SC-D01/D07）
- Post: 键内容寻址——同内容文件共享条目，与 kb_file 零关联；purge 按内容前缀清理全部参数变体且前置于原对象删除（调用序约定，REQ-SC-D08）
- Post: `init-scripts/schema.sql` 与 SchemaInitializer 零变更（REQ-SC-D09 零 DDL）
**Public vs hidden:** 调用方传入文件字节、ParseOptions、策略 id 与扩展名 / 键公式（哈希构成与规范化规则）、载荷序列化格式与版本门禁、白名单集合、MinIO 键命名空间、回源清理路径全部隐藏。

## 接口 {#interface}
无

## 实体 {#entities}

零 DDL（REQ-SC-D09）：缓存产物为 MinIO 对象，无 MySQL 表/列，schema.sql ↔ SchemaInitializer 双处零变更。

对象键模式（内容寻址命名空间，独立于 `{kbId}/{fileId}/` 业务前缀——同内容文件天然共享条目）：
```text
parse-cache/{fileSha256}/{optionsModelHash}.json
- fileSha256        文件字节 SHA-256（hex 小写）；内容替换（replaceOriginalFile）→ 字节变 → 自然指向新键（REQ-SC-D07）
- optionsModelHash  SHA-256(ParseOptions 八字段规范化 JSON + "|" + llmModel + "|" + 有效解析方法)（hex 小写）
- 同内容全部参数变体聚合于 parse-cache/{fileSha256}/ 前缀；purge 按该前缀批量清理（REQ-SC-D08）
```
缓存载荷 JSON schema（ParseResult 白名单字段投影）：
```json
{
  "v": 1,
  "format": "pdf",
  "parseResult": {
    "text": "markdown 序列化终态（含 LLM 增强后文本）",
    "pages": 12,
    "pageTitles": { "1": "页 → 最近标题（仅 pdf）" },
    "ocrPageNumbers": [1, 3],
    "nodes": [
      { "type": "HEADING", "level": 1, "title": "…", "pageNumber": 1 }
    ],
    "segments": [
      { "text": "…", "startTime": 0.0, "endTime": 3.2 }
    ]
  }
}
```
- `v` 载荷 schema 版本：不匹配视为不可读 → 按未命中回退解析（REQ-SC-D02；对齐 ai-chunking layout.json 版本门禁先例）
- `nodes` 仅 pdf（DocNode 投影：type/level/title/content/headers/rows/imageKey/pageNumber）；`segments` 仅 video/audio（ChunkTimeSegment：text/startTime/endTime）；`pageTitles` 仅 pdf
- `ocrPageNumbers` 仅 pdf、可省略（REQ-SC-F03 批次 5 增量：扫描页集合 1-based，空集合省略）——增量字段不升 v：旧 v1 载荷缺项 → rebuild 留空 → 表格低置信标记跳过（优雅降级）；新写载荷随行携带，缓存命中后重分片的标记与首摄同口径
- 零二进制核实：pdf ParseResult = text/nodes/pages/pageTitles（parsePdf :242-247，无 images/segments）；video/audio = text/pages(1)/segments（parseVideo/doAsrParse builder）；docx/pptx 的 ParseImage.data byte[] 因不在白名单永不序列化（REQ-SC-D06）
- PDF 图片不在载荷：图片提取与上传是消费端 4.6 步由 fileBytes 现场执行（IngestionConsumer.java:322-327），缓存命中后照常执行——缓存面止于 documentParser.parse

## 逻辑 {#logic}

### Logic Flow
```text
isScanBaseImage(name, boxesByName, w, h, pageArea):                    // 底图覆盖率判定（REQ-SC-A01~A02）
  TRY
    boxes = boxesByName.get(name)                                      // collectImageBoxes 渲染位置（既有，:376）
    coverage = boxes 非空 ? Σ(box宽×box高)/pageArea : (w×h)/pageArea    // 渲染盒缺失回退像素面积比
    RETURN coverage >= 0.85                                            // 阈值同源 ai-chunking REQ-D01②（0.85 常量互引）
  CATCH ANY → WARN(记账) RETURN false                                  // 判定失败放行既有流程，永不阻断摄入
  落点：extractPdfImages 收集环内、尺寸/面积/页眉脚位置过滤之后、解码之前（命中 → skippedBaseImage++）

joinOcrContinuationLines(rows):                                        // 续行合并状态机（REQ-SC-B01~B03，仅 OCR 链路）
  buf = null                                                           // 仅 geometric=false 路径进入；几何链路 paraGap 口径不动（REQ-SC-B04）
  FOR row IN rows（页内序）:
    t = row.text.trim(); IF t 空 THEN continue
    IF isStructuralRow(t, row) THEN FLUSH(buf); 保留 row 原样; buf = null; continue
    IF buf == null THEN buf = t
    ELSE IF buf 尾 ∈ {- – —} THEN buf = 去尾连字符(buf) + t             // REQ-SC-B03：无空格拼接
    ELSE IF 行完整(buf) THEN FLUSH(buf); buf = t                        // REQ-SC-B01：终结符收段，下一行另起
    ELSE buf = buf + joinSep(buf 尾, t 首)                              // REQ-SC-B02：并入下一行
  FLUSH(buf)
  RETURN 重建 PageLine 列表（合并组取首行合成位次）
  行完整(s) = s 尾 ∈ {。！？；… ? ! .} 或（尾为闭合引号/括号 且 前一字符为终结符）
  joinSep(a, b) = a 与 b 均为 ASCII 字母/数字 ? " " : ""               // 中西文自适应；spec 未钉，设计补
  isStructuralRow = isPdfTitleRow(row, medianH) || t.startsWith("|") || tabCols(t) >= 2   // 结构行不入合并，防标题被吞
  时序：OCR 兜底行 → 页眉脚清理（频次法或位置兜底）→ joinOcrContinuationLines → assemblePageNodes(false)

stripOcrHeadersFootersFallback(ocrRows):                               // 页眉脚位置兜底（REQ-SC-C01，仅 OCR 页数 <2）
  FOR (page, rows) IN ocrRows:
    n = rows.size
    FOR i, row IN rows:
      t = row.text.trim(); IF t 空 THEN continue
      IF NOT inOcrEdgeZone(i, n) THEN continue
      IF isPageNumberLine(t) THEN 剔除                                 // 页码行（既有匹配器）
      ELSE IF 无终结标点结尾(t) AND NOT TITLE_NUMBERED_PATTERN.matcher(t).find() THEN 剔除   // 页眉脚样；显式编号标题豁免
  inOcrEdgeZone(i, n) = i < 2 || i >= n - 2 || (i+1)/n <= 0.12 || i/n >= 0.87
                        // 行序首末 2 行（stripRowHeaderFooters 同款行序口径）∪ 行位比例 12%/87% 同源阈值
  落点：parsePdf OCR 清理分支（:192-209）——ocrTexts.size() < 2 时替换 stripHeadersFooters 的 no-op；
        ≥2 页走既有跨页频次法零变化（REQ-SC-C02）

mergeOcrPagesAcrossPageBoundary(ocrRows):                             // 选择性跨页合并（REQ-SC-B05，批次 5 增量）
  IF ocrRows.size < 2 THEN RETURN                                     // 仅 OCR 行列表参与；几何链路零变更
  FOR (prev, next) IN 相邻 OCR 页对（页序升序，循环至不再可并）:
    last = prev 最后一非空行
    IF last 完整（endsWithSentenceTerminator） OR last 为结构行 THEN 页界保持; continue
        // 结构行护栏：拉入行会落到结构行之后（语义错位且被页内合并的结构行屏障隔断）
    take = next 前导行数（至首个终结符行含、遇结构行即停——结构行留在原页）
    IF take == 0 THEN continue
    prev ← prev + next[0..take)（y 续前页合成序号重排：装配按 y 排序，直接搬运会把跨页行排到页首）
    next ← next[take..)；next 全空 → 页消失，prev 继续与更后页判定
  页号归前页：并入行进入前页列表，装配时页号随前页
  落点：parsePdf 页眉脚剥离后、标题继承与页内续行合并前（mergeOcrPagesAcrossPageBoundary(ocrRows)）

stripOcrMarkdown（REQ-SC-E04 批次 5 增量增补）:
  既有单行剥壳（# / ** / \text / \( \) / \[ \]）之后——
  IF 文本出现 \begin{array} OR 行首 \[ THEN                              // 保守门，防误伤普通文本
    跨行 \[...\] 解包（DOTALL 惰性）
    \begin{array}{列spec} / \end{array} / \hline 剥离（列 spec 含 | 与嵌套由 [^}] 一次吞除）
    \\ 行分隔 → 换行
  \underline{...} 解包（单行低风险，不门控——与 \text 同待遇）
```

### Module Interactions
- Calls：MinioService（infra 既有，对象读写与前缀删除）；KbParseStrategyMapper（llmModel 与解析方法解析）；ObjectMapper（载荷序列化）
- Called by：IngestionConsumer（parse 调用点 :185 前后 = 缓存查询/写入落点 + 4.2 OCR 表格低置信标记，新摄入/重试/重分片共用此路径）；FileServiceImpl.cleanupFileData（永久删除清理链 :607-616 前置 purge）与 previewChunks（REQ-SC-F01 批次 5 增量：白名单格式且文件绑定策略时 load/store，键参数与摄取对齐）；StorageServiceImpl.batchInsertChunks（ChunkData.extractionResult → kb_chunk.extraction_result 既有列透传，零 DDL）
- 集成宿主文件（所有权归既有链，指针登记）：`IngestionConsumer.java`（file-ingestion 链所有）、`DocumentParserImpl.java` 与 `MediaExtractor.java`（file-ingestion 解析管线所有，治理行为落点）、`FileServiceImpl.java`（file-ingestion/chunk-management 链所有）、`ChunkData.java`/`StorageServiceImpl.java`（file-ingestion 分片/存储所有，extractionResult 内存承载与透传）；完整职责描述见其所有者 `## Code`
- 配置：无新增 application.yml 键（白名单与阈值以常量钉在 parser 包，介质随既有 MinIO 配置）

### Decisions & Deviations
- **spec 证据行号修正（REQ-SC-D03）**：spec 引 IngestionConsumer.java:242-263「既有切片步」——实际 :236-239 为 hasSegments 时间分段、:293-316 为 4.5 音频切片步（isAudio-only）；video 现状无独立切片步。REQ-SC-D03 实质（缓存产物无需携带音频切片、按时间戳从原文件切割）由「segments 时间戳进载荷 + 原文件恒在场（消费端 :175-176 下载）」满足，行为面零新增。
- **缓存键增补「有效解析方法」**：快照 #11 键构成 = SHA256 + 八字段 + llmModel；spec 约束行明文「具体键格式归契约/设计钉住」→ 设计补入有效解析方法（strategy.parseMethod 或扩展名派发，DocumentParserImpl.parse:98-104），防「同参数异方法」错配（如 txt 方法绑到 pdf 字节走 parseDefault 与 parsePdf 产物不同）。属键格式授权内收窄，非 spec 偏离。
- **ai-chunking 85% 判据基础差异**：ai-chunking（AiChunkServiceImpl.java:368）用「宽高双维 ≥85% 视觉区域」，本链 REQ-SC-A01 钉「渲染面积/页面面积 ≥85%」单一面积比。整页底图族群两判据等价，边缘样本（如 92%宽×92%高、面积比 84.6%）outcome 不同；ai-chunking 本体本链不改（spec Out of Scope），0.85 常量双侧同源 + 注释互引钉住同步纪律，判据差异登记为已知边缘。
- **续行合并的结构行豁免与连接分隔符**：spec 未钉「标题/表格行不入合并」与「非连字符并入的分隔符」——设计补：结构行强制断段（防无终结符标题被并入正文段）；ASCII 字母数字相邻补空格、其余直拼。
- **页眉脚兜底的带内剔除判据**：spec 钉 12%/87% 带口径与启用条件（<2 页），未钉带内剔除判据——设计补：页码行（既有 isPageNumberLine）+ 无终结标点且非显式编号行；显式编号标题豁免（标题保护）。已知残余风险：页 1 无编号标题与页眉同形态（与 spec #8 视觉标题缺口同源），HITL 真件抽检把关。
- **载荷版本字段**：REQ-SC-D02「产物完整可读」落地为载荷 `v` 版本门禁（对齐 ai-chunking layout.json 先例）——版本不符按未命中，格式演进时旧条目自然孤儿化，无需硬迁移。
- **缓存命中范围边界**：REQ-SC-D02 重成本子步骤枚举（扫描页逐页 OCR/关键帧 OCR+ASR/音频 ASR）全部位于 documentParser.parse 内部；消费端 4.6/4.7 图片上传与 OCR 不属缓存面（REQ-SC-A03 既有口径不变）——命中时图片步照常执行，为设计声明的边界而非遗漏。
- **tdd S2.6 joinSep 期望串与 Given 矛盾（implement 裁定）**：tdd S2.6 Given「Hello wor」+「ld today.」期望「Hello world today.」——该期望与其用例名（补空格拼接）及 design joinSep 规则（并入边界两侧均为 ASCII 字母/数字 → 补空格）相互矛盾（补空格必得「Hello wor ld today.」）。implement 按 design 规则裁定：断词样本判「Hello wor ld today.」（补空格可观测），另以相容 Given（「Hello」+「world today.」→「Hello world today.」）钉住完整词样本；两样本同落 S2.6 一用例。无连字符英文断词的吞词修复依赖版面感知（与 Out-of-scope 多栏还原同源依赖），登记后续。〔open question 见 implement 报告〕
- **OCR 装配段落单元化（时序落位细化）**：design Logic 时序「页眉脚清理 → joinOcrContinuationLines → assemblePageNodes(false)」中，续行合并落位为 assemblePageNodes 入口的 `!geometric` 行变换 + OCR 链路逐合并组 flush（每个合并组独立 PARAGRAPH 节点，tdd S2.1 红绿判别面：现状全页单节点 \n 连接 → 逐段节点）；标题继承循环（isPdfTitleLikeLine 既有口径）保持在合并之前运行，pageTitles 行为零漂移。geometric=true 零变更（REQ-SC-B04，PdfParagraphAssemblyTest 回归锚）。
- **2026-11-29 批次 5 增量（S7 第二轮真件证据 → REQ-SC-E04/B05/F01~F03）**：五项闭环，决策全按快照 #15-18 推荐锁定。
  - **E04 多行 LaTeX array 归一化**：保守门 = 文本出现 `\begin{array}` 或行首 `\[` 才启用跨行处理（DOTALL 惰性解包 + 脚手架剥离 + `\\`→换行）；`\underline{...}` 解包不门控（单行低风险，与 `\text{...}` 同待遇）。实现注意：javac Unicode 预处理对源码任意位置（含注释）的 `\u` 序列生效（JLS §3.3 偶数反斜杠豁免规则），注释中禁写 `\underline` 字面（用「LaTeX underline 包裹」表述）。
  - **B05 选择性跨页合并**：落位 parsePdf 页眉脚剥离后、标题继承与页内合并前；前页末行无终结符且非结构行 + 后页首行非结构行 → 后页前导行（至首个终结符行含、遇结构行即停）并入前页（页号归前页，y 续前页合成序号重排——装配按 y 排序，直接搬运会把跨页行排到页首）；后页整页并入 → 页消失继续循环。design 补充护栏：前页末行为结构行（标题/表格）时保持页界（拉入行会落到结构行之后，语义错位且被页内合并的结构行屏障隔断）；结构行判定抽 isOcrStructuralRow 与续行合并豁免共用（E2 同源纪律）。
  - **F01 preview 接入缓存**：接入条件 = 白名单格式（IF-013 supports 判定，白名单唯一事实源）且非自定义临时策略（customConfig 预览无落库策略 id，与摄取键天然异构不入缓存）；键参数 = 自动匹配/显式 strategyId + options=null（与 buildParseOptions 无 processing_config 同构；processing_config 覆盖项异键属正确 miss，快照 #18 已裁）。**解析口径随 store 对齐**：策略绑定预览未命中时按 strategyId 解析（原口径传 null 跳过 LLM 增强）——缓存写入的产物须与摄取产物一致，否则非增强文本以策略键污染缓存、摄取命中后丢失增强（enhanceWithLlm 内部 catch-all 降级原文，恒不抛出，预览延迟风险可接受）；自定义临时策略预览保持原口径不入缓存。
  - **F02 缓存日志可判别**：load 对象不存在 = INFO「缓存未命中（对象不存在）」（旁路正常态），真故障 WARN 带原因；判别走 cause 链 NoSuchFileException（本地存储实现）+ 消息双通道（「对象不存在」/does not exist/NoSuchKey，兼容未来 MinIO/S3 SDK）；store 成功 debug → INFO（键+字节数）。
  - **F03 OCR 表格低置信标记**：ParseResult.ocrPageNumbers（内存承载，parsePdf 填充 1-based 扫描页集合，缓存载荷随行投影——增量字段不升 v，旧载荷缺项 → 标记跳过优雅降级）；IngestionConsumer 4.2（reviewAndAdjust 之后，审查调整后的最终分片才携带准确页码/类型）对 chunkType=table × 页码命中写 `{"ocrTableLowConfidence":true}` → ChunkData.extractionResult（内存新增承载字段）→ StorageServiceImpl 透传 kb_chunk.extraction_result 既有列，零 DDL。已知共存边界：该列同时是图谱提取结果缓存（GraphBuildConsumer markChunkGraphState）——图谱构建写入真实抽取 JSON 会覆盖标记（标记为治理元数据，接受覆盖语义，登记后续如需合并承载再演进）。
- **键派生不含原始 strategyId（内容寻址细化）**：键构成 = 字节 SHA256 + 八字段规范化 + llmModel + 有效解析方法（契约「同策略侧参数」）——原始 strategyId 不入键，不同策略 id 在同 llmModel/同解析方法下共享条目；parseMethod="default" 按扩展名派发归一（与 DocumentParserImpl.parse 同规则），故 "default" 策略与显式同方法策略为等价键（ParseArtifactCacheTest 键矩阵 12 变体钉住构成项各自失效）。
- **2026-11-29 诊断增量（/idd-diagnose，三联缺陷修复 → REQ-SC-E01~E03）**：S7 真实扫描件 HITL（20 页部令）实证 DeepSeek-OCR 输出为 Markdown/LaTeX 形态，解析器纯文本假设三处失配——①伪影穿透：# 标记破坏编号锚定（真标题「## 第一章」「# 第四章」漏判）、\text{—— 11 ——}/\(4.2\)/\[ - 2 - \] 入文；②OCR 硬换行段首行（第X条…）命中 isPdfTitleRow 无条件编号路径误判 HEADING，且续行合并的结构行豁免引用同一判定 → 「豁免出合并→坐实标题」正反馈（5 假标题进 headingPath）；③中文章节无 level 映射 + 无 level-1 锚 → updateHeadingPathByText（ChunkingServiceImpl.java:1007-1011，size>=level 弹栈）把第三章/第五章嵌套为第二章之子（headingPath 世系塌陷）。修复三件：stripOcrMarkdown 入口归一化（E01）/ isOcrTitleRow 编号白名单收窄（E02，主循环与合并豁免两处同断；条级排除属 domain 裁决，可按文档域推翻）/ titleLevel 中文映射 章→1、节→2（E03）。反馈环 OcrMarkdownArtifactTest（生产同款 OCR 文本 + 空文字层真 PDF 全管线，RED 3/3 → GREEN 3/3，7s 确定性）；knowledge 全量 306/306 零回归（几何链路/ai-chunking isPdfTitleLikeLine 零影响实证）。遗留观察：跨页断句不合并（快照 #5 页内设计边界）在法规连续文体上代价显性化——选择性跨页合并登记后续复盘。
- **灰区续表裁决与采样确定性（2026-12-02 增补，REQ-SC-G01~G04/H01~H02，用户「idd完整走完」链授权）**：
  严格续表判定失败但弱信号成立（页相邻+仅残迹+表头列数差 ≤1+边界行格数一致）时经 BoundaryMergeJudge
  （构造注入 LlmService，模型回退链 REQ-CR-06 同构）裁决边界行续接（temperature=0、JSON 校验自纠一次、
  20s 超时、单文件上限 4 次，REQ-SC-G02/G03）；advisor 经 ParseOptions 瞬时织入（IngestionConsumer 按
  双层开关接线，canonicalOptions 显式八字段不含 advisor，null 与空对象同键）。「规则补齐只认 LLM 原始
  标记」纪律：合并判定只采 LLM 裁决，规则不得放大规则生成的结论（MinerU llm_cell_merge 蓝图）。
  H01 采样确定性——OcrService 请求体固定 temperature=0（两 prompt 路径），真件两次重摄形态漂移
  （markdown 表/围栏/LaTeX+HTML）源自默认采样随机性；H02 排查结论——OcrService 参数面仅 engine 槽位
  （DS-OCR 任务式不接受定制 prompt，HF #89 源码注释实证），强化重试=配置层挂高质量引擎变体（LA-03
  语义不变），采样/DPI 类调优登记引擎侧债务。载荷 v7（REQ-SC-D10 第五次执行）。
- **REQ-SC-D10 首次执行（2026-11-30）**：跨页续表合并与表格行豁免页眉脚清理上线，解析产物随之改变，载荷版本按纪律升至 v3（PAYLOAD_VERSION 版本史第三条）。页眉脚清理三路径的表格行豁免是对 C01/C02 的行为收紧——原实现把页首带的表格行当页眉剥掉（表头被数据行顶替、表整张消失），需求与证据见 chunk-management spec §4.9 REQ-CT-06。
- **2026-11-29 诊断（载荷版本未随解析行为升版 → REQ-SC-D10）**：批次 5 增量改了解析行为（E04 array 归一化 / B05 跨页合并）但 PAYLOAD_VERSION 仍为 1——原注释只把升版绑定「schema 变更」，漏了「schema 不变但产物变了」。修复前构建写入的 v1 条目因此仍被判有效：鲜活农产品通知同字节重传后，array 残渣与旧构建产物逐字相同（含相同 OCR 错字），E04 修复对其不生效。反馈环：E04 探针（生产页 7 真实 OCR 文本直探 stripOcrMarkdown，零残留 → 代码有效）+ v1 脏载荷回归（RED：命中并原样返回残渣 → 升 v2 后 GREEN）。修法：PAYLOAD_VERSION 1→2，历史 v1 条目一次性失效；既有测试载荷改经 atCurrentVersion 对齐当前版本。「同版本缺 ocrPageNumbers 仍命中」用例语义随之更新（只测重建容错）。**纪律**：今后任何改变 ParseResult 产物的解析器变更，PR 必须同时升 PAYLOAD_VERSION。

## 边界设计 {#seam}

**What varies:** 扫描件形态（纯扫描件 / 「OCR 识别 PDF」混合层 / 真实内容图混排）、OCR 输出的行切分质量、解析成本分布（OCR/ASR 引擎与参数组合）、缓存介质的可用性。
**Adapters:** 缓存读写单实现（MinIO 唯一介质，快照 #9 裁决）——不设正式介质接口缝，故障路径即降级面（三操作恒不抛出）。深挖机会：未来引入本地盘二级缓存或 Redis 键索引时，在 cache 实现内替换介质，IF-013 签名不变。
**Stable side:** 摄入管线（IngestionConsumer）只依赖 IF-013 签名与旁路不变量；三项治理行为是解析器内部实现，调用方零感知；分片域（chunk-management）零接触——缓存止于 ParseResult，分片消费路径不改。
**Placement rationale:** 缓存服务落 parser 包、与 ParseResult/ParseOptions 同域——键构成依赖解析域类型（八字段/llmModel/解析方法），放消费层会把键公式泄漏进编排层。三项治理行为不立缝：MediaExtractor 过滤链与 parsePdf 装配是唯一真实落点，再包一层只会是浅模块（删除测试不过——复杂度并不消失，因为它本就不存在）。与 ai-chunking 的边界：85% 阈值同源引用（常量互引 + 同一术语「扫描底图」），AI分片本体本链不改；与 parse-strategy 的边界：ParseOptions 八字段与 llmModel 是键的输入，策略定义/绑定本体不改。

## 追溯 {#trace}

- 底图覆盖率过滤（MediaExtractor.extractPdfImages 过滤链追加规则，解析器内部行为）→ REQ-SC-A01、REQ-SC-A02（阈值判定与判定失败放行）
- 真实内容图口径保持（ImageFilter 五规则与 ImageDedup 频次去重不受影响）→ REQ-SC-A03
- 续行合并状态机（OCR 装配路径页内 transform，解析器内部行为）→ REQ-SC-B01、REQ-SC-B02（终结符收段与无终结符页内并入）
- 续行合并连字符拼接与几何链路不启用 → REQ-SC-B03、REQ-SC-B04
- 页眉脚位置兜底（OCR 页数 <2 时替换频次法 no-op，12%/87% 同源口径）→ REQ-SC-C01
- 多页扫描件频次法行为保持（兜底不启用）→ REQ-SC-C02
- 表格行豁免页眉脚清理（chunk-management REQ-CT-06，2026-11-30）：C01 位置兜底与 C02 频次法对表格形态行不再剥离
- 灰区续表对探测（isGrayZonePair 弱信号）→ REQ-SC-G01
- LLM 边界裁决（BoundaryMergeJudge，temperature=0/自纠/超时）→ REQ-SC-G02
- 裁决合并与降级（上限 4 次/保守不并）→ REQ-SC-G03
- 双层开关与载荷 v7（wire 织入/advanced parse.llmMergeBoundary）→ REQ-SC-G04
- 采样确定性（OcrService temperature=0）与强化引擎槽位排查结论 → REQ-SC-H01、REQ-SC-H02
- 载荷升 v5/v6/v7（E04 反斜杠残缺/合并容噪/灰区裁决+残渣重构，REQ-SC-D10 第三~五次执行）→ REQ-SC-D10
- 表格页定向重试（DocumentParserImpl isSuspiciousTablePage/alternateOcrEngine，layout-aware #26）→ file-ingestion REQ-LA-03
- 双栏列检测重排与视觉标题三重证据（DocumentParserImpl reorderColumns/isVisualTitleRow，layout-aware #26）→ file-ingestion REQ-LA-01、REQ-LA-02
- 解析产物缓存键构成与内容寻址自然失效 → REQ-SC-D01、REQ-SC-D07
- 缓存命中旁路与视频切片依赖 → REQ-SC-D02、REQ-SC-D03
- 缓存 best-effort 写入与写失败降级 → REQ-SC-D04、REQ-SC-D05
- 缓存格式白名单（docx/pptx 零缓存往返）→ REQ-SC-D06
- 缓存删除 best-effort 清理 → REQ-SC-D08
- 缓存零 DDL（schema.sql ↔ SchemaInitializer 零变更）→ REQ-SC-D09
- 缓存介质/键语义/白名单/旁路裁决 → ADR-0014-PARSE-ARTIFACT-CACHE
- 四行为族生效范围（仅新摄入与重分片执行路径，存量不回填）→ REQ-SC-A04
- OCR 输出形态归一化（stripOcrMarkdown，OCR 兜底入口，2026-11-29 诊断增量）→ REQ-SC-E01
- 载荷版本随解析行为变更升版（PAYLOAD_VERSION v2，2026-11-29 诊断）→ REQ-SC-D10
- OCR 编号标题白名单（isOcrTitleRow，主循环与合并豁免同源，诊断增量）→ REQ-SC-E02
- 中文序号章/节层级映射（titleLevel，诊断增量）→ REQ-SC-E03
- 多行 LaTeX 数组归一化（stripOcrMarkdown 跨行形态 + 保守门，2026-11-29 批次 5 增量）→ REQ-SC-E04
- 选择性跨页合并（mergeOcrPagesAcrossPageBoundary，页眉脚剥离后页内合并前，批次 5 增量）→ REQ-SC-B05
- preview 接入解析产物缓存（FileServiceImpl.previewChunks load/store，键参数与摄取对齐，批次 5 增量）→ REQ-SC-F01
- 缓存日志可判别（load 对象不存在 INFO/真故障 WARN、store 成功 INFO，批次 5 增量）→ REQ-SC-F02
- OCR 表格分片低置信标记（ocrPageNumbers + ChunkData.extractionResult → kb_chunk.extraction_result 既有列，零 DDL，批次 5 增量）→ REQ-SC-F03

## 代码 {#code}

```yaml
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/ParseArtifactCache.java
  description: IF-013 定义接口——load/store/supports/purge 操作签名（恒不抛出旁路契约）与 CacheKey 内容寻址键 record；supports 为白名单判定外露（preview 接入复用，REQ-SC-F01）
  covers: [IF-013]
  status: developed
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/ParseArtifactCacheImpl.java
  description: IF-013 实现——键派生（SHA256+八字段规范化+llmModel+有效解析方法）、载荷白名单投影（含扫描页集合随行投影）与 v 版本门禁、白名单判定、MinIO 命名空间、purge 回源前缀清理；load/store/purge 恒不抛出 + 日志可判别（对象不存在 INFO/真故障 WARN/store 成功 INFO）
  covers: [IF-013]
  status: developed
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/MediaExtractor.java
  description: file-ingestion 解析管线宿主——本链在 extractPdfImages 过滤链追加扫描底图覆盖率规则（isScanBaseImage，渲染盒面积/页面面积 ≥0.85 判定 + 渲染盒缺失像素面积回退 + 判定异常放行 warn）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/ScanBaseImageFilterTest.java
  description: S1 底图跳过主链——覆盖率三档 84/85/86/混合层/渲染盒缺失回退/判定异常放行（evil Map 直注 + 子类覆写抛出）/真实内容图与五规则频次去重回归（PDFBox 真实例 + MinIO 捕获）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/LineJoiningTest.java
  description: S2 续行合并——终结符宽集合逐类/闭合标点跟随/无终结符页内并入不跨页/连字符无空格拼接/joinSep 补空格/结构行豁免/几何链路 paraGap 回归（mock OcrService + 空白页真解析）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/HeaderFooterFallbackTest.java
  description: S3 页眉脚位置兜底——单页 12%/87% 位置带剔除/带内页码行/编号标题豁免/终结符正文保留/≥2 页频次法不变孤行页眉保留（红绿判别面）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/ParseArtifactCacheTest.java
  description: S4+S5 缓存三态与键矩阵——命中字段级重建/视频时间戳往返/未命中与损坏三态/幂等同键/12 变体键矩阵/白名单外零往返/best-effort 写入/零二进制载荷/写失败不抛/内容替换换键/purge 前缀清理与失败不阻断
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/consumer/IngestionScanChunkingPipelineTest.java
  description: S6 管线装配——缓存命中 OCR 计数为零/未命中解析并写缓存/读写故障旁路 completed/双重入库端到端消失/真实内容图 4.6 共存/重分片命中免重跑/音频切片按时间戳从原文件切割（真解析×真分片×真 MediaExtractor）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/ScanChunkingZeroSurfaceGuardTest.java
  description: S6 零面结构守护——双处 DDL 零变更/控制器零新端点/ParseArtifactCache+isScanBaseImage+joinOcr 触达面仅 parser 包与两宿主且无 @Scheduled（仅新摄入与重分片，存量不回填）
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/BoundaryMergeJudge.java
  description: 灰区续表 LLM 边界裁决实现——双层开关/模型回退链/保守 prompt/temperature=0/JSON 校验自纠/20s 超时/null 降级（REQ-SC-G01~G04）
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/BoundaryAdvisor.java
  description: 裁决器函数式接口——ParseOptions 瞬时织入（非缓存键成分），null=失败降级保守不并
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/GrayZoneBoundaryMergeTest.java
  description: 灰区裁决测试（8 例，REQ-SC-G01~G04）——真件表头漂移三态（true 合并/false 不并/null 降级）/弱信号零调用/单文件上限 4 次/开关关闭/残迹越过/入参契约/预算直驱
- path: fastrag-ai/src/test/java/com/fastrag/ai/ocr/OcrServiceBodyTest.java
  description: OCR 请求体采样确定性测试（2 例，REQ-SC-H01）——两 prompt 路径 temperature=0
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/OcrMarkdownArtifactTest.java
  description: OCR 形态类缺陷标准反馈环（生产同款 OCR 文本 + 空文字层真 PDF 全管线）——E1 伪影剥离/E2 假标题与合并豁免/E3 章级层级 + E04 多行 LaTeX array 脚手架剥离与 B05 跨页断句拼回（批次 5 增量回归面）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/service/impl/FileServicePreviewCacheTest.java
  description: F01 preview 接入缓存——白名单命中免重跑解析/未命中按摄取同径解析并写缓存（键参数对齐断言）/自定义临时策略零缓存往返/白名单外格式维持现状（批次 5 增量）
```

注：MediaExtractor.java 为既有文件的增量宿主，在此登记是为 `idd trace` 可达（所有权归 file-ingestion 解析管线）。DocumentParserImpl.java、IngestionConsumer.java、FileServiceImpl.java 已分别由 modules/parse-strategy.md 与 modules/source-preview.md 登记（DUP004 一文件一属主纪律），本链在其内的增量落点分列如下，以 `## 逻辑` Module Interactions 的指针为准。
DocumentParserImpl（诊断增量）：joinOcrContinuationLines/stripOcrHeadersFootersFallback/assemblePageNodes OCR 分支/stripOcrMarkdown/isOcrTitleRow/titleLevel 中文映射（REQ-SC-E01~E03）。
DocumentParserImpl（批次 5）：stripOcrMarkdown 多行 LaTeX array 与保守门、mergeOcrPagesAcrossPageBoundary 选择性跨页合并、ocrPageNumbers 填充（REQ-SC-B05、REQ-SC-E04）。
IngestionConsumer：parse 调用点缓存查询与 best-effort 写入（双重 try/catch 旁路降级）+ 4.2 OCR 表格低置信标记（REQ-SC-F03）。
FileServiceImpl：cleanupFileData purge 前置 + previewChunks 缓存接入（REQ-SC-F01）。
ChunkData.extractionResult 内存承载与 StorageServiceImpl 落库透传（kb_chunk.extraction_result 既有列零 DDL）。
诊断回归 OcrMarkdownArtifactTest（parser 包）以生产同款 OCR 文本驱动全管线，为 OCR 形态类缺陷的标准反馈环。

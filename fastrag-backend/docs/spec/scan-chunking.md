---
name: Scan Chunking
summary: 扫描件分片治理——扫描底图跳过修复双重入库、OCR 续行合并、单双页页眉脚位置兜底、解析产物缓存（MinIO 旁路，重分片免重跑 OCR/ASR）。
type: spec
id: SPEC-SCAN-CHUNKING
status: draft
updated: 2026-11-29
hash: "6d987382e99e"
summaryHash: "6d987382e99e"
---

# 扫描件分片治理（scan-chunking）— 需求规格

> 2026-11-28 由 idd-spec 依据根 CONTEXT.md「扫描件分片术语」节与「扫描件分片治理决策快照」#1-14（2026-11-27 批次滚动，批次 2/3/4 部分裁决为代裁）编写。spec 只把决议转成 EARS 需求，不重新裁决已决事项。
> 2026-11-29 批次 5 增补（两份真实扫描件 S7 证据驱动，决议见快照 #15-18）：
> REQ-SC-E04 多行 LaTeX array 归一化；REQ-SC-B05 选择性跨页合并（修订快照 #5 页内边界）；
> 新增 F 组「preview 接入缓存与观测性」REQ-SC-F01~F03（含表格低置信标记零 DDL）。
> 事实基线：PDF 双链路解析（几何行 + 扫描页 <50 字符 OCR 兜底）与嵌入图片提取/OCR/按页归并已有（file-ingestion REQ-D02/C05/C06）；ai-chunking REQ-D01② 已有「扫描底图（≥85% 页面）跳过」同口径先例；OCR 页眉脚跨页频次法在页数 <2 时跳过（DocumentParserImpl.java:551-553）；ParseOptions 八字段（ParseOptions.java:22-36）。本链**零新端点、零 DDL**（缓存产物走 MinIO 对象）。

## 范围 {#scope}

扫描件分片治理是摄取管线对扫描件 PDF 分片质量的治理特性族（第 24 项特性，后端单链），覆盖四项治理行为：①**扫描底图跳过**——以纯覆盖率阈值（≥85% 页面面积）把嵌入整页底图排除出图片提取链，修复纯扫描件「页 OCR 文本分片 + 底图 OCR 图片分片」的双重入库缺陷；②**OCR 续行合并**——扫描页 OCR 文本的段落重建（行尾无终结符并入下一行、连字符去连字符合并），仅扫描页 OCR 链路（geometric=false）生效；③**扫描页页眉脚位置兜底**——跨页频次法不可用（<2 页）时按几何链路同源的 12%/87% 位置阈值剔除页眉脚行；④**解析产物缓存**——按文件内容与解析参数等键控持久化 ParseResult 中间产物（MinIO 旁路），重试/重分片命中缓存免重跑解析与 OCR/ASR。解析/提取/归并的既有实现归 file-ingestion，本链只声明四项新行为与降级语义；全部治理行为仅对新摄入与重新分片生效，存量不回填。

## 排除范围 {#out-of-scope}

- **多栏阅读顺序还原**：依赖版面感知解析升级（版面感知 OCR 输出字号/块结构），登记后续。〔快照 #13①〕
- **扫描页无编号视觉标题推断**：OCR 合成行全等高，isPdfTitleRow 的几何证据（行高 ≥ 页内中位×1.12）恒假，仅显式编号路径存活；视觉标题推断依赖版面感知 OCR 输出，与多栏还原同源依赖，一并登记后续。文本启发式放宽不采（isPdfTitleRow 注释明令避免的误判源）。〔证据：DocumentParserImpl.java:641-650 ‹CERTAIN›〕〔快照 #8/#13②〕
- **bbox 坐标级溯源**：页级溯源（source-preview 链）已达标且文本搜索高亮在位，坐标级为升级项。〔快照 #13③〕
- **形近字规则库/置信度路由**：VLM OCR 下低优先，登记后续。〔快照 #13④〕
- **存量回填**：不回填，新摄入与重新分片生效（重分片是用户显式动作，见 REQ-SC-A04）。〔快照 #4/#13⑤〕
- **解析/提取/归并既有实现**：DocumentParser 双链路解析、嵌入图片提取与 OCR 按页归并、噪声清洗归 file-ingestion（REQ-C05/C06/D02）——本链只声明底图跳过、续行合并、页眉脚兜底、缓存四项新行为与降级语义，既有行为仅以回归基线 REQ 断言（REQ-SC-A03/B04/C02/D06）。〔快照 #1〕
- **超长表格行组切分+表头重复**：已实现（handleAtomicOverflow/splitTableByRow，excel_row 豁免），剔除出链。〔证据：ChunkingServiceImpl.java:1330 ‹CERTAIN›〕〔快照 #2〕
- **频次去重（ImageDedup）与图片分片类型**：同图多次出现的模板过滤是另一机制，图片分片（真实内容图 + OCR 图注）是正当分片类型——底图跳过只针对 ≥85% 整页底图，两者均不变。〔根 CONTEXT.md「双重入库」词条 Avoid〕
- **AI分片 / 解析策略 / Re-chunk 编排本体**：AI分片是交互式加工工作流（另一物）、解析策略定义与绑定归 parse-strategy、重分片物理编排归 chunk-management——本链是其受益者，不是其修改者。〔根 CONTEXT.md「扫描件分片治理」词条 Avoid〕

## 术语 {#terms}

- 定义主体（根 CONTEXT.md「扫描件分片术语」节）：**扫描件分片治理（Scan Chunking）**、**扫描底图（Scan Base Image）**、**双重入库（Double Ingestion）**、**续行合并（Line Joining）**、**解析产物缓存（Parse Artifact Cache）**。命名一律用词条词，不使用各词条 Avoid 同义词。
- 其余引用：**扫描页**（页级字符 <50 走整页 OCR 兜底的页，判定标准是文字量非图像面积——根 CONTEXT.md「扫描底图」词条对照概念）、**图片分片**（真实内容图 + OCR 图注的正当分片类型——「双重入库」词条对照概念）、**重新分片（Re-chunk）**（本链的受益者：缓存命中使其免重跑解析）、**Ingestion Pipeline**（fastrag-backend/CONTEXT.md，摄取管线编排）。

## 功能需求 {#requirements}

### A 扫描底图跳过（Scan Base Image Skip）

纯扫描件的每一页既产出「整页 OCR 文本分片」，又被嵌入图片提取链当普通图提取并 OCR 成「底图图片分片」——同一页正文两份近似文本入库（双重入库），污染检索与分片计数。扫描底图的唯一判据是图像渲染覆盖率：嵌入 PDF 且渲染覆盖 ≥85% 页面面积的整页图像（纯扫描件的底版或「OCR 识别 PDF」的图像层），判定不依赖该页是否走了 OCR 兜底。落点是 MediaExtractor.extractPdfImages 既有过滤链（小图/面积/页眉脚位置等规则之外追加底图规则），真实内容图（<85%）照常提取。ai-chunking 区域框选已有同口径先例，两侧判定保持一致。

- **REQ-SC-A01**：当解析 PDF 提取嵌入图片时，系统应将渲染覆盖 ≥85% 页面面积的整页图像（扫描底图）排除出提取结果；覆盖率判定只依赖图像面积与页面面积之比，不依赖该页是否走了 OCR 兜底（同时覆盖纯扫描件与「OCR 识别 PDF」混合层）。〔证据：MediaExtractor.java:353 extractPdfImages 过滤链（:389-402 既有规则）‹CERTAIN›〕〔快照 #3〕
- **REQ-SC-A02**：如果底图覆盖率判定失败（图像渲染或面积计算异常），系统应放行该图进入既有提取流程并 warn 记账，不得因判定失败丢图或中断解析——底图跳过永不阻断摄入。〔快照 #12 降级范式；conventions.md §3〕
- **REQ-SC-A03**：真实内容图（覆盖率 <85%）的提取、OCR 图注与按页归并行为应维持 file-ingestion 既有口径不变（REQ-C05/C06），装饰性图片五规则过滤与 ImageDedup 频次去重不受底图跳过影响。〔证据：IngestionConsumer.java:269-339、ImageFilter.java:11-63 ‹CERTAIN›〕〔快照 #2〕
- **REQ-SC-A04**：本特性全部治理行为（底图跳过、续行合并、页眉脚兜底、缓存）应仅对新摄入与重新分片（Re-chunk）两条管线执行路径生效；系统不提供存量文件分片质量的批量回填。〔快照 #4；source-preview REQ-B06 同款惯例〕

### B OCR 续行合并（Line Joining）

OCR 输出按行切分，段落被打散成行级碎片，分片质量与父子聚合都受影响。续行合并是段落重建启发式：行尾无终结标点的行并入下一行（Docling 同款思路），仅扫描页 OCR 链路（geometric=false）生效——OCR 合成行无真实坐标，合并在页内进行、天然免疫跨页误吞；几何链路已有间距分段（paraGap），双链路同开会双口径冲突且需全量回归既有基线，不启用。

- **REQ-SC-B01**：当扫描页 OCR 文本行的行尾字符属于终结符宽集合（。！？；… 或西文 ?!.），或行尾为闭合引号/括号且其前一字符为终结符时，系统应判定该行完整、不并入下一行。〔证据：isPdfTitleLikeLine 既有标点集合同族（DocumentParserImpl.java:622-623）‹CERTAIN›〕〔快照 #6，代裁〕
- **REQ-SC-B02**：在扫描页 OCR 链路（geometric=false）状态下，当 OCR 文本行行尾无终结符时，系统应将该行并入下一行继续判定，直至遇到行完整的行或页尾；合并仅在页内进行、不跨页。〔证据：DocumentParserImpl.java:229 OCR 装配路径 ‹CERTAIN›〕〔快照 #5/#6，代裁〕
- **REQ-SC-B03**：当扫描页 OCR 文本行行尾为连字符（英文跨行断词）时，系统应去除行尾连字符并与下一行无空格拼接。〔快照 #6，代裁〕
- **REQ-SC-B04**：几何链路（geometric=true）的段落装配应维持现状（间距分段 paraGap 既有口径不变），续行合并不得在几何链路启用。〔证据：DocumentParserImpl.java:231、:425-426 ‹CERTAIN›〕〔快照 #5，代裁〕
- **REQ-SC-B05**：续行合并应支持**选择性跨页**——页眉脚剥离先行后，当扫描页 OCR 链路中前页最后一非空行无终结符（endsWithSentenceTerminator 既有判定）且非结构行、后页首行非结构行（isOcrTitleRow/| 前缀/tab 列判定既有）时，系统应将后页前导行（至首个终结符行含、遇结构行即停）并入前页行列表，页号归前页；不满足条件保持页界；几何链路不参与。〔2026-11-29 两份法规文体育页界断句实证：依法负责或/者参与、应当/在收到〕〔快照 #17 修订 #5 页内边界〕

### C 扫描页页眉脚位置兜底（Header/Footer Position Fallback）

扫描页 OCR 文本的页眉脚清理走跨页频次法（stripHeadersFooters），页数 <2 时该方法直接跳过，单双页扫描件的页眉页脚行会混入正文分片。兜底复用几何链路的 12%/87% 位置阈值口径，仅在跨页频次法不可用（<2 页）时启用；多页扫描件维持既有频次法行为，不并行启用。业界 5% 边缘带更激进（扫描书籍窄边距误删风险）不采。

- **REQ-SC-C01**：当扫描页数 <2（跨页频次法不可用）时，系统应对扫描页 OCR 文本启用页眉脚位置兜底：按页眉脚边缘带位置口径（与几何链路 12% 顶带 / 87% 以下底带阈值同源）剔除页眉/页脚/页码行。〔证据：DocumentParserImpl.java:551-553 n<2 跳过、:370-374 inRowEdgeZone 12%/87% ‹CERTAIN›〕〔快照 #7，代裁〕
- **REQ-SC-C02**：扫描页数 ≥2 时页眉脚清理应维持既有跨页频次法行为不变，位置兜底不启用。〔证据：DocumentParserImpl.java:551-553 ‹CERTAIN›〕〔快照 #7，代裁〕

### D 解析产物缓存（Parse Artifact Cache）

重试/重新分片会重跑整条解析链，扫描页逐页 OCR、视频关键帧 OCR+ASR、音频 ASR 是重成本所在。解析产物缓存把 ParseResult 中间产物（节点/分段/图片/页信息）按内容等键控持久化，命中时跳过解析直入分片——分片/embedding 参数调优与重分片免重跑解析与 OCR。缓存是旁路：任何缓存故障（写失败/读失败）都降级为无缓存路径，永不阻断摄入。介质为 MinIO 对象存储、零 DDL；格式白名单 pdf/video/audio（docx/pptx 解析快且 ParseResult.images 携带二进制字节，序列化膨胀，不缓存）。

- **REQ-SC-D01**：缓存键应由文件字节 SHA256、ParseOptions 八字段（ocrEngine/asrEngine/language/encoding/videoStrategy/keyframeInterval/timeRanges/fileName）规范化序列化与策略解析侧 llmModel 共同构成；当任一构成项变化（换 OCR/ASR 引擎、换增强模型、改裁剪参数、内容替换）时，系统应将其视为不同缓存条目。〔证据：ParseOptions.java:22-36 八字段、DocumentParserImpl.java:165/:237-239 ocrEngine/llmModel 消费 ‹CERTAIN›〕〔快照 #11〕
- **REQ-SC-D02**：当缓存查询命中且产物完整可读时，系统应跳过解析及其重成本子步骤（扫描页逐页 OCR、关键帧 OCR/ASR、音频 ASR），以缓存产物直入分片环节；缓存命中但产物读取/校验失败时按未命中处理（回退完整解析），摄入不中断。〔快照 #12 旁路语义〕
- **REQ-SC-D03**：视频文件缓存命中后，音频切片步应仍按时间戳从原文件切割（缓存产物无需携带音频切片，无缓存外依赖）。〔证据：IngestionConsumer.java:242-263 既有切片步 ‹CERTAIN›〕〔快照 #10〕
- **REQ-SC-D04**：当缓存未命中时，系统应完成正常解析并在解析成功后 best-effort 写入缓存产物，写入动作不改变解析与分片主流程的结果。〔快照 #12〕
- **REQ-SC-D05**：如果缓存写入失败，系统应仅 warn 记账并继续正常分片流程——摄入不得因缓存写失败而失败、中断或置错误终态。〔快照 #12，降级语义硬性；conventions.md §3〕
- **REQ-SC-D06**：解析产物缓存应仅覆盖 pdf/video/audio 三类格式；docx/pptx/文本/图片等其余格式的解析应维持现状（不读写缓存）。〔快照 #10〕
- **REQ-SC-D07**：当文件内容被替换（replaceOriginalFile 等）时，系统应因文件字节哈希变化自然指向新缓存键——旧产物失效无需主动失效动作，不出现跨内容命中的错配。〔证据：FileServiceImpl.java:280-314 replaceOriginalFile ‹CERTAIN›〕〔快照 #11/#12〕
- **REQ-SC-D08**：当文件被永久删除时，系统应 best-effort 清理其关联缓存产物对象；清理失败仅记账不阻断删除，未清理的孤儿对象登记后续处置（本期不提供自动过期清理）。〔证据：FileServiceImpl.java:565-620 永久删除清理链 ‹CERTAIN›〕〔快照 #12〕
- **REQ-SC-D09**：解析产物缓存应零 DDL——不新增 MySQL 表/列，`init-scripts/schema.sql` 与 SchemaInitializer 均无变更（产物持久化于对象存储）。〔快照 #9〕
- **REQ-SC-D10**：当任何改变 ParseResult 产物的解析器行为发生变更时（即便载荷 schema 不变），载荷版本（PAYLOAD_VERSION）必须同步升版——旧版本条目按未命中回退、触发完整重解析。违反后果（2026-11-29 生产实证）：E04/B05 上线后未升版，修复前构建写入的 v1 条目仍被判有效，同字节文件重传后 array 残渣与旧构建产物逐字相同，修复对其不生效。〔证据：ParseArtifactCacheImpl.PAYLOAD_VERSION 版本史 + ParseArtifactCacheTest v1 脏载荷回归 ‹CERTAIN›〕

### E OCR 输出形态归一化（OCR Output Normalization）

> 2026-11-29 诊断增量（/idd-diagnose）：S7 真实扫描件 HITL 实证 DeepSeek-OCR 实际输出为 Markdown/LaTeX 形态而非解析器假设的纯文本，三联缺陷（伪影穿透 / 条级假标题 / 标题栈塌陷）。回归基线 `OcrMarkdownArtifactTest` 以生产同款 OCR 文本驱动全管线。

- **REQ-SC-E01**：扫描页 OCR 兜底文本应在其进入行装配前归一化 Markdown/LaTeX 伪影——行首 `#` 标题标记剥离（恢复编号锚定）、`**` 加粗剥离、`\text{...}`/`\(...\)`/`\[...\]` 解包（解包后页码行落入头尾带，由既有 isPageNumberLine 剔除机制接住）；几何链路文字层无标记，零影响。〔证据：DocumentParserImpl.java stripOcrMarkdown ‹CERTAIN›〕
- **REQ-SC-E02**：OCR 链路（geometric=false）标题编号证据应收窄白名单——仅 章/节/篇/部分 与多级阿拉伯编号（1.2/1.2.3）成立；第X条 段首行与 一、/1、 单层枚举一律按正文（OCR 硬换行使「短行+编号」证据失效，生产实证 20 页法规 5 个假标题）；续行合并的结构行豁免与主循环标题判定必须同用该白名单（防「豁免出合并→坐实标题」正反馈）；几何链路仍走完整 TITLE_NUMBERED。〔证据：DocumentParserImpl.java isOcrTitleRow/OCR_TITLE_NUMBERED ‹CERTAIN›〕〔domain 裁决：条级排除可按文档域推翻〕
- **REQ-SC-E03**：中文序号标题应映射层级——第X章/篇/部分 → level 1（顶层兄弟）、第X节 → level 2（章的子级）；阿拉伯编号维持点分层级。栈语义（size>=level 弹栈）在无 level-1 锚时会把后续同层章节全部挂到首元素之下（headingPath 世系塌陷，生产实证「第二章 > 第三章/第五章」）。〔证据：DocumentParserImpl.java titleLevel 中文映射 + ChunkingServiceImpl.java:1007-1011 updateHeadingPathByText ‹CERTAIN›〕
- **REQ-SC-E04**：stripOcrMarkdown 应处理多行 LaTeX 数组形态——跨行 `\[...\]` 解包、`\begin{array}{...}`/`\end{array}`/`\hline` 脚手架剥离、`\\` 行分隔转换行、`\underline{...}` 解包；跨行处理仅在文本出现 `\begin{array}` 或行首 `\[` 时启用（保守门，防误伤普通文本）。〔2026-11-29 鲜活农产品通知页 8 生产实证：array 脚手架残留入 chunk〕〔快照 #16〕

### F preview 接入缓存与观测性（Preview Cache Integration & Observability）

> 2026-11-29 批次 5 增量（两份真实扫描件 S7 证据驱动）：previewChunks 直连 parse 与摄取并发双跑（20 页 OCR 成本翻倍）、缓存日志两轮 run 均无法确认 store 成功、密集表格页 VLM OCR 幻觉（information/信息填充行）接受现状但需标记。

- **REQ-SC-F01**：策略预览（previewChunks）应接入解析产物缓存——白名单格式（复用 IF-013 白名单判定）且按文件绑定策略解析（非自定义临时策略）时，以与摄取一致的键参数（自动匹配策略 id + null options）查询缓存：命中以缓存产物直入预览分片（免重跑 OCR），未命中解析后 best-effort 写缓存，解析口径与摄取同径（缓存产物一致，防异源产物以同键互污）。键边界：processing_config 一次性覆盖项（引擎/裁剪参数）不一致时异键，属正确 miss，不跨键命中。〔观测实证：preview 直连 parse 与摄取并发双跑，20 页 OCR 成本翻倍〕〔快照 #18〕
- **REQ-SC-F02**：缓存日志应可判别——load 对象不存在记 INFO「缓存未命中（对象不存在）」（旁路正常态），真实故障（读失败/序列化失败等）记 WARN 带原因；store 成功记 INFO（键 + 字节数）。〔两轮 run 均无法从日志确认 store 成功，观测性缺陷〕〔快照 #18〕
- **REQ-SC-F03**：来自扫描页 OCR 的表格分片应打低置信标记——ParseResult 增加 ocrPageNumbers 字段内存承载（parsePdf 填充扫描页集合，缓存载荷投影随行），分片后对 chunkType=table 且页码命中的分片以 extractionResult JSON 既有列（kb_chunk.extraction_result）承载标记 `{"ocrTableLowConfidence":true}`，零 DDL；不做通用垃圾行过滤、不做表格专用引擎路由（误伤真实品种名 / 挂版面感知专项）。〔幻觉治理裁决快照 #15〕

### G 灰区续表裁决与采样确定性（Gray-zone Adjudication & Sampling Determinism）

> 2026-12-02 增补（同文件两次重摄真件证据）：附件1 真续表因 OCR 表头漂移（3列 vs 2列）被严格判定拒绝
> 而切碎；DS-OCR 跨次运行输出形态完全漂移（markdown 表 / 代码围栏 / LaTeX+HTML 三种）。跨页表合并灰区
> 裁决蓝图参照 MinerU llm_cell_merge（确定性先行、LLM 只裁边界、保守 prompt、失败单点降级）。

- **REQ-SC-G01**：灰区续表对探测——mergeCrossPageTables 严格判定（REQ-CT-05 四条件）失败后，相邻
  TABLE 对满足页相邻（续表起始页 = 前表末页 + 1）、两表间仅页码残迹节点（≤2 个，REQ-CT-09 同源判定）、
  行结构近似（表头列数差 ≤1 且前表末数据行与续表首数据行单元格数一致）时构成灰区续表对，进入 LLM 边界
  裁决；弱信号不满足维持保守不并。〔证据：真件附件1 表头漂移形态；DocumentParserImpl
  mergeCrossPageTables/isContinuationTable/isPageResidueNode ‹CERTAIN›〕
- **REQ-SC-G02**：LLM 边界裁决——灰区对送 llmModel 回退链（策略级 → kb.llmModel → kb.graphLlmModel，
  须 online，REQ-CR-06 同构），输入前表末数据行 + 续表首数据行 + 各自表头，输出单值 0/1（1=下页首行
  续接上页末行，应合并）；temperature=0、JSON 校验、校验失败自纠重试一次后放弃、超时 20s；prompt 保守
  纪律（依据不足返回 0、仅使用输入信息、防注入）。〔蓝图：MinerU llm_cell_merge（temp 0.1 → 0 收紧）〕
- **REQ-SC-G03**：裁决合并与降级——裁决=1 时删除续表表头行、数据行并入前表、前表 pageEnd 延续（表头
  取前表，列按续表数据行对齐补空）；裁决=0 / 失败 / 超时 / 坏 JSON / 超上限 → 保守不并（现状），不置
  错误不阻断（REQ-SC-A02 降级伞）；单文件灰区裁决上限 4 次，超限后灰区对直接保守不并。
- **REQ-SC-G04**：开关与载荷——策略级 advanced parse.llmMergeBoundary.enabled（默认 false）+ yml
  fastrag.parse.llm-merge-boundary-enabled（默认 false，强制）双层开关（REQ-CR-06 同构）；LLM 不可用
  静默降级；灰区合并改变解析产物，载荷版本随批升 v7（REQ-SC-D10 纪律，与 chunk-management REQ-CR-09~12
  同批）。
- **REQ-SC-H01**：采样确定性——OcrService 对 Chat Completions 请求固定 temperature=0（DeepSeek-OCR
  任务式 prompt 与通用 VL 指令式 prompt 两条路径通用），消除采样随机性导致的输出形态漂移；模型不支持
  该参数时由服务端忽略，无害。〔证据：OcrService.java 请求体未含 temperature（默认 temp=1）；同字节
  文件两次重摄 OCR 输出形态完全不同 ‹CERTAIN›〕
- **REQ-SC-H02**：强化引擎槽位（排查结论登记）——OcrService 推理参数面仅暴露 engine 槽位
  （ai.ocr.engines.{code}.url/key/model），DS-OCR 为任务式模型不接受定制 prompt（HF #89，源码注释
  已实证），无模式/DPI/区域裁剪参数面；「强化重试」落地形态 = 配置层挂高质量引擎变体（LA-03
  alternateOcrEngine 既有语义不变），不新增代码；采样/DPI 类引擎级调优登记为引擎侧债务。

## 约束 {#constraints}

- **缓存介质（已裁决）**：MinIO 对象存储——零 DDL 不触 schema 双处同步红线，对齐 uploads/images/segments 既有对象模式；MySQL 新表（DDL 成本 + MB 级 JSON 行体不友好）与本地盘（多实例不一致）不采。可观测面由 REQ-SC-D09 钉住。〔快照 #9〕
- **对象键命名空间约定**：缓存对象使用独立于文件业务前缀（`{kbId}/{fileId}/`）的内容寻址命名空间（键含文件字节哈希，同内容文件天然共享条目）；具体键格式归契约/设计钉住。孤儿对象（REQ-SC-D08 清理失败的残留）登记后续，不设自动过期清理。〔快照 #11/#12〕
- **阈值同源纪律**：底图覆盖率 85% 与 ai-chunking REQ-D01②「扫描底图（≥85% 页面）跳过」同口径，两处判定必须一致，任何一侧调整须双侧同步（同一术语「扫描底图」）；页眉脚兜底 12%/87% 与几何链路 inRowEdgeZone 同源。〔快照 #3/#7〕
- **降级纪律（硬性）**：缓存写失败/读失败（REQ-SC-D02/D05）与底图判定失败（REQ-SC-A02）均不阻断摄入——conventions.md §3 全仓降级范式，任何实现不得让缓存或判定故障升级为摄入失败。〔快照 #12〕
- **生效范围**：仅新摄入与重新分片生效，存量不回填（REQ-SC-A04；source-preview REQ-B06 先例）。〔快照 #4〕
- **ADR 提名**：「解析产物缓存」一篇 ADR（缓存对象格式/键语义存量形成后改键需迁移 + 旁路改变重分片语义 + 介质/白名单选型，符合 ADR 三条件）；底图跳过/续行合并/页眉脚兜底规则可逆，不单独 ADR（source-preview 快照 #14 先例）。〔快照 #14〕

## 验收清单 {#acceptance}

- [ ] 纯扫描件 PDF 摄取后不再出现「页 OCR 文本分片 + 底图 OCR 图片分片」双重入库，每页正文仅 OCR 文本分片（REQ-SC-A01）
- [ ] 覆盖率边界样本（84%/85%/86% 三档）按 ≥85% 阈值一致判定（REQ-SC-A01）
- [ ] 「OCR 识别 PDF」（整页图+文字层混合）摄入后底图不重复入库（REQ-SC-A01）
- [ ] 底图判定异常（渲染/面积计算失败）时该图放行、解析不中断（REQ-SC-A02）
- [ ] 真实内容图（<85%）提取/OCR 图注/按页归并与现状一致，ImageFilter/ImageDedup 行为不变（REQ-SC-A03）
- [ ] 全部治理行为仅在新摄入与重分片路径生效，存量文件无任何批量回填动作（REQ-SC-A04）
- [ ] OCR 行以终结符（。！？；…?!. 或闭合标点跟随）结尾时不并入下一行（REQ-SC-B01）
- [ ] OCR 行无终结符时并入下一行、段落不再逐行断裂，合并不跨页（REQ-SC-B02）
- [ ] 英文跨行连字符合并后去连字符且无空格拼接（REQ-SC-B03）
- [ ] 几何链路段落分段与现状一致（paraGap 口径不变）（REQ-SC-B04）
- [ ] 单页/双页扫描件页眉脚行被位置兜底剔除（12%/87% 口径）（REQ-SC-C01）
- [ ] 多页扫描件页眉脚清理维持跨页频次法现状，兜底不启用（REQ-SC-C02）
- [ ] 相同文件+相同参数重跑（重试/重分片）缓存命中，OCR/ASR 不重跑（REQ-SC-D02）
- [ ] 缓存命中但产物损坏时回退完整解析，摄入完成（REQ-SC-D02）
- [ ] 未命中正常解析并写缓存（REQ-SC-D04）
- [ ] 缓存写失败仅 warn 记账、摄入 completed，无中断无错误终态（REQ-SC-D05）
- [ ] 换 OCR 引擎/换 llmModel/改裁剪参数后未命中旧缓存条目（REQ-SC-D01）
- [ ] 视频缓存命中后音频切片仍按时间戳从原文件切割（REQ-SC-D03）
- [ ] docx/pptx 等非白名单格式解析无缓存读写（REQ-SC-D06）
- [ ] replaceOriginalFile 内容替换后重分片走新键，不命中旧产物（REQ-SC-D07）
- [ ] 永久删除后缓存对象 best-effort 清理；清理失败不阻断删除（REQ-SC-D08）
- [ ] 本链 git diff 中 schema.sql 与 SchemaInitializer 零变更（REQ-SC-D09）
- [ ] v1 载荷（修复前构建产物）命中时按未命中回退，不复用旧解析结果（REQ-SC-D10）
- [ ] 生产同款 OCR 形态文本回归（# 标记/\text{}/\( \)）：真标题识别、无伪影入文（REQ-SC-E01，OcrMarkdownArtifactTest）
- [ ] 生产同款 OCR 形态文本回归（硬换行条款）：无假标题、续行合并不被豁免（REQ-SC-E02，OcrMarkdownArtifactTest）
- [ ] 章级标题为顶层兄弟——headingPath 无「章 > 章」嵌套（REQ-SC-E03）
- [ ] 多行 LaTeX array 形态 OCR 回归：array 脚手架（\begin{array}/\end{array}/\hline/\\/\[ \]）不入分片、\underline 解包、数据内容保留（REQ-SC-E04，OcrMarkdownArtifactTest）
- [ ] 跨页断句拼回：前页末行无终结符且后页首行非结构行时跨页合并成整句、页号归前页；不满足条件保持页界（REQ-SC-B05，OcrMarkdownArtifactTest）
- [ ] 白名单格式策略预览命中缓存免重跑解析（未命中解析后写缓存、自定义临时策略与白名单外不入缓存）（REQ-SC-F01）；
  缓存日志对象不存在记 INFO/真实故障记 WARN/store 成功记 INFO（REQ-SC-F02）；
  扫描页 OCR 表格分片带 {"ocrTableLowConfidence":true} 低置信标记（REQ-SC-F03）
- [ ] HITL 人工项：真实扫描件端到端——双重入库消除观感抽检（REQ-SC-A01 真件验证）
- [ ] HITL 人工项：真实扫描件端到端——续行合并段落语义质量人工审阅（REQ-SC-B02 真件验证）
- [ ] HITL 人工项：真实扫描件端到端——页眉脚剔除准确率人工抽检（REQ-SC-C01 真件验证）
- [ ] 灰区续表对（表头漂移）LLM 裁决 1 → 合并为一表、pageRange 越过残迹延续（REQ-SC-G01、REQ-SC-G02）
- [ ] 裁决 0/超时/坏 JSON/超上限 → 保守不并不阻断摄入（REQ-SC-G03）
- [ ] 灰区弱信号不满足（列数差 >1 或边界行格数不一致）时不触发 LLM 调用（REQ-SC-G01）
- [ ] llmMergeBoundary 开关关闭时灰区对维持现状不并、零 LLM 调用（REQ-SC-G04）
- [ ] v6 及更早载荷命中按未命中回退（REQ-SC-G04 载荷 v7）
- [ ] OcrService 请求体携带 temperature=0（DeepSeek-OCR 任务式与通用 VL 指令式两路径）（REQ-SC-H01）
- [ ] 强化引擎排查结论登记：engine 槽位语义不变，LA-03 alternate 走配置层（REQ-SC-H02）

## 测试策略 {#testing}

经公共接口测试（摄取管线产物、MinIO 对象状态、解析器行为），优先级：

1. **底图跳过判定族**（最高价值，双重入库修复）：过滤链单测——合成覆盖率三档样本（84/85/86）、「OCR 识别 PDF」混合层、判定异常注入放行；管线级断言双重入库消失（扫描 PDF 走解析→提取全链后仅 OCR 文本分片入库）。
2. **续行合并族**：纯函数直测终结符宽集合逐字符、闭合标点跟随、连字符无空格拼接、页内不跨页；几何链路回归（既有 knowledge 模块测试基线零漂移）。
3. **页眉脚兜底族**：单页/双页样本剔除断言；≥2 页频次法回归。
4. **缓存三态族**：命中（OCR/ASR 调用计数为零断言）/未命中/写失败三态；键参数矩阵（换引擎/换模型/内容替换/裁剪参数各自失效）；白名单外格式旁路；命中损坏产物回退——mock MinIO 系统边界。
5. **HITL 人工确认**：真实扫描件端到端质量（双重入库观感、段落合并语义、页眉脚准确率）——自动化只断结构不变式，语义质量留人工审阅。
6. **灰区裁决族**（2026-12-02 增补）：真件表头漂移样本 + mock LlmService 四态（1/0/超时/坏 JSON）+ 单文件上限 + 弱信号不触发 + 开关旁路；残迹跳过复用 REQ-CT-09 判定同源。
7. **采样确定性族**（2026-12-02 增补）：HttpClient 捕获断言请求体 temperature=0（两 prompt 路径）。

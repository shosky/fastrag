# 扫描件分片治理后端（scan-chunking）— 测试设计

> 契约接口：**IF-013 ParseArtifactCache**（load/store/purge 三操作，modules/scan-chunking.md `## Contract`）+ 三项解析器内部行为缝——底图覆盖率过滤落点 `MediaExtractor.extractPdfImages`（既有公共方法，测试直入）、OCR 装配路径与 OCR 页眉脚清理分支（`DocumentParserImpl` 内部行为，不立缝不升 IF，经公共接口 `DocumentParser.parse` 观察，source-preview 选区桥同款判断）。零新端点零 DDL 零新错误码，无 interfaces.md 端点用例。
> **mock 边界（只落在真缝）**：OCR 引擎（fastrag-ai `OcrService`，扫描页兜底与图片 OCR 的重成本外部缝）与 MinIO（`MinioService`，IF-013 唯一介质缝 + S1 上传断言）为唯一外部 mock 面；`KbParseStrategyMapper`（llmModel/解析方法键派生输入）与落库/存储边界按 `IngestionDocxAnchorPipelineTest` 既有装配惯例 mock。**PDFBox 用真实例**（测试内生成真 PDF：LosslessFactory 嵌入噪声纹理图、内容流绘制渲染盒、文字层——S1/S2/S3/S6 解析断言不 mock 解析）。禁 mock 内部模块：DocumentParser/ChunkingService/MarkdownSerializer/ImageFilter/ImageDedup 一律真实现。
> **本文件为测试设计，红绿循环未执行**（由 /idd-implement 按本设计执行；全仓既有 tdd 同口径）。

## 1. 切片规划

| 切片 | 接口组 | 测试类落点 | AFK/HITL | 说明 |
|---|---|---|---|---|
| S0 产品裁决前置 | — | — | **无阻塞** | 快照 #1-14 全部锁定；键格式/载荷 schema/带内判据/结构行豁免已由 design 收口（ADR-0014 裁决）；无 HITL 前置 |
| S1 底图跳过主链 | extractPdfImages 过滤链追加规则（解析器内部缝） | parser/ScanBaseImageFilterTest | AFK | **本特性最重的正确性断言（双重入库修复面）**：覆盖率三档阈值 + 「OCR 识别 PDF」混合层 + 渲染盒缺失回退 + 判定失败放行不阻断 + 真实内容图/ImageFilter/ImageDedup 回归 |
| S2 续行合并 | DocumentParser.parse OCR 装配路径（geometric=false） | parser/LineJoiningTest | AFK | 终结符宽集合逐类 + 闭合标点跟随 + 无终结符页内并入不跨页 + 连字符无空格拼接 + 连接分隔符/结构行豁免（design 补充条款）+ 几何链路 paraGap 回归 |
| S3 页眉脚位置兜底 | DocumentParser.parse OCR 清理分支（<2 页） | parser/HeaderFooterFallbackTest | AFK | 单页 12%/87% 位置带剔除 + 带内判据（页码行/无终结符样行/编号标题豁免）+ ≥2 页频次法不变（兜底不启用回归） |
| S4 缓存查询 | IF-013.load | parser/ParseArtifactCacheTest | AFK | 命中（字段级重建）/未命中/损坏三态 + 键派生幂等与构成项矩阵 + 白名单外零 MinIO 往返 |
| S5 缓存写入与失效 | IF-013.store / IF-013.purge | parser/ParseArtifactCacheTest | AFK | best-effort 写入与键命名空间 + 零二进制载荷 + 写失败不抛（硬性）+ 内容替换自然换键 + 前缀清理与失败不阻断 |
| S6 管线装配与回归 | IngestionConsumer × IF-013 × 三行为共存 | consumer/IngestionScanChunkingPipelineTest + ScanChunkingZeroSurfaceGuardTest（knowledge 测试树根） | AFK | 命中跳解析（OCR 计数为零）/旁路降级/重分片受益/音视频切片依赖原文件/双重入库消失端到端/真实内容图 4.6/4.7 共存 + 零 DDL 零新端点无批量回填结构守护 + knowledge 全量回归门（design 期基线 254 用例） |
| S7 HITL 人工确认 | 真实扫描件端到端 | — | **HITL** | 双重入库观感抽检 + 续行合并段落语义人工审阅 + 页眉脚剔除准确率抽检（自动化只断结构不变式，语义质量留人工） |

选择原则：全部经公共接口观察——IF-013 签名、`DocumentParser.parse` 产物（ParseResult.nodes/text/segments）、`extractPdfImages` 返回值与 MinIO 上传集、摄入落库结果（StorageService 捕获）；期望值直接取自 spec REQ 与 design Logic/实体节，无待裁项。

## 2. 测试用例（逐切片）

### S1 底图跳过主链（解析缝：MediaExtractor.extractPdfImages；spec REQ-SC-A01/A02/A03；测试类 parser/ScanBaseImageFilterTest，全 AFK）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [底图] 整页图像覆盖率 100% 时 [排除提取] | 单页真 PDF，噪声纹理图像绘制盒=整页（过既有小图/面积/页眉脚带/色彩过滤） | extractPdfImages | 返回空列表；MinIO 零 upload（纯扫描件双重入库修复面） | A01 | MinioService |
| [底图] 覆盖率三档样本时 [按 ≥85% 阈值一致判定] | 三个单页样本：绘制盒覆盖 84.0%/85.0%(+ε 防浮点)/86.0% 页面面积，居中放置避开页眉脚带 | extractPdfImages 各自 | 84% 上传（key=page_1_img_0.png）；85%/86% 零提取零上传 | A01 | MinioService |
| [底图] 「OCR 识别 PDF」混合层时 [图像层不重复入库] | 双页真 PDF：页 1 文字层 ≥50 字符 + 整页图像（混合层），页 2 纯图像无文字层（纯扫描） | extractPdfImages | 两页均零提取（覆盖率判定只依赖图像面积/页面面积，不依赖该页 OCR 兜底状态——提取缝与 OCR 判定正交） | A01 | MinioService |
| [底图] 渲染盒缺失时 [按像素面积比回退判定] | 页面资源含大图（像素面积 ≥85% 页面）但内容流未绘制（collectImageBoxes 无渲染盒） | extractPdfImages | 按像素面积比判定为底图，排除提取（design Logic：boxes 缺失回退 (w×h)/pageArea） | A01（design 补充） | MinioService |
| [底图] 判定异常时 [放行既有流程且解析不中断] | 判定异常注入（实现期择一：包内可见判定方法直注抛错参数 / spy 包裹页状态构造），图本身可过既有过滤链 | extractPdfImages | 该图进入既有提取流程不被丢弃；方法不抛出；warn 记账为唯一可观测面——底图跳过永不阻断摄入 | A02 | 无（包内注入） |
| [真实内容图] 覆盖率 <85% 时 [提取与归并口径不变] | 50% 覆盖真实内容图 + 装饰小图（短边<100px）+ 页眉脚带图 + 纯色块图（既有规则各一） | extractPdfImages | 仅真实内容图上传（key=page_N_img_M.png），其余照旧排除——底图规则只追加不改既有规则 | A03 | MinioService |
| [真实内容图] 同图重复出现时 [ImageDedup 频次去重不变] | 同一内容图 3+ 页重复（模板图）+ 真实内容图一枚 | extractPdfImages | 重复组整组过滤（ImageDedup.REPEAT_THRESHOLD 既有口径）、真实内容图保留 | A03 | MinioService |

### S2 续行合并（公共接口：DocumentParser.parse OCR 链路；spec REQ-SC-B01~B04；测试类 parser/LineJoiningTest，全 AFK；OCR 文本经 mock OcrService 合成，空白页 <50 字符触发兜底）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [合并] 行尾终结符宽集合逐类时 [不并入下一行] | 单页扫描 PDF，OCR 文本 9 行，行尾分别为 。！？；… ? ! . 各一行 | parse | 每行独立成段（各一 PARAGRAPH 节点，不与前后行拼接——现状为全页单节点 \n 连接，本用例即红绿判别面） | B01 | OcrService |
| [合并] 行尾闭合引号/括号且前字符为终结符时 [不并入] | OCR 行「他说："完成。"」「（见第三章。）」 | parse | 判定行完整、独立成段 | B01 | OcrService |
| [合并] 行尾无终结符时 [并入页内下一行] | OCR 文本「今天天气」「很好，适合」「外出散步。」三行 | parse | 单一 PARAGRAPH「今天天气很好，适合外出散步。」（中文相邻直拼、无 \n 行残留） | B02 | OcrService |
| [合并] 段落跨页时 [合并不跨页] | 双页扫描 PDF：页 1 末行无终结符，页 2 首行「第二页另起一段。」 | parse | 页 1 段独立收尾；页 2 首段以页 2 首行开头（无跨页拼接产物——OCR 合成行页内合并天然免疫跨页误吞的锁定面） | B02 | OcrService |
| [合并] 英文跨行连字符时 [去连字符无空格拼接] | OCR 行「This is a docu-」+「ment about scanning.」 | parse | 「This is a document about scanning.」（连字符移除、无空格直拼，连字符优先于 joinSep） | B03 | OcrService |
| [合并] ASCII 字母相邻并入时 [补空格拼接] | OCR 行两样本：①「Hello wor」+「ld today.」（断词、无连字符无终结符）②「Hello」+「world today.」（完整词并入） | parse | ①「Hello wor ld today.」（ASCII 字母/数字相邻补空格——design Logic joinSep 补充，断词边界补空格可观测）②「Hello world today.」（完整词并入补空格还原词间分隔）；无连字符英文断词的吞词修复依赖版面感知 OCR，Out-of-scope（与多栏还原同源依赖，登记后续） | B02（design 补充） | OcrService |
| [合并] 结构行时 [强制断段不吞并] | 无终结符正文行后随显式编号标题「2.1 概述」与 Markdown 表格行「\| 名称 \| 数量 \|」 | parse | 标题独立 HEADING 节点、表格独立 TABLE 节点，均不并入前段（design Logic isStructuralRow 补充，防标题/表格被吞） | B02（design 补充） | OcrService |
| [回归] 几何链路时 [续行合并不启用 paraGap 口径不变] | 文字层 PDF（≥50 字符/页），两行无终结符文本行距大于 paraGap | parse | 两行各自成段（间距分段既有口径——若续行合并误入几何链路则被强行合并）；对照既有 PdfParagraphAssemblyTest 全绿 | B04 | 无（真解析） |

### S3 页眉脚位置兜底（公共接口：DocumentParser.parse OCR 清理分支；spec REQ-SC-C01/C02；测试类 parser/HeaderFooterFallbackTest，全 AFK）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [兜底] 单页扫描件时 [页眉脚按位置带剔除] | 单页扫描 PDF（现状频次法 n<2 为 no-op），OCR 首行「某某集团机密文件」、末行页码「- 1 -」 | parse | 节点不含页眉/页码行（<2 页启用位置兜底） | C01 | OcrService |
| [兜底] 12%/87% 比例带时 [带内样行剔除带外保留] | 30 行 OCR 文本：index 2（顶部 12% 带内）页眉样行、index 27（底部 87% 带内）页脚样行、index 3/26 正文行 | parse | 带内两样行剔除、带外正文保留（行序首末 2 行 ∪ 行位比例 12%/87% 同源口径） | C01 | OcrService |
| [兜底] 带内页码行时 [剔除] | 边缘带内「第3页」「3/28」「12」 | parse | 全部剔除（既有 isPageNumberLine 匹配器口径） | C01 | OcrService |
| [兜底] 带内显式编号标题时 [豁免不剔] | 边缘带内「3.1 方法概述」（TITLE_NUMBERED_PATTERN 命中） | parse | 保留为 HEADING（标题保护——design 带内判据补充） | C01（design 补充） | OcrService |
| [兜底] 带内有终结符正文行时 [保留] | 边缘带内「本章介绍扫描件处理流程。」 | parse | 保留（带内剔除判据=页码行 + 无终结标点样行，终结符结尾正文不误删） | C01（design 补充） | OcrService |
| [回归] 多页扫描件时 [频次法不变兜底不启用] | 双页扫描 PDF：「公司年报」页眉两页重复出现（频次法剔除）；「仅页 1 的孤行页眉」仅出现一次（频次 1 < 阈值 2 应保留——若兜底误启用会被位置剔除，红绿判别面） | parse | 重复页眉剔除、孤行页眉保留（现状频次法逐字段一致，≥2 页兜底不启用） | C02 | OcrService |

### S4 缓存查询（契约：IF-013.load；spec REQ-SC-D01/D02/D03/D06；测试类 parser/ParseArtifactCacheTest，全 AFK；MinIO/策略映射 mock + 真 ObjectMapper）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [缓存查询] 命中且产物完整时 [返回重建 ParseResult] | mock download 返回 v1 载荷（pdf 投影：text/pages/pageTitles/nodes） | load(bytes, options, strategyId, "pdf") | 返回 ParseResult 字段级一致（text/nodes/pages/pageTitles） | D02 | MinioService + 策略映射 |
| [缓存查询] 视频载荷时 [时间戳分段无损往返] | v1 载荷（segments: text/startTime/endTime） | load（"video"/"audio"） | ParseResult.segments 逐段时间戳一致（D03 数据前提：切片/分段按时间戳从原文件切） | D02/D03 | MinioService + 策略映射 |
| [缓存查询] 未命中时 [返回 null 回退] | mock download 抛对象不存在异常 | load | 返回 null、不抛出（旁路语义：行为与无缓存完全一致） | D02 | MinioService |
| [缓存查询] 产物损坏时 [按未命中回退] | download 返回非法 JSON / 版本 v=2 / parseResult 字段缺失 三变体 | load 各自 | 均返回 null（版本门禁对齐 ai-chunking layout.json 先例） | D02 | MinioService |
| [缓存查询] 幂等同输入时 [同键] | 同字节+同选项+同 llmModel+同解析方法两次 load | load×2 | 两次 download 对象键捕获相等（键派生确定性，契约不变量） | 契约 Post | MinioService + 策略映射 |
| [缓存查询] 键构成项任一变化时 [不同键] | 基线输入 + 变体矩阵：ParseOptions 八字段逐字段各一变体 + llmModel 变体 + 解析方法变体 + 字节内容变体 | load 各自 | 每个变体 download 键与基线不同且互不相同（换引擎/换模型/改裁剪/内容替换各自失效） | D01/D07 | MinioService + 策略映射 |
| [缓存查询] 白名单外格式时 [零 MinIO 往返] | extension ∈ {docx, pptx, md, txt, jpg} | load | 返回 null；verify 零 download 交互（零缓存往返） | D06 | MinioService |

### S5 缓存写入与失效（契约：IF-013.store/purge；spec REQ-SC-D04~D08；测试类 parser/ParseArtifactCacheTest，全 AFK）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [缓存写入] 解析成功时 [best-effort 上传内容寻址载荷] | pdf ParseResult（白名单投影） | store | upload 至 parse-cache/{fileSha256}/{optionsModelHash}.json；载荷 JSON v=1 且仅白名单字段（pdf：text/pages/pageTitles/nodes） | D04 + 实体键模式 | MinioService |
| [缓存写入] pdf 结果携带 images 字段时 [零二进制进载荷] | ParseResult.images 填充 byte[]（防御性构造） | store（"pdf"） | 载荷 JSON 不含 images/data 二进制字段（零二进制核实——docx/pptx 不入白名单的同类保障） | D06/实体注记 | MinioService |
| [缓存写入] 写失败时 [不抛出仅记账] | mock upload 抛异常 | store | 正常返回、无异常传播（摄入不得因写失败失败/中断/置错误终态的单元前提——硬性） | D05 | MinioService |
| [缓存写入] 白名单外格式时 [no-op 零往返] | extension=docx / pptx | store | verify 零 upload（解析维持现状） | D06 | MinioService |
| [缓存写入] 内容替换时 [自然指向新前缀] | 同 options 不同字节两次 store | store×2 | 两次 upload 键 fileSha256 段不同（无跨内容命中的错配，无需主动失效动作） | D07 | MinioService |
| [缓存清理] 永久删除时 [按内容前缀批量清理] | mock download(objectKey) 返回原文件字节 | purge(objectKey) | deleteByPrefix("parse-cache/{该字节 sha256}/") 调用一次（同内容全部参数变体聚合清理） | D08 | MinioService |
| [缓存清理] 回源或删除失败时 [不抛出不阻断] | download 抛异常 / deleteByPrefix 抛异常 两变体 | purge | 正常返回、无异常传播（删除主流程不被阻断；孤儿对象登记后续） | D08 | MinioService |

### S6 管线装配与回归（IngestionConsumer × IF-013 × 三行为共存；spec REQ-SC-A04/D02~D05/D08/D09；consumer/IngestionScanChunkingPipelineTest + 根包 ScanChunkingZeroSurfaceGuardTest，全 AFK）

装配（真解析 × 真分片 × mock MinIO/OcrService/StorageService/ParseArtifactCache，IngestionDocxAnchorPipelineTest 既有装配惯例；落库观察面 = storeChunks 捕获）：

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [装配] 缓存命中时 [跳过解析直入分片] | 扫描 PDF 消息（<50 字符页）+ cache.load 返回缓存 ParseResult + mock OcrService 计数器 | handleIngestion | ocrService.recognize 零调用（重成本子步骤零执行——禁 mock DocumentParser 纪律下以 OCR 计数为跳过证据）；分片内容=缓存产物；file 置 completed | D02 | MinioService + OcrService + 缓存 + StorageService |
| [装配] 缓存未命中时 [正常解析并写缓存] | cache.load 返回 null | handleIngestion | 解析真实执行（OCR 计数>0）；store 以解析结果调用一次；分片正常落库 | D04 | 同上 |
| [装配] 缓存读故障时 [回退完整解析摄入完成] | cache.load 抛 RuntimeException | handleIngestion | 完整解析执行、分片落库、completed（旁路降级永不升级为摄入失败） | D02 | 同上 |
| [装配] 缓存写失败时 [仅 warn 摄入 completed] | cache.store 抛 RuntimeException | handleIngestion | 分片正常落库、file completed 无错误终态（REQ-SC-D05 硬性） | D05 | 同上 |
| [装配] 纯扫描件底图时 [仅 OCR 文本分片无底图分片] | 含整页底图的扫描 PDF（页 <50 字符 + 整页图像 + mock OCR 文本） | handleIngestion | storeChunks 捕获分片无底图图片分片、文本分片来自页 OCR（双重入库端到端消失） | A01 | 同上（真 MediaExtractor） |
| [装配] 真实内容图共存时 [图片归并 4.6/4.7 不变] | 扫描页 + 居中 50% 真实内容图（图片 OCR mock 文本） | handleIngestion | 真实内容图独立图片分片存在且按页归并位置正确（与底图跳过共存，ImageFilter/ImageDedup 行为不变） | A03 | 同上（真 MediaExtractor） |
| [装配] 重新分片时 [命中缓存免重跑] | 同一消息重发（re-chunk 同径），第二次 cache.load 命中 | handleIngestion×2 | 第二次 OCR 计数不增长（重分片受益者断言；四行为仅两条管线执行路径，存量不回填由守护测试钉住） | D02/A04 | 同上 |
| [装配] 音视频缓存命中时 [切片仍按时间戳从原文件切割] | 音频消息 + cache 命中返回带 segments 载荷 + mock MediaExtractor.splitAudio 捕获（consumer 依赖桩惯例）；video 无独立切片步（design Deviation：REQ-SC-D03 实质=segments 时间戳进载荷 + 原文件恒在场，S4.2 已锁载荷往返） | handleIngestion | splitAudio 收到原文件字节与缓存载荷 segments 时间戳、切片上传照旧执行（4.5 步不因缓存命中跳过） | D03 | 同上 + MediaExtractor（切片捕获桩） |

守护（knowledge 测试树根 ScanChunkingZeroSurfaceGuardTest——SourcePreviewZeroSurfaceGuardTest 同款纯文本结构扫描，零 DB 依赖）：

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [守护] 双处 DDL 时 [零变更] | init-scripts/schema.sql + SchemaInitializer | 结构扫描 | 两处均无 parse-cache/scan_chunking 相关标识（零 DDL 断言） | D09 | 无 |
| [守护] 控制器面时 [零新端点] | knowledge 全部 @RestController 映射 | 扫描 | 不存在 scan-chunking/parse-cache 新增 mapping（零新端点零新错误码的端点面） | 契约/约束 | 无 |
| [守护] 四行为与缓存触达面时 [仅管线接入无批量回填] | 全模块源码扫描 ParseArtifactCache/isScanBaseImage/joinOcr 触达面 | 扫描 | 触达面集合 = parser 包定义与实现 + IngestionConsumer + FileServiceImpl（purge 前置接入）；无 @Scheduled/批量端点共存（仅新摄入与重分片，存量不回填） | A04/D08 | 无 |

### S7 HITL 人工确认（真实扫描件端到端；tdd 期不自动化）

| 确认项 | 方法 | 通过判据 |
|---|---|---|
| 双重入库消除观感抽检（REQ-SC-A01 真件） | 真实扫描件 PDF 上传摄入（真 MinIO/真 OCR 引擎） | 每页正文仅 OCR 文本分片，无底图图片分片；检索与分片计数不再出现近似文本重复 |
| 续行合并段落语义质量人工审阅（REQ-SC-B02 真件） | 真实扫描件分片逐段阅读 | 段落无逐行断裂、无误吞标题/表格行、英文连字符词正确复原（语义质量——自动化只断结构不变式） |
| 页眉脚剔除准确率人工抽检（REQ-SC-C01 真件） | 单/双页真实扫描件摄入后抽检 | 页眉脚/页码剔除准确、正文首行无误删（页 1 无编号标题与页眉同形态的已知残余风险人工把关——design 登记项） |

## 3. 测试基建与守护

- 后端测试落位：fastrag-modules/fastrag-knowledge 测试树——parser 包 4 类（ScanBaseImageFilterTest/LineJoiningTest/HeaderFooterFallbackTest/ParseArtifactCacheTest）+ consumer 包 1 类（IngestionScanChunkingPipelineTest）+ 根包守护 1 类（ScanChunkingZeroSurfaceGuardTest），包路径与被测镜像（conventions.md §2）。全仓零 @SpringBootTest：落库观察面 = StorageService.storeChunks 捕获（source-preview S4 先例，Deviations 记录）。
- IngestionConsumer 实现期新增 ParseArtifactCache 构造参数（IF-013 接入落点 :185 前后）：既有 4 个 consumer 测试同步补桩（全量回归门覆盖）。
- 真样本资产：PDFBox 测试内生成（噪声纹理 BufferedImage 经 LosslessFactory 嵌入、内容流 drawImage 构造渲染盒、文字层/空白页控制 OCR 兜底触发），85% 边界样本 +1e-3 ε 防浮点抖动（实现期以 PDFBox CTM 实测校准）；不依赖外部样本文件。
- 阈值同源纪律守护：0.85 与 ai-chunking REQ-D01② 常量互引、12%/87% 与几何链路 inRowEdgeZone 同源——S1 三档/S3 位置带/S2.8+S3.6 回归族三层钉住，任一侧调整须双侧同步（spec 约束）。
- 全量回归门：knowledge 模块 `mvn test` 全绿为 implement 阶段出口（design 期基线 254 用例零回归；本链新增 6 测试类约 42 用例）。红绿循环由 /idd-implement 按本设计逐切片执行。
- 测试族映射（spec「测试策略」5 族）：底图跳过判定族→S1+S6 装配两例；续行合并族→S2+S6 回归门；页眉脚兜底族→S3；缓存三态族→S4/S5（命中 OCR/ASR 计数为零断言落 S6）；HITL 人工确认→S7。
- 守护测试随本链落地即生效，防后续链无意引入新面（DDL/端点/批量回填）。

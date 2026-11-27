---
name: Source Preview
summary: 来源预览后端面：分片页码富化（IF-012，docx 转换借页/降级留空）与 pptx 幻灯片页码解析缝；锚定与预览签发零新面。
type: module
id: MOD-SOURCE-PREVIEW
profile: backend
status: draft
updated: 2026-11-19
satisfies: [SPEC-SOURCE-PREVIEW]
decisions: [ADR-0013-DOCX-CONVERSION-PAGE-BORROWING]
declares: []  # 无新错误码：锚定失败复用既有业务错误语义（HTTP 200 + body.code），不新增线上码
hash: "6f400a874689"
summaryHash: "6f400a874689"
---

## 职责 {#responsibility}

本档承载来源预览链的后端面：唯一新增行为是**分片页码富化**——`PageAnchorEnricher`（IF-012）把 docx 经 Document Server 转换借页、逐页文本映射、失败留空降级藏在一个调用后面；pptx 幻灯片页码走既有解析缝的页标记机制（普通接口）；锚定查询与预览配置签发**零新面**——复用 chunk-management 的分片查询与 onlyoffice-editing 的 config 签发契约，本档仅声明消费关系。

## 契约 {#contract}
### IF-012 — PageAnchorEnricher {#if-012}

**用途：** 管线只见「DS 可回访的原文 URL + 分片文本进，分片→页码映射出」——OO 转换调用（`POST /converter` REST url 模式）、逐页文本提取、内容→页模糊映射、超时降级全部隐藏（REQ-B02/B03）。纯函数：不就地改分片，映射结果的落库应用归既有分片消费流程。
**签名：**
```java
// com.fastrag.module.knowledge.parser
public interface PageAnchorEnricher {
    /**
     * 计算分片文本→页码映射（docx 转换借页，1-based 页码）。
     * 恒不抛出：任何失败（转换失败/超时/不可达/无映射）按降级语义返回空映射/缺项，
     * 摄入主流程无感。幂等：同一输入重复调用产出相同映射（转换 key 由 sourceUrl 派生）。
     * @param sourceUrl      Document Server 容器可回访的原文件 URL（raw 免登录面，
     *                       调用方经 OnlyOfficeService.buildRawFileUrl 组装）
     * @param chunkContents  分片文本列表（下标即 chunkIndex，升序）
     * @return chunkIndex → 页锚；无页码映射的条目缺项（调用方落库时留空）
     */
    Map<Integer, PageAnchor> computePageAnchors(String sourceUrl, List<String> chunkContents);
}
```
**类型：**
```java
// com.fastrag.module.knowledge.parser
record PageAnchor(Integer pageNumber, String pageRange) {}
// 单页锚；跨页时 pageNumber 为起始页。落库写既有 kb_chunk.page_number/page_range（零 DDL）
```
**转换配置（契约钉住，application.yml `onlyoffice.convert.*`）：**
```yaml
onlyoffice:
  convert:
    enabled: true              # docx 转换借页总开关；false=管线不调转换、docx 页码恒空（REQ-B05 同径降级）
    base-url: http://localhost:8082   # Document Server 公开端口（转换服务 /converter 经其代理；容器部署同 onlyoffice-editing NFR-5 拓扑假设）
    connect-timeout-ms: 5000   # 连接超时（对齐 onlyoffice-editing NFR-3 保守口径）
    read-timeout-ms: 60000     # 读超时=单文件转换硬防线；超时按错误模式降级，不重试
```
**错误模式：**
- 转换失败/超时（内部降级路径，不产生线上错误码）— 触发：Document Server 转换 HTTP 失败/超时/服务不可达；恢复：受影响条目缺项（页码留空）、computePageAnchors 正常返回（降级硬性，不向调用方传播异常）；页码缺失可经用户「重新分片」补救
**不变量：**
- Pre: chunkContents 非空；空文本条目直接缺项（无锚定文本无从映射）
- Pre: 仅 `onlyoffice.enabled=true` 且 `onlyoffice.convert.enabled=true` 时发起转换调用；任一关闭即直接返回空映射（零网络调用）
- Post: 返回后管线行为与未调用完全一致（缺项 = 既有无页码路径）；本模块不写库（落库归既有分片消费流程）
- Post: `init-scripts/schema.sql` 与 SchemaInitializer 零变更（REQ-B07）
**Public vs hidden:** 调用方传入 DS 可回访 URL 与分片文本（sourceUrl 经 OnlyOfficeService.buildRawFileUrl 组装——raw 免登录面 + signed token，onlyoffice-editing 既有信任面）/ 转换 REST 形态（`POST /converter` JSON url 模式）、转换端点与超时、PDFBox 逐页文本提取、窗口评分映射算法、转换启停配置全部隐藏。

## 接口 {#interface}

### pptx 幻灯片页码（解析缝内，普通）

**用途：** pptx 页码 = 幻灯片序号（1-based 天然页），复用 PDF 页标记同款机制——解析分支逐 slide 迭代时为 DocNode 设置 pageNumber，chunking 既有承接路径自动落入 ChunkData；无独立模块、无转换调用（REQ-B01）。
**签名：**
```java
// DocumentParserImpl pptx 分支：迭代 slides 时记录当前 slide 序号 → DocNode.pageNumber
// 承接：既有页标记→pageNumber 通道零改动（REQ-B04/B05 的 PDF/其余格式行为亦由此保持不变）
```

## 实体 {#entities}

无——本链零 DDL（REQ-B07）。页码落既有 `kb_chunk.page_number` / `kb_chunk.page_range` 列（PDF 页感知既有字段，KbChunk 同名属性）；无新表、无新列、schema.sql ↔ SchemaInitializer 双处均零变更。

## 逻辑 {#logic}

### Logic Flow
```text
computePageAnchors(originalBytes, chunkContents):
  IF originalBytes 空 OR chunkContents 空 THEN RETURN {}
  IF !onlyoffice.enabled OR !onlyoffice.convert.enabled THEN RETURN {}      // 零网络调用
  TRY
    pdfBytes = convertDocxToPdf(originalBytes)
    IF pdfBytes 空 THEN WARN(降级) RETURN {}
    pageTexts = extractPageTexts(pdfBytes)                                   // PDFBox 逐页 getText
    IF pageTexts 空 THEN WARN(降级) RETURN {}
    RETURN mapChunksToPages(chunkContents, pageTexts)
  CATCH ANY → WARN + RETURN {}                                              // 恒不抛出（REQ-B03 硬性）

convertDocxToPdf(sourceUrl):
  POST {convert.base-url}/converter                                          // JSON: {c:'convert', url, filetype:'docx', outputtype:'pdf', title, key=sha256(sourceUrl) 前缀, async:false}
  IF HTTP ≥400 OR 响应含 error OR 无 fileUrl THEN RETURN null
  RETURN GET fileUrl 下载字节（读超时同预算；失败 null；无重试）

mapChunksToPages(contents, pageTexts):
  normPages = 每页 normalize(去 Markdown 修饰/表格符号、全角折半、空白折叠)
  FOR i, content IN contents:
    norm = normalize(content); IF norm 空 THEN 缺项
    page = matchPage(norm, normPages)
    IF page != null THEN result[i] = PageAnchor(page, String.valueOf(page))
  RETURN result

matchPage(norm, normPages):
  windows = 均分 ≤4 窗（每窗 ≤200 字，起点均布覆盖头/中/尾）
  逐页 score = Σ(窗被该页完整包含 ? 窗长 : 0)
  IF 最高分 < 12 OR 并列多页 THEN RETURN null                                // 绝不映射到错误页
  RETURN 唯一最高页
```

### Module Interactions
- Calls：OnlyOffice Document Server ConversionService（`POST /converter` REST url 模式，外部容器，唯一 mock 缝）；OnlyOfficeService.buildRawFileUrl（sourceUrl 组装，raw 免登录面既有信任）；PDFBox（进程内真解析）
- Called by：IngestionConsumer（docx 摄入与重新分片共用路径，分片落库前「4.8 页码富化」步）
- 集成宿主文件（所有权归既有链，指针登记）：`IngestionConsumer.java`（file-ingestion 链所有，见 modules/chunk-management.md 接口节 Implemented by）、`ChunkingServiceImpl.java`（modules/chunk-management.md #code 所有）
- 配置：application.yml `onlyoffice.convert.*`（fastrag-bootstrap，4 键见契约）

### Decisions & Deviations
- **REQ-B05 历史偏差修正**：ChunkingServiceImpl currentPage 由恒 `1` 改 `Integer null`——无页标记格式（md/txt/html/csv）分片 pageNumber 由「假 1」改为空（对齐 REQ-B05「保持为空」；有页标记格式行为不变，S3 回归族锁定）。
- **matchPage 前缀探针→窗口评分**：纯前缀探针在「标题前缀页 + 正文另一页」的跨页分片上会锚到前缀页；窗口评分让跨页分片自然锚定主导页。契约面（签名/保守性/缺项语义）零变化，属 Hidden 侧实现细化。
- **REQ-B01 pptx 页码为既有行为**：parsePptx 的 HEADING 节点本就携带 slide 序号（经 chunking 页标记通道承接）——本链零实现改动，仅补行为锁定测试（PptxPageNumberTest）。
- **S5 锚定语义在服务层+异常映射断言**（AnchorQueryStatusTest：200 三要素/RuntimeException→500 通用文案现状/AccessDeniedException→403）；viewer 门槛的 web 切面行为归 fastrag-security 既有测试面。
- **宿主 curl 503 异常已破案**：本机代理环境变量（http_proxy=127.0.0.1:10808）劫持了全部 localhost curl——`--noproxy '*'` 后 healthcheck 200、转换端到端真通。真转换已实测（S7 首项自验）：`POST /converter` JSON url 模式 endConvert=true + fileUrl 下载得合法 PDF。
- **实现修正（实测驱动）**：ashx multipart 形态（`/converter/ConvertService.ashx`）在本部署 nginx 无路由（DocService 404）；签名随之上修 byte[]→String sourceUrl（raw 免登录面 URL，OnlyOfficeService 增 buildRawFileUrl 只读方法），转换 key 由 sourceUrl SHA-256 派生保证幂等。
- **循环依赖修正（2026-11-22 真实启动暴露）**：IngestionConsumer 构造注入 OnlyOfficeService 与既有 FileServiceImpl→MessagePublisher 链闭合为环（messagePublisher→consumer→onlyOffice→fileService→messagePublisher），应用启动失败。修正=照既有 `ObjectProvider<MessagePublisher>` 惯例改惰性解析（ getObject() 在页码富化 try 内，getObject 失败亦有兜底 catch）。全仓按约定零 @SpringBootTest，Spring 装配图问题不在单测可达面——真实启动属 S7/S8 HITL 走查前置步骤，本条随真实验证闭环。
- **管线测试夹具修正**：重复短句夹具会触发「跨段溢出切分 + 标题前缀复制」，窗口评分按主导页锚定——夹具与断言已按该语义校正（marker-Q1/Q2 唯一标记法）。

## 边界设计 {#seam}

**What varies:** Document Server 转换服务的可用性与分页布局（外部容器，非本仓控制）；chunk 文本与页面文本的对齐形态（表格/列表的 Markdown 序列化文本）。
**Adapters:** 转换调用单实现（社区版唯一 DS）——不设正式接口缝；失败路径即降级面。深挖机会：未来接入本地转换或 OO 升级时，转换实现可在 enricher 内部替换，IF-012 签名不变。
**Stable side:** 摄入管线主流程（DocumentParserImpl/IngestionConsumer）只依赖 IF-012 签名与「恒不抛出」不变量；chunking 页标记承接通道（既有）零改动。
**Placement rationale:** enricher 落 fastrag-knowledge parser 包、与解析器同层——转换借页是解析域行为（页码在解析期产生），不是分片域（chunking 只承接页标记）。锚定查询与预览签发**不进**本模块：它们是 chunk-management/onlyoffice-editing 既有契约的消费，新增包装层只会是浅模块（删除测试不过，复杂度并不消失——它本就不存在）。

## 追溯 {#trace}

- PageAnchorEnricher → REQ-B02~REQ-B03（转换借页与降级留空）
- PageAnchorEnricher → REQ-B06~REQ-B07（存量不回填、零 DDL）
- 设计裁决 → ADR-0013-DOCX-CONVERSION-PAGE-BORROWING
- pptx 幻灯片页码（接口节）→ REQ-B01
- PDF 回归声明 / 其余格式留空 → REQ-B04~REQ-B05
- 锚定查询现拉 → REQ-A01~REQ-A03（复用既有分片查询与 viewer 门槛，消费声明零新面）
- 预览服务语义 → REQ-C01~REQ-C04（复用 onlyoffice-editing 契约，零新端点/零新免登录面/零新保存入口）

## 代码 {#code}

```yaml
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/PageAnchorEnricher.java
  description: IF-012 定义接口——computePageAnchors 纯函数签名与恒不抛出/幂等契约
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/PageAnchorEnricherImpl.java
  description: OO 转换借页客户端 + PDFBox 逐页文本 + 窗口评分保守映射 + 开关/失败/超时硬降级
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/PageAnchor.java
  description: 页锚值对象（pageNumber/pageRange 单页语义）
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/consumer/IngestionConsumer.java
  description: 摄入管线宿主（所有权 file-ingestion 链）——本链仅增「4.8 docx 页码富化」步（落库前应用映射，恒不抛出兜底）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/PageAnchorEnricherImplTest.java
  description: S1 转换借页主族——转换四分支降级/开关零调用/幂等/表格分片保守性/边界（mock 转换 HTTP 通道）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/PptxPageNumberTest.java
  description: S2 pptx 幻灯片页码——解析缝 slide 序号落节点/分片（含 .ppt 降级与单页边界）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/parser/PageNumberRegressionTest.java
  description: S3 页码回归族——PDF 既有行为逐字段零漂移/md·txt 恒空/excel_row Sheet 序号占位不变
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/consumer/IngestionDocxAnchorPipelineTest.java
  description: S4 管线装配端到端——真库落库页码/转换失败摄入无阻/重新分片按当次转换结果/存量无回填
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/service/impl/AnchorQueryStatusTest.java
  description: S5 锚定查询现状断言——200 三要素/RuntimeException→500 通用文案合并呈现依据/403 通道
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/SourcePreviewZeroSurfaceGuardTest.java
  description: S6 零面结构守护——零 DDL/零新端点/permitAll 白名单原样/forcesave 调用方集合不变/computePageAnchors 无批量回填入口
```

注：IngestionConsumer.java 与 ChunkingServiceImpl.java 为既有文件的增量宿主，在此登记是为 `idd trace` 可达。两者所有权分别在 file-ingestion 链与 chunk-management.md #code，完整职责描述见其所有者 `## Code`。

---
name: Ingest Resilience
summary: MQ 连接快速失败（connection-timeout 3s）、sync 兜底卸载受理语义、软删在途摄取两阶段止损——零新 IF/端点/DDL。
type: module
id: MOD-INGEST-RESILIENCE
profile: backend
status: draft
updated: 2026-11-29
satisfies: [SPEC-INGEST-RESILIENCE]
decisions: [ADR-0015-INGEST-ACCEPTED-SEMANTICS]
declares: []  # 无新错误码：止损走 skipped 终态（非错误族）、卸载降级走内联回退，无新增线上错误码
hash: "3385a628efa0"
summaryHash: "3385a628efa0"
---

## 职责 {#responsibility}

本档承载摄取编排韧性链（第 25 项特性）的后端面：三项韧性行为——**MQ 连接检查快速失败**（`spring.rabbitmq.connection-timeout=3s` 一行配置，发布侧连接检查与监听容器重连同受益）、**sync 兜底卸载**（MQ 不可达时兜底摄取提交显式限定的后台执行器，触发接口立即返回受理语义，ADR-0015-INGEST-ACCEPTED-SEMANTICS 收窄 ADR-0001「原子完成」→「原子受理」）、**僵尸摄取止损**（软删在途摄取分阶段 deleted_at 检查：解析页循环单页粒度 + 存储前各一次，命中以「已删除-跳过」终态收尾）。三项行为分别是配置、发布缝内降级重构与消费端内部行为，**零新深接口、零新端点、零 DDL**；MQ 健康路径行为零变更。管线编排与既有解析/提取/归并归 file-ingestion，本档仅声明三项新行为与降级语义。

**Files:** MessagePublisher.java（发布缝：快速失败受益 + 卸载落点，本链登记属主）、RabbitMQConfig.java（执行器 bean 定义）、application.yml（connection-timeout 单键）、IngestionConsumer.java（消费端止损宿主，双链指针）、DocumentParserImpl.java（解析页循环谓词贯穿）、DocumentParser.java（abort overload 增补）、FileServiceImpl.java（触发链调用方，零改动受益者）。

## 契约 {#contract}

无新深接口定义单元（零新 IF）。三项行为均不通过删除测试立缝：连接超时是 Spring AMQP 连接工厂原生配置项（application.yml 单键，无常量/适配面可藏）；兜底卸载是 publishIngestion 方法内降级路径的重构——调用方（FileServiceImpl 触发链等）零改动零感知，执行器 bean 是 Spring DI 私有装配细节而非调用方契约；僵尸止损是 IngestionConsumer/DocumentParserImpl 内部行为——deleted_at 谓词经 DocumentParser 新增 overload 以 `BooleanSupplier` 贯穿解析页循环，是既有接口的兼容增补而非新缝（无第二个适配器、无调用方变化）。防过度暴露：执行器提交、止损检查、终态写入全部隐藏在宿主方法体内（source-preview 选区桥同款判断、scan-chunking 三解析器行为同款不立缝）。

**Purpose:** 声明本链触碰的既有契约面与其不变承诺——本链不新增契约面，以下为被触碰面的稳定边界。
**Signature:**（既有面签名与兼容增补，零破坏性变更）
```java
// com.fastrag.infra.rabbitmq — 发布缝签名不变（B01 卸载只重构方法体降级路径，调用方零感知）
public void publishIngestion(Object message)
// com.fastrag.module.knowledge.parser — abort overload 增补（default 委托既有 4-arg；三个既有 overload 零变更）
ParseResult parse(InputStream fileStream, String extension, String strategyId,
                  ParseOptions options, BooleanSupplier abortSignal)
```
**Types:**（全部复用既有类型，零新增契约类型）
```java
// java.util.function.BooleanSupplier — 软删谓词（每页一次 PK 查询成本上界；null = 现状行为）
// ParseResult / ParseOptions — parser 包既有类型；ParseAbortedException 为止损信号（parser 包轻量运行时异常，非线上错误码）
```
**Error modes:**
- 兜底执行器拒绝/饱和 — trigger: 队列满（CallerRunsPolicy 内联回退）或 executor shutdown（RejectedExecutionException）；recovery: 回退内联执行，任务不丢（REQ-IR-B02 不变量）
- 止损检查自身故障 — trigger: deleted_at 读取 DB 异常；recovery: 按未命中继续摄取（conventions.md §3 降级范式），warn 记账，止损检查永不成为摄取故障源
- 止损命中（预期竞态，非故障）— trigger: 软删在途命中两阶段检查任一；recovery: status=skipped 非错误终态收尾，无失败日志/通知（REQ-IR-C03）
**Invariants:**
- Post: publishIngestion 受理返回前提 = 任务已确定性提交（执行器或内联回退），任务永不静默丢失（REQ-IR-B01/B02）
- Post: MQ 健康路径发布/消费/重连行为零变更（REQ-IR-A02）；connection-timeout 仅在不可达场景提前失败
- Post: 止损命中后零 chunks/向量/图谱写入（REQ-IR-C02）；止损终态恒非 failed 族（REQ-IR-C03）
- Post: `init-scripts/schema.sql` 与 SchemaInitializer 零变更（零 DDL）；全仓零新端点（REQ-IR-B03）

## 接口 {#interface}
无

## 实体 {#entities}

零 DDL（schema.sql ↔ SchemaInitializer 双处零变更）：

- `kb_file.deleted_at`（既有列）：止损检查唯一读取源，软删标记（非空 = 已删除）。
- `kb_file.status`（既有自由字符串列）：止损终态新增字面值 `skipped`——「已删除-跳过」终态，与既有 pending/processing/completed/failed 并列；`skipped` 属非错误族终态，不触发前端失败语义（文件行已软删，不出现在列表，仅 processing-status 轮询可见）。stage 字面值 `file deleted, ingestion skipped`。

## 逻辑 {#logic}

### Logic Flow
```text
publishIngestion(message):                                 // 卸载提交与受理返回（REQ-IR-B01/B02；ADR-0015-INGEST-ACCEPTED-SEMANTICS）
  IF NOT isRabbitMqAvailable() THEN                        // createConnection 已被 connection-timeout=3s 快速失败化（REQ-IR-A01）
    log.warn("RabbitMQ not available, offloading ingestion to fallback executor")
    TRY
      ingestionFallbackExecutor.execute(() -> {            // 显式限定 bean（@Qualifier），防多 TaskExecutor 歧义
        TRY ingestionHandler.handleIngestion(message)
        CATCH ANY → log.error                              // 处理失败终态由 handler 既有错误路径落库（status=failed，可观测）
      })
      RETURN                                               // 受理返回：调用方立即拿到响应，不等摄取完成
    CATCH RejectedExecutionException →                     // 执行器 shutdown 等边界；CallerRunsPolicy 已覆盖饱和
      log.warn("fallback executor rejected, running inline")
      ingestionHandler.handleIngestion(message)            // 回退内联（B02 不变量：不丢任务）
  TRY rabbitTemplate.convertAndSend(...)                   // MQ 健康路径零变更（REQ-IR-A02）
  CATCH ANY → 提交执行器（同上）→ 拒绝则内联                  // 第二兜底位（既有 :95-102 分支）同径卸载

handleIngestion(message):                                  // deleted_at 两阶段止损（REQ-IR-C01/C02/C03）
  ...起跑软删检查（既有 :147-150，不变：只拦新消息）...
  TRY parseResult = documentParser.parse(bytes, ext, strategyId, options,
        () -> isSoftDeleted(fileId))                       // abort 谓词贯穿 parsePdf 页循环（新 overload）
  CATCH ParseAbortedException → markSkipped(fileId); RETURN // 止损终态（非 failed，见下）
  ...分片/审查/图片/页码富化（既有，零变更）...
  IF isSoftDeleted(fileId) THEN markSkipped(fileId); RETURN // C02：存储前二次检查（:596 前）
  storageService.storeChunks(...)                          // 既有存储
  isSoftDeleted(fileId) = f=fileMapper.selectById(fileId); f==null || f.getDeletedAt()!=null
  // 谓词每页一次 PK 查询（单页粒度止损的成本上限）；文件物理删除（null 行）同判

parsePdf 页循环（DocumentParserImpl :155，既有方法体内插入两行）:
  FOR pageNum IN 0..totalPages:
    IF abortSignal != null AND abortSignal.getAsBoolean() THEN THROW ParseAbortedException
       // 单页粒度：命中时最多再损失当前页处理成本即中止（生产实证 ~19 页白烧 → ≤1 页）
    ...既有逐页提取/OCR 兜底（零变更）...
  // 仅 parsePdf 贯穿谓词：扫描页逐页 OCR 是重成本所在；其余格式解析轻，C02 已兜底

markSkipped(fileId):                                       // 「已删除-跳过」终态（REQ-IR-C03）
  updateStatus(fileId, "skipped", 0, "file deleted, ingestion skipped")
  log.info(...)                                            // INFO 记账，非失败族
  不落 file_processing_failed 操作日志、不发失败通知、不触发图谱/QA 后续
  // catch 次序注意：ParseAbortedException 必须先于重试环 catch(Exception) 匹配，否则被误重试置 failed

配置（REQ-IR-A01，唯一新增配置键）:
  application.yml spring.rabbitmq 块 + connection-timeout: 3000   // 毫秒；发布侧检查与监听容器连接建立/重连同源生效

执行器 bean（RabbitMQConfig 内新增）:
  @Bean("ingestionFallbackExecutor") ThreadPoolTaskExecutor   // core=1, max=2, queue=8
  threadNamePrefix "ingest-fallback-", rejectedHandler CallerRunsOrThrowOnShutdownPolicy
  // = CallerRunsPolicy 子类：饱和回退调用线程内联与原生一致；executor shutdown 时 JDK 原生
  // CallerRunsPolicy 契约为「静默丢弃」（B02 缺陷——红绿循环 S2.4 判别面实证抓出），修补为抛
  // RejectedExecutionException 交提交侧 catch 同径回退内联（见 Deviations）
```

### Module Interactions
- Calls：KbFileMapper（deleted_at 读取）；IngestionHandler（兜底执行既有实现）；ThreadPoolTaskExecutor（自建 bean）
- Called by：FileServiceImpl 触发链（process :209 / reChunkFile :820 / 跨库移动）——签名不变零改动；监听容器（@RabbitListener，连接建立/重连受益于 connection-timeout）
- 集成宿主文件（所有权登记，DUP004 一文件一属主）：`MessagePublisher.java`/`RabbitMQConfig.java`/`application.yml`（本链首次登记属主——infra rabbitmq 域无既有模块文档）；`IngestionConsumer.java`（file-ingestion 链所有，scan-chunking 双链宿主，本链止损增量落点）；`DocumentParserImpl.java`/`DocumentParser.java`（file-ingestion 解析管线所有，abort overload 与页循环插入位）；`FileServiceImpl.java`（file-ingestion/chunk-management 链所有，本链零改动）
- 配置：application.yml `spring.rabbitmq.connection-timeout` 单键（毫秒 3000），无其他配置面

### Decisions & Deviations
- **ADR 裁决：受理语义新篇 ADR-0015-INGEST-ACCEPTED-SEMANTICS，非 ADR-0001 增补**。三条件复核（语义变更 + surprising + 影响面）成立→需 ADR；裁决选新篇而非增补：
  ①ADR 接受后不可变（ADR 格式规范「Supersede, don't rewrite」），增补=变相重写；
  ②ADR-0001 原文文件已随 legacy docs 树丢失（design/parse-strategy.md:97 声称的重构文件 adr/0001-strategy-binding-requires-rechunk.md 实际缺失），无可增补之体，新篇 ADR-0015-INGEST-ACCEPTED-SEMANTICS 在背景节自含相关裁决要点；
  ③一 ADR 一决策——受理语义是触发投递语义决策，与绑定-重切一致性（ADR-0001 本体）不同一；
  收窄关系在 ADR-0015-INGEST-ACCEPTED-SEMANTICS 后果节显式标注（「原子完成」→「原子受理」仅执行形态，绑定不变式零退化）。
- **执行器 bean 显式限定（ingestionFallbackExecutor）**：生产日志 AnnotationAsyncExecutionInterceptor 警告实证多 TaskExecutor 歧义——fastrag-agent AsyncConfig 自定义 agentTaskExecutor（AsyncConfig.java:32-41）+ Spring Boot 默认 applicationTaskExecutor/taskScheduler 并存；任何执行器注入必须显式限定 bean，不得依赖 @Async 默认解析。落点 RabbitMQConfig（与 rabbitmq 域同包同配置类），core=1/max=2/queue=8 + CallerRunsPolicy——容量对齐「MQ 不可达期监听容器停摆、执行器是唯一摄取 worker」的现实（MQ 不可达时消费侧无竞争），饱和回退内联即 B02 的不丢任务降级面。
- **B02 降级语义裁定：饱和/拒绝回退内联，拒绝不落错误终态**。理由：受理返回是对前端的承诺，受理后置败背叛承诺且违反 conventions §3 降级纪律；CallerRunsPolicy 使 submit 恒不因饱和抛出（仅 executor shutdown 边界抛 RejectedExecutionException→同径内联）。异步执行内异常由 IngestionHandler 既有错误路径落 status=failed（真实处理失败本就应可见），提交侧恒不抛。
- **止损终态字面值 skipped（非错误族）**：spec C03「已删除-跳过」类终态落地为 kb_file.status=`skipped` + stage=`file deleted, ingestion skipped`（自由字符串列零 DDL）；不复用 failed（止损是预期竞态非故障）、不静默不改状态（终态可观测，processing-status 轮询可见）。文件行已软删不出现在前端列表，新字面值的展示影响面趋零。
- **止损检查的自身故障降级**：isSoftDeleted 查询异常（DB 抖动）按未命中处理继续摄取（conventions §3）——止损检查永不成为摄取的故障源；catch 内 warn 记账。
- **abort overload 是接口兼容增补而非新缝**：DocumentParser 新增第 4 个 overload `parse(stream, ext, strategyId, options, BooleanSupplier)`（default 方法委托既有 4-arg，null 谓词=现状行为）——三个既有调用方（AiChunkServiceImpl:893/OnlyOfficeServiceImpl:334/FileServiceImpl:897-898）零波及；谓词贯穿仅 parsePdf 页循环（扫描页 OCR 重成本所在），其余格式 C02 兜底。ParseAbortedException 为 parser 包新增轻量运行时异常（异常即控制流，与既有 retry 语义同族；消费端 catch 次序必须先于重试环 catch(Exception)）。
- **（implement）执行器拒绝策略修补为 CallerRunsOrThrowOnShutdownPolicy**：design 指定的 JDK 原生 CallerRunsPolicy 存在 B02 缺陷——JDK 契约在 executor shutdown 时「静默丢弃」被拒绝任务（不抛异常，提交侧 catch 永不触发，任务无声丢失）；红绿循环 S2.4 判别面（shutdown 拒绝回退内联不丢任务）实证抓出。落地为 CallerRunsPolicy 子类：饱和回退内联行为与原生完全一致（观测面零变化），仅 shutdown 拒绝改抛 RejectedExecutionException 交提交侧 catch 同径回退内联——两种拒绝同径收口，B02 不丢任务不变量闭合。
- **（implement）DocumentParserImpl dispatch 对 ParseAbortedException 直通重抛**：既有 dispatch 的通用 catch(Exception)（失败包装为 RuntimeException「文档解析失败」）会把止损信号一并包装吞掉，消费端 catch(ParseAbortedException) 将永远不匹配——在 parseInternal 的 catch 链最前加 `catch (ParseAbortedException e) { throw e; }` 直通。实现载体：既有 4 参 KbParseStrategy overload 委托新私有 parseInternal(stream, ext, strategy, options, abortSignal)（null=现状），5 参 interface overload 做 strategyId→strategy 换查后同径——既有三 overload 签名与行为零变更。
- **（implement）stub 补桩面实况为零（tdd S4 预估修正）**：逐类复核 IngestionQaHookTest（不触达 parser，null 注入）/IngestionDocxAnchorPipelineTest/IngestionScanChunkingPipelineTest（均装配真 DocumentParserImpl，非 Mockito mock，无 4 参 stub 需转 5 参）；FileServicePreviewCacheTest 的 DocumentParser mock 注入 FileServiceImpl（本链零改动方，维持 4 参调用）——consumer 切换 5 参 overload 后既有测试零补桩即绿，全量回归 knowledge 325（基线 314 + 新增 11）零回归实证。
- **（implement）S3 止损脚本的 OCR 文本逐页差异化**：3 页扫描 PDF 若用相同页文本，页眉脚频次法（REQ-SC-C02 既有跨页清理）会把每页重复行当页眉剥掉 → 零 chunk——与止损无关的管线既有行为；测试桩按调用序生成「第 N 页扫描文本。」差异化文本避开该既有清理路径，OCR 计数证据保持纯净。

## 边界设计 {#seam}

**What varies:** MQ 可用性（健康/抖动/宕机）、软删竞态时序（起跑前/解析中/解析后存储前）、兜底并发量（≤ 执行器容量 / 饱和）。
**Adapters:** 无正式适配器缝——MQ 可用性变化由 publishIngestion 内部分支吸收（检查→发布→兜底三段同方法）；执行器单实现（CallerRunsPolicy 即降级面），未来若需独立降级队列/持久化待办（登记后续的可靠性机制域），在 publishIngestion 兜底分支内替换，签名不变。
**Stable side:** 触发链调用方（FileServiceImpl 全部入口）零改动零感知——publishIngestion 签名与受理前后置条件不变；DocumentParser 三既有 overload 行为零变更；前端 processing-status 轮询契约零变更（受理语义使其成为兜底路径的承载契约，端点本身不变）；scan-chunking 缓存旁路（IF-013）零接触——止损中止发生在 parse 调用两侧，缓存读写行为不变。
**Placement rationale:** 卸载落点选 publishIngestion 方法体内部（而非触发链各调用点）——三处触发入口（process/reChunk/跨库移动）共用一个发布缝，缝内降级一处收口，调用方零感知；执行器 bean 放 RabbitMQConfig 与发布缝同包，避免跨域装配。止损检查贯穿选 BooleanSupplier 谓词而非文件级取消令牌——快照 #4 裁决（重量级机制不采），谓词是检查成本的精确下界（每页一次 PK 查询）。与 file-ingestion 的边界：IngestionConsumer/DocumentParserImpl 是其所有物，本链增量以宿主指针登记（scan-chunking 先例）；与 scan-chunking 的边界：双链宿主 IngestionConsumer，本链只动止损行为，缓存与治理行为零接触（IF-013 无关）。

## 追溯 {#trace}

- MQ 连接检查快速失败（application.yml connection-timeout 3000，发布侧检查与监听重连同受益）→ REQ-IR-A01
- MQ 健康路径零变更（发布/消费/重连行为与现状一致，回归基线）→ REQ-IR-A02
- 兜底摄取卸载执行器 + 触发接口受理返回（publishIngestion 降级路径重构，签名不变）→ REQ-IR-B01
- 执行器饱和/拒绝回退内联不丢任务（CallerRunsPolicy + RejectedExecutionException 同径）→ REQ-IR-B02
- 受理语义下 processing-status 既有端点复用（零新端点，响应结构零变更）→ REQ-IR-B03
- 解析页循环单页粒度 deleted_at 检查（BooleanSupplier 贯穿 parsePdf，命中 ParseAbortedException 中止）→ REQ-IR-C01
- 存储前 deleted_at 二次检查（storeChunks 前，零写入跳过）→ REQ-IR-C02
- 「已删除-跳过」终态（status=skipped 非错误族、无失败日志/通知）→ REQ-IR-C03
- 受理语义与卸载裁决（ADR-0001 原子完成收窄为原子受理）→ ADR-0015-INGEST-ACCEPTED-SEMANTICS

## 代码 {#code}

```yaml
- path: fastrag-infra/src/main/java/com/fastrag/infra/rabbitmq/MessagePublisher.java
  description: 发布缝宿主（本链登记属主，infra rabbitmq 域无既有模块文档）——publishIngestion 两兜底分支（MQ 不可达 + 发布失败）重构为 offloadIngestion 卸载提交（B01 受理返回），拒绝回退内联（B02）；publishGraphBuild/publishQaGeneration 零变更
- path: fastrag-infra/src/main/java/com/fastrag/infra/rabbitmq/RabbitMQConfig.java
  description: rabbitmq 配置宿主（本链登记属主）——ingestionFallbackExecutor 执行器 bean（core=1/max=2/queue=8 + CallerRunsOrThrowOnShutdownPolicy，显式限定 bean 名防多 TaskExecutor 歧义）
- path: fastrag-bootstrap/src/main/resources/application.yml
  description: 配置落点（本链登记属主）——spring.rabbitmq 块 connection-timeout=3000 单键（A01 唯一新增配置面）
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/DocumentParser.java
  description: 解析器接口（本链登记属主）——abort BooleanSupplier 5 参 overload 增补（default 委托既有 4-arg，三既有 overload 零变更）
- path: fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/parser/ParseAbortedException.java
  description: 解析中止信号（parser 包轻量运行时异常）——页循环 abort 谓词命中抛出，dispatch 通用 catch(Exception) 对其直通重抛；非线上错误码
- path: fastrag-infra/src/test/java/com/fastrag/infra/rabbitmq/MessagePublisherResilienceTest.java
  description: S1+S2——application.yml connection-timeout=3000 断言/CachingConnectionFactory 底层工厂传播断言/黑地址 SYN 实测（@Tag("integration") @Disabled 随 S5 HITL）/卸载受理立即返回与后台线程执行（ingest-fallback- 前缀）/第二兜底位同径卸载/shutdown 拒绝回退内联/饱和 CallerRuns 内联回退/异步异常提交侧不抛/健康路径 convertAndSend 恰一次零兜底/publishGraphBuild 现状内联锁定（真 ThreadPoolTaskExecutor 实例受控容量）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/consumer/IngestionResilienceTest.java
  description: S3 僵尸止损——解析中页循环单页粒度中止（OCR 计数 1，对照 ~19 页白烧上界）/解析中止零存储零失败族/存储前跳过存储（解析期谓词未命中 OCR 计数 3）/起跑检查兼容/止损检查查询异常按未命中继续 completed/retryCount=3 不被重试环误捕/docx 非 PDF 格式 C02 兜底覆盖（真 DocumentParserImpl×真分片装配，OCR 逐页差异化文本防页眉脚频次剥离）
- path: fastrag-modules/fastrag-knowledge/src/test/java/com/fastrag/module/knowledge/IngestionResilienceZeroSurfaceGuardTest.java
  description: S4 回归与零面守护——双处 DDL 零变更（skipped 为自由字符串值的结构断言）/knowledge 控制器零 resilience mapping + infra 零控制器 + processing-status 既有端点保持/spring.rabbitmq 键集={connection-timeout} 唯一新增（keySet 遍历——stringPropertyNames 漏数值/布尔标量键）/getProcessingStatus 四键结构零漂移
```

注：IngestionConsumer.java / DocumentParserImpl.java 为既有文件增量宿主，DUP004 属主分别在 source-preview.md#code / parse-strategy.md#code——不在本档重复登记（一文件一属主），增量落点以 `## 逻辑` Module Interactions 指针为准（abort 谓词装配 + ParseAbortedException 就地捕获、存储前二次检查、markSkipped 终态；parsePdf 页循环谓词插入 + dispatch 直通重抛 + parseInternal 重构）。FileServiceImpl.java 本链零改动（受理语义受益者），不登记。fastrag-infra/pom.xml 新增 spring-boot-starter-test（test scope，infra 测试树补链，conventions.md §2 口径）。既有测试零补桩：tdd S4 预估的三个 stub 陷阱面实况复核——IngestionQaHookTest 不触达 parser（null 注入）、IngestionDocxAnchorPipelineTest/IngestionScanChunkingPipelineTest 均用真 DocumentParserImpl（非 mock，无 4 参 stub 需转 5 参）；FileServicePreviewCacheTest 的 DocumentParser mock 注入 FileServiceImpl（本链零改动方），不受 consumer 切换 5 参影响——tdd 预估的补桩面为零，实况记录。

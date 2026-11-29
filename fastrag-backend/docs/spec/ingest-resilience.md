---
name: Ingest Resilience
summary: MQ 连接检查快速失败（connection-timeout 3s）、sync 兜底卸载受理语义、软删在途摄取分阶段止损。
type: spec
id: SPEC-INGEST-RESILIENCE
status: draft
updated: 2026-11-29
hash: "8c60f14e2bbf"
summaryHash: "8c60f14e2bbf"
---

# 摄取编排韧性（ingest-resilience）— 需求规格

> 2026-11-29 由 idd-spec 依据根 CONTEXT.md「摄取编排韧性术语」节与「摄取编排韧性决策快照」#1-5（2026-11-29 批次 1，用户应答全按推荐）编写。spec 只把决议转成 EARS 需求，不重新裁决已决事项。
> 事实基线（2026-11-29 生产日志证据）：MQ 不可达期 POST /strategy 67s（21s 连接检查 + 46s 内联摄取）超前端 30s 超时——RabbitMQ 地址不可达时 SYN 无应答挂满系统级 TCP 超时（21s），兜底降级又在 HTTP 请求线程内联执行完整摄取（46s）；僵尸摄取实证（09:59:48 文件软删、消费端摄取 OCR 持续至 10:01，约 19 页白烧）——起跑软删检查（IngestionConsumer.java:147-150）只拦新消息，不取消在途任务。本链**零 DDL、零新端点**（B03 复用既有 processing-status 端点）。

## 范围 {#scope}

摄取编排韧性是 RabbitMQ 不可达/抖动场景下摄取管线的编排韧性特性族（第 25 项特性，后端单链，落 infra rabbitmq 配置 + file-ingestion 消费/编排宿主），覆盖三项韧性行为：①**MQ 连接检查快速失败**——`spring.rabbitmq.connection-timeout=3s` 一行配置，使不可达场景下连接建立尝试在配置超时内失败（替代生产实证的 21s 系统级 SYN 超时），发布侧连接检查与监听容器重连同受益；②**sync 兜底卸载**——MQ 不可达时兜底摄取由请求线程内联执行（MessagePublisher.java:80-103）改为提交后台执行器异步执行，触发接口立即返回受理语义（ADR-0001「原子完成」→「原子受理」语义变更，ADR 归 design 裁决）；③**僵尸摄取止损**——文件软删后的在途摄取分阶段 deleted_at 检查（解析页循环 + 存储前各一次，单页粒度止损），命中即中止，不引入文件级取消令牌。MQ 健康（常规）路径行为零变更；解析/提取/归并与编排既有实现归 file-ingestion，本链只声明三项新行为与降级语义。

## 排除范围 {#out-of-scope}

- **消息可靠性机制**：MQ 持久化/发布确认/死信队列等——均非本链面。〔快照 #5〕
- **限流背压**：摄取任务限流与背压机制，登记后续。〔快照 #5〕
- **MQ 高可用**：集群/镜像队列等部署面韧性，登记后续。〔快照 #5〕
- **graph-build sync 兜底卸载**：publishGraphBuild 同模式内联兜底（MessagePublisher.java:105-134），但其触发点在消费端后台线程（IngestionConsumer 第 7 步），不在 HTTP 关键路径，不属本链面。
- **publishQaGeneration 兜底语义**：MQ 不可用直接抛出由 trigger 落 failed（design/qa-generation.md 缝 2 偏差声明）是既有裁决，提炼不在上传关键路径，本链不改。
- **文件级取消令牌**：重量级取消机制不采，止损由分阶段 deleted_at 检查承担。〔快照 #4〕
- **前端轮询实现本体**：processing-status 轮询是前端既有惯例，本链只钉后端契约不变（REQ-IR-B03）。
- **解析/提取/归并与触发编排既有实现**：DocumentParser 双链路解析、上传触发链、重分片编排归 file-ingestion/chunk-management——本链只声明连接超时、兜底卸载、僵尸止损三项新行为，既有行为仅以回归基线 REQ 断言（REQ-IR-A02/B03）。〔快照 #1〕

## 术语 {#terms}

- 定义主体（根 CONTEXT.md「摄取编排韧性术语」节）：**摄取编排韧性（Ingest Resilience）**、**僵尸摄取（Zombie Ingestion）**、**受理语义（Accepted Semantics）**。命名一律用词条词，不使用各词条 Avoid 同义词。
- 其余引用：**Ingestion Pipeline**（fastrag-backend/CONTEXT.md，摄取管线编排）、**重新分片（Re-chunk）**（兜底卸载的触发场景之一）、**解析产物缓存**（scan-chunking 域，与本链正交的旁路机制）。

## 功能需求 {#requirements}

### A MQ 连接检查快速失败（Connection Fast-Fail）

RabbitMQ 地址不可达（进程未起、SYN 无应答）时，TCP 连接建立要挂满系统级超时——生产实证 21s。发布前的连接可用性检查（isRabbitMqAvailable 经 ConnectionFactory.createConnection，MessagePublisher.java:66-78）与监听容器的连接建立/重连都会撞上同一超时。`spring.rabbitmq.connection-timeout` 是 Spring AMQP 连接工厂的原生配置项，一行配置让两条路径同受益；MQ 健康(常规)时该配置零影响。当前 application.yml spring.rabbitmq 块无此键（application.yml:30-42）。

- **REQ-IR-A01**：当 RabbitMQ 地址不可达时，连接建立尝试应在配置的连接超时（3 秒）内以失败告终，而非依赖系统级 TCP 超时（生产实证 21s SYN 挂死）；该配置应同时覆盖发布侧连接检查（isRabbitMqAvailable）与监听容器连接建立/重连两条路径。〔证据：application.yml:30-42 spring.rabbitmq 块现状无 connection-timeout、MessagePublisher.java:66-78 isRabbitMqAvailable createConnection ‹CERTAIN›〕〔快照 #2〕
- **REQ-IR-A02**：当 RabbitMQ 健康(常规)可用时，消息发布、消费、监听重连等常规路径行为应与现状一致——连接超时配置仅在不可达场景提前失败，零行为变更。〔快照 #2〕

### B sync 兜底卸载（Sync Fallback Offload）

MQ 不可达时兜底降级是正确的保底语义，但现状在 HTTP 请求线程内联执行完整摄取——生产实证 46s 内联摄取叠加 21s 连接检查，POST /strategy 67s 超前端 30s 超时。卸载把兜底摄取提交到后台执行器异步执行，触发接口立即返回**受理语义**：响应即「已受理、后台处理」，处理进度经既有 processing-status 端点轮询跟进。这是 ADR-0001「保存与重切同一接口原子完成」→「原子受理」的契约语义变更（受理即返回，完成异步跟进），需 ADR 裁决（新篇或增补，design 裁）。触发链调用方为经 publishIngestion 的全部入口（文件处理触发、文件级自定义策略保存重切、重试、跨库移动等）。

- **REQ-IR-B01**：当 MQ 不可达触发兜底摄取时，系统应将兜底摄取提交至后台执行器异步执行，触发接口立即返回受理语义——不在 HTTP 请求线程内联执行摄取、不等待摄取完成；受理后处理进度可经既有文件处理状态端点观测（processing → completed 推进与现状一致）。〔证据：MessagePublisher.java:80-103 publishIngestion 现状内联兜底 ‹CERTAIN›、FileServiceImpl.java:209/:820 触发链 ‹CERTAIN›〕〔快照 #3；ADR-0001「原子完成」→「原子受理」，ADR 提名〕
- **REQ-IR-B02**：当兜底摄取提交被执行器拒绝或异步执行失败时，系统应使该任务以可观测终态收尾、不得静默丢失任务——具体降级形态（执行器饱和时回退内联执行，或落明确错误终态）由设计裁决，本 REQ 钉住「不丢任务 + 终态可观测」不变量。〔快照 #3 B02 留接口〕
- **REQ-IR-B03**：受理语义下前端进度跟进应复用既有文件处理状态端点（GET /api/kb/{kbId}/files/{id}/processing-status）——响应结构与状态机（pending/processing/completed/failed）零变更，本链零新端点。〔证据：FileController.java:345-347、FileServiceImpl.java:830-840 getProcessingStatus ‹CERTAIN›〕〔快照 #3〕

### C 僵尸摄取止损（Zombie Ingestion Stop-Loss）

文件软删除后其摄取消息可能已在途中或正在消费——消费端起跑检查（IngestionConsumer.java:147-150）只拦「还没开始」的消息，不取消「已在途」的任务：生产实证软删后 OCR 持续约 19 页白烧。止损采用分阶段 deleted_at 检查（重量级取消令牌不采）：解析页循环内单页粒度检查一次、存储前检查一次，命中即中止。检查机制（解析器如何获知软删状态）归设计裁决，spec 只钉行为面。软删竞态属预期场景，止损收尾不是失败。

- **REQ-IR-C01**：当摄取处于解析阶段时，系统应以单页粒度在解析页循环内检查文件是否已被软删除（deleted_at 非空），命中即中止后续页的处理——软删发生在解析中途时，最多再损失一页的处理成本即止损。〔证据：DocumentParserImpl.java:155-186 parsePdf 逐页循环（扫描页 OCR 兜底重成本所在）、IngestionConsumer.java:147-150 起跑检查不覆盖在途 ‹CERTAIN›〕〔快照 #4；生产实证 ~19 页白烧〕
- **REQ-IR-C02**：在分片存储动作执行前，系统应再次检查文件软删状态，命中则跳过存储——已删文件不产生 chunks、向量与图谱写入。〔证据：IngestionConsumer.java:596-600 storeChunks 存储段 ‹CERTAIN›〕〔快照 #4〕
- **REQ-IR-C03**：当任一止损检查命中时，该次摄取应以「已删除-跳过」类终态收尾——不置 failed 错误终态、不记处理失败类操作日志、不产生失败通知（文件已不存在属预期竞态，非故障）。〔证据：IngestionConsumer.java:692-699 现状异常路径置 failed 的对照面 ‹CERTAIN›〕〔快照 #4〕

## 约束 {#constraints}

- **零 DDL**：本链不新增表/列，`init-scripts/schema.sql` 与 SchemaInitializer 零变更（止损检查读既有 deleted_at 列）。〔快照 #3/#4〕
- **零新端点**：受理语义复用既有 processing-status 端点（REQ-IR-B03），接口契约面零新增。〔快照 #3〕
- **MQ 健康零变更（硬性）**：连接超时配置（REQ-IR-A02）与兜底卸载（REQ-IR-B01）在 MQ 健康(常规)路径上的行为与现状一致——卸载只改「MQ 不可达」分支，健康路径仍走正常发布。
- **配置单点**：本链唯一新增配置键为 `spring.rabbitmq.connection-timeout=3s`（application.yml spring.rabbitmq 块），不引入其他配置面。〔快照 #2〕
- **不引入文件级取消令牌**：僵尸止损由分阶段 deleted_at 检查承担，检查频度=两阶段各一次（解析页循环内单页粒度 + 存储前），不设常驻轮询。〔快照 #4〕
- **受理语义 ADR 提名**：ADR-0001「原子完成」→「原子受理」是契约语义变更（surprising：接口从「返回即完成」变「返回即受理」）且影响前端轮询依赖，符合 ADR 三条件——ADR 新篇（编号自 0014 顺延）或 ADR-0001 增补由 design 按裁决条件定夺。〔快照 #3〕
- **降级纪律（硬性）**：执行器拒绝/异步失败不得静默丢任务（REQ-IR-B02 不变量）；止损检查自身故障不得阻断摄取主流程（检查异常按未命中处理，conventions.md §3 全仓降级范式）。

## 验收清单 {#acceptance}

- [ ] MQ 地址不可达时连接检查在 3s 配置超时内失败返回（对照生产实证 21s SYN 挂死）（REQ-IR-A01）
- [ ] 连接超时同时覆盖发布侧连接检查与监听容器连接建立/重连（配置生效面验证）（REQ-IR-A01）
- [ ] MQ 健康时发布/消费/重连行为与现状一致，既有摄取链测试零回归（REQ-IR-A02）
- [ ] MQ 不可达时兜底摄取提交后台执行器，触发接口立即返回（对照 67s → 亚秒级受理）（REQ-IR-B01）
- [ ] 受理后处理进度经 processing-status 端点可观测（processing → completed 与现状同构）（REQ-IR-B01/B03）
- [ ] 兜底任务被执行器拒绝或异步失败时不静默丢失，终态可观测（REQ-IR-B02）
- [ ] processing-status 端点响应结构与状态机零变更，全仓无新端点（REQ-IR-B03）
- [ ] 软删发生在解析中：命中页之后中止后续页处理（单页粒度止损，对照生产实证 ~19 页白烧）（REQ-IR-C01）
- [ ] 软删发生在解析后存储前：跳过存储，chunks/向量/图谱零写入（REQ-IR-C02）
- [ ] 止损收尾不置 failed、无处理失败日志与失败通知（REQ-IR-C03）
- [ ] 在途软删止损与既有起跑软删检查（新消息跳过）行为兼容，互不干扰（REQ-IR-C01）
- [ ] git diff 中 schema.sql 与 SchemaInitializer 零变更（约束）
- [ ] HITL 人工项：真实 MQ 抖动演练——停 MQ 触发摄取验证受理返回与后台完成、恢复 MQ 验证监听重连正常（REQ-IR-A01/B01 真环境验证）

## 测试策略 {#testing}

经公共行为测试（配置生效面、执行器提交与受理返回、消费端止损行为），优先级：

1. **连接超时族**（配置生效面）：MQ 缺席环境实测连接建立尝试在 3s 超时内失败（createConnection 耗时断言 <5s，或配置断言 + 集成标注区分）；MQ 健康路径回归。
2. **卸载与受理族**：mock ConnectionFactory 不可达 → 兜底提交执行器断言 + 触发接口立即返回受理 + 任务最终被异步执行；执行器拒绝降级语义断言（B02 不变量）；ConnectionFactory/Executor 为 mock 边界，摄取 handler 真链或捕获断言。
3. **僵尸止损族**：软删文件分别在解析页循环中与存储前命中止损——中止行为、零存储写入、终态非 failed 三断言；与起跑检查行为兼容回归。
4. **回归族**：MQ 健康路径零变更——现有摄取消费管线测试与 processing-status 契约测试兼容（零漂移）。
5. **HITL 人工确认**：真实 MQ 抖动演练（停 MQ 受理返回 + 后台完成、恢复 MQ 监听重连）——自动化只断结构不变式，真环境时序留人工演练。

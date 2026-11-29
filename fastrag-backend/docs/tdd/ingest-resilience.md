# 摄取编排韧性后端（ingest-resilience）— 测试设计

> 契约接口：**零新 IF**（modules/ingest-resilience.md `## 契约` 声明零深接口）——三行为缝分别为：A01 配置面（application.yml `spring.rabbitmq.connection-timeout`，经 `ConnectionFactory.createConnection` 行为观察）、B01/B02 发布缝内降级（`MessagePublisher.publishIngestion(Object)` 既有签名，测试直入）、C01/C02/C03 消费端内部行为（`IngestionConsumer.handleIngestion` 公共接口 + `DocumentParser.parse` 五参 overload 观察）。零新端点零 DDL 零新错误码，无 interfaces.md 端点用例（API-015 受理语义为纯标注，响应结构断言归既有契约面）。
> **mock 边界（只落在真缝）**：ConnectionFactory（连接检查缝，A01 快速失败与不可达模拟的唯一面）、RabbitTemplate（发布缝，健康路径回归断言）、IngestionHandler（兜底执行缝，捕获断言提交与内联回退）、执行器（真实 `ThreadPoolTaskExecutor` 实例为主、拒绝/饱和场景以受控容量实例构造）、KbFileMapper（软删脚本缝——deleted_at 分阶段命中）、OcrService（扫描页 OCR 重成本缝，单页粒度计数）、StorageService（storeChunks 捕获，零写入断言）、LogService/SysNotificationMapper（终态族验证，非失败族断言）。禁 mock 内部模块：DocumentParserImpl 真实现（止损谓词贯穿页循环的真链观察）、ThreadPoolTaskExecutor 真实例（饱和场景以容量 0/1 实例构造，不 mock 线程池行为）。
> **本文件为测试设计，红绿循环未执行**（由 /idd-implement 按本设计执行；全仓既有 tdd 同口径）。

## 1. 切片规划

| 切片 | 接口组 | 测试类落点 | AFK/HITL | 说明 |
|---|---|---|---|---|
| S0 产品裁决前置 | — | — | **无阻塞** | 快照 #1-5 全部锁定；受理语义 ADR-0015 新篇、执行器 bean 显式限定（ingestionFallbackExecutor）、B02 回退内联降级、止损终态 skipped 字面值均由 design 收口；无 HITL 前置 |
| S1 连接超时配置生效面 | application.yml 连接超时 × ConnectionFactory | infra/rabbitmq/MessagePublisherResilienceTest（配置断言用例）+ 集成标注用例 | AFK + 集成标注 | 配置断言（yml 值 =3000ms，确定性 AFK）+ CachingConnectionFactory 传播断言 + 黑地址 SYN 实测（<5s 失败）标 @Tag("integration") 默认跳过——本地端口拒连即时返回无法证明超时配置，SYN 黑洞依赖环境（授权排除跑容器，演练归 S5 HITL） |
| S2 卸载与受理 | publishIngestion 降级路径（发布缝） | infra/rabbitmq/MessagePublisherResilienceTest | AFK | **受理语义主链（ADR-0015 执行面）**：MQ 不可达 → 执行器提交 + 立即返回（受理返回 ≠ 处理完成）+ 任务最终执行；发布失败第二兜底位同径卸载；拒绝/饱和回退内联（B02 不丢任务）；异步异常提交侧不抛；publishGraphBuild/publishQaGeneration 行为不变 |
| S3 僵尸止损 | IngestionConsumer 两阶段 deleted_at 检查（消费端缝） | knowledge consumer/IngestionResilienceTest | AFK | 解析页循环单页粒度中止（OCR 计数止损证据）+ 存储前零写入跳过 + skipped 终态族（非 failed、无失败日志/通知）+ 起跑检查兼容 + 检查自身故障降级 + retry 环不误捕 |
| S4 回归与零面守护 | MQ 健康路径零变更 × 既有测试兼容 | knowledge 根包 IngestionResilienceZeroSurfaceGuardTest + knowledge 全量回归门 | AFK | MQ 健康 → convertAndSend 正常发布零兜底（既有 IngestionQaHookTest/IngestionDocxAnchorPipelineTest/IngestionScanChunkingPipelineTest 兼容，consumer 五参 overload stub 同步补桩）+ processing-status 契约零变化 + 零 DDL/零新端点/配置单键守护 |
| S5 HITL 人工确认 | 真实 MQ 抖动演练 | — | **HITL** | 停 MQ 触发摄取验证受理返回与后台完成、恢复 MQ 验证监听重连正常消费（自动化只断结构不变式，真环境时序留人工演练） |

选择原则：全部经公共接口/配置面观察——`publishIngestion` 返回时序与 handler 执行线程、`handleIngestion` 落库观察面（storeChunks 捕获 + fileMapper 状态捕获）、yml 配置值与 ConnectionFactory 行为；期望值直接取自 spec REQ 与 design Logic/契约节，无待裁项。

## 2. 测试用例（逐切片）

### S1 连接超时配置生效面（spec REQ-IR-A01/A02；测试类 infra/rabbitmq/MessagePublisherResilienceTest，AFK + 集成标注）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [连接超时] application.yml spring.rabbitmq 块时 [connection-timeout 为 3000ms] | 加载 fastrag-bootstrap application.yml（YamlPropertiesFactoryBean 或 ClassPath 资源解析） | 读取 spring.rabbitmq.connection-timeout | 值 = 3000（唯一新增配置键断言——其余 spring.rabbitmq 键集与现状一致） | A01 | 无 |
| [连接超时] CachingConnectionFactory 构建时 [超时配置传播到连接工厂] | 以 yml 同源配置构建 CachingConnectionFactory | 反射/工厂属性读取（RabbitConnectionFactoryBean connectionTimeout 链路） | 连接工厂携带 3000ms 连接超时（配置面→工厂传播，发布侧检查与监听容器共用工厂的同源证据） | A01 | 无 |
| [连接超时] 不可达地址时 [连接尝试在超时内失败（集成标注）] | 黑地址（SYN 无应答类，如 10.255.255.1:5672）+ connectionTimeout=3000 的工厂 | createConnection 计时 | 抛出且耗时 < 5000ms（对照生产实证 21s SYN 挂死——本用例 @Tag("integration") 默认 @Disabled，环境敏感项随 S5 演练执行） | A01 | 无（真工厂真地址） |
| [回归] MQ 健康(常规)地址时 [配置零影响连接正常] | 本地起 accept-then-close socket 或跳过（同集成标注）+ connectionTimeout=3000 工厂指向可用 AMQP 端点 | createConnection | 健康路径连接成功不受超时配置影响（A02 零影响回归；自动化环境无 MQ 时随 S5 HITL） | A02 | 无 |

### S2 卸载与受理（发布缝：publishIngestion 降级路径；spec REQ-IR-B01/B02 + A02 回归；测试类 infra/rabbitmq/MessagePublisherResilienceTest，全 AFK）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [卸载] MQ 不可达时 [兜底提交执行器且立即返回受理] | ConnectionFactory mock（createConnection 抛异常 = 检查失败）+ 真单线程执行器 + handler 以 latch 阻塞 | publishIngestion(msg) 计时 | 方法在 handler 完成前返回（受理返回 ≠ 处理完成——ADR-0015 语义判别面）；rabbitTemplate.convertAndSend 零调用 | B01 | ConnectionFactory + RabbitTemplate + IngestionHandler（真执行器） |
| [卸载] 兜底提交后时 [任务在后台线程最终执行] | 同上，释放 latch | 等待 handler 完成信号（latch/超时兜底） | handler 恰收到该消息一次；执行线程名 ≠ 调用线程（ingest-fallback- 前缀——执行器提交断言） | B01 | 同上 |
| [卸载] 发布检查通过但 convertAndSend 抛异常时 [同径卸载不内联] | ConnectionFactory mock 通过 + RabbitTemplate convertAndSend 抛 RuntimeException + 真执行器 + handler 捕获 | publishIngestion(msg) | handler 在执行器线程收到消息（第二兜底位 :95-102 分支同径卸载）；不再二次发布 | B01 | 同上 |
| [降级] 执行器 shutdown 时 [RejectedExecutionException 回退内联不丢任务] | 执行器实例已 shutdown + MQ 不可达 mock | publishIngestion(msg) | handler 在**调用线程**收到消息恰一次（B02 不丢任务不变量——提交侧不向调用方抛出） | B02 | 同上 |
| [降级] 执行器饱和时 [CallerRunsPolicy 内联回退] | 容量 1 线程 0 队列执行器 + 首任务以 latch 占位 + MQ 不可达 mock | publishIngestion(msg) | handler 在调用线程执行（饱和回退内联——ADR-0015 后果节降级阶梯）；任务零丢失 | B02 | 同上 |
| [降级] 异步执行抛异常时 [提交侧不抛任务终态可观测] | handler.handleIngestion 抛 RuntimeException + 真执行器 + MQ 不可达 mock | publishIngestion(msg) | publishIngestion 正常返回不抛（受理承诺不因处理失败背叛——失败终态由 handler 既有错误路径落库） | B02 | 同上 |
| [回归] MQ 健康(常规)时 [正常发布零兜底] | ConnectionFactory mock 返回 open 连接 + RabbitTemplate 正常 | publishIngestion(msg) | convertAndSend 恰一次（exchange=fastrag.direct, routingKey=ingestion）；handler 零调用（健康路径行为与现状一致） | A02 | 同上 |
| [回归] MQ 不可达时 [publishGraphBuild 仍现状内联不卸载] | ConnectionFactory mock 失败 + GraphBuildHandler 捕获 | publishGraphBuild(msg) | graphBuildHandler 在调用线程收到消息（范围外声明的行为锁定——graph-build 卸载无收益不做） | 范围外 | ConnectionFactory + GraphBuildHandler |

### S3 僵尸止损（消费端缝：IngestionConsumer 两阶段检查；spec REQ-IR-C01/C02/C03；测试类 knowledge consumer/IngestionResilienceTest，全 AFK）

装配：真 DocumentParserImpl × 真 ChunkingService × mock KbFileMapper（deleted_at 脚本）/OcrService（扫描页 OCR）/StorageService/LogService/SysNotificationMapper（IngestionScanChunkingPipelineTest 装配惯例；扫描 PDF 测试内生成，3 页 <50 字符页触发逐页 OCR 兜底）：

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [止损] 软删发生在解析中时 [页循环单页粒度中止] | 3 页扫描 PDF 消息 + fileMapper 脚本：第 2 页 OCR 起返回 deleted_at 非空（谓词命中） | handleIngestion | parse 中止（ParseAbortedException 路径）；OCR 调用计数 ≤2（单页粒度止损——对照生产实证 ~19 页白烧的止损上界）；后续页零 OCR | C01 | KbFileMapper + OcrService + StorageService |
| [止损] 软删发生在解析中时 [零存储零后续] | 同上 | handleIngestion | storeChunks 零调用、图谱构建零触发、QA 提炼零触发（中止点后管线全跳过） | C01/C02 | 同上 |
| [止损] 软删发生在存储前时 [跳过存储零写入] | fileMapper 脚本：解析完成后（存储检查点）返回 deleted_at 非空；解析期未命中（OCR 计数=3 正常走完） | handleIngestion | storeChunks 零调用（chunks/向量/图谱零写入——C02 存储前检查面）；解析照常执行（谓词在解析期返回 false） | C02 | 同上 |
| [止损] 任一检查命中时 [skipped 终态非错误族] | 上述两命中场景各自 | handleIngestion | file 状态捕获 = "skipped"、stage = "file deleted, ingestion skipped"；logService 零 file_processing_failed 记录、notificationMapper 零失败通知 insert（C03 非 failed 非失败族——对照异常路径置 failed 的 :692-699） | C03 | 同上 |
| [回归] 文件起跑前已软删时 [既有起跑检查不变] | fileMapper 首查即 deleted_at 非空（既有 :147-150 路径） | handleIngestion | 直接 return（消息跳过）、状态零写入、解析零执行（起跑检查与在途止损行为兼容互不干扰） | C01（既有回归） | 同上 |
| [降级] 止损检查查询异常时 [按未命中继续摄取] | fileMapper.selectById 在谓词内抛 RuntimeException | handleIngestion | 解析与存储正常完成、completed（止损检查永不成为摄取故障源——conventions §3）；warn 记账 | 约束（降级纪律） | 同上 |
| [止损] retryCount>0 且解析中止止时 [不被重试环误捕] | processingConfig retryCount=3 + 软删解析中命中 | handleIngestion | 仅单次中止、无重试轮次、状态 skipped 非 failed（ParseAbortedException catch 次序先于重试环 catch(Exception)——design Deviation 判别面） | C01/C03 | 同上 |
| [止损] 非 PDF 格式软删时 [C02 存储前兜底覆盖] | docx 文件（无页循环）+ 存储检查点命中 deleted_at | handleIngestion | 解析正常完成（谓词仅 parsePdf 页循环贯穿——design 范围声明）、storeChunks 零调用、skipped 终态 | C02 | 同上 |

### S4 回归与零面守护（MQ 健康路径零变更 × 既有兼容；spec REQ-IR-A02/B03 + 约束；knowledge 根包 IngestionResilienceZeroSurfaceGuardTest + 全量回归门，全 AFK）

守护（SourcePreviewZeroSurfaceGuardTest 同款纯文本结构扫描，零 DB 依赖）：

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [守护] 双处 DDL 时 [零变更] | init-scripts/schema.sql + SchemaInitializer | 结构扫描 | 两处均无 ingest-resilience/skipped 终态相关 DDL 标识（skipped 为自由字符串值零 DDL 的结构断言） | 约束（零 DDL） | 无 |
| [守护] 控制器面时 [零新端点] | knowledge 全部 @RestController 映射 + infra 无 @RestController 新增 | 扫描 | 不存在 ingest-resilience 新增 mapping（processing-status 既有端点复用零新端点） | B03/约束 | 无 |
| [守护] 配置面时 [connection-timeout 唯一新增键] | application.yml spring.rabbitmq 块 | 结构扫描 | 新增键集合 = {connection-timeout}（配置单点约束） | A01/约束 | 无 |
| [回归] processing-status 端点时 [响应结构与状态机零变更] | 既有 getProcessingStatus 契约面（FileServiceImpl :830-840） | 结构/行为对照 | fileId/status/progress/stage 四键结构不变（受理语义的承载契约不变——前端轮询零改动依据） | B03 | 无 |

全量回归门：knowledge 模块 `mvn test` 全绿为 implement 阶段出口（design 期基线 314 用例零回归）；既有 consumer 测试（IngestionQaHookTest/IngestionDocxAnchorPipelineTest/IngestionScanChunkingPipelineTest/GraphBuildConsumerUnitTest 等）兼容——**consumer 切换五参 parse overload 后既有 stub 需同步补桩**（Mockito mock 不走 default 委托，4 参 stub 不覆盖 5 参调用，implement 期逐类补桩或以 5 参 stub 转发 4 参），MessagePublisher 构造器新增执行器参数（@Qualifier 注入，Spring 装配测试面零新增）。fastrag-infra pom 新增 spring-boot-starter-test（test scope）——infra 六模块无测试树的补链口径（conventions.md §2）。

### S5 HITL 人工确认（真实 MQ 抖动演练；tdd 期不自动化）

| 确认项 | 方法 | 通过判据 |
|---|---|---|
| MQ 宕机受理返回与后台完成（REQ-IR-B01 真环境） | 停 RabbitMQ 容器 → 前端/POST /api/kb/{kbId}/files/{id}/strategy 触发重切 | 接口亚秒级返回受理（对照 67s 生产实证）；后台日志见 ingest-fallback- 线程执行摄取；processing-status 轮询推进至 completed；前端 30s 超时不再击穿 |
| 连接快速失败观感（REQ-IR-A01 真环境） | 停 RabbitMQ → 同上触发 | 日志连接检查失败在 ~3s 内（对照 21s SYN 挂死） |
| MQ 恢复监听重连（REQ-IR-A01/A02 真环境） | 重启 RabbitMQ 容器 | 监听容器自动重连恢复消费；恢复后消息发布/消费走 MQ 正常路径（零兜底）；连接超时配置不影响健康路径 |
| 执行器饱和退化观感（B02 真环境，可选） | 停 MQ 期间并发触发 10+ 文件摄取 | 前 10 文件后台执行，超容量部分内联回退仍全部完成（无任务丢失） |

## 3. 测试基建与守护

- 后端测试落位：**fastrag-infra 新建测试树** `fastrag-infra/src/test/java/com/fastrag/infra/rabbitmq/`（MessagePublisherResilienceTest 1 类）——infra 域无既有测试（conventions.md §2 六模块无测试，补链按 /idd-tdd 补齐），pom 新增 spring-boot-starter-test（test scope）；knowledge 侧 2 类——consumer/IngestionResilienceTest + 根包 IngestionResilienceZeroSurfaceGuardTest，包路径与被测镜像。本链测试类落点裁决：卸载/连接超时属 infra rabbitmq 域（MessagePublisher/RabbitMQConfig/application.yml 本链属主），止损属 knowledge 消费域——双侧镜像各自被测类。
- 全仓零 @SpringBootTest：落库观察面 = StorageService.storeChunks 捕获 + KbFileMapper 状态捕获（IngestionScanChunkingPipelineTest 既有装配惯例，Deviations 同源）；执行器用真实 ThreadPoolTaskExecutor 实例（受控容量构造饱和/拒绝场景），ConnectionFactory/RabbitTemplate/IngestionHandler/KbFileMapper/OcrService 为 mock 边界——handler 真链由 S3 管线装配承担（真 DocumentParserImpl × 真 ChunkingService），S2 捕获断言只验提交与线程归属。
- 扫描 PDF 真样本资产：PDFBox 测试内生成 3 页全扫描件（每页 <50 字符触发 OCR 兜底），OcrService mock 文本可控计数——单页粒度止损的 OCR 计数证据；不依赖外部样本文件。
- ADR-0015 语义判别面钉住：S2.1（受理返回 ≠ 处理完成）+ S2.4/S2.5（回退内联不丢任务）+ S2.6（受理承诺不因处理失败背叛）三组红绿判别面——MQ 健康路径（S2.7）反向锁定。
- 测试族映射（spec「测试策略」4 族 + HITL）：连接超时族→S1；卸载与受理族→S2；僵尸止损族→S3；回归族→S2.7/S2.8/S3.5/S4；HITL→S5。
- 门禁债声明：docs/tdd 不在 idd 注册宇宙（DOC001 注册债，与 tdd/scan-chunking.md 同口径豁免，随全仓债一并裁决）。
- 红绿循环由 /idd-implement 按本设计逐切片执行（本文件为测试设计，红绿未执行）。

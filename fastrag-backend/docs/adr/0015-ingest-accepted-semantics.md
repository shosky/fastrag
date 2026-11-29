---
name: 摄取触发的受理语义与 sync 兜底卸载
summary: 兜底摄取受理语义——触发原子性保持、执行卸载后台执行器，收窄 ADR-0001 同步执行形态。
type: adr
id: ADR-0015-INGEST-ACCEPTED-SEMANTICS
status: draft
updated: 2026-11-29
hash: "d44a284eca24"
summaryHash: "d44a284eca24"
---

## 背景 {#context}

ADR-0001（解析策略绑定变更必须触发重新分片；原文随 legacy docs 树丢失，要点重构指针见 design/parse-strategy.md:97，所指重构文件 `adr/0001-strategy-binding-requires-rechunk.md` 亦缺失）裁决「绑定变更与重切在同一接口内原子完成」（parse-strategy REQ-E04：不允许「已保存未重切」漂移态）。MQ 不可达时 publishIngestion 的同步兜底（MessagePublisher.java:80-103 请求线程内联执行完整摄取）是该原子性的执行保证。生产实证（2026-11-29）：MQ 不可达期 POST /strategy 67s（21s 连接检查 + 46s 内联摄取）击穿前端 30s 超时——「原子完成」的同步执行形态把摄取全时长压在 HTTP 关键路径上。候选：a) 兜底卸载执行器 + 受理语义（触发原子性保持，执行异步化）；b) ADR-0001 增补保持同步完成；c) 取消兜底（MQ 不可达直接报错）。

## 决策 {#decision}

采纳 **a（受理语义）**。publishIngestion 检测 MQ 不可达时将兜底摄取提交显式限定的后台执行器（`ingestionFallbackExecutor`），触发接口立即返回「已受理、后台处理」——ADR-0001 的原子性对象从「原子完成」收窄为「原子受理」：**绑定变更必然触发重新分片的不变式保持**（触发原子性零退化，受理前提 = 任务已确定性提交），仅执行形态异步化。受理后进度经既有 processing-status 端点（GET /api/kb/{kbId}/files/{id}/processing-status）轮询跟进，零新端点。执行器饱和/拒绝回退内联执行（不丢任务）；MQ 健康路径仍走正常发布，零变更。

## 后果 {#consequences}

- **前端轮询成为兜底路径的承载契约**：受理返回 ≠ 处理完成，前端 30s 超时不再被兜底路径击穿；进度可见性依赖既有 processing-status 轮询（前端惯例已有，零改动）。
- **执行器饱和期退化为旧行为（CallerRuns 式回退内联）**：回退内联的 67s 体验仅在「并发兜底超过执行器容量」的极端期出现，且此时已无 21s 连接检查开销（connection-timeout 快速失败先行）。
- **ADR-0001 其余裁决不变**：绑定合法性、换绑三态、重切真源等守卫面照旧；本 ADR 只收窄「同步执行完成」这一执行形态，绑定 ⟺ 分片结果一致不变式不受影响。
- **graph-build 同模式兜底不改**：publishGraphBuild 触发点在消费端后台线程（IngestionConsumer 第 7 步），不在 HTTP 关键路径，卸载无收益。
- **被否路径**：b（ADR 接受后不可变，增补=重写；且 ADR-0001 原文文件已丢失无可增补之体；受理语义是触发投递语义的独立决策，与绑定-重切一致性非同一决策——一 ADR 一决策）；c（放弃 MQ 宕机期摄取可用性，比现状更差）；执行器拒绝落错误终态（受理后置败是对前端受理承诺的背叛，违反 conventions §3 降级纪律——回退内联保任务不丢）。

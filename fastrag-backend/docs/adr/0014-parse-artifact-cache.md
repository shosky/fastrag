---
name: 解析产物缓存（MinIO 内容寻址旁路，白名单 pdf/video/audio）
summary: 解析产物按内容寻址键持久化 MinIO 对象（零 DDL），重试/重分片命中免重跑 OCR/ASR；旁路语义故障永不阻断摄入，白名单外格式不缓存。
type: adr
id: ADR-0014-PARSE-ARTIFACT-CACHE
status: draft
updated: 2026-11-28
hash: "5529c9cc64f8"
summaryHash: "5529c9cc64f8"
---

## 背景 {#context}

扫描件分片治理链（SPEC-SCAN-CHUNKING）的缓存行为族面对三个事实：重试/重分片会重跑整条解析链，扫描页逐页 OCR、视频关键帧 OCR+ASR、音频 ASR 是重成本所在，而分片/embedding 参数调优与重分片是高频用户动作；ParseResult 中间产物解析即弃、无任何持久化；缓存键与载荷格式一旦存量形成，改键需迁移（难回退）。候选路径：
- **a) MinIO 内容寻址旁路缓存**：`parse-cache/{fileSha256}/{optionsModelHash}.json` 对象，键=内容字节+ParseOptions 八字段+llmModel+有效解析方法；命中跳过 parse 直入分片。
- **b) MySQL 新表**：DDL 成本 + 触发 schema.sql ↔ SchemaInitializer 双处同步红线 + MB 级 JSON 行体对 MySQL 不友好。
- **c) 本地盘**：RabbitMQ 多消费者多实例下缓存不一致，且与 MinIO 既有对象模式（uploads/images/segments/layout.json）割裂。
- **d) 全格式缓存**：docx/pptx 解析本就快，且 ParseResult.images 携带二进制字节，序列化膨胀、旁路复杂度无收益。

## 决策 {#decision}

采纳 **a + 白名单 + 硬性旁路**，接入面仅消费端 parse 调用点（新摄入/重试/重分片共用路径），由 IF-013 ParseArtifactCache 承载：

- 缓存介质为 MinIO 对象存储、零 DDL（REQ-SC-D09）；格式白名单 pdf/video/audio（REQ-SC-D06）——重成本所在，其余格式解析维持现状零缓存往返。
- 键内容寻址、与 kb_file 零关联：同内容文件共享条目，replaceOriginalFile 内容替换 → 字节变 → 自然指向新键（REQ-SC-D07）。
- 命中跳过解析及其重成本子步骤直入分片（REQ-SC-D02）；未命中解析后 best-effort 写入，写动作不改变主流程结果（REQ-SC-D04）。
- 写失败/读失败/产物不可读一律降级为无缓存路径，摄入永不因缓存故障失败、中断或置错误终态（REQ-SC-D05）。
- 文件永久删除 best-effort 按内容前缀清理，失败仅记账（REQ-SC-D08）。

## 后果 {#consequences}

- **键/格式迁移成本（难回退的对价）**：存量缓存条目形成后调整键公式或载荷格式需迁移。缓解：载荷 `v` 版本门禁（版本不符按未命中回退解析），格式演进时旧条目自然孤儿化，读路径无需硬迁移；键公式变更则需前缀迁移或接受冷启动重解析。
- **重分片语义变化（surprising）**：缓存命中后重分片产物来自缓存重放而非现场解析——OCR/ASR 引擎升级后旧行为仍被重放，须换引擎/改参数/换模型（键构成项任一变化）才刷新；「分片参数调优免重跑解析」正是该语义的目的面。
- **旁路不阻断**：缓存故障=无缓存慢路径，永不升级为摄入失败（conventions.md §3 全仓降级范式）；可观测面仅 warn 记账。
- **孤儿对象**：清理失败残留本期不自动过期清理，登记后续（快照 #12）；内容寻址共享使删除一个文件可能影响同内容其他文件的缓存命中（下次未命中重解析，正确性不受影响）。
- **被否路径**：b（DDL 红线 + 行体不友好）；c（多实例不一致——零 DDL 选型的初衷即多实例安全）；d（docx/pptx 二进制载荷膨胀 + 解析快无收益，白名单收窄至 pdf/video/audio）。

# TDD — scan-table-quality（扫描件表格质量治理，2026-12-02 增补链）

> 覆盖 REQ-CT-08/09（已随 v6 落地并测试）、REQ-SC-G01~G04（灰区裁决）、REQ-SC-H01/H02（采样确定性 +
> 引擎槽位排查）、REQ-CR-09~12（残渣表格重构）。mock 纪律：仅 LlmService / OcrService / 策略映射 /
> 模型记录 / MinIO 为 mock 面，PDFBox 真实例（测试内生成真 PDF），禁 mock 内部模块。

## S0 载荷门禁族

| 用例 | 断言 | 落点 |
|---|---|---|
| S0.1 | PAYLOAD_VERSION=7，v6 及更早命中按未命中回退，载荷往返 pageEnd/sanityNote 不丢 | ParseArtifactCacheTest |

## S1 灰区裁决族（REQ-SC-G01~G04，GrayZoneBoundaryMergeTest，parser 包）

真件形态构件：附件1 同构——页1 表(表头3列, 末行3格) + 页2 表(表头2列, 首行3格)，页相邻、中间无正文。
裁决器经 `ParseOptions.boundaryAdvisor`（瞬时注入，非缓存键成分）mock 三态。

| 用例 | 断言 |
|---|---|
| S1.1 | 裁决 true → 合并为一表、pageEnd 延续、行守恒 |
| S1.2 | 裁决 false → 保守不并（2 表），advisor 恰被调用 1 次 |
| S1.3 | 裁决 null（超时/坏 JSON 折象）→ 保守不并 |
| S1.4 | 弱信号不满足（表头列数差 2 / 边界行格数不一致 / 页不相邻）→ 零 advisor 调用 |
| S1.5 | 单文件上限 4 次：5 个灰区对只裁决 4 次，第 5 对直接保守不并 |
| S1.6 | advisor=null（开关关闭/未接线）→ 不并、零调用 |
| S1.7 | 灰区对中间夹页码残迹 → 越过残迹裁决，合并后残迹删除 |

接线（IngestionConsumer）：judge.enabled(strategyId) 才织入 advisor；buildParseOptions 返回 null 时以
空 options 承载 advisor（canonicalOptions 显式八字段，null 与空对象同键，ParseArtifactCacheTest 钉）。

## S2 残渣重构族（REQ-CR-09~12，SanityReviewServiceImplTest 增例）

| 用例 | 断言 |
|---|---|
| S2.1 | 预筛第五类：HTML `<table>`/裸 `begin{array}`/`l|c|c|}` 列spec/围栏表样 命中进队，正常节点零误伤 |
| S2.2 | tableRecover 开 + LLM 返回合法 markdown 表 → content 替换 + sanityNote=table-recovered |
| S2.3 | 重构输出校验不过（无表头分隔行/列数不一致/行数不足一半）→ 降级链：退化特征命中 delete、否则 keep |
| S2.4 | LLM 异常 → keep 不阻断（REQ-CR-07 伞） |
| S2.5 | tableRecover 关（默认）→ 零重构调用 |
| S2.6 | 重构成本封顶（MAX_RECOVERY_CALLS=3） |

## S3 采样确定性族（REQ-SC-H01，fastrag-ai OcrServiceBodyTest）

| 用例 | 断言 |
|---|---|
| S3.1 | 请求体构建含 temperature=0（DeepSeek-OCR 任务式路径） |
| S3.2 | 请求体构建含 temperature=0（通用 VL 指令式路径） |

落点：OcrService 抽取包级可见 `buildRequestBody(model, prompt)` 纯函数，测试直断 JSON 字段。

## S4 回归门

- 既有 SanityReviewServiceImplTest 9 例、CrossPageTableMergeTest 11 例、TableOverlapExemptionTest 2 例、
  ParseArtifactCacheTest 17 例零回归；
- IngestionConsumer 新增协作者后 4 处测试构造补桩（编译门禁）；
- knowledge 全量 BUILD SUCCESS；boundary advisor 不进缓存键（canonicalOptions 显式八字段，键矩阵不变）。

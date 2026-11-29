---
name: 验收穿测记录（2026-11-28 · scan-chunking）
summary: 全链 verify 验收（文档链门禁+测试轨 fresh evidence 自跑）：判定 PASS-with-debt，P0 0 / P1 0 / P2 2 / ENV 1；run 2026-11-28-scan-chunking
type: review
status: snapshot
updated: 2026-11-28
hash: "4cd69f7271bc"
summaryHash: "4cd69f7271bc"
---

# 验收穿测记录（2026-11-28 · scan-chunking）

> scan-chunking 特性链（第 24 项）verify 收尾验收，串行链最后一环。链级授权批次 2026-11-28（owner 集：根 CONTEXT.md + fastrag-backend/docs/**；操作 new/index/hash/apply/summary；五项始终确认排除遵守：未跑容器/镜像、未动 baseline、未 commit）。新鲜证据铁律：全部结论来自本运行自跑，未复用任何先前 PASS。

## 1. 结论

- **判定：PASS-with-debt**——链门禁与验收线全过；遗留以挂账登记（不阻塞链验收）
- P0 0 · P1 0 · P2 2 · ENV 1（缺陷清单见 §8）
- 轨道：消费方轨（测试装配面）1 域——46 新用例全绿 + knowledge 全量 303/303 零回归；页面/接口轨 N/A（契约薄阶段零新端点、零 DDL、零新错误码）
- 被测形态：文档链验收 + 单测轨道（零端点链，无运行中系统）；Java 17 测试环境
- 未测域：S7 HITL 3 项（真实扫描件端到端——双重入库观感/续行合并语义/页眉脚准确率抽检），需真 OCR 引擎与真件，待用户环境——遗留登记项（source-preview #23 同款口径），不阻塞链验收

## 2. 环境与版本

| 项 | 值 |
|---|---|
| 仓库/commit | fastrag @ 229e22fb（HEAD；链产物为工作区未提交改动，用户未要求 commit） |
| idd CLI | 5.9.0（config 5.9.0） |
| JDK | 测试需 JDK 17（JAVA_HOME 默认 JDK 8 时 surefire fork 失败——ENV 项，已记 facts.md） |
| 测试命令 | `mvn test -pl fastrag-modules/fastrag-knowledge -am` → **BUILD SUCCESS，Tests run: 303, Failures: 0, Errors: 0, Skipped: 0** |
| 凭据 | 无（纯文档+单测轨） |

## 3. 设施与外部依赖验收

| 组件 | 状态 | 证据 |
|---|---|---|
| MinIO（IF-013 唯一介质） | mock 边界（tdd 纪律钉死） | ParseArtifactCacheTest 14 用例经 MinioService 捕获面 |
| OCR 引擎 | mock 边界 | LineJoining/HeaderFooter/Ingestion 管线用例 mock OcrService |
| PDFBox | 真实例（测试内生成真 PDF） | S1/S2/S3/S6 解析断言不 mock 解析 |
| MySQL/DDL | 零触达 | ScanChunkingZeroSurfaceGuardTest [双处 DDL 零变更] 绿 + schema.sql 不在 git 修改列表 |

## 4. 形态判定

| 探测项 | 结果 |
|---|---|
| 链产物在位 | spec 125 行 / modules 212 行 / ADR-0014-PARSE-ARTIFACT-CACHE 36 行 / tdd 123 行 / 代码 9 文件（2 新增+4 宿主增量+6 测试类） |
| 链注册状态 | spec/modules/adr 三档 hash 现值校验 0 change（8283ee7c2d11 / c2f2012fc793 / 5529c9cc64f8） |
| 测试真实可跑 | 303/303 BUILD SUCCESS（JDK17）；46 新用例逐类计数与 tdd 断言面一致 |

## 5. 覆盖矩阵

结论汇总（全表见 `.idd/verify/2026-11-28-scan-chunking/matrix.md`）：spec 验收清单 24 项 = **21 自动化项本轮全绿** + 3 HITL 遗留登记；无 unimplemented / fake-link / 未验证缺口（HITL 为登记域非缺口）。

## 6. 轨道结果（消费方轨）

| 断言面 | 结果 |
|---|---|
| S1 底图跳过（ScanBaseImageFilterTest） | 7/7 绿（覆盖率三档 84/85/86、混合层、像素回退、判定异常放行、真实内容图+五规则+频次去重回归） |
| S2 续行合并（LineJoiningTest） | 8/8 绿（终结符逐类、闭合标点跟随、页内并入不跨页、连字符、joinSep 双样本、结构行豁免、几何 paraGap 回归） |
| S3 页眉脚兜底（HeaderFooterFallbackTest） | 6/6 绿（单页位置带、页码行、编号标题豁免、终结符保留、≥2 页频次法孤行保留红绿判别面） |
| S4+S5 缓存（ParseArtifactCacheTest） | 14/14 绿（命中字段级重建、segments 往返、损坏三变体、幂等同键、12 变体键矩阵、白名单外零往返、零二进制、写失败不抛、内容替换换键、purge 前缀清理与失败不阻断） |
| S6 管线装配（IngestionScanChunkingPipelineTest） | 8/8 绿（命中 OCR 计数为零、未命中写缓存、读/写故障旁路 completed、双重入库端到端消失、真实内容图共存、重分片免重跑、音视频切片按时间戳） |
| S6 零面守护（ScanChunkingZeroSurfaceGuardTest） | 3/3 绿（零 DDL、零新端点、触达面仅管线接入无批量回填） |
| 全量回归 | knowledge 303/303 零回归（既有 257 + 新增 46；implement 记录 304 为多记 1 口径误差——P2-1） |

## 7. 横切面检查

- 门禁三件套（自跑）：owner 四档 scoped `check --strict --baseline` —— spec/modules/adr 三档路径 **0 error**，链面仅 tdd/scan-chunking.md DOC001 ×1（注册债豁免）；`budget --over` **exit 0**；`hash` 三档 dry-run **0 file(s) would change**（记录 hash = 现值）
- raw strict 全仓口径（无 --doc/--baseline，最终验收必跑）：**819 error / 133 文件**。链文档路径仅 tdd DOC001 ×1；spec/modules/adr 三档 0；**COV 链债 0**（342 项 COV001/003/005/006 全部落在其他特性文档）。全局债按 code：ID002 76 / SSOT001 76 / FMT001 26 / FMT006 85 / DOC001 87 / COV001 168 / COV006 172 / REF001 17 / REF002 13 / FMT003 34 / STY002 23 / 其余 28——已挂账环境债（handoff 2026-11-27/28 记录），非本链引入，不在 verify 阶段修
- 链一致性走查 PASS：REQ-SC-A02 判定失败放行（MediaExtractor.isScanBaseImage :615-627 catch→warn+false）；REQ-SC-D05 写失败不置错误终态（IngestionConsumer :194-211 双重 try/catch warn）；REQ-SC-B01~B03 joinOcrContinuationLines 状态机与 design Logic 逐条对应（连字符优先于 joinSep）；S2.6 joinSep 双样本钉住（LineJoiningTest :192-210）与 design 规则一致；ADR-0014-PARSE-ARTIFACT-CACHE 五条决策 ↔ ParseArtifactCacheImpl 逐项对齐（键 `parse-cache/{fileSha256}/{optionsModelHash}.json`、白名单 pdf/video/audio 类扩展名、v1 版本门禁不符回退、load/store/purge 恒不抛出、purge 回源哈希→前缀清理 + FileServiceImpl :615-616 前置）；REQ-SC-D01 键构成（八字段规范化+llmModel+有效解析方法）与 deriveKey 一致
- 本轮批门（check --changed）：193 error 全部落在遗留坏档（FMT001/坏 summaryHash 旧档），本轮改动（feature-map #24 + tdd S2.6）在链文档面零新增 error

## 8. 缺陷清单

### record-01 · P2 · 记录偏差（implement 期）
- claim type: explicit-violation（feature-map #24 implement 记录「304/304（既有 258）」与实测不符）
- repro: 本轮 `mvn test` → Tests run: **303**；@Test 静态计数 303（45 文件），既有 257 + 新增 46
- evidence: `.idd/verify/2026-11-28-scan-chunking/evidence/`（mvn 输出 + node 计数脚本输出）
- route: 无需 /idd-diagnose（测试面零回归，纯计数口径误差）——已在 feature-map #24 verify 记录与本档修正
- 注：handoff 挂账「全仓 263 债」与本轮 strict+baseline 179 项差值 = FMT006×85 已随 11-28 基线重建吸收 + 本链 tdd DOC001 新增

### record-02 · P2 · 文档矛盾（已处置）
- claim type: explicit-violation（tdd S2.6 Given/期望与 design joinSep 规则三方矛盾，implement 移交项）
- repro: 见 tdd 回改前样例「Hello wor」+「ld today.」期望「Hello world today.」——补空格规则下不可得
- evidence: LineJoiningTest :192-210（implement 裁定双样本）；本轮已按证据纪律回改 docs/tdd/scan-chunking.md S2.6 对齐 design（断词样本「Hello wor ld today.」补空格可观测 + 完整词样本「Hello world today.」+ 吞词修复「依赖版面感知 OCR，Out-of-scope」标注）
- route: 已闭环；`idd hash --doc tdd/...` 重签结构性空转（ambiguous doc——docs/tdd 不在 idd 注册宇宙，DOC001 债）；tdd 文件 sha256 056b43585c139805（implement 期 1394da35462164a9）

### env-01 · ENV · 测试环境
- JAVA_HOME 默认 JDK 8 与 pom java.version=17 不匹配 → surefire fork 加载 class 61 失败（fastrag-common，非 knowledge 产品缺陷）
- 处置：`JAVA_HOME=C:\Program Files\Java\jdk-17` 重跑通过；已记 `.idd/verify/facts.md`（dated）

## 9. 判定表

| # | Item | 判定 |
|---|---|---|
| 1 | 真实依赖就绪、无未授权 mock | ✅（mock 面仅 OcrService/MinIO/策略映射/存储捕获，tdd 纪律钉死；PDFBox 真实例） |
| 2 | 进程真实启动 | N/A（零端点链，无运行中系统；消费轨经测试装配面） |
| 3 | 鉴权链真实走通 | N/A（契约零新端点） |
| 4 | 写操作两腿验证 | ✅（写路径经 StorageService 捕获 + 缓存键捕获双面断言；无运行时写） |
| 5 | 矩阵无 unimplemented/fake-link/未验证缺口 | ✅（21 绿 + 3 HITL 登记域） |
| 6 | 双轨断言达标的 | ✅（消费轨 46+303 全绿） |
| 7 | 核心横切面过 | ✅（门禁三件套 + raw strict + 链一致性走查全过） |
| 8 | P0=0 且 P1=0 | ✅（P2×2 + ENV×1 挂账） |
| 9 | 运行期零产品代码改动 | ✅（git status 审计：本轮仅 docs 三处 + .idd 档案；实现文件 M 状态均为 implement 期产物） |
| 10 | 授权降级已列 | ✅（ENV-1 JDK；mock 边界为 tdd 纪律非降级） |

## 10. 清理记录

- 本运行未启动任何进程/容器/浏览器（纯文档+单测轨），无清理项
- `.idd/verify/2026-11-28-scan-chunking/`（env.md/matrix.md/evidence/）与 `facts.md` 按规程保留
- Rules checked：命名规范（合规——术语词条词命名）；§4 反模式/禁止（合规——零 DDL 无双处漂移、无 ES、无跨层查库、缓存故障走 warn 降级非错误码）；§5 错误处理（合规——降级 warn、判定失败放行）；§6 质量门（mvn test 全绿）
- Write-back Ledger：无 `e2e:`/`Verification:` 行翻转（全仓惯例：验收进度记 feature-map Chain status；本轮 #24 implement ✅ → verify ✅，无 spec 行级回写）

## 证据

- **evidence key（composite，自跑）**：`idd-verify@5.9.0#run:2026-11-28-scan-chunking#mvn-knowledge-jdk17:303/303-green(new-46)#check-strict-baseline{spec=0,modules=0,adr=0,tdd=DOC001x1}#budget-over:exit0#hash{8283ee7c2d11,c2f2012fc793,5529c9cc64f8}:0-change#raw-strict:819@133{chain=1-DOC001,COV-chain=0}#tdd-sha:056b43585c139805`
- raw 输出：`.idd/verify/2026-11-28-scan-chunking/evidence/{check-adr,check-raw-strict,check-changed}.json`

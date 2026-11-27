# 来源预览后端（source-preview）— 测试设计

> 契约接口：`PageAnchorEnricher.computePageAnchors`（IF-012：docx 转换借页/降级留空）与 pptx 幻灯片页码解析缝（modules/source-preview.md `## Contract` + `## Interface`）；锚定查询与预览签发零新面（API-018 既有语义消费，interfaces.md v1.3.0 页码标注），按端点排除规则不设端点用例，经 S5 现状断言与 S9 结构守护覆盖。
> **mock 边界（只落在真缝）**：Document Server 转换 HTTP 通道（IF-012 唯一真缝，S1 全族 mock——成功/失败/超时/不可达四分支；mock 端点为 `POST /converter` REST url 模式——2026-11-22 实测 ashx multipart 形态本部署无路由，实现随实测修正）；PDFBox 用真实例（真 PDF 小字节样本，S1 映射断言不 mock 解析）；MySQL 用真库（MyBatis-Plus，S4 管线装配）；MinIO/存储用既有测试模式。禁 mock 内部模块——页标记承接、chunking 通道、映射算法一律直用真实现。
> **本文件为测试设计，红绿循环未执行**（由 /idd-implement 按本设计执行；全仓 23 篇 tdd 同口径）。

## 1. 切片规划

| 切片 | 接口组 | AFK/HITL | 说明 |
|---|---|---|---|
| S0 产品裁决前置 | — | **无阻塞** | 快照 #1-15 全部锁定；高亮通道 spike 已实证（宿主 API 0 命中→插件下行）；docx 转换借页已 ADR-0013 裁决；无 HITL 项 |
| S1 docx 转换借页主链 | IF-012.computePageAnchors | AFK | **本特性最重的正确性断言**：转换四分支降级 + 映射正确性 + 保守性（不误映射）+ 幂等 + 开关零调用 |
| S2 pptx 幻灯片页码 | 解析缝（DocumentParserImpl pptx 分支） | AFK | 幻灯片序号=页码，走既有页标记承接通道；单页/多页/跨 slide 分片边界 |
| S3 页码回归族 | 既有行为逐字段回归 | AFK | PDF 页标记行为零漂移；md/txt 恒空；excel_row Sheet 序号占位不变（REQ-B04/B05 回归声明） |
| S4 管线装配端到端 | 摄入管线 × IF-012 | AFK | 新摄入 docx 分片落库页码（mock 转换+真库）；重新分片获得页码；存量不回填（无批量回填路径断言） |
| S5 锚定查询现状断言 | API-018 消费语义 | AFK | viewer 门槛 403 / 不存在跨库 500 通用文案（合并呈现依据）/ pageNumber 空值序列化形态——锁定前端依赖的三个响应事实 |
| S6 零面结构守护 | schema/端点/白名单扫描 | AFK | SkillDdlParityTest 式结构守护：零 DDL、零新端点、零新 permitAll、零新 forcesave 入口 |
| S7 HITL 人工确认 | 真实 Document Server | **HITL** | 真转换端到端、转换分页与 OO 预览渲染一致性抽样（超长表格文档重点）、真面板高亮/滚动体验 |

选择原则：全部经公共接口（IF-012 签名、解析产物、落库结果）观察，不测私有方法；期望值直接取自 spec REQ 与 interfaces.md v1.3.0 标注，无待裁项。

## 2. 测试用例（逐切片）

### S1 docx 转换借页主链（contract: IF-012；spec REQ-B02/B03；ADR-0013）

| 测试名 | Given | When | Then（断言） | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [转换] 多页 docx 且服务可用时 [按转换分页映射] | 3 页真 PDF 字节（OO 转换产物样本）+ 5 个分片文本（分属 1/2/3 页） | computePageAnchors | 返回映射的 pageNumber 各落正确页；pageRange=同值字符串 | B02 | 转换通道返回样本 PDF 字节 |
| [转换] HTTP ≥400 时 [空映射不抛] | mock 返回 500 | computePageAnchors | 返回空映射；无异常传播；调用方流程不中断 | B03 | 转换通道 |
| [转换] 读超时（>60s 预算）时 [空映射不抛] | mock 挂起超 read-timeout-ms | computePageAnchors | 同上；且耗时≈预算值即返回（不无限等） | B03 | 转换通道 |
| [转换] 连接拒绝时 [空映射不抛] | mock Connection refused | computePageAnchors | 同上 | B03 | 转换通道 |
| [开关] onlyoffice.convert.enabled=false 时 [零网络调用] | 开关关闭 | computePageAnchors | 直接空映射；mock 验证零 HTTP 交互 | 契约不变量 | 转换通道 |
| [开关] onlyoffice.enabled=false 时 [零网络调用] | 全局开关关闭 | computePageAnchors | 同上（总开关优先） | C02/契约不变量 | 转换通道 |
| [映射] 空文本条目时 [缺项] | chunkContents 含空串条目 | computePageAnchors | 该下标缺项；其余正常 | 契约 Pre | 无 |
| [映射] 表格分片（Markdown 序列化文本）时 [不误映射] | 表格分片文本（「│…」）落在真实第 2 页 | computePageAnchors | 要么缺项要么映射到第 2 页；**绝不映射到其他页**（保守性硬断言） | B02/快照#4 | 无（真 PDF） |
| [幂等] 同输入重复调用时 [同映射] | 同字节+同文本调两次 | computePageAnchors×2 | 两次结果 equals | 契约 Post | 转换通道 |
| [边界] 空列表时 [空映射] | chunkContents=[] | computePageAnchors | 空映射不抛 | 契约 Pre | 无 |

### S2 pptx 幻灯片页码（解析缝；spec REQ-B01）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [页码] 多页 pptx 解析时 [slide 序号落节点] | 3 slide 真 pptx 小样本 | 解析分支 | 各 DocNode.pageNumber=所属 slide（1-based）；chunking 承接后 ChunkData.pageNumber 同值、pageRange 同值 | B01 | 无 |
| [页码] 单页 pptx 时 [恒 1] | 1 slide 样本 | 同上 | 全部 pageNumber=1 | B01 | 无 |
| [页码] 跨 slide 分片时 [起始 slide] | 文本跨 slide 边界聚合的分片 | 同上 | pageNumber=起始 slide（PageAnchor 跨页语义同径） | B01 | 无 |

### S3 页码回归族（spec REQ-B04/B05）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [回归] PDF 分片页码时 [与既有行为逐字段一致] | 既有 PDF 样本（改动前后跑同断言） | 解析+分片 | pageNumber/pageRange 与基线快照完全一致（零漂移） | B04 | 无 |
| [回归] md/txt 分片时 [页码恒空] | md/txt 样本 | 同上 | pageNumber=null | B05 | 无 |
| [回归] excel_row 分片时 [Sheet 序号占位不变] | xlsx 按行切片样本 | 同上 | pageNumber=Sheet 序号（既有行为原样） | B05 | 无 |

### S4 管线装配端到端（spec REQ-B02/B03/B06；ADR-0013）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [装配] 新摄入 docx 且转换可用时 [分片页码落库] | mock 转换成功 + 真库 | 完整摄入管线 | kb_chunk.page_number/page_range 按 IF-012 映射落库 | B02 | 转换通道 |
| [装配] 转换失败时 [摄入成功页码空] | mock 转换 500 | 同上 | 摄入成功（分片/向量齐全）；page_number 全空 | B03 | 转换通道 |
| [装配] 重新分片时 [新分片获得页码] | 既有 docx 文件 | re-chunk（真库） | 新分片页码按当次转换结果落库（存量旧分片被替换） | B06 | 转换通道 |
| [装配] 存量回填探测时 [无批量回填路径] | 全仓结构 | 扫描/检索 | 不存在任何对存量文件批量重切页码的任务/端点/启动逻辑 | B06 | 无（结构断言） |

### S5 锚定查询现状断言（interfaces.md API-018 v1.3.0 消费语义；spec REQ-A01/A02/A03）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [锚定] viewer 角色读取时 [200+ChunkDto] | viewer 用户 + 合法 chunkId | API-018 | 200；ChunkDto 含 content/pageNumber/title；pageNumber 空值序列化为缺省（前端容忍口径） | A01 | 无（真库） |
| [锚定] 无 KB 角色时 [403] | 非成员用户 | API-018 | HTTP 403（前端失败卡片③的依据） | A03 | 无 |
| [锚定] 分片不存在/跨库时 [500 通用文案] | 不存在 id / 他库 id | API-018 | HTTP 200+code 500 通用文案（**现状锁定**——前端合并呈现依据；收敛候选不在本链实施） | A02 | 无 |
| [锚定] 文件已删的 chunkId 时 [同 500 通道] | 已删文件残留引用 | API-018 | 与上同通道（不可区分现状再次锁定） | A02 | 无 |

### S6 零面结构守护（spec REQ-B07/C01/C03；SkillDdlParityTest 式）

| 测试名 | Given | When | Then | 追溯 | 边界mock |
|---|---|---|---|---|---|
| [守护] 双处 DDL 时 [零变更] | init-scripts/schema.sql + SchemaInitializer | 结构扫描 | 两处均无 source-preview 相关新增（零 DDL 断言） | B07 | 无 |
| [守护] 控制器面时 [零新端点] | 全部 @RestController 映射 | 扫描 | 不存在 source-preview 新增 mapping（锚定/预览均复用既有） | C01/C04 | 无 |
| [守护] 安全白名单时 [零新 permitAll] | SecurityConfig | 扫描 | permitAll 面仅 onlyoffice-editing 既有 raw/callback 两项 | C01 | 无 |
| [守护] forcesave 面时 [零新入口] | OnlyOfficeController/Service | 扫描 | forcesave 触达面与改造前集合一致（无新调用方） | C03 | 无 |

### S7 HITL 人工确认（真实 Document Server；tdd 期不自动化）

| 确认项 | 方法 | 通过判据 |
|---|---|---|
| 真转换端到端 | 真实 docx 上传摄入（DS 活） | kb_chunk.page_number 非空且与 OO 预览分页一致 |
| 转换/渲染分页一致性抽样 | 3+ 份真实文档（含超长表格文档） | 转换 PDF 分页 = OO 预览分页（逐页抽查）；不一致即记录偏差并回到 ADR-0013 评估 |
| DS 停机降级体验 | 停 OO 容器后摄入 docx | 摄入成功、页码空、无告警风暴；恢复后「重新分片」补齐页码 |
| 真面板端到端 | 会话中心真实对话→预览 | 高亮/滚动/降级链/失败卡片体验符合 STATE-301~307（与前端 tdd S8 走查同批执行） |

## 3. 测试基建与守护

- 后端测试落位：fastrag-knowledge 模块测试树（IF-012/解析缝/管线装配），Spring Boot 集成测试用真库（chunk-management 既有模式）；转换通道 mock 为唯一外部 mock 面。
- 真样本资产：测试资源目录放 1 页/3 页 pptx、真 PDF 转换样本、含表格 docx（转换后 PDF 字节）——S1 映射断言的固定期望值随样本入库。
- 守护测试（S6）随本链落地即生效，防后续链无意引入新面。

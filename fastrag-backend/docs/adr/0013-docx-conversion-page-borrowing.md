---
name: Docx 转换借页（摄入管线借 OnlyOffice 分页填充分片页码）
summary: docx 分片页码经 Document Server 转换服务 docx→PDF 借分页填充，失败留空不阻塞摄入；pptx 用幻灯片序号；存量不回填。
type: adr
id: ADR-0013-DOCX-CONVERSION-PAGE-BORROWING
status: draft
updated: 2026-11-19
hash: "130a7052b4d0"
summaryHash: "130a7052b4d0"
---

## 背景 {#context}

来源预览链（SPEC-SOURCE-PREVIEW）需要分片页码作为参考段落锚定的页级定位依据。PDF 已有页感知管线（解析期页标记 → 分片 pageNumber）；pptx 有天然页（幻灯片序号）。**docx 是流式文档，解析期不存在页**——页只在渲染时产生（DocumentParserImpl docx 走 POI XWPF 流式解析，无页概念）。候选路径：
- **a) OO 转换借页**：经 OnlyOffice Document Server 转换服务把 docx 转 PDF，按转换结果分页把分片文本映射到页码。转换与 OO 预览同渲染引擎，分页一致性以预览为准（预览恰是页码的唯一消费场景）。
- **b) 不记页码**：docx 高亮纯靠文本搜索。真实失败面：表格类分片内容是 Markdown 序列化文本（「│…」），在原 docx 文本中搜不到——页级兜底恰好救这类。
- **c) POI 数显式分页符**：`w:br type="page"` 计数。低估真实分页——内容换流产生的渲染分页在 XML 中不可见，页码系统性偏小。

## 决策 {#decision}

采纳 **a + 硬性降级**。docx 摄入解析时经 Document Server 转换服务转 PDF 借分页，`PageAnchorEnricher`（IF-012）就地把分片文本映射到页码并填充既有 pageNumber/pageRange 字段。**转换失败/超时一律页码留空、解析与分片流程不中断**（REQ-B03 降级硬性——页码缺失永不阻塞摄入）。pptx 不走转换：解析分支直接以幻灯片序号填充（天然页，零新依赖）。仅对新摄入与重新分片生效，存量不批量回填；页码落既有字段、零 DDL（对应 spec 的存量口径与零 DDL 条目）。转换调用的超时预算与启停配置在契约期钉住。

## 后果 {#consequences}

- **运行时耦合（已裁决的对价）**：摄入管线 docx 路径新增对 OO 容器的运行时依赖。部署上 Document Server 已是本仓硬依赖（onlyoffice-editing 链），本决策新增的是解析路径的运行时耦合而非新部署件；DS 停机窗口内摄入的 docx 无页码（功能降级可接受，由「重新分片」补救）。
- **一致性非契约保证**：转换与预览同引擎，分页一致性以实现为准而非协议承诺——OO 升级或超大文档场景需抽样验证（tdd 期 HITL 项）。
- **性能**：转换是摄入主路径外的同步小调用（200MB 上限对齐全仓文件域），预算在契约期钉住；超时即降级，无重试风暴面。
- **实测修正（2026-11-22 部署验证）**：转换 API 形态为本部署实证——`POST /converter`（REST url 模式，DS 容器经 raw 免登录面回访原文）可用（endConvert=true + fileUrl 下载合法 PDF）；旧 `/converter/ConvertService.ashx` multipart 形态在本部署 nginx 无路由。转换 key 取 sourceUrl 的 SHA-256 派生值，同 URL 幂等命中 DS 转换缓存。
- **被否路径**：b（表格分片搜不到文本，页级兜底正是其补救，放弃即放弃表格来源的定位能力）；c（页码系统性偏小，比没有更糟——错页定位）。

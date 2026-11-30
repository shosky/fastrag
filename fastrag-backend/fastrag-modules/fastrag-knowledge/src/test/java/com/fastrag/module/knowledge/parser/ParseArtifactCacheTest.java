package com.fastrag.module.knowledge.parser;

import com.fastrag.infra.minio.MinioService;
import com.fastrag.module.knowledge.entity.KbParseStrategy;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * S4 缓存查询 + S5 缓存写入与失效（tdd/scan-chunking.md §2 S4/S5；REQ-SC-D01~D08）。
 *
 * <p>契约：IF-013 ParseArtifactCache（load/store/purge 三操作）。MinIO（唯一介质缝）与
 * KbParseStrategyMapper（llmModel/解析方法键派生输入）mock，ObjectMapper 真实例（真序列化）。</p>
 *
 * <p>断言面：命中字段级重建 / 未命中与损坏三态回退 / 键派生幂等与构成项矩阵（八字段+llmModel+
 * 解析方法+字节内容）/ 白名单外零 MinIO 往返 / best-effort 写入与零二进制载荷 / 写失败不抛（硬性）/
 * 内容替换自然换键 / 前缀清理与失败不阻断。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ParseArtifactCacheTest {

    @Mock
    private MinioService minioService;

    @Mock
    private KbParseStrategyMapper strategyMapper;

    private ParseArtifactCache cache;

    /** 基线输入：八字段齐全的 ParseOptions + 策略（llmModel + 显式解析方法） */
    private ParseOptions baselineOptions;
    private byte[] baselineBytes;

    @BeforeEach
    void setUp() {
        cache = new ParseArtifactCacheImpl(minioService, strategyMapper);
        baselineOptions = ParseOptions.builder()
                .ocrEngine("deepseek").asrEngine("funasr").language("zh").encoding("utf-8")
                .videoStrategy("keyframe_asr").keyframeInterval(10)
                .timeRanges(Map.of("a.mp4", new double[]{0.0, 3.2}))
                .fileName("a.mp4")
                .build();
        baselineBytes = "baseline-file-bytes".getBytes(StandardCharsets.UTF_8);
        KbParseStrategy strategy = new KbParseStrategy();
        strategy.setId("s1");
        strategy.setParseMethod("pdf");
        strategy.setLlmModel("deepseek-v4");
        when(strategyMapper.selectById(eq("s1"))).thenReturn(strategy);
    }

    /** 模板载荷以 "\"v\":1" 占位，运行时对齐当前载荷版本（升版不需逐个改字面量） */
    private static String atCurrentVersion(String template) {
        return template.replace("{\"v\":1,", "{\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION + ",");
    }

    /** mock download 每次调用返回全新流（载荷字节；try-with-resources 会耗尽流） */
    private void mockPayload(String json) {
        org.mockito.Mockito.doAnswer(inv -> new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)))
                .when(minioService).download(anyString());
    }

    /** 手写 pdf 载荷（节点投影：type/level/title/content/headers/rows/imageKey/pageNumber；版本经 atCurrentVersion 对齐） */
    private static final String PDF_PAYLOAD = atCurrentVersion("""
            {"v":1,"format":"pdf","parseResult":{
              "text":"# 标题\\n缓存正文内容。",
              "pages":12,
              "pageTitles":{"1":"标题","2":"标题"},
              "nodes":[
                {"type":"HEADING","level":1,"title":"标题","content":null,"headers":null,"rows":null,"imageKey":null,"pageNumber":1},
                {"type":"PARAGRAPH","level":null,"title":null,"content":"缓存正文内容。","headers":null,"rows":null,"imageKey":null,"pageNumber":1},
                {"type":"TABLE","level":null,"title":null,"content":null,"headers":["名称","数量"],"rows":[["苹果","3"]],"imageKey":null,"pageNumber":2,"pageEnd":5}
              ],
              "segments":null
            }}""");

    /** 修复前构建（PAYLOAD_VERSION=1 时代）存入的 pdf 载荷——节点含 E04 归一化前的 array 残渣形态 */
    private static final String PDF_V1_DIRTY_PAYLOAD = """
            {"v":1,"format":"pdf","parseResult":{
              "text":"（此件公开发布）附件1鲜活农产品品种目录begin{array}{|c|c|c|}hline text{类别}",
              "pages":16,
              "pageTitles":{"1":null,"2":null},
              "nodes":[
                {"type":"PARAGRAPH","level":null,"title":null,"content":"（此件公开发布）附件1鲜活农产品品种目录begin{array}{|c|c|c|}hline text{类别} & text{品种}","headers":null,"rows":null,"imageKey":null,"pageNumber":6}
              ],
              "segments":null
            }}""";

    private static final String VIDEO_PAYLOAD = atCurrentVersion("""
            {"v":1,"format":"video","parseResult":{
              "text":"转写全文",
              "pages":1,
              "segments":[
                {"text":"第一段","startTime":0.0,"endTime":3.2},
                {"text":"第二段","startTime":3.2,"endTime":7.5}
              ]
            }}""");

    // ==================== S4 缓存查询 ====================

    // ========== [缓存查询] 命中且产物完整时 [返回重建 ParseResult]（REQ-SC-D02） ==========

    @Test
    void 缓存查询_命中且产物完整时_返回重建ParseResult() {
        mockPayload(PDF_PAYLOAD);
        ParseResult r = cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        assertNotNull(r, "命中应返回重建 ParseResult");
        assertEquals("# 标题\n缓存正文内容。", r.getText());
        assertEquals(12, r.getPages());
        assertEquals(Map.of(1, "标题", 2, "标题"), r.getPageTitles());
        assertEquals(3, r.getNodes().size(), "节点投影字段级重建");
        DocNode heading = r.getNodes().get(0);
        assertEquals(DocNode.NodeType.HEADING, heading.getType());
        assertEquals(1, heading.getLevel());
        assertEquals("标题", heading.getTitle());
        assertEquals(1, heading.getPageNumber());
        DocNode paragraph = r.getNodes().get(1);
        assertEquals("缓存正文内容。", paragraph.getContent());
        DocNode table = r.getNodes().get(2);
        assertEquals(List.of("名称", "数量"), table.getHeaders());
        assertEquals(List.of(List.of("苹果", "3")), table.getRows());
        assertEquals(5, table.getPageEnd(), "跨页续表末页往返（REQ-CT-05）");
    }

    // ========== [缓存查询] 视频载荷时 [时间戳分段无损往返]（REQ-SC-D02/D03 数据前提） ==========

    @Test
    void 缓存查询_视频载荷时_时间戳分段无损往返() {
        mockPayload(VIDEO_PAYLOAD);
        ParseResult rv = cache.load(baselineBytes, baselineOptions, "s1", "video");
        assertNotNull(rv, "video 白名单格式命中");
        assertEquals(2, rv.getSegments().size());
        assertEquals("第一段", rv.getSegments().get(0).getText());
        assertEquals(0.0, rv.getSegments().get(0).getStartTime());
        assertEquals(3.2, rv.getSegments().get(0).getEndTime());
        assertEquals(7.5, rv.getSegments().get(1).getEndTime());

        ParseResult ra = cache.load(baselineBytes, baselineOptions, "s1", "audio");
        assertNotNull(ra, "audio 白名单格式命中");
        assertEquals(2, ra.getSegments().size());
        assertEquals("第二段", ra.getSegments().get(1).getText());
    }

    // ========== [缓存查询] 未命中时 [返回 null 回退]（REQ-SC-D02 旁路语义） ==========

    @Test
    void 缓存查询_未命中时_返回Null回退() {
        when(minioService.download(anyString())).thenThrow(new RuntimeException("文件下载失败（对象不存在）"));
        ParseResult r = cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        assertNull(r, "未命中返回 null、不抛出（行为与无缓存完全一致）");
    }

    // ========== [缓存查询] 产物损坏时 [按未命中回退]（REQ-SC-D02 版本门禁） ==========

    @Test
    void 缓存查询_产物损坏时_按未命中回退() {
        // 三变体：非法 JSON / 版本不符（非当前版本） / parseResult 字段缺失
        mockPayload("this is not json {{{");
        assertNull(cache.load(baselineBytes, baselineOptions, "s1", "pdf"), "非法 JSON 按未命中");

        mockPayload(PDF_PAYLOAD.replace("\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION, "\"v\":9999"));
        assertNull(cache.load(baselineBytes, baselineOptions, "s1", "pdf"), "版本门禁不符按未命中（对齐 layout.json 先例）");

        mockPayload("{\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION + ",\"format\":\"pdf\"}");
        assertNull(cache.load(baselineBytes, baselineOptions, "s1", "pdf"), "parseResult 字段缺失按未命中");
    }

    // ========== [缓存查询] v1 载荷（修复前构建存入的产物）时 [不命中]（2026-11-29 诊断回归） ==========

    /**
     * 生产缺陷：PAYLOAD_VERSION 在解析行为变更（REQ-SC-E04 array 归一化 / B05 跨页合并）后未升，
     * 修复前构建写入的 v1 载荷仍被判定有效——同字节文件重传/重分片命中脏产物，修复对其不生效
     * （2026-11-29 21:26 实证：chunk_11 的 array 残渣与 19:37 旧构建产物逐字相同）。
     * 判别面：v=1 字面载荷（节点含修复前残渣形态）必须按未命中回退，触发完整重解析。
     */
    @Test
    void 缓存查询_v1载荷_修复前构建产物_不命中() {
        mockPayload(PDF_V1_DIRTY_PAYLOAD);
        ParseResult r = cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        assertNull(r, "v1 载荷为修复前构建产物，版本门禁应拒绝（不得复用 array 残渣）");
    }

    // ========== [缓存查询] 幂等同输入时 [同键]（契约不变量） ==========

    @Test
    void 缓存查询_幂等同输入时_同键() {
        mockPayload(PDF_PAYLOAD);
        cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(minioService, times(2)).download(keys.capture());
        assertEquals(keys.getAllValues().get(0), keys.getAllValues().get(1), "键派生确定性：同字节+同选项+同策略侧参数必得相同键");
        assertTrue(keys.getValue().matches("parse-cache/[0-9a-f]{64}/[0-9a-f]{64}\\.json"),
                "对象键模式 parse-cache/{fileSha256}/{optionsModelHash}.json: " + keys.getValue());
    }

    // ========== [缓存查询] 键构成项任一变化时 [不同键]（REQ-SC-D01/D07） ==========

    @Test
    void 缓存查询_键构成项任一变化时_不同键() {
        mockPayload(PDF_PAYLOAD);
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);

        cache.load(baselineBytes, baselineOptions, "s1", "pdf"); // 基线

        // ParseOptions 八字段逐字段各一变体（换 OCR/ASR 引擎、改语言/编码/视频策略/采样间隔/裁剪参数/文件名）
        cache.load(baselineBytes, opt().ocrEngine("paddle").build(), "s1", "pdf");
        cache.load(baselineBytes, opt().asrEngine("whisper").build(), "s1", "pdf");
        cache.load(baselineBytes, opt().language("en").build(), "s1", "pdf");
        cache.load(baselineBytes, opt().encoding("gbk").build(), "s1", "pdf");
        cache.load(baselineBytes, opt().videoStrategy("asr_only").build(), "s1", "pdf");
        cache.load(baselineBytes, opt().keyframeInterval(20).build(), "s1", "pdf");
        cache.load(baselineBytes, opt().timeRanges(Map.of("a.mp4", new double[]{1.0, 4.0})).build(), "s1", "pdf");
        cache.load(baselineBytes, opt().fileName("b.mp4").build(), "s1", "pdf");

        // llmModel 变体（换增强模型）
        KbParseStrategy otherModel = strategyWith("pdf", "qwen-max");
        when(strategyMapper.selectById(eq("s-model"))).thenReturn(otherModel);
        cache.load(baselineBytes, baselineOptions, "s-model", "pdf");

        // 解析方法变体（同参数异方法 → 产物不同，不得跨键命中；"default" 按设计规则与扩展名派发
        // 等价归一，不构成键变体，故用显式异方法 video）
        KbParseStrategy otherMethod = strategyWith("video", "deepseek-v4");
        when(strategyMapper.selectById(eq("s-method"))).thenReturn(otherMethod);
        cache.load(baselineBytes, baselineOptions, "s-method", "pdf");

        // 字节内容变体（内容替换 REQ-SC-D07）
        cache.load("replaced-bytes".getBytes(StandardCharsets.UTF_8), baselineOptions, "s1", "pdf");

        verify(minioService, times(12)).download(keys.capture());
        long distinct = keys.getAllValues().stream().distinct().count();
        assertEquals(12, distinct, "每个变体键与基线不同且互不相同（换引擎/换模型/改裁剪/内容替换/换方法各自失效）: "
                + keys.getAllValues());
    }

    private ParseOptions.ParseOptionsBuilder opt() {
        return ParseOptions.builder()
                .ocrEngine("deepseek").asrEngine("funasr").language("zh").encoding("utf-8")
                .videoStrategy("keyframe_asr").keyframeInterval(10)
                .timeRanges(Map.of("a.mp4", new double[]{0.0, 3.2}))
                .fileName("a.mp4");
    }

    private KbParseStrategy strategyWith(String method, String llmModel) {
        KbParseStrategy s = new KbParseStrategy();
        s.setParseMethod(method);
        s.setLlmModel(llmModel);
        return s;
    }

    // ========== [缓存查询] 白名单外格式时 [零 MinIO 往返]（REQ-SC-D06） ==========

    @Test
    void 缓存查询_白名单外格式时_零MinIO往返() {
        for (String ext : List.of("docx", "pptx", "md", "txt", "jpg")) {
            assertNull(cache.load(baselineBytes, baselineOptions, "s1", ext), ext + " 非白名单返回 null");
        }
        verifyNoInteractions(minioService);
    }

    // ==================== S5 缓存写入与失效 ====================

    private ParseResult samplePdfResult() {
        return ParseResult.builder()
                .text("# 标题\n缓存正文内容。")
                .pages(12)
                .pageTitles(Map.of(1, "标题", 2, "标题"))
                .nodes(List.of(
                        DocNode.builder().type(DocNode.NodeType.HEADING).level(1).title("标题").pageNumber(1).build(),
                        DocNode.builder().type(DocNode.NodeType.PARAGRAPH).content("缓存正文内容。").pageNumber(1).build()))
                .build();
    }

    // ========== [缓存写入] 解析成功时 [best-effort 上传内容寻址载荷]（REQ-SC-D04） ==========

    @Test
    void 缓存写入_解析成功时_bestEffort上传内容寻址载荷() throws Exception {
        cache.store(baselineBytes, baselineOptions, "s1", "pdf", samplePdfResult());
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(minioService).upload(keyCaptor.capture(), streamCaptor.capture(), eq("application/json"));
        String key = keyCaptor.getValue();
        assertTrue(key.matches("parse-cache/[0-9a-f]{64}/[0-9a-f]{64}\\.json"),
                "upload 至 parse-cache/{fileSha256}/{optionsModelHash}.json: " + key);

        String json = new String(streamCaptor.getValue().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION + ","), "载荷版本=当前版本");
        assertEquals(4, ParseArtifactCacheImpl.PAYLOAD_VERSION, "v4 = 审查后产物语义（REQ-CR-08）");
        assertEquals(4, ParseArtifactCacheImpl.PAYLOAD_VERSION, "v4 = 审查后产物语义（REQ-CR-08）");
        assertTrue(json.contains("\"text\""), "pdf 投影含 text");
        assertTrue(json.contains("\"pages\""), "pdf 投影含 pages");
        assertTrue(json.contains("\"pageTitles\""), "pdf 投影含 pageTitles");
        assertTrue(json.contains("\"nodes\""), "pdf 投影含 nodes");
        assertFalse(json.contains("\"segments\""), "pdf 载荷无 segments");
        assertFalse(json.contains("\"images\""), "载荷仅白名单字段");
    }

    // ========== [缓存写入] pdf 结果携带 images 字段时 [零二进制进载荷]（D06/实体注记） ==========

    @Test
    void 缓存写入_结果携带images字段时_零二进制进载荷() throws Exception {
        ParseResult withImages = ParseResult.builder()
                .text("正文")
                .pages(1)
                .images(List.of(ParseResult.ParseImage.builder()
                        .imageKey("docx_img_0.png")
                        .data(new byte[]{0x50, 0x4E, 0x47, 0x00, 0x01, 0x02})
                        .contentType("image/png")
                        .build()))
                .build();
        cache.store(baselineBytes, baselineOptions, "s1", "pdf", withImages);
        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(minioService).upload(anyString(), streamCaptor.capture(), eq("application/json"));
        String json = new String(streamCaptor.getValue().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(!json.contains("\"images\"") && !json.contains("\"data\""),
                "载荷 JSON 不含 images/data 二进制字段（零二进制核实）: " + json);
    }

    // ========== [缓存写入] 写失败时 [不抛出仅记账]（REQ-SC-D05 硬性） ==========

    @Test
    void 缓存写入_写失败时_不抛出仅记账() {
        when(minioService.upload(anyString(), any(), anyString()))
                .thenThrow(new RuntimeException("注入上传异常"));
        assertDoesNotThrow(() -> cache.store(baselineBytes, baselineOptions, "s1", "pdf", samplePdfResult()),
                "摄入不得因缓存写失败而失败/中断/置错误终态（单元前提）");
    }

    // ========== [缓存写入] 白名单外格式时 [no-op 零往返]（REQ-SC-D06） ==========

    @Test
    void 缓存写入_白名单外格式时_NoOp零往返() {
        for (String ext : List.of("docx", "pptx")) {
            cache.store(baselineBytes, baselineOptions, "s1", ext, samplePdfResult());
        }
        verifyNoInteractions(minioService);
    }

    // ========== [缓存写入/查询] 扫描页集合载荷时 [投影往返无损]（REQ-SC-F03 批次 5 增量） ==========

    @Test
    void 缓存写入_扫描页集合时_载荷投影ocrPageNumbers() throws Exception {
        ParseResult withOcrPages = ParseResult.builder()
                .text("# 标题\n缓存正文内容。")
                .pages(12)
                .ocrPageNumbers(java.util.Set.of(1, 3))
                .build();
        cache.store(baselineBytes, baselineOptions, "s1", "pdf", withOcrPages);
        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(minioService).upload(anyString(), streamCaptor.capture(), eq("application/json"));
        String json = new String(streamCaptor.getValue().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"ocrPageNumbers\""), "载荷投影含 ocrPageNumbers: " + json);
        assertTrue(json.contains("[1,3]") || json.contains("[3,1]"), "扫描页集合序列化: " + json);
    }

    @Test
    void 缓存查询_扫描页集合载荷时_往返重建() {
        // 增量字段：同版本载荷缺项 → 留空优雅降级（不标记）；带字段 → 字段级重建
        // （2026-11-29 诊断升 v2 后，v1 载荷一律被版本门禁拒绝——见 v1 脏载荷回归；本用例只测重建容错）
        mockPayload("{\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION + ",\"format\":\"pdf\",\"parseResult\":{"
                + "\"text\":\"正文\",\"pages\":3,\"ocrPageNumbers\":[1,3]}}");
        ParseResult r = cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        assertNotNull(r, "增量字段载荷命中");
        assertEquals(java.util.Set.of(1, 3), r.getOcrPageNumbers(), "扫描页集合往返重建");

        mockPayload("{\"v\":" + ParseArtifactCacheImpl.PAYLOAD_VERSION + ",\"format\":\"pdf\",\"parseResult\":{\"text\":\"正文\",\"pages\":3}}");
        ParseResult legacy = cache.load(baselineBytes, baselineOptions, "s1", "pdf");
        assertNotNull(legacy, "同版本载荷（无 ocrPageNumbers）仍命中——重建容错");
        assertNull(legacy.getOcrPageNumbers(), "缺项留空（重分片标记跳过，优雅降级）");
    }

    // ========== [缓存写入] 内容替换时 [自然指向新前缀]（REQ-SC-D07） ==========

    @Test
    void 缓存写入_内容替换时_自然指向新前缀() {
        cache.store(baselineBytes, baselineOptions, "s1", "pdf", samplePdfResult());
        cache.store("replaced-bytes".getBytes(StandardCharsets.UTF_8), baselineOptions, "s1", "pdf", samplePdfResult());
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(minioService, times(2)).upload(keyCaptor.capture(), any(), eq("application/json"));
        String sha1 = keyCaptor.getAllValues().get(0).split("/")[1];
        String sha2 = keyCaptor.getAllValues().get(1).split("/")[1];
        assertTrue(!sha1.equals(sha2), "两次 upload 键 fileSha256 段不同（无跨内容命中的错配，无需主动失效动作）");
    }

    // ========== [缓存清理] 永久删除时 [按内容前缀批量清理]（REQ-SC-D08） ==========

    @Test
    void 缓存清理_永久删除时_按内容前缀批量清理() {
        byte[] fileBytes = "original-file-bytes".getBytes(StandardCharsets.UTF_8);
        when(minioService.download(anyString()))
                .thenReturn(new ByteArrayInputStream(fileBytes));
        cache.purge("kb1/f1/original.pdf");
        String expectedPrefix = "parse-cache/" + sha256Hex(fileBytes) + "/";
        verify(minioService, times(1)).deleteByPrefix(eq(expectedPrefix));
    }

    // ========== [缓存清理] 回源或删除失败时 [不抛出不阻断]（REQ-SC-D08） ==========

    @Test
    void 缓存清理_回源或删除失败时_不抛出不阻断() {
        // 变体一：回源下载失败
        org.mockito.Mockito.doThrow(new RuntimeException("文件下载失败"))
                .when(minioService).download(anyString());
        assertDoesNotThrow(() -> cache.purge("kb1/f1/original.pdf"), "回源失败不阻断删除主流程");

        // 变体二：前缀删除异常（doReturn 重桩——thenThrow 桩上用 when() 会先触发异常）
        org.mockito.Mockito.doReturn(new ByteArrayInputStream("bytes".getBytes(StandardCharsets.UTF_8)))
                .when(minioService).download(anyString());
        org.mockito.Mockito.doThrow(new RuntimeException("注入删除异常"))
                .when(minioService).deleteByPrefix(anyString());
        assertDoesNotThrow(() -> cache.purge("kb1/f1/original.pdf"), "前缀删除异常不阻断删除主流程");
    }

    /** SHA-256 hex（与实现同算法，供 purge 前缀断言） */
    private static String sha256Hex(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

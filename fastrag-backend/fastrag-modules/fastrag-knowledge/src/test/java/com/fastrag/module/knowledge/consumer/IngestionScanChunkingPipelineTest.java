package com.fastrag.module.knowledge.consumer;

import com.fastrag.ai.ocr.OcrService;
import com.fastrag.infra.minio.MinioService;
import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkingService;
import com.fastrag.module.knowledge.chunking.ChunkReviewService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbFile;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocNode;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.DocumentParserImpl;
import com.fastrag.module.knowledge.parser.MarkdownSerializer;
import com.fastrag.module.knowledge.parser.MediaExtractor;
import com.fastrag.module.knowledge.parser.ParseArtifactCache;
import com.fastrag.module.knowledge.parser.ParseResult;
import com.fastrag.module.knowledge.service.MarkdownService;
import com.fastrag.module.knowledge.service.QaGenerationService;
import com.fastrag.module.knowledge.service.OnlyOfficeService;
import com.fastrag.module.knowledge.storage.StorageService;
import com.fastrag.module.platform.mapper.SysNotificationMapper;
import com.fastrag.module.publish.service.LogService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S6 管线装配与回归（tdd/scan-chunking.md §2 S6；REQ-SC-A01/A03/A04/D02~D05/D08）。
 *
 * <p>装配组合（IngestionDocxAnchorPipelineTest 既有装配惯例）：真解析（DocumentParserImpl）×
 * 真分片（ChunkingServiceImpl）× 真 MediaExtractor（PDF 图片提取，S1 底图规则共存）×
 * mock MinIO/OcrService/StorageService/ParseArtifactCache。落库观察面 = StorageService.storeChunks
 * 捕获（全仓零 @SpringBootTest，conventions.md §2；source-preview S4 同款 Deviations）。</p>
 *
 * <p>断言面：缓存命中跳解析（OCR 计数为零）/未命中解析并写缓存/读写故障旁路降级 completed/
 * 双重入库端到端消失/真实内容图 4.6 归并共存/重新分片命中免重跑/音频切片仍按时间戳从原文件切割。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IngestionScanChunkingPipelineTest {

    @Mock private MinioService minioService;
    @Mock private OcrService ocrService;
    @Mock private ChunkReviewService chunkReviewService;
    @Mock private StorageService storageService;
    @Mock private KbFileMapper fileMapper;
    @Mock private KbChunkMapper chunkMapper;
    @Mock private LogService logService;
    @Mock private SysNotificationMapper notificationMapper;
    @Mock private StrategyConfigResolver configResolver;
    @Mock private MarkdownService markdownService;
    @Mock private ParseArtifactCache parseArtifactCache;

    private KbFile file;

    @BeforeEach
    void setUp() {
        file = new KbFile();
        file.setId("f1");
        file.setKbId("kb1");
        file.setName("sample.pdf");
        file.setExtension("pdf");
        file.setStatus("pending");
        when(fileMapper.selectById(any())).thenReturn(file);
        // 消费方策略配置：默认 rule_fixed（有节点走结构感知分片）
        when(configResolver.resolve((String) any())).thenReturn(new ParseStrategyConfig());
        // LLM 边界审查直通
        when(chunkReviewService.reviewAndAdjust(any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3, List.class));
    }

    /** 构建消费者（真解析 × 真分片；MediaExtractor 与 ParseArtifactCache 按用例注入） */
    private IngestionConsumer buildConsumer(MediaExtractor media, ParseArtifactCache cache) {
        DocumentParser realParser = new DocumentParserImpl(
                null, null, null, null, ocrService, null, null, new MarkdownSerializer(), null);
        com.fastrag.module.knowledge.mapper.KbParseStrategyMapper strategyMapper =
                mock(com.fastrag.module.knowledge.mapper.KbParseStrategyMapper.class);
        com.fastrag.module.platform.service.ConfigManageService configService =
                mock(com.fastrag.module.platform.service.ConfigManageService.class);
        ChunkingService realChunker = new com.fastrag.module.knowledge.chunking.ChunkingServiceImpl(
                new StrategyConfigResolver(strategyMapper, configService), new MarkdownSerializer(), null, null);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<com.fastrag.infra.rabbitmq.MessagePublisher> publisherProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<OnlyOfficeService> onlyOfficeProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        return new IngestionConsumer(
                minioService,
                realParser,
                realChunker,
                chunkReviewService,
                storageService,
                fileMapper,
                chunkMapper,
                mock(KnowledgeBaseMapper.class),
                logService,
                notificationMapper,
                media,
                ocrService,
                configResolver,
                publisherProvider,
                markdownService,
                mock(QaGenerationService.class),
                onlyOfficeProvider,
                mock(com.fastrag.module.knowledge.parser.PageAnchorEnricher.class),
                cache, null, null);
    }

    private Map<String, Object> ingestionMessage() {
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");
        msg.put("kbId", "kb1");
        msg.put("objectKey", "kb1/f1/sample.pdf");
        msg.put("enableGraphBuild", false);
        return msg;
    }

    /** N 页空白 PDF（无文字层 → 触发整页 OCR 兜底；无内嵌图片 → 4.6 无操作） */
    private byte[] blankPagesPdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage(PDRectangle.A4));
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 含整页底图 + 可选真实内容图的单页扫描 PDF（真 MediaExtractor 走 S1 底图规则） */
    private byte[] scanPagePdf(byte[] basePng, byte[] contentPng) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDImageXObject xBase = PDImageXObject.createFromByteArray(doc, basePng, "base");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(xBase, 0, 0, PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight());
                if (contentPng != null) {
                    PDImageXObject xContent = PDImageXObject.createFromByteArray(doc, contentPng, "content");
                    float h = PDRectangle.A4.getHeight() * 0.5f;
                    cs.drawImage(xContent, 0, (PDRectangle.A4.getHeight() - h) / 2, PDRectangle.A4.getWidth(), h);
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 内容丰富噪声纹理 PNG（过既有过滤规则） */
    private byte[] noisePng(int w, int h, int seed) throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        Random rand = new Random(seed);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, rand.nextInt(0xFFFFFF));
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    /**
     * OCR 计数桩：解析期页面渲染 OCR（顺序调用，前 pageCount 次）返回页文本，
     * 4.6 图片 OCR（并行）返回图片文本——以调用序区分（解析先于图片提取，顺序确定）。
     */
    private AtomicInteger mockOcr(int pageCount, String pageText, String imageText) {
        AtomicInteger seq = new AtomicInteger();
        when(ocrService.recognize(any(byte[].class), anyString(), any())).thenAnswer(inv -> {
            int call = seq.getAndIncrement();
            return call < pageCount ? pageText : imageText;
        });
        return seq;
    }

    /** mock MinIO：文件对象键 → 文件字节；图片对象键（/images/）→ 图片字节 */
    private void mockMinioRouting(byte[] fileBytes, byte[] imageBytes) {
        when(minioService.download(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0, String.class);
            return new ByteArrayInputStream(key.contains("/images/") ? imageBytes : fileBytes);
        });
    }

    @SuppressWarnings("unchecked")
    private List<List<ChunkData>> captureStoreChunks(int expectedInvocations) {
        ArgumentCaptor<List<ChunkData>> captor =
                ArgumentCaptor.forClass((Class<List<ChunkData>>) (Class<?>) List.class);
        verify(storageService, times(expectedInvocations)).storeChunks(eq("kb1"), eq("f1"), captor.capture());
        return captor.getAllValues();
    }

    private ParseResult cachedPdfResult() {
        return ParseResult.builder()
                .text("缓存产物正文。")
                .pages(1)
                .nodes(List.of(DocNode.builder()
                        .type(DocNode.NodeType.PARAGRAPH)
                        .content("缓存产物正文。")
                        .pageNumber(1)
                        .build()))
                .build();
    }

    // ========== [装配] 缓存命中时 [跳过解析直入分片]（REQ-SC-D02） ==========

    @Test
    void 装配_缓存命中时_跳过解析直入分片() throws Exception {
        byte[] pdf = blankPagesPdf(1);
        mockMinioRouting(pdf, new byte[0]);
        AtomicInteger ocrCalls = mockOcr(1, "不应被调用。", "不应被调用。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf"))).thenReturn(cachedPdfResult());

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertEquals(0, ocrCalls.get(), "OCR 零调用（重成本子步骤零执行——跳过解析的计数证据）");
        List<List<ChunkData>> stored = captureStoreChunks(1);
        assertTrue(stored.get(0).stream().anyMatch(c -> c.getContent() != null && c.getContent().contains("缓存产物正文")),
                "分片内容 = 缓存产物直入分片: " + stored.get(0).stream().map(ChunkData::getContent).toList());
        assertEquals("completed", file.getStatus(), "file 置 completed");
    }

    // ========== [装配] 缓存未命中时 [正常解析并写缓存]（REQ-SC-D04） ==========

    @Test
    void 装配_缓存未命中时_正常解析并写缓存() throws Exception {
        byte[] pdf = blankPagesPdf(1);
        mockMinioRouting(pdf, new byte[0]);
        AtomicInteger ocrCalls = mockOcr(1, "解析产物正文。", "图片注释文本。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf"))).thenReturn(null);

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertTrue(ocrCalls.get() > 0, "解析真实执行（OCR 计数>0）");
        ArgumentCaptor<byte[]> bytesCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<ParseResult> resultCaptor = ArgumentCaptor.forClass(ParseResult.class);
        verify(parseArtifactCache, times(1)).store(bytesCaptor.capture(), any(), any(), eq("pdf"), resultCaptor.capture());
        assertTrue(java.util.Arrays.equals(pdf, bytesCaptor.getValue()), "store 以文件字节调用");
        assertNotNull(resultCaptor.getValue(), "store 以解析结果调用");
        List<List<ChunkData>> stored = captureStoreChunks(1);
        assertTrue(stored.get(0).stream().anyMatch(c -> c.getContent() != null && c.getContent().contains("解析产物正文")),
                "分片正常落库");
        assertEquals("completed", file.getStatus());
    }

    // ========== [装配] 缓存读故障时 [回退完整解析摄入完成]（REQ-SC-D02 旁路降级） ==========

    @Test
    void 装配_缓存读故障时_回退完整解析摄入完成() throws Exception {
        byte[] pdf = blankPagesPdf(1);
        mockMinioRouting(pdf, new byte[0]);
        AtomicInteger ocrCalls = mockOcr(1, "解析产物正文。", "图片注释文本。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf")))
                .thenThrow(new RuntimeException("注入缓存读故障"));

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertTrue(ocrCalls.get() > 0, "完整解析执行（旁路降级）");
        List<List<ChunkData>> stored = captureStoreChunks(1);
        assertFalse(stored.get(0).isEmpty(), "分片落库");
        assertEquals("completed", file.getStatus(), "旁路降级永不升级为摄入失败");
    }

    // ========== [装配] 缓存写失败时 [仅 warn 摄入 completed]（REQ-SC-D05 硬性） ==========

    @Test
    void 装配_缓存写失败时_仅Warn摄入Completed() throws Exception {
        byte[] pdf = blankPagesPdf(1);
        mockMinioRouting(pdf, new byte[0]);
        mockOcr(1, "解析产物正文。", "图片注释文本。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf"))).thenReturn(null);
        doThrow(new RuntimeException("注入缓存写故障")).when(parseArtifactCache)
                .store(any(byte[].class), any(), any(), eq("pdf"), any());

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        List<List<ChunkData>> stored = captureStoreChunks(1);
        assertFalse(stored.get(0).isEmpty(), "分片正常落库");
        assertEquals("completed", file.getStatus(), "摄入 completed 无错误终态（REQ-SC-D05 硬性）");
    }

    // ========== [装配] 纯扫描件底图时 [仅 OCR 文本分片无底图分片]（REQ-SC-A01 端到端） ==========

    @Test
    void 装配_纯扫描件底图时_仅OCR文本分片无底图分片() throws Exception {
        byte[] basePng = noisePng(600, 850, 21);
        byte[] pdf = scanPagePdf(basePng, null);
        mockMinioRouting(pdf, basePng);
        AtomicInteger ocrCalls = mockOcr(1, "扫描页识别文本。", "底图注释文本。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf"))).thenReturn(null);

        // 真 MediaExtractor：4.6 走 S1 底图规则（整页底图排除提取）
        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertEquals(1, ocrCalls.get(), "仅页面渲染 OCR 一次（底图被跳过，无图片 OCR）");
        List<List<ChunkData>> stored = captureStoreChunks(1);
        assertTrue(stored.get(0).stream().anyMatch(c -> c.getContent() != null && c.getContent().contains("扫描页识别文本")),
                "文本分片来自页 OCR");
        assertTrue(stored.get(0).stream().noneMatch(c -> "image".equals(c.getChunkType())),
                "无底图图片分片——双重入库端到端消失");
    }

    // ========== [装配] 真实内容图共存时 [图片归并 4.6/4.7 不变]（REQ-SC-A03） ==========

    @Test
    void 装配_真实内容图共存时_图片归并不变() throws Exception {
        byte[] basePng = noisePng(600, 850, 22);
        byte[] contentPng = noisePng(600, 425, 23);
        byte[] pdf = scanPagePdf(basePng, contentPng);
        mockMinioRouting(pdf, contentPng);
        AtomicInteger ocrCalls = mockOcr(1, "扫描页识别文本。", "图片注释文本。");
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf"))).thenReturn(null);

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertTrue(ocrCalls.get() >= 2, "页 OCR + 真实内容图 OCR（与底图跳过共存）");
        List<List<ChunkData>> stored = captureStoreChunks(1);
        List<ChunkData> imageChunks = new ArrayList<>(stored.get(0).stream()
                .filter(c -> "image".equals(c.getChunkType())).toList());
        assertEquals(1, imageChunks.size(), "真实内容图独立图片分片存在（整页底图被 S1 规则排除）");
        assertEquals(1, imageChunks.get(0).getPageNumber(), "按页归并位置正确（page 1）");
        assertTrue(stored.get(0).stream().anyMatch(c -> c.getContent() != null && c.getContent().contains("扫描页识别文本")),
                "页 OCR 文本分片共存");
    }

    // ========== [装配] 重新分片时 [命中缓存免重跑]（REQ-SC-D02/A04） ==========

    @Test
    void 装配_重新分片时_命中缓存免重跑() throws Exception {
        byte[] pdf = blankPagesPdf(1);
        mockMinioRouting(pdf, new byte[0]);
        AtomicInteger ocrCalls = mockOcr(1, "解析产物正文。", "图片注释文本。");
        // 第一次 load 未命中（现场解析 + 写缓存），第二次 load 命中（重分片受益）
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("pdf")))
                .thenReturn(null)
                .thenReturn(cachedPdfResult());

        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());
        int firstRunOcrCalls = ocrCalls.get();
        assertTrue(firstRunOcrCalls > 0, "首次摄入现场解析（OCR 计数>0）");
        captureStoreChunks(1);

        // 重新分片：重发同一摄入消息（reChunkFile 同径），状态复位
        file.setStatus("pending");
        buildConsumer(new MediaExtractor(), parseArtifactCache).handleIngestion(ingestionMessage());

        assertEquals(firstRunOcrCalls, ocrCalls.get(), "第二次 OCR 计数不增长（重分片命中缓存免重跑）");
        captureStoreChunks(2, "重新分片第二次落库");
    }

    @SuppressWarnings("unchecked")
    private void captureStoreChunks(int expectedInvocations, String message) {
        ArgumentCaptor<List<ChunkData>> captor =
                ArgumentCaptor.forClass((Class<List<ChunkData>>) (Class<?>) List.class);
        verify(storageService, times(expectedInvocations)).storeChunks(eq("kb1"), eq("f1"), captor.capture());
        assertFalse(captor.getValue().isEmpty(), message);
    }

    // ========== [装配] 音视频缓存命中时 [切片仍按时间戳从原文件切割]（REQ-SC-D03） ==========

    @Test
    void 装配_音视频缓存命中时_切片仍按时间戳从原文件切割() throws Exception {
        // 音频消息 + cache 命中返回带 segments 载荷 + mock MediaExtractor.splitAudio 捕获；
        // 4.5 音频切片步不因缓存命中跳过——splitAudio 收到原文件字节与缓存载荷 segments 时间戳
        file.setExtension("mp3");
        file.setName("sample.mp3");
        byte[] audioBytes = "fake-audio-bytes-for-splitting".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(minioService.download(eq("kb1/f1/sample.mp3")))
                .thenReturn(new ByteArrayInputStream(audioBytes));

        ParseResult cachedAudio = ParseResult.builder()
                .text("转写全文")
                .pages(1)
                .segments(List.of(
                        ParseResult.ChunkTimeSegment.builder().text("第一段。").startTime(0.0).endTime(3.2).build(),
                        ParseResult.ChunkTimeSegment.builder().text("第二段。").startTime(3.2).endTime(7.5).build()))
                .build();
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("mp3"))).thenReturn(cachedAudio);

        MediaExtractor mediaExtractor = mock(MediaExtractor.class);
        when(mediaExtractor.splitAudio(any(byte[].class), eq("mp3"), any()))
                .thenReturn(List.of(new byte[]{1, 2, 3}, new byte[]{4, 5, 6}));

        Map<String, Object> msg = ingestionMessage();
        msg.put("objectKey", "kb1/f1/sample.mp3");
        buildConsumer(mediaExtractor, parseArtifactCache).handleIngestion(msg);

        // splitAudio 收到原文件字节与缓存载荷 segments 时间戳（切片按时间戳从原文件切割，REQ-SC-D03）
        ArgumentCaptor<byte[]> audioCaptor = ArgumentCaptor.forClass(byte[].class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ParseResult.ChunkTimeSegment>> segCaptor =
                ArgumentCaptor.forClass((Class<List<ParseResult.ChunkTimeSegment>>) (Class<?>) List.class);
        verify(mediaExtractor, times(1)).splitAudio(audioCaptor.capture(), eq("mp3"), segCaptor.capture());
        assertTrue(java.util.Arrays.equals(audioBytes, audioCaptor.getValue()), "切片收到原文件字节");
        assertEquals(2, segCaptor.getValue().size(), "切片收到缓存载荷的时间戳分段");
        assertEquals(3.2, segCaptor.getValue().get(1).getStartTime());
        // 切片上传照旧执行（4.5 步不因缓存命中跳过）
        verify(minioService, atLeastOnce()).upload(eq("kb1/f1/segments/0.mp3"), any(), eq("audio/mp3"));
        assertEquals("completed", file.getStatus());
    }
}

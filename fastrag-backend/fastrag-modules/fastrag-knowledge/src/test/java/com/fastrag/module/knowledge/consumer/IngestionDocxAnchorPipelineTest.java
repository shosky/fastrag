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
import com.fastrag.module.knowledge.service.OnlyOfficeService;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.DocumentParserImpl;
import com.fastrag.module.knowledge.parser.MarkdownSerializer;
import com.fastrag.module.knowledge.parser.MediaExtractor;
import com.fastrag.module.knowledge.parser.PageAnchorEnricher;
import com.fastrag.module.knowledge.parser.PageAnchorEnricherImpl;
import com.fastrag.module.knowledge.service.MarkdownService;
import com.fastrag.module.knowledge.service.QaGenerationService;
import com.fastrag.module.knowledge.storage.StorageService;
import com.fastrag.module.platform.mapper.SysNotificationMapper;
import com.fastrag.module.publish.service.LogService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S4 管线装配端到端（tdd/source-preview.md §2 S4；kb-core REQ-B02/B03/B06；ADR-0013）。
 *
 * <p>装配组合：真解析（DocumentParserImpl）× 真分片（ChunkingServiceImpl）× 真 IF-012 富化
 * （PageAnchorEnricherImpl）× mock 转换 HTTP 通道（JDK HttpServer，IF-012 唯一真缝）× mock 落库
 * （StorageService 捕获）。观察面 = 落库结果（storeChunks 入参的 ChunkData.pageNumber/pageRange），
 * 与「真库集成」同一公共接口口径；本仓无 DB 测试基建（全仓零 @SpringBootTest，见 conventions.md §2），
 * 以存储边界捕获替代真库写入，报告中按 Deviations 记录。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IngestionDocxAnchorPipelineTest {

    private static final String PAGE_ONE_SENTENCE =
            ("Alpha paragraph appears on the first page of the sample document. ".repeat(14)).trim();
    private static final String PAGE_TWO_SENTENCE =
            ("Beta paragraph appears on the second page of the sample document. ".repeat(14)).trim();

    @Mock private KbFileMapper fileMapper;
    @Mock private OnlyOfficeService onlyOfficeService;
    @Mock private org.springframework.beans.factory.ObjectProvider<OnlyOfficeService> onlyOfficeServiceProvider;
    @Mock private KbChunkMapper chunkMapper;
    @Mock private ChunkReviewService chunkReviewService;
    @Mock private StorageService storageService;
    @Mock private LogService logService;
    @Mock private SysNotificationMapper notificationMapper;
    @Mock private StrategyConfigResolver consumerConfigResolver;

    private HttpServer server;
    private int port;
    private final AtomicInteger requestCount = new AtomicInteger();
    /** 转换响应模式：0=成功 fileUrl；1=HTTP 500 */
    private volatile int convertMode = 0;
    /** /sample.pdf 返回的 PDF 字节 */
    private volatile byte[] samplePdf = new byte[0];

    private IngestionConsumer consumer;
    private KbFile file;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        org.mockito.Mockito.when(onlyOfficeServiceProvider.getObject()).thenReturn(onlyOfficeService);
        org.mockito.Mockito.when(onlyOfficeService.buildRawFileUrl("kb1", "f1"))
                .thenReturn("http://127.0.0.1:" + port + "/source.docx");
        server.createContext("/converter", exchange -> {
            requestCount.incrementAndGet();
            byte[] body;
            int status;
            if (convertMode == 1) {
                body = "internal error".getBytes(StandardCharsets.UTF_8);
                status = 500;
            } else {
                body = ("{\"endConvert\":true,\"fileUrl\":\"http://127.0.0.1:" + port
                        + "/sample.pdf\",\"fileType\":\"pdf\",\"percent\":100}")
                        .getBytes(StandardCharsets.UTF_8);
                status = 200;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/sample.pdf", exchange -> {
            byte[] pdf = samplePdf;
            exchange.getResponseHeaders().set("Content-Type", "application/pdf");
            exchange.sendResponseHeaders(200, pdf.length == 0 ? -1 : pdf.length);
            if (pdf.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(pdf);
                }
            }
        });
        server.start();

        file = new KbFile();
        file.setId("f1");
        file.setKbId("kb1");
        file.setName("sample.docx");
        file.setExtension("docx");
        file.setStatus("pending");

        MinioService minioService = mock(MinioService.class);
        when(minioService.download(any())).thenAnswer(
                inv -> new ByteArrayInputStream(buildDocx()));
        when(fileMapper.selectById(any())).thenReturn(file);

        // 真解析 × 真分片（docx 路径只触达 MarkdownSerializer 与策略配置默认值）
        DocumentParser realParser = new DocumentParserImpl(
                null, null, null, null, null, null, null, new MarkdownSerializer(), null);
        com.fastrag.module.knowledge.mapper.KbParseStrategyMapper strategyMapper =
                mock(com.fastrag.module.knowledge.mapper.KbParseStrategyMapper.class);
        com.fastrag.module.platform.service.ConfigManageService configService =
                mock(com.fastrag.module.platform.service.ConfigManageService.class);
        ChunkingService realChunker = new com.fastrag.module.knowledge.chunking.ChunkingServiceImpl(
                new StrategyConfigResolver(strategyMapper, configService), new MarkdownSerializer(), null, null);

        // 真 IF-012 富化（仅转换 HTTP 通道 mock——本特性唯一真缝）
        PageAnchorEnricher realEnricher =
                new PageAnchorEnricherImpl(true, true, "http://127.0.0.1:" + port, 5000, 5000);

        // 消费方策略配置：默认 rule_fixed（有节点走结构感知分片）
        when(consumerConfigResolver.resolve((String) any())).thenReturn(new ParseStrategyConfig());
        // LLM 边界审查直通
        when(chunkReviewService.reviewAndAdjust(any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3, List.class));

        consumer = new IngestionConsumer(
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
                mock(MediaExtractor.class),
                mock(OcrService.class),
                consumerConfigResolver,
                mock(org.springframework.beans.factory.ObjectProvider.class),
                mock(MarkdownService.class),
                mock(QaGenerationService.class),
                onlyOfficeServiceProvider,
                realEnricher,
                mock(com.fastrag.module.knowledge.parser.ParseArtifactCache.class), null, null);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private Map<String, Object> ingestionMessage() {
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");
        msg.put("kbId", "kb1");
        msg.put("objectKey", "kb1/f1/sample.docx");
        msg.put("enableGraphBuild", false);
        return msg;
    }

    /** 双节 docx：加粗短标题（视觉推断 H2）+ 正文段落，两节各对应转换 PDF 的一页 */
    private byte[] buildDocx() throws IOException {
        try (XWPFDocument doc = new XWPFDocument()) {
            heading(doc, "Section One");
            paragraph(doc, PAGE_ONE_SENTENCE);
            heading(doc, "Section Two");
            paragraph(doc, PAGE_TWO_SENTENCE);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            return bos.toByteArray();
        }
    }

    /** 视觉推断标题路径（与 DocxHeadingInferenceTest 同法）：加粗 + 短文本 + 无句末标点 → H2 */
    private void heading(XWPFDocument doc, String text) {
        XWPFParagraph p = doc.createParagraph();
        XWPFRun r = p.createRun();
        r.setText(text);
        r.setBold(true);
    }

    private void paragraph(XWPFDocument doc, String text) {
        XWPFParagraph p = doc.createParagraph();
        p.createRun().setText(text);
    }

    private byte[] pdfOfPages(List<List<String>> pages) throws IOException {
        PDType1Font helvetica = new PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
        try (PDDocument doc = new PDDocument()) {
            for (List<String> lines : pages) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    int y = 720;
                    for (String line : lines) {
                        cs.beginText();
                        cs.setFont(helvetica, 11);
                        cs.newLineAtOffset(60, y);
                        cs.showText(line);
                        cs.endText();
                        y -= 24;
                    }
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    @SuppressWarnings("unchecked")
    private List<ChunkData> captureStoredChunks(int expectedInvocations) {
        ArgumentCaptor<List<ChunkData>> captor =
                ArgumentCaptor.forClass((Class<List<ChunkData>>) (Class<?>) List.class);
        verify(storageService, times(expectedInvocations)).storeChunks(eq("kb1"), eq("f1"), captor.capture());
        return captor.getValue();
    }

    // ========== [装配] 新摄入 docx 且转换可用时 [分片页码落库] ==========

    @Test
    void 装配_新摄入docx且转换可用时_分片页码落库() throws IOException {
        samplePdf = pdfOfPages(List.of(
                List.of("Section One", PAGE_ONE_SENTENCE),
                List.of("Section Two", PAGE_TWO_SENTENCE)));

        consumer.handleIngestion(ingestionMessage());

        List<ChunkData> stored = captureStoredChunks(1);
        assertEquals(2, stored.size(), "两节各成一片");
        assertEquals(1, stored.get(0).getPageNumber(), "IF-012 映射按转换分页落 chunk.pageNumber");
        assertEquals("1", stored.get(0).getPageRange());
        assertEquals(2, stored.get(1).getPageNumber());
        assertEquals("2", stored.get(1).getPageRange());
        // 摄入主流程完成（REQ-B03：富化绝不阻塞）
        assertEquals("completed", file.getStatus());
        assertEquals(100, file.getProgress());
    }

    // ========== [装配] 转换失败时 [摄入成功页码空] ==========

    @Test
    void 装配_转换失败时_摄入成功页码空() throws IOException {
        convertMode = 1; // 转换 HTTP 500

        consumer.handleIngestion(ingestionMessage());

        List<ChunkData> stored = captureStoredChunks(1);
        assertEquals(2, stored.size(), "分片/向量链路齐全（摄入成功）");
        for (ChunkData c : stored) {
            assertNull(c.getPageNumber(), "转换失败页码留空（REQ-B03）");
            assertNull(c.getPageRange());
        }
        assertEquals("completed", file.getStatus(), "摄入成功完成、无中断");
        assertEquals(100, file.getProgress());
    }

    // ========== [装配] 重新分片时 [新分片获得页码（按当次转换结果）] ==========

    @Test
    void 装配_重新分片时_新分片按当次转换结果获得页码() throws IOException {
        // 第一次摄入：转换 PDF 两页（1/2 页各一节）
        samplePdf = pdfOfPages(List.of(
                List.of("Section One", PAGE_ONE_SENTENCE),
                List.of("Section Two", PAGE_TWO_SENTENCE)));
        consumer.handleIngestion(ingestionMessage());
        List<ChunkData> firstRun = captureStoredChunks(1);
        assertEquals(1, firstRun.get(0).getPageNumber());
        assertEquals(2, firstRun.get(1).getPageNumber());

        // 重新分片：重发同一摄入消息（reChunkFile 同径），当次转换产物变为单页 PDF
        // （全部内容收敛到该页）——页锚按「当次转换结果的分页」落库，即第 1 页（REQ-B06）
        file.setStatus("pending"); // 模拟重新分片触发时的状态复位
        samplePdf = pdfOfPages(List.of(List.of(
                "Section One", PAGE_ONE_SENTENCE, "Section Two", PAGE_TWO_SENTENCE)));
        consumer.handleIngestion(ingestionMessage());

        List<ChunkData> secondRun = captureStoredChunks(2);
        assertTrue(secondRun.size() >= 2, () -> "secondRun=" + secondRun.size());
        for (ChunkData c : secondRun) {
            assertEquals(1, c.getPageNumber(), "新分片页码按当次转换结果落库（REQ-B06）");
            assertEquals("1", c.getPageRange());
        }
    }
}

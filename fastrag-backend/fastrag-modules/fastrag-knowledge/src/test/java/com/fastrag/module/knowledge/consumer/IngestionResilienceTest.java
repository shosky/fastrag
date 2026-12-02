package com.fastrag.module.knowledge.consumer;

import com.fastrag.ai.ocr.OcrService;
import com.fastrag.common.enums.ActionType;
import com.fastrag.infra.minio.MinioService;
import com.fastrag.module.knowledge.chunking.ChunkingService;
import com.fastrag.module.knowledge.chunking.ChunkReviewService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbFile;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.DocumentParserImpl;
import com.fastrag.module.knowledge.parser.MarkdownSerializer;
import com.fastrag.module.knowledge.parser.MediaExtractor;
import com.fastrag.module.knowledge.parser.ParseArtifactCache;
import com.fastrag.module.knowledge.parser.PageAnchorEnricher;
import com.fastrag.module.knowledge.service.MarkdownService;
import com.fastrag.module.knowledge.service.OnlyOfficeService;
import com.fastrag.module.knowledge.service.QaGenerationService;
import com.fastrag.module.knowledge.storage.StorageService;
import com.fastrag.module.platform.entity.SysNotification;
import com.fastrag.module.platform.mapper.SysNotificationMapper;
import com.fastrag.module.publish.service.LogService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S3 僵尸止损（tdd/ingest-resilience.md §2 S3；REQ-IR-C01/C02/C03 + 降级纪律）。
 *
 * <p>装配组合（IngestionScanChunkingPipelineTest 既有装配惯例）：真解析（DocumentParserImpl）×
 * 真分片（ChunkingServiceImpl）× 真 MediaExtractor × mock KbFileMapper（deleted_at 分阶段脚本）/
 * OcrService（扫描页 OCR 计数——单页粒度止损证据）/StorageService（storeChunks 捕获，零写入断言）/
 * LogService/SysNotificationMapper（终态族验证，非失败族断言）。落库观察面 = StorageService.storeChunks
 * 捕获 + KbFile 状态捕获（全仓零 @SpringBootTest，conventions.md §2）。</p>
 *
 * <p>止损脚本口径：软删发生在解析中 = 第 1 页 OCR 后 deleted_at 置非空（第 2 页页循环检查命中，
 * OCR 计数 1 ≤ 单页止损上界）；软删发生在存储前 = LLM 审查直通桩（解析后的确定性检查点）置非空
 * （解析期谓词未命中，OCR 计数 3 正常走完）。止损检查自身故障降级按 conventions.md §3（warn 按未命中）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IngestionResilienceTest {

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
    @Mock private PageAnchorEnricher pageAnchorEnricher;
    @Mock private QaGenerationService qaGenerationService;
    @Mock private ObjectProvider<com.fastrag.infra.rabbitmq.MessagePublisher> publisherProvider;
    @Mock private ObjectProvider<OnlyOfficeService> onlyOfficeProvider;
    @Mock private OnlyOfficeService onlyOfficeService;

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
        // 消费方策略配置：默认 rule_fixed
        when(configResolver.resolve((String) any())).thenReturn(new ParseStrategyConfig());
        // LLM 边界审查直通
        when(chunkReviewService.reviewAndAdjust(any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3, List.class));
        // docx 页码富化（4.8）旁路：转换 URL 可取、富化空映射（本链不触达其行为）
        when(onlyOfficeProvider.getObject()).thenReturn(onlyOfficeService);
        when(onlyOfficeService.buildRawFileUrl(any(), any())).thenReturn("http://127.0.0.1:1/raw.docx");
        when(pageAnchorEnricher.computePageAnchors(any(), any())).thenReturn(Map.of());
        // 解析产物缓存恒未命中（止损走真解析链路观察）
        when(parseArtifactCache.load(any(byte[].class), any(), any(), anyString())).thenReturn(null);
    }

    /** 构建消费者（真解析 × 真分片，IngestionScanChunkingPipelineTest 同款装配） */
    private IngestionConsumer buildConsumer() {
        DocumentParser realParser = new DocumentParserImpl(
                null, null, null, null, ocrService, new MediaExtractor(), null, new MarkdownSerializer(), null);
        com.fastrag.module.knowledge.mapper.KbParseStrategyMapper strategyMapper =
                mock(com.fastrag.module.knowledge.mapper.KbParseStrategyMapper.class);
        com.fastrag.module.platform.service.ConfigManageService configService =
                mock(com.fastrag.module.platform.service.ConfigManageService.class);
        ChunkingService realChunker = new com.fastrag.module.knowledge.chunking.ChunkingServiceImpl(
                new StrategyConfigResolver(strategyMapper, configService), new MarkdownSerializer(), null, null);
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
                new MediaExtractor(),
                ocrService,
                configResolver,
                publisherProvider,
                markdownService,
                qaGenerationService,
                onlyOfficeProvider,
                pageAnchorEnricher,
                parseArtifactCache, null, null);
    }

    private Map<String, Object> ingestionMessage() {
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");
        msg.put("kbId", "kb1");
        msg.put("objectKey", "kb1/f1/sample.pdf");
        msg.put("enableGraphBuild", false);
        return msg;
    }

    /** N 页空白 PDF（无文字层 → 每页触发 OCR 兜底——单页粒度止损的计数证据所在） */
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

    /** 单段 docx（无页循环格式——C02 存储前兜底覆盖面） */
    private byte[] simpleDocx() throws IOException {
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph p = doc.createParagraph();
            XWPFRun r = p.createRun();
            r.setText("普通 docx 正文段落，用于 C02 存储前止损覆盖用例。");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            return bos.toByteArray();
        }
    }

    /** OCR 计数桩（解析期页面渲染 OCR，无内嵌图片 → 计数=已处理页数；逐页差异化文本——
     *  相同文本会被页眉脚频次法剥掉，导致零 chunk——既有管线测试全为单页 PDF 无此面） */
    private AtomicInteger mockOcr(String pageTextPrefix) {
        AtomicInteger seq = new AtomicInteger();
        when(ocrService.recognize(any(byte[].class), anyString(), any())).thenAnswer(inv ->
                pageTextPrefix + (seq.getAndIncrement() + 1) + "。");
        return seq;
    }

    private void mockMinioRouting(byte[] fileBytes) {
        when(minioService.download(anyString())).thenReturn(new ByteArrayInputStream(fileBytes));
    }

    /** 存储检查点软删脚本：LLM 审查直通桩（解析完成后的确定性检查点）置 deleted_at 非空 */
    private void armDeletedAtReviewCheckpoint() {
        when(chunkReviewService.reviewAndAdjust(any(), any(), any(), any())).thenAnswer(inv -> {
            file.setDeletedAt(LocalDateTime.now());
            return inv.getArgument(3, List.class);
        });
    }

    private void verifyZeroStorage() {
        verify(storageService, never()).storeChunks(any(), any(), any());
        verify(storageService, never()).storeChunks(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), any());
    }

    private void verifyNoFailureFamily() {
        verify(logService, never()).addLog(any(), any(), eq(ActionType.file_processing_failed),
                any(), any(), any(), any(), any());
        verify(notificationMapper, never()).insert(any(SysNotification.class));
    }

    // ========== [止损] 软删发生在解析中时 [页循环单页粒度中止]（REQ-IR-C01） ==========

    @Test
    void 止损_软删发生在解析中时_页循环单页粒度中止() throws Exception {
        byte[] pdf = blankPagesPdf(3);
        mockMinioRouting(pdf);
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");
        // 第 1 页 OCR 后软删 → 第 2 页页循环开始处谓词命中（第 2 页 OCR 起脚本生效）
        when(fileMapper.selectById(any())).thenAnswer(inv -> {
            if (ocrCalls.get() >= 1) {
                file.setDeletedAt(LocalDateTime.now());
            }
            return file;
        });

        buildConsumer().handleIngestion(ingestionMessage());

        assertEquals(1, ocrCalls.get(),
                "单页粒度止损：第 1 页 OCR 后第 2 页检查命中中止，后续页零 OCR（对照生产实证 ~19 页白烧的上界）");
        verifyZeroStorage();
        assertEquals("skipped", file.getStatus(), "「已删除-跳过」终态（非 failed）");
        assertEquals("file deleted, ingestion skipped", file.getStage());
        verifyNoFailureFamily();
    }

    // ========== [止损] 软删发生在解析中时 [零存储零后续]（REQ-IR-C01/C02） ==========

    @Test
    void 止损_软删发生在解析中时_零存储零后续() throws Exception {
        byte[] pdf = blankPagesPdf(3);
        mockMinioRouting(pdf);
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");
        when(fileMapper.selectById(any())).thenAnswer(inv -> {
            if (ocrCalls.get() >= 1) {
                file.setDeletedAt(LocalDateTime.now());
            }
            return file;
        });

        buildConsumer().handleIngestion(ingestionMessage());

        verifyZeroStorage();
        verifyNoFailureFamily();
        verify(qaGenerationService, never()).trigger(any(), any(), any());
        verify(publisherProvider, never()).getIfAvailable();
    }

    // ========== [止损] 软删发生在存储前时 [跳过存储零写入]（REQ-IR-C02） ==========

    @Test
    void 止损_软删发生在存储前时_跳过存储零写入() throws Exception {
        byte[] pdf = blankPagesPdf(3);
        mockMinioRouting(pdf);
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");
        armDeletedAtReviewCheckpoint();

        buildConsumer().handleIngestion(ingestionMessage());

        assertEquals(3, ocrCalls.get(), "解析期谓词未命中——全页解析照常执行（止损检查点在存储前）");
        verifyZeroStorage();
        assertEquals("skipped", file.getStatus(), "C02 命中同样「已删除-跳过」终态（非 failed）");
        assertEquals("file deleted, ingestion skipped", file.getStage());
        verifyNoFailureFamily();
    }

    // ========== [回归] 文件起跑前已软删时 [既有起跑检查不变]（REQ-IR-C01 既有兼容） ==========

    @Test
    void 回归_文件起跑前已软删时_既有起跑检查不变() throws Exception {
        file.setDeletedAt(LocalDateTime.now());
        mockMinioRouting(blankPagesPdf(3));
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");

        buildConsumer().handleIngestion(ingestionMessage());

        assertEquals(0, ocrCalls.get(), "解析零执行（起跑检查拦截新消息，与在途止损互不干扰）");
        assertEquals("pending", file.getStatus(), "状态零写入（消息跳过）");
        verifyZeroStorage();
        verifyNoFailureFamily();
    }

    // ========== [降级] 止损检查查询异常时 [按未命中继续摄取]（conventions §3 降级纪律） ==========

    @Test
    void 降级_止损检查查询异常时_按未命中继续摄取() throws Exception {
        byte[] pdf = blankPagesPdf(3);
        mockMinioRouting(pdf);
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");
        // 谓词窗口故障：第 2/3 页谓词内 selectById 抛异常（OCR 已启动未结束窗口），按未命中继续
        when(fileMapper.selectById(any())).thenAnswer(inv -> {
            if (ocrCalls.get() >= 1 && ocrCalls.get() < 3) {
                throw new RuntimeException("db jitter");
            }
            return file;
        });

        buildConsumer().handleIngestion(ingestionMessage());

        assertEquals(3, ocrCalls.get(), "止损检查故障按未命中——解析全页完成（检查永不成为摄取故障源）");
        verify(storageService, times(1)).storeChunks(eq("kb1"), eq("f1"), any());
        assertEquals("completed", file.getStatus(), "检查自身故障降级不阻断摄取主流程");
    }

    // ========== [止损] retryCount>0 且解析中止时 [不被重试环误捕]（C01/C03 catch 次序判别面） ==========

    @Test
    void 止损_retryCount大于0且解析中止时_不被重试环误捕() throws Exception {
        byte[] pdf = blankPagesPdf(3);
        mockMinioRouting(pdf);
        AtomicInteger ocrCalls = mockOcr("扫描页识别文本。");
        when(fileMapper.selectById(any())).thenAnswer(inv -> {
            if (ocrCalls.get() >= 1) {
                file.setDeletedAt(LocalDateTime.now());
            }
            return file;
        });
        Map<String, Object> msg = ingestionMessage();
        msg.put("processingConfig", "{\"retryCount\":3}");

        buildConsumer().handleIngestion(msg);

        assertEquals(1, ocrCalls.get(), "仅单次中止——无重试轮次（ParseAbortedException 先于重试环 catch(Exception)）");
        assertEquals("skipped", file.getStatus(), "重试环不误捕——skipped 非 failed");
        verifyZeroStorage();
    }

    // ========== [止损] 非 PDF 格式软删时 [C02 存储前兜底覆盖]（REQ-IR-C02） ==========

    @Test
    void 止损_非PDF格式软删时_C02存储前兜底覆盖() throws Exception {
        file.setExtension("docx");
        file.setName("sample.docx");
        when(minioService.download(anyString())).thenReturn(new ByteArrayInputStream(simpleDocx()));
        when(parseArtifactCache.load(any(byte[].class), any(), any(), eq("docx"))).thenReturn(null);
        armDeletedAtReviewCheckpoint();

        buildConsumer().handleIngestion(ingestionMessage());

        verifyZeroStorage();
        assertEquals("skipped", file.getStatus(),
                "docx 无页循环（谓词仅 parsePdf 贯穿）——C02 存储前检查为唯一止损面，覆盖生效");
        assertEquals("file deleted, ingestion skipped", file.getStage());
        verifyNoFailureFamily();
    }
}

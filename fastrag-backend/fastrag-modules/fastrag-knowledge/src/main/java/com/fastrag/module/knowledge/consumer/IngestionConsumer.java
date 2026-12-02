package com.fastrag.module.knowledge.consumer;

import com.fastrag.common.handler.IngestionHandler;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fastrag.ai.ocr.OcrService;
import com.fastrag.infra.minio.MinioService;
import com.fastrag.infra.rabbitmq.MessagePublisher;
import com.fastrag.common.enums.ActionType;
import com.fastrag.common.enums.LogCategory;
import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkReviewService;
import com.fastrag.module.knowledge.chunking.SanityReviewService;
import com.fastrag.module.knowledge.chunking.ChunkingService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbChunk;
import com.fastrag.module.knowledge.entity.KbFile;
import com.fastrag.module.knowledge.entity.KnowledgeBase;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.util.OcrNoiseFilter;
import com.fastrag.module.knowledge.model.FileProcessRequest;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.model.QaGenerationConfig;
import com.fastrag.module.knowledge.service.QaGenerationService;
import com.fastrag.module.knowledge.parser.BoundaryMergeJudge;
import com.fastrag.module.knowledge.parser.DocNode;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.ImageFilter;
import com.fastrag.module.knowledge.parser.MediaExtractor;
import com.fastrag.module.knowledge.parser.PageAnchor;
import com.fastrag.module.knowledge.parser.PageAnchorEnricher;
import com.fastrag.module.knowledge.parser.ParseAbortedException;
import com.fastrag.module.knowledge.parser.ParseArtifactCache;
import com.fastrag.module.knowledge.parser.ParseOptions;
import com.fastrag.module.knowledge.service.OnlyOfficeService;
import com.fastrag.module.knowledge.parser.ParseResult;
import com.fastrag.module.knowledge.storage.StorageService;
import com.fastrag.module.knowledge.service.MarkdownService;
import com.fastrag.module.publish.service.LogService;
import com.fastrag.module.platform.entity.SysNotification;
import com.fastrag.module.platform.mapper.SysNotificationMapper;
import cn.hutool.json.JSONUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 文档摄入消费者（RabbitMQ Consumer），负责文件上传后的完整处理流水线。
 *
 * <p>核心职责：
 * <ul>
 *   <li>监听 RabbitMQ 队列 {@code fastrag.ingestion.queue}，消费文档摄入消息</li>
 *   <li>实现文档处理完整流水线：下载 → 解析 → 分块 → 图片OCR → 存储 → 通知 → 触发图谱构建</li>
 *   <li>支持幂等性检查：文件已删除或已完成时跳过重复消息</li>
 * </ul>
 *
 * <p>消息格式（Map）：
 * <ul>
 *   <li>{@code fileId} — 文件 ID（必填）</li>
 *   <li>{@code kbId} — 知识库 ID（必填）</li>
 *   <li>{@code objectKey} — MinIO 对象存储路径（必填）</li>
 *   <li>{@code strategyId} — 解析策略 ID（可选）</li>
 *   <li>{@code operator} — 操作人（可选，默认 "system"）</li>
 *   <li>{@code enableGraphBuild} — 是否自动触发图谱构建（可选，默认 true）</li>
 * </ul>
 *
 * <p>关键处理流程：
 * <ul>
 *   <li>1. 幂等性检查（文件是否存在、是否已完成）</li>
 *   <li>2. 从 MinIO 下载文件字节</li>
 *   <li>3. 通过 {@link DocumentParser} 解析文档（PDF/DOCX/PPT/Excel/音频等）</li>
 *   <li>4. 通过 {@link ChunkingService} 进行文本分块（优先结构感知分片 structuralChunk，
 *       其次时间戳分段 chunkBySegments，最后规则分块 chunk）</li>
 *   <li>5. 音频文件：按 ASR 时间戳切割音频段并上传到 MinIO</li>
 *   <li>6. PDF 图片提取：PDFBox 提取图片 → 上传 MinIO → 并行 OCR（Semaphore 限流 5 并发）
 *       → 按页归并到文本 chunk 流（保持文档顺序）</li>
 *   <li>7. DOCX/PPT 图片：上传 MinIO → 并行 OCR → 按页/文档顺序归并</li>
 *   <li>8. 通过 {@link StorageService} 存储切片（含 Embedding + MySQL + Milvus）</li>
 *   <li>9. 发送系统通知和记录操作日志</li>
 *   <li>10. 可选触发图谱构建消息</li>
 * </ul>
 *
 * <p>与其他模块的交互：
 * <ul>
 *   <li>infra 模块（{@link MinioService}）— 文件下载/上传</li>
 *   <li>knowledge 模块（{@link DocumentParser}、{@link ChunkingService}、{@link StorageService}）— 解析、分块、存储</li>
 *   <li>ai 模块（{@link OcrService}）— 图片文字识别</li>
 *   <li>publish 模块（{@link LogService}）— 操作日志记录</li>
 *   <li>platform 模块（{@link SysNotificationMapper}）— 系统通知</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IngestionConsumer implements IngestionHandler {

    private final MinioService minioService;
    private final DocumentParser documentParser;
    private final ChunkingService chunkingService;
    private final ChunkReviewService chunkReviewService;
    private final StorageService storageService;
    private final KbFileMapper fileMapper;
    private final KbChunkMapper chunkMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final LogService logService;
    private final SysNotificationMapper notificationMapper;
    private final MediaExtractor mediaExtractor;
    private final OcrService ocrService;
    private final StrategyConfigResolver configResolver;
    private final ObjectProvider<MessagePublisher> messagePublisherProvider;
    private final MarkdownService markdownService;
    private final QaGenerationService qaGenerationService;
    /** 惰性解析（ObjectProvider 打断 messagePublisher→consumer→onlyOffice→fileService 环，同 MessageProvider 惯例） */
    private final ObjectProvider<OnlyOfficeService> onlyOfficeServiceProvider;
    private final PageAnchorEnricher pageAnchorEnricher;
    /** 解析产物缓存（IF-013，scan-chunking；MinIO 内容寻址旁路，故障降级为无缓存路径） */
    private final ParseArtifactCache parseArtifactCache;
    /** LLM 合理性审查（llm-review REQ-CR-01~08，3.5 步）：解析产物级 sanity 审查，失败保留原样；null=缺席（部分测试注入） */
    private final SanityReviewService sanityReviewService;
    /** 灰区续表 LLM 边界裁决（scan-chunking REQ-SC-G04，2026-12-02 增补；按双层开关织入 ParseOptions） */
    private final BoundaryMergeJudge boundaryMergeJudge;


    private static final Set<String> AUDIO_EXTENSIONS = Set.of("mp3", "wav", "m4a", "aac", "ogg", "flac", "wma");
    private static final String NL = "\n";

    @Override
    @RabbitListener(queues = "fastrag.ingestion.queue")
    public void handleIngestion(Map<String, Object> message) {
        String fileId = (String) message.get("fileId");
        String kbId = (String) message.get("kbId");
        String objectKey = (String) message.get("objectKey");
        String strategyId = (String) message.get("strategyId");
        String operator = (String) message.getOrDefault("operator", "system");

        long tStart = System.currentTimeMillis();
        log.info("Start processing file: {}, kbId: {}", fileId, kbId);

        // === 幂等性检查：文件是否已被删除或已完成 ===
        KbFile existingFile = fileMapper.selectById(fileId);
        if (existingFile == null) {
            log.warn("File {} not found (deleted before processing), skipping message", fileId);
            return;  // 消息已 ack，不回队，避免死循环
        }
        if (existingFile.getDeletedAt() != null) {
            log.warn("File {} is soft-deleted (deleted_at={}), skipping message", fileId, existingFile.getDeletedAt());
            return;
        }
        if ("completed".equals(existingFile.getStatus())) {
            log.info("File {} already processed (status=completed), skipping duplicate message", fileId);
            return;
        }
        // ================================

        // 记录处理开始日志
        try {
            logService.addLog(kbId, LogCategory.operation, ActionType.file_processing_started,
                    getFileName(fileId), "开始处理文件", operator, "success", null);
        } catch (Exception e) {
            log.warn("Failed to record processing start log for file: {}", fileId);
        }

        // 解析上传向导的处理配置（引擎/语言/编码/视频策略/时间裁剪）与失败重试次数
        ParseOptions unwiredOptions = buildParseOptions(message, existingFile != null ? existingFile.getName() : null);
        // 灰区续表 LLM 边界裁决接线（scan-chunking REQ-SC-G04）：双层开关开启时织入 advisor；
        // buildParseOptions 返回 null 时以空 options 承载（canonicalOptions 显式八字段，与 null 同键，
        // ParseArtifactCacheTest 键矩阵钉住）。judge 自身消解模型回退链，LLM 失败解析器侧保守不并。
        // boundaryMergeJudge == null：测试注入 null = 裁决缺席（同 sanityReviewService 惯例）；生产必注入。
        final ParseOptions options = boundaryMergeJudge == null
                ? unwiredOptions
                : boundaryMergeJudge.wire(unwiredOptions, strategyId, kbId);
        int retryCount = parseRetryCount(message);
        if (retryCount > 0) {
            log.info("File {} will be retried up to {} times on failure", fileId, retryCount);
        }

        for (int attempt = 0; attempt <= retryCount; attempt++) {
        try {
            // 1. 更新状态为 processing
            updateStatus(fileId, "processing", 10, "downloading");

            // 2. 从本地存储下载文件并缓存字节
            InputStream fileStream = minioService.download(objectKey);
            byte[] fileBytes = fileStream.readAllBytes();
            fileStream.close();
            String extension = getFileExtension(fileId);
            log.info("[TIMING] download complete: {} ms, file={}, size={}",
                    System.currentTimeMillis() - tStart, fileId, fileBytes.length);

            // 3. 解析文档（QA 和 chunk 模式都需要）
            //    解析产物缓存（scan-chunking IF-013，REQ-SC-D02/D04）：白名单格式（pdf/video/audio）
            //    按内容寻址键查询——命中跳过解析及其重成本子步骤（扫描页逐页 OCR/关键帧 OCR+ASR/
            //    音频 ASR）直入分片；未命中解析后 best-effort 写缓存（REQ-SC-D04）。
            //    load/store 契约恒不抛出，此处 try/catch 为旁路降级的双重防御（REQ-SC-D05 硬性：
            //    任何缓存故障仅 warn 记账，摄入不得失败、中断或置错误终态）。
            long t1 = System.currentTimeMillis();
            updateStatus(fileId, "processing", 30, "parsing");
            ParseResult parseResult = null;
            try {
                parseResult = parseArtifactCache.load(fileBytes, options, strategyId, extension);
            } catch (Exception e) {
                log.warn("[ParseCache] load failed (non-blocking), fallback to full parse: {}", e.getMessage());
            }
            if (parseResult != null) {
                log.info("[ParseCache] HIT for file={} (extension={}), skip parse (OCR/ASR not re-run), "
                                + "segments={}, chars={}", fileId, extension,
                        parseResult.getSegments() != null ? parseResult.getSegments().size() : 0,
                        parseResult.getText() != null ? parseResult.getText().length() : 0);
            } else {
                // 僵尸止损第一阶段（ingest-resilience REQ-IR-C01）：软删谓词贯穿解析页循环
                // （parsePdf 单页粒度检查——每页一次 PK 查询成本上界），命中抛 ParseAbortedException。
                // catch 次序注意：ParseAbortedException 必须先于重试环 catch(Exception) 匹配，
                // 故在 parse 调用点就地捕获——「已删除-跳过」终态收尾并直接 return（不重试）。
                try {
                    parseResult = documentParser.parse(
                            new ByteArrayInputStream(fileBytes), extension, strategyId, options,
                            () -> isFileDeleted(fileId));
                } catch (ParseAbortedException pae) {
                    log.info("File {} soft-deleted during parse, ingestion skipped (stop-loss): {}",
                            fileId, pae.getMessage());
                    markSkipped(fileId);
                    return;
                }
                try {
                    parseArtifactCache.store(fileBytes, options, strategyId, extension, parseResult);
                } catch (Exception e) {
                    log.warn("[ParseCache] store failed (non-blocking): {}", e.getMessage());
                }
                log.info("[TIMING] parse complete: {} ms, segments={}, chars={}",
                        System.currentTimeMillis() - t1,
                        parseResult.getSegments() != null ? parseResult.getSegments().size() : 0,
                        parseResult.getText() != null ? parseResult.getText().length() : 0);
            }

            // 判断是否为音频文件
            boolean isAudio = extension != null && AUDIO_EXTENSIONS.contains(extension.toLowerCase());

            List<ChunkData> chunks = new ArrayList<>();

            // 文本切片 — 按解析策略的 advanced.chunk.strategy 分发分片器
            long t2 = System.currentTimeMillis();
            // 3.5 LLM 合理性审查（llm-review REQ-CR-01~08）：解析产物级 sanity 审查，
            // 在缓存 store 与切片之前；开关关闭/模型不可用/LLM 失败一律保留原节点（REQ-CR-07）。
            if (sanityReviewService != null) { // 测试注入 null = 审查缺席；生产必注入
                parseResult.setNodes(sanityReviewService.reviewNodes(kbId, fileId, parseResult.getNodes()));
            }
            // 注：仅改 nodes，不同步 text——hasNodes 时结构分片只消费 nodes（text 为 rule_recursive/
            // semantic 路径输入，其无节点结构，3.5 步预筛对纯文本同样生效，无一致性风险）
            updateStatus(fileId, "processing", 60, "chunking");
            boolean hasNodes = parseResult.getNodes() != null && !parseResult.getNodes().isEmpty();
            boolean hasSegments = parseResult.getSegments() != null && !parseResult.getSegments().isEmpty();
            ParseStrategyConfig config = configResolver.resolve(strategyId);
            String strategy = config.getChunk().getStrategy(); // 默认 rule_fixed（向后兼容）
            log.info("File {} chunk strategy resolved: strategy={}, chunkLength={}, hasNodes={}, hasSegments={}",
                    fileId, strategy, config.getChunk().getChunkLength(), hasNodes, hasSegments);

            // 打印文档 Markdown 结构（标题大纲）：结构感知切分的依据，切分结果异常时对照此处定位
            if (hasNodes) {
                StringBuilder outline = new StringBuilder();
                int headingCount = 0;
                for (DocNode node : parseResult.getNodes()) {
                    if (node.getType() != DocNode.NodeType.HEADING) continue;
                    if (headingCount >= 300) {
                        outline.append("…（标题超过 300 个，截断）" + NL);
                        break;
                    }
                    int level = node.getLevel() == null ? 1 : Math.max(1, Math.min(6, node.getLevel()));
                    outline.append("#".repeat(level)).append(' ').append(node.getTitle()).append(NL);
                    headingCount++;
                }
                if (headingCount > 0) {
                    log.info("[MarkdownStructure] 文件 {} 标题结构（{} 个标题）：{}{}",
                            fileId, headingCount, NL, outline);
                } else {
                    log.warn("[MarkdownStructure] 文件 {} 未识别到任何标题（未用标题样式且不满足视觉推断条件），"
                            + "结构感知切分将退化为按长度盲切", fileId);
                }
            } else {
                log.info("[MarkdownStructure] 文件 {} 解析无节点结构（纯文本/时间分段路径）", fileId);
            }
            // 父分片聚合参数（仅 parent_child 策略 + 有 DocNode 结构时启用）
            int childChunkLength = -1;
            int maxParentLength = -1;
            String parentAggLevel = null;

            if (hasSegments) {
                // 音视频 ASR：固定按时间戳分段（分片策略不适用于时间分段）
                chunks = chunkingService.chunkBySegments(parseResult.getSegments(), strategyId);
                log.info("File {} chunked into {} time-based pieces", fileId, chunks.size());
            } else if ("parent_child".equals(strategy) && hasNodes) {
                // 父子切片：结构感知分片生成子分片，存储层按标题聚合父分片
                chunks = chunkingService.structuralChunk(parseResult.getNodes(), strategyId);
                childChunkLength = config.getChunk().getChunkLength();
                maxParentLength = config.getChunk().getParentMaxChunkLength();
                parentAggLevel = config.getChunk().getParentAggLevel();
                log.info("File {} chunked into {} child chunks (parent: max={}, aggLevel={})",
                        fileId, chunks.size(), maxParentLength, parentAggLevel);
            } else if ("rule_recursive".equals(strategy)) {
                // 递归字符切分：按分隔符优先级逐级降级
                chunks = chunkingService.recursiveChunk(parseResult.getText(), strategyId);
                log.info("File {} recursively chunked into {} pieces", fileId, chunks.size());
            } else if ("semantic".equals(strategy)) {
                // 语义切片：相邻句子向量相似度断点（模型 = 策略级配置，空则用 KB 级）
                String kbEmbeddingModel = null;
                try {
                    KnowledgeBase kb = kbMapper.selectById(kbId);
                    kbEmbeddingModel = kb != null ? kb.getEmbeddingModel() : null;
                } catch (Exception e) {
                    log.warn("Failed to load KB embedding model, semantic chunking will use strategy config: {}", e.getMessage());
                }
                chunks = chunkingService.semanticChunk(parseResult.getText(), strategyId, kbEmbeddingModel);
                log.info("File {} semantically chunked into {} pieces", fileId, chunks.size());
            } else if ("structure_aware".equals(strategy) && hasNodes) {
                // 结构感知切片：DocNode 结构 + 标题上下文
                chunks = chunkingService.structuralChunk(parseResult.getNodes(), strategyId);
                log.info("File {} structural chunked into {} pieces with heading context", fileId, chunks.size());
            } else {
                // 默认（rule_fixed）：保持向后兼容 — 有节点走结构分片，否则规则分片
                if (hasNodes) {
                    chunks = chunkingService.structuralChunk(parseResult.getNodes(), strategyId);
                    log.info("File {} structural chunked into {} pieces with heading context", fileId, chunks.size());
                } else {
                    chunks = chunkingService.chunk(parseResult.getText(), strategyId);
                    log.info("File {} chunked into {} pieces", fileId, chunks.size());
                }
            }
            log.info("[TIMING] chunking complete: {} ms, {} chunks",
                    System.currentTimeMillis() - t2, chunks.size());

            // 4.1 LLM 分片边界审查（structure_aware + chunk.llmReview.enabled 启用时，
            //     切片之后、入库之前执行；未启用/失败/超预算的分片保持原样标记未审）
            int beforeReview = chunks.size();
            chunks = chunkReviewService.reviewAndAdjust(kbId, fileId, strategyId, chunks);
            if (chunks.stream().anyMatch(c -> c.getLlmReviewed() != null && c.getLlmReviewed() == 1)) {
                try {
                    logService.addLog(kbId, LogCategory.operation, ActionType.chunk_llm_review,
                            fileId, "LLM 边界审查完成: " + beforeReview + " 片 -> " + chunks.size() + " 片",
                            "system", "success", null);
                } catch (Exception ignored) {
                }
            }

            // 4.2 OCR 表格低置信标记（scan-chunking REQ-SC-F03，2026-11-29 批次 5 增量）：
            //     扫描页 OCR 的密集表格存在 VLM OCR 幻觉（information/信息填充行、跨语言乱入）——
            //     治理裁决「接受现状 + 标记」：chunkType=table 且页码 ∈ 解析期扫描页集合的分片，
            //     写 kb_chunk.extraction_result 既有列 JSON 标记 {"ocrTableLowConfidence":true}
            //     （ChunkData.extractionResult 内存承载 → StorageServiceImpl 透传，零 DDL）；
            //     不做通用垃圾行过滤/表格专用路由（快照 #15）。放在 4.1 之后：审查调整后的最终
            //     分片才携带准确页码/类型。恒不抛出：任何异常仅 warn，不阻断摄入（conventions §3）。
            try {
                java.util.Set<Integer> ocrPages = parseResult.getOcrPageNumbers();
                if (ocrPages != null && !ocrPages.isEmpty()) {
                    int marked = 0;
                    for (ChunkData c : chunks) {
                        if ("table".equals(c.getChunkType()) && c.getPageNumber() != null
                                && ocrPages.contains(c.getPageNumber())) {
                            c.setExtractionResult("{\"ocrTableLowConfidence\":true}");
                            marked++;
                        }
                    }
                    if (marked > 0) {
                        log.info("[OcrTable] marked {} table chunk(s) from OCR pages as low-confidence: file={}",
                                marked, fileId);
                    }
                }
            } catch (Exception e) {
                log.warn("[OcrTable] low-confidence marking failed (non-blocking): file={}, {}",
                        fileId, e.getMessage());
            }

                // 4.5 音频切片：按 ASR 时间戳切割音频并上传到 MinIO
                long tSplitStart = System.currentTimeMillis();
                if (isAudio && hasSegments && !chunks.isEmpty()) {
                    try {
                        updateStatus(fileId, "processing", 70, "slicing");
                        List<byte[]> segments = mediaExtractor.splitAudio(
                                fileBytes, extension, parseResult.getSegments());
                        if (!segments.isEmpty() && segments.size() == chunks.size()) {
                            for (int i = 0; i < segments.size(); i++) {
                                String segKey = kbId + "/" + fileId + "/segments/" + i + "." + extension;
                                try (ByteArrayInputStream segStream = new ByteArrayInputStream(segments.get(i))) {
                                    minioService.upload(segKey, segStream, "audio/" + extension);
                                }
                            }
                            log.info("[TIMING] audio split & upload complete: {} segments, {} ms",
                                    segments.size(), System.currentTimeMillis() - tSplitStart);
                        } else {
                            log.warn("Audio split returned {} segments, expected {}, skipping",
                                    segments.size(), chunks.size());
                        }
                    } catch (Exception e) {
                        log.warn("Audio slicing failed, continuing without segment files: {}", e.getMessage());
                    }
                }

                // 4.6 PDF 图片提取 → 独立分片（并行 OCR，Semaphore 限流 5 并发）
                // 顺序保证：OCR 结果先收集到 map（并发安全），全部完成后按页归并插入文本 chunk 流，
                // 避免"图片 chunk 追加末尾"和"并发完成顺序不定"导致的文档顺序错乱
                long tPdf = System.currentTimeMillis();
                if ("pdf".equals(extension) && fileBytes != null) {
                    try {
                        updateStatus(fileId, "processing", 75, "extracting images");
                        var doc = org.apache.pdfbox.Loader.loadPDF(fileBytes);
                        try {
                            List<MediaExtractor.PdfImage> pdfImages = mediaExtractor.extractPdfImages(doc, kbId, fileId, minioService);
                            if (!pdfImages.isEmpty()) {
                                log.info("Extracted {} images from PDF", pdfImages.size());

                                // ① 并行 OCR：结果写入 map（imageKey → OCR 文本），不直接操作 chunks 列表
                                final java.util.concurrent.ConcurrentHashMap<String, String> ocrResults =
                                        new java.util.concurrent.ConcurrentHashMap<>();
                                java.util.concurrent.Semaphore ocpSemaphore = new java.util.concurrent.Semaphore(5);
                                java.util.concurrent.ExecutorService ocrExecutor = java.util.concurrent.Executors.newFixedThreadPool(5);
                                List<java.util.concurrent.Future<Void>> ocrFutures = new ArrayList<>();

                                for (MediaExtractor.PdfImage img : pdfImages) {
                                    // 兜底过滤（提取端已按 ImageFilter 规则过滤，此处防御性再查一次）
                                    if (ImageFilter.isDecorativeBySize(img.getWidth(), img.getHeight())) {
                                        continue;
                                    }

                                    final String fImageKey = img.getImageKey();
                                    final String fImgObjectKey = kbId + "/" + fileId + "/images/" + fImageKey;

                                    ocrFutures.add(ocrExecutor.submit(() -> {
                                        ocpSemaphore.acquire();
                                        try {
                                            byte[] imgBytes;
                                            try (InputStream imgStream = minioService.download(fImgObjectKey)) {
                                                imgBytes = imgStream.readAllBytes();
                                            }
                                            String ocrText = null;
                                            try {
                                                ocrText = ocrService.recognize(imgBytes, "png",
                                                        options != null ? options.getOcrEngine() : null);
                                            } catch (Exception e) {
                                                log.warn("OCR failed for image {}, skipping: {}", fImageKey, e.getMessage());
                                            }
                                            if (ocrText != null && !ocrText.isBlank()) {
                                                // 嵌入图片 OCR 噪声过滤：截图界面残留（按钮/表单占位/搜索框）不入正文
                                                String sanitized = OcrNoiseFilter.sanitize(ocrText);
                                                if (!sanitized.isBlank()) {
                                                    ocrResults.put(fImageKey, sanitized);
                                                }
                                            }
                                        } catch (Exception e) {
                                            log.warn("Failed to process image {}: {}", fImageKey, e.getMessage());
                                        } finally {
                                            ocpSemaphore.release();
                                        }
                                        return null;
                                    }));
                                }

                                // 等待所有 OCR 完成
                                for (java.util.concurrent.Future<Void> f : ocrFutures) {
                                    try { f.get(); } catch (Exception e) {
                                        log.warn("OCR future failed: {}", e.getMessage());
                                    }
                                }
                                ocrExecutor.shutdown();

                                // ② 按页归并：图片 chunk 插入对应页文本 chunk 之后（保持文档顺序）
                                chunks = mergePdfImageChunksByPage(chunks, pdfImages, ocrResults, parseResult);
                            }
                        } finally { doc.close(); }
                    } catch (Exception e) {
                        log.warn("PDF image extraction failed, continuing: {}", e.getMessage());
                    }
                }

                // 4.7 DOCX 图片：上传 MinIO + 并行 OCR → 独立分片（与 PDF 4.6 同模式）
                // 解析器只负责提取图片字节（ParseResult.images），上传与 OCR 由本消费方完成
                long tDocxImg = System.currentTimeMillis();
                if (parseResult.getImages() != null && !parseResult.getImages().isEmpty()) {
                    // ① 上传全部图片到 {kbId}/{fileId}/images/{imageKey}（前端下载接口通用）
                    // 解析期已按 ImageFilter 过滤 + 频次去重，此处尺寸检查为防御性兜底，
                    // 杜绝装饰性小图进入 MinIO
                    int uploaded = 0;
                    for (com.fastrag.module.knowledge.parser.ParseResult.ParseImage img : parseResult.getImages()) {
                        if (img.getWidth() != null && img.getHeight() != null
                                && ImageFilter.isDecorativeBySize(img.getWidth(), img.getHeight())) {
                            continue;
                        }
                        try {
                            String imgObjectKey = kbId + "/" + fileId + "/images/" + img.getImageKey();
                            try (ByteArrayInputStream imgStream = new ByteArrayInputStream(img.getData())) {
                                minioService.upload(imgObjectKey, imgStream, img.getContentType());
                            }
                            uploaded++;
                        } catch (Exception e) {
                            log.warn("Failed to upload docx image {}: {}", img.getImageKey(), e.getMessage());
                        }
                    }

                    // ② 并行 OCR（Semaphore 限流 5 并发）：结果收集到 map，不直接操作 chunks 列表
                    // （保证图片 chunk 按文档顺序生成，不受并发完成顺序影响）
                    final java.util.concurrent.ConcurrentHashMap<String, String> ocrResults =
                            new java.util.concurrent.ConcurrentHashMap<>();
                    java.util.concurrent.Semaphore ocrSemaphore = new java.util.concurrent.Semaphore(5);
                    java.util.concurrent.ExecutorService ocrExecutor = java.util.concurrent.Executors.newFixedThreadPool(5);
                    List<java.util.concurrent.Future<Void>> ocrFutures = new ArrayList<>();

                    for (com.fastrag.module.knowledge.parser.ParseResult.ParseImage img : parseResult.getImages()) {
                        // 兜底过滤装饰性小图（解析期已按 ImageFilter 规则过滤，此处防御性再查一次）
                        if (img.getWidth() != null && img.getHeight() != null
                                && ImageFilter.isDecorativeBySize(img.getWidth(), img.getHeight())) {
                            continue;
                        }
                        final String fImgKey = img.getImageKey();
                        final String fImgObjectKey = kbId + "/" + fileId + "/images/" + fImgKey;
                        final String fImgExt = fImgKey.contains(".")
                                ? fImgKey.substring(fImgKey.lastIndexOf('.') + 1) : "png";

                        ocrFutures.add(ocrExecutor.submit(() -> {
                            ocrSemaphore.acquire();
                            try {
                                String ocrText = null;
                                try (InputStream imgStream = minioService.download(fImgObjectKey)) {
                                    byte[] imgBytes = imgStream.readAllBytes();
                                    ocrText = ocrService.recognize(imgBytes, fImgExt,
                                            options != null ? options.getOcrEngine() : null);
                                } catch (Exception e) {
                                    log.warn("OCR failed for image {}, skipping: {}", fImgKey, e.getMessage());
                                }
                                if (ocrText != null && !ocrText.isBlank()) {
                                    // 同上：嵌入图片 OCR 噪声过滤
                                    String sanitized = OcrNoiseFilter.sanitize(ocrText);
                                    if (!sanitized.isBlank()) {
                                        ocrResults.put(fImgKey, sanitized);
                                    }
                                }
                            } catch (Exception e) {
                                log.warn("Failed to process image {}: {}", fImgKey, e.getMessage());
                            } finally {
                                ocrSemaphore.release();
                            }
                            return null;
                        }));
                    }

                    for (java.util.concurrent.Future<Void> f : ocrFutures) {
                        try { f.get(); } catch (Exception e) {
                            log.warn("OCR future failed: {}", e.getMessage());
                        }
                    }
                    ocrExecutor.shutdown();

                    // ③ 按文档顺序（ParseImage 列表顺序）生成图片 chunk
                    List<ChunkData> imageChunks = new ArrayList<>();
                    for (com.fastrag.module.knowledge.parser.ParseResult.ParseImage img : parseResult.getImages()) {
                        String ocrText = ocrResults.get(img.getImageKey());
                        if (ocrText == null || ocrText.isBlank()) continue;
                        String context = img.getContext();
                        String chunkContent = (context != null && !context.isBlank())
                                ? "【" + context + "】\n" + ocrText
                                : ocrText;
                        // 页码仅在解析期已知时写入：流式文档（DOCX）无页概念，保持 null 走「无页码图片」
                        // 归并分支。不得默认 1——占位值会被下游页级定位（来源预览 goToPage）当真，
                        // 把图片分片错带到第 1 页（2026-11-27 诊断）
                        Integer imgPage = img.getPageNumber();
                        ChunkData.ChunkDataBuilder chunkBuilder = ChunkData.builder()
                                .content(chunkContent).chunkType("image")
                                .imageKeys(java.util.List.of(img.getImageKey()));
                        if (imgPage != null) {
                            chunkBuilder.pageNumber(imgPage).pageRange(String.valueOf(imgPage));
                        }
                        if (context != null && !context.isBlank()) {
                            chunkBuilder.title(context).headingPath(context);
                        }
                        imageChunks.add(chunkBuilder.build());
                    }

                    // ④ 归并：PPT（有 pageNumber）按页插入文本 chunk 流；DOCX（无页码）退化按序追加末尾
                    if (!imageChunks.isEmpty()) {
                        chunks = mergeImageChunksByPage(chunks, imageChunks);
                    }

                    log.info("[TIMING] DOCX/PPT image upload & OCR: {} ms, {} images uploaded, {} ocr chunks",
                            System.currentTimeMillis() - tDocxImg, uploaded, imageChunks.size());
                }

                // 4.8 docx 页码富化（source-preview IF-012，kb-core REQ-B02/B03；ADR-0013 转换借页）：
                //     分片落库前借 OO 转换分页把分片文本映射到页码。恒不抛出（契约不变量）：
                //     转换失败/超时/不可达 → 空映射 → 字段留空（缺项 = 既有无页码路径），绝不阻断摄入；
                //     仅 docx 生效（新摄入与重新分片同径，REQ-B06），其余格式页码行为归既有管线。
                if ("docx".equalsIgnoreCase(extension) && fileBytes != null && !chunks.isEmpty()) {
                    try {
                        String sourceUrl = onlyOfficeServiceProvider.getObject().buildRawFileUrl(kbId, fileId);
                        List<String> contents = new ArrayList<>(chunks.size());
                        for (ChunkData c : chunks) {
                            // 图片分片的 content 是截图 OCR 文本而非文档正文：它与转换 PDF 文本的唯一命中只能是
                            // 巧合（真实文档 32 个图片分片里 4 个被碰上）——传空串按契约缺项，页码留空
                            contents.add("image".equals(c.getChunkType()) ? "" : c.getContent());
                        }
                        Map<Integer, PageAnchor> anchors = pageAnchorEnricher.computePageAnchors(sourceUrl, contents);
                        if (!anchors.isEmpty()) {
                            int applied = 0;
                            for (int i = 0; i < chunks.size(); i++) {
                                PageAnchor anchor = anchors.get(i);
                                if (anchor != null && anchor.pageNumber() != null) {
                                    chunks.get(i).setPageNumber(anchor.pageNumber());
                                    chunks.get(i).setPageRange(anchor.pageRange());
                                    applied++;
                                }
                            }
                            log.info("[PageAnchor] docx page anchors applied: file={}, {}/{} chunks",
                                    fileId, applied, chunks.size());
                        }
                    } catch (Exception e) {
                        // 契约恒不抛出，此为防御性兜底：富化失败按无页码路径继续
                        log.warn("[PageAnchor] docx page anchor enrichment failed (non-blocking): file={}, {}",
                                fileId, e.getMessage());
                    }
                }

                // 5. 存储切片（含 Embedding + MySQL + Milvus；父子切片策略启用父分片聚合）
                long t3 = System.currentTimeMillis();
                updateStatus(fileId, "processing", 80, "storing");

                // 僵尸止损第二阶段（ingest-resilience REQ-IR-C02）：存储前 deleted_at 二次检查——
                // 软删发生在解析后/存储前时跳过存储，chunks/向量/图谱零写入（非 PDF 格式无页循环，
                // 本检查点为唯一止损面）。C03：同样以「已删除-跳过」非错误终态收尾。
                if (isFileDeleted(fileId)) {
                    log.info("File {} soft-deleted before storage, ingestion skipped (stop-loss)", fileId);
                    markSkipped(fileId);
                    return;
                }

                if (childChunkLength > 0) {
                    storageService.storeChunks(kbId, fileId, chunks, childChunkLength, maxParentLength, parentAggLevel);
                } else {
                    storageService.storeChunks(kbId, fileId, chunks);
                }
                log.info("[TIMING] storeChunks complete: {} ms, {} chunks",
                        System.currentTimeMillis() - t3, chunks.size());

                // 5.5 重分片保留 manual 分片对账：把保留的手动分片 chunkIndex 重排到自动分片之后，
                //     并修正 chunkCount（storeChunks 只统计本次写入的 auto 数量）。
                //     全新上传无 manual 分片时为无操作（单次查询开销）
                reconcileManualChunks(kbId, fileId);

            // 6. 记录更新日志
            long t4 = System.currentTimeMillis();
            try {
                KbFile kf = fileMapper.selectById(fileId);
                String logFileName = kf != null ? kf.getName() : fileId;
                logService.addUpdateLog(kbId, "file_added", logFileName, "上传并处理了文档 " + logFileName, operator);

                SysNotification notice = new SysNotification();
                notice.setTitle("知识更新提醒");
                notice.setContent("知识库新增文件: " + logFileName);
                notice.setNotifyType("knowledge_update");
                notice.setSourceType("kb");
                notice.setSourceId(kbId);
                notice.setStatus("unread");
                notice.setCreatedAt(LocalDateTime.now());
                notificationMapper.insert(notice);
            } catch (Exception e) {
                log.warn("Failed to record update log for file: {}", fileId, e);
            }

            log.info("[TIMING] notification complete: {} ms", System.currentTimeMillis() - t4);

            // 7. 可选：自动触发知识图谱构建
            Object rawEnableGraphBuild = message.getOrDefault("enableGraphBuild", false);
            boolean enableGraphBuild = rawEnableGraphBuild instanceof Boolean
                    ? (Boolean) rawEnableGraphBuild
                    : (rawEnableGraphBuild instanceof Number
                        ? ((Number) rawEnableGraphBuild).intValue() == 1
                        : Boolean.TRUE.equals(rawEnableGraphBuild));
            log.info("[Graph] File={}, enableGraphBuild raw={} (type={}), resolved={}",
                    fileId, rawEnableGraphBuild, rawEnableGraphBuild.getClass().getName(), enableGraphBuild);
            if (Boolean.TRUE.equals(enableGraphBuild)) {
                log.info("[Graph] Condition met, about to trigger graph build for file={}", fileId);
                try {
                    Map<String, Object> graphMsg = new HashMap<>();
                    graphMsg.put("kbId", kbId);
                    graphMsg.put("fileId", fileId);
                    graphMsg.put("mode", "incremental");
                    MessagePublisher pub = messagePublisherProvider.getIfAvailable();
                    if (pub != null) {
                        log.info("[Graph] Publishing graph build message for file={}", fileId);
                        pub.publishGraphBuild(graphMsg);
                        log.info("[Graph] Graph build message published successfully for file={}", fileId);
                    } else {
                        log.warn("[Graph] MessagePublisher bean not available via ObjectProvider, cannot trigger graph build for file={}", fileId);
                    }
                } catch (Exception e) {
                    log.warn("[Graph] Failed to auto-trigger graph build for file {}: {}", fileId, e.getMessage(), e);
                }
            } else {
                log.info("[Graph] Graph build NOT triggered for file={}. Reason: enableGraphBuild={} (raw={})",
                        fileId, enableGraphBuild, rawEnableGraphBuild);
            }

            // 7.5 qa 模式文件：摄入完成后自动触发问答对提炼（qa-generation 链 REQ-A03）。
            //     互斥命中/队列不可用/校验失败均不阻断摄入主流程——任务行已由 trigger 落 failed 供观测。
            if ("qa".equals(message.get("processingMode")) || "qa".equals(existingFile.getProcessingMode())) {
                try {
                    triggerQaGeneration(existingFile);
                } catch (Exception e) {
                    log.warn("[QaGeneration] auto-trigger failed for file={} (non-blocking): {}", fileId, e.getMessage());
                }
            }

            // 8. 更新状态为 completed
            // (Markdown 落盘在状态推进前执行，失败仅告警、不阻断主流程)
            markdownService.persistParsedMarkdown(kbId, fileId, extension, parseResult);
            updateStatus(fileId, "completed", 100, "done");

            long tTotal = System.currentTimeMillis() - tStart;
            log.info("File processing completed: {}, total time: {} ms", fileId, tTotal);
            return;

        } catch (Exception e) {
            if (attempt < retryCount) {
                log.warn("File processing failed (attempt {}/{}), retrying: {}",
                        attempt + 1, retryCount + 1, e.getMessage());
                try {
                    updateStatus(fileId, "pending", 0, "retrying");
                } catch (Exception ignored) {
                }
                continue;
            }
            log.error("File processing failed: {}", fileId, e);
            try {
                logService.addLog(kbId, LogCategory.operation, ActionType.file_processing_failed,
                        getFileName(fileId), "处理失败: " + e.getMessage(), operator, "failed", null);
            } catch (Exception le) {
                log.warn("Failed to record processing failure log for file: {}", fileId);
            }
            updateStatus(fileId, "failed", 0, "error: " + e.getMessage());
        }
        }
    }

    /**
     * 从 MQ 消息的 processingConfig（上传向导配置 JSON）构造解析选项；
     * 无配置或解析失败返回 null（解析器使用策略/系统默认值）。
     */
    private ParseOptions buildParseOptions(Map<String, Object> message, String fileName) {
        String processingConfigJson = (String) message.get("processingConfig");
        if (processingConfigJson == null || processingConfigJson.isBlank()) {
            return null;
        }
        try {
            FileProcessRequest req = JSONUtil.toBean(processingConfigJson, FileProcessRequest.class);
            if (req == null) {
                return null;
            }
            ParseOptions.ParseOptionsBuilder builder = ParseOptions.builder()
                    .language(req.getLanguage())
                    .encoding(req.getEncoding())
                    .fileName(fileName);
            if (req.getEngineConfig() != null) {
                builder.ocrEngine(str(req.getEngineConfig().get("ocrEngine")))
                        .asrEngine(str(req.getEngineConfig().get("asrEngine")))
                        .videoStrategy(str(req.getEngineConfig().get("videoStrategy")));
                Object keyframeInterval = req.getEngineConfig().get("keyframeInterval");
                if (keyframeInterval instanceof Number n) {
                    builder.keyframeInterval(n.intValue());
                }
            }
            if (req.getMediaConfig() != null) {
                Object timeRanges = req.getMediaConfig().get("timeRanges");
                if (timeRanges instanceof Map<?, ?> map && !map.isEmpty()) {
                    Map<String, double[]> ranges = new HashMap<>();
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        Object v = entry.getValue();
                        if (v instanceof List<?> list && list.size() >= 2
                                && list.get(0) instanceof Number s && list.get(1) instanceof Number e) {
                            ranges.put(String.valueOf(entry.getKey()),
                                    new double[]{s.doubleValue(), e.doubleValue()});
                        }
                    }
                    if (!ranges.isEmpty()) {
                        builder.timeRanges(ranges);
                    }
                }
            }
            return builder.build();
        } catch (Exception e) {
            log.warn("Failed to parse processingConfig for file {}, using defaults: {}",
                    message.get("fileId"), e.getMessage());
            return null;
        }
    }

    private String str(Object v) {
        return v != null ? String.valueOf(v) : null;
    }

    /** 失败自动重试次数（上传向导 retryCount，缺省 0；MQ 消息缺省为 0） */
    private int parseRetryCount(Map<String, Object> message) {
        String json = (String) message.get("processingConfig");
        if (json == null || json.isBlank()) {
            return 0;
        }
        try {
            FileProcessRequest req = JSONUtil.toBean(json, FileProcessRequest.class);
            return req != null && req.getRetryCount() != null ? Math.max(0, req.getRetryCount()) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 按页归并 PDF 图片 chunk 到文本 chunk 流（保持文档顺序）。
     * <p>修复"图片 chunk 追加末尾 + 并发 OCR 完成顺序不定"导致的顺序错乱：
     * 以页为单位合并（TreeSet 页序），每页先文本 chunk 后图片 chunk（页内保持各自顺序）；
     * 纯图片页（无文本）按页号排入正确位置。归并后重新分配 index/id 与列表位置一致。</p>
     *
     * @param textChunks  文本 chunk（ruleBasedChunk 输出，按文档顺序）
     * @param pdfImages   PDF 图片列表（按页/提取顺序）
     * @param ocrResults  OCR 结果（imageKey → 文本，并发收集）
     */
    private List<ChunkData> mergePdfImageChunksByPage(List<ChunkData> textChunks,
                                                      List<MediaExtractor.PdfImage> pdfImages,
                                                      Map<String, String> ocrResults,
                                                      ParseResult parseResult) {
        // ① 构建 页 → 图片 chunk 列表（页内按提取顺序）
        Map<Integer, List<ChunkData>> imagesByPage = new java.util.TreeMap<>();
        for (MediaExtractor.PdfImage img : pdfImages) {
            String ocrText = ocrResults.get(img.getImageKey());
            if (ocrText == null || ocrText.isBlank()) continue;
            int pageNum = img.getPageNum();
            String pageTitle = parseResult.getPageTitles() != null
                    ? parseResult.getPageTitles().get(pageNum) : null;
            String content = (pageTitle != null && !pageTitle.isBlank())
                    ? "【" + pageTitle + "】\n" + ocrText
                    : ocrText;
            ChunkData.ChunkDataBuilder builder = ChunkData.builder()
                    .content(content).chunkType("image")
                    .pageNumber(pageNum).pageRange(String.valueOf(pageNum))
                    .imageKeys(java.util.List.of(img.getImageKey()));
            if (pageTitle != null && !pageTitle.isBlank()) {
                builder.title(pageTitle).headingPath(pageTitle);
            }
            imagesByPage.computeIfAbsent(pageNum, k -> new ArrayList<>()).add(builder.build());
        }
        if (imagesByPage.isEmpty()) return textChunks;

        // ② 文本 chunk 按页分组（保持页顺序）
        Map<Integer, List<ChunkData>> textByPage = new java.util.TreeMap<>();
        for (ChunkData chunk : textChunks) {
            int page = chunk.getPageNumber() != null ? chunk.getPageNumber() : 1;
            textByPage.computeIfAbsent(page, k -> new ArrayList<>()).add(chunk);
        }

        // ③ 按页合并：每页先文本后图片（TreeSet 保证页序，纯图片页排入正确位置）
        java.util.TreeSet<Integer> allPages = new java.util.TreeSet<>();
        allPages.addAll(textByPage.keySet());
        allPages.addAll(imagesByPage.keySet());

        List<ChunkData> merged = new ArrayList<>(textChunks.size() + pdfImages.size());
        for (int page : allPages) {
            merged.addAll(textByPage.getOrDefault(page, java.util.Collections.emptyList()));
            merged.addAll(imagesByPage.getOrDefault(page, java.util.Collections.emptyList()));
        }

        // ④ 重新分配 index/id（与最终列表位置一致）
        for (int i = 0; i < merged.size(); i++) {
            merged.get(i).setIndex(i);
            merged.get(i).setId("chunk_" + i);
        }
        log.info("PDF image merge: {} image chunks merged into {} text chunks, total {}",
                merged.size() - textChunks.size(), textChunks.size(), merged.size());
        return merged;
    }

    /**
     * 按页码归并图片 chunk 到文本 chunk 流（保持文档顺序，DOCX/PPT 通用版）。
     * <p>以页为单位合并（TreeSet 页序）：每页先文本 chunk 后图片 chunk（页内保持各自顺序）；
     * 纯图片页按页号排入正确位置；无页码的图片 chunk（DOCX）按文档顺序追加末尾。
     * 归并后重新分配 index/id 与列表位置一致。</p>
     */
    private List<ChunkData> mergeImageChunksByPage(List<ChunkData> textChunks, List<ChunkData> imageChunks) {
        // ① 图片 chunk 按页分组；无页码的（DOCX）单独收集
        Map<Integer, List<ChunkData>> imagesByPage = new java.util.TreeMap<>();
        List<ChunkData> noPageImages = new ArrayList<>();
        for (ChunkData ic : imageChunks) {
            if (ic.getPageNumber() != null) {
                imagesByPage.computeIfAbsent(ic.getPageNumber(), k -> new ArrayList<>()).add(ic);
            } else {
                noPageImages.add(ic);
            }
        }

        // ② 文本 chunk 按页分组（保持页顺序）
        Map<Integer, List<ChunkData>> textByPage = new java.util.TreeMap<>();
        for (ChunkData chunk : textChunks) {
            int page = chunk.getPageNumber() != null ? chunk.getPageNumber() : 1;
            textByPage.computeIfAbsent(page, k -> new ArrayList<>()).add(chunk);
        }

        // ③ 按页合并：每页先文本后图片（TreeSet 保证页序，纯图片页排入正确位置）
        java.util.TreeSet<Integer> allPages = new java.util.TreeSet<>();
        allPages.addAll(textByPage.keySet());
        allPages.addAll(imagesByPage.keySet());

        List<ChunkData> merged = new ArrayList<>(textChunks.size() + imageChunks.size());
        for (int page : allPages) {
            merged.addAll(textByPage.getOrDefault(page, java.util.Collections.emptyList()));
            merged.addAll(imagesByPage.getOrDefault(page, java.util.Collections.emptyList()));
        }
        // 无页码图片（DOCX）：按文档顺序追加末尾
        merged.addAll(noPageImages);

        // ④ 重新分配 index/id（与最终列表位置一致）
        for (int i = 0; i < merged.size(); i++) {
            merged.get(i).setIndex(i);
            merged.get(i).setId("chunk_" + i);
        }
        log.info("Image merge: {} image chunks merged into {} text chunks, total {}",
                imageChunks.size(), textChunks.size(), merged.size());
        return merged;
    }

    private void updateStatus(String fileId, String status, int progress, String stage) {
        try {
            KbFile f = fileMapper.selectById(fileId);
            if (f != null) {
                f.setStatus(status);
                f.setProgress(progress);
                f.setStage(stage != null && stage.length() > 60 ? stage.substring(0, 60) : stage);
                fileMapper.updateById(f);
            }
        } catch (Exception e) {
            log.error("Failed to update file status: {}", fileId, e);
        }
    }

    /**
     * 软删止损谓词（ingest-resilience REQ-IR-C01/C02）：deleted_at 非空（或行已物理删除）= 已删，
     * 与起跑检查（{@code handleIngestion} 幂等检查）同一软删口径。每次调用一次 PK 查询——
     * 单页粒度止损的成本上限。检查自身故障（DB 抖动）按未命中处理继续摄取
     * （conventions.md §3 降级范式）——止损检查永不成为摄取故障源，catch 内 warn 记账。
     */
    private boolean isFileDeleted(String fileId) {
        try {
            KbFile f = fileMapper.selectById(fileId);
            return f == null || f.getDeletedAt() != null;
        } catch (Exception e) {
            log.warn("Soft-delete stop-loss check failed, treat as not deleted and continue: file={}, {}",
                    fileId, e.getMessage());
            return false;
        }
    }

    /**
     * 「已删除-跳过」终态（ingest-resilience REQ-IR-C03）：止损命中属预期竞态非故障——
     * status=skipped 非错误族收尾（kb_file.status 自由字符串列新增字面值，零 DDL），
     * 不置 failed、不记 file_processing_failed 操作日志、不发失败通知、不触发图谱/QA 后续，
     * 仅 INFO 记账；processing-status 轮询可见（文件行已软删不出现在前端列表）。
     */
    private void markSkipped(String fileId) {
        updateStatus(fileId, "skipped", 0, "file deleted, ingestion skipped");
        log.info("File {} marked skipped (file deleted, ingestion stop-loss): no chunks stored, "
                + "no failure log/notification", fileId);
    }

    /**
     * 重分片保留 manual 分片后的对账：
     * <ol>
     *   <li>把保留的手动分片（origin=manual）chunkIndex 重排到本次生成的自动分片之后，
     *       避免与管线从 0 重新编号的 auto 索引交错、列表排序错乱</li>
     *   <li>将 file.chunkCount 修正为 auto + manual（storeChunks 只统计本次写入的 auto 数量）</li>
     * </ol>
     * 全新上传（无 manual 分片）时为空操作，仅一次查询开销。
     */
    private void reconcileManualChunks(String kbId, String fileId) {
        try {
            List<KbChunk> manualChunks = chunkMapper.selectList(new LambdaQueryWrapper<KbChunk>()
                    .eq(KbChunk::getKbId, kbId)
                    .eq(KbChunk::getFileId, fileId)
                    .eq(KbChunk::getOrigin, "manual")
                    .orderByAsc(KbChunk::getChunkIndex));
            if (manualChunks.isEmpty()) return;

            long autoCount = chunkMapper.selectCount(new LambdaQueryWrapper<KbChunk>()
                    .eq(KbChunk::getKbId, kbId)
                    .eq(KbChunk::getFileId, fileId)
                    .and(w -> w.isNull(KbChunk::getOrigin).or().ne(KbChunk::getOrigin, "manual"))
                    .ne(KbChunk::getChunkType, "parent"));
            int base = (int) autoCount;
            for (int i = 0; i < manualChunks.size(); i++) {
                manualChunks.get(i).setChunkIndex(base + i);
                chunkMapper.updateById(manualChunks.get(i));
            }
            KbFile file = fileMapper.selectById(fileId);
            if (file != null) {
                file.setChunkCount((int) (autoCount + manualChunks.size()));
                fileMapper.updateById(file);
            }
            log.info("[ReChunk] Reconciled {} manual chunks for file {}: indices [{},{}], chunkCount={}",
                    manualChunks.size(), fileId, base, base + manualChunks.size() - 1, autoCount + manualChunks.size());
        } catch (Exception e) {
            log.warn("[ReChunk] Failed to reconcile manual chunks for file {}: {}", fileId, e.getMessage());
        }
    }

    private String getFileExtension(String fileId) {
        KbFile f = fileMapper.selectById(fileId);
        return f != null ? f.getExtension() : "txt";
    }

    private String getFileName(String fileId) {
        KbFile f = fileMapper.selectById(fileId);
        return f != null ? f.getName() : fileId;
    }

    /**
     * qa 模式文件摄入完成后的自动提炼触发（qa-generation 链 REQ-A03）：
     * 参数取 kb_file.qa_generation_config（无则全缺省），mode 恒 replace（首次生成本身即 replace 语义，
     * 契约口径：文件级参数无 mode 字段）。异常由调用点捕获，不阻断摄入主流程。
     * 包私有 = 测试缝（tdd S6）。
     */
    void triggerQaGeneration(KbFile file) {
        QaGenerationConfig config = QaGenerationConfig.fromJson(file.getQaGenerationConfig());
        if (config == null) {
            config = new QaGenerationConfig();
        }
        config.setMode(QaGenerationConfig.MODE_REPLACE);
        qaGenerationService.trigger(file.getKbId(), file.getId(), config);
        log.info("[QaGeneration] auto-triggered for qa-mode file={}", file.getId());
    }
}

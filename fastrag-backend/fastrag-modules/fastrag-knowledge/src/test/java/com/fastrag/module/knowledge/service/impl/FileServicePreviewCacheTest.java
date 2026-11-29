package com.fastrag.module.knowledge.service.impl;

import com.fastrag.infra.minio.MinioService;
import com.fastrag.infra.milvus.MilvusService;
import com.fastrag.infra.rabbitmq.MessagePublisher;
import com.fastrag.module.graph.service.GraphService;
import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkingService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbFile;
import com.fastrag.module.knowledge.mapper.KbChunkLlmReviewMapper;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.mapper.KbQaGenerationTaskMapper;
import com.fastrag.module.knowledge.mapper.KbQaPairMapper;
import com.fastrag.module.knowledge.mapper.KbTagMapper;
import com.fastrag.module.knowledge.mapper.KbTagRelationMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.ParseArtifactCache;
import com.fastrag.module.knowledge.parser.ParseResult;
import com.fastrag.module.knowledge.service.ParseStrategyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * scan-chunking REQ-SC-F01（2026-11-29 批次 5 增量）：策略预览 previewChunks 接入解析产物缓存。
 *
 * <p>观测实证（快照 #18）：preview 直连 parse 与摄取并发双跑，20 页扫描件 OCR 成本翻倍。
 * 修复面：白名单格式且文件绑定策略（非自定义临时策略）时，以与摄取一致的键参数
 * （strategyId = 自动匹配/显式传入结果 + options = null，与 IngestionConsumer.buildParseOptions
 * 无 processing_config 时同构）查询缓存——命中直入预览分片免重跑 OCR；未命中解析后 best-effort
 * 写缓存，解析口径按 strategyId 与摄取同径（防非增强产物以同键互污）。</p>
 *
 * <p>键边界（正确 miss，非缺陷）：摄取消息携带 processing_config 一次性覆盖项时 options 非空，
 * 与预览 null options 异键——由键派生构造项矩阵（ParseArtifactCacheTest）钉住，此处不再重复。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServicePreviewCacheTest {

    private static final byte[] FILE_BYTES = "preview-scan-pdf-bytes".getBytes(StandardCharsets.UTF_8);

    @Mock private KbFileMapper fileMapper;
    @Mock private KbChunkMapper chunkMapper;
    @Mock private KbChunkLlmReviewMapper chunkLlmReviewMapper;
    @Mock private KbQaPairMapper qaPairMapper;
    @Mock private KbQaGenerationTaskMapper qaGenerationTaskMapper;
    @Mock private MinioService minioService;
    @Mock private MessagePublisher messagePublisher;
    @Mock private KbParseStrategyMapper strategyMapper;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private DocumentParser documentParser;
    @Mock private ChunkingService chunkingService;
    @Mock private KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock private MilvusService milvusService;
    @Mock private GraphService graphService;
    @Mock private ParseStrategyService parseStrategyService;
    @Mock private StrategyConfigResolver configResolver;
    @Mock private KbTagMapper tagMapper;
    @Mock private KbTagRelationMapper tagRelationMapper;
    @Mock private ParseArtifactCache parseArtifactCache;

    private FileServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new FileServiceImpl(fileMapper, chunkMapper, chunkLlmReviewMapper, qaPairMapper,
                qaGenerationTaskMapper, minioService, messagePublisher, strategyMapper, jdbcTemplate,
                documentParser, chunkingService, knowledgeBaseMapper, milvusService, graphService,
                parseStrategyService, configResolver, tagMapper, tagRelationMapper, parseArtifactCache);

        KbFile f = new KbFile();
        f.setId("f1");
        f.setKbId("kb1");
        f.setName("scan.pdf");
        f.setExtension("pdf");
        f.setObjectKey("kb1/f1/scan.pdf");
        when(fileMapper.selectOne(any())).thenReturn(f);
        when(minioService.download("kb1/f1/scan.pdf")).thenReturn(new ByteArrayInputStream(FILE_BYTES));
    }

    private ChunkData chunkOf(String content) {
        return ChunkData.builder().index(0).content(content).build();
    }

    // ========== [预览缓存] 白名单格式命中时 [免重跑解析直入预览分片]（REQ-SC-F01） ==========

    @Test
    void 预览缓存_白名单格式命中时_免重跑解析直入预览分片() {
        ParseResult cached = ParseResult.builder()
                .text("缓存产物文本，来自摄取期解析。")
                .pages(12)
                .build();
        when(parseArtifactCache.supports("pdf")).thenReturn(true);
        when(parseArtifactCache.load(eq(FILE_BYTES), isNull(), eq("s1"), eq("pdf"))).thenReturn(cached);
        when(chunkingService.chunk("缓存产物文本，来自摄取期解析。", "s1"))
                .thenReturn(List.of(chunkOf("缓存产物文本，来自摄取期解析。")));

        Map<String, Object> result = service.previewChunks("kb1", "f1", "s1", null);

        assertEquals(12, result.get("pages"), "pages 取自缓存产物");
        assertEquals(1, result.get("totalChunks"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> preview = (List<Map<String, Object>>) result.get("previewChunks");
        assertNotNull(preview);
        assertTrue(preview.get(0).get("content").toString().contains("缓存产物文本"),
                "预览分片应来自缓存产物");

        // 命中面：解析零执行（重成本 OCR 不重跑）、未命中写路径零触发
        verifyNoInteractions(documentParser);
        verify(parseArtifactCache, never()).store(any(), any(), anyString(), anyString(), any());
    }

    // ========== [预览缓存] 未命中时 [按摄取同径解析并写缓存]（REQ-SC-F01 键参数对齐） ==========

    @Test
    void 预览缓存_未命中时_按摄取同径解析并写缓存() {
        ParseResult parsed = ParseResult.builder().text("现场解析文本。").pages(7).build();
        when(parseArtifactCache.supports("pdf")).thenReturn(true);
        when(parseArtifactCache.load(eq(FILE_BYTES), isNull(), eq("s1"), eq("pdf"))).thenReturn(null);
        when(documentParser.parse(any(), eq("pdf"), eq("s1"), isNull())).thenReturn(parsed);
        when(chunkingService.chunk("现场解析文本。", "s1")).thenReturn(List.of(chunkOf("现场解析文本。")));

        Map<String, Object> result = service.previewChunks("kb1", "f1", "s1", null);

        assertEquals(7, result.get("pages"));
        // 解析口径与摄取同径（strategyId 非空 → 策略绑定解析，缓存产物与摄取一致，防异源产物互污）
        verify(documentParser).parse(any(), eq("pdf"), eq("s1"), isNull());
        // 写缓存键参数与 load 对齐（同键参数、options=null）
        verify(parseArtifactCache).store(eq(FILE_BYTES), isNull(), eq("s1"), eq("pdf"), eq(parsed));
    }

    // ========== [预览缓存] 自定义临时策略时 [不入缓存]（REQ-SC-F01 文件绑定策略口径） ==========

    @Test
    void 预览缓存_自定义临时策略时_不入缓存() {
        ParseResult parsed = ParseResult.builder().text("自定义配置解析文本。").pages(1).build();
        when(documentParser.parse(any(), eq("pdf"), any(com.fastrag.module.knowledge.entity.KbParseStrategy.class),
                isNull())).thenReturn(parsed);
        when(configResolver.resolve(any(com.fastrag.module.knowledge.entity.KbParseStrategy.class)))
                .thenReturn(new ParseStrategyConfig());
        when(chunkingService.chunk(eq("自定义配置解析文本。"), any(ParseStrategyConfig.class)))
                .thenReturn(List.of(chunkOf("自定义配置解析文本。")));

        Map<String, Object> result = service.previewChunks("kb1", "f1", "s1",
                Map.of("parseMethod", "pdf"));

        assertEquals(1, result.get("totalChunks"));
        // customConfig 预览无落库策略 id，与摄取键天然异构——零缓存往返（supports 被短路不触达）
        verifyNoInteractions(parseArtifactCache);
    }

    // ========== [预览缓存] 白名单外格式时 [零缓存读写维持现状]（REQ-SC-F01/D06） ==========

    @Test
    void 预览缓存_白名单外格式时_零缓存读写维持现状() {
        KbFile docx = new KbFile();
        docx.setId("f2");
        docx.setKbId("kb1");
        docx.setName("doc.docx");
        docx.setExtension("docx");
        docx.setObjectKey("kb1/f2/doc.docx");
        when(fileMapper.selectOne(any())).thenReturn(docx);
        when(minioService.download("kb1/f2/doc.docx"))
                .thenReturn(new ByteArrayInputStream("docx-bytes".getBytes(StandardCharsets.UTF_8)));
        when(parseArtifactCache.supports("docx")).thenReturn(false);
        ParseResult parsed = ParseResult.builder().text("docx 解析文本。").pages(1).build();
        when(documentParser.parse(any(), eq("docx"), eq("s1"), isNull())).thenReturn(parsed);
        when(chunkingService.chunk("docx 解析文本。", "s1")).thenReturn(List.of(chunkOf("docx 解析文本。")));

        Map<String, Object> result = service.previewChunks("kb1", "f2", "s1", null);

        assertEquals(1, result.get("totalChunks"));
        verify(parseArtifactCache, never()).load(any(), any(), anyString(), anyString());
        verify(parseArtifactCache, never()).store(any(), any(), anyString(), anyString(), any());
    }
}

package com.fastrag.module.knowledge.service.impl;

import com.fastrag.infra.minio.MinioService;
import com.fastrag.infra.milvus.MilvusService;
import com.fastrag.infra.rabbitmq.MessagePublisher;
import com.fastrag.module.graph.service.GraphService;
import com.fastrag.module.knowledge.chunking.ChunkingService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbFile;
import com.fastrag.module.knowledge.entity.KbParseStrategy;
import com.fastrag.module.knowledge.mapper.KbChunkLlmReviewMapper;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.mapper.KbQaGenerationTaskMapper;
import com.fastrag.module.knowledge.mapper.KbQaPairMapper;
import com.fastrag.module.knowledge.mapper.KbTagMapper;
import com.fastrag.module.knowledge.mapper.KbTagRelationMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ParseStrategyDto;
import com.fastrag.module.knowledge.parser.DocumentParser;
import com.fastrag.module.knowledge.parser.ParseArtifactCache;
import com.fastrag.module.knowledge.service.ParseStrategyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扩展名自动匹配归一（2026-11-30 增量，REQ-C05/C06）：
 *
 * <ul>
 *   <li>REQ-C05 大小写归一：摄取口 resolveStrategy/matchesExtension 比较前统一转小写，
 *       新文件入库 extension 归一小写；存量库内大写 extensions 值仍可命中、存储值不被修改。</li>
 *   <li>REQ-C06 双口径语义对齐：查询口 resolveByExtension 与摄取口 resolveStrategy
 *       对同一 (kbId, ext) 返回同一策略（旧缺陷：查询口二级按 DB 返回序、摄取口四级，可选出不同策略）。</li>
 * </ul>
 *
 * 摄取口 resolveStrategy 为私有方法（IF-008 语义落点，宿主 FileServiceImpl 主归属 file-ingestion 链），
 * 经反射调用断言其四级回退行为；不 mock 内部逻辑模块，仅 mock mapper/系统边界。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServiceAutoMatchAlignTest {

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

    private FileServiceImpl newIngestService() {
        return new FileServiceImpl(fileMapper, chunkMapper, chunkLlmReviewMapper, qaPairMapper,
                qaGenerationTaskMapper, minioService, messagePublisher, strategyMapper, jdbcTemplate,
                documentParser, chunkingService, knowledgeBaseMapper, milvusService, graphService,
                parseStrategyService, configResolver, tagMapper, tagRelationMapper, parseArtifactCache);
    }

    /** 摄取口私有方法反射调用（构造参数与 kb_file.extension 同形：不带点，可含大写） */
    private String resolveIngest(FileServiceImpl svc, String extension) throws Exception {
        Method m = FileServiceImpl.class.getDeclaredMethod("resolveStrategy", String.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(svc, "kb_1", extension);
    }

    private static KbParseStrategy kbStrategy(String id, String extensionsJson, int isDefault) {
        KbParseStrategy s = new KbParseStrategy();
        s.setId(id);
        s.setKbId("kb_1");
        s.setName(id);
        s.setExtensions(extensionsJson);
        s.setIsDefault(isDefault);
        return s;
    }

    // ========== REQ-C05：摄取口大小写归一 ==========

    @Test
    void 摄取口大写扩展名命中不回退() throws Exception {
        // 存量文件 extension="PDF"（Report.PDF 场景）：归一后命中 ".pdf" 策略，不回退默认/首个
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_pdf", "[\".pdf\"]", 0),
                kbStrategy("s_other", "[\".docx\"]", 0)));
        assertEquals("s_pdf", resolveIngest(newIngestService(), "PDF"));
    }

    @Test
    void 摄取口库存大写extensions值仍可命中() throws Exception {
        // 存量策略 extensions 大写（如 [".PDF"]）：归一比较命中，存储值不被修改（只归一比较侧）
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_legacy", "[\".PDF\"]", 0)));
        assertEquals("s_legacy", resolveIngest(newIngestService(), "pdf"));
    }

    @Test
    void 摄取口新文件入库extension归一小写() throws Exception {
        FileServiceImpl svc = newIngestService();
        MultipartFile mf = org.mockito.Mockito.mock(MultipartFile.class);
        when(mf.getOriginalFilename()).thenReturn("Report.PDF");
        when(mf.getInputStream()).thenReturn(
                new ByteArrayInputStream("pdf-bytes".getBytes(StandardCharsets.UTF_8)));
        when(mf.getContentType()).thenReturn("application/pdf");
        when(mf.getSize()).thenReturn(9L);
        when(fileMapper.insert(any(KbFile.class))).thenReturn(1);

        svc.upload("kb_1", mf, null);

        ArgumentCaptor<KbFile> captor = ArgumentCaptor.forClass(KbFile.class);
        verify(fileMapper).insert(captor.capture());
        assertEquals("pdf", captor.getValue().getExtension(), "入库 extension 归一小写（REQ-C05）");
        assertEquals("document", captor.getValue().getCategory());
    }

    // ========== REQ-C06：查询口与摄取口同 (kbId, ext) 同结果 ==========

    @Test
    void 双口径_默认加扩展名命中时同返回默认策略() throws Exception {
        // 旧缺陷场景：两条策略同命中 .pdf、默认者列后——旧查询口按 DB 返回序取首个非默认，
        // 旧摄取口取默认；对齐后两口径同返回「默认且命中」（级1）
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_ext_nondefault", "[\".pdf\"]", 0),
                kbStrategy("s_default_ext", "[\".pdf\"]", 1)));

        String ingestId = resolveIngest(newIngestService(), "PDF");
        ParseStrategyDto queryDto = new ParseStrategyServiceImpl(strategyMapper, fileMapper)
                .resolveByExtension("kb_1", "PDF");
        assertEquals("s_default_ext", ingestId, "摄取口级1：默认+扩展名优先");
        assertEquals(ingestId, queryDto.getId(), "双口径同 (kbId, ext) 同结果");
    }

    @Test
    void 双口径_扩展名命中非默认时同返回命中策略() throws Exception {
        // 默认策略不含该扩展名：两口径同走级2「扩展名命中（非默认）」
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_default_other", "[\".docx\"]", 1),
                kbStrategy("s_ext", "[\".pdf\"]", 0)));

        String ingestId = resolveIngest(newIngestService(), "pdf");
        ParseStrategyDto queryDto = new ParseStrategyServiceImpl(strategyMapper, fileMapper)
                .resolveByExtension("kb_1", "pdf");
        assertEquals("s_ext", ingestId);
        assertEquals(ingestId, queryDto.getId());
    }

    @Test
    void 双口径_全不匹配时同返回默认() throws Exception {
        // 无扩展名命中：两口径同走级3「默认策略（不限扩展名）」
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_first", "[\".docx\"]", 0),
                kbStrategy("s_default", "[\".md\"]", 1)));

        String ingestId = resolveIngest(newIngestService(), "pdf");
        ParseStrategyDto queryDto = new ParseStrategyServiceImpl(strategyMapper, fileMapper)
                .resolveByExtension("kb_1", "pdf");
        assertEquals("s_default", ingestId);
        assertEquals(ingestId, queryDto.getId());
    }

    @Test
    void 双口径_无默认全不匹配时同返回首个() throws Exception {
        // 级4「首个策略」：两口径同返回列表首个
        when(strategyMapper.selectList(any())).thenReturn(List.of(
                kbStrategy("s_first", "[\".docx\"]", 0),
                kbStrategy("s_second", "[\".md\"]", 0)));

        String ingestId = resolveIngest(newIngestService(), "pdf");
        ParseStrategyDto queryDto = new ParseStrategyServiceImpl(strategyMapper, fileMapper)
                .resolveByExtension("kb_1", "pdf");
        assertEquals("s_first", ingestId);
        assertEquals(ingestId, queryDto.getId());
    }

    @Test
    void 双口径_空知识库同返回null() throws Exception {
        // 全无策略：两口径同返回 null（运行时仅用系统默认配置）
        when(strategyMapper.selectList(any())).thenReturn(List.of());

        assertNull(resolveIngest(newIngestService(), "pdf"));
        assertNull(new ParseStrategyServiceImpl(strategyMapper, fileMapper).resolveByExtension("kb_1", "pdf"));
    }
}

package com.fastrag.module.knowledge.service.impl;

import com.fastrag.common.exception.GlobalExceptionHandler;
import com.fastrag.common.response.ApiResponse;
import com.fastrag.module.knowledge.entity.KbChunk;
import com.fastrag.module.knowledge.mapper.KbChunkMapper;
import com.fastrag.module.knowledge.mapper.KbFileMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.knowledge.model.ChunkDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

/**
 * S5 锚定查询现状断言（tdd/source-preview.md §2 S5；kb-core REQ-A01/A02/A03）。
 *
 * <p>API-018 = GET /api/kb/{kbId}/chunks/{id}（ChunkController.getById，@KbAuth viewer 门槛）。
 * 本链零新面——前端高亮/滚动/失败卡片消费的是既有响应语义，此三事实随本测试锁定：</p>
 * <ol>
 *   <li>合法读取 → ChunkDto 三要素（content / pageNumber / title），pageNumber 空值原样透传；</li>
 *   <li>分片不存在 / 跨库 id → RuntimeException → GlobalExceptionHandler 既有通道：
 *       HTTP 200（@ResponseStatus(OK)）+ code 500 + 通用文案「服务异常」（失效索引与已删文件不可区分，现状锁定）；</li>
 *   <li>无 KB 角色 → AccessDeniedException → 403 通道（@KbAuth 切面抛出，GlobalExceptionHandler 既有映射）。</li>
 * </ol>
 * <p>viewer 门槛由 @KbAuth 切面在 web 层执行（fastrag-security 既有实现），此处锁定的是
 * 拒绝异常的响应映射与 service 层存在性/归属校验语义。</p>
 */
@ExtendWith(MockitoExtension.class)
class AnchorQueryStatusTest {

    @Mock
    private KbChunkMapper chunkMapper;

    private ChunkServiceImpl service;
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @BeforeEach
    void setUp() {
        service = new ChunkServiceImpl(chunkMapper,
                org.mockito.Mockito.mock(KbFileMapper.class),
                org.mockito.Mockito.mock(KnowledgeBaseMapper.class),
                org.mockito.Mockito.mock(com.fastrag.module.platform.mapper.ModelRecordMapper.class),
                org.mockito.Mockito.mock(com.fastrag.infra.milvus.MilvusService.class),
                org.mockito.Mockito.mock(com.fastrag.ai.embedding.EmbeddingService.class),
                org.mockito.Mockito.mock(com.fastrag.infra.graph.GraphStore.class),
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class));
    }

    private KbChunk chunk(String id, String kbId, String content, Integer pageNumber, String title) {
        KbChunk c = new KbChunk();
        c.setId(id);
        c.setKbId(kbId);
        c.setFileId("f1");
        c.setContent(content);
        c.setPageNumber(pageNumber);
        c.setTitle(title);
        return c;
    }

    // ========== [锚定] viewer 角色合法读取时 [200 + ChunkDto 三要素] ==========

    @Test
    void 锚定_合法读取时_返回全文页码标题三要素() {
        when(chunkMapper.selectById("c1"))
                .thenReturn(chunk("c1", "kb1", "Anchor paragraph body for preview.", 3, "Section Title"));

        ChunkDto dto = service.getById("kb1", "c1");

        assertEquals("Anchor paragraph body for preview.", dto.getContent());
        assertEquals(3, dto.getPageNumber());
        assertEquals("Section Title", dto.getTitle());
        assertEquals(200, ApiResponse.success(dto).getCode(), "endpoint 统一 200 成功形态");
    }

    // ========== [锚定] 无页码文件的分片时 [pageNumber 空值透传（前端容忍口径）] ==========

    @Test
    void 锚定_无页码分片时_pageNumber空值透传() {
        when(chunkMapper.selectById("c2")).thenReturn(chunk("c2", "kb1", "docx chunk without page.", null, null));

        ChunkDto dto = service.getById("kb1", "c2");

        assertNull(dto.getPageNumber(), "无页码文件pageNumber为空值不报错（REQ-A01）");
        assertNotNull(dto.getContent());
    }

    // ========== [锚定] 分片不存在 / 跨库时 [500 通用文案通道（现状锁定）] ==========

    @Test
    void 锚定_分片不存在时_走500通用文案通道() throws Exception {
        when(chunkMapper.selectById("missing")).thenReturn(null);

        assertThrows(RuntimeException.class, () -> service.getById("kb1", "missing"));

        RuntimeException mapped = new RuntimeException("分片不存在: missing");
        ApiResponse<?> body = handler.handleException(mapped);
        assertEquals(500, body.getCode(), "失效索引业务错误 = HTTP 200 + code 500（现状锁定）");
        assertEquals("服务异常", body.getMessage(), "通用文案——失效原因不可区分（前端合并呈现依据）");
        assertEquals(HttpStatus.OK, okStatus(), "兜底异常映射为 HTTP 200 + body.code（统一返回语义）");
    }

    @Test
    void 锚定_跨库id时_同500通道() {
        when(chunkMapper.selectById("c-other")).thenReturn(chunk("c-other", "kb-other", "other kb chunk.", 1, null));

        assertThrows(RuntimeException.class, () -> service.getById("kb1", "c-other"), "归属校验拒绝跨库 id");
    }

    // ========== [锚定] 文件已删的 chunkId 时 [同 500 通道（不可区分现状再次锁定）] ==========

    @Test
    void 锚定_已删文件残留分片引用时_读取行为与正常分片不可区分() {
        // 现状：getById 只校验分片存在与 kbId 归属，不校验文件删除态——残留引用照常返回
        when(chunkMapper.selectById("c3")).thenReturn(chunk("c3", "kb1", "orphan chunk body.", 1, null));

        ChunkDto dto = service.getById("kb1", "c3");
        assertEquals("orphan chunk body.", dto.getContent(), "分片仍存在 → 与正常读取同通道");

        // 分片已随文件清理 → 与「不存在」同一 500 通道
        when(chunkMapper.selectById("c-gone")).thenReturn(null);
        assertThrows(RuntimeException.class, () -> service.getById("kb1", "c-gone"));
    }

    // ========== [锚定] 无 KB 角色时 [403 通道] ==========

    @Test
    void 锚定_无KB角色拒绝时_403通道() {
        // @KbAuth(viewer) 切面对非成员抛 AccessDeniedException；这里锁定既有 403 响应映射
        ApiResponse<?> body = handler.handleAccessDenied(new AccessDeniedException("无 KB 权限"));

        assertEquals(403, body.getCode(), "前端失败卡片③的依据（REQ-A03）");
        assertEquals(HttpStatus.FORBIDDEN, forbiddenStatus());
    }

    // ========== @ResponseStatus 注解锁定（HTTP 形态不漂移） ==========

    private HttpStatus okStatus() {
        try {
            return handler.getClass()
                    .getMethod("handleException", Exception.class)
                    .getAnnotation(org.springframework.web.bind.annotation.ResponseStatus.class)
                    .value();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpStatus forbiddenStatus() {
        try {
            return handler.getClass()
                    .getMethod("handleAccessDenied", AccessDeniedException.class)
                    .getAnnotation(org.springframework.web.bind.annotation.ResponseStatus.class)
                    .value();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }
}

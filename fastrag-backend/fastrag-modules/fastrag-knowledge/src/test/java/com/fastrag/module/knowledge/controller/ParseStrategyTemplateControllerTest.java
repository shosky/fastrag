package com.fastrag.module.knowledge.controller;

import com.fastrag.common.response.ApiResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 策略模板四分类现状断言（REQ-H12，tdd §5.2 S11）。
 *
 * excel_row 不新增模板：模板列表保持通用文档/PDF 专用/PPT 专用/音视频四项（REQ-B02 决议口径）。
 */
class ParseStrategyTemplateControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void 模板维持四分类且不含excel_row() {
        ApiResponse<?> resp = new ParseStrategyTemplateController().list();

        List<Map<String, Object>> templates = (List<Map<String, Object>>) resp.getData();
        assertEquals(4, templates.size(), "模板恰为四分类");
        List<Object> keys = templates.stream().map(t -> t.get("key")).toList();
        assertTrue(keys.containsAll(List.of("auto", "pdf", "pptx", "media")), "四分类 key 完整");
        templates.forEach(t -> {
            assertNotNull(t.get("name"));
            assertNotNull(t.get("extensions"));
            assertNotNull(t.get("parseMethod"));
            assertNotEquals("excel_row", t.get("key"), "不新增 excel_row 模板");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void auto模板收窄为无专用策略覆盖类型() {
        // REQ-C07（2026-11-30）：auto 模板降为兜底语义——extensions 收窄至 [.md/.txt/.csv]，
        // 描述明示专用策略引导；仅影响新建基线，存量策略不迁移
        ApiResponse<?> resp = new ParseStrategyTemplateController().list();

        List<Map<String, Object>> templates = (List<Map<String, Object>>) resp.getData();
        Map<String, Object> auto = templates.stream()
                .filter(t -> "auto".equals(t.get("key"))).findFirst().orElseThrow();
        assertEquals(List.of(".md", ".txt", ".csv"), auto.get("extensions"), "auto 收窄至无专用策略覆盖类型");
        assertEquals("无专用策略类型使用；pdf/office/音视频请使用对应专用策略", auto.get("description"));
        assertEquals("default", auto.get("parseMethod"));

        // 其余三模板零变更
        Map<String, Object> pdf = templates.stream()
                .filter(t -> "pdf".equals(t.get("key"))).findFirst().orElseThrow();
        assertEquals(List.of(".pdf"), pdf.get("extensions"));
        Map<String, Object> pptx = templates.stream()
                .filter(t -> "pptx".equals(t.get("key"))).findFirst().orElseThrow();
        assertEquals(List.of(".pptx", ".ppt"), pptx.get("extensions"));
        Map<String, Object> media = templates.stream()
                .filter(t -> "media".equals(t.get("key"))).findFirst().orElseThrow();
        assertEquals(14, ((List<?>) media.get("extensions")).size(), "音视频模板扩展名集不变");
    }
}

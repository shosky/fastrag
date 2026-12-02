package com.fastrag.ai.ocr;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * OCR 请求体采样确定性（scan-chunking REQ-SC-H01，2026-12-02 增补）：
 * Chat Completions 请求固定 temperature=0——消除跨次运行的输出形态漂移
 * （真件两次重摄分别为 markdown 表 / 代码围栏 / LaTeX+HTML 三种形态）。
 * 两条 prompt 路径（DeepSeek-OCR 任务式 / 通用 VL 指令式）共用同一请求体构建。
 */
class OcrServiceBodyTest {

    @Test
    void 任务式路径_请求体固定temperature为0() {
        Map<String, Object> body = OcrService.buildRequestBody(
                "deepseek-ai/DeepSeek-OCR", "Convert the document to markdown.", "data:image/jpeg;base64,xxx");
        assertEquals(0.0, ((Number) body.get("temperature")).doubleValue(), "temperature 固定 0（REQ-SC-H01）");
        assertEquals("deepseek-ai/DeepSeek-OCR", body.get("model"));
        assertEquals(4096, ((Number) body.get("max_tokens")).intValue());
    }

    @Test
    void 指令式路径_请求体固定temperature为0() {
        Map<String, Object> body = OcrService.buildRequestBody(
                "some-vl-model", "你是文档 OCR 引擎。请逐字转录图片中的全部文字内容。", "data:image/jpeg;base64,yyy");
        assertEquals(0.0, ((Number) body.get("temperature")).doubleValue(), "temperature 固定 0（REQ-SC-H01）");
    }
}

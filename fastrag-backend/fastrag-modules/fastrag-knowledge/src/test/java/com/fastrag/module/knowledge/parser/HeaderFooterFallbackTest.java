package com.fastrag.module.knowledge.parser;

import com.fastrag.ai.ocr.OcrService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * S3 页眉脚位置兜底（tdd/scan-chunking.md §2 S3；REQ-SC-C01/C02）。
 *
 * <p>公共接口观察：DocumentParser.parse OCR 清理分支——扫描页数 &lt;2（跨页频次法不可用）时启用
 * 12%/87% 位置兜底（与几何链路 stripRowHeaderFooters/inRowEdgeZone 同源口径）；≥2 页维持既有
 * 跨页频次法（兜底不启用，孤行页眉保留为红绿判别面）。OCR 文本经 mock OcrService 合成。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HeaderFooterFallbackTest {

    @Mock
    private OcrService ocrService;

    private DocumentParserImpl parser;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(null, null, null, null, ocrService,
                null, null, new MarkdownSerializer(), null);
    }

    /** N 页空白 PDF（无文字层 → 触发整页 OCR 兜底） */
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

    private ParseResult parse(byte[] pdf, String... ocrTextsPerPage) {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(ocrTextsPerPage[0],
                        java.util.Arrays.copyOfRange(ocrTextsPerPage, 1, ocrTextsPerPage.length));
        return parser.parse(new ByteArrayInputStream(pdf), "pdf", (String) null, (ParseOptions) null);
    }

    private List<String> allNodeTexts(ParseResult r) {
        assertNotNull(r.getNodes(), "应产出节点结构");
        return r.getNodes().stream()
                .map(n -> {
                    if (n.getType() == DocNode.NodeType.HEADING) return n.getTitle();
                    if (n.getType() == DocNode.NodeType.PARAGRAPH) return n.getContent();
                    if (n.getType() == DocNode.NodeType.TABLE) return String.join("|", n.getHeaders());
                    return "";
                })
                .collect(Collectors.toList());
    }

    // ========== [兜底] 单页扫描件时 [页眉脚按位置带剔除]（REQ-SC-C01） ==========

    @Test
    void 兜底_单页扫描件时_页眉脚按位置带剔除() throws Exception {
        // 单页扫描 PDF（现状频次法 n<2 为 no-op），OCR 首行页眉样行、末行页码行
        List<String> lines = List.of(
                "某某集团机密文件", "正文第一段内容。", "正文第二段内容。", "正文第三段内容。", "- 1 -");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> texts = allNodeTexts(r);
        assertEquals(3, texts.size(), () -> "页眉/页码剔除后正文三段: " + texts);
        assertFalse(texts.stream().anyMatch(t -> t.contains("机密文件")), "页眉行被位置兜底剔除（<2 页启用）");
        assertFalse(texts.stream().anyMatch(t -> t.contains("- 1 -")), "页码行剔除");
        assertTrue(texts.contains("正文第一段内容。"));
        assertTrue(texts.contains("正文第三段内容。"));
    }

    // ========== [兜底] 12%/87% 比例带时 [带内样行剔除带外保留]（REQ-SC-C01 同源口径） ==========

    @Test
    void 兜底_比例带时_带内样行剔除带外保留() throws Exception {
        // 30 行 OCR 文本：index 2（顶部 12% 带内）页眉样行、index 27（底部 87% 带内）页脚样行、
        // index 3/26 带外正文行（行序首末 2 行 ∪ 行位比例 12%/87% 同源口径）
        List<String> lines = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            if (i == 2) lines.add("某某集团机密文件");
            else if (i == 27) lines.add("内部资料请勿外传");
            else lines.add("正文内容第" + i + "行。");
        }
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> texts = allNodeTexts(r);
        assertFalse(texts.stream().anyMatch(t -> t.contains("机密文件")), "index 2（(i+1)/n=0.1 ≤ 12% 顶带）样行剔除");
        assertFalse(texts.stream().anyMatch(t -> t.contains("请勿外传")), "index 27（i/n=0.9 ≥ 87% 底带）样行剔除");
        assertTrue(texts.stream().anyMatch(t -> t.contains("正文内容第3行。")), "index 3 带外正文保留");
        assertTrue(texts.stream().anyMatch(t -> t.contains("正文内容第26行。")), "index 26 带外正文保留");
    }

    // ========== [兜底] 带内页码行时 [剔除]（REQ-SC-C01 既有匹配器口径） ==========

    @Test
    void 兜底_带内页码行时_剔除() throws Exception {
        List<String> lines = List.of(
                "第3页", "3/28", "正文一。", "正文二。", "正文三。", "正文四。", "12", "更多内容。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> texts = allNodeTexts(r);
        assertFalse(texts.stream().anyMatch(t -> t.equals("第3页")), "第3页 页码行剔除（isPageNumberLine）");
        assertFalse(texts.stream().anyMatch(t -> t.equals("3/28")), "3/28 页码行剔除");
        assertFalse(texts.stream().anyMatch(t -> t.equals("12")), "纯数字页码行剔除");
        assertTrue(texts.contains("正文一。"), "带内终结符正文行保留");
    }

    // ========== [兜底] 带内显式编号标题时 [豁免不剔]（REQ-SC-C01 design 带内判据补充） ==========

    @Test
    void 兜底_带内显式编号标题时_豁免不剔() throws Exception {
        List<String> lines = List.of(
                "3.1 方法概述", "正文内容一。", "正文内容二。", "正文内容三。", "结尾内容。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> texts = allNodeTexts(r);
        assertTrue(texts.contains("3.1 方法概述"), "边缘带内显式编号标题豁免（标题保护——TITLE_NUMBERED_PATTERN）");
        assertEquals(DocNode.NodeType.HEADING, r.getNodes().get(0).getType(), "编号标题保留为 HEADING 节点");
        assertEquals("3.1 方法概述", r.getNodes().get(0).getTitle());
    }

    // ========== [兜底] 带内有终结符正文行时 [保留]（REQ-SC-C01 design 带内判据补充） ==========

    @Test
    void 兜底_带内有终结符正文行时_保留() throws Exception {
        List<String> lines = List.of(
                "本章介绍扫描件处理流程。", "正文内容一。", "正文内容二。", "正文内容三。", "结尾内容。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> texts = allNodeTexts(r);
        assertTrue(texts.contains("本章介绍扫描件处理流程。"),
                "带内剔除判据 = 页码行 + 无终结标点样行，终结符结尾正文不误删");
    }

    // ========== [回归] 多页扫描件时 [频次法不变兜底不启用]（REQ-SC-C02） ==========

    @Test
    void 回归_多页扫描件时_频次法不变兜底不启用() throws Exception {
        // 双页扫描 PDF：「公司年报」页眉两页重复（频次法剔除）；「仅页 1 的孤行页眉」仅出现一次
        // （频次 1 < 阈值 2 应保留——若兜底误启用会被位置剔除，红绿判别面）
        List<String> page1 = List.of(
                "公司年报", "仅页1的孤行页眉", "第一章 正文开始。", "第一页正文。", "第一页结尾。");
        List<String> page2 = List.of(
                "公司年报", "第二章 正文继续。", "第二页正文。", "第二页结尾。", "补充结尾。");
        byte[] pdf = blankPagesPdf(2);
        ParseResult r = parse(pdf, String.join("\n", page1), String.join("\n", page2));

        List<String> texts = allNodeTexts(r);
        assertFalse(texts.stream().anyMatch(t -> t.equals("公司年报")), "重复页眉被跨页频次法剔除（现状行为）");
        assertTrue(texts.stream().anyMatch(t -> t.contains("仅页1的孤行页眉")),
                "孤行页眉保留（频次 1 < 阈值 2）——≥2 页兜底不启用（REQ-SC-C02）");
        assertTrue(texts.stream().anyMatch(t -> t.contains("第二章")), "页 2 正文保留");
    }
}

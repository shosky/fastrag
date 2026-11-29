package com.fastrag.module.knowledge.parser;

import com.fastrag.ai.ocr.OcrService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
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
 * S2 续行合并（tdd/scan-chunking.md §2 S2；REQ-SC-B01~B04）。
 *
 * <p>公共接口观察：DocumentParser.parse OCR 链路（geometric=false，空白页 &lt;50 字符触发整页 OCR 兜底，
 * OCR 文本经 mock OcrService 合成）。PDFBox 真实例生成测试 PDF；解析断言不 mock 解析器。
 * 现状红绿判别面：OCR 页装配为「全页单节点 \n 连接」，本切片后每个合并组独立成段。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LineJoiningTest {

    @Mock
    private OcrService ocrService;

    private DocumentParserImpl parser;

    @BeforeEach
    void setUp() {
        // parsePdf 仅触达 ocrService 与 markdownSerializer，其余依赖注入 null（LegacyFormatParseTest 同款装配）
        parser = new DocumentParserImpl(null, null, null, null, ocrService,
                null, null, new MarkdownSerializer(), null);
    }

    /** N 页空白 PDF（无文字层 → chars=0 <50 → 触发整页 OCR 兜底） */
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

    /** 文字层 PDF（≥50 字符/页，不走 OCR 兜底；几何链路回归样本） */
    private byte[] textPagePdf(List<String> lines, List<Float> ys) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDType1Font font = new PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                for (int i = 0; i < lines.size(); i++) {
                    cs.beginText();
                    cs.setFont(font, 11);
                    cs.newLineAtOffset(60, ys.get(i));
                    cs.showText(lines.get(i));
                    cs.endText();
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    private ParseResult parse(byte[] pdf, String... ocrTextsPerPage) {
        if (ocrTextsPerPage.length > 0) {
            when(ocrService.recognize(any(byte[].class), anyString(), any()))
                    .thenReturn(ocrTextsPerPage[0], java.util.Arrays.copyOfRange(ocrTextsPerPage, 1, ocrTextsPerPage.length));
        }
        return parser.parse(new ByteArrayInputStream(pdf), "pdf", (String) null, (ParseOptions) null);
    }

    private List<String> paragraphContents(ParseResult r) {
        assertNotNull(r.getNodes(), "应产出节点结构");
        return r.getNodes().stream()
                .filter(n -> n.getType() == DocNode.NodeType.PARAGRAPH)
                .map(DocNode::getContent)
                .collect(Collectors.toList());
    }

    // ========== [合并] 行尾终结符宽集合逐类时 [不并入下一行]（REQ-SC-B01） ==========

    @Test
    void 合并_行尾终结符宽集合逐类时_不并入下一行() throws Exception {
        // 9 行 OCR 文本，行尾分别为 。！？；… ? ! . 各一行 → 每行独立成段（现状为全页单节点 \n 连接）
        List<String> lines = List.of(
                "今天天气不错。", "价格非常合理！", "服务态度很好？", "值得推荐购买；", "任务进度过半…",
                "Well done guys?", "It really works!", "Task is done.", "总结陈词完毕。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> paras = paragraphContents(r);
        assertEquals(9, paras.size(), "9 行应各自成段（每行一 PARAGRAPH，不与前后行拼接）");
        for (int i = 0; i < lines.size(); i++) {
            final int idx = i;
            assertEquals(lines.get(i), paras.get(i), () -> "第 " + idx + " 行应独立成段且内容一致");
            assertFalse(paras.get(i).contains("\n"), "独立段内不应残留 \\n 行连接");
        }
    }

    // ========== [合并] 行尾闭合引号/括号且前字符为终结符时 [不并入]（REQ-SC-B01） ==========

    @Test
    void 合并_闭合引号括号前字符为终结符时_不并入() throws Exception {
        List<String> lines = List.of("他说：“完成。”", "（见第三章。）", "正文另起一行。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> paras = paragraphContents(r);
        assertEquals(3, paras.size(), "闭合标点跟随终结符的行判定完整、独立成段");
        assertEquals("他说：“完成。”", paras.get(0));
        assertEquals("（见第三章。）", paras.get(1));
        assertEquals("正文另起一行。", paras.get(2));
    }

    // ========== [合并] 行尾无终结符时 [并入页内下一行]（REQ-SC-B02） ==========

    @Test
    void 合并_行尾无终结符时_并入页内下一行() throws Exception {
        // 「今天天气」「很好，适合」「外出散步。」三行合并（首尾加终结符行避开页眉脚位置兜底带内剔除）
        List<String> lines = List.of(
                "第一行有句号。", "第二行有问号？", "今天天气", "很好，适合", "外出散步。", "收尾一句。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> paras = paragraphContents(r);
        assertEquals(4, paras.size(), () -> "三行应合并为单一段落: " + paras);
        assertTrue(paras.contains("今天天气很好，适合外出散步。"),
                "中文相邻直拼、无 \\n 行残留: " + paras);
        assertFalse(paras.stream().anyMatch(p -> p.contains("\n")), "合并产物不应残留行连接符");
    }

    // ========== [合并] 段落跨页时 [合并不跨页]（REQ-SC-B02） ==========

    @Test
    void 合并_段落跨页时_合并不跨页() throws Exception {
        // 页 1 中部末行无终结符（页内并入后续行收尾），页 2 首行另起一段
        List<String> page1 = List.of(
                "第一章 开篇。", "背景说明如下。", "第一页的段落末尾", "继续补充说明。", "补充一句。", "收尾。");
        List<String> page2 = List.of("第二页另起一段。");
        byte[] pdf = blankPagesPdf(2);
        ParseResult r = parse(pdf, String.join("\n", page1), String.join("\n", page2));

        List<String> paras = paragraphContents(r);
        assertTrue(paras.contains("第一页的段落末尾继续补充说明。"), "页 1 段页内收尾: " + paras);
        assertTrue(paras.contains("第二页另起一段。"), "页 2 首段以页 2 首行开头");
        assertFalse(paras.stream().anyMatch(p -> p.contains("末尾第二页")),
                "无跨页拼接产物——OCR 合成行页内合并天然免疫跨页误吞的锁定面");
        assertFalse(paras.stream().anyMatch(p -> p.contains("收尾。第二页")), "页 1 末行不得并入页 2 首行");
    }

    // ========== [合并] 英文跨行连字符时 [去连字符无空格拼接]（REQ-SC-B03） ==========

    @Test
    void 合并_英文跨行连字符时_去连字符无空格拼接() throws Exception {
        List<String> lines = List.of(
                "Intro sentence.", "Second sentence.", "This is a docu-", "ment about scanning.",
                "Third sentence.", "Final line.");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        List<String> paras = paragraphContents(r);
        assertTrue(paras.contains("This is a document about scanning."),
                "连字符移除、无空格直拼（连字符优先于 joinSep）: " + paras);
        assertFalse(paras.stream().anyMatch(p -> p.contains("docu-")), "行尾连字符不应残留");
    }

    // ========== [合并] ASCII 字母相邻并入时 [joinSep 补空格]（REQ-SC-B02 design 补充） ==========

    @Test
    void 合并_ASCII字母相邻并入时_joinSep补空格() throws Exception {
        // design Logic joinSep（design 补充条款）：并入边界两侧均为 ASCII 字母/数字 → 补空格拼接
        // （英文行界为词边界断行，需空格还原词间分隔；中文相邻直拼）。tdd S2.6 期望串与其 Given
        // 矛盾之处按 design 规则裁定（断词样本补空格、完整词样本还原词间分隔），见 Deviations。
        List<String> lines = List.of(
                "Intro sentence.", "Second sentence.", "Hello wor", "ld today.",
                "Third sentence.", "Final line.");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));
        List<String> paras = paragraphContents(r);
        assertTrue(paras.contains("Hello wor ld today."),
                "并入边界两侧均为 ASCII 字母 → 补空格拼接（design joinSep）: " + paras);

        List<String> linesWholeWord = List.of(
                "Intro sentence.", "Second sentence.", "Hello", "world today.",
                "Third sentence.", "Final line.");
        ParseResult r2 = parse(blankPagesPdf(1), String.join("\n", linesWholeWord));
        List<String> paras2 = paragraphContents(r2);
        assertTrue(paras2.contains("Hello world today."), "完整词并入补空格还原词间分隔: " + paras2);
    }

    // ========== [合并] 结构行时 [强制断段不吞并]（REQ-SC-B02 design 补充） ==========

    @Test
    void 合并_结构行时_强制断段不吞并() throws Exception {
        // 无终结符正文行后随显式编号标题「2.1 概述」与 Markdown 表格行 → 标题独立 HEADING、表格独立 TABLE
        List<String> lines = List.of(
                "第一章 开篇。", "正文说明如下。", "无终结符的正文开头", "2.1 概述",
                "| 名称 | 数量 |", "| 苹果 | 3 |", "补充一句。", "收尾。");
        byte[] pdf = blankPagesPdf(1);
        ParseResult r = parse(pdf, String.join("\n", lines));

        assertNotNull(r.getNodes());
        DocNode heading = r.getNodes().stream()
                .filter(n -> n.getType() == DocNode.NodeType.HEADING)
                .findFirst().orElse(null);
        assertNotNull(heading, "显式编号标题应独立 HEADING 节点（防标题被吞）");
        assertEquals("2.1 概述", heading.getTitle());
        DocNode table = r.getNodes().stream()
                .filter(n -> n.getType() == DocNode.NodeType.TABLE)
                .findFirst().orElse(null);
        assertNotNull(table, "Markdown 表格应独立 TABLE 节点（防表格被吞）");
        assertEquals(List.of("名称", "数量"), table.getHeaders());
        List<String> paras = paragraphContents(r);
        assertTrue(paras.contains("无终结符的正文开头"), "无终结符正文行独立成段");
        assertFalse(paras.stream().anyMatch(p -> p.contains("正文开头2.1")),
                "标题不入合并（结构行强制断段）");
        assertFalse(paras.stream().anyMatch(p -> p.contains("开头| 名称")),
                "表格行不入合并（结构行强制断段）");
    }

    // ========== [回归] 几何链路时 [续行合并不启用 paraGap 口径不变]（REQ-SC-B04） ==========

    @Test
    void 回归_几何链路时_续行合并不启用paraGap口径不变() throws Exception {
        // 文字层 PDF（≥50 字符/页）：两行无终结符文本行距小于 paraGap（应按现状 \n 累积同段），
        // 与远距行形成段落断点（paraGap 间距分段既有口径）
        List<String> lines = List.of(
                "This paragraph line one has no terminator",
                "and line two continues the same paragraph",
                "A distant line forms a new paragraph here.",
                "Closing line content.");
        // y 布局（用户空间 y 向上）：上两行相邻（间隙 ~6pt < paraGap），下两行相邻，两组间距 ~130pt > paraGap
        List<Float> ys = List.of(742f, 724f, 600f, 582f);
        byte[] pdf = textPagePdf(lines, ys);
        ParseResult r = parse(pdf);

        List<String> paras = paragraphContents(r);
        assertEquals(2, paras.size(), () -> "几何链路按 paraGap 间距分段（现状口径）: " + paras);
        // 上两行（无终结符相邻行）按几何口径 \n 累积同段——若续行合并误入几何链路则 \n 消失
        String topPair = paras.stream().filter(p -> p.contains("line one")).findFirst().orElse("");
        assertTrue(topPair.contains("\n"), "几何链路段内行保留 \\n 行结构（续行合并不启用）");
        assertTrue(paras.stream().anyMatch(p -> p.contains("distant line")), "远距行独立成段（paraGap 口径不变）");
    }
}

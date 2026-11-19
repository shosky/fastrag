package com.fastrag.module.knowledge.parser;

import com.fastrag.module.knowledge.parser.DocNode.NodeType;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DOCX 视觉标题推断测试：无 heading 样式时，按排版特征识别「手动加粗/强模式」章节标题
 * （中文业务文档普遍手动加粗正文当标题，不推断则结构感知切分拿不到任何结构）。
 * 三条命中路径（第X部分 / 中文序号+顿号 / 加粗形态）+ 两条守卫（句末标点、正文不误判）。
 */
class DocxHeadingInferenceTest {

    private final DocumentParserImpl parser = new DocumentParserImpl(
            null, null, null, null, null, null, null, new MarkdownSerializer(), null);

    private void para(XWPFDocument doc, String text, boolean bold) {
        XWPFParagraph p = doc.createParagraph();
        XWPFRun r = p.createRun();
        r.setText(text);
        if (bold) r.setBold(true);
    }

    /** 构造无任何 heading 样式的业务文档（混合四类段落） */
    private ParseResult parseDoc() throws Exception {
        try (XWPFDocument doc = new XWPFDocument()) {
            para(doc, "第一部分：小微ICT业务介绍", false);          // A 强文本模式（无需加粗）→ H1
            para(doc, "本部分介绍小微 ICT 的定义、业务内容与营销方法。", false); // 正文（句末标点守卫）
            para(doc, "小微 ICT 定义", true);                       // B 加粗形态 → H2
            para(doc, "项目金额≤50 万，基于网络环境为客户延伸提供轻量级标准一体化服务。", false);
            para(doc, "第一部分主要讲了营销六步法的要点和案例。", false);        // 伪正文（无冒号 + 句末标点）→ 不误判
            para(doc, "重要提示：请仔细核对信息。", true);               // 加粗但句末标点 → 不误判
            para(doc, "一、全光组网标准礼包", false);                 // A 中文序号+顿号 → H2
            para(doc, "适用场景：1主1-4从及以下或面积小于300平米", true);     // 加粗标签标题 → H2
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            return parser.parse(new ByteArrayInputStream(bos.toByteArray()), "docx", null);
        }
    }

    @Test
    void 无样式文档的视觉标题被推断为HEADING() throws Exception {
        List<DocNode> headings = parseDoc().getNodes().stream()
                .filter(n -> n.getType() == NodeType.HEADING).toList();

        assertEquals(4, headings.size(), "应推断出 4 个视觉标题");
        assertEquals("第一部分：小微ICT业务介绍", headings.get(0).getTitle());
        assertEquals(1, headings.get(0).getLevel(), "第X部分 → H1");
        assertEquals("小微 ICT 定义", headings.get(1).getTitle());
        assertEquals(2, headings.get(1).getLevel(), "加粗形态 → H2");
        assertEquals("一、全光组网标准礼包", headings.get(2).getTitle());
        assertEquals(2, headings.get(2).getLevel(), "中文序号+顿号 → H2");
        assertEquals("适用场景：1主1-4从及以下或面积小于300平米", headings.get(3).getTitle());
    }

    @Test
    void 中文样式名标题被识别且抑制视觉误报() throws Exception {
        try (XWPFDocument doc = new XWPFDocument()) {
            // WPS/中文文档样式名「标题 1/标题 2」（不含 heading 字样）
            XWPFParagraph h1 = doc.createParagraph();
            h1.setStyle("标题 1");
            h1.createRun().setText("第一部分：概述");
            XWPFParagraph h2 = doc.createParagraph();
            h2.setStyle("标题 2");
            h2.createRun().setText("一、背景");
            // 加粗标签（正式标题已存在）→ 视觉推断被抑制 → 不误报
            para(doc, "特点：轻定制延伸服务", true);
            para(doc, "正文内容。", false);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            ParseResult r = parser.parse(new ByteArrayInputStream(bos.toByteArray()), "docx", null);
            List<DocNode> headings = r.getNodes().stream()
                    .filter(n -> n.getType() == NodeType.HEADING).toList();
            assertEquals(2, headings.size(), "中文样式名标题识别 + 视觉推断抑制");
            assertEquals("第一部分：概述", headings.get(0).getTitle());
            assertEquals(1, headings.get(0).getLevel(), "标题 1 → H1");
            assertEquals("一、背景", headings.get(1).getTitle());
            assertEquals(2, headings.get(1).getLevel(), "标题 2 → H2");
        }
    }

    @Test
    void 大纲级别标题被识别且抑制视觉误报() throws Exception {
        try (XWPFDocument doc = new XWPFDocument()) {
            // 大纲级别标题（无 heading 样式）：导航窗格同源
            XWPFParagraph h = doc.createParagraph();
            h.createRun().setText("第一部分：小微ICT标准化产品包介绍");
            if (h.getCTP().getPPr() == null) h.getCTP().addNewPPr();
            h.getCTP().getPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ZERO);
            // 加粗标签（无大纲级别）→ 文档存在正式标题时视觉推断被抑制 → 不误报
            para(doc, "适用场景：1主1-4从及以下", true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            ParseResult r = parser.parse(new ByteArrayInputStream(bos.toByteArray()), "docx", null);
            List<DocNode> headings = r.getNodes().stream()
                    .filter(n -> n.getType() == NodeType.HEADING).toList();
            assertEquals(1, headings.size(), "大纲级别标题识别 + 正式标题存在时抑制视觉推断");
            assertEquals("第一部分：小微ICT标准化产品包介绍", headings.get(0).getTitle());
            assertEquals(1, headings.get(0).getLevel());
        }
    }

    @Test
    void 守卫_句末标点与伪正文不误判为标题() throws Exception {
        List<DocNode> paragraphs = parseDoc().getNodes().stream()
                .filter(n -> n.getType() == NodeType.PARAGRAPH).toList();

        List<String> texts = paragraphs.stream().map(DocNode::getContent).toList();
        assertTrue(texts.stream().anyMatch(t -> t.contains("本部分介绍小微 ICT 的定义")), "句末标点正文保持 PARAGRAPH");
        assertTrue(texts.stream().anyMatch(t -> t.contains("第一部分主要讲了营销六步法")), "无冒号伪正文保持 PARAGRAPH");
        assertTrue(texts.stream().anyMatch(t -> t.contains("重要提示：请仔细核对信息")), "句末标点加粗段保持 PARAGRAPH");
        assertTrue(texts.stream().anyMatch(t -> t.contains("项目金额≤50 万")), "加粗标题后的正文保持 PARAGRAPH");
    }
}

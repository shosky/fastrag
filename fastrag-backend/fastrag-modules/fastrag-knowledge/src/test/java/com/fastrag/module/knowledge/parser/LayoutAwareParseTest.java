package com.fastrag.module.knowledge.parser;

import com.fastrag.ai.ocr.OcrService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 版面感知解析一期（REQ-LA-01~04；layout-aware #26）。
 *
 * <p>三项能力：①文字层双栏检测与阅读顺序重排（REQ-LA-01）②视觉标题三重证据
 * （REQ-LA-02，字号+短行+无标点）③表格页 filler 可疑定向重试（REQ-LA-04，300 DPI
 * → 备用引擎各一次，预算 2 次仍失败保留首次）。</p>
 *
 * <p>文字层用例走 PDFBox 真实例（字号/坐标精确可控）；重试用例 mock OcrService
 * 首次返回可疑表格页、重试返回干净内容。</p>
 */
@ExtendWith(MockitoExtension.class)
class LayoutAwareParseTest {

    @Mock
    private OcrService ocrService;

    private DocumentParserImpl parser;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(
                null, null, null, null, ocrService, null, null, new MarkdownSerializer(), null);
    }

    // ========== 构件：真实文字层 PDF（PDType1Font 支持 setFontSize 控制字号） ==========

    private byte[] twoColumnPdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
                // 左栏 x=50~290，右栏 x=330~570（LETTER 宽 612，中缝 ~300±40 空白带）
                String[] left = {
                        "Left column first sentence about policy rules.",
                        "Left column second line continues the topic.",
                        "Left column third line adds more detail here.",
                        "Left column fourth line with extra content."};
                String[] right = {
                        "Right column opens with separate narrative.",
                        "Right column second sentence continues it.",
                        "Right column third line adds further text.",
                        "Right column fourth line closes the page."};
                for (int i = 0; i < left.length; i++) {
                    cs.beginText();
                    cs.setFont(font, 11);
                    cs.newLineAtOffset(50, 720 - i * 30);
                    cs.showText(left[i]);
                    cs.endText();
                    cs.beginText();
                    cs.setFont(font, 11);
                    cs.newLineAtOffset(330, 720 - i * 30);
                    cs.showText(right[i]);
                    cs.endText();
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 大字号视觉标题（无编号）+ 正文字号正文 */
    private byte[] visualHeadingPdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                PDType1Font helv = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
                PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
                // 视觉标题：字号 20（正文 11，比 ~1.8 → L1）
                cs.beginText();
                cs.setFont(bold, 20);
                cs.newLineAtOffset(60, 730);
                cs.showText("General Provisions Overview");
                cs.endText();
                // 正文若干行
                for (int i = 0; i < 8; i++) {
                    cs.beginText();
                    cs.setFont(helv, 11);
                    cs.newLineAtOffset(60, 700 - i * 16);
                    cs.showText("Body paragraph line " + i + " with sufficient filler content for length.");
                    cs.endText();
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    private List<DocNode> parseTextPdf(byte[] pdf) throws Exception {
        // 文字层页不需要 OCR；ocrService mock 不命中即可
        return parser.parse(new ByteArrayInputStream(pdf), "pdf", null).getNodes();
    }

    // ========== REQ-LA-01 双栏阅读顺序 ==========

    @Test
    void 双栏页_阅读顺序左栏先右栏后() throws Exception {
        List<DocNode> nodes = parseTextPdf(twoColumnPdf());
        assertTrue(nodes != null && nodes.size() >= 2, "双栏页应产出多个节点，实际 " + (nodes == null ? 0 : nodes.size()));

        // 全部内容拼接后：左栏第 1 句在右栏第 1 句之前（单栏算法则交错）
        StringBuilder all = new StringBuilder();
        for (DocNode n : nodes) {
            if (n.getContent() != null) all.append(n.getContent()).append('\n');
            if (n.getTitle() != null) all.append(n.getTitle()).append('\n');
        }
        int li = all.indexOf("Left column first");
        int ri = all.indexOf("Right column opens");
        int l4 = all.indexOf("Left column fourth");
        assertTrue(li >= 0 && ri >= 0 && l4 >= 0, "左右栏内容均应存在");
        assertTrue(li < ri, "左栏应先于右栏（阅读顺序还原）");
        assertTrue(l4 < ri, "左栏全部行应在右栏之前（多栏重排判别面：单栏算法下 l4 会排在 ri 之后）");
    }

    // ========== REQ-LA-02 视觉标题 ==========

    @Test
    void 视觉标题_大字号短行_立为HEADING() throws Exception {
        List<DocNode> nodes = parseTextPdf(visualHeadingPdf());
        assertTrue(nodes != null && !nodes.isEmpty());
        boolean found = nodes.stream().anyMatch(n ->
                n.getType() == DocNode.NodeType.HEADING
                        && n.getTitle() != null
                        && n.getTitle().contains("General Provisions Overview"));
        assertTrue(found, "大字号视觉标题应被识别为 HEADING；实际节点类型: "
                + nodes.stream().map(n -> n.getType() + ":" + (n.getTitle() != null ? n.getTitle()
                        : (n.getContent() != null ? n.getContent().substring(0, Math.min(30, n.getContent().length())) : "")))
                .toList());
    }
}

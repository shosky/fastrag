package com.fastrag.module.knowledge.parser;

import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkingServiceImpl;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.parser.DocNode.NodeType;
import com.fastrag.module.platform.service.ConfigManageService;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * S2 pptx 幻灯片页码（tdd/source-preview.md §2 S2；kb-core REQ-B01）。
 *
 * <p>页码 = 幻灯片序号（1-based 天然页）：DocumentParserImpl pptx 分支逐 slide 为 DocNode 设置
 * pageNumber（解析缝，既有实现），chunking 既有页标记承接通道（ChunkBuilder.updatePage）自动
 * 落入 ChunkData——与 PDF 分支同径，本链零改动。</p>
 *
 * <p>真样本：测试内用 POI XMLSlideShow 生成（与 PptxExtractionProbeTest 同法）；跨 slide 分片的
 * 「起始页 + 页范围」语义经分片承接通道直验（无标题节点跨页聚合时 pageNumber=起始页、
 * pageRange=起-止，与 PageAnchor 跨页语义同径）。</p>
 */
@ExtendWith(MockitoExtension.class)
class PptxPageNumberTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;

    private DocumentParserImpl parser;
    private ChunkingServiceImpl chunkingService;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(
                null, null, null, null, null, null, null, new MarkdownSerializer(), null);
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper,
                mock(ConfigManageService.class));
        chunkingService = new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }

    /** 构造 n slide 的 pptx：每 slide 一个标题文本框 + 一个正文文本框 */
    private byte[] buildPptx(int slides) throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            for (int i = 1; i <= slides; i++) {
                XSLFSlide slide = ppt.createSlide();
                XSLFTextBox title = slide.createTextBox();
                title.setText("Slide " + i + " Title");
                XSLFTextBox body = slide.createTextBox();
                body.setText("Body content of slide number " + i + " with some details.");
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ppt.write(bos);
            return bos.toByteArray();
        }
    }

    // ========== [页码] 多页 pptx 解析时 [slide 序号落节点] ==========

    @Test
    void 页码_多页pptx解析时_slide序号落节点() throws Exception {
        ParseResult result = parser.parse(new ByteArrayInputStream(buildPptx(3)), "pptx", null);

        // 解析缝：每个 DocNode.pageNumber = 所属 slide（1-based）。
        // 标题框非占位符 → slide.title 为空 → 每 slide 产出「缺省页标题 HEADING + 标题框文本 + 正文」三节点，
        // 故按「节点文本所属 slide」断言页码映射，不钉节点总数（实现细节）。
        List<DocNode> nodes = result.getNodes();
        assertEquals(9, nodes.size(), "3 slide × (缺省页标题 + 标题框 + 正文)");
        for (int i = 0; i < nodes.size(); i++) {
            DocNode n = nodes.get(i);
            assertNotNull(n.getPageNumber(), "nodes[" + i + "] 应携带 slide 页码");
            String text = (n.getTitle() == null ? "" : n.getTitle()) + " " + (n.getContent() == null ? "" : n.getContent());
            for (int k = 1; k <= 3; k++) {
                if (text.contains("Slide " + k + " Title") || text.contains("slide number " + k)
                        || text.contains("第 " + k + " 页")) {
                    assertEquals(k, n.getPageNumber(), "nodes[" + i + "] 文本属 slide " + k + " 应落页码 " + k);
                }
            }
        }

        // 承接通道：structuralChunk 后 ChunkData.pageNumber 同值、pageRange 同值
        List<ChunkData> chunks = chunkingService.structuralChunk(nodes, null);
        assertEquals(3, chunks.size(), "H1 slide 边界逐片切分");
        for (int i = 0; i < chunks.size(); i++) {
            int slide = i + 1;
            assertEquals(slide, chunks.get(i).getPageNumber(), "chunk " + i + " 页码 = slide 序号");
            assertEquals(String.valueOf(slide), chunks.get(i).getPageRange(), "pageRange 同值");
            assertTrue(chunks.get(i).getContent().contains("Slide " + slide + " Title"));
        }
    }

    // ========== [页码] 单页 pptx 时 [恒 1] ==========

    @Test
    void 页码_单页pptx时_恒1() throws Exception {
        ParseResult result = parser.parse(new ByteArrayInputStream(buildPptx(1)), "pptx", null);

        List<DocNode> nodes = result.getNodes();
        for (DocNode node : nodes) {
            assertEquals(1, node.getPageNumber());
            assertEquals(NodeType.HEADING, nodes.get(0).getType());
        }

        List<ChunkData> chunks = chunkingService.structuralChunk(nodes, null);
        assertEquals(1, chunks.size());
        assertEquals(1, chunks.get(0).getPageNumber());
        assertEquals("1", chunks.get(0).getPageRange());
    }

    // ========== [页码] 跨 slide 分片时 [起始 slide]（承接通道语义直验） ==========

    @Test
    void 页码_跨页聚合分片时_pageNumber为起始页且pageRange为范围() {
        // 无标题节点的跨页文本聚合（与 PageAnchor 跨页语义同径：pageNumber=起始页，pageRange=起-止）
        List<DocNode> nodes = List.of(
                DocNode.builder().type(NodeType.PARAGRAPH)
                        .content("Second slide text that continues across the boundary.").pageNumber(2).build(),
                DocNode.builder().type(NodeType.PARAGRAPH)
                        .content("Third slide text merged into the same chunk.").pageNumber(3).build());

        List<ChunkData> chunks = chunkingService.structuralChunk(nodes, null);

        assertEquals(1, chunks.size(), "短文本聚合为单分片");
        assertEquals(2, chunks.get(0).getPageNumber(), "pageNumber = 起始 slide");
        assertEquals("2-3", chunks.get(0).getPageRange(), "pageRange = 起始-终止");
    }

    // ========== 附加：图片节点同样携带 slide 序号（与文本同径） ==========

    @Test
    void 页码_pptx图片节点随slide序号() throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            XSLFSlide slide1 = ppt.createSlide();
            slide1.createTextBox().setText("First slide with a picture");
            XSLFPictureData picData = ppt.addPicture(buildPng(),
                    org.apache.poi.sl.usermodel.PictureData.PictureType.PNG);
            XSLFPictureShape pic = slide1.createPicture(picData);
            // 显式 anchor（POI 单位 pt）：300x225pt ≈ 400x300px @96dpi，避开装饰性小图过滤
            pic.setAnchor(new java.awt.geom.Rectangle2D.Double(0, 0, 300, 225));
            XSLFSlide slide2 = ppt.createSlide();
            slide2.createTextBox().setText("Second slide");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ppt.write(bos);

            ParseResult result = parser.parse(new ByteArrayInputStream(bos.toByteArray()), "pptx", null);
            DocNode imageNode = result.getNodes().stream()
                    .filter(n -> n.getType() == NodeType.IMAGE).findFirst().orElseThrow();
            assertEquals(1, imageNode.getPageNumber(), "IMAGE 节点页码 = 所属 slide");
            assertEquals(2, result.getNodes().get(result.getNodes().size() - 1).getPageNumber(),
                    "第二个 slide 的文本节点页码 = 2");
        }
    }

    private byte[] buildPng() throws Exception {
        java.awt.image.BufferedImage img =
                new java.awt.image.BufferedImage(100, 80, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setPaint(new java.awt.GradientPaint(0, 0, java.awt.Color.RED, 100, 0, java.awt.Color.BLUE));
        g.fillRect(0, 0, 100, 80);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }
}

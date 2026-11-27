package com.fastrag.module.knowledge.parser;

import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkingServiceImpl;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocNode.NodeType;
import com.fastrag.module.platform.service.ConfigManageService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3 页码回归族（tdd/source-preview.md §2 S3；kb-core REQ-B04/B05）。
 *
 * <p>PDF 页标记行为零漂移（回归基线）；md/txt 无页概念格式页码恒空（REQ-B05——历史规则分片路径
 * 曾恒填 1，按 REQ-B05 修正为空）；excel_row 以 Sheet 序号占位 pageNumber 的既有行为不变。</p>
 */
@ExtendWith(MockitoExtension.class)
class PageNumberRegressionTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;

    @Mock
    private ConfigManageService configService;

    private DocumentParserImpl parser;
    private ChunkingServiceImpl chunkingService;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(
                null, null, null, null, null, null, null, new MarkdownSerializer(), null);
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        chunkingService = new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }

    // ========== 构件 ==========

    private static final PDType1Font HELVETICA = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    private static final PDType1Font HELVETICA_BOLD = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);

    private byte[] twoPagePdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            writePage(doc, "Quarter One Overview",
                    "First quarter revenue marker-Q1 headline. "
                            + "Steady regional growth narrative filler text for volume. ".repeat(16).trim());
            writePage(doc, "Quarter Two Overview",
                    "Second quarter costs marker-Q2 headline. "
                            + "Declining cost trend narrative filler text for volume. ".repeat(16).trim());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    private void writePage(PDDocument doc, String heading, String body) throws Exception {
        PDPage page = new PDPage(PDRectangle.LETTER);
        doc.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.beginText();
            cs.setFont(HELVETICA_BOLD, 13);
            cs.newLineAtOffset(60, 720);
            cs.showText(heading);
            cs.endText();
            cs.beginText();
            cs.setFont(HELVETICA, 11);
            cs.newLineAtOffset(60, 690);
            cs.showText(body);
            cs.endText();
        }
    }

    private byte[] buildXlsxWithTwoSheets() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet s1 = wb.createSheet("主表");
            Row h1 = s1.createRow(0);
            h1.createCell(0).setCellValue("表头A");
            h1.createCell(1).setCellValue("表头B");
            for (int i = 1; i <= 3; i++) {
                Row r = s1.createRow(i);
                r.createCell(0).setCellValue("值" + i);
                r.createCell(1).setCellValue("n" + i);
            }
            Sheet s2 = wb.createSheet("副表");
            Row h2 = s2.createRow(0);
            h2.createCell(0).setCellValue("副表头");
            s2.createRow(1).createCell(0).setCellValue("副值");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    // ========== [回归] PDF 分片页码时 [与既有行为逐字段一致]（REQ-B04 基线） ==========

    @Test
    void 回归_PDF分片页码时_与既有行为逐字段一致() throws Exception {
        ParseResult result = parser.parse(new ByteArrayInputStream(twoPagePdf()), "pdf", null);

        List<ChunkData> chunks = chunkingService.structuralChunk(result.getNodes(), null);

        assertTrue(chunks.size() >= 2, "两页各自成片");
        List<ChunkData> pageOne = chunks.stream()
                .filter(c -> c.getContent().contains("marker-Q1")).toList();
        List<ChunkData> pageTwo = chunks.stream()
                .filter(c -> c.getContent().contains("marker-Q2")).toList();
        assertEquals(1, pageOne.size());
        assertEquals(1, pageTwo.size());
        // 逐字段回归断言：pageNumber/pageRange 与基线一致（页码 = 所属页，单页 pageRange 同值）
        assertEquals(1, pageOne.get(0).getPageNumber());
        assertEquals("1", pageOne.get(0).getPageRange());
        assertEquals(2, pageTwo.get(0).getPageNumber());
        assertEquals("2", pageTwo.get(0).getPageRange());
        // 全部 chunk 页码非空且落在 {1,2}
        for (ChunkData c : chunks) {
            assertTrue(c.getPageNumber() != null && (c.getPageNumber() == 1 || c.getPageNumber() == 2),
                    () -> "chunk page=" + c.getPageNumber());
        }
    }

    // ========== [回归] md/txt 分片时 [页码恒空]（REQ-B05） ==========

    @Test
    void 回归_md与txt分片时_页码恒空() throws Exception {
        String markdown = "## 标题一\n\n这是第一段正文内容，包含足够多的字以便形成独立分片。\n\n"
                + "## 标题二\n\n这是第二段正文内容，同样有足够多的字以便形成独立分片。";
        ParseResult result = parser.parse(
                new ByteArrayInputStream(markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "md", null);
        assertTrue(result.getNodes() == null || result.getNodes().isEmpty(), "md 走纯文本路径无节点");

        List<ChunkData> chunks = chunkingService.chunk(result.getText(), (String) null);
        assertTrue(chunks.size() >= 1);
        for (ChunkData c : chunks) {
            assertNull(c.getPageNumber(), "md 分片页码恒空（REQ-B05），实际 " + c.getPageNumber());
            assertNull(c.getPageRange(), "md 分片页码范围恒空，实际 " + c.getPageRange());
        }

        // txt 同径
        ParseResult txt = parser.parse(
                new ByteArrayInputStream("plain text body content for txt regression.".getBytes()), "txt", null);
        List<ChunkData> txtChunks = chunkingService.chunk(txt.getText(), (String) null);
        for (ChunkData c : txtChunks) {
            assertNull(c.getPageNumber(), "txt 分片页码恒空（REQ-B05）");
            assertNull(c.getPageRange());
        }
    }

    // ========== [回归] excel_row 分片时 [Sheet 序号占位不变]（REQ-B05） ==========

    @Test
    void 回归_excelRow分片时_Sheet序号占位不变() throws Exception {
        List<DocNode> nodes = parseExcelRowNodes(buildXlsxWithTwoSheets());

        // 解析缝现状：切片 TABLE 节点 pageNumber = Sheet 序号
        List<DocNode> tables = nodes.stream().filter(n -> n.getType() == NodeType.TABLE).toList();
        assertEquals(2, tables.size(), "主表 3 行一片 + 副表 1 行一片");
        assertEquals(1, tables.get(0).getPageNumber());
        assertEquals(2, tables.get(1).getPageNumber());

        // 承接：excel_row 分片模式一节点一分片，ChunkData.pageNumber = Sheet 序号（既有行为原样）
        List<ChunkData> chunks = chunkingServiceWithExcelRow().structuralChunk(nodes, "strat-1");
        assertEquals(2, chunks.size());
        assertEquals(1, chunks.get(0).getPageNumber());
        assertEquals("1", chunks.get(0).getPageRange());
        assertEquals(2, chunks.get(1).getPageNumber());
        assertEquals("2", chunks.get(1).getPageRange());
    }

    /** 双 Sheet excel_row 解析（显式表头 1 行、切分起始 2 行；与 ExcelRowSliceParseTest 同法） */
    private List<DocNode> parseExcelRowNodes(byte[] xlsx) throws Exception {
        ParseStrategyConfig.ExcelRow er = new ParseStrategyConfig.ExcelRow();
        er.setHeaderStartRow(1);
        er.setHeaderEndRow(1);
        er.setSliceStartRow(2);
        er.setRowsPerSlice(10);
        return parser.parseExcelContent(new ByteArrayInputStream(xlsx), null, null, null, er);
    }

    /** strategy=excel_row 的分片配置（mock resolver 返回，避免依赖库内策略） */
    private ChunkingServiceImpl chunkingServiceWithExcelRow() {
        StrategyConfigResolver resolver = mock(StrategyConfigResolver.class);
        ParseStrategyConfig config = new ParseStrategyConfig();
        config.getChunk().setStrategy("excel_row");
        ParseStrategyConfig.ExcelRow er = new ParseStrategyConfig.ExcelRow();
        er.setHeaderStartRow(1);
        er.setHeaderEndRow(1);
        er.setSliceStartRow(2);
        er.setRowsPerSlice(10);
        config.getChunk().setExcelRow(er);
        when(resolver.resolve((String) any())).thenReturn(config);
        return new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }
}

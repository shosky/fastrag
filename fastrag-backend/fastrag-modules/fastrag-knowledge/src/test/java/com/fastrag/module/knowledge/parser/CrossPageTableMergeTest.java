package com.fastrag.module.knowledge.parser;

import com.fastrag.ai.ocr.OcrService;
import com.fastrag.module.knowledge.chunking.ChunkData;
import com.fastrag.module.knowledge.chunking.ChunkingServiceImpl;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.parser.DocNode.NodeType;
import com.fastrag.module.platform.service.ConfigManageService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 跨页续表合并 + 表格行豁免页眉脚清理（chunk-management REQ-CT-05）。
 *
 * <p>生产背景（2026-11-29 鲜活农产品通知，通用文档策略）：附件对照表跨 3~4 页，每页各自成片且各带一份
 * 重复表头；同一张表被切成多片，检索命中后拿不到全表。业界续表判定三要素（页相邻 + 两表之间仅隔
 * 页眉页脚 + 列数一致）+ 扫描件 OCR 续页重复表头的强信号。</p>
 *
 * <p>前置障碍：续表的表头与分隔行每页都在页首区，三条页眉脚清理路径（几何频次 / OCR 多页频次 /
 * OCR 单页位置兜底）都会把它们当页眉剥掉——表头一旦被剥，续表判定无从谈起，且表头被数据行顶替。</p>
 *
 * <p>反馈环：空白页真 PDF（强制 OCR 兜底）+ OcrService mock，全管线真执行，仅 mock OCR 外部缝。</p>
 */
@ExtendWith(MockitoExtension.class)
class CrossPageTableMergeTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;

    @Mock
    private ConfigManageService configService;

    @Mock
    private OcrService ocrService;

    private DocumentParserImpl parser;
    private ChunkingServiceImpl chunkingService;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(
                null, null, null, null, ocrService, null, null, new MarkdownSerializer(), null);
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        chunkingService = new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }

    // ========== 构件 ==========

    private static final String HEADER = "| 类别 | 品种名称 | 别名 |";
    private static final String SEP = "| --- | --- | --- |";

    private static String row(String a, String b, String c) {
        return "| " + a + " | " + b + " | " + c + " |";
    }

    private static String page(String... lines) {
        return String.join("\n", lines);
    }

    /** 空白页（无文字层 → 每页走 OCR 兜底） */
    private byte[] blankPdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) {
                doc.addPage(new PDPage());
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    private ParseResult parse(String... ocrPages) throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(ocrPages[0], java.util.Arrays.copyOfRange(ocrPages, 1, ocrPages.length));
        return parser.parse(new ByteArrayInputStream(blankPdf(ocrPages.length)), "pdf", null);
    }

    private static long tableCount(List<DocNode> nodes) {
        return nodes.stream().filter(n -> n.getType() == NodeType.TABLE).count();
    }

    // ========== 续表合并 ==========

    @Test
    void 续表_五页同表头_合并为一张表_页码范围跨页() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜"), row("甘蓝类", "菜花", "花菜")),
                page(HEADER, SEP, row("根菜类", "萝卜", "菜头"), row("绿叶菜类", "芹菜", "药芹")),
                page(HEADER, SEP, row("葱蒜类", "大蒜", "蒜头"), row("茄果类", "茄子", "落苏")),
                page(HEADER, SEP, row("豆类", "蚕豆", "胡豆"), row("瓜类", "黄瓜", "青瓜")),
                page(HEADER, SEP, row("水生蔬菜", "莲藕", "藕"), row("食用菌", "香菇", "冬菇")));

        List<DocNode> nodes = r.getNodes();
        assertEquals(1, tableCount(nodes), "五页续表应合并为一张表，实际 " + tableCount(nodes));
        DocNode table = nodes.get(nodes.size() - 1);
        assertEquals(List.of("类别", "品种名称", "别名"), table.getHeaders(), "保留首页表头");
        assertEquals(10, table.getRows().size(), "续页行全部并入、重复表头不重复");
        assertEquals(1, table.getPageNumber(), "合并表首页");
        assertEquals(5, table.getPageEnd(), "合并表末页（跨页溯源）");

        List<ChunkData> chunks = chunkingService.structuralChunk(nodes, null);
        assertEquals(1, chunks.size(), "整表一片");
        assertEquals("table", chunks.get(0).getChunkType());
        assertEquals("1-5", chunks.get(0).getPageRange(), "分片 pageRange 覆盖全跨页范围");
        assertEquals(1, chunks.get(0).getPageNumber());
    }

    @Test
    void 表头不一致_同列数_不合并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page("| 姓名 | 数量 | 单价 |", SEP, row("苹果", "3", "5元")));

        assertEquals(2, tableCount(r.getNodes()), "同列数但表头不同是两张表，不得误并");
        assertNull(r.getNodes().get(r.getNodes().size() - 1).getPageEnd(), "未合并的表无末页");
    }

    @Test
    void 同页相邻两表_不合并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜"), "上表结束。", HEADER, SEP, row("甘蓝类", "菜花", "花菜")));

        assertEquals(2, tableCount(r.getNodes()), "同页内的两张表不是跨页续表");
    }

    @Test
    void 两表之间隔正文_不合并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page("第二张表说明如下。", HEADER, SEP, row("甘蓝类", "菜花", "花菜")));

        assertEquals(2, tableCount(r.getNodes()), "两表之间有正文相隔，不是续表");
    }

    @Test
    void 合并后超整片阈值_行组切分且每片带表头() throws Exception {
        String[] body = new String[70];
        for (int i = 0; i < body.length; i++) {
            body[i] = row("类别" + i, "品种名称很长的一个例子用于撑大长度" + i, "别名一、别名二、别名三、别名四");
        }
        ParseResult r = parse(page(HEADER, SEP, String.join("\n", body)), page(HEADER, SEP, String.join("\n", body)));

        List<DocNode> nodes = r.getNodes();
        assertEquals(1, tableCount(nodes), "先合并为一张表");
        assertEquals(140, nodes.get(0).getRows().size());

        List<ChunkData> chunks = chunkingService.structuralChunk(nodes, null);
        assertTrue(chunks.size() >= 2, "超 tableKeepWholeChars 的合并表应行组切分，实际 " + chunks.size() + " 片");
        int totalRows = 0;
        for (ChunkData c : chunks) {
            assertEquals("table", c.getChunkType());
            assertTrue(c.getContent().contains("类别") && c.getContent().contains("品种名称"),
                    "每个行组分片都应带表头: " + c.getContent());
            totalRows += c.getContent().split("\n").length - 2;
        }
        assertEquals(140, totalRows, "行组切分行数守恒（不丢行）");
    }

    // ========== 表格行豁免页眉脚清理 ==========

    @Test
    void 多页续表_重复表头不被页眉频次法剥离() throws Exception {
        // 五页同表头：表头与分隔行频次 5 ≥ 阈值 2，修复前被当页眉剥掉、首条数据行顶替表头
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page(HEADER, SEP, row("甘蓝类", "菜花", "花菜")),
                page(HEADER, SEP, row("根菜类", "萝卜", "菜头")),
                page(HEADER, SEP, row("葱蒜类", "大蒜", "蒜头")),
                page(HEADER, SEP, row("茄果类", "茄子", "落苏")));

        DocNode table = r.getNodes().get(r.getNodes().size() - 1);
        assertEquals(List.of("类别", "品种名称", "别名"), table.getHeaders(), "表头不得被页眉清理剥离");
        assertEquals(5, table.getRows().size());
    }

    @Test
    void 单页扫描件_页首表格行不被位置兜底剥离() throws Exception {
        ParseResult r = parse(page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜"), row("甘蓝类", "菜花", "花菜"), "这是正文一句话。"));

        List<DocNode> nodes = r.getNodes();
        assertEquals(1, tableCount(nodes), "单页表不得因位于页首/页尾带而丢失，实际节点 " + nodes.size());
        assertEquals(List.of("类别", "品种名称", "别名"), nodes.get(0).getHeaders());
        assertEquals(2, nodes.get(0).getRows().size(), "位于末两行带内的表格数据行是数据不是页脚");
    }

    // ========== 合并容噪（2026-12-01 诊断增量，鲜活农产品通知重摄真件实证） ==========

    @Test
    void 续表间页码残迹节点_容噪合并并清除残迹() throws Exception {
        // 真件形态：附件2 TABLE(9-10) + PARAGRAPH("_10") + TABLE(11-12)，残迹打断合并链
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜"), row("甘蓝类", "菜花", "花菜")),
                page(HEADER, SEP, row("根菜类", "萝卜", "菜头"), row("绿叶菜类", "芹菜", "药芹"), "_10"),
                page(HEADER, SEP, row("葱蒜类", "大蒜", "蒜头"), row("茄果类", "茄子", "落苏")));

        List<DocNode> nodes = r.getNodes();
        assertEquals(1, tableCount(nodes), "页码残迹不应打断合并链，实际 " + tableCount(nodes));
        DocNode table = nodes.stream().filter(n -> n.getType() == NodeType.TABLE).findFirst().orElseThrow();
        assertEquals(6, table.getRows().size(), "两段行全量并入（残迹不占行）");
        assertEquals(3, table.getPageEnd(), "合并表末页越过残迹延续");
        assertTrue(nodes.stream().noneMatch(n -> "_10".equals(n.getContent() == null ? null : n.getContent().trim())),
                "合并成功后残迹节点应删除");
    }

    @Test
    void 续表间页脚共N页残迹_容噪合并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page(HEADER, SEP, row("根菜类", "萝卜", "菜头"), "共16页"),
                page(HEADER, SEP, row("葱蒜类", "大蒜", "蒜头")));

        assertEquals(1, tableCount(r.getNodes()), "共N页页脚残迹不应打断合并链");
        assertTrue(r.getNodes().stream().noneMatch(n -> n.getContent() != null && n.getContent().contains("共16页")),
                "残迹节点应删除");
    }

    @Test
    void 表间中文小节标签_非残迹_保守不并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page("新鲜蔬菜", HEADER, SEP, row("根菜类", "萝卜", "菜头")));

        assertEquals(2, tableCount(r.getNodes()), "CJK 小节标签是真实文本，保守不并");
        assertTrue(r.getNodes().stream().anyMatch(n -> "新鲜蔬菜".equals(n.getContent())), "标签节点保留");
    }

    @Test
    void 残迹超过两个_保守不合并() throws Exception {
        ParseResult r = parse(
                page(HEADER, SEP, row("白菜类", "大白菜", "黄芽菜")),
                page(HEADER, SEP, row("根菜类", "萝卜", "菜头"), "_10", "9 \\quad —"),
                page("_7", HEADER, SEP, row("葱蒜类", "大蒜", "蒜头")));

        assertEquals(2, tableCount(r.getNodes()), "残迹超过容噪上限保守不并（防误吞正文）");
    }
}

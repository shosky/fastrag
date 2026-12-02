package com.fastrag.module.knowledge.parser;

import com.fastrag.ai.ocr.OcrService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 灰区续表 LLM 边界裁决（scan-chunking REQ-SC-G01~G04，2026-12-02 增补）。
 *
 * <p>真件形态（鲜活农产品通知附件1）：页1 表头 3 列 + 页2 表头 2 列（OCR 漂移），数据行均 3 格——
 * 严格判定（REQ-CT-05 表头一致）失败但弱信号成立（页相邻 + 列数差 ≤1 + 边界行格数一致）。
 * 裁决器经 ParseOptions.boundaryAdvisor 瞬时注入 mock 三态；反馈环为空白真 PDF 全管线。</p>
 */
@ExtendWith(MockitoExtension.class)
class GrayZoneBoundaryMergeTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;
    @Mock
    private ConfigManageService configService;
    @Mock
    private OcrService ocrService;

    private DocumentParserImpl parser;

    @BeforeEach
    void setUp() {
        parser = new DocumentParserImpl(
                null, null, null, null, ocrService, null, null, new MarkdownSerializer(), null);
    }

    private static final String HEADER3 = "| 类别 | 品种 | 名称 |";
    private static final String HEADER2 = "| 类别 | 品种名称 |";
    private static final String SEP3 = "| --- | --- | --- |";
    private static final String SEP2 = "| --- | --- |";

    private static String row3(String a, String b, String c) {
        return "| " + a + " | " + b + " | " + c + " |";
    }

    private static String row2(String a, String b) {
        return "| " + a + " | " + b + " |";
    }

    private byte[] blankPdf(int pages) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pages; i++) doc.addPage(new PDPage());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 附件1 同构：页1 表头 3 列两行 + 页2 表头 2 列一行（表头漂移、数据行同 3 格、页相邻） */
    private ParseResult parseWith(BoundaryAdvisor advisor) throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(page1(), page2());
        ParseOptions options = ParseOptions.builder().boundaryAdvisor(advisor).build();
        System.out.println("[GZ] advisor=" + (advisor != null) + " optAdvisor=" + (options.getBoundaryAdvisor() != null));
        ParseResult rr = parser.parse(new ByteArrayInputStream(blankPdf(2)), "pdf", (String) null, options);
        System.out.println("[GZ] tables=" + tableCount(rr.getNodes()));
        for (DocNode n : rr.getNodes()) System.out.println("[GZ]   " + n.getType() + " p" + n.getPageNumber()
                + " hdr=" + n.getHeaders() + " rows=" + (n.getRows() == null ? 0 : n.getRows().size()));
        return rr;
    }

    private static String page1() {
        return String.join("\n",
                HEADER3, SEP3, row3("白菜类", "大白菜", "黄芽菜"), row3("甘蓝类", "菜花", "花菜"));
    }

    private static String page2() {
        return String.join("\n",
                HEADER2, SEP2, row3("根菜类", "萝卜", "长萝卜"));
    }

    private static long tableCount(List<DocNode> nodes) {
        return nodes.stream().filter(n -> n.getType() == NodeType.TABLE).count();
    }

    private static DocNode tableNode(int page, List<String> headers, List<List<String>> rows) {
        return DocNode.builder().type(NodeType.TABLE).headers(headers).rows(rows).pageNumber(page).build();
    }

    // ========== S1.1 裁决 true → 合并 ==========

    @Test
    void 表头漂移灰区对_裁决true_合并为一表() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ParseResult r = parseWith((ph, pl, ch, cf) -> {
            calls.incrementAndGet();
            return true;
        });
        assertEquals(1, tableCount(r.getNodes()), "灰区裁决 true 应合并为一表");
        DocNode table = r.getNodes().stream().filter(n -> n.getType() == NodeType.TABLE).findFirst().orElseThrow();
        assertEquals(3, table.getRows().size(), "两段数据行全量并入（漂移表头行丢弃）");
        assertEquals(2, table.getPageEnd(), "合并表末页延续");
        assertEquals(1, calls.get(), "恰好一次裁决调用");
    }

    // ========== S1.2 裁决 false → 保守不并 ==========

    @Test
    void 裁决false_保守不并() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ParseResult r = parseWith((ph, pl, ch, cf) -> {
            calls.incrementAndGet();
            return false;
        });
        assertEquals(2, tableCount(r.getNodes()), "裁决 false 保守不并");
        assertEquals(1, calls.get());
    }

    // ========== S1.3 裁决 null（失败）→ 保守不并 ==========

    @Test
    void 裁决null降级_保守不并() throws Exception {
        ParseResult r = parseWith((ph, pl, ch, cf) -> null);
        assertEquals(2, tableCount(r.getNodes()), "裁决失败降级保守不并");
    }

    // ========== S1.6 advisor null（开关关闭）→ 不并且零调用 ==========

    @Test
    void 开关关闭_null裁决器_不合并() throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(page1(), page2());
        ParseResult r = parser.parse(new ByteArrayInputStream(blankPdf(2)), "pdf", (String) null, null);
        assertEquals(2, tableCount(r.getNodes()), "开关关闭（advisor=null）维持保守不并现状");
    }

    // ========== S1.7 灰区对中间夹残迹 → 越过残迹裁决合并 ==========

    @Test
    void 灰区对中间残迹_越过裁决合并并删除残迹() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(
                        String.join("\n", HEADER3, SEP3, row3("白菜类", "大白菜", "黄芽菜")),
                        String.join("\n", HEADER3, SEP3, row3("甘蓝类", "菜花", "花菜"), "_10"),
                        String.join("\n", HEADER2, SEP2, row3("根菜类", "萝卜", "长萝卜")));
        ParseOptions options = ParseOptions.builder().boundaryAdvisor((ph, pl, ch, cf) -> {
            calls.incrementAndGet();
            return true;
        }).build();
        ParseResult r = parser.parse(new ByteArrayInputStream(blankPdf(3)), "pdf", (String) null, options);
        assertEquals(1, tableCount(r.getNodes()), "残迹不打断灰区裁决");
        assertTrue(r.getNodes().stream().noneMatch(n -> "_10".equals(n.getContent() == null ? null : n.getContent().trim())),
                "合并成功后残迹删除");
        assertEquals(1, calls.get());
    }

    // ========== S1.4 弱信号不满足 → 零裁决调用 ==========

    @Test
    void 弱信号不满足_零裁决调用_保守不并() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        // 表头列数差 2（3 vs 1）→ 弱信号不成立
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(
                        String.join("\n", HEADER3, SEP3, row3("白菜类", "大白菜", "黄芽菜")),
                        String.join("\n", "| 类别 |", "| --- |", "| 根菜类 |"));
        ParseOptions options = ParseOptions.builder().boundaryAdvisor((ph, pl, ch, cf) -> {
            calls.incrementAndGet();
            return true;
        }).build();
        ParseResult r = parser.parse(new ByteArrayInputStream(blankPdf(2)), "pdf", (String) null, options);
        assertEquals(2, tableCount(r.getNodes()));
        assertEquals(0, calls.get(), "弱信号不满足不得触发裁决");
    }

    // ========== 裁决入参契约（MinerU 蓝图：只送边界行） ==========

    @Test
    void 裁决入参为边界行摘要() throws Exception {
        AtomicReference<String[]> captured = new AtomicReference<>();
        parseWith((ph, pl, ch, cf) -> {
            captured.set(new String[]{ph, pl, ch, cf});
            return false;
        });
        String[] cap = captured.get();
        assertEquals("类别 | 品种 | 名称", cap[0], "前表表头摘要");
        assertEquals("甘蓝类 | 菜花 | 花菜", cap[1], "前表末数据行");
        assertEquals("类别 | 品种名称", cap[2], "续表表头摘要");
        assertEquals("根菜类 | 萝卜 | 长萝卜", cap[3], "续表首数据行");
    }

    // ========== S1.5 单文件上限（直接静态驱动，5 对只裁决 4 次） ==========

    @Test
    void 单文件灰区裁决上限_第5对不再裁决() {
        List<DocNode> nodes = new ArrayList<>();
        // 5 对灰区：奇数页表头 3 列 / 偶数页表头 2 列，页码连续
        for (int p = 1; p <= 10; p++) {
            if (p % 2 == 1) {
                nodes.add(tableNode(p, List.of("类别", "品种", "名称"),
                        List.of(List.of("c" + p, "v" + p, "x" + p))));
            } else {
                nodes.add(tableNode(p, List.of("类别", "品种名称"),
                        List.of(List.of("c" + p, "v" + p, "x" + p))));
            }
        }
        AtomicInteger calls = new AtomicInteger();
        int merged = DocumentParserImpl.mergeCrossPageTables(nodes, (ph, pl, ch, cf) -> {
            calls.incrementAndGet();
            return true;
        });
        assertEquals(4, calls.get(), "单文件裁决上限 4 次（页 2/4/6/8 的灰区对）");
        assertEquals(8, merged, "4 次裁决合并 + 4 次严格合并；预算耗尽后页 10 对保守不并");
        assertEquals(2, tableCount(nodes), "第 10 页表保持独立（超界保守）");
    }
}

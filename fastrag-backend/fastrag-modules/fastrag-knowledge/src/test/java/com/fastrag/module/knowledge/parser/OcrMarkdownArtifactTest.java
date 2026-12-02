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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * scan-chunking 诊断回归（2026-11-29 生产缺陷三联，S7 真实扫描件 HITL 证据）：
 *
 * <p>DeepSeek-OCR 实际输出为 Markdown/LaTeX 形态，与解析器的纯文本假设不符，三缺陷：</p>
 * <ol>
 *   <li><b>E1 伪影穿透</b>：`#`/`##` 标题标记、`**` 加粗、`\(...\)`/`\[...\]`/`\text{...}` 包裹
 *       原样进入行流——真标题漏判（# 破坏编号锚定）、页码标记与 LaTeX 记号污染分片文本；</li>
 *   <li><b>E2 假标题</b>：OCR 硬换行段首行（第X条 …）命中 isPdfTitleRow 无条件编号路径 → 误判
 *       HEADING，且续行合并的结构行豁免引用同一判定 → 合并被豁免、假标题坐实；</li>
 *   <li><b>E3 标题栈塌陷</b>：真标题漏判（无 level-1 锚）+ 中文章/节无 level 映射（全部默认 2）
 *       → 同层级章节被 updateHeadingPathByText 嵌套为伪根的子节点。</li>
 * </ol>
 *
 * <p>反馈环：真实 PDF（空文字层强制 OCR 兜底路径）+ OcrService mock 返回生产同款 OCR 文本，
 * 全管线（normalize → 页眉脚清理 → 续行合并 → 行装配）真实执行，仅 mock OcrService 外部缝。</p>
 */
@ExtendWith(MockitoExtension.class)
class OcrMarkdownArtifactTest {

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
        // 构造器 9 参序（@RequiredArgsConstructor 字段序）：ocrService 第 5 位
        parser = new DocumentParserImpl(
                null, null, null, null, ocrService, null, null, new MarkdownSerializer(), null);
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        chunkingService = new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }

    /** 空文字层页（<50 字符）强制走 OCR 兜底路径 */
    private byte[] threeEmptyPagePdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < 3; i++) {
                doc.addPage(new PDPage()); // 无内容流 → 文字层 0 字符
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 双空文字层页（≥2 页走跨页频次法页眉脚清理，<3 页保持 B05 用例最小面） */
    private byte[] twoEmptyPagePdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < 2; i++) {
                doc.addPage(new PDPage());
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    // 生产同款 OCR 文本（2026-11-29 日志逐字摘取，仅保留判别所需行）

    private static final String OCR_PAGE1 = """
            # 超限运输车辆行驶公路管理规定（2016年8月19日交通运输部发布 根据2021年8月11日修正）
            ## 第一章 总 则
            **第一条** 为加强超限运输车辆行驶公路管理，保障公路设施和人民生命财产安全，根据《公路法》《公路安全保护条例》等法律、行政法规，制定本规定。
            **第二条** 超限运输车辆通过公路进行货物运输，应当遵守本规定。""";

    private static final String OCR_PAGE2 = """
            ##### 第九条
            各级交通运输主管部门、公路管理机构应当利用信息化手段，建立公路超限运输许可管理平台。
            第二十一条 大件运输车辆应当随车携带有效的《超限运输
            车辆通行证》，主动接受公路管理机构的监督检查。
            大件运输车辆及装载物品的有关情况应当与《超限运输车辆通行证》记载的内容一致。
            （一）车货总高度从地面算起未超过 \\(4.2\\) 米，总宽度未超过 \\(3\\) 米。
            \\text{—— 11 ——}""";

    private static final String OCR_PAGE3 = """
            第三章 违法超限运输管理
            第二十七条 载运可分载物品的超限运输（以下称违法超限运输）车辆，禁止行驶公路。""";

    // 批次 5 增量（2026-11-29 第二轮 S7 真件证据）：多行 LaTeX array 形态（鲜活农产品通知页 8 同款）
    private static final String OCR_PAGE_ARRAY = """
            鲜活农产品运输绿色通道品种目录
            \\[
            \\begin{array}{|c|c|c|}
            \\hline
            品种名称 & 类别 & 确认状态 \\\\
            苹果 & 新鲜水果 & \\underline{目录内} \\\\
            香蕉 & 新鲜水果 & 目录内 \\\\
            \\hline
            \\end{array}
            \\]
            附件目录自发布之日起执行。""";

    private static final String OCR_PAGE_FILLER_A = """
            第五章 附则
            本规定自发布之日起施行。""";

    private static final String OCR_PAGE_FILLER_B = """
            第六章 附加说明
            本规定由交通运输部负责解释。""";

    // 批次 5 增量（REQ-SC-B05）：跨页断句（两份法规文体育页界断句实证同款：依法负责或/者参与）
    private static final String OCR_PAGE_CROSS_P1 = """
            第三章 监督管理
            交通运输主管部门、公路管理机构应当加强超限运输车辆通行监督检查，
            对发现的违法行为的处理，依法负责或""";

    private static final String OCR_PAGE_CROSS_P2 = """
            者参与，配合公安机关做好超限运输车辆行驶公路的监督检查工作。
            第二十八条 车货总质量超过规定限值的车辆，不得行驶公路。""";

    private ParseResult parseOcrDoc() throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(OCR_PAGE1, OCR_PAGE2, OCR_PAGE3);
        return parser.parse(new ByteArrayInputStream(threeEmptyPagePdf()), "pdf", null);
    }

    // ========== [E1] Markdown/LaTeX 伪影剥离 ==========

    @Test
    void E1_伪影剥离后_真标题被识别_页码与数学包裹不进正文() throws Exception {
        ParseResult result = parseOcrDoc();
        List<DocNode> nodes = result.getNodes();
        assertTrue(nodes != null && !nodes.isEmpty(), "OCR 兜底产出节点");

        // #/## 标记剥离后，编号锚定恢复 → 第一章/第二章被识别为标题
        assertTrue(nodes.stream().anyMatch(n -> n.getType() == NodeType.HEADING
                        && n.getTitle() != null && n.getTitle().startsWith("第一章")),
                "## 第一章 总 则 应被识别为标题（伪影剥离恢复编号锚定）");

        // 全部节点内容不含 Markdown/LaTeX 伪影
        for (DocNode n : nodes) {
            String c = n.getContent() == null ? "" : n.getContent()
                    + (n.getTitle() == null ? "" : n.getTitle());
            assertFalse(c.contains("# "), () -> "# 标记残留: " + c);
            assertFalse(c.contains("**"), () -> "** 加粗残留: " + c);
            assertFalse(c.contains("\\("), () -> "LaTeX 行内数学残留: " + c);
            assertFalse(c.contains("\\text{"), () -> "LaTeX text 残留: " + c);
        }

        // \(4.2\) 解包 → 正文出现 4.2
        assertTrue(nodes.stream().anyMatch(n -> n.getContent() != null
                        && n.getContent().contains("未超过 4.2 米")),
                "\\(4.2\\) 应解包为 4.2");

        // \text{—— 11 ——} 解包 → 页码行形态，头尾带剔除，不进任何节点
        assertTrue(nodes.stream().noneMatch(n -> n.getContent() != null
                        && n.getContent().contains("—— 11 ——")),
                "\\text{—— 11 ——} 解包后应被页眉脚带剔除");
    }

    // ========== [E2] OCR 硬换行段首行不误判为标题 + 续行合并不被豁免 ==========

    @Test
    void E2_条级段首行_不立标题_且续行合并生效() throws Exception {
        ParseResult result = parseOcrDoc();
        List<DocNode> nodes = result.getNodes();

        // 第X条 段首行（硬换行碎片）不立标题
        assertTrue(nodes.stream().noneMatch(n -> n.getType() == NodeType.HEADING
                        && n.getTitle() != null && n.getTitle().startsWith("第二十一条")),
                "第二十一条 段首行（硬换行碎片）不得误判为标题");
        assertTrue(nodes.stream().noneMatch(n -> n.getType() == NodeType.HEADING
                        && n.getTitle() != null && n.getTitle().startsWith("第九条")),
                "##### 第九条 剥离标记后为孤短行，不得立标题");

        // 续行合并生效：硬换行的两行拼回一句（非结构行不豁免）
        assertTrue(nodes.stream().anyMatch(n -> n.getType() == NodeType.PARAGRAPH
                        && n.getContent() != null
                        && n.getContent().contains("第二十一条 大件运输车辆应当随车携带有效的《超限运输车辆通行证》，主动接受公路管理机构的监督检查")),
                "硬换行两行应拼回完整句");
    }

    // ========== [E3] 章级 level 映射 + 标题栈不塌陷 ==========

    @Test
    void E3_章级标题为顶层兄弟_headingPath不塌陷() throws Exception {
        ParseResult result = parseOcrDoc();
        List<ChunkData> chunks = chunkingService.structuralChunk(result.getNodes(), null);

        // 三个章级标题（第一章/第二章/第三章）应为同层兄弟：headingPath 不出现 "章 > " 嵌套
        for (ChunkData c : chunks) {
            assertFalse(c.getHeadingPath() != null && c.getHeadingPath().contains("章 > "),
                    () -> "章级标题被嵌套为父子（栈塌陷）: " + c.getHeadingPath());
        }
        // 第三章 正文的分片 headingPath 应为第三章自身（第二章 的兄弟，非其子节点）
        List<ChunkData> ch3 = chunks.stream()
                .filter(c -> c.getContent() != null && c.getContent().contains("第二十七条")).toList();
        assertTrue(!ch3.isEmpty(), "第三章正文应有分片");
        for (ChunkData c : ch3) {
            assertTrue(c.getHeadingPath() != null && c.getHeadingPath().startsWith("第三章"),
                    () -> "第三章分片 headingPath 应以第三章开头（兄弟而非第二章之子）: " + c.getHeadingPath());
        }
    }

    // ========== [E04 批次 5 增量] 多行 LaTeX array 形态脚手架剥离 ==========

    @Test
    void E04_多行LaTeX数组形态_脚手架剥离_数据内容保留() throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(OCR_PAGE_ARRAY, OCR_PAGE_FILLER_A, OCR_PAGE_FILLER_B);
        ParseResult result = parser.parse(new ByteArrayInputStream(threeEmptyPagePdf()), "pdf", null);
        List<DocNode> nodes = result.getNodes();
        assertTrue(nodes != null && !nodes.isEmpty(), "OCR 兜底产出节点");

        // 全部节点内容/标题不含 array 脚手架与 LaTeX 包裹残留（页 8 实证缺陷修复面）
        for (DocNode n : nodes) {
            String c = (n.getContent() == null ? "" : n.getContent())
                    + (n.getTitle() == null ? "" : n.getTitle());
            assertFalse(c.contains("\\begin{array}"), () -> "array 开始脚手架残留: " + c);
            assertFalse(c.contains("\\end{array}"), () -> "array 结束脚手架残留: " + c);
            assertFalse(c.contains("\\hline"), () -> "\\hline 残留: " + c);
            assertFalse(c.contains("\\\\"), () -> "LaTeX 行分隔 \\\\ 残留: " + c);
            assertFalse(c.contains("\\["), () -> "\\[ 包裹残留: " + c);
            assertFalse(c.contains("\\]"), () -> "\\] 包裹残留: " + c);
            assertFalse(c.contains("\\underline"), () -> "\\underline 残留: " + c);
            assertFalse(c.contains("{|c|c|c|}"), () -> "列 spec 残留: " + c);
        }

        // 数据行内容保留（array 解包后行内容进入段落；\\ 行分隔转换行后并入合并组）
        assertTrue(nodes.stream().anyMatch(n -> n.getContent() != null
                        && n.getContent().contains("品种名称 & 类别 & 确认状态")),
                "array 表头数据行应保留");
        assertTrue(nodes.stream().anyMatch(n -> n.getContent() != null
                        && n.getContent().contains("苹果 & 新鲜水果 & 目录内")),
                "\\underline 解包后数据内容应保留");
    }

    // ========== [B05 批次 5 增量] 选择性跨页合并：页界断句拼回整句 ==========

    @Test
    void B05_跨页断句_前页末无终结符时拼回整句且页号归前页() throws Exception {
        when(ocrService.recognize(any(byte[].class), anyString(), any()))
                .thenReturn(OCR_PAGE_CROSS_P1, OCR_PAGE_CROSS_P2);
        ParseResult result = parser.parse(new ByteArrayInputStream(twoEmptyPagePdf()), "pdf", null);
        List<DocNode> nodes = result.getNodes();

        // 前页末行「依法负责或」+ 后页首行「者参与，配合…工作。」拼回整句（快照 #17 修订页内边界）
        assertTrue(nodes.stream().anyMatch(n -> n.getType() == NodeType.PARAGRAPH
                        && n.getContent() != null
                        && n.getContent().contains("依法负责或者参与，配合公安机关做好超限运输车辆行驶公路的监督检查工作")),
                "跨页断句应拼回整句（选择性跨页合并 REQ-SC-B05）");

        // 页号归前页：拼接段落归属页 1
        assertTrue(nodes.stream().anyMatch(n -> n.getType() == NodeType.PARAGRAPH
                        && n.getPageNumber() != null && n.getPageNumber() == 1
                        && n.getContent() != null && n.getContent().contains("依法负责或者参与")),
                "并入行页号应归前页（页 1）");

        // 后页保留行（第二十八条…）仍在页 2 独立成段，未被跨页误吞
        assertTrue(nodes.stream().anyMatch(n -> n.getPageNumber() != null && n.getPageNumber() == 2
                        && n.getContent() != null && n.getContent().contains("第二十八条")),
                "后页保留行应在页 2 独立成段");
        assertTrue(nodes.stream().noneMatch(n -> n.getPageNumber() != null && n.getPageNumber() == 2
                        && n.getContent() != null && n.getContent().contains("者参与，配合公安机关")),
                "被并入前页的首行不应留在页 2（页号归前页的判别面）");
    }
    // ========== [探针·2026-11-29 诊断] E04 对生产页 7 真实 OCR 文本 [array 零残留] ==========

    /**
     * 生产 OCR 原文（2026-11-29 19:37 日志页 7 逐字摘录，仅保留判别所需行）——区别于上方构造样本：
     * 行首 {@code \\[} 紧贴 {@code \\begin}、行尾 {@code \\\\} 换行后再 {@code \\hline}。
     * 结论面：stripOcrMarkdown 代码本身对该形态有效（零反斜杠残留）；生产复现的残渣来自
     * 解析产物缓存命中的修复前构建载荷（见 ParseArtifactCacheTest 版本门禁回归）。
     */
    @Test
    void E04_生产页7真实OCR文本_array零残留() {
        String raw = """
                附件1

                鲜活农产品品种目录

                \\[\\begin{array}{|c|c|c|}
                \\hline
                \\text{类别} & \\text{品种} & \\text{名称} \\\\
                \\hline
                白菜类 & 大白菜, 普通白菜, 莱菔 \\text{莱苔} & \\\\
                \\hline
                甘蓝类 & 菜花, 芥蓝, 青花菜, 结球甘蓝 & \\\\
                \\hline
                根菜类 & 羊角, 胡萝卜, 芜菁 & \\\\
                \\hline
                \\end{array}\\]""";

        String out = DocumentParserImpl.stripOcrMarkdown(raw);

        assertFalse(out.contains("\\"), () -> "反斜杠残留: " + out);
        assertFalse(out.contains("begin{array}") || out.contains("hline") || out.contains("text{"),
                () -> "LaTeX 脚手架残留: " + out);
        assertTrue(out.contains("类别 & 品种 & 名称"), () -> "text 包裹应解包: " + out);
        assertTrue(out.contains("莱菔 莱苔"), () -> "text 包裹应解包: " + out);
    }

    /**
     * [2026-12-01 诊断增量] 反斜杠残缺形态（鲜活农产品通知页 12 node 15 逐字同构）：
     * OCR 对同一张表二次发射时部分反斜杠丢失——裸 begin{array}/hline/text{...} 与带反斜杠的
     * \\quad、\\hline 混杂。E04 保守门只认 \begin{array}（带反斜杠）→ 门未触发，脚手架
     * 全量穿透成 PARAGRAPH（真件 chunk_12/13 垃圾片根因）。契约：门放宽接受裸 begin{array}；
     * 门内剥离对反斜杠可选；裸 hline 须带词边界（防 headline 类英文词误伤）。
     */
    @Test
    void E04_反斜杠残缺形态_array零残留() {
        String raw = "--12----12--类别 \\quad 品种名称 \\quad 别名及常用商品名称begin{array}{|c|c|}hline "
                + "text{滑菇} & 珍珠菇、滑子蘑 \\hline text{木耳} & 红木耳、云耳 \\hline text{竹笋} & 笋、玉兰"
                + " \\hline end{array}附件3水果别名及常用商品名称对照表。受通知: 汽车、煤、柴、电";

        String out = DocumentParserImpl.stripOcrMarkdown(raw);

        assertFalse(out.contains("begin{array}"), () -> "裸 begin 残留: " + out);
        assertFalse(out.contains("end{array}"), () -> "裸 end 残留: " + out);
        assertFalse(out.contains("hline"), () -> "裸 hline 残留: " + out);
        assertFalse(out.contains("text{"), () -> "裸 text 包裹残留: " + out);
        assertTrue(out.contains("滑菇") && out.contains("珍珠菇、滑子蘑"), () -> "单元格内容应保留: " + out);
        assertTrue(out.contains("附件3水果别名及常用商品名称对照表"), () -> "门内表外文本应保留: " + out);
    }
}

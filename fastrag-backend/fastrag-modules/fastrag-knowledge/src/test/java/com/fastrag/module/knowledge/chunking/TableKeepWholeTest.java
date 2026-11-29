package com.fastrag.module.knowledge.chunking;

import com.fastrag.ai.embedding.EmbeddingService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.entity.KbParseStrategy;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.parser.DocNode;
import com.fastrag.module.knowledge.parser.MarkdownSerializer;
import com.fastrag.module.platform.mapper.ModelRecordMapper;
import com.fastrag.module.platform.service.ConfigManageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 表格整片阈值测试（REQ-CT-01~04，2026-11-29 chunk-management 增补，grill 批次 1）。
 *
 * 断言：TABLE 原子单元 ≤ tableKeepWholeChars（默认 5000，advanced 可配）时整片保留，
 * 不受 chunkLength 约束（触发证据：法规附件对照表 1~3K 字符被 chunkLength=512 劈碎，
 * 品种↔别名映射需跨行对照，整表检索语义优先）；> 阈值维持 splitTableByRow 行组切 + 表头复制；
 * excel_row 豁免不触达（ADR-0012 切片自包含）；parent_child 策略自动达成「子片=整表 ≤ 阈值」；
 * 超 20000 护栏上限强制行组切（防配置误设超大值）；CODE/公式分支行为零变更。
 */
@ExtendWith(MockitoExtension.class)
class TableKeepWholeTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;

    @Mock
    private ConfigManageService configService;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private ModelRecordMapper modelRecordMapper;

    private ChunkingServiceImpl chunkingService;

    private final MarkdownSerializer serializer = new MarkdownSerializer();

    @BeforeEach
    void setUp() {
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        chunkingService = new ChunkingServiceImpl(resolver, serializer, embeddingService, modelRecordMapper);
    }

    // ========== 测试数据构造 ==========

    private KbParseStrategy strategy(String advanced) {
        KbParseStrategy s = new KbParseStrategy();
        s.setId("s1");
        s.setAdvanced(advanced);
        return s;
    }

    /** 经真实 StrategyConfigResolver 解析 advanced JSON，兼验 REQ-CT-04 配置承载 */
    private ChunkingServiceImpl serviceWith(String advanced) {
        when(strategyMapper.selectById("s1")).thenReturn(strategy(advanced));
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        return new ChunkingServiceImpl(resolver, serializer, embeddingService, modelRecordMapper);
    }

    private static List<List<String>> fixedRows(int count) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(List.of(String.format("r%03d", i), "x".repeat(100)));
        }
        return rows;
    }

    private DocNode table(List<List<String>> rows) {
        return DocNode.builder()
                .type(DocNode.NodeType.TABLE)
                .headers(List.of("列A", "列B"))
                .rows(new ArrayList<>(rows))
                .build();
    }

    private int plainLen(DocNode node) {
        return serializer.plainTextLength(serializer.serializeNode(node));
    }

    /**
     * 构造 plainTextLength 恰等于 target 字符的 TABLE 节点（边界用例要求精确 4999/5000/5001）。
     * 先按固定行骨架（行标签定长 4 字符 + 100 字符 cell）铺行，再对末行 cell 逐字符补齐差值；
     * 末尾自校验命中，构造假设失效即测试失败（不静默漂移）。
     */
    private DocNode tableOfExactLength(int target) {
        List<List<String>> rows = new ArrayList<>(fixedRows(1));
        while (plainLen(table(rows)) < target) {
            rows.add(List.of(String.format("r%03d", rows.size()), "x".repeat(100)));
        }
        if (plainLen(table(rows)) > target && rows.size() > 1) {
            rows.remove(rows.size() - 1);
        }
        int deficit = target - plainLen(table(rows));
        if (deficit > 0) {
            List<String> last = rows.get(rows.size() - 1);
            rows.set(rows.size() - 1, List.of(last.get(0), last.get(1) + "x".repeat(deficit)));
        }
        DocNode node = table(rows);
        assertEquals(target, plainLen(node), "测试表格构造器必须精确命中目标 plainTextLength");
        return node;
    }

    // ========== REQ-CT-01：≤ 阈值整片保留，不受 chunkLength 约束 ==========

    @Test
    void 表格低于默认阈值整片保留_4999() {
        // 未配置 tableKeepWholeChars → 回退默认 5000（REQ-CT-04）；chunkLength=512 远小于表长
        DocNode node = tableOfExactLength(4999);
        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"chunkLength\":512}}")
                .structuralChunk(List.of(node), "s1");

        assertEquals(1, chunks.size(), "4999 字符表格 ≤ 5000 默认阈值应整片保留");
        assertEquals("table", chunks.get(0).getChunkType());
        int len = serializer.plainTextLength(chunks.get(0).getContent());
        assertTrue(len > 512, "整片保留的分片长度应超过 chunkLength=512（不受其约束），实际 " + len);
        assertTrue(chunks.get(0).getContent().contains("r000"), "首行数据在片中");
        String lastRow = node.getRows().get(node.getRows().size() - 1).get(0);
        assertTrue(chunks.get(0).getContent().contains(lastRow), "末行数据在片中（跨行对照语义完整）");
    }

    @Test
    void 表格恰在默认阈值整片保留_5000() {
        DocNode node = tableOfExactLength(5000);
        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"chunkLength\":512}}")
                .structuralChunk(List.of(node), "s1");

        assertEquals(1, chunks.size(), "5000 字符表格恰等于阈值（≤）应整片保留");
        assertEquals("table", chunks.get(0).getChunkType());
    }

    @Test
    void 表格超默认阈值一行即行组切_5001() {
        DocNode node = tableOfExactLength(5001);
        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"chunkLength\":512}}")
                .structuralChunk(List.of(node), "s1");

        assertTrue(chunks.size() >= 2, "5001 字符表格 > 5000 默认阈值应按行组切");
        for (ChunkData c : chunks) {
            assertEquals("table", c.getChunkType(), "行组子片 chunkType=table");
            assertTrue(c.getContent().contains("| 列A | 列B |"), "每个子片复制表头行");
            assertTrue(c.getContent().contains("| --- |"), "每个子片复制表头分隔行");
        }
        // 内容守恒：全部数据行标签逐一在子片中出现（钉住 splitTableByRow 行组边界丢行修复）
        String all = chunks.stream().map(ChunkData::getContent).reduce("", (a, b) -> a + "\n" + b);
        for (List<String> row : node.getRows()) {
            assertTrue(all.contains(row.get(0)), "数据行 " + row.get(0) + " 未丢失（行组边界内容守恒）");
        }
    }

    // ========== REQ-CT-04：advanced 显式配置生效 ==========

    @Test
    void 显式配置tableKeepWholeChars覆盖默认() {
        DocNode within = tableOfExactLength(1900);
        List<ChunkData> kept = serviceWith("{\"chunk\":{\"chunkLength\":512,\"tableKeepWholeChars\":2000}}")
                .structuralChunk(List.of(within), "s1");
        assertEquals(1, kept.size(), "1900 字符表格 ≤ 显式阈值 2000 应整片保留");

        DocNode beyond = tableOfExactLength(2500);
        List<ChunkData> split = serviceWith("{\"chunk\":{\"chunkLength\":512,\"tableKeepWholeChars\":2000}}")
                .structuralChunk(List.of(beyond), "s1");
        assertTrue(split.size() >= 2, "2500 字符表格 > 显式阈值 2000 应行组切");
    }

    // ========== REQ-CT-03：策略覆盖面 ==========

    @Test
    void excelRow策略豁免整片阈值不触达溢出拆分() {
        // 阈值故意压到 100：若溢出拆分路径被触达，3000 字符切片必被拆；
        // excel_row 豁免（ADR-0012）在调用点整体跳过 handleAtomicOverflow → 仍一节点一分片
        DocNode node = tableOfExactLength(3000);
        List<ChunkData> chunks = serviceWith(
                "{\"chunk\":{\"strategy\":\"excel_row\",\"chunkLength\":512,\"tableKeepWholeChars\":100}}")
                .structuralChunk(List.of(node), "s1");

        assertEquals(1, chunks.size(), "excel_row 切片 TABLE 豁免溢出拆分，整片阈值不触达（REQ-CT-03）");
        assertEquals("table", chunks.get(0).getChunkType());
    }

    @Test
    void parentChild策略整表子片自动达成阈值语义() {
        // parent_child 走 structuralChunk 同路径，子分片=整表 ≤ 阈值（REQ-CT-03 后半）
        DocNode node = tableOfExactLength(3000);
        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"strategy\":\"parent_child\",\"chunkLength\":512}}")
                .structuralChunk(List.of(node), "s1");

        assertEquals(1, chunks.size(), "parent_child 下 3000 字符表格 ≤ 5000 阈值应整片保留为单个子片");
        assertEquals("table", chunks.get(0).getChunkType());
        assertTrue(serializer.plainTextLength(chunks.get(0).getContent()) > 512);
    }

    // ========== 保守护栏：> 20000 强制行组切 ==========

    @Test
    void 超护栏上限20000强制行组切() {
        // 显式阈值 30000 > 护栏 20000：25000 字符表格仍须拆（防配置误设超大值撑爆嵌入窗口）
        DocNode node = tableOfExactLength(25000);
        List<ChunkData> chunks = serviceWith(
                "{\"chunk\":{\"chunkLength\":512,\"tableKeepWholeChars\":30000}}")
                .structuralChunk(List.of(node), "s1");

        assertTrue(chunks.size() >= 2, "25000 字符表格超护栏 20000 应强制行组切，即便显式阈值 30000");
        for (ChunkData c : chunks) {
            assertTrue(c.getContent().contains("| 列A | 列B |"), "护栏拆分同样复制表头");
        }
    }

    // ========== 行为零变更护栏：CODE/公式分支 ==========

    @Test
    void 代码块超长仍按边界拆分行为不变() {
        DocNode code = DocNode.builder()
                .type(DocNode.NodeType.CODE_BLOCK)
                .codeLanguage("java")
                .content(("int a = 1; // " + "x".repeat(60) + "\n").repeat(15))
                .build();
        assertTrue(serializer.plainTextLength(serializer.serializeNode(code)) > 512);

        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"chunkLength\":512}}")
                .structuralChunk(List.of(code), "s1");

        assertTrue(chunks.size() >= 2, "超长代码块仍应拆分（REQ-CT 不改变 CODE 分支）");
        assertEquals("code", chunks.get(0).getChunkType());
    }

    @Test
    void 公式超长保持完整行为不变() {
        DocNode math = DocNode.builder()
                .type(DocNode.NodeType.DISPLAY_MATH)
                .latex("f(x)=" + "x".repeat(600))
                .build();
        // $$...$$ 在 plainTextLength 中整体剥离（含公式体）——公式分片天然不溢出、永不进入拆分分支
        String serialized = serializer.serializeNode(math);
        assertTrue(serialized.length() > 512, "原始 Markdown 长度超 chunkLength");
        assertTrue(serializer.plainTextLength(serialized) < 512, "纯文本长度剥离后应远小于 chunkLength");

        List<ChunkData> chunks = serviceWith("{\"chunk\":{\"chunkLength\":512}}")
                .structuralChunk(List.of(math), "s1");

        assertEquals(1, chunks.size(), "超长公式保持完整（default 分支零变更）");
        assertTrue(chunks.get(0).getContent().contains("f(x)="), "公式体未被拆断或丢弃");
    }
}

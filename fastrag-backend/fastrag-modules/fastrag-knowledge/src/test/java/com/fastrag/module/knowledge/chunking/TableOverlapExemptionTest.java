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
 * overlap 表格豁免测试（2026-12-01 诊断增量，鲜活农产品通知 fileId=2127377529792458754 真件实证）。
 *
 * 缺陷：structuralChunk 的 flushWithOverlap 对 TABLE 片无豁免——每次 flush 都把上一片尾部
 * （含表格行）播种进下一片头部，相邻 chunk 边界系统性重复（真件 6/6 边界逐字复现：
 * 表 7 尾行进 chunk_10、表 9-12 尾行进 chunk_12、乱码行进 chunk_14、表 13-15 尾行进 chunk_15）。
 *
 * 契约：overlap 只在文本↔文本之间延续——
 * ① flush 后下一节点是 TABLE 原子单元 → 不播种（正文尾不进表格片，附件标题不再双写）；
 * ② 被 flush 的片以 TABLE 结尾 → 不播种（表尾行不进邻片，行不重复）；
 * ③ 文本↔文本边界保持既有 overlap 行为（对照断言）。
 * 附件标题（「蔬菜别名…对照表」类 PARAGRAPH）归属其后表格所在片且仅出现一次。
 */
@ExtendWith(MockitoExtension.class)
class TableOverlapExemptionTest {

    @Mock
    private KbParseStrategyMapper strategyMapper;

    @Mock
    private ConfigManageService configService;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private ModelRecordMapper modelRecordMapper;

    private final MarkdownSerializer serializer = new MarkdownSerializer();

    @BeforeEach
    void setUp() {
        // 无操作：每个用例经 serviceWith 自建服务
    }

    private ChunkingServiceImpl serviceWith(String advanced) {
        KbParseStrategy s = new KbParseStrategy();
        s.setId("s1");
        s.setAdvanced(advanced);
        when(strategyMapper.selectById("s1")).thenReturn(s);
        StrategyConfigResolver resolver = new StrategyConfigResolver(strategyMapper, configService);
        return new ChunkingServiceImpl(resolver, serializer, embeddingService, modelRecordMapper);
    }

    // ========== 测试数据构造（镜像真件 v4 载荷节点形态） ==========

    private static DocNode paragraph(String content, int page) {
        return DocNode.builder().type(DocNode.NodeType.PARAGRAPH).content(content).pageNumber(page).build();
    }

    private static DocNode table(int page, Integer pageEnd, List<String> headers, List<List<String>> rows) {
        DocNode.DocNodeBuilder builder = DocNode.builder()
                .type(DocNode.NodeType.TABLE)
                .headers(headers)
                .rows(rows)
                .pageNumber(page);
        if (pageEnd != null) {
            builder.pageEnd(pageEnd);
        }
        return builder.build();
    }

    /** 行单元格携带唯一 marker，供跨片重复计数 */
    private static List<List<String>> rows(String tag, int count) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(List.of("类别" + tag + i, "品种" + tag + i + "、别名" + tag + i, ""));
        }
        return rows;
    }

    /** 与生产 OCR node 15 同构：页码残迹 + 反斜杠残缺 LaTeX + 与表格无关的尾巴行 */
    private static String latexBlob() {
        return "--12----12--类别 \\quad 品种名称 \\quad 别名及常用商品名称begin{array}{|c|c|}hline text{滑菇}"
                + " & 珍珠菇、滑子蘑 \\hline text{木耳} & 红木耳、云耳 \\hline text{竹笋} & 笋、玉兰 \\hline"
                + " text{香椿} & 椿、香椿芽 \\hline end{array}附件3水果别名及常用商品名称对照表。"
                + "受通知: 汽车、煤、柴、电、石油、航空、重点形象、格斗等商品名称: 青花粉、水精粉、红苹果、青果。";
    }

    @Test
    void 表格行不再经overlap泄入相邻片_真件形态() {
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(paragraph("附件：1. 鲜活农产品品种目录2. 蔬菜别名对照表3. 水果别名对照表(此件公开发布)附件1鲜活农产品品种目录", 6));
        nodes.add(table(7, null, List.of("类别", "品种", "名称"), rows("A", 24)));
        nodes.add(table(8, null, List.of("类别", "品种名称"), rows("B", 6)));
        nodes.add(paragraph("蔬菜别名及常用商品名称对照表", 9));
        nodes.add(table(9, 12, List.of("类别", "品种名称", "别名及常用商品名称"), rows("C", 30)));
        nodes.add(paragraph(latexBlob(), 12));

        ChunkingServiceImpl service = serviceWith("{\"chunk\":{\"chunkLength\":512,\"overlap\":50}}");
        List<ChunkData> chunks = service.structuralChunk(nodes, "s1");

        assertTrue(chunks.size() >= 5, "应产出多片而非崩塌: " + chunks.size());
        // ① 表尾行（唯一 marker）在全部分片中只出现一次
        assertEquals(1, countMarker(chunks, "品种A23、别名A23"), "表 A 尾行被 overlap 泄入邻片");
        assertEquals(1, countMarker(chunks, "品种B5、别名B5"), "表 B 尾行被 overlap 泄入邻片");
        assertEquals(1, countMarker(chunks, "品种C29、别名C29"), "表 C 尾行被 overlap 泄入邻片");
        // ② 附件标题只归属一个分片（真件中「蒜萝别名…对照表」双写于 chunk_10 尾与 chunk_11 头）
        assertEquals(1, countMarker(chunks, "蔬菜别名及常用商品名称对照表"), "附件标题被 overlap 双写");
        // ③ 正文段落尾不再进表格片：附件列表段（页 6）不与表 A 同片
        List<ChunkData> tableChunks = chunks.stream().filter(c -> "table".equals(c.getChunkType())).toList();
        assertTrue(tableChunks.size() >= 3, "三张表应各自成片: " + tableChunks.size());
        for (ChunkData tc : tableChunks) {
            assertFalse(tc.getContent().contains("此件公开发布"), "正文段尾经 overlap 拼入表格片: " + tc.getContent());
        }
        // ④ LaTeX 残片（文本节点）头部不得携带表 C 尾行
        for (ChunkData c : chunks) {
            if (c.getContent() != null && c.getContent().contains("--12----12--")) {
                assertFalse(c.getContent().contains("品种C29、别名C29"), "LaTeX 片头部携带表 C 尾行");
            }
        }
    }

    @Test
    void 文本间overlap行为保持_对照断言() {
        // 纯文本多段：句界溢出 flush 的 overlap 尾巴延续语义不变（排除「一刀切关掉 overlap」的过修）
        List<DocNode> nodes = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("这是第").append(i).append("句关于绿色通道政策的长文本内容，用于验证文本间overlap。");
        }
        nodes.add(paragraph(sb.toString(), 1));
        nodes.add(paragraph("后续另一段落内容。", 2));

        ChunkingServiceImpl service = serviceWith("{\"chunk\":{\"chunkLength\":512,\"overlap\":50}}");
        List<ChunkData> chunks = service.structuralChunk(nodes, "s1");

        assertTrue(chunks.size() >= 2, "长文本应切成多片: " + chunks.size());
        // 相邻文本片仍共享 overlap 尾部（既有行为不变）
        String tail = tailOf(chunks.get(0).getContent(), 50);
        boolean overlapKept = chunks.size() < 2 || chunks.get(1).getContent().startsWith(tail)
                || chunks.get(1).getContent().contains(tail);
        assertTrue(overlapKept, "文本↔文本 overlap 应保持: [1]=" + chunks.get(1).getContent());
    }

    private static String tailOf(String s, int n) {
        if (s == null || s.length() <= n) {
            return s == null ? "" : s;
        }
        return s.substring(s.length() - n);
    }

    private static int countMarker(List<ChunkData> chunks, String marker) {
        int count = 0;
        for (ChunkData c : chunks) {
            String content = c.getContent();
            if (content == null) {
                continue;
            }
            int idx = 0;
            while ((idx = content.indexOf(marker, idx)) >= 0) {
                count++;
                idx += marker.length();
            }
        }
        return count;
    }
}

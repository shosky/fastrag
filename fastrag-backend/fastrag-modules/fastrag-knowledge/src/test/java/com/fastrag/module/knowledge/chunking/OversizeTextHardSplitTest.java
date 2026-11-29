package com.fastrag.module.knowledge.chunking;

import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocNode;
import com.fastrag.module.knowledge.parser.MarkdownSerializer;
import com.fastrag.module.platform.service.ConfigManageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 超长无句界文本硬切兜底回归（2026-11-29 生产缺陷诊断，/idd-diagnose）。
 *
 * <p>触发证据：文件 2127003896046948353（鲜活农产品通知，16 页扫描件，strategy=rule_fixed，
 * chunkLength=512，hasNodes=true 走 structuralChunk）出现 ~15KB 单个 text 分片
 * （\textbf/\begin{tabular} 残渣 + 「菜头、菜头、…」幻觉退化重复数百次）——违反 chunkLength=512。</p>
 *
 * <p>根因：{@code splitText} 句界正则 {@code (?<=[。！？.!?\n])} 无命中时整段文本成为
 * 单个「句子」原样返回，PARAGRAPH 累积循环把该巨句整体 append 进一个 chunk；
 * {@code handleAtomicOverflow} 对 text 类型超长 chunk 走 default 分支原样保留——
 * 两层都不设硬切兜底。递归路径 {@code hardSplit} 早有「单句超长按 chunkLength 字符硬切」，
 * 结构路径缺失，本测试将其对齐。</p>
 *
 * <p>样本：
 * <ul>
 *   <li>A — 「菜头、」顿号退化重复 ~15KB（幻觉重复，无句末标点/无换行）</li>
 *   <li>B — \begin{tabular} LaTeX 残渣 + 无标点长文本 ~15KB（表格残渣模拟，无句末标点/无换行）</li>
 *   <li>C — 生产复合形态：tabular 残渣前缀 + 顿号退化重复（对应生产 chunk_13 实际内容形态）</li>
 * </ul>
 * 驱动路径双覆盖：① chunk(text, config) 纯文本规则路径（既有 forceSplit 硬切，控制组）；
 * ② PARAGRAPH DocNode → structuralChunk（生产实际路径，IngestionConsumer rule_fixed+hasNodes）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OversizeTextHardSplitTest {

    /** 生产缺陷文件的分片参数（strategy=rule_fixed, chunkLength=512） */
    private static final int CHUNK_LENGTH = 512;
    private static final int OVERLAP = 100;

    /**
     * 容忍系数 = 2：修复后结构路径单片上界 ≈ chunkLength + overlap 尾 + 连接符（613），
     * 取 2×chunkLength=1024 作为回归闸门（仍远小于缺陷态的 15000+）。
     */
    private static final int LENGTH_TOLERANCE = CHUNK_LENGTH * 2;

    @Mock
    private KbParseStrategyMapper strategyMapper;

    @Mock
    private ConfigManageService configService;

    private ParseStrategyConfig config;
    private ChunkingServiceImpl chunkingService;

    @BeforeEach
    void setUp() {
        config = new ParseStrategyConfig();
        config.getChunk().setStrategy("rule_fixed");
        config.getChunk().setChunkLength(CHUNK_LENGTH);
        config.getChunk().setOverlap(OVERLAP);
        StrategyConfigResolver resolver = mock(StrategyConfigResolver.class);
        when(resolver.resolve((String) any())).thenReturn(config);
        chunkingService = new ChunkingServiceImpl(resolver, new MarkdownSerializer(), null, null);
    }

    // ========== 样本构造（全部不含 。！？.!? 与 \n —— splitText 句界正则零命中形态） ==========

    /** 样本 A：顿号退化重复 ~15KB（幻觉重复） */
    private static String sampleA() {
        return "菜头、".repeat(5000); // 15000 chars
    }

    /** 样本 B：\begin{tabular} LaTeX 残渣 + 无标点长文本 ~15KB（表格残渣） */
    private static String sampleB() {
        String head = "\\begin{tabular}{|c|l|l|}\\hline\\textbf{类别}&蔬菜别名\\\\\\hline";
        return head + "菜头萝卜白菜芹菜韭菜".repeat(1200); // 60 + 12000 = 12060 chars
    }

    /** 样本 C：生产复合形态（\textbf 前缀 + tabular 残渣 + 顿号退化重复） */
    private static String sampleC() {
        String head = "\\textbf{蔬菜别名对照表}\\begin{tabular}{|c|l|l|}\\hline\\textbf{类别}&别名\\\\\\hline";
        return head + "菜头、".repeat(4000); // 74 + 12000 = 12074 chars
    }

    private static DocNode paragraphNode(String text) {
        return DocNode.builder().type(DocNode.NodeType.PARAGRAPH).content(text).pageNumber(13).build();
    }

    // ========== [回归] structuralChunk（生产路径）超长无句界文本必须切碎 ==========

    @Test
    void 回归_结构分片_顿号退化重复15K文本_全部分片不超长() {
        List<ChunkData> chunks = chunkingService.structuralChunk(
                Collections.singletonList(paragraphNode(sampleA())), null);
        assertAllChunksWithinTolerance(chunks, "样本A 顿号退化重复");
    }

    @Test
    void 回归_结构分片_tabular残渣无标点15K文本_全部分片不超长() {
        List<ChunkData> chunks = chunkingService.structuralChunk(
                Collections.singletonList(paragraphNode(sampleB())), null);
        assertAllChunksWithinTolerance(chunks, "样本B tabular残渣");
    }

    @Test
    void 回归_结构分片_生产复合样本_全部分片不超长() {
        List<ChunkData> chunks = chunkingService.structuralChunk(
                Collections.singletonList(paragraphNode(sampleC())), null);
        assertAllChunksWithinTolerance(chunks, "样本C 生产复合形态");
    }

    // ========== [控制组] 规则纯文本路径既有硬切行为不回归 ==========

    @Test
    void 回归_规则分片_超长无分隔点文本_硬切兜底既有行为() {
        for (String sample : List.of(sampleA(), sampleB(), sampleC())) {
            List<ChunkData> chunks = chunkingService.chunk(sample, config);
            assertTrue(chunks.size() >= 2, "规则路径必须硬切成多片");
            for (ChunkData c : chunks) {
                assertTrue(c.getContent().length() <= CHUNK_LENGTH,
                        () -> "规则路径 chunk 长度 " + c.getContent().length() + " 超过 chunkLength=" + CHUNK_LENGTH);
            }
        }
    }

    // ========== [护栏] 正常句界文本分片行为不受修复影响 ==========

    @Test
    void 回归_结构分片_正常句界长文本_分片边界行为不回归() {
        String normal = "这是第一句正常文本，用于验证修复不影响常规切分。".repeat(60); // 含句号句界
        List<ChunkData> chunks = chunkingService.structuralChunk(
                Collections.singletonList(paragraphNode(normal)), null);
        assertTrue(chunks.size() >= 2, "含句界文本仍按句累积多片");
        assertAllChunksWithinTolerance(chunks, "正常句界文本");
    }

    // ========== 断言辅助 ==========

    private static void assertAllChunksWithinTolerance(List<ChunkData> chunks, String label) {
        assertTrue(chunks.size() >= 2,
                label + "：超长无句界文本必须被切碎成多片（缺陷态为单个巨片），实际 " + chunks.size() + " 片");
        for (ChunkData c : chunks) {
            assertTrue(c.getContent().length() <= LENGTH_TOLERANCE,
                    () -> label + "：chunk " + c.getId() + " 长度 " + c.getContent().length()
                            + " 超过 chunkLength×2=" + LENGTH_TOLERANCE
                            + "，头 60 字符=" + c.getContent().substring(0, Math.min(60, c.getContent().length())));
        }
        // text 类型分片不得被误判为 table/code（表格分支归 WP-CT 管辖，此处只锁 text）
        for (ChunkData c : chunks) {
            assertEquals("text", c.getChunkType(), label + "：chunkType 应保持 text");
        }
    }
}

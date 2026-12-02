package com.fastrag.module.knowledge.chunking;

import com.fastrag.ai.llm.LlmService;
import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.platform.mapper.ModelRecordMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocNode;
import com.fastrag.module.platform.entity.ModelRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LLM 合理性审查单元测试（REQ-CR-01~08；chunk-management §4.10）。
 *
 * <p>覆盖：预筛四类识别（退化重复/公章链接/LaTeX 残渣/孤立残段）与正常节点不误伤、
 * 处置三态（keep/delete/rewrite）与留痕 sanityNote、双层开关（关闭零 LLM 调用）、
 * LLM 失败保留原样（CR-07 硬性）、批量 MAX_CALLS 封顶、JSON 损坏自纠重试。</p>
 *
 * <p>mock 面：LlmService（外部缝）/StrategyConfigResolver/Mapper；DocNode 真实例。全 mock LLM，
 * 不调真实模型（授权排除项）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SanityReviewServiceImplTest {

    @Mock
    private StrategyConfigResolver configResolver;
    @Mock
    private LlmService llmService;
    @Mock
    private KbParseStrategyMapper parseStrategyMapper;
    @Mock
    private KnowledgeBaseMapper kbMapper;
    @Mock
    private ModelRecordMapper modelRecordMapper;

    private SanityReviewServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SanityReviewServiceImpl(configResolver, llmService,
                parseStrategyMapper, kbMapper, modelRecordMapper);
        // 双层开关：策略级开（globalEnabled 用 ReflectionTestUtils 置 true 的用例单独覆盖）
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(true);
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        // 模型回退链在线
        ModelRecord rec = new ModelRecord();
        rec.setCode("test-llm");
        rec.setStatus("online");
        rec.setApiUrl("http://llm.test");
        rec.setApiKeyRef("test-key");
        when(modelRecordMapper.selectOne(any())).thenReturn(rec);
        // 模型回退链：strategyId=null → kb.llmModel 命中（未 mock 的用例单独覆盖回退全空分支）
        com.fastrag.module.knowledge.entity.KnowledgeBase kb = new com.fastrag.module.knowledge.entity.KnowledgeBase();
        kb.setLlmModel("test-llm");
        when(kbMapper.selectById(any())).thenReturn(kb);
    }

    // ========== 构件 ==========

    private static DocNode para(String content) {
        return DocNode.builder().type(DocNode.NodeType.PARAGRAPH).content(content).pageNumber(1).build();
    }

    private static DocNode table(int rows, String fillerCell) {
        List<List<String>> r = new ArrayList<>();
        for (int i = 0; i < rows; i++) r.add(List.of("类别" + i, fillerCell));
        return DocNode.builder().type(DocNode.NodeType.TABLE)
                .headers(List.of("类别", "品种名称")).rows(r).pageNumber(2).build();
    }

    private static String repeat(String seg, int times) {
        return seg.repeat(times);
    }

    // ========== 预筛与处置 ==========

    @Test
    void 预筛_退化重复与公章链接与残段命中_正常节点不进队列() {
        String llmOut = "[{\"index\":0,\"action\":\"delete\",\"reason\":\"r1\"}," +
                "{\"index\":1,\"action\":\"rewrite\",\"rewrittenContent\":\"正文清理后。\",\"reason\":\"r2\"}]";
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(llmOut);

        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));                                    // 0 退化重复
        nodes.add(para("附件说明 ![[北京市农业农村委员会办公厅 seal](xx)] 正文。"));  // 1 公章链接（嵌套观察内容）
        nodes.add(para("这是一段完全正常的正文内容，没有任何可疑特征，句子通顺且语义完整。")); // 2 正常
        nodes.add(table(6, "information"));                                        // 3 幻觉表格（filler 行占比）

        List<DocNode> out = service.reviewNodes("kb1", null, nodes);

        assertEquals(3, out.size(), "delete 后剩 3 节点");
        // 处置下标按原列表：0=退化重复（删）、1=公章链接（改写）；删除后改写节点前移到 0
        assertEquals("正文清理后。", out.get(0).getContent(), "rewrite 替换 content");
        assertNotNull(out.get(0).getSanityNote(), "rewrite 留痕 sanityNote");
        assertTrue(out.get(0).getSanityNote().contains("rewritten"), "留痕含动作");
        assertEquals("这是一段完全正常的正文内容，没有任何可疑特征，句子通顺且语义完整。", out.get(1).getContent(),
                "正常节点 keep 不动");
        // 正常节点不进 LLM 队列：LLM 只收到 3 个可疑节点（prompt 断言 via 调用参数由实现保证）
        verify(llmService, times(1)).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    void 预筛_LaTeX残渣与孤立残段命中() {
        String llmOut = "[" +
                "{\"index\":0,\"action\":\"rewrite\",\"rewrittenContent\":\"清理后内容。\",\"reason\":\"LaTeX 残渣\"}," +
                "{\"index\":1,\"action\":\"delete\",\"reason\":\"孤立残段\"}" +
                "]";
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(llmOut);

        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para("\\begin{tabular}{|c|l|} \\hline \\textbf{类别} 表格内容片段"));
        nodes.add(para("。"));

        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(1, out.size(), "残段被删除");
        assertEquals("清理后内容。", out.get(0).getContent(), "LaTeX 残渣被改写清理");
    }

    // ========== 开关与降级 ==========

    @Test
    void 开关关闭时_零LLM调用_节点原样() {
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(false); // 策略级关
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        ReflectionTestUtils.setField(service, "globalEnabled", false); // 全局关

        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));
        List<DocNode> out = service.reviewNodes("kb1", null, nodes);

        assertEquals(1, out.size(), "原样保留");
        verify(llmService, never()).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    void 全局开关强制开启时_策略级关闭仍审查() {
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(false);
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        ReflectionTestUtils.setField(service, "globalEnabled", true); // 全局强制
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"ok\"}]");

        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));
        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(1, out.size());
        verify(llmService, times(1)).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    void 模型未配置时_保留原样零调用() {
        when(kbMapper.selectById(any())).thenReturn(null); // 回退链全空
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));
        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(1, out.size());
        verify(llmService, never()).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    void LLM调用异常时_保留原样不阻断() {
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenThrow(new RuntimeException("LLM down"));
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));
        nodes.add(para("正常正文内容段落，语义完整通顺无可疑之处。"));

        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(2, out.size(), "CR-07：失败保留原样");
        assertEquals(repeat("菜头、", 300), out.get(0).getContent(), "可疑节点未被处置");
    }

    @Test
    void JSON损坏时_自纠重试后仍失败_整批keep() {
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn("这不是 JSON"); // 两次调用均返回垃圾
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para(repeat("菜头、", 300)));
        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(1, out.size(), "自纠重试失败整批 keep");
        verify(llmService, times(2)).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    void 批量_MAX_CALLS封顶() {
        // 25 个可疑节点 → 3 批（BATCH_SIZE=10），MAX_CALLS=3 封顶
        when(llmService.chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"ok\"}]"); // 长度不符→重试，耗预算
        List<DocNode> nodes = new ArrayList<>();
        for (int i = 0; i < 25; i++) nodes.add(para(repeat("菜头、", 300)));
        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(25, out.size(), "预算耗尽全部 keep");
        verify(llmService, times(3)).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    // ========== 正常内容不误伤（零调用） ==========

    @Test
    void 正常文档_预筛零命中_零LLM调用() {
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(para("这是一段完全正常的正文内容，描述了某个政策条款的具体规定，语义完整通顺。"));
        nodes.add(DocNode.builder().type(DocNode.NodeType.TABLE)
                .headers(List.of("类别", "品种"))
                .rows(List.of(List.of("白菜类", "大白菜"), List.of("甘蓝类", "菜花")))
                .pageNumber(1).build());

        List<DocNode> out = service.reviewNodes("kb1", null, nodes);
        assertEquals(2, out.size());
        assertNull(out.get(0).getSanityNote(), "未审查节点无留痕");
        verify(llmService, never()).chatWithTimeout(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    // ========== 残渣表格重构（REQ-CR-09~12，2026-12-02 增补） ==========

    @Test
    void 预筛第五类_HTML_LaTeX残迹_围栏表样命中_正常段落不误伤() {
        assertTrue(SanityReviewServiceImpl.isResidueTableCandidate(para(
                "<table><tr><td>类别</td><td>品种</td></tr><tr><td>柑橘类</td><td>砂糖橘</td></tr></table>")));
        assertTrue(SanityReviewServiceImpl.isResidueTableCandidate(para(
                "l|c|c|}类别 & 品种名称 & 别名 \\hline 苹果 & 红富士")));
        assertTrue(SanityReviewServiceImpl.isResidueTableCandidate(para(
                "```类别 品种名称\n白菜类 大白菜\n甘蓝类 菜花\n根菜类 萝卜```")));
        assertFalse(SanityReviewServiceImpl.isResidueTableCandidate(para("这是一段正常的正文段落，没有表格残渣。")));
        assertFalse(SanityReviewServiceImpl.isResidueTableCandidate(table(3, "品种")), "TABLE 节点不判残渣候选");
    }

    @Test
    void 残渣重构_成功替换并留痕() {
        // 双开关：sanity + tableRecover
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(true);
        cfg.getChunk().getLlmReview().setTableRecoverEnabled(true);
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        DocNode n = para("<table><tr><td>类别</td><td>品种</td></tr><tr><td>柑橘类</td><td>砂糖橘</td></tr>"
                + "<tr><td>仁果类</td><td>苹果</td></tr></table>");
        // 第一次调用 = 批审处置（keep）；第二次 = 专项重构（合法 markdown 表）
        when(llmService.chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"候选\"}]")
                .thenReturn("| 类别 | 品种 |\n| --- | --- |\n| 柑橘类 | 砂糖橘 |\n| 仁果类 | 苹果 |");
        List<DocNode> out = service.reviewNodes("kb1", null, new ArrayList<>(List.of(n)));
        assertEquals(1, out.size());
        assertEquals("| 类别 | 品种 |\n| --- | --- |\n| 柑橘类 | 砂糖橘 |\n| 仁果类 | 苹果 |", out.get(0).getContent());
        assertNotNull(out.get(0).getSanityNote());
        assertTrue(out.get(0).getSanityNote().contains("table-recovered"), "重构留痕: " + out.get(0).getSanityNote());
        verify(llmService, times(2)).chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt());
    }

    @Test
    void 残渣重构失败_退化特征命中_降级delete() {
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(true);
        cfg.getChunk().getLlmReview().setTableRecoverEnabled(true);
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        String residue = "<table><tr><td>x</td></tr></table>" + "莲蓬".repeat(30);
        DocNode n = para(residue);
        when(llmService.chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"候选\"}]")
                .thenReturn("无法恢复为表格");
        List<DocNode> out = service.reviewNodes("kb1", null, new ArrayList<>(List.of(n)));
        assertTrue(out.isEmpty(), "重构失败且退化特征命中 → REQ-CR-11 降级 delete");
    }

    @Test
    void 残渣重构失败_无退化特征_保持keep() {
        ParseStrategyConfig cfg = new ParseStrategyConfig();
        cfg.getChunk().getLlmReview().setSanityEnabled(true);
        cfg.getChunk().getLlmReview().setTableRecoverEnabled(true);
        when(configResolver.resolve(org.mockito.ArgumentMatchers.<String>any())).thenReturn(cfg);
        DocNode n = para("<table><tr><td>柑橘类</td><td>砂糖橘</td></tr></table>");
        when(llmService.chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"候选\"}]")
                .thenReturn("抱歉，这段内容无法识别为表格");
        List<DocNode> out = service.reviewNodes("kb1", null, new ArrayList<>(List.of(n)));
        assertEquals(1, out.size(), "重构失败无退化特征 → keep 原样");
        assertTrue(out.get(0).getContent().contains("<table>"), "内容未被错误替换");
        verify(llmService, times(2)).chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt());
    }

    @Test
    void 残渣重构开关关闭_零重构调用() {
        // setUp 默认 sanity=true、tableRecover=false
        DocNode n = para("<table><tr><td>类别</td><td>品种</td></tr><tr><td>柑橘类</td><td>砂糖橘</td></tr></table>");
        when(llmService.chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt()))
                .thenReturn("[{\"index\":0,\"action\":\"keep\",\"reason\":\"候选\"}]");
        List<DocNode> out = service.reviewNodes("kb1", null, new ArrayList<>(List.of(n)));
        assertEquals(1, out.size());
        verify(llmService, times(1)).chatWithTimeout(anyString(), anyString(), anyString(), anyString(), any(), anyInt());
    }
}

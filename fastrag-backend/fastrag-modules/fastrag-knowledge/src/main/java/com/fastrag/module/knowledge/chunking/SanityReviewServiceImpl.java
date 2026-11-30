package com.fastrag.module.knowledge.chunking;

import com.fastrag.module.knowledge.config.StrategyConfigResolver;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import com.fastrag.module.knowledge.model.ParseStrategyConfig;
import com.fastrag.module.knowledge.parser.DocNode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fastrag.module.knowledge.entity.KnowledgeBase;
import com.fastrag.module.knowledge.mapper.KnowledgeBaseMapper;
import com.fastrag.module.platform.entity.ModelRecord;
import com.fastrag.module.platform.mapper.ModelRecordMapper;
import com.fastrag.ai.llm.LlmService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM 合理性审查实现（REQ-CR-01~08；chunk-management §4.10）。
 *
 * <p>流程：规则预筛四类可疑节点（省 token，无命中不调 LLM）→ 可疑节点按类型分批送 LLM
 * （JSON 处置数组 keep/delete/rewrite）→ 校验通过就地处置并留痕（DocNode.sanityNote）。</p>
 *
 * <p>降级（REQ-CR-07 硬性）：预筛零命中直接返回；LLM 不可用/超时/JSON 不可解析整批 keep；
 * 双层开关关闭或模型未配置/不在线直接返回。任何路径不抛出。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SanityReviewServiceImpl implements SanityReviewService {

    private final StrategyConfigResolver configResolver;
    private final LlmService llmService;
    private final KbParseStrategyMapper parseStrategyMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final ModelRecordMapper modelRecordMapper;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 全局总开关（yml: fastrag.chunk.llm-review.sanity-enabled，默认 false；REQ-CR-06） */
    @Value("${fastrag.chunk.llm-review.sanity-enabled:false}")
    private boolean globalEnabled;

    /** 单批送审节点数（对齐 ChunkReviewServiceImpl BATCH_SIZE 惯例） */
    private static final int BATCH_SIZE = 10;
    /** 单篇最大 LLM 调用次数（成本红线，对齐 4.1 MAX_CALLS 惯例） */
    private static final int MAX_CALLS = 3;
    /** 单次调用超时秒数（对齐 4.1） */
    private static final int TIMEOUT_SECONDS = 90;
    /** 送审单节点内容截断长度（省 token） */
    private static final int CONTENT_TRUNCATE = 1200;
    /** 退化重复检测：同 token 序列（≥2 字符）连续/近邻重复次数阈值 */
    private static final int DEGENERATE_REPEAT_THRESHOLD = 5;
    /** 公章/印章幻觉链接：![...seal...](...) 或 ![...印章...](...)（大小写不敏感） */
    private static final Pattern SEAL_LINK = Pattern.compile(
            "!\\[[^\\]]*(?:seal|印章|公章|委员会)[^\\]]*\\]\\([^)]*\\)", Pattern.CASE_INSENSITIVE);
    /** 残余 LaTeX 命令（E04 已剥 array 主形态，此处兜底残余：tabular/textbf/multirow/cline/begin{table}） */
    private static final Pattern LATEX_RESIDUE = Pattern.compile(
            "\\\\(?:begin|end)\\{(?:tabular|table|array)\\}|\\\\hline|\\\\textbf\\{|\\\\multirow|\\\\cline|\\\\underline\\{");
    /** 孤立残段：非表格节点内容 ≤2 字符 */
    private static final int ORPHAN_MAX_LEN = 2;

    @Override
    public List<DocNode> reviewNodes(String kbId, String strategyId, List<DocNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return nodes;
        // 双层开关（REQ-CR-06）：yml 全局（强制）OR 策略级 sanity.enabled
        boolean strategyEnabled = false;
        try {
            ParseStrategyConfig cfg = configResolver.resolve(strategyId);
            strategyEnabled = cfg.getChunk() != null
                    && cfg.getChunk().getLlmReview() != null
                    && cfg.getChunk().getLlmReview().isSanityEnabled();
        } catch (Exception e) {
            log.debug("[SanityReview] resolve strategy config failed: {}", e.getMessage());
        }
        if (!globalEnabled && !strategyEnabled) {
            log.info("[SanityReview] disabled (global={}, strategy sanity.enabled={}), skip review",
                    globalEnabled, strategyEnabled);
            return nodes;
        }
        // 模型回退链（对齐 4.1：策略 llmModel → kb.llmModel → kb.graphLlmModel）
        String model = resolveModel(strategyId, kbId);
        if (model == null || model.isBlank()) {
            log.warn("[SanityReview] no LLM model configured, skip review");
            return nodes;
        }
        ModelRecord rec = resolveRecord(model);
        if (rec == null) {
            log.warn("[SanityReview] model '{}' not online, skip review", model);
            return nodes;
        }

        // 规则预筛：可疑节点下标集合（无命中零 LLM 成本）
        List<Integer> suspicious = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) {
            DocNode n = nodes.get(i);
            if (isSuspicious(n)) suspicious.add(i);
        }
        if (suspicious.isEmpty()) {
            log.info("[SanityReview] no suspicious nodes, skip LLM review");
            return nodes;
        }
        log.info("[SanityReview] {} suspicious node(s) queued for LLM review", suspicious.size());

        // 分批送审（REQ-CR-05：MAX_CALLS 封顶；REQ-CR-07：失败整批 keep）
        int calls = 0;
        int reviewed = 0;
        int deleted = 0;
        int rewritten = 0;
        List<Integer> toDelete = new ArrayList<>();
        int b = 0;
        int batches = Math.min(MAX_CALLS, (suspicious.size() + BATCH_SIZE - 1) / BATCH_SIZE);
        while (b < batches) {
            int from = b * BATCH_SIZE;
            int to = Math.min(from + BATCH_SIZE, suspicious.size());
            List<Integer> batchIdx = suspicious.subList(from, to);
            boolean batchOk = false;
            for (int attempt = 1; attempt <= 2 && calls < MAX_CALLS; attempt++) {
                calls++;
                String prompt = buildPrompt(nodes, batchIdx, attempt == 2 ? "上次输出不是合法 JSON 处置数组，请严格按约定输出。" : null);
                String response;
                try {
                    response = llmService.chatWithTimeout(model, prompt, rec.getApiUrl(), rec.getApiKeyRef(),
                            null, TIMEOUT_SECONDS);
                } catch (Exception e) {
                    log.warn("[SanityReview] batch {}-{} LLM call failed ({}), keep original",
                            from, to - 1, e.getMessage());
                    break;
                }
                JsonNode arr = parseDisposition(response, batchIdx.size());
                if (arr == null) {
                    if (attempt == 2) {
                        log.warn("[SanityReview] batch {}-{} invalid JSON after retry, keep original", from, to - 1);
                    }
                    continue;
                }
                // 校验通过：就地处置（倒序收集删除项，避免索引位移）
                for (int k = 0; k < batchIdx.size(); k++) {
                    JsonNode d = arr.get(k);
                    String action = d == null ? "keep" : d.path("action").asText("keep");
                    int nodeIdx = batchIdx.get(k);
                    DocNode n = nodes.get(nodeIdx);
                    if ("delete".equalsIgnoreCase(action)) {
                        toDelete.add(nodeIdx);
                        n.setSanityNote(note("deleted", d.path("reason").asText(""), model));
                        deleted++;
                    } else if ("rewrite".equalsIgnoreCase(action)
                            && d.hasNonNull("rewrittenContent")
                            && !d.get("rewrittenContent").asText().isBlank()) {
                        n.setContent(d.get("rewrittenContent").asText());
                        n.setSanityNote(note("rewritten", d.path("reason").asText(""), model));
                        rewritten++;
                    } else {
                        n.setSanityNote(note("kept", d.path("reason").asText(""), model));
                    }
                }
                batchOk = true;
                break;
            }
            if (batchOk) reviewed += batchIdx.size();
            b++;
        }

        // 删除倒序执行
        toDelete.sort((x, y) -> y - x);
        for (int idx : toDelete) nodes.remove(idx);

        log.info("[SanityReview] done: suspicious={}, reviewed={}, deleted={}, rewritten={}, calls={}",
                suspicious.size(), reviewed, deleted, rewritten, calls);
        return nodes;
    }

    // ==================== 预筛（REQ-CR-02 识别特征） ====================

    /** 规则预筛：命中任一可疑特征即进 LLM 队列（无命中零 LLM 成本） */
    private static boolean isSuspicious(DocNode n) {
        if (n == null) return false;
        String c = n.getContent() == null ? "" : n.getContent();
        if (c.isBlank()) return false;
        // ① 退化重复：同 token 序列（≥2 字符）出现 ≥ 阈值次
        if (degenerateRepeatCount(c) >= DEGENERATE_REPEAT_THRESHOLD) return true;
        // ② 公章/印章幻觉链接
        if (SEAL_LINK.matcher(c).find()) return true;
        // ③ 残余 LaTeX 命令
        if (LATEX_RESIDUE.matcher(c).find()) return true;
        // ④ 孤立残段（非表格节点、内容 ≤2 字符；表格节点由 headers/rows 承载不受此判）
        if (n.getType() != DocNode.NodeType.TABLE && c.trim().length() <= ORPHAN_MAX_LEN) return true;
        // ⑤ 幻觉表格：TABLE 节点行内含大面积填充词或跨语言乱入（简化：information/信息 占比行数）
        if (n.getType() == DocNode.NodeType.TABLE && n.getRows() != null) {
            int filler = 0;
            for (List<String> row : n.getRows()) {
                if (row == null) continue;
                for (String cell : row) {
                    if (cell != null && cell.toLowerCase().matches(".*(information|信息).*")) { filler++; break; }
                }
            }
            if (!n.getRows().isEmpty() && filler >= Math.max(3, n.getRows().size() / 3)) return true;
        }
        return false;
    }

    /** 退化重复计数：出现 ≥2 次的最长重复短语的重复次数（简化实现：2~6 字滑窗最高频次） */
    private static int degenerateRepeatCount(String text) {
        String t = text.replaceAll("\\s+", "");
        if (t.length() < 10) return 1;
        int best = 1;
        for (int len = 2; len <= 6; len++) {
            Map<String, Integer> freq = new LinkedHashMap<>();
            for (int i = 0; i + len <= t.length(); i += len) {
                String seg = t.substring(i, i + len);
                freq.merge(seg, 1, Integer::sum);
            }
            for (int v : freq.values()) best = Math.max(best, v);
        }
        return best;
    }

    // ==================== Prompt 与解析 ====================

    private String buildPrompt(List<DocNode> nodes, List<Integer> idxs, String correction) {
        StringBuilder list = new StringBuilder();
        for (int k = 0; k < idxs.size(); k++) {
            DocNode n = nodes.get(idxs.get(k));
            String c = n.getContent() == null ? "" : n.getContent();
            if (c.length() > CONTENT_TRUNCATE) c = c.substring(0, CONTENT_TRUNCATE) + "…";
            list.append("【").append(k).append("】type=").append(n.getType())
                    .append(" page=").append(n.getPageNumber())
                    .append(" title=").append(n.getTitle() == null ? "-" : n.getTitle())
                    .append("\n内容：").append(c.replaceAll("\n", " ⏎ ")).append("\n\n");
        }
        String base = """
                你是文档解析质量审查员。以下是从解析产物中按规则预筛出的可疑节点（可能存在 OCR 幻觉、
                退化重复、页眉页脚残留、LaTeX 残渣、公章误识别为图片链接、孤立残段等问题）。
                请逐个判定处置方式：
                - keep：内容真实有效，保留原样（判定不了时一律 keep）
                - delete：内容是幻觉/垃圾/纯噪声（如退化重复填充、公章被误识别为图片链接、information 填充行表格），
                  整体删除
                - rewrite：内容主体有效但有残渣/残留，用 rewrittenContent 给出清理后的完整替换内容

                严格输出 JSON 数组（不要任何其他文字），每个元素形如：
                {"index":序号,"action":"keep|delete|rewrite","rewrittenContent":"仅 rewrite 时给","reason":"一句话理由"}

                待审节点：
                """ + list;
        return correction == null ? base : base + "\n" + correction;
    }

    /** 解析 LLM 输出为处置数组；长度不符或非法 JSON 返回 null（调用方决定重试或 keep） */
    private JsonNode parseDisposition(String response, int expectedSize) {
        try {
            String s = response.trim();
            int a = s.indexOf('[');
            int b2 = s.lastIndexOf(']');
            if (a < 0 || b2 <= a) return null;
            JsonNode arr = objectMapper.readTree(s.substring(a, b2 + 1));
            if (!arr.isArray() || arr.size() != expectedSize) return null;
            return arr;
        } catch (Exception e) {
            log.debug("[SanityReview] parse disposition failed: {}", e.getMessage());
            return null;
        }
    }

    /** 留痕摘要（REQ-CR-04）：动作+理由+模型，JSON 形态挂 DocNode.sanityNote */
    private String note(String action, String reason, String model) {
        try {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("sanityReview", action);
            m.put("reason", reason == null ? "" : reason);
            m.put("model", model);
            return objectMapper.writeValueAsString(m);
        } catch (Exception e) {
            return "{\"sanityReview\":\"" + action + "\"}";
        }
    }

    // ==================== 模型回退链与在线校验（对齐 4.1） ====================

    private String resolveModel(String strategyId, String kbId) {
        try {
            if (strategyId != null) {
                KbParseStrategyMapper accessor = parseStrategyMapper;
                var ps = accessor.selectById(strategyId);
                if (ps != null && ps.getLlmModel() != null && !ps.getLlmModel().isBlank()) return ps.getLlmModel();
            }
            KnowledgeBase kb = kbMapper.selectById(kbId);
            if (kb == null) return null;
            if (kb.getLlmModel() != null && !kb.getLlmModel().isBlank()) return kb.getLlmModel();
            return kb.getGraphLlmModel();
        } catch (Exception e) {
            log.warn("[SanityReview] resolve model failed: {}", e.getMessage());
            return null;
        }
    }

    private ModelRecord resolveRecord(String model) {
        try {
            return modelRecordMapper.selectOne(new LambdaQueryWrapper<ModelRecord>()
                    .eq(ModelRecord::getCode, model)
                    .eq(ModelRecord::getStatus, "online")
                    .last("LIMIT 1"));
        } catch (Exception e) {
            log.debug("[SanityReview] resolve model record '{}' failed: {}", model, e.getMessage());
            return null;
        }
    }
}

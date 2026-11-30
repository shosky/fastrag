package com.fastrag.module.knowledge.chunking;

import com.fastrag.module.knowledge.parser.DocNode;

import java.util.List;

/**
 * LLM 合理性审查（llm-review 增补，REQ-CR-01~08；chunk-management §4.10）。
 *
 * <p>解析（3）→ 切片（4）之间新增的 3.5 步：以 DocNode 节点为审查单元、以节点类型/页码/标题为上下文，
 * 对解析产物的结构合理性做判定与处置——区别于 4.1 分片边界审查（ChunkReviewService：分片后、
 * 相邻片 merge/split、守恒禁删字）。</p>
 *
 * <p>审查对象四类（决策快照 #5）：幻觉表格与退化重复段、页眉脚残留与 LaTeX 残渣、公章/印章幻觉链接、
 * 孤立残段。处置三态：keep / delete / rewrite（改写替换 content）——允许删除与改写是与边界审查
 * 「守恒」的根本差异；一切删除与改写必须留痕（DocNode.sanityNote，可审计可回溯）。</p>
 *
 * <p>降级硬性（REQ-CR-07）：LLM 不可用/超时/输出不可解析一律保留原节点继续分片，不阻断、不置错误终态
 * （对齐 conventions §3 与 REQ-SC-A02/D05 同款语义）。</p>
 */
public interface SanityReviewService {

    /**
     * 审查并处置节点列表（就地修改：delete 移除、rewrite 替换 content；keep 不动）。
     *
     * <p>调用方契约（REQ-CR-01/08）：在 parse 完成后、解析产物缓存 store 之前调用一次；
     * 双层开关关闭、模型未配置/不在线、LLM 调用失败时原样返回（恒不抛出）。</p>
     *
     * @param kbId      知识库 id（模型回退链 kb.llmModel / kb.graphLlmModel 输入）
     * @param strategyId 解析策略 id（策略级开关 chunk.llmReview.sanity.enabled 与策略 llmModel 输入；可为 null）
     * @param nodes     解析产物节点列表（可变，允许被本方法修改）
     * @return 处置后的节点列表（通常与入参同一实例）
     */
    List<DocNode> reviewNodes(String kbId, String strategyId, List<DocNode> nodes);
}

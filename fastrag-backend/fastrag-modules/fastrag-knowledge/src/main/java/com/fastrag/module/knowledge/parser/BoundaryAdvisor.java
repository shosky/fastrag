package com.fastrag.module.knowledge.parser;

/**
 * 灰区续表 LLM 边界裁决器（scan-chunking REQ-SC-G02，2026-12-02 增补）。
 *
 * <p>严格续表判定（REQ-CT-05 四条件）失败但弱信号成立（页相邻 + 行结构近似）时，由实现方把
 * 两表边界行送 LLM 判定是否续接。函数式接口便于测试 mock 与 IngestionConsumer 闭包接线；
 * 经 {@link ParseOptions} 瞬时注入解析器（非缓存键成分，canonicalOptions 显式八字段不含本字段）。</p>
 *
 * <p>降级语义（REQ-SC-G03 硬性）：返回 {@code null} 表示裁决失败（超时/坏 JSON/模型不可用），
 * 调用方一律保守不并，不置错误、不阻断摄入。</p>
 */
@FunctionalInterface
public interface BoundaryAdvisor {

    /**
     * 判定相邻两表是否为同一张表的跨页延续。
     *
     * @param prevHeaderSummary 前表表头（单元格 " | " 连接）
     * @param prevLastRow       前表末数据行（单元格 " | " 连接）
     * @param curHeaderSummary  续表表头
     * @param curFirstRow       续表首数据行
     * @return true=续接应合并；false=不合并；null=裁决失败（降级保守不并）
     */
    Boolean adjudicate(String prevHeaderSummary, String prevLastRow,
                       String curHeaderSummary, String curFirstRow);
}

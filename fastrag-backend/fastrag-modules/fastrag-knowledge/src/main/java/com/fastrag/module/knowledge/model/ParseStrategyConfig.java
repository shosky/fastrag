package com.fastrag.module.knowledge.model;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析策略配置（类型化分组，替代原 advanced 自由 JSON）。
 *
 * <p>分组结构：parse（解析）/ chunk（分片）/ index（索引）。</p>
 * <p>兼容读取：旧平铺字段（chunkLength / delimiter / tableMode 等）由
 * {@code StrategyConfigResolver} 映射进新结构，新分组字段优先。</p>
 */
@Data
@NoArgsConstructor
public class ParseStrategyConfig {

    /** 表格整片阈值缺省值（REQ-CT-04：advanced 未配置 / 显式 null 时回退 5000） */
    public static final int DEFAULT_TABLE_KEEP_WHOLE_CHARS = 5000;

    private ParseConfig parse = new ParseConfig();
    private ChunkConfig chunk = new ChunkConfig();
    private IndexConfig index = new IndexConfig();

    /** 解析配置组 */
    @Data
    @NoArgsConstructor
    public static class ParseConfig {
        /** 表格处理模式：structured / markdown / ignore */
        private String tableMode = "structured";
        /** 视频关键帧采样间隔（秒），仅 parseMethod=video/audio 生效 */
        private Integer keyframeIntervalSeconds;
        /** 关键帧 pHash 哈希阈值 */
        private Double keyframeHashThreshold;
        /**
         * 灰区续表 LLM 边界裁决开关（scan-chunking REQ-SC-G04，2026-12-02 增补，默认关闭）：
         * 严格续表判定失败但弱信号成立（页相邻+仅残迹+行结构近似）时，边界行送 LLM 判定续接
         * （MinerU llm_cell_merge 同型蓝图）。与 yml 全局 fastrag.parse.llm-merge-boundary-enabled
         * 构成双层开关；关闭时灰区对维持保守不并、零 LLM 调用。
         */
        private boolean llmMergeBoundaryEnabled = false;
    }

    /** 分片配置组 */
    @Data
    @NoArgsConstructor
    public static class ChunkConfig {
        /** 分片策略类型：rule_fixed / rule_recursive / structure_aware / semantic / parent_child / excel_row */
        private String strategy = "rule_fixed";
        /**
         * 子分片长度（父子分片模式下为子分片目标长度；父分片按标题层级聚合，最大长度 = 该值 × 2）
         * 段落累积至接近该值再落盘，超过才按句号切分
         */
        private int chunkLength = 1000;
        /** 相邻子分片重叠字符数 */
        private int overlap = 100;
        /** content 内嵌 Markdown 标题前缀（父级标题） */
        private boolean titlePrefix = true;
        /** 生成 title / headingPath 元数据 */
        private boolean headingPath = true;
        /** 纯文本兜底路径的分隔符（无 DocNode 时按分隔符切分） */
        private List<String> delimiters = new ArrayList<>(List.of("\n\n"));
        /** 父分片最大长度（仅 parent_child 策略生效），聚合后超过按句子边界二次切分 */
        private int parentMaxChunkLength = 2000;
        /** 父分片聚合标题层级（仅 parent_child 策略生效）：H1 / H2 / H3 / auto */
        private String parentAggLevel = "auto";
        /** 语义切片阈值（0~100，对应 0.0~1.0，仅 semantic 策略生效） */
        private int semanticThreshold = 30;
        /** 语义切片 Embedding 模型 code（仅 semantic 策略生效，空 = 系统默认） */
        private String embeddingModel = "";
        /**
         * 表格整片阈值（REQ-CT-01，2026-11-29 增补）：TABLE 原子单元 ≤ 该值时整片保留，
         * 不受 chunkLength 约束（单表跨行对照检索语义优先于分片长度均匀性）；
         * 超过阈值维持行组切 + 表头复制（splitTableByRow 既有机制）。
         * 适用 rule_fixed / structure_aware / parent_child（parent_child 下子片=整表 ≤ 阈值）；
         * excel_row 豁免（ADR-0012 切片自包含，本字段不触达）。
         * 兼容读取：旧 advanced JSON 无此字段 → 保留初始化默认；显式 null 由消费方回退
         * {@link #DEFAULT_TABLE_KEEP_WHOLE_CHARS}。零 DDL，仅 advanced JSON 承载（REQ-CT-04）。
         * 嵌入窗口感知 v1 未做：绑定小窗口嵌入模型时须同步调低该值。
         */
        private Integer tableKeepWholeChars = DEFAULT_TABLE_KEEP_WHOLE_CHARS;
        /** Excel 按行切片参数（仅 strategy=excel_row 消费，其余策略忽略；REQ-H01） */
        private ExcelRow excelRow;
        /** LLM 分片边界审查（仅 structure_aware 策略生效，切片后入库前执行；默认关闭） */
        private LlmReview llmReview = new LlmReview();
    }

    /**
     * LLM 分片边界审查参数组。启用后 structuralChunk 输出分批送 LLM 审查边界合理性
     * （碎片合并/混切拆分/切断论述对齐句界），LLM 仅输出调整方案、文字一个字不动，
     * 调整执行后做内容守恒校验，失败整批回退并标记未审。
     */
    @Data
    @NoArgsConstructor
    public static class LlmReview {
        /** 是否启用（默认关闭：涉及 LLM 调用成本与额外时延，按知识库自行开启） */
        private boolean enabled = false;
        /**
         * 合理性审查（sanity）开关（REQ-CR-06，2026-11-30 增补，默认关闭）：
         * 解析(3)→切片(4) 之间的 3.5 步——解析产物级 LLM 审查（幻觉表格/退化重复/页眉脚残留/
         * 公章幻觉链接/孤立残段的删除与改写，留痕 sanityNote）。与边界审查 enabled 相互独立。
         */
        private boolean sanityEnabled = false;
        /**
         * 残渣表格重构开关（chunk-management REQ-CR-12，2026-12-02 增补，默认关闭）：
         * 预筛第五类（HTML 表/LaTeX 数组残迹/围栏表样）命中时 LLM 将残渣重写为规范 markdown 表
         * （rewrite 态扩展）。随 sanity 总开关生效——sanity 关闭时本开关不生效。
         */
        private boolean tableRecoverEnabled = false;
    }

    /**
     * Excel 按行切片参数组（REQ-H03/H04）。行号一律 1-based（首行为 1）。
     * 保存期校验（ParseStrategyServiceImpl#validateExcelRowParams）保证合法性，运行时信任库内配置。
     */
    @Data
    @NoArgsConstructor
    public static class ExcelRow {
        /** 表头起始行，1-based ≥1 */
        private int headerStartRow;
        /** 表头结束行，≥headerStartRow 且区间 ≤5 行 */
        private int headerEndRow;
        /** 切分起始行，必须大于 headerEndRow */
        private int sliceStartRow;
        /** 切分行数软目标，缺省 100，仅下限 ≥1 强校验；上限由 {@link com.fastrag.module.knowledge.parser.ExcelRowSlicer} 4800 字符硬限兜底 */
        private int rowsPerSlice = 100;
    }

    /** 索引配置组 */
    @Data
    @NoArgsConstructor
    public static class IndexConfig {
        /** embedding 输入拼接字段（一期固定，二期开放配置） */
        private List<String> embedFields = new ArrayList<>(List.of("content", "headingPath", "fileName"));
    }
}

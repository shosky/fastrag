package com.fastrag.module.knowledge.parser;

/**
 * 解析产物缓存（IF-013，scan-chunking 链；ADR-0014 解析产物缓存）。
 *
 * <p>管线只见「文件字节 + 解析选项 + 策略 id 进，ParseResult 出（或 null 回退）」——键派生（哈希构成）、
 * 载荷序列化与版本门禁、白名单判定、MinIO 命名空间、回源清理全部隐藏（REQ-SC-D01/D06/D08）。
 * 旁路硬性：三个操作恒不抛出，任何缓存故障降级为无缓存路径，摄入主流程无感（REQ-SC-D02/D05）。</p>
 *
 * <p>缓存介质为 MinIO 对象存储、零 DDL（REQ-SC-D09）；格式白名单 pdf/video/audio（REQ-SC-D06）——
 * 重成本所在（扫描页逐页 OCR、关键帧 OCR+ASR、音频 ASR），docx/pptx 解析快且载荷含二进制，不缓存。</p>
 */
public interface ParseArtifactCache {

    /**
     * 查询解析产物缓存。白名单格式（pdf/video/audio）按内容寻址键查询；
     * 未命中/产物不可读/任何缓存故障一律返回 null（调用方回退完整解析）。
     * 幂等：同字节 + 同选项 + 同策略侧参数必得相同查询结果。
     */
    ParseResult load(byte[] fileBytes, ParseOptions options, String strategyId, String extension);

    /**
     * 解析成功后 best-effort 写入；非白名单格式 no-op；任何失败仅 warn 记账，
     * 不改变解析与分片主流程结果（REQ-SC-D04/D05）。
     */
    void store(byte[] fileBytes, ParseOptions options, String strategyId, String extension, ParseResult result);

    /**
     * 格式白名单判定（REQ-SC-D06/F01）：extension 是否在缓存白名单（pdf/video/audio 族）内。
     * 白名单外格式 load/store 零往返（no-op）；调用方可据此跳过缓存交互（策略预览 previewChunks
     * 接入判定复用同一判定，REQ-SC-F01——白名单唯一事实源在本实现）。
     */
    boolean supports(String extension);

    /**
     * 文件永久删除时的关联产物清理：按对象键回源哈希 → 内容前缀批量删除；
     * 失败仅记账，不阻断删除（REQ-SC-D08）。调用序约定：前置于原对象删除（需回源哈希）。
     */
    void purge(String objectKey);

    /**
     * 缓存键（内容寻址，与 kb_file 零关联——同内容文件共享条目）：
     * <ul>
     *   <li>fileSha256 —— 文件字节 SHA-256（hex 小写）；内容替换（replaceOriginalFile）→ 字节变 →
     *       自然指向新键（REQ-SC-D07）</li>
     *   <li>optionsModelHash —— SHA-256(ParseOptions 八字段规范化序列化 + "|" + llmModel + "|"
     *       + 有效解析方法)（hex 小写）；任一构成项变化 → 不同键，无跨参数命中（REQ-SC-D01）</li>
     * </ul>
     */
    record CacheKey(String fileSha256, String optionsModelHash) {
    }
}

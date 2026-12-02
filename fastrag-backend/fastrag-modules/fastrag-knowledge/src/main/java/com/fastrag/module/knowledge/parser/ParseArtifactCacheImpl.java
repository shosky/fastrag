package com.fastrag.module.knowledge.parser;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fastrag.infra.minio.MinioService;
import com.fastrag.module.knowledge.entity.KbParseStrategy;
import com.fastrag.module.knowledge.mapper.KbParseStrategyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 解析产物缓存实现（IF-013）：MinIO 内容寻址旁路（ADR-0014）。
 *
 * <p>对象键：{@code parse-cache/{fileSha256}/{optionsModelHash}.json}——内容寻址命名空间，
 * 独立于 {@code {kbId}/{fileId}/} 业务前缀（同内容文件天然共享条目，REQ-SC-D07）。
 * 载荷为 ParseResult 白名单字段投影 JSON（显式投影，ParseImage.data 等二进制字段永不进载荷），
 * 带 {@code v} 版本门禁：版本不符按未命中回退解析（REQ-SC-D02，对齐 ai-chunking layout.json 先例）。</p>
 *
 * <p>旁路硬语义（契约不变量）：load 恒不抛出（未命中/读失败/JSON 解析失败/版本不符/投影字段缺失
 * 一律返回 null 回退完整解析）；store 失败仅 warn 记账、不改变主流程结果（REQ-SC-D05 硬性：
 * 摄入不得因缓存写失败而失败、中断或置错误终态）；purge 失败仅记账不阻断删除（REQ-SC-D08）。</p>
 *
 * <p>键派生（REQ-SC-D01）：SHA256(文件字节) + SHA256(ParseOptions 八字段规范化序列化 + "|"
 * + llmModel + "|" + 有效解析方法)。llmModel = 策略侧增强模型（KbParseStrategy.llmModel，null 归一
 * "-"）；有效解析方法 = strategy.parseMethod 或按扩展名派发（与 DocumentParserImpl.parse 同规则）。
 * 八字段规范化序列化固定字段序 + null 归一 "-" + timeRanges 按键排序（确定性不依赖 Map 迭代序）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseArtifactCacheImpl implements ParseArtifactCache {

    /**
     * 载荷版本（版本门禁：不符按未命中，REQ-SC-D02）。升版触发条件有二，缺一不可漏：
     * <ol>
     *   <li>载荷 schema 变更（投影字段增删改）——旧条目自然孤儿化；</li>
     *   <li><b>任何改变 ParseResult 产物的解析器行为变更</b>——即便 schema 不变。旧条目是旧行为的
     *       产物，不升版则同字节文件重传/重分片命中旧产物、修复对其不生效。</li>
     * </ol>
     * 版本史：v1 初版；<b>v2</b>（2026-11-29）——E04 array 归一化 / B05 选择性跨页合并 /
     * E02·E03 标题判定上线后未升版，修复前构建写入的 v1 条目仍被判有效，生产实证
     * （鲜活农产品通知 chunk_11 的 array 残渣与旧构建产物逐字相同），诊断后升 v2 使其失效；v3——跨页续表合并（REQ-CT-05）与表格行豁免页眉脚清理上线，节点新增 pageEnd，旧条目是未合并的逐页表。v4——LLM 合理性审查（REQ-CR-01~08，3.5 步）上线且位于 store 之前，
     * 载荷语义改为「审查后产物」；旧条目是未审查产物，命中会跳过 sanity 审查。v5（2026-12-01）——
     * E04 保守门放宽至反斜杠残缺形态（裸 begin{array}/hline/text{...}，页 12 真件 node 15 实证），
     * 旧条目含未归一化的脚手架穿透文本（同文件 chunk_12/13 垃圾片根因），按 REQ-SC-D10 纪律升版使其失效。
     * v6（2026-12-01）——跨页续表合并容噪（页码残迹节点不再打断合并链，重摄真件附件2 实证断为两段），
     * 旧条目是未容噪合并的产物，命中会维持切碎状态。v7（2026-12-02）——灰区 LLM 边界裁决（REQ-SC-G01~G03，
     * 表头漂移续表对合并）与残渣表格重构（REQ-CR-09~12）上线，旧条目是未裁决/未重构产物，命中会
     * 维持漏拼与残渣状态（REQ-SC-D10 纪律第五次执行）。
     */
    static final int PAYLOAD_VERSION = 7;
    /** 缓存对象命名空间（内容寻址，独立于 {kbId}/{fileId}/ 业务前缀，REQ-SC-D07/D08） */
    static final String CACHE_NAMESPACE = "parse-cache";

    /**
     * 白名单格式（REQ-SC-D06）：pdf + 视频/音频扩展名（与 MediaExtractor VIDEO/AUDIO_EXTENSIONS、
     * 消费端 AUDIO_EXTENSIONS 同源；video/audio 为解析方法语义的格式名，tdd 以此传参）。
     */
    private static final Set<String> WHITELIST_EXTENSIONS = Set.of(
            "pdf", "video", "audio",
            "mp4", "avi", "mov", "mkv", "flv", "wmv", "webm",
            "mp3", "wav", "m4a", "aac", "ogg", "flac", "wma");

    private final MinioService minioService;
    private final KbParseStrategyMapper strategyMapper;

    /** 真 ObjectMapper（内部持有；载荷为显式投影 Map/JsonNode，无 JavaTime 等模块需求） */
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ==================== load：旁路查询（恒不抛出） ====================

    @Override
    public ParseResult load(byte[] fileBytes, ParseOptions options, String strategyId, String extension) {
        if (!isWhitelisted(extension)) return null; // REQ-SC-D06：白名单外零 MinIO 往返
        String objectKey = null;
        try {
            objectKey = objectKeyFor(fileBytes, options, strategyId, extension);
            try (InputStream in = minioService.download(objectKey)) {
                JsonNode root = objectMapper.readTree(in);
                if (root.path("v").asInt(0) != PAYLOAD_VERSION) {
                    log.info("[ParseCache] payload version mismatch (expect v{}), fallback to full parse: {}",
                            PAYLOAD_VERSION, objectKey);
                    return null;
                }
                JsonNode pr = root.path("parseResult");
                if (!pr.isObject()) {
                    log.info("[ParseCache] payload missing parseResult projection, fallback to full parse: {}", objectKey);
                    return null;
                }
                return rebuildParseResult(pr);
            }
        } catch (Exception e) {
            // 旁路降级（REQ-SC-D02）：未命中/读失败/产物不可读一律 null 回退完整解析，摄入不中断
            // REQ-SC-F02（批次 5 增量）：日志可判别——对象不存在 = 旁路正常态记 INFO；
            // 真实故障（读失败/网络/反序列化）记 WARN 带原因（两轮 run 均无法从日志判别的观测性缺陷）
            if (isObjectNotFound(e)) {
                log.info("[ParseCache] 缓存未命中（对象不存在）: key={}", objectKey);
            } else {
                log.warn("[ParseCache] load failed (fallback to full parse, non-blocking): key={}, reason={}",
                        objectKey, e.getMessage());
            }
            return null;
        }
    }

    @Override
    public boolean supports(String extension) {
        return isWhitelisted(extension);
    }

    // ==================== store：best-effort 写入（恒不抛出） ====================

    @Override
    public void store(byte[] fileBytes, ParseOptions options, String strategyId, String extension, ParseResult result) {
        if (!isWhitelisted(extension)) return; // REQ-SC-D06：解析维持现状零缓存往返
        if (result == null || fileBytes == null || fileBytes.length == 0) return;
        try {
            String objectKey = objectKeyFor(fileBytes, options, strategyId, extension);
            byte[] json = objectMapper.writeValueAsBytes(buildPayload(extension, result));
            try (InputStream in = new ByteArrayInputStream(json)) {
                minioService.upload(objectKey, in, "application/json");
            }
            // REQ-SC-F02（批次 5 增量）：store 成功记 INFO（键+字节数）——观测实证两轮 run
            // 均无法从日志确认 store 成功（原 debug 级在默认 INFO 配置下不可见）
            log.info("[ParseCache] stored parse artifact: {} ({} bytes)", objectKey, json.length);
        } catch (Exception e) {
            // REQ-SC-D05 硬性：写失败仅 warn 记账并继续分片主流程——不得失败/中断/置错误终态
            log.warn("[ParseCache] store failed (best-effort, non-blocking): {}", e.getMessage());
        }
    }

    /** 对象不存在判别（REQ-SC-F02）：本地实现抛「文件下载失败」+ NoSuchFileException cause；
     *  MinIO/S3 SDK 语义为 NoSuchKey / does not exist——cause 链与消息双通道判别，避免把
     *  「旁路正常态未命中」误报为故障。 */
    private static boolean isObjectNotFound(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.nio.file.NoSuchFileException) return true;
            String m = t.getMessage();
            if (m != null && (m.contains("对象不存在") || m.contains("does not exist") || m.contains("NoSuchKey"))) {
                return true;
            }
        }
        return false;
    }

    // ==================== purge：按内容前缀清理（恒不抛出） ====================

    @Override
    public void purge(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) return;
        try {
            byte[] fileBytes;
            try (InputStream in = minioService.download(objectKey)) {
                fileBytes = in.readAllBytes();
            }
            // 同内容全部参数变体聚合于 parse-cache/{fileSha256}/ 前缀，批量清理（REQ-SC-D08）
            minioService.deleteByPrefix(CACHE_NAMESPACE + "/" + sha256Hex(fileBytes) + "/");
        } catch (Exception e) {
            // REQ-SC-D08：清理失败仅记账不阻断删除；孤儿对象登记后续处置（本期无自动过期清理）
            log.warn("[ParseCache] purge failed for {} (non-blocking): {}", objectKey, e.getMessage());
        }
    }

    // ==================== 键派生 ====================

    /** 对象键：parse-cache/{fileSha256}/{optionsModelHash}.json（内容寻址，REQ-SC-D01/D07） */
    private String objectKeyFor(byte[] fileBytes, ParseOptions options, String strategyId, String extension) {
        CacheKey key = deriveKey(fileBytes, options, strategyId, extension);
        return CACHE_NAMESPACE + "/" + key.fileSha256() + "/" + key.optionsModelHash() + ".json";
    }

    /**
     * 键派生（REQ-SC-D01/D07）：文件字节 SHA-256 + 八字段规范化序列化 + llmModel + 有效解析方法。
     * 键不含原始 strategyId——不同策略 id 在同 llmModel/同解析方法下共享条目（内容寻址语义）。
     */
    private CacheKey deriveKey(byte[] fileBytes, ParseOptions options, String strategyId, String extension) {
        KbParseStrategy strategy = strategyId != null ? strategyMapper.selectById(strategyId) : null;
        String llmModel = strategy != null && strategy.getLlmModel() != null ? strategy.getLlmModel() : "-";
        String method = strategy != null ? strategy.getParseMethod() : null;
        if (method == null || method.isBlank() || "default".equals(method)) {
            // 有效解析方法按扩展名派发（与 DocumentParserImpl.parse 同规则，design Deviation ②）
            method = ParseMethodRegistry.resolveByExtension(extension);
        }
        String canonical = canonicalOptions(options) + "|" + llmModel + "|" + method;
        return new CacheKey(sha256Hex(fileBytes), sha256Hex(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * ParseOptions 八字段规范化序列化（REQ-SC-D01）：固定字段序 + null 归一 "-"，
     * timeRanges 按键排序（确定性由本方法保证，不依赖 ObjectMapper 的 Map 迭代序）。
     */
    private String canonicalOptions(ParseOptions o) {
        StringBuilder sb = new StringBuilder();
        sb.append("ocrEngine=").append(norm(o != null ? o.getOcrEngine() : null));
        sb.append(";asrEngine=").append(norm(o != null ? o.getAsrEngine() : null));
        sb.append(";language=").append(norm(o != null ? o.getLanguage() : null));
        sb.append(";encoding=").append(norm(o != null ? o.getEncoding() : null));
        sb.append(";videoStrategy=").append(norm(o != null ? o.getVideoStrategy() : null));
        sb.append(";keyframeInterval=").append(o != null && o.getKeyframeInterval() != null ? o.getKeyframeInterval() : "-");
        sb.append(";fileName=").append(norm(o != null ? o.getFileName() : null));
        sb.append(";timeRanges=");
        if (o == null || o.getTimeRanges() == null || o.getTimeRanges().isEmpty()) {
            sb.append('-');
        } else {
            sb.append(o.getTimeRanges().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .map(e -> e.getKey() + "=" + e.getValue()[0] + "," + e.getValue()[1])
                    .collect(Collectors.joining("|")));
        }
        return sb.toString();
    }

    private String norm(String v) {
        return v == null || v.isBlank() ? "-" : v;
    }

    private boolean isWhitelisted(String extension) {
        return extension != null && WHITELIST_EXTENSIONS.contains(extension.toLowerCase().trim());
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ==================== 载荷投影（白名单字段，零二进制） ====================

    /**
     * 缓存载荷（ParseResult 白名单字段投影，schema 见 modules/scan-chunking.md ## 实体）：
     * pdf → text/pages/pageTitles/nodes（DocNode 投影：type/level/title/content/headers/rows/
     * imageKey/pageNumber）；video/audio → text/pages(1)/segments（text/startTime/endTime）。
     * 显式投影而非整对象序列化——ParseImage.data 等二进制字段永不进载荷（零二进制核实）。
     */
    private Map<String, Object> buildPayload(String extension, ParseResult r) {
        Map<String, Object> pr = new LinkedHashMap<>();
        pr.put("text", r.getText());
        pr.put("pages", r.getPages());
        if (r.getPageTitles() != null && !r.getPageTitles().isEmpty()) {
            Map<String, String> titles = new LinkedHashMap<>();
            r.getPageTitles().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> titles.put(String.valueOf(e.getKey()), e.getValue()));
            pr.put("pageTitles", titles);
        }
        // REQ-SC-F03（批次 5 增量）：扫描页集合随载荷投影——缓存命中后重分片的表格低置信标记
        // 与首摄同口径；空集合省略（增量字段，旧 v1 载荷缺项 → rebuild 留空 → 标记跳过，优雅降级）
        if (r.getOcrPageNumbers() != null && !r.getOcrPageNumbers().isEmpty()) {
            pr.put("ocrPageNumbers", r.getOcrPageNumbers());
        }
        if (r.getNodes() != null && !r.getNodes().isEmpty()) {
            List<Map<String, Object>> nodes = new ArrayList<>();
            for (DocNode n : r.getNodes()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", n.getType() != null ? n.getType().name() : null);
                m.put("level", n.getLevel());
                m.put("title", n.getTitle());
                m.put("content", n.getContent());
                m.put("headers", n.getHeaders());
                m.put("rows", n.getRows());
                m.put("imageKey", n.getImageKey());
                m.put("pageNumber", n.getPageNumber());
                m.put("pageEnd", n.getPageEnd());   // 跨页续表末页（REQ-CT-05）；单页节点为 null
                nodes.add(m);
            }
            pr.put("nodes", nodes);
        }
        if (r.getSegments() != null && !r.getSegments().isEmpty()) {
            List<Map<String, Object>> segs = new ArrayList<>();
            for (ParseResult.ChunkTimeSegment s : r.getSegments()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("text", s.getText());
                m.put("startTime", s.getStartTime());
                m.put("endTime", s.getEndTime());
                segs.add(m);
            }
            pr.put("segments", segs);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", PAYLOAD_VERSION);
        payload.put("format", normalizedFormat(extension));
        payload.put("parseResult", pr);
        return payload;
    }

    /** 白名单格式归一（载荷 format 字段）：pdf / video / audio */
    private String normalizedFormat(String extension) {
        String e = extension == null ? "" : extension.toLowerCase().trim();
        if ("pdf".equals(e)) return "pdf";
        if (Set.of("video", "mp4", "avi", "mov", "mkv", "flv", "wmv", "webm").contains(e)) return "video";
        return "audio";
    }

    /** 载荷 → ParseResult 字段级重建（投影的逆变换；字段缺失/类型不符由旁路语义兜底） */
    private ParseResult rebuildParseResult(JsonNode pr) {
        ParseResult.ParseResultBuilder builder = ParseResult.builder()
                .text(pr.path("text").asText(null))
                .pages(pr.path("pages").asInt(1));
        JsonNode titles = pr.path("pageTitles");
        if (titles.isObject()) {
            Map<Integer, String> map = new LinkedHashMap<>();
            titles.fields().forEachRemaining(f -> map.put(Integer.valueOf(f.getKey()), f.getValue().asText()));
            builder.pageTitles(map);
        }
        JsonNode ocrPages = pr.path("ocrPageNumbers");
        if (ocrPages.isArray() && ocrPages.size() > 0) {
            java.util.Set<Integer> set = new java.util.LinkedHashSet<>();
            for (JsonNode p : ocrPages) {
                set.add(p.asInt());
            }
            builder.ocrPageNumbers(set);
        }
        JsonNode nodes = pr.path("nodes");
        if (nodes.isArray() && nodes.size() > 0) {
            List<DocNode> list = new ArrayList<>();
            for (JsonNode n : nodes) {
                DocNode.DocNodeBuilder nb = DocNode.builder();
                String type = n.path("type").asText(null);
                if (type != null) nb.type(DocNode.NodeType.valueOf(type));
                if (n.hasNonNull("level")) nb.level(n.get("level").asInt());
                if (n.hasNonNull("title")) nb.title(n.get("title").asText());
                if (n.hasNonNull("content")) nb.content(n.get("content").asText());
                if (n.hasNonNull("headers")) {
                    nb.headers(objectMapper.convertValue(n.get("headers"), new TypeReference<List<String>>() {
                    }));
                }
                if (n.hasNonNull("rows")) {
                    nb.rows(objectMapper.convertValue(n.get("rows"), new TypeReference<List<List<String>>>() {
                    }));
                }
                if (n.hasNonNull("imageKey")) nb.imageKey(n.get("imageKey").asText());
                if (n.hasNonNull("pageNumber")) nb.pageNumber(n.get("pageNumber").asInt());
                if (n.hasNonNull("pageEnd")) nb.pageEnd(n.get("pageEnd").asInt());
                list.add(nb.build());
            }
            builder.nodes(list);
        }
        JsonNode segs = pr.path("segments");
        if (segs.isArray() && segs.size() > 0) {
            List<ParseResult.ChunkTimeSegment> list = new ArrayList<>();
            for (JsonNode s : segs) {
                list.add(ParseResult.ChunkTimeSegment.builder()
                        .text(s.path("text").asText(null))
                        .startTime(s.hasNonNull("startTime") ? s.get("startTime").asDouble() : null)
                        .endTime(s.hasNonNull("endTime") ? s.get("endTime").asDouble() : null)
                        .build());
            }
            builder.segments(list);
        }
        return builder.build();
    }
}

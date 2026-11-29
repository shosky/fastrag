package com.fastrag.module.knowledge;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * S4 回归与零面守护（tdd/ingest-resilience.md §2 S4；REQ-IR-A02/B03 + 约束）。
 *
 * <p>ScanChunkingZeroSurfaceGuardTest 同款纯文本结构扫描（零 DB 依赖），防本链及后续链
 * 无意引入新面：</p>
 * <ul>
 *   <li>零 DDL：init-scripts/schema.sql 与 SchemaInitializer 均无 ingest-resilience 相关标识，
 *       skipped 终态为 kb_file.status 自由字符串值（零 DDL 的结构断言）；</li>
 *   <li>零新端点：knowledge 控制器无 ingest-resilience 相关 mapping、infra 无控制器
 *       （REQ-IR-B03：processing-status 既有端点复用，受理语义零新增契约面）；</li>
 *   <li>配置单点：application.yml spring.rabbitmq 块新增键集合 = {connection-timeout}；</li>
 *   <li>processing-status 契约零漂移：getProcessingStatus 四键结构与状态机不变
 *       （受理语义的承载契约——前端轮询零改动依据）。</li>
 * </ul>
 */
class IngestionResilienceZeroSurfaceGuardTest {

    // ---------- 定位 ----------

    /** 从当前工作目录向上查找仓库内相对路径（fastrag-backend 根下；模块深度变化不受影响） */
    private static Path locateBackendPath(String relative) {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve(relative);
            if (Files.exists(candidate)) return candidate;
            dir = dir.getParent();
        }
        return fail("未找到 " + relative + "（从 " + Paths.get("").toAbsolutePath() + " 向上查找失败）");
    }

    private static String readString(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            return fail("读取失败 " + path + ": " + e.getMessage());
        }
    }

    /** 收集目录下全部 .java 文件文本（path → content） */
    private static List<String[]> javaSourcesUnder(String relativeDir) {
        Path root = locateBackendPath(relativeDir);
        List<String[]> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(p -> p.toString().endsWith(".java")).forEach(p ->
                    out.add(new String[]{root.relativize(p).toString(), readString(p)}));
        } catch (IOException e) {
            return fail("目录遍历失败 " + root + ": " + e.getMessage());
        }
        return out;
    }

    /**
     * spring.rabbitmq 键集（keySet 遍历——stringPropertyNames 只含 String 值键，
     * 数值/布尔标量（connection-timeout=3000、retry.enabled=true 等）会被漏掉）。
     */
    private static List<String> readYmlSpringRabbitmqKeys() {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new FileSystemResource(
                locateBackendPath("fastrag-bootstrap/src/main/resources/application.yml").toFile()));
        Properties props = factory.getObject();
        List<String> keys = new ArrayList<>();
        for (Object name : props.keySet()) {
            String key = String.valueOf(name);
            if (key.startsWith("spring.rabbitmq")) keys.add(key);
        }
        java.util.Collections.sort(keys);
        return keys;
    }

    // ---------- 1. [守护] 双处 DDL 时 [零变更]（约束：零 DDL） ----------

    @Test
    void 守护_双处DDL时_零变更() {
        String schemaSql = readString(locateBackendPath("init-scripts/schema.sql")).toLowerCase(Locale.ROOT);
        String initializer = readString(locateBackendPath(
                "fastrag-bootstrap/src/main/java/com/fastrag/config/SchemaInitializer.java"))
                .toLowerCase(Locale.ROOT);
        for (String[] src : List.of(new String[]{"schema.sql", schemaSql},
                new String[]{"SchemaInitializer.java", initializer})) {
            assertTrue(!src[1].contains("ingest_resilience") && !src[1].contains("ingest-resilience"),
                    () -> src[0] + " 不得出现 ingest-resilience 相关 DDL 标识（止损读既有 deleted_at 列，零 DDL）");
        }
        // skipped 为 kb_file.status 自由字符串字面值（非列/非索引）：schema.sql 全文零出现
        assertTrue(!schemaSql.contains("skipped"),
                "schema.sql 不得出现 skipped 标识（止损终态为自由字符串值，零 DDL）");
        // SchemaInitializer 的 skipped 仅允许出现在既有吞错降级日志文案中，不得进入 DDL 上下文
        for (String line : initializer.split("\n")) {
            if (line.contains("skipped")) {
                assertTrue(!(line.contains("alter table") || line.contains("add column")
                                || line.contains("create table") || line.contains("create index")),
                        () -> "SchemaInitializer 出现 skipped 的 DDL 上下文行: " + line.trim());
            }
        }
    }

    // ---------- 2. [守护] 控制器面时 [零新端点]（REQ-IR-B03/约束） ----------

    @Test
    void 守护_控制器面时_零新端点() {
        List<String[]> knowledgeSources = javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java");
        for (String[] src : knowledgeSources) {
            String content = src[1].toLowerCase(Locale.ROOT);
            for (String line : content.split("\n")) {
                String trimmed = line.trim();
                boolean mapping = trimmed.startsWith("@getmapping") || trimmed.startsWith("@postmapping")
                        || trimmed.startsWith("@putmapping") || trimmed.startsWith("@deletemapping")
                        || trimmed.startsWith("@patchmapping") || trimmed.startsWith("@requestmapping");
                assertTrue(!(mapping && (trimmed.contains("resilience") || trimmed.contains("stop-loss")
                                || trimmed.contains("zombie"))),
                        () -> src[0] + " 出现 ingest-resilience 新端点 mapping: " + trimmed);
            }
        }
        // infra 零控制器（发布缝/执行器 bean 属基础设施域，受理语义零新增契约面）
        for (String[] src : javaSourcesUnder("fastrag-infra/src/main/java")) {
            assertTrue(!src[1].contains("@RestController"),
                    () -> src[0] + " infra 域不得出现控制器（零新端点约束）");
        }
        // processing-status 既有端点复用（不被删除/改名——受理语义的承载契约）
        String fileController = readString(locateBackendPath(
                "fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/controller/FileController.java"));
        assertTrue(fileController.contains("@GetMapping(\"/{id}/processing-status\")"),
                "processing-status 既有端点必须保持（REQ-IR-B03 零新端点、复用既有）");
    }

    // ---------- 3. [守护] 配置面时 [connection-timeout 唯一新增键]（配置单点约束） ----------

    @Test
    void 守护_配置面时_connectionTimeout唯一新增键() {
        List<String> keys = readYmlSpringRabbitmqKeys();
        assertEquals(List.of(
                        "spring.rabbitmq.connection-timeout",
                        "spring.rabbitmq.host",
                        "spring.rabbitmq.listener.simple.acknowledge-mode",
                        "spring.rabbitmq.listener.simple.prefetch",
                        "spring.rabbitmq.listener.simple.retry.enabled",
                        "spring.rabbitmq.listener.simple.retry.initial-interval",
                        "spring.rabbitmq.listener.simple.retry.max-attempts",
                        "spring.rabbitmq.password",
                        "spring.rabbitmq.port",
                        "spring.rabbitmq.username",
                        "spring.rabbitmq.virtual-host"),
                keys,
                "配置单点约束：spring.rabbitmq 块新增键集合 = {connection-timeout}，其余键集与现状一致");
    }

    // ---------- 4. [回归] processing-status 端点时 [响应结构与状态机零变更]（REQ-IR-B03） ----------

    @Test
    void 回归_processingStatus端点时_响应结构与状态机零变更() {
        String fileServiceImpl = readString(locateBackendPath(
                "fastrag-modules/fastrag-knowledge/src/main/java/com/fastrag/module/knowledge/service/impl/FileServiceImpl.java"));
        // 四键结构不变（fileId/status/progress/stage——受理语义下前端轮询依赖的响应面）
        assertTrue(fileServiceImpl.contains("r.put(\"fileId\", f.getId())"), "processing-status 四键结构: fileId");
        assertTrue(fileServiceImpl.contains("r.put(\"status\", f.getStatus())"), "processing-status 四键结构: status");
        assertTrue(fileServiceImpl.contains("r.put(\"progress\""), "processing-status 四键结构: progress");
        assertTrue(fileServiceImpl.contains("r.put(\"stage\""), "processing-status 四键结构: stage");
    }
}

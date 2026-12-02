package com.fastrag.module.knowledge;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * S6 零面结构守护（tdd/scan-chunking.md §2 S6；REQ-SC-D09/A04/D08）。
 *
 * <p>SourcePreviewZeroSurfaceGuardTest 同款结构扫描（纯文本、零 DB 依赖），防本链及后续链
 * 无意引入新面：</p>
 * <ul>
 *   <li>零 DDL：init-scripts/schema.sql 与 SchemaInitializer 均无 parse-cache/scan-chunking
 *       相关标识（REQ-SC-D09，缓存产物走 MinIO 对象）；</li>
 *   <li>零新端点：knowledge 控制器无 scan-chunking/parse-cache 相关 mapping（契约：三项治理行为
 *       解析器内部化 + 缓存深接口不立缝，零新错误码）；</li>
 *   <li>无批量回填路径：ParseArtifactCache/isScanBaseImage/joinOcr 触达面仅 parser 包定义与实现 +
 *       IngestionConsumer + FileServiceImpl（purge 前置接入），无 @Scheduled/批量端点共存
 *       （仅新摄入与重分片两条管线执行路径，存量不回填，REQ-SC-A04）。</li>
 * </ul>
 */
class ScanChunkingZeroSurfaceGuardTest {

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

    // ---------- 1. [守护] 双处 DDL 时 [零变更]（REQ-SC-D09） ----------

    @Test
    void 守护_双处DDL时_零变更() {
        String schemaSql = readString(locateBackendPath("init-scripts/schema.sql")).toLowerCase(Locale.ROOT);
        String initializer = readString(locateBackendPath(
                "fastrag-bootstrap/src/main/java/com/fastrag/config/SchemaInitializer.java"))
                .toLowerCase(Locale.ROOT);
        for (String source : List.of(schemaSql, initializer)) {
            assertTrue(!source.contains("parse-cache"), "DDL 双处不得出现 parse-cache 标识（缓存产物走 MinIO 对象，零 DDL）");
            assertTrue(!source.contains("parse_cache"), "schema.sql/SchemaInitializer 不得出现 parse_cache 标识（零 DDL）");
            assertTrue(!source.contains("scan_chunking"), "DDL 双处不得出现 scan_chunking 标识（零 DDL）");
        }
    }

    // ---------- 2. [守护] 控制器面时 [零新端点]（契约：解析器内部化 + 缓存不立缝） ----------

    @Test
    void 守护_控制器面时_零新端点() {
        List<String[]> sources = javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java");
        for (String[] src : sources) {
            String content = src[1].toLowerCase(Locale.ROOT);
            for (String line : content.split("\n")) {
                String trimmed = line.trim();
                boolean mapping = trimmed.startsWith("@getmapping") || trimmed.startsWith("@postmapping")
                        || trimmed.startsWith("@putmapping") || trimmed.startsWith("@deletemapping")
                        || trimmed.startsWith("@patchmapping") || trimmed.startsWith("@requestmapping");
                assertTrue(!(mapping && (trimmed.contains("scan-chunking") || trimmed.contains("parse-cache")
                                || trimmed.contains("parsecache"))),
                        () -> src[0] + " 出现 scan-chunking/parse-cache 新端点 mapping: " + trimmed);
            }
        }
    }

    // ---------- 3. [守护] 四行为与缓存触达面时 [仅管线接入无批量回填]（REQ-SC-A04/D08） ----------

    @Test
    void 守护_四行为与缓存触达面时_仅管线接入无批量回填() {
        Set<String> callers = new TreeSet<>();
        for (String[] src : javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java")) {
            if (src[1].contains("ParseArtifactCache") || src[1].contains("isScanBaseImage")
                    || src[1].contains("joinOcr")) {
                callers.add(src[0].replace(java.io.File.separatorChar, '/'));
                // 四行为与缓存仅两条管线执行路径（新摄入 + 重分片）；不得出现定时批量回填
                assertTrue(!src[1].contains("@Scheduled"),
                        () -> src[0] + " 同时出现 ParseArtifactCache/isScanBaseImage/joinOcr 与 @Scheduled——禁止批量回填路径（REQ-SC-A04）");
            }
        }
        assertEquals(Set.of(
                        "com/fastrag/module/knowledge/parser/ParseArtifactCache.java",
                        "com/fastrag/module/knowledge/parser/ParseArtifactCacheImpl.java",
                        "com/fastrag/module/knowledge/parser/ParseOptions.java",
                        "com/fastrag/module/knowledge/parser/MediaExtractor.java",
                        "com/fastrag/module/knowledge/parser/DocumentParserImpl.java",
                        "com/fastrag/module/knowledge/consumer/IngestionConsumer.java",
                        "com/fastrag/module/knowledge/service/impl/FileServiceImpl.java"),
                callers,
                "触达面集合 = parser 包定义与实现（含 ParseOptions/灰区裁决器，REQ-SC-G 接线）+ IngestionConsumer + FileServiceImpl（purge 前置接入），无批量端点共存（REQ-SC-A04/D08）");
    }
}

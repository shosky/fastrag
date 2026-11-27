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
 * S6 零面结构守护（tdd/source-preview.md §2 S6；kb-core REQ-B07/C01/C03/C04 + REQ-B06）。
 *
 * <p>SkillDdlParityTest 式结构扫描（纯文本、零 DB 依赖），防本链及后续链无意引入新面：</p>
 * <ul>
 *   <li>零 DDL：init-scripts/schema.sql 与 SchemaInitializer 均无 source-preview 相关新增（REQ-B07）；</li>
 *   <li>零新端点：knowledge 控制器无 anchor / source-preview 相关 mapping（REQ-C01/C04）；</li>
 *   <li>零新 permitAll：SecurityConfig 免登录面仅 onlyoffice-editing 既有 raw/callback 两项（REQ-C01）；</li>
 *   <li>零新 forcesave 入口：forcesave 触达面与改造前集合一致（REQ-C03）；</li>
 *   <li>无批量回填路径：computePageAnchors 触达面仅 IF-012 与摄入消费方，无定时任务入口（REQ-B06）。</li>
 * </ul>
 */
class SourcePreviewZeroSurfaceGuardTest {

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

    // ---------- 1. [守护] 双处 DDL 时 [零变更]（REQ-B07） ----------

    @Test
    void 守护_双处DDL时_sourcePreview零新增() {
        String schemaSql = readString(locateBackendPath("init-scripts/schema.sql")).toLowerCase(Locale.ROOT);
        String initializer = readString(locateBackendPath(
                "fastrag-bootstrap/src/main/java/com/fastrag/config/SchemaInitializer.java"))
                .toLowerCase(Locale.ROOT);
        for (String source : List.of(schemaSql, initializer)) {
            assertTrue(!source.contains("source_preview"), "schema.sql/SchemaInitializer 不得出现 source_preview 标识（零 DDL）");
            assertTrue(!source.contains("page_anchor"), "schema.sql/SchemaInitializer 不得出现 page_anchor 标识（零 DDL）");
            assertTrue(!source.contains("source-preview"), "DDL 双处不得出现 source-preview 标识（零 DDL）");
        }
        // 页码落既有列：kb_chunk 的 page_number / page_range 早已存在（本链零 DDL 的前提）
        assertTrue(schemaSql.contains("page_number") && schemaSql.contains("page_range"),
                "kb_chunk 既有 page_number/page_range 列必须存在（页码落既有列，REQ-B07）");
    }

    // ---------- 2. [守护] 控制器面时 [零新端点]（REQ-C01/C04） ----------

    @Test
    void 守护_控制器面时_零新端点() {
        List<String[]> sources = javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java");
        for (String[] src : sources) {
            String content = src[1].toLowerCase(Locale.ROOT);
            // 锚定/预览复用既有端点；既有 ai-chunk-preview 与 /preview 不受影响，
            // 这里守护的是本链不得新增 anchor / source-preview 相关 mapping
            for (String line : content.split("\n")) {
                String trimmed = line.trim();
                boolean mapping = trimmed.startsWith("@getmapping") || trimmed.startsWith("@postmapping")
                        || trimmed.startsWith("@putmapping") || trimmed.startsWith("@deletemapping")
                        || trimmed.startsWith("@patchmapping") || trimmed.startsWith("@requestmapping");
                assertTrue(!(mapping && (trimmed.contains("anchor") || trimmed.contains("source-preview"))),
                        () -> src[0] + " 出现 source-preview 新端点 mapping: " + trimmed);
            }
        }
    }

    // ---------- 3. [守护] 安全白名单时 [零新 permitAll]（REQ-C01） ----------

    @Test
    void 守护_安全白名单时_零新permitAll() {
        String securityConfig = readString(locateBackendPath(
                "fastrag-security/src/main/java/com/fastrag/security/config/SecurityConfig.java"))
                .toLowerCase(Locale.ROOT);
        // 既有免登录面保持：onlyoffice raw / callback 两项
        assertTrue(securityConfig.contains("/onlyoffice/raw"), "既有 raw 免登录面必须保留");
        assertTrue(securityConfig.contains("/onlyoffice/callback"), "既有 callback 免登录面必须保留");
        // 零新增：source-preview 相关路径不得进入白名单
        assertTrue(!securityConfig.contains("anchor"), "SecurityConfig 不得出现 anchor 白名单项");
        assertTrue(!securityConfig.contains("source-preview"), "SecurityConfig 不得出现 source-preview 白名单项");
    }

    // ---------- 4. [守护] forcesave 面时 [零新入口]（REQ-C03） ----------

    @Test
    void 守护_forcesave面时_零新入口() {
        Set<String> callers = new TreeSet<>();
        for (String[] src : javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java")) {
            if (src[1].contains("forceSave")) {
                callers.add(src[0].replace(java.io.File.separatorChar, '/'));
            }
        }
        assertEquals(Set.of(
                        "com/fastrag/module/knowledge/controller/OnlyOfficeController.java",
                        "com/fastrag/module/knowledge/service/OnlyOfficeService.java",
                        "com/fastrag/module/knowledge/service/impl/OnlyOfficeServiceImpl.java"),
                callers,
                "forcesave 触达面必须与改造前集合一致（无新调用方，REQ-C03）");
    }

    // ---------- 5. [守护] 存量回填探测时 [无批量回填路径]（REQ-B06） ----------

    @Test
    void 守护_存量回填探测时_无批量回填路径() {
        Set<String> callers = new TreeSet<>();
        for (String[] src : javaSourcesUnder("fastrag-modules/fastrag-knowledge/src/main/java")) {
            if (src[1].contains("computePageAnchors")) {
                callers.add(src[0].replace(java.io.File.separatorChar, '/'));
                // 页码富化唯一入口是摄入管线（新摄入 + 重新分片）；不得出现定时批量回填
                assertTrue(!src[1].contains("@Scheduled"),
                        () -> src[0] + " 同时出现 computePageAnchors 与 @Scheduled——禁止批量回填路径（REQ-B06）");
            }
        }
        assertEquals(Set.of(
                        "com/fastrag/module/knowledge/parser/PageAnchorEnricher.java",
                        "com/fastrag/module/knowledge/parser/PageAnchorEnricherImpl.java",
                        "com/fastrag/module/knowledge/consumer/IngestionConsumer.java"),
                callers,
                "computePageAnchors 触达面 = IF-012 定义 + 摄入消费方（无批量回填入口，REQ-B06）");
    }
}

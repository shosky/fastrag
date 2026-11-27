package com.fastrag.module.knowledge.parser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S1 docx 转换借页主链（tdd/source-preview.md §2 S1；contract IF-012；kb-core REQ-B02/B03）。
 *
 * <p>mock 边界：Document Server 转换 HTTP 通道（JDK HttpServer 起真端点，成功/失败/超时/不可达
 * 四分支）；PDFBox 用真实例（测试内 PDFBox 生成多页样本，映射断言不 mock 解析）。</p>
 *
 * <p>逐用例对照 tdd 表：转换可用映射 / HTTP≥400 / 读超时 / 连接拒绝 / 响应缺 fileUrl / error 码 /
 * 双开关零网络调用 / 空文本缺项 / 表格分片保守性 / 幂等 / 空列表边界。</p>
 */
class PageAnchorEnricherImplTest {

    private HttpServer server;
    private AtomicInteger requestCount;
    private int port;

    /** 转换响应模式 */
    private static final int MODE_OK = 0;          // fileUrl → 指向本服务 /sample.pdf
    private static final int MODE_HTTP_500 = 1;    // HTTP 500
    private static final int MODE_MISSING_URL = 2; // 200 JSON 但缺 fileUrl
    private static final int MODE_ERROR_CODE = 3;  // 200 JSON error 码
    private static final int MODE_HANG = 4;        // 挂起（读超时用）

    private volatile int mode = MODE_OK;
    /** /sample.pdf 返回的 PDF 字节（每次用例重设） */
    private volatile byte[] samplePdf = new byte[0];

    /** enricher 传给转换服务的原文 URL（url 模式：DS 侧回访下载；实现不自行下载该 URL，mock 无须实现） */
    private static final String SOURCE_URL = "http://127.0.0.1:1/source.docx";

    @BeforeEach
    void startServer() throws IOException {
        requestCount = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/converter", exchange -> {
            requestCount.incrementAndGet();
            int m = mode;
            if (m == MODE_HANG) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            byte[] body;
            int status;
            switch (m) {
                case MODE_HTTP_500 -> {
                    body = "internal error".getBytes(StandardCharsets.UTF_8);
                    status = 500;
                }
                case MODE_MISSING_URL -> {
                    body = "{\"endConvert\":true,\"percent\":100}".getBytes(StandardCharsets.UTF_8);
                    status = 200;
                }
                case MODE_ERROR_CODE -> {
                    body = "{\"error\":-3}".getBytes(StandardCharsets.UTF_8);
                    status = 200;
                }
                default -> {
                    body = ("{\"endConvert\":true,\"fileUrl\":\"http://127.0.0.1:" + port
                            + "/sample.pdf\",\"fileType\":\"pdf\",\"percent\":100}")
                            .getBytes(StandardCharsets.UTF_8);
                    status = 200;
                }
            }
            if (m == MODE_OK) {
                // REST url 模式请求形状锁定（ADR-0013 实测：ashx multipart 形态本部署无路由）
                var req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!req.contains("\"c\":\"convert\"") || !req.contains(SOURCE_URL)
                        || !req.contains("\"outputtype\":\"pdf\"")) {
                    status = 400;
                    body = "bad convert request shape".getBytes(StandardCharsets.UTF_8);
                }
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/sample.pdf", exchange -> {
            byte[] pdf = samplePdf;
            exchange.getResponseHeaders().set("Content-Type", "application/pdf");
            exchange.sendResponseHeaders(200, pdf.length == 0 ? -1 : pdf.length);
            if (pdf.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(pdf);
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private PageAnchorEnricherImpl enricher(int readTimeoutMs) {
        return new PageAnchorEnricherImpl(true, true, "http://127.0.0.1:" + port, 5000, readTimeoutMs);
    }

    // ========== 样本构件 ==========

    /** PDFBox 真实生成多页样本 PDF（每页若干行文本；ASCII 以内 Standard14 字体可编码） */
    private static final PDType1Font HELVETICA = new PDType1Font(Standard14Fonts.FontName.HELVETICA);

    private static byte[] pdfOfPages(List<List<String>> pages) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (List<String> lines : pages) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    int y = 720;
                    for (String line : lines) {
                        cs.beginText();
                        cs.setFont(HELVETICA, 11);
                        cs.newLineAtOffset(60, y);
                        cs.showText(line);
                        cs.endText();
                        y -= 24;
                    }
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 三页标准样本：1/2/3 页各含一段正文；第 2 页附一张表格的平文本行 */
    private byte[] threePagePdf() throws IOException {
        return pdfOfPages(List.of(
                List.of("Introduction Overview",
                        "Alpha paragraph appears on the first page of the sample document."),
                List.of("Data Section",
                        "Beta paragraph appears on the second page of the sample document.",
                        "Quarter Revenue Profit",
                        "Q1 1520 540"),
                List.of("Conclusion Notes",
                        "Gamma paragraph appears on the third page of the sample document.")));
    }

    // ========== [转换] 多页 docx 且服务可用时 [按转换分页映射] ==========

    @Test
    void 转换_多页docx且服务可用时_按转换分页映射() throws Exception {
        samplePdf = threePagePdf();
        PageAnchorEnricherImpl enricher = enricher(5000);
        List<String> chunks = List.of(
                "Alpha paragraph appears on the first page of the sample document.",
                "Beta paragraph appears on the second page of the sample document.",
                "| Quarter | Revenue | Profit |\n| --- | --- | --- |\n| Q1 | 1520 | 540 |",
                "Gamma paragraph appears on the third page of the sample document.");

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL, chunks);

        assertEquals(4, anchors.size(), () -> "anchors=" + anchors);
        assertEquals(1, anchors.get(0).pageNumber());
        assertEquals(2, anchors.get(1).pageNumber());
        assertEquals(2, anchors.get(2).pageNumber(), "Markdown 表格分片命中其所在页");
        assertEquals(3, anchors.get(3).pageNumber());
        // pageRange = 同值字符串
        assertEquals("1", anchors.get(0).pageRange());
        assertEquals("2", anchors.get(1).pageRange());
        assertEquals("3", anchors.get(3).pageRange());
    }

    // ========== [转换] HTTP ≥400 时 [空映射不抛] ==========

    @Test
    void 转换_HTTP大于等于400时_空映射不抛() {
        mode = MODE_HTTP_500;
        PageAnchorEnricherImpl enricher = enricher(5000);

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page of the sample document."));

        assertTrue(anchors.isEmpty(), "转换失败降级空映射");
        assertEquals(1, requestCount.get(), "无重试（仅一次转换请求）");
    }

    // ========== [转换] 读超时（>60s 预算）时 [空映射不抛，耗时≈预算即返回] ==========

    @Test
    void 转换_读超时时_空映射不抛且按预算返回() {
        mode = MODE_HANG;
        long startedAt = System.currentTimeMillis();
        PageAnchorEnricherImpl enricher = enricher(400);

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page of the sample document."));

        long elapsed = System.currentTimeMillis() - startedAt;
        assertTrue(anchors.isEmpty(), "超时降级空映射");
        assertTrue(elapsed < 3000, "读超时=硬防线：应在预算附近返回而非无限等，实际 " + elapsed + "ms");
    }

    // ========== [转换] 连接拒绝时 [空映射不抛] ==========

    @Test
    void 转换_连接拒绝时_空映射不抛() throws Exception {
        // 先占一个空闲端口再释放 → 连接该端口必被拒绝
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        PageAnchorEnricherImpl enricher =
                new PageAnchorEnricherImpl(true, true, "http://127.0.0.1:" + closedPort, 1000, 2000);

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page of the sample document."));

        assertTrue(anchors.isEmpty(), "不可达降级空映射");
    }

    // ========== [转换] 响应缺 fileUrl / 含 error 码时 [空映射不抛] ==========

    @Test
    void 转换_响应缺fileUrl时_空映射不抛() {
        mode = MODE_MISSING_URL;
        PageAnchorEnricherImpl enricher = enricher(5000);

        assertTrue(enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page.")).isEmpty());
    }

    @Test
    void 转换_响应含error码时_空映射不抛() {
        mode = MODE_ERROR_CODE;
        PageAnchorEnricherImpl enricher = enricher(5000);

        assertTrue(enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page.")).isEmpty());
    }

    // ========== [开关] convert.enabled=false / onlyoffice.enabled=false 时 [零网络调用] ==========

    @Test
    void 开关_convert关闭时_零网络调用() {
        PageAnchorEnricherImpl enricher =
                new PageAnchorEnricherImpl(true, false, "http://127.0.0.1:" + port, 5000, 5000);

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page."));

        assertTrue(anchors.isEmpty());
        assertEquals(0, requestCount.get(), "开关关闭必须零 HTTP 交互");
    }

    @Test
    void 开关_总开关关闭时_零网络调用() {
        PageAnchorEnricherImpl enricher =
                new PageAnchorEnricherImpl(false, true, "http://127.0.0.1:" + port, 5000, 5000);

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL,
                List.of("Alpha paragraph appears on the first page."));

        assertTrue(anchors.isEmpty(), "总开关优先");
        assertEquals(0, requestCount.get(), "总开关关闭必须零 HTTP 交互");
    }

    // ========== [映射] 空文本条目时 [缺项] ==========

    @Test
    void 映射_空文本条目时_缺项() throws Exception {
        samplePdf = threePagePdf();
        PageAnchorEnricherImpl enricher = enricher(5000);
        List<String> chunks = List.of(
                "",
                "   ",
                "Alpha paragraph appears on the first page of the sample document.");

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL, chunks);

        assertNull(anchors.get(0), "空串条目缺项");
        assertNull(anchors.get(1), "空白条目缺项");
        assertEquals(1, anchors.get(2).pageNumber(), "其余条目正常映射");
    }

    // ========== [映射] 表格分片（Markdown 序列化文本）时 [不误映射] ==========

    @Test
    void 映射_表格分片落在真实第二页时_绝不映射到其他页() throws Exception {
        samplePdf = threePagePdf();
        PageAnchorEnricherImpl enricher = enricher(5000);

        // Markdown 序列化的表格分片（内容真实存在于第 2 页）
        String tableChunk = "| Quarter | Revenue | Profit |\n| --- | --- | --- |\n| Q1 | 1520 | 540 |";
        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL, List.of(tableChunk));

        if (!anchors.isEmpty()) {
            assertEquals(2, anchors.get(0).pageNumber(), "要么缺项要么映射到第 2 页，绝不映射到其他页");
        }
        // 文本在多页重复（歧义）时 → 缺项，绝不任选一页
        byte[] duplicated = pdfOfPages(List.of(
                List.of("Shared Heading Text"),
                List.of("Shared Heading Text")));
        samplePdf = duplicated;
        Map<Integer, PageAnchor> ambiguous =
                enricher.computePageAnchors(SOURCE_URL, List.of("Shared Heading Text"));
        assertTrue(ambiguous.isEmpty(), "多页重复文本（歧义）必须缺项");
    }

    // ========== [映射] 空白噪声 + 行首标题路径上下文时 [按正文所在页映射] ==========

    @Test
    void 映射_空白噪声与标题路径上下文时_按正文所在页映射() throws Exception {
        // 第 1 页：章节标题（分片器把它复制进同节每个分片的开头）；第 2 页：在词中换行的正文段落
        // （PDF 抽取在换行处带插入空格「pag e」）；第 3 页：短正文
        samplePdf = pdfOfPages(List.of(
                List.of("Chapter Two Standards Overview For Small Business Packages"),
                List.of("Beta paragraph appears on the second pag",
                        "e of the sample document."),
                List.of("Monthly plan starts at 1399.")));
        PageAnchorEnricherImpl enricher = enricher(5000);
        List<String> chunks = List.of(
                // ① 分片文本在标点后带序列化空格、PDF 在词中换行：两侧空格噪声不同
                "Beta  paragraph appears on the second page of  the sample document.",
                // ② 行首标题路径远长于正文：不得被标题票拉到标题所在页
                "# Chapter Two Standards Overview For Small Business Packages\n\n### Monthly plan\n"
                        + "Monthly plan starts at 1399.");

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL, chunks);

        assertEquals(2, anchors.size(), () -> "anchors=" + anchors);
        assertEquals(2, anchors.get(0).pageNumber(), "空白噪声不影响包含判定");
        assertEquals(3, anchors.get(1).pageNumber(), "行首标题路径上下文不得把分片拉到标题所在页");
    }

    // ========== [映射] 跨页分片时 [主导页（既有裁决，S4 管线装配测试同语义）] ==========

    @Test
    void 映射_跨页分片时_锚定主导页() throws Exception {
        // 分片开头在第 1 页、绝大部分文字在第 2 页（票数占优）——页锚取主导页第 2 页
        samplePdf = pdfOfPages(List.of(
                List.of("Intro of a cross page paragraph that"),
                List.of("continues here with much more text to make",
                        "the second page dominant in votes.")));
        PageAnchorEnricherImpl enricher = enricher(5000);
        List<String> chunks = List.of(
                "Intro of a cross page paragraph that continues here with much more text "
                        + "to make the second page dominant in votes.",
                "Intro of a cross page paragraph that");

        Map<Integer, PageAnchor> anchors = enricher.computePageAnchors(SOURCE_URL, chunks);

        assertEquals(2, anchors.size(), () -> "anchors=" + anchors);
        assertEquals(2, anchors.get(0).pageNumber(), "跨页分片锚定主导页");
        assertEquals("2", anchors.get(0).pageRange(), "单页锚：pageRange 与 pageNumber 同值");
        assertEquals(1, anchors.get(1).pageNumber());
        assertEquals("1", anchors.get(1).pageRange());
    }

    // ========== [幂等] 同输入重复调用时 [同映射] ==========

    @Test
    void 幂等_同输入重复调用时_同映射() throws Exception {
        samplePdf = threePagePdf();
        PageAnchorEnricherImpl enricher = enricher(5000);
        List<String> chunks = List.of(
                "Alpha paragraph appears on the first page of the sample document.",
                "Beta paragraph appears on the second page of the sample document.");

        Map<Integer, PageAnchor> first = enricher.computePageAnchors(SOURCE_URL, chunks);
        Map<Integer, PageAnchor> second = enricher.computePageAnchors(SOURCE_URL, chunks);

        assertEquals(first, second);
    }

    // ========== [边界] 空列表时 [空映射] ==========

    @Test
    void 边界_空列表时_空映射() {
        PageAnchorEnricherImpl enricher = enricher(5000);
        assertTrue(enricher.computePageAnchors(SOURCE_URL, List.of()).isEmpty());
        assertTrue(enricher.computePageAnchors(null, List.of("any")).isEmpty(), "空字节无从锚定");
        assertTrue(enricher.computePageAnchors(SOURCE_URL, null).isEmpty());
    }

    // ========== [HTTP 版本] 转换客户端锁 HTTP/1.1（B8，2026-11-25 诊断） ==========

    @Test
    void http版本_转换客户端锁_http11() throws Exception {
        // 默认 HTTP/2 随明文请求发 h2c 升级头，本部署 DS nginx→converter 直接 502（同一请求
        // HTTP/2 升级=502、强制 HTTP/1.1=200 实证）——客户端必须显式锁 HTTP/1.1
        PageAnchorEnricherImpl enricher = enricher(5000);
        java.lang.reflect.Field f = PageAnchorEnricherImpl.class.getDeclaredField("httpClient");
        f.setAccessible(true);
        java.net.http.HttpClient client = (java.net.http.HttpClient) f.get(enricher);
        if (client == null) {
            // 懒构建：触发一次真实构建（空内容走短路前无法建 client，这里用反射建不了就调它）。
            // computePageAnchors 对不可达端点会降级空映射并顺带构建 client。
            enricher.computePageAnchors("http://127.0.0.1:1/unreachable", List.of("x"));
            client = (java.net.http.HttpClient) f.get(enricher);
        }
        assertTrue(client != null, "调用后 client 应已构建");
        assertEquals(java.net.http.HttpClient.Version.HTTP_1_1, client.version(), "必须锁 HTTP/1.1（h2c 升级头在 DS nginx 下 502）");
    }
}

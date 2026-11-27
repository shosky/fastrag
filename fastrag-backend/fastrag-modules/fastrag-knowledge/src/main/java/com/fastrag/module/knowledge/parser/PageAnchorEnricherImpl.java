package com.fastrag.module.knowledge.parser;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 分片页码富化实现（IF-012）：docx 经 OnlyOffice Document Server 转换借页 → PDFBox 逐页文本
 * → 归一化保守映射 → 失败留空降级（kb-core REQ-B02/B03，ADR-0013 转换借页）。
 *
 * <p>转换通道：POST {@code {onlyoffice.convert.base-url}/converter/ConvertService.ashx}
 * （multipart 字段 file / filetype=docx / title / async=false / outputtype=pdf），
 * 成功响应 JSON 含 {@code fileUrl}，下载该 URL 得 PDF 字节；失败响应含 {@code error} 码。</p>
 *
 * <p>降级硬语义（契约不变量）：转换 HTTP 失败 / 超时 / 连接拒绝 / 响应缺 fileUrl / 下载失败
 * → 空映射正常返回；开关 {@code onlyoffice.enabled=false} 或 {@code onlyoffice.convert.enabled=false}
 * → 直接空映射零网络调用；无重试。页码缺失永不阻塞摄入主流程（kb-core REQ-B03）。</p>
 *
 * <p>映射保守性：归一化（空白折叠 / 全半角 / 去 Markdown 表格符号 / 去图片占位与上下文标记）后，
 * 取「分片文本前缀在各页文本中的最长包含命中」——命中长度不足或并列最长（歧义）一律缺项，
 * 绝不映射到错误页。</p>
 */
@Slf4j
@Service
public class PageAnchorEnricherImpl implements PageAnchorEnricher {

    /** OnlyOffice 总开关（与 OnlyOfficeServiceImpl 同源 {@code onlyoffice.enabled}，缺省 false 与现状一致） */
    @Value("${onlyoffice.enabled:false}")
    private boolean onlyofficeEnabled;

    /** docx 转换借页总开关；false=管线不调转换、docx 页码恒空（kb-core REQ-B05 同径降级） */
    @Value("${onlyoffice.convert.enabled:true}")
    private boolean convertEnabled;

    /** Document Server 公开端口（转换服务 /converter 经其代理） */
    @Value("${onlyoffice.convert.base-url:http://localhost:8082}")
    private String convertBaseUrl;

    /** 连接超时（契约钉住 5000ms） */
    @Value("${onlyoffice.convert.connect-timeout-ms:5000}")
    private int connectTimeoutMs;

    /** 读超时=单文件转换硬防线（契约钉住 60000ms）；超时按错误模式降级，不重试 */
    @Value("${onlyoffice.convert.read-timeout-ms:60000}")
    private int readTimeoutMs;

    /** 懒构建的共享 HTTP 客户端（immutable / 线程安全） */
    private volatile HttpClient httpClient;

    /** 映射命中的保守下限（去空白后的归一化字符数）：唯一命中的计票总量低于该值视为无锚定证据 */
    static final int MIN_MATCH_CHARS = 12;
    /** 计票窗口长度（去空白后的归一化字符数）：足以在一页文本内唯一标识一段正文 */
    static final int VOTE_WINDOW_CHARS = 24;
    /** 窗口滑动步长（半窗重叠：窗口起点与段落、表格行边界无关即可命中） */
    static final int VOTE_WINDOW_STRIDE = 12;

    /** 测试缝：显式注入配置（缺省构造走 Spring @Value 注入） */
    public PageAnchorEnricherImpl(boolean onlyofficeEnabled, boolean convertEnabled, String convertBaseUrl,
                                  int connectTimeoutMs, int readTimeoutMs) {
        this.onlyofficeEnabled = onlyofficeEnabled;
        this.convertEnabled = convertEnabled;
        this.convertBaseUrl = convertBaseUrl;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    public PageAnchorEnricherImpl() {
    }

    @Override
    public Map<Integer, PageAnchor> computePageAnchors(String sourceUrl, List<String> chunkContents) {
        // 契约 Pre 守护：空输入直接空映射（空列表/空 URL 无从锚定）
        if (sourceUrl == null || sourceUrl.isBlank()
                || chunkContents == null || chunkContents.isEmpty()) {
            return Map.of();
        }
        // 契约不变量：任一开关关闭 → 直接空映射，零网络调用
        if (!onlyofficeEnabled || !convertEnabled) {
            return Map.of();
        }
        try {
            byte[] pdfBytes = convertDocxToPdf(sourceUrl);
            if (pdfBytes == null || pdfBytes.length == 0) {
                log.warn("[PageAnchor] docx conversion returned no PDF, page anchors skipped (degrade)");
                return Map.of();
            }
            List<String> pageTexts = extractPageTexts(pdfBytes);
            if (pageTexts.isEmpty()) {
                log.warn("[PageAnchor] converted PDF has no extractable text, page anchors skipped (degrade)");
                return Map.of();
            }
            return mapChunksToPages(chunkContents, pageTexts);
        } catch (Exception e) {
            // 降级硬语义：任何失败（HTTP 失败/超时/连接拒绝/解析失败）不向调用方传播异常
            log.warn("[PageAnchor] docx page anchor computation failed, degrade to empty (non-blocking): {}",
                    e.getMessage());
            return Map.of();
        }
    }

    // ========== 转换通道（OnlyOffice Conversion API） ==========

    /**
     * docx → PDF 转换（{@code POST /converter} REST url 模式，DS 8.x）：请求体
     * {@code {c:'convert', url, filetype, outputtype, title, key, async:false}}，响应
     * {@code {fileUrl, endConvert}}；下载 fileUrl 得 PDF 字节。转换 key 由 sourceUrl
     * 派生（同 URL 命中 DS 转换缓存 → 幂等）。任一步失败返回 null（降级，不抛出）。
     * 注：旧 {@code /converter/ConvertService.ashx} multipart 形态在本部署 nginx 无路由（404）。
     */
    private byte[] convertDocxToPdf(String sourceUrl) {
        try {
            String endpoint = stripTrailingSlash(convertBaseUrl) + "/converter";
            JSONObject body = new JSONObject();
            body.set("c", "convert");
            body.set("url", sourceUrl);
            body.set("filetype", "docx");
            body.set("outputtype", "pdf");
            body.set("title", "document.docx");
            body.set("key", "pa-" + sha256Hex(sourceUrl).substring(0, 24));
            body.set("async", false);
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response = httpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 400) {
                log.warn("[PageAnchor] conversion endpoint HTTP {}, degrade to empty", response.statusCode());
                return null;
            }
            JSONObject json = JSONUtil.parseObj(new String(response.body(), StandardCharsets.UTF_8));
            if (json.containsKey("error") && json.get("error") != null) {
                log.warn("[PageAnchor] conversion error code={}, degrade to empty", json.get("error"));
                return null;
            }
            String fileUrl = json.getStr("fileUrl", null);
            if (fileUrl == null || fileUrl.isBlank()) {
                log.warn("[PageAnchor] conversion response missing fileUrl, degrade to empty");
                return null;
            }
            HttpRequest download = HttpRequest.newBuilder(URI.create(fileUrl))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .GET()
                    .build();
            HttpResponse<byte[]> pdf = httpClient().send(download, HttpResponse.BodyHandlers.ofByteArray());
            if (pdf.statusCode() >= 400) {
                log.warn("[PageAnchor] converted PDF download HTTP {}, degrade to empty", pdf.statusCode());
                return null;
            }
            return pdf.body();
        } catch (Exception e) {
            // 连接拒绝 / 超时 / 非法 URL 等一律降级
            log.warn("[PageAnchor] conversion request failed, degrade to empty: {}", e.getMessage());
            return null;
        }
    }

    /** sourceUrl 的 SHA-256（转换缓存 key 派生：同 URL 幂等命中 DS 转换缓存） */
    private static String sha256Hex(String input) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode()); // SHA-256 必在，防御分支
        }
    }

    private HttpClient httpClient() {
        HttpClient client = httpClient;
        if (client == null) {
            synchronized (this) {
                if (httpClient == null) {
                    httpClient = HttpClient.newBuilder()
                            // ⚠ 锁 HTTP/1.1：默认 HTTP/2 会随明文请求发送 h2c 升级头（Upgrade: h2c），
                            // 本部署 DS nginx→converter 链路对该形态直接回 502（2026-11-25 诊断实证：
                            // 同一请求 HTTP/2 升级 = 502，强制 HTTP/1.1 = 200 出 fileUrl）
                            .version(HttpClient.Version.HTTP_1_1)
                            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build();
                }
                client = httpClient;
            }
        }
        return client;
    }

    private static String stripTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    // ========== 逐页文本提取（PDFBox） ==========

    /** 转换产物 PDF 逐页文本（1-based 顺序；空页为空串占位，保持页下标对齐） */
    private List<String> extractPageTexts(byte[] pdfBytes) {
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<String> pages = new java.util.ArrayList<>(doc.getNumberOfPages());
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                pages.add(stripper.getText(doc));
            }
            return pages;
        } catch (Exception e) {
            log.warn("[PageAnchor] PDF page text extraction failed, degrade to empty: {}", e.getMessage());
            return List.of();
        }
    }

    // ========== 归一化保守映射 ==========

    /** chunkIndex → 页锚；空文本条目直接缺项（契约 Pre） */
    private Map<Integer, PageAnchor> mapChunksToPages(List<String> chunkContents, List<String> pageTexts) {
        List<String> normPages = pageTexts.stream().map(PageAnchorEnricherImpl::normalize).toList();
        Map<Integer, PageAnchor> result = new HashMap<>();
        for (int i = 0; i < chunkContents.size(); i++) {
            String raw = chunkContents.get(i);
            if (raw == null || raw.isBlank()) {
                continue; // 无锚定文本无从映射 → 缺项
            }
            String body = normalizeBody(raw);
            if (body.isEmpty()) {
                continue;
            }
            Integer page = matchPage(body, normPages);
            if (page != null) {
                result.put(i, new PageAnchor(page, String.valueOf(page)));
            }
        }
        return result;
    }

    /**
     * 保守页匹配（窗口计票，2026-11-27 修订）：把分片正文（已剔除行首标题路径上下文、
     * 归一化去空白）以 {@value #VOTE_WINDOW_CHARS} 字窗口、{@value #VOTE_WINDOW_STRIDE} 字步长滑动取票；
     * 每票记入「唯一包含该窗口」的页，多页同时包含（重复套话、表头）的窗口不计票。
     * 半窗重叠使窗口起点与段落、表格行边界无关——跨页分片由主导页胜出
     * （既有裁决，S4 管线装配测试锁定）；pageRange 单页同值。
     * 总票数不足下限、或最高票并列多页（文本重复歧义）→ 缺项，绝不映射到错误页。
     *
     * <p>修订动因（真实文档审计）：旧实现取整块均分窗口，而分片开头带分片器复制的标题路径、
     * 正文横跨多段，整块文本在转换 PDF 里并不连续（44 个分片仅 3 个命中）；且 PDF 抽取在
     * 换行处插入空格（「围 绕」），分片文本在标点后带自己的空格（「。 如」），保留空格的
     * 包含判定对任何跨换行文本必然失配。
     *
     * @return 1-based 页码；无把握时 null
     */
    private Integer matchPage(String normBody, List<String> normPages) {
        List<String> windows = voteWindows(normBody);
        int[] votes = new int[normPages.size()];
        for (String w : windows) {
            int hitPage = -1;
            int hits = 0;
            for (int p = 0; p < normPages.size(); p++) {
                String page = normPages.get(p);
                if (!page.isEmpty() && page.contains(w)) {
                    hits++;
                    hitPage = p;
                }
            }
            if (hits == 1) {
                votes[hitPage] += w.length();
            }
        }
        int bestScore = 0;
        int bestPage = 0;
        int tiesAtBest = 0;
        for (int p = 0; p < votes.length; p++) {
            if (votes[p] > bestScore) {
                bestScore = votes[p];
                bestPage = p + 1;
                tiesAtBest = 1;
            } else if (votes[p] == bestScore && votes[p] > 0) {
                tiesAtBest++;
            }
        }
        if (bestScore < MIN_MATCH_CHARS || tiesAtBest != 1) {
            return null;
        }
        return bestPage;
    }

    /**
     * 分片正文的归一化文本：行首 Markdown 标题块（分片器复制进同节每个分片的「标题路径」
     * 上下文）不计入——计票会把整节分片拉到标题所在页；其后各行归一化后直接拼接。
     */
    private static String normalizeBody(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        boolean leading = true;
        for (String line : raw.split("\n", -1)) {
            String t = line.trim();
            if (leading) {
                if (t.isEmpty()) {
                    continue;
                }
                if (t.charAt(0) == '#') {
                    continue;
                }
                leading = false;
            }
            sb.append(normalize(line));
        }
        return sb.toString();
    }

    /** 计票窗口：正文不超过一窗时整段为唯一窗口；否则按步长滑动，并补一个对齐文本末端的收尾窗 */
    private static List<String> voteWindows(String body) {
        int len = body.length();
        List<String> out = new java.util.ArrayList<>();
        if (len < MIN_MATCH_CHARS) {
            return out;
        }
        if (len <= VOTE_WINDOW_CHARS) {
            out.add(body);
            return out;
        }
        for (int start = 0; start + VOTE_WINDOW_CHARS <= len; start += VOTE_WINDOW_STRIDE) {
            out.add(body.substring(start, start + VOTE_WINDOW_CHARS));
        }
        if ((len - VOTE_WINDOW_CHARS) % VOTE_WINDOW_STRIDE != 0) {
            out.add(body.substring(len - VOTE_WINDOW_CHARS));
        }
        return out;
    }

    // ========== 归一化 ==========

    /** Markdown 表格结构符号（管道 / 制表符框线），逐字符替换为空格 */
    private static final String TABLE_SYMBOLS = "|│┃║┊╎┆┇┊┼┬┴├┤┌┐└┘╭╮╯╰═─━﹘﹣−–—";

    /**
     * 文本归一化（映射两侧同构）：
     * ① 去 Markdown 修饰：标题井号、强调星号/下划线/反引号、图片占位 [IMAGE:…]、【…】上下文标记、
     *    表格分隔行（| --- | :--: 形态整行丢弃）、表格管道与框线字符；
     * ② 全角 ASCII 与常用标点转半角；③ 剔除全部空白。
     * </ol>
     * 空白必须剔除：转换 PDF 的抽取文本在换行处带插入空格（「围 绕」），分片文本则在标点后
     * 带序列化空格（「。 如」）——两侧空格噪声不同，保留空格的包含判定对跨换行文本必然失配。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (String line : raw.split("\n", -1)) {
            String t = line.trim();
            // 表格分隔行（仅由 | : - + 空格与框线构成）整行丢弃
            if (!t.isEmpty() && t.replaceAll("[|│┃:：\\-—–+\\s]", "").isEmpty()) {
                continue;
            }
            for (char c : t.toCharArray()) {
                switch (c) {
                    case '#', '*', '`', '_', '>' -> { /* Markdown 修饰符 */ }
                    case '[' -> sb.append(' ');
                    case ']' -> sb.append(' ');
                    default -> {
                        if (TABLE_SYMBOLS.indexOf(c) >= 0) {
                            sb.append(' ');
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append(' ');
        }
        String s = sb.toString();
        // 图片占位 [IMAGE:key] 与 OOXML 图注标记：占位符本体已拆成空格，这里清掉残余 key 无从保留——
        // 两侧同构应用，不损害包含判定
        s = s.replaceAll("\\s*IMAGE\\s*:\\s*[^\\s]+", " ");
        // 【…】上下文标记（图片分片注入的「【第 N 页】/【图片】」头）：两侧同构剥离
        s = s.replaceAll("【[^】]*】", " ");
        // 全角 → 半角（ASCII 字母/数字/标点区间 + 常用中文标点）
        s = toHalfWidth(s);
        // 剔除全部空白（见方法注释；上方 IMAGE/【】正则依赖词边界，须在空白折叠之后进行）
        s = s.replaceAll("\\s+", "");
        return s;
    }

    /** 全角字符转半角：FF01-FF5E 映射 ASCII 20-7E，全角空格转半角空格；中英文标点归一 */
    private static String toHalfWidth(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c == '　') {
                out.append(' ');
            } else if (c >= '\uFF01' && c <= '\uFF5E') {
                out.append((char) (c - 0xFEE0));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}

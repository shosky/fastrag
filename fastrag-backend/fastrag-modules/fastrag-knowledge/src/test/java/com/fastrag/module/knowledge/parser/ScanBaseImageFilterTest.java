package com.fastrag.module.knowledge.parser;

import com.fastrag.infra.minio.MinioService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S1 底图跳过主链（tdd/scan-chunking.md §2 S1；REQ-SC-A01/A02/A03）。
 *
 * <p>被测缝：MediaExtractor.extractPdfImages 过滤链追加的「渲染覆盖率 ≥85% 页面面积 → 扫描底图跳过」
 * 规则（解析器内部缝，测试直入公共方法）。PDFBox 真实例生成测试 PDF（噪声纹理 LosslessFactory 嵌入、
 * 内容流 drawImage 构造渲染盒），mock 仅 MinIO（上传捕获）。</p>
 *
 * <p>断言面：覆盖率三档阈值（84/85/86）、「OCR 识别 PDF」混合层、渲染盒缺失像素面积回退、
 * 判定异常放行不阻断、真实内容图与既有五规则（尺寸/面积/页眉脚位置/视觉丰富度/频次去重）回归不破。</p>
 */
class ScanBaseImageFilterTest {

    /** 记录上传 key 的 Fake MinioService（覆写 upload 计数，不落盘；PdfImageExtractionTest 同款） */
    static class CountingMinioService extends MinioService {
        final List<String> uploadedKeys = new java.util.ArrayList<>();

        @Override
        public String upload(String objectKey, InputStream stream, String contentType) {
            uploadedKeys.add(objectKey);
            return objectKey;
        }
    }

    /** 生成内容丰富（渐变 + 图形）的噪声纹理 PNG：过既有尺寸/面积/视觉丰富度过滤，未被本链改动 */
    private byte[] buildNoisePng(int width, int height, int seed) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random rand = new Random(seed);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                img.setRGB(x, y, rand.nextInt(0xFFFFFF));
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    /** 生成纯色 PNG（视觉丰富度规则过滤样本） */
    private byte[] buildSolidPng(int width, int height) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    /** A4 页面几何（pt） */
    private static final float PAGE_W = PDRectangle.A4.getWidth();
    private static final float PAGE_H = PDRectangle.A4.getHeight();

    /** 单页 PDF：在 (x, y) 处绘制 w×h 的图像（内容流绘制 → collectImageBoxes 产生渲染盒） */
    private byte[] singlePagePdf(byte[] png, float x, float y, float w, float h, String... textLines) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDImageXObject xobj = PDImageXObject.createFromByteArray(doc, png, "img");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(xobj, x, y, w, h);
                if (textLines.length > 0) {
                    drawTextLines(cs, textLines);
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            return bos.toByteArray();
        }
    }

    /** 文字层绘制辅助（Helvetica 11pt，自上而下排布） */
    private static void drawTextLines(PDPageContentStream cs, String... lines) throws Exception {
        PDType1Font font = new PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
        float y = PAGE_H - 50;
        for (String line : lines) {
            cs.beginText();
            cs.setFont(font, 11);
            cs.newLineAtOffset(60, y);
            cs.showText(line);
            cs.endText();
            y -= 24;
        }
    }

    private PDDocument load(byte[] pdf) throws Exception {
        return org.apache.pdfbox.Loader.loadPDF(pdf);
    }

    // ========== [底图] 整页图像覆盖率 100% 时 [排除提取]（REQ-SC-A01 双重入库修复面） ==========

    @Test
    void 底图_整页图像覆盖率100时_排除提取() throws Exception {
        // 噪声纹理图像绘制盒 = 整页（过既有小图/面积/页眉脚带/色彩过滤），纯扫描件底版
        byte[] png = buildNoisePng(600, 850, 1);
        byte[] pdf = singlePagePdf(png, 0, 0, PAGE_W, PAGE_H);
        try (PDDocument doc = load(pdf)) {
            CountingMinioService minio = new CountingMinioService();
            List<MediaExtractor.PdfImage> images =
                    new MediaExtractor().extractPdfImages(doc, "kb1", "f1", minio);
            assertTrue(images.isEmpty(), "整页底图（覆盖率 100%）应被排除提取");
            assertTrue(minio.uploadedKeys.isEmpty(), "底图不应上传 MinIO（页 OCR 文本分片 + 底图图片分片双重入库修复面）");
        }
    }

    // ========== [底图] 覆盖率三档样本时 [按 ≥85% 阈值一致判定]（REQ-SC-A01） ==========

    @Test
    void 底图_覆盖率三档样本时_按85阈值一致判定() throws Exception {
        // 三个单页样本：绘制盒覆盖 84.0% / 85.0%（+ε 防浮点）/ 86.0% 页面面积，居中放置避开页眉脚带
        byte[] png84 = buildNoisePng(600, 710, 2);
        byte[] png85 = buildNoisePng(600, 716, 3);
        byte[] png86 = buildNoisePng(600, 725, 4);
        float h84 = PAGE_H * 0.84f;
        float h85 = PAGE_H * 0.85f;
        float h86 = PAGE_H * 0.86f;
        byte[] pdf84 = singlePagePdf(png84, 0, (PAGE_H - h84) / 2, PAGE_W, h84);
        byte[] pdf85 = singlePagePdf(png85, 0, (PAGE_H - h85) / 2, PAGE_W, h85);
        byte[] pdf86 = singlePagePdf(png86, 0, (PAGE_H - h86) / 2, PAGE_W, h86);

        try (PDDocument doc84 = load(pdf84); PDDocument doc85 = load(pdf85); PDDocument doc86 = load(pdf86)) {
            CountingMinioService minio84 = new CountingMinioService();
            List<MediaExtractor.PdfImage> images84 =
                    new MediaExtractor().extractPdfImages(doc84, "kb1", "f1", minio84);
            assertEquals(1, images84.size(), "84% 真实内容图应保留提取");
            assertEquals("kb1/f1/images/page_1_img_0.png", minio84.uploadedKeys.get(0), "84% 上传 key=page_1_img_0.png");

            CountingMinioService minio85 = new CountingMinioService();
            List<MediaExtractor.PdfImage> images85 =
                    new MediaExtractor().extractPdfImages(doc85, "kb1", "f1", minio85);
            assertTrue(images85.isEmpty(), "85%（阈值边界）应为底图排除");

            CountingMinioService minio86 = new CountingMinioService();
            List<MediaExtractor.PdfImage> images86 =
                    new MediaExtractor().extractPdfImages(doc86, "kb1", "f1", minio86);
            assertTrue(images86.isEmpty(), "86% 应为底图排除");
            assertTrue(minio86.uploadedKeys.isEmpty(), "85%/86% 零提取零上传");
        }
    }

    // ========== [底图] 「OCR 识别 PDF」混合层时 [图像层不重复入库]（REQ-SC-A01 判定与 OCR 兜底正交） ==========

    @Test
    void 底图_OCR识别PDF混合层时_图像层不重复入库() throws Exception {
        // 双页真 PDF：页 1 文字层 ≥50 字符 + 整页图像（混合层），页 2 纯图像无文字层（纯扫描）
        byte[] png = buildNoisePng(600, 850, 5);
        try (PDDocument doc = new PDDocument()) {
            PDPage page1 = new PDPage(PDRectangle.A4);
            doc.addPage(page1);
            PDImageXObject xobj1 = PDImageXObject.createFromByteArray(doc, png, "img");
            String sentence = "The scanned layer carries the printed body text of the page. ";
            try (PDPageContentStream cs = new PDPageContentStream(doc, page1)) {
                cs.drawImage(xobj1, 0, 0, PAGE_W, PAGE_H);
                drawTextLines(cs, sentence + sentence);
            }
            PDPage page2 = new PDPage(PDRectangle.A4);
            doc.addPage(page2);
            PDImageXObject xobj2 = PDImageXObject.createFromByteArray(doc, png, "img");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page2)) {
                cs.drawImage(xobj2, 0, 0, PAGE_W, PAGE_H);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            byte[] pdf = bos.toByteArray();

            try (PDDocument loaded = load(pdf)) {
                CountingMinioService minio = new CountingMinioService();
                List<MediaExtractor.PdfImage> images =
                        new MediaExtractor().extractPdfImages(loaded, "kb1", "f1", minio);
                assertTrue(images.isEmpty(), "两页均零提取——覆盖率判定只依赖图像面积/页面面积，不依赖该页 OCR 兜底状态");
                assertTrue(minio.uploadedKeys.isEmpty());
            }
        }
    }

    // ========== [底图] 渲染盒缺失时 [按像素面积比回退判定]（REQ-SC-A01 design Logic 补充） ==========

    @Test
    void 底图_渲染盒缺失时_按像素面积比回退判定() throws Exception {
        // 页面资源含大图（像素面积 ≥85% 页面）但内容流未绘制（collectImageBoxes 无渲染盒）
        // → design Logic：boxes 缺失回退 (w×h)/pageArea 判定为底图，排除提取
        byte[] png = buildNoisePng(700, 650, 6); // 像素面积 455,000 ≥ 0.85 × 页面面积 ~501,222
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            PDImageXObject xobj = PDImageXObject.createFromByteArray(doc, png, "img");
            org.apache.pdfbox.pdmodel.PDResources res = new org.apache.pdfbox.pdmodel.PDResources();
            res.add(xobj);
            page.setResources(res);
            doc.addPage(page);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            byte[] pdf = bos.toByteArray();

            try (PDDocument loaded = load(pdf)) {
                CountingMinioService minio = new CountingMinioService();
                List<MediaExtractor.PdfImage> images =
                        new MediaExtractor().extractPdfImages(loaded, "kb1", "f1", minio);
                assertTrue(images.isEmpty(), "渲染盒缺失时按像素面积比判定为底图，排除提取");
                assertTrue(minio.uploadedKeys.isEmpty());
            }
        }
    }

    // ========== [底图] 判定异常时 [放行既有流程且解析不中断]（REQ-SC-A02） ==========

    @Test
    void 底图_判定异常时_放行既有流程且解析不中断() throws Exception {
        byte[] png = buildNoisePng(250, 150, 7); // 正文位置真实内容图，本可过既有过滤链
        byte[] pdf = singlePagePdf(png, 50, 300, 250, 150);

        // 注入一：包内可见判定方法直注抛错参数（内部 catch 路径：判定失败放行返回 false）
        MapOfThrowingGet evilMap = new MapOfThrowingGet();
        assertFalse(new MediaExtractor().isScanBaseImage("img", evilMap, 100, 100, 1000.0),
                "判定异常应放行（返回 false 不阻断）");

        // 注入二：子类覆写判定方法直抛（调用点 catch 路径：图不被丢弃、方法不抛出）
        MediaExtractor throwingExtractor = new MediaExtractor() {
            @Override
            boolean isScanBaseImage(String name, java.util.Map<String, List<float[]>> boxesByName,
                                    int w, int h, double pageArea) {
                throw new RuntimeException("注入判定异常");
            }
        };
        try (PDDocument doc = load(pdf)) {
            CountingMinioService minio = new CountingMinioService();
            List<MediaExtractor.PdfImage> images =
                    throwingExtractor.extractPdfImages(doc, "kb1", "f1", minio);
            assertEquals(1, images.size(), "判定异常时该图进入既有提取流程不被丢弃");
            assertEquals(1, minio.uploadedKeys.size(), "warn 记账为唯一可观测面——底图跳过永不阻断摄入");
        }
    }

    /** get 即抛的 Map（判定异常注入参数） */
    private static class MapOfThrowingGet extends java.util.HashMap<String, List<float[]>> {
        @Override
        public List<float[]> get(Object key) {
            throw new RuntimeException("注入面积计算异常");
        }
    }

    // ========== [真实内容图] 覆盖率 <85% 时 [提取与归并口径不变]（REQ-SC-A03） ==========

    @Test
    void 真实内容图_覆盖率低于85时_提取与既有规则口径不变() throws Exception {
        // 50% 覆盖真实内容图 + 装饰小图（短边<100px）+ 页眉脚带图 + 纯色块图（既有规则各一）
        byte[] contentPng = buildNoisePng(600, 425, 8);
        byte[] decorativePng = buildNoisePng(50, 50, 9);
        byte[] headerPng = buildNoisePng(250, 150, 10);
        byte[] solidPng = buildSolidPng(250, 150);
        float contentH = PAGE_H * 0.5f;

        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDImageXObject xContent = PDImageXObject.createFromByteArray(doc, contentPng, "content");
            PDImageXObject xDecorative = PDImageXObject.createFromByteArray(doc, decorativePng, "deco");
            PDImageXObject xHeader = PDImageXObject.createFromByteArray(doc, headerPng, "header");
            PDImageXObject xSolid = PDImageXObject.createFromByteArray(doc, solidPng, "solid");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(xContent, 0, (PAGE_H - contentH) / 2, PAGE_W, contentH); // 覆盖率 50%，居中
                cs.drawImage(xDecorative, 10, 400, 50, 50);                            // 短边 <100px
                cs.drawImage(xHeader, 50, PAGE_H - 150, 250, 150);                     // 中心位于顶部 10% 带
                cs.drawImage(xSolid, 50, 100, 250, 150);                               // 纯色块
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            byte[] pdf = bos.toByteArray();

            try (PDDocument loaded = load(pdf)) {
                CountingMinioService minio = new CountingMinioService();
                List<MediaExtractor.PdfImage> images =
                        new MediaExtractor().extractPdfImages(loaded, "kb1", "f1", minio);
                assertEquals(1, images.size(), "仅真实内容图上传——底图规则只追加不改既有规则");
                assertEquals("kb1/f1/images/page_1_img_0.png", minio.uploadedKeys.get(0), "key=page_N_img_M.png 口径不变");
            }
        }
    }

    // ========== [真实内容图] 同图重复出现时 [ImageDedup 频次去重不变]（REQ-SC-A03） ==========

    @Test
    void 真实内容图_同图重复出现时_频次去重不变() throws Exception {
        // 同一内容图 3 页重复（模板图）+ 真实内容图一枚 → 重复组整组过滤、真实内容图保留
        byte[] templatePng = buildNoisePng(250, 150, 11);
        byte[] uniquePng = buildNoisePng(250, 150, 12);
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < 3; i++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                PDImageXObject xobj = PDImageXObject.createFromByteArray(doc, templatePng, "tpl");
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.drawImage(xobj, 50, 300, 250, 150);
                }
            }
            PDPage page4 = new PDPage(PDRectangle.A4);
            doc.addPage(page4);
            PDImageXObject xUnique = PDImageXObject.createFromByteArray(doc, uniquePng, "uniq");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page4)) {
                cs.drawImage(xUnique, 50, 300, 250, 150);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.save(bos);
            byte[] pdf = bos.toByteArray();

            try (PDDocument loaded = load(pdf)) {
                CountingMinioService minio = new CountingMinioService();
                List<MediaExtractor.PdfImage> images =
                        new MediaExtractor().extractPdfImages(loaded, "kb1", "f1", minio);
                assertEquals(1, images.size(), "重复 3 次整组过滤（ImageDedup.REPEAT_THRESHOLD 既有口径）、真实内容图保留");
                assertEquals(1, minio.uploadedKeys.size());
                assertEquals("kb1/f1/images/page_4_img_0.png", minio.uploadedKeys.get(0));
            }
        }
    }
}

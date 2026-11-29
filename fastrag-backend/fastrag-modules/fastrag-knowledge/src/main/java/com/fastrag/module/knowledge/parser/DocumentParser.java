package com.fastrag.module.knowledge.parser;

import com.fastrag.module.knowledge.entity.KbParseStrategy;

import java.io.InputStream;
import java.util.function.BooleanSupplier;

/**
 * 文档解析器接口。
 *
 * <p>定义所有文档解析的统一入口，将上传的文件字节流解析为结构化的 {@link ParseResult}。
 * 解析结果包含文本内容、段落、图片、音频视频分段等信息，供后续分块和向量化使用。
 * 由 {@code DocumentParserImpl} 实现，支持按文件扩展名路由到不同解析策略。</p>
 *
 * <p>{@link #parse(InputStream, String, String)} 使用策略/系统默认配置；
 * {@link #parse(InputStream, String, String, ParseOptions)} 支持上传向导传入的一次性
 * 处理选项（OCR/ASR 引擎、语言、编码、视频策略、关键帧间隔、时间范围裁剪）。</p>
 */
public interface DocumentParser {
    ParseResult parse(InputStream fileStream, String extension, String strategyId);

    ParseResult parse(InputStream fileStream, String extension, String strategyId, ParseOptions options);

    /**
     * 按显式策略对象解析（预览场景：临时构造的策略对象，未落库，含自定义解析方式与 advanced 配置）。
     */
    ParseResult parse(InputStream fileStream, String extension, KbParseStrategy strategy, ParseOptions options);

    /**
     * 带中止信号的解析（ingest-resilience 僵尸止损 REQ-IR-C01，接口兼容增补而非新缝）。
     *
     * <p>{@code abortSignal} 在解析重成本页循环（parsePdf 扫描页逐页 OCR）内单页粒度调用——
     * 每页一次 PK 查询成本上界；命中抛 {@link ParseAbortedException} 中止后续页处理
     * （生产实证软删后 ~19 页 OCR 白烧 → ≤1 页止损）。{@code null} = 现状行为（不检查）。</p>
     *
     * <p>default 委托既有 4 参 overload（忽略中止信号）——既有实现与调用方零波及；
     * {@code DocumentParserImpl} 覆盖本方法以真正贯穿页循环。</p>
     */
    default ParseResult parse(InputStream fileStream, String extension, String strategyId,
                              ParseOptions options, BooleanSupplier abortSignal) {
        return parse(fileStream, extension, strategyId, options);
    }
}

package com.fastrag.module.knowledge.parser;

/**
 * 单页锚（IF-012）。跨页分片取主导页（窗口计票胜出页——S4 管线装配测试锁定的既有裁决）。
 * 落库写既有 kb_chunk.page_number / page_range（零 DDL，source-preview REQ-B07）。
 *
 * @param pageNumber 所属页码（1-based；docx 为转换借页分页，pptx 为幻灯片序号）
 * @param pageRange  页码范围字符串；单页时与 pageNumber 同值
 */
public record PageAnchor(Integer pageNumber, String pageRange) {
}

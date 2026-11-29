package com.fastrag.module.knowledge.parser;

/**
 * 解析中止信号（ingest-resilience 僵尸止损 REQ-IR-C01）：文件软删发生在解析中途时，
 * 页循环 abort 谓词（{@link DocumentParser#parse(InputStream, String, String, ParseOptions,
 * BooleanSupplier)} 第 5 参）命中即抛出，实现单页粒度止损。
 *
 * <p>轻量运行时异常——异常即控制流，与既有 retry 语义同族，非线上错误码。软删竞态属预期
 * 场景，止损收尾不是失败（REQ-IR-C03）：消费端以「已删除-跳过」终态收尾，不置 failed。</p>
 *
 * <p>捕获次序注意：消费端 catch(ParseAbortedException) 必须先于重试环 catch(Exception)
 * 匹配，否则被误重试置 failed；解析器 dispatch 的通用 catch(Exception)（失败包装）对
 * 本异常直通重抛、不包装。</p>
 */
public class ParseAbortedException extends RuntimeException {

    public ParseAbortedException(String message) {
        super(message);
    }
}

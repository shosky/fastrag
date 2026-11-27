package com.fastrag.module.knowledge.parser;

import java.util.List;
import java.util.Map;

/**
 * 分片页码富化（IF-012，来源预览链）：把「原文 URL + 分片文本」映射为「分片 → 页锚」。
 *
 * <p>管线只见「DS 可回访的原文 URL + 分片文本进，分片→页码映射出」——OnlyOffice Document Server
 * 转换调用（{@code POST /converter} REST url 模式）、逐页文本提取、内容→页模糊映射、超时降级
 * 全部隐藏在本接口之后（kb-core REQ-B02/B03）。纯函数：不就地改分片，映射结果的落库应用归
 * 既有分片消费流程（IngestionConsumer）。</p>
 *
 * <p>转换配置钉在 application.yml {@code onlyoffice.convert.*}；仅
 * {@code onlyoffice.enabled=true} 且 {@code onlyoffice.convert.enabled=true} 时发起转换调用，
 * 任一关闭即直接返回空映射（零网络调用）。</p>
 */
public interface PageAnchorEnricher {

    /**
     * 计算分片文本→页码映射（docx 转换借页，1-based 页码）。
     * 恒不抛出：任何失败（转换失败/超时/不可达/无映射）按降级语义返回空映射/缺项，
     * 摄入主流程无感。幂等：同一输入重复调用产出相同映射（转换 key 由 sourceUrl 派生）。
     *
     * @param sourceUrl      Document Server 容器可回访的原文件 URL（raw 免登录面，
     *                       调用方经 OnlyOfficeService.buildRawFileUrl 组装）
     * @param chunkContents  分片文本列表（下标即 chunkIndex，升序）
     * @return chunkIndex → 页锚；无页码映射的条目缺项（调用方落库时留空）
     */
    Map<Integer, PageAnchor> computePageAnchors(String sourceUrl, List<String> chunkContents);
}

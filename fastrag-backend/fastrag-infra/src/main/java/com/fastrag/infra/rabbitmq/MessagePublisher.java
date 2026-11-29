package com.fastrag.infra.rabbitmq;

import com.fastrag.common.handler.GraphBuildHandler;
import com.fastrag.common.handler.IngestionHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/**
 * 消息发布服务，封装基于 RabbitMQ 的异步消息发布能力，并提供同步降级机制。
 *
 * <p>核心职责：将文档处理（Ingestion）和图谱构建（GraphBuild）任务以消息形式异步发布到 RabbitMQ，
 * 由消费者异步执行，从而实现上传与处理的解耦。
 *
 * <p>依赖的外部系统：
 * <ul>
 *   <li>RabbitMQ 消息队列：通过 Spring AMQP 的 {@link RabbitTemplate} 发布消息，
 *       Exchange 和 Queue 定义见 {@link RabbitMQConfig}</li>
 * </ul>
 *
 * <p>关键实现逻辑：
 * <ul>
 *   <li>发送前主动检测 RabbitMQ 连接状态（通过 ConnectionFactory 创建临时连接验证），
 *       避免 RabbitTemplate 的 fire-and-forget 模式导致消息被缓冲后丢失而调用方无感知</li>
 *   <li>RabbitMQ 不可用时摄取兜底降级为后台异步执行（{@code ingestionFallbackExecutor} 卸载，
 *       REQ-IR-B01 受理语义/ADR-0015）：触发接口立即返回「已受理、后台处理」，不在 HTTP 请求
 *       线程内联执行完整摄取；GraphBuild 兜底保持同步内联（触发点在消费端后台线程，卸载无收益）</li>
 *   <li>兜底提交被执行器拒绝时回退调用线程内联执行，任务不丢（REQ-IR-B02 不变量）；
 *       异步执行内异常仅记账，处理失败终态由 Handler 既有错误路径落库（status=failed 可观测）</li>
 * </ul>
 *
 * <p>提供的核心能力：
 * <ul>
 *   <li>{@code publishIngestion} — 发布文档摄取消息到 {@code ingestion} routing key</li>
 *   <li>{@code publishGraphBuild} — 发布图谱构建消息到 {@code graph-build} routing key</li>
 * </ul>
 *
 * <p>与其他模块的交互：被文件上传和知识库处理服务调用，消息消费者在 fastrag-common 模块的
 * Handler 中实现（IngestionHandler、GraphBuildHandler）。
 */
@Service
public class MessagePublisher {

    private static final Logger log = LoggerFactory.getLogger(MessagePublisher.class);

    private final RabbitTemplate rabbitTemplate;
    private final ConnectionFactory connectionFactory;
    private final IngestionHandler ingestionHandler;
    private final GraphBuildHandler graphBuildHandler;
    private final ThreadPoolTaskExecutor ingestionFallbackExecutor;

    public MessagePublisher(RabbitTemplate rabbitTemplate,
                           ConnectionFactory connectionFactory,
                           IngestionHandler ingestionHandler,
                           GraphBuildHandler graphBuildHandler,
                           @Qualifier(RabbitMQConfig.INGESTION_FALLBACK_EXECUTOR_BEAN)
                           ThreadPoolTaskExecutor ingestionFallbackExecutor) {
        this.rabbitTemplate = rabbitTemplate;
        this.connectionFactory = connectionFactory;
        this.ingestionHandler = ingestionHandler;
        this.graphBuildHandler = graphBuildHandler;
        this.ingestionFallbackExecutor = ingestionFallbackExecutor;
    }

    /**
     * 检测 RabbitMQ 连接是否可用
     */
    private boolean isRabbitMqAvailable() {
        try {
            var conn = connectionFactory.createConnection();
            boolean ok = conn != null && conn.isOpen();
            if (conn != null) {
                try { conn.close(); } catch (Exception ignored) {}
            }
            return ok;
        } catch (Exception e) {
            log.warn("RabbitMQ connection check failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 发布文档摄取消息到 {@code ingestion} routing key；MQ 不可达或发布失败时卸载兜底
     * （REQ-IR-B01，ADR-0015-INGEST-ACCEPTED-SEMANTICS 受理语义）：兜底摄取提交
     * {@code ingestionFallbackExecutor} 后台异步执行，本方法立即返回（受理返回 ≠ 处理完成，
     * 进度经既有 processing-status 端点轮询跟进），不在 HTTP 请求线程内联执行完整摄取。
     *
     * <p>MQ 健康(常规)路径零变更（REQ-IR-A02）：检查通过走正常发布。兜底提交被执行器拒绝时
     * （executor shutdown 边界；饱和由 CallerRunsPolicy 内联回退覆盖）回退调用线程内联执行，
     * 任务不丢（REQ-IR-B02 不变量），提交侧恒不向调用方抛出。</p>
     */
    @SuppressWarnings("unchecked")
    public void publishIngestion(Object message) {
        if (!isRabbitMqAvailable()) {
            log.warn("RabbitMQ not available, offloading ingestion to fallback executor");
            offloadIngestion(message);
            return;
        }
        try {
            rabbitTemplate.convertAndSend(RabbitMQConfig.DIRECT_EXCHANGE, "ingestion", message);
            log.info("Ingestion message published to RabbitMQ");
        } catch (Exception e) {
            log.warn("RabbitMQ publish failed, offloading ingestion to fallback executor: {}", e.getMessage());
            offloadIngestion(message);
        }
    }

    /**
     * 兜底卸载（REQ-IR-B01/B02）：提交执行器异步执行；拒绝（executor shutdown 边界）回退内联。
     * 异步执行内异常仅 log.error——处理失败终态由 handler 既有错误路径落库（status=failed 可观测），
     * 提交侧不抛（受理承诺不因处理失败背叛，ADR-0015 裁决）。
     */
    @SuppressWarnings("unchecked")
    private void offloadIngestion(Object message) {
        try {
            ingestionFallbackExecutor.execute(() -> {
                try {
                    ingestionHandler.handleIngestion((Map<String, Object>) message);
                } catch (Exception ex) {
                    log.error("Fallback ingestion failed", ex);
                }
            });
        } catch (RejectedExecutionException e) {
            // 拒绝族统一回退内联（CallerRunsOrThrowOnShutdownPolicy：饱和回退发生在策略内不抛，
            // 抛出即 executor shutdown 边界；Spring TaskRejectedException 亦继承
            // RejectedExecutionException，同径捕获）——B02：任务不丢
            log.warn("Fallback executor rejected, running ingestion inline");
            try {
                ingestionHandler.handleIngestion((Map<String, Object>) message);
            } catch (Exception ex) {
                log.error("Inline fallback ingestion failed", ex);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public void publishGraphBuild(Object message) {
        String fileIdHint = (message instanceof Map) ? String.valueOf(((Map<?, ?>) message).get("fileId")) : "?";
        log.info("[GraphBuild-Publish] Publishing graph build for fileId={}, message={}", fileIdHint, message);

        if (!isRabbitMqAvailable()) {
            log.warn("[GraphBuild-Publish] RabbitMQ NOT available, falling back to SYNC graph build for fileId={}", fileIdHint);
            try {
                graphBuildHandler.handleGraphBuild((Map<String, Object>) message);
                log.info("[GraphBuild-Publish] Sync fallback graph build completed for fileId={}", fileIdHint);
                return;
            } catch (Exception ex) {
                log.error("[GraphBuild-Publish] Sync fallback graph build FAILED for fileId={}", fileIdHint, ex);
                return;
            }
        }

        try {
            rabbitTemplate.convertAndSend(RabbitMQConfig.DIRECT_EXCHANGE, "graph-build", message);
            log.info("[GraphBuild-Publish] Message published to RabbitMQ exchange={}, routingKey=graph-build, fileId={}",
                    RabbitMQConfig.DIRECT_EXCHANGE, fileIdHint);
        } catch (Exception e) {
            log.warn("[GraphBuild-Publish] RabbitMQ publish FAILED for fileId={}, falling back to sync: {}", fileIdHint, e.getMessage());
            try {
                graphBuildHandler.handleGraphBuild((Map<String, Object>) message);
            } catch (Exception ex) {
                log.error("[GraphBuild-Publish] Sync fallback graph build also FAILED for fileId={}", fileIdHint, ex);
            }
        }
    }

    /**
     * 发布问答对提炼消息到 qa-generation routing key。
     *
     * <p>与 {@link #publishIngestion}/{@link #publishGraphBuild} 不同：<b>无同步降级</b>——
     * 提炼不在上传关键路径上，MQ 不可用时直接抛出，由调用方（QaGenerationService.trigger）
     * 将任务行落 failed 并向调用者返回业务错误（design/qa-generation.md 缝 2 偏差声明）。
     */
    public void publishQaGeneration(Object message) {
        if (!isRabbitMqAvailable()) {
            throw new IllegalStateException("RabbitMQ 不可用");
        }
        try {
            rabbitTemplate.convertAndSend(RabbitMQConfig.DIRECT_EXCHANGE, "qa-generation", message);
            log.info("[QaGeneration-Publish] Message published, routingKey=qa-generation");
        } catch (Exception e) {
            throw new IllegalStateException("提炼消息发布失败: " + e.getMessage(), e);
        }
    }
}

package com.fastrag.infra.rabbitmq;

/**
 * RabbitMQ 消息队列配置类，定义 Exchange、Queue、Binding 及消息序列化方式。
 *
 * <p>配置的组件：
 * <ul>
 *   <li>TopicExchange（{@code fastrag.direct}）— 持久化、非自动删除的主题交换机</li>
 *   <li>Queue（{@code fastrag.ingestion.queue}）— 文档摄取任务队列，持久化</li>
 *   <li>Queue（{@code fastrag.graph-build.queue}）— 图谱构建任务队列，持久化</li>
 *   <li>Binding — 将队列绑定到交换机，routing key 分别为 {@code ingestion} 和 {@code graph-build}</li>
 *   <li>MessageConverter（Jackson2JsonMessageConverter）— 使用 Jackson 将消息对象序列化为 JSON</li>
 *   <li>RabbitTemplate — 配置了 JSON 消息转换器的 RabbitMQ 操作模板</li>
 * </ul>
 *
 * <p>生效方式：通过 {@code @Configuration} 注解被 Spring 自动扫描加载，RabbitMQ 连接参数
 * 来自 {@code application.yml} 中的 {@code spring.rabbitmq.*} 前缀配置。
 *
 * <p>与其他模块的交互：配置的 RabbitTemplate Bean 被 {@link MessagePublisher} 注入使用；
 * 队列消费者在 fastrag-common 模块中通过 {@code @RabbitListener} 注解绑定消费。
 */

import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class RabbitMQConfig {

    public static final String INGESTION_QUEUE = "fastrag.ingestion.queue";
    public static final String GRAPH_BUILD_QUEUE = "fastrag.graph-build.queue";
    public static final String QA_GENERATION_QUEUE = "fastrag.qa-generation.queue";
    public static final String DIRECT_EXCHANGE = "fastrag.direct";

    /** 摄取兜底执行器 bean 名（显式限定——生产多 TaskExecutor 并存，注入侧必须 @Qualifier 防歧义） */
    public static final String INGESTION_FALLBACK_EXECUTOR_BEAN = "ingestionFallbackExecutor";

    @Bean
    public TopicExchange fastragExchange() {
        return new TopicExchange(DIRECT_EXCHANGE, true, false);
    }

    @Bean
    public Queue ingestionQueue() {
        return new Queue(INGESTION_QUEUE, true);
    }

    @Bean
    public Queue graphBuildQueue() {
        return new Queue(GRAPH_BUILD_QUEUE, true);
    }

    @Bean
    public Queue qaGenerationQueue() {
        return new Queue(QA_GENERATION_QUEUE, true);
    }

    @Bean
    public Binding ingestionBinding(Queue ingestionQueue, TopicExchange exchange) {
        return BindingBuilder.bind(ingestionQueue).to(exchange).with("ingestion");
    }

    @Bean
    public Binding graphBuildBinding(Queue graphBuildQueue, TopicExchange exchange) {
        return BindingBuilder.bind(graphBuildQueue).to(exchange).with("graph-build");
    }

    @Bean
    public Binding qaGenerationBinding(Queue qaGenerationQueue, TopicExchange exchange) {
        return BindingBuilder.bind(qaGenerationQueue).to(exchange).with("qa-generation");
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory, MessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        return template;
    }

    /**
     * 摄取兜底执行器（ingest-resilience REQ-IR-B01/B02，ADR-0015-INGEST-ACCEPTED-SEMANTICS）：
     * MQ 不可达时 {@link MessagePublisher#publishIngestion} 将兜底摄取提交此执行器异步执行，
     * 触发接口立即返回受理语义（受理返回 ≠ 处理完成，进度经既有 processing-status 端点轮询跟进）。
     *
     * <p>显式限定 bean 名：生产环境多 TaskExecutor 并存（fastrag-agent agentTaskExecutor +
     * Spring Boot 默认 applicationTaskExecutor/taskScheduler，AnnotationAsyncExecutionInterceptor
     * 歧义警告实证）——任何执行器注入必须 @Qualifier，不得依赖 @Async 默认解析。</p>
     *
     * <p>core=1/max=2/queue=8：MQ 不可达期监听容器停摆，此执行器是唯一摄取 worker（无消费侧竞争），
     * 容量对齐该现实；拒绝策略 {@link CallerRunsOrThrowOnShutdownPolicy}——饱和回退调用线程内联
     * 执行（B02 不丢任务降级面，受理侧恒不落错误终态，ADR-0015 裁决）。</p>
     */
    @Bean(name = INGESTION_FALLBACK_EXECUTOR_BEAN)
    public ThreadPoolTaskExecutor ingestionFallbackExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("ingest-fallback-");
        executor.setRejectedExecutionHandler(new CallerRunsOrThrowOnShutdownPolicy());
        return executor;
    }

    /**
     * CallerRunsPolicy 的 shutdown 修补版（REQ-IR-B02 不丢任务不变量）：饱和时与原生
     * CallerRunsPolicy 观测面完全一致——回退调用线程内联执行；executor shutdown 时 JDK 原生
     * CallerRunsPolicy 契约为「静默丢弃」（任务无声丢失，违反 B02），此处改抛
     * {@link RejectedExecutionException}，由提交侧（MessagePublisher.offloadIngestion 的
     * catch(RejectedExecutionException)）回退内联——两种拒绝同径收口、任务恒不丢。
     */
    static final class CallerRunsOrThrowOnShutdownPolicy extends ThreadPoolExecutor.CallerRunsPolicy {

        @Override
        public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
            if (e.isShutdown()) {
                throw new RejectedExecutionException("ingestionFallbackExecutor has been shutdown");
            }
            super.rejectedExecution(r, e);
        }
    }
}

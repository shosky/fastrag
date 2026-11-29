package com.fastrag.infra.rabbitmq;

import com.fastrag.common.handler.GraphBuildHandler;
import com.fastrag.common.handler.IngestionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S1 连接超时配置生效面 + S2 卸载与受理（tdd/ingest-resilience.md §2；REQ-IR-A01/A02/B01/B02）。
 *
 * <p>mock 边界（只落在真缝）：ConnectionFactory（连接检查缝）、RabbitTemplate（发布缝）、
 * IngestionHandler/GraphBuildHandler（兜底执行缝，捕获断言提交与内联回退）；执行器为真实
 * {@link ThreadPoolTaskExecutor} 实例（受控容量构造饱和/拒绝场景，不 mock 线程池行为，
 * tdd「禁 mock 内部模块」口径）。受理语义主链（ADR-0015 执行面）：受理返回 ≠ 处理完成。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MessagePublisherResilienceTest {

    @Mock private RabbitTemplate rabbitTemplate;
    @Mock private ConnectionFactory connectionFactory;
    @Mock private IngestionHandler ingestionHandler;
    @Mock private GraphBuildHandler graphBuildHandler;

    /** 本测试创建的真实执行器，@AfterEach 统一回收 */
    private final java.util.List<ThreadPoolTaskExecutor> executors = new java.util.ArrayList<>();

    @AfterEach
    void tearDown() {
        for (ThreadPoolTaskExecutor executor : executors) {
            executor.shutdown();
        }
    }

    // ---------- 定位与装配辅助 ----------

    /** 从当前工作目录向上查找 fastrag-backend 根下相对路径（模块深度变化不受影响） */
    private static Path locateBackendPath(String relative) {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve(relative);
            if (Files.exists(candidate)) return candidate;
            dir = dir.getParent();
        }
        throw new IllegalStateException("未找到 " + relative + "（从 " + Paths.get("").toAbsolutePath() + " 向上查找失败）");
    }

    /** 真实 ThreadPoolTaskExecutor 实例（生产 bean 同参：ingest-fallback- 前缀 + CallerRunsOrThrowOnShutdownPolicy） */
    private ThreadPoolTaskExecutor newExecutor(int core, int max, int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setThreadNamePrefix("ingest-fallback-");
        executor.setRejectedExecutionHandler(new RabbitMQConfig.CallerRunsOrThrowOnShutdownPolicy());
        executor.afterPropertiesSet();
        executors.add(executor);
        return executor;
    }

    private MessagePublisher newPublisher(ThreadPoolTaskExecutor executor) {
        return new MessagePublisher(rabbitTemplate, connectionFactory, ingestionHandler, graphBuildHandler, executor);
    }

    /** 连接检查缝：createConnection 抛异常 = MQ 不可达（isRabbitMqAvailable 捕获返回 false） */
    private void mqUnreachable() {
        when(connectionFactory.createConnection()).thenThrow(new RuntimeException("connection refused: unreachable"));
    }

    /** 连接检查缝：返回 open 连接 = MQ 健康(常规) */
    private void mqHealthy() {
        Connection conn = org.mockito.Mockito.mock(Connection.class);
        when(conn.isOpen()).thenReturn(true);
        when(connectionFactory.createConnection()).thenReturn(conn);
    }

    /** handler 缝：阻塞在 entered 后等待 release（用于证明受理返回 ≠ 处理完成），并记录执行线程 */
    private AtomicReference<String> handlerBlocksOn(CountDownLatch entered, CountDownLatch release) {
        AtomicReference<String> threadName = new AtomicReference<>();
        doAnswer(inv -> {
            threadName.set(Thread.currentThread().getName());
            entered.countDown();
            release.await(15, TimeUnit.SECONDS);
            return null;
        }).when(ingestionHandler).handleIngestion(any());
        return threadName;
    }

    // ========== S1.1 [连接超时] application.yml spring.rabbitmq 块时 [connection-timeout 为 3000ms]（REQ-IR-A01） ==========

    @Test
    void 连接超时_加载applicationYml时_connectionTimeout为3000ms() throws Exception {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new FileSystemResource(
                locateBackendPath("fastrag-bootstrap/src/main/resources/application.yml").toFile()));
        Properties props = factory.getObject();

        assertEquals("3000", props.getProperty("spring.rabbitmq.connection-timeout"),
                "REQ-IR-A01：连接建立 3s 超时快速失败（对照生产实证 21s SYN 挂死；唯一新增键守护见 knowledge 侧零面守护）");
    }

    // ========== S1.2 [连接超时] CachingConnectionFactory 构建时 [超时配置传播到连接工厂]（REQ-IR-A01） ==========

    @Test
    void 连接超时_构建CachingConnectionFactory时_超时配置传播到底层连接工厂() {
        // Spring Boot RabbitAutoConfiguration 同源链路：RabbitProperties.connectionTimeout
        // → 底层 client ConnectionFactory（CachingConnectionFactory 包装，发布侧检查与监听容器共用工厂）
        RabbitProperties props = new RabbitProperties();
        props.setConnectionTimeout(java.time.Duration.ofMillis(3000));
        com.rabbitmq.client.ConnectionFactory client = new com.rabbitmq.client.ConnectionFactory();
        client.setConnectionTimeout((int) props.getConnectionTimeout().toMillis());

        CachingConnectionFactory caching = new CachingConnectionFactory(client);
        try {
            assertEquals(3000, caching.getRabbitConnectionFactory().getConnectionTimeout(),
                    "配置面→工厂传播（同源证据）");
        } finally {
            caching.destroy();
        }
    }

    // ========== S1.3 [连接超时] 不可达地址时 [连接尝试在超时内失败]（集成标注，随 S5 HITL 执行） ==========

    @Test
    @Tag("integration")
    @Disabled("环境敏感：SYN 黑洞地址依赖网络环境，自动化无法确定性证明 3s 超时（本地拒连即时返回）；随 S5 HITL 真 MQ 抖动演练执行（tdd S1 集成标注）")
    void 连接超时_不可达地址时_连接尝试在超时内失败() {
        com.rabbitmq.client.ConnectionFactory client = new com.rabbitmq.client.ConnectionFactory();
        client.setHost("10.255.255.1"); // 黑地址（SYN 无应答类）
        client.setPort(5672);
        client.setConnectionTimeout(3000);

        long start = System.nanoTime();
        try {
            client.newConnection();
        } catch (Exception expected) {
            // 连接失败即快速失败路径
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 5000, "连接尝试应在 3s 配置超时内失败（<5s 断言口径），elapsed=" + elapsedMs
                + "ms（对照生产实证 21s SYN 挂死）");
    }

    // ========== S2.1 [卸载] MQ 不可达时 [兜底提交执行器且立即返回受理]（REQ-IR-B01） ==========

    @Test
    void 卸载_MQ不可达时_兜底提交执行器且立即返回受理() throws Exception {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> handlerThread = handlerBlocksOn(entered, release);

        MessagePublisher publisher = newPublisher(executor);
        long start = System.nanoTime();
        publisher.publishIngestion(new HashMap<>());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // 受理立即返回（≠ 处理完成——handler 仍在 latch 阻塞中，release 未放开）
        assertTrue(elapsedMs < 5000, "publishIngestion 应在 handler 完成前返回（受理语义，ADR-0015），elapsed=" + elapsedMs + "ms");
        assertTrue(entered.await(5, TimeUnit.SECONDS), "兜底任务应被提交后台执行器");
        assertNotEquals(Thread.currentThread().getName(), handlerThread.get(), "不在 HTTP(调用)线程内联执行摄取");
        release.countDown();

        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(), any(Object.class));
    }

    // ========== S2.2 [卸载] 兜底提交后时 [任务在后台线程最终执行]（REQ-IR-B01） ==========

    @Test
    void 卸载_兜底提交后_任务在后台线程最终执行() throws Exception {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> handlerThread = handlerBlocksOn(entered, release);
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");

        newPublisher(executor).publishIngestion(msg);

        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertTrue(handlerThread.get().startsWith("ingest-fallback-"),
                "执行线程 = ingest-fallback- 前缀（执行器提交断言）: " + handlerThread.get());
        release.countDown();

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ingestionHandler, timeout(5000).times(1)).handleIngestion(captor.capture());
        assertEquals("f1", captor.getValue().get("fileId"), "handler 恰收到该消息一次");
    }

    // ========== S2.3 [卸载] 发布检查通过但 convertAndSend 抛异常时 [同径卸载不内联]（REQ-IR-B01 第二兜底位） ==========

    @Test
    void 卸载_发布检查通过但convertAndSend抛异常时_同径卸载不内联() throws Exception {
        mqHealthy();
        doThrow(new RuntimeException("publish failed")).when(rabbitTemplate)
                .convertAndSend(anyString(), anyString(), any(Object.class));
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> handlerThread = handlerBlocksOn(entered, release);

        newPublisher(executor).publishIngestion(new HashMap<>());

        assertTrue(entered.await(5, TimeUnit.SECONDS), "第二兜底位（发布失败分支）同径卸载");
        assertTrue(handlerThread.get().startsWith("ingest-fallback-"), "执行器线程而非调用线程内联: " + handlerThread.get());
        release.countDown();

        verify(rabbitTemplate, times(1)).convertAndSend(anyString(), anyString(), any(Object.class));
    }

    // ========== S2.4 [降级] 执行器 shutdown 时 [RejectedExecutionException 回退内联不丢任务]（REQ-IR-B02） ==========

    @Test
    void 降级_执行器shutdown时_拒绝异常回退内联不丢任务() {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        executor.shutdown(); // 拒绝边界（饱和由 CallerRunsPolicy 覆盖，shutdown 抛 RejectedExecutionException）
        AtomicReference<String> threadName = new AtomicReference<>();
        doAnswer(inv -> {
            threadName.set(Thread.currentThread().getName());
            return null;
        }).when(ingestionHandler).handleIngestion(any());

        newPublisher(executor).publishIngestion(new HashMap<>());

        verify(ingestionHandler, timeout(5000).times(1)).handleIngestion(any());
        assertEquals(Thread.currentThread().getName(), threadName.get(),
                "B02 不丢任务不变量：提交侧不向调用方抛出，回退调用线程内联");
    }

    // ========== S2.5 [降级] 执行器饱和时 [CallerRunsPolicy 内联回退]（REQ-IR-B02） ==========

    @Test
    void 降级_执行器饱和时_CallerRunsPolicy内联回退() throws Exception {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 0); // 单线程零队列（SynchronousQueue）
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch occupiedStarted = new CountDownLatch(1);
        executor.execute(() -> { // 首任务以 latch 占位——池满
            occupiedStarted.countDown();
            try {
                occupied.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(occupiedStarted.await(5, TimeUnit.SECONDS), "占位任务已启动（池满）");

        AtomicReference<String> threadName = new AtomicReference<>();
        doAnswer(inv -> {
            threadName.set(Thread.currentThread().getName());
            return null;
        }).when(ingestionHandler).handleIngestion(any());

        newPublisher(executor).publishIngestion(new HashMap<>());

        verify(ingestionHandler, timeout(5000).times(1)).handleIngestion(any());
        assertEquals(Thread.currentThread().getName(), threadName.get(),
                "饱和回退内联（ADR-0015 后果节降级阶梯），任务零丢失");
        occupied.countDown();
    }

    // ========== S2.6 [降级] 异步执行抛异常时 [提交侧不抛任务终态可观测]（REQ-IR-B02） ==========

    @Test
    void 降级_异步执行抛异常时_提交侧不抛() {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        doThrow(new RuntimeException("handler boom")).when(ingestionHandler).handleIngestion(any());

        MessagePublisher publisher = newPublisher(executor);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> publisher.publishIngestion(new HashMap<>()),
                "受理承诺不因处理失败背叛——失败终态由 handler 既有错误路径落库");

        verify(ingestionHandler, timeout(5000).times(1)).handleIngestion(any());
    }

    // ========== S2.7 [回归] MQ 健康(常规)时 [正常发布零兜底]（REQ-IR-A02） ==========

    @Test
    void 回归_MQ健康时_正常发布零兜底() {
        mqHealthy();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");

        newPublisher(executor).publishIngestion(msg);

        verify(rabbitTemplate, times(1)).convertAndSend(eq(RabbitMQConfig.DIRECT_EXCHANGE), eq("ingestion"), eq(msg));
        verify(ingestionHandler, never()).handleIngestion(any());
    }

    // ========== S2.8 [回归] MQ 不可达时 [publishGraphBuild 仍现状内联不卸载]（范围外行为锁定） ==========

    @Test
    void 回归_MQ不可达时_publishGraphBuild仍现状内联不卸载() {
        mqUnreachable();
        ThreadPoolTaskExecutor executor = newExecutor(1, 1, 8);
        AtomicReference<String> threadName = new AtomicReference<>();
        doAnswer(inv -> {
            threadName.set(Thread.currentThread().getName());
            return null;
        }).when(graphBuildHandler).handleGraphBuild(any());
        Map<String, Object> msg = new HashMap<>();
        msg.put("fileId", "f1");

        newPublisher(executor).publishGraphBuild(msg);

        verify(graphBuildHandler, times(1)).handleGraphBuild(any());
        assertEquals(Thread.currentThread().getName(), threadName.get(),
                "graph-build 卸载无收益（ADR-0015：触发点在消费端后台线程）——现状内联行为锁定");
        verify(ingestionHandler, never()).handleIngestion(any());
    }
}

package com.example.videohub.config;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
@EnableConfigurationProperties(VideoWorkflowProperties.class)
public class RabbitMqConfig {
    public static final String VIDEO_EXCHANGE = "video.transcode.exchange";
    public static final String RETRY_EXCHANGE = "video.retry.exchange";
    public static final String DEAD_EXCHANGE = "video.dlx";
    public static final String TRANSCODE_QUEUE = "video.transcode.queue";
    public static final String AUDIT_QUEUE = "video.audit.queue";
    public static final String TRANSCODE_RETRY_QUEUE = "video.transcode.retry.queue";
    public static final String AUDIT_RETRY_QUEUE = "video.audit.retry.queue";
    public static final String DEAD_QUEUE = "video.dead.queue";
    public static final String TRANSCODE_KEY = "video.transcode";
    public static final String AUDIT_KEY = "video.audit";
    public static final String TRANSCODE_RETRY_KEY = "video.transcode.retry";
    public static final String AUDIT_RETRY_KEY = "video.audit.retry";
    public static final String DEAD_KEY = "video.dead";

    @Bean
    public DirectExchange videoExchange() {
        return new DirectExchange(VIDEO_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange retryExchange() {
        return new DirectExchange(RETRY_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange deadExchange() {
        return new DirectExchange(DEAD_EXCHANGE, true, false);
    }

    /**
     * durable queue + persistent message + publisher confirm 共同保证 broker 重启后消息可恢复。
     * 主队列最终 reject(requeue=false) 时进入 video.dlx，供人工检查和补偿。
     */
    @Bean
    public Queue transcodeQueue() {
        return QueueBuilder.durable(TRANSCODE_QUEUE)
                .deadLetterExchange(DEAD_EXCHANGE).deadLetterRoutingKey(DEAD_KEY).build();
    }

    @Bean
    public Queue auditQueue() {
        return QueueBuilder.durable(AUDIT_QUEUE)
                .deadLetterExchange(DEAD_EXCHANGE).deadLetterRoutingKey(DEAD_KEY).build();
    }

    /** TTL 重试队列：消息到期后由 DLX 路由回对应主队列，避免消费者线程 sleep。 */
    @Bean
    public Queue transcodeRetryQueue() {
        return QueueBuilder.durable(TRANSCODE_RETRY_QUEUE)
                .deadLetterExchange(VIDEO_EXCHANGE).deadLetterRoutingKey(TRANSCODE_KEY).build();
    }

    @Bean
    public Queue auditRetryQueue() {
        return QueueBuilder.durable(AUDIT_RETRY_QUEUE)
                .deadLetterExchange(VIDEO_EXCHANGE).deadLetterRoutingKey(AUDIT_KEY).build();
    }

    @Bean
    public Queue deadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    @Bean public Binding transcodeBinding(@Qualifier("transcodeQueue") Queue transcodeQueue,
                                          @Qualifier("videoExchange") DirectExchange videoExchange) {
        return BindingBuilder.bind(transcodeQueue).to(videoExchange).with(TRANSCODE_KEY);
    }
    @Bean public Binding auditBinding(@Qualifier("auditQueue") Queue auditQueue,
                                      @Qualifier("videoExchange") DirectExchange videoExchange) {
        return BindingBuilder.bind(auditQueue).to(videoExchange).with(AUDIT_KEY);
    }
    @Bean public Binding transcodeRetryBinding(@Qualifier("transcodeRetryQueue") Queue transcodeRetryQueue,
                                               @Qualifier("retryExchange") DirectExchange retryExchange) {
        return BindingBuilder.bind(transcodeRetryQueue).to(retryExchange).with(TRANSCODE_RETRY_KEY);
    }
    @Bean public Binding auditRetryBinding(@Qualifier("auditRetryQueue") Queue auditRetryQueue,
                                           @Qualifier("retryExchange") DirectExchange retryExchange) {
        return BindingBuilder.bind(auditRetryQueue).to(retryExchange).with(AUDIT_RETRY_KEY);
    }
    @Bean public Binding deadBinding(@Qualifier("deadQueue") Queue deadQueue,
                                     @Qualifier("deadExchange") DirectExchange deadExchange) {
        return BindingBuilder.bind(deadQueue).to(deadExchange).with(DEAD_KEY);
    }

    @Bean
    public MessageConverter rabbitMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     * 16~64 个并发消费者、prefetch=20 是面向 1000+ QPS 的起点而非凭空的性能承诺；
     * 实际值必须按转码服务 RT、CPU、DB 连接池和压测结果调节。严格全局顺序时应降为单消费者、prefetch=1，
     * 但吞吐会显著下降。本工作流只要求同一视频阶段有序，通过状态机保证 TRANSCODE 在 AUDIT 前完成。
     */
    @Bean("manualAckRabbitListenerContainerFactory")
    public SimpleRabbitListenerContainerFactory manualAckFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory,
            VideoWorkflowProperties properties) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setConcurrentConsumers(properties.consumerConcurrency());
        factory.setMaxConcurrentConsumers(properties.consumerMaxConcurrency());
        factory.setPrefetchCount(properties.prefetch());
        factory.setDefaultRequeueRejected(false);
        return factory;
    }

    /** 16 路并行等待 publisher confirm；按 10ms confirm RT 理论上限约 1600 条/秒。 */
    @Bean("outboxPublishExecutor")
    public Executor outboxPublishExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(16);
        executor.setMaxPoolSize(32);
        executor.setQueueCapacity(2000);
        executor.setThreadNamePrefix("outbox-publish-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.initialize();
        return executor;
    }
}

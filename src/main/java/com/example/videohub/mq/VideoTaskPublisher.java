package com.example.videohub.mq;

import com.example.videohub.config.RabbitMqConfig;
import com.example.videohub.config.VideoWorkflowProperties;
import com.example.videohub.entity.MqOutbox;
import com.example.videohub.mapper.MqOutboxMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * RabbitMQ 替代同步转码/审核调用，是为了隔离慢服务、削峰和独立扩容消费者。
 * 消息可靠性由事务 Outbox、persistent 消息、durable queue、publisher confirm 共同保证；
 * 任一 publish/confirm 失败都不会把 Outbox 标成 SENT，调度器稍后继续投递。
 */
@Component
public class VideoTaskPublisher {
    private static final Logger log = LoggerFactory.getLogger(VideoTaskPublisher.class);

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final MqOutboxMapper outboxMapper;
    private final VideoWorkflowProperties properties;

    public VideoTaskPublisher(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                              MqOutboxMapper outboxMapper, VideoWorkflowProperties properties) {
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.outboxMapper = outboxMapper;
        this.properties = properties;
        this.rabbitTemplate.setConfirmCallback((data, ack, cause) -> {
            if (!ack) {
                log.error("Rabbit publisher nack, eventId={}, cause={}",
                        data == null ? null : data.getId(), cause);
            }
        });
        this.rabbitTemplate.setReturnsCallback(returned -> log.error(
                "Rabbit message returned: exchange={}, key={}, reason={}",
                returned.getExchange(), returned.getRoutingKey(), returned.getReplyText()));
    }

    public boolean publishOutbox(MqOutbox outbox) {
        if (outboxMapper.claim(outbox.getId()) != 1) {
            return false;
        }
        try {
            VideoTaskMessage message = objectMapper.readValue(outbox.getPayload(), VideoTaskMessage.class);
            sendConfirmed(outbox.getExchangeName(), outbox.getRoutingKey(), message,
                    outbox.getEventId(), null);
            outboxMapper.markSent(outbox.getId());
            return true;
        } catch (Exception ex) {
            outboxMapper.markFailed(outbox.getId(), abbreviate(ex.getMessage()));
            log.warn("Outbox publish failed and will retry, eventId={}", outbox.getEventId(), ex);
            return false;
        }
    }

    /**
     * 失败任务先发到 retry exchange，并设置消息 TTL；TTL 到期后重试队列 DLX 回主队列。
     * 只有 confirm ACK 后消费者才 ACK 原消息，避免“原消息已删、重试消息未入 broker”的窗口。
     */
    public void publishRetry(VideoTaskMessage message) throws Exception {
        String key = "TRANSCODE".equals(message.stage())
                ? RabbitMqConfig.TRANSCODE_RETRY_KEY : RabbitMqConfig.AUDIT_RETRY_KEY;
        // 单一 retry queue 使用固定 TTL，避免不同 TTL 在普通队列中产生队头阻塞；
        // 若需指数退避，生产上建立 2s/10s/30s 多级重试队列，而不是混放不同 TTL。
        long delay = properties.retryDelayMillis();
        sendConfirmed(RabbitMqConfig.RETRY_EXCHANGE, key, message,
                message.taskId() + ":" + message.stage() + ":retry:" + message.retryCount(), delay);
    }

    private void sendConfirmed(String exchange, String routingKey, VideoTaskMessage payload,
                               String correlationId, Long expirationMillis) throws Exception {
        CorrelationData correlationData = new CorrelationData(correlationId);
        rabbitTemplate.convertAndSend(exchange, routingKey, payload, message -> {
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            message.getMessageProperties().setMessageId(correlationId);
            message.getMessageProperties().setContentType("application/json");
            if (expirationMillis != null) {
                message.getMessageProperties().setExpiration(Long.toString(expirationMillis));
            }
            return message;
        }, correlationData);
        CorrelationData.Confirm confirm = correlationData.getFuture().get(5, TimeUnit.SECONDS);
        if (!confirm.isAck() || correlationData.getReturned() != null) {
            throw new IllegalStateException("Rabbit publish not confirmed: " + confirm.getReason());
        }
    }

    private String abbreviate(String value) {
        if (value == null) return "unknown";
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }
}

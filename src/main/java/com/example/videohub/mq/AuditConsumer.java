package com.example.videohub.mq;

import com.example.videohub.config.RabbitMqConfig;
import com.example.videohub.config.VideoWorkflowProperties;
import com.example.videohub.service.MockAuditService;
import com.example.videohub.service.VideoStatusCache;
import com.example.videohub.service.VideoWorkflowService;
import com.rabbitmq.client.Channel;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class AuditConsumer {
    private static final Logger log = LoggerFactory.getLogger(AuditConsumer.class);
    private final RedisIdempotencyGuard guard;
    private final MockAuditService auditService;
    private final VideoWorkflowService workflowService;
    private final VideoTaskPublisher publisher;
    private final VideoWorkflowProperties properties;
    private final VideoStatusCache statusCache;

    public AuditConsumer(RedisIdempotencyGuard guard, MockAuditService auditService,
                         VideoWorkflowService workflowService, VideoTaskPublisher publisher,
                         VideoWorkflowProperties properties, VideoStatusCache statusCache) {
        this.guard = guard;
        this.auditService = auditService;
        this.workflowService = workflowService;
        this.publisher = publisher;
        this.properties = properties;
        this.statusCache = statusCache;
    }

    @RabbitListener(queues = RabbitMqConfig.AUDIT_QUEUE,
            containerFactory = "manualAckRabbitListenerContainerFactory")
    public void consume(VideoTaskMessage task, Message raw, Channel channel) throws Exception {
        long tag = raw.getMessageProperties().getDeliveryTag();
        RedisIdempotencyGuard.AcquireResult acquired = guard.acquire(task);
        if (acquired.state() == RedisIdempotencyGuard.AcquireResult.State.DONE) {
            channel.basicAck(tag, false);
            return;
        }
        if (acquired.state() != RedisIdempotencyGuard.AcquireResult.State.ACQUIRED) {
            channel.basicNack(tag, false, true);
            return;
        }
        boolean businessCommitted = false;
        try {
            if (!workflowService.beginAudit(task)) {
                businessCommitted = true;
                safeMarkDone(task);
                channel.basicAck(tag, false);
                return;
            }
            MockAuditService.AuditResult result = auditService.audit(task.videoId());
            workflowService.completeAudit(task, result.passed(), result.reason());
            businessCommitted = true;
            // 必须在 MySQL 事务提交后再写 Redis；失败时查询接口会回源 DB，不影响事实状态。
            statusCache.put(task.videoId(), result.passed() ? "APPROVED" : "REJECTED");
            safeMarkDone(task);
            channel.basicAck(tag, false);
        } catch (Exception ex) {
            if (businessCommitted) throw ex;
            guard.release(task, acquired.token());
            handleFailure(task, tag, channel, ex);
        }
    }

    private void safeMarkDone(VideoTaskMessage task) {
        try {
            guard.markDone(task);
        } catch (RuntimeException ex) {
            log.warn("Business committed but Redis DONE marker failed; DB state will deduplicate, taskId={}",
                    task.taskId(), ex);
        }
    }

    private void handleFailure(VideoTaskMessage task, long tag, Channel channel, Exception ex)
            throws Exception {
        workflowService.recordRetry(task, ex.getMessage());
        if (task.retryCount() < properties.maxRetries()) {
            try {
                publisher.publishRetry(task.nextRetry());
                channel.basicAck(tag, false);
            } catch (Exception publishFailure) {
                channel.basicNack(tag, false, true);
            }
        } else {
            workflowService.markFailed(task, ex.getMessage());
            statusCache.put(task.videoId(), "FAILED");
            channel.basicNack(tag, false, false);
        }
    }
}

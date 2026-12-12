package com.example.videohub.mq;

import com.example.videohub.config.RabbitMqConfig;
import com.example.videohub.config.VideoWorkflowProperties;
import com.example.videohub.service.MockTranscodeService;
import com.example.videohub.service.VideoWorkflowService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class TranscodeConsumer {
    private static final Logger log = LoggerFactory.getLogger(TranscodeConsumer.class);
    private final RedisIdempotencyGuard guard;
    private final MockTranscodeService transcodeService;
    private final VideoWorkflowService workflowService;
    private final VideoTaskPublisher publisher;
    private final VideoWorkflowProperties properties;

    public TranscodeConsumer(RedisIdempotencyGuard guard, MockTranscodeService transcodeService,
                             VideoWorkflowService workflowService, VideoTaskPublisher publisher,
                             VideoWorkflowProperties properties) {
        this.guard = guard;
        this.transcodeService = transcodeService;
        this.workflowService = workflowService;
        this.publisher = publisher;
        this.properties = properties;
    }

    /**
     * 手动 ACK 的原则：只有业务状态和下一阶段 Outbox 都提交后才 ACK。
     * 异常先进入 TTL 延迟重试；超过 maxRetries 后 basicNack(requeue=false)，由主队列路由到 video.dlx。
     */
    @RabbitListener(queues = RabbitMqConfig.TRANSCODE_QUEUE,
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
            if (!workflowService.beginTranscode(task)) {
                businessCommitted = true;
                safeMarkDone(task);
                channel.basicAck(tag, false);
                return;
            }
            String output = transcodeService.transcode(task.videoId());
            log.info("Transcode completed, taskId={}, output={}, traceId={}",
                    task.taskId(), output, task.traceId());
            workflowService.completeTranscode(task);
            businessCommitted = true;
            safeMarkDone(task);
            channel.basicAck(tag, false);
        } catch (Exception ex) {
            // DB 已推进到下一阶段后，ACK 失败只允许 RabbitMQ 重投；重投会被状态机判定为已完成。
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
                // 重试消息未 confirm，不 ACK 原消息，让 broker 原地重投。
                channel.basicNack(tag, false, true);
            }
        } else {
            workflowService.markFailed(task, ex.getMessage());
            channel.basicNack(tag, false, false);
        }
    }
}

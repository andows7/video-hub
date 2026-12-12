package com.example.videohub.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.videohub.config.RabbitMqConfig;
import com.example.videohub.entity.MqOutbox;
import com.example.videohub.entity.Video;
import com.example.videohub.entity.VideoTask;
import com.example.videohub.mapper.MqOutboxMapper;
import com.example.videohub.mapper.VideoMapper;
import com.example.videohub.mapper.VideoTaskMapper;
import com.example.videohub.mq.VideoTaskMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

@Service
public class VideoWorkflowService {
    private final VideoTaskMapper taskMapper;
    private final VideoMapper videoMapper;
    private final MqOutboxMapper outboxMapper;
    private final ObjectMapper objectMapper;

    public VideoWorkflowService(VideoTaskMapper taskMapper, VideoMapper videoMapper,
                                MqOutboxMapper outboxMapper, ObjectMapper objectMapper) {
        this.taskMapper = taskMapper;
        this.videoMapper = videoMapper;
        this.outboxMapper = outboxMapper;
        this.objectMapper = objectMapper;
    }

    /** 在视频落库的同一事务中创建任务和 Outbox，消除 DB/MQ 双写不一致。 */
    public void createWorkflow(Video video) {
        VideoTask existing = findByVideoId(video.getId());
        if (existing != null) return;
        String taskId = UUID.randomUUID().toString();
        String traceId = UUID.randomUUID().toString().replace("-", "");
        VideoTask task = new VideoTask();
        task.setTaskId(taskId);
        task.setVideoId(video.getId());
        task.setStage("TRANSCODE");
        task.setStatus("PENDING_TRANSCODE");
        task.setRetryCount(0);
        task.setTraceId(traceId);
        taskMapper.insert(task);
        addOutbox(new VideoTaskMessage(video.getId(), taskId, "TRANSCODE", 0, traceId),
                RabbitMqConfig.TRANSCODE_KEY);
    }

    /** 返回 false 表示该阶段已完成，重复消息可直接 ACK。 */
    @Transactional
    public boolean beginTranscode(VideoTaskMessage message) {
        int changed = taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .eq(VideoTask::getStage, "TRANSCODE")
                .eq(VideoTask::getStatus, "PENDING_TRANSCODE")
                .set(VideoTask::getStatus, "TRANSCODING")
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
        if (changed == 1) {
            updateVideoStatus(message.videoId(), "TRANSCODING", null);
            return true;
        }
        VideoTask task = findByTaskId(message.taskId());
        return task != null && "TRANSCODING".equals(task.getStatus());
    }

    /** 转码状态与“待审核消息”Outbox 同事务提交，审核消息绝不会因进程崩溃而永久丢失。 */
    @Transactional
    public void completeTranscode(VideoTaskMessage message) {
        int changed = taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .eq(VideoTask::getStage, "TRANSCODE")
                .eq(VideoTask::getStatus, "TRANSCODING")
                .set(VideoTask::getStage, "AUDIT")
                .set(VideoTask::getStatus, "PENDING_AUDIT")
                .set(VideoTask::getRetryCount, 0)
                .set(VideoTask::getLastError, null)
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
        if (changed == 1) {
            addOutbox(message.toAudit(), RabbitMqConfig.AUDIT_KEY);
        }
    }

    @Transactional
    public boolean beginAudit(VideoTaskMessage message) {
        int changed = taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .eq(VideoTask::getStage, "AUDIT")
                .eq(VideoTask::getStatus, "PENDING_AUDIT")
                .set(VideoTask::getStatus, "AUDITING")
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
        if (changed == 1) {
            updateVideoStatus(message.videoId(), "AUDITING", null);
            return true;
        }
        VideoTask task = findByTaskId(message.taskId());
        return task != null && "AUDITING".equals(task.getStatus());
    }

    @Transactional
    public void completeAudit(VideoTaskMessage message, boolean passed, String reason) {
        taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .eq(VideoTask::getStage, "AUDIT")
                .eq(VideoTask::getStatus, "AUDITING")
                .set(VideoTask::getStatus, "COMPLETED")
                .set(VideoTask::getLastError, null)
                .set(VideoTask::getCompletedAt, LocalDateTime.now())
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
        updateVideoStatus(message.videoId(), passed ? "APPROVED" : "REJECTED", reason);
    }

    public void recordRetry(VideoTaskMessage message, String error) {
        taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .set(VideoTask::getRetryCount, message.retryCount() + 1)
                .set(VideoTask::getLastError, abbreviate(error))
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
    }

    @Transactional
    public void markFailed(VideoTaskMessage message, String error) {
        taskMapper.update(null, Wrappers.<VideoTask>lambdaUpdate()
                .eq(VideoTask::getTaskId, message.taskId())
                .set(VideoTask::getStatus, "FAILED")
                .set(VideoTask::getRetryCount, message.retryCount())
                .set(VideoTask::getLastError, abbreviate(error))
                .set(VideoTask::getUpdatedAt, LocalDateTime.now()));
        updateVideoStatus(message.videoId(), "FAILED", abbreviate(error));
    }

    public VideoTask findByVideoId(Long videoId) {
        return taskMapper.selectOne(Wrappers.<VideoTask>lambdaQuery().eq(VideoTask::getVideoId, videoId));
    }

    private VideoTask findByTaskId(String taskId) {
        return taskMapper.selectOne(Wrappers.<VideoTask>lambdaQuery().eq(VideoTask::getTaskId, taskId));
    }

    private void updateVideoStatus(Long videoId, String status, String result) {
        videoMapper.update(null, Wrappers.<Video>lambdaUpdate()
                .eq(Video::getId, videoId)
                .set(Video::getStatus, status)
                .set(Video::getAuditResult, result)
                .set(Video::getUpdatedAt, LocalDateTime.now()));
    }

    private void addOutbox(VideoTaskMessage message, String routingKey) {
        try {
            MqOutbox outbox = new MqOutbox();
            outbox.setEventId(UUID.randomUUID().toString());
            outbox.setAggregateId(message.videoId().toString());
            outbox.setExchangeName(RabbitMqConfig.VIDEO_EXCHANGE);
            outbox.setRoutingKey(routingKey);
            outbox.setPayload(objectMapper.writeValueAsString(message));
            outbox.setStatus("PENDING");
            outbox.setRetryCount(0);
            outbox.setNextRetryAt(LocalDateTime.now());
            outboxMapper.insert(outbox);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize video task", ex);
        }
    }

    private String abbreviate(String error) {
        if (error == null) return "unknown";
        return error.length() <= 1000 ? error : error.substring(0, 1000);
    }
}

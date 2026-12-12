package com.example.videohub.mq;

/** retryCount 属于当前阶段；traceId 串联上传、转码、审核日志与指标。 */
public record VideoTaskMessage(
        Long videoId,
        String taskId,
        String stage,
        int retryCount,
        String traceId) {

    public VideoTaskMessage nextRetry() {
        return new VideoTaskMessage(videoId, taskId, stage, retryCount + 1, traceId);
    }

    public VideoTaskMessage toAudit() {
        return new VideoTaskMessage(videoId, taskId, "AUDIT", 0, traceId);
    }
}

package com.example.videohub.dto;

import java.time.LocalDateTime;

public record VideoTaskStatusResponse(
        Long videoId,
        String taskId,
        String stage,
        String status,
        int retryCount,
        String traceId,
        String lastError,
        LocalDateTime updatedAt,
        LocalDateTime completedAt) {
}

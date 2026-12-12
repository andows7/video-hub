package com.example.videohub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "upload")
public record UploadProperties(
        long maxFileSize,
        long recommendedChunkSize,
        long minChunkSize,
        long maxChunkSize,
        int maxConcurrency,
        int retryTimes,
        int taskExpireHours) {
}

package com.example.videohub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "video-workflow")
public record VideoWorkflowProperties(
        int maxRetries,
        long retryDelayMillis,
        int consumerConcurrency,
        int consumerMaxConcurrency,
        int prefetch) {
}

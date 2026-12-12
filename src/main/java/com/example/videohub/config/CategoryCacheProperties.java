package com.example.videohub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "category-cache")
public record CategoryCacheProperties(int ttlHours, int randomTtlMinutes) {
}

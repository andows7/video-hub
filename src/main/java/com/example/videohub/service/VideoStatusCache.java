package com.example.videohub.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class VideoStatusCache {
    private static final Logger log = LoggerFactory.getLogger(VideoStatusCache.class);
    private final StringRedisTemplate redisTemplate;

    public VideoStatusCache(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /** DB 事务成功后更新缓存；缓存失败不回滚审核结果，由查询回源 DB 修复。 */
    public void put(Long videoId, String status) {
        try {
            redisTemplate.opsForValue().set("video:status:" + videoId, status, Duration.ofHours(24));
        } catch (RuntimeException ex) {
            log.warn("Cannot update video status cache, videoId={}", videoId, ex);
        }
    }
}

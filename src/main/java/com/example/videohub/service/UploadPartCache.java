package com.example.videohub.service;

import com.example.videohub.entity.UploadPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Redis 只承担断点查询加速，不承担事实存储；Redis 故障时上传仍以 MySQL 为准继续工作。
 */
@Component
public class UploadPartCache {
    private static final Logger log = LoggerFactory.getLogger(UploadPartCache.class);
    private static final Duration TTL = Duration.ofHours(48);
    private final StringRedisTemplate redisTemplate;

    public UploadPartCache(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void put(UploadPart part) {
        try {
            String key = key(part.getUploadId());
            redisTemplate.opsForHash().put(key, part.getPartNumber().toString(),
                    part.getPartMd5() + ":" + part.getPartSize());
            redisTemplate.expire(key, TTL);
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable when caching upload part, uploadId={}", part.getUploadId(), ex);
        }
    }

    /** 每次状态查询后用 DB 快照回填，Redis 丢失不会影响正确性。 */
    public void warm(String uploadId, List<UploadPart> parts) {
        try {
            String key = key(uploadId);
            if (!parts.isEmpty()) {
                parts.forEach(part -> redisTemplate.opsForHash().put(key,
                        part.getPartNumber().toString(), part.getPartMd5() + ":" + part.getPartSize()));
                redisTemplate.expire(key, TTL);
            }
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable when warming upload status, uploadId={}", uploadId, ex);
        }
    }

    public void evict(String uploadId) {
        try {
            redisTemplate.delete(key(uploadId));
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable when evicting upload status, uploadId={}", uploadId, ex);
        }
    }

    private String key(String uploadId) {
        return "upload:parts:" + uploadId;
    }
}

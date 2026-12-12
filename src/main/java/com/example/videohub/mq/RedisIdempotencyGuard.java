package com.example.videohub.mq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Component
public class RedisIdempotencyGuard {
    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyGuard.class);
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);
    private final StringRedisTemplate redisTemplate;

    public RedisIdempotencyGuard(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public AcquireResult acquire(VideoTaskMessage message) {
        String key = key(message);
        try {
            String current = redisTemplate.opsForValue().get(key);
            if ("DONE".equals(current)) {
                return AcquireResult.done();
            }
            String token = "PROCESSING:" + UUID.randomUUID();
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, Duration.ofMinutes(5));
            return Boolean.TRUE.equals(acquired) ? AcquireResult.acquired(token) : AcquireResult.busy();
        } catch (RuntimeException ex) {
            // Redis 不可用时拒绝 ACK，让 RabbitMQ 稍后重投；宁可短暂延迟，也不冒重复执行外部转码的风险。
            log.warn("Redis idempotency unavailable, taskId={}", message.taskId(), ex);
            return AcquireResult.unavailable();
        }
    }

    public void markDone(VideoTaskMessage message) {
        redisTemplate.opsForValue().set(key(message), "DONE", Duration.ofDays(7));
    }

    public void release(VideoTaskMessage message, String token) {
        if (token == null) return;
        try {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(key(message)), token);
        } catch (RuntimeException ex) {
            log.warn("Failed to release idempotency lock; TTL will recover it, taskId={}",
                    message.taskId(), ex);
        }
    }

    private String key(VideoTaskMessage message) {
        return "video:consume:" + message.taskId() + ":" + message.stage();
    }

    public record AcquireResult(State state, String token) {
        public enum State { ACQUIRED, DONE, BUSY, UNAVAILABLE }
        static AcquireResult acquired(String token) { return new AcquireResult(State.ACQUIRED, token); }
        static AcquireResult done() { return new AcquireResult(State.DONE, null); }
        static AcquireResult busy() { return new AcquireResult(State.BUSY, null); }
        static AcquireResult unavailable() { return new AcquireResult(State.UNAVAILABLE, null); }
    }
}

package com.example.videohub.service;

import com.example.videohub.dto.CategoryCountView;
import com.example.videohub.dto.StatsOverviewResponse;
import com.example.videohub.mapper.CategoryCountRow;
import com.example.videohub.mapper.StatsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class StatsPrecomputeService {
    private static final Logger log = LoggerFactory.getLogger(StatsPrecomputeService.class);
    private final StatsMapper statsMapper;
    private final StringRedisTemplate redisTemplate;

    public StatsPrecomputeService(StatsMapper statsMapper, StringRedisTemplate redisTemplate) {
        this.statsMapper = statsMapper;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 每小时重算今天和昨天：今天数据持续变化，昨天重算用于吸收跨小时迟到的审核结果。
     * 报表因此最多约 1 小时延迟；若业务要求分钟级，可改为 5 分钟或用 MQ 增量计数 + 每小时 DB 对账。
     */
    @Scheduled(cron = "0 0 * * * *")
    public void hourlyPrecompute() {
        safeCompute(LocalDate.now());
        safeCompute(LocalDate.now().minusDays(1));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmOnStartup() {
        try {
            if (!isReady(LocalDate.now())) computeAndCache(LocalDate.now());
        } catch (RuntimeException ex) {
            log.warn("Stats warm-up skipped", ex);
        }
    }

    public StatsOverviewResponse overview() {
        LocalDate date = LocalDate.now();
        try {
            if (!isReady(date)) computeAndCache(date);
            Map<Object, Object> hash = redisTemplate.opsForHash().entries(hashKey(date));
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    redisTemplate.opsForZSet().reverseRangeWithScores(zsetKey(date), 0, -1);
            List<CategoryCountView> distribution = new ArrayList<>();
            if (tuples != null) {
                for (var tuple : tuples) {
                    String[] member = tuple.getValue().split(":", 2);
                    distribution.add(new CategoryCountView(Long.parseLong(member[0]), member[1],
                            tuple.getScore() == null ? 0 : tuple.getScore().longValue()));
                }
            }
            return new StatsOverviewResponse(date,
                    Long.parseLong(hash.getOrDefault("uploadedCount", "0").toString()),
                    Long.parseLong(hash.getOrDefault("approvedCount", "0").toString()),
                    distribution,
                    LocalDateTime.parse(hash.getOrDefault("calculatedAt", LocalDateTime.now().toString()).toString()),
                    "小时级预计算，最大延迟约 1 小时");
        } catch (RuntimeException ex) {
            log.warn("Stats cache unavailable; query DB directly", ex);
            return directOverview(date);
        }
    }

    /**
     * 预计算把昂贵 GROUP BY 从每个报表请求挪到每小时一次；查询只做 Redis Hash + ZSet 两次读取。
     * 代价是数据非强实时，所以通过周期性全量重算实现与 MySQL 最终一致，并重算昨天处理迟到数据。
     */
    public void computeAndCache(LocalDate date) {
        long uploaded = statsMapper.countUploaded(date);
        long approved = statsMapper.countApproved(date);
        List<CategoryCountRow> rows = statsMapper.categoryDistribution(date);
        String hashKey = hashKey(date);
        String zsetKey = zsetKey(date);
        Duration ttl = Duration.ofDays(3);

        // ready 标记最后写。更新窗口内读请求看到 miss 会回源，而不会读到半份报表。
        redisTemplate.delete(hashKey);
        redisTemplate.delete(zsetKey);
        for (CategoryCountRow row : rows) {
            redisTemplate.opsForZSet().add(zsetKey,
                    row.getCategoryId() + ":" + row.getCategoryName(), row.getCount());
        }
        Map<String, String> values = new HashMap<>();
        values.put("uploadedCount", Long.toString(uploaded));
        values.put("approvedCount", Long.toString(approved));
        values.put("calculatedAt", LocalDateTime.now().toString());
        values.put("ready", "1");
        redisTemplate.opsForHash().putAll(hashKey, values);
        redisTemplate.expire(hashKey, ttl);
        redisTemplate.expire(zsetKey, ttl);
    }

    private boolean isReady(LocalDate date) {
        return "1".equals(redisTemplate.opsForHash().get(hashKey(date), "ready"));
    }

    private void safeCompute(LocalDate date) {
        try {
            computeAndCache(date);
        } catch (RuntimeException ex) {
            // 本轮失败由下一小时自动补偿；监控应对连续失败告警，也可提供管理端手工重算接口。
            log.error("Stats precompute failed, date={}", date, ex);
        }
    }

    private StatsOverviewResponse directOverview(LocalDate date) {
        List<CategoryCountView> distribution = statsMapper.categoryDistribution(date).stream()
                .map(row -> new CategoryCountView(row.getCategoryId(), row.getCategoryName(), row.getCount()))
                .toList();
        return new StatsOverviewResponse(date, statsMapper.countUploaded(date),
                statsMapper.countApproved(date), distribution, LocalDateTime.now(),
                "Redis 降级：本次实时聚合");
    }

    private String hashKey(LocalDate date) { return "stats:overview:" + date; }
    private String zsetKey(LocalDate date) { return "stats:category:" + date; }
}

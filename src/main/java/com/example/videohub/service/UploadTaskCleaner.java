package com.example.videohub.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.videohub.config.MinioProperties;
import com.example.videohub.config.UploadProperties;
import com.example.videohub.entity.UploadPart;
import com.example.videohub.entity.UploadTask;
import com.example.videohub.entity.UploadTaskStatus;
import com.example.videohub.mapper.UploadPartMapper;
import com.example.videohub.mapper.UploadTaskMapper;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 临时分片清理策略：每小时扫描超过 24 小时没有活动的 UPLOADING/MERGING 任务，
 * 删除 tmp/{uploadId}/ 前缀下的所有版本，再删除分片记录并标记 EXPIRED。
 * 删除 MinIO 失败时不改任务状态，下次调度继续重试，避免制造无法追踪的孤儿对象。
 * 生产环境可再配置 MinIO lifecycle 作为兜底，并按 uploadId 分页/分片执行扫描。
 */
@Component
public class UploadTaskCleaner {
    private static final Logger log = LoggerFactory.getLogger(UploadTaskCleaner.class);

    private final UploadTaskMapper taskMapper;
    private final UploadPartMapper partMapper;
    private final MinioClient minioClient;
    private final MinioProperties minioProperties;
    private final UploadProperties uploadProperties;
    private final UploadPartCache partCache;
    private final TransactionTemplate transactionTemplate;

    public UploadTaskCleaner(UploadTaskMapper taskMapper, UploadPartMapper partMapper,
                             MinioClient minioClient, MinioProperties minioProperties,
                             UploadProperties uploadProperties, UploadPartCache partCache,
                             TransactionTemplate transactionTemplate) {
        this.taskMapper = taskMapper;
        this.partMapper = partMapper;
        this.minioClient = minioClient;
        this.minioProperties = minioProperties;
        this.uploadProperties = uploadProperties;
        this.partCache = partCache;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(cron = "0 0 * * * *")
    public void cleanExpiredTasks() {
        LocalDateTime deadline = LocalDateTime.now().minusHours(uploadProperties.taskExpireHours());
        List<UploadTask> staleTasks = taskMapper.selectList(Wrappers.<UploadTask>lambdaQuery()
                .in(UploadTask::getStatus,
                        UploadTaskStatus.UPLOADING.name(), UploadTaskStatus.MERGING.name())
                .lt(UploadTask::getUpdatedAt, deadline)
                .orderByAsc(UploadTask::getUpdatedAt)
                .last("LIMIT 100"));
        // CLEANING 表示上一次删除 MinIO 时中断；下一轮继续，不再等待 24 小时。
        List<UploadTask> retryTasks = taskMapper.selectList(Wrappers.<UploadTask>lambdaQuery()
                .eq(UploadTask::getStatus, UploadTaskStatus.CLEANING.name())
                .orderByAsc(UploadTask::getUpdatedAt)
                .last("LIMIT 100"));
        Map<String, UploadTask> unique = new LinkedHashMap<>();
        staleTasks.forEach(task -> unique.put(task.getUploadId(), task));
        retryTasks.forEach(task -> unique.put(task.getUploadId(), task));
        unique.values().forEach(task -> cleanOne(task, deadline));
    }

    private void cleanOne(UploadTask task, LocalDateTime deadline) {
        try {
            if (!UploadTaskStatus.CLEANING.name().equals(task.getStatus())
                    && taskMapper.markCleaning(task.getUploadId(), deadline) != 1) {
                return;
            }
            Iterable<Result<Item>> objects = minioClient.listObjects(ListObjectsArgs.builder()
                    .bucket(minioProperties.bucket())
                    .prefix("tmp/" + task.getUploadId() + "/")
                    .recursive(true)
                    .build());
            for (Result<Item> result : objects) {
                Item item = result.get();
                minioClient.removeObject(RemoveObjectArgs.builder()
                        .bucket(minioProperties.bucket())
                        .object(item.objectName())
                        .build());
            }

            transactionTemplate.executeWithoutResult(status -> {
                partMapper.delete(Wrappers.<UploadPart>lambdaQuery()
                        .eq(UploadPart::getUploadId, task.getUploadId()));
                taskMapper.update(null, Wrappers.<UploadTask>lambdaUpdate()
                        .eq(UploadTask::getUploadId, task.getUploadId())
                        .eq(UploadTask::getStatus, UploadTaskStatus.CLEANING.name())
                        .set(UploadTask::getStatus, UploadTaskStatus.EXPIRED.name())
                        .set(UploadTask::getUpdatedAt, LocalDateTime.now()));
            });
            partCache.evict(task.getUploadId());
            log.info("Cleaned expired upload task, uploadId={}", task.getUploadId());
        } catch (Exception ex) {
            log.warn("Failed to clean expired task; it will be retried, uploadId={}",
                    task.getUploadId(), ex);
        }
    }

}

package com.example.videohub.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.videohub.config.MinioProperties;
import com.example.videohub.config.UploadProperties;
import com.example.videohub.dto.CompleteUploadRequest;
import com.example.videohub.dto.CompleteUploadResponse;
import com.example.videohub.dto.InitUploadRequest;
import com.example.videohub.dto.InitUploadResponse;
import com.example.videohub.dto.UploadPartResponse;
import com.example.videohub.dto.UploadStatusResponse;
import com.example.videohub.dto.UploadedPartView;
import com.example.videohub.entity.UploadPart;
import com.example.videohub.entity.UploadTask;
import com.example.videohub.entity.UploadTaskStatus;
import com.example.videohub.entity.Video;
import com.example.videohub.exception.BusinessException;
import com.example.videohub.mapper.UploadPartMapper;
import com.example.videohub.mapper.UploadTaskMapper;
import com.example.videohub.mapper.VideoMapper;
import com.example.videohub.service.UploadPartCache;
import com.example.videohub.service.UploadService;
import com.example.videohub.service.VideoWorkflowService;
import com.example.videohub.util.Md5Utils;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
public class UploadServiceImpl implements UploadService {
    private static final Logger log = LoggerFactory.getLogger(UploadServiceImpl.class);

    private final UploadTaskMapper taskMapper;
    private final UploadPartMapper partMapper;
    private final VideoMapper videoMapper;
    private final MinioClient minioClient;
    private final MinioProperties minioProperties;
    private final UploadProperties uploadProperties;
    private final UploadPartCache partCache;
    private final Executor uploadExecutor;
    private final Semaphore uploadSemaphore;
    private final TransactionTemplate transactionTemplate;
    private final VideoWorkflowService workflowService;

    public UploadServiceImpl(
            UploadTaskMapper taskMapper,
            UploadPartMapper partMapper,
            VideoMapper videoMapper,
            MinioClient minioClient,
            MinioProperties minioProperties,
            UploadProperties uploadProperties,
            UploadPartCache partCache,
            @Qualifier("uploadExecutor") Executor uploadExecutor,
            Semaphore uploadSemaphore,
            TransactionTemplate transactionTemplate,
            VideoWorkflowService workflowService) {
        this.taskMapper = taskMapper;
        this.partMapper = partMapper;
        this.videoMapper = videoMapper;
        this.minioClient = minioClient;
        this.minioProperties = minioProperties;
        this.uploadProperties = uploadProperties;
        this.partCache = partCache;
        this.uploadExecutor = uploadExecutor;
        this.uploadSemaphore = uploadSemaphore;
        this.transactionTemplate = transactionTemplate;
        this.workflowService = workflowService;
    }

    /**
     * 为什么先用 fileMd5 + fileSize 查任务：这是断点续传的稳定文件指纹。浏览器重开或服务重启后，
     * uploadId 可以丢，但前端重新提交文件 MD5 后仍能找回任务和 DB 中的分片，只补传缺失序号。
     *
     * 分片默认 10 MiB：5~10 MiB 是请求次数、失败重传成本和服务端内存/连接占用间的折中；
     * 对 10 GiB 文件约 1024 个请求，远低于 S3 multipart/compose 的 10000 part 上限。
     */
    @Override
    public InitUploadResponse init(InitUploadRequest request) {
        if (request.fileSize() > uploadProperties.maxFileSize()) {
            throw new BusinessException(HttpStatus.PAYLOAD_TOO_LARGE, "单文件不能超过 10 GiB");
        }
        String normalizedMd5 = request.fileMd5().toLowerCase(Locale.ROOT);
        UploadTask existing = findTaskByFingerprint(normalizedMd5, request.fileSize());
        if (existing != null) {
            if (UploadTaskStatus.EXPIRED.name().equals(existing.getStatus())) {
                reactivate(existing);
            }
            return toInitResponse(existing, listParts(existing.getUploadId()));
        }

        long configuredChunkSize = Math.max(uploadProperties.minChunkSize(),
                Math.min(uploadProperties.recommendedChunkSize(), uploadProperties.maxChunkSize()));
        long chunkSize = Math.min(configuredChunkSize, request.fileSize());
        int totalParts = Math.toIntExact((request.fileSize() + chunkSize - 1) / chunkSize);
        UploadTask task = new UploadTask();
        task.setUploadId(UUID.randomUUID().toString());
        task.setFileName(request.fileName());
        task.setFileMd5(normalizedMd5);
        task.setFileSize(request.fileSize());
        task.setContentType(StringUtils.hasText(request.contentType())
                ? request.contentType() : "application/octet-stream");
        task.setChunkSize(chunkSize);
        task.setTotalParts(totalParts);
        task.setStatus(UploadTaskStatus.UPLOADING.name());
        task.setVersion(0);

        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException race) {
            // 两个 init 并发时唯一键裁决，输掉竞争的请求读取赢家创建的任务即可。
            task = findTaskByFingerprint(normalizedMd5, request.fileSize());
            if (task == null) {
                throw race;
            }
        }
        return toInitResponse(task, listParts(task.getUploadId()));
    }

    /**
     * 为什么先校验 MD5 再写 MinIO：网络成功不代表内容正确，分片级 MD5 能在合并前定位损坏分片。
     * 上传在有界线程池执行，并由公平信号量限制 MinIO 并发；瞬时网络错误最多重试 3 次，
     * 使用 200ms、400ms 指数退避。超过次数返回失败，由前端再次重传该分片。
     *
     * 幂等设计：临时对象名含 partNumber + md5；相同内容重复写同一 key，不同内容写不同 key，
     * 再通过 DB 唯一键 upsert 选择最终版本，避免并发覆盖导致“对象内容与 DB MD5 不一致”。
     */
    @Override
    public UploadPartResponse uploadPart(String uploadId, int partNumber, String chunkMd5,
                                         MultipartFile file) {
        UploadTask task = requireTask(uploadId);
        requireUploading(task);
        validatePart(task, partNumber, file.getSize(), chunkMd5);
        String normalizedMd5 = chunkMd5.toLowerCase(Locale.ROOT);

        UploadPart old = findPart(uploadId, partNumber);
        if (old != null && normalizedMd5.equals(old.getPartMd5())
                && old.getPartSize() == file.getSize()) {
            return new UploadPartResponse(uploadId, partNumber, normalizedMd5, file.getSize(), true);
        }

        try (InputStream input = file.getInputStream()) {
            String actualMd5 = Md5Utils.md5Hex(input);
            if (!actualMd5.equals(normalizedMd5)) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "分片 MD5 校验失败");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "读取上传分片失败");
        }

        String objectName = String.format("tmp/%s/%05d-%s", uploadId, partNumber, normalizedMd5);
        ObjectWriteResponse response = uploadWithRetry(file, objectName, task.getContentType());

        // MinIO I/O 期间 complete 可能已经抢到任务，因此写 DB 前再检查一次状态。
        requireUploading(requireTask(uploadId));
        UploadPart part = new UploadPart();
        part.setUploadId(uploadId);
        part.setPartNumber(partNumber);
        part.setPartMd5(normalizedMd5);
        part.setPartSize(file.getSize());
        part.setObjectName(objectName);
        part.setEtag(response.etag());
        partMapper.upsert(part);
        touchTask(uploadId);
        partCache.put(part);
        return new UploadPartResponse(uploadId, partNumber, normalizedMd5, file.getSize(), false);
    }

    /**
     * 为什么 compose 前先检查连续序号和精确大小：compose 按 sources 列表顺序拼接，并不理解 partNumber；
     * 少片、重复片或乱序都会生成语义错误的视频。这里按 1..N 构造 sources，从根上固定顺序。
     *
     * MinIO compose 是服务端 copy/merge，不把 10 GiB 拉回应用，降低带宽和堆内存压力。S3 兼容约束通常为：
     * 最多 10000 个 part、除最后一片外每片至少 5 MiB、单片最多 5 GiB、最终对象最多 5 TiB。
     * 所以任务固定 10 MiB 分片，且只有最后一片允许不足 5 MiB。生产代理和客户端超时要覆盖合并时长；
     * 更大规模场景建议 complete 返回 202，由 MQ/后台作业异步合并并轮询状态。
     */
    @Override
    public CompleteUploadResponse complete(CompleteUploadRequest request) {
        UploadTask task = requireTask(request.uploadId());
        if (UploadTaskStatus.COMPLETED.name().equals(task.getStatus())) {
            return completedResponse(task);
        }
        requireUploading(task);

        List<UploadPart> parts = listParts(task.getUploadId());
        validateAllParts(task, parts);
        if (taskMapper.markMerging(task.getUploadId()) != 1) {
            UploadTask latest = requireTask(task.getUploadId());
            if (UploadTaskStatus.COMPLETED.name().equals(latest.getStatus())) {
                return completedResponse(latest);
            }
            throw new BusinessException(HttpStatus.CONFLICT, "任务正在合并，请勿重复提交");
        }

        String finalObjectName = buildFinalObjectName(task);
        try {
            List<ComposeSource> sources = parts.stream()
                    .map(part -> ComposeSource.builder()
                            .bucket(minioProperties.bucket())
                            .object(part.getObjectName())
                            .build())
                    .toList();
            ObjectWriteResponse composed = minioClient.composeObject(
                    ComposeObjectArgs.builder()
                            .bucket(minioProperties.bucket())
                            .object(finalObjectName)
                            .sources(sources)
                            .build());

            // multipart ETag 不是完整文件 MD5。同步完整性校验采用：每片 MD5 + 顺序/大小 + 最终 stat 大小。
            // 若合规要求必须重新计算完整 MD5，应异步流式读取 10 GiB 对象计算，不能占用 complete 请求。
            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(minioProperties.bucket()).object(finalObjectName).build());
            if (stat.size() != task.getFileSize()) {
                throw new IllegalStateException("composed object size mismatch");
            }

            CompleteUploadResponse result = persistCompleted(task, finalObjectName, composed.etag());
            partCache.evict(task.getUploadId());
            return result;
        } catch (Exception ex) {
            taskMapper.rollbackMerging(task.getUploadId());
            log.error("Compose failed, uploadId={}", task.getUploadId(), ex);
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "分片合并失败，可稍后重试 complete");
        }
    }

    /**
     * 状态查询以 DB 为准，再回填 Redis。这样 Redis 重启、淘汰或短暂故障不会让前端误判已上传分片；
     * Redis hash 仍可供网关/热点查询优化，MySQL 唯一记录确保服务重启后可以恢复。
     */
    @Override
    public UploadStatusResponse status(String uploadId) {
        UploadTask task = requireTask(uploadId);
        List<UploadPart> parts = listParts(uploadId);
        partCache.warm(uploadId, parts);
        return new UploadStatusResponse(task.getUploadId(), task.getFileName(), task.getFileSize(),
                task.getChunkSize(), task.getTotalParts(), task.getStatus(), task.getFinalObjectName(),
                toPartViews(parts));
    }

    private ObjectWriteResponse uploadWithRetry(MultipartFile file, String objectName, String contentType) {
        CompletableFuture<ObjectWriteResponse> future = CompletableFuture.supplyAsync(() -> {
            boolean acquired = false;
            try {
                acquired = uploadSemaphore.tryAcquire(30, TimeUnit.SECONDS);
                if (!acquired) {
                    throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "上传繁忙，请稍后重试");
                }
                Exception last = null;
                for (int attempt = 1; attempt <= uploadProperties.retryTimes(); attempt++) {
                    try (InputStream input = file.getInputStream()) {
                        return minioClient.putObject(PutObjectArgs.builder()
                                .bucket(minioProperties.bucket())
                                .object(objectName)
                                .contentType(contentType)
                                .stream(input, file.getSize(), -1)
                                .build());
                    } catch (Exception ex) {
                        last = ex;
                        if (attempt < uploadProperties.retryTimes()) {
                            Thread.sleep(200L << (attempt - 1));
                        }
                    }
                }
                throw new IllegalStateException("MinIO upload failed after retries", last);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("upload interrupted", ex);
            } finally {
                if (acquired) {
                    uploadSemaphore.release();
                }
            }
        }, uploadExecutor);

        try {
            return future.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof BusinessException businessException) {
                throw businessException;
            }
            log.error("Upload part to MinIO failed, object={}", objectName, ex.getCause());
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "分片写入对象存储失败，请重试");
        }
    }

    private CompleteUploadResponse persistCompleted(UploadTask task, String objectName, String etag) {
        return transactionTemplate.execute(status -> {
            Video video = videoMapper.selectOne(Wrappers.<Video>lambdaQuery()
                    .eq(Video::getUploadId, task.getUploadId()));
            if (video == null) {
                video = new Video();
                video.setUploadId(task.getUploadId());
                video.setFileName(task.getFileName());
                video.setFileMd5(task.getFileMd5());
                video.setFileSize(task.getFileSize());
                video.setContentType(task.getContentType());
                video.setBucketName(minioProperties.bucket());
                video.setObjectName(objectName);
                video.setEtag(etag);
                video.setStatus("UPLOADED");
                videoMapper.insert(video);
            }
            // 与 video/task/outbox 同事务：事务提交后 OutboxRelay 在 200ms 内投递转码消息。
            workflowService.createWorkflow(video);

            int updated = taskMapper.update(null, Wrappers.<UploadTask>lambdaUpdate()
                    .eq(UploadTask::getUploadId, task.getUploadId())
                    .eq(UploadTask::getStatus, UploadTaskStatus.MERGING.name())
                    .set(UploadTask::getStatus, UploadTaskStatus.COMPLETED.name())
                    .set(UploadTask::getFinalObjectName, objectName)
                    .set(UploadTask::getCompletedAt, LocalDateTime.now())
                    .set(UploadTask::getUpdatedAt, LocalDateTime.now()));
            if (updated != 1) {
                throw new IllegalStateException("upload task state changed while persisting video");
            }
            return new CompleteUploadResponse(task.getUploadId(), video.getId(),
                    minioProperties.bucket(), objectName, task.getFileSize(), etag);
        });
    }

    private void validatePart(UploadTask task, int partNumber, long actualSize, String md5) {
        if (partNumber < 1 || partNumber > task.getTotalParts()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "partNumber 超出范围");
        }
        if (md5 == null || !md5.matches("(?i)^[0-9a-f]{32}$")) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "chunkMd5 格式错误");
        }
        long expected = partNumber == task.getTotalParts()
                ? task.getFileSize() - task.getChunkSize() * (task.getTotalParts() - 1L)
                : task.getChunkSize();
        if (actualSize != expected) {
            throw new BusinessException(HttpStatus.BAD_REQUEST,
                    "分片大小错误，期望 " + expected + " 字节，实际 " + actualSize + " 字节");
        }
    }

    private void validateAllParts(UploadTask task, List<UploadPart> parts) {
        if (parts.size() != task.getTotalParts()) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "分片不完整，缺少 " + (task.getTotalParts() - parts.size()) + " 片");
        }
        long totalSize = 0;
        for (int index = 0; index < parts.size(); index++) {
            UploadPart part = parts.get(index);
            int expectedNumber = index + 1;
            if (part.getPartNumber() != expectedNumber) {
                throw new BusinessException(HttpStatus.CONFLICT, "分片序号不连续");
            }
            long expectedSize = expectedNumber == task.getTotalParts()
                    ? task.getFileSize() - task.getChunkSize() * (task.getTotalParts() - 1L)
                    : task.getChunkSize();
            if (part.getPartSize() != expectedSize) {
                throw new BusinessException(HttpStatus.CONFLICT, "第 " + expectedNumber + " 片大小异常");
            }
            totalSize += part.getPartSize();
        }
        if (totalSize != task.getFileSize()) {
            throw new BusinessException(HttpStatus.CONFLICT, "全部分片总大小与原文件不一致");
        }
    }

    private UploadTask findTaskByFingerprint(String md5, long size) {
        return taskMapper.selectOne(Wrappers.<UploadTask>lambdaQuery()
                .eq(UploadTask::getFileMd5, md5)
                .eq(UploadTask::getFileSize, size));
    }

    private UploadTask requireTask(String uploadId) {
        UploadTask task = taskMapper.selectOne(Wrappers.<UploadTask>lambdaQuery()
                .eq(UploadTask::getUploadId, uploadId));
        if (task == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "上传任务不存在");
        }
        return task;
    }

    private void requireUploading(UploadTask task) {
        if (!UploadTaskStatus.UPLOADING.name().equals(task.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "当前任务状态不允许上传分片: " + task.getStatus());
        }
    }

    private UploadPart findPart(String uploadId, int partNumber) {
        return partMapper.selectOne(Wrappers.<UploadPart>lambdaQuery()
                .eq(UploadPart::getUploadId, uploadId)
                .eq(UploadPart::getPartNumber, partNumber));
    }

    private List<UploadPart> listParts(String uploadId) {
        return partMapper.selectList(Wrappers.<UploadPart>lambdaQuery()
                .eq(UploadPart::getUploadId, uploadId)
                .eq(UploadPart::getStatus, "UPLOADED")
                .orderByAsc(UploadPart::getPartNumber));
    }

    private InitUploadResponse toInitResponse(UploadTask task, List<UploadPart> parts) {
        partCache.warm(task.getUploadId(), parts);
        return new InitUploadResponse(task.getUploadId(), task.getChunkSize(), task.getTotalParts(),
                task.getStatus(), toPartViews(parts));
    }

    private List<UploadedPartView> toPartViews(List<UploadPart> parts) {
        return parts.stream()
                .map(part -> new UploadedPartView(part.getPartNumber(), part.getPartMd5(), part.getPartSize()))
                .toList();
    }

    private void reactivate(UploadTask task) {
        task.setStatus(UploadTaskStatus.UPLOADING.name());
        task.setFinalObjectName(null);
        task.setCompletedAt(null);
        task.setUpdatedAt(LocalDateTime.now());
        taskMapper.updateById(task);
    }

    private void touchTask(String uploadId) {
        taskMapper.update(null, Wrappers.<UploadTask>lambdaUpdate()
                .eq(UploadTask::getUploadId, uploadId)
                .eq(UploadTask::getStatus, UploadTaskStatus.UPLOADING.name())
                .set(UploadTask::getUpdatedAt, LocalDateTime.now()));
    }

    private String buildFinalObjectName(UploadTask task) {
        String extension = "";
        int dot = task.getFileName().lastIndexOf('.');
        if (dot >= 0 && dot < task.getFileName().length() - 1) {
            String candidate = task.getFileName().substring(dot).toLowerCase(Locale.ROOT);
            if (candidate.matches("\\.[a-z0-9]{1,10}")) {
                extension = candidate;
            }
        }
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy/MM/dd"));
        return "video/" + date + "/" + task.getUploadId() + extension;
    }

    private CompleteUploadResponse completedResponse(UploadTask task) {
        Video video = videoMapper.selectOne(Wrappers.<Video>lambdaQuery()
                .eq(Video::getUploadId, task.getUploadId()));
        if (video == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR, "视频元数据异常");
        }
        return new CompleteUploadResponse(task.getUploadId(), video.getId(), video.getBucketName(),
                video.getObjectName(), video.getFileSize(), video.getEtag());
    }
}

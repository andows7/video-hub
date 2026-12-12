package com.example.videohub.service;

import com.example.videohub.config.MinioProperties;
import com.example.videohub.config.UploadProperties;
import com.example.videohub.dto.InitUploadRequest;
import com.example.videohub.dto.InitUploadResponse;
import com.example.videohub.dto.UploadPartResponse;
import com.example.videohub.entity.UploadPart;
import com.example.videohub.entity.UploadTask;
import com.example.videohub.entity.UploadTaskStatus;
import com.example.videohub.exception.BusinessException;
import com.example.videohub.mapper.UploadPartMapper;
import com.example.videohub.mapper.UploadTaskMapper;
import com.example.videohub.mapper.VideoMapper;
import com.example.videohub.service.impl.UploadServiceImpl;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.Semaphore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UploadServiceImplTest {
    @Mock private UploadTaskMapper taskMapper;
    @Mock private UploadPartMapper partMapper;
    @Mock private VideoMapper videoMapper;
    @Mock private MinioClient minioClient;
    @Mock private UploadPartCache partCache;
    @Mock private TransactionTemplate transactionTemplate;
    @Mock private VideoWorkflowService workflowService;

    private UploadServiceImpl service;

    @BeforeEach
    void setUp() {
        UploadProperties uploadProperties = new UploadProperties(
                10L * 1024 * 1024 * 1024,
                10L * 1024 * 1024,
                5L * 1024 * 1024,
                10L * 1024 * 1024,
                8, 3, 24);
        service = new UploadServiceImpl(taskMapper, partMapper, videoMapper, minioClient,
                new MinioProperties("http://localhost:9000", "key", "secret", "bucket"),
                uploadProperties, partCache, Runnable::run, new Semaphore(8), transactionTemplate,
                workflowService);
    }

    @Test
    void initTenGiBUsesTenMiBAnd1024Parts() {
        when(taskMapper.selectOne(any())).thenReturn(null);
        when(partMapper.selectList(any())).thenReturn(List.of());

        InitUploadResponse response = service.init(new InitUploadRequest(
                "large.mp4", "0123456789abcdef0123456789abcdef",
                10L * 1024 * 1024 * 1024, "video/mp4"));

        assertThat(response.chunkSize()).isEqualTo(10L * 1024 * 1024);
        assertThat(response.totalParts()).isEqualTo(1024);
        assertThat(response.status()).isEqualTo("UPLOADING");
        verify(taskMapper).insert(any(UploadTask.class));
    }

    @Test
    void samePartAndMd5IsIdempotentlyReused() throws Exception {
        UploadTask task = singlePartTask();
        UploadPart old = new UploadPart();
        old.setUploadId("upload-1");
        old.setPartNumber(1);
        old.setPartMd5("900150983cd24fb0d6963f7d28e17f72");
        old.setPartSize(3L);
        when(taskMapper.selectOne(any())).thenReturn(task);
        when(partMapper.selectOne(any())).thenReturn(old);
        MockMultipartFile file = new MockMultipartFile("file", "a.bin",
                "application/octet-stream", "abc".getBytes());

        UploadPartResponse response = service.uploadPart("upload-1", 1,
                "900150983cd24fb0d6963f7d28e17f72", file);

        assertThat(response.reused()).isTrue();
        verify(minioClient, never()).putObject(any());
        verify(partMapper, never()).upsert(any());
    }

    @Test
    void mismatchedChunkMd5IsRejectedBeforeMinio() throws Exception {
        when(taskMapper.selectOne(any())).thenReturn(singlePartTask());
        when(partMapper.selectOne(any())).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", "a.bin",
                "application/octet-stream", "abc".getBytes());

        assertThatThrownBy(() -> service.uploadPart("upload-1", 1,
                "00000000000000000000000000000000", file))
                .isInstanceOf(BusinessException.class)
                .hasMessage("分片 MD5 校验失败");
        verify(minioClient, never()).putObject(any());
    }

    private UploadTask singlePartTask() {
        UploadTask task = new UploadTask();
        task.setUploadId("upload-1");
        task.setFileName("a.bin");
        task.setFileMd5("900150983cd24fb0d6963f7d28e17f72");
        task.setFileSize(3L);
        task.setContentType("application/octet-stream");
        task.setChunkSize(3L);
        task.setTotalParts(1);
        task.setStatus(UploadTaskStatus.UPLOADING.name());
        return task;
    }
}

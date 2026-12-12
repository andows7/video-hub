package com.example.videohub.config;

import io.minio.MinioClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;

@Configuration
@EnableConfigurationProperties({MinioProperties.class, UploadProperties.class})
public class UploadConfig {

    @Bean
    public MinioClient minioClient(MinioProperties properties) {
        return MinioClient.builder()
                .endpoint(properties.endpoint())
                .credentials(properties.accessKey(), properties.secretKey())
                .build();
    }

    /**
     * 上传线程池使用有界队列，避免流量尖峰创建无限线程并耗尽内存。
     * HTTP 请求仍会等待本次分片落盘后再返回，确保前端拿到成功响应时 DB 已经可见。
     */
    @Bean("uploadExecutor")
    public Executor uploadExecutor(UploadProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.maxConcurrency());
        executor.setMaxPoolSize(properties.maxConcurrency());
        executor.setQueueCapacity(properties.maxConcurrency() * 4);
        executor.setThreadNamePrefix("minio-upload-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    /**
     * 信号量是第二道全局并发闸门。线程池限制工作线程，信号量明确限制昂贵的 MinIO I/O；
     * 若以后线程池还承载校验等轻任务，也不会意外放大对象存储并发。
     */
    @Bean
    public Semaphore uploadSemaphore(UploadProperties properties) {
        return new Semaphore(properties.maxConcurrency(), true);
    }
}

CREATE DATABASE IF NOT EXISTS video_hub
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE video_hub;

CREATE TABLE IF NOT EXISTS upload_task (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    upload_id           VARCHAR(36) NOT NULL COMMENT '对外暴露的上传任务 ID（UUID）',
    file_name           VARCHAR(255) NOT NULL COMMENT '原始文件名',
    file_md5            CHAR(32) NOT NULL COMMENT '前端计算的完整文件 MD5，用于续传任务匹配',
    file_size           BIGINT UNSIGNED NOT NULL COMMENT '文件总字节数',
    content_type        VARCHAR(100) NOT NULL DEFAULT 'application/octet-stream',
    chunk_size          BIGINT UNSIGNED NOT NULL COMMENT '任务约定的分片大小',
    total_parts         INT UNSIGNED NOT NULL COMMENT '总分片数',
    status              VARCHAR(20) NOT NULL COMMENT 'UPLOADING/MERGING/CLEANING/COMPLETED/EXPIRED',
    final_object_name   VARCHAR(512) DEFAULT NULL COMMENT '合并后的 MinIO object key',
    version             INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    completed_at        DATETIME(3) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_upload_id (upload_id),
    -- 同一文件只保留一个任务；已完成任务可直接秒传，未完成任务可断点续传。
    UNIQUE KEY uk_file_fingerprint (file_md5, file_size),
    KEY idx_status_updated (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分片上传任务';

CREATE TABLE IF NOT EXISTS upload_part (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    upload_id           VARCHAR(36) NOT NULL COMMENT '上传任务 ID',
    part_number         INT UNSIGNED NOT NULL COMMENT '分片序号，从 1 开始',
    part_md5            CHAR(32) NOT NULL COMMENT '分片内容 MD5',
    part_size           BIGINT UNSIGNED NOT NULL COMMENT '实际分片字节数',
    object_name         VARCHAR(512) NOT NULL COMMENT 'MinIO 临时对象 key',
    etag                VARCHAR(128) DEFAULT NULL COMMENT 'MinIO 返回 ETag，仅用于诊断，不等同完整文件 MD5',
    status              VARCHAR(20) NOT NULL DEFAULT 'UPLOADED',
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    -- 幂等关键：同一任务同一分片只有一条有效记录，重复上传通过 upsert 覆盖。
    UNIQUE KEY uk_upload_part (upload_id, part_number),
    KEY idx_upload_id (upload_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='已上传分片记录';

CREATE TABLE IF NOT EXISTS video (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    upload_id           VARCHAR(36) NOT NULL COMMENT '来源上传任务，保证 complete 幂等',
    file_name           VARCHAR(255) NOT NULL,
    file_md5            CHAR(32) NOT NULL,
    file_size           BIGINT UNSIGNED NOT NULL,
    content_type        VARCHAR(100) NOT NULL,
    bucket_name         VARCHAR(63) NOT NULL,
    object_name         VARCHAR(512) NOT NULL,
    etag                VARCHAR(128) DEFAULT NULL,
    category_id         BIGINT UNSIGNED DEFAULT NULL COMMENT '所属分类',
    status              VARCHAR(20) NOT NULL DEFAULT 'UPLOADED' COMMENT 'UPLOADED/TRANSCODING/AUDITING/APPROVED/REJECTED/FAILED',
    audit_result        VARCHAR(255) DEFAULT NULL,
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_video_upload_id (upload_id),
    UNIQUE KEY uk_bucket_object (bucket_name, object_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='视频资产';

CREATE TABLE IF NOT EXISTS video_task (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    task_id             VARCHAR(36) NOT NULL COMMENT '工作流任务 ID',
    video_id            BIGINT UNSIGNED NOT NULL,
    stage               VARCHAR(20) NOT NULL COMMENT 'TRANSCODE/AUDIT',
    status              VARCHAR(30) NOT NULL COMMENT 'PENDING_TRANSCODE/TRANSCODING/PENDING_AUDIT/AUDITING/COMPLETED/FAILED',
    retry_count         INT UNSIGNED NOT NULL DEFAULT 0,
    trace_id            VARCHAR(64) NOT NULL,
    last_error          VARCHAR(1000) DEFAULT NULL,
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    completed_at        DATETIME(3) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_video_task_id (task_id),
    UNIQUE KEY uk_video_task_video (video_id),
    KEY idx_video_task_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='视频异步处理全链路状态';

CREATE TABLE IF NOT EXISTS mq_outbox (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    event_id            VARCHAR(36) NOT NULL,
    aggregate_id        VARCHAR(64) NOT NULL COMMENT 'videoId',
    exchange_name       VARCHAR(100) NOT NULL,
    routing_key         VARCHAR(100) NOT NULL,
    payload             JSON NOT NULL,
    status              VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SENDING/SENT',
    retry_count         INT UNSIGNED NOT NULL DEFAULT 0,
    next_retry_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_error          VARCHAR(1000) DEFAULT NULL,
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    sent_at             DATETIME(3) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event (event_id),
    KEY idx_outbox_pending (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='RabbitMQ 事务 Outbox';

CREATE TABLE IF NOT EXISTS category (
    id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    parent_id           BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0 表示根节点',
    name                VARCHAR(100) NOT NULL,
    level               TINYINT UNSIGNED NOT NULL COMMENT '1/2/3 级',
    sort                INT NOT NULL DEFAULT 0,
    status              TINYINT NOT NULL DEFAULT 1 COMMENT '1 启用，0 禁用',
    created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_category_parent (parent_id, status, sort),
    UNIQUE KEY uk_category_parent_name (parent_id, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='多级视频分类';

INSERT IGNORE INTO category (id, parent_id, name, level, sort, status) VALUES
  (1, 0, '影视', 1, 10, 1),
  (2, 0, '生活', 1, 20, 1),
  (3, 0, '科技', 1, 30, 1),
  (4, 1, '电影', 2, 10, 1),
  (5, 1, '电视剧', 2, 20, 1),
  (6, 3, '数码', 2, 10, 1),
  (7, 6, '手机', 3, 10, 1);

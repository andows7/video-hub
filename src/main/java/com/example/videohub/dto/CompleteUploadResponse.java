package com.example.videohub.dto;

public record CompleteUploadResponse(
        String uploadId,
        Long videoId,
        String bucket,
        String objectName,
        long fileSize,
        String etag) {
}

package com.example.videohub.dto;

import java.util.List;

public record UploadStatusResponse(
        String uploadId,
        String fileName,
        long fileSize,
        long chunkSize,
        int totalParts,
        String status,
        String objectName,
        List<UploadedPartView> uploadedParts) {
}

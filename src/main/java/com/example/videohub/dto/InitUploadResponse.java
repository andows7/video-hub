package com.example.videohub.dto;

import java.util.List;

public record InitUploadResponse(
        String uploadId,
        long chunkSize,
        int totalParts,
        String status,
        List<UploadedPartView> uploadedParts) {
}

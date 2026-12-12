package com.example.videohub.dto;

public record UploadPartResponse(String uploadId, int partNumber, String md5, long size, boolean reused) {
}

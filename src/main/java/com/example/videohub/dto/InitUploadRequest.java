package com.example.videohub.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record InitUploadRequest(
        @NotBlank @Size(max = 255) String fileName,
        @NotBlank @Pattern(regexp = "(?i)^[0-9a-f]{32}$", message = "fileMd5 必须是 32 位十六进制字符串") String fileMd5,
        @Min(1) @Max(10_737_418_240L) long fileSize,
        @Size(max = 100) String contentType) {
}

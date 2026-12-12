package com.example.videohub.dto;

import jakarta.validation.constraints.NotBlank;

public record CompleteUploadRequest(@NotBlank String uploadId) {
}

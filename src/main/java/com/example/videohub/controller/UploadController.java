package com.example.videohub.controller;

import com.example.videohub.dto.ApiResponse;
import com.example.videohub.dto.CompleteUploadRequest;
import com.example.videohub.dto.CompleteUploadResponse;
import com.example.videohub.dto.InitUploadRequest;
import com.example.videohub.dto.InitUploadResponse;
import com.example.videohub.dto.UploadPartResponse;
import com.example.videohub.dto.UploadStatusResponse;
import com.example.videohub.service.UploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.multipart.MultipartFile;

@Validated
@RestController
@RequestMapping("/api/upload")
public class UploadController {
    private final UploadService uploadService;

    public UploadController(UploadService uploadService) {
        this.uploadService = uploadService;
    }

    @PostMapping("/init")
    public ApiResponse<InitUploadResponse> init(@Valid @RequestBody InitUploadRequest request) {
        return ApiResponse.ok(uploadService.init(request));
    }

    @PostMapping(value = "/part", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<UploadPartResponse> uploadPart(
            @RequestParam @NotBlank String uploadId,
            @RequestParam @Min(1) int partNumber,
            @RequestParam @NotBlank String chunkMd5,
            @RequestPart("file") MultipartFile file) {
        return ApiResponse.ok(uploadService.uploadPart(uploadId, partNumber, chunkMd5, file));
    }

    @PostMapping("/complete")
    public ApiResponse<CompleteUploadResponse> complete(
            @Valid @RequestBody CompleteUploadRequest request) {
        return ApiResponse.ok(uploadService.complete(request));
    }

    @GetMapping("/status/{uploadId}")
    public ApiResponse<UploadStatusResponse> status(@PathVariable String uploadId) {
        return ApiResponse.ok(uploadService.status(uploadId));
    }
}

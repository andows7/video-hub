package com.example.videohub.service;

import com.example.videohub.dto.CompleteUploadRequest;
import com.example.videohub.dto.CompleteUploadResponse;
import com.example.videohub.dto.InitUploadRequest;
import com.example.videohub.dto.InitUploadResponse;
import com.example.videohub.dto.UploadPartResponse;
import com.example.videohub.dto.UploadStatusResponse;
import org.springframework.web.multipart.MultipartFile;

public interface UploadService {
    InitUploadResponse init(InitUploadRequest request);

    UploadPartResponse uploadPart(String uploadId, int partNumber, String chunkMd5, MultipartFile file);

    CompleteUploadResponse complete(CompleteUploadRequest request);

    UploadStatusResponse status(String uploadId);
}

package com.example.videohub.controller;

import com.example.videohub.dto.ApiResponse;
import com.example.videohub.dto.VideoTaskStatusResponse;
import com.example.videohub.entity.VideoTask;
import com.example.videohub.exception.BusinessException;
import com.example.videohub.service.VideoWorkflowService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/video/task")
public class VideoTaskController {
    private final VideoWorkflowService workflowService;

    public VideoTaskController(VideoWorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    @GetMapping("/status/{videoId}")
    public ApiResponse<VideoTaskStatusResponse> status(@PathVariable Long videoId) {
        VideoTask task = workflowService.findByVideoId(videoId);
        if (task == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "视频处理任务不存在");
        }
        return ApiResponse.ok(new VideoTaskStatusResponse(task.getVideoId(), task.getTaskId(),
                task.getStage(), task.getStatus(), task.getRetryCount(), task.getTraceId(),
                task.getLastError(), task.getUpdatedAt(), task.getCompletedAt()));
    }
}

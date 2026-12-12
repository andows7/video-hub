package com.example.videohub.controller;

import com.example.videohub.dto.ApiResponse;
import com.example.videohub.dto.StatsOverviewResponse;
import com.example.videohub.service.StatsPrecomputeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/stats")
public class StatsController {
    private final StatsPrecomputeService statsService;

    public StatsController(StatsPrecomputeService statsService) {
        this.statsService = statsService;
    }

    @GetMapping("/overview")
    public ApiResponse<StatsOverviewResponse> overview() {
        return ApiResponse.ok(statsService.overview());
    }
}

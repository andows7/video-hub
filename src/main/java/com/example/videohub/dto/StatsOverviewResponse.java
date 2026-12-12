package com.example.videohub.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public record StatsOverviewResponse(
        LocalDate date,
        long uploadedCount,
        long approvedCount,
        List<CategoryCountView> categoryDistribution,
        LocalDateTime calculatedAt,
        String freshness) {
}

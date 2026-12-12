package com.example.videohub.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

public interface StatsMapper {
    @Select("""
            SELECT COUNT(*) FROM video
            WHERE created_at >= #{date} AND created_at < DATE_ADD(#{date}, INTERVAL 1 DAY)
            """)
    long countUploaded(@Param("date") LocalDate date);

    @Select("""
            SELECT COUNT(*) FROM video
            WHERE status = 'APPROVED'
              AND updated_at >= #{date} AND updated_at < DATE_ADD(#{date}, INTERVAL 1 DAY)
            """)
    long countApproved(@Param("date") LocalDate date);

    @Select("""
            SELECT COALESCE(v.category_id, 0) AS category_id,
                   COALESCE(c.name, '未分类') AS category_name,
                   COUNT(*) AS count
            FROM video v
            LEFT JOIN category c ON c.id = v.category_id
            WHERE v.created_at >= #{date} AND v.created_at < DATE_ADD(#{date}, INTERVAL 1 DAY)
            GROUP BY v.category_id, c.name
            ORDER BY count DESC
            """)
    List<CategoryCountRow> categoryDistribution(@Param("date") LocalDate date);
}

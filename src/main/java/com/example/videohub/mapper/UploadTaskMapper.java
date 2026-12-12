package com.example.videohub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.videohub.entity.UploadTask;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface UploadTaskMapper extends BaseMapper<UploadTask> {

    /** 原子抢占合并权，避免两个 complete 请求同时 compose。 */
    @Update("""
            UPDATE upload_task
            SET status = 'MERGING', version = version + 1, updated_at = NOW(3)
            WHERE upload_id = #{uploadId} AND status = 'UPLOADING'
            """)
    int markMerging(@Param("uploadId") String uploadId);

    @Update("""
            UPDATE upload_task
            SET status = 'UPLOADING', version = version + 1, updated_at = NOW(3)
            WHERE upload_id = #{uploadId} AND status = 'MERGING'
            """)
    int rollbackMerging(@Param("uploadId") String uploadId);

    /** 清理任务也先原子抢占，避免清理器删除一个刚刚恢复活动的任务。 */
    @Update("""
            UPDATE upload_task
            SET status = 'CLEANING', version = version + 1, updated_at = NOW(3)
            WHERE upload_id = #{uploadId}
              AND status IN ('UPLOADING', 'MERGING')
              AND updated_at < #{deadline}
            """)
    int markCleaning(@Param("uploadId") String uploadId,
                     @Param("deadline") java.time.LocalDateTime deadline);
}

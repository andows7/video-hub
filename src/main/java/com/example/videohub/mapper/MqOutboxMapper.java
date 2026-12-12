package com.example.videohub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.videohub.entity.MqOutbox;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface MqOutboxMapper extends BaseMapper<MqOutbox> {
    @Select("""
            SELECT * FROM mq_outbox
            WHERE (status = 'PENDING' AND next_retry_at <= NOW(3))
               OR (status = 'SENDING' AND updated_at < DATE_SUB(NOW(3), INTERVAL 1 MINUTE))
            ORDER BY id LIMIT #{limit}
            """)
    List<MqOutbox> findPending(@Param("limit") int limit);

    @Update("""
            UPDATE mq_outbox SET status='SENDING', updated_at=NOW(3)
            WHERE id=#{id} AND (status='PENDING'
              OR (status='SENDING' AND updated_at < DATE_SUB(NOW(3), INTERVAL 1 MINUTE)))
            """)
    int claim(@Param("id") Long id);

    @Update("UPDATE mq_outbox SET status='SENT', sent_at=NOW(3), updated_at=NOW(3), last_error=NULL WHERE id=#{id}")
    int markSent(@Param("id") Long id);

    @Update("""
            UPDATE mq_outbox SET status='PENDING', retry_count=retry_count+1,
              next_retry_at=DATE_ADD(NOW(3), INTERVAL LEAST(60, POW(2, retry_count)) SECOND),
              last_error=#{error}, updated_at=NOW(3)
            WHERE id=#{id}
            """)
    int markFailed(@Param("id") Long id, @Param("error") String error);
}

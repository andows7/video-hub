package com.example.videohub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.videohub.entity.UploadPart;
import org.apache.ibatis.annotations.Insert;

public interface UploadPartMapper extends BaseMapper<UploadPart> {

    /**
     * (upload_id, part_number) 唯一键 + upsert 构成幂等写。
     * 相同 MD5 重传结果不变；不同 MD5 重传时以最后成功写 DB 的版本为准。
     */
    @Insert("""
            INSERT INTO upload_part
              (upload_id, part_number, part_md5, part_size, object_name, etag, status, created_at, updated_at)
            VALUES
              (#{uploadId}, #{partNumber}, #{partMd5}, #{partSize}, #{objectName}, #{etag},
               'UPLOADED', NOW(3), NOW(3))
            ON DUPLICATE KEY UPDATE
              part_md5 = VALUES(part_md5),
              part_size = VALUES(part_size),
              object_name = VALUES(object_name),
              etag = VALUES(etag),
              status = 'UPLOADED',
              updated_at = NOW(3)
            """)
    int upsert(UploadPart part);
}

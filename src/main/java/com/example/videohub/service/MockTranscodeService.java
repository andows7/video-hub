package com.example.videohub.service;

import org.springframework.stereotype.Service;

@Service
public class MockTranscodeService {
    /** 模拟远程转码；生产中应传对象地址，转码服务结果写新对象，切勿把视频字节放进 MQ。 */
    public String transcode(Long videoId) throws InterruptedException {
        Thread.sleep(10);
        return "transcoded/video-" + videoId + ".mp4";
    }
}

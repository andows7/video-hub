package com.example.videohub.service;

import com.example.videohub.config.RabbitMqConfig;
import com.example.videohub.entity.MqOutbox;
import com.example.videohub.entity.Video;
import com.example.videohub.entity.VideoTask;
import com.example.videohub.mapper.MqOutboxMapper;
import com.example.videohub.mapper.VideoMapper;
import com.example.videohub.mapper.VideoTaskMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VideoWorkflowServiceTest {
    @Mock private VideoTaskMapper taskMapper;
    @Mock private VideoMapper videoMapper;
    @Mock private MqOutboxMapper outboxMapper;

    @Test
    void createsTaskAndTranscodeOutboxTogether() {
        when(taskMapper.selectOne(any())).thenReturn(null);
        VideoWorkflowService service = new VideoWorkflowService(taskMapper, videoMapper,
                outboxMapper, new ObjectMapper());
        Video video = new Video();
        video.setId(42L);

        service.createWorkflow(video);

        ArgumentCaptor<VideoTask> taskCaptor = ArgumentCaptor.forClass(VideoTask.class);
        verify(taskMapper).insert(taskCaptor.capture());
        assertThat(taskCaptor.getValue().getStatus()).isEqualTo("PENDING_TRANSCODE");
        ArgumentCaptor<MqOutbox> outboxCaptor = ArgumentCaptor.forClass(MqOutbox.class);
        verify(outboxMapper).insert(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getRoutingKey()).isEqualTo(RabbitMqConfig.TRANSCODE_KEY);
        assertThat(outboxCaptor.getValue().getPayload()).contains("\"videoId\":42");
    }
}

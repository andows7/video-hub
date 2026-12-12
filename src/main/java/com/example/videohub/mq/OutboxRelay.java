package com.example.videohub.mq;

import com.example.videohub.entity.MqOutbox;
import com.example.videohub.mapper.MqOutboxMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.Executor;

@Component
public class OutboxRelay {
    private final MqOutboxMapper outboxMapper;
    private final VideoTaskPublisher publisher;
    private final Executor publishExecutor;

    public OutboxRelay(MqOutboxMapper outboxMapper, VideoTaskPublisher publisher,
                       @Qualifier("outboxPublishExecutor") Executor publishExecutor) {
        this.outboxMapper = outboxMapper;
        this.publisher = publisher;
        this.publishExecutor = publishExecutor;
    }

    /** 200ms 扫描一次，每批 500；生产可用 CDC/Debezium 替代轮询并对 relay 水平扩容。 */
    @Scheduled(fixedDelay = 200)
    public void relay() {
        List<MqOutbox> pending = outboxMapper.findPending(500);
        pending.forEach(event -> publishExecutor.execute(() -> publisher.publishOutbox(event)));
    }
}

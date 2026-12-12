package com.example.videohub.service;

import org.springframework.stereotype.Service;

@Service
public class MockAuditService {
    public AuditResult audit(Long videoId) throws InterruptedException {
        Thread.sleep(10);
        return new AuditResult(true, "模拟审核通过");
    }

    public record AuditResult(boolean passed, String reason) {
    }
}

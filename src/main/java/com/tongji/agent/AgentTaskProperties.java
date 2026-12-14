package com.tongji.agent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AgentTaskProperties(
        @Value("${agent.task-lease-seconds:60}") int leaseSeconds,
        @Value("${agent.task-renew-seconds:20}") int renewSeconds,
        @Value("${agent.task-max-attempts:3}") int maxAttempts,
        @Value("${agent.task-retry-delay-seconds:10}") int retryDelaySeconds) {

    public AgentTaskProperties {
        if (renewSeconds <= 0 || renewSeconds >= leaseSeconds) {
            throw new IllegalArgumentException("任务续租间隔必须大于零且小于租约时长");
        }
        if (maxAttempts <= 0 || retryDelaySeconds < 0) {
            throw new IllegalArgumentException("任务最大尝试次数必须为正，重试延迟不能为负");
        }
    }
}

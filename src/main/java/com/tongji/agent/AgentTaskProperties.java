package com.tongji.agent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AgentTaskProperties(
        @Value("${agent.task-lease-seconds:60}") int leaseSeconds,
        @Value("${agent.task-renew-seconds:20}") int renewSeconds,
        @Value("${agent.task-max-attempts:3}") int maxAttempts,
        @Value("${agent.task-retry-delay-seconds:10}") int retryDelaySeconds,
        @Value("${agent.run-lease-seconds:60}") int runLeaseSeconds,
        @Value("${agent.run-renew-seconds:20}") int runRenewSeconds,
        @Value("${agent.run-max-recoveries:3}") int runMaxRecoveries,
        @Value("${agent.task-deadline-seconds:300}") int deadlineSeconds,
        @Value("${agent.report-request-timeout-seconds:90}") int reportRequestTimeoutSeconds,
        @Value("${agent.report-connect-timeout-seconds:5}") int reportConnectTimeoutSeconds) {

    public AgentTaskProperties {
        if (deadlineSeconds <= 0 || reportConnectTimeoutSeconds <= 0
                || reportRequestTimeoutSeconds < reportConnectTimeoutSeconds) {
            throw new IllegalArgumentException("任务期限和报告超时必须为正，连接超时不能超过请求超时");
        }
        if (renewSeconds <= 0 || renewSeconds >= leaseSeconds) {
            throw new IllegalArgumentException("任务续租间隔必须大于零且小于租约时长");
        }
        if (maxAttempts <= 0 || retryDelaySeconds < 0) {
            throw new IllegalArgumentException("任务最大尝试次数必须为正，重试延迟不能为负");
        }
        if (runRenewSeconds <= 0 || runRenewSeconds >= runLeaseSeconds || runMaxRecoveries < 0) {
            throw new IllegalArgumentException("运行续租间隔必须大于零且小于租约时长，最大恢复次数不能为负");
        }
    }
}

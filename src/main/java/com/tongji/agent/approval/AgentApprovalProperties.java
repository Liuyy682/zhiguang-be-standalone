package com.tongji.agent.approval;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AgentApprovalProperties(
        @Value("${agent.approval-timeout-seconds:600}") int timeoutSeconds) {

    public AgentApprovalProperties {
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("人工审批超时时间必须为正整数");
        }
    }

    public static AgentApprovalProperties defaults() {
        return new AgentApprovalProperties(600);
    }
}

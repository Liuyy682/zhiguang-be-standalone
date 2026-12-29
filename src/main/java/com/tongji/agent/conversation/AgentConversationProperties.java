package com.tongji.agent.conversation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AgentConversationProperties(
        @Value("${agent.conversation.recent-raw-turns:3}") int recentRawTurns,
        @Value("${agent.conversation.summary-trigger-turns:4}") int summaryTriggerTurns,
        @Value("${agent.conversation.summary-poll-interval-ms:5000}") int summaryPollIntervalMs,
        @Value("${agent.conversation.summary-lease-seconds:60}") int summaryLeaseSeconds,
        @Value("${agent.conversation.summary-max-attempts:3}") int summaryMaxAttempts,
        @Value("${agent.conversation.summary-retry-delay-seconds:30}") int summaryRetryDelaySeconds,
        @Value("${agent.conversation.summary-request-timeout-seconds:30}") int summaryRequestTimeoutSeconds,
        @Value("${agent.conversation.summary-max-source-messages:20}") int summaryMaxSourceMessages,
        @Value("${agent.conversation.summary-max-input-bytes:24576}") int summaryMaxInputBytes,
        @Value("${agent.conversation.summary-max-output-bytes:8192}") int summaryMaxOutputBytes) {
    public AgentConversationProperties {
        if (recentRawTurns < 1 || summaryTriggerTurns <= recentRawTurns || summaryPollIntervalMs < 1
                || summaryLeaseSeconds < 1 || summaryMaxAttempts < 1 || summaryRetryDelaySeconds < 0
                || summaryRequestTimeoutSeconds < 1 || summaryMaxSourceMessages < 1
                || summaryMaxInputBytes < 1 || summaryMaxOutputBytes < 1)
            throw new IllegalArgumentException("会话压缩配置无效");
    }
}

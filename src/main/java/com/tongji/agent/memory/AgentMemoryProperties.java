package com.tongji.agent.memory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record AgentMemoryProperties(
        @Value("${agent.memory.max-recalled-memories:6}") int maxRecalledMemories,
        @Value("${agent.memory.max-recalled-bytes:2048}") int maxRecalledBytes,
        @Value("${agent.memory.max-active-memories-per-user:100}") int maxActiveMemoriesPerUser,
        @Value("${agent.memory.extraction-poll-interval-ms:5000}") int extractionPollIntervalMs,
        @Value("${agent.memory.extraction-lease-seconds:60}") int extractionLeaseSeconds,
        @Value("${agent.memory.extraction-max-attempts:3}") int extractionMaxAttempts,
        @Value("${agent.memory.extraction-retry-delay-seconds:30}") int extractionRetryDelaySeconds,
        @Value("${agent.memory.extraction-request-timeout-seconds:30}") int extractionRequestTimeoutSeconds,
        @Value("${agent.memory.conflict-resolution-enabled:true}") boolean conflictResolutionEnabled,
        @Value("${agent.memory.max-pre-extraction-structured-memories:20}") int maxPreExtractionStructuredMemories,
        @Value("${agent.memory.max-pre-extraction-text-memories:8}") int maxPreExtractionTextMemories,
        @Value("${agent.memory.scene-isolation-enabled:true}") boolean sceneIsolationEnabled) {
    public boolean effectiveSceneIsolation() {
        return conflictResolutionEnabled && sceneIsolationEnabled;
    }

    public AgentMemoryProperties(int recalled, int bytes, int active, int poll, int lease, int attempts,
                                 int delay, int timeout, boolean conflict, int structured, int text) {
        this(recalled, bytes, active, poll, lease, attempts, delay, timeout, conflict, structured, text, conflict);
    }

    public AgentMemoryProperties(int recalled, int bytes, int active, int poll, int lease, int attempts,
                                 int delay, int timeout) {
        this(recalled, bytes, active, poll, lease, attempts, delay, timeout, true, 20, 8, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentMemoryProperties {
        if (maxRecalledMemories < 1 || maxRecalledBytes < 256 || maxActiveMemoriesPerUser < 1
                || extractionPollIntervalMs < 1 || extractionLeaseSeconds < 1 || extractionMaxAttempts < 1
                || extractionRetryDelaySeconds < 0 || extractionRequestTimeoutSeconds < 1
                || maxPreExtractionStructuredMemories < 1 || maxPreExtractionTextMemories < 0)
            throw new IllegalArgumentException("长期记忆配置无效");
    }
}

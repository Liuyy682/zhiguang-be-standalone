package com.tongji.agent;

import java.util.List;
import java.util.UUID;

/** 可持久化的 Agent 历史快照。 */
public record AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history,
                              PendingToolCall pendingToolCall) {

    public AgentCheckpoint {
        if (traceId == null || history == null || history.stream().anyMatch(entry -> entry == null)) {
            throw new IllegalArgumentException("Agent checkpoint 数据无效");
        }
        history = List.copyOf(history);
    }

    public record PendingToolCall(UUID taskId, AgentModel.ToolCall call) {
        public PendingToolCall {
            if (taskId == null || call == null) {
                throw new IllegalArgumentException("Agent checkpoint 待执行工具数据无效");
            }
        }
    }
}

package com.tongji.agent;

import com.tongji.agent.skill.SkillDefinition;
import java.util.List;
import java.util.UUID;

/** 可持久化的 Agent 历史快照。 */
public record AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history,
                              PendingToolCall pendingToolCall, List<String> activatedSkills,
                              Integer businessToolCallCount, Integer skillLoadCount, List<String> allowedTools) {

    public AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history, PendingToolCall pendingToolCall) {
        this(traceId, history, pendingToolCall, List.of(), null, null, null);
    }

    public AgentCheckpoint {
        if (traceId == null || history == null || history.stream().anyMatch(entry -> entry == null)) {
            throw new IllegalArgumentException("Agent checkpoint 数据无效");
        }
        history = List.copyOf(history);
        activatedSkills = activatedSkills == null ? List.of() : activatedSkills.stream().distinct().toList();
        if (activatedSkills.stream().anyMatch(name -> !SkillDefinition.validName(name))
                || businessToolCallCount != null && businessToolCallCount < 0
                || skillLoadCount != null && skillLoadCount < 0) {
            throw new IllegalArgumentException("技能或工具计数无效");
        }
        if (allowedTools != null) {
            if (allowedTools.stream().anyMatch(name -> name == null || name.isBlank())) {
                throw new IllegalArgumentException("允许的工具名称无效");
            }
            allowedTools = allowedTools.stream().distinct().toList();
        }
    }

    public record PendingToolCall(UUID taskId, AgentModel.ToolCall call) {
        public PendingToolCall {
            if (taskId == null || call == null) {
                throw new IllegalArgumentException("Agent checkpoint 待执行工具数据无效");
            }
        }
    }
}

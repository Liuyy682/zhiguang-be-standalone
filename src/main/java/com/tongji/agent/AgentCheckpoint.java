package com.tongji.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.skill.SkillDefinition;
import java.util.List;
import java.util.UUID;

/** 可持久化的 Agent 历史快照。 */
public record AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history,
                              PendingToolCall pendingToolCall, List<String> activatedSkills,
                              Integer businessToolCallCount, Integer skillLoadCount, List<String> allowedTools,
                              ConversationAnchor conversationAnchor, List<ReferencedResource> referencedResources,
                              FeedbackReportMeta feedbackReportMeta, MemorySnapshot memorySnapshot,
                              @JsonInclude(JsonInclude.Include.NON_NULL) PendingApproval pendingApproval,
                              @JsonInclude(JsonInclude.Include.NON_NULL) ProactiveContext proactiveContext) {
    public AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history,
                              PendingToolCall pendingToolCall, List<String> activatedSkills,
                              Integer businessToolCallCount, Integer skillLoadCount, List<String> allowedTools,
                              ConversationAnchor conversationAnchor, List<ReferencedResource> referencedResources,
                              FeedbackReportMeta feedbackReportMeta, MemorySnapshot memorySnapshot,
                              @JsonInclude(JsonInclude.Include.NON_NULL) PendingApproval pendingApproval) {
        this(traceId, history, pendingToolCall, activatedSkills, businessToolCallCount, skillLoadCount,
                allowedTools, conversationAnchor, referencedResources, feedbackReportMeta, memorySnapshot, pendingApproval, null);
    }
    public AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history,
                           PendingToolCall pendingToolCall, List<String> activatedSkills,
                           Integer businessToolCallCount, Integer skillLoadCount, List<String> allowedTools,
                           ConversationAnchor conversationAnchor, List<ReferencedResource> referencedResources,
                           FeedbackReportMeta feedbackReportMeta, MemorySnapshot memorySnapshot) {
        this(traceId, history, pendingToolCall, activatedSkills, businessToolCallCount, skillLoadCount,
                allowedTools, conversationAnchor, referencedResources, feedbackReportMeta, memorySnapshot, null);
    }

    public AgentCheckpoint(UUID id, List<AgentModel.HistoryEntry> history, PendingToolCall pending,
                           List<String> skills, Integer calls, Integer loads, List<String> allowed) {
        this(id, history, pending, skills, calls, loads, allowed, null, List.of(), null, null, null);
    }

    public AgentCheckpoint(UUID traceId, List<AgentModel.HistoryEntry> history, PendingToolCall pendingToolCall) {
        this(traceId, history, pendingToolCall, List.of(), null, null, null);
    }

    public AgentCheckpoint {
        if (traceId == null || history == null || history.stream().anyMatch(entry -> entry == null)) {
            throw new IllegalArgumentException("Agent checkpoint 数据无效");
        }
        if (pendingToolCall != null && pendingApproval != null) {
            throw new IllegalArgumentException("Agent checkpoint 不能同时等待后台任务和人工审批");
        }
        history = List.copyOf(history);
        referencedResources = referencedResources == null ? List.of() : List.copyOf(referencedResources);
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

    public record PendingApproval(UUID approvalId, AgentModel.ToolCall call, ObjectNode preview) {
        public PendingApproval {
            if (approvalId == null || call == null || preview == null) {
                throw new IllegalArgumentException("Agent checkpoint 待审批数据无效");
            }
            preview = preview.deepCopy();
        }
    }
}

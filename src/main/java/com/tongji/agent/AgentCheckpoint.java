package com.tongji.agent;

import com.tongji.agent.conversation.ConversationAnchor;
import com.tongji.agent.memory.MemorySnapshot;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.ReferencedResource;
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

    public static Builder builder(UUID traceId, List<AgentModel.HistoryEntry> history) {
        return new Builder(traceId, history);
    }

    public static final class Builder {
        private final UUID traceId;
        private final List<AgentModel.HistoryEntry> history;
        private PendingToolCall pendingToolCall = null;
        private List<String> activatedSkills = List.of();
        private Integer businessToolCallCount = null;
        private Integer skillLoadCount = null;
        private List<String> allowedTools = null;
        private ConversationAnchor conversationAnchor = null;
        private List<ReferencedResource> referencedResources = List.of();
        private FeedbackReportMeta feedbackReportMeta = null;
        private MemorySnapshot memorySnapshot = null;
        private PendingApproval pendingApproval = null;
        private ProactiveContext proactiveContext = null;

        private Builder(UUID traceId, List<AgentModel.HistoryEntry> history) {
            this.traceId = traceId;
            this.history = history;
        }

        public Builder pendingToolCall(PendingToolCall pendingToolCall) {
            this.pendingToolCall = pendingToolCall;
            return this;
        }

        public Builder activatedSkills(List<String> activatedSkills) {
            this.activatedSkills = activatedSkills;
            return this;
        }

        public Builder businessToolCallCount(Integer businessToolCallCount) {
            this.businessToolCallCount = businessToolCallCount;
            return this;
        }

        public Builder skillLoadCount(Integer skillLoadCount) {
            this.skillLoadCount = skillLoadCount;
            return this;
        }

        public Builder allowedTools(List<String> allowedTools) {
            this.allowedTools = allowedTools;
            return this;
        }

        public Builder conversationAnchor(ConversationAnchor conversationAnchor) {
            this.conversationAnchor = conversationAnchor;
            return this;
        }

        public Builder referencedResources(List<ReferencedResource> referencedResources) {
            this.referencedResources = referencedResources;
            return this;
        }

        public Builder feedbackReportMeta(FeedbackReportMeta feedbackReportMeta) {
            this.feedbackReportMeta = feedbackReportMeta;
            return this;
        }

        public Builder memorySnapshot(MemorySnapshot memorySnapshot) {
            this.memorySnapshot = memorySnapshot;
            return this;
        }

        public Builder pendingApproval(PendingApproval pendingApproval) {
            this.pendingApproval = pendingApproval;
            return this;
        }

        public Builder proactiveContext(ProactiveContext proactiveContext) {
            this.proactiveContext = proactiveContext;
            return this;
        }

        public AgentCheckpoint build() {
            return new AgentCheckpoint(traceId, history, pendingToolCall, activatedSkills,
                    businessToolCallCount, skillLoadCount, allowedTools, conversationAnchor,
                    referencedResources, feedbackReportMeta, memorySnapshot, pendingApproval, proactiveContext);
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

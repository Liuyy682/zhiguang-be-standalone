package com.tongji.agent.tool;

import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.ReportDeadline;
import java.util.UUID;
import java.util.List;
import java.util.Map;

/** 单次工具调用的执行权限、期限与运行来源。 */
public record ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode,
                                    ReportDeadline deadline, UUID runId, RunEvidenceAccess evidenceAccess,
                                    Map<String, List<String>> skillAccess, ConversationHistory.Access historyAccess,
                                    AgentRunState.TriggerSource triggerSource) {

    public ToolInvocationContext {
        if (triggerSource == null) throw new IllegalArgumentException("运行来源不能为空");
        if (deadline == null) throw new IllegalArgumentException("工具执行期限不能为空");
        if (mode == null) throw new IllegalArgumentException("Agent 工具运行模式不能为空");
    }

    public static Builder builder(long userId, boolean executionAllowed) {
        return new Builder(userId, executionAllowed);
    }

    public static final class Builder {
        private final long userId;
        private final boolean executionAllowed;
        private AgentRunState.Mode mode = AgentRunState.Mode.SYNC;
        private ReportDeadline deadline = ReportDeadline.unlimited();
        private UUID runId = null;
        private RunEvidenceAccess evidenceAccess = null;
        private Map<String, List<String>> skillAccess = null;
        private ConversationHistory.Access historyAccess = null;
        private AgentRunState.TriggerSource triggerSource = AgentRunState.TriggerSource.USER_CHAT;

        private Builder(long userId, boolean executionAllowed) {
            this.userId = userId;
            this.executionAllowed = executionAllowed;
        }

        public Builder mode(AgentRunState.Mode mode) {
            this.mode = mode;
            return this;
        }

        public Builder deadline(ReportDeadline deadline) {
            this.deadline = deadline;
            return this;
        }

        public Builder runId(UUID runId) {
            this.runId = runId;
            return this;
        }

        public Builder evidenceAccess(RunEvidenceAccess evidenceAccess) {
            this.evidenceAccess = evidenceAccess;
            return this;
        }

        public Builder skillAccess(Map<String, List<String>> skillAccess) {
            this.skillAccess = skillAccess;
            return this;
        }

        public Builder historyAccess(ConversationHistory.Access historyAccess) {
            this.historyAccess = historyAccess;
            return this;
        }

        public Builder triggerSource(AgentRunState.TriggerSource triggerSource) {
            this.triggerSource = triggerSource;
            return this;
        }

        public ToolInvocationContext build() {
            return new ToolInvocationContext(userId, executionAllowed, mode, deadline, runId,
                    evidenceAccess, skillAccess, historyAccess, triggerSource);
        }
    }
}

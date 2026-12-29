package com.tongji.agent.tool;

import com.tongji.agent.AgentRunState;
import com.tongji.agent.ReportDeadline;
import java.util.UUID;
import java.util.List;
import java.util.Map;

public record ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode,
                                    ReportDeadline deadline, UUID runId, RunEvidenceAccess evidenceAccess,
                                    Map<String, List<String>> skillAccess, com.tongji.agent.ConversationHistory.Access historyAccess,
                                    AgentRunState.TriggerSource triggerSource) {
    public ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode,
                                    ReportDeadline deadline, UUID runId, RunEvidenceAccess evidenceAccess,
                                    Map<String, List<String>> skillAccess, com.tongji.agent.ConversationHistory.Access historyAccess) {
        this(userId, executionAllowed, mode, deadline, runId, evidenceAccess, skillAccess, historyAccess,
                AgentRunState.TriggerSource.USER_CHAT);
    }
    public ToolInvocationContext(long userId, boolean allowed, AgentRunState.Mode mode, ReportDeadline deadline,
                                 UUID run, RunEvidenceAccess evidence, Map<String,List<String>> skills) {
        this(userId, allowed, mode, deadline, run, evidence, skills, null);
    }
    public ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode,
                                 ReportDeadline deadline, UUID runId, RunEvidenceAccess evidenceAccess) {
        this(userId, executionAllowed, mode, deadline, runId, evidenceAccess, null);
    }

    public ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode, ReportDeadline deadline) {
        this(userId, executionAllowed, mode, deadline, null, null);
    }

    public ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode) {
        this(userId, executionAllowed, mode, ReportDeadline.unlimited());
    }

    public ToolInvocationContext(long userId, boolean executionAllowed) {
        this(userId, executionAllowed, AgentRunState.Mode.SYNC);
    }

    public ToolInvocationContext {
        if (triggerSource == null) throw new IllegalArgumentException("运行来源不能为空");
        if (deadline == null) throw new IllegalArgumentException("工具执行期限不能为空");
        if (mode == null) throw new IllegalArgumentException("Agent 工具运行模式不能为空");
    }
}

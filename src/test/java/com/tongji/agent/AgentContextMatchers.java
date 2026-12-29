package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.tongji.agent.context.ContextEnvelope;

import java.util.List;
import java.util.UUID;
import com.tongji.agent.tool.ToolInvocationContext;

import static org.mockito.ArgumentMatchers.argThat;

final class AgentContextMatchers {
    private AgentContextMatchers() {}

    static ToolInvocationContext allowed(long user, UUID runId, AgentRunState.Mode mode) {
        return argThat(context -> context != null && context.userId() == user && context.executionAllowed()
                && context.mode() == mode && context.deadline() == ReportDeadline.unlimited()
                && context.runId() != null && (runId == null || runId.equals(context.runId()))
                && context.evidenceAccess() != null);
    }

    static ContextEnvelope matchingContext(String question) {
        return argThat(context -> context.question().equals(question));
    }

    static ContextEnvelope matchingContext(String question, List<? extends AgentModel.HistoryEntry> history) {
        return argThat(context -> context.question().equals(question) && context.history().equals(history));
    }
}

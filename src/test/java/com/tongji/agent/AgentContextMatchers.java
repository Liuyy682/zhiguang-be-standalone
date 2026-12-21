package com.tongji.agent;

import com.tongji.agent.context.AgentContext;

import java.util.List;

import static org.mockito.ArgumentMatchers.argThat;

final class AgentContextMatchers {
    private AgentContextMatchers() {}

    static AgentContext matchingContext(String question) {
        return argThat(context -> context.question().equals(question));
    }

    static AgentContext matchingContext(String question, List<? extends AgentModel.HistoryEntry> history) {
        return argThat(context -> context.question().equals(question) && context.history().equals(history));
    }
}

package com.tongji.agent;

import com.tongji.agent.context.ContextEnvelope;

import java.util.List;

import static org.mockito.ArgumentMatchers.argThat;

final class AgentContextMatchers {
    private AgentContextMatchers() {}

    static ContextEnvelope matchingContext(String question) {
        return argThat(context -> context.question().equals(question));
    }

    static ContextEnvelope matchingContext(String question, List<? extends AgentModel.HistoryEntry> history) {
        return argThat(context -> context.question().equals(question) && context.history().equals(history));
    }
}

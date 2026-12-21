package com.tongji.agent.context;

import com.tongji.agent.AgentModel;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;

import java.util.List;

public record AgentContext(String question, String systemPrompt, List<ToolDefinition> toolDefinitions,
                           List<AgentModel.HistoryEntry> history, int decisionCount, int remainingDecisions) {

    public AgentContext {
        toolDefinitions = List.copyOf(toolDefinitions);
        history = history.stream().map(AgentContext::copyHistoryEntry).toList();
    }

    private static AgentModel.HistoryEntry copyHistoryEntry(AgentModel.HistoryEntry entry) {
        return switch (entry) {
            case AgentModel.UserGuidance guidance -> guidance;
            case AgentModel.ToolExchange exchange -> {
                var call = exchange.toolCall();
                var observation = exchange.observation();
                yield new AgentModel.ToolExchange(
                        new AgentModel.ToolCall(call.name(), call.arguments().deepCopy()),
                        new ToolRegistry.Observation(observation.data().deepCopy(),
                                List.copyOf(observation.images()), observation.terminalAnswer(),
                                observation.authorizationRejected()));
            }
        };
    }
}

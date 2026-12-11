package com.tongji.agent;

import com.tongji.agent.tool.ToolInvocationContext;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class AgentLoop {

    private static final int MAX_DECISIONS = 4;

    private final AgentModel model;
    private final ToolRegistry toolRegistry;

    public AgentLoop(AgentModel model, ToolRegistry toolRegistry) {
        this.model = model;
        this.toolRegistry = toolRegistry;
    }

    public Result run(String message, long userId) {
        return run(message, userId, null);
    }

    public Result run(String message, long userId, AgentRunRegistry.Run run) {
        List<AgentModel.HistoryEntry> history = new ArrayList<>();

        for (int decisionNumber = 1; decisionNumber <= MAX_DECISIONS; decisionNumber++) {
            if (run != null) {
                for (AgentRunRegistry.Guidance guidance : run.drain()) {
                    history.add(new AgentModel.UserGuidance(guidance.message()));
                }
            }
            AgentModel.Decision decision = model.decide(message, history);
            if (decision instanceof AgentModel.FinalAnswer finalAnswer) {
                return new Result("completed", finalAnswer.answer());
            }

            AgentModel.ToolCall toolCall = (AgentModel.ToolCall) decision;
            Optional<ToolRegistry.Observation> observation = toolRegistry.invoke(toolCall.name(),
                    toolCall.arguments().deepCopy(),
                    new ToolInvocationContext(userId, decisionNumber < MAX_DECISIONS));
            if (observation.isEmpty()) {
                break;
            }

            if (observation.get().terminalAnswer() != null) {
                return new Result("completed", observation.get().terminalAnswer());
            }

            history.add(new AgentModel.ToolExchange(toolCall, observation.get()));
        }

        return new Result("step_limit", null);
    }

    public record Result(String status, String answer) {
    }
}

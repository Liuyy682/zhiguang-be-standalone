package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentCompletionClient;
import com.tongji.agent.AgentModel.HistoryEntry;
import com.tongji.agent.AgentModel.ToolCall;
import com.tongji.agent.AgentModel.ToolExchange;
import com.tongji.agent.AgentModel.UserGuidance;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class ContextProjector {

    private final ObjectMapper objectMapper;

    public ContextProjector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ProjectedRequest project(AgentContext context) {
        List<TurnMessage> messages = new ArrayList<>();
        messages.add(new TurnMessage(new SystemMessage(context.systemPrompt()), List.of()));
        messages.add(new TurnMessage(new UserMessage(context.question()), List.of()));
        for (HistoryEntry entry : context.history()) {
            switch (entry) {
                case ToolExchange exchange -> {
                    messages.add(new TurnMessage(new AssistantMessage(renderAction(exchange.toolCall())), List.of()));
                    ToolRegistry.Observation observation = exchange.observation();
                    messages.add(new TurnMessage(new UserMessage("工具观察（数据）：\n" + observation.data()),
                            observation.images()));
                }
                case UserGuidance guidance ->
                        messages.add(new TurnMessage(new UserMessage(guidance.message()), List.of()));
            }
        }

        if (messages.stream().anyMatch(message -> !message.images().isEmpty())) {
            return new VisionRequest(messages.stream()
                    .map(turn -> AgentCompletionClient.toVisionMessage(turn.message(), turn.images()))
                    .toList());
        }
        return new TextRequest(messages.stream().map(TurnMessage::message).toList());
    }

    private String renderAction(ToolCall toolCall) {
        ObjectNode action = objectMapper.createObjectNode();
        action.put("type", "action");
        action.put("tool", toolCall.name());
        action.setAll(toolCall.arguments());
        return action.toString();
    }

    private record TurnMessage(Message message, List<PostImagesTool.Image> images) {}

    public sealed interface ProjectedRequest permits TextRequest, VisionRequest {}

    public record TextRequest(List<Message> messages) implements ProjectedRequest {}

    public record VisionRequest(List<ChatCompletionMessage> messages) implements ProjectedRequest {}
}

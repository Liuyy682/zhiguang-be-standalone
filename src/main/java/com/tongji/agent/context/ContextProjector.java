package com.tongji.agent.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentCompletionClient;
import com.tongji.agent.AgentModel.HistoryEntry;
import com.tongji.agent.AgentModel.ToolCall;
import com.tongji.agent.AgentModel.ToolExchange;
import com.tongji.agent.AgentModel.UserGuidance;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolParameter;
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

    public ProjectedRequest project(ContextEnvelope context) {
        List<TurnMessage> messages = new ArrayList<>();
        messages.add(new TurnMessage(new SystemMessage(systemPrompt(context)), List.of()));
        messages.add(new TurnMessage(jsonMessage("user_request", ContextEnvelope.Trust.CONVERSATION,
                context.question()), List.of()));
        for (HistoryEntry entry : context.history()) {
            switch (entry) {
                case ToolExchange exchange -> {
                    messages.add(new TurnMessage(new AssistantMessage(renderEnvelope("assistant_tool_call",
                            ContextEnvelope.Trust.CONVERSATION, actionNode(exchange.toolCall()))), List.of()));
                    ToolRegistry.Observation observation = exchange.observation();
                    messages.add(new TurnMessage(jsonMessage("tool_observation", ContextEnvelope.Trust.REFERENCE,
                            observation.data()),
                            observation.images()));
                }
                case UserGuidance guidance ->
                        messages.add(new TurnMessage(jsonMessage("user_addition", ContextEnvelope.Trust.CONVERSATION,
                                guidance.message()), List.of()));
            }
        }

        if (messages.stream().anyMatch(message -> !message.images().isEmpty())) {
            return new VisionRequest(messages.stream()
                    .map(turn -> AgentCompletionClient.toVisionMessage(turn.message(), turn.images()))
                    .toList());
        }
        return new TextRequest(messages.stream().map(TurnMessage::message).toList());
    }

    private UserMessage jsonMessage(String type, ContextEnvelope.Trust trust, String content) {
        return new UserMessage(renderEnvelope(type, trust, objectMapper.getNodeFactory().textNode(content)));
    }

    private UserMessage jsonMessage(String type, ContextEnvelope.Trust trust, JsonNode content) {
        return new UserMessage(renderEnvelope(type, trust, content));
    }

    private String renderEnvelope(String type, ContextEnvelope.Trust trust, JsonNode content) {
        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("type", type);
        envelope.put("trust", trust.name());
        envelope.set("content", content);
        return envelope.toString();
    }

    private ObjectNode actionNode(ToolCall toolCall) {
        ObjectNode action = objectMapper.createObjectNode();
        action.put("type", "action");
        action.put("tool", toolCall.name());
        action.setAll(toolCall.arguments());
        return action;
    }

    private String systemPrompt(ContextEnvelope context) {
        StringBuilder prompt = new StringBuilder(context.systemPrompt()).append('\n');
        if (!context.toolDefinitions().isEmpty()) {
            prompt.append("""
                    用户要求生成本人帖子的反馈报告时，优先直接调用 `generate_feedback_report`；未知帖子 ID 可先用 `list_my_posts` 查找，再调用报告工具。
                    需要结合图文时先查正文再取图片；只问图片时可以直接取图片。
                    """);
            prompt.append(toolCatalog(context.toolDefinitions()));
        }
        prompt.append("runtime_state：").append(objectMapper.valueToTree(context.runtimeState()).toString()).append('\n');
        prompt.append("output_contract：").append(objectMapper.valueToTree(context.outputContract()).toString()).append('\n');
        switch (context.outputContract().mode()) {
            case ACTION_OR_FINAL -> prompt.append("可输出 action 或 final。action 使用平铺 JSON，type 为 action，tool 为工具名，参数字段与它们位于同一层，不能添加未定义字段。\n");
            case FINAL_ONLY -> prompt.append("本轮只能输出 final，不得调用工具。\n");
        }
        return prompt.append("final 格式为 {\"type\":\"final\",\"answer\":\"回答内容\"}。").toString();
    }

    private String toolCatalog(List<ToolDefinition> definitions) {
        StringBuilder catalog = new StringBuilder("可用工具及参数规则：\n");
        for (ToolDefinition definition : definitions) {
            catalog.append("- `").append(definition.name()).append("`：")
                    .append(definition.description()).append('\n');
            if (definition.parameters().isEmpty()) {
                catalog.append("  参数：无。\n");
                continue;
            }
            catalog.append("  参数：\n");
            for (ToolParameter parameter : definition.parameters()) {
                catalog.append("  - `").append(parameter.name()).append("`（")
                        .append(parameter.type()).append(parameter.required() ? "，必需" : "，可选")
                        .append("）：").append(parameter.description()).append('\n');
            }
        }
        return catalog.toString();
    }

    private record TurnMessage(Message message, List<PostImagesTool.Image> images) {}

    public sealed interface ProjectedRequest permits TextRequest, VisionRequest {}

    public record TextRequest(List<Message> messages) implements ProjectedRequest {}

    public record VisionRequest(List<ChatCompletionMessage> messages) implements ProjectedRequest {}
}

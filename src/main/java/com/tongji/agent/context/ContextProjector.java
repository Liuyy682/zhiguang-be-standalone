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

    ObjectMapper mapper() { return objectMapper; }

    public long measureProjectedTextBytes(ContextEnvelope context) {
        return switch (project(context)) {
            case TextRequest text -> text.messages().stream().mapToLong(m -> bytes(m.getText()))
                    .reduce(0L, Math::addExact);
            case VisionRequest vision -> vision.messages().stream().mapToLong(m -> contentBytes(m.rawContent()))
                    .reduce(0L, Math::addExact);
        };
    }

    private static long contentBytes(Object content) {
        if (content instanceof String text) return bytes(text);
        long total = 0;
        for (Object block : (List<?>) content) {
            var fields = (java.util.Map<?, ?>) block;
            if ("text".equals(fields.get("type"))) total = Math.addExact(total, bytes((String) fields.get("text")));
        }
        return total;
    }

    private static long bytes(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    public ProjectedRequest project(ContextEnvelope context) {
        List<TurnMessage> messages = new ArrayList<>();
        StringBuilder prompt = new StringBuilder();
        for (var part : context.parts()) {
            switch (part.payload()) {
                case ContextEnvelope.SystemPrompt system -> prompt.append(system.text()).append('\n');
                case ContextEnvelope.ToolCatalog catalog -> {
                    catalog.guidelines().forEach(line -> prompt.append(line).append('\n'));
                    prompt.append(toolCatalog(catalog.tools()));
                }
                case ContextEnvelope.SkillCatalog catalog -> {
                    if (!catalog.skills().isEmpty()) {
                        prompt.append("可用技能目录（CAPABILITY）\n");
                        for (var skill : catalog.skills()) {
                            prompt.append(skill.name()).append(skill.activated() ? " 已激活 " : " 未激活 ")
                                    .append(skill.description()).append('\n');
                        }
                    }
                    if (!catalog.activeGuides().isEmpty()) {
                        prompt.append("已激活技能操作说明（CAPABILITY）\n");
                        for (var guide : catalog.activeGuides()) {
                            prompt.append(guide.name()).append('\n').append(guide.instructions()).append('\n');
                        }
                    }
                }
                case ContextEnvelope.CurrentContext current -> appendConversation(messages, current);
                case ContextEnvelope.RuntimeState runtime ->
                        prompt.append("runtime_state：").append(objectMapper.valueToTree(runtime).toString()).append('\n');
                case ContextEnvelope.OutputContract contract -> appendContract(prompt, contract);
            }
        }
        messages.addFirst(new TurnMessage(new SystemMessage(prompt.toString()), List.of()));
        if (messages.stream().anyMatch(message -> !message.images().isEmpty())) {
            return new VisionRequest(messages.stream()
                    .map(turn -> AgentCompletionClient.toVisionMessage(turn.message(), turn.images()))
                    .toList());
        }
        return new TextRequest(messages.stream().map(TurnMessage::message).toList());
    }

    private void appendConversation(List<TurnMessage> messages, ContextEnvelope.CurrentContext context) {
        messages.add(new TurnMessage(jsonMessage("user_request", ContextEnvelope.Trust.CONVERSATION,
                context.question()), List.of()));
        for (HistoryEntry entry : context.historyView()) {
            switch (entry) {
                case ToolExchange exchange -> {
                    messages.add(new TurnMessage(new AssistantMessage(actionNode(exchange.toolCall()).toString()), List.of()));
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

    private void appendContract(StringBuilder prompt, ContextEnvelope.OutputContract contract) {
        prompt.append("output_contract：").append(objectMapper.valueToTree(contract).toString()).append('\n');
        switch (contract.mode()) {
            case ACTION_OR_FINAL -> prompt.append("可输出 action 或 final。action 使用平铺 JSON，type 为 action，tool 为工具名，参数字段与它们位于同一层，不能添加未定义字段。\n");
            case FINAL_ONLY -> prompt.append("本轮只能输出 final，不得调用工具。\n");
        }
        prompt.append("final 格式为 {\"type\":\"final\",\"answer\":\"回答内容\"}。");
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

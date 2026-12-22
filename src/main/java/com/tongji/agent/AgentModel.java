package com.tongji.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.context.ContextProjector;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.stereotype.Component;

@Component
public class AgentModel {

    private static final String VISION_FAILURE_ANSWER =
            "图片服务未能处理本次请求，无法确认图片内容。你可以指定图号后重试。";

    private final AgentCompletionClient completionClient;
    private final ContextProjector projector;
    private final ObjectReader decisionReader;

    public AgentModel(AgentCompletionClient completionClient, ObjectMapper objectMapper, ContextProjector projector) {
        this.completionClient = completionClient;
        this.projector = projector;
        this.decisionReader = objectMapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    public Decision decide(ContextEnvelope context) {
        var request = projector.project(context);
        final String content;
        try {
            content = switch (request) {
                case ContextProjector.TextRequest text -> completionClient.completeText(text.messages());
                case ContextProjector.VisionRequest vision -> completionClient.completeVision(vision.messages());
            };
        } catch (AgentVisionClient.VisionRequestException exception) {
            return new FinalAnswer(VISION_FAILURE_ANSWER);
        }

        ObjectNode decision = readDecision(content);
        String type = requireText(decision, "type");
        if ("final".equals(type) && decision.size() == 2) {
            return new FinalAnswer(requireText(decision, "answer"));
        }
        if (!"action".equals(type)) {
            throw invalidDecision();
        }

        String toolName = requireText(decision, "tool");
        decision.remove("type");
        decision.remove("tool");
        return new ToolCall(toolName, decision);
    }

    private ObjectNode readDecision(String content) {
        if (content == null || content.isBlank()) {
            throw invalidDecision();
        }
        try {
            JsonNode decision = decisionReader.readTree(content);
            if (!(decision instanceof ObjectNode object)) {
                throw invalidDecision();
            }
            return object;
        } catch (JsonProcessingException exception) {
            // Jackson 的异常可能包含模型输出，避免写入全局异常日志。
            throw invalidDecision();
        }
    }

    private static String requireText(JsonNode decision, String field) {
        JsonNode value = decision.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw invalidDecision();
        }
        return value.textValue();
    }

    private static IllegalStateException invalidDecision() {
        return new IllegalStateException("模型返回了无效的 Agent 决策");
    }

    public sealed interface Decision permits FinalAnswer, ToolCall {
    }

    public record FinalAnswer(String answer) implements Decision {
    }

    public record ToolCall(String name, ObjectNode arguments) implements Decision {
        public ToolCall {
            if (name == null || name.isBlank() || arguments == null) {
                throw new IllegalArgumentException("Agent 工具调用数据无效");
            }
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ToolExchange.class, name = "tool_exchange"),
            @JsonSubTypes.Type(value = UserGuidance.class, name = "user_guidance")
    })
    public sealed interface HistoryEntry permits ToolExchange, UserGuidance {
    }

    public record ToolExchange(ToolCall toolCall, ToolRegistry.Observation observation) implements HistoryEntry {
        public ToolExchange {
            if (toolCall == null || observation == null || observation.data() == null
                    || observation.images() == null
                    || observation.images().stream().anyMatch(image -> image == null
                    || image.index() < 0 || image.url() == null || image.url().isBlank())) {
                throw new IllegalArgumentException("Agent 工具历史数据无效");
            }
        }
    }

    public record UserGuidance(String message) implements HistoryEntry {
        public UserGuidance {
            if (message == null) {
                throw new IllegalArgumentException("Agent 用户指示数据无效");
            }
        }
    }
}

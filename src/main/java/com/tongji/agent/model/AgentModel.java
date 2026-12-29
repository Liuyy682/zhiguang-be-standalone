package com.tongji.agent.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonInclude;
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

    public record UsageMetrics(Integer promptTokens, Integer completionTokens, Integer cachedPromptTokens) {
        static UsageMetrics from(JsonNode usage) {
            Integer hit = tokens(usage.path("prompt_cache_hit_tokens"));
            return new UsageMetrics(tokens(usage.path("prompt_tokens")), tokens(usage.path("completion_tokens")),
                    hit != null ? hit : tokens(usage.path("prompt_tokens_details").path("cached_tokens")));
        }

        private static Integer tokens(JsonNode node) {
            return node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0 ? node.intValue() : null;
        }
    }

    public record DecisionOutcome(Decision decision, UsageMetrics usage) {}

    public DecisionOutcome decide(ContextEnvelope context) {
        var request = projector.project(context);
        UsageMetrics usage = new UsageMetrics(null, null, null);
        try {
            var response = completionClient.complete(request);
            if (response != null) usage = UsageMetrics.from(response.path("usage"));
            var choices = response == null ? null : response.path("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()
                    || "content_filter".equals(choices.path(0).path("finish_reason").textValue())) {
                if (request.hasImages()) throw new AgentVisionClient.VisionRequestException();
                throw invalidDecision();
            }
            return new DecisionOutcome(parse(choices.get(0)), usage);
        } catch (AgentVisionClient.VisionRequestException failure) {
            return new DecisionOutcome(new FinalAnswer(VISION_FAILURE_ANSWER), usage);
        }
    }

    private Decision parse(JsonNode choice) {
        String reason = requireText(choice, "finish_reason");
        if ("length".equals(reason)) throw new IllegalStateException("模型输出被截断");
        var message = choice.path("message");
        var calls = message.path("tool_calls");
        if (!calls.isMissingNode() && !calls.isNull() && !calls.isArray()) throw invalidDecision();
        if (calls.isEmpty()) {
            if (!"stop".equals(reason)) throw invalidDecision();
            return new FinalAnswer(requireText(message, "content"));
        }
        if (!"tool_calls".equals(reason) || calls.size() != 1) throw invalidDecision();
        var call = calls.get(0);
        String id = requireText(call, "id");
        if (id.length() > 128 || call.has("type") && !"function".equals(call.path("type").textValue())) {
            throw invalidDecision();
        }
        var function = call.path("function");
        String name = requireText(function, "name");
        String arguments = requireText(function, "arguments");
        try {
            JsonNode parsed = decisionReader.readTree(arguments);
            if (!(parsed instanceof ObjectNode object)) throw invalidDecision();
            return new ToolCall(id, name, object);
        } catch (JsonProcessingException failure) {
            // 解析异常可能包含原始模型输出。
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

    public record ToolCall(@JsonInclude(JsonInclude.Include.NON_NULL) String callId,
                           String name, ObjectNode arguments) implements Decision {
        public ToolCall(String name, ObjectNode arguments) {
            this(null, name, arguments);
        }

        public ToolCall {
            if (name == null || name.isBlank() || arguments == null
                    || callId != null && (callId.isBlank() || callId.length() > 128)) {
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

    public record UserGuidance(String message,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Long createdAtEpochMs) implements HistoryEntry {
        public UserGuidance(String message) {
            this(message, null);
        }

        public UserGuidance {
            if (message == null) {
                throw new IllegalArgumentException("Agent 用户指示数据无效");
            }
            if (createdAtEpochMs != null && createdAtEpochMs < 0) {
                throw new IllegalArgumentException("Agent 用户指示时间无效");
            }
        }
    }
}

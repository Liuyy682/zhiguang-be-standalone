package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentModel;
import com.tongji.agent.AgentRunState;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class ToolRegistry {

    private final Map<String, AgentTool<?, ?>> toolsByName;
    private final List<ToolDefinition> definitions;
    private final ObjectMapper objectMapper;

    public ToolRegistry(List<AgentTool<?, ?>> tools, ObjectMapper objectMapper) {
        Map<String, AgentTool<?, ?>> registeredTools = new LinkedHashMap<>();
        List<ToolDefinition> registeredDefinitions = new ArrayList<>(tools.size());
        for (AgentTool<?, ?> tool : tools) {
            Objects.requireNonNull(tool, "Agent 工具不能为空");
            ToolDefinition definition = Objects.requireNonNull(tool.definition(), "Agent 工具定义不能为空");
            if (registeredTools.putIfAbsent(definition.name(), tool) != null) {
                throw new IllegalStateException("Agent 工具名称重复：" + definition.name());
            }
            registeredDefinitions.add(definition);
        }

        this.toolsByName = Map.copyOf(registeredTools);
        this.definitions = List.copyOf(registeredDefinitions);
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    public List<ToolDefinition> definitions() {
        return definitions;
    }

    /** 执行次数已用完且调用参数有效时返回空值。 */
    public Optional<ToolResult> invoke(String toolName, ObjectNode rawArgs, ToolInvocationContext context) {
        return invoke(toolName, rawArgs, context, List.of());
    }

    /** 同步执行以外可传入本次运行的历史，用于复用已生成的帖子反馈报告。 */
    public Optional<ToolResult> invoke(String toolName, ObjectNode rawArgs, ToolInvocationContext context,
                                       List<AgentModel.HistoryEntry> history) {
        AgentTool<?, ?> tool = toolsByName.get(toolName);
        if (tool == null) {
            throw invalidDecision();
        }
        return invokeRegistered(toolName, tool, rawArgs, context, history);
    }

    /** 将数据库中的后台工具原始 Observation JSON 校验并恢复为标准完成结果。 */
    public ToolResult.Completed restoreBackgroundResult(String toolName, ObjectNode result) {
        if (!(toolsByName.get(toolName) instanceof GenerateFeedbackReportTool tool) || result == null) {
            throw invalidBackgroundResult();
        }
        String postId = result.path("postId").textValue();
        String status = result.path("status").textValue();
        String report = result.path("report").textValue();
        if (postId == null || !postId.matches("[1-9][0-9]{0,18}")
                || !("ok".equals(status) || "degraded".equals(status) || "unavailable".equals(status))
                || report == null || report.isBlank()) {
            throw invalidBackgroundResult();
        }
        if (result.has("commentIds") && !result.get("commentIds").isArray()) throw invalidBackgroundResult();
        var ids = new java.util.ArrayList<String>();
        for (var id : result.path("commentIds")) {
            if (!id.asText().matches("[1-9][0-9]{0,18}") || id.asLong() <= 0) throw invalidBackgroundResult();
            ids.add(id.asText());
        }
        var observation = new GenerateFeedbackReportTool.Observation(postId, status, report, ids);
        return completed(toolName, tool, observation, status.equals("unavailable"));
    }

    private <A, R extends Record> Optional<ToolResult> invokeRegistered(
            String toolName,
            AgentTool<A, R> tool,
            ObjectNode rawArgs,
            ToolInvocationContext context,
            List<AgentModel.HistoryEntry> history) {
        A arguments = tool.parseArguments(rawArgs).orElseThrow(ToolRegistry::invalidDecision);
        if (!context.executionAllowed()) {
            return Optional.empty();
        }

        Optional<R> rejection = Objects.requireNonNull(
                tool.authorizationRejection(arguments, context), "Agent 工具授权结果不能为空");
        if (rejection.isPresent()) {
            return Optional.of(completed(toolName, tool, rejection.get(), true));
        }
        if (context.mode() == AgentRunState.Mode.ASYNC
                && tool instanceof GenerateFeedbackReportTool
                && arguments instanceof GenerateFeedbackReportTool.Arguments requested) {
            Optional<ToolResult.Completed> previous = reusableReport(requested, history);
            if (previous.isPresent()) return Optional.of(previous.get());
        }
        if (context.mode() == AgentRunState.Mode.ASYNC && tool.supportsBackgroundExecution()) {
            return Optional.of(new ToolResult.Pending(UUID.randomUUID()));
        }
        R observation = tool.execute(arguments, context);

        var result = completed(toolName, tool, observation, false);
        if (observation instanceof ReadHistoryTool.Page page) {
            return Optional.of(new ToolResult.Completed(new Observation(result.observation().data(), List.of(),
                    null, !"ok".equals(page.status()), page.refs())));
        }
        if (observation instanceof ReadResultTool.Observation page) {
            return Optional.of(new ToolResult.Completed(new Observation(result.observation().data(), List.of(),
                    null, "unavailable".equals(page.status()), context.evidenceAccess().references(page.resultId()))));
        }
        return Optional.of(result);
    }

    private static Optional<ToolResult.Completed> reusableReport(
            GenerateFeedbackReportTool.Arguments requested, List<AgentModel.HistoryEntry> history) {
        String postId = Long.toString(requested.postId());
        for (var entry : history) {
            if (!(entry instanceof AgentModel.ToolExchange exchange)
                    || !"generate_feedback_report".equals(exchange.toolCall().name())) continue;
            var observation = exchange.observation();
            var data = observation.data();
            String status = data.path("status").textValue();
            if (!observation.authorizationRejected() && postId.equals(data.path("postId").textValue())
                    && ("ok".equals(status) || "degraded".equals(status))) {
                // 复用时交还模型结合新指令推理，不直接交付旧报告。
                return Optional.of(new ToolResult.Completed(new Observation(data.deepCopy(), observation.images())));
            }
        }
        return Optional.empty();
    }

    private <R extends Record> ToolResult.Completed completed(String toolName, AgentTool<?, R> tool,
                                                               R observation, boolean authorizationRejected) {
        JsonNode result = objectMapper.valueToTree(observation);
        if (!(result instanceof ObjectNode payload)) {
            throw new IllegalStateException("Agent 工具必须返回对象观察结果");
        }
        payload.put("tool", toolName);
        List<PostImagesTool.Image> images = observation instanceof PostImagesTool.Observation postImages
                ? postImages.images() : List.of();
        return new ToolResult.Completed(new Observation(payload, images, tool.terminalAnswer(observation),
                authorizationRejected));
    }

    private static IllegalStateException invalidDecision() {
        return new IllegalStateException("模型返回了无效的 Agent 决策");
    }

    private static IllegalArgumentException invalidBackgroundResult() {
        return new IllegalArgumentException("Agent 后台工具结果无效");
    }

    public record Observation(ObjectNode data, List<PostImagesTool.Image> images, String terminalAnswer,
                              boolean authorizationRejected, List<com.tongji.agent.ReferencedResource> references) {
        public Observation {
            references = references == null ? List.of() : List.copyOf(references);
        }
        public Observation(ObjectNode data, List<PostImagesTool.Image> images, String answer, boolean rejected) {
            this(data, images, answer, rejected, List.of());
        }
        public Observation(ObjectNode data, List<PostImagesTool.Image> images) {
            this(data, images, null, false);
        }
    }
}

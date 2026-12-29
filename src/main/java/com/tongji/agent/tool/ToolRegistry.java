package com.tongji.agent.tool;

import com.tongji.agent.ReferencedResource;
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
        var ids = new ArrayList<String>();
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

        if (tool.requiresApproval() && context.triggerSource() != AgentRunState.TriggerSource.USER_CHAT) {
            var payload = objectMapper.createObjectNode().put("tool", toolName).put("status", "unavailable");
            return Optional.of(new ToolResult.Completed(Observation.builder(payload).authorizationRejected(true).build()));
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
        if (tool.requiresApproval()) {
            if (context.mode() != AgentRunState.Mode.ASYNC) {
                ObjectNode payload = objectMapper.createObjectNode()
                        .put("tool", toolName)
                        .put("status", "unavailable")
                        .put("message", "该写入操作仅支持在异步运行中经用户确认后执行");
                return Optional.of(new ToolResult.Completed(Observation.builder(payload).authorizationRejected(true).build()));
            }
            ObjectNode preview = Objects.requireNonNull(
                    tool.approvalPreview(arguments, context, objectMapper), "Agent 工具审批预览不能为空");
            return Optional.of(new ToolResult.ApprovalRequired(UUID.randomUUID(), preview));
        }
        R observation = tool.execute(arguments, context);

        var result = completed(toolName, tool, observation, false);
        if (observation instanceof ReadHistoryTool.Page page) {
            return Optional.of(new ToolResult.Completed(Observation.builder(result.observation().data())
                    .authorizationRejected(!"ok".equals(page.status()))
                    .references(page.refs()).build()));
        }
        if (observation instanceof ReadResultTool.Observation page) {
            return Optional.of(new ToolResult.Completed(Observation.builder(result.observation().data())
                    .authorizationRejected("unavailable".equals(page.status()))
                    .references(context.evidenceAccess().references(page.resultId())).build()));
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
                return Optional.of(new ToolResult.Completed(Observation.builder(data.deepCopy())
                        .images(observation.images()).build()));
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
        return new ToolResult.Completed(Observation.builder(payload)
                .images(images)
                .terminalAnswer(tool.terminalAnswer(observation))
                .authorizationRejected(authorizationRejected).build());
    }

    private static IllegalStateException invalidDecision() {
        return new IllegalStateException("模型返回了无效的 Agent 决策");
    }

    private static IllegalArgumentException invalidBackgroundResult() {
        return new IllegalArgumentException("Agent 后台工具结果无效");
    }

    /** 执行已获用户批准的写入工具；若用户修改了参数，会在校验后使用修改值并保留原工具调用不变。 */
    public ApprovalExecution executeApproved(String toolName, ObjectNode originalArgs, ObjectNode modifiedArgs,
                                             ToolInvocationContext context) {
        AgentTool<?, ?> tool = toolsByName.get(toolName);
        if (tool == null || !tool.requiresApproval()) {
            throw new IllegalArgumentException("不支持人工审批执行的工具：" + toolName);
        }
        return executeApprovedRegistered(toolName, tool, originalArgs, modifiedArgs, context);
    }

    private <A, R extends Record> ApprovalExecution executeApprovedRegistered(
            String toolName,
            AgentTool<A, R> tool,
            ObjectNode originalArgs,
            ObjectNode modifiedArgs,
            ToolInvocationContext context) {
        A original = tool.parseArguments(originalArgs)
                .orElseThrow(() -> new InvalidApprovalArgumentsException("原始审批参数无效"));
        A effective = original;
        ObjectNode effectiveJson = originalArgs.deepCopy();
        boolean modified = modifiedArgs != null;
        if (modified) {
            effective = tool.parseArguments(modifiedArgs)
                    .orElseThrow(() -> new InvalidApprovalArgumentsException("修改后的参数不符合工具约束"));
            if (!tool.allowsArgumentModification(original, effective)) {
                throw new InvalidApprovalArgumentsException("不允许修改受保护的目标参数");
            }
            effectiveJson = modifiedArgs.deepCopy();
        }
        Optional<R> rejection = Objects.requireNonNull(
                tool.authorizationRejection(effective, context), "Agent 工具授权结果不能为空");
        if (rejection.isPresent()) {
            Observation obs = completed(toolName, tool, rejection.get(), true).observation();
            if (modified) obs.data().put("modifiedByUser", true);
            return new ApprovalExecution(false, effectiveJson, obs, "执行前权限复查未通过");
        }
        R observation = tool.execute(effective, context);
        Observation obs = completed(toolName, tool, observation, false).observation();
        if (modified) obs.data().put("modifiedByUser", true);
        return new ApprovalExecution(true, effectiveJson, obs, null);
    }

    public Observation rejectedApprovalObservation(String toolName, String reason) {
        ObjectNode payload = objectMapper.createObjectNode()
                .put("tool", toolName)
                .put("status", "rejected_by_user")
                .put("message", "用户已拒绝执行该写入操作");
        if (reason != null && !reason.isBlank()) {
            payload.put("reason", reason);
        }
        return Observation.builder(payload).build();
    }

    public Observation expiredApprovalObservation(String toolName) {
        ObjectNode payload = objectMapper.createObjectNode()
                .put("tool", toolName)
                .put("status", "approval_expired")
                .put("message", "写入确认已超时，未执行任何修改");
        return Observation.builder(payload).build();
    }

    public record ApprovalExecution(boolean executed, ObjectNode effectiveArguments,
                                    Observation observation, String failureMessage) {
        public ApprovalExecution {
            if (effectiveArguments != null) effectiveArguments = effectiveArguments.deepCopy();
        }
    }

    public static final class InvalidApprovalArgumentsException extends IllegalArgumentException {
        public InvalidApprovalArgumentsException(String message) {
            super(message);
        }
    }

    /** 工具执行后的模型可见数据及交付、授权信息。 */
    public record Observation(ObjectNode data, List<PostImagesTool.Image> images, String terminalAnswer,
                              boolean authorizationRejected, List<ReferencedResource> references) {
        public Observation {
            references = references == null ? List.of() : List.copyOf(references);
        }

        public static Builder builder(ObjectNode data) {
            return new Builder(data);
        }

        public static final class Builder {
            private final ObjectNode data;
            private List<PostImagesTool.Image> images = List.of();
            private String terminalAnswer = null;
            private boolean authorizationRejected = false;
            private List<ReferencedResource> references = List.of();

            private Builder(ObjectNode data) {
                this.data = data;
            }

            public Builder images(List<PostImagesTool.Image> images) {
                this.images = images;
                return this;
            }

            public Builder terminalAnswer(String terminalAnswer) {
                this.terminalAnswer = terminalAnswer;
                return this;
            }

            public Builder authorizationRejected(boolean authorizationRejected) {
                this.authorizationRejected = authorizationRejected;
                return this;
            }

            public Builder references(List<ReferencedResource> references) {
                this.references = references;
                return this;
            }

            public Observation build() {
                return new Observation(data, images, terminalAnswer, authorizationRejected, references);
            }
        }
    }
}

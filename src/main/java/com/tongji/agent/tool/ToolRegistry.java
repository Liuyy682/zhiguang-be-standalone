package com.tongji.agent.tool;

import com.tongji.agent.AgentRunState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
        AgentTool<?, ?> tool = toolsByName.get(toolName);
        if (tool == null) {
            throw invalidDecision();
        }
        return invokeRegistered(toolName, tool, rawArgs, context);
    }

    private <A, R extends Record> Optional<ToolResult> invokeRegistered(
            String toolName,
            AgentTool<A, R> tool,
            ObjectNode rawArgs,
            ToolInvocationContext context) {
        A arguments = tool.parseArguments(rawArgs).orElseThrow(ToolRegistry::invalidDecision);
        if (!context.executionAllowed()) {
            return Optional.empty();
        }

        Optional<R> rejection = Objects.requireNonNull(
                tool.authorizationRejection(arguments, context), "Agent 工具授权结果不能为空");
        if (rejection.isPresent()) {
            return Optional.of(completed(toolName, tool, rejection.get(), true));
        }
        if (context.mode() == AgentRunState.Mode.ASYNC && tool.supportsBackgroundExecution()) {
            return Optional.of(new ToolResult.Pending(UUID.randomUUID()));
        }
        R observation = tool.execute(arguments, context);

        return Optional.of(completed(toolName, tool, observation, false));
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

    public record Observation(ObjectNode data, List<PostImagesTool.Image> images, String terminalAnswer,
                              boolean authorizationRejected) {
        public Observation(ObjectNode data, List<PostImagesTool.Image> images) {
            this(data, images, null, false);
        }
    }
}

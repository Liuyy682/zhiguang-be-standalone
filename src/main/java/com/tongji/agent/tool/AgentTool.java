package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Optional;

public interface AgentTool<A, R extends Record> {

    ToolDefinition definition();

    /** 参数不符合工具定义时返回空值。 */
    Optional<A> parseArguments(ObjectNode rawArgs);

    /** 允许执行时返回空值，拒绝执行时返回可提供给模型的结果。 */
    Optional<R> authorizationRejection(A arguments, ToolInvocationContext context);

    R execute(A arguments, ToolInvocationContext context);

    /** 返回非空文本时，调用方应将其作为本轮最终答案直接交付。 */
    default String terminalAnswer(R observation) {
        return null;
    }

    default boolean supportsBackgroundExecution() {
        return false;
    }

    default boolean requiresApproval() {
        return definition().requiresApproval();
    }

    default ObjectNode approvalPreview(A arguments, ToolInvocationContext context, ObjectMapper mapper) {
        return mapper.createObjectNode();
    }

    default boolean allowsArgumentModification(A original, A modified) {
        return true;
    }
}

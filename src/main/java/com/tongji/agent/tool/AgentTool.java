package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.ReferencedResource;

import java.util.List;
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

    record RestoredBackgroundObservation<R extends Record>(R observation, boolean authorizationRejected) {}

    default List<PostImagesTool.Image> extractImages(R observation) {
        return List.of();
    }

    default List<ReferencedResource> extractReferences(R observation, ToolInvocationContext context) {
        return List.of();
    }

    default boolean isObservationRejected(R observation) {
        return false;
    }

    default Optional<ToolRegistry.Observation> findReusableObservation(A arguments, List<AgentModel.HistoryEntry> history) {
        return Optional.empty();
    }

    default Optional<RestoredBackgroundObservation<R>> restoreBackgroundObservation(ObjectNode rawResult) {
        return Optional.empty();
    }
}

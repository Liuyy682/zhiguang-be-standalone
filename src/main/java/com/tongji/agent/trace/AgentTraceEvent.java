package com.tongji.agent.trace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.AgentModel;
import com.tongji.agent.context.ContextEnvelope;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record AgentTraceEvent(
        UUID traceId,
        UUID runId,
        int step,
        Type type,
        Instant timestamp,
        Long durationMs,
        String toolName,
        Outcome outcome,
        Integer guidanceCount,
        String errorType,
        List<PayloadSize> payloadSizes,
        Integer totalPayloadBytes,
        Integer imageCount) {

    public AgentTraceEvent(UUID traceId, UUID runId, int step, Type type, Instant timestamp,
                           Long durationMs, String toolName, Outcome outcome, Integer guidanceCount,
                           String errorType) {
        this(traceId, runId, step, type, timestamp, durationMs, toolName, outcome, guidanceCount,
                errorType, List.of(), null, null);
    }

    private static final ObjectMapper CONTEXT_MAPPER = new ObjectMapper();

    public static AgentTraceEvent contextBuilt(UUID traceId, UUID runId, int step, ContextEnvelope envelope) {
        List<PayloadSize> sizes = new ArrayList<>();
        int totalBytes = 0;
        for (ContextEnvelope.Part part : envelope.parts()) {
            try {
                int bytes = CONTEXT_MAPPER.writeValueAsBytes(part.payload()).length;
                sizes.add(new PayloadSize(part.slot().key(), bytes));
                totalBytes += bytes;
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Agent 上下文载荷无法序列化", exception);
            }
        }
        int images = (int) envelope.history().stream()
                .filter(AgentModel.ToolExchange.class::isInstance)
                .map(AgentModel.ToolExchange.class::cast)
                .mapToLong(exchange -> exchange.observation().images().size())
                .sum();
        return new AgentTraceEvent(traceId, runId, step, Type.CONTEXT_BUILT, Instant.now(), null, null, null,
                null, null, sizes, totalBytes, images);
    }

    public AgentTraceEvent {
        payloadSizes = payloadSizes == null ? List.of() : List.copyOf(payloadSizes);
    }

    public record PayloadSize(String name, int bytes) {
    }

    public enum Type {
        RUN_STARTED,
        RUN_RESUMED,
        CONTEXT_BUILT,
        GUIDANCE_APPLIED,
        MODEL_STARTED,
        MODEL_COMPLETED,
        MODEL_FAILED,
        TOOL_STARTED,
        TOOL_COMPLETED,
        TOOL_PENDING,
        TOOL_FAILED,
        RUN_COMPLETED,
        RUN_STEP_LIMIT,
        RUN_WAITING_TASK,
        RUN_FAILED
    }

    public enum Outcome {
        FINAL_ANSWER,
        TOOL_CALL,
        EXECUTED,
        REJECTED,
        STEP_LIMIT,
        TERMINAL_ANSWER,
        PENDING
    }
}

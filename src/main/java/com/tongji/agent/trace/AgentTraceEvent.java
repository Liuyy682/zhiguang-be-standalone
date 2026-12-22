package com.tongji.agent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.agent.context.ContextEnvelope;

import java.time.Instant;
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

    private static final ObjectMapper CONTEXT_MAPPER = JsonMapper.builder().findAndAddModules().build();

    public static AgentTraceEvent contextBuilt(UUID traceId, UUID runId, int step, ContextEnvelope envelope) {
        var sizes = envelope.measurePayloadSizes(CONTEXT_MAPPER).stream()
                .map(size -> new PayloadSize(size.slotKey(), size.bytes())).toList();
        int totalBytes = sizes.stream().mapToInt(PayloadSize::bytes).sum();
        return new AgentTraceEvent(traceId, runId, step, Type.CONTEXT_BUILT, Instant.now(), null, null, null,
                null, null, sizes, totalBytes, envelope.imageCount());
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

package com.tongji.agent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.context.ContextBudgetExceededException;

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
        Long totalPayloadBytes,
        Integer imageCount,
        ContextEnvelope.BudgetSummary budgetSummary,
        Integer promptTokens,
        Integer completionTokens,
        Integer cachedPromptTokens) {

    public AgentTraceEvent(UUID traceId, UUID runId, int step, Type type, Instant timestamp,
                           Long durationMs, String toolName, Outcome outcome, Integer guidanceCount,
                           String errorType, List<PayloadSize> sizes, Integer total, Integer images) {
        this(traceId, runId, step, type, timestamp, durationMs, toolName, outcome, guidanceCount,
                errorType, sizes, total == null ? null : total.longValue(), images, null, null, null, null);
    }

    public AgentTraceEvent(UUID traceId, UUID runId, int step, Type type, Instant timestamp,
                           Long durationMs, String toolName, Outcome outcome, Integer guidanceCount,
                           String errorType) {
        this(traceId, runId, step, type, timestamp, durationMs, toolName, outcome, guidanceCount,
                errorType, List.of(), null, null);
    }

    private static final ObjectMapper CONTEXT_MAPPER = JsonMapper.builder().findAndAddModules().build();

    public static AgentTraceEvent contextBuilt(UUID traceId, UUID runId, int step, ContextEnvelope envelope) {
        if (envelope.budgetSummary() != null) {
            return budgetEvent(traceId, runId, step, Type.CONTEXT_BUILT, envelope.budgetSummary());
        }
        var sizes = envelope.measurePayloadSizes(CONTEXT_MAPPER).stream()
                .map(size -> new PayloadSize(size.slotKey(), size.bytes())).toList();
        long totalBytes = sizes.stream().mapToLong(PayloadSize::bytes).reduce(0L, Math::addExact);
        return new AgentTraceEvent(traceId, runId, step, Type.CONTEXT_BUILT, Instant.now(), null, null, null,
                null, null, sizes, totalBytes, envelope.imageCount(), null, null, null, null);
    }

    public static AgentTraceEvent contextBudgetExceeded(UUID traceId, UUID runId, int step,
                                                        ContextBudgetExceededException failure) {
        return budgetEvent(traceId, runId, step, Type.CONTEXT_BUDGET_EXCEEDED, failure.budgetSummary());
    }

    private static AgentTraceEvent budgetEvent(UUID traceId, UUID runId, int step, Type type,
                                               ContextEnvelope.BudgetSummary summary) {
        var sizes = summary.slotPayloadSizes().stream().map(s -> new PayloadSize(s.slotKey(), s.bytes())).toList();
        return new AgentTraceEvent(traceId, runId, step, type, Instant.now(), null, null, null, null, null,
                sizes, summary.finalPayloadBytes(), summary.finalImageCount(), summary, null, null, null);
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
        CONTEXT_BUDGET_EXCEEDED,
        GUIDANCE_APPLIED,
        MODEL_STARTED,
        MODEL_COMPLETED,
        MODEL_FAILED,
        TOOL_STARTED,
        TOOL_COMPLETED,
        TOOL_PENDING,
        TOOL_APPROVAL_REQUIRED,
        TOOL_FAILED,
        RUN_COMPLETED,
        RUN_STEP_LIMIT,
        RUN_WAITING_TASK,
        RUN_WAITING_APPROVAL,
        RUN_FAILED
    }

    public enum Outcome {
        FINAL_ANSWER,
        TOOL_CALL,
        EXECUTED,
        REJECTED,
        STEP_LIMIT,
        TERMINAL_ANSWER,
        PENDING,
        APPROVAL_REQUIRED
    }
}

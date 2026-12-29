package com.tongji.agent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.context.ContextBudgetExceededException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 一次运行事件及其可选的耗时、预算与模型用量。 */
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

    private static final ObjectMapper CONTEXT_MAPPER = JsonMapper.builder().findAndAddModules().build();

    public AgentTraceEvent {
        payloadSizes = payloadSizes == null ? List.of() : List.copyOf(payloadSizes);
    }

    public static Builder builder(UUID traceId, UUID runId, int step, Type type) {
        return new Builder(traceId, runId, step, type);
    }

    public static final class Builder {
        private final UUID traceId;
        private final UUID runId;
        private final int step;
        private final Type type;
        private Instant timestamp = null;
        private Long durationMs = null;
        private String toolName = null;
        private Outcome outcome = null;
        private Integer guidanceCount = null;
        private String errorType = null;
        private List<PayloadSize> payloadSizes = List.of();
        private Long totalPayloadBytes = null;
        private Integer imageCount = null;
        private ContextEnvelope.BudgetSummary budgetSummary = null;
        private Integer promptTokens = null;
        private Integer completionTokens = null;
        private Integer cachedPromptTokens = null;
        private boolean timestampSet = false;

        private Builder(UUID traceId, UUID runId, int step, Type type) {
            this.traceId = traceId;
            this.runId = runId;
            this.step = step;
            this.type = type;
        }

        public Builder timestamp(Instant timestamp) {
            this.timestamp = timestamp;
            timestampSet = true;
            return this;
        }

        public Builder durationMs(Long durationMs) {
            this.durationMs = durationMs;
            return this;
        }

        public Builder toolName(String toolName) {
            this.toolName = toolName;
            return this;
        }

        public Builder outcome(Outcome outcome) {
            this.outcome = outcome;
            return this;
        }

        public Builder guidanceCount(Integer guidanceCount) {
            this.guidanceCount = guidanceCount;
            return this;
        }

        public Builder errorType(String errorType) {
            this.errorType = errorType;
            return this;
        }

        public Builder payloadSizes(List<PayloadSize> payloadSizes) {
            this.payloadSizes = payloadSizes;
            return this;
        }

        public Builder totalPayloadBytes(Long totalPayloadBytes) {
            this.totalPayloadBytes = totalPayloadBytes;
            return this;
        }

        public Builder imageCount(Integer imageCount) {
            this.imageCount = imageCount;
            return this;
        }

        public Builder budgetSummary(ContextEnvelope.BudgetSummary budgetSummary) {
            this.budgetSummary = budgetSummary;
            return this;
        }

        public Builder promptTokens(Integer promptTokens) {
            this.promptTokens = promptTokens;
            return this;
        }

        public Builder completionTokens(Integer completionTokens) {
            this.completionTokens = completionTokens;
            return this;
        }

        public Builder cachedPromptTokens(Integer cachedPromptTokens) {
            this.cachedPromptTokens = cachedPromptTokens;
            return this;
        }

        public AgentTraceEvent build() {
            return new AgentTraceEvent(traceId, runId, step, type, timestampSet ? timestamp : Instant.now(),
                    durationMs, toolName, outcome, guidanceCount, errorType, payloadSizes,
                    totalPayloadBytes, imageCount, budgetSummary, promptTokens, completionTokens, cachedPromptTokens);
        }
    }

    public static AgentTraceEvent contextBuilt(UUID traceId, UUID runId, int step, ContextEnvelope envelope) {
        if (envelope.budgetSummary() != null) {
            return budgetEvent(traceId, runId, step, Type.CONTEXT_BUILT, envelope.budgetSummary());
        }
        var sizes = envelope.measurePayloadSizes(CONTEXT_MAPPER).stream()
                .map(size -> new PayloadSize(size.slotKey(), size.bytes())).toList();
        long totalBytes = sizes.stream().mapToLong(PayloadSize::bytes).reduce(0L, Math::addExact);
        return AgentTraceEvent.builder(traceId, runId, step, Type.CONTEXT_BUILT)
                .payloadSizes(sizes)
                .totalPayloadBytes(totalBytes)
                .imageCount(envelope.imageCount()).build();
    }

    public static AgentTraceEvent contextBudgetExceeded(UUID traceId, UUID runId, int step,
                                                        ContextBudgetExceededException failure) {
        return budgetEvent(traceId, runId, step, Type.CONTEXT_BUDGET_EXCEEDED, failure.budgetSummary());
    }

    private static AgentTraceEvent budgetEvent(UUID traceId, UUID runId, int step, Type type,
                                               ContextEnvelope.BudgetSummary summary) {
        var sizes = summary.slotPayloadSizes().stream().map(s -> new PayloadSize(s.slotKey(), s.bytes())).toList();
        return AgentTraceEvent.builder(traceId, runId, step, type)
                .payloadSizes(sizes)
                .totalPayloadBytes(summary.finalPayloadBytes())
                .imageCount(summary.finalImageCount())
                .budgetSummary(summary).build();
    }
}

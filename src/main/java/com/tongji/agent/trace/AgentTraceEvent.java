package com.tongji.agent.trace;

import java.time.Instant;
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
        String errorType) {

    public enum Type {
        RUN_STARTED,
        RUN_RESUMED,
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

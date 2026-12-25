package com.tongji.agent.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.tongji.agent.context.ContextEnvelope;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class LoggingAgentTracer implements AgentTracer {

    private static final Logger log = LoggerFactory.getLogger(LoggingAgentTracer.class);
    private static final Set<String> SLOT_NAMES = Arrays.stream(ContextEnvelope.Slot.values())
            .map(ContextEnvelope.Slot::key).collect(Collectors.toUnmodifiableSet());
    private static final Pattern SAFE_TOOL_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String REDACTED_TOOL_NAME = "[REDACTED]";

    @Override
    public void record(AgentTraceEvent event) {
        StringBuilder line = new StringBuilder();
        append(line, "event", event.type());
        append(line, "traceId", event.traceId());
        append(line, "runId", event.runId());
        append(line, "step", event.step());
        append(line, "timestamp", event.timestamp());
        append(line, "durationMs", event.durationMs());
        append(line, "tool", safeToolName(event.toolName()));
        append(line, "outcome", event.outcome());
        append(line, "guidanceCount", event.guidanceCount());
        append(line, "errorType", safeToolName(event.errorType()));
        if (event.type() == AgentTraceEvent.Type.MODEL_COMPLETED) {
            append(line, "promptTokens", event.promptTokens());
            append(line, "completionTokens", event.completionTokens());
            append(line, "cachedPromptTokens", event.cachedPromptTokens());
        }
        if (event.type() == AgentTraceEvent.Type.CONTEXT_BUILT
                || event.type() == AgentTraceEvent.Type.CONTEXT_BUDGET_EXCEEDED) {
            append(line, "payloadBytes", payloadSizes(event.payloadSizes()));
            append(line, "totalPayloadBytes", event.totalPayloadBytes());
            append(line, "imageCount", event.imageCount());
            var summary = event.budgetSummary();
            if (summary != null) {
                append(line, "originalPayloadBytes", summary.originalPayloadBytes());
                append(line, "originalEffectiveBytes", summary.originalEffectiveBytes());
                append(line, "effectiveInputBytes", summary.effectiveInputBytes());
                append(line, "historyBytes", summary.historyBytes());
                append(line, "toolResultsBytes", summary.toolResultsBytes());
                append(line, "budgetLimitBytes", summary.maxInputBytes());
                append(line, "originalImageCount", summary.originalImageCount());
                append(line, "pruningReasons", safeLabels(summary.pruningReasons()));
                append(line, "exceededDimensions", safeLabels(summary.exceededDimensions()));
            }
        }

        if (event.type().name().endsWith("_FAILED")) {
            log.warn("{}", line);
        } else {
            log.info("{}", line);
        }
    }

    private static java.util.List<String> safeLabels(java.util.List<String> labels) {
        return labels.stream().map(label -> switch (label) {
            case "DEDUP_TOOL_RESULTS", "COMPACT_LARGE_TOOL_RESULTS", "PRUNE_HISTORICAL_IMAGES",
                 "COMPACT_REMAINING_HISTORY", "TRIM_CONVERSATION_HISTORY", "TRIM_MEMORY_CONTEXT", "TOTAL_INPUT", "HISTORY", "TOOL_RESULTS", "IMAGES" -> label;
            default -> "[REDACTED]";
        }).toList();
    }

    private static String safeToolName(String toolName) {
        if (toolName == null) {
            return null;
        }
        return SAFE_TOOL_NAME.matcher(toolName).matches() ? toolName : REDACTED_TOOL_NAME;
    }

    private static String payloadSizes(java.util.List<AgentTraceEvent.PayloadSize> sizes) {
        return sizes.stream()
                .map(size -> safePayloadName(size.name()) + ":" + size.bytes())
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    private static String safePayloadName(String name) {
        return name != null && SLOT_NAMES.contains(name) ? name : "[REDACTED]";
    }

    private static void append(StringBuilder line, String key, Object value) {
        if (value == null) {
            return;
        }
        if (!line.isEmpty()) {
            line.append(' ');
        }
        line.append(key).append('=').append(value);
    }
}

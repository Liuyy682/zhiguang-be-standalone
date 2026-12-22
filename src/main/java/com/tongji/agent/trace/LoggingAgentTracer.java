package com.tongji.agent.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public class LoggingAgentTracer implements AgentTracer {

    private static final Logger log = LoggerFactory.getLogger(LoggingAgentTracer.class);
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
        append(line, "errorType", event.errorType());
        if (event.type() == AgentTraceEvent.Type.CONTEXT_BUILT) {
            append(line, "payloadBytes", payloadSizes(event.payloadSizes()));
            append(line, "totalPayloadBytes", event.totalPayloadBytes());
            append(line, "imageCount", event.imageCount());
        }

        if (event.type().name().endsWith("_FAILED")) {
            log.warn("{}", line);
        } else {
            log.info("{}", line);
        }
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
        return name != null && SAFE_TOOL_NAME.matcher(name).matches() ? name : "[REDACTED]";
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

package com.tongji.agent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentTraceEventTest {

    @Test
    void contextBuiltReportsOrderedCompactPayloadByteSizesAndImageCount() throws Exception {
        var observation = new ToolRegistry.Observation(
                new ObjectMapper().createObjectNode().put("text", "观察"),
                List.of(new PostImagesTool.Image(2, "https://example.test/a.png"),
                        new PostImagesTool.Image(1, "https://example.test/b.png")));
        var history = List.<AgentModel.HistoryEntry>of(new AgentModel.ToolExchange(
                new AgentModel.ToolCall("read_post", new ObjectMapper().createObjectNode()), observation));
        var envelope = new ContextEnvelope("系统", List.of(), "问题", history, 1, AgentRunState.Status.RUNNING);

        var event = AgentTraceEvent.contextBuilt(UUID.randomUUID(), UUID.randomUUID(), 2, envelope);

        assertEquals(AgentTraceEvent.Type.CONTEXT_BUILT, event.type());
        assertEquals(List.of("system_prompt", "current_context", "runtime_state", "output_contract"),
                event.payloadSizes().stream().map(AgentTraceEvent.PayloadSize::name).toList());
        var mapper = new ObjectMapper();
        int expectedTotal = 0;
        for (int i = 0; i < envelope.parts().size(); i++) {
            var part = envelope.parts().get(i);
            int expectedBytes = mapper.writeValueAsString(part.payload()).getBytes(StandardCharsets.UTF_8).length;
            assertEquals(expectedBytes, event.payloadSizes().get(i).bytes());
            expectedTotal += expectedBytes;
        }
        assertEquals(expectedTotal, event.totalPayloadBytes());
        assertEquals(2, event.imageCount());
        assertTrue(event.payloadSizes().stream().noneMatch(size -> size.name().contains("观察")));
    }
}

package com.tongji.agent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.tongji.agent.context.ContextEnvelope.*;

class AgentTraceEventTest {

    @Test
    void contextBuiltReportsOrderedCompactPayloadByteSizesAndImageCount() throws Exception {
        var observation = ToolRegistry.Observation.builder(new ObjectMapper().createObjectNode().put("text", "观察"))
                .images(List.of(new PostImagesTool.Image(2, "https://example.test/a.png"),
                        new PostImagesTool.Image(1, "https://example.test/b.png"))).build();
        var history = List.<AgentModel.HistoryEntry>of(new AgentModel.UserGuidance("补充"), new AgentModel.ToolExchange(
                new AgentModel.ToolCall("read_post", new ObjectMapper().createObjectNode()), observation));
        var envelope = envelope(history);

        var event = AgentTraceEvent.contextBuilt(UUID.randomUUID(), UUID.randomUUID(), 2, envelope);

        assertEquals(AgentTraceEvent.Type.CONTEXT_BUILT, event.type());
        assertEquals(List.of("system_prompt", "current_context", "runtime_state", "output_contract"),
                event.payloadSizes().stream().map(AgentTraceEvent.PayloadSize::name).toList());
        var mapper = new ObjectMapper();
        var expected = List.of(
                Map.of("text", "系统"),
                Map.of("question", "问题", "history", List.of(Map.of("message", "补充"),
                        Map.of("toolCall", Map.of("name", "read_post", "arguments", Map.of()),
                                "observation", Map.of("data", Map.of("text", "观察"), "images", List.of(
                                        Map.of("index", 2, "url", "https://example.test/a.png"),
                                        Map.of("index", 1, "url", "https://example.test/b.png")))))),
                Map.of("step", 2, "remainingDecisions", 3, "remainingToolCalls", 2, "remainingSkillLoads", 0, "status", "RUNNING"),
                Map.of("mode", "FINAL_ONLY"));
        int expectedTotal = 0;
        for (int i = 0; i < envelope.parts().size(); i++) {
            int expectedBytes = mapper.writeValueAsString(expected.get(i)).getBytes(StandardCharsets.UTF_8).length;
            assertEquals(expectedBytes, event.payloadSizes().get(i).bytes());
            expectedTotal += expectedBytes;
        }
        assertEquals(expectedTotal, event.totalPayloadBytes());
        assertEquals(2, event.imageCount());
        assertTrue(event.payloadSizes().stream().noneMatch(size -> size.name().contains("观察")));
    }

    @Test
    void onlyModelVisibleChangesAffectConversationSize() {
        int baseline = size("正文", "1", List.of(), null, false);
        assertEquals(baseline, size("正文", "1", List.of(), "内部答案", false));
        assertEquals(baseline, size("正文", "1", List.of(), null, true));
        assertEquals(baseline + 3, size("正文长", "1", List.of(), null, false));
        assertEquals(baseline + 2, size("正文", "123", List.of(), null, false));
        assertTrue(size("正文", "1", List.of(new PostImagesTool.Image(1, "https://example.test/a")), null, false)
                > baseline);
    }

    private int size(String body, String id, List<PostImagesTool.Image> images, String answer, boolean rejected) {
        var mapper = new ObjectMapper();
        var call = new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", id));
        var observation = ToolRegistry.Observation.builder(mapper.createObjectNode().put("body", body))
                .images(images)
                .terminalAnswer(answer)
                .authorizationRejected(rejected).build();
        var context = envelope(List.of(new AgentModel.ToolExchange(call, observation)));
        var event = AgentTraceEvent.contextBuilt(UUID.randomUUID(), UUID.randomUUID(), 2, context);
        assertEquals(images.size(), event.imageCount());
        return event.payloadSizes().get(1).bytes();
    }

    private ContextEnvelope envelope(List<AgentModel.HistoryEntry> history) {
        return ContextEnvelope.builder(new SystemPrompt("系统"), CurrentContext.of("问题", history),
                RuntimeState.builder(2, 3, 2, AgentRunState.Status.RUNNING).build(),
                new OutputContract(Mode.FINAL_ONLY)).build();
    }
}

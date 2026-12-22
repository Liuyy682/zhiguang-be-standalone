package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentCheckpoint;
import com.tongji.agent.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.tool.PostImagesTool.Image;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentContextBuilderTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolDefinition tool = new ToolDefinition("read_post", "读取正文", List.of());
    private final AgentContextBuilder builder;

    AgentContextBuilderTest() {
        var registry = mock(ToolRegistry.class);
        when(registry.definitions()).thenReturn(List.of(tool));
        builder = new AgentContextBuilder(registry);
    }

    @Test
    void buildsFieldsAndPreservesInterleavedHistory() {
        AgentRunState state = state(List.of(new AgentModel.UserGuidance("补充指示"), new AgentModel.ToolExchange(
                new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", 12)),
                new ToolRegistry.Observation(mapper.createObjectNode().put("body", "正文"), List.of()))), 1);

        ContextEnvelope context = builder.build(state);

        assertEquals("问题", context.question());
        assertEquals(2, context.runtimeState().step());
        assertEquals(AgentRunState.MAX_DECISIONS - 1, context.runtimeState().remainingDecisions());
        assertEquals(List.of(tool), context.toolDefinitions());
        assertTrue(!context.systemPrompt().contains("read_post"));
        assertEquals(List.of(AgentModel.UserGuidance.class, AgentModel.ToolExchange.class),
                context.history().stream().map(Object::getClass).toList());
        assertEquals("补充指示", ((AgentModel.UserGuidance) context.history().get(0)).message());
        assertEquals("正文", ((AgentModel.ToolExchange) context.history().get(1))
                .observation().data().path("body").asText());
    }

    @Test
    void snapshotsAreIsolatedInBothDirectionsAndListsAreImmutable() {
        ObjectNode arguments = mapper.createObjectNode().put("postId", 12);
        ObjectNode data = mapper.createObjectNode().put("body", "原文");
        var images = new ArrayList<>(List.of(new Image(2, "https://example.org/2.png")));
        var state = state(List.of(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_post", arguments),
                new ToolRegistry.Observation(data, images, "报告", false))), 1);

        ContextEnvelope context = builder.build(state);
        images.clear();
        arguments.put("postId", 99);
        data.put("body", "源状态修改");
        AgentModel.ToolExchange snapshot = (AgentModel.ToolExchange) context.history().get(0);
        assertEquals(2, snapshot.observation().images().getFirst().index());
        assertEquals("报告", snapshot.observation().terminalAnswer());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.observation().images().clear());
        assertEquals(12, snapshot.toolCall().arguments().path("postId").asInt());
        assertEquals("原文", snapshot.observation().data().path("body").asText());

        snapshot.toolCall().arguments().put("postId", 33);
        snapshot.observation().data().put("body", "快照修改");
        AgentModel.ToolExchange source = (AgentModel.ToolExchange) state.history().get(0);
        assertEquals(99, source.toolCall().arguments().path("postId").asInt());
        assertEquals("源状态修改", source.observation().data().path("body").asText());
        var reread = (AgentModel.ToolExchange) context.history().get(0);
        assertEquals(12, reread.toolCall().arguments().path("postId").asInt());
        assertEquals("原文", reread.observation().data().path("body").asText());
        assertNotSame(source.observation().data(), snapshot.observation().data());
        assertThrows(UnsupportedOperationException.class, () -> context.history().clear());
        assertThrows(UnsupportedOperationException.class, () -> context.toolDefinitions().clear());
    }

    @Test
    void matchesProtocolOrderAndTrust() {
        assertEquals(List.of("system_prompt:POLICY", "tool_catalog:CAPABILITY", "skill_catalog:CAPABILITY",
                        "agent_catalog:CAPABILITY", "execution_context:HOST_STATE", "focus:HOST_STATE",
                        "memory_context:REFERENCE", "environment_context:REFERENCE", "reference_context:REFERENCE",
                        "current_context:CONVERSATION", "runtime_state:HOST_STATE", "output_contract:POLICY"),
                java.util.Arrays.stream(ContextEnvelope.Slot.values())
                        .map(slot -> slot.key() + ":" + slot.trust()).toList());
    }

    @Test
    void rebuildsOnlyAvailableSlotsForEachDecision() {
        for (int count = 0; count < 4; count++) {
            var context = builder.build(state(List.of(), count));
            assertEquals("1.0", context.schemaVersion());
            assertEquals(new ContextEnvelope.RuntimeState(count + 1, 4 - count, 3 - count,
                    AgentRunState.Status.RUNNING), context.runtimeState());
            boolean last = count == 3;
            assertEquals(last ? ContextEnvelope.Mode.FINAL_ONLY : ContextEnvelope.Mode.ACTION_OR_FINAL,
                    context.outputContract().mode());
            assertEquals(last ? List.of() : List.of(tool), context.toolDefinitions());
            assertEquals(last
                            ? List.of("system_prompt", "current_context", "runtime_state", "output_contract")
                            : List.of("system_prompt", "tool_catalog", "current_context", "runtime_state", "output_contract"),
                    context.parts().stream().map(part -> part.slot().key()).toList());
            assertThrows(UnsupportedOperationException.class, () -> context.parts().clear());
        }
        assertThrows(IllegalArgumentException.class, () -> builder.build(state(List.of(), 4)));
    }

    @Test
    void emptyRegistryOmitsCatalogAndDisallowsActions() {
        var context = new AgentContextBuilder(mock(ToolRegistry.class)).build(state(List.of(), 0));
        assertEquals(ContextEnvelope.Mode.FINAL_ONLY, context.outputContract().mode());
        assertTrue(context.parts().stream().noneMatch(part -> part.slot() == ContextEnvelope.Slot.TOOL_CATALOG));
    }

    private static AgentRunState state(List<AgentModel.HistoryEntry> history, int decisions) {
        return AgentRunState.restore(UUID.randomUUID(), 7, "问题", AgentRunState.Status.RUNNING, decisions,
                null, 0, new AgentCheckpoint(UUID.randomUUID(), history, null), AgentRunState.Mode.SYNC);
    }
}

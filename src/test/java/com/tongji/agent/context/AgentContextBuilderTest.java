package com.tongji.agent.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentCheckpoint;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.tool.PostImagesTool.Image;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static com.tongji.agent.context.ContextEnvelope.*;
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
        builder = AgentContextBuilder.builder(registry).build();
    }

    @Test
    void buildsFieldsAndPreservesInterleavedHistory() {
        AgentRunState state = state(List.of(new AgentModel.UserGuidance("补充指示"), new AgentModel.ToolExchange(
                new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", 12)),
                ToolRegistry.Observation.builder(mapper.createObjectNode().put("body", "正文")).build())), 1);

        ContextEnvelope context = builder.build(state);

        assertEquals("问题", context.question());
        assertEquals(2, context.runtimeState().step());
        assertEquals(3, context.runtimeState().remainingDecisions());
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
                ToolRegistry.Observation.builder(data)
                        .images(images)
                        .terminalAnswer("报告")
                        .authorizationRejected(false).build())), 1);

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
        var current = (CurrentContext) context.parts().get(2).payload();
        var exposed = (AgentModel.ToolExchange) current.history().getFirst();
        exposed.toolCall().arguments().removeAll();
        exposed.observation().data().removeAll();
        var before = context.history();
        new ContextProjector(mapper).project(context);
        com.tongji.agent.trace.AgentTraceEvent.contextBuilt(UUID.randomUUID(), UUID.randomUUID(), 2, context);
        assertEquals(before, context.history());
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
            assertEquals(ContextEnvelope.RuntimeState.builder(count + 1, 4 - count, 3 - count,
                    AgentRunState.Status.RUNNING).build(), context.runtimeState());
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
        var context = AgentContextBuilder.builder(mock(ToolRegistry.class)).build().build(state(List.of(), 0));
        assertEquals(ContextEnvelope.Mode.FINAL_ONLY, context.outputContract().mode());
        assertTrue(context.parts().stream().noneMatch(part -> part.slot() == ContextEnvelope.Slot.TOOL_CATALOG));
    }

    @Test
    void guidelinesFollowExposedCapabilities() {
        String report = "用户要求生成本人帖子的反馈报告时，优先直接调用 `generate_feedback_report`";
        String lookup = report + "；未知帖子 ID 可先用 `list_my_posts` 查找，再调用报告工具。";
        String pictures = "需要结合图文时先查正文再取图片；只问图片时可以直接取图片。";
        assertEquals(List.of(report + "。"), guidelines("generate_feedback_report"));
        assertEquals(List.of(lookup), guidelines("generate_feedback_report", "list_my_posts"));
        assertEquals(List.of(), guidelines("list_my_posts", "get_post_images"));
        assertEquals(List.of(), guidelines("read_post"));
        assertEquals(List.of(pictures), guidelines("get_post_images", "read_post"));
        assertEquals(List.of(pictures), guidelines("get_post_images", "search_post_context"));
        assertEquals(List.of(lookup, pictures), guidelines("generate_feedback_report", "list_my_posts",
                "get_post_images", "read_post", "search_post_context", "get_post_metrics", "search_posts",
                "list_post_comments"));
    }

    private List<String> guidelines(String... names) {
        var registry = mock(ToolRegistry.class);
        when(registry.definitions()).thenReturn(Arrays.stream(names)
                .map(name -> new ToolDefinition(name, "工具", List.of())).toList());
        var context = AgentContextBuilder.builder(registry).build().build(state(List.of(), 0));
        var catalog = (ToolCatalog) context.parts().get(1).payload();
        var request = new ContextProjector(mapper).project(context);
        String system = request.input().path("messages").required(2).path("content").asText();
        for (String guideline : catalog.guidelines()) assertTrue(system.contains(guideline));
        return catalog.guidelines();
    }

    @Test
    void validatesStateAndDefinitionsEvenWhenCatalogWouldBeOmitted() {
        assertThrows(IllegalArgumentException.class, () -> builder.build(null));
        var invalid = mock(AgentRunState.class);
        when(invalid.decisionCount()).thenReturn(-1);
        assertThrows(IllegalArgumentException.class, () -> builder.build(invalid));
        var registry = mock(ToolRegistry.class);
        var broken = AgentContextBuilder.builder(registry).build();
        for (int count : List.of(0, 3)) {
            var state = state(List.of(), count);
            when(registry.definitions()).thenReturn(null);
            assertThrows(IllegalArgumentException.class, () -> broken.build(state));
            when(registry.definitions()).thenReturn(Arrays.asList(tool, null));
            assertThrows(IllegalArgumentException.class, () -> broken.build(state));
        }
    }

    @Test
    void rejectsInvalidFieldsBeforeCopyingCollections() {
        for (String invalid : Arrays.asList(null, "", "  ")) {
            assertThrows(IllegalArgumentException.class, () -> new SystemPrompt(invalid));
            assertThrows(IllegalArgumentException.class, () -> CurrentContext.of(invalid, List.of()));
            assertThrows(IllegalArgumentException.class, () -> new ToolCatalog(List.of(tool), Collections.singletonList(invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> CurrentContext.of("问题", null));
        assertThrows(IllegalArgumentException.class, () -> CurrentContext.of("问题", Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.of(null));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.of(Arrays.asList(tool, null)));
        assertThrows(IllegalArgumentException.class, () -> new ToolCatalog(List.of(tool), null));
        assertThrows(IllegalArgumentException.class, () -> new OutputContract(null));
        assertEquals(List.of(), ToolCatalog.of(List.of(tool)).guidelines());
        var lines = new ArrayList<>(List.of("指引"));
        var catalog = new ToolCatalog(List.of(tool), lines);
        lines.clear();
        assertEquals(List.of("指引"), catalog.guidelines());
        assertThrows(UnsupportedOperationException.class, () -> catalog.guidelines().clear());
    }

    @Test
    void validatesBudgetsAndModeAgainstCatalog() {
        var status = AgentRunState.Status.RUNNING;
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(0, 1, 0, status).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 0, 0, status).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, -1, status).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 2, status).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 1, null).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 1, status).remainingSkillLoads(-1).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 1, status).remainingSkillLoads(2).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 0, status).remainingSkillLoads(1).build());
        assertThrows(IllegalArgumentException.class, () -> RuntimeState.builder(1, 2, 0, status).remainingSkillLoads(0).build());
        var prompt = new SystemPrompt("系统");
        var current = CurrentContext.of("问题", List.of());
        var catalog = ToolCatalog.of(List.of(tool));
        var runtime = RuntimeState.builder(1, 4, 1, status).build();
        var exhausted = RuntimeState.builder(4, 1, 0, status).build();
        var action = new OutputContract(Mode.ACTION_OR_FINAL);
        var answer = new OutputContract(Mode.FINAL_ONLY);
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(null, current, runtime, action).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, null, runtime, action).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, null, action).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, runtime, null).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, runtime, action).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, runtime, action)
                .catalog(ToolCatalog.of(List.of())).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, exhausted, action).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, runtime, answer).catalog(catalog).build());
        assertThrows(IllegalArgumentException.class, () -> ContextEnvelope.builder(prompt, current, exhausted, answer)
                .catalog(ToolCatalog.of(List.of())).build());
    }

    static AgentRunState state(List<AgentModel.HistoryEntry> history, int decisions) {
        return AgentRunState.restoreBuilder(UUID.randomUUID(), 7, "问题", AgentRunState.Status.RUNNING,
                decisions, 0, AgentCheckpoint.builder(UUID.randomUUID(), history).build(),
                AgentRunState.Mode.SYNC).build();
    }
}

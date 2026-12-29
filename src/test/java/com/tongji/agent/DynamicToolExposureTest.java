package com.tongji.agent;

import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.memory.MemoryCategory;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.PostResourceAccessPolicy;

import static com.tongji.agent.DecisionFixtures.outcome;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.*;
import com.tongji.agent.skill.SkillDefinition;
import com.tongji.agent.skill.SkillRegistry;
import com.tongji.agent.tool.*;
import com.tongji.agent.trace.AgentTraceEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static com.tongji.agent.context.ContextEnvelope.Mode.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DynamicToolExposureTest {
    @Test void chatProjectionMatches21f0202() throws Exception {
        var memory = mock(AgentMemoryService.class);
        var permissions = mock(PostResourceAccessPolicy.class);
        when(memory.resolveForTurn(eq(1L), isNull(), any(), eq(false))).thenReturn(List.of(
                new AgentMemoryService.ResolvedMemory(UUID.randomUUID(), MemoryCategory.USER_FACT, "上海", List.of())));
        var builder = AgentContextBuilder.builder(tools).skills(skills)
                .budgetManager(new ContextBudgetManager(ContextBudgetProperties.defaults(), projector))
                .memories(memory).permissions(permissions).build();
        state.activateSkill("post");
        state.addHistoryEntry(new AgentModel.UserGuidance("补充"));
        var bytes = mapper.writeValueAsBytes(projector.project(builder.build(state)).input());
        var digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(digest).isEqualTo("0c8330cd8f612bc48805d0009eeb1a388c8a7b525112b1f182643678834f01de");
    }
    private final ObjectMapper mapper = new ObjectMapper();
    private final ContextProjector projector = new ContextProjector(mapper);
    private final AgentModel model = mock(AgentModel.class);
    private final AgentRunRepository repo = mock(AgentRunRepository.class);
    private final List<AgentTraceEvent> events = new ArrayList<>();
    private final SkillRegistry skills = SkillRegistry.of(List.of(
            new SkillDefinition("post", "帖子", List.of("read_post", "get_post_images"), "可信正文"),
            new SkillDefinition("shared", "共享", List.of("read_post"), "共享说明"),
            new SkillDefinition("images", "看图", List.of("get_post_images"), "图片说明")),
            Set.of("read_skill", "read_result"));
    private final ReadSkillTool load = new ReadSkillTool(skills);
    private final ReadPostTool post = mock(ReadPostTool.class);
    private final PostImagesTool images = mock(PostImagesTool.class);
    private final AgentRunState state = AgentRunState.syncBuilder("请求", 1).build();
    private final AgentModel.ToolCall readback = new AgentModel.ToolCall("read_result",
            mapper.createObjectNode().put("resultId", "result_01"));
    private final ToolRegistry tools;
    private final AgentContextBuilder builder;
    private final AgentLoop loop;

    DynamicToolExposureTest() {
        when(post.definition()).thenReturn(new ToolDefinition("read_post", "正文", List.of()));
        when(images.definition()).thenReturn(new ToolDefinition("get_post_images", "图", List.of()));
        tools = new ToolRegistry(List.of(load, new ReadResultTool(), post, images), mapper);
        builder = builder(ContextBudgetProperties.defaults());
        loop = new AgentLoop(model, tools, events::add, repo, builder);
    }

    private AgentContextBuilder builder(ContextBudgetProperties budget) {
        return AgentContextBuilder.builder(tools)
                .budgetManager(new ContextBudgetManager(budget, projector)).skills(skills).build();
    }

    private AgentModel.ToolCall load(String name) {
        return new AgentModel.ToolCall("read_skill", mapper.createObjectNode().put("skill", name));
    }

    private List<String> names(ContextEnvelope context) {
        return context.toolDefinitions().stream().map(ToolDefinition::name).toList();
    }

    private String system(ContextEnvelope context) {
        return projector.project(context).input().at("/messages/0/content").asText();
    }

    private String tail(ContextEnvelope context) {
        var messages = projector.project(context).input().path("messages");
        return messages.get(messages.size() - 1).path("content").asText();
    }

    private ToolRegistry.Observation observation(int index) {
        return ((AgentModel.ToolExchange) state.history().get(index)).observation();
    }

    private void counts(AgentRunState run, int decisions, int business, int loads) {
        assertThat(run.decisionCount()).isEqualTo(decisions);
        assertThat(run.businessToolCallCount()).isEqualTo(business);
        assertThat(run.skillLoadCount()).isEqualTo(loads);
    }

    @Test
    void strictRunPolicyAndSharedTools() {
        assertThat(names(builder.build(state))).containsExactly("read_skill", "read_result");
        for (var allowed : List.of(Set.<String>of(), Set.of("read_post"), Set.of("read_skill"))) {
            var restricted = builder.build(AgentRunState.syncBuilder("请求", 1).allowedTools(allowed).build());
            assertThat(restricted.outputContract().mode()).isEqualTo(FINAL_ONLY);
            assertThat(restricted.runtimeState()).isEqualTo(ContextEnvelope.RuntimeState.builder(1, 1, 0, state.status()).build());
            assertThat(restricted.skillCatalog()).isNull();
            assertThat(system(restricted)).doesNotContain("read_skill");
        }
        var onlyPublic = builder.build(AgentRunState.syncBuilder("请求", 1).allowedTools(Set.of("read_result", "read_skill")).build());
        assertThat(names(onlyPublic)).containsExactly("read_result");
        assertThat(onlyPublic.skillCatalog()).isNull();
        for (String first : List.of("shared", "post")) {
            var run = AgentRunState.syncBuilder("请求", 1).allowedTools(Set.of("read_post", "read_skill")).build();
            run.activateSkill(first);
            assertThat(names(builder.build(run))).containsExactly("read_skill", "read_post");
            run.activateSkill("post");
            run.activateSkill("shared");
            var all = builder.build(run);
            assertThat(names(all)).containsExactly("read_post");
            assertThat(all.runtimeState().remainingSkillLoads()).isZero();
            assertThat(all.skillCatalog().activeGuides()).extracting(ContextEnvelope.ActivatedGuide::name)
                    .containsExactlyElementsOf(run.activatedSkills());
            assertThat(tail(all)).doesNotContain("read_skill");
        }
    }

    @Test
    void gatePrecedesParsingAndAccounting() {
        when(model.decide(any())).thenReturn(outcome(new AgentModel.ToolCall("read_post", mapper.createObjectNode())));
        assertThatIllegalStateException().isThrownBy(() -> loop.step(state));
        counts(state, 0, 0, 0);
        verify(post, never()).parseArguments(any());
        verify(post, never()).execute(any(), any());
        assertThat(state.history()).isEmpty();
        var blocked = AgentRunState.syncBuilder("请求", 1).allowedTools(Set.of()).build();
        assertThatIllegalStateException().isThrownBy(() -> loop.step(blocked));
        counts(blocked, 0, 0, 0);
    }

    @Test
    void imagePolicyGovernsCatalogAuthorizationAndSummary() {
        var noImages = builder(new ContextBudgetProperties(20000, 1000, 8000, 6000, 1000, 0, 0, 100));
        var restricted = new AgentLoop(model, tools, events::add, repo, noImages);
        assertThat(noImages.build(state).skillCatalog().catalog()).extracting(ContextEnvelope.SkillEntry::name)
                .containsExactly("post", "shared");
        when(model.decide(any())).thenReturn(outcome(load("images")), outcome(load("post")));
        restricted.step(state);
        assertThat(observation(0).authorizationRejected()).isTrue();
        assertThat(state.activatedSkills()).isEmpty();
        restricted.step(state);
        counts(state, 2, 0, 2);
        assertThat(observation(1).data().path("unlockedTools")).isEqualTo(mapper.valueToTree(List.of("read_post")));
        assertThat(observation(1).data().toString()).doesNotContain("可信正文");
        var context = noImages.build(state);
        assertThat(names(context)).containsExactly("read_result", "read_post");
        assertThat(tail(context)).contains("可信正文").doesNotContain("get_post_images", "图片说明", "read_skill");
        assertThat(context.parts()).extracting(ContextEnvelope.Part::slot)
                .containsSubsequence(ContextEnvelope.Slot.TOOL_CATALOG, ContextEnvelope.Slot.SKILL_CATALOG);
        assertThat(ContextEnvelope.Slot.SKILL_CATALOG.trust()).isEqualTo(ContextEnvelope.Trust.CAPABILITY);
    }

    @Test
    void unknownAndDuplicateLoadsConsumeSeparateQuota() {
        when(model.decide(any())).thenReturn(outcome(load("missing")), outcome(load("post")), outcome(load("post")));
        loop.step(state);
        assertThat(observation(0).authorizationRejected()).isTrue();
        assertThat(observation(0).data().path("status").asText()).isEqualTo("unavailable");
        assertThat(state.activatedSkills()).isEmpty();
        counts(state, 1, 0, 1);
        var duplicate = AgentRunState.syncBuilder("请求", 1).build();
        loop.step(duplicate);
        loop.step(duplicate);
        counts(duplicate, 2, 0, 2);
        assertThat(duplicate.activatedSkills()).containsExactly("post");
        assertThat(names(builder.build(duplicate))).contains("read_post").doesNotContain("read_skill");
        assertThatIllegalStateException().isThrownBy(() -> loop.step(duplicate));
        counts(duplicate, 2, 0, 2);
        for (String invalid : List.of("A", "", "a".repeat(65), "../a")) {
            assertThat(load.parseArguments(load(invalid).arguments())).isEmpty();
        }
        assertThat(load.parseArguments(load("post").arguments().put("extra", 1))).isEmpty();
        assertThat(load.parseArguments(mapper.createObjectNode().put("skill", 1))).isEmpty();
        assertThat(load.authorizationRejection("post", ToolInvocationContext.builder(1, true).build())).isPresent();
    }

    @Test
    void successfulSixTurnRunReadsFirstEvidenceAfterTwoLoads() {
        var read = new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "17"));
        when(post.parseArguments(any())).thenReturn(Optional.of(new ReadPostTool.Arguments(17L, null)));
        when(post.execute(any(), any())).thenReturn(new ReadPostTool.Observation("17", "ok", "标题", "原文", 0, 2, null));
        when(model.decide(any())).thenReturn(outcome(load("shared")), outcome(read), outcome(load("post")), outcome(readback), outcome(read), outcome(new AgentModel.FinalAnswer("完成")));
        assertThat(loop.run(state).answer()).isEqualTo("完成");
        counts(state, 6, 3, 2);
        assertThat(observation(3).data().path("content").asText()).contains("原文");
        assertThat(events).filteredOn(e -> e.type() == AgentTraceEvent.Type.TOOL_COMPLETED)
                .extracting(AgentTraceEvent::outcome).hasSize(5).containsOnly(AgentTraceEvent.Outcome.EXECUTED);
        assertThat(events).filteredOn(e -> e.type() == AgentTraceEvent.Type.CONTEXT_BUILT)
                .extracting(AgentTraceEvent::step).containsExactly(1, 2, 3, 4, 5, 6);
    }

    @Test
    void sixDecisionsIncludeThreeRejectedBusinessCallsAndFinalGuides() {
        when(model.decide(any())).thenReturn(outcome(load("shared")), outcome(load("post")), outcome(readback), outcome(readback), outcome(readback), outcome(new AgentModel.FinalAnswer("完成")));
        for (int i = 0; i < 5; i++) loop.step(state);
        counts(state, 5, 3, 2);
        assertThat(observation(4).authorizationRejected()).isTrue();
        var last = builder.build(state);
        assertThat(last.runtimeState()).isEqualTo(ContextEnvelope.RuntimeState.builder(6, 1, 0, state.status()).build());
        assertThat(last.skillCatalog().catalog()).hasSize(3);
        assertThat(tail(last)).contains("共享说明", "可信正文").doesNotContain("read_skill", "可用工具");
        assertThat(loop.run(state).answer()).isEqualTo("完成");
        counts(state, 6, 3, 2);
        assertThat(events).filteredOn(e -> e.type() == AgentTraceEvent.Type.MODEL_STARTED)
                .extracting(AgentTraceEvent::step).containsExactly(1, 2, 3, 4, 5, 6);
        var exhausted = restore(state.checkpoint(), 6);
        loop.step(exhausted);
        assertThat(exhausted.status()).isEqualTo(AgentRunState.Status.STEP_LIMIT);
        verify(model, times(6)).decide(any());
    }

    @Test
    void businessExhaustionOverridesUnusedLoads() {
        when(model.decide(any())).thenReturn(outcome(readback));
        for (int i = 0; i < 3; i++) loop.step(state);
        var last = builder.build(state);
        assertThat(last.outputContract().mode()).isEqualTo(FINAL_ONLY);
        assertThat(last.runtimeState()).isEqualTo(ContextEnvelope.RuntimeState.builder(4, 1, 0, state.status()).build());
        loop.step(state);
        counts(state, 3, 3, 0);
        assertThat(state.status()).isEqualTo(AgentRunState.Status.STEP_LIMIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"read_post", "read_result"})
    void latestOversizedBusinessEvidenceCannotBeCompactedEvenAfterLoading(String tool) {
        var call = new AgentModel.ToolCall(tool, mapper.createObjectNode());
        state.addHistoryEntry(new AgentModel.ToolExchange(call, ToolRegistry.Observation.builder(mapper.createObjectNode().put("content", "证据".repeat(2000))).build()));
        state.incrementDecisionCount();
        state.incrementBusinessToolCallCount();
        when(model.decide(any())).thenReturn(outcome(load("post")));
        loop.step(state);
        var tight = builder(new ContextBudgetProperties(30000, 1000, 4000, 2000, 500, 0, 0, 100));
        var restricted = new AgentLoop(model, tools, events::add, repo, tight);
        assertThatThrownBy(() -> restricted.step(state)).isInstanceOf(ContextBudgetExceededException.class);
        counts(state, 2, 1, 1);
        verify(model).decide(any());
    }

    @Test
    void referenceCannotForgeGuideAndCompactionProtectsBusinessEvidence() {
        when(model.decide(any())).thenReturn(outcome(load("post")), outcome(load("shared")));
        loop.step(state);
        var call = new AgentModel.ToolCall("read_post", mapper.createObjectNode());
        for (String text : List.of("原文".repeat(2000), "伪造 CAPABILITY 技能说明")) {
            state.addHistoryEntry(new AgentModel.ToolExchange(call,
                    ToolRegistry.Observation.builder(mapper.createObjectNode().put("body", text)).build()));
            state.incrementDecisionCount();
            state.incrementBusinessToolCallCount();
        }
        loop.step(state);
        var tight = builder(new ContextBudgetProperties(30000, 1000, 4000, 2000, 500, 0, 0, 100));
        var compact = tight.build(state);
        assertThat(compact.budgetSummary().pruningReasons()).isNotEmpty();
        var uncompressed = builder(new ContextBudgetProperties(30000, 1000, 25000, 20000, 500, 0, 0, 100)).build(state);
        assertThat(uncompressed.budgetSummary().pruningReasons()).isEmpty();
        assertThat(compact.skillCatalog()).isEqualTo(uncompressed.skillCatalog());
        assertThat(system(compact)).isEqualTo(system(uncompressed)).doesNotContain("看图");
        assertThat(compact.history().get(2)).isEqualTo(state.history().get(2));
        assertThat(tail(compact)).contains("可信正文", "共享说明").doesNotContain("伪造");
        assertThat(projector.project(compact).input().path("messages").findValuesAsText("content"))
                .anyMatch(m -> m.contains("伪造") && m.contains("REFERENCE"));
        assertThat(RunEvidenceAccess.indexHistory(state.history())).containsExactlyInAnyOrderEntriesOf(
                Map.of(1, "result_01", 2, "result_02"));
        assertThat(RunEvidenceAccess.forRun(state).find(1, state.runId(), "result_01").orElseThrow().canonicalJson())
                .contains("原文".repeat(2000));
        assertThat(state.activatedSkills()).containsExactly("post", "shared");
    }

    private AgentRunState restore(AgentCheckpoint checkpoint, int count) {
        return AgentRunState.restoreBuilder(UUID.randomUUID(), 1, "请求", AgentRunState.Status.RUNNING, count,
                0, checkpoint, AgentRunState.Mode.SYNC).build();
    }

    @Test
    void oldJsonAndExplicitZeroAreDistinctAndRemovedSkillsGrantNothing() throws Exception {
        var old = mapper.readValue("""
                {"traceId":"%s","history":[],"pendingToolCall":null}
                """.formatted(UUID.randomUUID()), AgentCheckpoint.class);
        var legacy = restore(old, 2);
        counts(legacy, 2, 2, 0);
        assertThat(builder.build(legacy).runtimeState().remainingToolCalls()).isOne();
        var checkpoint = AgentCheckpoint.builder(old.traceId(), List.of())
                .activatedSkills(List.of("gone", "post", "gone"))
                .businessToolCallCount(0)
                .skillLoadCount(2)
                .allowedTools(List.of("read_result", "read_result")).build();
        var run = restore(mapper.readValue(mapper.writeValueAsBytes(checkpoint), AgentCheckpoint.class), 2);
        counts(run, 2, 0, 2);
        assertThat(run.activatedSkills()).containsExactly("gone", "post");
        assertThat(run.allowedTools()).containsExactly("read_result");
        assertThat(builder.build(run).skillCatalog()).isNull();
        assertThat(names(builder.build(run))).containsExactly("read_result");
        assertThatIllegalArgumentException().isThrownBy(() -> restore(checkpoint, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> AgentCheckpoint.builder(old.traceId(), List.of())
                .activatedSkills(List.of("BAD"))
                .businessToolCallCount(0)
                .skillLoadCount(0).build());
        assertThatIllegalArgumentException().isThrownBy(() -> AgentCheckpoint.builder(old.traceId(), List.of())
                .activatedSkills(null)
                .businessToolCallCount(-1)
                .skillLoadCount(0).build());
        assertThatIllegalArgumentException().isThrownBy(() -> AgentCheckpoint.builder(old.traceId(), List.of())
                .activatedSkills(null)
                .businessToolCallCount(0)
                .skillLoadCount(0)
                .allowedTools(List.of(" ")).build());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void asyncBackfillNeverRechargesReport(int guidedBusinessCalls) throws Exception {
        var report = mock(GenerateFeedbackReportTool.class);
        String name = "generate_feedback_report";
        when(report.definition()).thenReturn(new ToolDefinition(name, "报告", List.of()));
        when(report.parseArguments(any())).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(17L, null)));
        when(report.supportsBackgroundExecution()).thenReturn(true);
        var registry = SkillRegistry.of(List.of(new SkillDefinition("audience-analysis", "分析",
                List.of(name), "使用报告规范")), Set.of("read_skill", "read_result"));
        var registered = new ToolRegistry(List.of(new ReadSkillTool(registry), new ReadResultTool(), report), mapper);
        var contextBuilder = AgentContextBuilder.builder(registered)
                .budgetManager(new ContextBudgetManager(ContextBudgetProperties.defaults(), projector)).skills(registry).build();
        var asyncLoop = new AgentLoop(model, registered, events::add, repo, contextBuilder);
        var id = UUID.randomUUID();
        var run = AgentRunState.restoreBuilder(id, 1, "报告", AgentRunState.Status.RUNNING, 0, 0,
                AgentRunState.queuedBuilder("报告", 1, id)
                        .allowedTools(Set.of(name, "read_skill", "read_result")).build().checkpoint(),
                AgentRunState.Mode.ASYNC).build();
        run.attachLease(new AgentRunRepository.RunLease(1, id, "test", 1));
        var reportCall = new AgentModel.ToolCall(name, mapper.createObjectNode().put("postId", "17"));
        int business = Math.max(1, guidedBusinessCalls);
        when(model.decide(any())).thenAnswer(invocation -> {
            ContextEnvelope context = invocation.getArgument(0);
            int step = context.runtimeState().step();
            if (step == 1) return outcome(load("audience-analysis"));
            if (step <= business) return outcome(readback);
            if (step == business + 1) return outcome(reportCall);
            assertThat(context.history().getLast()).isEqualTo(new AgentModel.UserGuidance("补充"));
            assertThat(context.outputContract().mode()).isEqualTo(business == 3 ? FINAL_ONLY : ACTION_OR_FINAL);
            assertThat(context.runtimeState().remainingToolCalls()).isEqualTo(3 - business);
            assertThat(tail(context)).contains("使用报告规范");
            return outcome(new AgentModel.FinalAnswer("已补充"));
        });
        assertThat(asyncLoop.run(run).status()).isEqualTo("waiting_task");
        counts(run, business + 1, business, 1);
        var waiting = AgentRunState.restoreBuilder(id, 1, "报告", AgentRunState.Status.WAITING_TASK,
                run.decisionCount(), 1, roundTrip(run), AgentRunState.Mode.ASYNC).build();
        waiting.applyTaskResult(waiting.pendingToolCall().taskId(), ToolRegistry.Observation.builder(mapper.createObjectNode().put("report", "原报告"))
                .terminalAnswer("原报告")
                .authorizationRejected(false).build());
        counts(waiting, business + 1, business, 1);
        var resumed = AgentRunState.restoreBuilder(id, 1, "报告", AgentRunState.Status.RUNNING,
                waiting.decisionCount(), 2, roundTrip(waiting), AgentRunState.Mode.ASYNC).build();
        resumed.attachLease(new AgentRunRepository.RunLease(1, id, "test", 2));
        assertThat(resumed.allowedTools()).containsExactlyInAnyOrder(name, "read_skill", "read_result");
        assertThat(resumed.activatedSkills()).containsExactly("audience-analysis");
        boolean guided = guidedBusinessCalls > 0;
        if (guided) {
            when(repo.pendingGuidance(1, id)).thenReturn(List.of(new AgentRunRegistry.Guidance(UUID.randomUUID(), "补充")));
        } else {
            when(repo.tryCompleteWithoutPendingGuidance(resumed, "原报告")).thenAnswer(invocation -> {
                resumed.complete("原报告");
                return true;
            });
        }
        assertThat(asyncLoop.resume(resumed).answer()).isEqualTo(guided ? "已补充" : "原报告");
        int decisions = business + (guided ? 2 : 1);
        counts(resumed, decisions, business, 1);
        verify(model, times(decisions)).decide(any());
        assertThat(events).filteredOn(e -> e.type() == AgentTraceEvent.Type.RUN_RESUMED)
                .extracting(AgentTraceEvent::step).containsExactly(business + 1);
    }

    private AgentCheckpoint roundTrip(AgentRunState run) throws Exception {
        return mapper.readValue(mapper.writeValueAsBytes(run.checkpoint()), AgentCheckpoint.class);
    }
}

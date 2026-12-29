package com.tongji.agent;

import com.tongji.agent.model.AgentModel;

import static com.tongji.agent.DecisionFixtures.outcome;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.context.AgentContextBuilder;
import static com.tongji.agent.AgentContextMatchers.allowed;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.tool.ToolResult;
import com.tongji.agent.trace.AgentTraceEvent;
import com.tongji.agent.trace.AgentTraceEvent.Outcome;
import com.tongji.agent.trace.AgentTraceEvent.Type;
import com.tongji.agent.trace.AgentTracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.tongji.agent.AgentContextMatchers.matchingContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AgentLoopTest {
    private static final long USER_ID = 42L;
    private static final String REQUEST = "比较帖子";

    private final AgentModel model = mock(AgentModel.class);
    private final ToolRegistry tools = mock(ToolRegistry.class);
    private final List<AgentTraceEvent> events = new ArrayList<>();
    private final AgentRunRepository runs = mock(AgentRunRepository.class);
    private final AgentLoop loop = new AgentLoop(model, tools, events::add, runs, AgentContextBuilder.builder(tools).build());
    private final AgentModel.ToolCall action = new AgentModel.ToolCall("search", JsonNodeFactory.instance.objectNode());
    private final ToolRegistry.Observation observation = ToolRegistry.Observation.builder(JsonNodeFactory.instance.objectNode().put("count", 2)).build();
    private final AgentModel.ToolExchange exchange = new AgentModel.ToolExchange(action, observation);

    @Test
    void stopsAtFailedCheckpointForUntrackedChat() {
        when(model.decide(matchingContext(REQUEST, List.of()))).thenReturn(outcome(action));
        var failure = new IllegalStateException("写入失败");
        org.mockito.Mockito.doThrow(failure).when(runs).saveCheckpoint(org.mockito.ArgumentMatchers.any());

        assertThat(catchThrowable(() -> loop.runSync(AgentLoop.SyncRunRequest.builder(REQUEST, USER_ID).build()))).isSameAs(failure);
        var state = org.mockito.ArgumentCaptor.forClass(AgentRunState.class);
        verify(runs).create(state.capture());
        assertThat(state.getValue().runId()).isNotNull();
        verify(runs).saveCheckpoint(state.getValue());
        verify(model).decide(matchingContext(REQUEST, List.of()));
        verifyNoMoreInteractions(runs, model);
        assertThat(events.getLast().type()).isEqualTo(Type.RUN_FAILED);
    }

    @BeforeEach
    void allowToolExecution() {
        when(tools.definitions()).thenReturn(List.of(new ToolDefinition("search", "搜索", List.of())));
        when(tools.invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(observation)));
    }

    @Test
    void resumesAfterTwoStepsAndAppliesPendingGuidanceOnce() {
        AgentRunRegistry registry = new AgentRunRegistry();
        UUID runId = UUID.randomUUID();
        AgentRunRegistry.Run run = registry.open(USER_ID, runId).orElseThrow();
        run.activate();
        AgentRunState state = AgentRunState.syncBuilder(REQUEST, USER_ID).run(run).build();
        List<List<AgentModel.HistoryEntry>> histories = new ArrayList<>();
        when(model.decide(matchingContext(REQUEST))).thenAnswer(invocation -> {
            ContextEnvelope context = invocation.getArgument(0);
            List<AgentModel.HistoryEntry> history = context.history();
            histories.add(List.copyOf(history));
            return outcome(histories.size() == 4 ? new AgentModel.FinalAnswer("完成") : action);
        });

        loop.step(state);
        assertThat(state.decisionCount()).isOne();
        assertThat(state.history()).containsExactly(exchange);
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
        loop.step(state);
        assertThat(state.decisionCount()).isEqualTo(2);
        assertThat(state.runId()).isEqualTo(runId);

        registry.submit(USER_ID, runId, UUID.randomUUID(), "先检查正文");
        registry.submit(USER_ID, runId, UUID.randomUUID(), "再比较图片");
        AgentLoop.Result result = loop.run(state);

        assertThat(histories.get(2)).hasSize(4);
        assertThat(histories.get(2).subList(0, 2)).containsExactly(exchange, exchange);
        assertThat(histories.get(2).get(2)).isInstanceOfSatisfying(AgentModel.UserGuidance.class, g -> {
            assertThat(g.message()).isEqualTo("先检查正文");
            assertThat(g.createdAtEpochMs()).isNotNull();
        });
        assertThat(histories.get(2).get(3)).isInstanceOfSatisfying(AgentModel.UserGuidance.class, g -> {
            assertThat(g.message()).isEqualTo("再比较图片");
            assertThat(g.createdAtEpochMs()).isNotNull();
        });
        var first = histories.get(2).get(2);
        var second = histories.get(2).get(3);
        assertThat(histories.get(3)).containsExactly(exchange, exchange, first, second, exchange);
        assertThat(run.finish()).isEmpty();
        assertThat(result).isEqualTo(new AgentLoop.Result("completed", "完成"));
        assertThat(state.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(events).extracting(AgentTraceEvent::type).containsSubsequence(
                Type.RUN_STARTED, Type.CONTEXT_BUILT, Type.MODEL_STARTED,
                Type.MODEL_COMPLETED, Type.TOOL_STARTED,
                Type.TOOL_COMPLETED, Type.GUIDANCE_APPLIED,
                Type.CONTEXT_BUILT, Type.MODEL_STARTED, Type.MODEL_COMPLETED,
                Type.RUN_COMPLETED);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_STARTED)).hasSize(1);
        assertThat(events).extracting(AgentTraceEvent::traceId).doesNotContainNull().containsOnly(events.getFirst().traceId());
        assertThat(events).extracting(AgentTraceEvent::runId).containsOnly(runId);
        assertThat(events).filteredOn(event -> event.type() == Type.MODEL_STARTED
                        || event.type() == Type.TOOL_STARTED)
                .extracting(AgentTraceEvent::step).containsExactly(1, 1, 2, 2, 3, 3, 4);
        assertThat(events).filteredOn(event -> event.type() == Type.MODEL_COMPLETED
                        || event.type() == Type.TOOL_COMPLETED)
                .allSatisfy(event -> assertThat(event.durationMs()).isNotNull().isGreaterThanOrEqualTo(0L));
        assertThat(events.stream().filter(event -> event.type() == Type.GUIDANCE_APPLIED)
                .map(AgentTraceEvent::guidanceCount).toList()).containsExactly(2);
        assertThat(events.stream().filter(event -> event.type() == Type.CONTEXT_BUILT)).hasSize(4);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_COMPLETED)).hasSize(1);
        loop.step(state);
        assertThat(loop.run(state)).isEqualTo(result);
        assertThat(histories).hasSize(4);
        verify(tools, times(3)).invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC));
        verify(tools, times(4)).definitions();
        verifyNoMoreInteractions(tools);
    }

    @Test
    void resumingDoesNotResetDecisionLimit() {
        AgentRunState state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        List<ContextEnvelope> contexts = new ArrayList<>();
        when(model.decide(matchingContext(REQUEST))).thenAnswer(invocation -> {
            contexts.add(invocation.getArgument(0));
            return outcome(action);
        });

        loop.step(state);
        loop.step(state);
        AgentLoop.Result result = loop.run(state);

        assertThat(result).isEqualTo(new AgentLoop.Result("step_limit", null));
        assertThat(state.status()).isEqualTo(AgentRunState.Status.STEP_LIMIT);
        loop.step(state);
        assertThat(loop.run(state)).isEqualTo(result);
        assertThat(state.decisionCount()).isEqualTo(3);
        assertThat(state.businessToolCallCount()).isEqualTo(3);
        assertThat(state.history()).containsExactly(exchange, exchange, exchange);
        assertThat(contexts).hasSize(4);
        assertThat(events).filteredOn(event -> event.step() == 4 && event.type() == Type.MODEL_COMPLETED)
                .extracting(AgentTraceEvent::outcome).containsExactly(Outcome.TOOL_CALL);
        for (int index = 0; index < contexts.size(); index++) {
            var runtime = contexts.get(index).runtimeState();
            assertThat(runtime.step()).isEqualTo(index + 1);
            assertThat(runtime.remainingDecisions()).isEqualTo(4 - index);
            assertThat(runtime.remainingToolCalls()).isEqualTo(3 - index);
        }
        assertThat(events).extracting(AgentTraceEvent::type)
                .contains(Type.RUN_STEP_LIMIT)
                .doesNotContain(Type.RUN_COMPLETED, Type.RUN_FAILED);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_STEP_LIMIT)).hasSize(1);
        assertThat(events).filteredOn(event -> event.type() == Type.TOOL_COMPLETED)
                .extracting(AgentTraceEvent::outcome)
                .containsExactly(Outcome.EXECUTED, Outcome.EXECUTED, Outcome.EXECUTED);
        verify(model, times(4)).decide(matchingContext(REQUEST));
        verify(tools, times(3)).invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC));
        verify(tools, times(4)).definitions();
        assertThat(events).filteredOn(event -> event.type() == Type.TOOL_STARTED).hasSize(3);
        verifyNoMoreInteractions(tools);
    }

    @Test
    void buildFailureDoesNotStartModel() {
        when(tools.definitions()).thenReturn(null);
        var state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        assertThat(catchThrowable(() -> loop.step(state))).isInstanceOf(IllegalArgumentException.class);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(Type.RUN_STARTED, Type.RUN_FAILED);
        assertThat(state.decisionCount()).isZero();
        verifyNoMoreInteractions(model);
    }

    @Test
    void emptyCatalogAllowsImmediateAnswer() {
        when(tools.definitions()).thenReturn(List.of());
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(new AgentModel.FinalAnswer("完成")));
        var state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        assertThat(loop.run(state)).isEqualTo(new AgentLoop.Result("completed", "完成"));
        assertThat(state.decisionCount()).isOne();
        verify(tools).definitions();
        verifyNoMoreInteractions(tools);
    }

    @Test
    void emptyCatalogActionFailsBeforeCountingDecision() {
        when(tools.definitions()).thenReturn(List.of());
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action));
        var state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        assertThat(catchThrowable(() -> loop.step(state))).isInstanceOf(IllegalStateException.class)
                .hasMessage("模型返回了无效的 Agent 决策");
        assertThat(state.decisionCount()).isZero();
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(Type.RUN_STARTED, Type.CONTEXT_BUILT,
                Type.MODEL_STARTED, Type.MODEL_FAILED, Type.RUN_FAILED);
        verify(tools).definitions();
        verifyNoMoreInteractions(tools, runs);
    }

    @Test
    void measurementFailureStillAllowsDecision() {
        var builder = mock(AgentContextBuilder.class);
        var state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        var context = mock(ContextEnvelope.class);
        when(builder.budget(state)).thenReturn(AgentRunState.ExecutionBudget.remaining(state, false));
        when(builder.buildTurn(state)).thenReturn(new AgentContextBuilder.Turn(context, null));
        when(context.measurePayloadSizes(org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException());
        when(model.decide(context)).thenReturn(outcome(new AgentModel.FinalAnswer("完成")));
        var resilient = new AgentLoop(model, tools, events::add, runs, builder);
        assertThat(resilient.run(state)).isEqualTo(new AgentLoop.Result("completed", "完成"));
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(Type.RUN_STARTED,
                Type.MODEL_STARTED, Type.MODEL_COMPLETED, Type.RUN_COMPLETED);
    }

    @Test
    void directFinalAnswerCompletesOnceWithoutToolEvents() {
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(new AgentModel.FinalAnswer("直接回答")));
        AgentRunState state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();

        assertThat(loop.run(state)).isEqualTo(new AgentLoop.Result("completed", "直接回答"));
        loop.step(state);

        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(
                Type.RUN_STARTED, Type.CONTEXT_BUILT, Type.MODEL_STARTED,
                Type.MODEL_COMPLETED, Type.RUN_COMPLETED);
        assertThat(events.get(3).outcome()).isEqualTo(Outcome.FINAL_ANSWER);
    }

    @Test
    void authorizationRejectionIsRecordedAndLoopCanContinue() {
        AgentRunState rejected = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        ToolRegistry.Observation rejection = ToolRegistry.Observation.builder(JsonNodeFactory.instance.objectNode())
                .authorizationRejected(true).build();
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action)).thenAnswer(invocation -> {
            ContextEnvelope next = invocation.getArgument(0);
            assertThat(next.runtimeState().remainingToolCalls()).isEqualTo(2);
            return outcome(new AgentModel.FinalAnswer("已拒绝"));
        });
        when(tools.invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(rejection)));

        assertThat(loop.run(rejected)).isEqualTo(new AgentLoop.Result("completed", "已拒绝"));
        assertThat(events).extracting(AgentTraceEvent::type).containsSubsequence(
                Type.TOOL_STARTED, Type.TOOL_COMPLETED,
                Type.MODEL_STARTED, Type.RUN_COMPLETED);
        assertThat(events.stream().filter(event -> event.type() == Type.TOOL_COMPLETED)
                .map(AgentTraceEvent::outcome).toList()).containsExactly(Outcome.REJECTED);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_COMPLETED)).hasSize(1);
    }

    @Test
    void terminalToolAnswerCompletesOnce() {
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action));
        AgentRunState terminal = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        ToolRegistry.Observation terminalObservation = ToolRegistry.Observation.builder(JsonNodeFactory.instance.objectNode())
                .terminalAnswer("终态答案")
                .authorizationRejected(false).build();
        when(tools.invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(terminalObservation)));
        assertThat(loop.run(terminal)).isEqualTo(new AgentLoop.Result("completed", "终态答案"));
        assertThat(events).extracting(AgentTraceEvent::type).containsSubsequence(
                Type.TOOL_COMPLETED, Type.RUN_COMPLETED);
        assertThat(events.stream().filter(event -> event.type() == Type.TOOL_COMPLETED)
                .map(AgentTraceEvent::outcome).toList()).containsExactly(Outcome.TERMINAL_ANSWER);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_COMPLETED)).hasSize(1);
    }

    @Test
    void modelFailureIsTracedAndRethrownUnchanged() {
        IllegalArgumentException modelFailure = new IllegalArgumentException("model detail");
        when(model.decide(matchingContext(REQUEST))).thenThrow(modelFailure);
        assertThat(catchThrowable(() -> loop.run(AgentRunState.syncBuilder(REQUEST, USER_ID).build())))
                .isSameAs(modelFailure);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(
                Type.RUN_STARTED, Type.CONTEXT_BUILT, Type.MODEL_STARTED,
                Type.MODEL_FAILED, Type.RUN_FAILED);
        assertThat(events.get(3).errorType()).isEqualTo("IllegalArgumentException");
    }

    @Test
    void toolFailureIsTracedAndRethrownUnchanged() {
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action));
        IllegalStateException toolFailure = new IllegalStateException("tool detail");
        when(tools.invoke(eq(action.name()), eq(action.arguments()), allowed(USER_ID, null, AgentRunState.Mode.SYNC))).thenThrow(toolFailure);
        assertThat(catchThrowable(() -> loop.run(AgentRunState.syncBuilder(REQUEST, USER_ID).build())))
                .isSameAs(toolFailure);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(
                Type.RUN_STARTED, Type.CONTEXT_BUILT, Type.MODEL_STARTED,
                Type.MODEL_COMPLETED, Type.TOOL_STARTED,
                Type.TOOL_FAILED, Type.RUN_FAILED);
        assertThat(events.get(5).errorType()).isEqualTo("IllegalStateException");
    }

    @Test
    void tracerFailureDoesNotInterruptAgentRun() {
        AgentTracer brokenTracer = event -> { throw new IllegalStateException("trace down"); };
        AgentLoop resilientLoop = new AgentLoop(model, tools, brokenTracer, runs, AgentContextBuilder.builder(tools).build());
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(new AgentModel.FinalAnswer("完成")));

        assertThat(resilientLoop.runSync(AgentLoop.SyncRunRequest.builder(REQUEST, USER_ID).build())).isEqualTo(new AgentLoop.Result("completed", "完成"));
    }

    @Test
    void asyncBackgroundToolSuspendsWithCheckpointAndPendingTrace() {
        UUID runId = UUID.randomUUID();
        AgentRunState state = AgentRunState.restoreBuilder(runId, USER_ID, REQUEST, AgentRunState.Status.RUNNING, 0, 1,
                AgentRunState.queuedBuilder(REQUEST, USER_ID, runId).build().checkpoint(),
                AgentRunState.Mode.ASYNC).build();
        state.attachLease(new AgentRunRepository.RunLease(USER_ID, runId, "test", 1));
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action));
        when(tools.invoke(eq(action.name()), eq(action.arguments()),
                allowed(USER_ID, runId, AgentRunState.Mode.ASYNC), anyList()))
                .thenReturn(Optional.of(new ToolResult.Pending(runId)));

        loop.step(state);

        assertThat(state.status()).isEqualTo(AgentRunState.Status.WAITING_TASK);
        assertThat(state.pendingToolCall()).isEqualTo(new AgentCheckpoint.PendingToolCall(runId, action));
        assertThat(state.checkpoint().pendingToolCall()).isEqualTo(state.pendingToolCall());
        verify(runs, atLeastOnce()).requireRunLease(state.lease());
        verify(runs).pendingGuidance(USER_ID, runId);
        verify(runs).suspendWithTask(state);
        verifyNoMoreInteractions(runs);
        assertThat(events).extracting(AgentTraceEvent::type).containsSubsequence(
                Type.TOOL_STARTED, Type.TOOL_PENDING, Type.RUN_WAITING_TASK)
                .doesNotContain(Type.TOOL_COMPLETED);
    }

    private AgentRunState resumedReport() {
        var report = ToolRegistry.Observation.builder(JsonNodeFactory.instance.objectNode().put("report", "报告"))
                .terminalAnswer("报告")
                .authorizationRejected(false).build();
        var checkpoint = AgentCheckpoint.builder(UUID.randomUUID(),
                List.of(new AgentModel.ToolExchange(action, report))).build();
        var state = AgentRunState.restoreBuilder(UUID.randomUUID(), USER_ID, REQUEST, AgentRunState.Status.RUNNING,
                1, 2, checkpoint, AgentRunState.Mode.ASYNC).build();
        state.attachLease(new AgentRunRepository.RunLease(USER_ID, state.runId(), "test", 1));
        return state;
    }

    @Test
    void leaseLostDuringDirectCompletionDoesNotEmitTerminalEvents() {
        var state = resumedReport();
        var failure = new AgentRunRepository.LeaseLostException(state.runId());
        when(runs.tryCompleteWithoutPendingGuidance(state, "报告")).thenThrow(failure);

        assertThat(catchThrowable(() -> loop.resume(state))).isSameAs(failure);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(Type.RUN_RESUMED, Type.TOOL_COMPLETED);
        verifyNoMoreInteractions(model, tools);
    }

    @Test
    void resumeCompletesPersistedTerminalObservationWithoutAnotherDecision() {
        var state = resumedReport();
        when(runs.tryCompleteWithoutPendingGuidance(state, "报告")).thenAnswer(invocation -> {
            state.complete("报告");
            state.incrementVersion();
            return true;
        });

        AgentLoop.Result result = loop.resume(state);

        assertThat(result).isEqualTo(new AgentLoop.Result("completed", "报告"));
        assertThat(state.decisionCount()).isOne();
        assertThat(state.answer()).isEqualTo("报告");
        verify(runs, atLeastOnce()).requireRunLease(state.lease());
        verify(runs).tryCompleteWithoutPendingGuidance(state, "报告");
        verifyNoMoreInteractions(runs, model, tools);
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(
                Type.RUN_RESUMED, Type.TOOL_COMPLETED, Type.RUN_COMPLETED);
        assertThat(events).extracting(AgentTraceEvent::traceId).containsOnly(state.traceId());
    }

    @Test
    void nonTerminalObservationContinuesWithOriginalHistory() {
        var state = AgentRunState.restoreBuilder(UUID.randomUUID(), USER_ID, REQUEST, AgentRunState.Status.RUNNING,
                1, 3, AgentCheckpoint.builder(UUID.randomUUID(), List.of(exchange)).build(),
                AgentRunState.Mode.ASYNC).build();
        state.attachLease(new AgentRunRepository.RunLease(USER_ID, state.runId(), "test", 1));
        when(model.decide(matchingContext(REQUEST, List.of(exchange)))).thenReturn(outcome(new AgentModel.FinalAnswer("已完成比较")));

        assertThat(loop.resume(state).answer()).isEqualTo("已完成比较");
        assertThat(state.decisionCount()).isEqualTo(2);
        verify(runs, atLeastOnce()).requireRunLease(state.lease());
        verify(runs).complete(state);
        verify(runs).pendingGuidance(USER_ID, state.runId());
        verify(tools).definitions();
        verifyNoMoreInteractions(runs, tools);
    }

    @Test
    void resumeWithGuidanceContinuesNormalDecisionFlow() {
        var state = resumedReport();
        var terminalExchange = state.history().getLast();
        when(runs.tryCompleteWithoutPendingGuidance(state, "报告")).thenReturn(false);
        when(runs.pendingGuidance(USER_ID, state.runId())).thenReturn(List.of(
                new AgentRunRegistry.Guidance(UUID.randomUUID(), "再看正文")));
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(new AgentModel.FinalAnswer("完成")));

        assertThat(loop.resume(state)).isEqualTo(new AgentLoop.Result("completed", "完成"));

        verify(runs, atLeastOnce()).requireRunLease(state.lease());
        verify(runs).tryCompleteWithoutPendingGuidance(state, "报告");
        verify(model).decide(matchingContext(REQUEST, List.of(terminalExchange, new AgentModel.UserGuidance("再看正文"))));
        verify(runs).complete(state);
        assertThat(events).extracting(AgentTraceEvent::type).containsSubsequence(
                Type.RUN_RESUMED, Type.TOOL_COMPLETED, Type.GUIDANCE_APPLIED,
                Type.MODEL_STARTED, Type.RUN_COMPLETED);
        assertThat(events.stream().filter(event -> event.type() == Type.RUN_STARTED)).isEmpty();
    }

    @Test
    void creationConflictDoesNotCleanUpTheExistingRun() {
        var conflict = new DuplicateKeyException("duplicate");
        doThrow(conflict).when(runs).create(any());
        var request = AgentLoop.SyncRunRequest.builder(REQUEST, USER_ID).conversationId(UUID.randomUUID()).build();
        assertThat(catchThrowable(() -> loop.runSync(request)))
                .isInstanceOf(AgentLoop.RunAlreadyExistsException.class).hasCause(conflict);
        verify(runs).create(any());
        verifyNoMoreInteractions(runs);
        verifyNoInteractions(model);
        assertThat(events).isEmpty();
    }

    @Test
    void persistenceFailureAfterToolSuccessBelongsOnlyToRun() {
        var state = AgentRunState.syncBuilder(REQUEST, USER_ID).build();
        when(model.decide(matchingContext(REQUEST))).thenReturn(outcome(action));
        var failure = new IllegalStateException("写入失败");
        doThrow(failure).when(runs).saveCheckpoint(state);
        assertThat(catchThrowable(() -> loop.step(state))).isSameAs(failure);
        assertThat(state.decisionCount()).isOne();
        assertThat(state.businessToolCallCount()).isOne();
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(Type.RUN_STARTED,
                Type.CONTEXT_BUILT, Type.MODEL_STARTED, Type.MODEL_COMPLETED, Type.TOOL_STARTED,
                Type.TOOL_COMPLETED, Type.RUN_FAILED);
    }
}

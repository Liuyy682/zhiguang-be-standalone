package com.tongji.agent;

import com.tongji.agent.model.AgentModel;

import static com.tongji.agent.DecisionFixtures.outcome;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.*;
import com.tongji.agent.tool.*;
import com.tongji.agent.trace.*;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.tongji.agent.trace.AgentTraceEvent.Type.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AgentBudgetFailureTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentModel model = mock(AgentModel.class);
    private final ToolRegistry tools = new ToolRegistry(List.of(new ReadResultTool()), mapper);
    private final AgentRunRepository repository = mock(AgentRunRepository.class);
    private final AgentRunState state = AgentRunState.syncBuilder("敏感问题", 9).build();

    static AgentContextBuilder tinyBuilder(ToolRegistry registry) {
        return AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(
                new ContextBudgetProperties(2, 1, 1, 1, 1, 0, 0, 1), new ContextProjector(new ObjectMapper()))).build();
    }

    @Test
    void failingTracerAndPersistencePreserveBudgetFailureWithoutStartingModel() {
        var events = new ArrayList<AgentTraceEvent>();
        var loop = new AgentLoop(model, tools, event -> {
            events.add(event);
            throw new IllegalStateException("追踪不可用");
        }, repository, tinyBuilder(tools));
        doThrow(new IllegalStateException("数据库离线")).when(repository).failSyncRun(state, "上下文超出限制");
        var failure = assertThrows(ContextBudgetExceededException.class, () -> loop.step(state));
        assertThat(failure).hasMessage("上下文超出限制");
        assertThat(events).extracting(AgentTraceEvent::type).containsExactly(RUN_STARTED, CONTEXT_BUDGET_EXCEEDED, RUN_FAILED);
        assertThat(events.get(1).budgetSummary()).isSameAs(failure.budgetSummary());
        assertThat(state.decisionCount()).isZero();
        verifyNoInteractions(model);
        verify(repository).failSyncRun(state, "上下文超出限制");
        verifyNoMoreInteractions(repository);
    }

    @Test
    void disabledImageToolCannotBypassCatalog() {
        var image = mock(PostImagesTool.class);
        when(image.definition()).thenReturn(new ToolDefinition("get_post_images", "图片", List.of()));
        var registry = new ToolRegistry(List.of(image, new ReadResultTool()), mapper);
        var builder = AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(
                new ContextBudgetProperties(8000, 100, 5000, 4000, 1000, 0, 0, 1), new ContextProjector(mapper))).build();
        var loop = new AgentLoop(model, registry, event -> {}, repository, builder);
        when(model.decide(any())).thenAnswer(call -> {
            ContextEnvelope envelope = call.getArgument(0);
            assertThat(envelope.toolDefinitions()).extracting(ToolDefinition::name).containsExactly("read_result");
            return outcome(new AgentModel.ToolCall("get_post_images", mapper.createObjectNode()));
        });
        assertThatThrownBy(() -> loop.step(state)).hasMessage("模型返回了无效的 Agent 决策");
        assertThat(state.decisionCount()).isZero();
        verify(image, never()).parseArguments(any());
        verifyNoInteractions(repository);
    }

    @Test
    void logsOnlyBudgetStatisticsOnSuccessAndFailure() {
        var logger = (Logger) LoggerFactory.getLogger(LoggingAgentTracer.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var tracer = new LoggingAgentTracer();
            state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_post",
                    mapper.createObjectNode().put("cursor", "privateCursor")), ToolRegistry.Observation.builder(mapper.createObjectNode().put("content", "敏感内容"))
                            .images(List.of(new PostImagesTool.Image(1, "https://secret"))).build()));
            var envelope = AgentContextBuilder.builder(tools).build().build(state);
            var built = AgentTraceEvent.contextBuilt(state.traceId(), state.runId(), 1, envelope);
            assertThat(built.budgetSummary()).isSameAs(envelope.budgetSummary());
            tracer.record(built);
            var failure = assertThrows(ContextBudgetExceededException.class, () -> tinyBuilder(tools).build(state));
            tracer.record(AgentTraceEvent.contextBudgetExceeded(state.traceId(), state.runId(), 2, failure));
            assertThat(appender.list).hasSize(2);
            for (var event : appender.list) {
                assertThat(event.getFormattedMessage()).contains("payloadBytes=", "totalPayloadBytes=", "originalPayloadBytes=",
                        "originalEffectiveBytes=", "effectiveInputBytes=", "historyBytes=", "toolResultsBytes=",
                        "budgetLimitBytes=", "originalImageCount=", "imageCount=", "pruningReasons=", "exceededDimensions=")
                        .doesNotContain("敏感", "https://", "privateCursor", "content", "cursor");
            }
            assertThat(appender.list.getLast().getFormattedMessage()).contains("TOTAL_INPUT", "HISTORY", "TOOL_RESULTS", "IMAGES");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void jdbcChangesMemoryOnlyAfterSuccessfulGuardedUpdate() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.getDataSource()).thenReturn(mock(DataSource.class));
        var runs = JdbcAgentRunRepository.builder(jdbc, mapper, new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5)).build();
        when(jdbc.update(contains("execution_mode = 'SYNC'"), eq("超限"), eq(9L), eq(state.runId().toString()), eq(0L)))
                .thenReturn(0, 1);
        assertThatIllegalArgumentException().isThrownBy(() -> runs.failSyncRun(state, " "));
        assertThatIllegalArgumentException().isThrownBy(() ->
                runs.failSyncRun(AgentRunState.queuedBuilder("问题", 9, state.runId()).build(), "超限"));
        assertThrows(OptimisticLockingFailureException.class, () -> runs.failSyncRun(state, "超限"));
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(state.version()).isZero();
        runs.failSyncRun(state, "超限");
        assertThat(state.status()).isEqualTo(AgentRunState.Status.FAILED);
        assertThat(state.version()).isOne();
        assertThatIllegalStateException().isThrownBy(state::fail);
    }

    @Test
    void syncConversationBudgetFailureIsNotCleanedUpTwiceAfterAbort() {
        var loop = new AgentLoop(model, tools, event -> {}, repository, tinyBuilder(tools));
        doAnswer(invocation -> {
            invocation.<AgentRunState>getArgument(0).abortSync();
            return null;
        }).when(repository).failSyncRun(any(), eq("上下文超出限制"));
        var request = AgentLoop.SyncRunRequest.builder("问题", 9).conversationId(UUID.randomUUID()).build();

        assertThrows(ContextBudgetExceededException.class, () -> loop.runSync(request));

        verify(repository).create(any());
        verify(repository).failSyncRun(any(), eq("上下文超出限制"));
        verifyNoMoreInteractions(repository);
        verifyNoInteractions(model);
    }
}

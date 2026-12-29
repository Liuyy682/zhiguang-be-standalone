package com.tongji.agent;

import com.tongji.agent.model.AgentModel;

import static com.tongji.agent.DecisionFixtures.outcome;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.context.AgentContextBuilder;
import static com.tongji.agent.AgentContextMatchers.allowed;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.tool.ToolResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.dao.DuplicateKeyException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.tongji.agent.AgentContextMatchers.matchingContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 需预先在目标 MySQL 中创建 db/schema.sql 定义的 agent_run 表。 */
class AgentCheckpointRecoveryTest {

    private static final long USER_ID = 872001L;
    private static final String URL = System.getenv("AGENT_TEST_MYSQL_URL");
    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private JdbcAgentRunRepository repository;

    @BeforeEach
    void connectWhenConfigured() {
        assumeTrue(URL != null && !URL.isBlank(), "AGENT_TEST_MYSQL_URL 未配置，跳过 MySQL 集成测试");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        repository = JdbcAgentRunRepository.builder(jdbc, mapper, new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5)).build();
    }

    private final UUID runId = UUID.randomUUID();

    @AfterEach
    void cleanup() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM agent_run WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
        }
    }

    private AgentRunState create(String message) {
        var run = new AgentRunRegistry().open(USER_ID, runId).orElseThrow();
        var state = AgentRunState.syncBuilder(message, USER_ID).run(run).build();
        repository.create(state);
        return state;
    }

    @Test
    void resumesAfterThirdDecisionFailsWithoutReplayingTools() {
        var state = create("分析帖子");
        var post = new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "1"));
        var comments = new AgentModel.ToolCall("list_post_comments", post.arguments());
        var body = ToolRegistry.Observation.builder(mapper.createObjectNode().put("title", "正文")).build();
        var replies = ToolRegistry.Observation.builder(mapper.createObjectNode().put("text", "评论")).build();
        var tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new com.tongji.agent.tool.ToolDefinition("read_post", "读取", List.of()),
                new com.tongji.agent.tool.ToolDefinition("list_post_comments", "评论", List.of())));
        when(tools.invoke(eq(post.name()), eq(post.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(body)));
        when(tools.invoke(eq(comments.name()), eq(comments.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(replies)));
        var model = mock(AgentModel.class);
        when(model.decide(matchingContext(state.message()))).thenReturn(outcome(post), outcome(comments))
                .thenThrow(new IllegalStateException("模型不可用"));
        var loop = new AgentLoop(model, tools, event -> { }, repository, AgentContextBuilder.builder(tools).build());
        assertThatThrownBy(() -> loop.run(state)).hasMessage("模型不可用");

        var fresh = JdbcAgentRunRepository.builder(new JdbcTemplate(new DriverManagerDataSource(URL)), new ObjectMapper(),
                new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5)).build();
        var restored = fresh.load(USER_ID, runId).orElseThrow();
        assertThat(restored.run()).isNull();
        assertThat(restored.traceId()).isEqualTo(state.traceId());
        assertThat(restored.version()).isEqualTo(2);
        assertThat(restored.decisionCount()).isEqualTo(2);
        List<AgentModel.HistoryEntry> history = List.of(new AgentModel.ToolExchange(post, body),
                new AgentModel.ToolExchange(comments, replies));
        var next = mock(AgentModel.class);
        when(next.decide(matchingContext("分析帖子", history))).thenReturn(outcome(new AgentModel.FinalAnswer("分析完成")));
        var resumed = new AgentLoop(next, tools, event -> { }, fresh, AgentContextBuilder.builder(tools).build());
        var result = resumed.run(restored);
        var completed = fresh.load(USER_ID, runId).orElseThrow();
        assertThat(completed.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(completed.answer()).isEqualTo("分析完成");
        assertThat(completed.decisionCount()).isEqualTo(3);
        assertThat(completed.version()).isEqualTo(3);
        assertThat(resumed.run(completed)).isEqualTo(result);
        verify(next).decide(matchingContext("分析帖子", history));
        verify(tools).invoke(eq(post.name()), eq(post.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC));
        verify(tools).invoke(eq(comments.name()), eq(comments.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC));
        verify(tools, org.mockito.Mockito.times(4)).definitions();
        verifyNoMoreInteractions(next, tools);
        assertThatThrownBy(() -> fresh.complete(completed)).isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void restoresLegacyBusinessQuotaAndPersistsSkillPolicy() {
        var state = create("技能恢复");
        jdbc.update("""
                UPDATE agent_run SET decision_count = 2,
                  checkpoint_json = JSON_OBJECT('traceId', ?, 'history', JSON_ARRAY(), 'pendingToolCall', NULL)
                WHERE user_id = ? AND run_id = ?
                """, state.traceId().toString(), USER_ID, runId.toString());
        var legacy = repository.load(USER_ID, runId).orElseThrow();
        assertThat(legacy.businessToolCallCount()).isEqualTo(2);
        assertThat(AgentRunState.ExecutionBudget.remaining(legacy, true).business()).isOne();
        legacy.incrementDecisionCount();
        legacy.incrementSkillLoadCount();
        legacy.activateSkill("audience-analysis");
        repository.saveCheckpoint(legacy);
        var restored = repository.load(USER_ID, runId).orElseThrow();
        assertThat(restored.activatedSkills()).containsExactly("audience-analysis");
        assertThat(restored.businessToolCallCount()).isEqualTo(2);
        assertThat(restored.skillLoadCount()).isOne();
    }

    @Test
    void isolatesOwnersAndRejectsStaleWriters() {
        var state = create("查看图片");
        assertThat(repository.load(USER_ID + 1, runId)).isEmpty();
        assertThatThrownBy(() -> repository.create(state)).isInstanceOf(DuplicateKeyException.class);
        var stale = repository.load(USER_ID, runId).orElseThrow();
        state.addHistoryEntry(new AgentModel.UserGuidance("优先检查第1张图片"));
        state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("get_post_images",
                mapper.createObjectNode().put("postId", "1")), ToolRegistry.Observation.builder(mapper.createObjectNode())
                        .images(List.of(new PostImagesTool.Image(1, "https://cdn.example/1.jpg"))).build()));
        state.incrementDecisionCount();
        repository.saveCheckpoint(state);
        assertThat(state.version()).isOne();
        assertThat(stale.version()).isZero();
        assertThatThrownBy(() -> repository.saveCheckpoint(stale)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(repository.load(USER_ID, runId).orElseThrow().history()).isEqualTo(state.history());
    }

    @Test
    void disablesToolsAtDecisionLimit() {
        var state = create("权限");
        AgentModel.ToolCall call = new AgentModel.ToolCall("probe", JsonNodeFactory.instance.objectNode());
        AgentModel model = mock(AgentModel.class);
        when(model.decide(matchingContext("权限"))).thenReturn(outcome(call));
        ToolRegistry tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new com.tongji.agent.tool.ToolDefinition("probe", "探测", List.of())));
        when(tools.invoke(eq(call.name()), eq(call.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC)))
                .thenReturn(Optional.of(new ToolResult.Completed(
                        ToolRegistry.Observation.builder(JsonNodeFactory.instance.objectNode()).build())));

        var loop = new AgentLoop(model, tools, event -> { }, repository, AgentContextBuilder.builder(tools).build());
        loop.step(state);
        loop.run(repository.load(USER_ID, runId).orElseThrow());

        org.mockito.Mockito.verify(tools, org.mockito.Mockito.times(3))
                .invoke(eq(call.name()), eq(call.arguments()), allowed(USER_ID, runId, AgentRunState.Mode.SYNC));
        assertThat(repository.load(USER_ID, runId).orElseThrow().status()).isEqualTo(AgentRunState.Status.STEP_LIMIT);
    }

    @Test
    void loadsLegacyCheckpointWithoutPendingToolCall() {
        var state = create("旧快照");
        jdbc.update("UPDATE agent_run SET checkpoint_json = JSON_REMOVE(checkpoint_json, '$.pendingToolCall') "
                + "WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
        assertThat(repository.load(USER_ID, runId).orElseThrow().checkpoint()).isEqualTo(state.checkpoint());
        assertThat(repository.getSnapshot(USER_ID, runId)).isEmpty();
    }

    @Test
    void persistsTerminalStateAndRejectsMalformedSnapshot() {
        var state = create("终态");
        AgentModel model = mock(AgentModel.class);
        ToolRegistry checkpointTools = mock(ToolRegistry.class);
        when(checkpointTools.definitions()).thenReturn(List.of(new com.tongji.agent.tool.ToolDefinition("read_post", "读取", List.of())));
        when(model.decide(matchingContext("终态"))).thenReturn(outcome(new AgentModel.FinalAnswer("结束")));
        new AgentLoop(model, checkpointTools, event -> { }, repository, AgentContextBuilder.builder(checkpointTools).build()).step(state);
        AgentRunState completed = repository.load(USER_ID, runId).orElseThrow();
        assertThat(completed.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(completed.answer()).isEqualTo("结束");
        jdbc.update("UPDATE agent_run SET checkpoint_json = '{}' WHERE user_id = ? AND run_id = ?",
                USER_ID, runId.toString());
        assertThatThrownBy(() -> repository.load(USER_ID, runId)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readbackCursorSurvivesMysqlJsonRoundTrip() {
        var state = create("分页");
        var data = mapper.createObjectNode().put("z", "中文🙂");
        data.putArray("a").addObject().put("longKey", "尾").put("b", "开头");
        state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_post", mapper.createObjectNode()),
                ToolRegistry.Observation.builder(data).build()));
        var tool = new com.tongji.agent.tool.ReadResultTool();
        var args = mapper.createObjectNode().put("resultId", "result_01").put("limit", 9);
        var original = ReadResultToolTest.context(state);
        var first = tool.execute(tool.parseArguments(args).orElseThrow(), original);
        assertThat(first.nextCursor()).isNotNull();
        state.incrementDecisionCount();
        state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("read_result", args.deepCopy()),
                ToolRegistry.Observation.builder(mapper.valueToTree(first)).build()));
        state.incrementDecisionCount();
        repository.saveCheckpoint(state);
        assertThat(repository.load(USER_ID + 1, runId)).isEmpty();
        var restored = ReadResultToolTest.context(repository.load(USER_ID, runId).orElseThrow());
        args.put("cursor", first.nextCursor()).put("limit", 8000);
        var next = tool.parseArguments(args).orElseThrow();
        var second = tool.execute(next, restored);
        assertThat(second).isEqualTo(tool.execute(next, original));
        assertThat(second.nextCursor()).isNull();
        assertThat(first.content() + second.content()).isEqualTo(
                original.evidenceAccess().find(USER_ID, runId, "result_01").orElseThrow().canonicalJson());
        assertThat(restored.evidenceAccess().find(USER_ID + 1, runId, "result_01")).isEmpty();
    }

    @Test
    void synchronousBudgetFailureIsPersistedWithVersionGuard() {
        var state = create("超限");
        var stale = repository.load(USER_ID, runId).orElseThrow();
        var tools = new ToolRegistry(List.of(), mapper);
        var loop = new AgentLoop(mock(AgentModel.class), tools, event -> {}, repository,
                AgentBudgetFailureTest.tinyBuilder(tools));
        assertThatThrownBy(() -> loop.run(state)).isInstanceOf(com.tongji.agent.context.ContextBudgetExceededException.class);
        var saved = repository.load(USER_ID, runId).orElseThrow();
        assertThat(saved.status()).isEqualTo(AgentRunState.Status.FAILED);
        assertThat(saved.version()).isEqualTo(1);
        assertThat(state.version()).isEqualTo(saved.version());
        assertThat(state.status()).isEqualTo(saved.status());
        assertThatThrownBy(() -> repository.failSyncRun(stale, "覆盖")).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(jdbc.queryForObject("SELECT error_message FROM agent_run WHERE user_id=? AND run_id=?",
                String.class, USER_ID, runId.toString())).isEqualTo("上下文超出限制");
    }
}

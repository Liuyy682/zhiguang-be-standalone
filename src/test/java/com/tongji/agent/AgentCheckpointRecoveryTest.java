package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.context.AgentContextBuilder;
import com.tongji.agent.tool.ToolInvocationContext;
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
        repository = new JdbcAgentRunRepository(jdbc, mapper, new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5));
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
        var state = new AgentRunState(message, USER_ID, run);
        repository.create(state);
        return state;
    }

    @Test
    void resumesAfterThirdDecisionFailsWithoutReplayingTools() {
        var state = create("分析帖子");
        var post = new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "1"));
        var comments = new AgentModel.ToolCall("list_post_comments", post.arguments());
        var context = new ToolInvocationContext(USER_ID, true);
        var body = new ToolRegistry.Observation(mapper.createObjectNode().put("title", "正文"), List.of());
        var replies = new ToolRegistry.Observation(mapper.createObjectNode().put("text", "评论"), List.of());
        var tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new com.tongji.agent.tool.ToolDefinition("read_post", "读取", List.of())));
        when(tools.invoke(post.name(), post.arguments(), context))
                .thenReturn(Optional.of(new ToolResult.Completed(body)));
        when(tools.invoke(comments.name(), comments.arguments(), context))
                .thenReturn(Optional.of(new ToolResult.Completed(replies)));
        var model = mock(AgentModel.class);
        when(model.decide(matchingContext(state.message()))).thenReturn(post, comments)
                .thenThrow(new IllegalStateException("模型不可用"));
        var loop = new AgentLoop(model, tools, event -> { }, repository, new AgentContextBuilder(tools));
        assertThatThrownBy(() -> loop.run(state)).hasMessage("模型不可用");

        var fresh = new JdbcAgentRunRepository(new JdbcTemplate(new DriverManagerDataSource(URL)), new ObjectMapper(),
                new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5));
        var restored = fresh.load(USER_ID, runId).orElseThrow();
        assertThat(restored.run()).isNull();
        assertThat(restored.traceId()).isEqualTo(state.traceId());
        assertThat(restored.version()).isEqualTo(2);
        assertThat(restored.decisionCount()).isEqualTo(2);
        List<AgentModel.HistoryEntry> history = List.of(new AgentModel.ToolExchange(post, body),
                new AgentModel.ToolExchange(comments, replies));
        var next = mock(AgentModel.class);
        when(next.decide(matchingContext("分析帖子", history))).thenReturn(new AgentModel.FinalAnswer("分析完成"));
        var resumed = new AgentLoop(next, tools, event -> { }, fresh, new AgentContextBuilder(tools));
        var result = resumed.run(restored);
        var completed = fresh.load(USER_ID, runId).orElseThrow();
        assertThat(completed.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(completed.answer()).isEqualTo("分析完成");
        assertThat(completed.decisionCount()).isEqualTo(3);
        assertThat(completed.version()).isEqualTo(3);
        assertThat(resumed.run(completed)).isEqualTo(result);
        verify(next).decide(matchingContext("分析帖子", history));
        verify(tools).invoke(post.name(), post.arguments(), context);
        verify(tools).invoke(comments.name(), comments.arguments(), context);
        verify(tools, org.mockito.Mockito.times(4)).definitions();
        verifyNoMoreInteractions(next, tools);
        assertThatThrownBy(() -> fresh.complete(completed)).isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void isolatesOwnersAndRejectsStaleWriters() {
        var state = create("查看图片");
        assertThat(repository.load(USER_ID + 1, runId)).isEmpty();
        assertThatThrownBy(() -> repository.create(state)).isInstanceOf(DuplicateKeyException.class);
        var stale = repository.load(USER_ID, runId).orElseThrow();
        state.addHistoryEntry(new AgentModel.UserGuidance("优先检查第1张图片"));
        state.addHistoryEntry(new AgentModel.ToolExchange(new AgentModel.ToolCall("get_post_images",
                mapper.createObjectNode().put("postId", "1")), new ToolRegistry.Observation(
                mapper.createObjectNode(), List.of(new PostImagesTool.Image(1, "https://cdn.example/1.jpg")))));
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
        when(model.decide(matchingContext("权限"))).thenReturn(call);
        ToolRegistry tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new com.tongji.agent.tool.ToolDefinition("probe", "探测", List.of())));
        ToolInvocationContext allowed = new ToolInvocationContext(USER_ID, true);
        when(tools.invoke(eq(call.name()), eq(call.arguments()), eq(allowed)))
                .thenReturn(Optional.of(new ToolResult.Completed(
                        new ToolRegistry.Observation(JsonNodeFactory.instance.objectNode(), List.of()))));

        var loop = new AgentLoop(model, tools, event -> { }, repository, new AgentContextBuilder(tools));
        loop.step(state);
        loop.run(repository.load(USER_ID, runId).orElseThrow());

        org.mockito.Mockito.verify(tools, org.mockito.Mockito.times(3))
                .invoke(eq(call.name()), eq(call.arguments()), eq(allowed));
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
        when(model.decide(matchingContext("终态"))).thenReturn(new AgentModel.FinalAnswer("结束"));
        new AgentLoop(model, checkpointTools, event -> { }, repository, new AgentContextBuilder(checkpointTools)).step(state);
        AgentRunState completed = repository.load(USER_ID, runId).orElseThrow();
        assertThat(completed.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(completed.answer()).isEqualTo("结束");
        jdbc.update("UPDATE agent_run SET checkpoint_json = '{}' WHERE user_id = ? AND run_id = ?",
                USER_ID, runId.toString());
        assertThatThrownBy(() -> repository.load(USER_ID, runId)).isInstanceOf(IllegalStateException.class);
    }
}

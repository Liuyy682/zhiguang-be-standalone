package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.tool.GenerateFeedbackReportTool;
import com.tongji.agent.tool.GetPostMetricsTool;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ReadPostTool;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.knowpost.comment.PostCommentService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 需预先在目标 MySQL 中创建 db/schema.sql 定义的 Agent 表。 */
class AgentAsyncIntegrationTest {

    private static final long USER_ID = 872002L;
    private static final String URL = System.getenv("AGENT_TEST_MYSQL_URL");
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<UUID> runIds = new ArrayList<>();
    private JdbcTemplate jdbc;
    private JdbcAgentRunRepository repository;
    private ThreadPoolTaskExecutor runExecutor;
    private ThreadPoolTaskExecutor taskExecutor;
    private ThreadPoolTaskScheduler leaseScheduler;
    private AgentTaskProperties taskProperties;

    @BeforeEach
    void connectWhenConfigured() {
        assumeTrue(URL != null && !URL.isBlank(), "AGENT_TEST_MYSQL_URL 未配置，跳过 MySQL 集成测试");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        taskProperties = new AgentTaskProperties(3, 1, 3, 10);
        repository = new JdbcAgentRunRepository(jdbc, mapper, taskProperties);
        runExecutor = executor("agent-run-test-");
        taskExecutor = executor("agent-task-test-");
        leaseScheduler = new ThreadPoolTaskScheduler();
        leaseScheduler.setPoolSize(1);
        leaseScheduler.setRemoveOnCancelPolicy(true);
        leaseScheduler.initialize();
    }

    @AfterEach
    void cleanup() {
        if (jdbc != null) {
            for (UUID runId : runIds) {
                jdbc.update("DELETE FROM agent_guidance WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
                jdbc.update("DELETE FROM agent_task WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
                jdbc.update("DELETE FROM agent_run WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
            }
        }
        if (runExecutor != null) runExecutor.shutdown();
        if (taskExecutor != null) taskExecutor.shutdown();
        if (leaseScheduler != null) leaseScheduler.shutdown();
    }

    @Test
    void blockedReportDoesNotOccupySingleRunThreadAndPersistsGuidanceAndResult() throws Exception {
        UUID reportRunId = UUID.randomUUID();
        UUID ordinaryRunId = UUID.randomUUID();
        runIds.add(reportRunId);
        runIds.add(ordinaryRunId);

        var posts = mock(KnowPostMapper.class);
        var body = mock(ReadPostTool.class);
        var images = mock(PostImagesTool.class);
        var comments = mock(PostCommentService.class);
        var metrics = mock(GetPostMetricsTool.class);
        var completion = mock(AgentCompletionClient.class);
        var report = new GenerateFeedbackReportTool(posts, body, images, comments, metrics, completion, mapper);
        when(posts.findById(17L)).thenReturn(KnowPost.builder().id(17L).creatorId(USER_ID)
                .title("周末路线").status("published").visible("public").build());
        when(body.execute(any(), any())).thenReturn(
                new ReadPostTool.Observation("17", "ok", "周末路线", "从北门出发。", 0, 6, null));
        when(images.execute(any(), any())).thenReturn(
                new PostImagesTool.Observation("17", "ok", "无图", 0, List.of(), List.of(), List.of()));
        when(comments.list(any())).thenReturn(Optional.of(new PostCommentService.Page(List.of(), null)));
        when(metrics.execute(any(), any())).thenReturn(new GetPostMetricsTool.Observation(
                List.of(new GetPostMetricsTool.Item("17", "ok", 8L, 3L))));
        var toolStarted = new CountDownLatch(1);
        var releaseTool = new CountDownLatch(1);
        when(completion.completeFeedbackReport(any(), any())).thenAnswer(invocation -> {
            toolStarted.countDown();
            if (!releaseTool.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("测试未及时释放模型");
            }
            return new AgentCompletionClient.FeedbackCompletion("""
                    {"topics":[],"suggestions":[{"text":"补充时间","bodyQuote":"从北门出发。"}],"drafts":[]}
                    """, false);
        });

        var call = new AgentModel.ToolCall("generate_feedback_report", mapper.createObjectNode().put("postId", "17"));
        var model = mock(AgentModel.class);
        when(model.decide(anyString(), anyList())).thenAnswer(invocation -> {
            String message = invocation.getArgument(0);
            return "生成报告".equals(message) ? call : new AgentModel.FinalAnswer("普通请求完成");
        });
        var tools = new ToolRegistry(List.of(report), mapper);
        var loop = new AgentLoop(model, tools, event -> { }, repository);
        var scheduler = scheduler(repository, loop, report);

        var registry = new AgentRunRegistry();
        var service = new AgentRunService(repository, registry);
        assertThat(service.submit(USER_ID, reportRunId, "生成报告").status()).isEqualTo("queued");
        assertThat(service.submit(USER_ID, reportRunId, "生成报告").status()).isEqualTo("queued");
        assertThat(repository.getSnapshot(USER_ID + 1, reportRunId)).isEmpty();
        scheduler.pollRuns();
        await(() -> snapshot(reportRunId).status().equals("waiting_task"));
        var suspended = repository.load(USER_ID, reportRunId).orElseThrow();
        assertThat(suspended.mode()).isEqualTo(AgentRunState.Mode.ASYNC);
        assertThat(suspended.status()).isEqualTo(AgentRunState.Status.WAITING_TASK);
        assertThat(suspended.checkpoint().pendingToolCall().call()).isEqualTo(call);

        UUID guidanceId = UUID.randomUUID();
        var conflictingChat = registry.open(USER_ID, reportRunId).orElseThrow();
        assertThat(service.guide(USER_ID, reportRunId, guidanceId, "优先分析评论中的建议"))
                .isEqualTo(AgentRunRegistry.Submission.ACCEPTED);
        assertThat(conflictingChat.finish()).isEmpty();
        assertThat(repository.pendingGuidance(USER_ID, reportRunId))
                .extracting(AgentRunRegistry.Guidance::message).containsExactly("优先分析评论中的建议");

        assertThat(snapshot(reportRunId).task().status()).isEqualTo("pending");
        scheduler.pollTasks();
        assertThat(toolStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(snapshot(reportRunId).task().status()).isEqualTo("running");
        assertThat(releaseTool.await(3500, TimeUnit.MILLISECONDS)).isFalse();
        UUID blockedTaskId = snapshot(reportRunId).task().taskId();
        assertThat(repository.claimableTasks(10)).doesNotContain(blockedTaskId);
        assertThat(repository.claimTask(blockedTaskId, "competing-worker")).isEmpty();
        repository.create(AgentRunState.queued("普通请求", USER_ID, ordinaryRunId));
        await(() -> {
            scheduler.pollRuns();
            return snapshot(ordinaryRunId).status().equals("completed");
        });
        assertThat(snapshot(ordinaryRunId).answer()).isEqualTo("普通请求完成");

        releaseTool.countDown();
        await(() -> "succeeded".equals(snapshot(reportRunId).task().status()));
        var result = snapshot(reportRunId);
        assertThat(result.status()).isEqualTo("waiting_task");
        assertThat(result.answer()).isNull();
        assertThat(result.unappliedGuidanceIds()).containsExactly(guidanceId);
        assertThat(result.task().result().path("report").asText()).contains("补充时间").doesNotContain("优先分析评论");
        verify(completion).completeFeedbackReport(any(), any());
        assertThat(repository.submitGuidance(USER_ID, reportRunId, UUID.randomUUID(), "补充说明"))
                .isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
        await(() -> leaseScheduler.getScheduledThreadPoolExecutor().getQueue().isEmpty());
        assertThat(repository.submitGuidance(USER_ID, reportRunId, guidanceId, "优先分析评论中的建议"))
                .isEqualTo(AgentRunRegistry.Submission.ACCEPTED);
    }

    @Test
    void queuedGuidanceIsOrderedDeduplicatedAndAppliedWithTheCheckpoint() {
        var id = UUID.randomUUID();
        runIds.add(id);
        repository.create(AgentRunState.queued("普通请求", USER_ID, id));
        var first = UUID.randomUUID();
        repository.submitGuidance(USER_ID, id, first, "第0条");
        assertThat(repository.submitGuidance(USER_ID, id, first, "第0条")).isEqualTo(AgentRunRegistry.Submission.ACCEPTED);
        assertThat(repository.submitGuidance(USER_ID, id, first, "冲突")).isEqualTo(AgentRunRegistry.Submission.CONFLICT);
        List<AgentModel.HistoryEntry> history = new ArrayList<>();
        history.add(new AgentModel.UserGuidance("第0条"));
        for (int i = 1; i < 8; i++) {
            var message = "第" + i + "条";
            repository.submitGuidance(USER_ID, id, UUID.randomUUID(), message);
            history.add(new AgentModel.UserGuidance(message));
        }
        assertThat(repository.submitGuidance(USER_ID, id, UUID.randomUUID(), "超出限制"))
                .isEqualTo(AgentRunRegistry.Submission.LIMIT_REACHED);
        var fresh = freshRepository();
        var model = mock(AgentModel.class);
        when(model.decide("普通请求", history)).thenReturn(new AgentModel.FinalAnswer("完成"));
        var state = fresh.claimRun(new AgentRunRepository.RunKey(USER_ID, id)).orElseThrow();
        new AgentLoop(model, mock(ToolRegistry.class), event -> {}, fresh).run(state);
        assertThat(snapshot(id).unappliedGuidanceIds()).isEmpty();
        assertThat(repository.load(USER_ID, id).orElseThrow().history()).isEqualTo(history);
    }

    @Test
    void suspendWithDuplicateTaskRollsBackRunUpdateAndFreshRepositoryCanClaimQueuedWork() throws Exception {
        UUID runId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        runIds.add(runId);
        repository.create(AgentRunState.queued("恢复测试", USER_ID, runId));

        var fresh = freshRepository();
        var key = new AgentRunRepository.RunKey(USER_ID, runId);
        assertThat(fresh.queuedRuns(10)).contains(key);
        var claimed = claimOnce(() -> fresh.claimRun(key));
        assertThat(claimed.mode()).isEqualTo(AgentRunState.Mode.ASYNC);

        jdbc.update("""
                INSERT INTO agent_task (task_id, user_id, run_id, tool_name, input_json, status)
                VALUES (?, ?, ?, ?, ?, 'PENDING')
                """, taskId.toString(), USER_ID, runId.toString(), "generate_feedback_report", "{\"postId\":\"17\"}");
        var call = new AgentModel.ToolCall("generate_feedback_report", mapper.createObjectNode().put("postId", "17"));
        claimed.suspend(call, taskId);
        assertThatThrownBy(() -> fresh.suspendWithTask(claimed)).isInstanceOf(DuplicateKeyException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE user_id = ? AND run_id = ?",
                String.class, USER_ID, runId.toString())).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task WHERE task_id = ?", Integer.class,
                taskId.toString())).isOne();

        UUID pendingRunId = UUID.randomUUID();
        UUID pendingTaskId = UUID.randomUUID();
        runIds.add(pendingRunId);
        fresh.create(AgentRunState.queued("恢复任务", USER_ID, pendingRunId));
        var pendingRun = fresh.claimRun(new AgentRunRepository.RunKey(USER_ID, pendingRunId)).orElseThrow();
        pendingRun.suspend(call, pendingTaskId);
        fresh.suspendWithTask(pendingRun);
        var afterRestart = freshRepository();
        assertThat(afterRestart.claimableTasks(10)).contains(pendingTaskId);
        var claimedTask = claimOnce(() -> afterRestart.claimTask(pendingTaskId, UUID.randomUUID().toString()));
        assertThat(claimedTask.taskId()).isEqualTo(pendingTaskId);
        assertThat(claimedTask.fence()).isEqualTo(1);
        assertThat(claimedTask.attempts()).isEqualTo(1);
    }

    @Test
    void schedulerKeepsFailuresSeparateAndNeverExposesExceptionDetails() throws Exception {
        UUID runId = UUID.randomUUID();
        runIds.add(runId);
        var loop = mock(AgentLoop.class);
        when(loop.run(any(AgentRunState.class))).thenThrow(new IllegalStateException("敏感信息"));
        var report = mock(GenerateFeedbackReportTool.class);
        when(report.definition()).thenReturn(new ToolDefinition(
                "generate_feedback_report", "生成报告", List.of()));
        var scheduler = scheduler(repository, loop, report);
        repository.create(AgentRunState.queued("运行异常", USER_ID, runId));
        scheduler.pollRuns();
        await(() -> "failed".equals(snapshot(runId).status()));
        assertThat(snapshot(runId).errorMessage()).isEqualTo("Agent 运行失败");

        UUID waitingId = UUID.randomUUID();
        runIds.add(waitingId);
        repository.create(AgentRunState.queued("任务异常", USER_ID, waitingId));
        var state = repository.claimRun(new AgentRunRepository.RunKey(USER_ID, waitingId)).orElseThrow();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report",
                mapper.createObjectNode().put("postId", "17")), UUID.randomUUID());
        repository.suspendWithTask(state);
        when(report.parseArguments(any())).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(17L, null)));
        when(report.execute(any(), any())).thenThrow(new IllegalStateException("敏感信息"));
        scheduler.pollTasks();
        await(() -> "failed".equals(snapshot(waitingId).task().status()));
        var snapshot = snapshot(waitingId);
        assertThat(snapshot.status()).isEqualTo("waiting_task");
        assertThat(snapshot.task().errorMessage()).isEqualTo("反馈报告生成失败");
        assertThat(snapshot.task().result()).isNull();
        assertThat(repository.submitGuidance(USER_ID, waitingId, UUID.randomUUID(), "补充"))
                .isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
    }

    @Test
    void rejectedDispatchLeavesQueuedRunUnclaimed() {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        repository.create(AgentRunState.queued("线程池拒绝", USER_ID, id));
        runExecutor.shutdown();
        var scheduler = scheduler(repository, mock(AgentLoop.class), mock(GenerateFeedbackReportTool.class));
        scheduler.pollRuns();
        assertThat(snapshot(id).status()).isEqualTo("queued");
    }

    private static <T> T claimOnce(Supplier<Optional<T>> claim) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Optional<T>> attempt = () -> {
                start.await(5, TimeUnit.SECONDS);
                return claim.get();
            };
            var one = pool.submit(attempt);
            var two = pool.submit(attempt);
            var results = List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS))
                    .stream().flatMap(Optional::stream).toList();
            assertThat(results).hasSize(1);
            return results.getFirst();
        }
    }

    private AgentRunRepository.Snapshot snapshot(UUID runId) {
        return repository.getSnapshot(USER_ID, runId).orElseThrow();
    }

    private JdbcAgentRunRepository freshRepository() {
        return new JdbcAgentRunRepository(new JdbcTemplate(new DriverManagerDataSource(URL)), new ObjectMapper(),
                taskProperties);
    }

    private AgentScheduler scheduler(AgentRunRepository runs, AgentLoop loop, GenerateFeedbackReportTool report) {
        return new AgentScheduler(runs, loop, report, mapper, runExecutor, taskExecutor, leaseScheduler, taskProperties);
    }

    private static ThreadPoolTaskExecutor executor(String prefix) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix(prefix);
        executor.initialize();
        return executor;
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        throw new AssertionError("等待异步状态超时");
    }
}

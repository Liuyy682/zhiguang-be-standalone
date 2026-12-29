package com.tongji.agent;

import com.tongji.agent.model.AgentCompletionClient;
import com.tongji.agent.model.AgentModel;

import static com.tongji.agent.DecisionFixtures.outcome;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.context.ContextBudgetManager;
import com.tongji.agent.context.ContextBudgetProperties;
import com.tongji.agent.context.ContextProjector;
import com.tongji.agent.skill.SkillDefinition;
import com.tongji.agent.skill.SkillRegistry;
import com.tongji.agent.tool.ReadSkillTool;
import com.tongji.agent.context.AgentContextBuilder;
import com.tongji.agent.tool.GenerateFeedbackReportTool;
import com.tongji.agent.tool.GetPostMetricsTool;
import com.tongji.agent.tool.PostImagesTool;
import com.tongji.agent.tool.ReadPostTool;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.knowpost.comment.PostCommentService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.tool.ToolResult;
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

import static com.tongji.agent.AgentContextMatchers.matchingContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
        taskProperties = new AgentTaskProperties(3, 1, 3, 10, 3, 1, 3, 300, 90, 5);
        repository = JdbcAgentRunRepository.builder(jdbc, mapper, taskProperties).build();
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
        when(completion.completeFeedbackReport(any(), any(), any())).thenAnswer(invocation -> {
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
        var budgets = new java.util.concurrent.CopyOnWriteArrayList<ContextEnvelope.RuntimeState>();
        when(model.decide(any(ContextEnvelope.class))).thenAnswer(invocation -> {
            ContextEnvelope context = invocation.getArgument(0);
            String message = context.question();
            List<AgentModel.HistoryEntry> history = context.history();
            if ("普通请求".equals(message)) return outcome(new AgentModel.FinalAnswer("普通请求完成"));
            budgets.add(context.runtimeState());
            if (history.isEmpty()) return outcome(new AgentModel.ToolCall("read_skill",
                    mapper.createObjectNode().put("skill", "audience-analysis")));
            if (history.size() == 1) return outcome(call);
            if (history.getLast() instanceof AgentModel.UserGuidance) {
                return outcome(new AgentModel.ToolCall(call.name(), call.arguments().deepCopy().put("focus", "改进建议")));
            }
            return outcome(new AgentModel.FinalAnswer("已根据补充意见完成报告分析"));
        });
        var skills = SkillRegistry.of(List.of(new SkillDefinition("audience-analysis", "分析",
                List.of(call.name()), "生成反馈报告")), java.util.Set.of("read_skill"));
        var tools = new ToolRegistry(List.of(report, new ReadSkillTool(skills)), mapper);
        var manager = new ContextBudgetManager(ContextBudgetProperties.defaults(), new ContextProjector(mapper));
        var loop = new AgentLoop(model, tools, event -> { }, repository, AgentContextBuilder.builder(tools)
                .budgetManager(manager).skills(skills).build());
        var scheduler = scheduler(repository, loop, report);
        var resumeScheduler = new AgentResumeScheduler(repository, tools);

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
        assertThat(suspended.activatedSkills()).containsExactly("audience-analysis");
        assertThat(suspended.skillLoadCount()).isOne();
        assertThat(suspended.businessToolCallCount()).isOne();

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
        repository.create(AgentRunState.queuedBuilder("普通请求", USER_ID, ordinaryRunId).build());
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
        verify(completion).completeFeedbackReport(any(), any(), any());
        assertThat(repository.submitGuidance(USER_ID, reportRunId, UUID.randomUUID(), "补充说明"))
                .isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
        await(() -> leaseScheduler.getScheduledThreadPoolExecutor().getQueue().isEmpty());
        assertThat(repository.submitGuidance(USER_ID, reportRunId, guidanceId, "优先分析评论中的建议"))
                .isEqualTo(AgentRunRegistry.Submission.ACCEPTED);

        // 新调度器只回填；Run 的恢复由独立的 Run 调度器认领。
        resumeScheduler.pollFinishedTasks();
        assertThat(snapshot(reportRunId).status()).isEqualTo("resume_pending");
        assertThat(snapshot(reportRunId).task()).isNull();
        var resumeCandidate = repository.runnableRuns(10).stream()
                .filter(candidate -> candidate.runId().equals(reportRunId)).findFirst().orElseThrow();
        assertThat(resumeCandidate.status()).isEqualTo(AgentRunState.Status.RESUME_PENDING);
        assertThat(repository.submitGuidance(USER_ID, reportRunId, UUID.randomUUID(), "迟到的指令"))
                .isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
        assertThat(repository.claimRun(new AgentRunRepository.RunCandidate(USER_ID, reportRunId,
                resumeCandidate.status(), resumeCandidate.version() - 1), "stale-candidate-test")).isEmpty();
        scheduler.pollRuns();
        await(() -> "completed".equals(snapshot(reportRunId).status()));
        assertThat(snapshot(reportRunId).answer()).isEqualTo("已根据补充意见完成报告分析");
        assertThat(snapshot(reportRunId).unappliedGuidanceIds()).isEmpty();
        var resumed = repository.load(USER_ID, reportRunId).orElseThrow();
        assertThat(resumed.traceId()).isEqualTo(suspended.traceId());
        assertThat(resumed.decisionCount()).isEqualTo(4);
        assertThat(resumed.businessToolCallCount()).isEqualTo(2);
        assertThat(resumed.skillLoadCount()).isOne();
        assertThat(resumed.activatedSkills()).containsExactly("audience-analysis");
        assertThat(budgets).containsExactly(
                ContextEnvelope.RuntimeState.builder(1, 6, 3, AgentRunState.Status.RUNNING)
                        .remainingSkillLoads(2).build(),
                ContextEnvelope.RuntimeState.builder(2, 4, 3, AgentRunState.Status.RUNNING).build(),
                ContextEnvelope.RuntimeState.builder(3, 3, 2, AgentRunState.Status.RUNNING).build(),
                ContextEnvelope.RuntimeState.builder(4, 2, 1, AgentRunState.Status.RUNNING).build());
        assertThat(resumed.history()).hasSize(4);
        assertThat(resumed.history().get(2)).isInstanceOfSatisfying(AgentModel.UserGuidance.class, guidance -> {
            assertThat(guidance.message()).isEqualTo("优先分析评论中的建议");
            assertThat(guidance.createdAtEpochMs()).isNotNull();
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task WHERE user_id = ? AND run_id = ?",
                Integer.class, USER_ID, reportRunId.toString())).isEqualTo(1);
        verify(completion).completeFeedbackReport(any(), any(), any());
    }

    @Test
    void queuedGuidanceIsOrderedDeduplicatedAndAppliedWithTheCheckpoint() {
        var id = UUID.randomUUID();
        runIds.add(id);
        repository.create(AgentRunState.queuedBuilder("普通请求", USER_ID, id).build());
        var first = UUID.randomUUID();
        repository.submitGuidance(USER_ID, id, first, "第0条");
        assertThat(repository.submitGuidance(USER_ID, id, first, "第0条")).isEqualTo(AgentRunRegistry.Submission.ACCEPTED);
        assertThat(repository.submitGuidance(USER_ID, id, first, "冲突")).isEqualTo(AgentRunRegistry.Submission.CONFLICT);
        List<String> expectedMessages = new ArrayList<>();
        expectedMessages.add("第0条");
        for (int i = 1; i < 8; i++) {
            var message = "第" + i + "条";
            repository.submitGuidance(USER_ID, id, UUID.randomUUID(), message);
            expectedMessages.add(message);
        }
        assertThat(repository.submitGuidance(USER_ID, id, UUID.randomUUID(), "超出限制"))
                .isEqualTo(AgentRunRegistry.Submission.LIMIT_REACHED);
        var fresh = freshRepository();
        var model = mock(AgentModel.class);
        var freshTools = mock(ToolRegistry.class);
        when(model.decide(org.mockito.ArgumentMatchers.argThat(context -> context.question().equals("普通请求")
                && context.history().size() == expectedMessages.size()
                && context.history().stream().allMatch(e -> e instanceof AgentModel.UserGuidance g && g.createdAtEpochMs() != null)
                && context.history().stream().map(e -> ((AgentModel.UserGuidance) e).message()).toList().equals(expectedMessages))))
                .thenReturn(outcome(new AgentModel.FinalAnswer("完成")));
        var candidate = fresh.runnableRuns(10).stream().filter(run -> run.runId().equals(id)).findFirst().orElseThrow();
        var state = fresh.claimRun(candidate, "history-test-worker").orElseThrow().state();
        new AgentLoop(model, freshTools, event -> {}, fresh, AgentContextBuilder.builder(freshTools).build()).run(state);
        assertThat(snapshot(id).unappliedGuidanceIds()).isEmpty();
        var loadedHistory = repository.load(USER_ID, id).orElseThrow().history();
        assertThat(loadedHistory).hasSize(expectedMessages.size());
        assertThat(loadedHistory).allMatch(e -> e instanceof AgentModel.UserGuidance g && g.createdAtEpochMs() != null);
        assertThat(loadedHistory.stream().map(e -> ((AgentModel.UserGuidance) e).message()).toList())
                .isEqualTo(expectedMessages);
    }

    @Test
    void suspendWithDuplicateTaskRollsBackRunUpdateAndFreshRepositoryCanClaimQueuedWork() throws Exception {
        UUID runId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        runIds.add(runId);
        repository.create(AgentRunState.queuedBuilder("恢复测试", USER_ID, runId).build());

        var fresh = freshRepository();
        var candidate = fresh.runnableRuns(10).stream().filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
        assertThat(candidate.status()).isEqualTo(AgentRunState.Status.QUEUED);
        var claimed = claimOnce(() -> fresh.claimRun(candidate, "claim-test-worker"));
        assertThat(claimed.state().mode()).isEqualTo(AgentRunState.Mode.ASYNC);

        jdbc.update("""
                INSERT INTO agent_task (task_id, user_id, run_id, tool_name, input_json, deadline_at, status)
                VALUES (?, ?, ?, ?, ?, DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 5 MINUTE), 'PENDING')
                """, taskId.toString(), USER_ID, runId.toString(), "generate_feedback_report", "{\"postId\":\"17\"}");
        var call = new AgentModel.ToolCall("generate_feedback_report", mapper.createObjectNode().put("postId", "17"));
        claimed.state().suspend(call, taskId);
        assertThatThrownBy(() -> fresh.suspendWithTask(claimed.state())).isInstanceOf(DuplicateKeyException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE user_id = ? AND run_id = ?",
                String.class, USER_ID, runId.toString())).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task WHERE task_id = ?", Integer.class,
                taskId.toString())).isOne();

        UUID pendingRunId = UUID.randomUUID();
        UUID pendingTaskId = UUID.randomUUID();
        runIds.add(pendingRunId);
        fresh.create(AgentRunState.queuedBuilder("恢复任务", USER_ID, pendingRunId).build());
        var pendingCandidate = fresh.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(pendingRunId)).findFirst().orElseThrow();
        var pendingRun = fresh.claimRun(pendingCandidate, "pending-run-worker").orElseThrow().state();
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
    void expiredTaskCleanupWinsConcurrentCompletionAndBackfillsRunTimeout() throws Exception {
        UUID runId = UUID.randomUUID();
        runIds.add(runId);
        repository.create(AgentRunState.queuedBuilder("到期报告", USER_ID, runId).build());
        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
        var state = repository.claimRun(candidate, "timeout-setup-worker").orElseThrow().state();
        UUID taskId = UUID.randomUUID();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report",
                mapper.createObjectNode().put("postId", "17")), taskId);
        repository.suspendWithTask(state);
        var task = repository.claimTask(taskId, "timeout-race-worker").orElseThrow();
        expireTaskDeadline(taskId);

        var start = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var completion = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return repository.completeTask(task, mapper.createObjectNode().put("report", "late result"));
            });
            java.util.concurrent.Callable<Integer> cleanup = () -> {
                start.await(5, TimeUnit.SECONDS);
                return repository.failExpiredTasks(32);
            };
            var first = pool.submit(cleanup);
            var second = pool.submit(cleanup);
            assertThat(completion.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(first.get(5, TimeUnit.SECONDS) + second.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        }

        assertThat(snapshot(runId).task().status()).isEqualTo("failed");
        assertThat(snapshot(runId).task().errorMessage()).isEqualTo("反馈报告生成超时");
        new AgentResumeScheduler(repository, new ToolRegistry(List.of(), mapper)).pollFinishedTasks();
        assertThat(snapshot(runId).status()).isEqualTo("failed");
        assertThat(snapshot(runId).errorMessage()).isEqualTo("反馈报告生成超时");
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
        repository.create(AgentRunState.queuedBuilder("运行异常", USER_ID, runId).build());
        scheduler.pollRuns();
        await(() -> "failed".equals(snapshot(runId).status()));
        assertThat(snapshot(runId).errorMessage()).isEqualTo("Agent 运行失败");

        UUID waitingId = UUID.randomUUID();
        runIds.add(waitingId);
        repository.create(AgentRunState.queuedBuilder("任务异常", USER_ID, waitingId).build());
        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(waitingId)).findFirst().orElseThrow();
        var state = repository.claimRun(candidate, "failure-test-worker").orElseThrow().state();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report",
                mapper.createObjectNode().put("postId", "17")), UUID.randomUUID());
        repository.suspendWithTask(state);
        when(report.parseArguments(any())).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(17L, null)));
        when(report.execute(any(), any())).thenThrow(new IllegalStateException("敏感信息"));
        scheduler.pollTasks();
        await(() -> "failed".equals(snapshot(waitingId).task().status()));
        var tools = new ToolRegistry(List.of(report), mapper);
        new AgentResumeScheduler(repository, tools).pollFinishedTasks();
        var snapshot = snapshot(waitingId);
        assertThat(snapshot.status()).isEqualTo("failed");
        assertThat(snapshot.errorMessage()).isEqualTo("反馈报告生成失败");
        assertThat(snapshot.task()).isNull();
        assertThat(repository.submitGuidance(USER_ID, waitingId, UUID.randomUUID(), "补充"))
                .isEqualTo(AgentRunRegistry.Submission.NOT_FOUND);
    }

    @Test
    void repeatedBackfillAfterRestartDeliversReportAndResumeClaimUsesCompareAndSet() throws Exception {
        UUID claimedRunId = UUID.randomUUID();
        UUID scheduledRunId = UUID.randomUUID();
        runIds.add(claimedRunId);
        runIds.add(scheduledRunId);
        completeBackgroundReport(claimedRunId, "并发恢复");
        completeBackgroundReport(scheduledRunId, "调度恢复");
        // 按时提交的结果在重启后仍可回填，即使此时已过任务期限。
        expireTaskDeadline(snapshot(scheduledRunId).task().taskId());
        assertThat(repository.failExpiredTasks(32)).isZero();

        var report = reportWithTerminalAnswer();
        var tools = new ToolRegistry(List.of(report), mapper);
        var finished = repository.finishedTasks(10).stream()
                .filter(task -> task.runId().equals(claimedRunId)).findFirst().orElseThrow();
        var firstVersion = repository.load(USER_ID, claimedRunId).orElseThrow();
        var competingVersion = repository.load(USER_ID, claimedRunId).orElseThrow();
        var observation = tools.restoreBackgroundResult(finished.toolName(), finished.result()).observation();
        firstVersion.applyTaskResult(finished.taskId(), observation);
        competingVersion.applyTaskResult(finished.taskId(), observation);
        assertConcurrentResumptionCas(firstVersion, competingVersion, finished.taskId());

        var afterRestart = freshRepository();
        var resumeScheduler = new AgentResumeScheduler(afterRestart, tools);
        resumeScheduler.pollFinishedTasks();
        resumeScheduler.pollFinishedTasks();
        assertThat(afterRestart.finishedTasks(10)).extracting(AgentRunRepository.FinishedTask::runId)
                .doesNotContain(claimedRunId, scheduledRunId);
        assertThat(snapshot(claimedRunId).status()).isEqualTo("resume_pending");
        assertThat(snapshot(claimedRunId).task()).isNull();
        assertThat(snapshot(scheduledRunId).status()).isEqualTo("resume_pending");
        assertThat(snapshot(scheduledRunId).task()).isNull();

        var afterBackfillRestart = freshRepository();
        var candidate = afterBackfillRestart.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(claimedRunId)).findFirst().orElseThrow();
        var claimedRun = claimOnce(() -> afterBackfillRestart.claimRun(candidate, "backfill-test-worker"));
        assertThat(claimedRun.state().runId()).isEqualTo(claimedRunId);
        assertThat(claimedRun.resumeMode()).isEqualTo(AgentRunRepository.ResumeMode.RESUME);
        // 模拟新调度器领取后宕机，租约过期后由运行调度器直接交付后台结果。
        expireRunLease(claimedRunId);
        var model = mock(AgentModel.class);
        var loop = new AgentLoop(model, tools, event -> { }, afterBackfillRestart, AgentContextBuilder.builder(tools).build());
        var scheduler = scheduler(afterBackfillRestart, loop, report);
        await(() -> {
            scheduler.pollRuns();
            return "completed".equals(snapshot(claimedRunId).status())
                    && "completed".equals(snapshot(scheduledRunId).status());
        });
        verifyNoInteractions(model);
        assertThat(snapshot(claimedRunId).status()).isEqualTo("completed");
        assertThat(snapshot(claimedRunId).answer()).isEqualTo("后台报告直接交付");

        assertThat(snapshot(scheduledRunId).answer()).isEqualTo("后台报告直接交付");
        assertThat(snapshot(scheduledRunId).task()).isNull();
    }

    @Test
    void leaseLostDuringModelCallStopsToolAndNextRunnerReplaysOnlyUncommittedDecision() throws Exception {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        repository.create(AgentRunState.queuedBuilder("查询帖子", USER_ID, id).build());
        var tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new ToolDefinition("read_post", "读取正文", List.of())));
        var model = mock(AgentModel.class);
        when(model.decide(matchingContext("查询帖子", List.of()))).thenAnswer(invocation -> {
            expireRunLease(id);
            return outcome(new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "17")));
        }).thenReturn(outcome(new AgentModel.FinalAnswer("已恢复")));
        var scheduler = scheduler(repository, new AgentLoop(model, tools, event -> { }, repository, AgentContextBuilder.builder(tools).build()),
                mock(GenerateFeedbackReportTool.class));
        scheduler.pollRuns();
        await(() -> "running".equals(snapshot(id).status()) && runExecutor.getActiveCount() == 0);
        assertThat(repository.load(USER_ID, id).orElseThrow().decisionCount()).isZero();
        scheduler.pollRuns();
        await(() -> "completed".equals(snapshot(id).status()));
        assertThat(snapshot(id).answer()).isEqualTo("已恢复");
        verify(tools, org.mockito.Mockito.times(2)).definitions();
        org.mockito.Mockito.verifyNoMoreInteractions(tools);
    }

    @Test
    void resumedRunWithNewCheckpointSwitchesBackToRunMode() {
        UUID runId = UUID.randomUUID();
        runIds.add(runId);
        completeBackgroundReport(runId, "恢复后继续分析");
        var report = reportWithTerminalAnswer();
        var restoredTools = new ToolRegistry(List.of(report), mapper);
        new AgentResumeScheduler(repository, restoredTools).pollFinishedTasks();

        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
        var claimed = repository.claimRun(candidate, "resume-progress-worker").orElseThrow();
        assertThat(claimed.resumeMode()).isEqualTo(AgentRunRepository.ResumeMode.RESUME);

        var call = new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "17"));
        var model = mock(AgentModel.class);
        repository.submitGuidance(USER_ID, runId, UUID.randomUUID(), "补充正文");
        when(model.decide(matchingContext("恢复后继续分析"))).thenReturn(outcome(call))
                .thenThrow(new IllegalStateException("模拟保存新进度后中断"))
                .thenReturn(outcome(new AgentModel.FinalAnswer("继续完成")));
        var tools = mock(ToolRegistry.class);
        when(tools.definitions()).thenReturn(List.of(new ToolDefinition("read_post", "读取正文", List.of())));
        when(tools.invoke(eq(call.name()), any(), any(), anyList())).thenReturn(Optional.of(
                new ToolResult.Completed(ToolRegistry.Observation.builder(mapper.createObjectNode().put("title", "正文")).build())));
        var loop = new AgentLoop(model, tools, event -> { }, repository, AgentContextBuilder.builder(tools).build());

        assertThatThrownBy(() -> loop.resume(claimed.state())).hasMessage("模拟保存新进度后中断");
        expireRunLease(runId);
        var recovered = repository.claimRun(repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow(), "new-worker").orElseThrow();
        assertThat(recovered.resumeMode()).isEqualTo(AgentRunRepository.ResumeMode.RUN);
        assertThat(recovered.state().history()).isEqualTo(claimed.state().history());
        assertThat(loop.run(recovered.state()).answer()).isEqualTo("继续完成");
        verify(tools).invoke(eq(call.name()), any(), any(), anyList());
    }

    private AgentRunState claimReportForResume() {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        completeBackgroundReport(id, "生成报告");
        var tools = new ToolRegistry(List.of(reportWithTerminalAnswer()), mapper);
        new AgentResumeScheduler(repository, tools).pollFinishedTasks();
        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(id)).findFirst().orElseThrow();
        var claimed = repository.claimRun(candidate, "resume-worker").orElseThrow();
        assertThat(claimed.resumeMode()).isEqualTo(AgentRunRepository.ResumeMode.RESUME);
        return claimed.state();
    }

    // 在第一笔事务完成检查、即将写入时暂停，让第二笔事务竞争同一把 Run 行锁。
    private JdbcAgentRunRepository beforeWrite(Runnable hook) {
        var controlled = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                hook.run();
                return super.update(sql, args);
            }
        };
        return JdbcAgentRunRepository.builder(controlled, mapper, taskProperties).build();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void directCompletionSerializesWithGuidance(boolean guidanceFirst) throws Exception {
        var state = claimReportForResume();
        UUID id = state.runId();
        long version = state.version();
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = beforeWrite(() -> {
            locked.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        var started = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var guidance = pool.submit(() -> {
                if (!guidanceFirst) {
                    assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                    started.countDown();
                }
                return (guidanceFirst ? first : repository).submitGuidance(USER_ID, id, UUID.randomUUID(), "追加要求");
            });
            var completion = pool.submit(() -> {
                if (guidanceFirst) {
                    assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                    started.countDown();
                }
                return (guidanceFirst ? repository : first).tryCompleteWithoutPendingGuidance(state, "后台报告直接交付");
            });
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                var waiting = guidanceFirst ? completion : guidance;
                assertThatThrownBy(() -> waiting.get(200, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
            } finally {
                release.countDown();
            }
            assertThat(completion.get(5, TimeUnit.SECONDS)).isEqualTo(!guidanceFirst);
            assertThat(guidance.get(5, TimeUnit.SECONDS)).isEqualTo(guidanceFirst
                    ? AgentRunRegistry.Submission.ACCEPTED : AgentRunRegistry.Submission.NOT_FOUND);
        }
        if (guidanceFirst) {
            assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
            assertThat(state.version()).isEqualTo(version);
            assertThat(repository.load(USER_ID, id).orElseThrow().version()).isEqualTo(version);
            var model = mock(AgentModel.class);
            when(model.decide(matchingContext("生成报告"))).thenReturn(outcome(new AgentModel.FinalAnswer("已应用追加要求")));
            var tools = mock(ToolRegistry.class);
            var loop = new AgentLoop(model, tools, event -> {}, repository, AgentContextBuilder.builder(tools).build());
            assertThat(loop.run(state).answer()).isEqualTo("已应用追加要求");
            assertThat(repository.load(USER_ID, id).orElseThrow().history().getLast())
                    .isInstanceOfSatisfying(AgentModel.UserGuidance.class, guidance -> {
                        assertThat(guidance.message()).isEqualTo("追加要求");
                        assertThat(guidance.createdAtEpochMs()).isNotNull();
                    });
        } else {
            assertThat(snapshot(id).answer()).isEqualTo("后台报告直接交付");
        }
        assertThat(state.status()).isEqualTo(AgentRunState.Status.COMPLETED);
        assertThat(state.version()).isEqualTo(version + 1);
        assertThat(snapshot(id).unappliedGuidanceIds()).isEmpty();
    }

    @Test
    void lostLeasePreventsDirectCompletion() {
        var state = claimReportForResume();
        expireRunLease(state.runId());
        assertThatThrownBy(() -> repository.tryCompleteWithoutPendingGuidance(state, "不应完成"))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(snapshot(state.runId()).status()).isEqualTo("running");
    }

    @Test
    void failedDirectWriteLeavesRunUnchanged() {
        var state = claimReportForResume();
        long version = state.version();
        var failure = new IllegalStateException("模拟写入失败");
        var failing = beforeWrite(() -> { throw failure; });
        assertThatThrownBy(() -> failing.tryCompleteWithoutPendingGuidance(state, "不应完成")).isSameAs(failure);
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(state.version()).isEqualTo(version);
        assertThat(state.answer()).isNull();
        var saved = repository.load(USER_ID, state.runId()).orElseThrow();
        assertThat(saved.status()).isEqualTo(AgentRunState.Status.RUNNING);
        assertThat(saved.version()).isEqualTo(version);
        assertThat(saved.answer()).isNull();
    }

    private void completeBackgroundReport(UUID runId, String message) {
        repository.create(AgentRunState.queuedBuilder(message, USER_ID, runId).build());
        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
        var state = repository.claimRun(candidate, "task-setup-worker").orElseThrow().state();
        UUID taskId = UUID.randomUUID();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report",
                mapper.createObjectNode().put("postId", "17")), taskId);
        repository.suspendWithTask(state);
        var task = repository.claimTask(taskId, "resume-integration-worker").orElseThrow();
        assertThat(repository.completeTask(task, mapper.createObjectNode()
                .put("postId", "17").put("status", "ok").put("report", "后台报告直接交付"))).isTrue();
    }

    private GenerateFeedbackReportTool reportWithTerminalAnswer() {
        var report = mock(GenerateFeedbackReportTool.class);
        when(report.restoreBackgroundObservation(any())).thenCallRealMethod();
        when(report.findReusableObservation(any(), anyList())).thenCallRealMethod();
        when(report.definition()).thenReturn(new ToolDefinition(
                "generate_feedback_report", "生成报告", List.of()));
        when(report.terminalAnswer(any())).thenAnswer(invocation ->
                ((GenerateFeedbackReportTool.Observation) invocation.getArgument(0)).report());
        return report;
    }

    private void assertConcurrentResumptionCas(AgentRunState first, AgentRunState competing, UUID taskId)
            throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return repository.saveResumption(first, taskId, null);
            });
            var two = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return repository.saveResumption(competing, taskId, null);
            });
            assertThat(List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void rejectedDispatchLeavesQueuedRunUnclaimed() {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        repository.create(AgentRunState.queuedBuilder("线程池拒绝", USER_ID, id).build());
        runExecutor.shutdown();
        var scheduler = scheduler(repository, mock(AgentLoop.class), mock(GenerateFeedbackReportTool.class));
        scheduler.pollRuns();
        assertThat(snapshot(id).status()).isEqualTo("queued");
    }

    @Test
    void rejectedDispatchLeavesBackfilledRunClaimableAfterRestart() throws Exception {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        completeBackgroundReport(id, "线程池拒绝");
        new AgentResumeScheduler(repository, new ToolRegistry(List.of(reportWithTerminalAnswer()), mapper))
                .pollFinishedTasks();

        var afterRestart = freshRepository();
        runExecutor.shutdown();
        var scheduler = scheduler(afterRestart, mock(AgentLoop.class), reportWithTerminalAnswer());
        scheduler.pollRuns();
        assertThat(snapshot(id).status()).isEqualTo("resume_pending");
        runExecutor = executor("agent-recovered-test-");
        var report = reportWithTerminalAnswer();
        var tools = new ToolRegistry(List.of(report), mapper);
        var loop = new AgentLoop(mock(AgentModel.class), tools, event -> { }, afterRestart,
                AgentContextBuilder.builder(tools).build());
        scheduler(afterRestart, loop, report).pollRuns();
        await(() -> "completed".equals(snapshot(id).status()));
        assertThat(snapshot(id).answer()).isEqualTo("后台报告直接交付");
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
        return JdbcAgentRunRepository.builder(new JdbcTemplate(new DriverManagerDataSource(URL)), new ObjectMapper(),
                taskProperties).build();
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

    private void expireRunLease(UUID runId) {
        jdbc.update("UPDATE agent_run SET lease_until = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) "
                + "WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
    }

    private void expireTaskDeadline(UUID taskId) {
        jdbc.update("UPDATE agent_task SET deadline_at = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) "
                + "WHERE task_id = ?", taskId.toString());
    }

    @Test
    void asyncBudgetFailureUsesLeaseAndDoesNotExposeAnotherUsersRun() throws Exception {
        UUID id = UUID.randomUUID();
        runIds.add(id);
        var tools = new ToolRegistry(List.of(), mapper);
        var model = mock(AgentModel.class);
        var loop = new AgentLoop(model, tools, event -> {}, repository, AgentBudgetFailureTest.tinyBuilder(tools));
        repository.create(AgentRunState.queuedBuilder("异步超限", USER_ID, id).build());
        scheduler(repository, loop, mock(GenerateFeedbackReportTool.class)).pollRuns();
        await(() -> "failed".equals(snapshot(id).status()));
        assertThat(snapshot(id).errorMessage()).isEqualTo("上下文超出限制");
        assertThat(repository.getSnapshot(USER_ID + 1, id)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(model);
    }
}

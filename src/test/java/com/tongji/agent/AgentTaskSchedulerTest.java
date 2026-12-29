package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.tool.GenerateFeedbackReportTool;
import com.tongji.agent.tool.ToolDefinition;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentTaskSchedulerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentRunRepository repository = mock(AgentRunRepository.class);
    private final GenerateFeedbackReportTool report = mock(GenerateFeedbackReportTool.class);
    private final ScheduledFuture<?> renewal = mock(ScheduledFuture.class);
    private final ArgumentCaptor<Runnable> heartbeat = ArgumentCaptor.forClass(Runnable.class);
    private final AgentRunRepository.Task task = AgentRunRepository.Task.builder(UUID.randomUUID(), 1L, UUID.randomUUID(),
            "generate_feedback_report", mapper.createObjectNode().put("postId", "17"),
            "worker", 1, 1, ReportDeadline.fromDatabase(System.nanoTime(), 300_000_000L)).build();
    private final GenerateFeedbackReportTool.Observation degraded =
            new GenerateFeedbackReportTool.Observation("17", "degraded", "部分报告");
    private final AgentLoop loop = mock(AgentLoop.class);
    private AgentScheduler scheduler;

    @BeforeEach
    void setup() {
        var executor = mock(ThreadPoolTaskExecutor.class);
        when(executor.getMaxPoolSize()).thenReturn(1);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        var timer = mock(TaskScheduler.class);
        doReturn(renewal).when(timer).scheduleAtFixedRate(heartbeat.capture(), any(Instant.class), eq(Duration.ofSeconds(20)));
        when(repository.claimableTasks(1)).thenReturn(List.of(task.taskId()));
        when(repository.claimTask(eq(task.taskId()), anyString())).thenReturn(Optional.of(task));
        when(report.definition()).thenReturn(new ToolDefinition(task.toolName(), "报告", List.of()));
        when(report.parseArguments(task.input())).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(17L, null)));
        scheduler = new AgentScheduler(repository, loop, report, mapper, executor, executor,
                timer, new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5));
    }

    @Test
    void lostRunLeaseStopsHeartbeatWithoutFailingTheNewRunner() {
        UUID id = UUID.randomUUID();
        var candidate = new AgentRunRepository.RunCandidate(1, id, AgentRunState.Status.QUEUED, 0);
        var state = AgentRunState.restoreBuilder(id, 1, "查询帖子", AgentRunState.Status.RUNNING, 0, 1,
                AgentRunState.queuedBuilder("查询帖子", 1, id).build().checkpoint(),
                AgentRunState.Mode.ASYNC).build();
        var lease = new AgentRunRepository.RunLease(1, id, "worker", 1);
        state.attachLease(lease);
        when(repository.runnableRuns(1)).thenReturn(List.of(candidate));
        when(repository.claimRun(eq(candidate), anyString())).thenReturn(Optional.of(
                new AgentRunRepository.ClaimedRun(state, lease, AgentRunRepository.ResumeMode.RUN)));
        when(repository.renewRun(lease)).thenThrow(new DataAccessResourceFailureException("暂时断开"))
                .thenReturn(true, false);
        when(loop.run(state)).thenAnswer(invocation -> {
            heartbeat.getValue().run();
            heartbeat.getValue().run();
            heartbeat.getValue().run();
            verify(renewal).cancel(false);
            throw new AgentRunRepository.LeaseLostException(id);
        });

        scheduler.pollRuns();

        verify(repository, times(3)).renewRun(lease);
        verify(repository, never()).failRun(any(), anyString());
        verify(renewal).cancel(false);
    }

    @Test
    void transientToolFailureRetriesWithSanitizedMessage() {
        when(report.execute(any(), any())).thenThrow(new DataAccessResourceFailureException("内部错误"));
        when(repository.retryTask(task, "反馈报告生成失败")).thenReturn(true);
        scheduler.pollTasks();
        verify(repository).retryTask(task, "反馈报告生成失败");
        verify(repository, never()).failTask(any(), anyString());
        verify(renewal).cancel(false);
    }

    @Test
    void expiredTasksAreCleanedBeforeScanningAndExpiredWorkerCannotRetry() {
        when(report.execute(any(), argThat(context -> context.deadline() == task.deadline())))
                .thenThrow(new ReportDeadline.ExpiredException());
        scheduler.pollTasks();
        var order = inOrder(repository);
        order.verify(repository).failExpiredTasks(32);
        order.verify(repository).claimableTasks(1);
        verify(repository, never()).retryTask(any(), anyString());
        verify(repository, never()).failTask(any(), anyString());
        verify(repository, never()).completeTask(any(), any());
        verify(renewal).cancel(false);
    }

    @Test
    void expirationCleanupRunsWhenTaskExecutorIsFull() {
        var fullExecutor = mock(ThreadPoolTaskExecutor.class);
        when(fullExecutor.getMaxPoolSize()).thenReturn(1);
        when(fullExecutor.getActiveCount()).thenReturn(1);
        var fullScheduler = new AgentScheduler(repository, loop, report, mapper,
                fullExecutor, fullExecutor, mock(TaskScheduler.class),
                new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5));

        fullScheduler.pollTasks();

        verify(repository).failExpiredTasks(32);
        verify(repository, never()).claimableTasks(anyInt());
    }

    @Test
    void transientRenewalFailureCanRecoverAndDegradedReportIsFinal() {
        when(repository.renewTask(task)).thenThrow(new DataAccessResourceFailureException("暂时断开")).thenReturn(true);
        when(report.execute(any(), any())).thenAnswer(invocation -> {
            heartbeat.getValue().run();
            heartbeat.getValue().run();
            return degraded;
        });
        when(repository.completeTask(eq(task), any())).thenReturn(true);
        scheduler.pollTasks();
        verify(repository, times(2)).renewTask(task);
        verify(repository).completeTask(task, mapper.valueToTree(degraded));
        verify(repository, never()).retryTask(any(), anyString());
        verify(renewal).cancel(false);
    }

    @Test
    void lostLeaseStopsRenewalBeforeToolReturnsAndDiscardsResult() {
        when(repository.renewTask(task)).thenReturn(false);
        when(report.execute(any(), any())).thenAnswer(invocation -> {
            heartbeat.getValue().run();
            verify(renewal).cancel(false);
            return degraded;
        });
        scheduler.pollTasks();
        verify(repository, never()).completeTask(any(), any());
        verify(repository, never()).failTask(any(), anyString());
        verify(repository, never()).retryTask(any(), anyString());
    }

    @Test
    void uncertainCommitDoesNotRescheduleTool() {
        when(report.execute(any(), any())).thenReturn(degraded);
        var failure = new DataAccessResourceFailureException("提交时断开");
        when(repository.completeTask(eq(task), any())).thenThrow(failure);
        assertThatThrownBy(scheduler::pollTasks).isSameAs(failure);
        verify(repository, never()).retryTask(any(), anyString());
        verify(repository, never()).failTask(any(), anyString());
        verify(renewal).cancel(false);
    }

    @Test
    void budgetFailureUsesClaimedRunAndDoesNotRetryAfterLeaseLoss() {
        UUID id = UUID.randomUUID();
        var candidate = new AgentRunRepository.RunCandidate(1, id, AgentRunState.Status.QUEUED, 0);
        var state = AgentRunState.restoreBuilder(id, 1, "查询", AgentRunState.Status.RUNNING, 0, 1,
                AgentRunState.queuedBuilder("查询", 1, id).build().checkpoint(),
                AgentRunState.Mode.ASYNC).build();
        var lease = new AgentRunRepository.RunLease(1, id, "worker", 1);
        state.attachLease(lease);
        when(repository.runnableRuns(1)).thenReturn(List.of(candidate));
        when(repository.claimRun(eq(candidate), anyString())).thenReturn(Optional.of(
                new AgentRunRepository.ClaimedRun(state, lease, AgentRunRepository.ResumeMode.RUN)));
        var tools = new com.tongji.agent.tool.ToolRegistry(List.of(), mapper);
        var actual = new AgentLoop(mock(AgentModel.class), tools, event -> {}, repository,
                AgentBudgetFailureTest.tinyBuilder(tools));
        when(loop.run(state)).thenAnswer(invocation -> actual.run(state));
        doThrow(new AgentRunRepository.LeaseLostException(id)).when(repository).failRun(state, "上下文超出限制");
        scheduler.pollRuns();
        verify(repository).requireRunLease(lease);
        verify(repository).failRun(state, "上下文超出限制");
        verify(repository, never()).failRun(state, "Agent 运行失败");
        verify(repository, never()).failSyncRun(any(), anyString());
    }

    @Test void proactiveWorkerCarriesSource() {
        var proactive = AgentRunRepository.Task.builder(task.taskId(), task.userId(), task.runId(), task.toolName(),
                task.input(), task.leaseOwner(), task.fence(), task.attempts(),
                task.deadline())
                .triggerSource(AgentRunState.TriggerSource.PROACTIVE_TICKET).build();
        when(repository.claimTask(eq(task.taskId()), anyString())).thenReturn(Optional.of(proactive));
        when(report.execute(any(), any())).thenReturn(degraded);
        scheduler.pollTasks();
        verify(report).execute(any(), argThat(c -> c.triggerSource() == proactive.triggerSource()));
    }
}

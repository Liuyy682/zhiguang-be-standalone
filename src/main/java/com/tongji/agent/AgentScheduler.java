package com.tongji.agent;

import com.tongji.agent.context.ContextBudgetExceededException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.tool.GenerateFeedbackReportTool;
import com.tongji.agent.tool.ToolInvocationContext;
import org.springframework.ai.retry.TransientAiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeoutException;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;

@Component
public class AgentScheduler {
    private static final Logger log = LoggerFactory.getLogger(AgentScheduler.class);
    private final AgentRunRepository repository;
    private final AgentLoop loop;
    private final GenerateFeedbackReportTool report;
    private final ObjectMapper mapper;
    private final ThreadPoolTaskExecutor runExecutor;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final TaskScheduler leaseScheduler;
    private final AgentTaskProperties properties;
    private final String owner = UUID.randomUUID().toString();

    public AgentScheduler(AgentRunRepository repository, AgentLoop loop, GenerateFeedbackReportTool report,
                          ObjectMapper mapper, @Qualifier("agentRunExecutor") ThreadPoolTaskExecutor runExecutor,
                          @Qualifier("agentTaskExecutor") ThreadPoolTaskExecutor taskExecutor,
                          @Qualifier("agentLeaseScheduler") TaskScheduler leaseScheduler,
                          AgentTaskProperties properties) {
        this.repository = repository;
        this.loop = loop;
        this.report = report;
        this.mapper = mapper;
        this.runExecutor = runExecutor;
        this.taskExecutor = taskExecutor;
        this.leaseScheduler = leaseScheduler;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${agent.poll-interval-ms:1000}")
    public void pollRuns() {
        int exhausted = repository.failExhaustedRuns(32);
        if (exhausted > 0) log.warn("Agent 运行恢复次数耗尽 count={}", exhausted);
        dispatch(runExecutor, repository::runnableRuns, candidate ->
                repository.claimRun(candidate, owner).ifPresent(this::run));
    }

    @Scheduled(fixedDelayString = "${agent.poll-interval-ms:1000}")
    public void pollTasks() {
        int expired = repository.failExpiredTasks(32);
        if (expired > 0) log.warn("Agent 任务执行超时 count={}", expired);
        dispatch(taskExecutor, repository::claimableTasks,
                id -> repository.claimTask(id, owner).ifPresent(this::execute));
    }

    // 在线程内认领，线程池满时数据库里的记录仍可由下次扫描处理。
    private static <T> void dispatch(ThreadPoolTaskExecutor executor, IntFunction<List<T>> scan,
                                     Consumer<T> claim) {
        int available = executor.getMaxPoolSize() - executor.getActiveCount();
        if (available <= 0) {
            return;
        }
        for (T key : scan.apply(available)) {
            try {
                executor.execute(() -> claim.accept(key));
            } catch (TaskRejectedException full) {
                return;
            }
        }
    }

    private void run(AgentRunRepository.ClaimedRun claimed) {
        var state = claimed.state();
        var lease = claimed.lease();
        try (var heartbeat = new Lease("run", state.runId(), properties.runRenewSeconds(),
                () -> repository.renewRun(lease))) {
            try {
                switch (claimed.resumeMode()) {
                    case RESUME -> loop.resume(state);
                    case RUN -> loop.run(state);
                }
            } catch (AgentRunRepository.LeaseLostException lost) {
                throw lost;
            } catch (ContextBudgetExceededException exceeded) {
                repository.failRun(state, "上下文超出限制");
            } catch (RuntimeException failure) {
                log.error("Agent 运行失败 runId={} errorType={}", state.runId(), failure.getClass().getSimpleName());
                repository.failRun(state, "Agent 运行失败");
            }
        } catch (AgentRunRepository.LeaseLostException lost) {
            log.info("Agent 执行者停止运行 runId={} fence={}", state.runId(), lease.fence());
        }
    }

    private void execute(AgentRunRepository.Task task) {
        UUID id = task.taskId();
        try (Lease lease = new Lease("task", id, properties.renewSeconds(), () -> repository.renewTask(task))) {
            ObjectNode result;
            try {
                if (!report.definition().name().equals(task.toolName())) {
                    throw new IllegalArgumentException("不支持的后台工具");
                }
                var arguments = report.parseArguments(task.input())
                        .orElseThrow(() -> new IllegalArgumentException("反馈报告任务参数无效"));
                // 直接执行现有工具，沿用其读取帖子时的权限复查。
                result = mapper.valueToTree(report.execute(arguments,
                        ToolInvocationContext.builder(task.userId(), true)
                                .mode(AgentRunState.Mode.ASYNC)
                                .deadline(task.deadline())
                                .runId(task.runId())
                                .triggerSource(task.triggerSource()).build()));
            } catch (ReportDeadline.ExpiredException expired) {
                // 由数据库按截止时间统一标记失败，避免旧 Worker 覆盖终态。
                log.info("反馈报告已无剩余执行时间 taskId={}", id);
                return;
            } catch (RuntimeException failure) {
                log.error("反馈报告执行失败 taskId={} runId={} errorType={}", id, task.runId(), failure.getClass().getSimpleName());
                lease.writeIfValid(() -> {
                    if (isRetryableToolFailure(failure)) {
                        return repository.retryTask(task, "反馈报告生成失败");
                    }
                    return repository.failTask(task, "反馈报告生成失败");
                });
                return;
            }
            lease.writeIfValid(() -> repository.completeTask(task, result));
        }
    }

    private static boolean isRetryableToolFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof TransientAiException
                    || cause instanceof ConnectException
                    || cause instanceof SocketTimeoutException
                    || cause instanceof HttpTimeoutException
                    || cause instanceof SQLTransientConnectionException
                    || cause instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    private final class Lease implements AutoCloseable {
        private final String kind;
        private final UUID id;
        private final BooleanSupplier renewLease;
        private boolean valid = true;
        private final ScheduledFuture<?> renewal;

        private Lease(String kind, UUID id, int renewSeconds, BooleanSupplier renewLease) {
            this.kind = kind;
            this.id = id;
            this.renewLease = renewLease;
            Duration interval = Duration.ofSeconds(renewSeconds);
            synchronized (this) {
                renewal = leaseScheduler.scheduleAtFixedRate(this::renew, Instant.now().plus(interval), interval);
            }
        }

        private synchronized void renew() {
            if (!valid) return;
            try {
                if (!renewLease.getAsBoolean()) {
                    close();
                    log.info("Agent 租约已失效 kind={} id={}", kind, id);
                }
            } catch (TransientDataAccessException | DataAccessResourceFailureException temporary) {
                log.warn("Agent 续租暂时失败 kind={} id={} errorType={}",
                        kind, id, temporary.getClass().getSimpleName());
            } catch (RuntimeException failure) {
                close();
                log.error("Agent 续租失败 kind={} id={} errorType={}",
                        kind, id, failure.getClass().getSimpleName());
            }
        }

        private synchronized void writeIfValid(BooleanSupplier write) {
            if (valid && !write.getAsBoolean()) {
                log.info("Agent 任务提交时租约已失效 taskId={}", id);
            }
        }

        @Override
        public synchronized void close() {
            if (!valid) return;
            valid = false;
            renewal.cancel(false);
        }
    }
}

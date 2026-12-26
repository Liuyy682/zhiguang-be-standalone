package com.tongji.agent;

import com.tongji.agent.AgentRunRepository.FinishedTask;
import com.tongji.agent.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 回填和领取分开提交，进程重启后仍能从 RESUME_PENDING 继续。 */
@Component
public class AgentResumeScheduler {
    private static final Logger log = LoggerFactory.getLogger(AgentResumeScheduler.class);
    private static final int BATCH_SIZE = 32;
    private final AgentRunRepository repository;
    private final ToolRegistry tools;

    public AgentResumeScheduler(AgentRunRepository repository, ToolRegistry tools) {
        this.repository = repository;
        this.tools = tools;
    }

    @Scheduled(fixedDelayString = "${agent.poll-interval-ms:1000}")
    public void pollFinishedTasks() {
        for (FinishedTask task : repository.finishedTasks(BATCH_SIZE)) {
            try {
                backfill(task);
            } catch (RuntimeException failure) {
                // 暂时无法读写的记录留给下轮扫描，不阻断同批其他 Run。
                log.error("Agent 结果回填异常 runId={} taskId={} errorType={}",
                        task.runId(), task.taskId(), failure.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelayString = "${agent.poll-interval-ms:1000}")
    public void pollExpiredApprovals() {
        int expired = repository.expireApprovals(BATCH_SIZE, tools::expiredApprovalObservation);
        if (expired > 0) {
            log.info("Agent 超时审批回收完成 count={}", expired);
        }
    }

    private void backfill(FinishedTask task) {
        var state = repository.load(task.userId(), task.runId()).orElseThrow();
        if (state.status() != AgentRunState.Status.WAITING_TASK || state.version() != task.version()
                || !state.pendingToolCall().taskId().equals(task.taskId())) {
            return;
        }

        String error = null;
        var call = state.pendingToolCall().call();
        if ("FAILED".equals(task.status())) {
            error = task.timedOut() ? AgentRunRepository.TASK_TIMEOUT_MESSAGE : "反馈报告生成失败";
        } else if (!call.name().equals(task.toolName()) || task.result() == null
                || !call.arguments().path("postId").equals(task.result().path("postId"))) {
            error = "后台工具结果与调用不匹配";
        } else {
            try {
                var result = tools.restoreBackgroundResult(task.toolName(), task.result());
                state.applyTaskResult(task.taskId(), result.observation());
            } catch (IllegalArgumentException invalid) {
                error = "后台工具结果格式无效";
            }
        }
        if (error != null) state.failWaitingTask(task.taskId());
        if (repository.saveResumption(state, task.taskId(), error)) {
            log.info("Agent 任务回填完成 runId={} taskId={} status={}", task.runId(), task.taskId(), state.status());
        }
    }
}

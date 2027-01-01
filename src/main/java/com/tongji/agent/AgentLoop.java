package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.tongji.agent.context.ContextBudgetExceededException;
import com.tongji.agent.context.AgentContextBuilder;
import com.tongji.agent.context.ContextEnvelope;
import com.tongji.agent.tool.ToolInvocationContext;
import com.tongji.agent.tool.ReadSkillTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.tool.ToolResult;
import com.tongji.agent.trace.AgentTraceEvent;
import com.tongji.agent.trace.AgentTraceEvent.Outcome;
import com.tongji.agent.trace.AgentTraceEvent.Type;
import com.tongji.agent.trace.AgentTracer;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** 驱动模型决策、工具执行和每步状态持久化。 */
@Service
public class AgentLoop {
    private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);

    private final AgentContextBuilder contextBuilder;
    private final AgentModel model;
    private final ToolRegistry toolRegistry;
    private final AgentTracer tracer;
    private final AgentRunRepository repository;

    public AgentLoop(AgentModel model, ToolRegistry toolRegistry, AgentTracer tracer,
                     AgentRunRepository repository, AgentContextBuilder contextBuilder) {
        this.contextBuilder = contextBuilder;
        this.repository = repository;
        this.model = model;
        this.toolRegistry = toolRegistry;
        this.tracer = tracer;
    }

    public record SyncRunRequest(String message, long userId, AgentRunRegistry.Run activeRun,
                                 UUID conversationId, boolean newTopic) {
        public static Builder builder(String message, long userId) {
            return new Builder(message, userId);
        }

        public static final class Builder {
            private final String message;
            private final long userId;
            private AgentRunRegistry.Run activeRun = null;
            private UUID conversationId = null;
            private boolean newTopic = false;

            private Builder(String message, long userId) {
                this.message = message;
                this.userId = userId;
            }

            public Builder activeRun(AgentRunRegistry.Run activeRun) {
                this.activeRun = activeRun;
                return this;
            }

            public Builder conversationId(UUID conversationId) {
                this.conversationId = conversationId;
                return this;
            }

            public Builder newTopic(boolean newTopic) {
                this.newTopic = newTopic;
                return this;
            }

            public SyncRunRequest build() {
                return new SyncRunRequest(message, userId, activeRun, conversationId, newTopic);
            }
        }
    }

    public record Result(String status, String answer) {
    }

    static final class RunAlreadyExistsException extends RuntimeException {
        RunAlreadyExistsException(DuplicateKeyException cause) {
            super("该 Agent 运行已存在", cause);
        }
    }

    public Result runSync(SyncRunRequest request) {
        var run = request.activeRun();
        var state = AgentRunState.syncBuilder(request.message(), request.userId())
                .run(run).conversation(request.conversationId(), request.newTopic()).build();
        try {
            repository.create(state);
        } catch (DuplicateKeyException conflict) {
            throw new RunAlreadyExistsException(conflict);
        }
        boolean finished = false;
        try {
            if (run != null) run.activate();
            Result result = run(state);
            finished = true;
            return result;
        } finally {
            if (!finished && request.conversationId() != null && state.status() != AgentRunState.Status.FAILED) {
                try {
                    repository.failSyncRun(state, "同步会话运行异常");
                } catch (RuntimeException failure) {
                    log.error("同步运行失败状态写入失败 runId={} errorType={}", state.runId(), failure.getClass().getSimpleName());
                }
            }
        }
    }

    /** 继续执行已创建或从数据库加载的运行。 */
    public Result run(AgentRunState state) {
        while (state.status() == AgentRunState.Status.RUNNING) {
            step(state);
        }
        return switch (state.status()) {
            case COMPLETED -> new Result("completed", state.answer());
            case STEP_LIMIT -> new Result("step_limit", null);
            case WAITING_TASK -> new Result("waiting_task", null);
            case WAITING_APPROVAL -> new Result("waiting_approval", null);
            case QUEUED -> new Result("queued", null);
            case RESUME_PENDING -> new Result("resume_pending", null);
            case FAILED -> new Result("failed", null);
            case RUNNING -> throw new IllegalStateException("Agent 运行尚未结束");
        };
    }

    /** 继续领取到的运行；已完成的后台观察可直接结束，无需额外模型决策。 */
    public Result resume(AgentRunState state) {
        var history = state.history();
        if (state.mode() != AgentRunState.Mode.ASYNC || state.status() != AgentRunState.Status.RUNNING
                || history.isEmpty() || !(history.getLast() instanceof AgentModel.ToolExchange exchange)) {
            throw new IllegalArgumentException("Agent 恢复状态无效");
        }
        repository.requireRunLease(state.lease());
        state.startIfNeeded();
        int step = state.decisionCount();
        recordEvent(event(state, step, Type.RUN_RESUMED).build());
        recordEvent(event(state, step, Type.TOOL_COMPLETED)
                .toolName(exchange.toolCall().name()).outcome(toolOutcome(exchange.observation())).build());
        if (exchange.observation().terminalAnswer() != null
                && !exchange.observation().authorizationRejected() && contextBuilder.allowed(state, exchange)) {
            boolean completed;
            try {
                completed = state.tryDeliver(exchange, () ->
                        repository.tryCompleteWithoutPendingGuidance(state, exchange.observation().terminalAnswer()));
            } catch (RuntimeException failure) {
                traceRunFailure(state, step, failure);
                throw failure;
            }
            if (!completed) return run(state);
            recordEvent(event(state, step, Type.RUN_COMPLETED).durationMs(elapsed(state.startedAtNanos())).build());
            return new Result("completed", state.answer());
        }
        return run(state);
    }

    /** 推进一次模型决策及对应的工具处理。已结束的运行保持原状。 */
    public void step(AgentRunState state) {
        if (state.status() != AgentRunState.Status.RUNNING) {
            return;
        }
        if (state.startIfNeeded()) {
            recordEvent(event(state, 0, Type.RUN_STARTED).build());
        }
        int step = state.decisionCount() + 1;
        try {
            if (contextBuilder.budget(state).total() <= 0) {
                state.markStepLimit();
            } else {
                advance(state, step);
            }
            persistStepState(state);
        } catch (RuntimeException failure) {
            traceRunFailure(state, step, failure);
            throw failure;
        }
        if (state.status() != AgentRunState.Status.RUNNING) {
            Type type = switch (state.status()) {
                case COMPLETED -> Type.RUN_COMPLETED;
                case STEP_LIMIT -> Type.RUN_STEP_LIMIT;
                case WAITING_TASK -> Type.RUN_WAITING_TASK;
                case WAITING_APPROVAL -> Type.RUN_WAITING_APPROVAL;
                default -> throw new IllegalStateException("Agent 步骤结束状态无效");
            };
            recordEvent(event(state, step, type).durationMs(elapsed(state.startedAtNanos())).build());
        }
    }

    // 持久化成功后才能清除本步已应用的指令。
    private void persistStepState(AgentRunState state) {
        switch (state.status()) {
            case WAITING_TASK -> repository.suspendWithTask(state);
            case WAITING_APPROVAL -> repository.suspendWithApproval(state);
            case RUNNING -> repository.saveCheckpoint(state);
            case COMPLETED, STEP_LIMIT -> repository.complete(state);
            default -> throw new IllegalStateException("Agent 步骤结束状态无效");
        }
        state.clearAppliedGuidanceIds();
    }

    private void advance(AgentRunState state, int step) {
        applyPendingGuidance(state, step);
        if (state.mode() == AgentRunState.Mode.ASYNC) repository.requireRunLease(state.lease());
        var turn = buildTurn(state, step);
        decideNextAction(state, step, turn);
    }

    private void applyPendingGuidance(AgentRunState state, int step) {
        if (state.triggerSource() == AgentRunState.TriggerSource.USER_CHAT
                && (state.mode() == AgentRunState.Mode.ASYNC || state.run() != null)) {
            var pending = state.mode() == AgentRunState.Mode.ASYNC
                    ? repository.pendingGuidance(state.userId(), state.runId())
                    : state.run().drain();
            for (var guidance : pending) {
                state.addHistoryEntry(new AgentModel.UserGuidance(guidance.message(), guidance.createdAtEpochMs()));
            }
            if (state.mode() == AgentRunState.Mode.ASYNC) {
                state.setAppliedGuidanceIds(pending.stream().map(AgentRunRegistry.Guidance::messageId).toList());
            }
            if (!pending.isEmpty()) {
                recordEvent(event(state, step, Type.GUIDANCE_APPLIED).guidanceCount(pending.size()).build());
            }
        }
    }

    // 预算异常仍归属上下文构建阶段。
    private AgentContextBuilder.Turn buildTurn(AgentRunState state, int step) {
        AgentContextBuilder.Turn turn;
        try {
            turn = contextBuilder.buildTurn(state);
        } catch (ContextBudgetExceededException exceeded) {
            try {
                tracer.record(AgentTraceEvent.contextBudgetExceeded(state.traceId(), state.runId(), step, exceeded));
            } catch (RuntimeException ignored) {
                // 保留预算异常。
            }
            if (state.mode() == AgentRunState.Mode.SYNC) {
                try {
                    repository.failSyncRun(state, "上下文超出限制");
                } catch (RuntimeException failure) {
                    log.error("同步运行失败状态写入失败 runId={} errorType={}", state.runId(), failure.getClass().getSimpleName());
                }
            }
            throw exceeded;
        }
        var context = turn.context();
        try {
            tracer.record(AgentTraceEvent.contextBuilt(state.traceId(), state.runId(), step, context));
        } catch (RuntimeException ignored) {
            // 统计或输出 Trace 失败不能影响本轮决策。
        }
        return turn;
    }

    private void decideNextAction(AgentRunState state, int step, AgentContextBuilder.Turn turn) {
        var context = turn.context();
        recordEvent(event(state, step, Type.MODEL_STARTED).build());
        long started = System.nanoTime();
        AgentModel.Decision decision;
        AgentModel.UsageMetrics usage;
        try {
            var outcome = model.decide(context);
            decision = outcome.decision();
            usage = outcome.usage();
            if (decision instanceof AgentModel.ToolCall call
                    && context.outputContract().mode() == ContextEnvelope.Mode.ACTION_OR_FINAL
                    && context.toolDefinitions().stream().noneMatch(tool -> tool.name().equals(call.name()))) {
                throw new IllegalStateException("模型返回了无效的 Agent 决策");
            }
            if (decision instanceof AgentModel.ToolCall
                    && context.outputContract().mode() == ContextEnvelope.Mode.FINAL_ONLY
                    && !contextBuilder.budget(state).finalOnly()) {
                throw new IllegalStateException("模型返回了无效的 Agent 决策");
            }
        } catch (RuntimeException failure) {
            recordEvent(event(state, step, Type.MODEL_FAILED)
                    .durationMs(elapsed(started)).errorType(failure.getClass().getSimpleName()).build());
            throw failure;
        }
        if (decision instanceof AgentModel.FinalAnswer finalAnswer) {
            state.incrementDecisionCount();
            modelCompleted(state, step, elapsed(started), Outcome.FINAL_ANSWER, usage);
            state.complete(finalAnswer.answer());
            return;
        }

        modelCompleted(state, step, elapsed(started), Outcome.TOOL_CALL, usage);
        if (context.outputContract().mode() == ContextEnvelope.Mode.FINAL_ONLY) {
            state.markStepLimit();
            return;
        }
        state.incrementDecisionCount();
        invokeTool(state, step, (AgentModel.ToolCall) decision, turn);
    }

    private void invokeTool(AgentRunState state, int step, AgentModel.ToolCall call, AgentContextBuilder.Turn turn) {
        if (state.mode() == AgentRunState.Mode.ASYNC) repository.requireRunLease(state.lease());
        boolean loading = ReadSkillTool.NAME.equals(call.name());
        if (loading) state.incrementSkillLoadCount();
        else state.incrementBusinessToolCallCount();
        recordEvent(event(state, step, Type.TOOL_STARTED).toolName(call.name()).build());
        long started = System.nanoTime();
        Optional<ToolResult> result;
        try {
            ToolInvocationContext context = ToolInvocationContext.builder(state.userId(),
                    turn.context().outputContract().mode() == ContextEnvelope.Mode.ACTION_OR_FINAL)
                    .mode(state.mode())
                    .runId(state.runId())
                    .evidenceAccess(contextBuilder.evidence(state))
                    .skillAccess(turn.policy().access())
                    .historyAccess(contextBuilder.historyAccess(state))
                    .triggerSource(state.triggerSource()).build();
            if (state.mode() == AgentRunState.Mode.ASYNC) {
                result = toolRegistry.invoke(call.name(), call.arguments().deepCopy(), context, state.history());
            } else {
                result = toolRegistry.invoke(call.name(), call.arguments().deepCopy(), context);
            }
        } catch (RuntimeException failure) {
            recordEvent(event(state, step, Type.TOOL_FAILED)
                    .durationMs(elapsed(started)).toolName(call.name()).errorType(failure.getClass().getSimpleName()).build());
            throw failure;
        }

        handleToolResult(state, step, call, loading, started, result);
    }

    // 执行成功后的状态变化不计入工具调用失败。
    private void handleToolResult(AgentRunState state, int step, AgentModel.ToolCall call,
                                  boolean loading, long started, Optional<ToolResult> result) {
        if (result.isEmpty()) {
            traceToolResult(state, step, Type.TOOL_COMPLETED, elapsed(started), call.name(), Outcome.STEP_LIMIT);
            state.markStepLimit();
            return;
        }
        switch (result.get()) {
            case ToolResult.Pending pending -> {
                state.suspend(call, pending.operationId());
                traceToolResult(state, step, Type.TOOL_PENDING, elapsed(started), call.name(), Outcome.PENDING);
            }
            case ToolResult.ApprovalRequired approval -> {
                state.suspendForApproval(call, approval.approvalId(), approval.preview());
                traceToolResult(state, step, Type.TOOL_APPROVAL_REQUIRED, elapsed(started),
                        call.name(), Outcome.APPROVAL_REQUIRED);
            }
            case ToolResult.Completed completed -> {
                var observation = completed.observation();
                traceToolResult(state, step, Type.TOOL_COMPLETED, elapsed(started),
                        call.name(), toolOutcome(observation));
                if (loading && !observation.authorizationRejected() && "ok".equals(observation.data().path("status").textValue())) {
                    state.activateSkill(call.arguments().path("skill").textValue());
                }
                var exchange = new AgentModel.ToolExchange(call, observation);
                if (observation.terminalAnswer() != null && !observation.authorizationRejected()
                        && contextBuilder.allowed(state, exchange)) {
                    state.observe(call.name(), observation);
                    state.complete(observation.terminalAnswer());
                } else {
                    state.addHistoryEntry(exchange);
                }
            }
        }
    }

    private void traceToolResult(AgentRunState state, int step, Type type, long durationMs,
                                 String toolName, Outcome outcome) {
        recordEvent(event(state, step, type).durationMs(durationMs).toolName(toolName).outcome(outcome).build());
    }

    private void traceRunFailure(AgentRunState state, int step, RuntimeException failure) {
        // 失去执行权时，原 Run 仍可由新执行者继续。
        if (!(failure instanceof AgentRunRepository.LeaseLostException)) {
            recordEvent(event(state, step, Type.RUN_FAILED)
                    .durationMs(elapsed(state.startedAtNanos())).errorType(failure.getClass().getSimpleName()).build());
        }
    }

    private static Outcome toolOutcome(ToolRegistry.Observation observation) {
        if (observation.authorizationRejected()) {
            return Outcome.REJECTED;
        }
        return observation.terminalAnswer() == null ? Outcome.EXECUTED : Outcome.TERMINAL_ANSWER;
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private void modelCompleted(AgentRunState state, int step, long duration, Outcome outcome,
                                AgentModel.UsageMetrics usage) {
        recordEvent(event(state, step, Type.MODEL_COMPLETED)
                .durationMs(duration).outcome(outcome)
                .promptTokens(usage.promptTokens()).completionTokens(usage.completionTokens())
                .cachedPromptTokens(usage.cachedPromptTokens()).build());
    }

    private static AgentTraceEvent.Builder event(AgentRunState state, int step, Type type) {
        return AgentTraceEvent.builder(state.traceId(), state.runId(), step, type);
    }

    private void recordEvent(AgentTraceEvent event) {
        try {
            tracer.record(event);
        } catch (RuntimeException ignored) {
            // 追踪输出失败时继续执行，保留原有业务结果或异常。
        }
    }
}

package com.tongji.agent;

import com.tongji.agent.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 单次运行的内存状态。由同一执行方在完整步骤之间暂停和恢复。 */
public final class AgentRunState {

    public static final int MAX_DECISIONS = 4;

    private final UUID runId;
    private final UUID traceId;
    private Long startedAtNanos;
    private final String message;
    private final long userId;
    private final AgentRunRegistry.Run run;
    private final Mode mode;
    private final List<AgentModel.HistoryEntry> history = new ArrayList<>();
    private List<UUID> appliedGuidanceIds = List.of();
    private int decisionCount;
    private long version;
    // 执行权只由领取事务授予，不随 Checkpoint 恢复。
    private AgentRunRepository.RunLease lease;
    private Status status;
    private String answer;
    private AgentCheckpoint.PendingToolCall pendingToolCall;

    public AgentRunState(String message, long userId, AgentRunRegistry.Run run) {
        this(message, userId, run, run == null ? UUID.randomUUID() : run.runId(), Mode.SYNC, Status.RUNNING);
    }

    private AgentRunState(String message, long userId, AgentRunRegistry.Run run, UUID runId, Mode mode, Status status) {
        if (message == null || runId == null || mode == null || status == null) {
            throw new IllegalArgumentException("Agent 运行数据无效");
        }
        this.message = message;
        this.userId = userId;
        this.run = run;
        this.runId = runId;
        this.mode = mode;
        this.status = status;
        this.traceId = UUID.randomUUID();
    }

    public static AgentRunState queued(String message, long userId, UUID runId) {
        return new AgentRunState(message, userId, null, runId, Mode.ASYNC, Status.QUEUED);
    }

    private AgentRunState(UUID runId, long userId, String message, Status status, int decisionCount,
                          String answer, long version, AgentCheckpoint checkpoint, Mode mode) {
        this.runId = runId;
        this.userId = userId;
        this.message = message;
        this.status = status;
        this.decisionCount = decisionCount;
        this.answer = answer;
        this.version = version;
        this.traceId = checkpoint.traceId();
        this.history.addAll(checkpoint.history());
        this.pendingToolCall = checkpoint.pendingToolCall();
        this.run = null;
        this.mode = mode;
    }

    public static AgentRunState restore(UUID runId, long userId, String message, Status status,
                                        int decisionCount, String answer, long version,
                                        AgentCheckpoint checkpoint, Mode mode) {
        if (runId == null || message == null || status == null || decisionCount < 0 || version < 0
                || checkpoint == null || mode == null) {
            throw new IllegalArgumentException("Agent checkpoint 恢复数据无效");
        }
        if ((status == Status.WAITING_TASK) != (checkpoint.pendingToolCall() != null)) {
            throw new IllegalArgumentException("Agent 等待状态与工具调用不匹配");
        }
        return new AgentRunState(runId, userId, message, status, decisionCount, answer, version, checkpoint, mode);
    }

    public String message() { return message; }
    public long userId() { return userId; }
    public UUID runId() { return runId; }
    public UUID traceId() { return traceId; }
    public Mode mode() { return mode; }

    boolean startIfNeeded() {
        if (startedAtNanos != null) return false;
        startedAtNanos = System.nanoTime();
        return true;
    }

    long startedAtNanos() { return startedAtNanos; }
    public List<AgentModel.HistoryEntry> history() { return List.copyOf(history); }
    public int decisionCount() { return decisionCount; }
    public Status status() { return status; }
    public String answer() { return answer; }
    public long version() { return version; }
    public AgentCheckpoint.PendingToolCall pendingToolCall() { return pendingToolCall; }
    public List<UUID> appliedGuidanceIds() { return appliedGuidanceIds; }

    void setAppliedGuidanceIds(List<UUID> ids) { appliedGuidanceIds = List.copyOf(ids); }
    void clearAppliedGuidanceIds() { appliedGuidanceIds = List.of(); }

    void attachLease(AgentRunRepository.RunLease lease) {
        if (mode != Mode.ASYNC || status != Status.RUNNING || this.lease != null
                || userId != lease.userId() || !runId.equals(lease.runId())) {
            throw new IllegalStateException("运行与租约不匹配");
        }
        this.lease = lease;
    }

    AgentRunRepository.RunLease lease() {
        if (lease == null) throw new AgentRunRepository.LeaseLostException(runId);
        return lease;
    }

    void incrementVersion() { version = Math.incrementExact(version); }

    public AgentCheckpoint checkpoint() {
        return new AgentCheckpoint(traceId, history, pendingToolCall);
    }

    AgentRunRegistry.Run run() { return run; }

    void addHistoryEntry(AgentModel.HistoryEntry entry) {
        requireRunning();
        history.add(entry);
    }

    void incrementDecisionCount() {
        requireRunning();
        decisionCount++;
    }

    void suspend(AgentModel.ToolCall call, UUID taskId) {
        requireRunning();
        pendingToolCall = new AgentCheckpoint.PendingToolCall(taskId, call);
        status = Status.WAITING_TASK;
    }

    void applyTaskResult(UUID taskId, ToolRegistry.Observation observation) {
        requireWaitingFor(taskId);
        history.add(new AgentModel.ToolExchange(pendingToolCall.call(), observation));
        pendingToolCall = null;
        status = Status.RESUME_PENDING;
    }

    void failWaitingTask(UUID taskId) {
        requireWaitingFor(taskId);
        pendingToolCall = null;
        status = Status.FAILED;
    }

    private void requireWaitingFor(UUID taskId) {
        if (status != Status.WAITING_TASK || !pendingToolCall.taskId().equals(taskId)) {
            throw new IllegalStateException("Agent 当前未等待该任务");
        }
    }

    void complete(String answer) {
        requireRunning();
        this.answer = answer;
        status = Status.COMPLETED;
    }

    void fail() {
        requireRunning();
        status = Status.FAILED;
    }

    void markStepLimit() {
        requireRunning();
        status = Status.STEP_LIMIT;
    }

    private void requireRunning() {
        if (status != Status.RUNNING) throw new IllegalStateException("Agent 运行已结束或未启动");
    }

    public enum Mode { SYNC, ASYNC }

    public enum Status { QUEUED, RUNNING, WAITING_TASK, RESUME_PENDING, COMPLETED, STEP_LIMIT, FAILED }
}

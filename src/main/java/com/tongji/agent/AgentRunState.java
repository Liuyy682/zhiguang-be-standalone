package com.tongji.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 单次运行的内存状态。由同一执行方在完整步骤之间暂停和恢复。 */
public final class AgentRunState {

    private final UUID runId;
    private final UUID traceId;
    private Long startedAtNanos;
    private final String message;
    private final long userId;
    private final AgentRunRegistry.Run run;
    private final List<AgentModel.HistoryEntry> history = new ArrayList<>();
    private int decisionCount;
    private long version;
    private Status status = Status.RUNNING;
    private String answer;

    public AgentRunState(String message, long userId, AgentRunRegistry.Run run) {
        this.message = message;
        this.userId = userId;
        this.run = run;
        this.runId = run == null ? UUID.randomUUID() : run.runId();
        this.traceId = UUID.randomUUID();
    }

    private AgentRunState(UUID runId, long userId, String message, Status status, int decisionCount,
                          String answer, long version, AgentCheckpoint checkpoint) {
        this.runId = runId;
        this.userId = userId;
        this.message = message;
        this.status = status;
        this.decisionCount = decisionCount;
        this.answer = answer;
        this.version = version;
        this.traceId = checkpoint.traceId();
        this.history.addAll(checkpoint.history());
        this.run = null;
    }

    public static AgentRunState restore(UUID runId, long userId, String message, Status status,
                                        int decisionCount, String answer, long version,
                                        AgentCheckpoint checkpoint) {
        if (runId == null || message == null || status == null || decisionCount < 0 || version < 0
                || checkpoint == null) {
            throw new IllegalArgumentException("Agent checkpoint 恢复数据无效");
        }
        return new AgentRunState(runId, userId, message, status, decisionCount, answer, version, checkpoint);
    }

    public String message() {
        return message;
    }

    public long userId() {
        return userId;
    }

    public UUID runId() {
        return runId;
    }

    public UUID traceId() {
        return traceId;
    }

    boolean startIfNeeded() {
        if (startedAtNanos != null) {
            return false;
        }
        startedAtNanos = System.nanoTime();
        return true;
    }

    long startedAtNanos() {
        return startedAtNanos;
    }

    public List<AgentModel.HistoryEntry> history() {
        return List.copyOf(history);
    }

    public int decisionCount() {
        return decisionCount;
    }

    public Status status() {
        return status;
    }

    public String answer() {
        return answer;
    }

    public long version() {
        return version;
    }

    void incrementVersion() {
        version = Math.incrementExact(version);
    }

    public AgentCheckpoint checkpoint() {
        return new AgentCheckpoint(traceId, history);
    }

    AgentRunRegistry.Run run() {
        return run;
    }

    void addHistoryEntry(AgentModel.HistoryEntry entry) {
        requireRunning();
        history.add(entry);
    }

    void incrementDecisionCount() {
        requireRunning();
        decisionCount++;
    }

    void complete(String answer) {
        requireRunning();
        this.answer = answer;
        status = Status.COMPLETED;
    }

    void markStepLimit() {
        requireRunning();
        status = Status.STEP_LIMIT;
    }

    private void requireRunning() {
        if (status != Status.RUNNING) {
            throw new IllegalStateException("Agent 运行已结束");
        }
    }

    public enum Status {
        RUNNING,
        COMPLETED,
        STEP_LIMIT
    }
}

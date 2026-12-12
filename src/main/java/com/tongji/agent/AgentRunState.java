package com.tongji.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 单次运行的内存状态。由同一执行方在完整步骤之间暂停和恢复。 */
public final class AgentRunState {

    private final UUID traceId = UUID.randomUUID();
    private Long startedAtNanos;
    private final String message;
    private final long userId;
    private final AgentRunRegistry.Run run;
    private final List<AgentModel.HistoryEntry> history = new ArrayList<>();
    private int decisionCount;
    private Status status = Status.RUNNING;
    private String answer;

    public AgentRunState(String message, long userId, AgentRunRegistry.Run run) {
        this.message = message;
        this.userId = userId;
        this.run = run;
    }

    public String message() {
        return message;
    }

    public long userId() {
        return userId;
    }

    public UUID runId() {
        return run == null ? null : run.runId();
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

package com.tongji.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Agent 运行状态的持久化入口。 */
public interface AgentRunRepository {
    String TASK_TIMEOUT_MESSAGE = "反馈报告生成超时";

    void create(AgentRunState state);

    void saveCheckpoint(AgentRunState state);

    void complete(AgentRunState state);

    boolean tryCompleteWithoutPendingGuidance(AgentRunState state, String answer);

    Optional<AgentRunState> load(long userId, UUID runId);

    void suspendWithTask(AgentRunState state);

    List<AgentRunRegistry.Guidance> pendingGuidance(long userId, UUID runId);

    AgentRunRegistry.Submission submitGuidance(long userId, UUID runId, UUID messageId, String message);

    Optional<Snapshot> getSnapshot(long userId, UUID runId);

    List<RunCandidate> runnableRuns(int limit);

    Optional<ClaimedRun> claimRun(RunCandidate candidate, String owner);

    boolean renewRun(RunLease lease);

    void requireRunLease(RunLease lease);

    int failExhaustedRuns(int limit);

    int failExpiredTasks(int limit);

    List<FinishedTask> finishedTasks(int limit);

    boolean saveResumption(AgentRunState state, UUID taskId, String error);

    void failRun(AgentRunState state, String error);

    void failSyncRun(AgentRunState state, String error);

    List<UUID> claimableTasks(int limit);

    Optional<Task> claimTask(UUID taskId, String owner);

    boolean completeTask(Task task, ObjectNode result);

    boolean retryTask(Task task, String error);

    boolean failTask(Task task, String error);

    boolean renewTask(Task task);

    enum ResumeMode { RUN, RESUME }

    record RunLease(long userId, UUID runId, String owner, long fence) {}

    record ClaimedRun(AgentRunState state, RunLease lease, ResumeMode resumeMode) {}

    final class LeaseLostException extends RuntimeException {
        public LeaseLostException(UUID runId) {
            super("Agent 运行租约已失效 " + runId);
        }
    }

    record RunCandidate(long userId, UUID runId, AgentRunState.Status status, long version) {}

    record FinishedTask(long userId, UUID runId, long version, UUID taskId, String toolName,
                        String status, ObjectNode result, boolean timedOut) {}

    record Task(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                String leaseOwner, long fence, int attempts, ReportDeadline deadline) {}

    record Snapshot(UUID runId, String status, String answer, String errorMessage,
                    TaskView task, List<UUID> unappliedGuidanceIds,
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    UUID conversationId) {
        public Snapshot(UUID id, String status, String answer, String error, TaskView task, List<UUID> ids) {
            this(id, status, answer, error, task, ids, null);
        }
    }

    record TaskView(UUID taskId, String status, ObjectNode result, String errorMessage) {}
}

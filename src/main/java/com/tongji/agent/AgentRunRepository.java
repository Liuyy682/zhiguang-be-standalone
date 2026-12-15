package com.tongji.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Agent 运行状态的持久化入口。 */
public interface AgentRunRepository {

    void create(AgentRunState state);

    void saveCheckpoint(AgentRunState state);

    void complete(AgentRunState state);

    Optional<AgentRunState> load(long userId, UUID runId);

    void suspendWithTask(AgentRunState state);

    List<AgentRunRegistry.Guidance> pendingGuidance(long userId, UUID runId);

    AgentRunRegistry.Submission submitGuidance(long userId, UUID runId, UUID messageId, String message);

    Optional<Snapshot> getSnapshot(long userId, UUID runId);

    List<RunCandidate> runnableRuns(int limit);

    Optional<AgentRunState> claimRun(RunCandidate candidate);

    List<FinishedTask> finishedTasks(int limit);

    boolean saveResumption(AgentRunState state, UUID taskId, String error);

    void failRun(AgentRunState state, String error);

    List<UUID> claimableTasks(int limit);

    Optional<Task> claimTask(UUID taskId, String owner);

    boolean completeTask(Task task, ObjectNode result);

    boolean retryTask(Task task, String error);

    boolean failTask(Task task, String error);

    boolean renewTask(Task task);

    record RunCandidate(long userId, UUID runId, AgentRunState.Status status, long version) {}

    record FinishedTask(long userId, UUID runId, long version, UUID taskId, String toolName,
                        String status, ObjectNode result) {}

    record Task(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                String leaseOwner, long fence, int attempts) {}

    record Snapshot(UUID runId, String status, String answer, String errorMessage,
                    TaskView task, List<UUID> unappliedGuidanceIds) {}

    record TaskView(UUID taskId, String status, ObjectNode result, String errorMessage) {}
}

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

    List<RunKey> queuedRuns(int limit);

    Optional<AgentRunState> claimRun(RunKey key);

    void failRun(AgentRunState state, String error);

    List<UUID> pendingTasks(int limit);

    Optional<Task> claimTask(UUID taskId);

    void succeedTask(UUID taskId, ObjectNode result);

    void failTask(UUID taskId, String error);

    record RunKey(long userId, UUID runId) {}

    record Task(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input) {}

    record Snapshot(UUID runId, String status, String answer, String errorMessage,
                    TaskView task, List<UUID> unappliedGuidanceIds) {}

    record TaskView(UUID taskId, String status, ObjectNode result, String errorMessage) {}
}

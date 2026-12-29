package com.tongji.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.tool.ToolRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Agent 运行状态的持久化入口。 */
public interface AgentRunRepository {
    String TASK_TIMEOUT_MESSAGE = "反馈报告生成超时";

    void create(AgentRunState state);

    void saveCheckpoint(AgentRunState state);

    void complete(AgentRunState state);

    boolean tryCompleteWithoutPendingGuidance(AgentRunState state, String answer);

    Optional<AgentRunState> load(long userId, UUID runId);

    void suspendWithTask(AgentRunState state);

    void suspendWithApproval(AgentRunState state);

    Optional<ApprovalView> getApproval(long userId, UUID runId, UUID approvalId);

    List<ApprovalView> listApprovals(long userId, ApprovalStatus status, int limit);

    ApprovalResolution resolveApproval(long userId, UUID runId, UUID approvalId,
                                       ApprovalDecision decision, String reason,
                                       ObjectNode modifiedArguments, ApprovalExecutor executor,
                                       Function<String, ToolRegistry.Observation> rejectionFactory,
                                       Function<String, ToolRegistry.Observation> expirationFactory);

    int expireApprovals(int limit, Function<String, ToolRegistry.Observation> expirationFactory);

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

    enum ApprovalStatus { PENDING, EXECUTED, REJECTED, EXPIRED, EXECUTION_FAILED }

    enum ApprovalDecision { APPROVE, REJECT }

    enum ApprovalResolutionOutcome { RESOLVED, NOT_FOUND, ALREADY_DECIDED, EXPIRED }

    @FunctionalInterface
    interface ApprovalExecutor {
        ToolRegistry.ApprovalExecution execute(String toolName, ObjectNode originalArgs, ObjectNode modifiedArgs);
    }

    record ApprovalResolution(ApprovalResolutionOutcome outcome, ApprovalView approval) {}

    record ApprovalView(UUID approvalId, UUID runId,
                        @JsonInclude(JsonInclude.Include.NON_NULL) UUID conversationId,
                        String toolName, String status, ObjectNode arguments,
                        @JsonInclude(JsonInclude.Include.NON_NULL) ObjectNode approvedArguments,
                        ObjectNode preview,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String decisionReason,
                        @JsonInclude(JsonInclude.Include.NON_NULL) ObjectNode result,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String errorMessage,
                        Instant expiresAt,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Instant decidedAt,
                        Instant createdAt) {}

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
                String leaseOwner, long fence, int attempts, ReportDeadline deadline, AgentRunState.TriggerSource triggerSource) {
        public Task { if (triggerSource == null) throw new IllegalArgumentException("运行来源不能为空"); }

        public Task(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                    String leaseOwner, long fence, int attempts, ReportDeadline deadline) {
            this(taskId, userId, runId, toolName, input, leaseOwner, fence, attempts, deadline,
                    AgentRunState.TriggerSource.USER_CHAT);
        }
    }

    record Snapshot(UUID runId, String status, String answer, String errorMessage,
                    TaskView task, List<UUID> unappliedGuidanceIds,
                    @JsonInclude(JsonInclude.Include.NON_NULL) UUID conversationId,
                    @JsonInclude(JsonInclude.Include.NON_NULL) ApprovalView approval) {
        public Snapshot(UUID id, String status, String answer, String error, TaskView task, List<UUID> ids) {
            this(id, status, answer, error, task, ids, null, null);
        }
        public Snapshot(UUID id, String status, String answer, String error, TaskView task, List<UUID> ids,
                        UUID conversationId) {
            this(id, status, answer, error, task, ids, conversationId, null);
        }
    }

    record TaskView(UUID taskId, String status, ObjectNode result, String errorMessage) {}
}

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

    /** 已领取的后台任务，携带执行期限与原运行来源。 */
    record Task(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                String leaseOwner, long fence, int attempts, ReportDeadline deadline, AgentRunState.TriggerSource triggerSource) {
        public Task { if (triggerSource == null) throw new IllegalArgumentException("运行来源不能为空"); }

        public static Builder builder(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                                      String leaseOwner, long fence, int attempts, ReportDeadline deadline) {
            return new Builder(taskId, userId, runId, toolName, input, leaseOwner, fence, attempts, deadline);
        }

        public static final class Builder {
            private final UUID taskId;
            private final long userId;
            private final UUID runId;
            private final String toolName;
            private final ObjectNode input;
            private final String leaseOwner;
            private final long fence;
            private final int attempts;
            private final ReportDeadline deadline;
            private AgentRunState.TriggerSource triggerSource = AgentRunState.TriggerSource.USER_CHAT;

            private Builder(UUID taskId, long userId, UUID runId, String toolName, ObjectNode input,
                                      String leaseOwner, long fence, int attempts, ReportDeadline deadline) {
                this.taskId = taskId;
                this.userId = userId;
                this.runId = runId;
                this.toolName = toolName;
                this.input = input;
                this.leaseOwner = leaseOwner;
                this.fence = fence;
                this.attempts = attempts;
                this.deadline = deadline;
            }

            public Builder triggerSource(AgentRunState.TriggerSource triggerSource) {
                this.triggerSource = triggerSource;
                return this;
            }

            public Task build() {
                return new Task(taskId, userId, runId, toolName, input, leaseOwner, fence, attempts, deadline, triggerSource);
            }
        }
    }

    /** 对外查询的运行快照，保留历史响应字段。 */
    record Snapshot(UUID runId, String status, String answer, String errorMessage,
                    TaskView task, List<UUID> unappliedGuidanceIds,
                    @JsonInclude(JsonInclude.Include.NON_NULL) UUID conversationId,
                    @JsonInclude(JsonInclude.Include.NON_NULL) ApprovalView approval) {

        public static Builder builder(UUID runId, String status) {
            return new Builder(runId, status);
        }

        public static final class Builder {
            private final UUID runId;
            private final String status;
            private String answer = null;
            private String errorMessage = null;
            private TaskView task = null;
            private List<UUID> unappliedGuidanceIds = List.of();
            private UUID conversationId = null;
            private ApprovalView approval = null;

            private Builder(UUID runId, String status) {
                this.runId = runId;
                this.status = status;
            }

            public Builder answer(String answer) {
                this.answer = answer;
                return this;
            }

            public Builder errorMessage(String errorMessage) {
                this.errorMessage = errorMessage;
                return this;
            }

            public Builder task(TaskView task) {
                this.task = task;
                return this;
            }

            public Builder unappliedGuidanceIds(List<UUID> unappliedGuidanceIds) {
                this.unappliedGuidanceIds = unappliedGuidanceIds;
                return this;
            }

            public Builder conversationId(UUID conversationId) {
                this.conversationId = conversationId;
                return this;
            }

            public Builder approval(ApprovalView approval) {
                this.approval = approval;
                return this;
            }

            public Snapshot build() {
                return new Snapshot(runId, status, answer, errorMessage, task, unappliedGuidanceIds, conversationId, approval);
            }
        }
    }

    record TaskView(UUID taskId, String status, ObjectNode result, String errorMessage) {}
}

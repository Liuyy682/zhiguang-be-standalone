package com.tongji.agent;

import com.tongji.agent.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.Collections;
import java.util.LinkedHashSet;

/** 单次运行的内存状态。由同一执行方在完整步骤之间暂停和恢复。 */
public final class AgentRunState {

    public record ExecutionBudget(int business, int loads, int total) {
        private static final int MAX_BUSINESS_TOOL_CALLS = 3;
        private static final int MAX_SKILL_LOADS = 2;
        private static final int MAX_TOTAL_DECISIONS = MAX_BUSINESS_TOOL_CALLS + MAX_SKILL_LOADS + 1;

        public static ExecutionBudget remaining(AgentRunState state, boolean enabled) {
            int limit = enabled ? MAX_TOTAL_DECISIONS : MAX_BUSINESS_TOOL_CALLS + 1;
            return new ExecutionBudget(Math.max(0, MAX_BUSINESS_TOOL_CALLS - state.businessToolCallCount()),
                    enabled ? Math.max(0, MAX_SKILL_LOADS - state.skillLoadCount()) : 0,
                    limit - state.decisionCount());
        }

        public boolean finalOnly() { return total <= 1 || business == 0; }
    }

    public enum TriggerSource { USER_CHAT, PROACTIVE_TICKET }
    private final TriggerSource triggerSource;
    private final ProactiveContext proactiveContext;
    public TriggerSource triggerSource() { return triggerSource; }
    public ProactiveContext proactiveContext() { return proactiveContext; }

    private UUID conversationId;
    private boolean newTopic;
    private ConversationAnchor conversationAnchor;
    private MemorySnapshot memorySnapshot;
    public MemorySnapshot memorySnapshot() { return memorySnapshot; }
    void memorySnapshot(MemorySnapshot snapshot) { memorySnapshot = snapshot; }

    private final Set<ReferencedResource> resources = new LinkedHashSet<>();
    private FeedbackReportMeta feedbackReportMeta;

    public UUID conversationId() { return conversationId; }
    public boolean newTopic() { return newTopic; }
    public ConversationAnchor conversationAnchor() { return conversationAnchor; }
    public List<ReferencedResource> referencedResources() { return List.copyOf(resources); }
    public FeedbackReportMeta feedbackReportMeta() { return feedbackReportMeta; }
    public void inherit(Collection<ReferencedResource> refs) { resources.addAll(refs); }
    public boolean hasReadableHistory() {
        return conversationId != null && conversationAnchor != null && conversationAnchor.anchorSeq() > 0;
    }

    AgentRunState conversation(UUID id, boolean shift) {
        if (proactiveContext != null && (id != null || shift)) throw new IllegalArgumentException("主动运行不能关联会话");
        conversationId = id;
        newTopic = shift;
        return this;
    }

    void anchor(ConversationAnchor anchor) {
        if (proactiveContext != null && anchor != null) throw new IllegalArgumentException("主动运行不能关联会话锚点");
        conversationAnchor = anchor;
    }

    boolean tryDeliver(AgentModel.ToolExchange exchange, java.util.function.BooleanSupplier complete) {
        var previousResources = referencedResources();
        var previousMeta = feedbackReportMeta;
        boolean delivered = false;
        try {
            observe(exchange.toolCall().name(), exchange.observation());
            delivered = complete.getAsBoolean();
            return delivered;
        } finally {
            // 有待处理的补充指令时，下一轮投影需重新检查权限。
            if (!delivered) {
                resources.retainAll(previousResources);
                feedbackReportMeta = previousMeta;
            }
        }
    }

    public void observe(String name, ToolRegistry.Observation observation) {
        var refs = ResourceReferenceExtractor.extract(name, observation);
        inherit(refs);
        if (name.equals("generate_feedback_report") && !refs.isEmpty()) {
            feedbackReportMeta = new FeedbackReportMeta(observation.data().path("postId").asText(),
                    observation.data().path("status").asText());
        }
    }

    private int businessToolCallCount;
    private int skillLoadCount;
    private final Set<String> activatedSkills = new LinkedHashSet<>();
    private final Set<String> allowedTools;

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
    private AgentCheckpoint.PendingApproval pendingApproval;

    public AgentRunState(String message, long userId, AgentRunRegistry.Run run) {
        this(message, userId, run, null);
    }

    public AgentRunState(String message, long userId, AgentRunRegistry.Run run, Set<String> allowedTools) {
        this(message, userId, run, allowedTools, run == null ? UUID.randomUUID() : run.runId(), Mode.SYNC, Status.RUNNING, null);
    }

    private AgentRunState(String message, long userId, AgentRunRegistry.Run run, Set<String> allowedTools,
                          UUID runId, Mode mode, Status status, ProactiveContext context) {
        proactiveContext = context;
        triggerSource = context == null ? TriggerSource.USER_CHAT : TriggerSource.PROACTIVE_TICKET;
        if (allowedTools != null && allowedTools.stream().anyMatch(t -> t == null || t.isBlank())) {
            throw new IllegalArgumentException("允许的工具名称无效");
        }
        this.allowedTools = immutableSet(allowedTools);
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
        return queued(message, userId, runId, null);
    }

    public static AgentRunState queued(String message, long userId, UUID runId, Set<String> allowedTools) {
        return new AgentRunState(message, userId, null, allowedTools, runId, Mode.ASYNC, Status.QUEUED, null);
    }

    public static AgentRunState queuedProactive(String message, long userId, UUID runId,
                                                ProactiveContext context, Set<String> allowedTools) {
        if (context == null) throw new IllegalArgumentException("主动运行缺少工单");
        return new AgentRunState(message, userId, null, allowedTools, runId, Mode.ASYNC, Status.QUEUED, context);
    }

    private AgentRunState(UUID runId, long userId, String message, Status status, int decisionCount,
                          String answer, long version, AgentCheckpoint checkpoint, Mode mode, TriggerSource source) {
        triggerSource = source;
        proactiveContext = checkpoint.proactiveContext();
        this.runId = runId;
        this.userId = userId;
        this.message = message;
        this.status = status;
        this.decisionCount = decisionCount;
        this.allowedTools = immutableSet(checkpoint.allowedTools());
        activatedSkills.addAll(checkpoint.activatedSkills());
        if (checkpoint.businessToolCallCount() == null) {
            // 旧版非终态决策都已发起工具调用，挂起的调用尚未写入历史。
            businessToolCallCount = switch (status) {
                case RUNNING, WAITING_TASK, WAITING_APPROVAL, RESUME_PENDING, QUEUED -> decisionCount;
                case COMPLETED, FAILED, STEP_LIMIT -> (int) Math.min(decisionCount,
                        checkpoint.history().stream().filter(AgentModel.ToolExchange.class::isInstance).count());
            };
        } else {
            businessToolCallCount = checkpoint.businessToolCallCount();
            skillLoadCount = checkpoint.skillLoadCount() == null ? 0 : checkpoint.skillLoadCount();
            if ((long) businessToolCallCount + skillLoadCount > decisionCount) {
                throw new IllegalArgumentException("工具调用超过决策次数");
            }
        }
        this.answer = answer;
        this.version = version;
        this.traceId = checkpoint.traceId();
        conversationAnchor = checkpoint.conversationAnchor();
        inherit(checkpoint.referencedResources());
        memorySnapshot = checkpoint.memorySnapshot();
        feedbackReportMeta = checkpoint.feedbackReportMeta();
        this.history.addAll(checkpoint.history());
        this.pendingToolCall = checkpoint.pendingToolCall();
        this.pendingApproval = checkpoint.pendingApproval();
        this.run = null;
        this.mode = mode;
    }

    public static AgentRunState restore(UUID runId, long userId, String message, Status status,
                                        int decisionCount, String answer, long version,
                                        AgentCheckpoint checkpoint, Mode mode) {
        return restore(runId, userId, message, status, decisionCount, answer, version, checkpoint, mode, TriggerSource.USER_CHAT);
    }

    public static AgentRunState restore(UUID runId, long userId, String message, Status status,
                                        int decisionCount, String answer, long version,
                                        AgentCheckpoint checkpoint, Mode mode, TriggerSource source) {
        if (runId == null || message == null || status == null || decisionCount < 0 || version < 0
                || checkpoint == null || mode == null) {
            throw new IllegalArgumentException("Agent checkpoint 恢复数据无效");
        }
        if (source == null || (source == TriggerSource.USER_CHAT) != (checkpoint.proactiveContext() == null)
                || source == TriggerSource.PROACTIVE_TICKET && (mode != Mode.ASYNC || checkpoint.conversationAnchor() != null
                || status == Status.WAITING_APPROVAL || checkpoint.pendingApproval() != null
                || checkpoint.history().stream().anyMatch(AgentModel.UserGuidance.class::isInstance))) {
            throw new IllegalArgumentException("运行来源与检查点不符");
        }
        if ((status == Status.WAITING_TASK) != (checkpoint.pendingToolCall() != null)) {
            throw new IllegalArgumentException("Agent 等待状态与工具调用不匹配");
        }
        if ((status == Status.WAITING_APPROVAL) != (checkpoint.pendingApproval() != null)) {
            throw new IllegalArgumentException("Agent 审批状态与待审批数据不匹配");
        }
        if (checkpoint.pendingToolCall() != null && checkpoint.pendingApproval() != null) {
            throw new IllegalArgumentException("Agent checkpoint 不能同时等待后台任务和人工审批");
        }
        return new AgentRunState(runId, userId, message, status, decisionCount, answer, version, checkpoint, mode, source);
    }

    private static Set<String> immutableSet(Collection<String> names) {
        return names == null ? null : Collections.unmodifiableSet(new LinkedHashSet<>(names));
    }

    public int businessToolCallCount() { return businessToolCallCount; }
    public int skillLoadCount() { return skillLoadCount; }
    public Set<String> activatedSkills() { return immutableSet(activatedSkills); }
    public Set<String> allowedTools() { return allowedTools; }

    void incrementBusinessToolCallCount() { requireRunning(); businessToolCallCount++; }
    void incrementSkillLoadCount() { requireRunning(); skillLoadCount++; }
    void activateSkill(String name) { requireRunning(); activatedSkills.add(name); }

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
    public AgentCheckpoint.PendingApproval pendingApproval() { return pendingApproval; }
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
        return new AgentCheckpoint(traceId, history, pendingToolCall, List.copyOf(activatedSkills),
                businessToolCallCount, skillLoadCount, allowedTools == null ? null : List.copyOf(allowedTools),
                conversationAnchor, referencedResources(), feedbackReportMeta, memorySnapshot, pendingApproval, proactiveContext);
    }

    AgentRunRegistry.Run run() { return run; }

    void addHistoryEntry(AgentModel.HistoryEntry entry) {
        if (proactiveContext != null && entry instanceof AgentModel.UserGuidance)
            throw new IllegalArgumentException("主动运行不能接收指导");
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
        pendingApproval = null;
        status = Status.WAITING_TASK;
    }

    void suspendForApproval(AgentModel.ToolCall call, UUID approvalId, com.fasterxml.jackson.databind.node.ObjectNode preview) {
        if (triggerSource != TriggerSource.USER_CHAT) throw new IllegalStateException("主动运行不能审批");
        requireRunning();
        pendingApproval = new AgentCheckpoint.PendingApproval(approvalId, call, preview);
        pendingToolCall = null;
        status = Status.WAITING_APPROVAL;
    }

    void applyApprovalOutcome(UUID approvalId, ToolRegistry.Observation observation) {
        if (status != Status.WAITING_APPROVAL || pendingApproval == null
                || !pendingApproval.approvalId().equals(approvalId)) {
            throw new IllegalStateException("Agent 当前未等待该审批");
        }
        history.add(new AgentModel.ToolExchange(pendingApproval.call(), observation));
        pendingApproval = null;
        status = Status.RESUME_PENDING;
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

    // 正式消息写入失败时，内存可能已先进入终态，数据库事务已回滚。
    void abortSync() {
        if (mode != Mode.SYNC) throw new IllegalStateException();
        status = Status.FAILED;
        answer = null;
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

    public enum Status { QUEUED, RUNNING, WAITING_TASK, WAITING_APPROVAL, RESUME_PENDING, COMPLETED, STEP_LIMIT, FAILED }
}

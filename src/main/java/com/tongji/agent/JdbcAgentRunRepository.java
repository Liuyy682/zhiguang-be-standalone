package com.tongji.agent;

import com.tongji.agent.approval.AgentApprovalProperties;
import com.tongji.agent.conversation.AgentConversationProperties;
import com.tongji.agent.conversation.ConversationAnchor;
import com.tongji.agent.memory.MemorySceneResolver;
import com.tongji.agent.conversation.ConversationBusyException;
import com.tongji.agent.conversation.ConversationNotFoundException;
import com.tongji.agent.conversation.TopicShiftDetector;
import com.tongji.agent.memory.AgentMemoryService;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.security.ResourceReferenceExtractor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** MySQL 存储的 Agent 运行状态仓库。 */
@Repository
public class JdbcAgentRunRepository implements AgentRunRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcAgentRunRepository.class);

    private static final String STATE_COLUMNS = "trigger_source, conversation_id, new_topic, user_id, run_id, status, message, checkpoint_json, "
            + "decision_count, answer, version, execution_mode, error_message";

    private static final String ACTIVE_LEASE = """
            WHERE task_id = ? AND status = 'RUNNING' AND lease_owner = ? AND fence = ?
              AND lease_until > CURRENT_TIMESTAMP(3)
              AND deadline_at > CURRENT_TIMESTAMP(3)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AgentTaskProperties properties;
    private final int approvalTimeoutSeconds;
    private final TransactionTemplate transaction;
    private final TransactionTemplate snapshotTransaction;

    private final AgentMemoryService memories;
    private final PostResourceAccessPolicy permissions;
    private final int summaryTriggerTurns;

    @Autowired
    public JdbcAgentRunRepository(JdbcTemplate jdbc, ObjectMapper mapper, AgentTaskProperties properties,
                                  AgentConversationProperties conversationProperties,
                                  ObjectProvider<AgentApprovalProperties> approvalProperties,
                                  ObjectProvider<PlatformTransactionManager> transactionManager,
                                  ObjectProvider<AgentMemoryService> memories,
                                  ObjectProvider<PostResourceAccessPolicy> permissions) {
        this(builder(jdbc, mapper, properties)
                .conversationProperties(conversationProperties)
                .approvalProperties(approvalProperties.getIfAvailable(AgentApprovalProperties::defaults))
                .transactionManager(transactionManager.getIfAvailable())
                .memories(memories.getIfAvailable())
                .permissions(permissions.getIfAvailable()));
    }

    public static Builder builder(JdbcTemplate jdbc, ObjectMapper mapper, AgentTaskProperties properties) {
        return new Builder(jdbc, mapper, properties);
    }

    public static final class Builder {
        private final JdbcTemplate jdbc;
        private final ObjectMapper mapper;
        private final AgentTaskProperties properties;
        private AgentApprovalProperties approvalProperties = AgentApprovalProperties.defaults();
        private AgentConversationProperties conversationProperties;
        private PlatformTransactionManager transactionManager;
        private AgentMemoryService memories;
        private PostResourceAccessPolicy permissions;

        private Builder(JdbcTemplate jdbc, ObjectMapper mapper, AgentTaskProperties properties) {
            if (jdbc == null || mapper == null || properties == null) {
                throw new IllegalArgumentException("JdbcTemplate、ObjectMapper 和任务配置不能为空");
            }
            this.jdbc = jdbc;
            this.mapper = mapper;
            this.properties = properties;
        }

        public Builder approvalProperties(AgentApprovalProperties approvalProperties) {
            if (approvalProperties == null) throw new IllegalArgumentException("审批配置不能为空");
            this.approvalProperties = approvalProperties;
            return this;
        }

        public Builder conversationProperties(AgentConversationProperties conversationProperties) {
            if (conversationProperties == null) throw new IllegalArgumentException("会话配置不能为空");
            this.conversationProperties = conversationProperties;
            return this;
        }

        public Builder transactionManager(PlatformTransactionManager transactionManager) {
            this.transactionManager = transactionManager;
            return this;
        }

        public Builder memories(AgentMemoryService memories) {
            this.memories = memories;
            return this;
        }

        public Builder permissions(PostResourceAccessPolicy permissions) {
            this.permissions = permissions;
            return this;
        }

        public JdbcAgentRunRepository build() {
            return new JdbcAgentRunRepository(this);
        }
    }

    private JdbcAgentRunRepository(Builder builder) {
        this.jdbc = builder.jdbc;
        this.mapper = builder.mapper;
        this.properties = builder.properties;
        this.memories = builder.memories;
        this.permissions = builder.permissions;
        this.summaryTriggerTurns = builder.conversationProperties == null
                ? 4 : builder.conversationProperties.summaryTriggerTurns();
        this.approvalTimeoutSeconds = builder.approvalProperties.timeoutSeconds();
        PlatformTransactionManager manager = builder.transactionManager;
        if (manager == null) {
            DataSource dataSource = jdbc.getDataSource();
            if (dataSource == null) {
                throw new IllegalArgumentException("AgentRunRepository 需要配置数据源");
            }
            manager = new DataSourceTransactionManager(dataSource);
        }
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.snapshotTransaction = new TransactionTemplate(manager);
        this.snapshotTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.snapshotTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Override
    public void create(AgentRunState state) {
        boolean readOnly = state.triggerSource() != AgentRunState.TriggerSource.USER_CHAT;
        if (memories != null && state.conversationId() == null)
            state.memorySnapshot(memories.recallInitial(state.userId(), state.message(), readOnly));
        transaction.executeWithoutResult(tx -> {
            if (state.conversationId() != null) {
                acquire(state);
                if (memories != null) {
                    var a = state.conversationAnchor();
                    var turns = MemorySceneResolver.recentTurns(jdbc, state.userId(), state.conversationId().toString(),
                            a.topicBoundarySeq(), a.anchorSeq(), a.topicShifted());
                    state.memorySnapshot(turns.isEmpty()
                            ? memories.recallInitial(state.userId(), state.message(), readOnly)
                            : memories.recallInitial(state.userId(), state.message(), turns, readOnly));
                }
            }
            jdbc.update("""
                        INSERT INTO agent_run
                            (user_id, run_id, status, message, checkpoint_json, decision_count, answer,
                             execution_mode, error_message, version, conversation_id, new_topic, trigger_source)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)
                        """,
                state.userId(), state.runId().toString(), state.status().name(), state.message(),
                serialize(state.checkpoint()), state.decisionCount(), state.answer(), state.mode().name(), state.version(),
                java.util.Objects.toString(state.conversationId(), null), state.newTopic(), state.triggerSource().name());
        });
    }

    private static UUID conversation(ResultSet rs) throws SQLException {
        var id = rs.getString("conversation_id");
        return id == null ? null : UUID.fromString(id);
    }

    private record Locked(String active, long seq, long boundary, Long summary) {}

    private Locked lock(long user, UUID id) {
        if (id == null) return null;
        return jdbc.query("""
                SELECT active_run_id,next_seq,topic_boundary_seq,active_summary_id FROM agent_conversation
                WHERE user_id=? AND conversation_id=? FOR UPDATE
                """, (r,n) -> new Locked(r.getString(1), r.getLong(2), r.getLong(3), r.getObject(4, Long.class)),
                user, id.toString()).stream().findFirst().orElseThrow(ConversationNotFoundException::new);
    }

    private void acquire(AgentRunState state) {
        var row = lock(state.userId(), state.conversationId());
        String id = state.conversationId().toString();
        if (row.active() != null && !row.active().equals(state.runId().toString())) {
            if (!jdbc.queryForList("SELECT 1 FROM agent_run WHERE user_id=? AND run_id=?",
                    state.userId(), state.runId().toString()).isEmpty())
                throw new org.springframework.dao.DuplicateKeyException("运行已存在");
            throw new ConversationBusyException();
        }
        var known = new java.util.HashSet<String>();
        if (TopicShiftDetector.needsKnownPosts(state.newTopic(), state.message())) jdbc.query("""
                SELECT DISTINCT jt.post_id FROM agent_message m JOIN JSON_TABLE(
                COALESCE(m.referenced_resources_json,JSON_ARRAY()), '$[*]' COLUMNS(post_id VARCHAR(20) PATH '$.postId')
                ) jt WHERE m.user_id=? AND m.conversation_id=? AND m.seq>?
                """, (org.springframework.jdbc.core.RowCallbackHandler) r -> known.add(r.getString(1)),
                state.userId(), id, row.boundary());
        state.anchor(new ConversationAnchor(row.seq(), row.boundary(), row.summary(),
                TopicShiftDetector.shifted(state.newTopic(), state.message(), known)));
        jdbc.update("UPDATE agent_conversation SET active_run_id=? WHERE conversation_id=?", state.runId().toString(), id);
    }

    private void release(UUID id, UUID run) {
        if (id != null) jdbc.update("UPDATE agent_conversation SET active_run_id=NULL WHERE conversation_id=? AND active_run_id=?",
                id.toString(), run.toString());
    }

    private void finish(AgentRunState state, AgentRunState.Status status, String answer) {
        if (memories != null && state.triggerSource() == AgentRunState.TriggerSource.USER_CHAT
                && status == AgentRunState.Status.COMPLETED) memories.enqueue(state);
        if (state.conversationId() == null || status == AgentRunState.Status.RUNNING) return;
        if (status == AgentRunState.Status.COMPLETED)
            commitConversationMessages(state, answer, state.referencedResources());
        release(state.conversationId(), state.runId());
    }

    private void commitConversationMessages(AgentRunState state, String answer, List<ReferencedResource> resources) {
        if (!jdbc.queryForList("SELECT 1 FROM agent_message WHERE user_id=? AND run_id=? LIMIT 1",
                state.userId(), state.runId().toString()).isEmpty()) return;
        String id = state.conversationId().toString();
        long seq = state.conversationAnchor().anchorSeq();
        if (state.conversationAnchor().topicShifted()) jdbc.update("""
                UPDATE agent_conversation SET topic_boundary_seq=next_seq,active_summary_id=NULL,
                summary_status='IDLE',summary_attempts=0,summary_error=NULL,summary_lease_owner=NULL,summary_lease_until=NULL
                WHERE conversation_id=?
                """, id);
        message(state, ++seq, "USER", state.message(), null, null);
        for (var entry : state.history()) {
            if (entry instanceof AgentModel.UserGuidance g) message(state, ++seq, "USER_GUIDANCE", g.message(), null, null);
        }
        var meta = state.feedbackReportMeta();
        String metadata = meta == null ? null : serialize(java.util.Map.of("feedbackReport",
                java.util.Map.of("postId", meta.postId(), "status", meta.status(), "runId", state.runId())));
        message(state, ++seq, "ASSISTANT", answer, serialize(resources), metadata);
        requireOne(jdbc.update("""
                UPDATE agent_conversation SET next_seq=?,last_message_at=NOW(3)
                WHERE conversation_id=? AND active_run_id=? AND next_seq=?
                """, seq, id, state.runId().toString(), state.conversationAnchor().anchorSeq()), state.runId(), "会话锚点变化");
        jdbc.update("""
                UPDATE agent_conversation c SET summary_status='PENDING',summary_attempts=0,summary_error=NULL,
                    summary_available_at=NOW(3)
                WHERE conversation_id=? AND summary_status<>'RUNNING' AND
                (SELECT COUNT(DISTINCT run_id) FROM agent_message m WHERE m.conversation_id=c.conversation_id
                AND m.seq>COALESCE((SELECT covered_until_seq FROM agent_summary WHERE id=c.active_summary_id),
                c.topic_boundary_seq))>=?
                """, id, summaryTriggerTurns);
    }

    private void message(AgentRunState state, long seq, String role, String content, String refs, String metadata) {
        jdbc.update("""
                INSERT INTO agent_message(user_id,conversation_id,run_id,seq,role,content,referenced_resources_json,metadata_json)
                VALUES(?,?,?,?,?,?,?,?)
                """, state.userId(), state.conversationId().toString(), state.runId().toString(), seq, role, content, refs, metadata);
    }

    @Override
    public void saveCheckpoint(AgentRunState state) {
        if (state.status() != AgentRunState.Status.RUNNING) {
            throw new IllegalArgumentException("只能保存进行中的 Agent 检查点");
        }
        updateState(state);
    }

    @Override
    public void complete(AgentRunState state) {
        if (state.status() != AgentRunState.Status.COMPLETED && state.status() != AgentRunState.Status.STEP_LIMIT) {
            throw new IllegalArgumentException("只能提交已结束的 Agent 运行");
        }
        updateState(state);
    }

    @Override
    public boolean tryCompleteWithoutPendingGuidance(AgentRunState state, String answer) {
        if (state.mode() != AgentRunState.Mode.ASYNC || state.status() != AgentRunState.Status.RUNNING) {
            throw new IllegalArgumentException("只能结束持有租约的异步运行");
        }
        Boolean completed = transaction.execute(tx -> {
            lock(state.userId(), state.conversationId());
            RunLease lease = state.lease();
            List<Integer> locked = jdbc.query("""
                            SELECT 1 FROM agent_run
                            WHERE user_id = ? AND run_id = ? AND execution_mode = 'ASYNC' AND status = 'RUNNING'
                              AND version = ? AND lease_owner = ? AND fence = ?
                              AND lease_until > CURRENT_TIMESTAMP(3)
                            FOR UPDATE
                            """,
                    (rs, rowNum) -> rs.getInt(1), state.userId(), state.runId().toString(), state.version(),
                    lease.owner(), lease.fence());
            if (locked.isEmpty()) throw new LeaseLostException(state.runId());

            List<Integer> pending = state.triggerSource() != AgentRunState.TriggerSource.USER_CHAT ? List.of() : jdbc.query("""
                            SELECT 1 FROM agent_guidance
                            WHERE user_id = ? AND run_id = ? AND applied_at IS NULL
                            ORDER BY id LIMIT 1 FOR UPDATE
                            """,
                    (rs, rowNum) -> rs.getInt(1), state.userId(), state.runId().toString());
            if (!pending.isEmpty()) return false;

            persistState(state, AgentRunState.Status.COMPLETED, answer);
            finish(state, AgentRunState.Status.COMPLETED, answer);
            return true;
        });
        if (!Boolean.TRUE.equals(completed)) return false;
        state.complete(answer);
        state.incrementVersion();
        return true;
    }

    private void updateState(AgentRunState state) {
        transaction.executeWithoutResult(tx -> {
            lock(state.userId(), state.conversationId());
            persistState(state);
            markGuidanceApplied(state);
            finish(state, state.status(), state.answer());
        });
        state.incrementVersion();
    }

    private void persistState(AgentRunState state) {
        persistState(state, state.status(), state.answer());
    }

    private void persistState(AgentRunState state, AgentRunState.Status targetStatus, String answer) {
        RunLease lease = state.mode() == AgentRunState.Mode.ASYNC ? state.lease() : null;
        boolean running = targetStatus == AgentRunState.Status.RUNNING;
        int updated = jdbc.update("""
                        UPDATE agent_run
                        SET status = ?, checkpoint_json = ?, decision_count = ?, answer = ?,
                            error_message = NULL, resume_mode = 'RUN', recovery_count = 0,
                            lease_owner = IF(?, lease_owner, NULL), lease_until = IF(?, lease_until, NULL),
                            version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND version = ? AND status = 'RUNNING'
                          AND execution_mode = ? AND (execution_mode = 'SYNC' OR
                              (lease_owner = ? AND fence = ? AND lease_until > CURRENT_TIMESTAMP(3)))
                        """, targetStatus.name(), serialize(state.checkpoint()), state.decisionCount(), answer,
                running, running, state.userId(), state.runId().toString(), state.version(), state.mode().name(),
                lease == null ? null : lease.owner(), lease == null ? null : lease.fence());
        if (updated != 1 && state.mode() == AgentRunState.Mode.ASYNC) {
            throw new LeaseLostException(state.runId());
        }
        requireOne(updated, state.runId(), "Agent 运行版本冲突或状态已变化");
    }

    @Override
    public Optional<AgentRunState> load(long userId, UUID runId) {
        return jdbc.query("SELECT " + STATE_COLUMNS + " FROM agent_run WHERE user_id = ? AND run_id = ?",
                STATE_MAPPER, userId, runId.toString()).stream().findFirst();
    }

    @Override
    public void suspendWithTask(AgentRunState state) {
        if (state.status() != AgentRunState.Status.WAITING_TASK || state.mode() != AgentRunState.Mode.ASYNC
                || state.pendingToolCall() == null) {
            throw new IllegalArgumentException("只能为异步运行提交带工具任务的挂起检查点");
        }
        AgentCheckpoint.PendingToolCall pending = state.pendingToolCall();
        transaction.executeWithoutResult(tx -> {
            persistState(state);
            jdbc.update("""
                            INSERT INTO agent_task
                                (task_id, user_id, run_id, tool_name, input_json, status, deadline_at)
                            VALUES (?, ?, ?, ?, ?, 'PENDING',
                                DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND))
                            """,
                    pending.taskId().toString(), state.userId(), state.runId().toString(),
                    pending.call().name(), serialize(pending.call().arguments()), properties.deadlineSeconds());
            markGuidanceApplied(state);
        });
        state.incrementVersion();
    }

    @Override
    public void suspendWithApproval(AgentRunState state) {
        if (state.triggerSource() != AgentRunState.TriggerSource.USER_CHAT)
            throw new IllegalStateException("主动运行不能审批");
        if (state.status() != AgentRunState.Status.WAITING_APPROVAL || state.mode() != AgentRunState.Mode.ASYNC
                || state.pendingApproval() == null) {
            throw new IllegalArgumentException("只能为异步运行提交待审批检查点");
        }
        AgentCheckpoint.PendingApproval pending = state.pendingApproval();
        transaction.executeWithoutResult(tx -> {
            persistState(state);
            jdbc.update("""
                            INSERT INTO agent_approval
                                (approval_id, user_id, run_id, tool_name, input_json, preview_json, status, expires_at)
                            VALUES (?, ?, ?, ?, ?, ?, 'PENDING',
                                DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND))
                            """,
                    pending.approvalId().toString(), state.userId(), state.runId().toString(),
                    pending.call().name(), serialize(pending.call().arguments()),
                    serialize(pending.preview()), approvalTimeoutSeconds);
            markGuidanceApplied(state);
        });
        state.incrementVersion();
    }

    @Override
    public Optional<ApprovalView> getApproval(long userId, UUID runId, UUID approvalId) {
        return jdbc.query("""
                        SELECT a.approval_id, a.run_id, r.conversation_id, a.tool_name, a.status,
                               a.input_json, a.approved_input_json, a.preview_json, a.decision_reason,
                               a.result_json, a.error_message, a.expires_at, a.decided_at, a.created_at
                        FROM agent_approval a
                        JOIN agent_run r ON r.user_id = a.user_id AND r.run_id = a.run_id
                        WHERE a.user_id = ? AND a.run_id = ? AND a.approval_id = ?
                        """, APPROVAL_MAPPER, userId, runId.toString(), approvalId.toString())
                .stream().findFirst();
    }

    @Override
    public List<ApprovalView> listApprovals(long userId, ApprovalStatus status, int limit) {
        if (limit <= 0) return List.of();
        if (status == null) {
            return jdbc.query("""
                            SELECT a.approval_id, a.run_id, r.conversation_id, a.tool_name, a.status,
                                   a.input_json, a.approved_input_json, a.preview_json, a.decision_reason,
                                   a.result_json, a.error_message, a.expires_at, a.decided_at, a.created_at
                            FROM agent_approval a
                            JOIN agent_run r ON r.user_id = a.user_id AND r.run_id = a.run_id
                            WHERE a.user_id = ?
                            ORDER BY a.created_at DESC, a.approval_id DESC
                            LIMIT ?
                            """, APPROVAL_MAPPER, userId, limit);
        }
        return jdbc.query("""
                        SELECT a.approval_id, a.run_id, r.conversation_id, a.tool_name, a.status,
                               a.input_json, a.approved_input_json, a.preview_json, a.decision_reason,
                               a.result_json, a.error_message, a.expires_at, a.decided_at, a.created_at
                        FROM agent_approval a
                        JOIN agent_run r ON r.user_id = a.user_id AND r.run_id = a.run_id
                        WHERE a.user_id = ? AND a.status = ?
                        ORDER BY a.created_at DESC, a.approval_id DESC
                        LIMIT ?
                        """, APPROVAL_MAPPER, userId, status.name(), limit);
    }

    @Override
    public ApprovalResolution resolveApproval(long userId, UUID runId, UUID approvalId,
                                              ApprovalDecision decision, String reason,
                                              ObjectNode modifiedArguments, ApprovalExecutor executor,
                                              Function<String, ToolRegistry.Observation> rejectionFactory,
                                              Function<String, ToolRegistry.Observation> expirationFactory) {
        if (decision == null || executor == null || rejectionFactory == null || expirationFactory == null) {
            throw new IllegalArgumentException("审批参数无效");
        }
        return transaction.execute(tx -> {
            // 统一先锁 agent_run 再锁 agent_approval，与 submitGuidance / expireApprovals 保持一致加锁顺序。
            List<AgentRunState> runRows = jdbc.query(
                    "SELECT " + STATE_COLUMNS + " FROM agent_run WHERE user_id = ? AND run_id = ? AND trigger_source = 'USER_CHAT' AND execution_mode = 'ASYNC' FOR UPDATE",
                    STATE_MAPPER, userId, runId.toString());
            if (runRows.isEmpty()) {
                return new ApprovalResolution(ApprovalResolutionOutcome.NOT_FOUND, null);
            }
            AgentRunState state = runRows.get(0);

            record LockedApproval(String toolName, String status, ObjectNode input, boolean expired) {}
            List<LockedApproval> approvalRows = jdbc.query("""
                            SELECT tool_name, status, input_json,
                                   (expires_at <= CURRENT_TIMESTAMP(3)) AS expired
                            FROM agent_approval
                            WHERE user_id = ? AND run_id = ? AND approval_id = ?
                            FOR UPDATE
                            """,
                    (rs, rowNum) -> new LockedApproval(
                            rs.getString("tool_name"),
                            rs.getString("status"),
                            readObject(rs.getString("input_json")),
                            rs.getBoolean("expired")),
                    userId, runId.toString(), approvalId.toString());
            if (approvalRows.isEmpty()) {
                return new ApprovalResolution(ApprovalResolutionOutcome.NOT_FOUND, null);
            }
            LockedApproval locked = approvalRows.get(0);
            if (!ApprovalStatus.PENDING.name().equals(locked.status())) {
                return new ApprovalResolution(ApprovalResolutionOutcome.ALREADY_DECIDED,
                        getApproval(userId, runId, approvalId).orElse(null));
            }
            if (state.status() != AgentRunState.Status.WAITING_APPROVAL
                    || state.pendingApproval() == null
                    || !state.pendingApproval().approvalId().equals(approvalId)) {
                return new ApprovalResolution(ApprovalResolutionOutcome.ALREADY_DECIDED,
                        getApproval(userId, runId, approvalId).orElse(null));
            }
            if (locked.expired()) {
                ToolRegistry.Observation expiredObs = expirationFactory.apply(locked.toolName());
                markApprovalExpiredAndResume(state, approvalId, expiredObs);
                return new ApprovalResolution(ApprovalResolutionOutcome.EXPIRED,
                        getApproval(userId, runId, approvalId).orElse(null));
            }

            if (decision == ApprovalDecision.REJECT) {
                ToolRegistry.Observation rejectedObs = rejectionFactory.apply(locked.toolName());
                jdbc.update("""
                                UPDATE agent_approval
                                SET status = 'REJECTED', decision_reason = ?, result_json = ?,
                                    decided_at = CURRENT_TIMESTAMP(3), updated_at = CURRENT_TIMESTAMP(3)
                                WHERE user_id = ? AND run_id = ? AND approval_id = ? AND status = 'PENDING'
                                """, reason, serialize(rejectedObs.data()),
                        userId, runId.toString(), approvalId.toString());
                state.applyApprovalOutcome(approvalId, rejectedObs);
                persistApprovalResumption(state);
            } else {
                ToolRegistry.ApprovalExecution execution = executor.execute(
                        locked.toolName(), locked.input(), modifiedArguments);
                String targetStatus = execution.executed()
                        ? ApprovalStatus.EXECUTED.name() : ApprovalStatus.EXECUTION_FAILED.name();
                jdbc.update("""
                                UPDATE agent_approval
                                SET status = ?, approved_input_json = ?, decision_reason = ?,
                                    result_json = ?, error_message = ?,
                                    decided_at = CURRENT_TIMESTAMP(3), updated_at = CURRENT_TIMESTAMP(3)
                                WHERE user_id = ? AND run_id = ? AND approval_id = ? AND status = 'PENDING'
                                """, targetStatus, serialize(execution.effectiveArguments()), reason,
                        serialize(execution.observation().data()), execution.failureMessage(),
                        userId, runId.toString(), approvalId.toString());
                state.applyApprovalOutcome(approvalId, execution.observation());
                persistApprovalResumption(state);
            }
            return new ApprovalResolution(ApprovalResolutionOutcome.RESOLVED,
                    getApproval(userId, runId, approvalId).orElse(null));
        });
    }

    @Override
    public int expireApprovals(int limit, Function<String, ToolRegistry.Observation> expirationFactory) {
        if (limit <= 0) return 0;
        record Candidate(UUID approvalId, long userId, UUID runId) {}
        List<Candidate> candidates = jdbc.query("""
                        SELECT approval_id, user_id, run_id FROM agent_approval
                        WHERE status = 'PENDING' AND expires_at <= CURRENT_TIMESTAMP(3)
                        ORDER BY expires_at, approval_id LIMIT ?
                        """,
                (rs, rowNum) -> new Candidate(UUID.fromString(rs.getString("approval_id")),
                        rs.getLong("user_id"), UUID.fromString(rs.getString("run_id"))),
                limit);
        int expiredCount = 0;
        for (Candidate candidate : candidates) {
            Boolean updated = transaction.execute(tx -> {
                List<AgentRunState> runRows = jdbc.query(
                        "SELECT " + STATE_COLUMNS + " FROM agent_run WHERE user_id = ? AND run_id = ? AND trigger_source = 'USER_CHAT' AND execution_mode = 'ASYNC' FOR UPDATE",
                        STATE_MAPPER, candidate.userId(), candidate.runId().toString());
                if (runRows.isEmpty()) return false;
                AgentRunState state = runRows.get(0);
                List<String> tools = jdbc.query("""
                                SELECT tool_name FROM agent_approval
                                WHERE user_id = ? AND run_id = ? AND approval_id = ?
                                  AND status = 'PENDING' AND expires_at <= CURRENT_TIMESTAMP(3)
                                FOR UPDATE
                                """,
                        (rs, rowNum) -> rs.getString("tool_name"),
                        candidate.userId(), candidate.runId().toString(), candidate.approvalId().toString());
                if (tools.isEmpty()) return false;
                if (state.status() != AgentRunState.Status.WAITING_APPROVAL
                        || state.pendingApproval() == null
                        || !state.pendingApproval().approvalId().equals(candidate.approvalId())) {
                    jdbc.update("""
                                    UPDATE agent_approval
                                    SET status = 'EXPIRED', decided_at = CURRENT_TIMESTAMP(3),
                                        updated_at = CURRENT_TIMESTAMP(3)
                                    WHERE user_id = ? AND run_id = ? AND approval_id = ? AND status = 'PENDING'
                                    """, candidate.userId(), candidate.runId().toString(), candidate.approvalId().toString());
                    return true;
                }
                markApprovalExpiredAndResume(state, candidate.approvalId(), expirationFactory.apply(tools.get(0)));
                return true;
            });
            if (Boolean.TRUE.equals(updated)) expiredCount++;
        }
        return expiredCount;
    }

    private void markApprovalExpiredAndResume(AgentRunState state, UUID approvalId,
                                              ToolRegistry.Observation expiredObs) {
        jdbc.update("""
                        UPDATE agent_approval
                        SET status = 'EXPIRED', result_json = ?, error_message = '人工审批已超时',
                            decided_at = CURRENT_TIMESTAMP(3), updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND approval_id = ? AND status = 'PENDING'
                        """, serialize(expiredObs.data()),
                state.userId(), state.runId().toString(), approvalId.toString());
        state.applyApprovalOutcome(approvalId, expiredObs);
        persistApprovalResumption(state);
    }

    private void persistApprovalResumption(AgentRunState state) {
        int changed = jdbc.update("""
                        UPDATE agent_run
                        SET status = 'RESUME_PENDING', checkpoint_json = ?, error_message = NULL,
                            resume_mode = 'RESUME', recovery_count = 0,
                            lease_owner = NULL, lease_until = NULL,
                            version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND version = ?
                          AND execution_mode = 'ASYNC' AND status = 'WAITING_APPROVAL'
                        """, serialize(state.checkpoint()),
                state.userId(), state.runId().toString(), state.version());
        requireOne(changed, state.runId(), "Agent 审批恢复状态冲突");
    }

    @Override
    public List<AgentRunRegistry.Guidance> pendingGuidance(long userId, UUID runId) {
        return jdbc.query("""
                        SELECT message_id, message, created_at FROM agent_guidance
                        WHERE user_id = ? AND run_id = ? AND applied_at IS NULL ORDER BY id
                        """,
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new AgentRunRegistry.Guidance(UUID.fromString(rs.getString("message_id")),
                            rs.getString("message"), ts == null ? null : ts.getTime());
                }, userId, runId.toString());
    }

    @Override
    public AgentRunRegistry.Submission submitGuidance(long userId, UUID runId, UUID messageId, String message) {
        if (messageId == null || message == null) {
            throw new IllegalArgumentException("Agent 指令数据无效");
        }
        return transaction.execute(tx -> {
            List<RunLock> locked = jdbc.query("""
                            SELECT execution_mode, status, checkpoint_json FROM agent_run
                            WHERE trigger_source = 'USER_CHAT' AND user_id = ? AND run_id = ? FOR UPDATE
                            """,
                    (rs, rowNum) -> new RunLock(rs.getString("execution_mode"), rs.getString("status"),
                            readCheckpoint(rs.getString("checkpoint_json"))), userId, runId.toString());
            if (locked.isEmpty() || !AgentRunState.Mode.ASYNC.name().equals(locked.get(0).mode())) {
                return AgentRunRegistry.Submission.NOT_FOUND;
            }
            RunLock run = locked.get(0);
            List<String> existing = jdbc.query("""
                            SELECT message FROM agent_guidance
                            WHERE user_id = ? AND run_id = ? AND message_id = ?
                            """,
                    (rs, rowNum) -> rs.getString(1), userId, runId.toString(), messageId.toString());
            if (!existing.isEmpty()) {
                return existing.get(0).equals(message)
                        ? AgentRunRegistry.Submission.ACCEPTED : AgentRunRegistry.Submission.CONFLICT;
            }
            if (isTerminal(run.status()) || AgentRunState.Status.RESUME_PENDING.name().equals(run.status())) {
                return AgentRunRegistry.Submission.NOT_FOUND;
            }

            if (AgentRunState.Status.WAITING_TASK.name().equals(run.status())) {
                AgentCheckpoint.PendingToolCall pending = run.checkpoint().pendingToolCall();
                if (pending == null) {
                    return AgentRunRegistry.Submission.NOT_FOUND;
                }
                List<String> taskStatuses = jdbc.query("""
                                SELECT status FROM agent_task WHERE task_id = ? AND user_id = ? AND run_id = ? FOR UPDATE
                                """,
                        (rs, rowNum) -> rs.getString(1), pending.taskId().toString(), userId, runId.toString());
                if (taskStatuses.isEmpty() || isTaskTerminal(taskStatuses.get(0))) {
                    return AgentRunRegistry.Submission.NOT_FOUND;
                }
            }
            if (AgentRunState.Status.WAITING_APPROVAL.name().equals(run.status())) {
                AgentCheckpoint.PendingApproval pending = run.checkpoint().pendingApproval();
                if (pending == null) {
                    return AgentRunRegistry.Submission.NOT_FOUND;
                }
                List<Integer> activeApprovals = jdbc.query("""
                                SELECT 1 FROM agent_approval
                                WHERE approval_id = ? AND user_id = ? AND run_id = ?
                                  AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP(3)
                                FOR UPDATE
                                """,
                        (rs, rowNum) -> rs.getInt(1), pending.approvalId().toString(), userId, runId.toString());
                if (activeApprovals.isEmpty()) {
                    return AgentRunRegistry.Submission.NOT_FOUND;
                }
            }

            Integer count = jdbc.queryForObject("""
                            SELECT COUNT(*) FROM agent_guidance WHERE user_id = ? AND run_id = ?
                            """, Integer.class, userId, runId.toString());
            if (count != null && count >= AgentRunRegistry.MAX_MESSAGES_PER_RUN) {
                return AgentRunRegistry.Submission.LIMIT_REACHED;
            }
            jdbc.update("""
                            INSERT INTO agent_guidance (user_id, run_id, message_id, message)
                            VALUES (?, ?, ?, ?)
                            """, userId, runId.toString(), messageId.toString(), message);
            return AgentRunRegistry.Submission.ACCEPTED;
        });
    }

    @Override
    public Optional<Snapshot> getSnapshot(long userId, UUID runId) {
        return snapshotTransaction.execute(tx -> jdbc.query("SELECT " + STATE_COLUMNS + " FROM agent_run "
                                + "WHERE user_id = ? AND run_id = ? AND trigger_source = 'USER_CHAT' AND execution_mode = 'ASYNC'",
                        (rs, rowNum) -> mapSnapshot(rs), userId, runId.toString()).stream().findFirst());
    }

    private Snapshot mapSnapshot(ResultSet rs) throws SQLException {
        AgentCheckpoint checkpoint = readCheckpoint(rs.getString("checkpoint_json"));
        AgentCheckpoint.PendingToolCall pending = checkpoint.pendingToolCall();
        TaskView task = null;
        if (pending != null) {
            List<TaskView> views = jdbc.query("""
                            SELECT status, result_json, error_message FROM agent_task
                            WHERE task_id = ? AND user_id = ? AND run_id = ?
                            """,
                    (taskRs, rowNum) -> new TaskView(pending.taskId(), lower(taskRs.getString("status")),
                            readObject(taskRs.getString("result_json")), taskRs.getString("error_message")),
                    pending.taskId().toString(), rs.getLong("user_id"), rs.getString("run_id"));
            if (!views.isEmpty()) task = views.get(0);
        }
        AgentCheckpoint.PendingApproval pendingApproval = checkpoint.pendingApproval();
        ApprovalView approval = null;
        if (pendingApproval != null) {
            approval = getApproval(rs.getLong("user_id"), UUID.fromString(rs.getString("run_id")),
                    pendingApproval.approvalId()).orElse(null);
        }
        List<UUID> unapplied = jdbc.query("""
                        SELECT message_id FROM agent_guidance
                        WHERE user_id = ? AND run_id = ? AND applied_at IS NULL ORDER BY id
                        """,
                (guidanceRs, rowNum) -> UUID.fromString(guidanceRs.getString(1)),
                rs.getLong("user_id"), rs.getString("run_id"));
        String answer = rs.getString("answer");
        if (permissions != null) {
            var check = permissions.check(rs.getLong("user_id"));
            if (answer != null && !check.allows(checkpoint.referencedResources())) answer = PostResourceAccessPolicy.REDACTED;
            if (task != null && task.result() != null && !check.allows(ResourceReferenceExtractor.extract(
                    pending.call().name(), ToolRegistry.Observation.builder(task.result()).build()))) {
                task = new TaskView(task.taskId(), task.status(), mapper.createObjectNode().put("status","unavailable"), task.errorMessage());
            }
        }
        return Snapshot.builder(UUID.fromString(rs.getString("run_id")), lower(rs.getString("status")))
                .answer(answer)
                .errorMessage(rs.getString("error_message"))
                .task(task)
                .unappliedGuidanceIds(unapplied)
                .conversationId(conversation(rs))
                .approval(approval).build();
    }

    @Override
    public List<RunCandidate> runnableRuns(int limit) {
        if (limit <= 0) return List.of();
        return jdbc.query("""
                        SELECT user_id, run_id, status, version FROM agent_run
                        WHERE execution_mode = 'ASYNC' AND (
                            status IN ('QUEUED', 'RESUME_PENDING') OR
                            (status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(3)
                                AND recovery_count < ?))
                        ORDER BY CASE WHEN status = 'RUNNING' THEN lease_until ELSE created_at END,
                                 user_id, run_id LIMIT ?
                        """,
                (rs, rowNum) -> new RunCandidate(rs.getLong("user_id"), UUID.fromString(rs.getString("run_id")),
                        AgentRunState.Status.valueOf(rs.getString("status")), rs.getLong("version")),
                properties.runMaxRecoveries(), limit);
    }

    @Override
    public Optional<ClaimedRun> claimRun(RunCandidate candidate, String owner) {
        requireOwner(owner);
        if (candidate.status() != AgentRunState.Status.QUEUED
                && candidate.status() != AgentRunState.Status.RESUME_PENDING
                && candidate.status() != AgentRunState.Status.RUNNING) return Optional.empty();
        return transaction.execute(tx -> {
            int updated = jdbc.update("""
                            UPDATE agent_run SET status = 'RUNNING', lease_owner = ?,
                                lease_until = DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND),
                                fence = fence + 1, recovery_count = recovery_count + ?,
                                version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                            WHERE user_id = ? AND run_id = ? AND version = ? AND status = ?
                              AND execution_mode = 'ASYNC'
                              AND (status IN ('QUEUED', 'RESUME_PENDING') OR
                                  (status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(3)
                                      AND recovery_count < ?))
                            """, owner, properties.runLeaseSeconds(),
                    candidate.status() == AgentRunState.Status.RUNNING ? 1 : 0, candidate.userId(),
                    candidate.runId().toString(), candidate.version(), candidate.status().name(),
                    properties.runMaxRecoveries());
            if (updated != 1) return Optional.empty();
            return jdbc.query("SELECT " + STATE_COLUMNS + ", fence, recovery_count, resume_mode FROM agent_run "
                            + "WHERE user_id = ? AND run_id = ?",
                    (rs, rowNum) -> {
                        AgentRunState state = STATE_MAPPER.mapRow(rs, rowNum);
                        RunLease lease = new RunLease(candidate.userId(), candidate.runId(), owner, rs.getLong("fence"));
                        state.attachLease(lease);
                        ResumeMode resumeMode = ResumeMode.valueOf(rs.getString("resume_mode"));
                        log.info("Agent 领取运行 runId={} previousStatus={} fence={} recoveryCount={} resumeMode={}",
                                candidate.runId(), candidate.status(), lease.fence(), rs.getInt("recovery_count"), resumeMode);
                        return new ClaimedRun(state, lease, resumeMode);
                    }, candidate.userId(), candidate.runId().toString()).stream().findFirst();
        });
    }

    @Override
    public boolean renewRun(RunLease lease) {
        return jdbc.update("""
                        UPDATE agent_run SET lease_until = DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND),
                            updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND execution_mode = 'ASYNC'
                          AND status = 'RUNNING' AND lease_owner = ? AND fence = ?
                          AND lease_until > CURRENT_TIMESTAMP(3)
                        """, properties.runLeaseSeconds(), lease.userId(), lease.runId().toString(),
                lease.owner(), lease.fence()) == 1;
    }

    @Override
    public void requireRunLease(RunLease lease) {
        Integer found = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM agent_run WHERE user_id = ? AND run_id = ?
                          AND execution_mode = 'ASYNC' AND status = 'RUNNING'
                          AND lease_owner = ? AND fence = ? AND lease_until > CURRENT_TIMESTAMP(3)
                        """, Integer.class, lease.userId(), lease.runId().toString(), lease.owner(), lease.fence());
        if (found == null || found != 1) throw new LeaseLostException(lease.runId());
    }

    @Override
    public int failExhaustedRuns(int limit) {
        if (limit <= 0) return 0;
        record Candidate(long user, UUID id, UUID run) {}
        var rows = jdbc.query("""
                SELECT user_id,conversation_id,run_id FROM agent_run WHERE execution_mode='ASYNC' AND status='RUNNING'
                AND lease_until<=NOW(3) AND recovery_count>=? ORDER BY lease_until,user_id,run_id LIMIT ?
                """, (r,n) -> new Candidate(r.getLong(1), conversation(r), UUID.fromString(r.getString(3))),
                properties.runMaxRecoveries(), limit);
        int count = 0;
        for (var row : rows) count += transaction.execute(tx -> {
            lock(row.user(), row.id());
            int changed = jdbc.update("""
                    UPDATE agent_run SET status='FAILED',error_message='异步运行恢复次数已耗尽',
                    lease_owner=NULL,lease_until=NULL,version=version+1 WHERE user_id=? AND run_id=?
                    AND execution_mode='ASYNC' AND status='RUNNING' AND lease_until<=NOW(3) AND recovery_count>=?
                    """, row.user(), row.run().toString(), properties.runMaxRecoveries());
            if (changed == 1) release(row.id(), row.run());
            return changed;
        });
        return count;
    }

    @Override
    public int failExpiredTasks(int limit) {
        if (limit <= 0) return 0;
        // 多实例直接按状态范围更新会在二级索引上产生间隙锁死锁。先无锁选取，再按主键更新并复查。
        var ids = jdbc.queryForList("""
                        SELECT task_id FROM agent_task
                        WHERE status IN ('PENDING', 'RUNNING') AND deadline_at <= CURRENT_TIMESTAMP(3)
                        ORDER BY deadline_at, task_id LIMIT ?
                        """, String.class, limit);
        if (ids.isEmpty()) return 0;
        return new NamedParameterJdbcTemplate(jdbc).update("""
                        UPDATE agent_task FORCE INDEX (PRIMARY)
                        SET status = 'FAILED', error_message = :message,
                            lease_owner = NULL, lease_until = NULL, updated_at = CURRENT_TIMESTAMP(3)
                        WHERE task_id IN (:ids) AND status IN ('PENDING', 'RUNNING')
                          AND deadline_at <= CURRENT_TIMESTAMP(3)
                        """, Map.of("ids", ids, "message", TASK_TIMEOUT_MESSAGE));
    }

    @Override
    public List<FinishedTask> finishedTasks(int limit) {
        if (limit <= 0) return List.of();
        return jdbc.query("""
                        SELECT r.user_id, r.run_id, r.version, t.task_id, t.tool_name, t.status,
                               t.error_message,
                               CASE WHEN JSON_TYPE(t.result_json) = 'OBJECT' THEN t.result_json END AS result_json
                        FROM agent_run r
                        JOIN agent_task t ON t.user_id = r.user_id AND t.run_id = r.run_id
                          AND JSON_UNQUOTE(JSON_EXTRACT(r.checkpoint_json,
                              '$.pendingToolCall.taskId')) = t.task_id
                        WHERE r.execution_mode = 'ASYNC' AND r.status = 'WAITING_TASK'
                          AND t.status IN ('SUCCEEDED', 'FAILED')
                        ORDER BY t.updated_at, r.user_id, r.run_id LIMIT ?
                        """,
                (rs, rowNum) -> new FinishedTask(rs.getLong("user_id"), UUID.fromString(rs.getString("run_id")),
                        rs.getLong("version"), UUID.fromString(rs.getString("task_id")), rs.getString("tool_name"),
                        rs.getString("status"), readObject(rs.getString("result_json")),
                        TASK_TIMEOUT_MESSAGE.equals(rs.getString("error_message"))), limit);
    }

    @Override
    public boolean saveResumption(AgentRunState state, UUID taskId, String error) {
        boolean validResult = switch (state.status()) {
            case RESUME_PENDING -> error == null;
            case FAILED -> error != null && !error.isBlank();
            default -> false;
        };
        if (!validResult || state.mode() != AgentRunState.Mode.ASYNC || state.pendingToolCall() != null) {
            throw new IllegalArgumentException("Agent 任务恢复数据无效");
        }
        return transaction.execute(tx -> {
            lock(state.userId(), state.conversationId());
            int changed = jdbc.update("""
                        UPDATE agent_run
                        SET status = ?, checkpoint_json = ?, error_message = ?, resume_mode = 'RESUME', recovery_count = 0,
                            lease_owner = NULL, lease_until = NULL,
                            version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND version = ?
                          AND execution_mode = 'ASYNC' AND status = 'WAITING_TASK'
                          AND JSON_UNQUOTE(JSON_EXTRACT(checkpoint_json,
                              '$.pendingToolCall.taskId')) = ?
                        """, state.status().name(), serialize(state.checkpoint()), error,
                state.userId(), state.runId().toString(), state.version(), taskId.toString());
            if (changed == 1 && state.status() == AgentRunState.Status.FAILED) release(state.conversationId(), state.runId());
            return changed == 1;
        });
    }

    @Override
    public void failSyncRun(AgentRunState state, String error) {
        if (state.mode() != AgentRunState.Mode.SYNC
                || state.conversationId() == null && state.status() != AgentRunState.Status.RUNNING
                || error == null || error.isBlank()) throw new IllegalArgumentException("同步运行失败参数无效");
        Runnable update = () -> {
            lock(state.userId(), state.conversationId());
            int updated = jdbc.update("""
                UPDATE agent_run SET status = 'FAILED', error_message = ?, version = version + 1,
                    updated_at = CURRENT_TIMESTAMP(3)
                WHERE user_id = ? AND run_id = ? AND version = ? AND status = 'RUNNING' AND execution_mode = 'SYNC'
                """, error, state.userId(), state.runId().toString(), state.version());
            requireOne(updated, state.runId(), "同步运行状态已变化");
            release(state.conversationId(), state.runId());
        };
        if (state.conversationId() == null) update.run();
        else transaction.executeWithoutResult(tx -> update.run());
        state.abortSync();
        state.incrementVersion();
    }

    @Override
    public void failRun(AgentRunState state, String error) {
        if (error == null || error.isBlank()) throw new IllegalArgumentException("Agent 运行错误信息不能为空");
        RunLease lease = state.lease();
        transaction.executeWithoutResult(tx -> {
            lock(state.userId(), state.conversationId());
            int updated = jdbc.update("""
                            UPDATE agent_run SET status = 'FAILED', error_message = ?,
                                lease_owner = NULL, lease_until = NULL,
                                version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                            WHERE user_id = ? AND run_id = ? AND version = ?
                              AND status = 'RUNNING' AND execution_mode = 'ASYNC'
                              AND lease_owner = ? AND fence = ? AND lease_until > CURRENT_TIMESTAMP(3)
                            """, error, state.userId(), state.runId().toString(), state.version(),
                    lease.owner(), lease.fence());
            if (updated != 1) throw new LeaseLostException(state.runId());
            release(state.conversationId(), state.runId());
        });
    }

    @Override
    public List<UUID> claimableTasks(int limit) {
        if (limit <= 0) return List.of();
        return jdbc.query("""
                        SELECT task_id FROM (
                            (SELECT task_id, available_at AS due_at FROM agent_task
                             WHERE status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP(3)
                               AND deadline_at > CURRENT_TIMESTAMP(3)
                             ORDER BY available_at, task_id LIMIT ?)
                            UNION ALL
                            (SELECT task_id, lease_until AS due_at FROM agent_task
                             WHERE status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(3)
                               AND deadline_at > CURRENT_TIMESTAMP(3)
                             ORDER BY lease_until, task_id LIMIT ?)
                        ) claimable
                        ORDER BY due_at, task_id LIMIT ?
                        """,
                (rs, rowNum) -> UUID.fromString(rs.getString(1)), limit, limit, limit);
    }

    @Override
    public Optional<Task> claimTask(UUID taskId, String owner) {
        requireOwner(owner);
        return transaction.execute(tx -> {
            List<TaskLease> rows = jdbc.query("""
                            SELECT status, fence, attempts FROM agent_task WHERE task_id = ?
                              AND deadline_at > CURRENT_TIMESTAMP(3)
                              AND ((status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP(3))
                                OR (status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(3)))
                            FOR UPDATE
                            """,
                    (rs, rowNum) -> new TaskLease(rs.getString("status"), rs.getLong("fence"),
                            rs.getInt("attempts")), taskId.toString());
            if (rows.isEmpty()) return Optional.empty();
            TaskLease lease = rows.get(0);
            // 最后一次执行宕机时没有 Worker 主动写失败，领取方负责结束过期任务。
            if (lease.attempts() >= properties.maxAttempts()) {
                jdbc.update("""
                                UPDATE agent_task SET status = 'FAILED', lease_owner = NULL, lease_until = NULL,
                                    error_message = 'Agent 任务重试次数已耗尽', updated_at = CURRENT_TIMESTAMP(3)
                                WHERE task_id = ? AND status = ? AND fence = ? AND attempts >= ?
                                  AND deadline_at > CURRENT_TIMESTAMP(3)
                                  AND (status = 'PENDING' OR lease_until <= CURRENT_TIMESTAMP(3))
                                """, taskId.toString(), lease.status(), lease.fence(), properties.maxAttempts());
                return Optional.empty();
            }
            int updated = jdbc.update("""
                            UPDATE agent_task SET status = 'RUNNING', lease_owner = ?,
                                lease_until = LEAST(deadline_at,
                                    DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND)),
                                fence = fence + 1, attempts = attempts + 1,
                                updated_at = CURRENT_TIMESTAMP(3)
                            WHERE task_id = ? AND fence = ? AND deadline_at > CURRENT_TIMESTAMP(3) AND (
                                (status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP(3)) OR
                                (status = 'RUNNING' AND lease_until <= CURRENT_TIMESTAMP(3)))
                            """, owner, properties.leaseSeconds(), taskId.toString(), lease.fence());
            if (updated != 1) return Optional.empty();
            return readTask(taskId);
        });
    }

    @Override
    public boolean completeTask(Task task, ObjectNode result) {
        if (result == null) throw new IllegalArgumentException("Agent 任务结果不能为空");
        requireTask(task);
        int updated = jdbc.update("""
                        UPDATE agent_task SET status = 'SUCCEEDED', result_json = ?, error_message = NULL,
                            lease_owner = NULL, lease_until = NULL,
                            updated_at = CURRENT_TIMESTAMP(3)
                        """ + ACTIVE_LEASE, serialize(result), task.taskId().toString(), task.leaseOwner(), task.fence());
        return updated == 1;
    }

    @Override
    public boolean retryTask(Task task, String error) {
        requireTask(task);
        if (error == null || error.isBlank()) throw new IllegalArgumentException("Agent 任务错误信息不能为空");
        if (task.attempts() >= properties.maxAttempts()) return failTask(task, error);
        return jdbc.update("""
                        UPDATE agent_task SET status = 'PENDING', error_message = NULL,
                            lease_owner = NULL, lease_until = NULL,
                            available_at = DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND),
                            updated_at = CURRENT_TIMESTAMP(3)
                        """ + ACTIVE_LEASE, properties.retryDelaySeconds(), task.taskId().toString(),
                task.leaseOwner(), task.fence()) == 1;
    }

    @Override
    public boolean failTask(Task task, String error) {
        requireTask(task);
        if (error == null || error.isBlank()) throw new IllegalArgumentException("Agent 任务错误信息不能为空");
        return jdbc.update("""
                        UPDATE agent_task SET status = 'FAILED', error_message = ?,
                            lease_owner = NULL, lease_until = NULL,
                            updated_at = CURRENT_TIMESTAMP(3)
                        """ + ACTIVE_LEASE, error, task.taskId().toString(), task.leaseOwner(), task.fence()) == 1;
    }

    @Override
    public boolean renewTask(Task task) {
        requireTask(task);
        return jdbc.update("""
                        UPDATE agent_task SET lease_until = LEAST(deadline_at,
                                GREATEST(lease_until,
                                    DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND))),
                            updated_at = CURRENT_TIMESTAMP(3)
                        """ + ACTIVE_LEASE, properties.leaseSeconds(), task.taskId().toString(),
                task.leaseOwner(), task.fence()) == 1;
    }

    private Optional<Task> readTask(UUID taskId) {
        // 从查询发出时计时，避免把响应传输和反序列化耗时再加回任务预算。
        long queryStart = System.nanoTime();
        return jdbc.query("""
                        SELECT t.task_id, t.user_id, t.run_id, t.tool_name, t.input_json, t.lease_owner, t.fence, t.attempts, r.trigger_source,
                               TIMESTAMPDIFF(MICROSECOND, CURRENT_TIMESTAMP(3), deadline_at) AS remaining_micros
                        FROM agent_task t JOIN agent_run r ON t.user_id = r.user_id AND t.run_id = r.run_id
                        WHERE t.task_id = ? AND t.deadline_at > CURRENT_TIMESTAMP(3)
                        """,
                (rs, rowNum) -> Task.builder(UUID.fromString(rs.getString("task_id")), rs.getLong("user_id"),
                        UUID.fromString(rs.getString("run_id")), rs.getString("tool_name"),
                        readObject(rs.getString("input_json")), rs.getString("lease_owner"),
                        rs.getLong("fence"), rs.getInt("attempts"),
                        ReportDeadline.fromDatabase(queryStart, rs.getLong("remaining_micros")))
                        .triggerSource(source(rs)).build(),
                taskId.toString()).stream().findFirst();
    }

    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank() || owner.length() > 64) {
            throw new IllegalArgumentException("Agent 租约所有者无效");
        }
    }

    private static void requireTask(Task task) {
        if (task == null || task.taskId() == null || task.leaseOwner() == null || task.leaseOwner().isBlank()
                || task.fence() < 1 || task.attempts() < 1) {
            throw new IllegalArgumentException("Agent 任务租约数据无效");
        }
    }

    private record TaskLease(String status, long fence, int attempts) { }

    private void markGuidanceApplied(AgentRunState state) {
        List<UUID> ids = state.appliedGuidanceIds();
        if (ids.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(state.userId());
        args.add(state.runId().toString());
        ids.forEach(id -> args.add(id.toString()));
        int count = jdbc.update("UPDATE agent_guidance SET applied_at = CURRENT_TIMESTAMP(3) "
                + "WHERE user_id = ? AND run_id = ? AND applied_at IS NULL AND message_id IN (" + placeholders + ")",
                args.toArray());
        if (count != ids.size()) {
            throw new OptimisticLockingFailureException("Agent 引导指令已应用或不存在: " + state.runId());
        }
    }

    private final RowMapper<ApprovalView> APPROVAL_MAPPER = (rs, rowNum) -> new ApprovalView(
            UUID.fromString(rs.getString("approval_id")),
            UUID.fromString(rs.getString("run_id")),
            conversation(rs),
            rs.getString("tool_name"),
            lower(rs.getString("status")),
            readObject(rs.getString("input_json")),
            readObject(rs.getString("approved_input_json")),
            readObject(rs.getString("preview_json")),
            rs.getString("decision_reason"),
            readObject(rs.getString("result_json")),
            rs.getString("error_message"),
            toInstant(rs.getTimestamp("expires_at")),
            toInstant(rs.getTimestamp("decided_at")),
            toInstant(rs.getTimestamp("created_at")));

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static AgentRunState.TriggerSource source(ResultSet rs) throws SQLException {
        String value = rs.getString("trigger_source");
        if (value == null) throw new IllegalStateException("缺少运行来源");
        return AgentRunState.TriggerSource.valueOf(value);
    }

    private final RowMapper<AgentRunState> STATE_MAPPER = (rs, rowNum) -> AgentRunState.restoreBuilder(
            UUID.fromString(rs.getString("run_id")), rs.getLong("user_id"),
            rs.getString("message"), AgentRunState.Status.valueOf(rs.getString("status")),
            rs.getInt("decision_count"), rs.getLong("version"),
            readCheckpoint(rs.getString("checkpoint_json")),
            AgentRunState.Mode.valueOf(rs.getString("execution_mode")))
            .answer(rs.getString("answer"))
            .triggerSource(source(rs))
            .conversation(conversation(rs), rs.getBoolean("new_topic")).build();

    private AgentCheckpoint readCheckpoint(String json) {
        try {
            return mapper.readValue(json, AgentCheckpoint.class);
        } catch (IOException e) {
            throw new IllegalStateException("Agent 运行检查点格式无效", e);
        }
    }

    private ObjectNode readObject(String json) {
        if (json == null) return null;
        try {
            JsonNode value = mapper.readTree(json);
            if (!(value instanceof ObjectNode object)) throw new IllegalStateException("Agent 任务 JSON 格式无效");
            return object;
        } catch (IOException e) {
            throw new IllegalStateException("Agent 任务 JSON 格式无效", e);
        }
    }

    private String serialize(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Agent 数据无法序列化", e);
        }
    }

    private static void requireOne(int updated, UUID runId, String message) {
        if (updated != 1) throw new OptimisticLockingFailureException(message + ": " + runId);
    }

    private static boolean isTerminal(String status) {
        return AgentRunState.Status.COMPLETED.name().equals(status)
                || AgentRunState.Status.STEP_LIMIT.name().equals(status)
                || AgentRunState.Status.FAILED.name().equals(status);
    }

    private static boolean isTaskTerminal(String status) {
        return "SUCCEEDED".equals(status) || "FAILED".equals(status);
    }

    private static String lower(String status) {
        return status == null ? null : status.toLowerCase(Locale.ROOT);
    }

    private record RunLock(String mode, String status, AgentCheckpoint checkpoint) { }
}

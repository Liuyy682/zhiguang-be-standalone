package com.tongji.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.stereotype.Repository;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** MySQL 存储的 Agent 运行状态仓库。 */
@Repository
public class JdbcAgentRunRepository implements AgentRunRepository {

    private static final String INSERT = """
            INSERT INTO agent_run
                (user_id, run_id, status, message, checkpoint_json, decision_count, answer, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;

    public JdbcAgentRunRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        DataSource dataSource = jdbc.getDataSource();
        if (dataSource == null) {
            throw new IllegalArgumentException("AgentRunRepository 需要配置数据源");
        }
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void create(AgentRunState state) {
        transaction.executeWithoutResult(tx -> jdbc.update(INSERT,
                state.userId(), state.runId().toString(), state.status().name(), state.message(),
                serialize(state.checkpoint()), state.decisionCount(), state.answer(), state.version()));
    }

    @Override
    public void saveCheckpoint(AgentRunState state) {
        if (state.status() != AgentRunState.Status.RUNNING) {
            throw new IllegalArgumentException("只能保存进行中的 Agent 检查点");
        }
        update(state);
    }

    @Override
    public void complete(AgentRunState state) {
        if (state.status() == AgentRunState.Status.RUNNING) {
            throw new IllegalArgumentException("只能提交已结束的 Agent 运行");
        }
        update(state);
    }

    private void update(AgentRunState state) {
        transaction.executeWithoutResult(tx -> {
            int updated = jdbc.update("""
                        UPDATE agent_run
                        SET status = ?, checkpoint_json = ?, decision_count = ?,
                            answer = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP(3)
                        WHERE user_id = ? AND run_id = ? AND version = ? AND status = 'RUNNING'
                        """,
                state.status().name(), serialize(state.checkpoint()),
                state.decisionCount(), state.answer(), state.userId(), state.runId().toString(), state.version());
            if (updated != 1) {
                throw new OptimisticLockingFailureException("Agent 运行版本冲突或状态已结束: " + state.runId());
            }
        });
        state.incrementVersion();
    }

    @Override
    public Optional<AgentRunState> load(long userId, UUID runId) {
        return jdbc.query("""
                        SELECT user_id, run_id, status, message, checkpoint_json, decision_count, answer, version
                        FROM agent_run WHERE user_id = ? AND run_id = ?
                        """,
                this::mapState, userId, runId.toString()).stream().findFirst();
    }

    private AgentRunState mapState(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String snapshot = rs.getString("checkpoint_json");
        final AgentCheckpoint checkpoint;
        try {
            checkpoint = mapper.readValue(snapshot, AgentCheckpoint.class);
        } catch (IOException e) {
            throw new IllegalStateException("Agent 运行检查点格式无效", e);
        }
        try {
            return AgentRunState.restore(
                    UUID.fromString(rs.getString("run_id")),
                    rs.getLong("user_id"),
                    rs.getString("message"),
                    AgentRunState.Status.valueOf(rs.getString("status")),
                    rs.getInt("decision_count"),
                    rs.getString("answer"),
                    rs.getLong("version"),
                    checkpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Agent 运行记录格式无效", e);
        }
    }

    private String serialize(AgentCheckpoint checkpoint) {
        try {
            return mapper.writeValueAsString(checkpoint);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Agent 运行检查点无法序列化", e);
        }
    }
}

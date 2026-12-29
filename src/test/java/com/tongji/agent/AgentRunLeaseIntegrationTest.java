package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 需预先在目标 MySQL 中创建 db/schema.sql 定义的 Agent 表。 */
class AgentRunLeaseIntegrationTest {

    private static final long USER_ID = 872004L;
    private static final String URL = System.getenv("AGENT_TEST_MYSQL_URL");
    private static final String OWNER_ONE = "run-lease-worker-1";
    private static final String OWNER_TWO = "run-lease-worker-2";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<UUID> runIds = new ArrayList<>();
    private JdbcTemplate jdbc;
    private JdbcAgentRunRepository repository;

    @BeforeEach
    void connectWhenConfigured() {
        assumeTrue(URL != null && !URL.isBlank(), "AGENT_TEST_MYSQL_URL 未配置，跳过 MySQL 集成测试");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        repository = JdbcAgentRunRepository.builder(jdbc, mapper, new AgentTaskProperties(60, 20, 3, 10,
                60, 20, 3, 300, 90, 5)).build();
    }

    @AfterEach
    void cleanup() {
        if (jdbc == null) return;
        for (UUID runId : runIds) {
            jdbc.update("DELETE FROM agent_guidance WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
            jdbc.update("DELETE FROM agent_task WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
            jdbc.update("DELETE FROM agent_run WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
        }
    }

    @Test
    void concurrentInitialAndExpiredClaimsFenceOldWriter() throws Exception {
        UUID runId = createRun("竞争领取");
        var owner = raceToClaim(candidate(runId));
        var stale = owner.lease();
        assertThat(repository.renewRun(stale)).isTrue();
        assertThat(repository.load(USER_ID, runId).orElseThrow().version()).isEqualTo(owner.state().version());
        assertThat(repository.runnableRuns(10)).extracting(AgentRunRepository.RunCandidate::runId)
                .doesNotContain(runId);
        assertThatThrownBy(() -> repository.saveCheckpoint(repository.load(USER_ID, runId).orElseThrow()))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);

        expireRun(runId);
        assertThatThrownBy(() -> repository.saveCheckpoint(owner.state()))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        assertThat(repository.renewRun(stale)).isFalse();
        var replacement = raceToClaim(candidate(runId));
        assertThat(replacement.lease().fence()).isEqualTo(stale.fence() + 1);
        assertThat(replacement.resumeMode()).isEqualTo(AgentRunRepository.ResumeMode.RUN);
        assertThat(repository.renewRun(stale)).isFalse();
        assertThatThrownBy(() -> repository.failRun(owner.state(), "旧执行者失败"))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        owner.state().complete("旧结果");
        assertThatThrownBy(() -> repository.complete(owner.state()))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        replacement.state().complete("新结果");
        repository.complete(replacement.state());
        assertThat(repository.load(USER_ID, runId).orElseThrow().answer()).isEqualTo("新结果");
    }

    private AgentRunRepository.ClaimedRun raceToClaim(AgentRunRepository.RunCandidate candidate) throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(); return repository.claimRun(candidate, OWNER_ONE); });
            var second = pool.submit(() -> { gate.await(); return repository.claimRun(candidate, OWNER_TWO); });
            gate.countDown();
            var winners = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))
                    .stream().flatMap(Optional::stream).toList();
            assertThat(winners).hasSize(1);
            return winners.getFirst();
        }
    }

    @Test
    void expiredSuspensionCannotCreateTaskOrConsumeGuidance() {
        UUID runId = createRun("挂起失效");
        var state = repository.claimRun(candidate(runId), OWNER_ONE).orElseThrow().state();
        UUID messageId = UUID.randomUUID();
        repository.submitGuidance(USER_ID, runId, messageId, "补充");
        state.setAppliedGuidanceIds(List.of(messageId));
        UUID taskId = UUID.randomUUID();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report",
                mapper.createObjectNode().put("postId", "17")), taskId);
        expireRun(runId);
        assertThatThrownBy(() -> repository.suspendWithTask(state))
                .isInstanceOf(AgentRunRepository.LeaseLostException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task WHERE task_id = ?", Integer.class,
                taskId.toString())).isZero();
        assertThat(repository.pendingGuidance(USER_ID, runId)).extracting(AgentRunRegistry.Guidance::messageId)
                .containsExactly(messageId);
    }

    @Test
    void exhaustedRecoveriesFailRunAndKeepLastCheckpoint() {
        UUID runId = createRun("耗尽恢复次数");
        var initial = repository.claimRun(candidate(runId), OWNER_ONE).orElseThrow();
        expireRun(runId);
        var state = repository.claimRun(candidate(runId), OWNER_TWO).orElseThrow().state();
        state.addHistoryEntry(new AgentModel.ToolExchange(
                new AgentModel.ToolCall("read_post", mapper.createObjectNode().put("postId", "17")),
                ToolRegistry.Observation.builder(mapper.createObjectNode().put("title", "已读")).build()));
        state.incrementDecisionCount();
        repository.saveCheckpoint(state);

        for (int recovery = 1; recovery <= 3; recovery++) {
            expireRun(runId);
            var reclaimed = repository.claimRun(candidate(runId), "recovery-" + recovery).orElseThrow();
            assertThat(reclaimed.lease().fence()).isEqualTo(initial.lease().fence() + 1 + recovery);
        }
        expireRun(runId);
        assertThat(repository.failExhaustedRuns(10)).isEqualTo(1);
        var failed = repository.load(USER_ID, runId).orElseThrow();
        assertThat(failed.status()).isEqualTo(AgentRunState.Status.FAILED);
        assertThat(failed.decisionCount()).isOne();
        assertThat(failed.history()).hasSize(1);
    }

    private UUID createRun(String message) {
        UUID runId = UUID.randomUUID();
        runIds.add(runId);
        repository.create(AgentRunState.queuedBuilder(message, USER_ID, runId).build());
        return runId;
    }

    private AgentRunRepository.RunCandidate candidate(UUID runId) {
        return repository.runnableRuns(20).stream().filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
    }

    private void expireRun(UUID runId) {
        jdbc.update("UPDATE agent_run SET lease_until = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) "
                + "WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
    }
}

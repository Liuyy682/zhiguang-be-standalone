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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 需预先在目标 MySQL 中创建 db/schema.sql 定义的 Agent 表。 */
class AgentTaskLeaseIntegrationTest {

    private static final long USER_ID = 872003L;
    private static final String URL = System.getenv("AGENT_TEST_MYSQL_URL");
    private static final String OWNER_ONE = "lease-test-worker-1";
    private static final String OWNER_TWO = "lease-test-worker-2";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<UUID> runIds = new ArrayList<>();
    private JdbcTemplate jdbc;
    private JdbcAgentRunRepository repository;

    @BeforeEach
    void connectWhenConfigured() {
        assumeTrue(URL != null && !URL.isBlank(), "AGENT_TEST_MYSQL_URL 未配置，跳过 MySQL 集成测试");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        repository = JdbcAgentRunRepository.builder(jdbc, mapper,
                new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, 90, 5)).build();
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
    void expiredLeaseRejectsEveryOldWorkerWriteAndRenewalKeepsFenceAndAttempts() {
        UUID taskId = createTask();
        var first = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(first.attempts()).isEqualTo(1);
        assertThat(first.fence()).isEqualTo(1);
        assertThat(repository.claimTask(taskId, OWNER_TWO)).isEmpty();

        expireLease(taskId);
        assertStaleWritesRejected(first);
        assertThat(repository.claimableTasks(10)).contains(taskId);
        var second = repository.claimTask(taskId, OWNER_TWO).orElseThrow();
        assertThat(second.leaseOwner()).isEqualTo(OWNER_TWO);
        assertThat(second.fence()).isEqualTo(2);
        assertThat(second.attempts()).isEqualTo(2);
        assertStaleWritesRejected(first);

        assertThat(repository.renewTask(second)).isTrue();
        var renewed = jdbc.queryForMap("SELECT fence, attempts FROM agent_task WHERE task_id = ?", taskId.toString());
        assertThat(((Number) renewed.get("fence")).longValue()).isEqualTo(second.fence());
        assertThat(((Number) renewed.get("attempts")).intValue()).isEqualTo(second.attempts());
        assertThat(repository.completeTask(second, mapper.createObjectNode().put("report", "fresh"))).isTrue();
        assertThat(repository.claimableTasks(10)).doesNotContain(taskId);
        assertThat(repository.claimTask(taskId, OWNER_ONE)).isEmpty();
    }

    private void assertStaleWritesRejected(AgentRunRepository.Task stale) {
        assertThat(repository.completeTask(stale, mapper.createObjectNode().put("report", "stale"))).isFalse();
        assertThat(repository.retryTask(stale, "stale retry")).isFalse();
        assertThat(repository.failTask(stale, "stale failure")).isFalse();
        assertThat(repository.renewTask(stale)).isFalse();
    }

    @Test
    void retriesRespectDatabaseDelayAndExhaustAfterThirdAttempt() {
        UUID taskId = createTask();
        var first = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(repository.retryTask(first, "temporary 1")).isTrue();
        var recovery = new AgentResumeScheduler(repository, new ToolRegistry(List.of(), mapper));
        recovery.pollFinishedTasks();
        assertThat(repository.load(USER_ID, first.runId()).orElseThrow().status())
                .isEqualTo(AgentRunState.Status.WAITING_TASK);
        assertThat(repository.claimableTasks(10)).doesNotContain(taskId);
        assertThat(repository.claimTask(taskId, OWNER_ONE)).isEmpty();
        makeAvailable(taskId);

        var second = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(second.attempts()).isEqualTo(2);
        // 同一 Worker 重新领取时，只有 fence 能区分两次执行。
        assertStaleWritesRejected(first);
        assertThat(repository.retryTask(second, "temporary 2")).isTrue();
        assertThat(repository.claimableTasks(10)).doesNotContain(taskId);
        makeAvailable(taskId);

        var third = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(third.attempts()).isEqualTo(3);
        assertThat(repository.retryTask(third, "temporary 3")).isTrue();
        // 同批存在格式错误的历史结果，也必须传播重试耗尽的失败。
        var malformed = repository.claimTask(createTask(), OWNER_TWO).orElseThrow();
        jdbc.update("UPDATE agent_task SET status = 'SUCCEEDED', result_json = JSON_ARRAY() WHERE task_id = ?",
                malformed.taskId().toString());
        recovery.pollFinishedTasks();
        assertThat(repository.getSnapshot(USER_ID, malformed.runId()).orElseThrow().status()).isEqualTo("failed");
        var failed = repository.getSnapshot(USER_ID, third.runId()).orElseThrow();
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.errorMessage()).isEqualTo("反馈报告生成失败");
        assertThat(taskStatus(taskId)).isEqualTo("FAILED");
        assertThat(repository.claimableTasks(10)).doesNotContain(taskId);
    }

    @Test
    void expiredLastAttemptIsNotClaimableForAnotherWorker() {
        UUID taskId = createTask();
        var first = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(first.attempts()).isEqualTo(1);
        assertThat(repository.retryTask(first, "temporary 1")).isTrue();
        makeAvailable(taskId);
        var second = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(repository.retryTask(second, "temporary 2")).isTrue();
        makeAvailable(taskId);
        var last = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(last.attempts()).isEqualTo(3);

        expireLease(taskId);
        assertThat(repository.claimableTasks(10)).contains(taskId);
        assertThat(repository.claimTask(taskId, OWNER_TWO)).isEmpty();
        assertThat(taskStatus(taskId)).isEqualTo("FAILED");
    }

    @Test
    void deadlineCapsClaimAndRenewalAndSurvivesRetryAndTakeover() {
        UUID taskId = createTask();
        jdbc.update("UPDATE agent_task SET deadline_at = DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 20 SECOND) "
                + "WHERE task_id = ?", taskId.toString());
        var originalDeadline = deadline(taskId);

        var first = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertLeaseDoesNotExceedDeadline(taskId);
        assertThat(repository.renewTask(first)).isTrue();
        assertLeaseDoesNotExceedDeadline(taskId);
        assertThat(repository.retryTask(first, "temporary")).isTrue();
        assertThat(deadline(taskId)).isEqualTo(originalDeadline);

        makeAvailable(taskId);
        var retry = repository.claimTask(taskId, OWNER_TWO).orElseThrow();
        assertThat(retry.attempts()).isEqualTo(2);
        assertThat(deadline(taskId)).isEqualTo(originalDeadline);
        assertLeaseDoesNotExceedDeadline(taskId);

        expireLease(taskId);
        var takeover = repository.claimTask(taskId, OWNER_ONE).orElseThrow();
        assertThat(takeover.attempts()).isEqualTo(3);
        assertThat(deadline(taskId)).isEqualTo(originalDeadline);
        assertLeaseDoesNotExceedDeadline(taskId);
    }

    @Test
    void expiredPendingAndRunningTasksAreFailedAndBackfilledWithTimeoutMessage() {
        UUID pendingTaskId = createTask();
        UUID runningTaskId = createTask();
        assertThat(jdbc.queryForObject("SELECT deadline_at = DATE_ADD(created_at, INTERVAL 300 SECOND) "
                + "FROM agent_task WHERE task_id = ?", Boolean.class, pendingTaskId.toString())).isTrue();
        var running = repository.claimTask(runningTaskId, OWNER_ONE).orElseThrow();
        expireDeadline(pendingTaskId);
        expireDeadline(runningTaskId);

        assertThat(repository.claimableTasks(10)).doesNotContain(pendingTaskId, runningTaskId);
        assertThat(repository.claimTask(pendingTaskId, OWNER_ONE)).isEmpty();
        assertStaleWritesRejected(running);
        assertThat(repository.claimTask(runningTaskId, OWNER_TWO)).isEmpty();
        assertThat(repository.failExpiredTasks(32)).isEqualTo(2);
        assertThat(taskStatus(pendingTaskId)).isEqualTo("FAILED");
        assertThat(taskStatus(runningTaskId)).isEqualTo("FAILED");
        assertThat(taskError(pendingTaskId)).isEqualTo("反馈报告生成超时");
        assertThat(taskError(runningTaskId)).isEqualTo("反馈报告生成超时");
        assertThat(repository.finishedTasks(10))
                .filteredOn(AgentRunRepository.FinishedTask::timedOut)
                .extracting(AgentRunRepository.FinishedTask::taskId)
                .containsExactlyInAnyOrder(pendingTaskId, runningTaskId);

        var resume = new AgentResumeScheduler(repository, new ToolRegistry(List.of(), mapper));
        resume.pollFinishedTasks();
        assertThat(repository.getSnapshot(USER_ID, runIdForTask(pendingTaskId)).orElseThrow().errorMessage())
                .isEqualTo("反馈报告生成超时");
        assertThat(repository.getSnapshot(USER_ID, runIdForTask(runningTaskId)).orElseThrow().errorMessage())
                .isEqualTo("反馈报告生成超时");
    }

    private UUID createTask() {
        UUID runId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        runIds.add(runId);
        repository.create(AgentRunState.queuedBuilder("lease integration", USER_ID, runId).build());
        var candidate = repository.runnableRuns(10).stream()
                .filter(run -> run.runId().equals(runId)).findFirst().orElseThrow();
        var state = repository.claimRun(candidate, OWNER_ONE).orElseThrow().state();
        state.suspend(new AgentModel.ToolCall("generate_feedback_report", mapper.createObjectNode().put("postId", "17")), taskId);
        repository.suspendWithTask(state);
        return taskId;
    }

    private void expireLease(UUID taskId) {
        jdbc.update("UPDATE agent_task SET lease_until = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE task_id = ?",
                taskId.toString());
    }

    private void makeAvailable(UUID taskId) {
        jdbc.update("UPDATE agent_task SET available_at = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE task_id = ?",
                taskId.toString());
    }

    private void expireDeadline(UUID taskId) {
        jdbc.update("UPDATE agent_task SET deadline_at = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) "
                + "WHERE task_id = ?", taskId.toString());
    }

    private java.sql.Timestamp deadline(UUID taskId) {
        return jdbc.queryForObject("SELECT deadline_at FROM agent_task WHERE task_id = ?",
                java.sql.Timestamp.class, taskId.toString());
    }

    private void assertLeaseDoesNotExceedDeadline(UUID taskId) {
        assertThat(jdbc.queryForObject("SELECT lease_until <= deadline_at FROM agent_task WHERE task_id = ?",
                Boolean.class, taskId.toString())).isTrue();
    }

    private String taskError(UUID taskId) {
        return jdbc.queryForObject("SELECT error_message FROM agent_task WHERE task_id = ?",
                String.class, taskId.toString());
    }

    private UUID runIdForTask(UUID taskId) {
        return UUID.fromString(jdbc.queryForObject("SELECT run_id FROM agent_task WHERE task_id = ?",
                String.class, taskId.toString()));
    }

    private String taskStatus(UUID taskId) {
        return jdbc.queryForObject("SELECT status FROM agent_task WHERE task_id = ?", String.class, taskId.toString());
    }
}

package com.tongji.agent;

import com.tongji.agent.approval.AgentApprovalService;
import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunRepository.ApprovalDecision;
import com.tongji.agent.AgentRunRepository.ApprovalResolutionOutcome;
import com.tongji.agent.tool.CreatePostDraftTool;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.knowpost.service.KnowPostService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 需预先在目标 MySQL 中创建 db/schema.sql 定义的 Agent 表（含 agent_approval）。 */
class AgentApprovalIntegrationTest {
    private static final long USER_ID = 873003L;
    private static final String URL = System.getenv("AGENT_TEST_MYSQL_URL");
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<UUID> runIds = new ArrayList<>();
    private final List<UUID> conversationIds = new ArrayList<>();
    private JdbcTemplate jdbc;
    private JdbcAgentRunRepository repository;
    private KnowPostService knowPostService;
    private ToolRegistry tools;
    private AgentApprovalService approvalService;

    @BeforeEach
    void connectWhenConfigured() {
        assumeTrue(URL != null && !URL.isBlank(), "AGENT_TEST_MYSQL_URL 未配置，跳过 MySQL 集成测试");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        var taskProperties = new AgentTaskProperties(3, 1, 3, 10, 3, 1, 3, 300, 90, 5);
        repository = JdbcAgentRunRepository.builder(jdbc, mapper, taskProperties).build();
        knowPostService = mock(KnowPostService.class);
        tools = new ToolRegistry(List.of(new CreatePostDraftTool(knowPostService)), mapper);
        approvalService = new AgentApprovalService(repository, tools);
    }

    @AfterEach
    void cleanup() {
        if (jdbc == null) return;
        for (UUID runId : runIds) {
            jdbc.update("DELETE FROM agent_guidance WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
            jdbc.update("DELETE FROM agent_approval WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
            jdbc.update("DELETE FROM agent_run WHERE user_id = ? AND run_id = ?", USER_ID, runId.toString());
        }
        for (UUID convId : conversationIds) {
            jdbc.update("DELETE FROM agent_conversation WHERE user_id = ? AND conversation_id = ?", USER_ID, convId.toString());
        }
    }

    private AgentRunState suspendDraftApproval(UUID runId, UUID approvalId) {
        runIds.add(runId);
        AgentRunState queued = AgentRunState.queuedBuilder("创建草稿", USER_ID, runId).build();
        repository.create(queued);
        var claimed = repository.claimRun(
                new AgentRunRepository.RunCandidate(USER_ID, runId, AgentRunState.Status.QUEUED, queued.version()),
                "worker-test").orElseThrow();
        AgentRunState state = claimed.state();
        ObjectNode args = mapper.createObjectNode().put("title", "集成测试草稿").put("visible", "private");
        ObjectNode preview = mapper.createObjectNode().put("action", "create_post_draft");
        state.suspendForApproval(new AgentModel.ToolCall("call-1", "create_post_draft", args), approvalId, preview);
        repository.suspendWithApproval(state);
        return state;
    }

    @Test
    void concurrentApproveExecutesOnlyOnceAndTransitionsToResumePending() throws Exception {
        UUID runId = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        suspendDraftApproval(runId, approvalId);

        when(knowPostService.createDraft(USER_ID)).thenReturn(5001L);

        // 等待审批期间允许提交 guidance
        assertThat(repository.submitGuidance(USER_ID, runId, UUID.randomUUID(), "顺便加标签"))
                .isEqualTo(AgentRunRegistry.Submission.ACCEPTED);

        // Snapshot 返回 pending approval
        var snapshot = repository.getSnapshot(USER_ID, runId).orElseThrow();
        assertThat(snapshot.status()).isEqualTo("waiting_approval");
        assertThat(snapshot.approval()).isNotNull();
        assertThat(snapshot.approval().approvalId()).isEqualTo(approvalId);
        assertThat(snapshot.approval().status()).isEqualTo("pending");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger resolved = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                var r = approvalService.decide(USER_ID, runId, approvalId, ApprovalDecision.APPROVE, "同意", null);
                if (r.outcome() == ApprovalResolutionOutcome.RESOLVED) resolved.incrementAndGet();
                else if (r.outcome() == ApprovalResolutionOutcome.ALREADY_DECIDED) conflict.incrementAndGet();
                return null;
            });
            var f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                var r = approvalService.decide(USER_ID, runId, approvalId, ApprovalDecision.APPROVE, "同意", null);
                if (r.outcome() == ApprovalResolutionOutcome.RESOLVED) resolved.incrementAndGet();
                else if (r.outcome() == ApprovalResolutionOutcome.ALREADY_DECIDED) conflict.incrementAndGet();
                return null;
            });
            ready.await();
            go.countDown();
            f1.get();
            f2.get();
        }
        assertThat(resolved.get()).isEqualTo(1);
        assertThat(conflict.get()).isEqualTo(1);
        verify(knowPostService, times(1)).createDraft(USER_ID);
        verify(knowPostService, times(1)).updateMetadata(eq(USER_ID), eq(5001L), any(), any(), any(), any(), any(), any(), any());

        AgentRunState reloaded = repository.load(USER_ID, runId).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(AgentRunState.Status.RESUME_PENDING);
        assertThat(reloaded.pendingApproval()).isNull();
    }

    @Test
    void expiredApprovalIsSweptAndResumesRun() {
        UUID runId = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        suspendDraftApproval(runId, approvalId);
        jdbc.update("UPDATE agent_approval SET expires_at = DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 5 SECOND) WHERE approval_id = ?",
                approvalId.toString());

        int count = repository.expireApprovals(10, tools::expiredApprovalObservation);
        assertThat(count).isGreaterThanOrEqualTo(1);

        var approval = repository.getApproval(USER_ID, runId, approvalId).orElseThrow();
        assertThat(approval.status()).isEqualTo("expired");
        AgentRunState reloaded = repository.load(USER_ID, runId).orElseThrow();
        assertThat(reloaded.status()).isEqualTo(AgentRunState.Status.RESUME_PENDING);
    }
}

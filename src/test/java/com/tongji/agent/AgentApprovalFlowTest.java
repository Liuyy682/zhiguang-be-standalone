package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.security.ResourceReferenceExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.context.AgentContextBuilder;
import com.tongji.agent.context.ContextBudgetManager;
import com.tongji.agent.context.ContextBudgetProperties;
import com.tongji.agent.context.ContextProjector;
import com.tongji.agent.skill.SkillDefinition;
import com.tongji.agent.skill.SkillPolicy;
import com.tongji.agent.skill.SkillRegistry;
import com.tongji.agent.tool.CreatePostDraftTool;
import com.tongji.agent.tool.ReadResultTool;
import com.tongji.agent.tool.ReadSkillTool;
import com.tongji.agent.tool.ToolInvocationContext;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.tool.UpdatePostMetadataTool;
import com.tongji.agent.trace.AgentTraceEvent;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.service.KnowPostService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.tongji.agent.DecisionFixtures.outcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentApprovalFlowTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final KnowPostMapper knowPostMapper = mock(KnowPostMapper.class);
    private final KnowPostService knowPostService = mock(KnowPostService.class);
    private final CreatePostDraftTool createDraftTool = new CreatePostDraftTool(knowPostService);
    private final UpdatePostMetadataTool updateMetadataTool = new UpdatePostMetadataTool(knowPostMapper, knowPostService);
    private final SkillRegistry skills = SkillRegistry.of(
            List.of(new SkillDefinition("content-creation", "创作与修改知文",
                    List.of("create_post_draft", "update_post_metadata"), "写入操作需用户确认")),
            Set.of("read_skill", "read_result"));
    private final ToolRegistry tools = new ToolRegistry(
            List.of(new ReadSkillTool(skills), new ReadResultTool(), createDraftTool, updateMetadataTool), mapper);

    @Test
    void syncModeHidesAndBlocksApprovalTools() {
        AgentRunState syncState = AgentRunState.syncBuilder("帮我建草稿", 10L).build();
        var budget = AgentRunState.ExecutionBudget.remaining(syncState, true);
        var policy = SkillPolicy.resolve(skills, tools.definitions(), syncState, true, budget);
        assertThat(policy.catalog()).isNull();
        assertThat(policy.tools()).extracting(t -> t.name()).containsExactly("read_result");

        // 即使绕过 SkillPolicy 直接调用 ToolRegistry，同步模式也会拒绝执行
        ObjectNode args = mapper.createObjectNode().put("title", "同步草稿");
        var result = tools.invoke("create_post_draft", args, ToolInvocationContext.builder(10L, true).mode(AgentRunState.Mode.SYNC).build());
        assertThat(result).isPresent();
        assertThat(result.get()).isInstanceOf(com.tongji.agent.tool.ToolResult.Completed.class);
        var completed = (com.tongji.agent.tool.ToolResult.Completed) result.get();
        assertThat(completed.observation().authorizationRejected()).isTrue();
        assertThat(completed.observation().data().path("status").asText()).isEqualTo("unavailable");
        verify(knowPostService, never()).createDraft(any(Long.class));
    }

    @Test
    void asyncLoopSuspendsForApprovalAndEmitsTrace() {
        AgentModel model = mock(AgentModel.class);
        AgentRunRepository repository = mock(AgentRunRepository.class);
        List<AgentTraceEvent> events = new ArrayList<>();
        AgentContextBuilder builder = AgentContextBuilder.builder(tools)
                .budgetManager(new ContextBudgetManager(ContextBudgetProperties.defaults(), new ContextProjector(mapper))).skills(skills).build();
        AgentLoop loop = new AgentLoop(model, tools, events::add, repository, builder);

        UUID runId = UUID.randomUUID();
        AgentRunState running = AgentRunState.restoreBuilder(runId, 10L, "帮我新建一篇咖啡草稿", AgentRunState.Status.RUNNING, 0, 1,
                AgentCheckpoint.builder(UUID.randomUUID(), List.of()).build(),
                AgentRunState.Mode.ASYNC).build();
        running.attachLease(new AgentRunRepository.RunLease(10L, runId, "worker-1", 1L));

        ObjectNode callArgs = mapper.createObjectNode().put("title", "手冲咖啡入门").put("description", "新手必看");
        when(model.decide(any())).thenReturn(
                outcome(new AgentModel.ToolCall("call-1", "read_skill",
                        mapper.createObjectNode().put("skill", "content-creation"))),
                outcome(new AgentModel.ToolCall("call-2", "create_post_draft", callArgs)));

        var result = loop.run(running);
        assertThat(result.status()).isEqualTo("waiting_approval");
        assertThat(running.status()).isEqualTo(AgentRunState.Status.WAITING_APPROVAL);
        assertThat(running.pendingApproval()).isNotNull();
        assertThat(running.pendingApproval().call().name()).isEqualTo("create_post_draft");
        assertThat(running.pendingApproval().preview().at("/after/title").asText()).isEqualTo("手冲咖啡入门");
        verify(repository).suspendWithApproval(running);
        verify(knowPostService, never()).createDraft(any(Long.class));
        assertThat(events).extracting(AgentTraceEvent::type)
                .contains(AgentTraceEvent.Type.TOOL_APPROVAL_REQUIRED, AgentTraceEvent.Type.RUN_WAITING_APPROVAL);

        // 检查点序列化/反序列化对称性
        AgentRunState restored = AgentRunState.restoreBuilder(runId, 10L, "帮我新建一篇咖啡草稿", running.status(),
                running.decisionCount(), 2, running.checkpoint(), AgentRunState.Mode.ASYNC).build();
        assertThat(restored.pendingApproval().approvalId()).isEqualTo(running.pendingApproval().approvalId());
    }

    @Test
    void approveWithModifiedArgumentsPreservesOriginalToolCallAndTracksResource() {
        ObjectNode originalArgs = mapper.createObjectNode().put("postId", "77").put("title", "原标题");
        ObjectNode modifiedArgs = mapper.createObjectNode().put("postId", "77").put("title", "用户修改后标题");
        ObjectNode otherPostArgs = mapper.createObjectNode().put("postId", "88").put("title", "越权篡改");

        KnowPost mine = KnowPost.builder().id(77L).creatorId(10L).status("draft").title("旧标题").build();
        when(knowPostMapper.findById(77L)).thenReturn(mine);

        var ctx = ToolInvocationContext.builder(10L, true).mode(AgentRunState.Mode.ASYNC).build();
        // 不允许通过修改参数切换目标帖子
        assertThatThrownBy(() -> tools.executeApproved("update_post_metadata", originalArgs, otherPostArgs, ctx))
                .isInstanceOf(ToolRegistry.InvalidApprovalArgumentsException.class);

        var exec = tools.executeApproved("update_post_metadata", originalArgs, modifiedArgs, ctx);
        assertThat(exec.executed()).isTrue();
        assertThat(exec.observation().data().path("modifiedByUser").asBoolean()).isTrue();
        assertThat(exec.observation().data().path("title").asText()).isEqualTo("用户修改后标题");
        assertThat(exec.effectiveArguments().path("title").asText()).isEqualTo("用户修改后标题");
        verify(knowPostService).updateMetadata(10L, 77L, "用户修改后标题", null, null, null, null, null, null);

        // 资源引用提取正确识别修改的 postId
        var refs = ResourceReferenceExtractor.extract("update_post_metadata", exec.observation());
        assertThat(refs).containsExactly(new ReferencedResource(77L, AccessScope.READ_POST, null));

        // 应用到运行状态时保留原始 ToolCall（前缀缓存稳定）
        UUID runId = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        var originalCall = new AgentModel.ToolCall("call-2", "update_post_metadata", originalArgs);
        var state = AgentRunState.restoreBuilder(runId, 10L, "改标题", AgentRunState.Status.WAITING_APPROVAL, 2, 2,
                AgentCheckpoint.builder(UUID.randomUUID(), List.of())
                        .activatedSkills(List.of("content-creation"))
                        .businessToolCallCount(1)
                        .skillLoadCount(1)
                        .pendingApproval(new AgentCheckpoint.PendingApproval(approvalId, originalCall, mapper.createObjectNode())).build(),
                AgentRunState.Mode.ASYNC).build();
        state.applyApprovalOutcome(approvalId, exec.observation());
        assertThat(state.status()).isEqualTo(AgentRunState.Status.RESUME_PENDING);
        assertThat(state.pendingApproval()).isNull();
        var exchange = (AgentModel.ToolExchange) state.history().getLast();
        assertThat(exchange.toolCall().arguments().path("title").asText()).isEqualTo("原标题");
        assertThat(exchange.observation().data().path("title").asText()).isEqualTo("用户修改后标题");
    }

    @Test
    void toctouPermissionFailureReturnsUnavailableWithoutExecuting() {
        ObjectNode args = mapper.createObjectNode().put("postId", "77").put("title", "新标题");
        when(knowPostMapper.findById(77L)).thenReturn(
                KnowPost.builder().id(77L).creatorId(10L).status("deleted").build());
        var exec = tools.executeApproved("update_post_metadata", args, null,
                ToolInvocationContext.builder(10L, true).mode(AgentRunState.Mode.ASYNC).build());
        assertThat(exec.executed()).isFalse();
        assertThat(exec.observation().authorizationRejected()).isTrue();
        assertThat(exec.failureMessage()).isEqualTo("执行前权限复查未通过");
        verify(knowPostService, never()).updateMetadata(any(Long.class), any(Long.class), any(), any(), any(), any(), any(), any(), any());
    }
}

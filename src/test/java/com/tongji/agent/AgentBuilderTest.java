package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.tool.ToolInvocationContext;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.agent.trace.AgentTraceEvent;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.tongji.agent.AgentRunState.Mode.ASYNC;
import static com.tongji.agent.AgentRunState.Status.*;
import static com.tongji.agent.AgentRunState.TriggerSource.USER_CHAT;
import static org.assertj.core.api.Assertions.*;

class AgentBuilderTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID runId = UUID.randomUUID();
    private final UUID traceId = UUID.randomUUID();
    private final AgentModel.ToolCall call = new AgentModel.ToolCall("lookup", mapper.createObjectNode());

    @Test
    void queuedSourceAndConversationAreValidatedAtBuildTime() {
        var ticket = new ProactiveContext(UUID.randomUUID(), 5L, "进度");
        var chat = AgentRunState.queuedBuilder("任务", 1, runId);
        assertThat(chat.build().triggerSource()).isEqualTo(USER_CHAT);
        assertThatIllegalArgumentException().isThrownBy(() -> chat.proactiveContext(null).build())
                .withMessage("主动运行缺少工单");
        var first = AgentRunState.queuedBuilder("任务", 1, runId).conversation(runId, false).proactiveContext(ticket);
        var last = AgentRunState.queuedBuilder("任务", 1, runId).proactiveContext(ticket).conversation(null, true);
        assertThatIllegalArgumentException().isThrownBy(first::build).withMessage("主动运行不能关联会话");
        assertThatIllegalArgumentException().isThrownBy(last::build).withMessage("主动运行不能关联会话");
    }

    @Test
    void explicitNullsReachCanonicalConstructors() {
        var context = ToolInvocationContext.builder(1, true).build();
        assertThat(context.mode()).isEqualTo(AgentRunState.Mode.SYNC);
        assertThat(context.triggerSource()).isEqualTo(USER_CHAT);
        assertThat(context.deadline()).isSameAs(ReportDeadline.unlimited());
        assertThatIllegalArgumentException().isThrownBy(() -> ToolInvocationContext.builder(1, true).mode(null).build());
        assertThatIllegalArgumentException().isThrownBy(() -> ToolInvocationContext.builder(1, true).deadline(null).build());
        assertThatIllegalArgumentException().isThrownBy(() -> ToolInvocationContext.builder(1, true).triggerSource(null).build());
        var task = AgentRunRepository.Task.builder(UUID.randomUUID(), 1, runId, call.name(),
                call.arguments(), "worker", 1, 1, context.deadline());
        assertThat(task.build().triggerSource()).isEqualTo(USER_CHAT);
        assertThatIllegalArgumentException().isThrownBy(() -> task.triggerSource(null).build());
        var observation = ToolRegistry.Observation.builder(call.arguments());
        assertThat(observation.build().images()).isEmpty();
        assertThat(observation.images(null).build().images()).isNull();
        var event = AgentTraceEvent.builder(traceId, runId, 1, AgentTraceEvent.Type.RUN_STARTED);
        var beforeBuild = Instant.now();
        assertThat(event.build().timestamp()).isAfterOrEqualTo(beforeBuild);
        assertThat(event.timestamp(Instant.EPOCH).build().timestamp()).isEqualTo(Instant.EPOCH);
        assertThat(event.timestamp(null).build().timestamp()).isNull();
        assertThat(event.totalPayloadBytes(Long.MAX_VALUE).build().totalPayloadBytes()).isEqualTo(Long.MAX_VALUE);
    }

    private AgentRunState.RestoreBuilder restore(AgentRunState.Status status, AgentCheckpoint checkpoint) {
        return AgentRunState.restoreBuilder(runId, 1, "任务", status, 3, 7, checkpoint, ASYNC);
    }

    @Test
    void legacyCountsDependOnStatusAndLeaseMustBeReacquired() throws Exception {
        var legacy = mapper.readValue("""
                {"traceId":"%s","history":[]}
                """.formatted(traceId), AgentCheckpoint.class);
        var conversation = UUID.randomUUID();
        var state = restore(RUNNING, legacy).conversation(conversation, true).build();
        assertThat(state.businessToolCallCount()).isEqualTo(3);
        assertThat(state.skillLoadCount()).isZero();
        assertThat(state.allowedTools()).isNull();
        assertThat(state.traceId()).isEqualTo(traceId);
        assertThat(state.version()).isEqualTo(7);
        assertThat(state.conversationId()).isEqualTo(conversation);
        assertThat(state.newTopic()).isTrue();
        assertThatThrownBy(state::lease).isInstanceOf(AgentRunRepository.LeaseLostException.class);
        assertThatIllegalArgumentException().isThrownBy(() -> restore(RUNNING, legacy).triggerSource(null).build());
        var exchange = new AgentModel.ToolExchange(call, ToolRegistry.Observation.builder(call.arguments()).build());
        var checkpoint = AgentCheckpoint.builder(traceId, List.of(exchange)).allowedTools(List.of());
        var terminal = restore(COMPLETED, checkpoint.businessToolCallCount(null).build()).answer("完成").build();
        assertThat(terminal.businessToolCallCount()).isOne();
        assertThat(terminal.allowedTools()).isEmpty();
        assertThat(terminal.answer()).isEqualTo("完成");
        assertThat(restore(RUNNING, checkpoint.businessToolCallCount(0).build()).build().businessToolCallCount()).isZero();
        assertThatIllegalArgumentException().isThrownBy(() ->
                restore(RUNNING, checkpoint.businessToolCallCount(3).skillLoadCount(1).build()).build());
    }

    @Test
    void waitingStatusRequiresExactlyItsOwnPendingOperation() {
        var empty = AgentCheckpoint.builder(traceId, List.of()).build();
        var task = AgentCheckpoint.builder(traceId, List.of())
                .pendingToolCall(new AgentCheckpoint.PendingToolCall(runId, call)).build();
        var approval = AgentCheckpoint.builder(traceId, List.of())
                .pendingApproval(new AgentCheckpoint.PendingApproval(runId, call, call.arguments())).build();
        assertThat(restore(WAITING_TASK, task).build().pendingToolCall()).isEqualTo(task.pendingToolCall());
        assertThat(restore(WAITING_APPROVAL, approval).build().pendingApproval()).isEqualTo(approval.pendingApproval());
        assertThatIllegalArgumentException().isThrownBy(() -> restore(WAITING_TASK, empty).build());
        assertThatIllegalArgumentException().isThrownBy(() -> restore(WAITING_APPROVAL, empty).build());
        assertThatIllegalArgumentException().isThrownBy(() -> restore(RUNNING, task).build());
        assertThatIllegalArgumentException().isThrownBy(() -> restore(RUNNING, approval).build());
    }

    @Test
    void snapshotOmitsOnlyNullableConversationAndApproval() throws Exception {
        var snapshot = AgentRunRepository.Snapshot.builder(runId, "queued");
        assertThat(mapper.readTree(mapper.writeValueAsBytes(snapshot.build()))).isEqualTo(mapper.readTree("""
                {"runId":"%s","status":"queued","answer":null,"errorMessage":null,
                 "task":null,"unappliedGuidanceIds":[]}
                """.formatted(runId)));
        var approval = mapper.readValue("""
                {"approvalId":"%s","runId":"%s","status":"pending"}
                """.formatted(traceId, runId), AgentRunRepository.ApprovalView.class);
        var json = mapper.readTree(mapper.writeValueAsBytes(snapshot.conversationId(runId).approval(approval).build()));
        assertThat(json.path("conversationId").asText()).isEqualTo(runId.toString());
        assertThat(json.at("/approval/approvalId").asText()).isEqualTo(traceId.toString());
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.AgentRunState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolRegistryTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void rejectsDuplicateToolNamesWhenRegistryIsBuilt() {
        assertThatThrownBy(() -> new ToolRegistry(
                List.of(new CountingTool(false), new CountingTool(true)), objectMapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("counting");
    }

    @Test
    void rejectsUnknownAndMalformedCallsBeforeAuthorizationOrExecution() {
        var tool = new CountingTool(false);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        assertThatThrownBy(() -> registry.invoke("not_registered", objectMapper.createObjectNode(),
                ToolInvocationContext.builder(31L, true).build()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.invoke("counting", objectMapper.createObjectNode(),
                ToolInvocationContext.builder(31L, true).build()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(tool.authorizationCalls.get()).isZero();
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void returnsAuthorizationRejectionWithoutRunningHandler() {
        var tool = new CountingTool(true);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        ToolRegistry.Observation result = completed(registry.invoke("counting", arguments("sample"),
                ToolInvocationContext.builder(31L, true).build()).orElseThrow());
        ObjectNode observation = result.data();

        assertThat(observation.path("tool").asText()).isEqualTo("counting");
        assertThat(result.authorizationRejected()).isTrue();
        assertThat(observation.has("authorizationRejected")).isFalse();
        assertThat(observation.path("status").asText()).isEqualTo("denied");
        assertThat(observation.path("value").asText()).isEqualTo("sample");
        assertThat(tool.authorizationCalls.get()).isEqualTo(1);
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void validatesArgumentsButSkipsAuthorizationAndExecutionWhenBudgetIsClosed() {
        var tool = new CountingTool(false);
        var registry = new ToolRegistry(List.of(tool), objectMapper);
        var context = ToolInvocationContext.builder(31L, false).build();

        assertThatThrownBy(() -> registry.invoke("counting", objectMapper.createObjectNode(), context))
                .isInstanceOf(IllegalStateException.class);
        assertThat(registry.invoke("counting", arguments("sample"), context)).isEmpty();

        assertThat(tool.authorizationCalls.get()).isZero();
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void publishesDefinitionsAndDispatchesParsedArgumentsToTypedHandler() {
        var tool = new CountingTool(false);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        assertThat(registry.definitions()).containsExactly(tool.definition());

        ToolRegistry.Observation result = completed(registry.invoke("counting", arguments("typed value"),
                ToolInvocationContext.builder(31L, true).build()).orElseThrow());
        ObjectNode observation = result.data();

        assertThat(observation.path("tool").asText()).isEqualTo("counting");
        assertThat(result.authorizationRejected()).isFalse();
        assertThat(observation.path("status").asText()).isEqualTo("accepted");
        assertThat(observation.path("value").asText()).isEqualTo("typed value");
        assertThat(tool.lastArguments).isEqualTo(new Arguments("typed value"));
        assertThat(tool.executionCalls.get()).isEqualTo(1);
    }

    @Test
    void asyncBackgroundToolReturnsPendingOnlyAfterArgumentsAndAuthorization() {
        var tool = new CountingTool(false, true);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        ToolResult result = registry.invoke("counting", arguments("sample"),
                ToolInvocationContext.builder(31L, true).mode(AgentRunState.Mode.ASYNC).build()).orElseThrow();

        assertThat(result).isInstanceOf(ToolResult.Pending.class);
        assertThat(((ToolResult.Pending) result).operationId()).isNotNull();
        assertThat(tool.authorizationCalls.get()).isOne();
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void asyncBackgroundToolReturnsAuthorizationRejectionAsCompletedObservation() {
        var tool = new CountingTool(true, true);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        ToolResult result = registry.invoke("counting", arguments("sample"),
                ToolInvocationContext.builder(31L, true).mode(AgentRunState.Mode.ASYNC).build()).orElseThrow();

        assertThat(result).isInstanceOf(ToolResult.Completed.class);
        assertThat(completed(result).authorizationRejected()).isTrue();
        assertThat(tool.authorizationCalls.get()).isOne();
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void restoresValidatedBackgroundFeedbackResultAsTerminalCompletion() {
        GenerateFeedbackReportTool tool = feedbackTool();
        var report = new GenerateFeedbackReportTool.Observation("123", "ok", "报告");
        when(tool.terminalAnswer(report)).thenReturn("报告");
        var registry = new ToolRegistry(List.of(tool), objectMapper);
        ObjectNode raw = objectMapper.createObjectNode()
                .put("postId", "123").put("status", "ok").put("report", "报告");

        ToolRegistry.Observation restored = registry.restoreBackgroundResult(
                "generate_feedback_report", raw).observation();

        assertThat(restored.terminalAnswer()).isEqualTo("报告");
        assertThat(restored.data().path("tool").asText()).isEqualTo("generate_feedback_report");
        assertThat(restored.data().path("postId").asText()).isEqualTo("123");
        assertThat(restored.authorizationRejected()).isFalse();
    }

    @Test
    void rejectsInvalidBackgroundFeedbackResults() {
        var registry = new ToolRegistry(List.of(feedbackTool()), objectMapper);

        assertThatThrownBy(() -> registry.restoreBackgroundResult("unknown", objectMapper.createObjectNode()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.restoreBackgroundResult("generate_feedback_report",
                objectMapper.createObjectNode().put("postId", 123).put("status", "ok").put("report", "报告")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.restoreBackgroundResult("generate_feedback_report",
                objectMapper.createObjectNode().put("postId", "123").put("status", "unavailable").put("report", "")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void asyncFeedbackReusesPriorPostReportOnlyAfterAuthorization() {
        GenerateFeedbackReportTool tool = feedbackTool();
        var args = new GenerateFeedbackReportTool.Arguments(123, "new focus");
        var context = ToolInvocationContext.builder(31L, true).mode(AgentRunState.Mode.ASYNC).build();
        var request = objectMapper.createObjectNode().put("postId", "123").put("focus", "new focus");
        when(tool.parseArguments(request)).thenReturn(Optional.of(args));
        when(tool.authorizationRejection(args, context)).thenReturn(Optional.empty());
        var registry = new ToolRegistry(List.of(tool), objectMapper);
        var oldObservation = ToolRegistry.Observation.builder(objectMapper.createObjectNode()
                .put("tool", "generate_feedback_report").put("postId", "123")
                .put("status", "ok").put("report", "已有报告"))
                .terminalAnswer("已有报告")
                .authorizationRejected(false).build();
        var oldExchange = new AgentModel.ToolExchange(
                new AgentModel.ToolCall("generate_feedback_report", objectMapper.createObjectNode().put("postId", "123")), oldObservation);

        ToolResult.Completed result = (ToolResult.Completed) registry.invoke("generate_feedback_report",
                request, context, List.of(oldExchange)).orElseThrow();

        assertThat(result.observation().data().path("report").asText()).isEqualTo("已有报告");
        assertThat(result.observation().terminalAnswer()).isNull();
        verify(tool).authorizationRejection(args, context);
        verify(tool, never()).execute(args, context);

        var other = objectMapper.createObjectNode().put("postId", "124");
        when(tool.parseArguments(other)).thenReturn(Optional.of(new GenerateFeedbackReportTool.Arguments(124, null)));
        when(tool.supportsBackgroundExecution()).thenReturn(true);
        assertThat(registry.invoke("generate_feedback_report", other, context, List.of(oldExchange)).orElseThrow())
                .isInstanceOf(ToolResult.Pending.class);
    }

    @Test
    void asyncFeedbackAuthorizationRejectionDoesNotReusePriorReport() {
        GenerateFeedbackReportTool tool = feedbackTool();
        var args = new GenerateFeedbackReportTool.Arguments(123, "new focus");
        var context = ToolInvocationContext.builder(31L, true).mode(AgentRunState.Mode.ASYNC).build();
        var rejection = new GenerateFeedbackReportTool.Observation("123", "unavailable", "不可用");
        var request = objectMapper.createObjectNode().put("postId", "123").put("focus", "new focus");
        when(tool.parseArguments(request)).thenReturn(Optional.of(args));
        when(tool.authorizationRejection(args, context)).thenReturn(Optional.of(rejection));
        when(tool.terminalAnswer(rejection)).thenReturn("不可用");
        var registry = new ToolRegistry(List.of(tool), objectMapper);
        var prior = new AgentModel.ToolExchange(new AgentModel.ToolCall("generate_feedback_report", objectMapper.createObjectNode().put("postId", "123")),
                ToolRegistry.Observation.builder(objectMapper.createObjectNode()
                        .put("postId", "123").put("status", "ok").put("report", "已有报告")).build());

        ToolResult.Completed result = (ToolResult.Completed) registry.invoke("generate_feedback_report",
                request, context, List.of(prior)).orElseThrow();

        assertThat(result.observation().authorizationRejected()).isTrue();
        assertThat(result.observation().data().path("report").asText()).isEqualTo("不可用");
    }

    private GenerateFeedbackReportTool feedbackTool() {
        GenerateFeedbackReportTool tool = mock(GenerateFeedbackReportTool.class);
        when(tool.restoreBackgroundObservation(org.mockito.ArgumentMatchers.any())).thenCallRealMethod();
        when(tool.findReusableObservation(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList())).thenCallRealMethod();
        when(tool.definition()).thenReturn(new ToolDefinition("generate_feedback_report", "test", List.of()));
        return tool;
    }

    private ObjectNode arguments(String value) {
        return objectMapper.createObjectNode().put("value", value);
    }

    private static ToolRegistry.Observation completed(ToolResult result) {
        return ((ToolResult.Completed) result).observation();
    }

    private static final class CountingTool implements AgentTool<Arguments, Observation> {
        private final boolean rejectAuthorization;
        private final boolean background;
        private final AtomicInteger authorizationCalls = new AtomicInteger();
        private final AtomicInteger executionCalls = new AtomicInteger();
        private Arguments lastArguments;

        private CountingTool(boolean rejectAuthorization) {
            this(rejectAuthorization, false);
        }

        private CountingTool(boolean rejectAuthorization, boolean background) {
            this.rejectAuthorization = rejectAuthorization;
            this.background = background;
        }

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("counting", "Accepts a typed string value.", List.of(
                    new ToolParameter("value", "string", "Value to return.", true)));
        }

        @Override
        public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
            if (!rawArgs.path("value").isTextual()) {
                return Optional.empty();
            }
            return Optional.of(new Arguments(rawArgs.path("value").textValue()));
        }

        @Override
        public Optional<Observation> authorizationRejection(Arguments args, ToolInvocationContext context) {
            authorizationCalls.incrementAndGet();
            return rejectAuthorization
                    ? Optional.of(new Observation("denied", args.value()))
                    : Optional.empty();
        }

        @Override
        public Observation execute(Arguments args, ToolInvocationContext context) {
            executionCalls.incrementAndGet();
            lastArguments = args;
            return new Observation("accepted", args.value());
        }

        @Override
        public boolean supportsBackgroundExecution() {
            return background;
        }
    }

    private record Arguments(String value) {
    }

    private record Observation(String status, String value) {
    }
}

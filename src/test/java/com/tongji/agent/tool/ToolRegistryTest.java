package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
                new ToolInvocationContext(31L, true)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.invoke("counting", objectMapper.createObjectNode(),
                new ToolInvocationContext(31L, true)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(tool.authorizationCalls.get()).isZero();
        assertThat(tool.executionCalls.get()).isZero();
    }

    @Test
    void returnsAuthorizationRejectionWithoutRunningHandler() {
        var tool = new CountingTool(true);
        var registry = new ToolRegistry(List.of(tool), objectMapper);

        ToolRegistry.Observation result = completed(registry.invoke("counting", arguments("sample"),
                new ToolInvocationContext(31L, true)).orElseThrow());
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
        var context = new ToolInvocationContext(31L, false);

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
                new ToolInvocationContext(31L, true)).orElseThrow());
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
                new ToolInvocationContext(31L, true, AgentRunState.Mode.ASYNC)).orElseThrow();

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
                new ToolInvocationContext(31L, true, AgentRunState.Mode.ASYNC)).orElseThrow();

        assertThat(result).isInstanceOf(ToolResult.Completed.class);
        assertThat(completed(result).authorizationRejected()).isTrue();
        assertThat(tool.authorizationCalls.get()).isOne();
        assertThat(tool.executionCalls.get()).isZero();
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

package com.tongji.agent.context;

import com.tongji.agent.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 单次模型决策的逻辑输入。槽位顺序与供应商的消息布局相互独立。 */
public final class ContextEnvelope {
    public enum Trust { POLICY, CAPABILITY, HOST_STATE, REFERENCE, CONVERSATION }

    public enum Slot {
        SYSTEM_PROMPT(Trust.POLICY),
        TOOL_CATALOG(Trust.CAPABILITY),
        SKILL_CATALOG(Trust.CAPABILITY),
        AGENT_CATALOG(Trust.CAPABILITY),
        EXECUTION_CONTEXT(Trust.HOST_STATE),
        FOCUS(Trust.HOST_STATE),
        MEMORY_CONTEXT(Trust.REFERENCE),
        ENVIRONMENT_CONTEXT(Trust.REFERENCE),
        REFERENCE_CONTEXT(Trust.REFERENCE),
        CURRENT_CONTEXT(Trust.CONVERSATION),
        RUNTIME_STATE(Trust.HOST_STATE),
        OUTPUT_CONTRACT(Trust.POLICY);

        private final Trust trust;

        Slot(Trust trust) { this.trust = trust; }
        public Trust trust() { return trust; }
        public String key() { return name().toLowerCase(Locale.ROOT); }
    }

    public enum Mode { ACTION_OR_FINAL, FINAL_ONLY }

    public sealed interface Payload {}
    public record SystemPrompt(String text) implements Payload {}
    public record ToolCatalog(List<ToolDefinition> tools) implements Payload {
        public ToolCatalog { tools = List.copyOf(tools); }
    }
    public record RuntimeState(int step, int remainingDecisions, int remainingToolCalls,
                               AgentRunState.Status status) implements Payload {}
    public record OutputContract(Mode mode) implements Payload {}
    public record CurrentContext(String question, List<AgentModel.HistoryEntry> history) implements Payload {
        public CurrentContext {
            history = copyHistory(history);
        }

        // 工具参数和观察含可变的 ObjectNode，读取时也不能暴露快照内部对象。
        @Override
        public List<AgentModel.HistoryEntry> history() { return copyHistory(history); }

        private static List<AgentModel.HistoryEntry> copyHistory(List<AgentModel.HistoryEntry> history) {
            return history.stream().<AgentModel.HistoryEntry>map(entry -> switch (entry) {
                case AgentModel.UserGuidance guidance -> guidance;
                case AgentModel.ToolExchange exchange -> {
                    var call = exchange.toolCall();
                    var observation = exchange.observation();
                    yield new AgentModel.ToolExchange(
                            new AgentModel.ToolCall(call.name(), call.arguments().deepCopy()),
                            new ToolRegistry.Observation(observation.data().deepCopy(), List.copyOf(observation.images()),
                                    observation.terminalAnswer(), observation.authorizationRejected()));
                }
            }).toList();
        }
    }

    public record Part(Slot slot, Payload payload) {
        public Trust trust() { return slot.trust(); }
    }

    private final List<Part> parts;
    private final SystemPrompt prompt;
    private final ToolCatalog catalog;
    private final CurrentContext current;
    private final RuntimeState runtime;
    private final OutputContract contract;

    public ContextEnvelope(String systemPrompt, List<ToolDefinition> tools, String question,
                           List<AgentModel.HistoryEntry> history, int decisionCount, AgentRunState.Status status) {
        if (systemPrompt.isBlank() || question.isBlank() || decisionCount < 0
                || decisionCount >= AgentRunState.MAX_DECISIONS) {
            throw new IllegalArgumentException("Agent 决策上下文无效");
        }
        prompt = new SystemPrompt(systemPrompt);
        current = new CurrentContext(question, history);
        // 每次非终止决策只允许一个 action，最后一次必须留给回答。
        int remaining = AgentRunState.MAX_DECISIONS - decisionCount;
        runtime = new RuntimeState(decisionCount + 1, remaining, remaining - 1, Objects.requireNonNull(status));
        boolean allowTools = runtime.remainingToolCalls() > 0 && !tools.isEmpty();
        contract = new OutputContract(allowTools ? Mode.ACTION_OR_FINAL : Mode.FINAL_ONLY);
        catalog = allowTools ? new ToolCatalog(tools) : null;

        var slots = new EnumMap<Slot, Payload>(Slot.class);
        slots.put(Slot.SYSTEM_PROMPT, prompt);
        if (catalog != null) slots.put(Slot.TOOL_CATALOG, catalog);
        slots.put(Slot.CURRENT_CONTEXT, current);
        slots.put(Slot.RUNTIME_STATE, runtime);
        slots.put(Slot.OUTPUT_CONTRACT, contract);
        parts = slots.entrySet().stream().map(e -> new Part(e.getKey(), e.getValue())).toList();
    }

    public String schemaVersion() { return "1.0"; }
    public List<Part> parts() { return parts; }
    public String systemPrompt() { return prompt.text(); }
    public List<ToolDefinition> toolDefinitions() { return catalog == null ? List.of() : catalog.tools(); }
    public String question() { return current.question(); }
    public List<AgentModel.HistoryEntry> history() { return current.history(); }
    public RuntimeState runtimeState() { return runtime; }
    public OutputContract outputContract() { return contract; }
}

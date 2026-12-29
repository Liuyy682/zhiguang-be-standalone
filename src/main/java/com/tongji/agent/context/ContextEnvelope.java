package com.tongji.agent.context;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.tongji.agent.conversation.ConversationHistory.Message;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.tool.ToolDefinition;
import com.tongji.agent.tool.ToolRegistry;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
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

    // 按槽位定义模型输入载荷。
    public sealed interface Payload {}
    public record SystemPrompt(String text) implements Payload {
        public SystemPrompt {
            if (text == null || text.isBlank()) throw new IllegalArgumentException("系统提示不能为空");
        }
    }

    public record ToolCatalog(List<ToolDefinition> tools, List<String> guidelines) implements Payload {
        public static ToolCatalog of(List<ToolDefinition> tools) {
            return new ToolCatalog(tools, List.of());
        }

        public ToolCatalog {
            requireElements(tools, "工具列表");
            requireElements(guidelines, "工具指引");
            if (guidelines.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("工具指引不能为空白");
            tools = List.copyOf(tools);
            guidelines = List.copyOf(guidelines);
        }
    }

    public record SkillEntry(String name, String description) {}
    public record ActivatedGuide(String name, String instructions) {}
    public record SkillCatalog(List<SkillEntry> catalog, List<String> activatedSkills,
                               List<ActivatedGuide> activeGuides) implements Payload {
        public SkillCatalog {
            catalog = List.copyOf(catalog);
            activatedSkills = List.copyOf(activatedSkills);
            activeGuides = List.copyOf(activeGuides);
        }
    }

    public record RuntimeState(int step, int remainingDecisions, int remainingToolCalls,
                               int remainingSkillLoads, AgentRunState.Status status) implements Payload {

        public RuntimeState {
            if (step < 1 || remainingDecisions < 1 || remainingToolCalls < 0
                    || remainingSkillLoads < 0 || remainingSkillLoads >= remainingDecisions
                    || remainingToolCalls == 0 && (remainingSkillLoads != 0 || remainingDecisions != 1)
                    || remainingToolCalls >= remainingDecisions || status == null) {
                throw new IllegalArgumentException("Agent 运行状态或决策预算无效");
            }
        }

        public static Builder builder(int step, int remainingDecisions, int remainingToolCalls, AgentRunState.Status status) {
            return new Builder(step, remainingDecisions, remainingToolCalls, status);
        }

        public static final class Builder {
            private final int step;
            private final int remainingDecisions;
            private final int remainingToolCalls;
            private final AgentRunState.Status status;
            private int remainingSkillLoads = 0;

            private Builder(int step, int remainingDecisions, int remainingToolCalls, AgentRunState.Status status) {
                this.step = step;
                this.remainingDecisions = remainingDecisions;
                this.remainingToolCalls = remainingToolCalls;
                this.status = status;
            }

            public Builder remainingSkillLoads(int remainingSkillLoads) {
                this.remainingSkillLoads = remainingSkillLoads;
                return this;
            }

            public RuntimeState build() {
                return new RuntimeState(step, remainingDecisions, remainingToolCalls, remainingSkillLoads, status);
            }
        }
    }

    public record OutputContract(Mode mode) implements Payload {
        public OutputContract {
            if (mode == null) throw new IllegalArgumentException("输出模式不能为空");
        }
    }

    public record FocusContext(String summary, boolean topicShifted) implements Payload {}
    public record ConversationSummaryPayload(long coveredFromSeq, long coveredUntilSeq,
            JsonNode summary) implements Payload {
        public ConversationSummaryPayload { summary = summary.deepCopy(); }
        @Override public JsonNode summary() { return summary.deepCopy(); }
    }

    public record CurrentContext(String question, List<AgentModel.HistoryEntry> history,
                                 List<Message> priorMessages) implements Payload {
        public static CurrentContext of(String question, List<AgentModel.HistoryEntry> history) {
            return new CurrentContext(question, history, List.of());
        }
        public CurrentContext {
            if (question == null || question.isBlank()) throw new IllegalArgumentException("用户问题不能为空");
            requireElements(history, "历史记录");
            history = copyHistory(history);
            priorMessages = List.copyOf(priorMessages);
        }

        // 工具参数和观察含可变的 ObjectNode，读取时也不能暴露快照内部对象。
        @Override
        public List<AgentModel.HistoryEntry> history() { return copyHistory(history); }

        // 仅供包内投影只读遍历，不得修改或向外传递节点。
        List<AgentModel.HistoryEntry> historyView() { return history; }

        private static List<AgentModel.HistoryEntry> copyHistory(List<AgentModel.HistoryEntry> history) {
            return history.stream().<AgentModel.HistoryEntry>map(entry -> switch (entry) {
                case AgentModel.UserGuidance guidance -> guidance;
                case AgentModel.ToolExchange exchange -> {
                    var call = exchange.toolCall();
                    var observation = exchange.observation();
                    requireElements(observation.images(), "观察图片");
                    yield new AgentModel.ToolExchange(
                            new AgentModel.ToolCall(call.callId(), call.name(), call.arguments().deepCopy()),
                            ToolRegistry.Observation.builder(observation.data().deepCopy())
                                    .images(List.copyOf(observation.images()))
                                    .terminalAnswer(observation.terminalAnswer())
                                    .authorizationRejected(observation.authorizationRejected()).build());
                }
            }).toList();
        }
    }

    public record ExecutionContextPayload(String triggerSource, UUID ticketId, Long postId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String progressSummary) implements Payload {}
    public record MemoryEntry(String category, String content,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String sceneKey) {
        public MemoryEntry(String category, String content) { this(category, content, null); }
    }
    public record MemoryContextPayload(List<MemoryEntry> memories) implements Payload {
        public MemoryContextPayload { memories = List.copyOf(memories); }
    }

    // 投影与预算统计值。
    public record PayloadSize(String slotKey, int bytes) {}
    public record Part(Slot slot, Payload payload) {
        public Part {
            if (slot == null || payload == null) throw new IllegalArgumentException("上下文槽位和载荷不能为空");
        }

        public Trust trust() { return slot.trust(); }
    }

    public record BudgetSummary(long originalPayloadBytes, long originalEffectiveBytes, long finalPayloadBytes,
                                long effectiveInputBytes, long historyBytes, long toolResultsBytes,
                                long maxInputBytes, long maxHistoryBytes, long maxToolResultsBytes,
                                int originalImageCount, int finalImageCount, int maxImages,
                                List<String> pruningReasons, List<String> exceededDimensions,
                                List<PayloadSize> slotPayloadSizes) {
        public BudgetSummary {
            pruningReasons = pruningReasons.stream().distinct().toList();
            exceededDimensions = List.copyOf(exceededDimensions);
            slotPayloadSizes = List.copyOf(slotPayloadSizes);
        }
    }

    // 每次决策的不可变槽位快照。
    private final BudgetSummary budgetSummary;
    private final ExecutionContextPayload executionContext;
    private final MemoryContextPayload memoryContext;
    private final FocusContext focus;
    private final ConversationSummaryPayload reference;
    private final List<Part> parts;
    private final SystemPrompt prompt;
    private final ToolCatalog catalog;
    private final SkillCatalog skillCatalog;
    private final CurrentContext current;
    private final RuntimeState runtime;
    private final OutputContract contract;

    private ContextEnvelope(SystemPrompt prompt, ToolCatalog catalog, SkillCatalog skillCatalog, CurrentContext current,
                    RuntimeState runtime, OutputContract contract, FocusContext focus,
                    ConversationSummaryPayload reference, MemoryContextPayload memory,
                    ExecutionContextPayload executionContext, BudgetSummary summary) {
        this.executionContext = executionContext;
        memoryContext = memory == null || memory.memories().isEmpty() ? null : memory;
        this.focus = focus;
        this.reference = reference;
        this.budgetSummary = summary;
        if (prompt == null || current == null || runtime == null || contract == null) {
            throw new IllegalArgumentException("缺少必要的 Agent 上下文");
        }
        boolean valid = switch (contract.mode()) {
            case ACTION_OR_FINAL -> catalog != null && !catalog.tools().isEmpty() && runtime.remainingToolCalls() > 0;
            case FINAL_ONLY -> catalog == null;
        };
        if (!valid) throw new IllegalArgumentException("工具目录或预算与输出模式不匹配");
        this.prompt = prompt;
        this.catalog = catalog;
        this.skillCatalog = skillCatalog;
        this.current = current;
        this.runtime = runtime;
        this.contract = contract;

        var slots = new EnumMap<Slot, Payload>(Slot.class);
        slots.put(Slot.SYSTEM_PROMPT, prompt);
        if (catalog != null) slots.put(Slot.TOOL_CATALOG, catalog);
        if (skillCatalog != null) slots.put(Slot.SKILL_CATALOG, skillCatalog);
        if (executionContext != null) slots.put(Slot.EXECUTION_CONTEXT, executionContext);
        if (focus != null) slots.put(Slot.FOCUS, focus);
        if (memoryContext != null) slots.put(Slot.MEMORY_CONTEXT, memoryContext);
        if (reference != null) slots.put(Slot.REFERENCE_CONTEXT, reference);
        slots.put(Slot.CURRENT_CONTEXT, current);
        slots.put(Slot.RUNTIME_STATE, runtime);
        slots.put(Slot.OUTPUT_CONTRACT, contract);
        parts = slots.entrySet().stream().map(e -> new Part(e.getKey(), e.getValue())).toList();
    }

    public static Builder builder(SystemPrompt prompt, CurrentContext current, RuntimeState runtime, OutputContract contract) {
        return new Builder(prompt, current, runtime, contract);
    }

    public static final class Builder {
        private final SystemPrompt prompt;
        private CurrentContext current;
        private final RuntimeState runtime;
        private final OutputContract contract;
        private ToolCatalog catalog = null;
        private SkillCatalog skillCatalog = null;
        private FocusContext focus = null;
        private ConversationSummaryPayload reference = null;
        private MemoryContextPayload memoryContext = null;
        private ExecutionContextPayload executionContext = null;
        private BudgetSummary budgetSummary = null;

        private Builder(SystemPrompt prompt, CurrentContext current, RuntimeState runtime, OutputContract contract) {
            this.prompt = prompt;
            this.current = current;
            this.runtime = runtime;
            this.contract = contract;
        }

        public Builder catalog(ToolCatalog catalog) {
            this.catalog = catalog;
            return this;
        }

        public Builder skillCatalog(SkillCatalog skillCatalog) {
            this.skillCatalog = skillCatalog;
            return this;
        }

        public Builder current(CurrentContext current) {
            this.current = current;
            return this;
        }

        public Builder focus(FocusContext focus) {
            this.focus = focus;
            return this;
        }

        public Builder reference(ConversationSummaryPayload reference) {
            this.reference = reference;
            return this;
        }

        public Builder memoryContext(MemoryContextPayload memoryContext) {
            this.memoryContext = memoryContext;
            return this;
        }

        public Builder executionContext(ExecutionContextPayload executionContext) {
            this.executionContext = executionContext;
            return this;
        }

        public Builder budgetSummary(BudgetSummary budgetSummary) {
            this.budgetSummary = budgetSummary;
            return this;
        }

        public ContextEnvelope build() {
            return new ContextEnvelope(prompt, catalog, skillCatalog, current, runtime, contract,
                    focus, reference, memoryContext, executionContext, budgetSummary);
        }
    }

    // 裁剪只替换指定槽位，其余内容沿用上一阶段快照。
    Builder toBuilder() {
        return builder(prompt, current, runtime, contract)
                .catalog(catalog).skillCatalog(skillCatalog).focus(focus).reference(reference)
                .memoryContext(memoryContext).executionContext(executionContext).budgetSummary(budgetSummary);
    }

    ContextEnvelope withSummary(BudgetSummary summary) {
        return toBuilder().budgetSummary(summary).build();
    }

    public BudgetSummary budgetSummary() { return budgetSummary; }
    ToolCatalog catalog() { return catalog; }
    CurrentContext current() { return current; }
    public ExecutionContextPayload executionContext() { return executionContext; }
    public boolean isProactive() { return executionContext != null; }
    public MemoryContextPayload memoryContext() { return memoryContext; }
    public FocusContext focus() { return focus; }
    public ConversationSummaryPayload reference() { return reference; }
    public List<Message> priorMessages() { return current.priorMessages(); }
    public SkillCatalog skillCatalog() { return skillCatalog; }
    public String schemaVersion() { return "1.0"; }
    public List<Part> parts() { return parts; }
    public String systemPrompt() { return prompt.text(); }
    public List<ToolDefinition> toolDefinitions() { return catalog == null ? List.of() : catalog.tools(); }
    public String question() { return current.question(); }
    public List<AgentModel.HistoryEntry> history() { return current.history(); }
    public RuntimeState runtimeState() { return runtime; }
    public OutputContract outputContract() { return contract; }

    public int imageCount() {
        return current.historyView().stream()
                .filter(AgentModel.ToolExchange.class::isInstance)
                .map(AgentModel.ToolExchange.class::cast)
                .mapToInt(exchange -> exchange.observation().images().size()).reduce(0, Math::addExact);
    }

    /**
     * 按紧凑 UTF-8 JSON 统计模型可见逻辑载荷，不含内部执行字段（terminalAnswer、
     * authorizationRejected）、供应商消息封装与图片像素内容。
     */
    public List<PayloadSize> measurePayloadSizes(ObjectMapper mapper) {
        if (mapper == null) throw new IllegalArgumentException("序列化器不能为空");
        var writer = mapper.writer().without(SerializationFeature.INDENT_OUTPUT);
        return parts.stream().map(part -> {
            Object visible = part.payload() instanceof CurrentContext conversation
                    ? visibleConversation(conversation) : part.payload();
            try {
                return new PayloadSize(part.slot().key(), writer.writeValueAsBytes(visible).length);
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Agent 上下文载荷无法序列化", exception);
            }
        }).toList();
    }

    static void requireElements(List<?> values, String field) {
        if (values == null || values.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(field + "及其元素不能为 null");
        }
    }

    private static Map<String, Object> visibleConversation(CurrentContext conversation) {
        if (!conversation.priorMessages().isEmpty()) return Map.of("priorMessages", conversation.priorMessages(),
                "question", conversation.question(), "history", visibleHistory(conversation));
        return Map.of("question", conversation.question(), "history", visibleHistory(conversation));
    }

    static List<?> visibleHistory(CurrentContext conversation) {
        return conversation.historyView().stream().map(entry -> switch (entry) {
            case AgentModel.UserGuidance guidance -> Map.of("message", guidance.message());
            case AgentModel.ToolExchange exchange -> Map.of("toolCall", exchange.toolCall(),
                    "observation", visibleObservation(exchange));
        }).toList();
    }

    static Map<String, Object> visibleObservation(AgentModel.ToolExchange exchange) {
        return Map.of("data", exchange.observation().data(), "images", exchange.observation().images());
    }
}

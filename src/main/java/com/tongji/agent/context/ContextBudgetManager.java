package com.tongji.agent.context;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentModel.HistoryEntry;
import com.tongji.agent.AgentModel.ToolExchange;
import com.tongji.agent.AgentModel.UserGuidance;
import com.tongji.agent.tool.ReadResultTool;
import com.tongji.agent.tool.ReadSkillTool;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static com.tongji.agent.context.ContextEnvelope.*;

@Component
public class ContextBudgetManager {
    private enum Stage { DEDUP_TOOL_RESULTS, COMPACT_LARGE_TOOL_RESULTS, COMPACT_REMAINING_HISTORY }

    private final ContextBudgetProperties budget;
    private final ContextProjector projector;
    private final ObjectWriter writer;

    public ContextBudgetManager(ContextBudgetProperties budget, ContextProjector projector) {
        this.budget = budget;
        this.projector = projector;
        writer = projector.mapper().writer().without(SerializationFeature.INDENT_OUTPUT);
    }

    boolean imagesEnabled() { return budget.maxImages() > 0; }

    ContextEnvelope fit(ContextEnvelope initial, Map<Integer, String> ids) {
        var history = new ArrayList<>(initial.current().historyView());
        var reasons = new LinkedHashSet<String>();
        var compacted = new BitSet(history.size());
        var candidate = initial;
        var original = measure(initial);
        var current = original;
        int latest = history.size() - 1;
        while (latest >= 0 && (!(history.get(latest) instanceof ToolExchange exchange)
                || ReadSkillTool.NAME.equals(exchange.toolCall().name()))) latest--;

        // 只替换快照中的观察，保留调用、用户指令和最新证据。
        outer:
        for (Stage stage : Stage.values()) {
            for (int i = 0; i < history.size(); i++) {
                if (current.exceeded().isEmpty()) break outer;
                if (i == latest || !(history.get(i) instanceof ToolExchange exchange)) continue;
                var observation = exchange.observation();
                boolean images = !observation.images().isEmpty();
                long before = effectiveBytes(exchange);
                ObjectNode ref = reference(exchange, ids.get(i));
                switch (stage) {
                    case DEDUP_TOOL_RESULTS -> {
                        int duplicate = duplicateAfter(history, i, exchange);
                        if (duplicate < 0) continue;
                        ref.put("duplicateOf", ids.get(duplicate));
                    }
                    case COMPACT_LARGE_TOOL_RESULTS -> {
                        if (compacted.get(i)) continue;
                        if (before <= budget.compactToolResultBytes()
                                && !(images && current.images() > budget.maxImages())) continue;
                        summarize(exchange, ref, before);
                    }
                    case COMPACT_REMAINING_HISTORY -> { /* 仅保留引用 */ }
                }
                var replacement = new ToolExchange(exchange.toolCall(), new ToolRegistry.Observation(
                        ref, List.of(), null, observation.authorizationRejected()));
                if (!images && effectiveBytes(replacement) >= before) continue;
                history.set(i, replacement);
                compacted.set(i);
                reasons.add(stage.name());
                if (images) reasons.add("PRUNE_HISTORICAL_IMAGES");
                candidate = new ContextEnvelope(new SystemPrompt(initial.systemPrompt()), withGuidance(initial), initial.skillCatalog(),
                        new CurrentContext(initial.question(), history, initial.priorMessages()), initial.runtimeState(),
                        initial.outputContract(), initial.focus(), initial.reference(), initial.memoryContext(), initial.executionContext(), null);
                current = measure(candidate);
            }
        }
        var prior = initial.priorMessages();
        var reference = initial.reference();
        while (!current.exceeded().isEmpty() && (!prior.isEmpty() || reference != null)) {
            if (!prior.isEmpty()) {
                var oldest = prior.getFirst().runId();
                prior = prior.stream().filter(m -> !m.runId().equals(oldest)).toList();
            } else reference = null;
            reasons.add("TRIM_CONVERSATION_HISTORY");
            candidate = new ContextEnvelope(new SystemPrompt(initial.systemPrompt()), historyHint(candidate.catalog()),
                    initial.skillCatalog(), new CurrentContext(initial.question(), history, prior), initial.runtimeState(),
                    initial.outputContract(), initial.focus(), reference, initial.memoryContext(), initial.executionContext(), null);
            current = measure(candidate);
        }
        if (!current.exceeded().isEmpty() && candidate.memoryContext() != null) {
            reasons.add("TRIM_MEMORY_CONTEXT");
            candidate = new ContextEnvelope(new SystemPrompt(initial.systemPrompt()), candidate.catalog(),
                    initial.skillCatalog(), candidate.current(), initial.runtimeState(), initial.outputContract(),
                    initial.focus(), reference, null, initial.executionContext(), null);
            current = measure(candidate);
        }
        var summary = new BudgetSummary(original.payload(), original.input(), current.payload(), current.input(),
                current.history(), current.tools(), budget.maxInputBytes(), budget.maxHistoryBytes(),
                budget.maxToolResultsBytes(), original.images(), current.images(), budget.maxImages(),
                List.copyOf(reasons), current.exceeded(), current.slots());
        if (!current.exceeded().isEmpty()) throw new ContextBudgetExceededException(summary);
        return candidate.withSummary(summary);
    }

    static ToolCatalog historyHint(ToolCatalog catalog) {
        String hint = "需要未注入的历史原文时，用 read_history 回查。";
        if (catalog == null || catalog.guidelines().contains(hint)
                || catalog.tools().stream().noneMatch(t -> "read_history".equals(t.name()))) return catalog;
        var guides = new ArrayList<>(catalog.guidelines());
        guides.add(hint);
        return new ToolCatalog(catalog.tools(), guides);
    }

    private ToolCatalog withGuidance(ContextEnvelope initial) {
        var catalog = initial.catalog();
        if (catalog == null || catalog.tools().stream().noneMatch(t -> ReadResultTool.NAME.equals(t.name()))) {
            return catalog;
        }
        var guidelines = new ArrayList<>(catalog.guidelines());
        guidelines.add("压缩观察带有 resultId 时可用 read_result 分页核对细节，图片仅回查元数据。"
                + (catalog.tools().stream().anyMatch(t -> "get_post_images".equals(t.name()))
                ? "重看画面请按图号调用 get_post_images。" : ""));
        return new ToolCatalog(catalog.tools(), guidelines);
    }

    private int duplicateAfter(List<HistoryEntry> history, int index, ToolExchange first) {
        for (int j = index + 1; j < history.size(); j++) {
            if (history.get(j) instanceof UserGuidance) break;
            var next = (ToolExchange) history.get(j);
            var a = first.observation();
            var b = next.observation();
            if (first.toolCall().name().equals(next.toolCall().name())
                    && first.toolCall().arguments().equals(next.toolCall().arguments()) && a.data().equals(b.data())
                    && a.images().equals(b.images()) && a.authorizationRejected() == b.authorizationRejected()) return j;
        }
        return -1;
    }

    private ObjectNode reference(ToolExchange exchange, String id) {
        var data = exchange.observation().data();
        String tool = exchange.toolCall().name();
        var ref = data.objectNode().put("tool", tool).put("compacted", true);
        copy(data, ref, "status");
        if (id != null) ref.put("resultId", id).put("readback", ReadResultTool.NAME);
        if (ReadResultTool.NAME.equals(tool)) copy(data, ref, "resultId");
        if (!exchange.observation().images().isEmpty() || data.path("imagesOmitted").asBoolean()) {
            ref.put("imagesOmitted", true);
        }
        return ref;
    }

    private void summarize(ToolExchange exchange, ObjectNode ref, long before) {
        var data = exchange.observation().data();
        if (ReadResultTool.NAME.equals(exchange.toolCall().name())) {
            copy(data, ref, "sourceTool", "startOffset", "endOffset", "totalCodePoints", "nextCursor");
            return;
        }
        ref.put("originalBytes", before);
        copy(data, ref, "postId");
        switch (exchange.toolCall().name()) {
            case "read_post" -> {
                copy(data, ref, "title", "startOffset", "endOffset");
                boolean more = data.hasNonNull("nextCursor");
                var start = data.path("startOffset");
                ref.put("hasMore", more).put("complete", "ok".equals(data.path("status").textValue())
                        && start.isIntegralNumber() && start.canConvertToInt() && start.intValue() == 0 && !more);
            }
            case "get_post_images" -> {
                copy(data, ref, "totalImages", "availableIndexes", "unavailableIndexes");
                ref.put("imagesOmitted", true);
            }
            default -> copy(data, ref, "readCount", "hasMore", "itemCount");
        }
    }

    private static void copy(ObjectNode from, ObjectNode to, String... fields) {
        for (String field : fields) if (from.has(field)) to.set(field, from.get(field));
    }

    private record Metrics(long payload, long input, long history, long tools, int images,
                           List<PayloadSize> slots, List<String> exceeded) {}

    private Metrics measure(ContextEnvelope context) {
        var slots = context.measurePayloadSizes(projector.mapper());
        long payload = slots.stream().mapToLong(PayloadSize::bytes).reduce(0L, Math::addExact);
        int images = context.imageCount();
        long vision = Math.multiplyExact((long) images, budget.bytesPerImage());
        long input = Math.addExact(projector.measureProjectedTextBytes(context), vision);
        long history = Math.addExact(bytes(visibleHistory(context.current())), vision);
        if (!context.priorMessages().isEmpty()) history += bytes(context.priorMessages());
        long tools = 0;
        for (var entry : context.current().historyView()) {
            if (entry instanceof ToolExchange exchange) tools = Math.addExact(tools, effectiveBytes(exchange));
        }
        var exceeded = new ArrayList<String>();
        if (input > budget.maxInputBytes()) exceeded.add("TOTAL_INPUT");
        if (history > budget.maxHistoryBytes()) exceeded.add("HISTORY");
        if (tools > budget.maxToolResultsBytes()) exceeded.add("TOOL_RESULTS");
        if (images > budget.maxImages()) exceeded.add("IMAGES");
        return new Metrics(payload, input, history, tools, images, slots, exceeded);
    }

    private long effectiveBytes(ToolExchange exchange) {
        return Math.addExact(bytes(visibleObservation(exchange)),
                Math.multiplyExact((long) exchange.observation().images().size(), budget.bytesPerImage()));
    }

    private long bytes(Object value) {
        try {
            return writer.writeValueAsBytes(value).length;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Agent 历史载荷无法序列化", failure);
        }
    }
}

package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentModel.*;
import com.tongji.agent.context.*;
import com.tongji.agent.tool.*;
import com.tongji.agent.tool.PostImagesTool.Image;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContextBudgetManagerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ContextProjector projector = new ContextProjector(mapper);
    private final ToolRegistry tools = new ToolRegistry(List.of(new ReadResultTool()), mapper);
    private final AgentRunState state = new AgentRunState("问题", 1, null);

    private ContextEnvelope build(long total, long history, long results, int images, int threshold) {
        var budget = new ContextBudgetProperties(total + 1, 1, history, results, threshold, images, 100, 1);
        return new AgentContextBuilder(tools, new ContextBudgetManager(budget, projector)).build(state);
    }

    private ContextEnvelope fit(long results) {
        return build(60000, 50000, results, 20, 500);
    }

    private ToolExchange exchange(String tool, String content, Image... images) {
        var data = mapper.createObjectNode().put("status", "ok").put("content", content);
        return new ToolExchange(new ToolCall(tool, mapper.createObjectNode()), new ToolRegistry.Observation(data, List.of(images)));
    }

    private ObjectNode data(ContextEnvelope context, int i) {
        return ((ToolExchange) context.history().get(i)).observation().data();
    }

    @Test
    void inclusiveLimitsAndOneOverEachDimension() throws Exception {
        var latest = exchange("get_post_images", "内容", new Image(7, "https://test/7"), new Image(8, "https://test/8"));
        state.addHistoryEntry(latest);
        var context = fit(30000);
        var metrics = context.budgetSummary();
        long input = metrics.effectiveInputBytes();
        long history = metrics.historyBytes();
        long results = metrics.toolResultsBytes();
        assertThat(results).isEqualTo(200L + mapper.writeValueAsBytes(java.util.Map.of(
                "data", latest.observation().data(), "images", latest.observation().images())).length);
        var messages = ((ContextProjector.VisionRequest) projector.project(context)).messages();
        long plain = messages.subList(0, 3).stream().mapToLong(m -> m.rawContent().toString()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        var blocks = (List<?>) messages.getLast().rawContent();
        String text = ((java.util.Map<?, ?>) blocks.getFirst()).get("text") + "第 7 张图第 8 张图";
        assertThat(input).isEqualTo(plain + text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 200);
        assertThat(build(input, history, results, 2, 1).budgetSummary().pruningReasons()).isEmpty();
        assertThat(metrics.finalPayloadBytes()).isLessThan(input - 1);
        for (String dimension : List.of("TOTAL_INPUT", "HISTORY", "TOOL_RESULTS", "IMAGES")) {
            var failure = assertThrows(ContextBudgetExceededException.class, () -> build(
                    input - (dimension.equals("TOTAL_INPUT") ? 1 : 0),
                    history - (dimension.equals("HISTORY") ? 1 : 0),
                    results - (dimension.equals("TOOL_RESULTS") ? 1 : 0), dimension.equals("IMAGES") ? 1 : 2, 1));
            assertThat(failure.budgetSummary().exceededDimensions()).containsExactly(dimension);
            assertThat(failure.budgetSummary().pruningReasons()).isEmpty();
        }
        assertThat(assertThrows(ContextBudgetExceededException.class, () -> build(1, 1, 1, 0, 1))
                .budgetSummary().exceededDimensions()).containsExactly("TOTAL_INPUT", "HISTORY", "TOOL_RESULTS", "IMAGES");
    }

    @Test
    void requiresExactEqualityWithinGuidanceBoundary() {
        var image = new Image(1, "https://a");
        var original = exchange("read_post", "a".repeat(900), image);
        state.addHistoryEntry(original);
        state.addHistoryEntry(exchange("read_post", "b".repeat(900), image));
        state.addHistoryEntry(exchange("read_post", "a".repeat(900), new Image(1, "https://b")));
        state.addHistoryEntry(new ToolExchange(original.toolCall(), new ToolRegistry.Observation(
                original.observation().data(), List.of(image), null, true)));
        state.addHistoryEntry(new ToolExchange(new ToolCall("read_post", mapper.createObjectNode().put("id", 1)),
                original.observation()));
        state.addHistoryEntry(new UserGuidance("重新查询"));
        state.addHistoryEntry(original);
        long limit = fit(30000).budgetSummary().toolResultsBytes() - 1;
        assertThat(fit(limit).budgetSummary().pruningReasons())
                .containsExactly("COMPACT_LARGE_TOOL_RESULTS", "PRUNE_HISTORICAL_IMAGES");
        state.addHistoryEntry(original);
        var compact = fit(fit(30000).budgetSummary().toolResultsBytes() - 1);
        assertThat(compact.budgetSummary().pruningReasons()).containsExactly("DEDUP_TOOL_RESULTS", "PRUNE_HISTORICAL_IMAGES");
        assertThat(data(compact, 6).path("duplicateOf").asText()).isEqualTo("result_06");
        assertThat(data(compact, 6).path("resultId").asText()).isEqualTo("result_05");
        assertThat(data(compact, 6).path("imagesOmitted").asBoolean()).isTrue();
        assertThat(compact.history().getLast()).isEqualTo(original);
    }

    @ParameterizedTest
    @CsvSource({"ok,0,false,true", "ok,0,true,false", "ok,9,false,false", "unavailable,0,false,false",
            "content_changed,0,false,false"})
    void summarizesOnlyOldestAndPreservesFullCheckpoint(String status, int start, boolean more, boolean complete)
            throws Exception {
        var old = exchange("read_post", "文".repeat(1000));
        old.observation().data().put("status", status).put("startOffset", start).put("title", "标题");
        if (more) old.observation().data().put("nextCursor", "继续");
        state.addHistoryEntry(old);
        var second = exchange("search_posts", "b".repeat(1000));
        state.addHistoryEntry(second);
        var page = exchange("read_result", "当前页".repeat(100));
        state.addHistoryEntry(page);
        state.addHistoryEntry(new UserGuidance("保留"));
        String snapshot = mapper.writeValueAsString(state.checkpoint());
        var context = fit(2500);
        var ref = data(context, 0);
        assertThat(ref.get("complete").booleanValue()).isEqualTo(complete);
        assertThat(ref.get("hasMore").booleanValue()).isEqualTo(more);
        assertThat(ref.get("title").textValue()).isEqualTo("标题");
        assertThat(ref.get("readback").textValue()).isEqualTo("read_result");
        assertThat(context.history().subList(1, 4)).containsExactly(second, page, new UserGuidance("保留"));
        assertThat(mapper.writeValueAsString(state.checkpoint())).isEqualTo(snapshot);
        assertThat(context.budgetSummary().originalEffectiveBytes()).isGreaterThan(context.budgetSummary().effectiveInputBytes());
        assertThat(assertThrows(ContextBudgetExceededException.class, () -> fit(500)).budgetSummary()
                .toolResultsBytes()).isGreaterThan(900);
    }

    @Test
    void accountsForGuidanceAndRemovesItInFinalOnly() {
        state.addHistoryEntry(exchange("read_post", "a".repeat(1500)));
        state.addHistoryEntry(exchange("search_posts", "b"));
        var compact = fit(500);
        var projected = (ContextProjector.TextRequest) projector.project(compact);
        assertThat(projected.messages().getFirst().getText()).contains("压缩观察");
        long input = compact.budgetSummary().effectiveInputBytes();
        var tighter = build(input - 1, 900, 500, 20, 500);
        assertThat(tighter.budgetSummary().pruningReasons())
                .containsExactly("COMPACT_LARGE_TOOL_RESULTS", "COMPACT_REMAINING_HISTORY");
        assertThat(tighter.budgetSummary().effectiveInputBytes()).isLessThan(input);
        for (int i = 0; i < 3; i++) state.incrementDecisionCount();
        var last = fit(500);
        assertThat(last.outputContract().mode()).isEqualTo(ContextEnvelope.Mode.FINAL_ONLY);
        assertThat(((ContextProjector.TextRequest) projector.project(last)).messages().getFirst().getText())
                .doesNotContain("read_result", "压缩观察");
    }

    @Test
    void removesHistoricalImagesAndPreservesOriginalReadbackReference() {
        var image = exchange("get_post_images", "一", new Image(2, "https://a"));
        image.observation().data().putArray("availableIndexes").add(2);
        state.addHistoryEntry(image);
        var page = exchange("read_result", "abc".repeat(600));
        page.observation().data().put("resultId", "result_01").put("nextCursor", "继续");
        state.addHistoryEntry(page);
        state.addHistoryEntry(exchange("get_post_images", "二", new Image(1, "https://b")));
        var result = build(5000, 3000, 1000, 1, 1000);
        assertThat(result.imageCount()).isOne();
        assertThat(data(result, 0).get("imagesOmitted").booleanValue()).isTrue();
        assertThat(data(result, 0).get("availableIndexes").get(0).asInt()).isEqualTo(2);
        assertThat(data(result, 1).get("resultId").textValue()).isEqualTo("result_01");
        assertThat(data(result, 1).has("readback")).isFalse();
        assertThat(data(result, 1).get("nextCursor").textValue()).isEqualTo("继续");
    }

    @Test
    void skipsUnprofitableShortResultsAndMinimizesOthers() {
        var tiny = exchange("a", "");
        state.addHistoryEntry(tiny);
        state.addHistoryEntry(tiny);
        state.addHistoryEntry(exchange("search_posts", "b".repeat(300)));
        state.addHistoryEntry(exchange("a", "最新"));
        var result = fit(350);
        assertThat(result.budgetSummary().pruningReasons()).containsExactly("COMPACT_REMAINING_HISTORY");
        assertThat(result.history().subList(0, 2)).containsExactly(tiny, tiny);
        assertThat(data(result, 2).get("resultId").textValue()).isEqualTo("result_03");
    }
}

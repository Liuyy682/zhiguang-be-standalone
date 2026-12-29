package com.tongji.agent;

import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.tool.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class ReadResultToolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReadResultTool tool = new ReadResultTool();
    private final AgentRunState state = AgentRunState.syncBuilder("问题", 7).build();
    private final ObjectNode args = mapper.createObjectNode().put("resultId", "result_01");

    private AgentModel.ToolExchange exchange(String name, ObjectNode data, boolean rejected) {
        return new AgentModel.ToolExchange(new AgentModel.ToolCall(name, mapper.createObjectNode()),
                ToolRegistry.Observation.builder(data)
                        .images(List.of(new PostImagesTool.Image(5, "https://private")))
                        .authorizationRejected(rejected).build());
    }

    static ToolInvocationContext context(AgentRunState state) {
        return ToolInvocationContext.builder(state.userId(), true)
                .mode(state.mode())
                .deadline(ReportDeadline.unlimited())
                .runId(state.runId())
                .evidenceAccess(RunEvidenceAccess.forRun(state)).build();
    }

    @Test
    void reordersNestedKeysAndReassemblesUnicodeAcrossSnapshots() throws Exception {
        var data = mapper.createObjectNode().put("z", "中文🙂\n\"\\尾");
        data.putArray("a").addObject().put("b", 2).put("a", 1);
        data.withArray("a").add(0);
        state.addHistoryEntry(exchange("get_post_images", data, false));
        var original = context(state);
        String expected = "{\"a\":[{\"a\":1,\"b\":2},0],\"z\":" + mapper.writeValueAsString(data.get("z")) + "}";
        data.removeAll().setAll((ObjectNode) mapper.readTree(expected));
        var restored = context(state);
        data.removeAll();
        args.put("limit", 1);
        var joined = new StringBuilder();
        int offset = 0;
        while (true) {
            var parsed = tool.parseArguments(args).orElseThrow();
            var page = tool.execute(parsed, original);
            assertThat(tool.execute(parsed, restored)).isEqualTo(page);
            assertThat(page.availableImageIndexes()).containsExactly(5);
            assertThat(page.sourceTool()).isEqualTo("get_post_images");
            assertThat(page.startOffset()).isEqualTo(offset);
            assertThat(page.endOffset()).isEqualTo(++offset);
            joined.append(page.content());
            if (page.nextCursor() == null) break;
            args.put("cursor", page.nextCursor());
        }
        assertThat(joined.toString()).isEqualTo(expected);
        assertThat(offset).isEqualTo(expected.codePointCount(0, expected.length()));
    }

    @Test
    void enforcesScopeAndSkipsPendingGuidanceReadbacksAndRejections() {
        var source = exchange("read_post", mapper.createObjectNode(), false);
        state.addHistoryEntry(new AgentModel.UserGuidance("一"));
        state.addHistoryEntry(source);
        state.addHistoryEntry(exchange("read_result", args, false));
        state.addHistoryEntry(exchange("read_post", args, true));
        state.addHistoryEntry(new AgentModel.UserGuidance("二"));
        state.addHistoryEntry(source);
        state.suspend(source.toolCall(), UUID.randomUUID());
        var access = RunEvidenceAccess.forRun(state);
        assertThat(access.resultIdsByHistoryIndex()).isEqualTo(Map.of(1, "result_01", 5, "result_02"));
        assertThat(RunEvidenceAccess.indexHistory(java.util.Collections.nCopies(100, source)).get(99))
                .isEqualTo("result_100");
        var registry = new ToolRegistry(List.of(tool), mapper);
        for (var ctx : List.of(ToolInvocationContext.builder(7, true).build(),
                ToolInvocationContext.builder(7, true)
                        .mode(state.mode())
                        .deadline(ReportDeadline.unlimited())
                        .evidenceAccess(access).build(),
                ToolInvocationContext.builder(8, true)
                        .mode(state.mode())
                        .deadline(ReportDeadline.unlimited())
                        .runId(state.runId())
                        .evidenceAccess(access).build(),
                ToolInvocationContext.builder(7, true)
                        .mode(state.mode())
                        .deadline(ReportDeadline.unlimited())
                        .runId(UUID.randomUUID())
                        .evidenceAccess(access).build(),
                context(state))) {
            args.put("resultId", ctx.runId() == state.runId() && ctx.userId() == 7 ? "result_03" : "result_01");
            var result = (ToolResult.Completed) registry.invoke("read_result", args, ctx).orElseThrow();
            assertThat(result.observation().authorizationRejected()).isTrue();
            assertThat(result.observation().data().path("status").asText()).isEqualTo("unavailable");
            assertThat(tool.execute(tool.parseArguments(args).orElseThrow(), ctx).content()).isNull();
        }
    }

    private String cursor(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsInvalidFieldsOffsetsAndNonCanonicalCursors() {
        state.addHistoryEntry(exchange("read_post", mapper.createObjectNode(), false));
        for (String field : List.of("userId", "runId", "other")) {
            assertThat(tool.parseArguments(args.deepCopy().put(field, 1))).isEmpty();
        }
        for (String id : List.of("result_1", "result_12345", "other_01", "result_１２")) {
            assertThat(tool.parseArguments(args.deepCopy().put("resultId", id))).isEmpty();
        }
        for (String invalid : List.of("!", "a".repeat(161), cursor("result_02:1"), cursor("result_01:1") + "=",
                cursor("result_01:0"), cursor("result_01:01"), cursor("result_01:2147483648"))) {
            assertThat(tool.parseArguments(args.deepCopy().put("cursor", invalid))).isEmpty();
        }
        for (var invalid : List.of(args.deepCopy().put("limit", 0), args.deepCopy().put("limit", 8001),
                args.deepCopy().put("limit", 1.0), args.deepCopy().putNull("cursor"), args.deepCopy().putNull("limit"))) {
            assertThat(tool.parseArguments(invalid)).isEmpty();
        }
        assertThat(tool.parseArguments(args).orElseThrow().limit()).isEqualTo(4000);
        for (int start : List.of(2, 3, Integer.MAX_VALUE)) {
            args.put("limit", 8000).put("cursor", cursor("result_01:" + start));
            var result = tool.execute(tool.parseArguments(args).orElseThrow(), context(state));
            assertThat(result.status()).isEqualTo("invalid_cursor");
            assertThat(result.content()).isNull();
            assertThat(result.nextCursor()).isNull();
        }
    }
}

package com.tongji.agent;

import com.tongji.agent.model.AgentCompletionClient;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.model.AgentReportClient;
import com.tongji.agent.model.AgentVisionClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.context.*;
import com.tongji.agent.skill.SkillDefinition;
import com.tongji.agent.skill.SkillRegistry;
import com.tongji.agent.tool.*;
import com.tongji.agent.trace.AgentTraceEvent;
import com.tongji.agent.trace.LoggingAgentTracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekChatProperties;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekConnectionProperties;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class NativeDecisionTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ContextProjector projector = new ContextProjector(mapper);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final List<AgentTraceEvent> events = new ArrayList<>();
    private final List<JsonNode> requests = new ArrayList<>();
    private final MockRestServiceServer server;
    private final AgentModel model;
    private final AgentLoop loop;

    NativeDecisionTest() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("builder", builder);
        var properties = new DeepSeekConnectionProperties();
        properties.setApiKey("test-secret");
        properties.setBaseUrl("https://deepseek.test");
        var client = new AgentVisionClient(new DeepSeekChatProperties(), properties,
                beans.getBeanProvider(RestClient.Builder.class), new DefaultResponseErrorHandler());
        model = new AgentModel(new AgentCompletionClient(client, mock(AgentReportClient.class)), mapper, projector);
        when(registry.definitions()).thenReturn(List.of(new ToolDefinition("read_post", "读取", List.of())));
        loop = loop(AgentContextBuilder.builder(registry).build());
    }

    private AgentLoop loop(AgentContextBuilder builder) {
        return new AgentLoop(model, registry, events::add, mock(AgentRunRepository.class), builder);
    }

    private void expect(JsonNode response) {
        server.expect(requestTo("https://deepseek.test/chat/completions"))
                .andExpect(header("Authorization", "Bearer test-secret"))
                .andExpect(method(org.springframework.http.HttpMethod.POST))
                .andExpect(request -> {
                    var raw = ((MockClientHttpRequest) request).getBodyAsBytes();
                    var body = mapper.readTree(raw);
                    assertThat(raw).isEqualTo(body.toString().getBytes(StandardCharsets.UTF_8));
                    assertThat(body.path("model").asText()).isEqualTo("deepseek-flash");
                    assertThat(body.required("max_tokens").intValue()).isEqualTo(4096);
                    assertThat(body.required("stream")).isEqualTo(mapper.valueToTree(false));
                    assertThat(body.at("/thinking/type").asText()).isEqualTo("disabled");
                    requests.add(body);
                }).andRespond(withSuccess(response.toString(), APPLICATION_JSON));
    }

    private ObjectNode response(String reason, String content) {
        var response = mapper.createObjectNode();
        response.putArray("choices").addObject().put("finish_reason", reason).putObject("message").put("content", content);
        return response;
    }

    private ObjectNode action(String id, String name, String args) {
        var response = response("tool_calls", "中间说明");
        ((ObjectNode) response.at("/choices/0/message")).putArray("tool_calls").addObject().put("id", id)
                .put("type", "function").putObject("function").put("name", name).put("arguments", args);
        return response;
    }

    private ToolRegistry.Observation observation(boolean vision) {
        return ToolRegistry.Observation.builder(mapper.createObjectNode().put("status", "ok"))
                .images(vision ? List.of(new PostImagesTool.Image(7, "https://test/7")) : List.of()).build();
    }

    private AgentRunState state(boolean vision) {
        var state = AgentRunState.syncBuilder("私密测试请求", 1).build();
        if (vision) state.addHistoryEntry(exchange("image", true));
        return state;
    }

    private AgentModel.ToolExchange exchange(String id, boolean vision) {
        return new AgentModel.ToolExchange(new AgentModel.ToolCall(id, vision ? "get_post_images" : "read_post",
                mapper.createObjectNode()), observation(vision));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsInvalidDecisionsBeforeAnyToolOrAnswer(boolean vision) {
        var invalid = new ArrayList<JsonNode>();
        for (String args : Arrays.asList(null, "", " ", "null", "[]", "true", "3", "\"x\"", "{", "{} {}",
                "{\"a\":1,\"a\":2}", "{\"nested\":{\"a\":1,\"a\":2}}")) {
            invalid.add(action("id", "read_post", args));
        }
        for (String id : Arrays.asList(null, "", " ", "x".repeat(129))) invalid.add(action(id, "read_post", "{}"));
        invalid.add(action("ok", " ", "{}"));
        var valid = action("id", "read_post", "{}");
        for (String field : List.of("function", "id", "type", "arguments", "multiple", "stop", "length")) {
            var copy = valid.deepCopy();
            var call = (ObjectNode) copy.at("/choices/0/message/tool_calls/0");
            switch (field) {
                case "function", "id" -> call.remove(field);
                case "type" -> call.put("type", "other");
                case "arguments" -> ((ObjectNode) call.get("function")).putObject("arguments");
                case "multiple" -> ((com.fasterxml.jackson.databind.node.ArrayNode) copy.at("/choices/0/message/tool_calls"))
                        .add(call.deepCopy().put("id", "other"));
                default -> ((ObjectNode) copy.at("/choices/0")).put("finish_reason", field);
            }
            invalid.add(copy);
        }
        invalid.add(response("length", "残缺"));
        invalid.add(response("unknown", "回答"));
        invalid.add(response("stop", " "));
        invalid.add(response("tool_calls", "回答"));
        var empty = response("tool_calls", "回答");
        ((ObjectNode) empty.at("/choices/0/message")).putArray("tool_calls");
        invalid.add(empty);
        invalid.add(mapper.createObjectNode().set("choices", mapper.createArrayNode().addNull()));
        var missing = response("stop", "回答");
        ((ObjectNode) missing.at("/choices/0")).putNull("message");
        invalid.add(missing);
        invalid.forEach(this::expect);
        for (var item : invalid) {
            var state = state(vision);
            assertThatIllegalStateException().as(item.toString()).isThrownBy(() -> loop.step(state))
                    .withMessage("length".equals(item.at("/choices/0/finish_reason").asText())
                            ? "模型输出被截断" : "模型返回了无效的 Agent 决策");
            assertThat(state.decisionCount()).isZero();
            assertThat(state.businessToolCallCount()).isZero();
            assertThat(state.answer()).isNull();
        }
        verify(registry, never()).invoke(any(), any(), any());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyVisionFallsBackForFilterEmptyChoicesAndUpstreamErrors(boolean vision) {
        expect(response("content_filter", "过滤"));
        expect(mapper.createObjectNode().set("choices", mapper.createArrayNode()));
        server.expect(requestTo("https://deepseek.test/chat/completions")).andRespond(withServerError());
        for (int i = 0; i < 3; i++) {
            if (vision) assertThat(loop.run(state(true)).answer()).contains("无法确认图片内容");
            else assertThatIllegalStateException().isThrownBy(() -> loop.run(state(false)));
        }
        verify(registry, never()).invoke(any(), any(), any());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendWith(OutputCaptureExtension.class)
    void preservesUsageAndTreatsFlatJsonAsPlainAnswer(boolean vision, CapturedOutput logs) {
        String text = "{\"type\":\"action\",\"tool\":\"read_post\",\"postId\":\"1\"}";
        for (int i = 0; i < 6; i++) {
            var result = response("stop", text);
            if (i < 5) {
                var usage = result.putObject("usage").put("prompt_tokens", 123).put("completion_tokens", 12);
                if (i == 0 || i == 1 || i == 3) usage.put("prompt_cache_hit_tokens", i == 3 ? 0 : 45);
                if (i >= 1 && i <= 3) usage.putObject("prompt_tokens_details").put("cached_tokens", 27);
            }
            expect(result);
        }
        for (Integer hit : Arrays.asList(45, 45, 27, 0, null, null)) {
            assertThat(loop.run(state(vision)).answer()).isEqualTo(text);
            var completed = events.stream().filter(e -> e.type() == AgentTraceEvent.Type.MODEL_COMPLETED).toList();
            var event = completed.getLast();
            assertThat(event.promptTokens()).isEqualTo(completed.size() == 6 ? null : 123);
            assertThat(event.completionTokens()).isEqualTo(completed.size() == 6 ? null : 12);
            assertThat(event.cachedPromptTokens()).isEqualTo(hit);
            new LoggingAgentTracer().record(event);
        }
        assertThat(logs.getOut()).contains("promptTokens=123 completionTokens=12 cachedPromptTokens=0")
                .doesNotContain("cachedPromptTokens=null", "私密测试请求", "test-secret", "read_post");
        verify(registry, never()).invoke(any(), any(), any());
        server.verify();
    }

    @Test
    void stablePrefixAcrossLoadsBusinessCallsVisionAndFinalOnly() throws Exception {
        var skills = SkillRegistry.of(List.of(
                new SkillDefinition("post", "图文", List.of("get_post_images", "read_post"), "图文说明"),
                new SkillDefinition("body", "正文", List.of("read_post"), "正文说明"),
                new SkillDefinition("extra", "额外", List.of("read_post"), "额外说明")), Set.of("read_skill"));
        when(registry.definitions()).thenReturn(List.of(new ToolDefinition("read_skill", "加载", List.of()),
                new ToolDefinition("read_post", "读取", List.of()), new ToolDefinition("get_post_images", "图片", List.of())));
        when(registry.invoke(any(), any(), any())).thenAnswer(invocation -> Optional.of(new ToolResult.Completed(
                observation("get_post_images".equals(invocation.getArgument(0))))));
        var builder = AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(ContextBudgetProperties.defaults(), projector)).skills(skills).build();
        expect(action("load1", "read_skill", "{\"skill\":\"post\"}"));
        expect(action("load2", "read_skill", "{\"skill\":\"body\"}"));
        expect(action("first", "read_post", "{}"));
        expect(action("picture", "get_post_images", "{}"));
        var visual = action("last", "read_post", " {  } ");
        ((ObjectNode) visual.at("/choices/0/message/tool_calls/0")).remove("type");
        visual.putObject("usage").put("prompt_cache_hit_tokens", 18);
        expect(visual);
        expect(response("stop", "已完成"));
        var state = state(false);
        assertThat(loop(builder).run(state).answer()).isEqualTo("已完成");
        server.verify();
        assertThat(requests).hasSize(6);
        assertThat(events).filteredOn(e -> e.type() == AgentTraceEvent.Type.MODEL_COMPLETED)
                .extracting(AgentTraceEvent::cachedPromptTokens).containsExactly(null, null, null, null, 18, null);
        var first = requests.getFirst().at("/messages/0");
        assertThat(first.path("content").asText()).contains("extra", "body", "post").doesNotContain("图文说明");
        long common = 0;
        long previousBytes = 0;
        for (int i = 0; i < requests.size(); i++) {
            var body = requests.get(i);
            var messages = body.get("messages");
            assertThat(messages.get(0).toString()).isEqualTo(first.toString());
            assertThat(messages.findValuesAsText("role")).filteredOn("system"::equals).hasSize(1);
            var tail = mapper.readTree(messages.get(messages.size() - 1).get("content").asText());
            assertThat(tail.path("type").textValue()).isEqualTo("runtime_context");
            assertThat(tail.at("/runtime_state/step").intValue()).isEqualTo(i + 1);
            if (i >= 2) {
                assertThat(tail.at("/runtime_state/remainingSkillLoads").intValue()).isZero();
                assertThat(tail.get("activated_skills").toString()).isEqualTo("[\"post\",\"body\"]");
                assertThat(tail.at("/active_skill_guides/0/trust").asText()).isEqualTo("CAPABILITY");
            }
            if (i < 5) assertThat(body.required("tool_choice").asText()).isEqualTo("auto");
            else assertThat(body.has("tools") || body.has("tool_choice")).isFalse();
            if (i > 0) {
                var previous = requests.get(i - 1).get("messages");
                for (int j = 0; j < previous.size() - 1; j++) previousBytes += bytes(previous.get(j));
                common += prefixBytes(previous, messages);
                assertThat(common).isEqualTo(previousBytes);
                // 旧布局的运行状态随轮次写入首条系统消息。
                assertThat(prefixBytes(oldLayout(previous), oldLayout(messages))).isZero();
            }
        }
        System.out.printf("Stage5 system=%d bytes, common=%d/%d bytes, old=0%%, new=100%%%n",
                bytes(first), common, previousBytes);
        for (int i : List.of(3, 4)) {
            assertThat(requests.get(i).required("tools").toString()).isEqualTo(requests.get(2).required("tools").toString());
        }
        var messages = requests.getLast().get("messages");
        assertThat(messages.toString()).doesNotContain("中间说明");
        assertThat(messages.findValuesAsText("role")).containsExactly("system", "user", "assistant", "tool",
                "assistant", "tool", "assistant", "tool", "assistant", "tool", "user", "assistant", "tool", "user");
        assertThat(messages.at("/10/content/2/image_url/url").asText()).isEqualTo("https://test/7");
        assertThat(messages.at("/10/content/0/text").asText()).contains("picture", "tool_image_attachments");
        var ids = List.of("load1", "load2", "first", "picture", "last");
        for (int i = 0; i < ids.size(); i++) {
            int index = i == 4 ? 11 : 2 + i * 2;
            assertThat(messages.get(index).at("/tool_calls/0/id").asText()).isEqualTo(ids.get(i));
            assertThat(messages.get(index).required("content").isNull()).isTrue();
            assertThat(messages.get(index + 1).required("tool_call_id").asText()).isEqualTo(ids.get(i));
            assertThat(messages.get(index + 1).required("content").isTextual()).isTrue();
        }
    }

    private JsonNode oldLayout(JsonNode messages) throws Exception {
        var tail = mapper.readTree(messages.get(messages.size() - 1).get("content").asText());
        var old = messages.deepCopy();
        ((ObjectNode) old.get(0)).put("content", messages.at("/0/content").asText() + tail.required("runtime_state"));
        return old;
    }

    private static int bytes(JsonNode node) {
        return node.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static long prefixBytes(JsonNode left, JsonNode right) {
        long count = 0;
        for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            if (!left.get(i).toString().equals(right.get(i).toString())) break;
            count += bytes(left.get(i));
        }
        return count;
    }

    @Test
    void pruningRemovesOnlyAttachmentsAndPreservesEarlierWirePrefix() {
        var state = state(false);
        state.addHistoryEntry(exchange("prefix", false));
        state.addHistoryEntry(exchange("picture", true));
        var builder = AgentContextBuilder.builder(registry).build();
        var before = builder.build(state);
        state.addHistoryEntry(exchange("latest", false));
        var tight = AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(
                new ContextBudgetProperties(60000, 1, 40000, 30000, 500, 0, 0, 100), projector)).build();
        var after = tight.build(state);
        assertThat(after.budgetSummary().pruningReasons()).contains("PRUNE_HISTORICAL_IMAGES");
        assertThat(after.imageCount()).isZero();
        expect(response("stop", "图文"));
        expect(response("stop", "纯文本"));
        model.decide(before);
        model.decide(after);
        server.verify();
        var vision = requests.getFirst().get("messages");
        var text = requests.getLast().get("messages");
        assertThat(vision.toString()).contains("tool_image_attachments");
        assertThat(text.toString()).doesNotContain("image_url", "tool_image_attachments");
        for (int i = 0; i <= 4; i++) assertThat(text.get(i).toString()).isEqualTo(vision.get(i).toString());
        assertThat(text.findValuesAsText("tool_call_id")).containsExactly("prefix", "picture", "latest");
        assertThat(text.findValuesAsText("id")).containsExactly("prefix", "picture", "latest");
        assertThat(text.at("/5/content").asText()).contains("imagesOmitted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restoresPendingAndHistoricalIdsAcrossCheckpointVersions(boolean legacy) throws Exception {
        var state = state(false);
        var task = UUID.randomUUID();
        state.addHistoryEntry(exchange("original", false));
        state.addHistoryEntry(new AgentModel.UserGuidance("补充"));
        for (int i = 0; i < 2; i++) {
            state.incrementDecisionCount();
            state.incrementBusinessToolCallCount();
        }
        state.suspend(new AgentModel.ToolCall("pending", "generate_feedback_report", mapper.createObjectNode()), task);
        JsonNode json = mapper.valueToTree(state.checkpoint());
        if (legacy) {
            ((ObjectNode) json).remove(List.of("businessToolCallCount", "skillLoadCount"));
            ((ObjectNode) json.at("/history/0/toolCall")).remove("callId");
            ((ObjectNode) json.at("/pendingToolCall/call")).remove("callId");
        }
        var checkpoint = mapper.readValue(json.toString(), AgentCheckpoint.class);
        assertThat(checkpoint.pendingToolCall().call().callId()).isEqualTo(legacy ? null : "pending");
        var restored = AgentRunState.restoreBuilder(state.runId(), 1, state.message(),
                AgentRunState.Status.WAITING_TASK, 2, 1, checkpoint, AgentRunState.Mode.ASYNC).build();
        restored.applyTaskResult(task, observation(false));
        var context = AgentContextBuilder.builder(registry).build().build(restored);
        expect(response("stop", "完成"));
        model.decide(context);
        server.verify();
        var messages = requests.getFirst().get("messages");
        var ids = legacy ? List.of("legacy_call_01", "legacy_call_02") : List.of("original", "pending");
        assertThat(messages.findValuesAsText("id")).isEqualTo(ids);
        assertThat(messages.findValuesAsText("tool_call_id")).isEqualTo(ids);
    }

    @Test
    void reservesAllRealIdsAndRejectsDuplicates() {
        var state = state(false);
        state.addHistoryEntry(exchange(null, false));
        state.addHistoryEntry(exchange("legacy_call_01", false));
        state.addHistoryEntry(exchange("legacy_call_01_1", false));
        var builder = AgentContextBuilder.builder(registry).build();
        for (int i = 0; i < 2; i++) {
            assertThat(projector.project(builder.build(state)).input().findValuesAsText("tool_call_id"))
                    .containsExactly("legacy_call_01_2", "legacy_call_01", "legacy_call_01_1");
        }
        state.addHistoryEntry(exchange("legacy_call_01", false));
        assertThatIllegalArgumentException().isThrownBy(() -> builder.build(state)).withMessage("历史工具调用 ID 重复");
    }

    @Test
    void dedupPreservesBothSupplierIdsThroughHttp() {
        var state = state(false);
        for (String id : List.of("a", "b")) {
            var exchange = exchange(id, false);
            exchange.observation().data().put("content", "正文".repeat(500));
            state.addHistoryEntry(exchange);
        }
        var tight = AgentContextBuilder.builder(registry)
                .budgetManager(new ContextBudgetManager(
                new ContextBudgetProperties(60000, 1, 40000, 4000, 500, 20, 100, 100), projector)).build();
        var compact = tight.build(state);
        assertThat(compact.budgetSummary().pruningReasons()).containsExactly("DEDUP_TOOL_RESULTS");
        expect(response("stop", "完成"));
        model.decide(compact);
        server.verify();
        var messages = requests.getFirst().get("messages");
        assertThat(messages.findValuesAsText("id")).containsExactly("a", "b");
        assertThat(messages.findValuesAsText("tool_call_id")).containsExactly("a", "b");
        assertThat(messages.at("/3/content").asText()).contains("duplicateOf", "result_02");
        assertThat(messages.at("/5/content").asText()).contains("正文".repeat(500));
    }

    @Test
    void finalOnlyRejectsUnauthorizedCallOrStopsAtExhaustedBudget() {
        expect(action("id", "read_post", "{}"));
        expect(action("id", "read_post", "{}"));
        var blocked = AgentRunState.syncBuilder("问题", 1).allowedTools(Set.of()).build();
        assertThatIllegalStateException().isThrownBy(() -> loop.step(blocked)).withMessage("模型返回了无效的 Agent 决策");
        var exhausted = state(false);
        for (int i = 0; i < 3; i++) {
            exhausted.incrementDecisionCount();
            exhausted.incrementBusinessToolCallCount();
        }
        assertThat(loop.run(exhausted).status()).isEqualTo("step_limit");
        for (var body : requests) {
            assertThat(body.has("tools") || body.has("tool_choice")).isFalse();
            assertThat(body.at("/messages/2/content").asText()).contains("FINAL_ONLY");
        }
        verify(registry, never()).invoke(any(), any(), any());
        server.verify();
    }

    @Test
    void validatesSchemaAndCallIds() {
        for (var item : Arrays.asList(null, "", "object", "array", "float")) {
            assertThatIllegalArgumentException().isThrownBy(() -> new ToolParameter("p", "array", "", true, item));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new ToolParameter("p", "array", "", true));
        assertThatIllegalArgumentException().isThrownBy(() -> new ToolParameter("p", "object", "", true, "string"));
        assertThatIllegalArgumentException().isThrownBy(() -> new ToolParameter("p", "float", "", true));
        for (String id : List.of(" ", "a".repeat(129))) {
            assertThatIllegalArgumentException().isThrownBy(() -> exchange(id, false));
        }
        assertThat(exchange("a".repeat(128), false).toolCall().callId()).hasSize(128);
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.conversation.ConversationHistory;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.storage.config.OssProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ToolObservationTest {
    private static final String REPORT = "generate_feedback_report";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<ReferencedResource> refs = List.of(new ReferencedResource(17, AccessScope.PUBLIC_POST, null));
    private final List<PostImagesTool.Image> images = List.of(new PostImagesTool.Image(1, "https://img.test/1"));

    private ToolRegistry.Observation invoke(AgentTool<?, ?> tool, ObjectNode args, ToolInvocationContext context) {
        var registry = new ToolRegistry(List.of(tool), mapper);
        return ((ToolResult.Completed) registry.invoke(tool.definition().name(), args, context).orElseThrow()).observation();
    }

    private ObjectNode json(String text) throws Exception {
        return (ObjectNode) mapper.readTree(text);
    }

    @Test
    void imagesRemainSeparateFromPayload() throws Exception {
        var tool = spy(new PostImagesTool(mock(), mapper, new OssProperties()));
        doReturn(Optional.empty()).when(tool).authorizationRejection(any(), any());
        doReturn(new PostImagesTool.Observation("17", "ok", "图", 1, List.of(1), List.of(), images))
                .when(tool).execute(any(), any());
        var result = invoke(tool, mapper.createObjectNode().put("postId", "17"),
                ToolInvocationContext.builder(1, true).build());
        assertThat(result).isEqualTo(new ToolRegistry.Observation(json("""
                {"tool":"get_post_images","postId":"17","status":"ok","detail":"图","totalImages":1,
                 "availableIndexes":[1],"unavailableIndexes":[]}
                """), images, null, false, List.of()));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 3_000_000_000L})
    void historyChecksAuthorizationAgainAndKeepsReferencesOutsidePayload(long seq) throws Exception {
        var access = mock(ConversationHistory.Access.class);
        var context = ToolInvocationContext.builder(1, true).historyAccess(access).build();
        when(access.permits(1, null)).thenReturn(true, true, true, false);
        when(access.scan(Long.MAX_VALUE)).thenReturn(List.of(
                new ConversationHistory.Message(seq, null, "USER", "原文", refs, null, false)));
        var tool = new ReadHistoryTool(mapper);
        var expected = mapper.createObjectNode().put("tool", "read_history").put("status", "ok");
        expected.putArray("items").addObject().put("seq", seq).put("role", "USER")
                .put("content", "原文").put("truncated", false);
        expected.put("hasMore", seq > 1);
        if (seq > 1) expected.put("nextBeforeSeq", seq);
        else expected.putNull("nextBeforeSeq");
        assertThat(invoke(tool, mapper.createObjectNode(), context))
                .isEqualTo(new ToolRegistry.Observation(expected, List.of(), null, false, refs));
        assertThat(invoke(tool, mapper.createObjectNode(), context)).isEqualTo(new ToolRegistry.Observation(json("""
                {"tool":"read_history","status":"unavailable","items":[],"nextBeforeSeq":null,"hasMore":false}
                """), List.of(), null, true, List.of()));
    }

    @Test
    void resultDistinguishesInvalidCursorFromAccessLossAndInitialDenial() throws Exception {
        var evidence = mock(RunEvidenceAccess.class);
        var context = ToolInvocationContext.builder(1, true).evidenceAccess(evidence).build();
        var stored = Optional.of(new RunEvidenceAccess.StoredResult("result_01", "read_post", "{}", 2, List.of()));
        when(evidence.find(1, null, "result_01")).thenReturn(stored).thenReturn(stored)
                .thenReturn(stored).thenReturn(Optional.empty());
        when(evidence.references("result_01")).thenReturn(refs);
        var args = mapper.createObjectNode().put("resultId", "result_01").put("cursor",
                Base64.getUrlEncoder().withoutPadding().encodeToString("result_01:2".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        var tool = new ReadResultTool();
        var data = json("""
                {"tool":"read_result","status":"invalid_cursor","resultId":"result_01","sourceTool":null,"content":null,
                 "startOffset":null,"endOffset":null,"totalCodePoints":null,"nextCursor":null,"availableImageIndexes":[]}
                """);
        assertThat(invoke(tool, args, context)).isEqualTo(new ToolRegistry.Observation(data, List.of(), null, false, refs));
        var unavailable = data.deepCopy().put("status", "unavailable");
        assertThat(invoke(tool, args, context)).isEqualTo(new ToolRegistry.Observation(unavailable, List.of(), null, true, refs));
        assertThat(invoke(tool, args, context)).isEqualTo(new ToolRegistry.Observation(unavailable, List.of(), null, true, List.of()));
        verify(evidence, times(2)).references("result_01");
    }

    private GenerateFeedbackReportTool report() {
        return new GenerateFeedbackReportTool(mock(), mock(), mock(), mock(), mock(), mock(), mapper);
    }

    private AgentModel.ToolExchange previous(String status, String report, boolean denied) {
        var args = mapper.createObjectNode().put("postId", "17").put("focus", "旧要求");
        var data = mapper.createObjectNode().put("tool", REPORT).put("postId", "17").put("status", status).put("report", report);
        return new AgentModel.ToolExchange(new AgentModel.ToolCall(REPORT, args),
                new ToolRegistry.Observation(data, images, report, denied, refs));
    }

    @Test
    void reusesFirstAuthorizedSuccessWithDifferentFocusAndCopiesData() {
        var report = spy(report());
        doReturn(Optional.empty()).when(report).authorizationRejection(any(), any());
        var registry = new ToolRegistry(List.of(report), mapper);
        var first = previous("degraded", "第一份", false);
        var args = mapper.createObjectNode().put("postId", "17").put("focus", "新要求");
        var result = (ToolResult.Completed) registry.invoke(REPORT, args,
                ToolInvocationContext.builder(1, true).mode(AgentRunState.Mode.ASYNC).build(),
                List.of(previous("ok", "拒绝", true), previous("unavailable", "不可用", false),
                        first, previous("ok", "第二份", false))).orElseThrow();
        assertThat(result.observation()).isEqualTo(new ToolRegistry.Observation(
                first.observation().data(), images, null, false, List.of()));
        assertThat(result.observation().data()).isNotSameAs(first.observation().data());
        verify(report, never()).execute(any(), any());
    }

    @Test
    void restoresUnavailableReportAndNormalizesNumericIds() throws Exception {
        var registry = new ToolRegistry(List.of(report()), mapper);
        var raw = json("""
                {"postId":"9999999999999999999","status":"unavailable","report":"无权限","commentIds":[1,"2"]}
                """);
        var expected = raw.deepCopy().put("tool", REPORT);
        expected.putArray("commentIds").add("1").add("2");
        assertThat(registry.restoreBackgroundResult(REPORT, raw).observation())
                .isEqualTo(new ToolRegistry.Observation(expected, List.of(), "无权限", true, List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "1", "{}", "[null]", "[0]", "[\"01\"]", "[\"-1\"]", "[1.5]"})
    void rejectsMalformedCommentIds(String value) throws Exception {
        var registry = new ToolRegistry(List.of(report()), mapper);
        var raw = mapper.createObjectNode().put("postId", "17").put("status", "ok").put("report", "报告");
        raw.set("commentIds", mapper.readTree(value));
        assertThatIllegalArgumentException().isThrownBy(() -> registry.restoreBackgroundResult(REPORT, raw))
                .withMessage("Agent 后台工具结果无效");
    }

    @Test
    void rejectsNullUnsupportedAndUnknownStatus() {
        var registry = new ToolRegistry(List.of(report(), new ReadResultTool()), mapper);
        var raw = mapper.createObjectNode().put("postId", "17").put("status", "bad").put("report", "报告");
        assertThatIllegalArgumentException().isThrownBy(() -> registry.restoreBackgroundResult(REPORT, null));
        assertThatIllegalArgumentException().isThrownBy(() -> registry.restoreBackgroundResult(REPORT, raw));
        assertThatIllegalArgumentException().isThrownBy(() -> registry.restoreBackgroundResult("read_result", raw));
    }

    private record Scalar(@JsonValue String value) {}

    @Test
    void validatesJsonObjectBeforeImagesAndTerminalAnswer() {
        var tool = new AgentTool<ObjectNode, Scalar>() {
            public ToolDefinition definition() { return new ToolDefinition("scalar", "测试", List.of()); }
            public Optional<ObjectNode> parseArguments(ObjectNode raw) { return Optional.of(raw); }
            public Optional<Scalar> authorizationRejection(ObjectNode args, ToolInvocationContext context) {
                return Optional.empty();
            }
            public Scalar execute(ObjectNode args, ToolInvocationContext context) { return new Scalar("text"); }
            public List<PostImagesTool.Image> extractImages(Scalar observation) { throw new AssertionError(); }
            public String terminalAnswer(Scalar observation) { throw new AssertionError(); }
        };
        assertThatIllegalStateException().isThrownBy(() ->
                invoke(tool, mapper.createObjectNode(), ToolInvocationContext.builder(1, true).build()))
                .withMessage("Agent 工具必须返回对象观察结果");
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.model.AgentCompletionClient;
import com.tongji.knowpost.comment.PostCommentService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GenerateFeedbackReportToolTest {
    private static final long POST_ID = 123L;
    private static final long USER_ID = 91L;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KnowPostMapper posts = mock(KnowPostMapper.class);
    private final ReadPostTool readPost = mock(ReadPostTool.class);
    private final PostImagesTool postImages = mock(PostImagesTool.class);
    private final PostCommentService comments = mock(PostCommentService.class);
    private final GetPostMetricsTool metrics = mock(GetPostMetricsTool.class);
    private final AgentCompletionClient completionClient = mock(AgentCompletionClient.class);
    private final GenerateFeedbackReportTool tool = new GenerateFeedbackReportTool(
            posts, readPost, postImages, comments, metrics, completionClient, objectMapper);
    private final ToolInvocationContext context = ToolInvocationContext.builder(USER_ID, true).build();

    @BeforeEach
    void setUp() {
        when(posts.findById(POST_ID)).thenReturn(KnowPost.builder().id(POST_ID).creatorId(USER_ID)
                .title("周末路线").status("published").visible("public").build());
        when(readPost.execute(any(), eq(context))).thenReturn(
                new ReadPostTool.Observation("123", "ok", "周末路线", "正文原句：从北门出发。", 0, 14, null));
        when(postImages.execute(any(), eq(context))).thenReturn(
                new PostImagesTool.Observation("123", "ok", "读取成功", 1, List.of(1), List.of(),
                        List.of(new PostImagesTool.Image(1, "https://images.test/1.jpg"))));
        when(comments.list(any())).thenReturn(Optional.of(new PostCommentService.Page(List.of(), null)));
        when(metrics.execute(any(), eq(context))).thenReturn(new GetPostMetricsTool.Observation(
                List.of(new GetPostMetricsTool.Item("123", "ok", 8L, 3L))));
    }

    @Test
    void includesAnalyzedCommentsEvenWithoutCitations() {
        when(comments.list(any())).thenReturn(Optional.of(new PostCommentService.Page(List.of(
                new PostCommentService.Comment("7","评论一","date"),
                new PostCommentService.Comment("8","评论二","date")),null)));
        when(completionClient.completeFeedbackReport(any(),any(),any())).thenReturn(
                new AgentCompletionClient.FeedbackCompletion("""
                        {"topics":[],"suggestions":[],"drafts":[]}
                        """, true), new AgentCompletionClient.FeedbackCompletion("invalid",true));
        var registry = new ToolRegistry(List.of(tool),objectMapper);
        for (String status : List.of("ok","degraded")) {
            var report = tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID,null),context);
            assertThat(report.status()).isEqualTo(status);
            assertThat(report.commentIds()).containsExactly("7","8");
            var result = registry.restoreBackgroundResult("generate_feedback_report",objectMapper.valueToTree(report));
            assertThat(result.observation().data().path("commentIds")).isEqualTo(objectMapper.valueToTree(List.of("7","8")));
        }
    }

    @Test
    void acceptsPositiveStringPostIdAndOptionalBoundedFocusOnly() {
        ObjectNode valid = objectMapper.createObjectNode().put("postId", "123").put("focus", "  路线清晰度  ");
        assertThat(tool.parseArguments(valid)).contains(new GenerateFeedbackReportTool.Arguments(POST_ID, "路线清晰度"));

        assertThat(tool.parseArguments(null)).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", 123))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "0"))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "9223372036854775808")))
                .isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "123").put("focus", " ")))
                .isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "123").put("extra", true)))
                .isEmpty();
        verifyNoInteractions(posts, readPost, postImages, comments, metrics, completionClient);
    }

    @Test
    void rejectsOtherOwnersAndNonPublicPostsBeforeReadingReportSources() {
        when(posts.findById(POST_ID)).thenReturn(KnowPost.builder().id(POST_ID).creatorId(USER_ID + 1)
                .status("published").visible("public").build());
        var rejection = tool.authorizationRejection(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context);

        assertThat(rejection).contains(new GenerateFeedbackReportTool.Observation(
                "123", "unavailable", "帖子不存在或不符合报告读取权限。"));
        tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context);
        verifyNoInteractions(readPost, postImages, comments, metrics, completionClient);

        when(posts.findById(POST_ID)).thenReturn(KnowPost.builder().id(POST_ID).creatorId(USER_ID)
                .status("published").visible("private").build());
        assertThat(tool.authorizationRejection(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context))
                .isPresent();
    }

    @Test
    void generatesBodyAndImageAdviceEvenWhenThereAreNoComments() {
        when(completionClient.completeFeedbackReport(any(), any(), eq(context.deadline()))).thenReturn(
                new AgentCompletionClient.FeedbackCompletion("""
                        {"topics":[],"suggestions":[
                          {"text":"补充出发时间","bodyQuote":"正文原句：从北门出发。"},
                          {"text":"说明图中入口","imageIndex":1}],"drafts":[]}
                        """, true));

        var report = tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID, "路线清晰度"), context);

        assertThat(report.status()).isEqualTo("ok");
        assertThat(report.report()).contains("关注方向：路线清晰度", "读取 0 条", "正文依据：",
                "正文原句：从北门出发。", "图片依据：原图 1")
                .doesNotContain("高频反馈\n-", "回复 commentId");
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(completionClient).completeFeedbackReport(prompt.capture(), eq(List.of(
                new PostImagesTool.Image(1, "https://images.test/1.jpg"))), eq(context.deadline()));
        assertThat(prompt.getValue()).contains("路线清晰度", "\"comments\":[]");
    }

    @Test
    void keepsSourceSummaryWhenReportRequestTimesOut() {
        when(completionClient.completeFeedbackReport(any(), any(), eq(context.deadline())))
                .thenThrow(new org.springframework.web.client.RestClientException("请求超时",
                        new java.net.http.HttpTimeoutException("timeout")));

        var result = tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context);

        assertThat(result.status()).isEqualTo("degraded");
        assertThat(result.report()).contains("点赞 8", "模型未能返回可用的结构化报告");
    }

    @Test
    void stillReportsSourceCoverageWhenModelReturnsNoReportForAnEmptyThread() {
        when(completionClient.completeFeedbackReport(any(), any(), eq(context.deadline())))
                .thenReturn(new AgentCompletionClient.FeedbackCompletion(null, false));

        var result = tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context);

        assertThat(result.status()).isEqualTo("degraded");
        assertThat(result.report()).contains("读取 0 条", "点赞 8", "模型未能返回可用的结构化报告")
                .doesNotContain("### 回复草稿");
    }

    @Test
    void keepsOnlyCitationsAndDraftsBoundToReturnedCommentIdsAndVerifiedEvidence() {
        when(comments.list(any())).thenReturn(Optional.of(new PostCommentService.Page(List.of(
                new PostCommentService.Comment("comment-1", "希望标清入口", "2026-12-01T10:00:00"),
                new PostCommentService.Comment("comment-2", "入口位置不明显", "2026-12-01T11:00:00")), null)));
        when(completionClient.completeFeedbackReport(any(), any(), eq(context.deadline()))).thenReturn(
                new AgentCompletionClient.FeedbackCompletion("""
                        {"topics":[{"title":"入口信息","commentIds":["comment-1","unknown-99","comment-2"]}],
                         "suggestions":[{"text":"有效建议","bodyQuote":"正文原句：从北门出发。"},
                                        {"text":"伪造引文","bodyQuote":"正文里没有这句话"},
                                        {"text":"伪造图片","imageIndex":9}],
                         "drafts":[{"commentId":"unknown-99","text":"不该显示"},
                                   {"commentId":"comment-2","text":"感谢提醒"}]}
                        """, true));

        var report = tool.execute(new GenerateFeedbackReportTool.Arguments(POST_ID, null), context);

        assertThat(report.report()).contains("入口信息", "comment-1", "comment-2", "有效建议", "感谢提醒",
                        "未发布")
                .doesNotContain("unknown-99", "伪造引文", "伪造图片", "不该显示", "正文里没有这句话");
        verify(comments).list(any());
        verify(completionClient).completeFeedbackReport(any(), any(), eq(context.deadline()));
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.service.KnowPostService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UpdatePostMetadataToolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final KnowPostMapper knowPostMapper = mock(KnowPostMapper.class);
    private final KnowPostService knowPostService = mock(KnowPostService.class);
    private final UpdatePostMetadataTool tool = new UpdatePostMetadataTool(knowPostMapper, knowPostService);

    @Test
    void validatesArgumentsAndProtectsPostId() {
        assertThat(tool.requiresApproval()).isTrue();

        // 至少需要一个修改字段
        assertThat(tool.parseArguments(mapper.createObjectNode().put("postId", "101"))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("postId", "abc").put("title", "x"))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("postId", "101").put("description", "字".repeat(51)))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("postId", "101").put("isTop", "true"))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("postId", "101").put("title", "x").put("unknown", 1))).isEmpty();

        ObjectNode raw = mapper.createObjectNode().put("postId", "101").put("title", "新标题").put("isTop", true);
        var orig = tool.parseArguments(raw).orElseThrow();
        var samePost = tool.parseArguments(mapper.createObjectNode().put("postId", "101").put("title", "调整后标题")).orElseThrow();
        var otherPost = tool.parseArguments(mapper.createObjectNode().put("postId", "202").put("title", "调整后标题")).orElseThrow();
        assertThat(tool.allowsArgumentModification(orig, samePost)).isTrue();
        assertThat(tool.allowsArgumentModification(orig, otherPost)).isFalse();
    }

    @Test
    void rejectsNonOwnerOrDeletedPost() {
        var args = new UpdatePostMetadataTool.Arguments(101L, "新标题", null, null, null, null);
        var ctx = ToolInvocationContext.builder(10L, true).build();

        when(knowPostMapper.findById(101L)).thenReturn(null);
        assertThat(tool.authorizationRejection(args, ctx)).isPresent();

        KnowPost others = KnowPost.builder().id(101L).creatorId(99L).status("published").build();
        when(knowPostMapper.findById(101L)).thenReturn(others);
        assertThat(tool.authorizationRejection(args, ctx)).isPresent();

        KnowPost deleted = KnowPost.builder().id(101L).creatorId(10L).status("deleted").build();
        when(knowPostMapper.findById(101L)).thenReturn(deleted);
        assertThat(tool.authorizationRejection(args, ctx)).isPresent();

        KnowPost mine = KnowPost.builder().id(101L).creatorId(10L).status("draft").build();
        when(knowPostMapper.findById(101L)).thenReturn(mine);
        assertThat(tool.authorizationRejection(args, ctx)).isEmpty();
    }

    @Test
    void buildsFieldDiffPreviewAndExecutesUpdate() {
        KnowPost current = KnowPost.builder()
                .id(101L)
                .creatorId(10L)
                .status("published")
                .title("旧标题")
                .description("旧摘要")
                .tags("[\"Java\"]")
                .visible("private")
                .isTop(false)
                .build();
        when(knowPostMapper.findById(101L)).thenReturn(current);

        var args = new UpdatePostMetadataTool.Arguments(101L, "新标题", "旧摘要", List.of("Java", "Agent"), "public", true);
        var ctx = ToolInvocationContext.builder(10L, true).build();
        var preview = tool.approvalPreview(args, ctx, mapper);
        assertThat(preview.path("postId").asText()).isEqualTo("101");
        assertThat(preview.at("/before/title").asText()).isEqualTo("旧标题");
        assertThat(preview.at("/after/title").asText()).isEqualTo("新标题");
        assertThat(preview.at("/before/description").asText()).isEqualTo("旧摘要");
        // description 未变化，不出现在 changes 中
        var changes = preview.path("changes");
        assertThat(changes).hasSize(4);

        var obs = tool.execute(args, ctx);
        assertThat(obs.status()).isEqualTo("ok");
        assertThat(obs.postId()).isEqualTo("101");
        verify(knowPostService).updateMetadata(10L, 101L, "新标题", null, List.of("Java", "Agent"), null, "public", true, "旧摘要");
    }
}

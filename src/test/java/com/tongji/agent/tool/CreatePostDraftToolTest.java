package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.service.KnowPostService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CreatePostDraftToolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final KnowPostService knowPostService = mock(KnowPostService.class);
    private final CreatePostDraftTool tool = new CreatePostDraftTool(knowPostService);

    @Test
    void definitionRequiresApprovalAndValidatesArguments() {
        assertThat(tool.requiresApproval()).isTrue();
        assertThat(tool.definition().name()).isEqualTo("create_post_draft");

        ObjectNode valid = mapper.createObjectNode()
                .put("title", "  露营清单  ")
                .put("description", "周末轻量化露营装备整理")
                .put("visible", "public");
        valid.putArray("tags").add("露营").add(" 装备 ").add("露营");
        var parsed = tool.parseArguments(valid).orElseThrow();
        assertThat(parsed.title()).isEqualTo("露营清单");
        assertThat(parsed.description()).isEqualTo("周末轻量化露营装备整理");
        assertThat(parsed.tags()).containsExactly("露营", "装备");
        assertThat(parsed.visible()).isEqualTo("public");

        // 默认可见性为 private
        var minimal = tool.parseArguments(mapper.createObjectNode().put("title", "草稿")).orElseThrow();
        assertThat(minimal.visible()).isEqualTo("private");
        assertThat(minimal.description()).isNull();
        assertThat(minimal.tags()).isNull();

        // 边界拒绝
        assertThat(tool.parseArguments(mapper.createObjectNode())).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("title", " "))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("title", "标".repeat(257)))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("title", "t").put("description", "描".repeat(51)))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("title", "t").put("visible", "friends"))).isEmpty();
        assertThat(tool.parseArguments(mapper.createObjectNode().put("title", "t").put("extra", "x"))).isEmpty();

        ObjectNode tooManyTags = mapper.createObjectNode().put("title", "t");
        var tags = tooManyTags.putArray("tags");
        for (int i = 0; i < 11; i++) tags.add("tag" + i);
        assertThat(tool.parseArguments(tooManyTags)).isEmpty();
    }

    @Test
    void buildsPreviewAndExecutesDraftCreation() {
        var args = new CreatePostDraftTool.Arguments("新标题", "简要说明", List.of("咖啡", "生活"), "private");
        var ctx = ToolInvocationContext.builder(42L, true).build();
        assertThat(tool.authorizationRejection(args, ctx)).isEmpty();

        var preview = tool.approvalPreview(args, ctx, mapper);
        assertThat(preview.path("action").asText()).isEqualTo("create_post_draft");
        assertThat(preview.at("/after/title").asText()).isEqualTo("新标题");
        assertThat(preview.at("/after/status").asText()).isEqualTo("draft");
        assertThat(preview.at("/after/visible").asText()).isEqualTo("private");

        when(knowPostService.createDraft(42L)).thenReturn(9001L);
        var obs = tool.execute(args, ctx);
        assertThat(obs.status()).isEqualTo("ok");
        assertThat(obs.postId()).isEqualTo("9001");
        assertThat(obs.postStatus()).isEqualTo("draft");
        verify(knowPostService).createDraft(42L);
        verify(knowPostService).updateMetadata(42L, 9001L, "新标题", null, List.of("咖啡", "生活"), null, "private", false, "简要说明");
    }
}

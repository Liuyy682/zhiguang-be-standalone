package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.comment.PostCommentService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ListPostCommentsToolTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PostCommentService postCommentService = mock(PostCommentService.class);
    private final ListPostCommentsTool tool = new ListPostCommentsTool(postCommentService);

    @Test
    void parsesRequiredPostIdAndOptionalPaginationArguments() {
        String cursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("123:1764858000000:7".getBytes(StandardCharsets.US_ASCII));
        var arguments = tool.parseArguments(objectMapper.createObjectNode().put("postId", "123")
                .put("cursor", cursor).put("limit", 4)).orElseThrow();

        assertThat(arguments.postId()).isEqualTo("123");
        assertThat(arguments.request()).isNotNull();
    }

    @Test
    void rejectsInvalidAndExtraArgumentsBeforeQuerying() {
        assertThat(tool.parseArguments(null)).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode())).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", 123))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "0"))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "9223372036854775808")))
                .isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "123").put("cursor", 1)))
                .isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "123")
                .put("cursor", "not-a-valid-cursor"))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", "123").put("limit", 21)))
                .isEmpty();
        ObjectNode extra = objectMapper.createObjectNode().put("postId", "123").put("userId", "5");
        assertThat(tool.parseArguments(extra)).isEmpty();
        verifyNoInteractions(postCommentService);
    }

    @Test
    void reportsUnavailableWhenPostIsNotPubliclyReadable() {
        var arguments = tool.parseArguments(objectMapper.createObjectNode().put("postId", "123")).orElseThrow();
        when(postCommentService.list(arguments.request())).thenReturn(Optional.empty());

        var observation = tool.execute(arguments, ToolInvocationContext.builder(19L, true).build());

        assertThat(observation)
                .isEqualTo(new ListPostCommentsTool.Observation("123", "unavailable", List.of(), 0, null));
        verify(postCommentService).list(arguments.request());
    }
}

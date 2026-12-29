package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.storage.OssStorageService;
import com.tongji.storage.OssStorageService.PostContent;
import com.tongji.storage.OssStorageService.PostContentStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ReadPostToolTest {
    private static final String VERSION_1 = "a".repeat(64);
    private static final String VERSION_2 = "b".repeat(64);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KnowPostMapper knowPostMapper = mock(KnowPostMapper.class);
    private final OssStorageService storage = mock(OssStorageService.class);
    private final ReadPostTool tool = new ReadPostTool(knowPostMapper, storage);

    @Test
    void rejectsInvalidArgumentsBeforeQueryingThePost() {
        assertThat(tool.parseArguments(null)).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode())).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", 0))).isEmpty();
        assertThat(tool.parseArguments(args("9223372036854775808"))).isEmpty();
        assertThat(tool.parseArguments(args("1").put("extra", true))).isEmpty();
        assertThat(tool.parseArguments(args("1").put("cursor", 123))).isEmpty();
        assertThat(tool.parseArguments(args("1").put("cursor", "not-base64"))).isEmpty();
        verifyNoInteractions(knowPostMapper, storage);
    }

    @Test
    void readsUtf8ContentByUnicodeCodePointRangesAndIssuesBoundCursor() {
        String content = "🙂".repeat(8000) + "é尾";
        when(knowPostMapper.findById(9L)).thenReturn(post(9L, "published", "public", "posts/9/content.md"));
        when(storage.readPostContent("posts/9/content.md"))
                .thenReturn(new PostContent(PostContentStatus.OK, content, VERSION_1));

        var first = tool.execute(new ReadPostTool.Arguments(9L, null), ToolInvocationContext.builder(21L, true).build());
        assertThat(first.status()).isEqualTo("ok");
        assertThat(first.title()).isEqualTo("标题");
        assertThat(first.content()).isEqualTo("🙂".repeat(8000));
        assertThat(first.startOffset()).isZero();
        assertThat(first.endOffset()).isEqualTo(8000);
        assertThat(first.nextCursor()).isNotBlank();

        ObjectNode nextArgs = args("9").put("cursor", first.nextCursor());
        var parsed = tool.parseArguments(nextArgs).orElseThrow();
        var second = tool.execute(parsed, ToolInvocationContext.builder(21L, true).build());
        assertThat(second.content()).isEqualTo("é尾");
        assertThat(second.startOffset()).isEqualTo(8000);
        assertThat(second.endOffset()).isEqualTo(8003);
        assertThat(second.nextCursor()).isNull();
        assertThat(tool.parseArguments(args("10").put("cursor", first.nextCursor()))).isEmpty();
        verify(storage, times(2)).readPostContent("posts/9/content.md");
    }

    @ParameterizedTest
    @CsvSource({"99, draft, public, posts/1/content.md, unavailable",
            "99, published, private, posts/1/content.md, unavailable",
            "21, deleted, public, posts/1/content.md, unavailable",
            "21, published, public, https://example.test/posts/1/content, unavailable",
            "21, published, public, posts/6/content.txt, unavailable",
            "21, draft, private, , no_content"})
    void refusesUnreadablePostsAndInvalidObjectKeysBeforeStorageAccess(
            long ownerId, String status, String visible, String key, String expectedStatus) {
        when(knowPostMapper.findById(1L)).thenReturn(post(ownerId, status, visible, key));

        var result = tool.execute(new ReadPostTool.Arguments(1L, null), ToolInvocationContext.builder(21L, true).build());

        assertThat(result.status()).isEqualTo(expectedStatus);
        assertNullContent(result);
        verifyNoInteractions(storage);
    }

    @Test
    void rechecksVisibilityAndVersionOnEachPage() {
        when(knowPostMapper.findById(9L)).thenReturn(
                post(9L, "published", "public", "posts/9/content"),
                post(9L, "published", "private", "posts/9/content"));
        when(storage.readPostContent("posts/9/content")).thenReturn(
                new PostContent(PostContentStatus.OK, "原正文".repeat(3000), VERSION_1),
                new PostContent(PostContentStatus.OK, "正文已改", VERSION_2));
        var reader = ToolInvocationContext.builder(21L, true).build();
        var first = tool.execute(new ReadPostTool.Arguments(9L, null), reader);
        var cursorArgs = tool.parseArguments(args("9").put("cursor", first.nextCursor())).orElseThrow();

        var revoked = tool.execute(cursorArgs, reader);
        assertThat(revoked.status()).isEqualTo("unavailable");
        assertNullContent(revoked);
        verify(storage).readPostContent("posts/9/content");
        verifyNoMoreInteractions(storage);

        var changed = tool.execute(cursorArgs, ToolInvocationContext.builder(9L, true).build());
        assertThat(changed.status()).isEqualTo("content_changed");
        assertNullContent(changed);
    }

    @ParameterizedTest
    @CsvSource({"NO_CONTENT, no_content", "TOO_LARGE, too_large",
            "UNSUPPORTED_FORMAT, unsupported_format", "READ_FAILED, read_failed"})
    void reportsStorageOutcomesWithNullContentFields(PostContentStatus storageStatus, String expectedStatus) {
        when(knowPostMapper.findById(9L)).thenReturn(post(9L, "published", "public", "posts/9/content"));
        when(storage.readPostContent("posts/9/content")).thenReturn(new PostContent(storageStatus, null, null));

        var observation = tool.execute(new ReadPostTool.Arguments(9L, null), ToolInvocationContext.builder(9L, true).build());

        assertThat(observation.status()).isEqualTo(expectedStatus);
        assertNullContent(observation);
    }

    @Test
    void distinguishesDecodedCursorOutsideContentBounds() {
        when(knowPostMapper.findById(9L)).thenReturn(post(9L, "published", "public", "posts/9/content"));
        when(storage.readPostContent("posts/9/content")).thenReturn(
                new PostContent(PostContentStatus.OK, "x", VERSION_1));

        var observation = tool.execute(tool.parseArguments(args("9").put("cursor", cursor(9, VERSION_1, 8000))).orElseThrow(),
                ToolInvocationContext.builder(9L, true).build());

        assertThat(observation.status()).isEqualTo("invalid_cursor");
        assertNullContent(observation);
    }

    private static String cursor(long id, String version, int position) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (id + ":" + position + ":" + version).getBytes(StandardCharsets.UTF_8));
    }

    private ObjectNode args(String postId) {
        return objectMapper.createObjectNode().put("postId", postId);
    }

    private static KnowPost post(Long ownerId, String status, String visible, String key) {
        return KnowPost.builder().creatorId(ownerId).status(status).visible(visible).title("标题")
                .contentObjectKey(key).build();
    }

    private static void assertNullContent(ReadPostTool.Observation observation) {
        assertThat(observation.title()).isNull();
        assertThat(observation.content()).isNull();
        assertThat(observation.startOffset()).isNull();
        assertThat(observation.endOffset()).isNull();
        assertThat(observation.nextCursor()).isNull();
    }
}

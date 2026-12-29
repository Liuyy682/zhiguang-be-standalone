package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.storage.config.OssProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PostImagesToolTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KnowPostMapper knowPostMapper = mock(KnowPostMapper.class);
    private final OssProperties ossProperties = ossProperties("oss-cn-beijing.aliyuncs.com", "demo-bucket",
            "https://img.example.com/cdn");
    private final PostImagesTool tool = new PostImagesTool(knowPostMapper, objectMapper, ossProperties);

    @Test
    void definesOptionalIndexSelectionAndValidatesIdsAndUniqueOneBasedIndexes() {
        assertThat(tool.definition().name()).isEqualTo("get_post_images");
        assertThat(tool.definition().parameters()).extracting(ToolParameter::name)
                .containsExactly("postId", "imageIndexes");

        assertThat(tool.parseArguments(null)).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode())).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("postId", 123))).isEmpty();
        assertThat(tool.parseArguments(arguments("0"))).isEmpty();
        assertThat(tool.parseArguments(arguments("9223372036854775808"))).isEmpty();
        assertThat(tool.parseArguments(imageArguments("1", 1, 1))).isEmpty();
        assertThat(tool.parseArguments(imageArguments("1", 0))).isEmpty();
        assertThat(tool.parseArguments(imageArguments("1", 1.5))).isEmpty();
        assertThat(tool.parseArguments(imageArguments("1"))).isEmpty();
        assertThat(tool.parseArguments(imageArguments("1", 21))).isEmpty();

        var parsed = tool.parseArguments(imageArguments("123", 3, 1)).orElseThrow();
        assertThat(parsed.postId()).isEqualTo(123L);
        assertThat(parsed.imageIndexes()).containsExactly(3, 1);
        verifyNoInteractions(knowPostMapper);
    }

    @Test
    void hidesMissingDraftAndPrivatePosts() {
        when(knowPostMapper.findById(42L)).thenReturn(post("published", "private", "[]"));
        when(knowPostMapper.findById(43L)).thenReturn(post("draft", "public", "[]"));
        when(knowPostMapper.findById(44L)).thenReturn(null);

        PostImagesTool.Observation privatePost = tool.execute(new PostImagesTool.Arguments(42L, null),
                ToolInvocationContext.builder(7L, true).build());
        PostImagesTool.Observation draft = tool.execute(new PostImagesTool.Arguments(43L, null),
                ToolInvocationContext.builder(7L, true).build());
        PostImagesTool.Observation missing = tool.execute(new PostImagesTool.Arguments(44L, null),
                ToolInvocationContext.builder(7L, true).build());

        assertThat(privatePost.status()).isEqualTo("unavailable");
        assertThat(draft.status()).isEqualTo("unavailable");
        assertThat(missing.status()).isEqualTo("unavailable");
        assertThat(privatePost.images()).isEmpty();
        verify(knowPostMapper).findById(42L);
        verify(knowPostMapper).findById(43L);
        verify(knowPostMapper).findById(44L);
    }

    @Test
    void returnsAllTrustedImagesInOriginalOrderAndMarksUntrustedSlotsUnavailable() {
        String bucketUrl = "https://demo-bucket.oss-cn-beijing.aliyuncs.com/posts/9/one.png";
        String cdnUrl = "https://img.example.com/cdn/posts/9/two.png";
        String json = objectMapper.valueToTree(List.of(bucketUrl, "https://evil.example/x.png", cdnUrl)).toString();
        when(knowPostMapper.findById(9L)).thenReturn(post("published", "public", json));

        PostImagesTool.Observation observation = tool.execute(new PostImagesTool.Arguments(9L, null),
                ToolInvocationContext.builder(7L, true).build());

        assertThat(observation.status()).isEqualTo("partial");
        assertThat(observation.totalImages()).isEqualTo(3);
        assertThat(observation.availableIndexes()).containsExactly(1, 3);
        assertThat(observation.unavailableIndexes()).containsExactly(2);
        assertThat(observation.images()).containsExactly(
                new PostImagesTool.Image(1, bucketUrl), new PostImagesTool.Image(3, cdnUrl));
        assertThat(objectMapper.valueToTree(observation).toString()).doesNotContain(bucketUrl, cdnUrl);
    }

    @Test
    void selectsRequestedImagesInSourceOrderAndReportsOutOfRangeOrUnsupportedIndexes() throws Exception {
        String first = "https://img.example.com/cdn/a.png";
        String second = "https://demo-bucket.oss-cn-beijing.aliyuncs.com/b.png";
        when(knowPostMapper.findById(9L)).thenReturn(post("published", "public",
                objectMapper.writeValueAsString(List.of(first, second))));

        var selected = tool.execute(new PostImagesTool.Arguments(9L, List.of(2, 1)),
                ToolInvocationContext.builder(7L, true).build());
        assertThat(selected.images()).containsExactly(new PostImagesTool.Image(1, first),
                new PostImagesTool.Image(2, second));
        assertThat(selected.status()).isEqualTo("ok");

        var missing = tool.execute(new PostImagesTool.Arguments(9L, List.of(3, 2)),
                ToolInvocationContext.builder(7L, true).build());
        assertThat(missing.images()).containsExactly(new PostImagesTool.Image(2, second));
        assertThat(missing.unavailableIndexes()).containsExactly(3);
        assertThat(missing.status()).isEqualTo("partial");
    }

    @Test
    void rejectsHttpUserInfoNonExactHostsAndCdnPathsOutsideConfiguredPrefix() throws Exception {
        String[] urls = {
                "http://demo-bucket.oss-cn-beijing.aliyuncs.com/a.png",
                "https://demo-bucket.oss-cn-beijing.aliyuncs.com.evil.example/a.png",
                "https://user@demo-bucket.oss-cn-beijing.aliyuncs.com/a.png",
                "https://img.example.com/other/a.png",
                "https://img.example.com/cdn.evil/a.png",
                "https://img.example.com/cdn/../outside/a.png",
                "https://img.example.com/cdn/%2e%2e/outside/a.png",
                "https://img.example.com:444/cdn/a.png",
                "https://img.example.com/cdn/a.png#fragment",
                "https://img.example.com/cdn/" + "x".repeat(8193)
        };
        when(knowPostMapper.findById(9L)).thenReturn(post("published", "public",
                objectMapper.writeValueAsString(List.of(urls))));

        var observation = tool.execute(new PostImagesTool.Arguments(9L, null),
                ToolInvocationContext.builder(7L, true).build());

        assertThat(observation.status()).isEqualTo("unavailable");
        assertThat(observation.availableIndexes()).isEmpty();
        assertThat(observation.unavailableIndexes()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
    }

    @Test
    void treatsNullableImageMetadataAsNoImagesAndDistinguishesMalformedMetadata() {
        when(knowPostMapper.findById(1L)).thenReturn(post("published", "public", "[]"));
        when(knowPostMapper.findById(2L)).thenReturn(post("published", "public", "not-json"));
        when(knowPostMapper.findById(3L)).thenReturn(post("published", "public", null));

        var empty = tool.execute(new PostImagesTool.Arguments(1L, null), ToolInvocationContext.builder(7L, true).build());
        var malformed = tool.execute(new PostImagesTool.Arguments(2L, null), ToolInvocationContext.builder(7L, true).build());
        var nullable = tool.execute(new PostImagesTool.Arguments(3L, null), ToolInvocationContext.builder(7L, true).build());

        assertThat(empty.status()).isEqualTo("no_images");
        assertThat(malformed.status()).isEqualTo("invalid_images");
        assertThat(nullable.status()).isEqualTo("no_images");
    }

    private ObjectNode arguments(String postId) {
        return objectMapper.createObjectNode().put("postId", postId);
    }

    private ObjectNode imageArguments(String postId, Number... indexes) {
        ObjectNode arguments = arguments(postId);
        arguments.set("imageIndexes", objectMapper.valueToTree(List.of(indexes)));
        return arguments;
    }

    private static KnowPost post(String status, String visible, String imgUrls) {
        return KnowPost.builder().status(status).visible(visible).imgUrls(imgUrls).build();
    }

    private static OssProperties ossProperties(String endpoint, String bucket, String publicDomain) {
        OssProperties properties = new OssProperties();
        properties.setEndpoint(endpoint);
        properties.setBucket(bucket);
        properties.setPublicDomain(publicDomain);
        return properties;
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.search.api.dto.SearchResponse;
import com.tongji.search.service.SearchService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SearchPostsToolTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SearchService searchService = mock(SearchService.class);
    private final KnowPostMapper knowPostMapper = mock(KnowPostMapper.class);
    private final SearchPostsTool tool = new SearchPostsTool(searchService, knowPostMapper);

    @Test
    void acceptsOneTrimmedQueryAndReturnsOnlyPublicResultFields() {
        var definition = tool.definition();
        assertThat(definition.name()).isEqualTo("search_posts");
        assertThat(definition.parameters()).extracting(ToolParameter::name).containsExactly("query");
        assertThat(definition.parameters().getFirst().type()).isEqualTo("string");
        assertThat(definition.parameters().getFirst().required()).isTrue();
        assertThat(definition.description()).contains("结果为空只表示本次没有取得可用结果")
                .contains("禁止据此断言站内没有匹配帖子");

        when(searchService.search("上野咖啡馆", 5, null, null, null)).thenReturn(new SearchResponse(
                List.of(item("314", "上野咖啡馆", "上野站附近", List.of("东京", "咖啡"))), null, false));
        when(knowPostMapper.findById(314L)).thenReturn(post("published", "public"));

        SearchPostsTool.Arguments arguments = tool.parseArguments(queryArguments("  上野咖啡馆  ")).orElseThrow();
        SearchPostsTool.Observation observation = tool.execute(arguments, ToolInvocationContext.builder(31L, true).build());

        assertThat(arguments).isEqualTo(new SearchPostsTool.Arguments("上野咖啡馆"));
        assertThat(observation.items()).containsExactly(
                new SearchPostsTool.Item("314", "上野咖啡馆", "上野站附近", List.of("东京", "咖啡")));
        var serializedItem = objectMapper.valueToTree(observation).path("items").get(0);
        assertThat(serializedItem.size()).isEqualTo(4);
        assertThat(serializedItem.has("postId")).isTrue();
        assertThat(serializedItem.has("title")).isTrue();
        assertThat(serializedItem.has("snippet")).isTrue();
        assertThat(serializedItem.has("tags")).isTrue();
        verify(searchService).search("上野咖啡馆", 5, null, null, null);
        verify(knowPostMapper).findById(314L);
    }

    @Test
    void rejectsMissingBlankNonStringAndExtraArguments() {
        assertThat(tool.parseArguments(null)).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode())).isEmpty();
        assertThat(tool.parseArguments(queryArguments(" \t "))).isEmpty();
        assertThat(tool.parseArguments(objectMapper.createObjectNode().put("query", 123))).isEmpty();

        ObjectNode extra = queryArguments("咖啡");
        extra.put("postId", "314");
        assertThat(tool.parseArguments(extra)).isEmpty();
        verifyNoInteractions(searchService, knowPostMapper);
    }

    @Test
    void returnsAnEmptyListWhenSearchHasNoCandidates() {
        when(searchService.search("咖啡", 5, null, null, null)).thenReturn(new SearchResponse(List.of(), null, false));

        SearchPostsTool.Observation observation = tool.execute(new SearchPostsTool.Arguments("咖啡"),
                ToolInvocationContext.builder(31L, true).build());

        assertThat(observation.items()).isEmpty();
        verify(searchService).search("咖啡", 5, null, null, null);
        verifyNoInteractions(knowPostMapper);
    }

    @Test
    void removesStalePrivateUnpublishedAndDeletedIndexEntriesPreservingSearchOrder() {
        when(searchService.search("路线", 5, null, null, null)).thenReturn(new SearchResponse(List.of(
                item("1", "公开帖子一", "片段一", List.of("路线")),
                item("2", "私密帖子", "私密片段", List.of("路线")),
                item("3", "草稿帖子", "草稿片段", List.of("路线")),
                item("4", "已删除帖子", "删除片段", List.of("路线")),
                item("5", "公开帖子二", "片段二", List.of("路线"))), null, false));
        when(knowPostMapper.findById(1L)).thenReturn(post("published", "public"));
        when(knowPostMapper.findById(2L)).thenReturn(post("published", "private"));
        when(knowPostMapper.findById(3L)).thenReturn(post("draft", "public"));
        when(knowPostMapper.findById(4L)).thenReturn(post("deleted", "public"));
        when(knowPostMapper.findById(5L)).thenReturn(post("published", "public"));

        SearchPostsTool.Observation observation = tool.execute(new SearchPostsTool.Arguments("路线"),
                ToolInvocationContext.builder(31L, true).build());

        assertThat(observation.items()).containsExactly(
                new SearchPostsTool.Item("1", "公开帖子一", "片段一", List.of("路线")),
                new SearchPostsTool.Item("5", "公开帖子二", "片段二", List.of("路线")));
    }

    @Test
    void skipsAnIndexEntryWhosePostNoLongerExists() {
        when(searchService.search("路线", 5, null, null, null)).thenReturn(new SearchResponse(List.of(
                item("9", "已不存在帖子", "过期片段", List.of("路线"))), null, false));

        SearchPostsTool.Observation observation = tool.execute(new SearchPostsTool.Arguments("路线"),
                ToolInvocationContext.builder(31L, true).build());

        assertThat(observation.items()).isEmpty();
    }

    private ObjectNode queryArguments(String query) {
        return objectMapper.createObjectNode().put("query", query);
    }

    private static FeedItemResponse item(String id, String title, String description, List<String> tags) {
        return new FeedItemResponse(id, title, description, null, tags, null, null, null,
                null, null, null, null, null);
    }

    private static KnowPost post(String status, String visible) {
        return KnowPost.builder().status(status).visible(visible).build();
    }
}

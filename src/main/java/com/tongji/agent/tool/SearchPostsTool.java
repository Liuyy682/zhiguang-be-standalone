package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.api.dto.FeedItemResponse;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.search.api.dto.SearchResponse;
import com.tongji.search.service.SearchService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class SearchPostsTool implements AgentTool<SearchPostsTool.Arguments, SearchPostsTool.Observation> {

    private static final int RESULT_LIMIT = 5;
    private static final Pattern POST_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "search_posts",
            "需要按主题或关键词查找知光站内公开帖子且尚无帖子 ID 时，先用此工具。"
                    + "最多返回搜索结果首批 5 条且当前仍公开、已发布的帖子。"
                    + "结果为空只表示本次没有取得可用结果，禁止据此断言站内没有匹配帖子。",
            List.of(new ToolParameter("query", "string", "去掉首尾空白后非空的搜索关键词或短语。", true)));

    private final SearchService searchService;
    private final KnowPostMapper knowPostMapper;

    public SearchPostsTool(SearchService searchService, KnowPostMapper knowPostMapper) {
        this.searchService = searchService;
        this.knowPostMapper = knowPostMapper;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || rawArgs.size() != 1 || !rawArgs.has("query")) {
            return Optional.empty();
        }

        var queryNode = rawArgs.get("query");
        if (!queryNode.isTextual()) {
            return Optional.empty();
        }
        String query = queryNode.textValue().strip();
        if (query.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Arguments(query));
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        return Optional.empty();
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        SearchResponse response = searchService.search(arguments.query(), RESULT_LIMIT, null, null, null);
        List<Item> availableItems = new ArrayList<>();
        for (FeedItemResponse candidate : response.items()) {
            Long postId = parsePostId(candidate.id());
            if (postId == null) {
                continue;
            }

            KnowPost post = knowPostMapper.findById(postId);
            if (post == null || !"published".equals(post.getStatus()) || !"public".equals(post.getVisible())) {
                continue;
            }

            availableItems.add(new Item(candidate.id(), candidate.title(), candidate.description(), candidate.tags()));
        }
        return new Observation(availableItems);
    }

    private static Long parsePostId(String postId) {
        if (postId == null || !POST_ID.matcher(postId).matches()) {
            return null;
        }
        try {
            return Long.parseLong(postId);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    public record Arguments(String query) {
    }

    public record Observation(List<Item> items) {
        public Observation {
            items = List.copyOf(items);
        }
    }

    public record Item(String postId, String title, String snippet, List<String> tags) {
        public Item {
            tags = List.copyOf(tags);
        }
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

@Component
public class ListMyPostsTool implements AgentTool<ListMyPostsTool.Arguments, ListMyPostsTool.Observation> {

    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 20;
    private static final TypeReference<List<String>> TAG_LIST = new TypeReference<>() {
    };
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "list_my_posts",
            "查询当前登录用户自己已发布的帖子，包含本人非公开帖，可按标题或标签关键词筛选。"
                    + "结果按发布时间倒序排列，hasMore 表示还有未返回的匹配帖子。",
            List.of(
                    new ToolParameter("keyword", "string", "可选筛选词；去掉首尾空白后为 1 到 100 个 Unicode 字符。", false),
                    new ToolParameter("limit", "integer", "可选结果数量，范围 1 到 20；默认 10。", false)));

    private final KnowPostMapper knowPostMapper;
    private final ObjectMapper objectMapper;

    public ListMyPostsTool(KnowPostMapper knowPostMapper, ObjectMapper objectMapper) {
        this.knowPostMapper = knowPostMapper;
        this.objectMapper = objectMapper;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null) {
            return Optional.empty();
        }
        var fields = rawArgs.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!"keyword".equals(name) && !"limit".equals(name)) {
                return Optional.empty();
            }
        }

        String keyword = null;
        if (rawArgs.has("keyword")) {
            var keywordNode = rawArgs.get("keyword");
            if (!keywordNode.isTextual()) {
                return Optional.empty();
            }
            keyword = keywordNode.textValue().strip();
            int codePointLength = keyword.codePointCount(0, keyword.length());
            if (codePointLength < 1 || codePointLength > 100) {
                return Optional.empty();
            }
        }

        int limit = DEFAULT_LIMIT;
        if (rawArgs.has("limit")) {
            var limitNode = rawArgs.get("limit");
            if (!limitNode.isIntegralNumber() || !limitNode.canConvertToInt()) {
                return Optional.empty();
            }
            limit = limitNode.intValue();
            if (limit < 1 || limit > MAX_LIMIT) {
                return Optional.empty();
            }
        }
        return Optional.of(new Arguments(keyword, limit));
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        return Optional.empty();
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        String keywordPattern = arguments.keyword() == null ? null : toLikePattern(arguments.keyword());
        List<KnowPost> posts = knowPostMapper.listMyPublishedForAgent(
                context.userId(), keywordPattern, arguments.limit() + 1);
        boolean hasMore = posts.size() > arguments.limit();
        int itemCount = Math.min(posts.size(), arguments.limit());
        List<Item> items = new ArrayList<>(itemCount);
        for (int i = 0; i < itemCount; i++) {
            KnowPost post = posts.get(i);
            long postId = Objects.requireNonNull(post.getId(), "Agent 我的帖子 ID 不能为空");
            items.add(new Item(
                    Long.toString(postId),
                    post.getTitle(),
                    parseTags(post.getTags(), postId),
                    post.getPublishTime() == null ? null : post.getPublishTime().toString(),
                    post.getVisible()));
        }
        return new Observation(items, hasMore);
    }

    private List<String> parseTags(String tagsJson, long postId) {
        if (tagsJson == null || tagsJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> tags = objectMapper.readValue(tagsJson, TAG_LIST);
            return tags == null
                    ? List.of()
                    : tags.stream().filter(Objects::nonNull).collect(Collectors.toUnmodifiableList());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("帖子标签 JSON 无法解析，postId=" + postId, exception);
        }
    }

    private static String toLikePattern(String keyword) {
        String escaped = keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + escaped + "%";
    }

    public record Arguments(String keyword, int limit) {
    }

    public record Observation(List<Item> items, boolean hasMore) {
        public Observation {
            items = List.copyOf(items);
        }
    }

    public record Item(String postId, String title, List<String> tags, String publishTime, String visibility) {
        public Item {
            tags = List.copyOf(tags);
        }
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.counter.service.CounterService;
import com.tongji.knowpost.mapper.KnowPostMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class GetPostMetricsTool implements AgentTool<GetPostMetricsTool.Arguments, GetPostMetricsTool.Observation> {

    private static final int MIN_POST_IDS = 1;
    private static final int MAX_POST_IDS = 20;
    private static final Pattern POST_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final List<String> METRICS = List.of("like", "fav");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "get_post_metrics",
            "按已知帖子 ID 查询当前用户自己已发布帖子的点赞和收藏计数；ID 未知时先用 list_my_posts，不要猜测。"
                    + "仅比较 status 为 ok 的结果，并说明比较覆盖了哪些帖子；计数是异步快照，可能有延迟。"
                    + "不要据此推算互动率或其他未提供的指标。",
            List.of(new ToolParameter(
                    "postIds",
                    "array",
                    "必填，1 到 20 个十进制正整数帖子 ID 字符串；不得传 JSON 数字。",
                    true, "string")));

    private final KnowPostMapper knowPostMapper;
    private final CounterService counterService;

    public GetPostMetricsTool(KnowPostMapper knowPostMapper, CounterService counterService) {
        this.knowPostMapper = knowPostMapper;
        this.counterService = counterService;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || rawArgs.size() != 1 || !rawArgs.has("postIds")) {
            return Optional.empty();
        }
        var postIdsNode = rawArgs.get("postIds");
        if (!postIdsNode.isArray()
                || postIdsNode.size() < MIN_POST_IDS
                || postIdsNode.size() > MAX_POST_IDS) {
            return Optional.empty();
        }

        List<Long> postIds = new ArrayList<>(postIdsNode.size());
        for (var node : postIdsNode) {
            if (!node.isTextual()) {
                return Optional.empty();
            }
            String id = node.textValue();
            if (!POST_ID.matcher(id).matches()) {
                return Optional.empty();
            }
            try {
                postIds.add(Long.parseLong(id));
            } catch (NumberFormatException exception) {
                return Optional.empty();
            }
        }
        return Optional.of(new Arguments(postIds));
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        return Optional.empty();
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        List<Long> requestedIds = new ArrayList<>(new LinkedHashSet<>(arguments.postIds()));
        Set<Long> availableIds = new HashSet<>(
                knowPostMapper.listMyPublishedIdsForAgent(context.userId(), requestedIds));
        List<String> availableIdStrings = requestedIds.stream()
                .filter(availableIds::contains)
                .map(String::valueOf)
                .toList();
        Map<String, Map<String, Long>> countsById = availableIdStrings.isEmpty()
                ? Map.of()
                : counterService.getAvailableCountsBatch("knowpost", availableIdStrings, METRICS);

        List<Item> items = new ArrayList<>(requestedIds.size());
        for (Long postId : requestedIds) {
            Map<String, Long> counts = countsById.get(Long.toString(postId));
            if (!availableIds.contains(postId)) {
                items.add(new Item(Long.toString(postId), "unavailable", null, null));
            } else if (counts == null) {
                items.add(new Item(Long.toString(postId), "metrics_unavailable", null, null));
            } else {
                items.add(new Item(
                        Long.toString(postId),
                        "ok",
                        Objects.requireNonNull(counts.get("like"), "点赞计数快照缺少 like 指标"),
                        Objects.requireNonNull(counts.get("fav"), "收藏计数快照缺少 fav 指标")));
            }
        }
        return new Observation(items);
    }

    public record Arguments(List<Long> postIds) {
        public Arguments {
            postIds = List.copyOf(postIds);
        }
    }

    public record Observation(List<Item> items) {
        public Observation {
            items = List.copyOf(items);
        }
    }

    public record Item(String postId, String status, Long likeCount, Long favoriteCount) {
    }
}

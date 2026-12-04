package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class PostContextTool implements AgentTool<PostContextTool.Arguments, PostContextTool.Observation> {

    private static final int MAX_CHUNKS = 3;
    private static final int MAX_CHUNK_LENGTH = 1000;
    private static final Pattern POST_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "search_post_context",
            "回答、总结、核对或比较指定帖子正文前，先用此工具检索相关帖子。"
                    + "每次只检索一篇已发布且公开帖子的已索引正文。"
                    + "帖子不可用或无正文片段时应说明证据不足，不得编造正文。",
            List.of(
                    new ToolParameter("postId", "string",
                            "用户提供或 list_my_posts、search_posts 返回的十进制正整数帖子 ID，必须用字符串表示且在 Long 范围内；ID 未知时查询本人作品先用 list_my_posts，站内公开检索先用 search_posts，不得猜测。正文仍仅限已发布的公开帖子。",
                            true),
                    new ToolParameter("query", "string", "非空检索问题。", true)));

    private final KnowPostMapper knowPostMapper;
    private final VectorStore vectorStore;

    public PostContextTool(KnowPostMapper knowPostMapper, VectorStore vectorStore) {
        this.knowPostMapper = knowPostMapper;
        this.vectorStore = vectorStore;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || rawArgs.size() != 2 || !rawArgs.has("postId") || !rawArgs.has("query")) {
            return Optional.empty();
        }

        var postIdNode = rawArgs.get("postId");
        var queryNode = rawArgs.get("query");
        if (!postIdNode.isTextual() || !queryNode.isTextual() || queryNode.textValue().isBlank()) {
            return Optional.empty();
        }
        String postIdText = postIdNode.textValue();
        if (!POST_ID.matcher(postIdText).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Arguments(Long.parseLong(postIdText), queryNode.textValue()));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        KnowPost post = knowPostMapper.findById(arguments.postId());
        if (post == null || !"published".equals(post.getStatus()) || !"public".equals(post.getVisible())) {
            return Optional.of(new Observation(Long.toString(arguments.postId()), "unavailable", List.of()));
        }
        return Optional.empty();
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        String id = Long.toString(arguments.postId());
        SearchRequest request = SearchRequest.builder()
                .query(arguments.query())
                .topK(MAX_CHUNKS)
                .filterExpression(new FilterExpressionBuilder().eq("postId", id).build())
                .build();
        List<Chunk> chunks = new ArrayList<>(MAX_CHUNKS);
        for (Document document : vectorStore.similaritySearch(request)) {
            if (!id.equals(document.getMetadata().get("postId"))) {
                continue;
            }
            Object chunkMetadata = document.getMetadata().get("chunkId");
            String text = document.getText();
            if (!(chunkMetadata instanceof String chunkId) || chunkId.isBlank() || text == null || text.isBlank()) {
                continue;
            }

            int length = Math.min(MAX_CHUNK_LENGTH, text.codePointCount(0, text.length()));
            chunks.add(new Chunk(id, chunkId, text.substring(0, text.offsetByCodePoints(0, length))));
            if (chunks.size() == MAX_CHUNKS) {
                break;
            }
        }

        return new Observation(id, chunks.isEmpty() ? "no_context" : "ok", chunks);
    }

    public record Arguments(long postId, String query) {
    }

    public record Observation(String postId, String status, List<Chunk> chunks) {
        public Observation {
            chunks = List.copyOf(chunks);
        }
    }

    public record Chunk(String postId, String chunkId, String text) {
    }
}

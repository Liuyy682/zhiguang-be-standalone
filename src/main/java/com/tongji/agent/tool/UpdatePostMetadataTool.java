package com.tongji.agent.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.mapper.KnowPostMapper;
import com.tongji.knowpost.model.KnowPost;
import com.tongji.knowpost.service.KnowPostService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class UpdatePostMetadataTool implements AgentTool<UpdatePostMetadataTool.Arguments, UpdatePostMetadataTool.Observation> {
    public static final String NAME = "update_post_metadata";
    private static final Pattern POST_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Set<String> ALLOWED_FIELDS = Set.of("postId", "title", "description", "tags", "visible", "isTop");

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            NAME,
            "更新当前用户本人未删除知文的元数据（标题、摘要、标签、可见性或置顶状态；需经用户确认后执行）。",
            List.of(
                    new ToolParameter("postId", "string", "目标知文 ID，十进制正整数字符串。", true),
                    new ToolParameter("title", "string", "可选新标题，1 到 256 个字符。", false),
                    new ToolParameter("description", "string", "可选新摘要，最多 50 个字符。", false),
                    new ToolParameter("tags", "array", "可选新标签列表，最多 10 个，每个不超过 32 个字符。", false, "string"),
                    new ToolParameter("visible", "string", "可选可见性：public/followers/school/private/unlisted。", false),
                    new ToolParameter("isTop", "boolean", "可选是否置顶。", false)),
            true);

    private final KnowPostMapper knowPostMapper;
    private final KnowPostService knowPostService;

    public UpdatePostMetadataTool(KnowPostMapper knowPostMapper, KnowPostService knowPostService) {
        this.knowPostMapper = knowPostMapper;
        this.knowPostService = knowPostService;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || !CreatePostDraftTool.hasOnlyAllowedFields(rawArgs, ALLOWED_FIELDS)
                || !rawArgs.has("postId")) {
            return Optional.empty();
        }
        JsonNode postIdNode = rawArgs.get("postId");
        if (!postIdNode.isTextual() || !POST_ID.matcher(postIdNode.textValue()).matches()) {
            return Optional.empty();
        }
        long postId;
        try {
            postId = Long.parseLong(postIdNode.textValue());
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
        String title = null;
        if (rawArgs.has("title")) {
            title = CreatePostDraftTool.parseText(rawArgs.get("title"), CreatePostDraftTool.MAX_TITLE_LENGTH);
            if (title == null) return Optional.empty();
        }
        String description = null;
        if (rawArgs.has("description")) {
            description = CreatePostDraftTool.parseText(rawArgs.get("description"), CreatePostDraftTool.MAX_DESCRIPTION_LENGTH);
            if (description == null) return Optional.empty();
        }
        List<String> tags = null;
        if (rawArgs.has("tags")) {
            tags = CreatePostDraftTool.parseTags(rawArgs.get("tags"));
            if (tags == null) return Optional.empty();
        }
        String visible = null;
        if (rawArgs.has("visible")) {
            JsonNode node = rawArgs.get("visible");
            if (!node.isTextual() || !CreatePostDraftTool.VALID_VISIBLE.contains(node.textValue())) {
                return Optional.empty();
            }
            visible = node.textValue();
        }
        Boolean isTop = null;
        if (rawArgs.has("isTop")) {
            JsonNode node = rawArgs.get("isTop");
            if (!node.isBoolean()) return Optional.empty();
            isTop = node.booleanValue();
        }
        if (title == null && description == null && tags == null && visible == null && isTop == null) {
            return Optional.empty();
        }
        return Optional.of(new Arguments(postId, title, description, tags, visible, isTop));
    }

    @Override
    public boolean allowsArgumentModification(Arguments original, Arguments modified) {
        return original.postId() == modified.postId();
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        KnowPost post = knowPostMapper.findById(arguments.postId());
        if (post == null || !Objects.equals(post.getCreatorId(), context.userId())
                || "deleted".equals(post.getStatus())) {
            return Optional.of(new Observation("unavailable", String.valueOf(arguments.postId()),
                    null, null, null, null, null, "仅可修改本人未删除的知文"));
        }
        return Optional.empty();
    }

    @Override
    public ObjectNode approvalPreview(Arguments arguments, ToolInvocationContext context, ObjectMapper mapper) {
        KnowPost current = knowPostMapper.findById(arguments.postId());
        List<String> currentTags = parseStoredTags(current == null ? null : current.getTags(), mapper);

        ObjectNode preview = mapper.createObjectNode();
        preview.put("action", NAME);
        preview.put("postId", String.valueOf(arguments.postId()));
        preview.put("summary", "更新知文元数据（ID: " + arguments.postId() + "）");
        ObjectNode before = preview.putObject("before");
        ObjectNode after = preview.putObject("after");
        ArrayNode changes = preview.putArray("changes");

        if (arguments.title() != null) {
            String prev = current == null ? null : current.getTitle();
            putNullable(before, "title", prev);
            after.put("title", arguments.title());
            addChange(changes, "title", prev, arguments.title());
        }
        if (arguments.description() != null) {
            String prev = current == null ? null : current.getDescription();
            putNullable(before, "description", prev);
            after.put("description", arguments.description());
            addChange(changes, "description", prev, arguments.description());
        }
        if (arguments.tags() != null) {
            before.set("tags", mapper.valueToTree(currentTags));
            after.set("tags", mapper.valueToTree(arguments.tags()));
            if (!Objects.equals(currentTags, arguments.tags())) {
                ObjectNode change = changes.addObject();
                change.put("field", "tags");
                change.set("before", mapper.valueToTree(currentTags));
                change.set("after", mapper.valueToTree(arguments.tags()));
            }
        }
        if (arguments.visible() != null) {
            String prev = current == null ? null : current.getVisible();
            putNullable(before, "visible", prev);
            after.put("visible", arguments.visible());
            addChange(changes, "visible", prev, arguments.visible());
        }
        if (arguments.isTop() != null) {
            Boolean prev = current == null ? null : current.getIsTop();
            if (prev == null) before.putNull("isTop");
            else before.put("isTop", prev);
            after.put("isTop", arguments.isTop());
            if (!Objects.equals(prev, arguments.isTop())) {
                ObjectNode change = changes.addObject();
                change.put("field", "isTop");
                if (prev == null) change.putNull("before");
                else change.put("before", prev);
                change.put("after", arguments.isTop());
            }
        }
        return preview;
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        knowPostService.updateMetadata(context.userId(), arguments.postId(), arguments.title(), null,
                arguments.tags(), null, arguments.visible(), arguments.isTop(), arguments.description());
        return new Observation("ok", String.valueOf(arguments.postId()), arguments.title(),
                arguments.description(), arguments.tags(), arguments.visible(), arguments.isTop(), "已更新知文元数据");
    }

    private static List<String> parseStoredTags(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> parsed = mapper.readValue(json, new TypeReference<>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field);
        else node.put(field, value);
    }

    private static void addChange(ArrayNode changes, String field, String before, String after) {
        if (Objects.equals(before, after)) return;
        ObjectNode change = changes.addObject();
        change.put("field", field);
        putNullable(change, "before", before);
        putNullable(change, "after", after);
    }

    public record Arguments(long postId, String title, String description, List<String> tags,
                            String visible, Boolean isTop) {
        public Arguments {
            tags = tags == null ? null : List.copyOf(tags);
        }
    }

    public record Observation(String status, String postId, String title, String description,
                              List<String> tags, String visible, Boolean isTop, String message) {
        public Observation {
            tags = tags == null ? null : List.copyOf(tags);
        }
    }
}

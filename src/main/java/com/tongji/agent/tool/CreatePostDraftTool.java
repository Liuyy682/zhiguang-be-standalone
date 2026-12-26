package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.knowpost.service.KnowPostService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class CreatePostDraftTool implements AgentTool<CreatePostDraftTool.Arguments, CreatePostDraftTool.Observation> {
    public static final String NAME = "create_post_draft";
    static final int MAX_TITLE_LENGTH = 256;
    static final int MAX_DESCRIPTION_LENGTH = 50;
    static final int MAX_TAGS = 10;
    static final int MAX_TAG_LENGTH = 32;
    static final Set<String> VALID_VISIBLE = Set.of("public", "followers", "school", "private", "unlisted");
    private static final Set<String> ALLOWED_FIELDS = Set.of("title", "description", "tags", "visible");

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            NAME,
            "为当前用户创建一个新的知文草稿（需经用户确认后执行，不会自动发布）。",
            List.of(
                    new ToolParameter("title", "string", "草稿标题，1 到 256 个字符。", true),
                    new ToolParameter("description", "string", "可选摘要，最多 50 个字符。", false),
                    new ToolParameter("tags", "array", "可选标签列表，最多 10 个，每个不超过 32 个字符。", false, "string"),
                    new ToolParameter("visible", "string", "可选可见性：public/followers/school/private/unlisted，默认 private。", false)),
            true);

    private final KnowPostService knowPostService;

    public CreatePostDraftTool(KnowPostService knowPostService) {
        this.knowPostService = knowPostService;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode rawArgs) {
        if (rawArgs == null || !hasOnlyAllowedFields(rawArgs, ALLOWED_FIELDS) || !rawArgs.has("title")) {
            return Optional.empty();
        }
        String title = parseText(rawArgs.get("title"), MAX_TITLE_LENGTH);
        if (title == null) {
            return Optional.empty();
        }
        String description = null;
        if (rawArgs.has("description")) {
            description = parseText(rawArgs.get("description"), MAX_DESCRIPTION_LENGTH);
            if (description == null) return Optional.empty();
        }
        List<String> tags = null;
        if (rawArgs.has("tags")) {
            tags = parseTags(rawArgs.get("tags"));
            if (tags == null) return Optional.empty();
        }
        String visible = "private";
        if (rawArgs.has("visible")) {
            JsonNode node = rawArgs.get("visible");
            if (!node.isTextual() || !VALID_VISIBLE.contains(node.textValue())) {
                return Optional.empty();
            }
            visible = node.textValue();
        }
        return Optional.of(new Arguments(title, description, tags, visible));
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments arguments, ToolInvocationContext context) {
        if (context.userId() <= 0) {
            return Optional.of(new Observation("unavailable", null, arguments.title(), arguments.description(),
                    arguments.tags(), arguments.visible(), null, "当前用户无权创建草稿"));
        }
        return Optional.empty();
    }

    @Override
    public ObjectNode approvalPreview(Arguments arguments, ToolInvocationContext context, ObjectMapper mapper) {
        ObjectNode preview = mapper.createObjectNode();
        preview.put("action", NAME);
        preview.put("summary", "创建知文草稿：《" + arguments.title() + "》");
        ObjectNode after = preview.putObject("after");
        after.put("title", arguments.title());
        if (arguments.description() != null) after.put("description", arguments.description());
        if (arguments.tags() != null) {
            ArrayNode tagsNode = after.putArray("tags");
            arguments.tags().forEach(tagsNode::add);
        }
        after.put("visible", arguments.visible());
        after.put("status", "draft");
        return preview;
    }

    @Override
    public Observation execute(Arguments arguments, ToolInvocationContext context) {
        long postId = knowPostService.createDraft(context.userId());
        knowPostService.updateMetadata(context.userId(), postId, arguments.title(), null,
                arguments.tags(), null, arguments.visible(), false, arguments.description());
        return new Observation("ok", String.valueOf(postId), arguments.title(), arguments.description(),
                arguments.tags(), arguments.visible(), "draft", "已创建知文草稿");
    }

    static boolean hasOnlyAllowedFields(ObjectNode rawArgs, Set<String> allowed) {
        Iterator<String> fields = rawArgs.fieldNames();
        while (fields.hasNext()) {
            if (!allowed.contains(fields.next())) {
                return false;
            }
        }
        return true;
    }

    static String parseText(JsonNode node, int maxCodePoints) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        String value = node.textValue().strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > maxCodePoints) {
            return null;
        }
        return value;
    }

    static List<String> parseTags(JsonNode node) {
        if (node == null || !node.isArray() || node.size() > MAX_TAGS) {
            return null;
        }
        Set<String> deduplicated = new LinkedHashSet<>();
        for (JsonNode item : node) {
            String tag = parseText(item, MAX_TAG_LENGTH);
            if (tag == null) return null;
            deduplicated.add(tag);
        }
        return new ArrayList<>(deduplicated);
    }

    public record Arguments(String title, String description, List<String> tags, String visible) {
        public Arguments {
            tags = tags == null ? null : List.copyOf(tags);
        }
    }

    public record Observation(String status, String postId, String title, String description,
                              List<String> tags, String visible, String postStatus, String message) {
        public Observation {
            tags = tags == null ? null : List.copyOf(tags);
        }
    }
}

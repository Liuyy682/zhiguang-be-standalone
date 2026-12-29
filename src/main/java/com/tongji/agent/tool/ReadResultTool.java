package com.tongji.agent.tool;

import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.context.ContextBudgetProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class ReadResultTool implements AgentTool<ReadResultTool.Arguments, ReadResultTool.Observation> {
    public static final String NAME = "read_result";
    private static final Set<String> FIELDS = Set.of("resultId", "cursor", "limit");
    private final ContextBudgetProperties budget;

    public ReadResultTool() {
        this(ContextBudgetProperties.defaults());
    }

    @Autowired
    public ReadResultTool(ContextBudgetProperties budget) {
        this.budget = budget;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(NAME, "按 resultId 分页回查当前运行历史工具观察的原始 JSON 文本。图片工具结果仅回查元数据与可用图号，不含画面。", List.of(
                new ToolParameter("resultId", "string", "历史结果编号 result_[0-9]{2,4}", true),
                new ToolParameter("cursor", "string", "上一页的 nextCursor，首页省略", false),
                new ToolParameter("limit", "integer", "每页 1..8000 个码点，默认 " + budget.readbackPageCodePoints(), false)));
    }

    @Override
    public Optional<Arguments> parseArguments(ObjectNode raw) {
        if (raw == null || raw.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))) {
            return Optional.empty();
        }
        String id = raw.path("resultId").textValue();
        if (id == null || !id.matches("result_[0-9]{2,4}")) return Optional.empty();
        int limit = budget.readbackPageCodePoints();
        if (raw.has("limit")) {
            var value = raw.get("limit");
            if (!value.isIntegralNumber() || !value.canConvertToInt()) return Optional.empty();
            limit = value.intValue();
            if (limit < 1 || limit > 8000) return Optional.empty();
        }
        int offset = 0;
        if (raw.has("cursor")) {
            String cursor = raw.get("cursor").textValue();
            if (cursor == null || cursor.length() > 160) return Optional.empty();
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
                if (!decoded.startsWith(id + ":")) return Optional.empty();
                String digits = decoded.substring(id.length() + 1);
                if (!digits.matches("[1-9][0-9]{0,9}")) return Optional.empty();
                offset = Integer.parseInt(digits);
                if (!cursor.equals(encode(id, offset))) return Optional.empty();
            } catch (IllegalArgumentException invalidCursor) {
                return Optional.empty();
            }
        }
        return Optional.of(new Arguments(id, offset, limit));
    }

    private static String encode(String id, int offset) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (id + ":" + offset).getBytes(StandardCharsets.US_ASCII));
    }

    private Optional<RunEvidenceAccess.StoredResult> find(Arguments args, ToolInvocationContext context) {
        if (context.evidenceAccess() == null) return Optional.empty();
        return context.evidenceAccess().find(context.userId(), context.runId(), args.resultId());
    }

    @Override
    public Optional<Observation> authorizationRejection(Arguments args, ToolInvocationContext context) {
        return find(args, context).isEmpty() ? Optional.of(empty(args, "unavailable")) : Optional.empty();
    }

    private Observation empty(Arguments args, String status) {
        return new Observation(args.resultId(), status, null, null, null, null, null, null, List.of());
    }

    @Override
    public Observation execute(Arguments args, ToolInvocationContext context) {
        var stored = find(args, context).orElse(null);
        if (stored == null) return empty(args, "unavailable");
        int start = args.offset();
        int total = stored.totalCodePoints();
        if (start >= total) return empty(args, "invalid_cursor");
        int end = (int) Math.min(total, (long) start + args.limit());
        String json = stored.canonicalJson();
        int from = json.offsetByCodePoints(0, start);
        String page = json.substring(from, json.offsetByCodePoints(from, end - start));
        return new Observation(args.resultId(), "ok", stored.sourceTool(), page, start, end, total,
                end < total ? encode(args.resultId(), end) : null, stored.availableImageIndexes());
    }

    public record Arguments(String resultId, int offset, int limit) {}
    public record Observation(String resultId, String status, String sourceTool, String content,
                              Integer startOffset, Integer endOffset, Integer totalCodePoints,
                              String nextCursor, List<Integer> availableImageIndexes) {}

    @Override
    public List<ReferencedResource> extractReferences(Observation observation, ToolInvocationContext context) {
        return context.evidenceAccess() == null ? List.of() : context.evidenceAccess().references(observation.resultId());
    }

    @Override
    public boolean isObservationRejected(Observation observation) {
        return "unavailable".equals(observation.status());
    }
}

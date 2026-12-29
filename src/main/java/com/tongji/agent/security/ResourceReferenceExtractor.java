package com.tongji.agent.security;

import com.tongji.agent.model.AgentModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.agent.tool.ToolRegistry;
import java.util.*;
import static com.tongji.agent.security.AccessScope.*;

public final class ResourceReferenceExtractor {
    private ResourceReferenceExtractor() {}

    public static List<ReferencedResource> extract(AgentModel.ToolExchange exchange) {
        return extract(exchange.toolCall().name(), exchange.observation());
    }

    public static List<ReferencedResource> extract(String name, ToolRegistry.Observation observation) {
        var data = observation.data();
        String status = data.path("status").asText();
        if (observation.authorizationRejected() || "unavailable".equals(status)) return List.of();
        var refs = new LinkedHashSet<>(observation.references());
        switch (name) {
            case "read_post" -> add(refs, data, READ_POST);
            case "create_post_draft", "update_post_metadata" -> {
                if ("ok".equals(status)) add(refs, data, READ_POST);
            }
            case "search_post_context", "get_post_images" -> add(refs, data, PUBLIC_POST);
            case "search_posts", "list_my_posts", "get_post_metrics" -> {
                for (var item : data.path("items")) {
                    if (!"unavailable".equals(item.path("status").asText()))
                        add(refs, item, name.equals("search_posts") ? PUBLIC_POST : OWNER_PUBLISHED);
                }
            }
            case "list_post_comments", "generate_feedback_report" -> {
                boolean report = name.equals("generate_feedback_report");
                if ("ok".equals(status) || report && "degraded".equals(status)) {
                    var scope = report ? OWNER_PUBLIC_REPORT : PUBLIC_POST;
                    long id = add(refs, data, scope);
                    for (var item : data.path(report ? "commentIds" : "items")) {
                        long comment = (report ? item : item.path("commentId")).asLong();
                        // 非数字的历史标识不可核验，权限复查时拒绝。
                        refs.add(new ReferencedResource(id, scope, comment));
                    }
                }
            }
        }
        return List.copyOf(refs);
    }

    private static long add(Set<ReferencedResource> refs, JsonNode data, AccessScope scope) {
        long id = data.path("postId").asLong();
        if (id > 0) refs.add(new ReferencedResource(id, scope, null));
        return id;
    }
}

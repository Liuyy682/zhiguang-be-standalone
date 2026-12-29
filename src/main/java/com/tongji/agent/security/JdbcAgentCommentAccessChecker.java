package com.tongji.agent.security;

import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class JdbcAgentCommentAccessChecker implements AgentCommentAccessChecker {
    private final NamedParameterJdbcTemplate jdbc;

    public JdbcAgentCommentAccessChecker(Optional<JdbcTemplate> template) {
        jdbc = template.map(NamedParameterJdbcTemplate::new).orElse(null);
    }

    public Set<Long> existingCommentIds(long postId, Collection<Long> ids) {
        if (jdbc == null || ids.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.queryForList(
                "SELECT id FROM know_post_comments WHERE post_id=:post AND id IN (:ids)",
                Map.of("post", postId, "ids", ids), Long.class));
    }
}

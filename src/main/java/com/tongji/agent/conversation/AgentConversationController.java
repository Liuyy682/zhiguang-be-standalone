package com.tongji.agent.conversation;

import com.tongji.agent.AgentController;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.auth.token.JwtService;
import org.springframework.jdbc.core.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/v1/agent/conversations")
public class AgentConversationController {
    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final ConversationHistory history;
    private final PostResourceAccessPolicy policy;

    public AgentConversationController(JdbcTemplate jdbc, JwtService jwt, ConversationHistory history,
                                       PostResourceAccessPolicy policy) {
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.history = history;
        this.policy = policy;
    }

    public record Create(String title) {}
    public record Info(UUID conversationId, String title, LocalDateTime createdAt, LocalDateTime lastMessageAt) {}
    private static final RowMapper<Info> INFO = (r,n) -> new Info(UUID.fromString(r.getString("conversation_id")),
            r.getString("title"), r.getTimestamp("created_at").toLocalDateTime(),
            r.getTimestamp("last_message_at").toLocalDateTime());

    @PostMapping
    public ResponseEntity<?> create(@AuthenticationPrincipal Jwt token, @RequestBody(required=false) Create body) {
        String title = body == null || body.title() == null ? null : body.title().strip();
        if (title != null && title.codePointCount(0, title.length()) > 128) return ResponseEntity.badRequest().build();
        long user = jwt.extractUserId(token);
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO agent_conversation(conversation_id,user_id,title) VALUES(?,?,?)", id, user, title);
        return ResponseEntity.status(201).body(jdbc.queryForObject(
                "SELECT * FROM agent_conversation WHERE user_id=? AND conversation_id=?", INFO, user, id));
    }

    @GetMapping
    public ResponseEntity<?> list(@AuthenticationPrincipal Jwt token, @RequestParam(defaultValue="20") int limit) {
        if (limit < 1 || limit > 50) return ResponseEntity.badRequest().build();
        return ResponseEntity.ok(jdbc.query("""
                SELECT * FROM agent_conversation WHERE user_id=? ORDER BY last_message_at DESC,conversation_id DESC LIMIT ?
                """, INFO, jwt.extractUserId(token), limit));
    }

    @GetMapping("/{conversationId}")
    public ResponseEntity<?> detail(@AuthenticationPrincipal Jwt token, @PathVariable String conversationId) {
        if (!conversationId.matches(AgentController.UUID_FORMAT)) return ResponseEntity.badRequest().build();
        long user = jwt.extractUserId(token);
        var info = jdbc.query("SELECT * FROM agent_conversation WHERE user_id=? AND conversation_id=?",
                INFO, user, conversationId);
        if (info.isEmpty()) return ResponseEntity.status(404).body(Map.of("code","AGENT_CONVERSATION_NOT_FOUND"));
        var item = info.getFirst();
        record Detail(@com.fasterxml.jackson.annotation.JsonUnwrapped Info info, List<ConversationHistory.Message> messages) {}
        return ResponseEntity.ok(new Detail(item, history.recent(user, item.conversationId(), 0, Long.MAX_VALUE, policy.check(user))));
    }
}

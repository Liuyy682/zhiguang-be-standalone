package com.tongji.agent.conversation;

import com.tongji.agent.AgentRunState;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.*;
import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.*;

@Component
public class ConversationHistory {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PostResourceAccessPolicy policy;
    private final AgentConversationProperties config;
    private final TransactionTemplate tx;

    public ConversationHistory(JdbcTemplate jdbc, ObjectMapper mapper, PostResourceAccessPolicy policy,
                               AgentConversationProperties config) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.policy = policy;
        this.config = config;
        tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    public record Message(long seq, UUID runId, String role, String content,
                          @JsonIgnore List<ReferencedResource> refs, @JsonIgnore JsonNode metadata,
                          @JsonIgnore boolean redacted) {
        Message visible(PostResourceAccessPolicy.Check check) {
            return check.allows(refs) ? this : new Message(seq, runId, role, PostResourceAccessPolicy.REDACTED,
                    List.of(), null, true);
        }
    }

    public record Summary(long id, long from, long until, JsonNode data, List<ReferencedResource> refs) {}
    public record Layers(Summary summary, List<Message> messages) {}

    private JsonNode parse(String json) {
        try { return json == null ? null : mapper.readTree(json); }
        catch (java.io.IOException e) { throw new IllegalStateException("会话 JSON 无效", e); }
    }

    private List<ReferencedResource> references(String json) {
        return json == null ? List.of() : List.of(mapper.convertValue(parse(json), ReferencedResource[].class));
    }

    private RowMapper<Message> rows(PostResourceAccessPolicy.Check check) {
        return (r,n) -> new Message(r.getLong("seq"), UUID.fromString(r.getString("run_id")),
                r.getString("role"), r.getString("content"), references(r.getString("referenced_resources_json")),
                parse(r.getString("metadata_json")), false).visible(check);
    }

    public Layers load(AgentRunState state, PostResourceAccessPolicy.Check check) {
        var a = state.conversationAnchor();
        if (a == null || a.topicShifted()) return new Layers(null, List.of());
        var summary = summary(state.userId(), state.conversationId(), a, check);
        if (summary == null && a.summaryId() != null) invalidate(state.userId(), state.conversationId(), a);
        long start = summary == null ? a.topicBoundarySeq() : summary.until();
        return new Layers(summary, recent(state.userId(), state.conversationId(), start, a.anchorSeq(), check));
    }

    Summary summary(long user, UUID id, ConversationAnchor a, PostResourceAccessPolicy.Check check) {
        if (a.summaryId() == null) return null;
        var matches = jdbc.query("""
                SELECT * FROM agent_summary WHERE user_id=? AND conversation_id=? AND id=? AND status='READY'
                AND covered_from_seq>? AND covered_until_seq<=?
                """, (r,n) -> new Summary(r.getLong("id"), r.getLong("covered_from_seq"),
                r.getLong("covered_until_seq"), parse(r.getString("summary_json")),
                references(r.getString("referenced_resources_json"))), user, id.toString(), a.summaryId(),
                a.topicBoundarySeq(), a.anchorSeq());
        if (matches.isEmpty()) return null;
        var base = matches.getFirst();
        var ids = base.refs().stream().map(ReferencedResource::postId).collect(java.util.stream.Collectors.toSet());
        if (check.allows(base.refs()) && base.data().findValues("postId").stream().allMatch(p -> ids.contains(p.asLong())))
            return base;
        return null;
    }

    private void invalidate(long user, UUID id, ConversationAnchor anchor) {
        tx.executeWithoutResult(status -> {
            jdbc.update("""
                    UPDATE agent_conversation SET active_summary_id=NULL,summary_status='PENDING',summary_attempts=0,
                    summary_available_at=NOW(3),summary_error=NULL,summary_lease_owner=NULL,summary_lease_until=NULL
                    WHERE user_id=? AND conversation_id=? AND active_summary_id=?
                    """, user, id.toString(), anchor.summaryId());
            jdbc.update("""
                    UPDATE agent_summary SET status='INVALIDATED'
                    WHERE id=? AND user_id=? AND conversation_id=? AND status='READY'
                    """, anchor.summaryId(), user, id.toString());
        });
    }

    List<Message> recent(long user, UUID id, long start, long end, PostResourceAccessPolicy.Check check) {
        return jdbc.query("""
                SELECT m.* FROM agent_message m JOIN (
                    SELECT run_id FROM agent_message WHERE user_id=? AND conversation_id=? AND seq>? AND seq<=?
                    AND role='ASSISTANT' ORDER BY seq DESC LIMIT ?
                ) recent ON recent.run_id=m.run_id WHERE m.user_id=? AND m.conversation_id=? AND m.seq>? AND m.seq<=?
                ORDER BY m.seq
                """, rows(check), user, id.toString(), start, end, config.recentRawTurns(), user, id.toString(), start, end);
    }

    List<Message> range(long user, UUID id, long start, long end, PostResourceAccessPolicy.Check check) {
        return jdbc.query("""
                SELECT * FROM agent_message WHERE user_id=? AND conversation_id=? AND seq>? AND seq<=? ORDER BY seq
                """, rows(check), user, id.toString(), start, end);
    }

    public Access access(AgentRunState state) { return new Access(state); }

    public final class Access {
        private final AgentRunState state;
        private Access(AgentRunState state) { this.state = state; }

        public boolean permits(long user, UUID run) {
            return state.hasReadableHistory() && user == state.userId() && state.runId().equals(run)
                    && !jdbc.queryForList("""
                    SELECT 1 FROM agent_conversation WHERE user_id=? AND conversation_id=? AND active_run_id=? AND next_seq=?
                    """, user, state.conversationId().toString(), run.toString(), state.conversationAnchor().anchorSeq()).isEmpty();
        }

        public List<Message> scan(long before) {
            long end = Math.min(before - 1, state.conversationAnchor().anchorSeq());
            var messages = range(state.userId(), state.conversationId(), Math.max(0, end - 50), end, policy.check(state.userId()));
            return messages.reversed();
        }
    }
}

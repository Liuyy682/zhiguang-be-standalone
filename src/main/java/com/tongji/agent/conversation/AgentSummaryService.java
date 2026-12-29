package com.tongji.agent.conversation;

import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.conversation.ConversationHistory.Message;
import com.tongji.agent.conversation.ConversationHistory.Summary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class AgentSummaryService {
    record Job(UUID id, long user, ConversationAnchor anchor, String owner, long fence, int attempts) {}
    private static final String LEASE = """
            WHERE conversation_id=? AND summary_status='RUNNING' AND summary_lease_owner=? AND summary_fence=?
            AND summary_lease_until>NOW(3) AND topic_boundary_seq=? AND active_summary_id <=> ?
            """;
    private final JdbcTemplate jdbc;
    private final AgentConversationProperties config;
    private final ConversationHistory history;
    private final PostResourceAccessPolicy policy;
    private final AgentSummaryClient client;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final String owner = UUID.randomUUID().toString();

    public AgentSummaryService(JdbcTemplate jdbc, AgentConversationProperties config, ConversationHistory history,
                               PostResourceAccessPolicy policy, AgentSummaryClient client, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.config = config;
        this.history = history;
        this.policy = policy;
        this.client = client;
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    Job claim() {
        jdbc.update("""
                UPDATE agent_conversation SET summary_status='FAILED',summary_error='摘要租约耗尽',
                summary_lease_owner=NULL,summary_lease_until=NULL WHERE summary_status='RUNNING'
                AND summary_lease_until<=NOW(3) AND summary_attempts>=?
                """, config.summaryMaxAttempts());
        return tx.execute(status -> {
            var jobs = jdbc.query("""
                    SELECT * FROM agent_conversation WHERE
                    (summary_status='PENDING' AND summary_available_at<=NOW(3)) OR
                    (summary_status='RUNNING' AND summary_lease_until<=NOW(3) AND summary_attempts<?)
                    ORDER BY summary_available_at,last_message_at LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, (r,n) -> new Job(UUID.fromString(r.getString("conversation_id")), r.getLong("user_id"),
                    new ConversationAnchor(r.getLong("next_seq"), r.getLong("topic_boundary_seq"),
                            r.getObject("active_summary_id", Long.class), false), owner,
                    r.getLong("summary_fence")+1, r.getInt("summary_attempts")+1), config.summaryMaxAttempts());
            if (jobs.isEmpty()) return null;
            Job job = jobs.getFirst();
            jdbc.update("""
                    UPDATE agent_conversation SET summary_status='RUNNING',summary_lease_owner=?,
                    summary_lease_until=TIMESTAMPADD(SECOND,?,NOW(3)),summary_fence=?,summary_attempts=?
                    WHERE conversation_id=?
                    """, owner, config.summaryLeaseSeconds(), job.fence(), job.attempts(), job.id().toString());
            return job;
        });
    }

    private Object[] guard(Job j, Object... values) {
        var params = new ArrayList<>(Arrays.asList(values));
        Collections.addAll(params, j.id().toString(), j.owner(), j.fence(), j.anchor().topicBoundarySeq(), j.anchor().summaryId());
        return params.toArray();
    }

    void fail(Job job, String reason) {
        jdbc.update("""
                UPDATE agent_conversation SET summary_status=?,summary_error=?,summary_lease_owner=NULL,
                summary_lease_until=NULL,summary_available_at=TIMESTAMPADD(SECOND,?,NOW(3))
                """ + LEASE, guard(job, job.attempts() >= config.summaryMaxAttempts() ? "FAILED" : "PENDING",
                reason, config.summaryRetryDelaySeconds()));
    }

    void process(Job job) {
        try {
            compress(job);
        } catch (Exception failure) {
            fail(job, "摘要生成失败 " + failure.getClass().getSimpleName());
        }
    }

    private void compress(Job job) throws Exception {
        var check = policy.check(job.user());
        var base = history.summary(job.user(), job.id(), job.anchor(), check);
        if (job.anchor().summaryId() != null && base == null) {
            // 只有当前租约持有人可以重置基础摘要。下一次从话题边界重新压缩。
            tx.executeWithoutResult(status -> {
                int changed = jdbc.update("""
                        UPDATE agent_conversation SET active_summary_id=NULL,summary_status='PENDING',
                        summary_attempts=0,summary_error=NULL,summary_available_at=NOW(3),
                        summary_lease_owner=NULL,summary_lease_until=NULL
                        """ + LEASE, guard(job));
                if (changed == 1) jdbc.update("""
                        UPDATE agent_summary SET status='INVALIDATED' WHERE id=? AND user_id=? AND conversation_id=?
                        """, job.anchor().summaryId(), job.user(), job.id().toString());
            });
            return;
        }
        long start = base == null ? job.anchor().topicBoundarySeq() : base.until();
        var ends = jdbc.queryForList("""
                SELECT seq FROM agent_message WHERE user_id=? AND conversation_id=? AND role='ASSISTANT'
                AND seq>? AND seq<=? ORDER BY seq DESC LIMIT 1 OFFSET ?
                """, Long.class, job.user(), job.id().toString(), start, job.anchor().anchorSeq(), config.recentRawTurns());
        if (ends.isEmpty()) {
            publish(job, base, start, null, Set.of());
            return;
        }
        var boundaries = jdbc.queryForList("""
                SELECT seq FROM agent_message WHERE user_id=? AND conversation_id=? AND role='ASSISTANT'
                AND seq>? AND seq<=? ORDER BY seq LIMIT ?
                """, Long.class, job.user(), job.id().toString(), start, ends.getFirst(), config.summaryMaxSourceMessages());
        long until = boundaries.getFirst();
        for (long end : boundaries) {
            if (end-start > config.summaryMaxSourceMessages()) break;
            until = end;
        }
        var batch = history.range(job.user(), job.id(), start, until, check);
        if (batch.size() != until-start) throw new IllegalStateException("摘要来源不连续");
        String input = input(base, batch, Integer.MAX_VALUE);
        while (bytes(input) > config.summaryMaxInputBytes() && until > boundaries.getFirst()) {
            until = boundaries.get(boundaries.indexOf(until)-1);
            batch = batch.subList(0, Math.toIntExact(until-start));
            input = input(base, batch, Integer.MAX_VALUE);
        }
        int limit = config.summaryMaxInputBytes();
        while (bytes(input) > config.summaryMaxInputBytes()) {
            if (limit < 1) throw new IllegalStateException("单轮结构超出摘要预算");
            input = input(base, batch, limit);
            limit /= 2;
        }
        var refs = new LinkedHashSet<ReferencedResource>();
        var reports = new ArrayList<JsonNode>();
        if (base != null) {
            refs.addAll(base.refs());
            base.data().path("feedbackReports").forEach(reports::add);
        }
        for (var m : batch) {
            refs.addAll(m.refs());
            if (m.metadata() != null && m.metadata().has("feedbackReport")) reports.add(m.metadata().get("feedbackReport"));
        }
        String output = validate(client.complete(input), refs, reports);
        publish(job, base, until, output, refs);
    }

    private String input(Summary base, List<Message> batch, int limit) throws java.io.IOException {
        var source = mapper.createObjectNode();
        if (base != null) source.set("previous", base.data());
        var messages = source.putArray("messages");
        for (var m : batch) {
            var item = messages.addObject().put("seq", m.seq()).put("role", m.role());
            String text = m.content();
            if (text.codePointCount(0,text.length()) > limit) {
                text = text.substring(0,text.offsetByCodePoints(0,limit));
                item.put("truncated",true);
            }
            item.put("content",text);
        }
        return mapper.writeValueAsString(source);
    }

    private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    String validate(String raw, Set<ReferencedResource> refs, List<JsonNode> reports) throws java.io.IOException {
        if (bytes(raw) > config.summaryMaxOutputBytes()) throw new IllegalArgumentException();
        var parsed = mapper.readTree(raw);
        if (!(parsed instanceof ObjectNode root) || root.size()!=6) throw new IllegalArgumentException();
        var allowed = new HashSet<String>();
        refs.forEach(r -> allowed.add(Long.toString(r.postId())));
        for (String field : List.of("userGoals","constraints","completedItems","openQuestions","confirmedPosts","feedbackReports")) {
            var array = root.path(field);
            if (!array.isArray() || array.size()>32) throw new IllegalArgumentException();
            var it = array.iterator();
            while (it.hasNext()) {
                var item = it.next();
                if (field.equals("confirmedPosts") || field.equals("feedbackReports")) {
                    if (!item.isObject() || !item.path("postId").isTextual() || item.size()>3
                            || item.properties().stream().anyMatch(e -> !e.getValue().isTextual() || e.getValue().asText().length()>128))
                        throw new IllegalArgumentException();
                    if (!allowed.contains(item.get("postId").asText())) it.remove();
                    else ((ObjectNode)item).retain("postId");
                } else if (!item.isTextual() || item.asText().codePointCount(0,item.asText().length())>500)
                    throw new IllegalArgumentException();
            }
        }
        root.set("feedbackReports", mapper.valueToTree(reports.subList(Math.max(0,reports.size()-32), reports.size())));
        String result = mapper.writeValueAsString(root);
        if (bytes(result)>config.summaryMaxOutputBytes()) throw new IllegalArgumentException();
        return result;
    }

    private void publish(Job job, Summary base, long until, String output, Set<ReferencedResource> refs)
            throws java.io.IOException {
        String resources = mapper.writeValueAsString(refs);
        tx.executeWithoutResult(status -> {
            if (jdbc.queryForList("SELECT 1 FROM agent_conversation " + LEASE + " FOR UPDATE", guard(job)).isEmpty()) return;
            String id = job.id().toString();
            Long active = job.anchor().summaryId();
            if (output != null) {
                int version = jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM agent_summary WHERE conversation_id=?",
                        Integer.class, id);
                jdbc.update("""
                        INSERT INTO agent_summary(user_id,conversation_id,version,covered_from_seq,covered_until_seq,
                        status,summary_json,referenced_resources_json) VALUES(?,?,?,?,?,'READY',?,?)
                        """, job.user(), id, version, base == null ? job.anchor().topicBoundarySeq()+1 : base.from(),
                        until, output, resources);
                active = jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            }
            int remaining = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM agent_message WHERE conversation_id=? AND seq>? AND role='ASSISTANT'
                    """,Integer.class,id,until);
            int updated = jdbc.update("""
                    UPDATE agent_conversation SET active_summary_id=?,summary_status=?,summary_attempts=0,summary_error=NULL,
                    summary_lease_owner=NULL,summary_lease_until=NULL,summary_available_at=NOW(3)
                    """ + LEASE, guard(job, active, remaining > config.recentRawTurns() ? "PENDING" : "IDLE"));
            if (updated != 1) status.setRollbackOnly();
        });
    }
}

package com.tongji.agent.memory;

import com.tongji.agent.security.PostResourceAccessPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class AgentMemoryJobs {
    private final JdbcTemplate jdbc;
    private final AgentMemoryProperties config;
    private final AgentMemoryService memories;
    private final AgentMemoryExtractorClient extractor;
    private final PostResourceAccessPolicy policy;
    private final TransactionTemplate transaction;

    public AgentMemoryJobs(JdbcTemplate jdbc, AgentMemoryProperties config, AgentMemoryService memories,
                           AgentMemoryExtractorClient extractor, PostResourceAccessPolicy policy) {
        this.jdbc = jdbc;
        this.config = config;
        this.memories = memories;
        this.extractor = extractor;
        this.policy = policy;
        transaction = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    record Job(long user, String run, String conversation, long authorization, String owner, long fence, int attempts) {}

    Job claim() {
        return transaction.execute(tx -> {
            jdbc.update("""
                    UPDATE agent_memory_job SET status='FAILED',error_message='MEMORY_LEASE_EXHAUSTED',
                        lease_owner=NULL,lease_until=NULL
                    WHERE status='RUNNING' AND lease_until<=NOW(3) AND attempts>=?
                    """, config.extractionMaxAttempts());
            var jobs = jdbc.query("""
                    SELECT * FROM agent_memory_job WHERE attempts<? AND
                       ((status='PENDING' AND available_at<=NOW(3)) OR (status='RUNNING' AND lease_until<=NOW(3)))
                    ORDER BY available_at,created_at,user_id,run_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, (r,n) -> new Job(r.getLong("user_id"), r.getString("run_id"), r.getString("conversation_id"),
                    r.getLong("authorization_version"), UUID.randomUUID().toString(), r.getLong("fence")+1,
                    r.getInt("attempts")+1), config.extractionMaxAttempts());
            if (jobs.isEmpty()) return null;
            var job = jobs.getFirst();
            jdbc.update("""
                    UPDATE agent_memory_job SET status='RUNNING',lease_owner=?,lease_until=NOW(3)+INTERVAL ? SECOND,
                        fence=fence+1,attempts=attempts+1,error_message=NULL WHERE user_id=? AND run_id=?
                    """, job.owner, config.extractionLeaseSeconds(), job.user, job.run);
            return job;
        });
    }

    private boolean transition(Job job, String status, String error, int delay, boolean rejected) {
        return jdbc.update("""
                UPDATE agent_memory_job SET status=?,error_message=?,available_at=NOW(3)+INTERVAL ? SECOND,
                    attempts=attempts-?,lease_owner=NULL,lease_until=NULL
                WHERE user_id=? AND run_id=? AND status='RUNNING' AND lease_owner=? AND fence=? AND lease_until>NOW(3)
                """, status, error, delay, rejected ? 1 : 0, job.user, job.run, job.owner, job.fence) == 1;
    }

    void release(Job job) { transition(job, "PENDING", null, 0, true); }

    private record Source(String message, String resources, String triggerSource, LocalDateTime createdAt,
                          long anchor, long boundary, boolean shifted) {}
    private record GuidanceInput(String message, Long createdAtEpochMs) {}

    void process(Job job) {
        try {
            if (!memories.settings(job.user).permits(job.authorization)) {
                transition(job, "COMPLETED", null, 0, false);
                return;
            }
            Source source = jdbc.queryForObject("""
                    SELECT message,CASE WHEN status='COMPLETED' THEN trigger_source END,
                           JSON_EXTRACT(checkpoint_json,'$.referencedResources'),created_at,
                           JSON_EXTRACT(checkpoint_json,'$.conversationAnchor.anchorSeq'),
                           JSON_EXTRACT(checkpoint_json,'$.conversationAnchor.topicBoundarySeq'),
                           JSON_UNQUOTE(JSON_EXTRACT(checkpoint_json,'$.conversationAnchor.topicShifted'))
                    FROM agent_run WHERE user_id=? AND run_id=?
                    """, (r,n) -> {
                Timestamp createdAt = r.getTimestamp(4);
                return new Source(r.getString(1), r.getString(3), r.getString(2),
                        createdAt == null ? null : createdAt.toLocalDateTime(), r.getLong(5), r.getLong(6),
                        Boolean.parseBoolean(r.getString(7)));
            }, job.user, job.run);
            if (!"USER_CHAT".equals(source.triggerSource)) {
                transition(job, "COMPLETED", null, 0, false);
                return;
            }
            var refs = memories.resources(source.resources);
            if (!policy.check(job.user).allows(refs)) {
                transition(job, "COMPLETED", null, 0, false);
                return;
            }
            var inputs = new ArrayList<String>();
            inputs.add(source.message);
            LocalDateTime eventTime = (source.createdAt != null ? source.createdAt : LocalDateTime.now())
                    .truncatedTo(ChronoUnit.MILLIS);
            var guidances = jdbc.query("""
                    SELECT h.guidance,h.created_at_ms FROM agent_run r JOIN JSON_TABLE(r.checkpoint_json,'$.history[*]'
                        COLUMNS(seq FOR ORDINALITY, kind VARCHAR(32) PATH '$.type',
                                guidance TEXT PATH '$.message',
                                created_at_ms BIGINT PATH '$.createdAtEpochMs')) h
                    WHERE r.user_id=? AND r.run_id=? AND h.kind='user_guidance' ORDER BY h.seq
                    """, (r,n) -> {
                long ms = r.getLong(2);
                return new GuidanceInput(r.getString(1), r.wasNull() ? null : ms);
            }, job.user, job.run);
            for (var guidance : guidances) {
                inputs.add(guidance.message);
                if (guidance.createdAtEpochMs != null) {
                    LocalDateTime guidanceTime = LocalDateTime.ofInstant(
                            Instant.ofEpochMilli(guidance.createdAtEpochMs), ZoneId.systemDefault())
                            .truncatedTo(ChronoUnit.MILLIS);
                    if (guidanceTime.isAfter(eventTime)) eventTime = guidanceTime;
                }
            }
            final LocalDateTime effectiveEventTime = eventTime;
            var byRef = new HashMap<String, AgentMemoryService.ExistingMemoryRef>();
            List<AgentMemoryExtractorClient.Operation> operations;
            if (config.conflictResolutionEnabled()) {
                String topicScene = null;
                if (config.effectiveSceneIsolation() && job.conversation != null) {
                    var recent = MemorySceneResolver.recentTurns(jdbc, job.user, job.conversation,
                            source.boundary, source.anchor, source.shifted);
                    var topic = MemorySceneResolver.resolveDetailed(null, recent);
                    if (topic.kind() == MemorySceneResolver.Kind.EXPLICIT_SCENE) topicScene = topic.sceneKey();
                }
                var existing = memories.selectForExtraction(job.user, inputs, topicScene);
                existing.forEach(row -> byRef.put(row.ref(), row));
                var turns = new ArrayList<AgentMemoryExtractorClient.InputTurn>();
                for (int i = 0; i < inputs.size(); i++)
                    turns.add(new AgentMemoryExtractorClient.InputTurn(i + 1,
                            i == 0 ? "user_message" : "user_guidance", inputs.get(i)));
                operations = extractor.extractWithConflictResolution(turns, existing, topicScene);
            } else {
                operations = extractor.extract(inputs).stream().map(c -> new AgentMemoryExtractorClient.Operation(
                        MemoryConflictResolver.Action.ADD, null, null, c.category(), c.content())).toList();
            }
            memories.locked(job.user, auth -> {
                if (!transition(job, "COMPLETED", null, 0, false)) throw new LostLease();
                if (auth.permits(job.authorization) && policy.check(job.user).allows(refs)) {
                    for (var op : operations) {
                        var target = byRef.get(op.targetRef());
                        boolean confirm = op.action() == MemoryConflictResolver.Action.SKIP && target != null;
                        memories.applyDecisionLocked(job.user, new AgentMemoryService.DecisionInput(
                                op.action(), confirm ? target.sceneKey() : op.sceneKey(),
                                confirm ? target.memoryKey() : op.memoryKey(),
                                confirm ? target.category() : op.category(),
                                confirm ? target.content() : op.content(), effectiveEventTime,
                                target == null ? null : target.memoryId(), target == null ? null : target.version(),
                                job.conversation,
                                job.run,
                                source.resources));
                    }
                }
                return null;
            });
        } catch (LostLease lost) {
            // 已由其他 worker 接管，禁止覆盖其状态。
        } catch (RuntimeException failure) {
            // 模型失败时授权也可能已变更，旧代次无需再进入重试队列。
            memories.locked(job.user, auth -> {
                if (!auth.permits(job.authorization)) return transition(job, "COMPLETED", null, 0, false);
                return transition(job, job.attempts >= config.extractionMaxAttempts() ? "FAILED" : "PENDING",
                        "MEMORY_EXTRACTION_FAILED", config.extractionRetryDelaySeconds(), false);
            });
        }
    }

    private static final class LostLease extends RuntimeException {}
}

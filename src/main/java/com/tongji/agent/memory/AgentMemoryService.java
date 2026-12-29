package com.tongji.agent.memory;

import com.tongji.agent.AgentRunState;
import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.context.ContextEnvelope.MemoryEntry;
import com.tongji.agent.context.ContextProjector;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import static com.tongji.agent.memory.MemoryStatus.*;
import static com.tongji.agent.memory.MemoryContentValidator.*;

@Service
public class AgentMemoryService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AgentMemoryProperties config;
    private final PostResourceAccessPolicy policy;
    private final ContextProjector projector;
    private final TransactionTemplate transaction;

    public AgentMemoryService(JdbcTemplate jdbc, ObjectMapper mapper, AgentMemoryProperties config,
                              PostResourceAccessPolicy policy, ContextProjector projector) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.config = config;
        this.policy = policy;
        this.projector = projector;
        transaction = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    public record Settings(boolean enabled, long authorizationVersion) {
        boolean permits(long version) { return enabled && authorizationVersion == version; }
    }
    public record Item(UUID memoryId, MemoryCategory category, String content, MemoryStatus status, int version,
                       String sourceConversationId, String sourceRunId, LocalDateTime createdAt, LocalDateTime updatedAt) {}
    public record Listing(boolean memoryEnabled, long authorizationVersion, List<Item> memories) {}
    public record ResolvedMemory(UUID memoryId, MemoryCategory category, String content,
                                 List<ReferencedResource> sourceResources) {
        public MemoryEntry entry() { return new MemoryEntry(category.name(), content); }
    }
    private record Row(Item item, List<ReferencedResource> refs) {
        ResolvedMemory resolve() { return new ResolvedMemory(item.memoryId, item.category, item.content, refs); }
    }
    private final RowMapper<Row> rows = (r,n) -> {
        var status = MemoryStatus.valueOf(r.getString("status"));
        return new Row(new Item(UUID.fromString(r.getString("memory_id")), MemoryCategory.valueOf(r.getString("category")),
                status == INVALIDATED ? "[来源站内资料已失效，内容已省略]" : r.getString("content"), status,
                r.getInt("version"), r.getString("source_conversation_id"), r.getString("source_run_id"),
                r.getObject("created_at", LocalDateTime.class), r.getObject("updated_at", LocalDateTime.class)),
                resources(r.getString("source_resources_json")));
    };

    List<ReferencedResource> resources(String json) {
        if (json == null) return List.of();
        try {
            return List.of(mapper.readValue(json, ReferencedResource[].class));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("MEMORY_SOURCE_INVALID");
        }
    }

    Settings settings(long user) { return settings(user, false); }

    private Settings settings(long user, boolean lock) {
        if (lock) jdbc.update("""
                INSERT INTO agent_memory_setting(user_id) VALUES(?) ON DUPLICATE KEY UPDATE user_id=user_id
                """, user);
        return jdbc.query("SELECT enabled,authorization_version FROM agent_memory_setting WHERE user_id=?"
                + (lock ? " FOR UPDATE" : ""), (r,n) -> new Settings(r.getBoolean(1), r.getLong(2)), user)
                .stream().findFirst().orElse(new Settings(true, 1));
    }

    <T> T locked(long user, Function<Settings,T> action) {
        return transaction.execute(tx -> action.apply(settings(user, true)));
    }

    Settings configure(long user, boolean enabled) {
        return locked(user, old -> {
            if (old.enabled == enabled) return old;
            jdbc.update("""
                    UPDATE agent_memory_setting SET enabled=?,authorization_version=authorization_version+1 WHERE user_id=?
                    """, enabled, user);
            return new Settings(enabled, old.authorizationVersion + 1);
        });
    }

    public void enqueue(AgentRunState state) {
        if (state.triggerSource() != AgentRunState.TriggerSource.USER_CHAT) return;
        var auth = settings(state.userId());
        if (!auth.enabled) return;
        try {
            jdbc.update("""
                    INSERT INTO agent_memory_job(user_id,run_id,conversation_id,authorization_version) VALUES(?,?,?,?)
                    """, state.userId(), state.runId().toString(), Objects.toString(state.conversationId(), null),
                    auth.authorizationVersion);
        } catch (DuplicateKeyException duplicate) {
            // 同一 Run 已入队。
        }
    }

    private boolean allowed(long user, Row row, PostResourceAccessPolicy.Check check, boolean readOnly) {
        if (check.allows(row.refs)) return true;
        if (!readOnly) locked(user, auth -> invalidate(user, row.item));
        return false;
    }

    private int invalidate(long user, Item item) {
        return jdbc.update("""
                UPDATE agent_memory SET status='INVALIDATED',content='',version=version+1
                WHERE user_id=? AND memory_id=? AND status=? AND version=?
                """, user, item.memoryId.toString(), item.status.name(), item.version);
    }

    public MemorySnapshot recallInitial(long user, String message) {
        return recallInitial(user, message, false);
    }

    public MemorySnapshot recallInitial(long user, String message, boolean readOnly) {
        var auth = settings(user);
        if (!auth.enabled) return new MemorySnapshot(auth.authorizationVersion, List.of());
        var candidates = jdbc.query("""
                SELECT * FROM agent_memory WHERE user_id=? AND status='ACTIVE'
                ORDER BY updated_at DESC,memory_id ASC LIMIT ?
                """, rows, user, config.maxActiveMemoriesPerUser());
        var query = tokens(message);
        var check = policy.check(user);
        record Ranked(Row row, int score) {}
        var ranked = new ArrayList<Ranked>();
        for (var row : candidates) {
            if (!allowed(user, row, check, readOnly)) continue;
            var terms = tokens(row.item.content);
            terms.retainAll(query);
            int score = terms.size() + switch (row.item.category) {
                case USER_PREFERENCE, CREATION_PREFERENCE -> 1;
                default -> 0;
            };
            if (score > 0) ranked.add(new Ranked(row, score));
        }
        // 稳定排序保留 SQL 的时间与 ID 次序。
        ranked.sort(Comparator.comparingInt(Ranked::score).reversed());
        var pins = new ArrayList<PinnedMemoryRef>();
        var entries = new ArrayList<MemoryEntry>();
        for (var candidate : ranked) {
            var item = candidate.row.item;
            entries.add(candidate.row.resolve().entry());
            if (projector.memoryJson(entries).toString().getBytes(StandardCharsets.UTF_8).length > config.maxRecalledBytes()) {
                entries.removeLast();
                continue;
            }
            pins.add(new PinnedMemoryRef(item.memoryId, item.version));
            if (pins.size() == config.maxRecalledMemories()) break;
        }
        return new MemorySnapshot(auth.authorizationVersion, pins);
    }

    public List<ResolvedMemory> resolveForTurn(long user, MemorySnapshot snapshot, PostResourceAccessPolicy.Check check) {
        return resolveForTurn(user, snapshot, check, false);
    }

    public List<ResolvedMemory> resolveForTurn(long user, MemorySnapshot snapshot, PostResourceAccessPolicy.Check check, boolean readOnly) {
        if (snapshot == null || snapshot.items().isEmpty() || !settings(user).permits(snapshot.authorizationVersion()))
            return List.of();
        var params = new ArrayList<Object>();
        params.add(user);
        snapshot.items().forEach(pin -> params.add(pin.memoryId().toString()));
        var byId = new HashMap<UUID,Row>();
        var placeholders = String.join(",", Collections.nCopies(snapshot.items().size(), "?"));
        jdbc.query("SELECT * FROM agent_memory WHERE user_id=? AND memory_id IN (" + placeholders + ")",
                rows, params.toArray()).forEach(row -> byId.put(row.item.memoryId, row));
        var result = new ArrayList<ResolvedMemory>();
        for (var pin : snapshot.items()) {
            var row = byId.get(pin.memoryId());
            if (row != null && row.item.status == ACTIVE && row.item.version == pin.version() && allowed(user, row, check, readOnly))
                result.add(row.resolve());
        }
        return result;
    }

    Listing list(long user, MemoryStatus status, MemoryCategory category) {
        if (status == DELETED) throw new IllegalArgumentException();
        var auth = settings(user);
        var check = policy.check(user);
        var result = new ArrayList<Item>();
        for (var row : jdbc.query("""
                SELECT * FROM agent_memory WHERE user_id=? AND status<>'DELETED' ORDER BY updated_at DESC,memory_id
                """, rows, user)) {
            Item item = row.item;
            if (category != null && category != item.category) continue;
            if (item.status != INVALIDATED && !allowed(user, row, check, false)) {
                if (status != INVALIDATED) continue;
                item = find(user, item.memoryId).item;
            }
            if (status == null ? item.status == ACTIVE || item.status == PAUSED : status == item.status) result.add(item);
        }
        return new Listing(auth.enabled, auth.authorizationVersion, result);
    }

    static class Problem extends RuntimeException {
        Problem(String code) { super("AGENT_MEMORY_" + code); }
    }

    private Row find(long user, UUID id) {
        return jdbc.query("SELECT * FROM agent_memory WHERE user_id=? AND memory_id=? AND status<>'DELETED'",
                rows, user, id.toString()).stream().findFirst().orElseThrow(() -> new Problem("NOT_FOUND"));
    }

    private boolean duplicate(long user, String key, String exclude, boolean automatic) {
        return !jdbc.queryForList("""
                SELECT 1 FROM agent_memory WHERE user_id=? AND normalized_key=? AND memory_id<>?
                AND (status IN ('ACTIVE','PAUSED') OR (status='DELETED' AND ?)) LIMIT 1
                """, user, key, exclude, automatic).isEmpty();
    }

    private boolean full(long user) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE user_id=? AND status='ACTIVE'",
                Integer.class, user) >= config.maxActiveMemoriesPerUser();
    }

    Item create(long user, MemoryCategory category, String content) {
        String value = validate(content);
        return locked(user, auth -> find(user, insert(user, category, value, null, null, null)).item);
    }

    UUID insert(long user, MemoryCategory category, String value, String conversation, String run, String refs) {
        String key = key(category, value);
        boolean automatic = run != null;
        if (duplicate(user, key, "", automatic)) {
            if (automatic) return null;
            throw new Problem("CONFLICT");
        }
        if (full(user)) {
            if (automatic) return null;
            throw new Problem("LIMIT_REACHED");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO agent_memory(memory_id,user_id,category,content,normalized_key,
                    source_conversation_id,source_run_id,source_resources_json) VALUES(?,?,?,?,?,?,?,?)
                """, id.toString(), user, category.name(), value, key, conversation, run, refs);
        return id;
    }

    Item patch(long user, UUID id, MemoryCategory category, String content, MemoryStatus status, Integer expected) {
        if (status == INVALIDATED || status == DELETED || status == null && content == null && category == null)
            throw new IllegalArgumentException();
        Item updated = locked(user, auth -> {
            var row = find(user, id);
            var old = row.item;
            if (old.status == INVALIDATED) throw new Problem("INVALIDATED");
            if (!policy.check(user).allows(row.refs)) {
                invalidate(user, old);
                return null;
            }
            if (expected != null && expected != old.version) throw new Problem("CONFLICT");
            var type = category == null ? old.category : category;
            var value = validate(content == null ? old.content : content);
            var next = status == null ? old.status : status;
            String key = key(type, value);
            if (duplicate(user, key, id.toString(), false)) throw new Problem("CONFLICT");
            if (next == ACTIVE && old.status == PAUSED && full(user)) throw new Problem("LIMIT_REACHED");
            jdbc.update("""
                    UPDATE agent_memory SET category=?,content=?,normalized_key=?,status=?,version=version+1
                    WHERE user_id=? AND memory_id=?
                    """, type.name(), value, key, next.name(), user, id.toString());
            return find(user, id).item;
        });
        // 失效标记必须先提交。
        if (updated == null) throw new Problem("INVALIDATED");
        return updated;
    }

    void delete(long user, UUID id) {
        locked(user, auth -> {
            if (jdbc.update("""
                    UPDATE agent_memory SET content='',status='DELETED',version=version+1
                    WHERE user_id=? AND memory_id=? AND status<>'DELETED'
                    """, user, id.toString()) != 1) throw new Problem("NOT_FOUND");
            return null;
        });
    }
}

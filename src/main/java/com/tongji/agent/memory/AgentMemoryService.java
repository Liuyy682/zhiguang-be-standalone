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
import java.time.temporal.ChronoUnit;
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
    public record Item(UUID memoryId, String sceneKey, MemoryKey memoryKey, MemoryCategory category, String content,
                       MemoryStatus status, int version, LocalDateTime eventTime, UUID supersedesId,
                       MemorySourceType sourceType, String sourceConversationId, String sourceRunId,
                       LocalDateTime createdAt, LocalDateTime updatedAt) {}
    public record Listing(boolean memoryEnabled, long authorizationVersion, List<Item> memories) {}
    public record ResolvedMemory(UUID memoryId, MemoryCategory category, String content,
                                 List<ReferencedResource> sourceResources, String sceneKey) {
        public ResolvedMemory(UUID id, MemoryCategory category, String content, List<ReferencedResource> refs) {
            this(id, category, content, refs, DEFAULT_SCENE);
        }
        public MemoryEntry entry() { return new MemoryEntry(category.name(), content, DEFAULT_SCENE.equals(sceneKey) ? null : sceneKey); }
    }
    public record DecisionInput(MemoryConflictResolver.Action requestedAction, String sceneKey, MemoryKey memoryKey,
                                MemoryCategory category, String content, LocalDateTime eventTime, UUID targetMemoryId,
                                Integer expectedTargetVersion, String sourceConversationId, String sourceRunId,
                                String sourceResourcesJson) {}
    public record ApplyResult(MemoryConflictResolver.Action action, MemoryConflictResolver.SkipReason skipReason,
                              UUID memoryId, UUID supersededMemoryId) {}

    private record Row(Item item, String normalizedKey, List<ReferencedResource> refs) {
        ResolvedMemory resolve() { return new ResolvedMemory(item.memoryId, item.category, item.content, refs, item.sceneKey); }
        MemoryConflictResolver.ExistingRecord toExisting() {
            return new MemoryConflictResolver.ExistingRecord(item.memoryId, item.sceneKey, item.memoryKey,
                    item.category, item.content, normalizedKey, item.status, item.version, item.eventTime,
                    item.sourceType);
        }
    }
    private final RowMapper<Row> rows = (r,n) -> {
        var status = MemoryStatus.valueOf(r.getString("status"));
        var supersedes = r.getString("supersedes_id");
        var eventTime = r.getObject("event_time", LocalDateTime.class);
        var updatedAt = r.getObject("updated_at", LocalDateTime.class);
        return new Row(new Item(
                UUID.fromString(r.getString("memory_id")),
                r.getString("scene_key"),
                MemoryKey.parseNullable(r.getString("memory_key")),
                MemoryCategory.valueOf(r.getString("category")),
                status == INVALIDATED ? "[来源站内资料已失效，内容已省略]" : r.getString("content"),
                status,
                r.getInt("version"),
                eventTime != null ? eventTime : updatedAt,
                supersedes == null ? null : UUID.fromString(supersedes),
                MemorySourceType.valueOf(r.getString("source_type")),
                r.getString("source_conversation_id"),
                r.getString("source_run_id"),
                r.getObject("created_at", LocalDateTime.class),
                updatedAt),
                r.getString("normalized_key"),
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
        return recallInitial(user, message, List.of(), readOnly);
    }

    private List<Row> candidates(long user) {
        String scope = config.effectiveSceneIsolation() ? "" : " AND scene_key='GLOBAL'";
        return jdbc.query("SELECT * FROM agent_memory WHERE user_id=? AND status='ACTIVE'" + scope
                + " ORDER BY updated_at DESC,memory_id ASC LIMIT ?", rows, user, config.maxActiveMemoriesPerUser());
    }

    public MemorySnapshot recallInitial(long user, String message, List<String> recent, boolean readOnly) {
        var auth = settings(user);
        if (!auth.enabled) return new MemorySnapshot(auth.authorizationVersion, List.of());
        boolean isolated = config.effectiveSceneIsolation();
        String scene = isolated ? MemorySceneResolver.resolve(message, recent) : DEFAULT_SCENE;
        var overridden = EnumSet.noneOf(MemoryKey.class);
        var query = tokens(message);
        var check = policy.check(user);
        record Ranked(Row row, int tier, int score) {}
        var ranked = new ArrayList<Ranked>();
        for (var row : candidates(user)) {
            if (!allowed(user, row, check, readOnly)) continue;
            boolean local = !DEFAULT_SCENE.equals(row.item.sceneKey);
            if (local && !scene.equals(row.item.sceneKey)) continue;
            var key = row.item.memoryKey;
            if (local && key != null && key.singleValue()) overridden.add(key);
            var terms = tokens(row.item.content);
            terms.retainAll(query);
            int score = terms.size() + switch (row.item.category) {
                case USER_PREFERENCE, CREATION_PREFERENCE -> 1;
                default -> 0;
            };
            int tier = isolated ? (local ? 2 : 0) + (key == null ? 0 : 1) : 0;
            if (local || score > 0) ranked.add(new Ranked(row, tier, score));
        }
        // 稳定排序保留 SQL 的时间与 ID 次序。
        ranked.removeIf(r -> r.tier == 1 && overridden.contains(r.row.item.memoryKey));
        ranked.sort(Comparator.comparingInt(Ranked::tier).thenComparingInt(Ranked::score).reversed());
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
        return list(user, status, category, null, null);
    }

    Listing list(long user, MemoryStatus status, MemoryCategory category, String scene, MemoryKey key) {
        if (status == DELETED) throw new IllegalArgumentException();
        var auth = settings(user);
        var check = policy.check(user);
        var result = new ArrayList<Item>();
        for (var row : jdbc.query("""
                SELECT * FROM agent_memory WHERE user_id=? AND status<>'DELETED' ORDER BY updated_at DESC,memory_id
                """, rows, user)) {
            Item item = row.item;
            if (scene != null && !scene.equals(item.sceneKey) || key != null && item.memoryKey != key) continue;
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

    private boolean duplicate(long user, String sceneKey, String key, String exclude, boolean automatic) {
        return !jdbc.queryForList("""
                SELECT 1 FROM agent_memory WHERE user_id=? AND scene_key=? AND normalized_key=? AND memory_id<>?
                AND (status IN ('ACTIVE','PAUSED') OR (status='DELETED' AND ?)) LIMIT 1
                """, user, sceneKey, key, exclude, automatic).isEmpty();
    }

    private int activeCount(long user) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE user_id=? AND status='ACTIVE'",
                Integer.class, user);
        return count == null ? 0 : count;
    }

    private boolean full(long user) {
        return activeCount(user) >= config.maxActiveMemoriesPerUser();
    }

    ApplyResult applyDecision(long user, DecisionInput input) {
        return locked(user, auth -> applyDecisionLocked(user, input));
    }

    record ExistingMemoryRef(String ref, UUID memoryId, int version, String sceneKey, MemoryKey memoryKey,
                             MemoryCategory category, String content, LocalDateTime eventTime, MemorySourceType sourceType) {}

    List<ExistingMemoryRef> selectForExtraction(long user, List<String> inputs) {
        return selectForExtraction(user, inputs, null);
    }

    List<ExistingMemoryRef> selectForExtraction(long user, List<String> inputs, String topicScene) {
        var current = MemorySceneResolver.resolveFromInputs(inputs);
        String focus = current.kind() == MemorySceneResolver.Kind.UNKNOWN && topicScene != null
                ? topicScene : current.sceneKey();
        java.util.function.Predicate<Item> preferred = i -> DEFAULT_SCENE.equals(i.sceneKey) || focus.equals(i.sceneKey);
        var singles = new ArrayList<Item>();
        var check = policy.check(user);
        var terms = tokens(String.join("\n", inputs));
        record Ranked(Item item, long score) {}
        var selected = new ArrayList<Item>();
        var multi = new ArrayList<Ranked>();
        var text = new ArrayList<Ranked>();
        for (var row : candidates(user)) {
            if (!MemorySceneResolver.isControlledScene(row.item.sceneKey)) continue;
            if (!allowed(user, row, check, true)) continue;
            var item = row.item;
            if (item.memoryKey != null && item.memoryKey.singleValue()) {
                singles.add(item);
            } else {
                long score = tokens(item.content).stream().filter(terms::contains).count();
                (item.memoryKey == null ? text : multi).add(new Ranked(item, score));
            }
        }
        singles.stream().sorted(Comparator.comparing(preferred::test).reversed())
                .limit(config.maxPreExtractionStructuredMemories()).forEach(selected::add);
        var ranking = Comparator.comparing((Ranked r) -> preferred.test(r.item))
                .thenComparingLong(Ranked::score).reversed();
        multi.stream().sorted(ranking).limit(config.maxPreExtractionStructuredMemories() - selected.size())
                .map(Ranked::item).forEach(selected::add);
        text.stream().sorted(ranking).limit(config.maxPreExtractionTextMemories())
                .map(Ranked::item).forEach(selected::add);
        var result = new ArrayList<ExistingMemoryRef>();
        for (var item : selected)
            result.add(new ExistingMemoryRef("M" + (result.size() + 1), item.memoryId, item.version, item.sceneKey,
                    item.memoryKey, item.category, item.content, item.eventTime, item.sourceType));
        return result;
    }

    private String mergedResources(String current, List<ReferencedResource> previous) {
        if (previous.isEmpty()) return current;
        var merged = new LinkedHashSet<>(resources(current));
        merged.addAll(previous);
        try {
            return mapper.writeValueAsString(merged);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("MEMORY_RESOURCES_INVALID", error);
        }
    }

    ApplyResult applyDecisionLocked(long user, DecisionInput input) {
        Objects.requireNonNull(input, "记忆决策输入不能为空");
        Objects.requireNonNull(input.requestedAction(), "记忆决策动作不能为空");
        Objects.requireNonNull(input.category(), "记忆分类不能为空");
        String sceneKey = normalizeSceneKey(input.sceneKey());
        MemoryKey memoryKey = input.memoryKey();
        String value = validate(input.content());
        String normalizedKey = key(input.category(), value);
        LocalDateTime eventTime = (input.eventTime() != null ? input.eventTime() : LocalDateTime.now())
                .truncatedTo(ChronoUnit.MILLIS);

        var check = policy.check(user);
        var checked = new HashMap<UUID, Boolean>();
        var sources = new HashMap<UUID, List<ReferencedResource>>();
        java.util.function.Predicate<Row> eligible = row -> {
            var item = row.item;
            if (item.status != ACTIVE && item.status != PAUSED) return true;
            return checked.computeIfAbsent(item.memoryId, ignored -> {
                if (!check.allows(row.refs)) {
                    invalidate(user, item);
                    return false;
                }
                sources.put(item.memoryId, row.refs);
                return true;
            });
        };
        List<MemoryConflictResolver.ExistingRecord> sameNormalizedKeyRows = jdbc.query("""
                SELECT * FROM agent_memory WHERE user_id=? AND scene_key=? AND normalized_key=?
                ORDER BY updated_at DESC,memory_id ASC
                """, rows, user, sceneKey, normalizedKey).stream().filter(eligible).map(Row::toExisting).toList();

        List<MemoryConflictResolver.ExistingRecord> sameSlotRows = List.of();
        if (memoryKey != null && memoryKey.singleValue()) {
            sameSlotRows = jdbc.query("""
                    SELECT * FROM agent_memory WHERE user_id=? AND scene_key=? AND memory_key=?
                    AND status IN ('ACTIVE','PAUSED') ORDER BY updated_at DESC,memory_id ASC
                    """, rows, user, sceneKey, memoryKey.name()).stream().filter(eligible).map(Row::toExisting).toList();
        }

        MemoryConflictResolver.ExistingRecord explicitTarget = null;
        if (input.targetMemoryId() != null) {
            explicitTarget = jdbc.query("SELECT * FROM agent_memory WHERE user_id=? AND memory_id=?",
                    rows, user, input.targetMemoryId().toString()).stream().filter(eligible).findFirst().map(Row::toExisting).orElse(null);
        }

        var cmd = new MemoryConflictResolver.Command(
                input.requestedAction(), sceneKey, memoryKey, input.category(), value, normalizedKey,
                eventTime, input.targetMemoryId(), input.expectedTargetVersion(), MemorySourceType.AUTO);
        var resolution = MemoryConflictResolver.resolve(cmd, sameNormalizedKeyRows, sameSlotRows,
                explicitTarget, activeCount(user), config.maxActiveMemoriesPerUser());

        return switch (resolution.action()) {
            case SKIP -> {
                if (resolution.advanceEventTime() && resolution.targetMemoryId() != null) {
                    jdbc.update("""
                            UPDATE agent_memory SET event_time=?
                            WHERE user_id=? AND memory_id=? AND status='ACTIVE' AND version=? AND event_time<?
                            """, eventTime, user, resolution.targetMemoryId().toString(),
                            resolution.expectedTargetVersion(), eventTime);
                }
                yield new ApplyResult(MemoryConflictResolver.Action.SKIP, resolution.reason(),
                        resolution.targetMemoryId(), null);
            }
            case ADD -> {
                UUID id = UUID.randomUUID();
                insertRow(id, user, sceneKey, memoryKey, input.category(), value, normalizedKey, eventTime,
                        null, MemorySourceType.AUTO, input.sourceConversationId(), input.sourceRunId(),
                        input.sourceResourcesJson());
                yield new ApplyResult(MemoryConflictResolver.Action.ADD, MemoryConflictResolver.SkipReason.NONE,
                        id, null);
            }
            case SUPERSEDE -> {
                UUID targetId = resolution.targetMemoryId();
                // 先置旧行为 SUPERSEDED 释放单值生成列唯一槽位，再插入新 ACTIVE 行。
                int updated = jdbc.update("""
                        UPDATE agent_memory SET status='SUPERSEDED',version=version+1
                        WHERE user_id=? AND memory_id=? AND status='ACTIVE' AND version=?
                        """, user, targetId.toString(), resolution.expectedTargetVersion());
                if (updated != 1) throw new IllegalStateException("AGENT_MEMORY_SUPERSEDE_CONFLICT");
                UUID id = UUID.randomUUID();
                insertRow(id, user, sceneKey, memoryKey, input.category(), value, normalizedKey, eventTime,
                        targetId, MemorySourceType.AUTO, input.sourceConversationId(), input.sourceRunId(),
                        mergedResources(input.sourceResourcesJson(), sources.get(targetId)));
                yield new ApplyResult(MemoryConflictResolver.Action.SUPERSEDE, MemoryConflictResolver.SkipReason.NONE,
                        id, targetId);
            }
        };
    }

    private void insertRow(UUID id, long user, String sceneKey, MemoryKey memoryKey, MemoryCategory category,
                           String value, String normalizedKey, LocalDateTime eventTime, UUID supersedesId,
                           MemorySourceType sourceType, String conversation, String run, String refs) {
        int singleValue = memoryKey != null && memoryKey.singleValue() ? 1 : 0;
        jdbc.update("""
                INSERT INTO agent_memory(memory_id,user_id,scene_key,memory_key,single_value,category,content,
                    normalized_key,event_time,supersedes_id,source_type,source_conversation_id,source_run_id,
                    source_resources_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id.toString(), user, sceneKey, memoryKey == null ? null : memoryKey.name(), singleValue,
                category.name(), value, normalizedKey, eventTime,
                supersedesId == null ? null : supersedesId.toString(), sourceType.name(), conversation, run, refs);
    }

    Item create(long user, MemoryCategory category, String content) {
        return create(user, DEFAULT_SCENE, null, category, content);
    }

    private void checkSlot(long user, String scene, MemoryKey key, String exclude) {
        if (key != null && key.singleValue() && !jdbc.queryForList("""
                SELECT 1 FROM agent_memory WHERE user_id=? AND scene_key=? AND memory_key=?
                AND status='ACTIVE' AND memory_id<>? LIMIT 1
                """, user, scene, key.name(), exclude).isEmpty()) throw new Problem("CONFLICT");
    }

    Item create(long user, String scene, MemoryKey key, MemoryCategory category, String content) {
        String value = validate(content);
        return locked(user, auth -> find(user, insert(user, scene, key, category, value, null, null, null)).item);
    }

    UUID insert(long user, MemoryCategory category, String value, String conversation, String run, String refs) {
        return insert(user, DEFAULT_SCENE, null, category, value, conversation, run, refs);
    }

    private UUID insert(long user, String scene, MemoryKey slot, MemoryCategory category, String value,
                        String conversation, String run, String refs) {
        String key = key(category, value);
        boolean automatic = run != null;
        if (duplicate(user, scene, key, "", automatic)) {
            if (automatic) return null;
            throw new Problem("CONFLICT");
        }
        checkSlot(user, scene, slot, "");
        if (full(user)) {
            if (automatic) return null;
            throw new Problem("LIMIT_REACHED");
        }
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        insertRow(id, user, scene, slot, category, value, key, now, null,
                automatic ? MemorySourceType.AUTO : MemorySourceType.MANUAL, conversation, run, refs);
        return id;
    }

    Item patch(long user, UUID id, MemoryCategory category, String content, MemoryStatus status, Integer expected) {
        return patch(user, id, null, false, null, category, content, status, expected);
    }

    Item patch(long user, UUID id, String scene, boolean provided, MemoryKey slot, MemoryCategory category,
               String content, MemoryStatus status, Integer expected) {
        if (status == INVALIDATED || status == DELETED || status == SUPERSEDED
                || status == null && content == null && category == null && scene == null && !provided)
            throw new IllegalArgumentException();
        Item updated = locked(user, auth -> {
            var row = find(user, id);
            var old = row.item;
            if (old.status == INVALIDATED) throw new Problem("INVALIDATED");
            if (old.status == SUPERSEDED) throw new Problem("SUPERSEDED");
            if (!policy.check(user).allows(row.refs)) {
                invalidate(user, old);
                return null;
            }
            if (expected != null && expected != old.version) throw new Problem("CONFLICT");
            var type = category == null ? old.category : category;
            var value = validate(content == null ? old.content : content);
            var next = status == null ? old.status : status;
            String key = key(type, value);
            String nextScene = scene == null ? old.sceneKey : scene;
            MemoryKey nextKey = provided ? slot : old.memoryKey;
            if (next == ACTIVE) checkSlot(user, nextScene, nextKey, id.toString());
            if (duplicate(user, nextScene, key, id.toString(), false)) throw new Problem("CONFLICT");
            if (next == ACTIVE && old.status == PAUSED && full(user)) throw new Problem("LIMIT_REACHED");
            boolean edited = content != null || category != null || scene != null || provided;
            jdbc.update("""
                    UPDATE agent_memory SET category=?,content=?,normalized_key=?,status=?,scene_key=?,
                        memory_key=?,single_value=?,source_type=IF(?,'MANUAL',source_type),
                        event_time=IF(?,NOW(3),event_time),version=version+1 WHERE user_id=? AND memory_id=?
                    """, type.name(), value, key, next.name(), nextScene, nextKey == null ? null : nextKey.name(),
                    nextKey != null && nextKey.singleValue(), edited, edited, user, id.toString());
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

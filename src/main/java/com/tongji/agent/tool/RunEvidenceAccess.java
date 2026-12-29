package com.tongji.agent.tool;

import com.tongji.agent.security.PostResourceAccessPolicy;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.security.ResourceReferenceExtractor;
import com.tongji.agent.model.AgentModel.HistoryEntry;
import com.tongji.agent.model.AgentModel.ToolExchange;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.context.CanonicalJson;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class RunEvidenceAccess {
    private final long owner;
    private final UUID runId;
    private final Map<Integer, String> ids;
    private final Map<String, StoredResult> results = new HashMap<>();

    private final Map<String, List<ReferencedResource>> refs = new HashMap<>();
    private final PostResourceAccessPolicy policy;

    private RunEvidenceAccess(long owner, UUID runId, List<HistoryEntry> history, PostResourceAccessPolicy policy) {
        this.policy = policy;
        this.owner = owner;
        this.runId = runId;
        ids = indexHistory(history);
        ids.forEach((index, id) -> {
            var exchange = (ToolExchange) history.get(index);
            refs.put(id, ResourceReferenceExtractor.extract(exchange));
            var observation = exchange.observation();
            String json = CanonicalJson.serialize(observation.data());
            results.put(id, new StoredResult(id, exchange.toolCall().name(), json,
                    json.codePointCount(0, json.length()),
                    observation.images().stream().map(PostImagesTool.Image::index).toList()));
        });
    }

    public static RunEvidenceAccess forRun(AgentRunState state) {
        return forRun(state, null);
    }

    public static RunEvidenceAccess forRun(AgentRunState state, PostResourceAccessPolicy policy) {
        return new RunEvidenceAccess(state.userId(), state.runId(), state.history(), policy);
    }

    List<ReferencedResource> references(String id) {
        return refs.getOrDefault(id, List.of());
    }

    public static Map<Integer, String> indexHistory(List<HistoryEntry> history) {
        Map<Integer, String> ids = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i) instanceof ToolExchange exchange && !exchange.observation().authorizationRejected()
                    && !ReadSkillTool.NAME.equals(exchange.toolCall().name())
                    && !ReadResultTool.NAME.equals(exchange.toolCall().name())) {
                ids.put(i, String.format(Locale.ROOT, "result_%02d", ids.size() + 1));
            }
        }
        return Map.copyOf(ids);
    }

    public Map<Integer, String> resultIdsByHistoryIndex() {
        return ids;
    }

    public Optional<StoredResult> find(long userId, UUID requestRunId, String id) {
        if (owner != userId || requestRunId == null || !requestRunId.equals(runId)) return Optional.empty();
        if (policy != null && !policy.check(owner).allows(references(id))) return Optional.empty();
        return Optional.ofNullable(results.get(id));
    }

    public record StoredResult(String resultId, String sourceTool, String canonicalJson, int totalCodePoints,
                               List<Integer> availableImageIndexes) {
        public StoredResult {
            availableImageIndexes = List.copyOf(availableImageIndexes);
        }
    }
}

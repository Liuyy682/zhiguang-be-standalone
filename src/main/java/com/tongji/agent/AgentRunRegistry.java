package com.tongji.agent;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
public class AgentRunRegistry {

    private static final int MAX_MESSAGES_PER_RUN = 8;

    private final ConcurrentMap<RunKey, Run> runs = new ConcurrentHashMap<>();

    public Optional<Run> open(long userId, UUID runId) {
        RunKey key = new RunKey(userId, runId);
        Run run = new Run(this, key);
        return runs.putIfAbsent(key, run) == null ? Optional.of(run) : Optional.empty();
    }

    public Submission submit(long userId, UUID runId, UUID messageId, String message) {
        Run run = runs.get(new RunKey(userId, runId));
        return run == null ? Submission.NOT_FOUND : run.submit(messageId, message);
    }

    public enum Submission {
        ACCEPTED,
        NOT_FOUND,
        CONFLICT,
        LIMIT_REACHED
    }

    record Guidance(UUID messageId, String message) {
    }

    private record RunKey(long userId, UUID runId) {
    }

    public static final class Run {
        private final AgentRunRegistry registry;
        private final RunKey key;
        private final Map<UUID, String> messages = new HashMap<>();
        private final ArrayDeque<Guidance> pending = new ArrayDeque<>();
        private boolean closed;
        private List<UUID> unappliedMessageIds;

        private Run(AgentRunRegistry registry, RunKey key) {
            this.registry = registry;
            this.key = key;
        }

        public UUID runId() {
            return key.runId();
        }

        private synchronized Submission submit(UUID messageId, String message) {
            if (closed) {
                return Submission.NOT_FOUND;
            }
            String existing = messages.get(messageId);
            if (existing != null) {
                return existing.equals(message) ? Submission.ACCEPTED : Submission.CONFLICT;
            }
            if (messages.size() >= MAX_MESSAGES_PER_RUN) {
                return Submission.LIMIT_REACHED;
            }
            messages.put(messageId, message);
            pending.addLast(new Guidance(messageId, message));
            return Submission.ACCEPTED;
        }

        synchronized List<Guidance> drain() {
            List<Guidance> guidance = new ArrayList<>(pending);
            pending.clear();
            return guidance;
        }

        public synchronized List<UUID> finish() {
            if (closed) {
                return unappliedMessageIds;
            }
            closed = true;
            unappliedMessageIds = pending.stream().map(Guidance::messageId).toList();
            pending.clear();
            registry.runs.remove(key, this);
            return unappliedMessageIds;
        }
    }
}

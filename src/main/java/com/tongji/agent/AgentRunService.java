package com.tongji.agent;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class AgentRunService {
    private final AgentRunRepository repository;
    private final AgentRunRegistry registry;

    public AgentRunService(AgentRunRepository repository, AgentRunRegistry registry) {
        this.repository = repository;
        this.registry = registry;
    }

    public Submission submit(long userId, UUID runId, String message) {
        var state = AgentRunState.queued(message, userId, runId);
        try {
            repository.create(state);
        } catch (DuplicateKeyException conflict) {
            state = repository.load(userId, runId)
                    .filter(existing -> existing.mode() == AgentRunState.Mode.ASYNC && existing.message().equals(message))
                    .orElseThrow(() -> new AgentLoop.RunAlreadyExistsException(conflict));
        }
        return new Submission(runId, state.status().name().toLowerCase(Locale.ROOT));
    }

    public Optional<AgentRunRepository.Snapshot> get(long userId, UUID runId) {
        return repository.getSnapshot(userId, runId);
    }

    public AgentRunRegistry.Submission guide(long userId, UUID runId, UUID messageId, String message) {
        var result = registry.submit(userId, runId, messageId, message);
        return result == AgentRunRegistry.Submission.NOT_FOUND
                ? repository.submitGuidance(userId, runId, messageId, message) : result;
    }

    public record Submission(UUID runId, String status) {}
}

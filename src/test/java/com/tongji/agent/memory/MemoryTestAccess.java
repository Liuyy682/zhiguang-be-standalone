package com.tongji.agent.memory;

import java.util.UUID;

import static org.mockito.Mockito.*;

public final class MemoryTestAccess {
    private MemoryTestAccess() {}

    public static void verifyNeverLocked(AgentMemoryService service) {
        verify(service, never()).locked(anyLong(), any());
    }

    public static void processWorkerJob(AgentMemoryJobs jobs, UUID id) {
        jobs.process(new AgentMemoryJobs.Job(1, id.toString(), null, 1, "worker", 1, 1));
    }

    public static final class Job {
        private final AgentMemoryJobs.Job delegate;

        private Job(AgentMemoryJobs.Job delegate) {
            this.delegate = delegate;
        }

        public long fence() {
            return delegate.fence();
        }
    }

    public static Job claim(AgentMemoryJobs service) {
        var job = service.claim();
        return job == null ? null : new Job(job);
    }

    public static void process(AgentMemoryJobs service, Job job) {
        service.process(job.delegate);
    }

    public static AgentMemoryService.Settings settings(AgentMemoryService service, long user) {
        return service.settings(user);
    }

    public static AgentMemoryService.Settings configure(AgentMemoryService service, long user, boolean enabled) {
        return service.configure(user, enabled);
    }

    public static AgentMemoryService.Listing list(AgentMemoryService service, long user, MemoryStatus status,
                                                   MemoryCategory category) {
        return service.list(user, status, category);
    }

    public static AgentMemoryService.Item create(AgentMemoryService service, long user, MemoryCategory category,
                                                 String value) {
        return service.create(user, category, value);
    }

    public static AgentMemoryService.Item patch(AgentMemoryService service, long user, UUID id, MemoryCategory category,
                                                String value, MemoryStatus status, Integer version) {
        return service.patch(user, id, category, value, status, version);
    }

    public static void delete(AgentMemoryService service, long user, UUID id) {
        service.delete(user, id);
    }

    public static AgentMemoryService.ApplyResult applyDecision(AgentMemoryService service, long user,
                                                               AgentMemoryService.DecisionInput input) {
        return service.applyDecision(user, input);
    }

    public static java.util.List<String> selected(AgentMemoryService service, long user, String input) {
        return service.selectForExtraction(user, java.util.List.of(input)).stream()
                .map(AgentMemoryService.ExistingMemoryRef::content).toList();
    }

    public static void verifyNoSelection(AgentMemoryService service) {
        verify(service, never()).selectForExtraction(anyLong(), anyList());
        verify(service, never()).selectForExtraction(anyLong(), anyList(), nullable(String.class));
    }
}

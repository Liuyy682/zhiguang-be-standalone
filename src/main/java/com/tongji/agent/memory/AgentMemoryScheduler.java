package com.tongji.agent.memory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import java.util.concurrent.RejectedExecutionException;

@Component
public class AgentMemoryScheduler {
    private final AgentMemoryJobs service;
    private final ThreadPoolTaskExecutor executor;

    public AgentMemoryScheduler(AgentMemoryJobs service,
            @Qualifier("agentMemoryExecutor") ThreadPoolTaskExecutor executor) {
        this.service = service;
        this.executor = executor;
    }

    @Scheduled(fixedDelayString="${agent.memory.extraction-poll-interval-ms:5000}")
    public void poll() {
        int available = executor.getMaxPoolSize() - executor.getActiveCount();
        for (int i = 0; i < available; i++) {
            var job = service.claim();
            if (job == null) return;
            try {
                executor.execute(() -> service.process(job));
            } catch (RejectedExecutionException rejected) {
                service.release(job);
                return;
            }
        }
    }
}

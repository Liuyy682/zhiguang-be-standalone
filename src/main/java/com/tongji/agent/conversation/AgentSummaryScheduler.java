package com.tongji.agent.conversation;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import java.util.concurrent.RejectedExecutionException;

@Component
public class AgentSummaryScheduler {
    private final AgentSummaryService service;
    private final ThreadPoolTaskExecutor executor;

    public AgentSummaryScheduler(AgentSummaryService service,
            @Qualifier("agentSummaryExecutor") ThreadPoolTaskExecutor executor) {
        this.service = service;
        this.executor = executor;
    }

    @Scheduled(fixedDelayString="${agent.conversation.summary-poll-interval-ms:5000}")
    public void poll() {
        int available = executor.getMaxPoolSize() - executor.getActiveCount();
        for (int i = 0; i < available; i++) {
            var job = service.claim();
            if (job == null) return;
            try {
                executor.execute(() -> service.process(job));
            } catch (RejectedExecutionException rejected) {
                service.fail(job, "摘要线程池繁忙");
                return;
            }
        }
    }
}

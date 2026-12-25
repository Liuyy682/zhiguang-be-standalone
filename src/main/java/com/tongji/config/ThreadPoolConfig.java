package com.tongji.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class ThreadPoolConfig {
    // 显式保留普通 @Scheduled 任务的调度器，避免轮询和续租共用线程。
    @Bean
    public ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }

    @Bean
    public ThreadPoolTaskScheduler agentLeaseScheduler(
            @Value("${agent.task-threads:2}") int taskThreads,
            @Value("${agent.run-threads:4}") int runThreads) {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(taskThreads + runThreads);
        scheduler.setThreadNamePrefix("AgentLease-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    @Bean(name = "taskExecutor")
    public ThreadPoolTaskExecutor taskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(10);
        executor.setMaxPoolSize(50);
        executor.setQueueCapacity(200);
        executor.setKeepAliveSeconds(30);
        executor.setThreadNamePrefix("NoteExecutor-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    @Bean
    public ThreadPoolTaskExecutor agentRunExecutor(@Value("${agent.run-threads:4}") int threads) {
        return agentExecutor("AgentRun-", threads);
    }

    @Bean
    public ThreadPoolTaskExecutor agentTaskExecutor(@Value("${agent.task-threads:2}") int threads) {
        return agentExecutor("AgentTask-", threads);
    }

    @Bean
    public ThreadPoolTaskExecutor agentSummaryExecutor() {
        return agentExecutor("AgentSummary-", 2);
    }

    @Bean
    public ThreadPoolTaskExecutor agentMemoryExecutor() {
        return agentExecutor("AgentMemory-", 2);
    }

    private ThreadPoolTaskExecutor agentExecutor(String prefix, int threads) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix(prefix);
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(0);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        return executor;
    }
}

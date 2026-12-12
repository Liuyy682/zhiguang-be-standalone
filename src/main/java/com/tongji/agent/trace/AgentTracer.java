package com.tongji.agent.trace;

@FunctionalInterface
public interface AgentTracer {
    void record(AgentTraceEvent event);
}

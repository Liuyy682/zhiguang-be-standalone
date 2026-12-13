package com.tongji.agent.tool;

import com.tongji.agent.AgentRunState;

public record ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode) {
    public ToolInvocationContext(long userId, boolean executionAllowed) {
        this(userId, executionAllowed, AgentRunState.Mode.SYNC);
    }

    public ToolInvocationContext {
        if (mode == null) throw new IllegalArgumentException("Agent 工具运行模式不能为空");
    }
}

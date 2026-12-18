package com.tongji.agent.tool;

import com.tongji.agent.AgentRunState;
import com.tongji.agent.ReportDeadline;

public record ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode,
                                    ReportDeadline deadline) {
    public ToolInvocationContext(long userId, boolean executionAllowed, AgentRunState.Mode mode) {
        this(userId, executionAllowed, mode, ReportDeadline.unlimited());
    }

    public ToolInvocationContext(long userId, boolean executionAllowed) {
        this(userId, executionAllowed, AgentRunState.Mode.SYNC);
    }

    public ToolInvocationContext {
        if (deadline == null) throw new IllegalArgumentException("工具执行期限不能为空");
        if (mode == null) throw new IllegalArgumentException("Agent 工具运行模式不能为空");
    }
}

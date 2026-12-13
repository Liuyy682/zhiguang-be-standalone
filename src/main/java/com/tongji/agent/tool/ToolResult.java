package com.tongji.agent.tool;

import java.util.UUID;

/** 工具执行的已完成观察，或交给后台任务处理的操作标识。 */
public sealed interface ToolResult permits ToolResult.Completed, ToolResult.Pending {

    record Completed(ToolRegistry.Observation observation) implements ToolResult {
        public Completed {
            if (observation == null) throw new IllegalArgumentException("工具观察不能为空");
        }
    }

    record Pending(UUID operationId) implements ToolResult {
        public Pending {
            if (operationId == null) throw new IllegalArgumentException("后台操作标识不能为空");
        }
    }
}

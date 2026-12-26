package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;

/** 工具执行的已完成观察、交给后台任务处理的操作标识，或等待人工确认的审批请求。 */
public sealed interface ToolResult permits ToolResult.Completed, ToolResult.Pending, ToolResult.ApprovalRequired {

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

    record ApprovalRequired(UUID approvalId, ObjectNode preview) implements ToolResult {
        public ApprovalRequired {
            if (approvalId == null || preview == null) {
                throw new IllegalArgumentException("人工审批标识和预览不能为空");
            }
            preview = preview.deepCopy();
        }
    }
}

package com.tongji.agent.tool;

import java.util.List;

public record ToolDefinition(String name, String description, List<ToolParameter> parameters, boolean requiresApproval) {

    public ToolDefinition(String name, String description, List<ToolParameter> parameters) {
        this(name, description, parameters, false);
    }

    public ToolDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("工具名称不能为空");
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("工具说明不能为空");
        }
        parameters = List.copyOf(parameters);
    }
}

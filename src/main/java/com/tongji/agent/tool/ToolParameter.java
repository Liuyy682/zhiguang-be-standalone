package com.tongji.agent.tool;

import java.util.Objects;

public record ToolParameter(String name, String type, String description, boolean required) {

    public ToolParameter {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("工具参数名称不能为空");
        }
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("工具参数类型不能为空");
        }
        Objects.requireNonNull(description, "工具参数说明不能为空");
    }
}

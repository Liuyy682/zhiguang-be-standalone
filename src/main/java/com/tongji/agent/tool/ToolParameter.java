package com.tongji.agent.tool;

import java.util.Objects;
import java.util.Set;

public record ToolParameter(String name, String type, String description, boolean required, String itemType) {
    private static final Set<String> SCALARS = Set.of("string", "integer", "number", "boolean");

    public ToolParameter(String name, String type, String description, boolean required) {
        this(name, type, description, required, null);
    }

    public ToolParameter {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("工具参数名称不能为空");
        }
        if (type == null || !(SCALARS.contains(type) || "object".equals(type) || "array".equals(type))) {
            throw new IllegalArgumentException("工具参数类型无效");
        }
        if ("array".equals(type) ? itemType == null || !SCALARS.contains(itemType) : itemType != null) {
            throw new IllegalArgumentException("工具参数元素类型无效");
        }
        Objects.requireNonNull(description, "工具参数说明不能为空");
    }
}

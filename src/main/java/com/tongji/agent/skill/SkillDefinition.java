package com.tongji.agent.skill;

import java.nio.charset.StandardCharsets;
import java.util.List;

public record SkillDefinition(String name, String description, List<String> tools, String instructions) {
    public static boolean validName(String name) {
        return name != null && name.matches("[a-z0-9-]{1,64}");
    }

    public SkillDefinition {
        if (!validName(name) || description == null || description.isBlank()
                || description.codePointCount(0, description.length()) > 200
                || tools == null || tools.isEmpty() || tools.stream().anyMatch(t -> t == null || t.isBlank())
                || instructions == null || instructions.isBlank()
                || instructions.getBytes(StandardCharsets.UTF_8).length > 2048) {
            throw new IllegalArgumentException("技能定义无效：" + name);
        }
        tools = tools.stream().distinct().toList();
    }
}

package com.tongji.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.skill.SkillDefinition;
import com.tongji.agent.skill.SkillRegistry;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
public final class ReadSkillTool implements AgentTool<String, ReadSkillTool.Observation> {
    public static final String NAME = "read_skill";
    private final SkillRegistry registry;

    public ReadSkillTool(SkillRegistry registry) { this.registry = registry; }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(NAME, "加载目录中的技能，下一轮可使用对应工具。", List.of(
                new ToolParameter("skill", "string", "技能名 [a-z0-9-]{1,64}", true)));
    }

    @Override
    public Optional<String> parseArguments(ObjectNode raw) {
        if (raw == null || raw.size() != 1) return Optional.empty();
        return Optional.ofNullable(raw.path("skill").textValue()).filter(SkillDefinition::validName);
    }

    @Override
    public Optional<Observation> authorizationRejection(String skill, ToolInvocationContext context) {
        if (context.skillAccess() == null || !context.skillAccess().containsKey(skill)) {
            return Optional.of(new Observation(skill, "unavailable", null, List.of()));
        }
        return Optional.empty();
    }

    @Override
    public Observation execute(String skill, ToolInvocationContext context) {
        var definition = registry.skills().stream().filter(s -> s.name().equals(skill)).findFirst().orElseThrow();
        return new Observation(skill, "ok", definition.description(), context.skillAccess().get(skill));
    }

    public record Observation(String skill, String status, String description, List<String> unlockedTools) {}
}

package com.tongji.agent.skill;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.agent.tool.ReadResultTool;
import com.tongji.agent.tool.ReadSkillTool;
import com.tongji.agent.tool.ToolDefinition;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public final class SkillRegistry {
    private final List<SkillDefinition> skills;
    private final Set<String> publicTools;

    public SkillRegistry() {
        this(load(new PathMatchingResourcePatternResolver()), Set.of(ReadSkillTool.NAME, ReadResultTool.NAME, com.tongji.agent.tool.ReadHistoryTool.NAME));
    }

    private SkillRegistry(List<SkillDefinition> skills, Set<String> publicTools) {
        this.publicTools = Set.copyOf(publicTools);
        this.skills = skills.stream().sorted(Comparator.comparing(SkillDefinition::name)).toList();
        var names = new HashSet<String>();
        for (var skill : skills) {
            if (!names.add(skill.name())) throw new IllegalStateException("技能重名：" + skill.name());
            if (skill.tools().stream().anyMatch(publicTools::contains)) {
                throw new IllegalStateException("技能包含公共工具：" + skill.name());
            }
        }
    }

    public static SkillRegistry of(List<SkillDefinition> skills, Set<String> publicTools) {
        if (skills.isEmpty()) throw new IllegalStateException("技能目录为空");
        return new SkillRegistry(skills, publicTools);
    }

    public static SkillRegistry empty() { return new SkillRegistry(List.of(), Set.of()); }
    public boolean enabled() { return !skills.isEmpty(); }
    public List<SkillDefinition> skills() { return skills; }
    public Set<String> publicTools() { return publicTools; }

    public void validate(List<ToolDefinition> definitions) {
        if (!enabled()) return;
        var registered = definitions.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        for (var skill : skills) {
            for (var tool : skill.tools()) {
                if (!registered.contains(tool)) throw new IllegalStateException("技能工具未注册：" + tool);
            }
        }
        registered.removeAll(publicTools);
        skills.forEach(skill -> registered.removeAll(skill.tools()));
        if (!registered.isEmpty()) throw new IllegalStateException("工具缺少技能归属：" + registered);
    }

    private record Metadata(String name, String description, List<String> tools) {}

    static List<SkillDefinition> load(ResourcePatternResolver resolver) {
        var reader = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .withCoercionConfig(LogicalType.Textual, config -> config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
                .build().readerFor(Metadata.class);
        var skills = new ArrayList<SkillDefinition>();
        try {
            for (var file : resolver.getResources("classpath*:agent/skills/*/skill.json")) {
                Metadata meta = reader.readValue(file.getContentAsByteArray());
                if (meta == null || !SkillDefinition.validName(meta.name())
                        || !file.getURL().getPath().endsWith("/" + meta.name() + "/skill.json")) {
                    throw new IllegalStateException("技能与目录不匹配：" + file);
                }
                var bytes = file.createRelative("SKILL.md").getContentAsByteArray();
                var guide = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
                skills.add(new SkillDefinition(meta.name(), meta.description(), meta.tools(), guide.toString()));
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("无法读取技能资源", e);
        }
        if (skills.isEmpty()) throw new IllegalStateException("技能目录为空");
        return skills;
    }
}

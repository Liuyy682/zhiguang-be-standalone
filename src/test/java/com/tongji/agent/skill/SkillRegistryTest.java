package com.tongji.agent.skill;

import com.tongji.agent.tool.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillRegistryTest {
    @Test
    void productionResourcesAreSortedAndBounded() {
        var registry = new SkillRegistry();
        assertThat(registry.enabled()).isTrue();
        assertThat(registry.publicTools()).containsExactlyInAnyOrder("read_skill", "read_result", "read_history");
        assertThat(registry.skills()).extracting(SkillDefinition::name).containsExactly(
                "audience-analysis", "content-creation", "content-discovery", "creator-insights", "post-understanding");
        assertThat(registry.skills()).extracting(SkillDefinition::tools).containsExactly(
                List.of("list_post_comments", "generate_feedback_report"),
                List.of("create_post_draft", "update_post_metadata"),
                List.of("search_posts", "list_my_posts"),
                List.of("get_post_metrics"), List.of("read_post", "get_post_images", "search_post_context"));
        assertThat(registry.skills()).allSatisfy(s -> assertThat(s.instructions()).isNotBlank());
        assertThat(SkillRegistry.empty().enabled()).isFalse();
    }

    @Test
    void rejectsMissingOrInvalidResources(@TempDir Path root) throws Exception {
        var resolver = mock(ResourcePatternResolver.class);
        var dir = Files.createDirectory(root.resolve("demo"));
        var json = dir.resolve("skill.json");
        var md = dir.resolve("SKILL.md");
        when(resolver.getResources("classpath*:agent/skills/*/skill.json"))
                .thenReturn(new Resource[0], new Resource[]{new FileSystemResource(json)});
        assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.load(resolver));
        String valid = """
                {"name":"demo","description":"测试","tools":["a"]}
                """;
        Files.writeString(json, valid);
        assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.load(resolver));
        Files.writeString(md, "中".repeat(683));
        assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.load(resolver));
        Files.writeString(md, "a".repeat(2048));
        assertThat(SkillRegistry.load(resolver)).hasSize(1);
        for (String invalid : List.of("{}", valid.replace("demo", "other"), valid + valid,
                valid.replace("\"a\"", "123"), valid.replace("测试", "文".repeat(201)))) {
            Files.writeString(json, invalid);
            assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.load(resolver));
        }
    }

    @Test
    void validatesOwnershipAndOrder() {
        var skill = new SkillDefinition("demo", "测试", List.of("b", "a", "b"), "使用说明");
        assertThat(skill.tools()).containsExactly("b", "a");
        assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.of(List.of(skill, skill), Set.of()));
        assertThatIllegalStateException().isThrownBy(() -> SkillRegistry.of(List.of(skill), Set.of("b")));
        var registry = SkillRegistry.of(List.of(skill), Set.of());
        var a = new ToolDefinition("a", "甲", List.of());
        var b = new ToolDefinition("b", "乙", List.of());
        registry.validate(List.of(a, b));
        assertThatIllegalStateException().isThrownBy(() -> registry.validate(List.of(a)));
        assertThatIllegalStateException().isThrownBy(() -> registry.validate(List.of(a, b,
                new ToolDefinition("other", "丙", List.of()))));
        for (String bad : List.of("", " ", "A", "a".repeat(65))) {
            assertThatIllegalArgumentException().isThrownBy(() -> new SkillDefinition(bad, "d", List.of("a"), "x"));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new SkillDefinition("x", "d", List.of(), "x"));
        assertThatIllegalArgumentException().isThrownBy(() -> new SkillDefinition("x", "d", List.of(" "), "x"));
        assertThatIllegalArgumentException().isThrownBy(() -> new SkillDefinition("x", " ", List.of("a"), "x"));
        assertThatIllegalArgumentException().isThrownBy(() -> new SkillDefinition("x", "d", List.of("a"), " "));
    }
}

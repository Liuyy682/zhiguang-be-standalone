package com.tongji.agent.skill;

import com.tongji.agent.AgentRunState;
import com.tongji.agent.context.ContextEnvelope.ActivatedGuide;
import com.tongji.agent.context.ContextEnvelope.SkillCatalog;
import com.tongji.agent.context.ContextEnvelope.SkillEntry;
import com.tongji.agent.tool.ReadSkillTool;
import com.tongji.agent.tool.ToolDefinition;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 一轮决策的可见工具与授权快照。只有目录和已激活的说明投影给模型。 */
public record SkillPolicy(List<ToolDefinition> tools, Map<String, List<String>> access,
                          SkillCatalog catalog, int remainingLoads) {
    public static SkillPolicy resolve(SkillRegistry registry, List<ToolDefinition> registered,
                                      AgentRunState state, boolean imagesEnabled,
                                      AgentRunState.ExecutionBudget budget) {
        var candidates = registered.stream()
                .filter(t -> state.hasReadableHistory() || !com.tongji.agent.tool.ReadHistoryTool.NAME.equals(t.name()))
                .filter(t -> state.allowedTools() == null || state.allowedTools().contains(t.name()))
                .filter(t -> !t.requiresApproval() || (state.mode() == AgentRunState.Mode.ASYNC
                        && state.triggerSource() == AgentRunState.TriggerSource.USER_CHAT))
                .filter(t -> imagesEnabled || !"get_post_images".equals(t.name())).toList();
        if (!registry.enabled()) {
            return new SkillPolicy(budget.finalOnly() ? List.of() : candidates, Map.of(), null, 0);
        }
        var names = candidates.stream().map(ToolDefinition::name).collect(Collectors.toSet());
        var active = state.activatedSkills();
        var access = new HashMap<String, List<String>>();
        var guides = new HashMap<String, ActivatedGuide>();
        var visible = new HashSet<>(registry.publicTools());
        for (var skill : registry.skills()) {
            var unlocked = skill.tools().stream().filter(names::contains).toList();
            if (unlocked.isEmpty()) continue;
            access.put(skill.name(), unlocked);
            if (active.contains(skill.name())) {
                visible.addAll(unlocked);
                guides.put(skill.name(), new ActivatedGuide(skill.name(), skill.instructions()));
            }
        }
        boolean loaderAllowed = names.contains(ReadSkillTool.NAME) && registry.publicTools().contains(ReadSkillTool.NAME);
        boolean canLoad = loaderAllowed && !budget.finalOnly() && budget.loads() > 0 && access.size() > guides.size();
        if (!canLoad) visible.remove(ReadSkillTool.NAME);
        List<ToolDefinition> tools = budget.finalOnly() ? List.of()
                : candidates.stream().filter(t -> visible.contains(t.name())).toList();
        var entries = registry.skills().stream()
                .filter(s -> access.containsKey(s.name()) && (loaderAllowed || active.contains(s.name())))
                .map(s -> new SkillEntry(s.name(), s.description())).toList();
        var instructions = active.stream().filter(guides::containsKey).map(guides::get).toList();
        var catalog = entries.isEmpty() && instructions.isEmpty() ? null : new SkillCatalog(entries,
                instructions.stream().map(ActivatedGuide::name).toList(), instructions);
        return new SkillPolicy(tools, canLoad ? Map.copyOf(access) : Map.of(), catalog, canLoad ? budget.loads() : 0);
    }
}

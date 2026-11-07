package io.leavesfly.jimi.app;

import io.leavesfly.jimi.command.CommandRegistry;
import io.leavesfly.jimi.command.custom.CustomCommandRegistry;
import io.leavesfly.jimi.core.hook.HookRegistry;
import io.leavesfly.jimi.plugin.PluginRegistry;
import io.leavesfly.jimi.skill.SkillRegistry;

import java.nio.file.Path;
import java.util.UUID;

/**
 * 一次会话装配使用的工作区扩展快照，刷新通过重建完成。
 */
public record WorkspaceRuntime(Path root, String version, SkillRegistry skills, HookRegistry hooks,
                               CommandRegistry commands, CustomCommandRegistry customCommands,
                               PluginRegistry plugins, io.leavesfly.jimi.core.agent.AgentRegistry agents) {
    public static WorkspaceRuntime create(Path root, SkillRegistry skills, HookRegistry hooks,
                                          CustomCommandRegistry commands, PluginRegistry plugins,
                                          io.leavesfly.jimi.core.agent.AgentRegistry agents) {
        SkillRegistry localSkills = skills.forProject(root);
        HookRegistry localHooks = hooks.forProject(root);
        CommandRegistry localCommands = new CommandRegistry(java.util.List.of());
        CustomCommandRegistry localCustom = commands.forProject(root, localCommands);
        var localAgents = agents.forProject(root);
        PluginRegistry localPlugins = plugins.forProject(root, localSkills, localHooks, localCustom, localAgents);
        return new WorkspaceRuntime(root, UUID.randomUUID().toString(), localSkills, localHooks,
                localCommands, localCustom, localPlugins, localAgents);
    }
}

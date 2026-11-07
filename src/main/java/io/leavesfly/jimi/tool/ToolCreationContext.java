package io.leavesfly.jimi.tool;

import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.engine.JimiRuntime;

import java.nio.file.Path;
import java.util.List;

/**
 * Provider 的不可变构建参数，不在单例中暂存会话依赖。
 */
public record ToolCreationContext(AgentSpec agentSpec, JimiRuntime runtime,
                                  ToolRegistry registry, List<Path> mcpConfigs) {
    public ToolCreationContext {
        mcpConfigs = mcpConfigs == null ? List.of() : List.copyOf(mcpConfigs);
    }
}

package io.leavesfly.jimi.core;

import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.compaction.Compaction;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.Engine;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.engine.context.ContextManager;
import io.leavesfly.jimi.core.hook.HookRegistry;
import io.leavesfly.jimi.tool.ToolRegistry;
import io.leavesfly.jimi.tool.ToolRegistryFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 子 Engine 工厂（Spring Service）
 * <p>
 * 为 SubAgent 委派与 Teammate 协作提供唯一的运行单元装配入口。
 * <p>
 * 存在的意义是消除"装配差异"这类隐性缺陷：此前 SubAgentTool 与 TeammateRunner
 * 各自用 AgentExecutor.builder() 拼装子 Engine，两处都漏传了 hookRegistry，
 * 导致 PRE_TOOL_USE 这道工具阻断闸门在子 Agent 中静默失效——用户配置的危险命令
 * 拦截策略在主 Agent 生效、在子 Agent 却完全绕过。装配集中到一处后，这类差异
 * 只能是显式声明的决策，而不会再是漏传参数的意外。
 *
 * @see JimiFactory 主 Agent 的 Engine 装配入口
 */
@Slf4j
@Service
public class SubEngineFactory {

    @Autowired
    private ToolRegistryFactory toolRegistryFactory;
    @Autowired
    private ContextManager contextManager;
    @Autowired
    private Compaction compaction;

    /**
     * Hook 体系可整体关闭，因此为可选依赖
     */
    @Autowired(required = false)
    private HookRegistry hookRegistry;

    /**
     * 创建子 Engine
     * <p>
     * 与主 Engine 的装配差异均为有意为之：
     * <ul>
     *   <li>{@code isSubagent=true}——AgentExecutor 依此跳过会话级重置、记忆提取与
     *       自我改进（这些是主 Agent 每轮的职责，子 Agent 重复执行会污染会话状态）；</li>
     *   <li>不注入 memoryManager / refineEngine——它们在 AgentExecutor 中本就被
     *       {@code !isSubagent} 守卫，对子 Agent 是空操作，注入只会造成误导；</li>
     *   <li>注入 hookRegistry——工具级 Hook（尤其是 PRE_TOOL_USE 阻断）必须对
     *       子 Agent 同样生效。</li>
     * </ul>
     * 返回 {@link Engine} 接口而非实现类：调用方只需要 run 与 close，不应触达编排层内部。
     *
     * @param agent     已加载的子 Agent（含系统提示词）
     * @param agentSpec 子 Agent 自己的规范，用于裁剪其工具集
     * @param context   子 Agent 独立的上下文（保证历史隔离）
     * @param runtime   复用主 Agent 的运行时（共享 Session、Approval、LLM）
     * @return 子 Engine；使用方需在执行结束后调用 {@link Engine#close()} 释放 Wire 订阅
     */
    public Engine create(Agent agent, AgentSpec agentSpec, Context context, JimiRuntime parentRuntime) {
        JimiRuntime runtime = parentRuntime.childRuntime();
        ToolRegistry toolRegistry = toolRegistryFactory.create(
                runtime.getBuiltinArgs(), runtime.getApproval(), agentSpec, runtime, null);

        AgentExecutor executor = AgentExecutor.builder()
                .agent(agent)
                .runtime(runtime)
                .context(context)
                .wire(runtime.getWire())
                .toolRegistry(toolRegistry)
                .compaction(compaction)
                .contextManager(contextManager.forRuntime(runtime))
                .hookRegistry(runtime.getWorkspace() != null ? runtime.getWorkspace().hooks() : hookRegistry)
                .isSubagent(true)
                .build();

        log.debug("Sub engine created for agent '{}' (hooks {})",
                agent.getName(), hookRegistry != null ? "enabled" : "disabled");
        return JimiEngine.create(executor);
    }
}

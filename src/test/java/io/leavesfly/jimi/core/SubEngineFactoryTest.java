package io.leavesfly.jimi.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.compaction.Compaction;
import io.leavesfly.jimi.core.compaction.SimpleCompaction;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.Engine;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.engine.context.ContextManager;
import io.leavesfly.jimi.core.hook.HookRegistry;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.tool.ToolRegistry;
import io.leavesfly.jimi.tool.ToolRegistryFactory;
import io.leavesfly.jimi.wire.Wire;
import io.leavesfly.jimi.wire.WireImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link SubEngineFactory} 的子 Engine 装配一致性测试
 * <p>
 * 此前 SubAgentTool 与 TeammateRunner 各自用 AgentExecutor.builder() 拼装子 Engine，
 * 两处都漏传了 hookRegistry。而 PRE_TOOL_USE 是一道能阻断工具执行的闸门
 * （ToolDispatcher 依据 HookResult#isBlocked 拦截），hookRegistry 为 null 时
 * 直接短路返回——于是用户配置的危险命令拦截策略在主 Agent 生效、在子 Agent 静默失效。
 * <p>
 * 这批用例守住的是：子 Engine 必须拿到 hookRegistry，且不得承接客户端上行请求。
 */
class SubEngineFactoryTest {

    @TempDir
    Path workDir;

    private SubEngineFactory factory;
    private HookRegistry hookRegistry;
    private Wire wire;
    private Compaction compaction;
    private JimiRuntime runtime;

    @BeforeEach
    void setUp() {
        hookRegistry = mock(HookRegistry.class);
        wire = new WireImpl();
        compaction = new SimpleCompaction();

        ToolRegistryFactory toolRegistryFactory = mock(ToolRegistryFactory.class);
        when(toolRegistryFactory.create(any(), any(), any(), any(), any()))
                .thenReturn(new ToolRegistry(new ObjectMapper()));

        factory = new SubEngineFactory();
        ReflectionTestUtils.setField(factory, "toolRegistryFactory", toolRegistryFactory);
        ReflectionTestUtils.setField(factory, "contextManager", new ContextManager());
        ReflectionTestUtils.setField(factory, "compaction", compaction);
        ReflectionTestUtils.setField(factory, "hookRegistry", hookRegistry);

        Session session = Session.builder()
                .id("test-session")
                .workDir(workDir)
                .historyFile(workDir.resolve("history.jsonl"))
                .build();
        runtime = JimiRuntime.builder()
                .config(new JimiConfig())
                .session(session)
                .approval(new Approval(true))
                .build();
        runtime.setWire(wire);
    }

    @Test
    void subEngineMustReceiveHookRegistry() {
        AgentExecutor executor = executorOf(createSubEngine());

        assertSame(hookRegistry, executor.getHookRegistry(),
                "子 Engine 必须拿到 hookRegistry，否则 PRE_TOOL_USE 阻断在子 Agent 中会静默失效");
    }

    @Test
    void subEngineMustBeMarkedAsSubagent() {
        AgentExecutor executor = executorOf(createSubEngine());

        assertTrue(executor.isSubagent(),
                "子 Engine 必须标记 isSubagent，否则会重置会话状态并重复提取记忆");
    }

    @Test
    void subEngineMustShareInjectedCollaborators() {
        AgentExecutor executor = executorOf(createSubEngine());

        assertSame(wire, executor.getWire(), "应复用注入的 Wire 而非自建");
        assertSame(compaction, executor.getCompaction(), "应复用注入的 Compaction Bean");
        assertNotNull(executor.getToolRegistry(), "子 Engine 应有自己的工具注册表");
    }

    private Engine createSubEngine() {
        Agent agent = Agent.builder().name("sub").systemPrompt("system").tools(List.of()).build();
        Context context = new Context(workDir.resolve("sub-history.jsonl"), new ObjectMapper());
        return factory.create(agent, new AgentSpec(), context, runtime);
    }

    /** JimiEngine 把 executor 收在私有字段里，测试需要透视其真实装配结果 */
    private AgentExecutor executorOf(Engine engine) {
        Object executor = ReflectionTestUtils.getField(engine, "executor");
        assertNotNull(executor, "JimiEngine 应持有 AgentExecutor");
        return (AgentExecutor) executor;
    }
}

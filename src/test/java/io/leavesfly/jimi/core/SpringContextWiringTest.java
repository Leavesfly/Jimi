package io.leavesfly.jimi.core;

import io.leavesfly.jimi.core.hook.HookRegistry;
import io.leavesfly.jimi.tool.ToolRegistryFactory;
import io.leavesfly.jimi.wire.Wire;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring 容器装配的守护测试
 * <p>
 * 这是本项目第一个 {@code @SpringBootTest}。在此之前，所有装配缺陷——缺 Bean、
 * 构造期循环依赖、{@code @Autowired} 字段没被注入——都只能等到真正启动 CLI 时
 * 才暴露，单元测试全绿也说明不了容器能起来。
 * <p>
 * {@code jimi.embedded=true} 让 {@code CliApplication.run()} 直接返回，
 * 从而只加载上下文而不拉起交互式 REPL。
 */
@SpringBootTest(properties = "jimi.embedded=true")
class SpringContextWiringTest {

    @Autowired
    private ApplicationContext context;

    /**
     * 上下文能起来本身就是断言：任何缺 Bean 或构造期环依赖都会让这个测试直接失败。
     */
    @Test
    void applicationContextShouldLoad() {
        assertNotNull(context, "Spring 上下文未能启动");
        assertTrue(context.getBeanDefinitionCount() > 0);
    }

    /**
     * 守护 {@link SubEngineFactory} 的字段注入。
     * <p>
     * 该类用字段注入（而非构造注入）是为了打破
     * {@code SubEngineFactory -> ToolRegistryFactory -> ToolProvider -> SubAgentTool}
     * 这条构造期环依赖，代价是漏注不会在编译期报错。因此必须在真实容器里断言
     * 每个协作者都拿到了值——尤其是 hookRegistry：它一旦为 null，子 Agent 的
     * PRE_TOOL_USE 工具阻断闸门就会静默失效。
     */
    @Test
    void subEngineFactoryShouldHaveAllCollaboratorsInjected() {
        SubEngineFactory factory = context.getBean(SubEngineFactory.class);

        assertNotNull(ReflectionTestUtils.getField(factory, "toolRegistryFactory"),
                "toolRegistryFactory 未注入");
        assertNotNull(ReflectionTestUtils.getField(factory, "contextManager"),
                "contextManager 未注入");
        assertNotNull(ReflectionTestUtils.getField(factory, "compaction"), "compaction 未注入");
        assertNotNull(ReflectionTestUtils.getField(factory, "hookRegistry"),
                "hookRegistry 未注入——子 Agent 的 PRE_TOOL_USE 阻断闸门会被绕过");
    }

    /**
     * Wire 由会话工厂创建，不能存在应用级广播请求总线。
     */
    @Test
    void wireMustNotBeAnApplicationSingleton() {
        assertTrue(context.getBeansOfType(Wire.class).isEmpty(),
                "总线只能由会话持有，主引擎和客户端通过句柄共享该实例");
    }

    /**
     * ToolRegistryFactory 是子 Engine 装配链的起点，必须可从容器取到。
     */
    @Test
    void toolRegistryFactoryShouldBeAvailable() {
        assertNotNull(context.getBean(ToolRegistryFactory.class));
    }

    /**
     * HookRegistry 在 SubEngineFactory 中声明为 {@code required = false}，
     * 这里确认默认配置下它确实存在——否则上面那条注入断言会退化成永真。
     */
    @Test
    void hookRegistryShouldExistUnderDefaultConfiguration() {
        assertNotNull(context.getBean(HookRegistry.class),
                "默认配置下 HookRegistry 应存在，否则 hookRegistry 注入断言失去意义");
    }
}

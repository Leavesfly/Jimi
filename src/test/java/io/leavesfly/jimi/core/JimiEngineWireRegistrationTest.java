package io.leavesfly.jimi.core;

import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.wire.Wire;
import io.leavesfly.jimi.wire.WireImpl;
import io.leavesfly.jimi.wire.message.request.RunCommandRequest;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link JimiEngine} 对 Wire 上行通道的注册行为测试
 * <p>
 * Wire 是应用级单例，而 JimiEngine 会为主 Agent、每个 SubAgent 调用、每个 Teammate
 * 任务各创建一个实例。requestSink 又是 multicast——一旦每个 Engine 都注册
 * WireRequestHandler，一次 RunCommandRequest 就会被扇出给全部 handler，让同一笔
 * 用户输入被 N 个 executor 各执行一次：重复的 LLM 计费、重复的写文件副作用、
 * 交错的输出。且各 handler 的执行许可是实例级信号量，拦不住跨 handler 的并发。
 * <p>
 * 这批用例守住的是：上行请求通道只能有主 Agent 一个消费者。
 */
class JimiEngineWireRegistrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path workDir;

    @Test
    void mainEngineShouldConsumeUpstreamRequestExactlyOnce() {
        Wire wire = new WireImpl();
        AtomicInteger executions = new AtomicInteger();
        JimiEngine.create(executorMock(wire, false, executions));

        sendRunCommand(wire);

        assertEquals(1, executions.get(), "主 Engine 应恰好执行一次");
    }

    @Test
    void subagentEnginesShouldNotConsumeUpstreamRequests() {
        Wire wire = new WireImpl();
        AtomicInteger mainExecutions = new AtomicInteger();
        AtomicInteger subExecutions = new AtomicInteger();

        // 真实场景：主 Agent 先起，随后 SubAgent / Teammate 在同一个单例 Wire 上创建子 Engine
        JimiEngine.create(executorMock(wire, false, mainExecutions));
        JimiEngine.create(executorMock(wire, true, subExecutions));
        JimiEngine.create(executorMock(wire, true, subExecutions));

        sendRunCommand(wire);

        assertEquals(1, mainExecutions.get(),
                "一次用户输入只应被执行一次；若为 3 则说明请求被扇出给了子 Engine");
        assertEquals(0, subExecutions.get(),
                "SubAgent / Teammate 的 Engine 不应承接客户端请求");
    }

    @Test
    void closedMainEngineShouldStopConsumingUpstreamRequests() {
        Wire wire = new WireImpl();
        AtomicInteger executions = new AtomicInteger();
        JimiEngine engine = JimiEngine.create(executorMock(wire, false, executions));

        sendRunCommand(wire);
        assertEquals(1, executions.get(), "关闭前应正常消费");

        engine.close();

        // 关闭后无人消费，请求不会被 complete，因此这里不等待响应
        wire.request(new RunCommandRequest(List.of(TextPart.of("second"))));
        assertEquals(1, executions.get(), "close() 后应不再消费上行请求");
    }

    /**
     * 发送一次 run_command 并等待响应，确保断言发生在异步执行完成之后。
     * <p>
     * handleRunCommand 在 boundedElastic 上执行，完成后才回写响应。
     */
    private void sendRunCommand(Wire wire) {
        wire.request(new RunCommandRequest(List.of(TextPart.of("hello"))))
                .block(TIMEOUT);
    }

    /**
     * 构造一个只关心「是否为子 Agent」与「被执行了几次」的 AgentExecutor 替身。
     *
     * @param subagent   true 表示 SubAgent / Teammate 的 executor
     * @param executions 执行计数器
     */
    private AgentExecutor executorMock(Wire wire, boolean subagent, AtomicInteger executions) {
        AgentExecutor executor = mock(AgentExecutor.class);
        when(executor.getWire()).thenReturn(wire);
        when(executor.isSubagent()).thenReturn(subagent);
        when(executor.execute(any(), anyBoolean()))
                .thenAnswer(invocation -> Mono.<Void>fromRunnable(executions::incrementAndGet));

        if (!subagent) {
            // 主 Engine 构造时会订阅 Approval 事件并转发到 Wire
            JimiRuntime runtime = JimiRuntime.builder()
                    .config(new io.leavesfly.jimi.config.JimiConfig())
                    .session(io.leavesfly.jimi.core.session.Session.builder().id("wire-test")
                            .workDir(workDir).historyFile(workDir.resolve("wire-test.jsonl")).build())
                    .approval(new Approval(true)).build();
            runtime.setWire(wire);
            when(executor.getRuntime()).thenReturn(runtime);
        }
        return executor;
    }
}

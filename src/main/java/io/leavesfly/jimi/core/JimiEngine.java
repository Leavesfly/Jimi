package io.leavesfly.jimi.core;

import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.Engine;
import io.leavesfly.jimi.core.engine.EngineConstants;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.exception.LLMNotSetException;

import io.leavesfly.jimi.llm.LLM;
import io.leavesfly.jimi.llm.message.ContentPart;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.tool.ToolRegistry;

import io.leavesfly.jimi.wire.Wire;
import io.leavesfly.jimi.wire.WireRequestHandler;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * JimiEngine - Engine 的核心实现
 * <p>
 * 职责：
 * - 作为 Engine 接口的实现
 * - 协调各组件（AgentExecutor、Context等）
 * - 提供统一的对外API
 * - 管理组件生命周期
 * <p>
 * 设计原则：
 * - Facade 模式：简化为 AgentExecutor 的门面
 * - 委托执行：将所有操作委托给 AgentExecutor
 * - 轻量协调：仅负责初始化和组件装配
 * <p>
 * 关于 Wire 上行通道：只有主 Agent 的 Engine 才承接客户端请求，详见
 * {@link #JimiEngine(AgentExecutor)} 中的说明。
 */
@Slf4j
public class JimiEngine implements Engine {

    // ==================== 内部组件 ====================
    private final AgentExecutor executor;

    /**
     * 仅主 Agent 的 Engine 持有；SubAgent / Teammate 为 null
     */
    private final WireRequestHandler wireRequestHandler;

    /**
     * Approval 事件转发订阅，仅主 Agent 持有；用于 {@link #close()} 释放
     */
    private final Disposable approvalSubscription;

    /**
     * 私有构造函数
     * <p>
     * Wire 是应用级单例（见 JimiConfiguration#wire），而 JimiEngine 会为主 Agent、
     * 每个 SubAgent 调用、每个 Teammate 任务各创建一个实例。因此下行事件转发与
     * 上行请求监听都必须限定在主 Agent：
     * <ul>
     *   <li>requestSink 是 multicast，若每个 Engine 都注册 handler，一次
     *       RunCommandRequest 会被扇出给全部 handler，导致同一笔用户输入被
     *       N 个 executor 各执行一次（重复 LLM 调用与重复工具副作用）；</li>
     *   <li>各 handler 的执行许可是实例级信号量，无法跨 handler 串行化，
     *       因此重复执行还是并发的。</li>
     * </ul>
     *
     * @param executor AgentExecutor 实例
     */
    private JimiEngine(AgentExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor is required");

        if (executor.isSubagent()) {
            // SubAgent / Teammate 只往下行通道发送进展事件，不承接客户端请求
            this.approvalSubscription = null;
            this.wireRequestHandler = null;
        } else {
            // 设置 Approval 事件转发
            this.approvalSubscription = executor.getRuntime().getApproval().asFlux()
                    .subscribe(executor.getWire()::send);

            // 注册 Wire 请求处理器，监听 Client 发来的请求
            this.wireRequestHandler = new WireRequestHandler(executor.getWire(), executor);
            this.wireRequestHandler.start();
        }
    }

    /**
     * 静态工厂方法，创建 JimiEngine 实例
     *
     * @param executor AgentExecutor 实例
     * @return JimiEngine 实例
     */
    public static JimiEngine create(AgentExecutor executor) {
        return new JimiEngine(executor);
    }

    // ==================== Getter 方法 ====================

    public Agent getAgent() {
        return executor.getAgent();
    }

    public JimiRuntime getRuntime() {
        return executor.getRuntime();
    }

    public Context getContext() {
        return executor.getContext();
    }

    public ToolRegistry getToolRegistry() {
        return executor.getToolRegistry();
    }

    public Wire getWire() {
        return executor.getWire();
    }

    // ==================== 生命周期 ====================

    /**
     * 释放本 Engine 建立的 Wire 订阅
     * <p>
     * Wire 为应用级单例，其 Sink 生命周期长于单个 Engine。子 Engine 用完不释放会让
     * 订阅持续持有 executor -> context 引用链，造成累积泄漏，因此 SubAgent /
     * Teammate 执行结束后应调用本方法。主 Agent 的 Engine 与进程同生命周期，
     * 可不显式调用。
     */
    @Override
    public void close() {
        if (wireRequestHandler != null) {
            wireRequestHandler.stop();
        }
        if (approvalSubscription != null && !approvalSubscription.isDisposed()) {
            approvalSubscription.dispose();
        }
    }

    // ==================== Engine 接口实现 ====================

    @Override
    public String getName() {
        return executor.getAgent().getName();
    }

    @Override
    public String getModel() {
        LLM llm = executor.getRuntime().getLlm();
        return llm != null ? llm.getModelName() : "unknown";
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        Context context = executor.getContext();
        JimiRuntime jimiRuntime = executor.getRuntime();

        status.put("messageCount", context.getHistory().size());
        status.put("tokenCount", context.getTokenCount());
        status.put("checkpointCount", context.getnCheckpoints());

        LLM llm = jimiRuntime.getLlm();
        if (llm != null) {
            int maxContextSize = llm.getMaxContextSize();
            int used = context.getTokenCount();
            int available = Math.max(0, maxContextSize - EngineConstants.RESERVED_TOKENS - used);
            double usagePercent = maxContextSize > 0 ? (used * 100.0 / maxContextSize) : 0.0;
            status.put("maxContextSize", maxContextSize);
            status.put("reservedTokens", EngineConstants.RESERVED_TOKENS);
            status.put("availableTokens", available);
            status.put("contextUsagePercent", Math.round(usagePercent * 100.0) / 100.0);
        }
        return status;
    }

    @Override
    public Mono<Void> run(String userInput) {
        return run(List.of(TextPart.of(userInput)));
    }

    @Override
    public Mono<Void> run(List<ContentPart> userInput) {
        return run(userInput, false);
    }

    @Override
    public Mono<Void> run(String userInput, boolean skipKnowledge) {
        return run(List.of(TextPart.of(userInput)), skipKnowledge);
    }

    @Override
    public Mono<Void> run(List<ContentPart> userInput, boolean skipKnowledge) {
        return Mono.defer(() -> {
            if (executor.getRuntime().getLlm() == null) {
                return Mono.error(new LLMNotSetException());
            }
            return executor.execute(userInput, skipKnowledge);
        });
    }
}
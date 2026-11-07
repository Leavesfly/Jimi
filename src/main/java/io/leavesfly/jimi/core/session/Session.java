package io.leavesfly.jimi.core.session;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话实体
 * 表示一个工作目录下的会话
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Session {

    /**
     * 会话 ID（UUID 格式）
     */
    private String id;

    /**
     * 工作目录绝对路径
     */
    private Path workDir;

    /**
     * 历史记录文件路径
     */
    private Path historyFile;

    /**
     * 创建时间戳
     */
    @Builder.Default
    private Instant createdAt = Instant.now();

    /**
     * 本轮运行的步数计数器（跨所有 Agent 共享）
     * <p>
     * 与 {@code loopControl.maxStepsPerRun} 配对使用，语义是"单轮运行"而非"整个会话"：
     * 主 Agent 每次接受新的用户输入时由 AgentExecutor 重置，SubAgent 与 Teammate
     * 复用同一 Session，因此它们的步数会计入本轮预算，起到递归失控保护的作用。
     * <p>
     * 注意不要让它退化成永不重置的会话累计值，否则累计满 maxStepsPerRun 之后
     * 每次新输入都会在第一步直接抛 MaxStepsReachedException，会话将永久不可用。
     */
    @Builder.Default
    private AtomicInteger globalStepCounter = new AtomicInteger(0);

    /**
     * 取消标志
     */
    @Builder.Default
    private AtomicBoolean cancelled = new AtomicBoolean(false);

    /**
     * 获取并递增全局步数
     *
     * @return 递增后的步数
     */
    public int incrementAndGetGlobalStep() {
        return globalStepCounter.incrementAndGet();
    }

    /**
     * 获取当前全局步数
     *
     * @return 当前步数
     */
    public int getGlobalStepCount() {
        return globalStepCounter.get();
    }

    /**
     * 取消当前任务
     */
    public void cancel() {
        cancelled.set(true);
    }

    /**
     * 检查是否已取消
     */
    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * 重置取消标志（新任务开始时调用）
     */
    public void resetCancelled() {
        cancelled.set(false);
    }

    /**
     * 重置本轮步数计数器（新任务开始时调用）
     */
    public void resetGlobalStep() {
        globalStepCounter.set(0);
    }
}

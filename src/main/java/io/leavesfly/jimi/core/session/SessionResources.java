package io.leavesfly.jimi.core.session;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 会话拥有的执行资源，不依赖窗口和 Spring prototype 销毁回调。
 */
public final class SessionResources implements AutoCloseable {
    private final Set<Process> processes = ConcurrentHashMap.newKeySet();
    private final Set<ProcessHandle> descendants = ConcurrentHashMap.newKeySet();
    private final Set<Runnable> executions = ConcurrentHashMap.newKeySet();
    private final Set<AutoCloseable> connections = ConcurrentHashMap.newKeySet();
    private final Set<Disposable> tasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public synchronized void beginRun() {
        if (closed.get()) throw new IllegalStateException("会话已关闭");
        processes.removeIf(p -> !p.isAlive());
        descendants.removeIf(p -> !p.isAlive());
        if (!processes.isEmpty() || !descendants.isEmpty() || !executions.isEmpty())
            throw new IllegalStateException("上次任务的执行资源尚未退出");
        cancelled.set(false);
        tasks.removeIf(Disposable::isDisposed);
    }

    /**
     * 登记实际执行区间；只有执行线程的 finally 可以确认退出。
     */
    public synchronized AutoCloseable enterExecution(Runnable cancelAction) {
        if (isCancelled()) throw new IllegalStateException("任务已取消");
        executions.add(cancelAction);
        return () -> executions.remove(cancelAction);
    }

    public boolean isCancelled() {
        return cancelled.get() || closed.get();
    }

    public void track(Disposable task) {
        tasks.add(task);
        if (isCancelled()) task.dispose();
    }

    public Mono<Void> awaitTasks() {
        return Mono.defer(() -> {
            tasks.removeIf(Disposable::isDisposed);
            return tasks.isEmpty() ? Mono.empty() : Mono.delay(Duration.ofMillis(50)).then(awaitTasks());
        });
    }

    public void untrack(Disposable task) {
        tasks.remove(task);
    }

    public void trackConnection(AutoCloseable connection) {
        connections.add(connection);
        if (closed.get()) closeConnection(connection);
    }

    public void track(Process process) {
        processes.add(process);
        if (isCancelled()) terminate(process);
    }

    public void untrack(Process process) {
        processes.remove(process);
    }

    public synchronized void cancel() {
        cancelled.set(true);
        tasks.forEach(Disposable::dispose);
        tasks.clear();
        executions.forEach(action -> reactor.core.scheduler.Schedulers.boundedElastic().schedule(action));
        processes.forEach(process -> {
            process.descendants().forEach(descendants::add);
            terminate(process);
        });
    }

    public Mono<Void> awaitProcesses() {
        return Mono.defer(() -> {
            processes.removeIf(p -> !p.isAlive());
            descendants.removeIf(p -> !p.isAlive());
            return processes.isEmpty() && descendants.isEmpty() && executions.isEmpty() ? Mono.empty()
                    : Mono.delay(Duration.ofMillis(50)).then(awaitProcesses());
        }).timeout(Duration.ofSeconds(5));
    }

    public static void terminate(Process process) {
        process.descendants().forEach(child -> {
            if (child.isAlive()) child.destroyForcibly();
        });
        if (process.isAlive()) process.destroyForcibly();
    }

    private void closeConnection(AutoCloseable connection) {
        try {
            connection.close();
        } catch (Exception e) {
            throw new IllegalStateException("关闭工具连接失败", e);
        } finally {
            connections.remove(connection);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        cancel();
        connections.forEach(this::closeConnection);
    }
}

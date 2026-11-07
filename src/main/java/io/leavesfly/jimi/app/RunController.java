package io.leavesfly.jimi.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.llm.message.ContentPart;
import io.leavesfly.jimi.wire.SessionWire;
import io.leavesfly.jimi.wire.Wire;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;

/**
 * 顶层任务的唯一执行与取消所有者；CLI、Desktop、Loop 共享此入口。
 */
public final class RunController implements AutoCloseable {
    private static final Semaphore CAPACITY = new Semaphore(Integer.getInteger("jimi.maxConcurrentRuns", 4), true);
    private final AgentExecutor executor;
    private final Wire wire;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final Map<String, Execution> requests = new LinkedHashMap<>();
    private Execution current;
    private RunSnapshot recovered;
    private boolean closed;

    private static final class Execution {
        RunSnapshot state;
        final Sinks.One<Void> completion = Sinks.one();
        final Disposable.Swap task = Disposables.swap();
        final FileLease lease;
        boolean cancelling;
        boolean waitingForCleanup;
        Throwable failure;

        Execution(RunSnapshot state, FileLease lease) {
            this.state = state;
            this.lease = lease;
        }
    }

    public RunController(AgentExecutor executor, Wire wire) {
        this.executor = executor;
        this.wire = wire;
        recovered = findPersisted(null);
        if (recovered != null && "INTERRUPTED".equals(recovered.status())) persist(recovered);
    }

    public RunSnapshot submit(String requestId, List<ContentPart> input) {
        if (input == null || input.isEmpty()) throw new IllegalArgumentException("输入不能为空");
        List<ContentPart> copy = List.copyOf(input);
        return start(requestId, () -> executor.execute(copy, false));
    }

    public Mono<io.leavesfly.jimi.tool.ToolResult> executeTool(String name, String arguments) {
        return Mono.defer(() -> {
            String id = UUID.randomUUID().toString();
            var result = new java.util.concurrent.atomic.AtomicReference<io.leavesfly.jimi.tool.ToolResult>();
            start(id, () -> executor.getToolRegistry().execute(name, arguments).doOnNext(result::set).then());
            synchronized (this) {
                return requests.get(id).completion.asMono().then(Mono.fromSupplier(result::get));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private synchronized RunSnapshot start(String requestId, java.util.function.Supplier<Mono<Void>> work) {
        if (closed) throw new IllegalStateException("SESSION_CLOSED");
        if (requestId == null || requestId.isBlank() || requestId.length() > 200)
            throw new IllegalArgumentException("requestId 必须为 1–200 个字符");
        if (requests.containsKey(requestId)) return requests.get(requestId).state;
        RunSnapshot persisted = findPersisted(requestId);
        if (persisted != null) return persisted;
        if (current != null && !current.state.terminal()) throw new IllegalStateException("SESSION_BUSY");
        if (!CAPACITY.tryAcquire()) throw new IllegalStateException("CAPACITY_EXCEEDED");
        FileLease lease;
        try {
            Path root = executor.getRuntime().getWorkDir().toRealPath();
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(root.toString().getBytes(StandardCharsets.UTF_8)));
            lease = FileLease.acquire(Path.of(System.getProperty("user.home"), ".jimi", "locks", hash + ".workspace.lock"));
        } catch (Exception e) {
            CAPACITY.release();
            throw new IllegalStateException("WORKSPACE_BUSY: " + e.getMessage(), e);
        }
        Execution run = new Execution(new RunSnapshot(UUID.randomUUID().toString(), requestId,
                "RUNNING", Instant.now(), null, null), lease);
        try {
            executor.getRuntime().getResources().beginRun();
            executor.getRuntime().getSession().resetCancelled();
            if (wire instanceof SessionWire scoped) scoped.beginRun(run.state.runId());
            persist(run.state);
            current = run;
            requests.put(requestId, run);
            if (requests.size() > 512) requests.remove(requests.keySet().iterator().next());
            wire.send(run.state);
            run.task.update(Mono.defer(work)
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(v -> {
                    }, error -> settle(run, error), () -> settle(run, null)));
            return run.state;
        } catch (Exception e) {
            run.task.dispose();
            requests.remove(requestId);
            if (current == run) current = null;
            try {
                lease.close();
            } catch (Exception closeError) {
                e.addSuppressed(closeError);
            }
            CAPACITY.release();
            throw e;
        }
    }

    public Mono<Void> run(List<ContentPart> input) {
        return Mono.defer(() -> {
            String id = UUID.randomUUID().toString();
            submit(id, input);
            synchronized (this) {
                return requests.get(id).completion.asMono();
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public synchronized RunSnapshot snapshot() {
        return current != null ? current.state : recovered != null ? recovered
                : new RunSnapshot(null, null, "IDLE", null, null, null);
    }

    public synchronized RunSnapshot cancel(String runId) {
        Execution run = current;
        if (run == null || (runId != null && !runId.equals(run.state.runId())))
            throw new IllegalArgumentException("RUN_NOT_FOUND");
        if (run.state.terminal()) return run.state;
        run.cancelling = true;
        run.state = new RunSnapshot(run.state.runId(), run.state.requestId(), "CANCELLING", run.state.startedAt(), null, null);
        executor.getRuntime().getSession().cancel();
        executor.getRuntime().getResources().cancel();
        run.task.dispose();
        wire.send(run.state);
        awaitCleanup(run);
        return run.state;
    }

    private synchronized void settle(Execution run, Throwable error) {
        if (run.state.terminal() || run.cancelling) return;
        run.failure = error;
        if (error != null) executor.getRuntime().getResources().cancel();
        awaitCleanup(run);
    }

    private void awaitCleanup(Execution run) {
        if (run.waitingForCleanup) return;
        run.waitingForCleanup = true;
        executor.getRuntime().getResources().awaitTasks()
                .then(executor.getRuntime().getResources().awaitProcesses())
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(v -> {
                }, error -> cancellationIncomplete(run, error), () -> finish(run, run.failure));
    }

    private synchronized void cancellationIncomplete(Execution run, Throwable error) {
        run.waitingForCleanup = false;
        run.state = new RunSnapshot(run.state.runId(), run.state.requestId(), "CANCELLING",
                run.state.startedAt(), null, "仍有执行资源未退出，保留写锁；请停止任务或重试关闭");
        wire.send(run.state);
    }

    private synchronized void finish(Execution run, Throwable error) {
        if (run.state.terminal()) return;
        String status = run.cancelling ? "CANCELLED" : error == null ? "SUCCEEDED" : "FAILED";
        run.state = new RunSnapshot(run.state.runId(), run.state.requestId(), status,
                run.state.startedAt(), Instant.now(), error == null ? null : error.getClass().getSimpleName());
        try {
            persist(run.state);
        } catch (Exception e) {
            error = e;
            run.state = new RunSnapshot(run.state.runId(), run.state.requestId(), "FAILED", run.state.startedAt(),
                    Instant.now(), "运行记录保存失败: " + e.getClass().getSimpleName());
        }
        try {
            run.lease.close();
        } catch (Exception e) {
            if (error == null) error = e;
        }
        CAPACITY.release();
        wire.send(run.state);
        if (run.cancelling) run.completion.tryEmitError(new IllegalStateException("任务已取消"));
        else if (error != null) run.completion.tryEmitError(error);
        else run.completion.tryEmitEmpty();
    }

    private RunSnapshot findPersisted(String id) {
        Path history = executor.getRuntime().getSession().getHistoryFile();
        if (history == null) return null;
        Path path = history.resolveSibling(executor.getRuntime().getSessionId() + ".runs.jsonl");
        if (!Files.exists(path)) return null;
        RunSnapshot last = null;
        try (var lines = Files.newBufferedReader(path)) {
            String line;
            while ((line = lines.readLine()) != null) {
                try {
                    RunSnapshot state = mapper.readValue(line, RunSnapshot.class);
                    if (id == null || id.equals(state.requestId())) last = state;
                } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法检查任务幂等记录", e);
        }
        if (last != null && !last.terminal()) return new RunSnapshot(last.runId(), last.requestId(), "INTERRUPTED",
                last.startedAt(), Instant.now(), "上次运行中断，未重放工具；继续任务需要新的 requestId");
        return last;
    }

    private void persist(RunSnapshot state) {
        Path history = executor.getRuntime().getSession().getHistoryFile();
        if (history == null) return;
        Path path = history.resolveSibling(executor.getRuntime().getSessionId() + ".runs.jsonl");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, mapper.writeValueAsString(state) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            throw new IllegalStateException("无法保存任务状态", e);
        }
    }

    public synchronized boolean busy() {
        return current != null && !current.state.terminal();
    }

    public synchronized RunSnapshot closeIfIdle() {
        if (busy()) throw new IllegalStateException("SESSION_BUSY: 运行中不能更换配置");
        closed = true;
        return snapshot();
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (busy()) cancel(current.state.runId());
    }
}

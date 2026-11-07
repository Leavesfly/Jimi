package io.leavesfly.jimi.app;

import io.leavesfly.jimi.client.EngineClient;
import io.leavesfly.jimi.client.WireEngineClient;
import io.leavesfly.jimi.core.JimiEngine;
import io.leavesfly.jimi.core.approval.ApprovalRequest;
import io.leavesfly.jimi.core.approval.ApprovalResponse;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionManager;
import io.leavesfly.jimi.llm.message.ContentPart;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.tool.core.ask.HumanInputRequest;
import io.leavesfly.jimi.tool.core.ask.HumanInputResponse;
import io.leavesfly.jimi.wire.message.*;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * 应用层持有会话资源和状态投影；视图关闭不销毁执行。
 */
public final class SessionHandle {
    public record Activity(long sequence, String type, String agent, String text) {
    }

    public record Interaction(String id, String runId, String kind, String title, String preview,
                              List<String> choices) {
    }

    public record Snapshot(String sessionId, String title, RunSnapshot run, String assistantText,
                           List<Activity> activities, List<Interaction> interactions, long revision) {
    }

    private record Pending(Interaction view, Object request) {
    }

    private final JimiEngine engine;
    private final EngineClient client;
    private final Session session;
    private final FileLease lease;
    private final Disposable subscription;
    private final Sinks.Many<Long> changes = Sinks.many().replay().latest();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final Map<String, String> resolved = new LinkedHashMap<>();
    private final Deque<Activity> activities = new ArrayDeque<>();
    private final StringBuilder text = new StringBuilder();
    private RunSnapshot run = new RunSnapshot(null, null, "IDLE", null, null, null);
    private String title;
    private Consumer<String> userInputHook;
    private long revision;
    private boolean closed;
    private final List<Runnable> stopActions = new ArrayList<>();

    public synchronized void onStop(Runnable action) {
        stopActions.add(action);
    }

    public SessionHandle(JimiEngine engine, SessionManager manager, FileLease lease, String title) {
        this.engine = engine;
        this.client = new WireEngineClient(engine, manager);
        this.session = engine.getRuntime().getSession();
        this.lease = lease;
        this.title = title;
        restoreProjection();
        RunSnapshot current = client.queryRun().block(Duration.ofSeconds(5));
        if (current != null && current.runId() != null) {
            run = current;
            if ("INTERRUPTED".equals(current.status())) activity("run", "main", "上次任务已中断，没有自动重放工具");
        }
        this.subscription = client.subscribe().subscribe(this::accept, this::eventFailure);
    }

    public String id() {
        return session.getId();
    }

    Session session() {
        return session;
    }

    public EngineClient client() {
        return client;
    }

    WorkspaceRuntime workspace() {
        return engine.getRuntime().getWorkspace();
    }

    public Flux<Long> changes() {
        return changes.asFlux();
    }

    public synchronized void setTitle(String title) {
        this.title = title;
        changed();
    }

    /**
     * 注册用户输入文本回调：应用层据此在首次输入时生成会话标题；异步落盘，不阻塞调用线程。
     */
    public synchronized void onUserInput(Consumer<String> hook) {
        this.userInputHook = hook;
    }

    /**
     * 提交入口包装：Desktop 聊天提交经此上报用户输入文本。
     */
    public Mono<RunSnapshot> submit(String requestId, List<ContentPart> input) {
        noteUserInput(input);
        return client.submit(requestId, input);
    }

    /**
     * 命令入口包装：CLI 普通对话经 runCommand 上报用户输入文本。
     */
    public Mono<Void> runCommand(String input) {
        return runCommand(List.of(TextPart.of(input)));
    }

    public Mono<Void> runCommand(List<ContentPart> input) {
        noteUserInput(input);
        return client.runCommand(input);
    }

    private void noteUserInput(List<ContentPart> input) {
        if (input == null) return;
        StringBuilder text = new StringBuilder();
        for (ContentPart part : input) if (part instanceof TextPart p) text.append(p.getText());
        String value = text.toString().strip();
        if (value.isEmpty()) return;
        Consumer<String> hook;
        synchronized (this) {
            hook = userInputHook;
        }
        if (hook != null) hook.accept(value);
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(id(), title, run, text.toString(), List.copyOf(activities),
                pending.values().stream().map(Pending::view).toList(), revision);
    }

    /**
     * 轻量变更版本号：UI 轮询先比对 revision，未变化时免做全量快照拷贝。
     */
    public synchronized long revision() {
        return revision;
    }

    private synchronized void accept(WireMessage message) {
        SessionEvent envelope = message instanceof SessionEvent e ? e : null;
        WireMessage payload = SessionEvent.unwrap(message);
        String agent = envelope == null ? "main" : envelope.agentExecutionId();
        String runId = envelope == null ? run.runId() : envelope.runId();
        if (payload instanceof RunSnapshot state) {
            if (!Objects.equals(run.runId(), state.runId())) text.setLength(0);
            run = state;
            if (state.terminal() || "CANCELLING".equals(state.status())) clearInteractions();
            activity("run", agent, state.status() + (state.error() == null ? "" : ": " + state.error()));
        } else if (payload instanceof ContentPartMessage part) {
            if (part.getContentPart() instanceof io.leavesfly.jimi.llm.message.TextPart p) {
                if ("main".equals(agent)) {
                    if (text.length() < 1_000_000)
                        text.append(p.getText(), 0, Math.min(p.getText().length(), 1_000_000 - text.length()));
                } else activity("agent", agent, p.getText());
            }
        } else if (payload instanceof ApprovalRequest approval) {
            if (!Objects.equals(runId, run.runId()) || run.terminal() || "CANCELLING".equals(run.status())) {
                approval.resolve(ApprovalResponse.REJECT);
                return;
            }
            String id = UUID.randomUUID().toString();
            pending.put(id, new Pending(new Interaction(id, runId, "approval", approval.getDescription(),
                    approval.getPreview(), List.of()), approval));
        } else if (payload instanceof HumanInputRequest input) {
            if (!Objects.equals(runId, run.runId()) || run.terminal() || "CANCELLING".equals(run.status())) {
                input.resolve(HumanInputResponse.rejected());
                return;
            }
            pending.put(input.getRequestId(), new Pending(new Interaction(input.getRequestId(), runId,
                    input.getInputType().name(), input.getQuestion(), null,
                    input.getChoices() == null ? List.of() : List.copyOf(input.getChoices())), input));
        } else if (payload instanceof ToolCallMessage call) {
            activity("tool", agent, call.getToolCall().getFunction().getName() + "\n" + limit(call.getToolCall().getFunction().getArguments()));
        } else if (payload instanceof ToolResultMessage result) {
            activity("result", agent, result.getToolCallId() + "\n" + limit(result.getToolResult().getOutput()));
        } else if (payload instanceof ToolOutputDelta output) {
            activity("output", agent, output.toolCallId() + "\n" + limit(output.text()));
        } else activity(payload.getMessageType(), agent, limit(payload.toString()));
        changed();
        if (payload instanceof RunSnapshot state && state.terminal()) persistProjection();
    }

    private void activity(String type, String agent, String value) {
        activities.addLast(new Activity(revision + 1, type, agent, limit(value)));
        while (activities.size() > 256) activities.removeFirst();
    }

    private static String limit(String s) {
        return s == null ? "" : s.substring(0, Math.min(s.length(), 8192));
    }

    private void changed() {
        changes.tryEmitNext(++revision);
    }

    private synchronized void eventFailure(Throwable error) {
        activity("error", "main", error.getMessage());
        changed();
    }

    public Mono<Void> respond(String requestId, String expectedRunId, String answer) {
        return Mono.fromRunnable(() -> {
            synchronized (this) {
                if (resolved.containsKey(requestId) && Objects.equals(resolved.get(requestId), expectedRunId)) return;
                Pending item = pending.get(requestId);
                if (item == null || !Objects.equals(item.view.runId(), expectedRunId) || run.terminal() || "CANCELLING".equals(run.status()))
                    throw new IllegalStateException("交互已处理或过期");
                if (item.request instanceof ApprovalRequest approval) {
                    ApprovalResponse response = switch (answer) {
                        case "approve" -> ApprovalResponse.APPROVE;
                        case "session" -> ApprovalResponse.APPROVE_FOR_SESSION;
                        default -> ApprovalResponse.REJECT;
                    };
                    pending.remove(requestId);
                    approval.resolve(response);
                } else if (item.request instanceof HumanInputRequest input) {
                    pending.remove(requestId);
                    input.resolve("CONFIRM".equals(item.view.kind())
                            ? ("approve".equals(answer) ? HumanInputResponse.approved()
                            : "reject".equals(answer) ? HumanInputResponse.rejected() : HumanInputResponse.needsModification(answer))
                            : HumanInputResponse.inputProvided(answer));
                }
                resolved.put(requestId, expectedRunId);
                if (resolved.size() > 512) resolved.remove(resolved.keySet().iterator().next());
                changed();
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private void clearInteractions() {
        for (Pending item : pending.values()) {
            if (item.request instanceof ApprovalRequest approval) approval.resolve(ApprovalResponse.REJECT);
            if (item.request instanceof HumanInputRequest input)
                input.resolve(HumanInputResponse.builder().status(HumanInputResponse.Status.REJECTED).content("任务已结束").build());
        }
        pending.clear();
    }

    Mono<Void> closeIfIdle() {
        return engine.getWire().request(new io.leavesfly.jimi.wire.message.request.RunControlRequest(
                io.leavesfly.jimi.wire.message.request.RunControlRequest.Action.CLOSE_IF_IDLE, null, null)).then(close());
    }

    public Mono<Void> close() {
        return Mono.<Void>defer(() -> {
            synchronized (this) {
                if (closed) return Mono.empty();
                stopActions.forEach(Runnable::run);
                stopActions.clear();
            }
            return client.queryRun().flatMap(state -> {
                if (state.runId() != null && !state.terminal())
                    return client.cancel(state.runId()).then(waitForTerminal());
                return Mono.empty();
            }).then(Mono.fromRunnable(() -> {
                synchronized (this) {
                    if (closed) return;
                    clearInteractions();
                    engine.close();
                    engine.getRuntime().getResources().close();
                    subscription.dispose();
                    engine.getWire().complete();
                    try {
                        lease.close();
                    } catch (Exception e) {
                        throw new IllegalStateException("释放会话锁失败", e);
                    }
                    closed = true;
                    changes.tryEmitComplete();
                }
            })).then();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private java.nio.file.Path projectionPath() {
        return session.getHistoryFile().resolveSibling(id() + ".view.json");
    }

    private void restoreProjection() {
        if (session.getHistoryFile() == null || !java.nio.file.Files.exists(projectionPath())) return;
        try {
            Snapshot saved = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .readValue(projectionPath().toFile(), Snapshot.class);
            run = saved.run();
            text.append(saved.assistantText());
            activities.addAll(saved.activities());
            revision = saved.revision();
        } catch (Exception e) {
            throw new IllegalStateException("无法读取任务展示记录: " + projectionPath(), e);
        }
    }

    private void persistProjection() {
        if (session.getHistoryFile() == null) return;
        try {
            var target = projectionPath();
            var temp = java.nio.file.Files.createTempFile(target.getParent(), "view-", ".tmp");
            try {
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValue(temp.toFile(), snapshot());
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                java.nio.file.Files.deleteIfExists(temp);
            }
        } catch (Exception e) {
            eventFailure(new IllegalStateException("任务展示记录保存失败: " + projectionPath(), e));
        }
    }

    private Mono<Void> waitForTerminal() {
        return Flux.interval(Duration.ofMillis(50)).concatMap(i -> client.queryRun())
                .filter(RunSnapshot::terminal).next().timeout(Duration.ofSeconds(10)).then();
    }
}

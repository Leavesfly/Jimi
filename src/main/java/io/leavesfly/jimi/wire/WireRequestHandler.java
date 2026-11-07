package io.leavesfly.jimi.wire;

import io.leavesfly.jimi.config.info.ShellUIConfig;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.wire.message.WireRequest;
import io.leavesfly.jimi.wire.message.request.*;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;

/**
 * Wire 请求处理器
 * <p>
 * 在 Engine 侧订阅 Wire 上行请求流，根据请求类型分发到对应的处理逻辑，
 * 处理完成后通过 WireRequest 内置的 Sink 回写响应。
 * <p>
 * 生命周期由 JimiEngine 管理，在 Engine 创建时注册一次；Wire 的 Sink 在整个
 * 生命周期内保持不变，reset 时无需重新订阅。
 */
@Slf4j
public class WireRequestHandler {

    private final Wire wire;
    private final AgentExecutor executor;
    private Disposable subscription;

    /**
     * 命令执行许可（公平信号量，容量 1）。
     * <p>
     * 串行化所有 run_command 执行：主 REPL 输入与后台 /loop、/goal 迭代共享同一许可，
     * 避免并发调用 executor.execute 导致共享 Context/history 状态被破坏。
     */
    private final io.leavesfly.jimi.app.RunController runs;
    private final reactor.core.Disposable.Composite operations = reactor.core.Disposables.composite();

    public io.leavesfly.jimi.app.RunController getRuns() {
        return runs;
    }

    public WireRequestHandler(Wire wire, AgentExecutor executor) {
        this.wire = wire;
        this.executor = executor;
        this.runs = new io.leavesfly.jimi.app.RunController(executor, wire);
    }

    /**
     * 启动请求监听
     */
    public void start() {
        if (subscription != null) subscription.dispose();
        this.subscription = wire.requests().publishOn(Schedulers.boundedElastic()).subscribe(
                this::handleRequest,
                error -> log.error("Wire request handler error", error)
        );
        log.info("WireRequestHandler started");
    }

    /**
     * 停止请求监听
     */
    public void stop() {
        runs.close();
        operations.dispose();
        if (subscription != null && !subscription.isDisposed()) {
            subscription.dispose();
        }
    }

    private void handleRequest(WireRequest<?> request) {
        String messageType = request.getMessageType();
        log.debug("Handling wire request: {}", messageType);

        try {
            switch (messageType) {
                case "request.run_control":
                    var control = (io.leavesfly.jimi.wire.message.request.RunControlRequest) request;
                    observe(control, Mono.fromCallable(() -> switch (control.action()) {
                        case SUBMIT -> runs.submit(control.id(), control.input());
                        case CANCEL -> runs.cancel(control.id());
                        case QUERY -> runs.snapshot();
                        case CLOSE_IF_IDLE -> runs.closeIfIdle();
                    }).subscribeOn(Schedulers.boundedElastic()));
                    break;
                case "request.run_command":
                    handleRunCommand((RunCommandRequest) request);
                    break;
                case "request.tool_execute":
                    handleToolExecute((ToolExecuteRequest) request);
                    break;
                case "request.tool_query":
                    handleToolQuery((ToolQueryRequest) request);
                    break;
                case "request.context_query":
                    handleContextQuery((ContextQueryRequest) request);
                    break;
                case "request.tool_names_query":
                    handleToolNamesQuery((ToolNamesQueryRequest) request);
                    break;
                case "request.runtime_info_query":
                    handleRuntimeInfoQuery((RuntimeInfoQueryRequest) request);
                    break;
                case "request.theme_update":
                    handleThemeUpdate((ThemeUpdateRequest) request);
                    break;
                case "request.session_reset":
                    handleSessionReset((SessionResetRequest) request);
                    break;
                default:
                    log.warn("Unknown wire request type: {}", messageType);
                    request.fail(new UnsupportedOperationException("Unknown request type: " + messageType));
            }
        } catch (Exception e) {
            log.error("Failed to handle wire request: {}", messageType, e);
            request.fail(e);
        }
    }

    private <T> void observe(WireRequest<T> request, Mono<T> operation) {
        Disposable.Swap holder = reactor.core.Disposables.swap();
        if (!operations.add(holder)) {
            request.fail(new IllegalStateException("会话已关闭"));
            return;
        }
        holder.update(operation.doFinally(signal -> {
            operations.remove(holder);
            if (signal == reactor.core.publisher.SignalType.CANCEL)
                request.fail(new IllegalStateException("会话已关闭"));
        }).subscribe(request::complete, request::fail, request::completeEmpty));
    }

    private void handleRunCommand(RunCommandRequest request) {
        observe(request, runs.run(request.getInput()));
    }

    private void handleToolExecute(ToolExecuteRequest request) {
        observe(request, runs.executeTool(request.getToolName(), request.getArguments()));
    }

    private void handleToolQuery(ToolQueryRequest request) {
        boolean hasTool = executor.getToolRegistry().hasTool(request.getToolName());
        request.complete(hasTool);
    }

    private void handleContextQuery(ContextQueryRequest request) {
        Context context = executor.getContext();
        ContextQueryRequest.ContextInfo info = ContextQueryRequest.ContextInfo.builder()
                .tokenCount(context.getTokenCount())
                .historySize(context.getHistory().size())
                .checkpointCount(context.getnCheckpoints())
                .build();
        request.complete(info);
    }

    private void handleRuntimeInfoQuery(RuntimeInfoQueryRequest request) {
        var runtime = executor.getRuntime();
        RuntimeInfoQueryRequest.RuntimeInfo info = RuntimeInfoQueryRequest.RuntimeInfo.builder()
                .llmConfigured(runtime.getLlm() != null)
                .workDir(runtime.getBuiltinArgs() != null
                        ? runtime.getBuiltinArgs().getJimiWorkDir().toString() : "")
                .sessionId(runtime.getSession() != null ? runtime.getSession().getId() : "")
                .historyFile(runtime.getSession() != null && runtime.getSession().getHistoryFile() != null
                        ? runtime.getSession().getHistoryFile().toString() : "")
                .yoloMode(runtime.isYoloMode())
                .build();
        request.complete(info);
    }

    private void handleToolNamesQuery(ToolNamesQueryRequest request) {
        request.complete(new ArrayList<>(executor.getToolRegistry().getToolNames()));
    }

    private void handleThemeUpdate(ThemeUpdateRequest request) {
        ShellUIConfig shellUI = executor.getRuntime().getConfig().getShellUI();
        if (shellUI != null) {
            shellUI.setThemeName(request.getThemeName());
            shellUI.setTheme(request.getThemeConfig());
        }
        request.completeEmpty();
    }

    private void handleSessionReset(SessionResetRequest request) {
        if (runs.busy()) {
            request.fail(new IllegalStateException("SESSION_BUSY"));
            return;
        }
        executor.getContext().revertTo(0)
                .doOnSuccess(v -> request.completeEmpty())
                .doOnError(request::fail)
                .subscribe();
    }
}

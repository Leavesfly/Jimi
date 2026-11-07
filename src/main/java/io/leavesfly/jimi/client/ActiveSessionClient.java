package io.leavesfly.jimi.client;

import io.leavesfly.jimi.app.JimiApplicationService;
import io.leavesfly.jimi.app.SessionHandle;
import io.leavesfly.jimi.llm.message.ContentPart;
import io.leavesfly.jimi.tool.ToolResult;
import io.leavesfly.jimi.wire.message.WireMessage;
import io.leavesfly.jimi.wire.message.request.ContextQueryRequest;
import io.leavesfly.jimi.wire.message.request.RuntimeInfoQueryRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.nio.file.Path;
import java.util.List;

/**
 * CLI 当前会话绑定。/new 创建完整运行时，并原子切换事件订阅。
 */
public final class ActiveSessionClient implements EngineClient {
    private final JimiApplicationService service;
    private final JimiApplicationService.OpenSessionRequest options;
    private final Sinks.Many<SessionHandle> selections = Sinks.many().replay().latest();
    private volatile SessionHandle active;

    public ActiveSessionClient(JimiApplicationService service, SessionHandle initial,
                               JimiApplicationService.OpenSessionRequest options) {
        this.service = service;
        this.options = options;
        this.active = initial;
        selections.tryEmitNext(initial);
    }

    public SessionHandle handle() {
        return active;
    }

    public synchronized void bind(SessionHandle handle) {
        active = handle;
        selections.tryEmitNext(handle);
    }

    private EngineClient client() {
        return active.client();
    }

    public String getAgentName() {
        return client().getAgentName();
    }

    public String getModelName() {
        return client().getModelName();
    }

    public Path getWorkDir() {
        return client().getWorkDir();
    }

    public boolean isYoloMode() {
        return client().isYoloMode();
    }

    public Mono<Void> runCommand(String text) {
        return handle().runCommand(text);
    }

    public Mono<Void> runCommand(List<ContentPart> input) {
        return handle().runCommand(input);
    }

    public Mono<ToolResult> executeTool(String tool, String args) {
        return client().executeTool(tool, args);
    }

    public boolean hasTool(String name) {
        return client().hasTool(name);
    }

    public int getTokenCount() {
        return client().getTokenCount();
    }

    public int getHistorySize() {
        return client().getHistorySize();
    }

    public List<String> getToolNames() {
        return client().getToolNames();
    }

    public ContextQueryRequest.ContextInfo getContextInfo() {
        return client().getContextInfo();
    }

    public Mono<Void> resetContext() {
        return client().resetContext();
    }

    public RuntimeInfoQueryRequest.RuntimeInfo getRuntimeInfo() {
        return client().getRuntimeInfo();
    }

    public String getSessionId() {
        return active.id();
    }

    public Flux<WireMessage> subscribe() {
        return selections.asFlux().switchMap(h -> h.client().subscribe());
    }

    public Mono<io.leavesfly.jimi.app.RunSnapshot> submit(String id, List<ContentPart> input) {
        return handle().submit(id, input);
    }

    public Mono<io.leavesfly.jimi.app.RunSnapshot> cancel(String id) {
        return client().cancel(id);
    }

    public Mono<io.leavesfly.jimi.app.RunSnapshot> queryRun() {
        return client().queryRun();
    }

    public Mono<Void> newSession() {
        return service.openSession(new JimiApplicationService.OpenSessionRequest(options.workDir(), null, false,
                        options.model(), options.agentFile(), options.yolo(), options.mcpConfigs(), options.trusted(), options.worktree()))
                .doOnNext(this::bind).then();
    }
}

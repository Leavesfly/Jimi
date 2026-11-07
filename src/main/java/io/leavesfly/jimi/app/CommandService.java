package io.leavesfly.jimi.app;

import io.leavesfly.jimi.client.ActiveSessionClient;
import io.leavesfly.jimi.command.CommandContext;
import io.leavesfly.jimi.command.CommandHandler;
import io.leavesfly.jimi.command.CommandOutput;
import io.leavesfly.jimi.command.CommandRegistry;
import io.leavesfly.jimi.command.handlers.GoalCommandHandler;
import io.leavesfly.jimi.command.handlers.LoopCommandHandler;
import io.leavesfly.jimi.plugin.command.PluginCommandHandler;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 共享命令分派，状态型命令按会话实例化；与具体 UI 输出无关。
 */
@Service
public final class CommandService {
    private record Commands(GoalCommandHandler goal, LoopCommandHandler loop, PluginCommandHandler plugins) {
    }

    private final CommandRegistry registry;
    private final JimiApplicationService application;
    private final Map<String, Commands> sessions = new ConcurrentHashMap<>();

    public CommandService(CommandRegistry registry, JimiApplicationService application) {
        this.registry = registry;
        this.application = application;
    }

    private Commands commands(SessionHandle handle) {
        return sessions.computeIfAbsent(handle.id(), id -> {
            Commands commands = new Commands(((GoalCommandHandler) registry.getHandler("goal")).forSession(handle.session()),
                    ((LoopCommandHandler) registry.getHandler("loop")).isolated(),
                    ((PluginCommandHandler) registry.getHandler("plugin")).forRegistry(handle.workspace().plugins()));
            handle.onStop(() -> {
                commands.loop.close();
                commands.goal.destroy();
                sessions.remove(id);
            });
            return commands;
        });
    }

    public Mono<String> execute(SessionHandle handle, String input) {
        StringBuffer output = new StringBuffer();
        String[] parts = input.substring(1).strip().split("\\s+", 2);
        CommandOutput sink = text -> {
            if (output.length() < 1_000_000) output.append(text).append('\n');
        };
        CommandContext context = CommandContext.builder().engineClient(handle.client()).commandName(parts[0])
                .args(parts.length > 1 ? parts[1].split("\\s+") : new String[0]).rawInput(input)
                .outputFormatter(sink).build();
        return Mono.fromCallable(() -> {
                    execute(handle, context);
                    return output.toString();
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    public void execute(SessionHandle handle, CommandContext context) throws Exception {
        Commands local = commands(handle);
        String name = context.getCommandName().toLowerCase(java.util.Locale.ROOT);
        if ("model".equals(name)) {
            if (context.getArgCount() != 1) {
                context.getOutputFormatter().println("用法: /model <配置名称>；可用模型: " + application.modelNames());
                return;
            }
            SessionHandle next = application.reconfigureSession(handle.id(), context.getArg(0), null).block();
            if (context.getEngineClient() instanceof ActiveSessionClient active) active.bind(next);
            context.getOutputFormatter().println("模型已更新，历史保留，临时授权已清空");
            return;
        }
        if ("cancel".equals(name)) {
            context.getOutputFormatter().println(handle.client().cancel(null).block().status());
            return;
        }
        if ("new".equals(name) && !(context.getEngineClient() instanceof ActiveSessionClient)) {
            var request = new JimiApplicationService.OpenSessionRequest(handle.workspace().root(), null, false,
                    handle.client().getModelName(), null, false, java.util.List.of(), true, false);
            SessionHandle next = application.openSession(request).block();
            context.getOutputFormatter().println("已创建会话: " + next.id());
            return;
        }
        if ("goal".equals(name)) {
            local.goal.execute(context.toBuilder().engineClient(handle.client()).build());
            return;
        }
        if ("loop".equals(name)) {
            local.loop.execute(context.toBuilder().engineClient(handle.client()).build());
            return;
        }
        if ("plugin".equals(name)) {
            if (!handle.snapshot().run().terminal() && handle.snapshot().run().runId() != null
                    && context.getArgCount() > 0 && !java.util.Set.of("list", "info", "help").contains(context.getArg(0)))
                throw new IllegalStateException("运行中不能变更扩展，请等待任务结束");
            local.plugins.execute(context);
            return;
        }
        CommandHandler custom = handle.workspace().commands().getHandler(name);
        if (custom != null) {
            custom.execute(context);
            return;
        }
        registry.execute(name, context);
    }
}

package io.leavesfly.jimi.ui.shell;

import io.leavesfly.jimi.app.*;
import io.leavesfly.jimi.client.ActiveSessionClient;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 终端启动适配器，与桌面复用应用服务和完整会话生命周期。
 */
public final class CliUiLauncher implements UiLauncher {
    @Override
    public int launch(LaunchOptions options) throws Exception {
        if (!confirmTrust(options, new ProjectTrust()))
            throw new IllegalArgumentException(
                    "需确认项目信任：在终端回答 y（确认后记入 ~/.jimi/trusted-projects.json），或显式传入 --trust-project");
        try (var context = AppBootstrap.start()) {
            JimiApplicationService service = context.getBean(JimiApplicationService.class);
            try {
                SessionHandle session = service.openSession(options.sessionRequest(true)).block();
                if (session == null) throw new IllegalStateException("会话初始化失败");
                var client = new ActiveSessionClient(service, session, options.sessionRequest(true));
                try (ShellUI shell = new ShellUI(client, context)) {
                    if (options.command == null || options.command.isBlank()) shell.run().block();
                    else client.runCommand(options.command).block();
                }
                return 0;
            } finally {
                service.shutdown().block(Duration.ofSeconds(15));
            }
        }
    }

    /**
     * 信任来源优先级：--trust-project > 本机已记录 > 交互确认。
     * IDE 或输出被接管时 System.console() 为空，退回标准输入；读到 EOF 视为未确认，启动仍要求显式参数。
     */
    static boolean confirmTrust(LaunchOptions options, ProjectTrust trust) {
        if (options.trusted) {
            trust.remember(options.workDir);
            return true;
        }
        if (trust.trusted(options.workDir)) return true;
        String answer = ask("信任项目 %s 中的 Hook、脚本与 MCP 配置？[y/N] ".formatted(options.workDir));
        if (answer == null || !"y".equalsIgnoreCase(answer.strip())) return false;
        trust.remember(options.workDir);
        return true;
    }

    private static String ask(String prompt) {
        Console console = System.console();
        if (console != null) return console.readLine(prompt);
        System.out.print(prompt);
        System.out.flush();
        try {
            return new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        } catch (IOException e) {
            return null;
        }
    }
}

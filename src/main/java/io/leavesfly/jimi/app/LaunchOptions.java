package io.leavesfly.jimi.app;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 唯一的参数定义；解析先于 Spring、会话和图形工具包初始化。
 */
@Command(name = "jimi", description = "Jimi 智能开发助手", mixinStandardHelpOptions = true, version = "0.1.0")
public final class LaunchOptions {
    public enum Ui {cli, desktop}

    public boolean explicitWorkDir;
    @Option(names = "--ui", defaultValue = "cli", description = "界面: ${COMPLETION-CANDIDATES}（默认: ${DEFAULT-VALUE}）")
    public Ui ui = Ui.cli;
    @Option(names = {"-w", "--work-dir"}, description = "工作目录")
    public Path workDir = Path.of(System.getProperty("user.dir"));
    @Option(names = {"-C", "--continue"}, description = "继续最后会话")
    public boolean continueLast;
    @Option(names = "--session", description = "恢复指定会话")
    public String sessionId;
    @Option(names = {"-m", "--model"}, description = "模型名称")
    public String model;
    @Option(names = {"-y", "--yolo", "--yes"}, description = "本次会话自动批准工具操作")
    public boolean yolo;
    @Option(names = "--trust-project", description = "明确允许当前项目的 Hook、脚本与 MCP 配置，并记入本机信任记录")
    public boolean trusted;
    @Option(names = "--worktree", description = "为新会话创建独立 Git Worktree")
    public boolean worktree;
    @Option(names = "--agent-file", description = "Agent 规范")
    public Path agentFile;
    @Option(names = "--mcp-config-file", description = "MCP 配置，可重复")
    public List<Path> mcpConfigs = new ArrayList<>();
    @Option(names = {"-c", "--command"}, description = "任务输入；桌面模式作为草稿")
    public String command;
    @Option(names = "--verbose")
    public boolean verbose;
    @Option(names = "--debug")
    public boolean debug;

    public void validate() {
        if (sessionId != null && continueLast) throw new IllegalArgumentException("--session 与 -C 不能同时使用");
        if (worktree && (sessionId != null || continueLast))
            throw new IllegalArgumentException("--worktree 仅用于新会话");
    }

    public JimiApplicationService.OpenSessionRequest sessionRequest(boolean trusted) {
        return new JimiApplicationService.OpenSessionRequest(workDir, sessionId, continueLast, model,
                agentFile, yolo, List.copyOf(mcpConfigs), trusted, worktree);
    }
}

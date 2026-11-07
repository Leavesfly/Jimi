package io.leavesfly.jimi.tool.core;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.leavesfly.jimi.core.permission.ToolRisk;
import io.leavesfly.jimi.tool.AbstractTool;
import io.leavesfly.jimi.tool.ToolResult;
import io.leavesfly.jimi.tool.ToolResultBuilder;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * BashTool 工具 - 执行 Shell 命令
 * 支持超时控制和输出流式读取
 * <p>
 * 审批与命令沙箱判定统一由
 * {@link io.leavesfly.jimi.core.permission.PermissionGate} 在调度层完成，
 * 本工具只声明自己的风险等级与权限目标字段。
 * <p>
 * 使用 @Scope("prototype") 使每次获取都是新实例
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class BashTool extends AbstractTool<BashTool.Params> {

    private static final int MAX_TIMEOUT = 3 * 60; // 3分钟
    private io.leavesfly.jimi.core.engine.JimiRuntime runtime;

    public void setRuntime(io.leavesfly.jimi.core.engine.JimiRuntime runtime) {
        this.runtime = runtime;
    }

    /**
     * 参数模型
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Params {
        /**
         * 要执行的 BashTool 命令
         */
        @JsonPropertyDescription("需要执行的 shell 命令字符串，支持所有 bash 语法")
        private String command;

        /**
         * 超时时间（秒）
         */
        @JsonPropertyDescription("命令执行的超时时间（秒），取值范围 1-" + MAX_TIMEOUT + "。默认 60 秒")
        @Builder.Default
        private int timeout = 60;
    }

    /**
     * 默认构造函数（Spring 调用）
     */
    public BashTool() {
        super(
                "BashTool",
                "执行 bash 命令并支持超时控制。最大超时时间为 " + MAX_TIMEOUT + " 秒。",
                Params.class
        );
    }

    @Override
    public boolean isConcurrentSafe() {
        return false;
    }

    @Override
    public ToolRisk getRisk() {
        return ToolRisk.EXECUTE;
    }

    @Override
    public List<String> getPermissionTargetFields() {
        return List.of("command");
    }

    @Override
    public Mono<ToolResult> execute(Params params) {
        return Mono.defer(() -> {
            // 验证参数
            if (params.command == null || params.command.trim().isEmpty()) {
                return Mono.just(ToolResult.error(
                        "Command is required. Please provide a valid command to execute.",
                        "Missing command"
                ));
            }

            // 验证超时参数
            if (params.timeout < 1 || params.timeout > MAX_TIMEOUT) {
                return Mono.just(ToolResult.error(
                        String.format("Invalid timeout: %d. Timeout must be between 1 and %d seconds.", params.timeout, MAX_TIMEOUT),
                        "Invalid timeout"
                ));
            }

            return Mono.deferContextual(context -> executeCommand(params.command, params.timeout,
                    context.getOrDefault("toolCallId", "shell")));
        });
    }

    /**
     * 执行命令
     */
    private Mono<ToolResult> executeCommand(String command, int timeoutSeconds, String toolCallId) {
        return Mono.fromCallable(() -> {
                    ToolResultBuilder builder = new ToolResultBuilder();
                    Process process = null;

                    try {
                        // 根据操作系统选择 shell
                        String[] cmdArray = {io.leavesfly.jimi.common.PlatformCommands.bash(), "-c", command};

                        // 启动进程
                        ProcessBuilder processBuilder = new ProcessBuilder(cmdArray);
                        if (runtime != null) {
                            if (runtime.getResources().isCancelled()) throw new InterruptedException("任务已取消");
                            processBuilder.directory(runtime.getWorkDir().toFile());
                        }
                        processBuilder.redirectErrorStream(true); // 合并 stdout 和 stderr
                        process = processBuilder.start();
                        if (runtime != null) runtime.getResources().track(process);

                        // 在单独的线程中读取输出，避免阻塞
                        final Process finalProcess = process;
                        Thread outputReader = new Thread(() -> {
                            try (BufferedReader reader = new BufferedReader(
                                    new InputStreamReader(finalProcess.getInputStream(), StandardCharsets.UTF_8))) {
                                String line;
                                int retained = 0;
                                while ((line = reader.readLine()) != null) {
                                    if (retained < 1_000_000) {
                                        String chunk = line.substring(0, Math.min(line.length(), 8192)) + "\n";
                                        builder.write(chunk);
                                        retained += chunk.length();
                                        if (runtime != null && runtime.getWire() != null)
                                            runtime.getWire().send(new io.leavesfly.jimi.wire.message.ToolOutputDelta(toolCallId, chunk));
                                    }
                                }
                                if (retained >= 1_000_000) builder.write("\n[输出已达到保留上限]\n");
                            } catch (Exception e) {
                                log.debug("Output reading interrupted: {}", e.getMessage());
                            }
                        });
                        outputReader.setDaemon(true);
                        outputReader.start();

                        // 等待完成（带超时）
                        boolean completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);

                        if (!completed) {
                            // 超时，强制结束进程；先 kill 让读取线程读到 EOF 退出，
                            // 否则它仍在并发写 builder，而下面立刻要读取 builder 的内容
                            io.leavesfly.jimi.core.session.SessionResources.terminate(process);
                            outputReader.join(1000);
                            return builder.error(
                                    String.format("Command killed by timeout (%ds)", timeoutSeconds),
                                    String.format("Killed by timeout (%ds)", timeoutSeconds)
                            );
                        }

                        // 给输出读取线程一点时间完成
                        outputReader.join(1000); // 最多等待1秒读取剩余输出

                        // 检查退出码
                        int exitCode = process.exitValue();
                        if (exitCode == 0) {
                            return builder.ok("Command executed successfully.");
                        } else {
                            return builder.error(
                                    String.format("Command failed with exit code: %d.", exitCode),
                                    String.format("Failed with exit code: %d", exitCode)
                            );
                        }

                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        if (process != null) {
                            io.leavesfly.jimi.core.session.SessionResources.terminate(process);
                        }
                        return builder.error(
                                "Command execution was interrupted",
                                "Interrupted"
                        );
                    } catch (Exception e) {
                        log.error("Shell 执行失败，请检查 Bash 安装和 jimi.tools.bash 配置", e);
                        return builder.error(
                                String.format("Failed to execute command. Error: %s", e.getMessage()),
                                "Execution failed"
                        );
                    } finally {
                        if (process != null) {
                            io.leavesfly.jimi.core.session.SessionResources.terminate(process);
                            if (runtime != null && !process.isAlive()) runtime.getResources().untrack(process);
                        }
                    }
                })
                // 命令执行是阻塞式 I/O（waitFor 最长可达超时时间），调度到弹性线程池
                // 避免占用引擎订阅线程，与 SyncTool/MCPTool 的处理方式保持一致
                .subscribeOn(Schedulers.boundedElastic());
    }
}

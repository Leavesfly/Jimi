package io.leavesfly.jimi.common;

import io.leavesfly.jimi.tool.ToolResult;
import io.leavesfly.jimi.tool.core.BashTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 统一脚本执行器
 * <p>
 * 提供统一的脚本执行能力。
 */
@Slf4j
@Service
public class ScriptRunner {

    @Autowired
    private ApplicationContext applicationContext;

    private static final int DEFAULT_TIMEOUT = 60;

    private static final Map<String, String> SCRIPT_EXECUTORS = Map.of(
            "bash", "/bin/bash",
            "sh", "/bin/sh",
            "python", "python3",
            "python3", "python3",
            "node", "node",
            "ruby", "ruby"
    );

    private static final Map<String, String> EXTENSION_TO_TYPE = Map.of(
            ".sh", "bash",
            ".bash", "bash",
            ".py", "python",
            ".js", "node",
            ".rb", "ruby"
    );

    /**
     * 执行内联脚本（用于 Custom Commands）
     *
     * @param script      脚本内容
     * @param workDir     工作目录
     * @param timeout     超时时间（秒），0 表示使用默认值
     * @param environment 额外的环境变量（可为 null）
     */
    public Mono<Void> runInlineScript(String script, Path workDir, int timeout, Map<String, String> environment) {
        return Mono.<Void>fromRunnable(() -> {
            int effectiveTimeout = timeout > 0 ? timeout : DEFAULT_TIMEOUT;
            Process process = null;
            try {
                ProcessBuilder processBuilder = new ProcessBuilder(PlatformCommands.bash(), "-c", script);
                if (workDir != null) {
                    processBuilder.directory(workDir.toFile());
                }
                processBuilder.redirectErrorStream(true);

                if (environment != null && !environment.isEmpty()) {
                    processBuilder.environment().putAll(environment);
                }

                process = processBuilder.start();

                // 输出必须由独立线程消费：在当前线程同步读到 EOF 时，
                // 脚本挂起（不退出且不关闭 stdout）会让 readLine 永久阻塞，
                // 下面的 waitFor 超时永远等不到执行机会
                Thread outputPump = startOutputPump(process);

                if (!process.waitFor(effectiveTimeout, TimeUnit.SECONDS)) {
                    log.error("Script execution timed out after {}s", effectiveTimeout);
                    return;
                }
                // 进程已退出，给读取线程收尾时间
                outputPump.join(1000);

                int exitCode = process.exitValue();
                if (exitCode != 0) {
                    log.error("Script failed with exit code {}", exitCode);
                } else {
                    log.debug("Script executed successfully");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("Interrupted while waiting for inline script");
            } catch (Exception e) {
                log.error("Failed to execute inline script", e);
            } finally {
                // 超时、异常、中断路径都要回收子进程，避免残留
                if (process != null && process.isAlive()) {
                    io.leavesfly.jimi.core.session.SessionResources.terminate(process);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 启动守护线程消费子进程输出（已合并 stderr）
     */
    private Thread startOutputPump(Process process) {
        Thread pump = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    log.info("[Script] {}", line);
                }
            } catch (Exception e) {
                log.debug("Script output reading stopped: {}", e.getMessage());
            }
        }, "script-output-pump");
        pump.setDaemon(true);
        pump.start();
        return pump;
    }

    /**
     * 执行脚本文件（用于 Skills）
     *
     * @param scriptPath  脚本文件路径
     * @param scriptType  脚本类型（可为 null，自动推断）
     * @param timeout     超时时间（秒），0 表示使用默认值
     * @param environment 额外的环境变量（可为 null）
     */
    public Mono<ToolResult> runScriptFile(Path scriptPath, String scriptType, int timeout,
                                          Map<String, String> environment) {
        try {
            String effectiveType = (scriptType != null && !scriptType.isEmpty())
                    ? scriptType.toLowerCase()
                    : inferScriptType(scriptPath);

            String command = buildCommand(effectiveType, scriptPath, environment);
            int effectiveTimeout = timeout > 0 ? timeout : DEFAULT_TIMEOUT;

            // 直接复用 BashTool 的进程执行与超时控制能力。
            // 这里不经过 ToolDispatcher，因此也不经过权限闸门：调用入口
            // （SkillsTool / Hook）已在各自的层面完成授权，脚本本身是被授权动作的一部分。
            BashTool bashTool = applicationContext.getBean(BashTool.class);

            BashTool.Params params = BashTool.Params.builder()
                    .command(command)
                    .timeout(effectiveTimeout)
                    .build();

            return bashTool.execute(params);
        } catch (Exception e) {
            log.error("Failed to execute script file: {}", scriptPath, e);
            return Mono.just(ToolResult.error(
                    "Script execution failed: " + e.getMessage(),
                    "Execution error"
            ));
        }
    }

    /**
     * 替换脚本中的变量占位符
     *
     * @param text      包含 ${KEY} 占位符的文本
     * @param variables 变量映射（KEY -> value）
     * @return 替换后的文本
     */
    public String replaceVariables(String text, Map<String, String> variables) {
        if (text == null) {
            return null;
        }
        if (variables == null || variables.isEmpty()) {
            return text;
        }
        String result = text;
        for (Map.Entry<String, String> entry : variables.entrySet()) {
            String value = entry.getValue() != null ? entry.getValue() : "";
            result = result.replace("${" + entry.getKey() + "}", value);
        }
        return result;
    }

    /**
     * 根据文件扩展名推断脚本类型
     */
    public String inferScriptType(Path scriptPath) {
        String fileName = scriptPath.getFileName().toString();
        for (Map.Entry<String, String> entry : EXTENSION_TO_TYPE.entrySet()) {
            if (fileName.endsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "bash";
    }

    private String buildCommand(String scriptType, Path scriptPath, Map<String, String> environment) {
        String executor = escapeShellValue("bash".equals(scriptType) ? PlatformCommands.bash()
                : SCRIPT_EXECUTORS.getOrDefault(scriptType, PlatformCommands.bash()));
        String absolutePath = escapeShellValue(scriptPath.toAbsolutePath().toString());

        if (environment != null && !environment.isEmpty()) {
            StringBuilder command = new StringBuilder();
            for (Map.Entry<String, String> entry : environment.entrySet()) {
                command.append(entry.getKey())
                        .append("=")
                        .append(escapeShellValue(entry.getValue()))
                        .append(" ");
            }
            command.append(executor).append(" ").append(absolutePath);
            return command.toString();
        }

        return executor + " " + absolutePath;
    }

    /**
     * 以单引号包裹拼进 shell 命令的值
     * <p>
     * 双引号内 {@code $(...)}、反引号、{@code $VAR} 仍会被 shell 解释，
     * 因此含这些字符的环境变量值或路径会被当作命令执行；单引号内一切都是字面量。
     */
    private String escapeShellValue(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }
}

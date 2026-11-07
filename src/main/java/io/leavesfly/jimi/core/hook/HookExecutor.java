package io.leavesfly.jimi.core.hook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.common.ScriptRunner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Hook 执行器
 * <p>
 * 职责:
 * - 执行 Hook 的脚本或命令
 * - 检查执行条件
 * - 处理异步执行
 * <p>
 * 对齐 Claude Code 标准:
 * - 通过 stdin 传递 JSON 格式的上下文数据给 hook 脚本
 * - 通过 exit code 控制决策（0=允许, 2=阻塞, 其他=非阻塞错误）
 * - 解析 stdout JSON 输出获取精细控制信息
 * - 支持 composite 组合执行
 */
@Slf4j
@Service
public class HookExecutor {

    @Autowired
    private ScriptRunner scriptRunner;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * Exit code 0: 成功，允许操作继续
     */
    private static final int EXIT_CODE_SUCCESS = 0;

    /**
     * Exit code 2: 阻塞错误，阻止操作（对齐 Claude Code）
     */
    private static final int EXIT_CODE_BLOCK = 2;

    /**
     * Hook 执行结果
     */
    @lombok.Value
    @lombok.Builder
    public static class HookResult {
        boolean success;
        boolean blocked;
        String reason;
        String stdout;
        String stderr;
        int exitCode;
        @lombok.Builder.Default
        Map<String, Object> jsonOutput = Map.of();

        public static HookResult success() {
            return HookResult.builder().success(true).exitCode(EXIT_CODE_SUCCESS).build();
        }

        public static HookResult blocked(String reason, String stderr) {
            return HookResult.builder()
                    .success(false).blocked(true)
                    .reason(reason).stderr(stderr)
                    .exitCode(EXIT_CODE_BLOCK).build();
        }

        public static HookResult error(String reason) {
            return HookResult.builder()
                    .success(false).reason(reason).exitCode(1).build();
        }
    }

    /**
     * 执行 Hook 并返回结果
     */
    public Mono<HookResult> executeWithResult(HookSpec hook, HookContext context) {
        log.debug("Executing hook: {} (type={})", hook.getName(), hook.getTrigger().getType());

        if (!checkConditions(hook.getConditions(), context)) {
            log.debug("Hook conditions not met: {}", hook.getName());
            return Mono.just(HookResult.success());
        }

        ExecutionSpec execution = hook.getExecution();

        Mono<HookResult> executionMono = switch (execution.getType()) {
            case "script" -> executeScriptWithResult(hook, context);
            case "agent" -> executeAgentWithResult(hook, context);
            case "composite" -> executeCompositeWithResult(hook, context);
            default -> {
                log.error("Unknown execution type: {}", execution.getType());
                yield Mono.just(HookResult.error("Unknown execution type: " + execution.getType()));
            }
        };

        if (execution.isAsync()) {
            executionMono.subscribeOn(Schedulers.boundedElastic())
                    .subscribe(
                            result -> log.info("Async hook completed: {} (success={})",
                                    hook.getName(), result.isSuccess()),
                            error -> log.error("Async hook failed: {}", hook.getName(), error)
                    );
            return Mono.just(HookResult.success());
        }

        return executionMono.subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 执行 Hook（兼容旧接口，不返回结果）
     */
    public Mono<Void> execute(HookSpec hook, HookContext context) {
        return executeWithResult(hook, context).then();
    }

    /**
     * 检查执行条件（所有条件必须满足）
     */
    private boolean checkConditions(List<HookCondition> conditions, HookContext context) {
        if (conditions == null || conditions.isEmpty()) {
            return true;
        }
        for (HookCondition condition : conditions) {
            if (!checkCondition(condition, context)) {
                log.debug("Condition not met: {}", condition.getDescription());
                return false;
            }
        }
        return true;
    }

    private boolean checkCondition(HookCondition condition, HookContext context) {
        return switch (condition.getType()) {
            case "env_var" -> checkEnvVar(condition);
            case "file_exists" -> checkFileExists(condition, context);
            case "script" -> checkScript(condition, context);
            case "tool_result_contains" -> checkToolResultContains(condition, context);
            default -> {
                log.warn("Unknown condition type: {}", condition.getType());
                yield false;
            }
        };
    }

    private boolean checkEnvVar(HookCondition condition) {
        String envValue = System.getenv(condition.getVar());
        if (envValue == null) {
            return false;
        }
        if (condition.getValue() != null) {
            return envValue.equals(condition.getValue());
        }
        return true;
    }

    private boolean checkFileExists(HookCondition condition, HookContext context) {
        Map<String, String> variables = buildVariableMap(context);
        String resolved = scriptRunner.replaceVariables(condition.getPath(), variables);
        Path path = Path.of(resolved);
        if (!path.isAbsolute() && context.getWorkDir() != null) {
            path = context.getWorkDir().resolve(path);
        }
        return Files.exists(path);
    }

    private boolean checkScript(HookCondition condition, HookContext context) {
        Process process = null;
        try {
            Map<String, String> variables = buildVariableMap(context);
            String script = scriptRunner.replaceVariables(condition.getScript(), variables);
            ProcessBuilder processBuilder = new ProcessBuilder(io.leavesfly.jimi.common.PlatformCommands.bash(), "-c", script);
            if (context.getWorkDir() != null) {
                processBuilder.directory(context.getWorkDir().toFile());
            }
            // 丢弃输出，避免管道写满导致进程阻塞、waitFor 必然超时误判为失败
            processBuilder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            processBuilder.redirectError(ProcessBuilder.Redirect.DISCARD);

            process = startProcess(processBuilder, context);
            boolean completed = process.waitFor(5, TimeUnit.SECONDS);

            if (!completed) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == EXIT_CODE_SUCCESS;
        } catch (Exception e) {
            log.error("Failed to check script condition", e);
            return false;
        } finally {
            releaseProcess(process, context);
        }
    }

    private boolean checkToolResultContains(HookCondition condition, HookContext context) {
        if (context.getToolResult() == null) {
            return false;
        }
        return context.getToolResult().matches(condition.getPattern());
    }

    /**
     * 执行脚本类型 Hook，对齐 Claude Code 标准：
     * - 通过 stdin 传递 JSON 上下文
     * - 通过 exit code 控制决策
     * - 解析 stdout JSON 输出
     */
    private Mono<HookResult> executeScriptWithResult(HookSpec hook, HookContext context) {
        return Mono.fromCallable(() -> {
            Process process = null;
            try {
                ExecutionSpec execution = hook.getExecution();
                String script = getScriptContent(execution);

                Map<String, String> variables = buildVariableMap(context);
                script = scriptRunner.replaceVariables(script, variables);

                Map<String, String> env = new HashMap<>();
                if (execution.getEnvironment() != null) {
                    execution.getEnvironment().forEach((key, value) ->
                            env.put(key, scriptRunner.replaceVariables(value, variables)));
                }
                if (context.getToolName() != null) {
                    env.put("HOOK_TOOL_NAME", context.getToolName());
                }
                if (context.getAgentName() != null) {
                    env.put("HOOK_AGENT_NAME", context.getAgentName());
                }

                ProcessBuilder processBuilder = new ProcessBuilder(io.leavesfly.jimi.common.PlatformCommands.bash(), "-c", script);
                if (context.getWorkDir() != null) {
                    processBuilder.directory(context.getWorkDir().toFile());
                }
                processBuilder.environment().putAll(env);

                process = startProcess(processBuilder, context);

                // 通过 stdin 传递 JSON 上下文（对齐 Claude Code）
                writeStdinJson(process, context);

                // 并行读取 stdout/stderr：串行读取会在输出超过管道缓冲时互相死锁，
                // 且在读取前无法执行超时等待
                CompletableFuture<String> stdoutFuture = readStreamAsync(process.getInputStream());
                CompletableFuture<String> stderrFuture = readStreamAsync(process.getErrorStream());

                int effectiveTimeout = execution.getTimeout() > 0 ? execution.getTimeout() : 60;
                boolean completed = process.waitFor(effectiveTimeout, TimeUnit.SECONDS);

                if (!completed) {
                    process.destroyForcibly();
                    log.error("Hook script timed out after {}s: {}", effectiveTimeout, hook.getName());
                    return HookResult.error("Script timed out after " + effectiveTimeout + "s");
                }

                String stdout = stdoutFuture.get(5, TimeUnit.SECONDS);
                String stderr = stderrFuture.get(5, TimeUnit.SECONDS);

                int exitCode = process.exitValue();
                Map<String, Object> jsonOutput = parseJsonOutput(stdout);

                if (exitCode == EXIT_CODE_SUCCESS) {
                    log.info("Hook executed successfully: {}", hook.getName());
                    return HookResult.builder()
                            .success(true).stdout(stdout).stderr(stderr)
                            .exitCode(exitCode).jsonOutput(jsonOutput).build();
                } else if (exitCode == EXIT_CODE_BLOCK) {
                    String blockReason = stderr != null && !stderr.isBlank() ? stderr.trim() : "Blocked by hook";
                    log.warn("Hook blocked action: {} - {}", hook.getName(), blockReason);
                    return HookResult.blocked(blockReason, stderr);
                } else {
                    log.warn("Hook non-blocking error (exit={}): {} - {}",
                            exitCode, hook.getName(), stderr);
                    return HookResult.builder()
                            .success(false).reason(stderr).stdout(stdout).stderr(stderr)
                            .exitCode(exitCode).jsonOutput(jsonOutput).build();
                }
            } catch (Exception e) {
                log.error("Failed to execute hook script: {}", hook.getName(), e);
                return HookResult.error("Script execution failed: " + e.getMessage());
            } finally {
                releaseProcess(process, context);
            }
        });
    }

    /**
     * 执行 Agent 类型 Hook
     */
    private Mono<HookResult> executeAgentWithResult(HookSpec hook, HookContext context) {
        return Mono.fromCallable(() -> {
            ExecutionSpec execution = hook.getExecution();
            Map<String, String> variables = buildVariableMap(context);
            String resolvedTask = scriptRunner.replaceVariables(execution.getTask(), variables);

            log.info("Agent hook '{}' - agent: {}, task: {}", hook.getName(),
                    execution.getAgent(), resolvedTask);

            // Agent 执行需要与 Jimi 的 Agent 系统集成
            // 当前记录任务信息，后续可通过 AgentExecutor 接入
            log.warn("Agent execution delegates to agent '{}' with task: {}",
                    execution.getAgent(), resolvedTask);

            return HookResult.success();
        });
    }

    /**
     * 执行 Composite 类型 Hook（按顺序执行多个步骤）
     */
    private Mono<HookResult> executeCompositeWithResult(HookSpec hook, HookContext context) {
        ExecutionSpec execution = hook.getExecution();
        List<ExecutionSpec.ExecutionStep> steps = execution.getSteps();

        if (steps == null || steps.isEmpty()) {
            return Mono.just(HookResult.error("No steps defined for composite hook"));
        }

        return Flux.fromIterable(steps)
                .concatMap(step -> executeStep(step, hook.getName(), context))
                // executeStep 已按各步骤自身的 continueOnFailure 决定是否继续，
                // 这里只需在出现失败结果时终止后续步骤
                .takeUntil(result -> !result.isSuccess())
                .last()
                .defaultIfEmpty(HookResult.success());
    }

    private Mono<HookResult> executeStep(ExecutionSpec.ExecutionStep step, String hookName,
                                         HookContext context) {
        return Mono.fromCallable(() -> {
            Process process = null;
            try {
                String stepDescription = step.getDescription() != null
                        ? step.getDescription() : "unnamed step";
                log.debug("Executing composite step '{}' for hook '{}'", stepDescription, hookName);

                Map<String, String> variables = buildVariableMap(context);
                String script = scriptRunner.replaceVariables(step.getScript(), variables);

                ProcessBuilder processBuilder = new ProcessBuilder(io.leavesfly.jimi.common.PlatformCommands.bash(), "-c", script);
                if (context.getWorkDir() != null) {
                    processBuilder.directory(context.getWorkDir().toFile());
                }
                processBuilder.redirectErrorStream(true);

                process = startProcess(processBuilder, context);
                // 异步读取输出：同步读取会在进程挂起时阻塞当前线程，使超时检查永远执行不到
                CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());

                int timeout = step.getTimeout() > 0 ? step.getTimeout() : 60;
                boolean completed = process.waitFor(timeout, TimeUnit.SECONDS);

                if (!completed) {
                    process.destroyForcibly();
                    String errorMessage = "Step '" + stepDescription + "' timed out";
                    log.error("{} in hook '{}'", errorMessage, hookName);
                    return HookResult.error(errorMessage);
                }

                String output = outputFuture.get(5, TimeUnit.SECONDS);

                int exitCode = process.exitValue();
                if (exitCode != EXIT_CODE_SUCCESS) {
                    String errorMessage = "Step '" + stepDescription + "' failed (exit=" + exitCode + ")";
                    log.warn("{} in hook '{}': {}", errorMessage, hookName, output);
                    if (!step.isContinueOnFailure()) {
                        return HookResult.error(errorMessage);
                    }
                }

                log.debug("Step '{}' completed successfully for hook '{}'", stepDescription, hookName);
                return HookResult.success();
            } catch (Exception e) {
                log.error("Failed to execute step in hook '{}'", hookName, e);
                return HookResult.error("Step execution failed: " + e.getMessage());
            } finally {
                releaseProcess(process, context);
            }
        });
    }

    /**
     * 通过 stdin 向 hook 进程传递 JSON 上下文（对齐 Claude Code）
     */
    private Process startProcess(ProcessBuilder builder, HookContext context) throws java.io.IOException {
        if (context.getResources() != null && context.getResources().isCancelled())
            throw new java.io.IOException("任务已取消");
        Process process = builder.start();
        if (context.getResources() != null) context.getResources().track(process);
        return process;
    }

    private void releaseProcess(Process process, HookContext context) {
        if (process == null) return;
        io.leavesfly.jimi.core.session.SessionResources.terminate(process);
        if (context.getResources() != null && !process.isAlive()) context.getResources().untrack(process);
    }

    private void writeStdinJson(Process process, HookContext context) {
        try {
            Map<String, Object> stdinData = context.toStdinJson();
            String jsonString = objectMapper.writeValueAsString(stdinData);

            try (OutputStream outputStream = process.getOutputStream()) {
                outputStream.write(jsonString.getBytes(StandardCharsets.UTF_8));
                outputStream.flush();
            }
        } catch (Exception e) {
            log.debug("Failed to write stdin JSON to hook process: {}", e.getMessage());
        }
    }

    /**
     * 解析 hook 脚本的 stdout JSON 输出
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return Map.of();
        }

        String trimmed = stdout.trim();
        if (!trimmed.startsWith("{")) {
            return Map.of();
        }

        try {
            return objectMapper.readValue(trimmed, Map.class);
        } catch (JsonProcessingException e) {
            log.debug("Hook stdout is not valid JSON: {}", e.getMessage());
            return Map.of();
        }
    }

    private String readStream(java.io.InputStream inputStream) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
            return reader.lines().collect(Collectors.joining("\n"));
        } catch (Exception e) {
            log.debug("Failed to read process stream: {}", e.getMessage());
            return "";
        }
    }

    /**
     * 在独立线程中异步读取进程流，避免串行读取造成的死锁与超时失效
     */
    private CompletableFuture<String> readStreamAsync(java.io.InputStream inputStream) {
        return CompletableFuture.supplyAsync(
                () -> readStream(inputStream), Schedulers.boundedElastic()::schedule);
    }

    private String getScriptContent(ExecutionSpec execution) throws Exception {
        if (execution.getScriptFile() != null && !execution.getScriptFile().trim().isEmpty()) {
            Path scriptPath = Path.of(execution.getScriptFile());
            if (!Files.exists(scriptPath)) {
                throw new IllegalStateException("Script file not found: " + scriptPath);
            }
            return Files.readString(scriptPath);
        }
        return execution.getScript();
    }

    /**
     * 从 HookContext 构建变量映射（用于脚本中的 ${VAR} 替换）
     */
    private Map<String, String> buildVariableMap(HookContext context) {
        Map<String, String> variables = new HashMap<>();
        if (context.getWorkDir() != null) {
            variables.put("JIMI_WORK_DIR", context.getWorkDir().toString());
        }
        variables.put("HOME", System.getProperty("user.home"));
        if (context.getToolName() != null) {
            variables.put("TOOL_NAME", context.getToolName());
        }
        if (context.getToolResult() != null) {
            variables.put("TOOL_RESULT", context.getToolResult());
        }
        if (context.getAffectedFiles() != null && !context.getAffectedFiles().isEmpty()) {
            variables.put("MODIFIED_FILES", String.join(" ", context.getAffectedFilePaths()));
            variables.put("MODIFIED_FILE", context.getAffectedFiles().get(0).toString());
        }
        if (context.getAgentName() != null) {
            variables.put("AGENT_NAME", context.getAgentName());
            variables.put("CURRENT_AGENT", context.getAgentName());
        }
        if (context.getPreviousAgentName() != null) {
            variables.put("PREVIOUS_AGENT", context.getPreviousAgentName());
        }
        if (context.getErrorMessage() != null) {
            variables.put("ERROR_MESSAGE", context.getErrorMessage());
        }
        if (context.getUserInput() != null) {
            variables.put("USER_INPUT", context.getUserInput());
        }
        if (context.getNotificationMessage() != null) {
            variables.put("NOTIFICATION_MESSAGE", context.getNotificationMessage());
        }
        if (context.getLastAssistantMessage() != null) {
            variables.put("LAST_ASSISTANT_MESSAGE", context.getLastAssistantMessage());
        }
        return variables;
    }
}

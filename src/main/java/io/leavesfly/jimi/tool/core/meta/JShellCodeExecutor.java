package io.leavesfly.jimi.tool.core.meta;

import jdk.jshell.JShell;
import jdk.jshell.Snippet;
import jdk.jshell.SnippetEvent;
import jdk.jshell.execution.LocalExecutionControlProvider;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JShell 代码执行引擎
 * <p>
 * 使用 JShell API 执行 Java 代码片段
 * 支持超时控制和工具调用桥接
 */
@Slf4j
public class JShellCodeExecutor {

    /**
     * 执行代码
     *
     * @param context 执行上下文
     * @return 执行结果的 Mono
     */
    public Mono<String> execute(CodeExecutionContext context) {
        return execute(context, null);
    }

    public Mono<String> execute(CodeExecutionContext context, io.leavesfly.jimi.core.session.SessionResources resources) {
        // 用 AtomicReference 持有 JShell 实例，超时时可以调用 jshell.stop() 终止死循环
        AtomicReference<JShell> jshellRef = new AtomicReference<>();

        Runnable stop = () -> {
            JShell shell = jshellRef.get();
            if (shell != null) {
                try {
                    shell.stop();
                } catch (Exception e) {
                    log.warn("JShell 中止失败", e);
                }
            }
        };
        return Mono.fromCallable(() -> {
                    try (AutoCloseable active = resources == null ? () -> {
                    } : resources.enterExecution(stop)) {
                        return executeSync(context, jshellRef, resources);
                    }
                })
                // 必须在独立线程上执行；若使用调用线程（如测试线程），
                // 无限循环会彻底阻塞该线程，timeout 信号永远无法触达
                .subscribeOn(Schedulers.boundedElastic())
                .doOnCancel(() -> Schedulers.boundedElastic().schedule(stop))
                .timeout(Duration.ofSeconds(context.getTimeout()))
                .onErrorResume(TimeoutException.class, e -> {
                    // 通知 JShell 停止当前执行（对 LocalExecutionControlProvider 有效）
                    JShell jshell = jshellRef.get();
                    if (jshell != null) {
                        try {
                            jshell.stop();
                        } catch (Exception stopEx) {
                            log.warn("JShellCodeExecutor: Failed to stop JShell after timeout", stopEx);
                        }
                    }
                    String error = String.format("Error: Code execution timed out after %d seconds", context.getTimeout());
                    log.error(error);
                    return Mono.just(error);
                })
                .onErrorResume(e -> {
                    String error = "Error: Code execution failed: " + e.getMessage();
                    log.error(error, e);
                    return Mono.just(error);
                });
    }

    /**
     * 同步执行代码
     *
     * @param jshellRef 用于向调用方暴露 JShell 实例（超时时可调用 stop()）
     */
    private String executeSync(CodeExecutionContext context, AtomicReference<JShell> jshellRef,
                               io.leavesfly.jimi.core.session.SessionResources resources) {
        if (context.isLogExecutionDetails()) {
            log.info("JShellCodeExecutor: Starting code execution, code length: {} chars",
                    context.getCode().length());
        }

        // 创建 JShell 实例
        JShell jshell = null;
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        ByteArrayOutputStream errorStream = new ByteArrayOutputStream();

        try {
            // 创建 JShell 配置
            // 使用本地执行引擎，共享主应用的类加载器
            jshell = JShell.builder()
                    .out(new PrintStream(outputStream))
                    .err(new PrintStream(errorStream))
                    .executionEngine(new LocalExecutionControlProvider(), Map.of())
                    .build();
            // 暴露给外部，以便超时时调用 jshell.stop()
            jshellRef.set(jshell);
            if (resources != null && resources.isCancelled()) return "Error: 任务已取消";

            // 创建 ToolBridge 实例（传入总超时，避免单次工具 block 超过整体限制）
            ToolBridge toolBridge = new ToolBridge(
                    context.getToolRegistry(),
                    context.getAllowedTools(),
                    context.isLogExecutionDetails(),
                    context.getTimeout()
            );

            // 注入 ToolBridge 到 JShell 环境
            injectToolBridge(jshell, toolBridge);

            // 执行代码
            if (resources != null && resources.isCancelled()) return "Error: 任务已取消";
            String result = executeCode(jshell, context.getCode(), context.isLogExecutionDetails());

            // 获取输出
            String output = outputStream.toString();
            String error = errorStream.toString();

            if (context.isLogExecutionDetails()) {
                log.info("JShellCodeExecutor: Code execution completed");
                if (!output.isEmpty()) {
                    log.debug("JShellCodeExecutor: Output: {}", output);
                }
                if (!error.isEmpty()) {
                    log.warn("JShellCodeExecutor: Error output: {}", error);
                }
            }

            // 如果有错误输出，返回错误
            if (!error.isEmpty()) {
                return "Error: " + error;
            }

            // 返回结果：优先返回表达式值，其次是 output，最后是空字符串
            if (result != null && !result.isEmpty()) {
                return result;
            } else if (!output.isEmpty()) {
                return output;
            } else {
                // 如果没有任何输出，返回空字符串而不是 null
                log.debug("JShellCodeExecutor: No result or output, returning empty string");
                return "";
            }

        } catch (Exception e) {
            log.error("JShellCodeExecutor: Unexpected error during code execution", e);
            throw new RuntimeException("Code execution failed: " + e.getMessage(), e);
        } finally {
            // 清理 ThreadLocal
            ToolBridgeHolder.clear();

            // 关闭 JShell 实例
            if (jshell != null) {
                jshell.close();
            }
        }
    }

    /**
     * 注入 ToolBridge 到 JShell 环境
     */
    private void injectToolBridge(JShell jshell, ToolBridge toolBridge) {
        // 方法1: 通过 VarSnippet 注入实例（推荐）
        // 注意：JShell 不支持直接注入对象，需要通过变量声明

        // 导入必要的类
        jshell.eval("import java.util.*;");
        jshell.eval("import java.util.stream.*;");

        // 由于 JShell 限制，我们需要在代码中提供辅助方法
        // 这里使用一个 hack：将 ToolBridge 存储在 JShell 的上下文中
        // 然后通过静态方法访问

        // 存储 ToolBridge 到线程本地变量
        // 由于使用 LocalExecutionControlProvider，JShell 共享主应用的类加载器
        // 因此 ThreadLocal 可以正常工作
        ToolBridgeHolder.set(toolBridge);

        // 注入辅助方法，直接调用 ToolBridgeHolder（不再需要反射）
        String helperCode = """
                // 工具调用辅助方法
                String callTool(String toolName, String arguments) {
                    try {
                        io.leavesfly.jimi.tool.core.meta.ToolBridge bridge = io.leavesfly.jimi.tool.core.meta.ToolBridgeHolder.get();
                        if (bridge == null) {
                            return "Error: ToolBridge not available";
                        }
                        return bridge.callTool(toolName, arguments);
                    } catch (Exception e) {
                        return "Error: " + e.getMessage();
                    }
                }
                """;

        List<SnippetEvent> events = jshell.eval(helperCode);
        for (SnippetEvent event : events) {
            if (event.status() != Snippet.Status.VALID) {
                log.warn("JShellCodeExecutor: Failed to inject helper method: {}", event.exception());
            }
        }
    }

    /**
     * 执行代码并返回结果
     * <p>
     * 将用户代码包装在一个方法中执行，这样 return 语句才能正常工作
     */
    private String executeCode(JShell jshell, String code, boolean logDetails) {
        // 将用户代码包装在一个方法中，这样 return 语句才能正常工作
        String wrappedCode = wrapCodeInMethod(code);

        if (logDetails) {
            log.debug("JShellCodeExecutor: Wrapped code:\n{}", wrappedCode);
        }

        // 先定义方法
        List<SnippetEvent> defineEvents = jshell.eval(wrappedCode);
        for (SnippetEvent event : defineEvents) {
            if (logDetails) {
                log.debug("JShellCodeExecutor: Define snippet status: {}, kind: {}",
                        event.status(), event.snippet().kind());
            }

            // 检查是否有异常
            if (event.exception() != null) {
                String error = "Exception: " + event.exception().getMessage();
                log.error("JShellCodeExecutor: {}", error);
                return error;
            }

            // 检查诊断信息（编译错误）
            jshell.diagnostics(event.snippet()).forEach(diag -> {
                if (diag.isError()) {
                    log.error("JShellCodeExecutor: Compilation error: {}", diag.getMessage(null));
                }
            });

            // 如果方法定义失败
            if (event.status() != Snippet.Status.VALID) {
                String error = "Failed to define execution method: " + event.status();
                log.error("JShellCodeExecutor: {}", error);
                return "Error: " + error;
            }
        }

        // 调用方法获取结果
        String callCode = "__executeUserCode__()";
        List<SnippetEvent> callEvents = jshell.eval(callCode);

        StringBuilder result = new StringBuilder();
        for (SnippetEvent event : callEvents) {
            if (logDetails) {
                log.debug("JShellCodeExecutor: Call snippet status: {}, kind: {}",
                        event.status(), event.snippet().kind());
            }

            // 检查是否有异常
            if (event.exception() != null) {
                String error = "Exception: " + event.exception().getMessage();
                log.error("JShellCodeExecutor: {}", error);
                return error;
            }

            // 获取返回值
            if (event.value() != null && !event.value().isEmpty()) {
                result.append(event.value());
                if (logDetails) {
                    log.debug("JShellCodeExecutor: Return value: {}", event.value());
                }
            }
        }

        // 处理返回值：去掉 JShell 字符串的引号
        String finalResult = result.toString();
        if (finalResult.startsWith("\"") && finalResult.endsWith("\"")) {
            finalResult = finalResult.substring(1, finalResult.length() - 1);
            // 处理转义字符
            finalResult = finalResult.replace("\\\"", "\"").replace("\\n", "\n").replace("\\t", "\t");
        }

        return finalResult;
    }

    /**
     * 将用户代码包装在一个方法中。
     *
     * <p>处理三种情况：
     * <ol>
     *   <li>用户代码已含 {@code return} → 直接包装</li>
     *   <li>代码全部是语句（以 {@code ;} 或 {@code }} 结尾）→ 追加 {@code return ""}</li>
     *   <li>代码是语句 + 尾表达式 → 将最后一个表达式作为返回值</li>
     * </ol>
     */
    private String wrapCodeInMethod(String code) {
        boolean hasReturn = code.contains("return ");

        StringBuilder wrapped = new StringBuilder();
        wrapped.append("String __executeUserCode__() {\n");

        if (hasReturn) {
            wrapped.append(code);
        } else {
            String trimmedCode = code.trim();
            if (trimmedCode.endsWith(";") || trimmedCode.endsWith("}")) {
                // 全部是语句（含以 } 结尾的 for/while/if 块）
                // 用 try-catch 包裹避免 while(true) 导致的“无法访问的语句”编译错误
                wrapped.append("try {\n");
                wrapped.append(code);
                wrapped.append("\n} catch (Throwable __e) { /* ignore */ }\n");
                wrapped.append("return \"\";\n");
            } else {
                // 尾部是表达式：按最后一个换行拆分语句部分和表达式部分
                int lastNewline = trimmedCode.lastIndexOf('\n');
                if (lastNewline > 0) {
                    String statements = trimmedCode.substring(0, lastNewline + 1);
                    String expression = trimmedCode.substring(lastNewline + 1).trim();
                    wrapped.append(statements);
                    wrapped.append("\nreturn String.valueOf(").append(expression).append(");\n");
                } else {
                    // 单行表达式
                    wrapped.append("return String.valueOf(").append(code).append(");\n");
                }
            }
        }

        wrapped.append("}");
        return wrapped.toString();
    }

    /**
     * 验证代码安全性（基础检查）
     *
     * @param code 要检查的代码
     * @return 如果代码安全返回 true
     */
    public static boolean validateCodeSafety(String code) {
        // 基础安全检查
        // 注意：不检查 Class.forName 和 java.lang.reflect.Method，因为 callTool 辅助方法需要使用它们
        String[] dangerousPatterns = {
                "System.exit",
                "JimiRuntime.getRuntime",
                "ProcessBuilder",
                "JimiRuntime.exec",
                "Thread.stop",
                "System.setSecurityManager"
        };

        for (String pattern : dangerousPatterns) {
            if (code.contains(pattern)) {
                log.warn("JShellCodeExecutor: Dangerous pattern detected: {}", pattern);
                return false;
            }
        }

        return true;
    }
}

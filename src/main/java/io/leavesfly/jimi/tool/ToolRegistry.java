package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.core.permission.ToolInvocation;
import io.leavesfly.jimi.core.permission.ToolRisk;
import io.leavesfly.jimi.exception.ToolExecutionException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册表
 * 管理所有可用工具的注册、查找和调用
 * <p>
 * 注意：ToolRegistry 不是 Spring Bean，每个 JimiEngine 实例都有自己的 ToolRegistry
 * 因为不同的 Engine 可能有不同的工具配置和运行时参数
 * <p>
 * JSON Schema 的生成规则已拆到 {@link ToolSchemaGenerator}：注册表只管
 * “有哪些工具、怎么执行”，不再兼管反射翻译细节。
 */
@Slf4j
public class ToolRegistry {

    private final Map<String, Tool<?>> tools;
    private final ObjectMapper objectMapper;
    private final ToolSchemaGenerator schemaGenerator;
    private java.util.function.BiFunction<String, String, Mono<ToolResult>> checkedExecutor;

    public void setCheckedExecutor(java.util.function.BiFunction<String, String, Mono<ToolResult>> executor) {
        this.checkedExecutor = executor;
    }

    public ToolRegistry(ObjectMapper objectMapper) {
        // MCP 工具等会在引擎启动后补注册，而工具查找发生在多个反应式线程上
        this.tools = new ConcurrentHashMap<>();
        this.objectMapper = objectMapper;
        this.schemaGenerator = new ToolSchemaGenerator(objectMapper);
    }

    /**
     * 注册工具
     */
    public void register(Tool<?> tool) {
        tools.put(tool.getName(), tool);
        log.debug("Registered tool: {}", tool.getName());
    }

    /**
     * 批量注册工具
     */
    public void registerAll(Collection<Tool<?>> toolList) {
        toolList.forEach(this::register);
    }

    /**
     * 获取工具
     */
    public Optional<Tool<?>> getTool(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /**
     * 获取所有工具名称
     */
    public Set<String> getToolNames() {
        return Collections.unmodifiableSet(tools.keySet());
    }

    /**
     * 获取所有工具
     */
    public Collection<Tool<?>> getAllTools() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /**
     * 检查工具是否存在
     */
    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }

    /**
     * 解析一次工具调用的安全画像（风险等级 + 权限目标 + 变更预览）
     * <p>
     * 由 {@code ToolDispatcher} 在真正执行前调用，产物交给
     * {@link io.leavesfly.jimi.core.permission.PermissionGate} 做决策。
     * <p>
     * 未知工具与参数解析失败均返回 {@link ToolInvocation#unknown(String)}，
     * 它的风险等级是 EXTERNAL（需审批）而不是只读：看不懂的调用宁可多问一句，
     * 也不能默认放行。
     *
     * @param toolName  工具名
     * @param arguments 原始 JSON 参数
     */
    public ToolInvocation describeInvocation(String toolName, String arguments) {
        Tool<?> tool = tools.get(toolName);
        if (tool == null) {
            return ToolInvocation.unknown(toolName);
        }

        ToolRisk risk = tool.getRisk();
        List<String> targets = extractTargets(tool, arguments);
        return new ToolInvocation(toolName, risk, targets, () -> buildPreview(tool, arguments));
    }

    /**
     * 从原始 JSON 参数中取出工具声明的权限目标
     * <p>
     * 用 JsonNode 而不是反序列化成参数对象：参数结构异常时仍能拿到目标，
     * 不致于因一个无关字段的反序列化失败就丢掉整个权限目标。
     */
    private List<String> extractTargets(Tool<?> tool, String arguments) {
        List<String> fields = tool.getPermissionTargetFields();
        if (fields == null || fields.isEmpty() || arguments == null || arguments.isBlank()) {
            return List.of();
        }

        try {
            JsonNode root = objectMapper.readTree(arguments);
            List<String> targets = new ArrayList<>();
            for (String field : fields) {
                JsonNode node = root.get(field);
                if (node != null && !node.isNull()) {
                    String value = node.isTextual() ? node.asText() : node.toString();
                    if (!value.isBlank()) {
                        targets.add(value);
                    }
                }
            }
            return targets;
        } catch (Exception e) {
            log.debug("Failed to extract permission targets for tool {}", tool.getName(), e);
            return List.of();
        }
    }

    /**
     * 构建变更预览（惰计算，仅在需要审批时被调用）
     */
    @SuppressWarnings("unchecked")
    private <P> String buildPreview(Tool<?> tool, String arguments) {
        try {
            Object params = objectMapper.readValue(arguments, tool.getParamsType());
            Tool<P> typedTool = (Tool<P>) tool;
            return typedTool.previewChange((P) params);
        } catch (Exception e) {
            log.debug("Failed to build change preview for tool {}", tool.getName(), e);
            return null;
        }
    }

    /**
     * 执行工具调用
     *
     * @param toolName  工具名称
     * @param arguments 参数（JSON格式字符串）
     * @return 工具执行结果
     */
    public Mono<ToolResult> execute(String toolName, String arguments) {
        return Mono.defer(() -> checkedExecutor == null
                ? executeRaw(toolName, arguments) : checkedExecutor.apply(toolName, arguments));
    }

    /**
     * 仅由已完成权限判定的调度器调用。
     */
    public Mono<ToolResult> executeRaw(String toolName, String arguments) {
        return Mono.defer(() -> {
            Optional<Tool<?>> toolOpt = getTool(toolName);
            if (toolOpt.isEmpty()) {
                return Mono.just(ToolResult.error(
                        String.format("Tool not found: %s", toolName),
                        "Tool not found"
                ));
            }

            Tool<?> tool = toolOpt.get();

            String effectiveArguments = arguments;
            try {

                // 参数体可能是整个文件内容（如 WriteFile），不宜在 INFO 级别全文落盘
                log.debug("Executing tool {} with arguments: {}", toolName, effectiveArguments);

                Object params = objectMapper.readValue(effectiveArguments, tool.getParamsType());


                // 执行工具（使用原始类型）
                return executeToolUnchecked(tool, params);

            } catch (JsonProcessingException e) {
                // JSON解析错误 - 提供更详细的错误信息
                log.error("JSON parsing failed for tool {}: {}. Arguments: '{}'",
                        toolName, e.getMessage(), effectiveArguments);
                return Mono.just(ToolResult.error(
                        String.format("Invalid JSON arguments. Error: %s\nArguments received: %s",
                                e.getMessage(), arguments),
                        "JSON parsing failed"
                ));
            } catch (Exception e) {
                log.error("Failed to execute tool: {}. Arguments: {}", toolName, arguments, e);
                return Mono.just(ToolResult.error(
                        String.format("Failed to execute tool. Error: %s\nArguments: %s",
                                e.getMessage(), arguments),
                        "Execution failed"
                ));
            }
        });
    }


    /**
     * 执行工具（原始类型调用）
     * 包含运行时类型检查以防止 ClassCastException
     */
    @SuppressWarnings("unchecked")
    private <P> Mono<ToolResult> executeToolUnchecked(Tool<?> tool, Object params) {
        try {
            Tool<P> typedTool = (Tool<P>) tool;
            P typedParams = (P) params;
            return typedTool.execute(typedParams);
        } catch (ClassCastException e) {
            log.error("Parameter type mismatch for tool: {}, expected: {}, actual: {}",
                    tool.getName(), tool.getParamsType().getName(),
                    params != null ? params.getClass().getName() : "null", e);
            return Mono.error(new ToolExecutionException(
                    tool.getName(), "Parameter type mismatch", e));
        }
    }

    /**
     * 生成工具的 JSON Schema 定义列表
     * 用于传递给 LLM
     *
     * @param includeTools 要包含的工具名称列表（null表示全部）
     */
    public List<JsonNode> getToolSchemas(List<String> includeTools) {
        List<JsonNode> schemas = new ArrayList<>();

        Collection<Tool<?>> toolsToInclude;
        if (includeTools == null) {
            toolsToInclude = tools.values();
        } else {
            toolsToInclude = new ArrayList<>();
            for (String toolName : includeTools) {
                Tool<?> tool = tools.get(toolName);
                if (tool != null) {
                    toolsToInclude.add(tool);
                } else {
                    log.warn("Tool not found in registry: {}", toolName);
                }
            }
        }

        for (Tool<?> tool : toolsToInclude) {
            schemas.add(schemaGenerator.generateToolSchema(tool));
        }

        return schemas;
    }
}

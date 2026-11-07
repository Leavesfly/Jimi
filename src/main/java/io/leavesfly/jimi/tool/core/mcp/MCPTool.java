package io.leavesfly.jimi.tool.core.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.mcp.JsonRpcClient;
import io.leavesfly.jimi.mcp.MCPResultConverter;
import io.leavesfly.jimi.mcp.MCPSchema;
import io.leavesfly.jimi.tool.AbstractTool;
import io.leavesfly.jimi.tool.ToolResult;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * MCP 工具包装器 - 轻量级本地实现
 * 不依赖io.modelcontextprotocol.sdk，直接使用本地客户端
 * <p>
 * 将外部MCP服务提供的工具包装成Jimi的AbstractTool，使其能被统一调用。
 * 通过覆写 getCustomParametersSchema() 将 MCP 服务端返回的 inputSchema
 * 直接透传给大模型，确保每个工具的所有参数都能被正确暴露。
 */
@Slf4j
public class MCPTool extends AbstractTool<Map<String, Object>> {
    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();

    /**
     * MCP客户端，用于与外部服务通信
     */
    private final JsonRpcClient mcpClient;
    /**
     * 工具名称
     */
    private final String mcpToolName;
    /**
     * 执行超时时间（秒）
     */
    private final int timeoutSeconds;
    /**
     * MCP 服务端返回的参数 JSON Schema，直接透传给大模型
     */
    private final JsonNode inputSchemaNode;

    /**
     * 构造MCP工具（默认超时20秒）
     *
     * @param mcpTool   MCP工具定义
     * @param mcpClient MCP客户端
     */
    public MCPTool(MCPSchema.Tool mcpTool, JsonRpcClient mcpClient) {
        this(mcpTool, mcpClient, 20);
    }

    /**
     * 构造MCP工具（自定义超时）
     *
     * @param mcpTool        MCP工具定义
     * @param mcpClient      MCP客户端
     * @param timeoutSeconds 超时时间（秒）
     */
    public MCPTool(MCPSchema.Tool mcpTool, JsonRpcClient mcpClient, int timeoutSeconds) {
        super(
                mcpTool.getName(),
                mcpTool.getDescription() != null ? mcpTool.getDescription() : "",
                createParamsClass()
        );
        this.mcpClient = mcpClient;
        this.mcpToolName = mcpTool.getName();
        this.timeoutSeconds = timeoutSeconds;
        this.inputSchemaNode = convertInputSchema(mcpTool.getInputSchema());
    }

    /**
     * 将 MCP 工具的 inputSchema（Map 格式）转换为 JsonNode
     * 以便 ToolRegistry 生成工具 schema 时直接使用
     *
     * @param inputSchema MCP 服务端返回的 inputSchema（JSON Schema 格式的 Map）
     * @return 对应的 JsonNode，转换失败时返回 null
     */
    private static JsonNode convertInputSchema(Map<String, Object> inputSchema) {
        if (inputSchema == null || inputSchema.isEmpty()) {
            return null;
        }
        try {
            return SCHEMA_MAPPER.valueToTree(inputSchema);
        } catch (Exception e) {
            log.warn("Failed to convert MCP inputSchema to JsonNode: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 返回 MCP 服务端提供的参数 JSON Schema
     * ToolRegistry 在生成工具定义时会优先使用此 schema，
     * 确保 MCP 工具的每个参数都能被大模型感知和调用
     */
    @Override
    public JsonNode getCustomParametersSchema() {
        return inputSchemaNode;
    }

    @Override
    public io.leavesfly.jimi.core.permission.ToolRisk getRisk() {
        // MCP 工具指向外部服务，副作用完全不可知（可能写库、发消息、改远端状态），
        // 因此默认需要审批；可用 permission.allow 按具体工具名单独放行。
        return io.leavesfly.jimi.core.permission.ToolRisk.EXTERNAL;
    }

    /**
     * 执行MCP工具
     * 调用外部MCP服务的工具，并转换结果
     *
     * @param params 工具参数
     * @return 异步的ToolResult
     */
    @Override
    public Mono<ToolResult> execute(Map<String, Object> params) {
        return Mono.fromCallable(() -> {
                    try {
                        // 调用MCP服务的工具
                        MCPSchema.CallToolResult result = mcpClient.callTool(
                                mcpToolName,
                                params != null ? params : new HashMap<>()
                        );
                        // 转换为Jimi的ToolResult格式
                        return MCPResultConverter.convert(result);
                    } catch (Exception e) {
                        log.error("Failed to execute MCP tool {}: {}", mcpToolName, e.getMessage());
                        return ToolResult.error(
                                "Failed to execute MCP tool: " + e.getMessage(),
                                "MCP tool execution failed"
                        );
                    }
                })
                // MCP 调用为阻塞式 I/O（stdio 等待 / http block），调度到弹性线程池避免阻塞引擎线程
                .subscribeOn(Schedulers.boundedElastic())
                // 超时控制真正生效：超过 timeoutSeconds 未完成则返回错误结果
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .onErrorResume(TimeoutException.class, e -> {
                    log.error("MCP tool {} timed out after {}s", mcpToolName, timeoutSeconds);
                    return Mono.just(ToolResult.error(
                            "MCP tool timed out after " + timeoutSeconds + "s",
                            "MCP tool execution timeout"
                    ));
                });
    }

    /**
     * 创建参数类型
     * 返回Map<String, Object>类型，用于接收任意JSON对象参数
     */
    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> createParamsClass() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }
}

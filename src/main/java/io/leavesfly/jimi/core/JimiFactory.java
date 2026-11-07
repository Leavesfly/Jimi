package io.leavesfly.jimi.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.command.custom.CustomCommandRegistry;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.agent.AgentRegistry;
import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.compaction.Compaction;
import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.engine.context.ContextManager;
import io.leavesfly.jimi.core.hook.HookContext;
import io.leavesfly.jimi.core.hook.HookRegistry;
import io.leavesfly.jimi.core.hook.HookType;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionManager;
import io.leavesfly.jimi.harness.RefineEngine;
import io.leavesfly.jimi.llm.LLM;
import io.leavesfly.jimi.llm.LLMFactory;
import io.leavesfly.jimi.memory.MemoryManager;
import io.leavesfly.jimi.plugin.PluginRegistry;
import io.leavesfly.jimi.skill.SkillRegistry;
import io.leavesfly.jimi.tool.ToolRegistry;
import io.leavesfly.jimi.tool.ToolRegistryFactory;
import io.leavesfly.jimi.wire.Wire;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Jimi 应用工厂（Spring Service）
 * 负责组装所有核心组件，创建完整的 Jimi 实例
 */
@Slf4j
@Service
public class JimiFactory {

    // ==================== 核心依赖 ====================
    @Autowired
    private JimiConfig config;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AgentRegistry agentRegistry;
    @Autowired
    private ToolRegistryFactory toolRegistryFactory;
    @Autowired
    private LLMFactory llmFactory;
    @Autowired
    private SessionManager sessionManager;
    @Autowired
    private Compaction compaction;  // 注入 Compaction Bean

    // ==================== AgentExecutor 依赖组件 ====================
    @Autowired
    private ContextManager contextManager;
    @Autowired(required = false)
    private HookRegistry hookRegistry;
    @Autowired(required = false)
    private CustomCommandRegistry customCommandRegistry;

    // ==================== 组件提供者（封装可选依赖） ====================
    @Autowired(required = true)
    private SkillRegistry skillRegistry;  // 用于生成技能摘要（渐进式披露）

    @Autowired
    private MemoryManager memoryManager;  // 记忆系统管理器

    @Autowired(required = false)
    private PluginRegistry pluginRegistry;  // 插件注册中心（项目级插件加载）

    @Autowired(required = false)
    private RefineEngine refineEngine;  // 自我改进元循环（默认关闭）


    // ==================== Builder 模式 API ====================

    /**
     * 创建 Engine 构建器
     * <p>
     * 使用示例：
     * <pre>
     * jimiFactory.createEngine()
     *     .session(session)
     *     .agentSpec(agentSpecPath)     // 可选
     *     .model("gpt-4")               // 可选
     *     .yolo(true)                   // 可选，默认 false
     *     .mcpConfigs(mcpConfigFiles)   // 可选
     *     .build();
     * </pre>
     */
    public EngineBuilder createEngine() {
        return new EngineBuilder(this);
    }

    /**
     * Engine 构建器
     */
    public static class EngineBuilder {
        private final JimiFactory factory;

        // 必需参数
        private Session session;

        // 可选参数（有默认值）
        private Path agentSpecPath;
        private String modelName;
        private boolean yolo = false;
        private List<Path> mcpConfigFiles;

        private EngineBuilder(JimiFactory factory) {
            this.factory = factory;
        }

        /**
         * 设置会话（必需）
         */
        public EngineBuilder session(Session session) {
            this.session = session;
            return this;
        }

        /**
         * 设置 Agent 规范文件路径（可选，默认使用默认 Agent）
         */
        public EngineBuilder agentSpec(Path agentSpecPath) {
            this.agentSpecPath = agentSpecPath;
            return this;
        }

        /**
         * 设置模型名称（可选，优先级：此参数 > Agent配置 > 全局默认）
         */
        public EngineBuilder model(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * 设置 YOLO 模式（可选，默认 false）
         * <p>YOLO 模式会自动批准所有操作</p>
         */
        public EngineBuilder yolo(boolean yolo) {
            this.yolo = yolo;
            return this;
        }

        /**
         * 设置 MCP 配置文件列表（可选）
         */
        public EngineBuilder mcpConfigs(List<Path> mcpConfigFiles) {
            this.mcpConfigFiles = mcpConfigFiles;
            return this;
        }

        /**
         * 构建 JimiEngine 实例
         */
        public Mono<JimiEngine> build() {
            if (session == null) {
                return Mono.error(new IllegalArgumentException("session is required"));
            }
            return factory.doCreateEngine(session, agentSpecPath, modelName, yolo, mcpConfigFiles);
        }
    }

    // ==================== 内部实现 ====================

    /**
     * 内部方法：创建 JimiEngine 实例
     */
    private Mono<JimiEngine> doCreateEngine(
            Session session,
            Path agentSpecPath,
            String modelName,
            boolean yolo,
            List<Path> mcpConfigFiles) {

        return Mono.defer(() -> {
            try {
                log.debug("Creating Jimi Engine for session: {}", session.getId());

                Wire wire = new io.leavesfly.jimi.wire.SessionWire(session.getId());
                io.leavesfly.jimi.app.WorkspaceRuntime workspace = io.leavesfly.jimi.app.WorkspaceRuntime.create(
                        session.getWorkDir(), skillRegistry, hookRegistry, customCommandRegistry, pluginRegistry, agentRegistry);
                HookRegistry sessionHooks = workspace.hooks();

                // 1. 加载 Agent 规范（优先加载以获取可能的 model 配置）
                AgentSpec agentSpec = workspace.agents().loadAgentSpec(agentSpecPath).block();

                // 2. 决定最终使用的模型（优先级：命令行参数 > Agent配置 > 全局默认配置）
                String effectiveModelName = modelName;
                if (effectiveModelName == null && agentSpec.getModel() != null) {
                    effectiveModelName = agentSpec.getModel();
                    log.info("使用Agent配置的模型: {}", effectiveModelName);
                }

                // 3. 获取或创建 LLM（使用工厂，带缓存）
                LLM llm = llmFactory.getOrCreateLLM(effectiveModelName);

                // 4. 创建 JimiRuntime（自动构建 builtinArgs）
                Approval approval = new Approval(yolo);

                // 生成技能摘要（渐进式披露）
                String skillsSummary = workspace.skills().generateSkillsSummary();

                // 生成长期记忆摘要（Layer 1: MEMORY.md 始终注入 System Prompt）
                String memorySummary = memoryManager.getMemorySummary(
                        session.getWorkDir().toAbsolutePath().toString());

                JimiRuntime jimiRuntime = JimiRuntime.builder()
                        .config(objectMapper.convertValue(config, JimiConfig.class))
                        .llm(llm)
                        .session(session)
                        .approval(approval)
                        .sessionManager(sessionManager)  // 用于构建 builtinArgs
                        .skillsSummary(skillsSummary)    // 技能摘要（渐进式披露）
                        .memorySummary(memorySummary)    // 长期记忆摘要
                        .build();

                jimiRuntime.setWire(wire);
                jimiRuntime.setWorkspace(workspace);
                sessionHooks.bindResources(jimiRuntime.getResources());

                // 5. 使用 AgentRegistry 单例加载 Agent（包含系统提示词处理）
                Agent agent = agentSpecPath != null
                        ? workspace.agents().loadAgent(agentSpecPath, jimiRuntime).block()
                        : workspace.agents().loadDefaultAgent(jimiRuntime).block();
                if (agent == null) {
                    String msg = agentSpecPath != null
                            ? "Failed to load agent from: " + agentSpecPath
                            : "Failed to load default agent";
                    throw new RuntimeException(msg);
                }

                // 6. 创建 Context 并恢复历史
                // 注意：可以通过 new Context(file, mapper, true) 启用异步批量Repository以提升性能
                Context context = new Context(session.getHistoryFile(), objectMapper);

                // 插件发现结果来自当前工作区的独立注册表。
                List<Path> effectiveMcpConfigs = mergePluginMcpConfigs(mcpConfigFiles, workspace.plugins());

                // 8. 创建 ToolRegistry（委托给 ToolRegistryFactory）
                ToolRegistry toolRegistry = toolRegistryFactory.create(
                        jimiRuntime.getBuiltinArgs(), approval, agentSpec, jimiRuntime, effectiveMcpConfigs);

                // 8. 创建 JimiEngine（注入 HookRegistry）
                AgentExecutor executor = AgentExecutor.builder()
                        .agent(agent)
                        .runtime(jimiRuntime)
                        .context(context)
                        .wire(wire)
                        .toolRegistry(toolRegistry)
                        .compaction(compaction)
                        .contextManager(contextManager.forRuntime(jimiRuntime))
                        .memoryManager(memoryManager)
                        .hookRegistry(sessionHooks)
                        .refineEngine(refineEngine)
                        .build();
                JimiEngine soul = JimiEngine.create(executor);

                // 10. 恢复上下文历史 + 触发 SESSION_START hook
                return context.restore()
                        .then(Mono.defer(() -> {
                            if (sessionHooks != null) {
                                HookContext hookContext = HookContext.builder()
                                        .hookType(HookType.SESSION_START)
                                        .workDir(jimiRuntime.getWorkDir())
                                        .sessionId(session.getId())
                                        .build();
                                return sessionHooks.trigger(HookType.SESSION_START, hookContext)
                                        .onErrorResume(e -> {
                                            log.warn("SESSION_START hook failed: {}", e.getMessage());
                                            return Mono.empty();
                                        });
                            }
                            return Mono.empty();
                        }))
                        .then(Mono.just(soul))
                        .doOnError(error -> {
                            soul.close();
                            jimiRuntime.getResources().close();
                            wire.complete();
                        })
                        .doOnSuccess(s -> log.info("Jimi Engine created successfully"));

            } catch (Exception e) {
                log.error("Failed to create Jimi Engine", e);
                return Mono.error(e);
            }
        });
    }

    // ==================== 插件 MCP 配置合并 ====================

    /**
     * 合并调用方传入的 MCP 配置文件与插件发现的 MCP 配置文件。
     *
     * <p>插件贡献的 MCP 配置文件由 {@link PluginRegistry#getAllDiscoveredMcpConfigFiles()}
     * 提供（涵盖 CLASSPATH / USER / PROJECT 三层插件）。合并后一次性传给
     * {@code MCPToolProvider}，使插件声明的 MCP Server 在会话创建时自动生效。
     *
     * @param callerConfigs 调用方（如 CLI {@code --mcp-config-file}）传入的配置文件
     * @return 合并后的列表；无任何配置时返回 {@code null}
     */
    private List<Path> mergePluginMcpConfigs(List<Path> callerConfigs, PluginRegistry pluginRegistry) {
        List<Path> merged = new ArrayList<>();
        if (callerConfigs != null) {
            merged.addAll(callerConfigs);
        }
        if (pluginRegistry != null) {
            Map<String, List<Path>> pluginConfigs = pluginRegistry.getAllDiscoveredMcpConfigFiles();
            if (!pluginConfigs.isEmpty()) {
                int count = 0;
                for (List<Path> files : pluginConfigs.values()) {
                    merged.addAll(files);
                    count += files.size();
                }
                log.info("Merged {} MCP config file(s) from {} plugin(s)",
                        count, pluginConfigs.size());
            }
        }
        return merged.isEmpty() ? null : merged;
    }

}
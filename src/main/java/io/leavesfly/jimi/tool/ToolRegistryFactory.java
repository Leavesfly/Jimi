package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.config.info.SandboxConfig;
import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.BuiltinSystemPromptArgs;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.harness.HarnessJournal;
import io.leavesfly.jimi.memory.MemoryManager;
import io.leavesfly.jimi.tool.core.*;
import io.leavesfly.jimi.tool.core.file.*;
import io.leavesfly.jimi.tool.core.web.FetchURL;
import io.leavesfly.jimi.tool.core.web.WebSearch;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/**
 * ToolRegistry 工厂类
 * 负责创建配置好的 ToolRegistry 实例
 * 使用 Spring 容器获取 Tool 原型 Bean
 */
@Slf4j
@Service
public class ToolRegistryFactory {

    private final ApplicationContext applicationContext;
    private final ObjectMapper objectMapper;
    private final List<ToolProvider> toolProviders;
    private final MemoryManager memoryManager;
    private final HarnessJournal harnessJournal;

    @Autowired
    public ToolRegistryFactory(
            ApplicationContext applicationContext,
            ObjectMapper objectMapper,
            List<ToolProvider> toolProviders,
            MemoryManager memoryManager,
            HarnessJournal harnessJournal) {
        this.applicationContext = applicationContext;
        this.objectMapper = objectMapper;
        this.toolProviders = toolProviders;
        this.memoryManager = memoryManager;
        this.harnessJournal = harnessJournal;
    }

    /**
     * 创建完整的工具注册表（包含所有 ToolProvider）
     * <p>
     * 这是推荐的工厂方法，将所有工具创建逻辑内聚在此
     *
     * @param builtinArgs    内置系统提示词参数
     * @param approval       审批对象
     * @param agentSpec      Agent 规范
     * @param jimiRuntime    运行时对象
     * @param mcpConfigFiles MCP 配置文件列表（可选）
     * @return 配置好的 ToolRegistry 实例
     */
    public ToolRegistry create(
            BuiltinSystemPromptArgs builtinArgs,
            Approval approval,
            AgentSpec agentSpec,
            JimiRuntime jimiRuntime,
            List<Path> mcpConfigFiles) {

        // 1. 创建基础工具注册表
        ToolRegistry registry = createStandardRegistry(builtinArgs, approval, jimiRuntime.getSession());

        for (Tool<?> tool : registry.getAllTools()) {
            if (tool instanceof SetTodoList todo) todo.setWire(jimiRuntime.getWire());
            if (tool instanceof BashTool bash) bash.setRuntime(jimiRuntime);
            if (tool instanceof SkillsTool skills && jimiRuntime.getWorkspace() != null)
                skills.setSkillRegistry(jimiRuntime.getWorkspace().skills());
        }

        // 2. 应用 ToolProvider SPI 机制加载额外工具
        applyToolProviders(registry, agentSpec, jimiRuntime, mcpConfigFiles);

        log.info("Created complete tool registry with {} tools", registry.getToolNames().size());
        return registry;
    }

    /**
     * 应用所有 ToolProvider
     */
    private void applyToolProviders(
            ToolRegistry registry,
            AgentSpec agentSpec,
            JimiRuntime jimiRuntime,
            List<Path> mcpConfigFiles) {

        log.debug("Applying {} tool providers", toolProviders.size());

        ToolCreationContext creation = new ToolCreationContext(agentSpec, jimiRuntime, registry, mcpConfigFiles);

        // 按顺序应用所有工具提供者
        toolProviders.stream()
                .sorted(Comparator.comparingInt(ToolProvider::getOrder))
                .filter(provider -> provider.supports(agentSpec, jimiRuntime))
                .forEach(provider -> {
                    log.info("Applying tool provider: {} (order={})",
                            provider.getName(), provider.getOrder());
                    List<Tool<?>> tools = provider.createTools(creation);
                    tools.forEach(registry::register);
                    log.debug("  Registered {} tools from {}", tools.size(), provider.getName());
                });
    }

    /**
     * 创建标准工具注册表
     * 包含所有内置工具
     *
     * @param builtinArgs 内置系统提示词参数
     * @param approval    审批对象
     * @return 配置好的 ToolRegistry 实例
     */
    public ToolRegistry createStandardRegistry(BuiltinSystemPromptArgs builtinArgs, Approval approval) {
        return createStandardRegistry(builtinArgs, approval, null);
    }

    /**
     * 内置工具类型列表（新增内置工具只需在此添加）
     */
    private static final List<Class<? extends Tool<?>>> BUILTIN_TOOL_TYPES = List.of(
            ReadFile.class,
            WriteFile.class,
            StrReplaceFile.class,
            Glob.class,
            Grep.class,
            BashTool.class,
            FetchURL.class,
            WebSearch.class,
            SetTodoList.class,
            SkillsTool.class,  // 技能管理工具（渐进式披露）
            MemoryTool.class,  // 记忆管理工具
            HarnessTool.class  // harness 状态统一 CRUD（prompt/memory/skill/subagent）
    );

    /**
     * 创建标准工具注册表（带 Session）
     * 包含所有内置工具
     *
     * @param builtinArgs 内置系统提示词参数
     * @param approval    审批对象
     * @param session     会话对象（用于 Todo 持久化）
     * @return 配置好的 ToolRegistry 实例
     */
    private ToolRegistry createStandardRegistry(BuiltinSystemPromptArgs builtinArgs, Approval approval, Session session) {
        ToolRegistry registry = new ToolRegistry(objectMapper);

        // 获取沙箱配置（仅 WriteFile 的体积上限检查需要；
        // 路径/命令/网络边界统一由 PermissionGate 处理）
        SandboxConfig sandboxConfig = null;
        try {
            sandboxConfig = applicationContext.getBean(JimiConfig.class).getSandbox();
        } catch (Exception e) {
            log.debug("JimiConfig not available, WriteFile will run without file size limit");
        }

        // 统一创建并注册所有内置工具
        for (Class<? extends Tool<?>> toolType : BUILTIN_TOOL_TYPES) {
            Tool<?> tool = createAndInitializeTool(toolType, builtinArgs, sandboxConfig, session);
            registry.register(tool);
        }

        log.info("Created standard tool registry with {} tools", registry.getToolNames().size());
        return registry;
    }

    /**
     * 统一创建并初始化工具实例
     * 从 Spring 容器获取原型 Bean，然后根据工具类型注入运行时依赖
     * <p>
     * 注意：工具不再注入 Approval / SandboxValidator。审批与沙箱已上移到
     * {@link io.leavesfly.jimi.core.permission.PermissionGate}，集中在 ToolDispatcher 执行。
     */
    private Tool<?> createAndInitializeTool(
            Class<? extends Tool<?>> toolType,
            BuiltinSystemPromptArgs builtinArgs,
            SandboxConfig sandboxConfig,
            Session session) {

        Tool<?> tool = applicationContext.getBean(toolType);

        // 注入 builtinArgs（文件类工具需要工作目录）
        if (tool instanceof ReadFile readFile) {
            readFile.setBuiltinArgs(builtinArgs);
        } else if (tool instanceof WriteFile writeFile) {
            writeFile.setBuiltinArgs(builtinArgs);
            writeFile.setSandboxConfig(sandboxConfig);
        } else if (tool instanceof StrReplaceFile strReplaceFile) {
            strReplaceFile.setBuiltinArgs(builtinArgs);
        } else if (tool instanceof Glob glob) {
            glob.setBuiltinArgs(builtinArgs);
        } else if (tool instanceof Grep grep) {
            grep.setBuiltinArgs(builtinArgs);
        } else if (tool instanceof SetTodoList todoList && session != null) {
            todoList.setSession(session);
        } else if (tool instanceof MemoryTool memoryTool) {
            memoryTool.setMemoryManager(memoryManager);
            memoryTool.setHarnessJournal(harnessJournal);
            if (builtinArgs != null && builtinArgs.getJimiWorkDir() != null) {
                String workDir = builtinArgs.getJimiWorkDir().toAbsolutePath().toString();
                memoryTool.setWorkDirPath(workDir);
                // 设置 sessionsDir（Layer 3: 会话记录搜索）
                String dirHash = Integer.toHexString(workDir.hashCode());
                memoryTool.setSessionsDir(
                        java.nio.file.Paths.get(System.getProperty("user.home"), ".jimi", "sessions", dirHash));
            }
        } else if (tool instanceof SkillsTool skillsTool) {
            // 技能变更需要工作目录才能定位审计日志
            if (builtinArgs != null && builtinArgs.getJimiWorkDir() != null) {
                skillsTool.setWorkDirPath(builtinArgs.getJimiWorkDir().toAbsolutePath().toString());
            }
        } else if (tool instanceof HarnessTool harnessTool) {
            if (builtinArgs != null && builtinArgs.getJimiWorkDir() != null) {
                harnessTool.setWorkDirPath(builtinArgs.getJimiWorkDir().toAbsolutePath().toString());
            }
        }
        // FetchURL、WebSearch 无需额外初始化

        return tool;
    }

}

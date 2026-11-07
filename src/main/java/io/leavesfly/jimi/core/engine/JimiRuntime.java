package io.leavesfly.jimi.core.engine;

import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.engine.context.BuiltinSystemPromptArgs;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionManager;
import io.leavesfly.jimi.llm.LLM;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * JimiRuntime 运行时上下文
 * 包含 Agent 运行所需的所有全局状态和服务
 * <p>
 * 功能特性：
 * 1. 配置管理（JimiConfig）
 * 2. LLM 实例（LLM）
 * 3. 会话信息（Session）
 * 4. 内置参数（BuiltinSystemPromptArgs）
 * 5. 审批服务（Approval）
 * <p>
 * 设计理念：
 * - JimiRuntime 自行构建内置参数，封装环境信息收集逻辑
 * - 对外提供 Builder，简化创建过程
 */
@Slf4j
@Data
@NoArgsConstructor
@AllArgsConstructor
public class JimiRuntime {

    /**
     * 全局配置
     */
    private JimiConfig config;

    /**
     * LLM 实例
     */
    private LLM llm;

    /**
     * 会话信息
     */
    private Session session;

    /**
     * 内置系统提示词参数
     */
    private BuiltinSystemPromptArgs builtinArgs;


    /**
     * 审批机制
     */
    private Approval approval;

    private io.leavesfly.jimi.wire.Wire wire;
    private io.leavesfly.jimi.core.session.SessionResources resources = new io.leavesfly.jimi.core.session.SessionResources();
    private io.leavesfly.jimi.app.WorkspaceRuntime workspace;

    /**
     * 子执行拥有固定的事件身份，共享所属会话资源。
     */
    public JimiRuntime childRuntime() {
        JimiRuntime child = new JimiRuntime();
        child.config = config;
        child.llm = llm;
        child.session = session;
        child.builtinArgs = builtinArgs;
        child.approval = approval;
        child.wire = wire instanceof io.leavesfly.jimi.wire.SessionWire scoped ? scoped.child() : wire;
        child.resources = resources;
        child.workspace = workspace;
        return child;
    }

    /**
     * 获取工作目录
     */
    public Path getWorkDir() {
        return session.getWorkDir();
    }

    /**
     * 获取会话 ID
     */
    public String getSessionId() {
        return session.getId();
    }

    /**
     * 检查是否为YOLO模式
     */
    public boolean isYoloMode() {
        return approval != null && approval.isYolo();
    }

    // ==================== Builder 模式 ====================

    /**
     * 创建 JimiRuntime Builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * JimiRuntime 构建器
     * 负责构建 BuiltinSystemPromptArgs，封装环境信息收集逻辑
     */
    public static class Builder {
        private JimiConfig config;
        private LLM llm;
        private Session session;
        private Approval approval;
        private SessionManager sessionManager;  // 用于加载 AGENTS.md
        private String skillsSummary;           // 技能摘要（渐进式披露）
        private String memorySummary;           // 长期记忆摘要

        public Builder config(JimiConfig config) {
            this.config = config;
            return this;
        }

        public Builder llm(LLM llm) {
            this.llm = llm;
            return this;
        }

        public Builder session(Session session) {
            this.session = session;
            return this;
        }

        public Builder approval(Approval approval) {
            this.approval = approval;
            return this;
        }

        /**
         * 设置 SessionManager（用于构建 builtinArgs）
         */
        public Builder sessionManager(SessionManager sessionManager) {
            this.sessionManager = sessionManager;
            return this;
        }

        /**
         * 设置技能摘要（渐进式披露）
         */
        public Builder skillsSummary(String skillsSummary) {
            this.skillsSummary = skillsSummary;
            return this;
        }

        /**
         * 设置长期记忆摘要
         */
        public Builder memorySummary(String memorySummary) {
            this.memorySummary = memorySummary;
            return this;
        }

        /**
         * 构建 JimiRuntime 实例
         * 自动创建 BuiltinSystemPromptArgs
         */
        public JimiRuntime build() {
            if (session == null) {
                throw new IllegalArgumentException("session is required");
            }

            // 自动构建 builtinArgs
            BuiltinSystemPromptArgs builtinArgs = createBuiltinArgs();

            JimiRuntime runtime = new JimiRuntime();
            runtime.config = config;
            runtime.llm = llm;
            runtime.session = session;
            runtime.builtinArgs = builtinArgs;
            runtime.approval = approval;
            return runtime;
        }

        /**
         * 构建内置系统提示词参数
         * 封装环境信息收集逻辑：当前时间、工作目录、文件列表、Agent文档、技能摘要
         */
        private BuiltinSystemPromptArgs createBuiltinArgs() {
            String now = ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            Path workDir = session.getWorkDir().toAbsolutePath();

            // 列出工作目录文件列表（非递归）
            StringBuilder lsBuilder = new StringBuilder();
            try (var entries = Files.list(workDir)) {
                entries.forEach(p -> {
                    String type = Files.isDirectory(p) ? "dir" : "file";
                    lsBuilder.append(type).append("  ").append(p.getFileName().toString()).append("\n");
                });
            } catch (Exception e) {
                log.warn("Failed to list work dir: {}", workDir, e);
            }
            String workDirLs = lsBuilder.toString().trim();

            // 从 SessionManager 缓存加载 AGENTS.md（避免重复 I/O）
            String agentsMd = sessionManager != null
                    ? sessionManager.loadAgentsMd(workDir)
                    : "";

            return BuiltinSystemPromptArgs.builder()
                    .jimiNow(now)
                    .jimiWorkDir(workDir)
                    .jimiWorkDirLs(workDirLs)
                    .jimiAgentsMd(agentsMd)
                    .jimiSkillsSummary(skillsSummary != null ? skillsSummary : "")
                    .jimiMemorySummary(memorySummary != null ? memorySummary : "")
                    .build();
        }
    }
}

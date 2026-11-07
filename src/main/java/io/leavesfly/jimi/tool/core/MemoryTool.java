package io.leavesfly.jimi.tool.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.leavesfly.jimi.harness.HarnessChange;
import io.leavesfly.jimi.harness.HarnessJournal;
import io.leavesfly.jimi.memory.MemoryManager;
import io.leavesfly.jimi.memory.MemorySearcher;
import io.leavesfly.jimi.memory.MemoryStore;
import io.leavesfly.jimi.tool.SyncTool;
import io.leavesfly.jimi.tool.ToolResult;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 记忆管理工具
 * <p>
 * 让 Agent 可以主动读写长期记忆，对标 Claude Code 的 Manual write 路径。
 * <p>
 * 支持的操作：
 * <ul>
 *   <li>read - 读取 MEMORY.md 完整内容</li>
 *   <li>write - 覆盖写入指定 section 的内容</li>
 *   <li>append - 向指定 section 追加条目</li>
 *   <li>search - 搜索历史会话记录（Layer 3，含压缩归档）</li>
 *   <li>list_topics - 列出所有 Topic 文件</li>
 *   <li>read_topic - 读取指定 Topic 文件内容</li>
 *   <li>write_topic - 写入 Topic 文件</li>
 * </ul>
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class MemoryTool extends SyncTool<MemoryTool.Params> {

    private static final String NAME = "Memory";
    private static final String DESCRIPTION =
            "管理项目的长期记忆。支持的操作：\n"
                    + "- read: 读取当前项目的完整记忆内容（MEMORY.md）\n"
                    + "- write: 覆盖写入指定 section 的内容（如 'User Preferences'、'Key Decisions'）\n"
                    + "- append: 向指定 section 追加一条记忆条目\n"
                    + "- search: 搜索历史会话记录（需要 query 参数），同时覆盖上下文压缩产生的归档历史\n"
                    + "- list_topics: 列出所有主题文件\n"
                    + "- read_topic: 读取指定主题文件的内容\n"
                    + "- write_topic: 写入主题文件\n\n"
                    + "当用户要求你'记住'某些偏好、决策或经验时，使用此工具将信息持久化到长期记忆中。";

    private MemoryManager memoryManager;
    private String workDirPath;
    private Path sessionsDir;

    /**
     * 审计日志，为 null 时仅跳过审计、不影响写入
     */
    private HarnessJournal harnessJournal;

    public MemoryTool() {
        super(NAME, DESCRIPTION, Params.class);
    }

    /**
     * 设置运行时依赖
     */
    public void setMemoryManager(MemoryManager memoryManager) {
        this.memoryManager = memoryManager;
    }

    /**
     * 设置 harness 审计日志，使记忆写入可追溯、可回滚
     */
    public void setHarnessJournal(HarnessJournal harnessJournal) {
        this.harnessJournal = harnessJournal;
    }

    public void setWorkDirPath(String workDirPath) {
        this.workDirPath = workDirPath;
    }

    public void setSessionsDir(Path sessionsDir) {
        this.sessionsDir = sessionsDir;
    }

    @Override
    protected ToolResult executeSync(Params params) {
        if (memoryManager == null || workDirPath == null) {
            return ToolResult.error("Memory tool not properly initialized", "初始化失败");
        }

        if (!memoryManager.getConfig().isEnabled()) {
            return ToolResult.error("Memory system is disabled", "记忆系统未启用");
        }

        String action = params.getAction();
        if (action == null || action.isEmpty()) {
            return ToolResult.error("action is required", "缺少 action 参数");
        }

        return switch (action.toLowerCase()) {
            case "read" -> handleRead();
            case "write" -> handleWrite(params);
            case "append" -> handleAppend(params);
            case "search" -> handleSearch(params);
            case "list_topics" -> handleListTopics();
            case "read_topic" -> handleReadTopic(params);
            case "write_topic" -> handleWriteTopic(params);
            default -> ToolResult.error(
                    "Unknown action: " + action + ". Supported: read, write, append, search, list_topics, read_topic, write_topic",
                    "未知操作");
        };
    }

    private ToolResult handleRead() {
        String content = memoryManager.readMemory(workDirPath);
        if (content.isEmpty()) {
            return ToolResult.ok("No memory content found for this project.", "记忆为空");
        }
        return ToolResult.ok(content, "Memory content loaded", "读取记忆");
    }

    private ToolResult handleWrite(Params params) {
        if (params.getSection() == null || params.getSection().isEmpty()) {
            return ToolResult.error("section is required for write action", "缺少 section");
        }
        if (params.getContent() == null) {
            return ToolResult.error("content is required for write action", "缺少 content");
        }

        String before = memoryManager.readMemory(workDirPath);
        memoryManager.writeMemory(workDirPath, params.getSection(), params.getContent());
        recordMemoryChange(params.getSection(), before);

        return ToolResult.ok(
                "Successfully updated section '" + params.getSection() + "'",
                "记忆已更新",
                "更新 " + params.getSection());
    }

    private ToolResult handleAppend(Params params) {
        if (params.getSection() == null || params.getSection().isEmpty()) {
            return ToolResult.error("section is required for append action", "缺少 section");
        }
        if (params.getContent() == null || params.getContent().isEmpty()) {
            return ToolResult.error("content is required for append action", "缺少 content");
        }

        String before = memoryManager.readMemory(workDirPath);
        memoryManager.appendMemory(workDirPath, params.getSection(), params.getContent());
        recordMemoryChange(params.getSection(), before);

        return ToolResult.ok(
                "Successfully appended to section '" + params.getSection() + "': " + params.getContent(),
                "记忆已追加",
                "追加到 " + params.getSection());
    }

    /**
     * 记录记忆变更到 harness 审计日志
     * <p>
     * 快照粒度为整份 MEMORY.md（而非单个 section），与
     * {@code HarnessStore} 的 MEMORY 回滚语义保持一致，保证 revert 可精确还原。
     * {@code targetId} 仅用于标注是哪个 section 触发的变更。
     * <p>
     * Topic 文件的写入不进审计：其存储与 MEMORY.md 无关，若归入 MEMORY 类型
     * 会导致 revert 错误地覆写 MEMORY.md。
     */
    private void recordMemoryChange(String section, String before) {
        if (harnessJournal == null || workDirPath == null) {
            return;
        }
        String after = memoryManager.readMemory(workDirPath);
        harnessJournal.record(workDirPath, "manual", HarnessChange.Kind.MEMORY,
                before == null || before.isEmpty() ? HarnessChange.Op.CREATE : HarnessChange.Op.UPDATE,
                section, before, after);
    }

    private ToolResult handleSearch(Params params) {
        if (params.getQuery() == null || params.getQuery().isBlank()) {
            return ToolResult.error("query is required for search action", "缺少 query");
        }

        MemorySearcher searcher = new MemorySearcher();
        // 优先搜索当前工作目录的会话，同时也搜索所有工作目录
        List<MemorySearcher.SearchResult> results = searcher.searchAll(params.getQuery(), 5);

        if (results.isEmpty()) {
            return ToolResult.ok("No results found for: " + params.getQuery(), "无搜索结果");
        }

        String formatted = results.stream()
                .map(MemorySearcher.SearchResult::format)
                .collect(Collectors.joining("\n\n"));

        return ToolResult.ok(
                "Found " + results.size() + " result(s):\n\n" + formatted,
                "搜索完成",
                "搜索到 " + results.size() + " 条结果");
    }

    private ToolResult handleListTopics() {
        MemoryStore store = memoryManager.getOrCreateStore(workDirPath);
        List<String> topics = store.listTopics();
        if (topics.isEmpty()) {
            return ToolResult.ok("No topic files found.", "无主题文件");
        }
        String topicList = String.join("\n", topics.stream()
                .map(t -> "- " + t)
                .toList());
        return ToolResult.ok(topicList, "Found " + topics.size() + " topics", "列出主题");
    }

    private ToolResult handleReadTopic(Params params) {
        if (params.getTopicName() == null || params.getTopicName().isEmpty()) {
            return ToolResult.error("topic_name is required for read_topic action", "缺少 topic_name");
        }

        MemoryStore store = memoryManager.getOrCreateStore(workDirPath);
        String content = store.readTopic(params.getTopicName());
        if (content.isEmpty()) {
            return ToolResult.ok("Topic '" + params.getTopicName() + "' not found or empty.", "主题不存在");
        }
        return ToolResult.ok(content, "Topic loaded: " + params.getTopicName(), "读取主题");
    }

    private ToolResult handleWriteTopic(Params params) {
        if (params.getTopicName() == null || params.getTopicName().isEmpty()) {
            return ToolResult.error("topic_name is required for write_topic action", "缺少 topic_name");
        }
        if (params.getContent() == null) {
            return ToolResult.error("content is required for write_topic action", "缺少 content");
        }

        MemoryStore store = memoryManager.getOrCreateStore(workDirPath);
        store.writeTopic(params.getTopicName(), params.getContent());
        return ToolResult.ok(
                "Successfully written topic: " + params.getTopicName(),
                "主题已写入",
                "写入主题 " + params.getTopicName());
    }

    @Override
    public boolean isConcurrentSafe() {
        return false;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Params {

        @JsonProperty("action")
        @JsonPropertyDescription("操作类型：read（读取记忆）、write（覆盖写入 section）、append（追加条目）、search（搜索历史会话）、list_topics（列出主题）、read_topic（读取主题）、write_topic（写入主题）")
        private String action;

        @JsonProperty("section")
        @JsonPropertyDescription("记忆区域名称，用于 write/append 操作。常用值：'User Preferences'、'Key Decisions'、'Lessons Learned'、'Project Overview'")
        private String section;

        @JsonProperty("content")
        @JsonPropertyDescription("要写入或追加的内容")
        private String content;

        @JsonProperty("query")
        @JsonPropertyDescription("搜索关键词，用于 search 操作")
        private String query;

        @JsonProperty("topic_name")
        @JsonPropertyDescription("主题文件名称（不含 .md 后缀），用于 read_topic/write_topic 操作")
        private String topicName;
    }
}

package io.leavesfly.jimi.tool.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.core.SubEngineFactory;
import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.agent.AgentRegistry;
import io.leavesfly.jimi.core.agent.AgentSpec;
import io.leavesfly.jimi.core.agent.SubagentSpec;
import io.leavesfly.jimi.core.engine.Engine;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.llm.message.Message;
import io.leavesfly.jimi.llm.message.MessageRole;
import io.leavesfly.jimi.tool.AbstractTool;
import io.leavesfly.jimi.tool.ToolResult;
import io.leavesfly.jimi.wire.Wire;
import io.leavesfly.jimi.wire.message.SubagentCompleted;
import io.leavesfly.jimi.wire.message.SubagentStarting;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SubAgentTool 工具 - 子 Agent 任务委托
 * <p>
 * 这是 Jimi 的核心特性之一，允许将复杂任务委托给专门的子 Agent 处理。
 * <p>
 * 核心优势：
 * 1. 上下文隔离：子 Agent 拥有独立的上下文，不会污染主 Agent
 * 2. 并行多任务：可以同时启动多个子 Agent 处理独立的子任务
 * 3. 专业化分工：不同的子 Agent 可以专注于不同领域
 * <p>
 * 使用场景：
 * - 修复编译错误（避免详细的调试过程污染主上下文）
 * - 搜索特定技术信息（只返回相关结果）
 * - 分析大型代码库（多个子 Agent 并行探索）
 * - 独立模块的开发/重构/测试
 * <p>
 * 执行模式：
 * - {@code sync}（默认）：阻塞等待子 Agent 完成并直接返回结果
 * - {@code async}：立即返回句柄，执行在后台继续，用 {@code SubagentResult} 工具查询
 * <p>
 * 子 Agent 的轨迹会持久保留，因此可用 {@code resume_handle} 对已结束的子 Agent 续问。
 *
 * @author 山泽
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class SubAgentTool extends AbstractTool<SubAgentTool.Params> {

    /**
     * 响应过短时的继续提示词（可配置）
     */
    private String continuePrompt = """
            你之前的回答过于简短。请提供更全面的总结，包括：
            
            1. 具体的技术细节和实现方式
            2. 相关的完整代码示例
            3. 详细的发现和分析结果
            4. 所有调用者需要注意的重要信息
            """.strip();

    /**
     * 最小响应长度（字符数，可配置）
     */
    private int minResponseLength = 10;

    private JimiRuntime jimiRuntime;
    private Session session;
    private AgentSpec agentSpec;
    private String taskDescription;


    private Wire wire;

    private final ObjectMapper objectMapper;
    private final AgentRegistry agentRegistry;

    /**
     * 子 Engine 的统一装配入口
     */
    private final SubEngineFactory subEngineFactory;

    /**
     * 异步运行态注册表（单例，与 {@code SubagentResult} 工具共享）
     */
    private final SubagentRunRegistry runRegistry;

    private final Map<String, Agent> subagents;
    private final Map<String, AgentSpec> subagentAgentSpecs;
    private Map<String, SubagentSpec> subagentSpecs;

    /**
     * 缓存的懒加载 Mono，使用 Mono.cache() 确保只执行一次且线程安全
     */
    private volatile Mono<Void> cachedLoadMono;

    /**
     * SubAgentTool 工具参数
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Params {

        /**
         * 任务描述
         */
        @JsonProperty("description")
        @JsonPropertyDescription("任务的简短描述，用于说明该子任务的目的")
        private String description;

        /**
         * 子 Agent 名称
         */
        @JsonProperty("subagent_name")
        @JsonPropertyDescription("要使用的子 Agent 名称，必须是工具描述中列出的可用子代理之一")
        private String subagentName;

        /**
         * 任务提示词（需要包含完整的背景信息）
         */
        @JsonProperty("prompt")
        @JsonPropertyDescription("发送给子 Agent 的完整任务提示词，必须包含足够的上下文信息以便子 Agent 能够独立完成任务")
        private String prompt;

        /**
         * 执行模式
         */
        @JsonProperty("mode")
        @JsonPropertyDescription("执行模式：sync（默认，等待子 Agent 完成并返回结果）或 async（立即返回句柄，"
                + "后续用 SubagentResult 工具查询）。需要并行推进多个独立子任务时用 async")
        private String mode;

        /**
         * 续问句柄
         */
        @JsonProperty("resume_handle")
        @JsonPropertyDescription("对已执行过的子 Agent 续问：传入其之前返回的 sessionId 句柄，"
                + "子 Agent 会在原有上下文上继续，而不是从零开始。省略则新建上下文")
        private String resumeHandle;
    }

    @Autowired
    public SubAgentTool(ObjectMapper objectMapper, AgentRegistry agentRegistry,
                        SubEngineFactory subEngineFactory, SubagentRunRegistry runRegistry) {
        super("SubAgentTool", "SubAgentTool tool (description will be set when initialized)", Params.class);

        this.objectMapper = objectMapper;
        this.agentRegistry = agentRegistry;
        this.subEngineFactory = subEngineFactory;
        this.runRegistry = runRegistry;
        this.subagents = new HashMap<>();
        this.subagentAgentSpecs = new HashMap<>();
    }

    /**
     * 可选：覆盖最小响应长度
     */
    public void setMinResponseLength(int minResponseLength) {
        if (minResponseLength > 0) {
            this.minResponseLength = minResponseLength;
        }
    }

    /**
     * 可选：覆盖继续提示词
     */
    public void setContinuePrompt(String continuePrompt) {
        if (continuePrompt != null && !continuePrompt.isBlank()) {
            this.continuePrompt = continuePrompt.strip();
        }
    }

    /**
     * 设置运行时参数并初始化工具
     * 使用懒加载模式，不在 Setter 中执行 I/O 操作
     */
    public void setRuntimeParams(AgentSpec agentSpec, JimiRuntime jimiRuntime) {
        this.agentSpec = agentSpec;
        this.jimiRuntime = jimiRuntime;
        this.wire = jimiRuntime.getWire();
        this.session = jimiRuntime.getSession();
        this.subagentSpecs = agentSpec.getSubagents();

        // 更新工具描述
        this.taskDescription = loadDescription(agentSpec);
    }

    @Override
    public String getDescription() {
        // 如果已初始化运行时参数，返回动态生成的描述
        return taskDescription != null ? taskDescription : super.getDescription();
    }

    /**
     * 加载工具描述（包含子 Agent 列表）
     */
    private static String loadDescription(AgentSpec agentSpec) {
        StringBuilder sb = new StringBuilder();
        sb.append("生成一个子代理（subagent）来执行特定任务。");
        sb.append("子代理将在全新的上下文中生成，不包含任何您的历史记录。\n\n");

        sb.append("**上下文隔离**\n\n");
        sb.append("上下文隔离是使用子代理的主要优势之一。");
        sb.append("通过将任务委托给子代理，您可以保持主上下文的简洁，");
        sb.append("并专注于用户请求的主要目标。\n\n");

        sb.append("**可用的子代理：**\n\n");
        for (Map.Entry<String, SubagentSpec> entry : agentSpec.getSubagents().entrySet()) {
            sb.append("- `").append(entry.getKey()).append("`: ").append(entry.getValue().getDescription()).append("\n");
        }

        sb.append("\n**执行模式**\n\n");
        sb.append("- `mode=sync`（默认）：等待子代理完成，直接拿到结果。\n");
        sb.append("- `mode=async`：立即返回句柄，子代理在后台运行。适用于同时派发多个相互独立的子任务：\n");
        sb.append("  先全部启动，再用 `SubagentResult` 工具按句柄汇收结果。\n\n");

        sb.append("**续问**\n\n");
        sb.append("传入 `resume_handle=<之前返回的 sessionId>` 可让子代理在原有上下文上继续，");
        sb.append("无需在新 prompt 里重复转述已经讨论过的背景。\n");

        return sb.toString();
    }

    /**
     * 懒加载所有子 Agent（首次调用时执行）
     * 使用 Mono.cache() 确保只执行一次且线程安全，避免 DCL 在响应式场景下的竞态问题
     */
    private Mono<Void> ensureSubagentsLoaded() {
        if (cachedLoadMono == null) {
            synchronized (this) {
                if (cachedLoadMono == null) {
                    cachedLoadMono = loadSubagents().cache();
                }
            }
        }
        return cachedLoadMono;
    }

    /**
     * 加载所有子 Agent 及其 AgentSpec（内部方法）
     * 同时缓存 Agent 实例和对应的 AgentSpec，以便后续创建子工具注册表时使用正确的 spec
     */
    private Mono<Void> loadSubagents() {
        return Flux.fromIterable(subagentSpecs.entrySet()).flatMap(entry -> {
            String name = entry.getKey();
            SubagentSpec spec = entry.getValue();

            log.debug("Loading subagent: {}", name);

            // 同时加载 AgentSpec 和 Agent
            AgentRegistry agentRegistry = jimiRuntime.getWorkspace() == null ? this.agentRegistry : jimiRuntime.getWorkspace().agents();
            Mono<AgentSpec> specMono = agentRegistry.loadAgentSpec(spec.getPath());
            Mono<Agent> agentMono = agentRegistry.loadSubagent(spec, jimiRuntime);

            return Mono.zip(specMono, agentMono).doOnSuccess(tuple -> {
                        AgentSpec subAgentSpec = tuple.getT1();
                        Agent agent = tuple.getT2();
                        subagents.put(name, agent);
                        subagentAgentSpecs.put(name, subAgentSpec);
                        log.info("Loaded subagent: {} -> {}", name, agent.getName());
                    }).doOnError(e -> log.error("Failed to load subagent: {}", name, e))
                    .onErrorResume(e -> Mono.empty())
                    .then();
        }).then();
    }

    @Override
    public Mono<ToolResult> execute(Params params) {
        log.info("SubAgentTool tool called: {} -> {}", params != null ? params.getDescription() : null, params != null ? params.getSubagentName() : null);

        // 参数校验
        if (params == null) {
            return Mono.just(ToolResult.error("Invalid parameters: params is null", "Invalid parameters"));
        }
        if (params.getSubagentName() == null || params.getSubagentName().isBlank()) {
            return Mono.just(ToolResult.error("Subagent name cannot be empty", "Invalid parameters"));
        }
        if (params.getPrompt() == null || params.getPrompt().isBlank()) {
            return Mono.just(ToolResult.error("Prompt cannot be empty", "Invalid parameters"));
        }

        // 懒加载 subagents（首次调用时，响应式方式）
        String subagentName = params.getSubagentName();
        return ensureSubagentsLoaded().then(Mono.defer(() -> {
            // 检查子 Agent 是否存在
            if (!subagents.containsKey(subagentName)) {
                return Mono.just(ToolResult.error("Subagent not found: " + subagentName, "Subagent not found"));
            }

            Agent subagent = subagents.get(subagentName);
            AgentSpec subAgentSpec = subagentAgentSpecs.get(subagentName);

            return runSubagent(subagent, subAgentSpec, params).onErrorResume(e -> {
                log.error("Failed to run subagent", e);
                return Mono.just(ToolResult.error("Failed to run subagent: " + e.getMessage(), "Failed to run subagent"));
            });
        }));
    }

    /**
     * 运行子 Agent
     * <p>
     * 四个变量组合出四种行为：新建/续问 × 同步/异步。句柄在四种情形下含义一致 ——
     * 都是子 Agent 的 sessionId，也就是其轨迹文件名。
     *
     * @param agent        子 Agent 实例
     * @param subAgentSpec 子 Agent 对应的 AgentSpec（用于创建正确的工具注册表）
     * @param params       工具参数
     */
    private Mono<ToolResult> runSubagent(Agent agent, AgentSpec subAgentSpec, Params params) {
        return Mono.defer(() -> {
            try {
                String prompt = params.getPrompt();
                String resumeHandle = params.getResumeHandle();
                boolean resumed = resumeHandle != null && !resumeHandle.isBlank();

                // 1. 定位子 Agent 历史文件：续问复用原文件，否则新建（保证上下文隔离）
                Path subHistoryFile;
                if (resumed) {
                    subHistoryFile = resolveHistoryFile(resumeHandle);
                    if (subHistoryFile == null) {
                        return Mono.just(ToolResult.error(
                                "Invalid resume_handle: " + resumeHandle, "非法的续问句柄"));
                    }
                    if (!Files.exists(subHistoryFile)) {
                        return Mono.just(ToolResult.error(
                                "Subagent trajectory not found for handle: " + resumeHandle,
                                "续问句柄对应的轨迹不存在"));
                    }
                } else {
                    subHistoryFile = createSubagentHistoryFile(agent.getName());
                }
                String handle = toSessionId(subHistoryFile);

                // 2. 发送 Subagent 启动事件
                if (wire != null) {
                    wire.send(new SubagentStarting(agent.getName(), prompt));
                }

                // 3. 子上下文：续问时需先 restore，新建时不加载任何历史
                Context subContext = new Context(subHistoryFile, objectMapper);
                Mono<Void> prepare = resumed ? subContext.restore().then() : Mono.empty();

                // 4. 子 Engine（工具集由子 Agent 自己的 AgentSpec 裁剪）
                Engine subEngine = createSubEngine(agent, subAgentSpec, subContext);

                // 5. 执行体（尚未订阅）
                //    doFinally 释放子 Engine 建立的 Wire 订阅，避免累积泄漏；
                //    异步模式下同样生效，因为释放挂在执行体本身而非外层。
                Mono<ToolResult> execution = prepare
                        .then(subEngine.run(prompt))
                        .then(Mono.defer(() -> extractFinalResponse(subContext, subEngine, prompt)))
                        .map(result -> appendTrajectoryHandle(result, handle))
                        .doOnSuccess(result -> {
                            if (wire != null) {
                                wire.send(new SubagentCompleted(result.getOutput()));
                            }
                        })
                        .doFinally(signal -> subEngine.close());

                // 6. 异步模式：立即返回句柄，执行体转入后台
                if (isAsyncMode(params)) {
                    return startAsync(agent.getName(), params, handle, execution);
                }

                return execution;

            } catch (Exception e) {
                log.error("Error running subagent", e);
                return Mono.just(ToolResult.error(e.getMessage(), "Failed to run subagent"));
            }
        });
    }

    /**
     * 是否请求异步执行
     */
    private boolean isAsyncMode(Params params) {
        return "async".equalsIgnoreCase(params.getMode() != null ? params.getMode().trim() : null);
    }

    /**
     * 启动后台执行并立即返回句柄
     * <p>
     * 并发额度耗尽时<b>降级为同步</b>而非报错：任务仍会完成，只是失去并行收益。
     * 直接报错会把一个资源调度问题变成模型需要处理的错误，得不偿失。
     *
     * @param subagentName 子 Agent 名称
     * @param params       工具参数
     * @param handle       句柄
     * @param execution    尚未订阅的执行体
     */
    private Mono<ToolResult> startAsync(String subagentName, Params params, String handle,
                                        Mono<ToolResult> execution) {
        if (!runRegistry.tryAcquire()) {
            log.info("Async subagent limit reached (max_concurrent), degrading to sync execution");
            return execution;
        }

        runRegistry.start(handle, subagentName, params.getDescription());
        reactor.core.Disposable task = execution
                .subscribeOn(Schedulers.boundedElastic())
                .doFinally(signalType -> runRegistry.release())
                .subscribe(
                        result -> {
                            if (result.isOk()) {
                                runRegistry.complete(handle, result.getOutput());
                            } else {
                                runRegistry.fail(handle, result.getOutput() != null
                                        ? result.getOutput() : result.getMessage());
                            }
                            log.info("Async subagent finished: handle={}, ok={}", handle, result.isOk());
                        },
                        error -> {
                            runRegistry.fail(handle, error.getMessage());
                            log.error("Async subagent failed: handle={}", handle, error);
                        });

        jimiRuntime.getResources().track(task);

        String output = String.format(
                "子 Agent 已异步启动。handle=%s、subagent=%s%n"
                        + "继续推进其他工作，需要结果时用 SubagentResult(action=status或result, handle=%s) 查询。",
                handle, subagentName, handle);
        return Mono.just(ToolResult.ok(output, "子 Agent 已异步启动", "异步启动 " + subagentName));
    }

    /**
     * 向结果追加子 Agent 轨迹句柄
     * <p>
     * 子 Agent 的完整推理轨迹已持久化保留，父 Agent 拿到的不再只是一段摘要文本，
     * 而是一个可寻址的坐标：需要中间推理时可用 {@code Memory(action=search)} 检索。
     *
     * @param result            子 Agent 执行结果
     * @param subagentSessionId 子 Agent 会话标识，即句柄
     * @return 追加句柄说明后的结果（原对象）
     */
    private ToolResult appendTrajectoryHandle(ToolResult result, String subagentSessionId) {
        if (result == null || subagentSessionId == null) {
            return result;
        }

        String handleNote = String.format(
                "[子 Agent 完整轨迹已保留：sessionId=%s。需要其中间推理时使用 Memory(action=search) 检索；"
                        + "需要在此基础上继续追问时使用 SubAgentTool(resume_handle=%s)。]",
                subagentSessionId, subagentSessionId);

        String output = result.getOutput() != null ? result.getOutput() : "";
        result.setOutput(output.isEmpty() ? handleNote : output + "\n\n" + handleNote);
        return result;
    }

    /**
     * 创建子 Engine
     * <p>
     * 装配统一交由 {@link SubEngineFactory}，避免与 Teammate 路径各拼一份而出现
     * hookRegistry 这类静默的装配差异。
     */
    private Engine createSubEngine(Agent agent, AgentSpec subAgentSpec, Context subContext) {
        return subEngineFactory.create(agent, subAgentSpec, subContext, jimiRuntime);
    }

    /**
     * 提取子 Agent 的最终响应
     * <p>
     * 从历史消息中从后往前查找最后一条包含实际文本内容的 ASSISTANT 消息。
     * 跳过纯工具调用（无文本内容）的 ASSISTANT 消息，避免对其误判为"响应过短"
     * 而触发不必要的 continuePrompt 续问。
     * <p>
     * 只有当子 Agent 历史中完全没有 ASSISTANT 消息时才判定为执行失败。
     * 当子 Agent 通过工具调用完成了任务但没有文本总结时，直接返回成功。
     */
    private Mono<ToolResult> extractFinalResponse(Context subContext, Engine subSoul, String originalPrompt) {
        List<Message> history = subContext.getHistory();

        // 检查上下文是否有效
        if (history.isEmpty()) {
            return Mono.just(ToolResult.error("The subagent seemed not to run properly. Maybe you have to do the task yourself.", "Failed to run subagent"));
        }

        // 从后往前查找最后一条包含文本内容的 ASSISTANT 消息
        String response = findLastAssistantTextResponse(history);

        // 没有找到任何带文本的 ASSISTANT 消息
        if (response == null) {
            // 检查是否至少有 ASSISTANT 消息（可能是纯工具调用完成了任务）
            boolean hasAssistantMessage = history.stream()
                    .anyMatch(msg -> msg.getRole() == MessageRole.ASSISTANT);
            if (hasAssistantMessage) {
                // 子 Agent 通过工具调用完成了任务，无需续问，直接返回成功
                log.debug("Subagent completed via tool calls without text summary, returning success");
                return Mono.just(ToolResult.ok("Subagent completed the task via tool calls.", "Subagent task completed"));
            }
            return Mono.just(ToolResult.error("The subagent seemed not to run properly. Maybe you have to do the task yourself.", "Failed to run subagent"));
        }

        // 如果找到了文本响应但过短，且最后一条 ASSISTANT 消息没有工具调用，才尝试续问
        // 如果有工具调用说明子 Agent 已经在执行任务，短文本是正常的中间状态
        if (response.length() < minResponseLength && !hasToolCallsInLastAssistantMessage(history)) {
            log.debug("Subagent response too brief ({} chars), requesting continuation", response.length());
            return requestContinuation(subContext, subSoul, response);
        }

        return Mono.just(ToolResult.ok(response, "Subagent task completed"));
    }

    /**
     * 从历史消息中从后往前查找最后一条包含文本内容的 ASSISTANT 消息
     * <p>
     * 使用 {@link Message#getTextContent()} 而非 {@link Message#getContentParts()}，
     * 因为 content 可能是 String 类型（而非 List&lt;ContentPart&gt;），
     * getTextContent() 能正确处理两种情况。
     *
     * @return 文本内容，如果没有找到则返回 null
     */
    private String findLastAssistantTextResponse(List<Message> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Message message = history.get(i);
            if (message.getRole() != MessageRole.ASSISTANT) {
                continue;
            }
            String text = message.getTextContent();
            if (text != null && !text.isEmpty()) {
                return text;
            }
        }
        return null;
    }

    /**
     * 检查历史中最后一条 ASSISTANT 消息是否包含工具调用
     * 如果包含工具调用，说明子 Agent 正在通过工具执行任务，短文本是正常的
     */
    private boolean hasToolCallsInLastAssistantMessage(List<Message> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Message message = history.get(i);
            if (message.getRole() == MessageRole.ASSISTANT) {
                return message.getToolCalls() != null && !message.getToolCalls().isEmpty();
            }
        }
        return false;
    }

    /**
     * 请求子 Agent 继续补充响应
     *
     * @param fallbackResponse 如果续问失败时使用的回退响应
     */
    private Mono<ToolResult> requestContinuation(Context subContext, Engine subSoul, String fallbackResponse) {
        return subSoul.run(continuePrompt, true).then(Mono.defer(() -> {
            // 续问后，再次从后往前查找有文本内容的 ASSISTANT 消息
            String extendedResponse = findLastAssistantTextResponse(subContext.getHistory());
            if (extendedResponse != null && !extendedResponse.isEmpty()) {
                return Mono.just(ToolResult.ok(extendedResponse, "Subagent task completed"));
            }
            // 续问也没有产生文本响应，返回回退内容
            if (!fallbackResponse.isEmpty()) {
                return Mono.just(ToolResult.ok(fallbackResponse, "Subagent task completed"));
            }
            return Mono.just(ToolResult.ok("Subagent completed the task via tool calls.", "Subagent task completed"));
        }));
    }

    /**
     * 创建子 Agent 的历史文件
     * <p>
     * 与主会话同目录，使 {@code MemorySearcher} 的搜索天然覆盖，无需额外索引。
     * 文件不再于执行结束后删除 —— 子 Agent 的完整推理轨迹本来是存在的，
     * 主动销毁等于丢弃可寻址的上下文；父 Agent 只能拿到一段摘要文本。
     *
     * @param subagentName 子 Agent 名称
     * @return 历史文件路径
     * @throws IOException 如果无法创建目录
     */
    private Path createSubagentHistoryFile(String subagentName) throws IOException {
        Path mainHistoryFile = session.getHistoryFile();
        Path parent = mainHistoryFile.getParent();

        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }

        String fileName = String.format("subagent-%s-%s-%s.jsonl",
                session.getId(), subagentName,
                UUID.randomUUID().toString().substring(0, 8));

        return parent != null ? parent.resolve(fileName) : Path.of(fileName);
    }

    /**
     * 从历史文件路径推导会话标识（即子 Agent 句柄）
     */
    private String toSessionId(Path historyFile) {
        String fileName = historyFile.getFileName().toString();
        return fileName.endsWith(".jsonl")
                ? fileName.substring(0, fileName.length() - ".jsonl".length())
                : fileName;
    }

    /**
     * 从句柄反解出历史文件路径（续问用）
     * <p>
     * 句柄来自模型输入，因此拒绝包含路径分隔符或 {@code ..} 的值 ——
     * 句柄只应是一个文件名，不得用于穿越到会话目录之外。
     *
     * @param handle 子 Agent 句柄
     * @return 历史文件路径，句柄非法时返回 {@code null}
     */
    private Path resolveHistoryFile(String handle) {
        String trimmed = handle.trim();
        if (!trimmed.startsWith("subagent-" + session.getId() + "-")
                || trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")) {
            log.warn("Rejected resume_handle containing path separators: {}", handle);
            return null;
        }

        String fileName = trimmed.endsWith(".jsonl") ? trimmed : trimmed + ".jsonl";
        Path parent = session.getHistoryFile().getParent();
        return parent != null ? parent.resolve(fileName) : Path.of(fileName);
    }
}

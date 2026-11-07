package io.leavesfly.jimi.core.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.agent.Agent;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.compaction.SimpleCompaction;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.engine.context.ContextManager;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.llm.ChatCompletionChunk;
import io.leavesfly.jimi.llm.ChatCompletionResult;
import io.leavesfly.jimi.llm.ChatProvider;
import io.leavesfly.jimi.llm.LLM;
import io.leavesfly.jimi.llm.message.Message;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.tool.ToolRegistry;
import io.leavesfly.jimi.wire.WireImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AgentExecutor} 的多轮运行预算测试
 * <p>
 * {@code maxStepsPerRun} 是拿 {@link Session} 的步数计数器去比的，而该计数器由
 * AgentExecutor 在主 Agent 每轮开始时重置。漏掉这次重置，计数器就退化成会话累计值：
 * 累计满额后每次新输入都会在第一步直接抛 MaxStepsReachedException，用户看到的是
 * 会话彻底报废、只能重启。
 * <p>
 * 这批用例守住的是：同一 Session 上连续多轮输入都必须能正常执行。
 */
class AgentExecutorRunBudgetTest {

    /** 故意设为 1：不重置计数器时，第二轮必然越界 */
    private static final int MAX_STEPS_PER_RUN = 1;

    @TempDir
    Path workDir;

    private Session session;
    private AgentExecutor executor;

    @BeforeEach
    void setUp() {
        session = Session.builder()
                .id("test-session")
                .workDir(workDir)
                .historyFile(workDir.resolve("history.jsonl"))
                .build();

        JimiConfig config = new JimiConfig();
        config.getLoopControl().setMaxStepsPerRun(MAX_STEPS_PER_RUN);

        JimiRuntime runtime = JimiRuntime.builder()
                .config(config)
                .llm(stubLlm())
                .session(session)
                .approval(new Approval(true))
                .build();

        executor = AgentExecutor.builder()
                .agent(Agent.builder().name("tester").systemPrompt("system").build())
                .runtime(runtime)
                .context(new Context(workDir.resolve("history.jsonl"), new ObjectMapper()))
                .wire(new WireImpl())
                .toolRegistry(new ToolRegistry(new ObjectMapper()))
                .compaction(new SimpleCompaction())
                .contextManager(stubContextManager())
                .build();
    }

    @Test
    void consecutiveRunsOnSameSessionShouldAllSucceed() {
        for (int round = 1; round <= 3; round++) {
            StepVerifier.create(executor.execute(List.of(TextPart.of("round " + round))))
                    .as("第 " + round + " 轮应正常完成；失败说明步数预算未按轮重置")
                    .verifyComplete();
        }
    }

    /**
     * 返回空流的 LLM 替身：本轮无工具调用，ReactLoop 只消耗一步即结束。
     */
    private LLM stubLlm() {
        ChatProvider provider = new ChatProvider() {
            @Override
            public String getModelName() {
                return "stub";
            }

            @Override
            public Mono<ChatCompletionResult> generate(String systemPrompt, List<Message> history,
                                                       List<Object> tools) {
                return Mono.empty();
            }

            @Override
            public Flux<ChatCompletionChunk> generateStream(String systemPrompt, List<Message> history,
                                                            List<Object> tools) {
                return Flux.just(
                        ChatCompletionChunk.builder().type(ChatCompletionChunk.ChunkType.CONTENT)
                                .contentDelta("stub 回复").build(),
                        ChatCompletionChunk.builder().type(ChatCompletionChunk.ChunkType.DONE).build());
            }
        };
        return LLM.builder().chatProvider(provider).maxContextSize(8192).build();
    }

    /** 记忆注入与上下文压缩不在本用例关注范围内，全部短路 */
    private ContextManager stubContextManager() {
        ContextManager contextManager = mock(ContextManager.class);
        when(contextManager.matchAndInjectTopics(any(), anyString())).thenReturn(Mono.empty());
        when(contextManager.refreshHarnessState(any(), anyString())).thenReturn(Mono.empty());
        when(contextManager.checkAndCompact(any(), any(), any())).thenReturn(Mono.empty());
        return contextManager;
    }
}

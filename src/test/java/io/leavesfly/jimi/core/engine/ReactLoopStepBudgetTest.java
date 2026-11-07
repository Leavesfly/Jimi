package io.leavesfly.jimi.core.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.info.ToolOutputConfig;
import io.leavesfly.jimi.core.engine.context.Context;
import io.leavesfly.jimi.core.engine.toolcall.ToolDispatcher;
import io.leavesfly.jimi.core.engine.toolcall.ToolErrorTracker;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.exception.MaxStepsReachedException;
import io.leavesfly.jimi.llm.ChatCompletionChunk;
import io.leavesfly.jimi.llm.ChatCompletionResult;
import io.leavesfly.jimi.llm.ChatProvider;
import io.leavesfly.jimi.llm.LLM;
import io.leavesfly.jimi.llm.message.Message;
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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ReactLoop} 的步数预算语义测试
 * <p>
 * {@code loopControl.maxStepsPerRun} 的名字表示「每轮运行」，但它是拿
 * {@link Session} 的步数计数器去比的。一旦该计数器退化成永不重置的会话累计值，
 * 累计满额后每次新输入都会在第一步直接抛 {@link MaxStepsReachedException}——
 * 用户看到的是会话彻底报废，只能重启。
 * <p>
 * 这批用例守住的是：预算按轮计算，新一轮必须能重新获得完整额度。
 */
class ReactLoopStepBudgetTest {

    private static final int MAX_STEPS = 5;

    @TempDir
    Path workDir;

    private Session session;
    private Context context;
    private ReactLoop reactLoop;

    @BeforeEach
    void setUp() {
        session = Session.builder()
                .id("test-session")
                .workDir(workDir)
                .historyFile(workDir.resolve("history.jsonl"))
                .build();
        context = new Context(workDir.resolve("history.jsonl"), new ObjectMapper());
        reactLoop = new ReactLoop(stubLlm(), stubDispatcher(), session, MAX_STEPS);
    }

    @Test
    void runShouldFinishWithinBudget() {
        StepVerifier.create(reactLoop.run(context, "system", List.of()))
                .verifyComplete();
        assertEquals(1, session.getGlobalStepCount(), "无工具调用时应只消耗一步");
    }

    @Test
    void runShouldFailWhenBudgetAlreadyExhausted() {
        exhaustBudget();

        StepVerifier.create(reactLoop.run(context, "system", List.of()))
                .verifyError(MaxStepsReachedException.class);
    }

    @Test
    void resetGlobalStepShouldRestoreFullBudgetForNextRun() {
        exhaustBudget();

        // AgentExecutor 在主 Agent 每次接受新用户输入时会做这一步重置
        session.resetGlobalStep();

        StepVerifier.create(reactLoop.run(context, "system", List.of()))
                .as("重置后新一轮应能正常执行，而不是立刻抛 MaxStepsReachedException")
                .verifyComplete();
        assertEquals(1, session.getGlobalStepCount(), "新一轮应从头计数");
    }

    /** 把本轮预算耗尽，模拟同一会话内已经跑满 maxStepsPerRun */
    private void exhaustBudget() {
        for (int i = 0; i < MAX_STEPS; i++) {
            session.incrementAndGetGlobalStep();
        }
    }

    /**
     * 返回单条文本响应的 LLM 替身：累加器不含任何工具调用，ReactLoop 会判定本轮结束。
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

    private ToolDispatcher stubDispatcher() {
        return new ToolDispatcher(new ToolRegistry(new ObjectMapper()), workDir, new WireImpl(),
                new ToolErrorTracker(), null, new ToolOutputConfig(), "test-session");
    }
}

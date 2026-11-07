package io.leavesfly.jimi.llm;

import io.leavesfly.jimi.llm.message.Message;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内共享 LLM 并发额度；人工审批发生在模型请求以外，不占用许可。
 */
public final class LimitedChatProvider implements ChatProvider {
    private static final Semaphore PERMITS = new Semaphore(Math.max(1, Integer.getInteger("jimi.maxConcurrentLlm", 8)), true);
    private final ChatProvider delegate;

    public LimitedChatProvider(ChatProvider delegate) {
        this.delegate = delegate;
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    private static final class Permit {
        private final AtomicBoolean released = new AtomicBoolean();

        Mono<Void> release() {
            return Mono.fromRunnable(() -> {
                if (released.compareAndSet(false, true)) PERMITS.release();
            });
        }
    }

    private static Mono<Permit> acquire() {
        return Mono.defer(() -> PERMITS.tryAcquire() ? Mono.just(new Permit())
                : Mono.delay(Duration.ofMillis(25)).then(acquire()));
    }

    @Override
    public Mono<ChatCompletionResult> generate(String prompt, List<Message> history, List<Object> tools) {
        return Mono.usingWhen(acquire(), permit -> delegate.generate(prompt, history, tools), Permit::release,
                (permit, error) -> permit.release(), Permit::release);
    }

    @Override
    public Flux<ChatCompletionChunk> generateStream(String prompt, List<Message> history, List<Object> tools) {
        return Flux.usingWhen(acquire(), permit -> delegate.generateStream(prompt, history, tools), Permit::release,
                (permit, error) -> permit.release(), Permit::release);
    }
}

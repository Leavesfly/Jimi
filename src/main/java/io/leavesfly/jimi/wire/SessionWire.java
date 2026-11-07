package io.leavesfly.jimi.wire;

import io.leavesfly.jimi.wire.message.SessionEvent;
import io.leavesfly.jimi.wire.message.WireMessage;
import io.leavesfly.jimi.wire.message.WireRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 每会话一个根总线，子执行只借用总线并固定归属，不拥有关闭权。
 */
public final class SessionWire implements Wire {
    private final Wire transport;
    private final String sessionId;
    private final String agentId;
    private final String parentId;
    private final AtomicLong sequence;
    private final AtomicReference<String> activeRun;
    private final Supplier<String> runId;

    public SessionWire(String sessionId) {
        this(new WireImpl(), sessionId, "main", null, new AtomicLong(), new AtomicReference<>(), null);
    }

    private SessionWire(Wire transport, String sessionId, String agentId, String parentId,
                        AtomicLong sequence, AtomicReference<String> activeRun, String fixedRun) {
        this.transport = transport;
        this.sessionId = sessionId;
        this.agentId = agentId;
        this.parentId = parentId;
        this.sequence = sequence;
        this.activeRun = activeRun;
        this.runId = parentId == null ? activeRun::get : () -> fixedRun;
    }

    public void beginRun(String id) {
        activeRun.set(id);
    }

    public String currentRunId() {
        return runId.get();
    }

    public SessionWire child() {
        return new SessionWire(transport, sessionId, UUID.randomUUID().toString(), agentId,
                sequence, activeRun, runId.get());
    }

    @Override
    public void send(WireMessage message) {
        synchronized (sequence) {
            transport.send(new SessionEvent(sessionId, runId.get(), agentId, parentId,
                    sequence.incrementAndGet(), Instant.now(), message));
        }
    }

    @Override
    public Flux<WireMessage> asFlux() {
        return transport.asFlux();
    }

    @Override
    public <R> Mono<R> request(WireRequest<R> request) {
        return transport.request(request);
    }

    @Override
    public Flux<WireRequest<?>> requests() {
        return transport.requests();
    }

    @Override
    public void reset() {
    }

    @Override
    public void complete() {
        if (parentId == null) transport.complete();
    }
}

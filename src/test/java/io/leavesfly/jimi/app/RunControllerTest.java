package io.leavesfly.jimi.app;

import io.leavesfly.jimi.core.engine.AgentExecutor;
import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.wire.SessionWire;
import io.leavesfly.jimi.wire.message.SessionEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RunControllerTest {
    @TempDir Path directory;
    record Fixture(RunController controller, JimiRuntime runtime, SessionWire wire, AgentExecutor executor) { }

    private Fixture fixture(Path workDir, Mono<Void> work) throws Exception {
        Files.createDirectories(workDir);
        String id = UUID.randomUUID().toString();
        Session session = Session.builder().id(id).workDir(workDir).historyFile(workDir.resolve(id + ".jsonl")).build();
        JimiRuntime runtime = new JimiRuntime();
        runtime.setSession(session);
        SessionWire wire = new SessionWire(id);
        runtime.setWire(wire);
        AgentExecutor executor = mock(AgentExecutor.class);
        when(executor.getRuntime()).thenReturn(runtime);
        when(executor.execute(any(), anyBoolean())).thenReturn(work);
        return new Fixture(new RunController(executor, wire), runtime, wire, executor);
    }

    private RunSnapshot submit(Fixture f, String request) {
        return f.controller.submit(request, List.of(TextPart.of("测试")));
    }

    private RunSnapshot terminal(Fixture f) {
        return Flux.interval(Duration.ofMillis(10)).map(i -> f.controller.snapshot())
                .filter(RunSnapshot::terminal).next().block(Duration.ofSeconds(6));
    }

    @Test void duplicateRequestDoesNotExecuteTwiceIncludingAfterReopen() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        var f = fixture(directory, Mono.fromRunnable(executions::incrementAndGet));
        var receipt = submit(f, "stable-request");
        assertEquals(receipt.runId(), submit(f, "stable-request").runId());
        assertEquals("SUCCEEDED", terminal(f).status());
        assertEquals(1, executions.get());
        f.controller.close();
        var restored = new RunController(f.executor, f.wire);
        assertEquals(receipt.runId(), restored.submit("stable-request", List.of(TextPart.of("重试"))).runId());
        assertEquals(1, executions.get());
        restored.close();
    }

    @Test void cancellingOneSessionDoesNotAffectAnotherAndEmitsOneTerminal() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        var a = fixture(directory.resolve("a"), Mono.<Void>never().doOnSubscribe(s -> started.countDown()));
        var b = fixture(directory.resolve("b"), Mono.<Void>never().doOnSubscribe(s -> started.countDown()));
        List<RunSnapshot> states = new CopyOnWriteArrayList<>();
        var subscription = a.wire.asFlux().map(SessionEvent::unwrap).ofType(RunSnapshot.class).subscribe(states::add);
        var ar = submit(a, "a"); var br = submit(b, "b");
        assertTrue(started.await(3, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, () -> submit(a, "other"));
        a.controller.cancel(ar.runId());
        assertEquals("CANCELLED", terminal(a).status());
        assertEquals("RUNNING", b.controller.snapshot().status());
        a.controller.cancel(ar.runId());
        assertEquals(1, states.stream().filter(RunSnapshot::terminal).count());
        b.controller.cancel(br.runId()); terminal(b);
        a.controller.close(); b.controller.close(); subscription.dispose();
    }

    @Test void workspaceLeaseRemainsUntilActualExecutionStops() throws Exception {
        var a = fixture(directory, Mono.never());
        var b = fixture(directory, Mono.empty());
        var ar = submit(a, "a");
        AutoCloseable active = a.runtime.getResources().enterExecution(() -> { });
        assertTrue(assertThrows(IllegalStateException.class, () -> submit(b, "b")).getMessage().startsWith("WORKSPACE_BUSY"));
        a.controller.cancel(ar.runId());
        assertEquals("CANCELLING", a.controller.snapshot().status());
        assertThrows(IllegalStateException.class, () -> submit(b, "b"));
        active.close();
        assertEquals("CANCELLED", terminal(a).status());
        submit(b, "b");
        assertEquals("SUCCEEDED", terminal(b).status());
        a.controller.close(); b.controller.close();
    }

    @Test void reconfigurationClosesAdmissionOnlyWhenIdle() throws Exception {
        var f = fixture(directory, Mono.never());
        var run = submit(f, "running");
        assertThrows(IllegalStateException.class, f.controller::closeIfIdle);
        assertEquals("RUNNING", f.controller.snapshot().status());
        f.controller.cancel(run.runId()); terminal(f);
        f.controller.closeIfIdle();
        assertThrows(IllegalStateException.class, () -> submit(f, "next"));
    }

    @Test void twoSessionsEachExecuteOneHundredRequestsWithoutCrossTalk() throws Exception {
        AtomicInteger ac = new AtomicInteger(); AtomicInteger bc = new AtomicInteger();
        var a = fixture(directory.resolve("a"), Mono.fromRunnable(ac::incrementAndGet));
        var b = fixture(directory.resolve("b"), Mono.fromRunnable(bc::incrementAndGet));
        for (int i = 0; i < 100; i++) {
            submit(a, "request-" + i); submit(b, "request-" + i);
            terminal(a); terminal(b);
        }
        assertEquals(100, ac.get()); assertEquals(100, bc.get());
        a.controller.close(); b.controller.close();
    }
}

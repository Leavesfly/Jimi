package io.leavesfly.jimi.app;

import io.leavesfly.jimi.core.engine.JimiRuntime;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionResources;
import io.leavesfly.jimi.tool.core.BashTool;
import io.leavesfly.jimi.wire.SessionWire;
import io.leavesfly.jimi.wire.message.SessionEvent;
import io.leavesfly.jimi.wire.message.ToolOutputDelta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionResourcesTest {
    @TempDir Path directory;

    @Test @DisabledOnOs(OS.WINDOWS)
    void shellUsesSessionDirectoryAndStreamsOwnedOutput() throws Exception {
        JimiRuntime runtime = new JimiRuntime();
        runtime.setSession(Session.builder().id("shell-test").workDir(directory).build());
        SessionWire wire = new SessionWire("shell-test");
        wire.beginRun("run-test"); runtime.setWire(wire);
        List<SessionEvent> events = new CopyOnWriteArrayList<>();
        var listener = wire.asFlux().ofType(SessionEvent.class).subscribe(events::add);
        BashTool tool = new BashTool(); tool.setRuntime(runtime);
        var result = tool.execute(new BashTool.Params("pwd; printf 'stderr-test\\n' >&2", 5))
                .contextWrite(c -> c.put("toolCallId", "tool-test")).block(Duration.ofSeconds(8));
        assertTrue(result.isOk());
        assertTrue(result.getOutput().contains(directory.toRealPath().toString()));
        assertTrue(result.getOutput().contains("stderr-test"));
        assertTrue(events.stream().anyMatch(e -> e.payload() instanceof ToolOutputDelta delta
                && "tool-test".equals(delta.toolCallId()) && "run-test".equals(e.runId())));
        runtime.getResources().awaitProcesses().block(Duration.ofSeconds(6));
        listener.dispose(); runtime.getResources().close();
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void cancellingTrackedProcessTerminatesProcessTree() throws Exception {
        SessionResources resources = new SessionResources();
        Process process = new ProcessBuilder("/bin/bash", "-c", "sleep 30 & wait").start();
        resources.track(process);
        try {
            resources.cancel();
            resources.awaitProcesses().block(Duration.ofSeconds(6));
            assertFalse(process.isAlive());
            assertThrows(IllegalStateException.class, () -> resources.enterExecution(() -> { }));
        } finally { resources.close(); SessionResources.terminate(process); }
    }

    @Test void modelConcurrencyPermitsAreReleasedWhenStreamsAreCancelled() throws Exception {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch secondWave = new CountDownLatch(8);
        var provider = org.mockito.Mockito.mock(io.leavesfly.jimi.llm.ChatProvider.class);
        org.mockito.Mockito.when(provider.generateStream(null, List.of(), List.of())).thenReturn(
                reactor.core.publisher.Flux.<io.leavesfly.jimi.llm.ChatCompletionChunk>never().doOnSubscribe(subscription -> {
                    if (count.incrementAndGet() > 8) secondWave.countDown();
                }));
        var limited = new io.leavesfly.jimi.llm.LimitedChatProvider(provider);
        List<reactor.core.Disposable> streams = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 16; i++) streams.add(limited.generateStream(null, List.of(), List.of()).subscribe());
            assertEquals(8, count.get());
            streams.subList(0, 8).forEach(reactor.core.Disposable::dispose);
            assertTrue(secondWave.await(3, TimeUnit.SECONDS));
            assertEquals(16, count.get());
        } finally { streams.forEach(reactor.core.Disposable::dispose); }
    }

    @Test void approvalRejectsFileChangedAfterPreview() throws Exception {
        Path file = directory.resolve("edited.txt");
        java.nio.file.Files.writeString(file, "before");
        var approval = new io.leavesfly.jimi.core.approval.Approval(false);
        var gate = new io.leavesfly.jimi.core.permission.PermissionGate(
                io.leavesfly.jimi.core.permission.PermissionPolicy.from(null, false), approval, null, directory);
        var listener = approval.asFlux().subscribe(request -> {
            try { java.nio.file.Files.writeString(file, "external edit"); }
            catch (java.io.IOException e) { throw new RuntimeException(e); }
            request.resolve(io.leavesfly.jimi.core.approval.ApprovalResponse.APPROVE);
        });
        try {
            var outcome = gate.check(new io.leavesfly.jimi.core.permission.ToolInvocation("WriteFile",
                    io.leavesfly.jimi.core.permission.ToolRisk.WRITE, List.of(file.toString()), () -> "preview"), "tool")
                    .block(Duration.ofSeconds(5));
            assertFalse(outcome.isAllowed());
            assertTrue(outcome.reason().contains("预览已失效"));
        } finally { listener.dispose(); }
    }

    @Test void childEventsKeepOriginalRunAcrossNextRun() {
        SessionWire parent = new SessionWire("session");
        List<SessionEvent> events = new CopyOnWriteArrayList<>();
        var listener = parent.asFlux().ofType(SessionEvent.class).subscribe(events::add);
        parent.beginRun("first");
        SessionWire child = parent.child();
        parent.beginRun("second");
        child.send(new ToolOutputDelta("tool", "first child output"));
        parent.send(new ToolOutputDelta("tool", "second output"));
        assertEquals("first", events.get(0).runId());
        assertEquals("second", events.get(1).runId());
        assertEquals("main", events.get(0).parentExecutionId());
        assertTrue(events.get(1).sequence() > events.get(0).sequence());
        child.complete();
        parent.send(new ToolOutputDelta("tool", "still open"));
        assertEquals(3, events.size());
        listener.dispose(); parent.complete();
    }
}

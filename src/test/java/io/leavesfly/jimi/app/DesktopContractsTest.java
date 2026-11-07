package io.leavesfly.jimi.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.JimiApplication;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.JimiFactory;
import io.leavesfly.jimi.core.checkpoint.CheckpointManager;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionManager;
import io.leavesfly.jimi.llm.message.Message;
import io.leavesfly.jimi.loop.WorktreeManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DesktopContractsTest {
    @TempDir Path directory;

    @Test void optionsDefaultToCliAndValidateMutuallyExclusiveFlags() {
        var options = new LaunchOptions();
        assertEquals(LaunchOptions.Ui.cli, options.ui);
        new CommandLine(options).parseArgs();
        assertEquals(LaunchOptions.Ui.cli, options.ui);
        new CommandLine(options).parseArgs("-c", "草稿", "-w", directory.toString());
        assertEquals(LaunchOptions.Ui.cli, options.ui);
        assertEquals("草稿", options.command);
        assertFalse(options.trusted);
        var cli = new LaunchOptions();
        new CommandLine(cli).parseArgs("--ui", "cli", "-c", "执行任务");
        assertEquals(LaunchOptions.Ui.cli, cli.ui);
        assertEquals("执行任务", cli.command);
        var desktop = new LaunchOptions();
        new CommandLine(desktop).parseArgs("--ui", "desktop");
        assertEquals(LaunchOptions.Ui.desktop, desktop.ui);
        assertEquals(2, JimiApplication.launch("--ui", "invalid"));
        assertEquals(2, JimiApplication.launch("--session", "x", "-C"));
        assertEquals(0, JimiApplication.launch("--help"));
        assertEquals(0, JimiApplication.launch("--version"));
    }

    @Test void transactionLocksSerializeSeparateManagersWithoutLosingSessions() throws Exception {
        String previous = System.getProperty("user.home");
        System.setProperty("user.home", directory.toString());
        var pool = Executors.newFixedThreadPool(4);
        try {
            ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Session>>();
            for (int i = 0; i < 30; i++) {
                futures.add(pool.submit(() -> new SessionManager(mapper).createSession(directory)));
            }
            for (var future : futures) assertNotNull(future.get(10, TimeUnit.SECONDS));
            assertEquals(30, new SessionManager(mapper).listSessions(directory).size());
        } finally {
            pool.shutdownNow();
            System.setProperty("user.home", previous);
        }
    }

    @Test void historyPaginationSkipsMetadataAndMalformedTailWithoutOpeningEngine() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        SessionManager sessions = mock(SessionManager.class);
        JimiFactory factory = mock(JimiFactory.class);
        Session session = session();
        when(sessions.listSessions(null)).thenReturn(List.of(session));
        Files.writeString(session.getHistoryFile(), mapper.writeValueAsString(Message.user("第一条")) + "\n"
                + "{\"role\":\"_usage\",\"total\":10}\n"
                + mapper.writeValueAsString(Message.user("第二条")) + "\n{broken");
        var app = new JimiApplicationService(sessions, factory, mock(WorktreeManager.class), mapper, new JimiConfig());
        var first = app.readHistory(session.getId(), 0, 1).block(Duration.ofSeconds(3));
        assertEquals("第一条", first.entries().get(0).text());
        assertTrue(first.hasMore());
        var second = app.readHistory(session.getId(), first.nextOffset(), 1).block(Duration.ofSeconds(3));
        assertEquals("第二条", second.entries().get(0).text());
        assertFalse(second.hasMore());
        // 尾部分页：直接取最近一条，并给出更早历史的起始偏移。
        var tail = app.readHistoryTail(session.getId(), 1).block(Duration.ofSeconds(3));
        assertEquals("第二条", tail.entries().get(0).text());
        assertTrue(tail.hasMore());
        assertEquals(1, tail.nextOffset());
        var full = app.readHistoryTail(session.getId(), 10).block(Duration.ofSeconds(3));
        assertEquals(2, full.entries().size());
        assertFalse(full.hasMore());
        verifyNoInteractions(factory);
    }

    @Test void nonGitRollbackDetectsExternalChangesAndRetainsUserContent() throws Exception {
        Session session = session();
        JimiConfig config = new JimiConfig();
        SessionHandle handle = mock(SessionHandle.class);
        when(handle.session()).thenReturn(session);
        when(handle.id()).thenReturn(session.getId());
        when(handle.snapshot()).thenReturn(new SessionHandle.Snapshot(session.getId(), "test",
                new RunSnapshot(null, null, "IDLE", null, null, null), "", List.of(), List.of(), 0));
        Path file = directory.resolve("untracked.txt");
        Files.writeString(file, "before");
        CheckpointManager manager = new CheckpointManager(directory, session.getId(), config.getCheckpoint());
        var checkpoint = manager.capture("WriteFile", List.of(file.toString())).orElseThrow();
        Files.writeString(file, "agent");
        ChangeService changes = new ChangeService(config);
        var preview = changes.preview(handle).block(Duration.ofSeconds(5));
        Files.writeString(file, "user edits");
        assertThrows(IllegalStateException.class, () -> changes.restore(handle, checkpoint.id(), preview.fingerprint()).block(Duration.ofSeconds(5)));
        assertEquals("user edits", Files.readString(file));
        var refreshed = changes.preview(handle).block(Duration.ofSeconds(5));
        assertTrue(changes.restore(handle, checkpoint.id(), refreshed.fingerprint()).block(Duration.ofSeconds(5)).success());
        assertEquals("before", Files.readString(file));
    }

    private Session session() {
        String id = UUID.randomUUID().toString();
        return Session.builder().id(id).workDir(directory).historyFile(directory.resolve(id + ".jsonl")).build();
    }
}

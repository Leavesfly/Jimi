package io.leavesfly.jimi.app;

import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.checkpoint.Checkpoint;
import io.leavesfly.jimi.core.checkpoint.CheckpointManager;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 只读变更查看与显式回滚，不自动提交、合并或删除工作树。
 */
@Service
public final class ChangeService {
    public record Preview(String diff, String fingerprint, List<Checkpoint> checkpoints) {
    }

    private final JimiConfig config;

    public ChangeService(JimiConfig config) {
        this.config = config;
    }

    public Mono<Preview> preview(SessionHandle handle) {
        return Mono.fromCallable(() -> inspect(handle)).subscribeOn(Schedulers.boundedElastic());
    }

    private CheckpointManager checkpoints(SessionHandle handle) {
        return new CheckpointManager(handle.session().getWorkDir(), handle.id(), config.getCheckpoint());
    }

    private Preview inspect(SessionHandle handle) throws Exception {
        Path dir = handle.session().getWorkDir();
        List<Checkpoint> records = checkpoints(handle).list();
        String diff;
        try {
            String status = git(dir, "status", "--short");
            diff = "工作区整体改动（可能包含任务之前的修改）\n" + status + "\n"
                    + git(dir, "diff", "--no-ext-diff", "--no-textconv", "HEAD", "--");
        } catch (java.io.IOException unavailable) {
            diff = "Git 不可用或当前目录不是 Git 仓库；以下仅列出 Jimi 已建立快照的文件。\n";
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(diff.getBytes(StandardCharsets.UTF_8));
        StringBuilder tracked = new StringBuilder("\n检查点涉及文件（回滚会校验当前完整内容）\n");
        var paths = new java.util.TreeSet<String>();
        records.forEach(c -> c.files().forEach(file -> paths.add(file.path())));
        for (String name : paths) {
            Path file = Path.of(name);
            tracked.append(name).append('\n');
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            if (!java.nio.file.Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                digest.update((byte) 0);
            } else {
                digest.update((byte) 1);
                digest.update(file.toRealPath().toString().getBytes(StandardCharsets.UTF_8));
                if (!java.nio.file.Files.isRegularFile(file))
                    throw new java.io.IOException("快照目标不再是普通文件: " + file);
                try (var input = java.nio.file.Files.newInputStream(file)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
                }
            }
        }
        return new Preview(diff + tracked, HexFormat.of().formatHex(digest.digest()), records);
    }

    public Mono<CheckpointManager.RestoreResult> restore(SessionHandle handle, int checkpointId, String expectedFingerprint) {
        return Mono.fromCallable(() -> {
            if (!handle.snapshot().run().terminal() && handle.snapshot().run().runId() != null)
                throw new IllegalStateException("任务运行中不能回滚");
            Path root = handle.session().getWorkDir().toRealPath();
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(root.toString().getBytes(StandardCharsets.UTF_8)));
            try (FileLease ignored = FileLease.acquire(Path.of(System.getProperty("user.home"), ".jimi", "locks", hash + ".workspace.lock"))) {
                if (!inspect(handle).fingerprint().equals(expectedFingerprint))
                    throw new IllegalStateException("预览后文件发生变化，请刷新并重新确认");
                return checkpoints(handle).restore(checkpointId);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private String git(Path directory, String... arguments) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try (var input = process.getInputStream()) {
                byte[] bytes = input.readNBytes(2_000_000);
                input.transferTo(java.io.OutputStream.nullOutputStream());
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        });
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IllegalStateException("Git 查询超时");
            String output = result.get(2, TimeUnit.SECONDS);
            if (process.exitValue() != 0) throw new java.io.IOException("Git 查询失败");
            return output;
        } finally {
            io.leavesfly.jimi.core.session.SessionResources.terminate(process);
        }
    }
}

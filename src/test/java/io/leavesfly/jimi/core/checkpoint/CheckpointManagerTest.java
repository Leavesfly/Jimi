package io.leavesfly.jimi.core.checkpoint;

import io.leavesfly.jimi.config.info.CheckpointConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查点与回滚单元测试
 * <p>
 * 回滚是"出事之后才会用到"的能力：一旦语义错了，用户是在最需要它的时刻才发现，
 * 因此这里逐条钉住语义边界——尤其是"新建文件的回滚是删除"和
 * "回滚一个检查点要连带其后的改动一起还原"这两条最容易想错的。
 */
class CheckpointManagerTest {

    @TempDir
    Path workDir;

    private CheckpointManager manager;

    @BeforeEach
    void setUp() {
        manager = new CheckpointManager(workDir, "test-session", new CheckpointConfig());
    }

    // ==================== 快照与还原 ====================

    @Test
    @DisplayName("还原已存在文件时写回改动前的内容")
    void restoreBringsBackPreviousContent() throws IOException {
        Path file = write("a.txt", "before");

        manager.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "after");

        CheckpointManager.RestoreResult result = manager.restore(1);

        assertTrue(result.success(), result.error());
        assertEquals("before", Files.readString(file));
        assertEquals(1, result.restoredFiles().size());
    }

    @Test
    @DisplayName("改动前不存在的文件，回滚时被删除而不是留下空文件")
    void restoreDeletesFilesThatDidNotExistBefore() throws IOException {
        Path file = workDir.resolve("new.txt");

        manager.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "created by agent");

        CheckpointManager.RestoreResult result = manager.restore(1);

        assertTrue(result.success(), result.error());
        assertFalse(Files.exists(file), "新建文件回滚后应被删除");
        assertEquals(1, result.deletedFiles().size());
    }

    @Test
    @DisplayName("回滚一个检查点会连带其后所有改动一起还原")
    void restoreAlsoRevertsLaterCheckpoints() throws IOException {
        Path first = write("first.txt", "v1");
        Path second = workDir.resolve("second.txt");

        // 第 1 次改动：改 first
        manager.capture("StrReplaceFile", List.of(first.toString()));
        Files.writeString(first, "v2");
        // 第 2 次改动：新建 second
        manager.capture("WriteFile", List.of(second.toString()));
        Files.writeString(second, "brand new");

        CheckpointManager.RestoreResult result = manager.restore(1);

        assertTrue(result.success(), result.error());
        assertEquals("v1", Files.readString(first), "第一次改动应被还原");
        assertFalse(Files.exists(second), "后续检查点新建的文件也应被清掉，否则留下中间态");
    }

    @Test
    @DisplayName("同一文件被反复改动时取最早的快照，而不是最近的那份")
    void restoreUsesEarliestSnapshotPerFile() throws IOException {
        Path file = write("a.txt", "v1");

        manager.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "v2");
        manager.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "v3");

        manager.restore(1);

        assertEquals("v1", Files.readString(file));
    }

    @Test
    @DisplayName("回滚自身也可被撤销")
    void restoreIsItselfReversible() throws IOException {
        Path file = write("a.txt", "before");

        manager.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "after");

        CheckpointManager.RestoreResult result = manager.restore(1);
        assertTrue(result.undoCheckpoint() > 0, "回滚前应自动留一个可撤销的检查点");

        manager.restore(result.undoCheckpoint());
        assertEquals("after", Files.readString(file), "撤销回滚后应回到回滚前的内容");
    }

    // ==================== 边界与失败处理 ====================

    @Test
    @DisplayName("没有任何检查点时回滚给出明确失败原因")
    void restoreWithoutCheckpointsFails() {
        CheckpointManager.RestoreResult result = manager.restore(1);

        assertFalse(result.success());
        assertTrue(result.error().contains("还没有任何检查点"), result.error());
    }

    @Test
    @DisplayName("编号超出范围时给出可用区间提示")
    void restoreWithUnknownIdReportsAvailableRange() throws IOException {
        Path file = write("a.txt", "x");
        manager.capture("WriteFile", List.of(file.toString()));

        CheckpointManager.RestoreResult result = manager.restore(99);

        assertFalse(result.success());
        assertTrue(result.error().contains("#1"), result.error());
    }

    @Test
    @DisplayName("关闭检查点后不再产生快照")
    void disabledConfigCapturesNothing() throws IOException {
        Path file = write("a.txt", "x");
        CheckpointManager disabled = new CheckpointManager(workDir, "off",
                CheckpointConfig.builder().enabled(false).maxCheckpoints(100).build());

        assertTrue(disabled.capture("WriteFile", List.of(file.toString())).isEmpty());
        assertTrue(disabled.list().isEmpty());
    }

    @Test
    @DisplayName("超过体积上限的文件不快照，避免把大文件反复拷进检查点")
    void oversizedFileIsSkipped() throws IOException {
        Path big = write("big.bin", "0123456789");
        CheckpointConfig tinyLimit = CheckpointConfig.builder()
                .enabled(true).maxCheckpoints(100).maxFileSizeBytes(4).build();
        CheckpointManager limited = new CheckpointManager(workDir, "limited", tinyLimit);

        assertTrue(limited.capture("WriteFile", List.of(big.toString())).isEmpty());
    }

    @Test
    @DisplayName("非路径参数被跳过，不会让整次快照失败")
    void nonPathTargetsAreIgnored() throws IOException {
        Path file = write("a.txt", "x");

        Optional<Checkpoint> checkpoint =
                manager.capture("WriteFile", List.of("   ", file.toString()));

        assertTrue(checkpoint.isPresent());
        assertEquals(1, checkpoint.get().files().size());
    }

    @Test
    @DisplayName("相对路径按工作目录解析")
    void relativeTargetsResolveAgainstWorkDir() throws IOException {
        write("nested/a.txt", "before");

        manager.capture("WriteFile", List.of("nested/a.txt"));
        Files.writeString(workDir.resolve("nested/a.txt"), "after");

        manager.restore(1);

        assertEquals("before", Files.readString(workDir.resolve("nested/a.txt")));
    }

    // ==================== 存储：去重与裁剪 ====================

    @Test
    @DisplayName("相同内容只落一份 blob")
    void identicalContentIsStoredOnce() throws IOException {
        Path a = write("a.txt", "same content");
        Path b = write("b.txt", "same content");

        manager.capture("WriteFile", List.of(a.toString(), b.toString()));

        assertEquals(1, countBlobs("test-session"));
    }

    @Test
    @DisplayName("超出上限时丢弃最旧的检查点并回收无引用的 blob")
    void pruneDropsOldestAndCollectsGarbage() throws IOException {
        CheckpointConfig keepTwo = CheckpointConfig.builder()
                .enabled(true).maxCheckpoints(2).maxFileSizeBytes(1024 * 1024).build();
        CheckpointManager limited = new CheckpointManager(workDir, "pruned", keepTwo);

        Path file = write("a.txt", "v1");
        limited.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "v2");
        limited.capture("WriteFile", List.of(file.toString()));
        Files.writeString(file, "v3");
        limited.capture("WriteFile", List.of(file.toString()));

        List<Checkpoint> retained = limited.list();
        assertEquals(2, retained.size());
        assertEquals(2, retained.get(0).id(), "应保留最近两个，序号连续递增不复用");
        assertEquals(3, retained.get(1).id());
        // v1 的 blob 已无引用，应被回收
        assertEquals(2, countBlobs("pruned"));
    }

    @Test
    @DisplayName("索引中的坏记录被跳过，不影响其余检查点可用")
    void malformedIndexLineIsSkipped() throws IOException {
        Path file = write("a.txt", "v1");
        manager.capture("WriteFile", List.of(file.toString()));

        Path index = workDir.resolve(".jimi/checkpoints/test-session/index.jsonl");
        Files.writeString(index, Files.readString(index) + "{not json}" + System.lineSeparator());

        assertEquals(1, manager.list().size());
    }

    // ==================== 辅助 ====================

    private Path write(String relative, String content) throws IOException {
        Path path = workDir.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
        return path;
    }

    private long countBlobs(String sessionId) throws IOException {
        Path blobDir = workDir.resolve(".jimi/checkpoints").resolve(sessionId).resolve("blobs");
        if (!Files.isDirectory(blobDir)) {
            return 0;
        }
        try (var blobs = Files.list(blobDir)) {
            return blobs.filter(Files::isRegularFile).count();
        }
    }
}

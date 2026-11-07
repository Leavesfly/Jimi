package io.leavesfly.jimi.core.checkpoint;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.info.CheckpointConfig;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 检查点管理器
 * <p>
 * 负责两件事：
 * <ul>
 *   <li>在文件写入类工具执行<b>之前</b>快照目标文件（{@link #capture}）</li>
 *   <li>把工作区回滚到某个检查点创建之前的状态（{@link #restore}）</li>
 * </ul>
 * <p>
 * 快照点之所以放在工具执行前而不是执行后：回滚需要的是"改之前长什么样"。
 * 执行后再记录只能得到改动结果，回滚时无从还原。
 * <p>
 * 只快照工具声明的目标文件，不做全仓库扫描——后者在大仓库上会让每次编辑都付出
 * 遍历成本，而绝大多数文件与本次改动无关。
 */
@Slf4j
public class CheckpointManager {

    /**
     * 检查点索引的默认序列化器
     * <p>
     * 刻意不复用 Spring 的全局 ObjectMapper：检查点索引是本地持久化格式，
     * 一旦跟随全局配置漂移（比如某天全局改了命名策略），已落盘的历史记录就读不回来了。
     * 这里只需要最朴素的映射，外加「忽略未知字段」以便将来给 Checkpoint 加字段时旧记录仍可读。
     */
    private static final ObjectMapper DEFAULT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final CheckpointStore store;
    private final CheckpointConfig config;
    private final Path workDir;

    public CheckpointManager(Path workDir, String sessionId, CheckpointConfig config) {
        this(workDir, sessionId, config, DEFAULT_MAPPER);
    }

    public CheckpointManager(Path workDir, String sessionId,
                             CheckpointConfig config, ObjectMapper objectMapper) {
        this.workDir = workDir;
        this.config = config != null ? config : new CheckpointConfig();
        this.store = new CheckpointStore(workDir, sessionId, objectMapper);
    }

    /**
     * 在改动前快照目标文件
     *
     * @param toolName   触发快照的工具名
     * @param rawTargets 工具声明的目标路径（可为相对路径）
     * @return 创建的检查点；未启用或无可快照目标时返回 empty
     */
    public Optional<Checkpoint> capture(String toolName, List<String> rawTargets) {
        if (!config.isEnabled() || rawTargets == null || rawTargets.isEmpty()) {
            return Optional.empty();
        }

        List<FileSnapshot> snapshots = new ArrayList<>();
        for (String rawTarget : rawTargets) {
            snapshotTarget(rawTarget).ifPresent(snapshots::add);
        }
        if (snapshots.isEmpty()) {
            return Optional.empty();
        }

        Checkpoint checkpoint = new Checkpoint(
                store.nextId(),
                System.currentTimeMillis(),
                toolName,
                buildSummary(toolName, snapshots),
                snapshots);

        try {
            store.append(checkpoint);
        } catch (IOException e) {
            // 快照失败不能拦下用户想要的编辑，但必须让日志足够显眼：
            // 静默失败会让用户在真正需要回滚时才发现没有检查点
            log.warn("Failed to persist checkpoint for tool {}, this edit will not be rewindable",
                    toolName, e);
            return Optional.empty();
        }

        int pruned = store.prune(config.getMaxCheckpoints());
        if (pruned > 0) {
            log.debug("Pruned {} old checkpoints", pruned);
        }
        log.debug("Captured checkpoint #{} for tool {} ({} files)",
                checkpoint.id(), toolName, snapshots.size());
        return Optional.of(checkpoint);
    }

    private Optional<FileSnapshot> snapshotTarget(String rawTarget) {
        if (rawTarget == null || rawTarget.isBlank()) {
            return Optional.empty();
        }

        Path path;
        try {
            path = resolve(rawTarget);
        } catch (Exception e) {
            log.debug("Skip checkpoint for non-path target: {}", rawTarget);
            return Optional.empty();
        }

        try {
            if (!Files.exists(path)) {
                return Optional.of(FileSnapshot.absent(path.toString()));
            }
            if (!Files.isRegularFile(path)) {
                return Optional.empty();
            }

            long size = Files.size(path);
            if (size > config.getMaxFileSizeBytes()) {
                log.warn("File {} ({} bytes) exceeds checkpoint size limit ({} bytes), "
                                + "changes to it will not be rewindable",
                        path, size, config.getMaxFileSizeBytes());
                return Optional.empty();
            }

            String blobId = store.storeBlob(Files.readAllBytes(path));
            return Optional.of(FileSnapshot.existing(path.toString(), blobId, size));
        } catch (IOException e) {
            log.warn("Failed to snapshot {} for checkpoint", path, e);
            return Optional.empty();
        }
    }

    /**
     * 列出全部检查点（按创建顺序）
     */
    public List<Checkpoint> list() {
        return store.list();
    }

    /**
     * 回滚到指定检查点<b>创建之前</b>的状态
     * <p>
     * 语义要点：不是只还原该检查点自己记录的文件，而是还原它<b>及其之后</b>所有
     * 检查点波及的文件。对每个文件取最早的那份快照——那才是这一段改动开始前的样子。
     * 若只还原单个检查点，后续检查点引入的新文件会被遗留下来，得到一个中间态。
     * <p>
     * 回滚前会先给当前状态打一个检查点，因此回滚本身也是可回滚的。
     *
     * @param checkpointId 目标检查点序号
     */
    public RestoreResult restore(int checkpointId) {
        List<Checkpoint> all = store.list();
        if (all.isEmpty()) {
            return RestoreResult.failed("当前会话还没有任何检查点");
        }

        List<Checkpoint> affected = all.stream()
                .filter(checkpoint -> checkpoint.id() >= checkpointId)
                .toList();
        if (affected.isEmpty() || all.stream().noneMatch(checkpoint -> checkpoint.id() == checkpointId)) {
            return RestoreResult.failed("找不到检查点 #" + checkpointId
                    + "（可用范围：#" + all.get(0).id() + " ~ #" + all.get(all.size() - 1).id() + "）");
        }

        // 每个文件取最早的快照：LinkedHashMap 的 putIfAbsent 天然实现"保留首次出现"
        Map<String, FileSnapshot> earliest = new LinkedHashMap<>();
        for (Checkpoint checkpoint : affected) {
            for (FileSnapshot snapshot : checkpoint.files()) {
                earliest.putIfAbsent(snapshot.path(), snapshot);
            }
        }

        // 先保存当前现场，让这次回滚可以被再次撤销
        Optional<Checkpoint> undo = capture("rewind", new ArrayList<>(earliest.keySet()));
        if (undo.isEmpty() || undo.get().files().size() != earliest.size()) {
            return RestoreResult.failed("无法为所有目标创建撤销快照，已中止回滚并保留当前文件");
        }

        List<String> restored = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        for (FileSnapshot snapshot : earliest.values()) {
            applySnapshot(snapshot, restored, deleted, failures);
        }

        return new RestoreResult(true, null, restored, deleted, failures,
                undo.map(Checkpoint::id).orElse(-1));
    }

    private void applySnapshot(FileSnapshot snapshot, List<String> restored,
                               List<String> deleted, List<String> failures) {
        Path path = Path.of(snapshot.path());
        try {
            if (!snapshot.existedBefore()) {
                // 改动前不存在 → 回滚就是删掉它
                if (Files.deleteIfExists(path)) {
                    deleted.add(displayPath(path));
                }
                return;
            }

            Optional<byte[]> content = store.readBlob(snapshot.blobId());
            if (content.isEmpty()) {
                failures.add(displayPath(path) + "（快照内容已丢失）");
                return;
            }

            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(path, content.get());
            restored.add(displayPath(path));
        } catch (IOException e) {
            log.warn("Failed to restore {}", path, e);
            failures.add(displayPath(path) + "（" + e.getMessage() + "）");
        }
    }

    private Path resolve(String rawTarget) {
        Path path = Path.of(rawTarget);
        return path.isAbsolute() ? path.normalize() : workDir.resolve(path).normalize();
    }

    /**
     * 展示相对路径，绝对路径在终端里又长又难对齐
     */
    public String displayPath(Path path) {
        try {
            return path.startsWith(workDir) ? workDir.relativize(path).toString() : path.toString();
        } catch (Exception e) {
            return path.toString();
        }
    }

    private String buildSummary(String toolName, List<FileSnapshot> snapshots) {
        if (snapshots.size() == 1) {
            FileSnapshot only = snapshots.get(0);
            String marker = only.existedBefore() ? "" : "（新建）";
            return toolName + " " + displayPath(Path.of(only.path())) + marker;
        }
        return toolName + " " + snapshots.size() + " 个文件";
    }

    /**
     * 回滚结果
     *
     * @param success        是否成功启动回滚
     * @param error          失败原因（success 为 false 时有值）
     * @param restoredFiles  已还原内容的文件
     * @param deletedFiles   因"改动前不存在"而被删除的文件
     * @param failures       未能处理的文件及原因
     * @param undoCheckpoint 回滚前自动创建的检查点序号，用于撤销本次回滚；-1 表示未创建
     */
    public record RestoreResult(boolean success,
                                String error,
                                List<String> restoredFiles,
                                List<String> deletedFiles,
                                List<String> failures,
                                int undoCheckpoint) {

        static RestoreResult failed(String error) {
            return new RestoreResult(false, error, List.of(), List.of(), List.of(), -1);
        }

        public int totalAffected() {
            return restoredFiles.size() + deletedFiles.size();
        }
    }
}

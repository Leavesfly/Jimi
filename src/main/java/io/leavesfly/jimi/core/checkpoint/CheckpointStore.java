package io.leavesfly.jimi.core.checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Stream;

/**
 * 检查点持久化
 * <p>
 * 目录结构（位于 {@code <workDir>/.jimi/checkpoints/<sessionId>/}）：
 * <pre>
 * index.jsonl        每行一个 Checkpoint 的 JSON
 * blobs/&lt;sha256&gt;     文件内容，按内容哈希去重
 * </pre>
 * 采用内容寻址而非「每个检查点一份完整拷贝」：同一文件被反复小改时，
 * 未变化的历史版本只存一份，磁盘占用与<b>不同内容的数量</b>成正比而非改动次数。
 * <p>
 * 索引用 append-only 的 JSONL：崩溃时最坏只丢最后一行，已写入的检查点仍可用；
 * 若用单个 JSON 数组，每次追加都要整文件重写，中途失败会毁掉全部历史。
 */
@Slf4j
public class CheckpointStore {

    private static final String INDEX_FILE = "index.jsonl";
    private static final String BLOB_DIR = "blobs";

    private final Path root;
    private final ObjectMapper objectMapper;

    public CheckpointStore(Path workDir, String sessionId, ObjectMapper objectMapper) {
        this.root = workDir.resolve(".jimi").resolve("checkpoints")
                .resolve(sessionId != null ? sessionId : "default");
        this.objectMapper = objectMapper;
    }

    /**
     * 存入文件内容并返回内容哈希；内容已存在时不重复写盘
     */
    public String storeBlob(byte[] content) throws IOException {
        String blobId = sha256(content);
        Path blobPath = blobPath(blobId);
        if (Files.exists(blobPath)) {
            return blobId;
        }
        Files.createDirectories(blobPath.getParent());
        // 先写临时文件再原子移动：避免读到只写了一半的 blob
        Path temp = blobPath.resolveSibling(blobId + ".tmp");
        Files.write(temp, content);
        try {
            Files.move(temp, blobPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // 并发场景下另一个写入者可能已抢先落盘，此时目标已存在即视为成功
            Files.deleteIfExists(temp);
            if (!Files.exists(blobPath)) {
                throw e;
            }
        }
        return blobId;
    }

    /**
     * 读取 blob 内容
     */
    public Optional<byte[]> readBlob(String blobId) {
        if (blobId == null) {
            return Optional.empty();
        }
        Path blobPath = blobPath(blobId);
        if (!Files.isRegularFile(blobPath)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(blobPath));
        } catch (IOException e) {
            log.warn("Failed to read checkpoint blob {}", blobId, e);
            return Optional.empty();
        }
    }

    /**
     * 追加一个检查点到索引
     */
    public void append(Checkpoint checkpoint) throws IOException {
        Files.createDirectories(root);
        String line = objectMapper.writeValueAsString(checkpoint) + System.lineSeparator();
        Files.writeString(root.resolve(INDEX_FILE), line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * 按创建顺序读出全部检查点
     * <p>
     * 单行解析失败时跳过该行而不是整体失败：一条坏记录不应该让整个回滚历史不可用。
     */
    public List<Checkpoint> list() {
        Path index = root.resolve(INDEX_FILE);
        if (!Files.isRegularFile(index)) {
            return List.of();
        }

        List<Checkpoint> checkpoints = new ArrayList<>();
        try (Stream<String> lines = Files.lines(index, StandardCharsets.UTF_8)) {
            lines.filter(line -> !line.isBlank()).forEach(line -> {
                try {
                    checkpoints.add(objectMapper.readValue(line, Checkpoint.class));
                } catch (Exception e) {
                    log.warn("Skipping malformed checkpoint record: {}", truncate(line), e);
                }
            });
        } catch (IOException e) {
            log.warn("Failed to read checkpoint index at {}", index, e);
            return List.of();
        }
        return checkpoints;
    }

    /**
     * 下一个检查点序号
     */
    public int nextId() {
        List<Checkpoint> existing = list();
        return existing.isEmpty() ? 1 : existing.get(existing.size() - 1).id() + 1;
    }

    /**
     * 裁剪历史，只保留最近 {@code maxCheckpoints} 个，并清理不再被引用的 blob
     *
     * @return 被丢弃的检查点数量
     */
    public int prune(int maxCheckpoints) {
        if (maxCheckpoints <= 0) {
            return 0;
        }
        List<Checkpoint> all = list();
        if (all.size() <= maxCheckpoints) {
            return 0;
        }

        List<Checkpoint> retained = all.subList(all.size() - maxCheckpoints, all.size());
        try {
            rewriteIndex(retained);
            collectGarbageBlobs(retained);
        } catch (IOException e) {
            log.warn("Failed to prune checkpoint history", e);
            return 0;
        }
        return all.size() - retained.size();
    }

    /**
     * 重写索引文件
     * <p>
     * 先写临时文件再原子替换：直接截断原文件时若中途失败，会连保留部分一起丢掉。
     */
    private void rewriteIndex(List<Checkpoint> retained) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Checkpoint checkpoint : retained) {
            sb.append(objectMapper.writeValueAsString(checkpoint)).append(System.lineSeparator());
        }
        Path index = root.resolve(INDEX_FILE);
        Path temp = root.resolve(INDEX_FILE + ".tmp");
        Files.writeString(temp, sb.toString(), StandardCharsets.UTF_8);
        Files.move(temp, index, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * 删除已无检查点引用的 blob
     */
    private void collectGarbageBlobs(List<Checkpoint> retained) throws IOException {
        Path blobDir = root.resolve(BLOB_DIR);
        if (!Files.isDirectory(blobDir)) {
            return;
        }

        Set<String> reachable = new HashSet<>();
        for (Checkpoint checkpoint : retained) {
            for (FileSnapshot snapshot : checkpoint.files()) {
                if (snapshot.blobId() != null) {
                    reachable.add(snapshot.blobId());
                }
            }
        }

        try (Stream<Path> blobs = Files.list(blobDir)) {
            blobs.filter(Files::isRegularFile)
                    .filter(blob -> !reachable.contains(blob.getFileName().toString()))
                    .forEach(blob -> {
                        try {
                            Files.delete(blob);
                        } catch (IOException e) {
                            log.debug("Failed to delete orphan blob {}", blob, e);
                        }
                    });
        }
    }

    public Path getRoot() {
        return root;
    }

    private Path blobPath(String blobId) {
        return root.resolve(BLOB_DIR).resolve(blobId);
    }

    private static String sha256(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制要求提供的算法，走到这里说明运行环境已不可信
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String truncate(String line) {
        return line.length() <= 120 ? line : line.substring(0, 120) + "...";
    }
}

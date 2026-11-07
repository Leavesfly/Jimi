package io.leavesfly.jimi.core.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话管理服务
 * 负责创建、恢复和管理会话
 */
@Slf4j
@Service
public class SessionManager {

    private static final String METADATA_FILE = "metadata.json";
    private final ObjectMapper objectMapper;

    /**
     * AGENTS.md 内容缓存（按工作目录缓存）
     * Key: 工作目录绝对路径
     * Value: AGENTS.md 内容
     */
    private final Map<String, String> agentsMdCache = new ConcurrentHashMap<>();

    public SessionManager(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 创建新会话
     */
    public synchronized Session createSession(Path workDir) {
        try (var lease = io.leavesfly.jimi.app.FileLease.await(getMetadataPath().resolveSibling("metadata.lock"))) {
            return createSessionLocked(workDir.toRealPath());
        } catch (IOException e) {
            throw new IllegalStateException("无法创建会话", e);
        }
    }

    private Session createSessionLocked(Path workDir) {
        log.debug("Creating new session for work directory: {}", workDir);

        Metadata metadata = loadMetadata();
        WorkDirMetadata workDirMeta = findOrCreateWorkDirMetadata(metadata, workDir);

        String sessionId = UUID.randomUUID().toString();
        Path historyFile = workDirMeta.getSessionsDir().resolve(sessionId + ".jsonl");

        try {
            Files.createDirectories(historyFile.getParent());
            Files.createFile(historyFile);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create history file: " + historyFile, e);
        }

        workDirMeta.setLastSessionId(sessionId);
        workDirMeta.getSessionIds().add(sessionId);
        saveMetadata(metadata);

        // 预加载 AGENTS.md 到缓存
        loadAgentsMd(workDir);

        return Session.builder()
                .id(sessionId)
                .workDir(workDir.toAbsolutePath())
                .historyFile(historyFile)
                .build();
    }

    /**
     * 继续上次会话
     */
    public Optional<Session> continueSession(Path workDir) {
        log.debug("Continuing session for work directory: {}", workDir);

        Metadata metadata = loadMetadata();
        Optional<WorkDirMetadata> workDirMeta = findWorkDirMetadata(metadata, workDir);

        if (workDirMeta.isEmpty()) {
            log.debug("Work directory never been used");
            return Optional.empty();
        }

        String lastSessionId = workDirMeta.get().getLastSessionId();
        if (lastSessionId == null) {
            log.debug("Work directory never had a session");
            return Optional.empty();
        }

        Path historyFile = workDirMeta.get().getSessionsDir().resolve(lastSessionId + ".jsonl");

        return Optional.of(Session.builder()
                .id(lastSessionId)
                .workDir(workDir.toAbsolutePath())
                .historyFile(historyFile)
                .build());
    }

    /**
     * 列出已有会话，不创建引擎，也不执行项目扩展。
     */
    public List<Session> listSessions(Path workDir) {
        List<Session> result = new ArrayList<>();
        for (WorkDirMetadata dir : loadMetadata().getWorkDirs()) {
            if (workDir != null && !canonical(Path.of(dir.getPath())).equals(canonical(workDir))) continue;
            for (String id : dir.getSessionIds()) {
                if (!id.matches("[a-zA-Z0-9-]+")) continue;
                result.add(Session.builder().id(id).workDir(Path.of(dir.getPath()))
                        .historyFile(dir.getSessionsDir().resolve(id + ".jsonl")).build());
            }
        }
        java.util.Collections.reverse(result);
        return result;
    }

    public Optional<Session> resumeSession(Path workDir, String sessionId) {
        return listSessions(workDir).stream().filter(s -> s.getId().equals(sessionId)).findFirst();
    }

    /**
     * 删除会话：物理删除历史及同名前缀辅助文件（运行记录、视图投影、轮转归档、锁等），并从索引移除。
     *
     * @return 是否找到并删除了该会话
     */
    public synchronized boolean deleteSession(String sessionId) {
        try (var lease = io.leavesfly.jimi.app.FileLease.await(getMetadataPath().resolveSibling("metadata.lock"))) {
            Metadata metadata = loadMetadata();
            for (WorkDirMetadata dir : metadata.getWorkDirs()) {
                if (!dir.getSessionIds().remove(sessionId)) continue;
                if (sessionId.equals(dir.getLastSessionId()))
                    dir.setLastSessionId(dir.getSessionIds().isEmpty() ? null
                            : dir.getSessionIds().get(dir.getSessionIds().size() - 1));
                Path sessionsDir = dir.getSessionsDir();
                // 历史 {id}.jsonl、轮转归档 {id}.jsonl.N、{id}.session.json、{id}.runs.jsonl、{id}.view.json 等。
                try (var paths = Files.list(sessionsDir)) {
                    for (Path file : paths.filter(p -> p.getFileName().toString().startsWith(sessionId + ".")).toList())
                        Files.deleteIfExists(file);
                } catch (IOException e) {
                    throw new IllegalStateException("无法删除会话文件: " + sessionsDir, e);
                }
                saveMetadata(metadata);
                return true;
            }
            return false;
        } catch (IOException e) {
            throw new IllegalStateException("无法删除会话", e);
        }
    }

    private Metadata loadMetadata() {
        Path metadataPath = getMetadataPath();
        if (Files.exists(metadataPath)) {
            try (var in = Files.newInputStream(metadataPath)) {
                return objectMapper.readValue(in, Metadata.class);
            } catch (IOException e) {
                throw new IllegalStateException("会话索引损坏，保留原文件: " + metadataPath, e);
            }
        }
        return new Metadata();
    }

    private void saveMetadata(Metadata metadata) {
        Path metadataPath = getMetadataPath();
        try {
            Files.createDirectories(metadataPath.getParent());
            Path temp = Files.createTempFile(metadataPath.getParent(), "metadata-", ".tmp");
            try {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), metadata);
                Files.move(temp, metadataPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法保存会话索引: " + metadataPath, e);
        }
    }

    private Path getMetadataPath() {
        String userHome = System.getProperty("user.home");
        return Paths.get(userHome, ".jimi", METADATA_FILE);
    }

    private WorkDirMetadata findOrCreateWorkDirMetadata(Metadata metadata, Path workDir) {
        String workDirStr = workDir.toAbsolutePath().toString();
        return findWorkDirMetadata(metadata, workDir)
                .orElseGet(() -> {
                    WorkDirMetadata newMeta = WorkDirMetadata.builder()
                            .path(workDirStr)
                            .workspaceId(workspaceId(workDirStr))
                            .sessionIds(new ArrayList<>())
                            .build();
                    metadata.getWorkDirs().add(newMeta);
                    return newMeta;
                });
    }

    private static String workspaceId(String path) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(path.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path canonical(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private Optional<WorkDirMetadata> findWorkDirMetadata(Metadata metadata, Path workDir) {
        Path canonicalDir = canonical(workDir);
        return metadata.getWorkDirs().stream()
                .filter(wd -> canonical(Path.of(wd.getPath())).equals(canonicalDir))
                .findFirst();
    }

    /**
     * 加载并缓存 AGENTS.md 内容
     *
     * @param workDir 工作目录
     * @return AGENTS.md 内容，如果不存在则返回空字符串
     */
    public String loadAgentsMd(Path workDir) {
        String workDirKey = workDir.toAbsolutePath().toString();

        // 检查缓存
        return agentsMdCache.computeIfAbsent(workDirKey, key -> {
            Path agentsPath = workDir.resolve("AGENTS.md");
            Path agentsPathLower = workDir.resolve("agents.md");

            try {
                if (Files.isRegularFile(agentsPath)) {
                    String content = Files.readString(agentsPath).trim();
                    log.debug("Loaded and cached AGENTS.md from {}", agentsPath);
                    return content;
                } else if (Files.isRegularFile(agentsPathLower)) {
                    String content = Files.readString(agentsPathLower).trim();
                    log.debug("Loaded and cached agents.md from {}", agentsPathLower);
                    return content;
                }
            } catch (IOException e) {
                log.warn("Failed to read AGENTS.md from work dir: {}", workDir, e);
            }

            return "";
        });
    }

    /**
     * 清除 AGENTS.md 缓存
     * 用于 AGENTS.md 文件更新后重新加载
     */
    public void clearAgentsMdCache() {
        int count = agentsMdCache.size();
        agentsMdCache.clear();
        log.info("Cleared AGENTS.md cache: {} entries", count);
    }

    /**
     * 清除指定工作目录的 AGENTS.md 缓存
     */
    public void clearAgentsMdCache(Path workDir) {
        String workDirKey = workDir.toAbsolutePath().toString();
        String removed = agentsMdCache.remove(workDirKey);
        if (removed != null) {
            log.debug("Cleared AGENTS.md cache for {}", workDir);
        }
    }

    /**
     * 元数据容器
     */
    @lombok.Data
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    static class Metadata {
        @com.fasterxml.jackson.annotation.JsonProperty("work_dirs")
        private List<WorkDirMetadata> workDirs = new ArrayList<>();
    }
}

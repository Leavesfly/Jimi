package io.leavesfly.jimi.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.JimiFactory;
import io.leavesfly.jimi.core.session.Session;
import io.leavesfly.jimi.core.session.SessionManager;
import io.leavesfly.jimi.llm.message.Message;
import io.leavesfly.jimi.loop.WorktreeManager;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CLI 与桌面共用的应用服务；UI 不直接创建引擎、读写历史或加载插件。
 */
@Service
public class JimiApplicationService {
    public record OpenSessionRequest(Path workDir, String sessionId, boolean continueLast,
                                     String model, Path agentFile, boolean yolo,
                                     List<Path> mcpConfigs, boolean trusted, boolean worktree) {
    }

    public record SessionInfo(String id, String title, String project, String executionDir, boolean archived,
                              long modified) {
        @Override
        public String toString() {
            return title + " · " + Path.of(project).getFileName();
        }
    }

    public record SessionMetadata(int schemaVersion, String title, String project, String executionDir,
                                  String model, String agentFile, boolean archived, String isolationMode,
                                  String baseCommit, String branch, String configVersion, List<String> mcpConfigs,
                                  boolean yolo) {
        public SessionMetadata {
            mcpConfigs = mcpConfigs == null ? List.of() : List.copyOf(mcpConfigs);
        }

        public SessionMetadata(int schemaVersion, String title, String project, String executionDir,
                               String model, String agentFile, boolean archived) {
            this(schemaVersion, title, project, executionDir, model, agentFile, archived, "directory", null, null, null, List.of(), false);
        }

        SessionMetadata versioned(String version) {
            return new SessionMetadata(schemaVersion, title, project, executionDir, model, agentFile, archived,
                    isolationMode, baseCommit, branch, version, mcpConfigs, yolo);
        }

        SessionMetadata renamed(String value, boolean archive) {
            return new SessionMetadata(schemaVersion, value, project, executionDir, model, agentFile, archive,
                    isolationMode, baseCommit, branch, configVersion, mcpConfigs, yolo);
        }

        SessionMetadata configured(String value, Path agent) {
            return new SessionMetadata(schemaVersion, title, project, executionDir, value, agent == null ? null : agent.toString(), archived,
                    isolationMode, baseCommit, branch, configVersion, mcpConfigs, yolo);
        }
    }

    public record HistoryEntry(String role, String text) {
    }

    public record HistoryPage(List<HistoryEntry> entries, int nextOffset, boolean hasMore) {
    }

    private final SessionManager sessions;
    private final JimiFactory factory;
    private final WorktreeManager worktrees;
    private final ObjectMapper mapper;
    private final JimiConfig config;
    private final Map<String, SessionHandle> open = new ConcurrentHashMap<>();
    private volatile boolean closing;

    public JimiApplicationService(SessionManager sessions, JimiFactory factory, WorktreeManager worktrees,
                                  ObjectMapper mapper, JimiConfig config) {
        this.sessions = sessions;
        this.factory = factory;
        this.worktrees = worktrees;
        this.mapper = mapper;
        this.config = config;
    }

    public List<String> modelNames() {
        return List.copyOf(config.getModels().keySet());
    }

    public List<SessionHandle> openedSessions() {
        return List.copyOf(open.values());
    }

    public Optional<SessionHandle> opened(String id) {
        return Optional.ofNullable(open.get(id));
    }

    public Mono<SessionHandle> openSession(OpenSessionRequest request) {
        return Mono.fromCallable(() -> openBlocking(request)).subscribeOn(Schedulers.boundedElastic());
    }

    private synchronized SessionHandle openBlocking(OpenSessionRequest request) throws Exception {
        if (closing) throw new IllegalStateException("应用正在退出");
        if (!request.trusted()) throw new IllegalStateException("PROJECT_NOT_TRUSTED");
        Path root = request.workDir().toRealPath();
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("工作目录不存在");
        Session session = request.sessionId() != null
                ? sessions.resumeSession(root, request.sessionId()).orElseThrow(() -> new IllegalArgumentException("找不到指定会话"))
                : request.continueLast()
                ? sessions.continueSession(root).orElseThrow(() -> new IllegalArgumentException("没有可继续的会话"))
                : sessions.createSession(root);
        SessionHandle existing = open.get(session.getId());
        if (existing != null) return existing;
        FileLease lease = FileLease.acquire(session.getHistoryFile().resolveSibling(session.getId() + ".lock"));
        io.leavesfly.jimi.core.JimiEngine engine = null;
        try {
            SessionMetadata metadata = readMetadata(session);
            String model = request.model() != null ? request.model() : metadata.model();
            Path agent = request.agentFile() != null ? request.agentFile()
                    : metadata.agentFile() == null ? null : Path.of(metadata.agentFile());
            Path execution = Path.of(metadata.executionDir()).toRealPath();
            if (request.worktree()) {
                if (request.sessionId() != null || request.continueLast())
                    throw new IllegalArgumentException("仅新会话可创建 Worktree");
                execution = worktrees.createWorktree(session.getId(), root).toRealPath();
            }
            session.setWorkDir(execution);
            List<Path> mcp = request.mcpConfigs() != null && !request.mcpConfigs().isEmpty() ? List.copyOf(request.mcpConfigs())
                    : metadata.mcpConfigs().stream().map(Path::of).toList();
            String baseCommit = request.worktree() ? worktrees.getHeadCommit(execution) : metadata.baseCommit();
            String branch = request.worktree() ? worktrees.getBranchName(execution) : metadata.branch();
            metadata = new SessionMetadata(1, metadata.title(), root.toString(), execution.toString(),
                    model, agent == null ? null : agent.toString(), false,
                    request.worktree() ? "worktree" : metadata.isolationMode(), baseCommit, branch,
                    metadata.configVersion(), mcp.stream().map(Path::toString).toList(), request.yolo());
            saveMetadata(session, metadata);
            engine = factory.createEngine().session(session).model(model).agentSpec(agent)
                    .yolo(request.yolo()).mcpConfigs(mcp).build().block();
            if (engine == null) throw new IllegalStateException("引擎初始化失败");
            metadata = metadata.versioned(engine.getRuntime().getWorkspace().version());
            saveMetadata(session, metadata);
            SessionHandle handle = new SessionHandle(engine, sessions, lease, metadata.title());
            open.put(session.getId(), handle);
            // 会话标题：取首次用户输入的前 10 个字符，仅覆盖默认占位标题。
            handle.onUserInput(text -> autoTitle(session, handle, text));
            return handle;
        } catch (Exception e) {
            if (engine != null) {
                engine.close();
                engine.getRuntime().getResources().close();
            }
            lease.close();
            throw e;
        }
    }

    public Mono<List<SessionInfo>> listSessions(String query, boolean includeArchived) {
        return Mono.fromCallable(() -> {
            List<SessionInfo> result = new ArrayList<>();
            for (Session session : sessions.listSessions(null)) {
                SessionMetadata metadata = readMetadata(session);
                if (!includeArchived && metadata.archived()) continue;
                if (query != null && !query.isBlank() && !metadata.title().toLowerCase(Locale.ROOT)
                        .contains(query.toLowerCase(Locale.ROOT))) continue;
                long modified = 0;
                try {
                    modified = Files.getLastModifiedTime(session.getHistoryFile()).toMillis();
                } catch (Exception ignored) {
                }
                result.add(new SessionInfo(session.getId(), metadata.title(), metadata.project(),
                        metadata.executionDir(), metadata.archived(), modified));
            }
            return List.copyOf(result);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 自动标题：首次用户输入的前 10 个字符（空白压缩为单空格）；手动重命名过的标题不再覆盖。
     */
    private void autoTitle(Session session, SessionHandle handle, String text) {
        Mono.fromRunnable(() -> {
            synchronized (this) {
                SessionMetadata metadata = readMetadata(session);
                if (!metadata.title().matches("^会话 [0-9a-f]{8}$")) return;
                String flat = text.replaceAll("\\s+", " ").strip();
                if (flat.isEmpty()) return;
                String title = flat.length() <= 10 ? flat : flat.substring(0, 10) + "…";
                updateMetadata(session, current -> current.renamed(title, current.archived()));
                handle.setTitle(title);
            }
        }).subscribeOn(Schedulers.boundedElastic()).subscribe(v -> {
        }, error -> {
        });
    }

    /**
     * 会话启动时确定的工具权限模式（持久化于元数据）；桌面会话头权限 chip 依赖它。
     */
    public Mono<Boolean> sessionYolo(String id) {
        return Mono.fromCallable(() -> readMetadata(findSession(id)).yolo())
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> rename(String id, String title, boolean archive) {
        return Mono.fromRunnable(() -> {
            if (title == null || title.isBlank() || title.length() > 200)
                throw new IllegalArgumentException("标题长度需为 1–200");
            Session session = findSession(id);
            synchronized (this) {
                updateMetadata(session, metadata -> metadata.renamed(title, archive));
                SessionHandle handle = open.get(id);
                if (handle != null) handle.setTitle(title);
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /**
     * 分页读取完整对话文件，过滤上下文元数据；不建立引擎。
     */
    public Mono<HistoryPage> readHistory(String id, int offset, int limit) {
        return Mono.fromCallable(() -> {
            if (offset < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException("无效分页参数");
            Session session = findSession(id);
            List<HistoryEntry> page = new ArrayList<>();
            int seen = 0;
            boolean more = false;
            try (var reader = Files.newBufferedReader(session.getHistoryFile())) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    HistoryEntry entry;
                    try {
                        entry = parseLine(line);
                    } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                        continue; // 崩溃产生的损坏尾行不阻断其余历史。
                    }
                    if (entry == null) continue;
                    if (seen++ < offset) continue;
                    if (page.size() == limit) {
                        more = true;
                        break;
                    }
                    page.add(entry);
                }
            }
            return new HistoryPage(List.copyOf(page), offset + page.size(), more);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 单遍读取并返回最近 limit 条对话；nextOffset 为更早历史的起始偏移，供向前分页补齐。
     */
    public Mono<HistoryPage> readHistoryTail(String id, int limit) {
        return Mono.fromCallable(() -> {
            if (limit < 1 || limit > 200) throw new IllegalArgumentException("无效分页参数");
            Session session = findSession(id);
            List<HistoryEntry> all = new ArrayList<>();
            try (var reader = Files.newBufferedReader(session.getHistoryFile())) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        HistoryEntry entry = parseLine(line);
                        if (entry != null) all.add(entry);
                    } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                        // 损坏行跳过，保持与正向分页一致的过滤语义。
                    }
                }
            }
            int from = Math.max(0, all.size() - limit);
            return new HistoryPage(List.copyOf(all.subList(from, all.size())), from, from > 0);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 解析单行对话 JSON；上下文元数据角色返回 null。
     */
    private HistoryEntry parseLine(String line) throws com.fasterxml.jackson.core.JsonProcessingException {
        var json = mapper.readTree(line);
        if (json.path("role").asText().startsWith("_")) return null;
        Message message = mapper.treeToValue(json, Message.class);
        String text = message.getTextContent();
        // 工具调用的合成文本标记为 TOOLCALL 角色，桌面端据此渲染为可折叠过程卡，与最终答复分离。
        if ((text == null || text.isBlank()) && message.getToolCalls() != null)
            return new HistoryEntry("TOOLCALL", message.getToolCalls().toString());
        return new HistoryEntry(message.getRole().name(), text == null ? "" : text);
    }

    /**
     * 空闲检查和关闭任务入口由控制器原子完成；重建保留历史，不继承临时授权。
     */
    public Mono<SessionHandle> reconfigureSession(String id, String model, Path agentFile) {
        return Mono.defer(() -> {
            SessionHandle handle = open.get(id);
            if (handle == null) return Mono.error(new IllegalArgumentException("会话未打开"));
            if (model != null && !config.getModels().containsKey(model))
                return Mono.error(new IllegalArgumentException("未知模型: " + model));
            return handle.closeIfIdle().then(Mono.fromCallable(() -> {
                synchronized (this) {
                    open.remove(id, handle);
                    SessionMetadata old = readMetadata(handle.session());
                    saveMetadata(handle.session(), old.configured(model, agentFile));
                    return new OpenSessionRequest(Path.of(old.project()), id, false, model, agentFile,
                            false, old.mcpConfigs().stream().map(Path::of).toList(), true, false);
                }
            })).flatMap(this::openSession);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> closeSession(String id) {
        SessionHandle handle = open.get(id);
        return handle == null ? Mono.empty() : handle.close().doOnSuccess(v -> open.remove(id, handle));
    }

    /**
     * 删除会话：先取消并关闭运行实例，再物理删除历史/运行记录/投影与索引；不可恢复。
     */
    public Mono<Void> delete(String id) {
        return closeSession(id)
                .then(Mono.fromRunnable(() -> sessions.deleteSession(id))
                        .subscribeOn(Schedulers.boundedElastic()).then());
    }

    /**
     * 某天有活动（历史文件被写入）的会话数；用于桌面活跃度热力图，只读且不建立引擎。
     */
    public record DailyActivity(java.time.LocalDate date, int sessions) {
    }

    public Mono<List<DailyActivity>> usageActivity(int days) {
        if (days < 7 || days > 366) throw new IllegalArgumentException("天数需为 7–366");
        return Mono.fromCallable(() -> {
            Map<java.time.LocalDate, Integer> counts = new HashMap<>();
            for (Session session : sessions.listSessions(null)) {
                try {
                    Path file = session.getHistoryFile();
                    if (file == null || !Files.exists(file)) continue;
                    java.time.LocalDate day = Files.getLastModifiedTime(file).toInstant()
                            .atZone(java.time.ZoneId.systemDefault()).toLocalDate();
                    counts.merge(day, 1, Integer::sum);
                } catch (java.io.IOException ignored) {
                }
            }
            java.time.LocalDate today = java.time.LocalDate.now();
            List<DailyActivity> result = new ArrayList<>(days);
            for (int i = days - 1; i >= 0; i--)
                result.add(new DailyActivity(today.minusDays(i), counts.getOrDefault(today.minusDays(i), 0)));
            return List.copyOf(result);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> shutdown() {
        return Mono.defer(() -> {
            List<SessionHandle> handles;
            synchronized (this) {
                closing = true;
                handles = openedSessions();
            }
            return Flux.fromIterable(handles).flatMapDelayError(h -> closeSession(h.id()), 4, 1).then();
        });
    }

    private Session findSession(String id) {
        SessionHandle handle = open.get(id);
        if (handle != null) return handle.session();
        return sessions.listSessions(null).stream().filter(s -> s.getId().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("会话不存在"));
    }

    private Path metadataPath(Session session) {
        return session.getHistoryFile().resolveSibling(session.getId() + ".session.json");
    }

    private SessionMetadata readMetadata(Session session) {
        Path path = metadataPath(session);
        if (!Files.exists(path)) return new SessionMetadata(1, "会话 " + session.getId().substring(0, 8),
                session.getWorkDir().toString(), session.getWorkDir().toString(), null, null, false);
        try {
            return mapper.readValue(path.toFile(), SessionMetadata.class);
        } catch (Exception e) {
            throw new IllegalStateException("无法读取会话信息: " + path, e);
        }
    }

    private void saveMetadata(Session session, SessionMetadata value) {
        updateMetadata(session, previous -> value);
    }

    private void updateMetadata(Session session, java.util.function.UnaryOperator<SessionMetadata> update) {
        Path path = metadataPath(session);
        try (FileLease ignored = FileLease.await(path.resolveSibling(session.getId() + ".metadata.lock"))) {
            SessionMetadata value = update.apply(readMetadata(session));
            Path temp = Files.createTempFile(path.getParent(), "session-", ".tmp");
            try {
                mapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), value);
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法保存会话信息: " + path, e);
        }
    }
}

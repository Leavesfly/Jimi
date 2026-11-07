package io.leavesfly.jimi.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

/**
 * 仅保存 UI 布局与草稿，不参与模型上下文和凭据管理。
 */
@Service
public final class DesktopPreferences {
    public record State(double width, double height, boolean dark, Map<String, String> drafts,
                        Boolean notifications, List<String> pinned, String defaultModel,
                        String permissionMode, String workspace, boolean inspectorVisible,
                        boolean sidebarCollapsed) {
        public State(double width, double height, boolean dark, Map<String, String> drafts) {
            this(width, height, dark, drafts, true, List.of(), null, null, null, false, false);
        }

        public State(double width, double height, boolean dark, Map<String, String> drafts, Boolean notifications) {
            this(width, height, dark, drafts, notifications, List.of(), null, null, null, false, false);
        }

        public State(double width, double height, boolean dark, Map<String, String> drafts, Boolean notifications,
                     List<String> pinned, String defaultModel) {
            this(width, height, dark, drafts, notifications, pinned, defaultModel, null, null, false, false);
        }

        public State {
            drafts = drafts == null ? Map.of() : Map.copyOf(drafts);
            pinned = pinned == null ? List.of() : List.copyOf(pinned);
        }
    }

    private final ObjectMapper mapper;

    public DesktopPreferences(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    private Path path() {
        return Path.of(System.getProperty("user.home"), ".jimi", "ui", "desktop.json");
    }

    public Mono<State> load() {
        return Mono.fromCallable(() -> Files.exists(path()) ? mapper.readValue(path().toFile(), State.class)
                : new State(1280, 820, false, Map.of())).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<Void> save(State state) {
        return Mono.fromRunnable(() -> {
            try {
                Files.createDirectories(path().getParent());
                try (FileLease ignored = FileLease.await(path().resolveSibling("desktop.lock"))) {
                    Path temp = Files.createTempFile(path().getParent(), "desktop-", ".tmp");
                    try {
                        mapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), state);
                        Files.move(temp, path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("无法保存桌面偏好", e);
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }
}

package io.leavesfly.jimi.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 本机项目信任记录：仅保存用户显式确认过的项目根目录，供同目录后续启动复用。
 * 没有记录时仍需 --trust-project 或交互确认，不改变“先同意再加载项目扩展”的顺序。
 */
public final class ProjectTrust {
    private static final int MAX_ENTRIES = 200;
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    public ProjectTrust() {
        this(Path.of(System.getProperty("user.home"), ".jimi", "trusted-projects.json"));
    }

    /**
     * 指定记录文件位置；默认位于 ~/.jimi/trusted-projects.json。
     */
    public ProjectTrust(Path file) {
        this.file = file;
    }

    public boolean trusted(Path workDir) {
        return read().contains(key(workDir));
    }

    /**
     * 记录显式授权；写入失败只影响下次是否再次确认，不阻断本次启动。
     */
    public void remember(Path workDir) {
        try {
            Set<String> keys = read();
            String key = key(workDir);
            keys.remove(key);
            keys.add(key);
            while (keys.size() > MAX_ENTRIES) keys.remove(keys.iterator().next());
            write(keys);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private Set<String> read() {
        if (!Files.exists(file)) return new LinkedHashSet<>();
        try {
            List<String> stored = mapper.readValue(file.toFile(), new TypeReference<List<String>>() {
            });
            return stored == null ? new LinkedHashSet<>() : new LinkedHashSet<>(stored);
        } catch (IOException | RuntimeException e) {
            // 损坏的记录按“未信任”处理，用户重新确认即可覆盖。
            return new LinkedHashSet<>();
        }
    }

    private void write(Set<String> keys) throws IOException {
        Files.createDirectories(file.getParent());
        try (FileLease ignored = FileLease.await(file.resolveSibling(file.getFileName() + ".lock"))) {
            Path temp = Files.createTempFile(file.getParent(), "trusted-", ".tmp");
            try {
                mapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), List.copyOf(keys));
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static String key(Path workDir) {
        try {
            return workDir.toRealPath().toString();
        } catch (IOException e) {
            return workDir.toAbsolutePath().normalize().toString();
        }
    }
}

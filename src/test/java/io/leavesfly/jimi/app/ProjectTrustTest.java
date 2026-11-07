package io.leavesfly.jimi.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ProjectTrustTest {
    @TempDir Path directory;

    @Test void remembersOnlyExplicitlyTrustedDirectories() throws Exception {
        Path store = directory.resolve("trusted-projects.json");
        Path project = Files.createDirectories(directory.resolve("project"));
        Path other = Files.createDirectories(directory.resolve("other"));
        ProjectTrust trust = new ProjectTrust(store);
        assertFalse(trust.trusted(project));
        trust.remember(project);
        assertTrue(trust.trusted(project));
        assertFalse(trust.trusted(other));
        // 新进程重新读取同一记录文件。
        assertTrue(new ProjectTrust(store).trusted(project));
    }

    @Test void repeatedGrantKeepsSingleEntry() throws Exception {
        Path store = directory.resolve("trusted-projects.json");
        Path project = Files.createDirectories(directory.resolve("project"));
        ProjectTrust trust = new ProjectTrust(store);
        trust.remember(project);
        trust.remember(project);
        assertEquals(1, countEntries(store));
    }

    @Test void corruptRecordFallsBackToUntrustedAndCanBeRewritten() throws Exception {
        Path store = directory.resolve("trusted-projects.json");
        Path project = Files.createDirectories(directory.resolve("project"));
        Files.writeString(store, "{broken");
        ProjectTrust trust = new ProjectTrust(store);
        assertFalse(trust.trusted(project));
        trust.remember(project);
        assertTrue(trust.trusted(project));
    }

    private long countEntries(Path store) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(store.toFile(), java.util.List.class).size();
    }
}

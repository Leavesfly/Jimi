package io.leavesfly.jimi.ui.shell;

import io.leavesfly.jimi.app.LaunchOptions;
import io.leavesfly.jimi.app.ProjectTrust;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CliUiLauncherTrustTest {
    @TempDir Path directory;

    @Test void explicitFlagGrantsAndRemembersTrust() throws Exception {
        Path project = Files.createDirectories(directory.resolve("project"));
        var options = options(project);
        options.trusted = true;
        ProjectTrust trust = trust();
        assertTrue(CliUiLauncher.confirmTrust(options, trust));
        assertTrue(trust.trusted(project));
    }

    @Test void rememberedTrustSkipsPrompt() throws Exception {
        Path project = Files.createDirectories(directory.resolve("project"));
        ProjectTrust trust = trust();
        trust.remember(project);
        // 标准输入为空即 EOF：若仍尝试提示，结果会是拒绝。
        withStdin("", () -> assertTrue(CliUiLauncher.confirmTrust(options(project), trust)));
    }

    @Test void interactiveYesRecordsTrust() throws Exception {
        Path project = Files.createDirectories(directory.resolve("project"));
        ProjectTrust trust = trust();
        withStdin("y\n", () -> assertTrue(CliUiLauncher.confirmTrust(options(project), trust)));
        assertTrue(trust.trusted(project));
    }

    @Test void eofWithoutExplicitTrustIsRejected() throws Exception {
        Path project = Files.createDirectories(directory.resolve("project"));
        ProjectTrust trust = trust();
        withStdin("", () -> assertFalse(CliUiLauncher.confirmTrust(options(project), trust)));
        assertFalse(trust.trusted(project));
    }

    private ProjectTrust trust() {
        return new ProjectTrust(directory.resolve("trusted-projects.json"));
    }

    private LaunchOptions options(Path workDir) {
        var options = new LaunchOptions();
        options.workDir = workDir;
        return options;
    }

    private static void withStdin(String input, Runnable action) {
        InputStream previous = System.in;
        System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        try {
            action.run();
        } finally {
            System.setIn(previous);
        }
    }
}

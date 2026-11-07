package io.leavesfly.jimi.common;

/**
 * 保持脚本声明的语言；Windows 不把 Bash 脚本偷偷交给 cmd.exe。
 */
public final class PlatformCommands {
    private PlatformCommands() {
    }

    public static String bash() {
        return System.getProperty("jimi.tools.bash",
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? "bash.exe" : "/bin/bash");
    }
}

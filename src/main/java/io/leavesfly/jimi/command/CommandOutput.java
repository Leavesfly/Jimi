package io.leavesfly.jimi.command;

import io.leavesfly.jimi.config.info.ThemeConfig;

/**
 * 命令输出端口，由终端和桌面分别渲染，不包含 JLine 或 JavaFX 类型。
 */
public interface CommandOutput {
    void println(String text);

    default void println() {
        println("");
    }

    default void printSuccess(String text) {
        println(text);
    }

    default void printStatus(String text) {
        println(text);
    }

    default void printError(String text) {
        println("错误: " + text);
    }

    default void printInfo(String text) {
        println(text);
    }

    default void printWarning(String text) {
        println("注意: " + text);
    }

    default void setTheme(ThemeConfig theme) {
    }

    default void clearScreen() {
    }
}

package io.leavesfly.jimi.app;

/**
 * CLI 和 Desktop 只是同一应用的启动适配器。
 */
public interface UiLauncher {
    int launch(LaunchOptions options) throws Exception;
}

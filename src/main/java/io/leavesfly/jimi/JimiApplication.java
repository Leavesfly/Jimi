package io.leavesfly.jimi;

import io.leavesfly.jimi.app.AppBootstrap;
import io.leavesfly.jimi.app.LaunchOptions;
import io.leavesfly.jimi.app.UiLauncher;
import io.leavesfly.jimi.ui.DebugLogger;
import io.leavesfly.jimi.ui.shell.CliUiLauncher;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Jimi 应用主启动类
 */
@SpringBootApplication
public class JimiApplication {

    public static void main(String[] args) {
        int status = launch(args);
        if (!Boolean.getBoolean("jimi.embedded")) System.exit(status);
    }

    public static int launch(String... args) {
        var options = new LaunchOptions();
        var command = new picocli.CommandLine(options);
        try {
            var parsed = command.parseArgs(args);
            if (parsed.isUsageHelpRequested()) {
                command.usage(System.out);
                return 0;
            }
            if (parsed.isVersionHelpRequested()) {
                command.printVersionHelp(System.out);
                return 0;
            }
            options.validate();
            options.explicitWorkDir = parsed.hasMatchedOption("--work-dir");
            if (Boolean.getBoolean("jimi.embedded")) {
                AppBootstrap.start();
                return 0;
            }
            if (options.debug) DebugLogger.enable();
            if (options.ui == LaunchOptions.Ui.cli) {
                return new CliUiLauncher().launch(options);
            }
            try {
                UiLauncher desktop = (UiLauncher)
                        Class.forName("io.leavesfly.jimi.ui.desktop.DesktopUiLauncher")
                                .getDeclaredConstructor().newInstance();
                return desktop.launch(options);
            } catch (ClassNotFoundException | LinkageError e) {
                System.err.println("当前发行包不含桌面运行库：请去掉 --ui desktop 使用终端界面，或使用完整桌面包。");
                return 1;
            }
        } catch (picocli.CommandLine.ParameterException | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 2;
        } catch (Exception e) {
            System.err.println("启动失败: " + e.getMessage());
            return 1;
        }
    }
}

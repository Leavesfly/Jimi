package io.leavesfly.jimi.app;

import io.leavesfly.jimi.JimiApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 创建且仅创建一个 Spring 容器，图形工具包由选中的 UI 独立管理。
 */
public final class AppBootstrap {
    private AppBootstrap() {
    }

    public static ConfigurableApplicationContext start() {
        SpringApplication app = new SpringApplication(JimiApplication.class);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setLogStartupInfo(false);
        app.setWebApplicationType(WebApplicationType.NONE);
        return app.run();
    }
}

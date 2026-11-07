package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.*;
import io.leavesfly.jimi.client.EngineClient;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.image.WritableImage;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.ConfigurableApplicationContext;
import reactor.core.publisher.Mono;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 显式启用的图形环境测试；不读取用户配置、不连接模型、不执行项目工具。 */
@EnabledIfSystemProperty(named = "jimi.test.desktop", matches = "true")
class DesktopUiSmokeTest {
    @Test void workbenchRendersWelcomeAndChatThenClosesThroughSharedLifecycle() throws Exception {
        var context = mock(ConfigurableApplicationContext.class);
        var service = mock(JimiApplicationService.class);
        var preferences = mock(DesktopPreferences.class);
        when(context.getBean(JimiApplicationService.class)).thenReturn(service);
        when(context.getBean(ChangeService.class)).thenReturn(mock(ChangeService.class));
        when(context.getBean(DesktopPreferences.class)).thenReturn(preferences);
        when(context.getBean(ModelSettingsService.class)).thenReturn(mock(ModelSettingsService.class));

        var client = mock(EngineClient.class);
        when(client.getWorkDir()).thenReturn(Path.of("."));
        when(client.getModelName()).thenReturn("local-test");
        var run = new RunSnapshot("run-1", null, "RUNNING", Instant.now(), null, null);
        var snapshot = new SessionHandle.Snapshot("s1", "示例任务：修复登录页空指针", run, "正在分析项目结构并定位相关代码…",
                List.of(new SessionHandle.Activity(1, "TOOL", "bash", "ls src/main/java")),
                List.of(new SessionHandle.Interaction("i1", "run-1", "approval", "允许执行构建脚本？",
                        "scripts/build.sh --fast\n（审批前后的文件指纹已校验）", List.of())),
                1L);
        var handle = mock(SessionHandle.class);
        when(handle.id()).thenReturn("s1");
        when(handle.client()).thenReturn(client);
        when(handle.snapshot()).thenReturn(snapshot);
        // revision 序列驱动 SessionWatcher 的增量投递：首拍 0 → 选中后 1 触发审批卡重建。
        when(handle.revision()).thenReturn(0L, 1L);
        var info = new JimiApplicationService.SessionInfo("s1", "示例任务：修复登录页空指针", ".", ".", false, 0L);

        when(service.openedSessions()).thenReturn(List.of());
        when(service.opened(anyString())).thenReturn(Optional.empty());
        when(service.modelNames()).thenReturn(List.of("local-test"));
        when(service.sessionYolo(anyString())).thenReturn(Mono.just(false));
        when(service.listSessions(anyString(), anyBoolean())).thenReturn(Mono.just(List.of()));
        when(service.readHistory(anyString(), anyInt(), anyInt())).thenReturn(
                Mono.just(new JimiApplicationService.HistoryPage(List.of(), 0, false)));
        when(service.readHistoryTail(anyString(), anyInt())).thenReturn(
                Mono.just(new JimiApplicationService.HistoryPage(List.of(), 0, false)));
        when(service.usageActivity(anyInt())).thenReturn(Mono.just(java.util.stream.IntStream.rangeClosed(0, 90)
                .mapToObj(i -> new JimiApplicationService.DailyActivity(java.time.LocalDate.now().minusDays(90 - i), i % 5))
                .toList()));
        when(service.shutdown()).thenReturn(Mono.empty());
        when(preferences.load()).thenReturn(Mono.just(new DesktopPreferences.State(1280, 820, false, Map.of())));
        when(preferences.save(any())).thenReturn(Mono.empty());

        CompletableFuture<Stage> ready = new CompletableFuture<>();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        Platform.startup(() -> {
            try {
                Platform.setImplicitExit(false);
                Stage stage = new Stage();
                new DesktopWindow(stage, context, new LaunchOptions(), () -> Platform.runLater(() -> {
                    stage.hide(); closed.complete(null);
                })).show();
                ready.complete(stage);
            } catch (Throwable e) { ready.completeExceptionally(e); }
        });
        try {
            Stage stage = ready.get(15, TimeUnit.SECONDS);
            Thread.sleep(800); // 等待偏好与活跃度统计的异步回调在 FX 线程完成。
            CompletableFuture<Void> rendered = new CompletableFuture<>();
            Platform.runLater(() -> {
                try {
                    assertTrue(stage.isShowing());
                    // 1) 欢迎页：居中输入框 + 快捷入口。
                    stage.getScene().getRoot().applyCss(); stage.getScene().getRoot().layout();
                    assertFalse(stage.getScene().getRoot().lookupAll(".split-pane").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".welcome-input").isEmpty());
                    // 侧边栏底栏账户行 / 工作区胶囊 / 窗口右上图标组，对齐参考桌面端布局。
                    assertFalse(stage.getScene().getRoot().lookupAll(".sidebar-footer").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".nav-pill").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".top-actions").isEmpty());
                    // 英雄插画存在时渲染 ImageView，资源缺失时回退圆形品牌徽标。
                    assertTrue(!stage.getScene().getRoot().lookupAll(".hero-art").isEmpty()
                            || !stage.getScene().getRoot().lookupAll(".avatar-badge").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".heatmap-cell.heat-3").isEmpty());
                    snapshotPng(stage, "target/desktop-smoke.png");

                    // 2) 打开会话：侧边栏出现运行中任务，聊天视图渲染历史气泡、
                    //    流式卡片与内联审批卡片。
                    when(service.openedSessions()).thenReturn(List.of(handle));
                    when(service.opened("s1")).thenReturn(Optional.of(handle));
                    when(service.listSessions(anyString(), anyBoolean())).thenReturn(Mono.just(List.of(info)));
                    when(service.readHistory(eq("s1"), anyInt(), anyInt())).thenReturn(Mono.just(
                            new JimiApplicationService.HistoryPage(List.of(
                                    new JimiApplicationService.HistoryEntry("USER", "帮我修复登录页的空指针问题"),
                                    new JimiApplicationService.HistoryEntry("ASSISTANT", "我来看一下登录页相关代码。")), 2, false)));
                    when(service.readHistoryTail(eq("s1"), anyInt())).thenReturn(Mono.just(
                            new JimiApplicationService.HistoryPage(List.of(
                                    new JimiApplicationService.HistoryEntry("USER", "帮我修复登录页的空指针问题"),
                                    new JimiApplicationService.HistoryEntry("ASSISTANT", "我来看一下登录页相关代码。")), 0, false)));
                    // 通过搜索框文本变化重新触发侧边栏加载（等价于用户搜索）。
                    TextField search = (TextField) stage.getScene().getRoot().lookup(".search-field");
                    search.setText("示例");
                    rendered.complete(null);
                } catch (Throwable e) { rendered.completeExceptionally(e); }
            });
            rendered.get(15, TimeUnit.SECONDS);

            Thread.sleep(600); // 等待 refreshSessions 回调在 FX 线程填充侧边栏。
            CompletableFuture<Void> chatOpened = new CompletableFuture<>();
            Platform.runLater(() -> {
                try {
                    @SuppressWarnings("unchecked")
                    ListView<JimiApplicationService.SessionInfo> list =
                            (ListView<JimiApplicationService.SessionInfo>) stage.getScene().getRoot().lookupAll(".session-list")
                                    .stream().map(node -> (ListView<JimiApplicationService.SessionInfo>) node).findFirst().orElseThrow();
                    assertEquals(1, list.getItems().size());
                    list.getSelectionModel().select(0);
                    chatOpened.complete(null);
                } catch (Throwable e) { chatOpened.completeExceptionally(e); }
            });
            chatOpened.get(15, TimeUnit.SECONDS);

            CompletableFuture<Void> chatRendered = new CompletableFuture<>();
            Thread.sleep(700); // 等待 AnimationTimer 刷新流式输出与审批卡片。
            Platform.runLater(() -> {
                try {
                    stage.getScene().getRoot().applyCss(); stage.getScene().getRoot().layout();
                    assertFalse(stage.getScene().getRoot().lookupAll(".composer-card").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".model-menu").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".bubble-user").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".interaction-card").isEmpty());
                    javafx.scene.layout.Region flat = (javafx.scene.layout.Region) stage.getScene().getRoot().lookup(".flat-scroll");
                    assertTrue(flat.isVisible() && flat.isManaged() && flat.getHeight() > 50,
                            "approval pane height=" + flat.getHeight() + " visible=" + flat.isVisible()
                                    + " managed=" + flat.isManaged() + " pref=" + flat.prefHeight(-1));
                    // 详情抽屉的着色 Diff 视图与全局 Toast 层随聊天页一起挂载。
                    assertFalse(stage.getScene().getRoot().lookupAll(".diff-view").isEmpty());
                    assertFalse(stage.getScene().getRoot().lookupAll(".toast-layer").isEmpty());
                    chatRendered.complete(null);
                } catch (Throwable e) { chatRendered.completeExceptionally(e); }
            });
            chatRendered.get(15, TimeUnit.SECONDS);

            // 截图延后到布局稳定帧：单元格 Markdown 异步解析的内容需再经一次 FX 脉冲入图。
            CompletableFuture<Void> shot = new CompletableFuture<>();
            Thread.sleep(500);
            Platform.runLater(() -> {
                try {
                    snapshotPng(stage, "target/desktop-chat-smoke.png");
                    stage.fireEvent(new WindowEvent(stage, WindowEvent.WINDOW_CLOSE_REQUEST));
                    DialogPane confirmation = Window.getWindows().stream().filter(w -> w != stage && w.isShowing())
                            .map(w -> w.getScene().lookup(".dialog-pane")).filter(DialogPane.class::isInstance)
                            .map(DialogPane.class::cast).findFirst().orElseThrow();
                    ((Button) confirmation.lookupButton(ButtonType.OK)).fire();
                    shot.complete(null);
                } catch (Throwable e) { shot.completeExceptionally(e); }
            });
            shot.get(15, TimeUnit.SECONDS);
            closed.get(15, TimeUnit.SECONDS);
            verify(service).shutdown();
            verify(preferences).save(any());
        } finally { Platform.exit(); }
    }

    private static void snapshotPng(Stage stage, String path) throws Exception {
        WritableImage image = stage.getScene().snapshot(null);
        BufferedImage png = new BufferedImage((int) image.getWidth(), (int) image.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < png.getHeight(); y++) for (int x = 0; x < png.getWidth(); x++)
            png.setRGB(x, y, image.getPixelReader().getArgb(x, y));
        javax.imageio.ImageIO.write(png, "png", Path.of(path).toFile());
    }
}

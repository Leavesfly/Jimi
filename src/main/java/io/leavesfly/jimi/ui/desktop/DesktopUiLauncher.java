package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.AppBootstrap;
import io.leavesfly.jimi.app.LaunchOptions;
import io.leavesfly.jimi.app.UiLauncher;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import org.springframework.context.ConfigurableApplicationContext;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 没有第二个 main；只由统一入口选中后加载 JavaFX 类。
 */
public final class DesktopUiLauncher implements UiLauncher {
    @Override
    public int launch(LaunchOptions options) throws InterruptedException {
        CountDownLatch exit = new CountDownLatch(1);
        AtomicReference<ConfigurableApplicationContext> context = new AtomicReference<>();
        AtomicBoolean closing = new AtomicBoolean();
        AtomicBoolean initializing = new AtomicBoolean();
        Platform.startup(() -> {
            Platform.setImplicitExit(false);
            Stage stage = new Stage();
            stage.setTitle("Jimi · 开发工作台");
            VBox loading = new VBox(18, new Label("Jimi"), new ProgressIndicator(), new Label("正在准备工作台…"));
            loading.setStyle("-fx-padding: 48; -fx-alignment: center;");
            stage.setScene(new Scene(loading, 1280, 820));
            stage.show();
            stage.setOnCloseRequest(event -> {
                event.consume();
                closing.set(true);
                loading.getChildren().setAll(new Label("正在完成初始化清理…"));
                ConfigurableApplicationContext app = context.getAndSet(null);
                if (app != null) Mono.fromRunnable(app::close).subscribeOn(Schedulers.boundedElastic())
                        .doFinally(signal -> Platform.runLater(() -> {
                            stage.hide();
                            Platform.exit();
                            exit.countDown();
                        })).subscribe(v -> {
                        }, error -> {
                        });
                else if (!initializing.get()) {
                    stage.hide();
                    Platform.exit();
                    exit.countDown();
                }
            });
            Runnable finish = () -> {
                closing.set(true);
                Mono.fromRunnable(() -> {
                    ConfigurableApplicationContext app = context.getAndSet(null);
                    if (app != null) app.close();
                }).subscribeOn(Schedulers.boundedElastic()).subscribe(v -> {
                }, error -> {
                    Platform.runLater(() -> {
                        stage.close();
                        Platform.exit();
                        exit.countDown();
                    });
                }, () -> Platform.runLater(() -> {
                    stage.close();
                    Platform.exit();
                    exit.countDown();
                }));
            };
            Runnable initialize = new Runnable() {
                @Override
                public void run() {
                    initializing.set(true);
                    loading.getChildren().setAll(new ProgressIndicator(), new Label("正在加载共享运行时…"));
                    Mono.fromCallable(AppBootstrap::start).subscribeOn(Schedulers.boundedElastic()).subscribe(app -> {
                        if (closing.get()) {
                            app.close();
                            Platform.runLater(() -> {
                                stage.hide();
                                Platform.exit();
                                exit.countDown();
                            });
                            return;
                        }
                        context.set(app);
                        initializing.set(false);
                        Platform.runLater(() -> {
                            if (closing.get()) {
                                finish.run();
                                return;
                            }
                            new DesktopWindow(stage, app, options, finish).show();
                        });
                    }, error -> Platform.runLater(() -> {
                        initializing.set(false);
                        if (closing.get()) {
                            stage.hide();
                            Platform.exit();
                            exit.countDown();
                            return;
                        }
                        Button retry = new Button("重试初始化");
                        retry.setOnAction(e -> run());
                        Label message = new Label("初始化失败，请检查 ~/.jimi/config.yml\n" + error.getMessage());
                        message.setWrapText(true);
                        loading.getChildren().setAll(message, retry);
                    }));
                }
            };
            initialize.run();
        });
        exit.await();
        return 0;
    }
}

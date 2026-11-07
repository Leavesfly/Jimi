package io.leavesfly.jimi.ui.desktop;

import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

/**
 * 右下角 Toast 通知层：桌面级通知的应用内补充，最多同屏 3 条，4.5 秒后淡出。
 */
final class ToastLayer extends StackPane {
    private final VBox cards = new VBox(8);

    ToastLayer() {
        getStyleClass().add("toast-layer");
        setMouseTransparent(true);
        StackPane.setAlignment(cards, Pos.BOTTOM_RIGHT);
        cards.setPadding(new Insets(0, 20, 48, 20));
        getChildren().add(cards);
    }

    void show(String message, String kind) {
        Label icon = new Label(switch (kind) {
            case "success" -> "✓";
            case "error" -> "✕";
            default -> "⏸";
        });
        icon.getStyleClass().add("toast-icon");
        Label text = new Label(message);
        text.setWrapText(true);
        text.setMaxWidth(320);
        HBox card = new HBox(10, icon, text);
        card.getStyleClass().addAll("toast", "toast-" + kind);
        card.setPadding(new Insets(10, 14, 10, 14));
        card.setMaxWidth(380);
        cards.getChildren().add(card);
        while (cards.getChildren().size() > 3) cards.getChildren().remove(0);
        DesktopWindow.slideIn(card);
        PauseTransition hold = new PauseTransition(Duration.seconds(4.5));
        hold.setOnFinished(e -> {
            FadeTransition out = new FadeTransition(Duration.millis(160), card);
            out.setFromValue(card.getOpacity());
            out.setToValue(0);
            out.setOnFinished(f -> cards.getChildren().remove(card));
            out.play();
        });
        hold.play();
    }

    /**
     * 退出时清空卡片；残留动画只作用于已脱离场景的节点，自然结束且不持有窗口引用。
     */
    void clear() {
        cards.getChildren().clear();
    }
}

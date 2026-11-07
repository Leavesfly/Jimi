package io.leavesfly.jimi.ui.desktop;

import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import java.util.List;

/**
 * 工作区 Diff 查看器：以虚拟化列表逐行着色渲染（+ 增 / - 删 / @@ 块头 / 元信息），
 * 大 diff 下比整块纯文本 TextArea 更易读且滚动开销更低。
 */
final class DiffView extends VBox {
    private final ListView<String> lines = new ListView<>();

    DiffView() {
        getStyleClass().add("diff-view");
        lines.getStyleClass().add("diff-list");
        lines.setCellFactory(list -> new DiffCell());
        lines.setPlaceholder(new Label("点击“刷新改动”查看工作区 Diff 与检查点"));
        getChildren().add(lines);
        VBox.setVgrow(lines, Priority.ALWAYS);
    }

    void show(String text) {
        lines.getItems().setAll(text == null || text.isBlank() ? List.of() : text.lines().toList());
        if (!lines.getItems().isEmpty()) lines.scrollTo(0);
    }

    void clear() {
        lines.getItems().clear();
    }

    String text() {
        return String.join("\n", lines.getItems());
    }

    void copy() {
        ClipboardContent content = new ClipboardContent();
        content.putString(text());
        Clipboard.getSystemClipboard().setContent(content);
    }

    /**
     * 按行首字符着色；复用时先清除旧样式类，避免增删行颜色串味。
     */
    private static final class DiffCell extends ListCell<String> {
        @Override
        protected void updateItem(String line, boolean empty) {
            super.updateItem(line, empty);
            getStyleClass().removeAll("diff-add", "diff-del", "diff-hunk", "diff-meta");
            if (empty || line == null) {
                setText(null);
                return;
            }
            setText(line);
            if (line.startsWith("+")) getStyleClass().add("diff-add");
            else if (line.startsWith("-")) getStyleClass().add("diff-del");
            else if (line.startsWith("@@")) getStyleClass().add("diff-hunk");
            else if (line.startsWith("diff ") || line.startsWith("index ")
                    || line.startsWith("---") || line.startsWith("+++")) getStyleClass().add("diff-meta");
        }
    }
}

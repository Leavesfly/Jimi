package io.leavesfly.jimi.ui.desktop;

import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

/**
 * CommonMark AST 到原生节点，不执行 HTML、脚本或自动加载外部图片。
 */
final class MarkdownView {
    private MarkdownView() {
    }

    static org.commonmark.node.Node parse(String markdown) {
        return Parser.builder().build().parse(markdown);
    }

    static Node render(org.commonmark.node.Node document) {
        VBox box = new VBox(10);
        for (org.commonmark.node.Node node = document.getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof FencedCodeBlock code) box.getChildren().add(code(code.getLiteral(), code.getInfo()));
            else if (node instanceof IndentedCodeBlock code) box.getChildren().add(code(code.getLiteral(), ""));
            else if (node instanceof Heading heading) {
                Label title = new Label(plain(node));
                title.setWrapText(true);
                title.getStyleClass().add("markdown-heading");
                box.getChildren().add(title);
            } else if (node instanceof BulletList || node instanceof OrderedList) {
                for (org.commonmark.node.Node item = node.getFirstChild(); item != null; item = item.getNext())
                    box.getChildren().add(text("• " + plain(item)));
            } else if (node instanceof HtmlBlock html) box.getChildren().add(text(html.getLiteral()));
            else box.getChildren().add(text(plain(node)));
        }
        return box;
    }

    private static TextFlow text(String value) {
        return new TextFlow(new Text(value));
    }

    private static Node code(String source, String language) {
        Label label = new Label(language == null || language.isBlank() ? "代码" : language);
        Button copy = new Button("复制代码");
        copy.setOnAction(event -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(source);
            Clipboard.getSystemClipboard().setContent(content);
        });
        TextArea text = new TextArea(source);
        text.setEditable(false);
        text.setWrapText(false);
        text.setPrefRowCount((int) Math.min(18, Math.max(2, source.lines().count())));
        text.getStyleClass().add("code-block");
        return new VBox(6, new javafx.scene.layout.HBox(12, label, copy), text);
    }

    private static String plain(org.commonmark.node.Node node) {
        if (node instanceof org.commonmark.node.Text text) return text.getLiteral();
        if (node instanceof Code code) return code.getLiteral();
        if (node instanceof SoftLineBreak || node instanceof HardLineBreak) return "\n";
        if (node instanceof HtmlInline html) return html.getLiteral();
        StringBuilder value = new StringBuilder();
        for (org.commonmark.node.Node child = node.getFirstChild(); child != null; child = child.getNext())
            value.append(plain(child));
        if (node instanceof Link link) value.append(" (").append(link.getDestination()).append(")");
        return value.toString();
    }
}

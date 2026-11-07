package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.JimiApplicationService;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 消息流气泡单元格：用户/助手/命令/过程四种样式，Markdown 异步解析 + 摘要键 AST 缓存。
 * 过程卡（TOOL/TOOLCALL）默认折叠，避免工具返回淹没最终答复；长助手回复限高可展开。
 */
final class MessageCell extends ListCell<JimiApplicationService.HistoryEntry> {
    /**
     * 解析后的 Markdown AST 缓存：以 SHA-256 摘要为键（不驻留原文），滚动复用单元格时免重复解析。
     */
    private static final int CACHE_MAX_CHARS = 8192;
    /**
     * 超过该长度的助手回复默认限高折叠，提供展开/收起。
     */
    private static final int COLLAPSE_CHARS = 1500;
    private static final double COLLAPSE_HEIGHT = 300;
    private static final Map<String, org.commonmark.node.Node> MARKDOWN_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(48, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, org.commonmark.node.Node> eldest) {
                    return size() > 48;
                }
            });
    private long generation;
    private final IntConsumer retryAt;
    private final Consumer<String> editResend;

    MessageCell(IntConsumer retryAt, Consumer<String> editResend) {
        this.retryAt = retryAt;
        this.editResend = editResend;
    }

    static void clearCache() {
        MARKDOWN_CACHE.clear();
    }

    private static String cacheKey(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest)
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    @Override
    protected void updateItem(JimiApplicationService.HistoryEntry entry, boolean empty) {
        super.updateItem(entry, empty);
        long token = ++generation;
        setText(null);
        setGraphic(null);
        if (empty || entry == null) return;
        String role = entry.role() == null ? "" : entry.role();
        boolean user = role.equalsIgnoreCase("USER");
        boolean process = role.equalsIgnoreCase("TOOL") || role.equalsIgnoreCase("TOOLCALL");
        double max = user ? 520 : 660;
        VBox card = new VBox(8);
        card.getStyleClass().addAll("bubble", user ? "bubble-user"
                : process ? "bubble-process"
                : role.equalsIgnoreCase("COMMAND") ? "bubble-command" : "bubble-assistant");
        // 气泡宽度贴合内容（max 封顶），不再按比例拉满整行；也免去了复用单元格时的宽度绑定。
        card.setMaxWidth(max + 28);
        card.setMinWidth(0);
        setAlignment(user ? Pos.CENTER_RIGHT : Pos.CENTER_LEFT);
        setGraphic(card);
        String limited = entry.text().substring(0, Math.min(entry.text().length(), 100_000));
        if (role.equalsIgnoreCase("COMMAND")) {
            Label label = new Label(limited);
            label.setWrapText(true);
            label.setMaxWidth(max);
            label.setMinWidth(0);
            card.getChildren().add(label);
            return;
        }
        if (process) {
            processCard(card, role, limited, max);
            return;
        }
        Label tag = new Label(user ? "你" : "Jimi");
        tag.getStyleClass().add("bubble-tag");
        if (user) {
            card.getChildren().add(tag);
            if (limited.isBlank()) {
                card.getChildren().add(placeholder());
                return;
            }
            card.getChildren().add(markdownHolder(limited, max, token, false));
            card.getChildren().add(userActions(entry.text()));
            return;
        }
        if (limited.isBlank()) {
            // 历史中的空回复（如早期静默失败遗留）给出占位说明，避免空气泡困惑。
            card.getChildren().addAll(headRow(tag, limited, null, null), placeholder());
            return;
        }
        boolean longText = limited.length() > COLLAPSE_CHARS;
        Node holder = markdownHolder(limited, max, token, longText);
        final Button toggle;
        if (longText && holder instanceof ScrollPane pane) {
            Button expandToggle = linkButton("展开");
            expandToggle.setOnAction(e -> {
                boolean expanded = pane.getPrefHeight() != COLLAPSE_HEIGHT;
                pane.setPrefHeight(expanded ? COLLAPSE_HEIGHT : Region.USE_COMPUTED_SIZE);
                pane.setMaxHeight(expanded ? COLLAPSE_HEIGHT : Double.MAX_VALUE);
                expandToggle.setText(expanded ? "展开" : "收起");
            });
            toggle = expandToggle;
        } else toggle = null;
        card.getChildren().addAll(headRow(tag, limited, toggle, () -> retryAt.accept(getIndex())), holder);
    }

    /**
     * 过程卡：工具调用/工具结果默认折叠为一行预览，展开后等宽滚动查看原文。
     */
    private void processCard(VBox card, String role, String text, double max) {
        Label tag = new Label(role.equalsIgnoreCase("TOOLCALL") ? "过程 · 工具调用" : "过程 · 工具结果");
        tag.getStyleClass().add("bubble-tag");
        String first = text.lines().findFirst().orElse("");
        Label preview = new Label((first.length() > 96 ? first.substring(0, 96) + "…" : first)
                + (text.lines().count() > 1 ? " （共 " + text.lines().count() + " 行）" : ""));
        preview.getStyleClass().add("muted");
        preview.setWrapText(true);
        preview.setMaxWidth(max);
        preview.setMinWidth(0);
        Label body = new Label(text);
        body.getStyleClass().add("mono");
        body.setWrapText(true);
        body.setMaxWidth(max);
        body.setMinWidth(0);
        ScrollPane holder = new ScrollPane(body);
        holder.getStyleClass().add("flat-scroll");
        holder.setFitToWidth(true);
        holder.setPrefHeight(240);
        holder.setVisible(false);
        holder.setManaged(false);
        Button toggle = linkButton("展开");
        toggle.setOnAction(e -> {
            boolean show = !holder.isVisible();
            holder.setVisible(show);
            holder.setManaged(show);
            toggle.setText(show ? "收起" : "展开");
        });
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox head = new HBox(8, tag, space, toggle, copyButton(text));
        head.setAlignment(Pos.CENTER_LEFT);
        card.getChildren().addAll(head, preview, holder);
    }

    /**
     * 用户气泡操作行：编辑重发（回填输入框），保留追问改写能力。
     */
    private Node userActions(String text) {
        Button edit = linkButton("编辑重发");
        edit.setOnAction(e -> editResend.accept(text));
        HBox row = new HBox(8, edit);
        row.setAlignment(Pos.CENTER_RIGHT);
        return row;
    }

    private static Label placeholder() {
        Label placeholder = new Label("（模型未返回内容）");
        placeholder.getStyleClass().add("muted");
        return placeholder;
    }

    /**
     * 助手气泡头行：角色标签 + 复制 + 重试 + （长文）展开/收起。
     */
    private static Node headRow(Label tag, String source, Button toggle, Runnable retry) {
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox row = new HBox(8, tag, space);
        row.setAlignment(Pos.CENTER_LEFT);
        if (toggle != null) row.getChildren().add(toggle);
        if (retry != null) {
            Button retryBtn = linkButton("重试");
            retryBtn.setOnAction(e -> retry.run());
            row.getChildren().add(retryBtn);
        }
        row.getChildren().add(copyButton(source));
        return row;
    }

    /**
     * Markdown 内容容器：长文包裹限高 ScrollPane 折叠，短文直接铺开后贴合内容。
     */
    private Node markdownHolder(String limited, double max, long token, boolean collapsible) {
        VBox inner = new VBox(8);
        String key = limited.length() <= CACHE_MAX_CHARS ? cacheKey(limited) : null;
        org.commonmark.node.Node cached = key == null ? null : MARKDOWN_CACHE.get(key);
        if (cached != null) inner.getChildren().add(constrain(MarkdownView.render(cached), max));
        else
            Mono.fromCallable(() -> MarkdownView.parse(limited)).subscribeOn(Schedulers.boundedElastic()).subscribe(ast -> Platform.runLater(() -> {
                if (token == generation) {
                    if (key != null) MARKDOWN_CACHE.put(key, ast);
                    inner.getChildren().add(constrain(MarkdownView.render(ast), max));
                }
            }), error -> Platform.runLater(() -> {
                if (token == generation) {
                    Label fallback = new Label(limited);
                    fallback.setWrapText(true);
                    fallback.setMaxWidth(max);
                    fallback.setMinWidth(0);
                    inner.getChildren().add(fallback);
                }
            }));
        if (!collapsible) return inner;
        ScrollPane holder = new ScrollPane(inner);
        holder.getStyleClass().add("flat-scroll");
        holder.setFitToWidth(true);
        holder.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        holder.setPrefHeight(COLLAPSE_HEIGHT);
        holder.setMaxHeight(COLLAPSE_HEIGHT);
        return holder;
    }

    private static Button linkButton(String text) {
        Button button = new Button(text);
        button.getStyleClass().add("copy-link");
        return button;
    }

    private static Button copyButton(String source) {
        Button copy = new Button("复制");
        copy.getStyleClass().add("copy-link");
        copy.setOnAction(event -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(source);
            Clipboard.getSystemClipboard().setContent(content);
            copy.setText("已复制");
            PauseTransition revert = new PauseTransition(Duration.seconds(1.2));
            revert.setOnFinished(done -> copy.setText("复制"));
            revert.play();
        });
        return copy;
    }

    /**
     * 约束内容块宽度并开启换行；min 归零避免不可断行内容把气泡撑破限宽。
     */
    private static Node constrain(Node content, double max) {
        if (content instanceof Region region) {
            region.setMaxWidth(max);
            region.setMinWidth(0);
        }
        if (content instanceof javafx.scene.layout.Pane pane)
            for (Node child : pane.getChildren()) {
                if (child instanceof Region region) {
                    region.setMaxWidth(max);
                    region.setMinWidth(0);
                    if (region instanceof Label label) label.setWrapText(true);
                }
            }
        return content;
    }
}

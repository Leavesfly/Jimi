package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.*;
import io.leavesfly.jimi.config.info.LLMProviderConfig;
import io.leavesfly.jimi.core.agent.AgentRegistry;
import io.leavesfly.jimi.core.checkpoint.Checkpoint;
import io.leavesfly.jimi.core.checkpoint.FileSnapshot;
import io.leavesfly.jimi.llm.message.TextPart;
import io.leavesfly.jimi.loop.WorktreeManager;
import io.leavesfly.jimi.mcp.MCPConfig;
import io.leavesfly.jimi.skill.SkillRegistry;
import io.leavesfly.jimi.skill.SkillSpec;
import io.leavesfly.jimi.skill.SkillsInstaller;
import javafx.animation.*;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import javafx.util.StringConverter;
import org.springframework.context.ConfigurableApplicationContext;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/**
 * 参考主流 Agent 桌面端的交互范式：左侧任务导航（折叠/后退/前进 + 工作区胶囊 + 分组会话 + 底部账户行）、
 * 欢迎页居中输入与年视图热力图、聊天式消息流与输入栏、内联审批卡片、可折叠详情抽屉、底部全局状态栏。
 * 状态刷新由 {@link SessionWatcher} 以 250ms 节流 + revision 增量投递驱动，避免全量快照轮询；
 * 所有磁盘、模型、Git 与命令操作仍通过共享应用服务在后台执行。
 */
final class DesktopWindow {
    /**
     * 会话运行态投影缓存：仅在该会话 revision 变化时更新，供状态栏/徽标 O(1) 汇总。
     */
    private record RunState(boolean running, boolean terminal, int waiting, String label, String error) {
    }

    private final Stage stage;
    private final JimiApplicationService service;
    private final ChangeService changes;
    private final DesktopPreferences preferences;
    private final ModelSettingsService models;
    private final WorktreeManager worktrees;
    private final ConfigurableApplicationContext context;
    private final LaunchOptions options;
    private final Runnable finish;

    private final StackPane root = new StackPane();
    private final BorderPane workbench = new BorderPane();
    private final ToastLayer toastLayer = new ToastLayer();
    private final StackPane contentStack = new StackPane();
    private final BorderPane chatPane = new BorderPane();
    private final BorderPane welcomePane = new BorderPane();
    private final HBox topActions = new HBox(6);
    private final NavHistory nav = new NavHistory();
    private final SessionWatcher watcher;

    // 侧边栏
    private final ListView<JimiApplicationService.SessionInfo> sessions = new ListView<>();
    private final TextField search = new TextField();
    private final Label sidebarCount = new Label("0");
    private final Label sidebarAvatarText = new Label("J");
    private final Button backBtn = new Button("←");
    private final Button forwardBtn = new Button("→");

    // 会话页顶栏
    private final Label sessionTitle = new Label("");
    private final Label sessionPath = new Label("");
    private final Label runBadge = new Label("");
    private final Label modeChip = new Label("");
    private final PauseTransition runTicker = new PauseTransition(Duration.seconds(1));

    // 消息流
    private final ListView<JimiApplicationService.HistoryEntry> history = new ListView<>();
    private final VBox liveCard = new VBox(6);
    private final Label liveLabel = new Label("");
    private final TextArea live = new TextArea();
    private final VBox interactions = new VBox(10);
    private final Label interactionsTitle = new Label("需要你的确认");
    private final ScrollPane approvals = new ScrollPane();
    private final VBox runErrorCard = new VBox(8);

    // 输入栏
    private final TextArea composer = new TextArea();
    private final Button send = new Button("↑");
    private final Button stop = new Button("■");
    private final Button attach = new Button("＋");
    private final MenuButton modelMenu = new MenuButton();
    private final Label hintBadge = new Label("Enter 发送 · Shift+Enter 换行");

    // 欢迎页
    private final TextArea welcomeInput = new TextArea();
    private final Button welcomeSend = new Button("↑");
    private final MenuButton welcomeModelMenu = new MenuButton();
    private final MenuButton modeMenu = new MenuButton();
    private final List<MenuButton> workspaceMenus = new ArrayList<>();
    private final Label tabSessions = new Label("会话");
    private final Label tabStats = new Label("统计");
    private final StackPane activityContent = new StackPane();
    private final VBox statsBox = new VBox(6);
    private final ActivityHeatmap heatmap = new ActivityHeatmap();
    private final Label sessionCount = new Label();
    private final ContextFooter welcomeFooter = new ContextFooter();
    private final ContextFooter chatFooter = new ContextFooter();

    // 详情抽屉
    private final ListView<SessionHandle.Activity> activity = new ListView<>();
    private final DiffView diff = new DiffView();
    private final ComboBox<Checkpoint> checkpoint = new ComboBox<>();
    private final Label checkpointDetail = new Label();
    private final Label activitySummary = new Label("");
    private final CheckBox hideNoise = new CheckBox("隐藏系统文件");
    private final MenuButton fileMenu = new MenuButton("单文件视图");
    private final VBox inspectorPane = new VBox(10);

    // 底部状态栏
    private final Label status = new Label("就绪");
    private final Label taskSummary = new Label("");
    private final CheckBox notifications = new CheckBox("通知");

    private final Button more = new Button("加载更早的历史");
    private final Map<String, String> drafts = new HashMap<>();
    private final Map<String, String> knownStates = new HashMap<>();
    private final Map<String, RunState> runStates = new HashMap<>();
    private Map<String, RowMeta> rowMeta = Map.of();
    private final Set<String> unread = new HashSet<>();
    private final Set<String> pinned = new LinkedHashSet<>();
    private String defaultModel;
    private String permissionMode = "approve";
    private Path defaultWorkDir;
    private String selectedId;
    private SessionHandle selected;
    private long displayedRevision = -1;
    private long lastActivitySeq = -1;
    private int olderRemaining;
    private String pendingRunSummary;
    private String interactionKey = "";
    private ChangeService.Preview preview;
    private boolean dark;
    private boolean closing;
    private boolean inspectorVisible;
    private boolean sidebarCollapsed;
    private boolean navigating;
    private boolean launchOptionsConsumed;
    private boolean loadingHistory;
    private boolean syncingSessions;
    private boolean preferencesLoaded;
    private boolean liveCardShown;
    private long historyGeneration;
    private List<SessionHandle> taskHandles = List.of();
    private String lastActiveId;
    private boolean followOutput = true;
    private Button resumeButton;
    private Button moreActions;
    private SplitPane split;
    private VBox sidebarPane;
    private final PauseTransition searchDebounce = new PauseTransition(Duration.millis(220));
    private final PauseTransition statusReset = new PauseTransition(Duration.seconds(8));
    private Timeline liveScroll;

    DesktopWindow(Stage stage, ConfigurableApplicationContext context, LaunchOptions options, Runnable finish) {
        this.stage = stage;
        this.context = context;
        this.service = context.getBean(JimiApplicationService.class);
        this.changes = context.getBean(ChangeService.class);
        this.preferences = context.getBean(DesktopPreferences.class);
        this.models = context.getBean(ModelSettingsService.class);
        this.worktrees = context.getBean(WorktreeManager.class);
        this.options = options;
        this.finish = finish;
        watcher = new SessionWatcher(service, this::onWatch);
        searchDebounce.setOnFinished(e -> refreshSessions(search.getText()));
        statusReset.setOnFinished(e -> status.setText("就绪"));
    }

    void show() {
        defaultWorkDir = options.workDir;
        workbench.getStyleClass().add("workbench");
        split = new SplitPane();
        split.getStyleClass().add("app-split");
        split.getItems().addAll(sidebar(), contentStack());
        split.setDividerPositions(.2);
        SplitPane.setResizableWithParent(split.getItems().get(0), false);
        workbench.setCenter(split);
        workbench.setBottom(statusBar());
        root.getChildren().addAll(workbench, toastLayer);

        Scene scene = new Scene(root, 1320, 860);
        scene.getStylesheets().add(Objects.requireNonNull(getClass().getResource("/ui/desktop/workbench.css")).toExternalForm());
        installShortcuts(scene);
        stage.setScene(scene);
        stage.setMinWidth(1000);
        stage.setMinHeight(660);
        stage.setTitle("Jimi Desktop");
        stage.setOnCloseRequest(event -> {
            event.consume();
            requestExit();
        });
        stage.show();
        watcher.start();
        // 窗口重新聚焦时清除当前会话的未读圆点，避免“正在看却带未读”的误导。
        stage.focusedProperty().addListener((observable, previous, focused) -> {
            if (focused && selectedId != null && unread.remove(selectedId)) sessions.refresh();
        });
        async(preferences.load(), state -> {
            stage.setWidth(Math.max(1000, Math.min(state.width(), 2200)));
            stage.setHeight(Math.max(660, Math.min(state.height(), 1500)));
            dark = state.dark();
            notifications.setSelected(!Boolean.FALSE.equals(state.notifications()));
            if (state.drafts() != null) drafts.putAll(state.drafts());
            pinned.addAll(state.pinned());
            defaultModel = state.defaultModel();
            permissionMode = state.permissionMode() == null ? "approve" : state.permissionMode();
            if (!options.explicitWorkDir && state.workspace() != null && Files.isDirectory(Path.of(state.workspace())))
                defaultWorkDir = Path.of(state.workspace());
            updateModeMenuText();
            updateWorkspaceMenu();
            sidebarAvatarText.setText(initialOf(defaultWorkDir));
            welcomeFooter.update(defaultWorkDir, "本地模式");
            rebuildModelMenu();
            applyTheme();
            setInspectorVisible(state.inspectorVisible());
            setSidebarCollapsed(state.sidebarCollapsed());
            preferencesLoaded = true;
            // 偏好（置顶/工作区）晚于首屏列表加载到达，加载完成后补一次刷新以免分组缺失。
            refreshSessions(search.getText());
        });
        refreshSessions("");
        async(service.usageActivity(365), heatmap::update);
        composer.setText(options.command == null ? "" : options.command);
        welcomeInput.setText(options.command == null ? "" : options.command);
        if (options.explicitWorkDir || options.command != null || options.continueLast || options.sessionId != null || options.trusted)
            openDialog(options.workDir, options.sessionId, options.continueLast, null);
    }

    // ==================== 侧边栏 ====================

    private VBox sidebar() {
        Button collapse = iconButton(svgIcon(PANEL_ICON), "折叠侧边栏", () -> setSidebarCollapsed(true));
        backBtn.getStyleClass().add("icon-btn");
        forwardBtn.getStyleClass().add("icon-btn");
        Tooltip.install(backBtn, new Tooltip("后退"));
        Tooltip.install(forwardBtn, new Tooltip("前进"));
        backBtn.setOnAction(e -> navigate(false));
        forwardBtn.setOnAction(e -> navigate(true));
        updateNavButtons();
        HBox topRow = new HBox(6, collapse, backBtn, forwardBtn);
        topRow.setAlignment(Pos.CENTER_LEFT);

        MenuButton pill = workspaceMenuInstance("nav-pill");

        Button create = navRow(svgIcon(TASK_ICON), "新的任务", () -> openDialog(defaultWorkDir, null, false, welcomeInput.getText()));
        Button searchToggle = navRow("⌕  搜索", () -> {
            boolean visible = !search.isVisible();
            // 收起时清除过滤词，避免列表停留在“隐藏检索词”过滤状态。
            if (!visible && !search.getText().isEmpty()) search.clear();
            search.setVisible(visible);
            search.setManaged(visible);
            if (visible) {
                animateIn(search);
                search.requestFocus();
            }
        });
        search.setVisible(false);
        search.setManaged(false);
        search.getStyleClass().add("search-field");
        search.setPromptText("搜索任务…");
        // ESC 先清空检索词、再收起搜索框，对齐主流桌面端的搜索退出手感。
        search.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                if (!search.getText().isEmpty()) search.clear();
                else {
                    search.setVisible(false);
                    search.setManaged(false);
                }
                e.consume();
            }
        });
        // 输入防抖：连续键入只触发一次后台检索，避免每次按键都读盘。
        search.textProperty().addListener((observable, previous, value) -> searchDebounce.playFromStart());

        // 右键菜单下沉到单元格：菜单动作始终作用于被右击的会话，
        // 避免依赖“右击先改变选中”的平台行为导致误操作其它会话。
        sessions.setPlaceholder(new Label("还没有任务\n在上方新建一个"));
        sessions.getStyleClass().add("session-list");
        sessions.setCellFactory(list -> new SessionCell());
        sessions.getSelectionModel().selectedItemProperty().addListener((observable, previous, current) -> {
            if (current != null && !syncingSessions) select(current);
        });

        Label extHeader = new Label("扩展");
        extHeader.getStyleClass().add("section-header");
        VBox box = new VBox(10, topRow, pill, create, searchToggle, search, sessions, extHeader,
                navRow(svgIcon(GRID_ICON), "技能管理", this::skillsDialog),
                navRow(svgIcon(AGENT_ICON), "子 Agent", this::agentsDialog),
                navRow(svgIcon(PLUG_ICON), "MCP 服务", this::mcpDialog),
                sidebarFooter());
        box.getStyleClass().add("sidebar");
        box.setPadding(new Insets(14, 14, 10, 14));
        VBox.setVgrow(sessions, Priority.ALWAYS);
        sidebarPane = box;
        return box;
    }

    /**
     * 底部账户行：头像圆标 + 会话总数 + 主题/设置圆钮，对齐参考桌面端侧边栏底栏。
     */
    private HBox sidebarFooter() {
        StackPane avatar = new StackPane();
        avatar.getStyleClass().addAll("avatar-badge", "small");
        avatar.getChildren().add(sidebarAvatarText);
        sidebarCount.getStyleClass().add("count");
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox footer = new HBox(10, avatar, sidebarCount, space,
                iconButton("◐", "切换主题", () -> {
                    dark = !dark;
                    applyTheme();
                    persistPreferences();
                }),
                iconButton("⚙", "模型设置", this::settings));
        footer.getStyleClass().add("sidebar-footer");
        footer.setAlignment(Pos.CENTER_LEFT);
        return footer;
    }

    private void setSidebarCollapsed(boolean collapsed) {
        sidebarCollapsed = collapsed;
        sidebarPane.setVisible(!collapsed);
        sidebarPane.setManaged(!collapsed);
        if (collapsed) split.setDividerPositions(0);
        else split.setDividerPositions(.2);
        if (preferencesLoaded) persistPreferences();
    }

    private void navigate(boolean forward) {
        String target = forward ? nav.forward() : nav.back();
        if (target == null) return;
        navigating = true;
        try {
            if (NavHistory.WELCOME.equals(target)) showWelcomeView();
            else if (!selectById(target)) flash("会话已不在当前列表");
        } finally {
            navigating = false;
            updateNavButtons();
        }
    }

    private boolean selectById(String id) {
        for (JimiApplicationService.SessionInfo info : sessions.getItems())
            if (info.id().equals(id)) {
                select(info);
                return true;
            }
        return service.opened(id).map(handle -> {
            selectOpened(handle);
            return true;
        }).orElse(false);
    }

    private void updateNavButtons() {
        backBtn.setDisable(!nav.canBack());
        forwardBtn.setDisable(!nav.canForward());
    }

    private void navRecord(String view) {
        if (!navigating) nav.record(view);
    }

    private Button navRow(String text, Runnable action) {
        Button button = new Button(text);
        button.getStyleClass().add("nav-row");
        button.setMaxWidth(Double.MAX_VALUE);
        button.setAlignment(Pos.CENTER_LEFT);
        button.setOnAction(e -> action.run());
        return button;
    }

    private Button navRow(Node icon, String text, Runnable action) {
        Button button = new Button(text, icon);
        button.getStyleClass().add("nav-row");
        button.setMaxWidth(Double.MAX_VALUE);
        button.setAlignment(Pos.CENTER_LEFT);
        button.setOnAction(e -> action.run());
        return button;
    }

    // 侧边栏单色 SVG 图标：避免平台字形/彩色 emoji 渲染不一致。
    private static final String PANEL_ICON = "M2 2 H14 V14 H2 Z M2 2 H6 V14 H2 Z";
    private static final String TASK_ICON = "M2 14 L2 10.5 L9.5 3 L13 6.5 L5.5 14 Z M10.5 2 L12 0.5 L15 3.5 L13.5 5 Z";
    private static final String GRID_ICON = "M2 2 H7 V7 H2 Z M9 2 H14 V7 H9 Z M2 9 H7 V14 H2 Z M9 9 H14 V14 H9 Z";
    // 子 Agent：主节点向下派生两个子节点的树形图标，呼应「子代理」语义。
    private static final String AGENT_ICON = "M6.5 1 H9.5 V3.5 H6.5 Z M7.6 3.5 H8.4 V5.6 H7.6 Z M2.6 5.6 H13.4 V6.4 H2.6 Z M2.6 6.4 H3.4 V8 H2.6 Z M12.6 6.4 H13.4 V8 H12.6 Z M1 8 H5 V12 H1 Z M11 8 H15 V12 H11 Z";
    private static final String PLUG_ICON = "M5 1 H7 V5 H5 Z M9 1 H11 V5 H9 Z M4 5 H12 V8 A4 4 0 0 1 8 12 A4 4 0 0 1 4 8 Z M7 12 H9 V15 H7 Z";
    private static final String FOLDER_ICON = "M1 3 H6 L7.5 4.5 H15 V13 H1 Z";

    private SVGPath svgIcon(String content) {
        SVGPath path = new SVGPath();
        path.setContent(content);
        path.getStyleClass().add("nav-ico");
        return path;
    }

    private Button iconButton(Node graphic, String tip, Runnable action) {
        Button button = new Button();
        button.setGraphic(graphic);
        button.getStyleClass().add("icon-btn");
        button.setOnAction(e -> action.run());
        Tooltip.install(button, new Tooltip(tip));
        return button;
    }

    private Button iconButton(String glyph, String tip, Runnable action) {
        Button button = new Button(glyph);
        button.getStyleClass().add("icon-btn");
        button.setOnAction(e -> action.run());
        Tooltip.install(button, new Tooltip(tip));
        return button;
    }

    /**
     * 发送箭形图标：SVG 绘制，免依赖平台字体字形（部分环境缺失 ↑ 字形）。
     */
    private static SVGPath sendGlyph() {
        SVGPath path = new SVGPath();
        path.setContent("M6 13 L12 6 L18 13 M12 6 V19");
        path.setFill(Color.TRANSPARENT);
        path.setStroke(Color.WHITE);
        path.setStrokeWidth(2.2);
        path.setStrokeLineCap(StrokeLineCap.ROUND);
        path.setStrokeLineJoin(StrokeLineJoin.ROUND);
        return path;
    }

    /**
     * 停止方块图标：与琥珀色停止按钮语义一致。
     */
    private static SVGPath stopGlyph() {
        SVGPath path = new SVGPath();
        path.setContent("M7.5 7.5 H16.5 V16.5 H7.5 Z");
        path.setFill(Color.web("#d97706"));
        path.setStroke(Color.TRANSPARENT);
        return path;
    }

    private final class SessionCell extends ListCell<JimiApplicationService.SessionInfo> {
        private final MenuItem pinItem = new MenuItem();
        private final ContextMenu menu = new ContextMenu();
        private JimiApplicationService.SessionInfo current;

        SessionCell() {
            MenuItem rename = new MenuItem("重命名");
            rename.setOnAction(e -> {
                if (current != null) rename(current.id(), current.title());
            });
            MenuItem remove = new MenuItem("删除会话");
            remove.getStyleClass().add("danger-item");
            remove.setOnAction(e -> {
                if (current != null) deleteSession(current.id(), current.title());
            });
            menu.getItems().addAll(pinItem, new SeparatorMenuItem(), rename, remove);
            setContextMenu(menu);
        }

        @Override
        protected void updateItem(JimiApplicationService.SessionInfo info, boolean empty) {
            super.updateItem(info, empty);
            setText(null);
            setGraphic(null);
            if (empty || info == null) {
                current = null;
                return;
            }
            current = info;
            RowMeta meta = rowMeta.get(info.id());
            VBox cell = new VBox(2);
            if (meta != null && meta.groupHeader() != null) {
                Label header = new Label(meta.groupHeader());
                header.getStyleClass().add("section-header");
                cell.getChildren().add(header);
            }
            if (meta != null && meta.folderHeader() != null) {
                Label folder = new Label("📁 " + meta.folderHeader());
                folder.getStyleClass().add("folder-row");
                cell.getChildren().add(folder);
            }
            HBox row = new HBox(8);
            row.getStyleClass().add("session-row");
            if (meta != null && "置顶".equals(meta.group())) row.getStyleClass().add("indent");
            if (meta != null && meta.running()) {
                Region dot = new Region();
                dot.getStyleClass().addAll("state-dot", "dot-running");
                row.getChildren().add(dot);
            }
            Label title = new Label(info.title());
            title.getStyleClass().add("session-title");
            row.getChildren().add(title);
            if (unread.contains(info.id())) {
                row.getStyleClass().add("has-unread");
                Region space = new Region();
                HBox.setHgrow(space, Priority.ALWAYS);
                Region unreadDot = new Region();
                unreadDot.getStyleClass().add("unread-dot");
                row.getChildren().addAll(space, unreadDot);
            }
            pinItem.setText(pinned.contains(info.id()) ? "取消置顶" : "置顶");
            pinItem.setOnAction(e -> togglePin(info.id()));
            cell.getChildren().add(row);
            Label sub = new Label(fmtRelative(info.modified()) + " · "
                    + Path.of(info.project()).getFileName() + " · " + info.id().substring(0, Math.min(8, info.id().length())));
            sub.getStyleClass().add("session-sub");
            cell.getChildren().add(sub);
            setGraphic(cell);
            setPrefWidth(0);
        }
    }

    // ==================== 内容区（欢迎页 / 聊天页） ====================

    private StackPane contentStack() {
        chatPane.getStyleClass().add("chat-pane");
        chatPane.setTop(chatHeader());
        chatPane.setCenter(messagesArea());
        VBox composerArea = new VBox(6, composerCard(), chatFooter);
        composerArea.getStyleClass().add("composer-area");
        chatPane.setBottom(composerArea);
        chatPane.setRight(inspector());
        contentStack.getChildren().addAll(welcomePane(), topActions());
        return contentStack;
    }

    /**
     * 窗口右上图标组：帮助 / 侧栏折叠 / 详情开关 / 会话菜单，对齐参考桌面端顶栏右侧控件。
     */
    private HBox topActions() {
        moreActions = ghostButton("⋯", this::sessionMenu);
        moreActions.setDisable(true);
        topActions.getChildren().addAll(
                iconButton("?", "使用帮助", this::helpDialog),
                iconButton("◧", "折叠 / 展开侧边栏", () -> setSidebarCollapsed(!sidebarCollapsed)),
                iconButton("☰", "详情抽屉", () -> {
                    if (selected != null) setInspectorVisible(!inspectorVisible);
                    else flash("详情抽屉在会话视图中可用");
                }),
                moreActions);
        Tooltip.install(moreActions, new Tooltip("会话操作"));
        topActions.getStyleClass().add("top-actions");
        topActions.setPadding(new Insets(10, 14, 0, 0));
        // StackPane 会把 max 无限的子节点拉满整行，锁到 pref 宽才能让 TOP_RIGHT 生效。
        topActions.setMaxWidth(Region.USE_PREF_SIZE);
        StackPane.setAlignment(topActions, Pos.TOP_RIGHT);
        return topActions;
    }

    private void helpDialog() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION,
                "Enter 发送 · Shift+Enter 换行；侧边栏右键会话可置顶 / 重命名 / 归档；"
                        + "输入 / 查看命令，/rewind 打开回滚面板，/theme dark 切换主题；"
                        + "顶栏 ← → 在欢迎页与会话之间导航。完整说明见仓库《用户使用指南》。",
                ButtonType.OK);
        alert.initOwner(stage);
        alert.setTitle("使用帮助");
        alert.setHeaderText("Jimi Desktop 快捷操作");
        alert.show();
    }

    private BorderPane welcomePane() {
        welcomePane.getStyleClass().add("welcome");
        Label hello = new Label("不止于编程");
        hello.getStyleClass().add("welcome-title");
        Label sub = new Label("用 Jimi 创造了不起的事物");
        sub.getStyleClass().add("welcome-sub");
        VBox headline = new VBox(12, heroArt(), hello, sub);
        headline.setAlignment(Pos.CENTER);

        VBox hero = new VBox(16, headline);
        hero.setAlignment(Pos.CENTER);
        VBox center = new VBox(28, hero, activityCard());
        center.setAlignment(Pos.CENTER);
        center.setPadding(new Insets(34, 40, 10, 40));
        welcomePane.setCenter(center);
        welcomePane.setBottom(welcomeBottom());
        return welcomePane;
    }

    /**
     * 欢迎页英雄插画：资源缺失时回退圆形品牌徽标，保证无图环境（含冒烟测试）可渲染。
     */
    private Node heroArt() {
        java.net.URL url = getClass().getResource("/ui/desktop/hero.png");
        if (url == null) {
            StackPane avatar = new StackPane();
            Label avatarText = new Label("J");
            avatar.getStyleClass().add("avatar-badge");
            avatar.getChildren().add(avatarText);
            return avatar;
        }
        ImageView view = new ImageView(new Image(url.toExternalForm(), 0, 0, true, true, true));
        view.setFitWidth(216);
        view.setPreserveRatio(true);
        view.setSmooth(true);
        view.getStyleClass().add("hero-art");
        return view;
    }

    /**
     * 工作区菜单可有多个挂载点（侧边栏胶囊 + 欢迎页英雄行），实例独立、文本同步。
     */
    private MenuButton workspaceMenuInstance(String styleClass) {
        MenuButton menu = new MenuButton();
        menu.getStyleClass().add(styleClass);
        menu.setOnShowing(e -> refreshWorkspaceItems(menu));
        workspaceMenus.add(menu);
        updateWorkspaceMenu();
        return menu;
    }

    /**
     * 活动卡片：会话热力图 / 用量统计双页签，对齐参考桌面端首页卡片。
     */
    private VBox activityCard() {
        tabSessions.getStyleClass().addAll("tab-label", "tab-active");
        tabStats.getStyleClass().add("tab-label");
        tabSessions.setOnMouseClicked(e -> showActivityTab(true));
        tabStats.setOnMouseClicked(e -> showActivityTab(false));
        HBox tabs = new HBox(18, tabSessions, tabStats);
        tabs.setAlignment(Pos.CENTER_LEFT);
        statsBox.getStyleClass().add("stats-box");
        statsBox.setVisible(false);
        statsBox.setManaged(false);
        activityContent.getChildren().addAll(heatmap, statsBox);
        VBox card = new VBox(14, tabs, activityContent);
        card.getStyleClass().add("activity-card");
        card.setPrefWidth(780);
        card.setMaxWidth(780);
        return card;
    }

    private void showActivityTab(boolean sessionsTab) {
        tabSessions.getStyleClass().remove("tab-active");
        tabStats.getStyleClass().remove("tab-active");
        (sessionsTab ? tabSessions : tabStats).getStyleClass().add("tab-active");
        heatmap.setVisible(sessionsTab);
        heatmap.setManaged(sessionsTab);
        statsBox.setVisible(!sessionsTab);
        statsBox.setManaged(!sessionsTab);
        // 淡入 + 上浮的入场动画，让双页签切换有明确的视觉反馈。
        slideIn(sessionsTab ? heatmap : statsBox);
        if (!sessionsTab) refreshStats();
    }

    private void refreshStats() {
        statsBox.getChildren().setAll(
                statRow(sessionCount.getText()),
                statRow(String.format(Locale.ROOT, "近一年活跃 %d 天 · 共 %d 次会话",
                        heatmap.getActiveDays(), heatmap.getTotalSessions())),
                statRow("默认模型：" + (defaultModel == null ? "跟随全局配置" : defaultModel)),
                statRow("新任务权限：" + ("yolo".equals(permissionMode) ? "自动（完全访问）" : "需要审批")));
    }

    private Label statRow(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("stats-row");
        return label;
    }

    private VBox welcomeBottom() {
        welcomeInput.getStyleClass().add("welcome-input");
        welcomeInput.setPromptText("一切从这里开始…. 描述你的任务，Enter 选择项目并开始");
        welcomeInput.setWrapText(true);
        welcomeInput.setPrefRowCount(2);
        bindAutoGrow(welcomeInput, 2, 6);
        welcomeInput.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER && !e.isShiftDown()) {
                e.consume();
                startFromWelcome();
            }
        });

        modeMenu.getStyleClass().add("mode-menu");
        rebuildModeMenu();
        welcomeModelMenu.getStyleClass().add("model-menu");
        welcomeSend.getStyleClass().add("send-btn");
        welcomeSend.setText(null);
        welcomeSend.setGraphic(sendGlyph());
        welcomeSend.setOnAction(e -> startFromWelcome());
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox toolbar = new HBox(10, iconButton("＋", "引用文件", () -> referenceFile(welcomeInput)),
                iconButton("📎", "添加附件", () -> referenceFile(welcomeInput)), modeMenu, space, welcomeModelMenu, welcomeSend);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        VBox card = new VBox(6, welcomeInput, toolbar);
        card.getStyleClass().add("composer-card");
        card.setPrefWidth(780);
        card.setMaxWidth(780);
        card.setPadding(new Insets(12, 14, 12, 14));
        bindCardFocus(card, welcomeInput);

        HBox chips = new HBox(8,
                chipButton("解释本项目架构", "解释本项目的架构与核心模块职责"),
                chipButton("查找潜在缺陷", "查找当前工作区的潜在缺陷与并发风险，并给出修复建议"),
                chipButton("补充单元测试", "为核心模块补充单元测试并运行验证"));
        chips.setAlignment(Pos.CENTER);
        chips.getStyleClass().add("quick-chips");

        // 输入卡沉底 + 卡下工作区行，对齐参考桌面端欢迎页布局。
        MenuButton wsLink = workspaceMenuInstance("workspace-link");
        wsLink.setGraphic(svgIcon(FOLDER_ICON));
        Button continueLast = ghostButton("继续上次会话", () -> openDialog(defaultWorkDir, null, true, null));
        continueLast.getStyleClass().add("workspace-link");
        HBox workspaceRow = new HBox(14, wsLink, continueLast);
        workspaceRow.setAlignment(Pos.CENTER_LEFT);
        workspaceRow.setMaxWidth(780);
        workspaceRow.setPadding(new Insets(2, 6, 0, 6));
        VBox bottom = new VBox(10, chips, card, workspaceRow);
        bottom.setAlignment(Pos.CENTER);
        bottom.setPadding(new Insets(0, 40, 24, 40));
        return bottom;
    }

    private void startFromWelcome() {
        String text = welcomeInput.getText().strip();
        if (text.isEmpty()) {
            flash("先描述要完成的任务，或点击“打开项目…”");
            return;
        }
        openDialog(defaultWorkDir, null, false, text);
    }

    /**
     * 欢迎页快捷任务芯片：一键填入常见任务描述，降低首任务启动成本。
     */
    private Button chipButton(String label, String task) {
        Button button = ghostButton(label, () -> {
            welcomeInput.setText(task);
            welcomeInput.requestFocus();
        });
        button.getStyleClass().add("chip");
        return button;
    }

    /**
     * 全局快捷键：⌘N 新任务 / ⌘B 侧边栏 / ⌘I 详情抽屉 / ⌘F 搜索。
     */
    private void installShortcuts(Scene scene) {
        scene.getAccelerators().put(KeyCombination.keyCombination("Shortcut+N"),
                () -> openDialog(defaultWorkDir, null, false, welcomeInput.getText()));
        scene.getAccelerators().put(KeyCombination.keyCombination("Shortcut+B"),
                () -> setSidebarCollapsed(!sidebarCollapsed));
        scene.getAccelerators().put(KeyCombination.keyCombination("Shortcut+I"), () -> {
            if (selected != null) setInspectorVisible(!inspectorVisible);
            else flash("详情抽屉在会话视图中可用");
        });
        scene.getAccelerators().put(KeyCombination.keyCombination("Shortcut+F"), () -> {
            search.setVisible(true);
            search.setManaged(true);
            search.requestFocus();
        });
    }

    /**
     * 新任务权限模式：默认逐次审批，可切自动（等价 --yolo），随偏好持久化。
     */
    private void rebuildModeMenu() {
        modeMenu.getItems().clear();
        MenuItem approve = new MenuItem("需要审批：每次工具操作都确认");
        approve.setOnAction(e -> setPermissionMode("approve"));
        MenuItem yolo = new MenuItem("自动（完全访问）：工具操作自动批准");
        yolo.setOnAction(e -> setPermissionMode("yolo"));
        modeMenu.getItems().addAll(approve, yolo);
        updateModeMenuText();
    }

    private void setPermissionMode(String value) {
        permissionMode = value;
        updateModeMenuText();
        refreshStats();
        persistPreferences();
        flash("yolo".equals(value) ? "新任务将自动批准工具操作，请留意风险命令"
                : "新任务将对工具操作逐次请求审批");
    }

    private void updateModeMenuText() {
        boolean yolo = "yolo".equals(permissionMode);
        modeMenu.setText((yolo ? "完全访问" : "需要审批") + "  ▾");
        modeMenu.getStyleClass().remove("warn");
        if (yolo) modeMenu.getStyleClass().add("warn");
    }

    private void updateWorkspaceMenu() {
        String text = defaultWorkDir == null ? "选择工作区（可选）" : dirName(defaultWorkDir) + "  ▾";
        for (MenuButton menu : workspaceMenus) menu.setText(text);
    }

    private static String dirName(Path path) {
        Path name = path.toAbsolutePath().normalize().getFileName();
        return name == null ? path.toString() : name.toString();
    }

    private static String initialOf(Path path) {
        if (path == null) return "J";
        String name = dirName(path);
        return name.isEmpty() ? "J" : name.substring(0, 1).toUpperCase(Locale.ROOT);
    }

    private void refreshWorkspaceItems(MenuButton menu) {
        menu.getItems().clear();
        MenuItem choose = new MenuItem("选择目录…");
        choose.setOnAction(e -> chooseWorkspace());
        menu.getItems().add(choose);
        async(service.listSessions("", false), rows -> {
            List<String> projects = rows.stream().map(JimiApplicationService.SessionInfo::project).distinct().limit(6).toList();
            if (projects.isEmpty()) return;
            menu.getItems().add(new SeparatorMenuItem());
            for (String project : projects) {
                boolean active = defaultWorkDir != null && Path.of(project).toAbsolutePath().normalize()
                        .equals(defaultWorkDir.toAbsolutePath().normalize());
                MenuItem item = new MenuItem((active ? "✓ " : "📁 ") + Path.of(project).getFileName());
                item.setOnAction(e -> setWorkspace(Path.of(project)));
                menu.getItems().add(item);
            }
        });
    }

    private void chooseWorkspace() {
        DirectoryChooser chooser = new DirectoryChooser();
        java.io.File picked = chooser.showDialog(stage);
        if (picked != null) setWorkspace(picked.toPath());
    }

    private void setWorkspace(Path path) {
        defaultWorkDir = path;
        updateWorkspaceMenu();
        sidebarAvatarText.setText(initialOf(path));
        welcomeFooter.update(path, "本地模式");
        persistPreferences();
        flash("工作区已切换为 " + path);
    }

    private HBox chatHeader() {
        sessionTitle.getStyleClass().add("chat-title");
        sessionPath.getStyleClass().add("muted");
        runBadge.getStyleClass().add("run-badge");
        runBadge.setVisible(false);
        modeChip.getStyleClass().add("mode-chip");
        modeChip.setVisible(false);
        VBox titles = new VBox(2, sessionTitle, sessionPath);
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        resumeButton = ghostButton("继续运行", () -> {
            if (selected != null) openDialog(selected.client().getWorkDir(), selected.id(), false, null);
        });
        HBox box = new HBox(12, titles, space, modeChip, runBadge, resumeButton);
        box.getStyleClass().add("chat-header");
        box.setAlignment(Pos.CENTER_LEFT);
        // 右侧预留窗口级图标组（topActions）的悬浮宽度，避免运行徽标与图标重叠。
        box.setPadding(new Insets(12, 170, 12, 20));
        return box;
    }

    private void sessionMenu() {
        ContextMenu menu = new ContextMenu();
        MenuItem pin = new MenuItem(pinned.contains(selectedId) ? "取消置顶" : "置顶会话");
        pin.setOnAction(e -> togglePin(selectedId));
        MenuItem rename = new MenuItem("重命名会话");
        rename.setOnAction(e -> rename(selectedId, sessionTitle.getText()));
        MenuItem remove = new MenuItem("删除会话");
        remove.getStyleClass().add("danger-item");
        remove.setOnAction(e -> deleteSession(selectedId, sessionTitle.getText()));
        MenuItem configure = new MenuItem("模型 / Agent 配置");
        configure.setOnAction(e -> sessionSettings());
        MenuItem close = new MenuItem("关闭会话");
        close.setOnAction(e -> closeSelected());
        menu.getItems().addAll(pin, new SeparatorMenuItem(), rename, remove, configure, new SeparatorMenuItem(), close);
        menu.show(stage, stage.getX() + stage.getWidth() - 160, stage.getY() + 96);
    }

    private VBox messagesArea() {
        history.setCellFactory(list -> new MessageCell(this::retryAt, this::editResend));
        history.getStyleClass().add("message-list");
        Label emptyHistory = new Label("还没有对话记录");
        emptyHistory.getStyleClass().add("muted");
        history.setPlaceholder(emptyHistory);
        more.getStyleClass().add("link-btn");
        more.setVisible(false);
        more.setManaged(false);
        more.setOnAction(e -> loadHistory(false));

        live.setEditable(false);
        live.setWrapText(true);
        live.setPrefRowCount(6);
        live.getStyleClass().add("live-text");
        live.setOnScroll(event -> {
            // 上滚暂停自动跟随；滚回底部则恢复跟随，免去找“回到最新”按钮。
            if (event.getDeltaY() > 0) followOutput = false;
            else if (live.getScrollTop() >= liveScrollMax() - 4) followOutput = true;
        });
        liveLabel.getStyleClass().add("muted");
        liveLabel.setText("正在生成…");
        liveCard.getStyleClass().add("live-card");
        liveCard.getChildren().addAll(liveLabel, live);
        Button backToLatest = ghostButton("↓ 回到最新", () -> {
            followOutput = true;
            scrollLiveToEnd(true);
        });
        liveCard.getChildren().add(backToLatest);
        liveCard.setVisible(false);
        liveCard.setManaged(false);

        interactionsTitle.getStyleClass().add("interactions-title");
        interactionsTitle.setVisible(false);
        interactionsTitle.setManaged(false);
        interactions.getStyleClass().add("interactions");

        approvals.setContent(interactions);
        approvals.getStyleClass().add("flat-scroll");
        approvals.setFitToWidth(true);
        // 面板高度跟随内容实测高度（封顶 260、超出滚动）；min=pref 防被消息区压缩为零高度。
        interactions.heightProperty().addListener((observable, previous, value) -> {
            if (approvals.isVisible() && value.doubleValue() > 1) {
                double height = Math.min(260, Math.max(96, value.doubleValue()));
                approvals.setMinHeight(height);
                approvals.setPrefHeight(height);
            }
        });
        approvals.setVisible(false);
        approvals.setManaged(false);

        // 运行终态错误的持久提示卡：避免“只有用户气泡、无任何回复”的困惑。
        runErrorCard.getStyleClass().add("run-error-card");
        runErrorCard.setVisible(false);
        runErrorCard.setManaged(false);

        VBox box = new VBox(8, more, history, liveCard, interactionsTitle, approvals, runErrorCard);
        box.getStyleClass().add("messages-area");
        box.setPadding(new Insets(10, 20, 0, 20));
        VBox.setVgrow(history, Priority.ALWAYS);
        // 流式卡/审批卡出现会压缩消息区高度：跟随开启时重新贴底，避免最新消息被挤出可视区。
        history.heightProperty().addListener((observable, previous, value) -> {
            if (followOutput && !history.getItems().isEmpty()) scrollHistoryToEnd();
        });
        return box;
    }

    private VBox composerCard() {
        composer.getStyleClass().add("composer");
        composer.setPromptText("给 Jimi 发送消息，或输入 / 命令…");
        composer.setWrapText(true);
        composer.setPrefRowCount(3);
        bindAutoGrow(composer, 3, 10);
        composer.setOnKeyPressed(e -> {
            // 与欢迎页一致：Enter 发送、Shift+Enter 换行，⌘/Ctrl+Enter 同样发送。
            if (e.getCode() == KeyCode.ENTER && !e.isShiftDown()) {
                e.consume();
                submit();
            }
        });
        send.getStyleClass().add("send-btn");
        send.setText(null);
        send.setGraphic(sendGlyph());
        send.disableProperty().bind(composer.textProperty().isEmpty().or(composer.disabledProperty()));
        send.setOnAction(e -> submit());
        stop.getStyleClass().add("stop-btn");
        stop.setText(null);
        stop.setGraphic(stopGlyph());
        stop.setVisible(false);
        stop.setManaged(false);
        stop.setOnAction(e -> {
            if (selected == null) return;
            String runId = selected.snapshot().run().runId();
            if (runId == null) {
                flash("当前没有运行中的任务");
                return;
            }
            async(selected.client().cancel(runId), state -> flash(state.status()));
        });
        attach.getStyleClass().add("icon-btn");
        attach.setOnAction(e -> referenceFile(composer));
        Tooltip.install(attach, new Tooltip("附加文件引用：在光标处插入 @路径"));
        rebuildModelMenu();
        modelMenu.getStyleClass().add("model-menu");
        hintBadge.getStyleClass().add("muted");
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox toolbar = new HBox(10, attach, hintBadge, space, modelMenu, stop, send);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        VBox box = new VBox(6, composer, toolbar);
        box.getStyleClass().add("composer-card");
        box.setPadding(new Insets(12, 14, 12, 14));
        bindCardFocus(box, composer);
        return box;
    }

    /**
     * 输入区聚焦时为外层卡片加焦点环样式，对齐主流桌面端输入框的高亮反馈。
     */
    private void bindCardFocus(VBox card, TextArea input) {
        input.focusedProperty().addListener((observable, previous, focused) -> {
            card.getStyleClass().remove("card-focused");
            if (focused) card.getStyleClass().add("card-focused");
        });
    }

    /**
     * 输入栏的模型直切菜单：空闲会话立即重建，运行中会话仅记录为新建会话默认。
     */
    private void rebuildModelMenu() {
        for (MenuButton menu : List.of(modelMenu, welcomeModelMenu)) {
            menu.getItems().clear();
            for (String name : service.modelNames()) {
                MenuItem item = new MenuItem(name);
                item.setOnAction(e -> switchModel(name));
                menu.getItems().add(item);
            }
            if (!menu.getItems().isEmpty()) menu.getItems().add(new SeparatorMenuItem());
            MenuItem manage = new MenuItem("管理模型配置…");
            manage.setOnAction(e -> settings());
            menu.getItems().add(manage);
        }
        updateModelMenuText();
    }

    private void updateModelMenuText() {
        String current = selected != null ? selected.client().getModelName()
                : defaultModel != null ? defaultModel : "默认模型";
        String text = "⚡ " + current + "  ▾";
        modelMenu.setText(text);
        welcomeModelMenu.setText(text);
    }

    private void switchModel(String value) {
        defaultModel = value;
        updateModelMenuText();
        persistPreferences();
        SessionHandle handle = selected;
        if (handle == null) {
            flash("已设为新建会话默认模型：" + value);
            return;
        }
        var run = handle.snapshot().run();
        if (run.runId() != null && !run.terminal()) {
            flash("任务运行中；" + value + " 将用于之后新建的会话");
            return;
        }
        confirm("切换会话模型", "将重建当前会话配置为 " + value + "（历史保留，临时授权清空）。", () ->
                async(service.reconfigureSession(handle.id(), value, null), next -> {
                    selectOpened(next);
                    updateModelMenuText();
                    flash("会话模型已切换为 " + value);
                }));
    }

    private void togglePin(String id) {
        if (id == null) return;
        if (!pinned.remove(id)) pinned.add(id);
        persistPreferences();
        refreshSessions(search.getText());
    }

    /**
     * 偏好即时落盘，避免异常退出丢失置顶/默认模型；退出时统一再保存一次。
     */
    private void persistPreferences() {
        if (closing) return;
        preferences.save(preferencesState()).subscribeOn(Schedulers.boundedElastic()).subscribe(v -> {
        }, error -> {
        });
    }

    private DesktopPreferences.State preferencesState() {
        return new DesktopPreferences.State(stage.getWidth(), stage.getHeight(), dark, Map.copyOf(drafts),
                notifications.isSelected(), List.copyOf(pinned), defaultModel, permissionMode,
                defaultWorkDir == null ? null : defaultWorkDir.toString(), inspectorVisible, sidebarCollapsed);
    }

    private void setInspectorVisible(boolean visible) {
        inspectorVisible = visible;
        inspectorPane.setVisible(visible);
        inspectorPane.setManaged(visible);
        if (visible) {
            if (preview == null) refreshChanges();
            // 抽屉打开立即重投快照，活动/审批不必等到下一次状态变更。
            if (selectedId != null) watcher.invalidate(selectedId);
        }
        if (preferencesLoaded) persistPreferences();
    }

    private VBox inspector() {
        activity.setCellFactory(list -> new ListCell<>() {
            @Override
            protected void updateItem(SessionHandle.Activity item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                Label title = new Label(activityLabel(item.type()) + " · " + item.agent());
                title.getStyleClass().add("session-title");
                String first = item.text() == null ? "" : item.text().lines().findFirst().orElse("");
                Label previewLabel = new Label(first.length() > 72 ? first.substring(0, 72) + "…" : first);
                previewLabel.getStyleClass().add("muted");
                previewLabel.setWrapText(true);
                previewLabel.setMaxWidth(300);
                VBox box = new VBox(2, title, previewLabel);
                if ("error".equals(item.type())) box.getStyleClass().add("warn-note");
                setGraphic(box);
            }
        });
        activitySummary.getStyleClass().add("muted");
        diff.setPrefHeight(240);
        checkpoint.setPromptText("选择检查点");
        checkpoint.setMaxWidth(Double.MAX_VALUE);
        checkpoint.setConverter(new StringConverter<>() {
            @Override
            public String toString(Checkpoint value) {
                if (value == null) return "";
                String summary = value.summary() == null ? "" : value.summary();
                return "#" + value.id() + " · " + value.toolName() + " · " + value.getFormattedTime()
                        + (summary.isBlank() ? "" : " · " + (summary.length() > 24 ? summary.substring(0, 24) + "…" : summary));
            }

            @Override
            public Checkpoint fromString(String value) {
                return null;
            }
        });
        checkpoint.setCellFactory(list -> new ListCell<>() {
            @Override
            protected void updateItem(Checkpoint item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    return;
                }
                setText("#" + item.id() + " · " + item.toolName() + " · " + item.getFormattedTime()
                        + " · " + item.files().size() + " 个文件");
            }
        });
        checkpointDetail.getStyleClass().add("muted");
        checkpointDetail.setWrapText(true);
        checkpointDetail.setMaxWidth(320);
        checkpoint.valueProperty().addListener((observable, previous, value) -> checkpointDetail.setText(value == null ? ""
                : value.summary() + " · 含 " + value.files().size() + " 个文件快照，回滚将覆盖并校验这些文件"));
        Button refresh = ghostButton("刷新改动", this::refreshChanges);
        Button copyDiff = ghostButton("复制 Diff", () -> {
            diff.copy();
            flash("Diff 已复制");
        });
        HBox changesToolbar = new HBox(8, refresh, copyDiff);
        hideNoise.getStyleClass().add("check-inline");
        hideNoise.setSelected(true);
        hideNoise.setOnAction(e -> applyDiffView());
        fileMenu.getStyleClass().add("model-menu");
        fileMenu.setOnShowing(e -> rebuildFileMenu());
        HBox filterRow = new HBox(8, hideNoise, fileMenu);
        filterRow.setAlignment(Pos.CENTER_LEFT);
        Button rewind = ghostButton("↩ 回滚到检查点…", this::rewind);
        rewind.getStyleClass().add("danger-btn");
        Label title = new Label("改动与回滚");
        title.getStyleClass().add("interactions-title");
        VBox changesBox = new VBox(10, title, changesToolbar, filterRow, diff, checkpoint, checkpointDetail, rewind);
        changesBox.setPadding(new Insets(4, 0, 0, 0));
        VBox.setVgrow(diff, Priority.ALWAYS);

        Label activityTitle = new Label("执行活动");
        activityTitle.getStyleClass().add("interactions-title");
        inspectorPane.getStyleClass().add("inspector");
        inspectorPane.getChildren().addAll(activityTitle, activitySummary, activity, changesBox);
        inspectorPane.setPadding(new Insets(14, 14, 14, 14));
        inspectorPane.setPrefWidth(360);
        VBox.setVgrow(activity, Priority.ALWAYS);
        inspectorPane.setVisible(false);
        inspectorPane.setManaged(false);
        return inspectorPane;
    }

    // ==================== 底部状态栏 ====================

    private HBox statusBar() {
        Label brand = new Label("Jimi Desktop");
        brand.getStyleClass().add("status-brand");
        taskSummary.getStyleClass().add("muted");
        taskSummary.getStyleClass().add("clickable");
        Tooltip.install(taskSummary, new Tooltip("点击跳转到最近活跃的后台任务"));
        taskSummary.setOnMouseClicked(event -> {
            if (lastActiveId != null && selectById(lastActiveId)) return;
            List<SessionHandle> handles = taskHandles;
            if (!handles.isEmpty()) selectOpened(handles.get(handles.size() - 1));
            else flash("没有运行中的后台任务");
        });
        notifications.getStyleClass().add("check-inline");
        notifications.setSelected(true);
        notifications.selectedProperty().addListener((observable, previous, value) -> {
            if (preferencesLoaded) persistPreferences();
        });
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        status.getStyleClass().add("muted");
        HBox box = new HBox(16, brand, taskSummary, space, notifications, status);
        box.getStyleClass().add("status-bar");
        box.setAlignment(Pos.CENTER_LEFT);
        box.setPadding(new Insets(8, 20, 8, 20));
        return box;
    }

    // ==================== 会话打开 / 选择 ====================

    private void openDialog(Path project, String sessionId, boolean continueLast, String initialTask) {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle(sessionId == null && !continueLast ? "新任务" : "打开会话");
        Path initialDir = project != null ? project : defaultWorkDir != null ? defaultWorkDir : Path.of(System.getProperty("user.dir"));
        TextField directory = new TextField(initialDir.toString());
        Button browse = ghostButton("选择目录…", () -> {
            DirectoryChooser chooser = new DirectoryChooser();
            java.io.File picked = chooser.showDialog(stage);
            if (picked != null) directory.setText(picked.toString());
        });
        MenuButton recent = new MenuButton("最近");
        recent.getStyleClass().add("model-menu");
        recent.setOnShowing(e -> refreshRecentDirs(recent, directory));
        HBox dirRow = new HBox(8, directory, browse, recent);
        dirRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(directory, Priority.ALWAYS);
        Label dirError = new Label("目录不存在，请通过“选择目录”或“最近”重新选择");
        dirError.getStyleClass().addAll("muted", "warn-note");
        dirError.setWrapText(true);
        dirError.setVisible(false);
        dirError.setManaged(false);
        directory.textProperty().addListener((observable, previous, value) -> {
            boolean bad = value != null && !value.isBlank() && !Files.isDirectory(Path.of(value.strip()));
            dirError.setVisible(bad);
            dirError.setManaged(bad);
        });

        // 模型选择器：改用 MenuButton（对话框内 ComboBox 弹层存在选中项不可见缺陷）；
        // 选中后记为新建任务默认模型并持久化，下次打开自动预选。
        boolean useLaunchOptions = !launchOptionsConsumed;
        String[] pickedModel = {useLaunchOptions && options.model != null ? options.model
                : defaultModel != null && service.modelNames().contains(defaultModel) ? defaultModel : null};
        MenuButton modelPick = new MenuButton();
        modelPick.getStyleClass().add("model-menu");
        modelPick.setMaxWidth(Double.MAX_VALUE);
        Runnable syncModelText = () -> modelPick.setText(pickedModel[0] == null
                ? "默认模型（可选，选择后记住）  ▾" : "⚡ " + pickedModel[0] + "  ▾");
        for (String name : service.modelNames()) {
            MenuItem item = new MenuItem(name);
            item.setOnAction(e -> {
                pickedModel[0] = name;
                syncModelText.run();
            });
            modelPick.getItems().add(item);
        }
        if (!modelPick.getItems().isEmpty()) modelPick.getItems().add(new SeparatorMenuItem());
        MenuItem clearModel = new MenuItem("不指定（跟随全局默认）");
        clearModel.setOnAction(e -> {
            pickedModel[0] = null;
            syncModelText.run();
        });
        MenuItem manageModel = new MenuItem("管理模型配置…");
        manageModel.setOnAction(e -> settings());
        modelPick.getItems().addAll(clearModel, manageModel);
        syncModelText.run();

        TextField agent = new TextField(!useLaunchOptions || options.agentFile == null ? "" : options.agentFile.toString());
        agent.setPromptText("Agent 文件（可选）");
        CheckBox isolated = new CheckBox("创建独立 Worktree（基于 HEAD，不带入未提交改动）· 可选");
        isolated.setSelected(useLaunchOptions && options.worktree);
        isolated.setDisable(sessionId != null || continueLast);
        CheckBox trust = new CheckBox("我信任此项目，允许加载其中的 Hook、脚本和 MCP 配置");
        Label required = new Label("必选");
        required.getStyleClass().addAll("badge", "warn-note");
        HBox trustRow = new HBox(8, trust, required);
        trustRow.setAlignment(Pos.CENTER_LEFT);
        Label note = new Label("任务在本机独立运行；同目录并行修改请使用 Worktree。首次执行工具仍会请求审批。项目目录与信任勾选为必选；模型、Agent、Worktree 均可选。");
        note.setWrapText(true);
        note.getStyleClass().add("muted");
        boolean noModels = service.modelNames().isEmpty();
        VBox form = new VBox(10, new Label("项目目录（必选）"), dirRow, dirError,
                new Label("模型 / Agent（可选）"), modelPick, agent, isolated, trustRow, note);
        if (noModels) {
            // 无模型时任务必然以 LLMNotSet 终态结束（表现为“没有回复”），在入口前置拦截并给出设置入口。
            Label missing = new Label("未检测到模型配置：没有模型时任务无法运行，会立即以“无回复”结束。请先添加模型（保存到 ~/.jimi/config.yml）。");
            missing.setWrapText(true);
            missing.getStyleClass().addAll("muted", "warn-note");
            form.getChildren().addAll(missing, ghostButton("打开模型设置…", this::settings));
        }
        form.setPrefWidth(560);
        dialog.getDialogPane().setContent(form);
        dialog.getDialogPane().getButtonTypes().addAll(sessionId == null && !continueLast ? new ButtonType("开始任务", ButtonBar.ButtonData.OK_DONE) : ButtonType.OK, ButtonType.CANCEL);
        BooleanBinding dirOk = Bindings.createBooleanBinding(
                () -> {
                    String text = directory.getText().strip();
                    return !text.isEmpty() && Files.isDirectory(Path.of(text));
                },
                directory.textProperty());
        dialog.getDialogPane().lookupButton(dialog.getDialogPane().getButtonTypes().get(0)).disableProperty()
                .bind(trust.selectedProperty().not().or(dirOk.not()).or(new SimpleBooleanProperty(noModels)));
        dialog.setOnHidden(e -> {
            if (dialog.getResult() == null) return;
            ButtonType start = sessionId == null && !continueLast ? dialog.getDialogPane().getButtonTypes().get(0) : ButtonType.OK;
            if (!dialog.getResult().equals(start) && !dialog.getResult().equals(ButtonType.OK)) return;
            flash("正在初始化会话…");
            if (pickedModel[0] != null && !pickedModel[0].equals(defaultModel)) {
                defaultModel = pickedModel[0]; // 记住本次选择，下次打开面板自动预选。
                updateModelMenuText();
                persistPreferences();
            }
            Path selectedAgent = agent.getText().isBlank() ? null : Path.of(agent.getText());
            var request = new JimiApplicationService.OpenSessionRequest(Path.of(directory.getText().strip()), sessionId,
                    continueLast, pickedModel[0], selectedAgent, (useLaunchOptions && options.yolo) || "yolo".equals(permissionMode),
                    useLaunchOptions && options.mcpConfigs != null && !options.mcpConfigs.isEmpty()
                            ? options.mcpConfigs : defaultMcpConfigs(), true, isolated.isSelected());
            launchOptionsConsumed = true;
            async(service.openSession(request), handle -> {
                selectOpened(handle);
                if (initialTask != null && !initialTask.isBlank()) {
                    composer.setText(initialTask);
                    welcomeInput.clear();
                } else if (useLaunchOptions && options.command != null) composer.setText(options.command);
                refreshSessions("");
                flash("会话已就绪");
            });
        });
        dialog.show();
    }

    /**
     * 新任务面板“最近”菜单：近期项目目录，点击回填目录输入框。
     */
    private void refreshRecentDirs(MenuButton menu, TextField directory) {
        menu.getItems().clear();
        async(service.listSessions("", false), rows -> {
            List<String> projects = rows.stream().map(JimiApplicationService.SessionInfo::project).distinct().limit(6).toList();
            if (projects.isEmpty()) {
                MenuItem empty = new MenuItem("暂无最近目录");
                empty.setDisable(true);
                menu.getItems().add(empty);
                return;
            }
            for (String project : projects) {
                MenuItem item = new MenuItem(Path.of(project).getFileName() + "  ·  " + project);
                item.setOnAction(e -> directory.setText(project));
                menu.getItems().add(item);
            }
        });
    }

    // ==================== 扩展管理：Skills / MCP ====================

    /**
     * 用户全局 MCP 配置：新会话启动时自动注入；运行中会话保持启动时快照。
     */
    private Path mcpConfigPath() {
        return Path.of(System.getProperty("user.home"), ".jimi", "mcp.json");
    }

    private List<Path> defaultMcpConfigs() {
        return Files.exists(mcpConfigPath()) ? List.of(mcpConfigPath()) : List.of();
    }

    private MCPConfig readMcpConfig() throws java.io.IOException {
        Path path = mcpConfigPath();
        if (!Files.exists(path)) return MCPConfig.builder().mcpServers(new LinkedHashMap<>()).build();
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(path.toFile(), MCPConfig.class);
    }

    private void writeMcpConfig(MCPConfig config) throws java.io.IOException {
        Path path = mcpConfigPath();
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "mcp-", ".tmp");
        try {
            new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), config);
            Files.move(temp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * 技能管理对话框：全局技能列表 + 安装（目录/URL/GitHub）+ 卸载 + 查看内容。
     */
    private void skillsDialog() {
        SkillRegistry registry = context.getBean(SkillRegistry.class);
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("技能管理");
        ListView<SkillSpec> list = new ListView<>();
        list.getStyleClass().add("session-list");
        list.setCellFactory(l -> new ListCell<>() {
            @Override
            protected void updateItem(SkillSpec item, boolean empty) {
                super.updateItem(item, empty);
                setText(null);
                setGraphic(null);
                if (empty || item == null) return;
                Label name = new Label(item.getName());
                name.getStyleClass().add("session-title");
                Label desc = new Label(item.getDescription() == null ? "" : item.getDescription());
                desc.getStyleClass().add("muted");
                desc.setWrapText(true);
                desc.setMaxWidth(500);
                Label meta = new Label("作用域 " + item.getScope()
                        + (item.getCategory() == null || item.getCategory().isBlank() ? "" : " · " + item.getCategory())
                        + (item.getSkillFilePath() == null ? "" : " · " + item.getSkillFilePath()));
                meta.getStyleClass().add("muted");
                setGraphic(new VBox(2, name, desc, meta));
            }
        });
        Runnable refresh = () -> list.getItems().setAll(registry.getAllSkills());
        refresh.run();
        Button installDir = ghostButton("从目录安装…", () -> {
            DirectoryChooser chooser = new DirectoryChooser();
            java.io.File picked = chooser.showDialog(stage);
            if (picked == null) return;
            async(Mono.fromCallable(() -> registry.install(picked.toPath())),
                    spec -> {
                        refresh.run();
                        flash("已安装技能：" + spec.getName());
                    });
        });
        Button installUrl = ghostButton("从 URL / GitHub 安装…", () -> {
            TextInputDialog input = new TextInputDialog();
            input.initOwner(stage);
            input.setHeaderText("压缩包 URL（https://…zip）或 GitHub 规格（owner/repo）");
            input.setOnHidden(e -> {
                String value = input.getResult();
                if (value == null || value.isBlank()) return;
                async(Mono.fromCallable(() -> installSkillFromSource(value.strip())),
                        spec -> {
                            refresh.run();
                            flash("已安装技能：" + spec.getName());
                        });
            });
            input.show();
        });
        Button uninstall = ghostButton("卸载", () -> {
            SkillSpec pickedSkill = list.getSelectionModel().getSelectedItem();
            if (pickedSkill == null) {
                flash("先选择要卸载的技能");
                return;
            }
            confirm("卸载技能", "将从全局目录与注册表移除 " + pickedSkill.getName() + "；项目级技能不受影响。", () ->
                    async(Mono.fromRunnable(() -> registry.uninstall(pickedSkill.getName())),
                            ok -> {
                                refresh.run();
                                flash("已卸载：" + pickedSkill.getName());
                            }));
        });
        Button detail = ghostButton("查看内容", () -> {
            SkillSpec pickedSkill = list.getSelectionModel().getSelectedItem();
            if (pickedSkill == null) return;
            Alert alert = new Alert(Alert.AlertType.INFORMATION,
                    pickedSkill.getContent() == null ? "（无内容）" : pickedSkill.getContent(), ButtonType.OK);
            alert.initOwner(stage);
            alert.setTitle(pickedSkill.getName());
            alert.setHeaderText(pickedSkill.getDescription());
            alert.getDialogPane().setPrefWidth(640);
            alert.show();
        });
        Label hint = new Label("全局技能对注册表即时生效；运行中会话使用启动时的工作区快照，新会话才会携带变更。");
        hint.getStyleClass().add("muted");
        hint.setWrapText(true);
        HBox toolbar = new HBox(8, installDir, installUrl, uninstall, detail);
        list.setPrefHeight(320);
        VBox content = new VBox(10, toolbar, list, hint);
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    private SkillSpec installSkillFromSource(String source) {
        SkillsInstaller installer = context.getBean(SkillsInstaller.class);
        if (source.startsWith("http://") || source.startsWith("https://"))
            return installer.installFromUrl(source, null);
        return installer.installFromGitHub(source);
    }

    /**
     * 子 Agent 管理对话框：列出内置与用户级 Agent，支持查看详情、新建与删除用户级 Agent。
     */
    private void agentsDialog() {
        AgentRegistry registry = context.getBean(AgentRegistry.class);
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("子 Agent 管理");
        ListView<AgentRegistry.AgentInfo> list = new ListView<>();
        list.getStyleClass().add("session-list");
        list.setCellFactory(l -> new ListCell<>() {
            @Override
            protected void updateItem(AgentRegistry.AgentInfo item, boolean empty) {
                super.updateItem(item, empty);
                setText(null);
                setGraphic(null);
                if (empty || item == null) return;
                Label name = new Label(item.name() + "  ·  " + (item.userLevel() ? "用户级" : "内置"));
                name.getStyleClass().add("session-title");
                Label desc = new Label(item.description() == null || item.description().isBlank() ? "（无描述）" : item.description());
                desc.getStyleClass().add("muted");
                desc.setWrapText(true);
                desc.setMaxWidth(520);
                StringBuilder meta = new StringBuilder();
                meta.append(item.model() == null || item.model().isBlank() ? "默认模型" : item.model());
                meta.append(" · 工具 ").append(item.tools().size());
                if (!item.subagents().isEmpty()) meta.append(" · 子 Agent ").append(item.subagents().size());
                meta.append(" · ").append(item.source());
                Label metaLabel = new Label(meta.toString());
                metaLabel.getStyleClass().add("muted");
                metaLabel.setWrapText(true);
                metaLabel.setMaxWidth(520);
                setGraphic(new VBox(2, name, desc, metaLabel));
            }
        });
        Runnable refresh = () -> async(Mono.fromCallable(registry::listManageableAgents),
                agents -> list.getItems().setAll(agents));
        refresh.run();
        Button create = ghostButton("新建子 Agent…", () -> agentCreateDialog(registry, refresh));
        Button detail = ghostButton("查看详情", () -> {
            AgentRegistry.AgentInfo picked = list.getSelectionModel().getSelectedItem();
            if (picked == null) {
                flash("先选择一个 Agent");
                return;
            }
            Alert alert = new Alert(Alert.AlertType.INFORMATION, agentDetailText(picked), ButtonType.OK);
            alert.initOwner(stage);
            alert.setTitle(picked.name());
            alert.setHeaderText(picked.description());
            alert.getDialogPane().setPrefWidth(640);
            alert.show();
        });
        Button delete = ghostButton("删除", () -> {
            AgentRegistry.AgentInfo picked = list.getSelectionModel().getSelectedItem();
            if (picked == null) {
                flash("先选择要删除的 Agent");
                return;
            }
            if (!picked.userLevel()) {
                flash("内置 Agent 不可删除");
                return;
            }
            confirm("删除子 Agent", "将从 ~/.jimi/agents 永久删除 " + picked.name() + "；运行中会话不受影响。", () ->
                    async(registry.deleteAgent(picked.name()),
                            ok -> {
                                refresh.run();
                                flash("已删除：" + picked.name());
                            }));
        });
        Label hint = new Label("用户级子 Agent 保存在 ~/.jimi/agents，新会话启动时自动扫描注入；内置 Agent 只读。运行中会话保持启动时快照。");
        hint.getStyleClass().add("muted");
        hint.setWrapText(true);
        HBox toolbar = new HBox(8, create, detail, delete);
        list.setPrefHeight(340);
        VBox content = new VBox(10, toolbar, list, hint);
        content.setPrefWidth(600);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    /**
     * 将 Agent 摘要渲染为可读的多行详情（名称/来源/模型/工具/子 Agent）。
     */
    private String agentDetailText(AgentRegistry.AgentInfo info) {
        StringBuilder sb = new StringBuilder();
        sb.append("名称: ").append(info.name()).append("\n");
        sb.append("来源: ").append(info.userLevel() ? "用户级" : "内置").append("  (").append(info.source()).append(")\n");
        sb.append("模型: ").append(info.model() == null || info.model().isBlank() ? "（继承默认）" : info.model()).append("\n\n");
        sb.append("工具 (").append(info.tools().size()).append("):\n");
        if (info.tools().isEmpty()) sb.append("  （无）\n");
        else info.tools().forEach(t -> sb.append("  • ").append(t).append("\n"));
        sb.append("\n子 Agent (").append(info.subagents().size()).append("):\n");
        if (info.subagents().isEmpty()) sb.append("  （无）\n");
        else info.subagents().forEach((k, v) -> sb.append("  • ").append(k)
                .append(v == null || v.isBlank() ? "" : " - " + v).append("\n"));
        return sb.toString();
    }

    /**
     * 新建子 Agent 表单：写入 ~/.jimi/agents 并注册；模型用 MenuButton 避免 ComboBox 弹层渲染缺陷。
     */
    private void agentCreateDialog(AgentRegistry registry, Runnable refresh) {
        Dialog<ButtonType> form = new Dialog<>();
        form.initOwner(stage);
        form.setTitle("新建子 Agent");
        TextField name = new TextField();
        name.setPromptText("Agent 名称，例如 Security-Agent");
        TextField description = new TextField();
        description.setPromptText("一句话描述该 Agent 的职责");
        MenuButton model = new MenuButton("（继承默认模型）");
        model.setMaxWidth(Double.MAX_VALUE);
        String[] chosenModel = {null};
        MenuItem inherit = new MenuItem("（继承默认模型）");
        inherit.setOnAction(e -> {
            chosenModel[0] = null;
            model.setText("（继承默认模型）");
        });
        model.getItems().add(inherit);
        for (String m : service.modelNames()) {
            MenuItem item = new MenuItem(m);
            item.setOnAction(e -> {
                chosenModel[0] = m;
                model.setText(m);
            });
            model.getItems().add(item);
        }
        TextField tools = new TextField();
        tools.setText("ReadFile, Grep, Glob");
        tools.setPromptText("工具名，逗号分隔，例如 ReadFile, Grep, Glob, BashTool");
        TextArea prompt = new TextArea();
        prompt.setWrapText(true);
        prompt.setPrefRowCount(8);
        prompt.setPromptText("系统提示词：定义该子 Agent 的角色、能力边界与工作流程…");
        VBox fields = new VBox(8,
                new Label("名称（必选）"), name,
                new Label("描述"), description,
                new Label("模型（可选）"), model,
                new Label("工具（逗号分隔）"), tools,
                new Label("系统提示词（必选）"), prompt);
        fields.setPrefWidth(520);
        ScrollPane scroll = new ScrollPane(fields);
        scroll.setFitToWidth(true);
        scroll.setPrefHeight(460);
        form.getDialogPane().setContent(scroll);
        form.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        form.setOnHidden(e -> {
            if (form.getResult() != ButtonType.OK) return;
            String agentName = name.getText().strip();
            if (agentName.isEmpty()) {
                flash("Agent 名称不能为空");
                return;
            }
            if (prompt.getText().isBlank()) {
                flash("系统提示词不能为空");
                return;
            }
            List<String> toolList = Arrays.stream(tools.getText().split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();
            async(registry.createSubagent(agentName, description.getText().strip(), chosenModel[0], toolList, prompt.getText()),
                    spec -> {
                        refresh.run();
                        flash("已创建子 Agent：" + spec.getName());
                    });
        });
        form.show();
    }

    /**
     * MCP 服务管理对话框：维护 ~/.jimi/mcp.json，新会话启动时自动注入。
     */
    private void mcpDialog() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("MCP 服务");
        ListView<String> list = new ListView<>();
        list.getStyleClass().add("session-list");
        list.setCellFactory(l -> new ListCell<>() {
            @Override
            protected void updateItem(String name, boolean empty) {
                super.updateItem(name, empty);
                setText(null);
                setGraphic(null);
                if (empty || name == null) return;
                MCPConfig.ServerConfig server = serverOf(name);
                Label title = new Label(name);
                title.getStyleClass().add("session-title");
                Label meta = new Label(server == null ? "（配置缺失）" : server.isStdio()
                        ? "stdio · " + server.getCommand() + " " + String.join(" ", server.getArgs() == null ? List.of() : server.getArgs())
                        : "http · " + server.getUrl());
                meta.getStyleClass().add("muted");
                meta.setWrapText(true);
                meta.setMaxWidth(500);
                setGraphic(new VBox(2, title, meta));
            }
        });
        Runnable refresh = () -> async(Mono.fromCallable(this::readMcpConfig), cfg ->
                list.getItems().setAll(cfg.getMcpServers() == null ? List.of() : new ArrayList<>(cfg.getMcpServers().keySet())));
        refresh.run();
        Button add = ghostButton("添加服务…", () -> mcpAddDialog(refresh));
        Button remove = ghostButton("移除", () -> {
            String pickedServer = list.getSelectionModel().getSelectedItem();
            if (pickedServer == null) {
                flash("先选择要移除的服务");
                return;
            }
            confirm("移除 MCP 服务", "将从 ~/.jimi/mcp.json 移除 " + pickedServer + "；运行中会话不受影响。", () ->
                    async(Mono.fromRunnable(() -> {
                        try {
                            MCPConfig cfg = readMcpConfig();
                            if (cfg.getMcpServers() != null) cfg.getMcpServers().remove(pickedServer);
                            writeMcpConfig(cfg);
                        } catch (java.io.IOException e) {
                            throw new IllegalStateException("无法写入 MCP 配置", e);
                        }
                    }), ok -> {
                        refresh.run();
                        flash("已移除：" + pickedServer);
                    }));
        });
        Label hint = new Label("服务保存在 ~/.jimi/mcp.json，新会话启动时自动注入：stdio 启动本地进程，http 连接远程服务；运行中会话保持启动时快照。");
        hint.getStyleClass().add("muted");
        hint.setWrapText(true);
        HBox toolbar = new HBox(8, add, remove);
        list.setPrefHeight(280);
        VBox content = new VBox(10, toolbar, list, hint);
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    private MCPConfig.ServerConfig serverOf(String name) {
        try {
            MCPConfig cfg = readMcpConfig();
            return cfg.getMcpServers() == null ? null : cfg.getMcpServers().get(name);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private void mcpAddDialog(Runnable refresh) {
        Dialog<ButtonType> form = new Dialog<>();
        form.initOwner(stage);
        form.setTitle("添加 MCP 服务");
        TextField name = new TextField();
        name.setPromptText("服务名，例如 filesystem");
        ComboBox<String> type = new ComboBox<>(FXCollections.observableArrayList("stdio（本地命令）", "http（远程服务）"));
        type.getSelectionModel().select(0);
        type.setMaxWidth(Double.MAX_VALUE);
        TextField command = new TextField();
        command.setPromptText("stdio 可执行命令，例如 npx");
        TextField args = new TextField();
        args.setPromptText("stdio 参数，空格分隔，例如 -y @modelcontextprotocol/server-filesystem /path");
        TextField url = new TextField();
        url.setPromptText("http 服务地址，例如 https://host/mcp");
        VBox fields = new VBox(10, new Label("名称（必选）"), name, new Label("类型"), type,
                new Label("命令（stdio 必选）"), command, new Label("参数（stdio 可选）"), args,
                new Label("URL（http 必选）"), url);
        fields.setPrefWidth(480);
        form.getDialogPane().setContent(fields);
        form.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        form.setOnHidden(e -> {
            if (form.getResult() != ButtonType.OK) return;
            String serverName = name.getText().strip();
            if (serverName.isEmpty()) {
                flash("服务名不能为空");
                return;
            }
            boolean http = type.getSelectionModel().getSelectedIndex() == 1;
            if (http ? url.getText().isBlank() : command.getText().isBlank()) {
                flash(http ? "http 类型需填写 URL" : "stdio 类型需填写命令");
                return;
            }
            async(Mono.fromCallable(() -> {
                MCPConfig cfg = readMcpConfig();
                if (cfg.getMcpServers() == null) cfg.setMcpServers(new LinkedHashMap<>());
                MCPConfig.ServerConfig server = http
                        ? MCPConfig.ServerConfig.builder().url(url.getText().strip()).build()
                        : MCPConfig.ServerConfig.builder().command(command.getText().strip())
                        .args(args.getText().isBlank() ? List.of()
                                : java.util.Arrays.stream(args.getText().strip().split("\\s+")).filter(s -> !s.isEmpty()).toList())
                        .build();
                cfg.getMcpServers().put(serverName, server);
                writeMcpConfig(cfg);
                return serverName;
            }), saved -> {
                refresh.run();
                flash("已添加 MCP 服务：" + saved + "，新会话自动连接");
            });
        });
        form.show();
    }

    private void select(JimiApplicationService.SessionInfo info) {
        if (selectedId != null) drafts.put(selectedId, composer.getText());
        selectedId = info.id();
        selected = service.opened(info.id()).orElse(null);
        unread.remove(info.id());
        sessions.refresh(); // 立即清除未读高亮，不等下一次列表刷新。
        // 回填列表选中（导航/状态栏跳转进入时保持侧边栏高亮与实际会话一致）。
        syncingSessions = true;
        try {
            restoreSelection();
        } finally {
            syncingSessions = false;
        }
        navRecord(info.id());
        updateNavButtons();
        moreActions.setDisable(false);
        if (!contentStack.getChildren().contains(chatPane)) contentStack.getChildren().add(chatPane);
        topActions.toFront();
        animateIn(chatPane);
        welcomePane.setVisible(false);
        welcomePane.setManaged(false);
        sessionTitle.setText(info.title());
        activitiesReset();
        liveCardShown = false;
        if (selected == null) {
            sessionPath.setText(info.executionDir() + " · 只读历史");
            runBadge.setVisible(false);
            modeChip.setVisible(false);
            stop.setVisible(false);
            stop.setManaged(false);
            resumeButton.setVisible(true);
            updateModelMenuText();
            composer.setDisable(true);
            composer.setPromptText("此会话未在运行，点击顶部“继续运行”恢复执行");
            composer.setText(drafts.getOrDefault(info.id(), ""));
            chatFooter.update(Path.of(info.executionDir()), isolationOf(info));
            loadHistory(true);
            return;
        }
        resumeButton.setVisible(false);
        composer.setDisable(false);
        composer.setPromptText("给 Jimi 发送消息，或输入 / 命令…");
        composer.setText(drafts.getOrDefault(info.id(), ""));
        sessionPath.setText(info.executionDir());
        chatFooter.update(Path.of(info.executionDir()), isolationOf(info));
        updateModelMenuText();
        live.clear();
        liveCard.setVisible(false);
        liveCard.setManaged(false);
        var snap = selected.snapshot();
        boolean running = snap.run().runId() != null && !snap.run().terminal();
        if (!running && snap.run().error() != null && !snap.run().error().isBlank()) showRunError(snap.run().error());
        else hideRunError();
        stop.setVisible(running);
        stop.setManaged(running);
        runBadge.setText(badgeText(snap));
        runBadge.setVisible(true);
        runBadge.getStyleClass().remove("badge-busy");
        if (running) runBadge.getStyleClass().add("badge-busy");
        syncRunTicker(running);
        Mono<Boolean> yoloState = service.sessionYolo(info.id());
        if (yoloState != null) async(yoloState, yolo -> {
            if (!info.id().equals(selectedId)) return;
            modeChip.setText(yolo ? "⚠ 完全访问" : "🛡 审批模式");
            Tooltip.install(modeChip, new Tooltip("该会话启动时确定的工具权限模式"));
            modeChip.setVisible(true);
        });
        watcher.invalidate(info.id()); // 切换会话后强制重投快照，审批卡与流式区立即重建。
        loadHistory(true);
        composer.requestFocus();
    }

    private void showWelcome() {
        navRecord(NavHistory.WELCOME);
        showWelcomeView();
    }

    private void showWelcomeView() {
        if (selectedId != null) drafts.put(selectedId, composer.getText());
        contentStack.getChildren().remove(chatPane);
        welcomePane.setVisible(true);
        welcomePane.setManaged(true);
        animateIn(welcomePane);
        selected = null;
        selectedId = null;
        sessions.getSelectionModel().clearSelection();
        updateNavButtons();
        moreActions.setDisable(true);
        welcomeInput.requestFocus();
    }

    private void selectOpened(SessionHandle handle) {
        select(new JimiApplicationService.SessionInfo(handle.id(), handle.snapshot().title(),
                handle.client().getWorkDir().toString(), handle.client().getWorkDir().toString(), false,
                System.currentTimeMillis()));
    }

    private static String isolationOf(JimiApplicationService.SessionInfo info) {
        return info.executionDir().equals(info.project()) ? "本地模式" : "Worktree 隔离";
    }

    private void activitiesReset() {
        displayedRevision = -1;
        interactionKey = "";
        lastActivitySeq = -1;
        followOutput = true; // 切换会话恢复贴底跟随，不沿用上一会话的暂停状态。
        hideRunError();
        pendingRunSummary = null;
        activitySummary.setText("");
        runTicker.stop();
        activity.getItems().clear();
        interactions.getChildren().clear();
        interactionsTitle.setVisible(false);
        interactionsTitle.setManaged(false);
        approvals.setVisible(false);
        approvals.setManaged(false);
        preview = null;
        diff.clear();
        checkpoint.getItems().clear();
        checkpoint.setValue(null);
        checkpointDetail.setText("");
    }

    private void refreshSessions(String query) {
        async(service.listSessions(query, false), rows -> {
            List<JimiApplicationService.SessionInfo> running = new ArrayList<>();
            Map<String, String> runningState = new HashMap<>();
            List<JimiApplicationService.SessionInfo> pinnedRows = new ArrayList<>();
            List<JimiApplicationService.SessionInfo> rest = new ArrayList<>();
            for (SessionHandle handle : service.openedSessions()) {
                var snap = handle.snapshot();
                running.add(new JimiApplicationService.SessionInfo(handle.id(), snap.title(),
                        handle.client().getWorkDir().toString(), handle.client().getWorkDir().toString(), false,
                        System.currentTimeMillis()));
                runningState.put(handle.id(), snap.run().runId() == null ? "空闲"
                        : snap.run().terminal() ? "已完成" : "运行中");
            }
            for (var row : rows)
                if (!runningState.containsKey(row.id()))
                    (pinned.contains(row.id()) ? pinnedRows : rest).add(row);
            // 分组顺序：运行中 → 置顶（按工作区文件夹二级分组）→ 最近任务。
            List<JimiApplicationService.SessionInfo> ordered = new ArrayList<>(running);
            ordered.addAll(pinnedRows);
            ordered.addAll(rest);
            rowMeta = buildRowMeta(ordered, runningState);
            // 重建列表时抑制选中事件，避免分组顺序变化误触发 select() 切走会话。
            syncingSessions = true;
            try {
                sessions.getItems().setAll(ordered);
                restoreSelection();
            } finally {
                syncingSessions = false;
            }
            sidebarCount.setText(String.valueOf(ordered.size()));
            sessionCount.setText("共 " + ordered.size() + " 个会话 · 本地运行 · 数据保存在 ~/.jimi");
            refreshStats();
        });
    }

    /**
     * 预计算每行的分组/文件夹头与状态：单元格只读元数据，不再查询服务或依赖邻格。
     */
    private Map<String, RowMeta> buildRowMeta(List<JimiApplicationService.SessionInfo> ordered, Map<String, String> runningState) {
        Map<String, RowMeta> metas = new HashMap<>();
        String previousGroup = null;
        String previousFolder = null;
        for (JimiApplicationService.SessionInfo row : ordered) {
            String group = runningState.containsKey(row.id()) ? "运行中"
                    : pinned.contains(row.id()) ? "置顶" : "最近任务";
            String folder = "置顶".equals(group) ? Path.of(row.project()).getFileName().toString() : null;
            String groupHeader = group.equals(previousGroup) ? null
                    : "运行中".equals(group) ? "运行中 · " + runningState.size() : group;
            String folderHeader = folder != null && !folder.equals(previousFolder) ? folder : null;
            metas.put(row.id(), new RowMeta(group, runningState.containsKey(row.id()),
                    runningState.getOrDefault(row.id(), "空闲"), groupHeader, folderHeader));
            previousGroup = group;
            previousFolder = folder;
        }
        return metas;
    }

    /**
     * 列表重建后把选中行恢复到当前会话，保证高亮与实际打开的会话一致。
     */
    private void restoreSelection() {
        var selection = sessions.getSelectionModel();
        if (selectedId == null) {
            selection.clearSelection();
            return;
        }
        for (int i = 0; i < sessions.getItems().size(); i++)
            if (sessions.getItems().get(i).id().equals(selectedId)) {
                selection.clearAndSelect(i);
                return;
            }
        selection.clearSelection();
    }

    /**
     * 助手卡重试：向上找最近一条用户输入并重新提交。
     */
    private void retryAt(int index) {
        var items = history.getItems();
        for (int i = index - 1; i >= 0; i--)
            if ("USER".equalsIgnoreCase(items.get(i).role())) {
                resubmit(items.get(i).text());
                return;
            }
        flash("未找到可重试的用户输入");
    }

    private void editResend(String text) {
        composer.setText(text);
        composer.requestFocus();
        flash("已填入输入框，编辑后 Enter 发送");
    }

    private void resubmit(String text) {
        SessionHandle handle = selected;
        if (handle == null || text == null || text.isBlank()) return;
        hideRunError();
        flash("已重新提交…");
        async(handle.submit(UUID.randomUUID().toString(), List.of(TextPart.of(text))), snap -> {
            followOutput = true;
            scrollHistoryToEnd();
        });
    }

    /**
     * 重置时加载最近一页并停在最新；“加载更早的历史”读取紧邻当前尾页的上一页并前置，保持阅读位置。
     */
    private void loadHistory(boolean reset) {
        if (selectedId == null) return;
        String id = selectedId;
        if (!reset && (loadingHistory || olderRemaining == 0)) return;
        long generation = ++historyGeneration;
        loadingHistory = true;
        more.setDisable(true);
        if (reset) {
            history.getItems().clear();
            olderRemaining = 0;
            more.setVisible(false);
            more.setManaged(false);
            async(service.readHistoryTail(id, 100), page -> {
                if (!Objects.equals(id, selectedId) || generation != historyGeneration) {
                    loadingHistory = false;
                    more.setDisable(olderRemaining == 0);
                    return;
                }
                loadingHistory = false;
                history.getItems().setAll(page.entries());
                if (pendingRunSummary != null) {
                    history.getItems().add(new JimiApplicationService.HistoryEntry("COMMAND", pendingRunSummary));
                    pendingRunSummary = null;
                }
                olderRemaining = page.nextOffset();
                followOutput = true;
                more.setVisible(olderRemaining > 0);
                more.setManaged(olderRemaining > 0);
                more.setDisable(olderRemaining == 0);
                // 延后一个脉冲再滚：setAll 同一帧内 VirtualFlow 尚未更新单元格数，scrollTo 会被忽略。
                if (!history.getItems().isEmpty()) scrollHistoryToEnd();
            }, error -> {
                loadingHistory = false;
                more.setDisable(false);
                showError(error);
            });
            return;
        }
        int limit = Math.min(100, olderRemaining);
        int start = olderRemaining - limit; // readHistoryTail 的 nextOffset 为尾页起点，向前取窗即为紧邻上一页。
        followOutput = false; // 阅读旧历史时暂停贴底，避免高度变化把视口拽回最新。
        async(service.readHistory(id, start, limit), page -> {
            if (!Objects.equals(id, selectedId) || generation != historyGeneration) {
                loadingHistory = false;
                more.setDisable(olderRemaining == 0);
                return;
            }
            loadingHistory = false;
            history.getItems().addAll(0, page.entries());
            olderRemaining = start;
            more.setVisible(olderRemaining > 0);
            more.setManaged(olderRemaining > 0);
            more.setDisable(olderRemaining == 0);
            scrollHistoryTo(page.entries().size()); // 原首条下移到 added 位置，阅读位置不跳。
        }, error -> {
            loadingHistory = false;
            more.setDisable(false);
            showError(error);
        });
    }

    // ==================== 输入与命令 ====================

    private void submit() {
        SessionHandle handle = selected;
        String input = composer.getText().strip();
        if (handle == null) {
            flash("当前为只读历史，请点击顶部“继续运行”恢复执行");
            return;
        }
        if (input.isEmpty()) return;
        hideRunError(); // 新一轮提交清除上一轮的错误提示。
        if ("/new".equals(input)) {
            openDialog(handle.client().getWorkDir(), null, false, null);
            return;
        }
        if (input.startsWith("/theme")) {
            dark = input.endsWith("dark") || (!input.endsWith("light") && !dark);
            applyTheme();
            composer.clear();
            return;
        }
        if (input.startsWith("/rewind") || input.startsWith("/undo")) {
            setInspectorVisible(true);
            refreshChanges();
            flash("请在右侧“改动”面板查看检查点并确认回滚");
            return;
        }
        if (input.startsWith("/")) {
            async(context.getBean(CommandService.class).execute(handle, input), output -> {
                if (selected == handle) {
                    service.opened(handle.id()).filter(next -> next != handle).ifPresent(this::selectOpened);
                    history.getItems().add(new JimiApplicationService.HistoryEntry("COMMAND", output));
                    scrollHistoryToEnd();
                }
            });
            return;
        }
        async(handle.submit(UUID.randomUUID().toString(), List.of(TextPart.of(input))), state -> {
            if (selected == handle) {
                composer.clear();
                followOutput = true;
                history.getItems().add(new JimiApplicationService.HistoryEntry("USER", input));
                scrollHistoryToEnd();
            }
            flash("任务已开始 · " + state.runId());
        });
    }

    // ==================== 运行时刷新（SessionWatcher 回调，FX 线程） ====================

    private void onWatch(List<SessionHandle> opened, Map<SessionHandle, SessionHandle.Snapshot> changed) {
        taskHandles = opened;
        Set<String> openedIds = new HashSet<>();
        for (SessionHandle handle : opened) openedIds.add(handle.id());
        for (var entry : changed.entrySet()) {
            SessionHandle.Snapshot snap = entry.getValue();
            String label = snap.interactions().isEmpty() ? snap.run().status()
                    : "等待响应 (" + snap.interactions().size() + ")";
            runStates.put(entry.getKey().id(), new RunState(snap.run().runId() != null && !snap.run().terminal(),
                    snap.run().terminal(), snap.interactions().size(), label, snap.run().error()));
            lastActiveId = entry.getKey().id(); // 最近发生变更的会话，供状态栏摘要点击跳转。
        }
        runStates.keySet().retainAll(openedIds);
        long active = runStates.values().stream().filter(RunState::running).count();
        long waiting = runStates.values().stream().filter(state -> state.waiting() > 0).count();
        taskSummary.setText(opened.isEmpty() ? "" : "后台任务 运行 " + active + " · 共 " + opened.size()
                + (waiting > 0 ? " · " + waiting + " 待响应" : ""));

        boolean unreadChanged = false;
        for (var entry : changed.entrySet()) {
            SessionHandle handle = entry.getKey();
            SessionHandle.Snapshot snap = entry.getValue();
            RunState state = runStates.get(handle.id());
            String key = snap.run().runId() + ":" + state.label();
            String old = knownStates.put(handle.id(), key);
            if (old == null || old.equals(key) || !(state.terminal() || state.waiting() > 0)) continue;
            String runError = state.error();
            flash(snap.title() + " · " + state.label()
                    + (runError == null || runError.isBlank() ? "" : "：" + runError));
            toastLayer.show(snap.title() + " · " + state.label(), state.terminal()
                    ? (runError == null || runError.isBlank() ? "success" : "error") : "warn");
            if (handle == selected && state.terminal()) {
                pendingRunSummary = "✔ 本轮结束 · "
                        + snap.activities().stream().filter(a -> "StepBegin".equals(a.type())).count() + " 个步骤 · "
                        + snap.activities().stream().filter(a -> "tool".equals(a.type())).count() + " 次工具调用 · 状态 "
                        + state.label();
                loadHistory(true);
                if (inspectorVisible) refreshChanges();
                if (runError == null || runError.isBlank()) hideRunError();
                else showRunError(runError); // 终态错误持久展示，避免“没有回复且无提示”。
            }
            if (handle != selected || !stage.isFocused()) {
                unread.add(handle.id());
                unreadChanged = true;
                if (notifications.isSelected())
                    Mono.fromRunnable(() -> context.getBean(io.leavesfly.jimi.ui.notification.NotificationService.class)
                                    .sendDesktopNotification("任务状态", handle.client().getWorkDir().getFileName() + " · " + state.label(),
                                            io.leavesfly.jimi.ui.notification.NotificationType.INFO))
                            .subscribeOn(Schedulers.boundedElastic()).subscribe(v -> {
                            }, error -> {
                            });
            }
        }
        knownStates.keySet().retainAll(openedIds);

        SessionHandle handle = selected;
        if (handle != null && changed.containsKey(handle)) {
            RunState state = runStates.get(handle.id());
            stop.setVisible(state.running());
            stop.setManaged(state.running());
            runBadge.setText(badgeText(handle.snapshot()));
            runBadge.setVisible(true);
            runBadge.getStyleClass().remove("badge-busy");
            if (state.running()) runBadge.getStyleClass().add("badge-busy");
            syncRunTicker(state.running());
            renderSelected(handle, changed.get(handle));
        }
        if (unreadChanged) sessions.refresh();
    }

    /**
     * 选中会话的流式输出 / 活动 / 审批渲染：仅在 revision 变化时执行，活动列表按末条序号增量刷新。
     */
    private void renderSelected(SessionHandle handle, SessionHandle.Snapshot snapshot) {
        if (snapshot.revision() == displayedRevision) return;
        displayedRevision = snapshot.revision();
        // 自动标题（首次用户输入前 10 字）落盘后同步顶栏与侧边栏列表。
        if (!sessionTitle.getText().equals(snapshot.title())) {
            sessionTitle.setText(snapshot.title());
            refreshSessions(search.getText());
        }
        boolean streaming = !snapshot.assistantText().isEmpty() && snapshot.run().runId() != null && !snapshot.run().terminal();
        liveCard.setVisible(streaming);
        liveCard.setManaged(streaming);
        if (streaming && !liveCardShown) slideIn(liveCard);
        liveCardShown = streaming;
        if (streaming && !live.getText().equals(snapshot.assistantText())) {
            double scroll = live.getScrollTop();
            String previous = live.getText();
            if (snapshot.assistantText().startsWith(previous))
                live.appendText(snapshot.assistantText().substring(previous.length()));
            else live.setText(snapshot.assistantText());
            if (followOutput) scrollLiveToEnd(true);
            else live.setScrollTop(scroll);
        }
        if (!streaming) {
            live.clear();
            followOutput = true;
        }
        List<SessionHandle.Activity> acts = snapshot.activities();
        long seq = acts.isEmpty() ? 0 : acts.get(acts.size() - 1).sequence();
        if (seq != lastActivitySeq) {
            lastActivitySeq = seq;
            activity.getItems().setAll(acts);
            activitySummary.setText("共 " + acts.size() + " 条事件 · "
                    + acts.stream().filter(a -> "StepBegin".equals(a.type())).count() + " 个步骤 · "
                    + acts.stream().filter(a -> "tool".equals(a.type())).count() + " 次工具调用");
        }
        String key = snapshot.interactions().stream().map(SessionHandle.Interaction::id).reduce("", (a, b) -> a + b);
        if (!interactionKey.equals(key)) {
            interactionKey = key;
            showInteractions(handle, snapshot.interactions());
        }
    }

    private void showInteractions(SessionHandle handle, List<SessionHandle.Interaction> pending) {
        interactions.getChildren().clear();
        boolean visible = !pending.isEmpty();
        interactionsTitle.setVisible(visible);
        interactionsTitle.setManaged(visible);
        approvals.setVisible(visible);
        approvals.setManaged(visible);
        if (!visible) return;
        for (var item : pending) {
            Label title = new Label(item.title());
            title.setWrapText(true);
            title.getStyleClass().add("interaction-title");
            VBox card = new VBox(8, title);
            card.getStyleClass().add("interaction-card");
            if (item.preview() != null) {
                TextArea text = new TextArea(item.preview());
                text.setEditable(false);
                text.setPrefRowCount(8);
                text.getStyleClass().add("code-block");
                card.getChildren().add(text);
            }
            // 响应发出后立即禁用整卡，避免连点重复提交；失败时恢复可点以便重试。
            Consumer<String> once = answer -> {
                card.setDisable(true);
                respond(handle, item, answer, () -> card.setDisable(false));
            };
            if ("approval".equals(item.kind()) || "CONFIRM".equals(item.kind())) {
                Button approve = primaryButton("✓ 批准", () -> once.accept("approve"));
                Button reject = ghostButton("✕ 拒绝", () -> once.accept("reject"));
                HBox acts = new HBox(8, approve, reject);
                card.getChildren().add(acts);
                if ("approval".equals(item.kind()))
                    card.getChildren().add(ghostButton("本会话允许此类操作", () -> once.accept("session")));
            } else if (!item.choices().isEmpty()) {
                for (String choice : item.choices())
                    card.getChildren().add(primaryButton(choice, () -> once.accept(choice)));
            } else {
                TextField reply = new TextField();
                reply.setPromptText("输入回复…");
                reply.setOnAction(e -> once.accept(reply.getText()));
                card.getChildren().addAll(reply, primaryButton("回复", () -> once.accept(reply.getText())));
            }
            interactions.getChildren().add(card);
            slideIn(card);
        }
        // 布局完成后按内容实测高度 sizing 面板，避免审批区被消息区压缩为零高度。
        Platform.runLater(() -> {
            if (approvals.isVisible()) {
                double content = interactions.getHeight() > 1 ? interactions.getHeight() : interactions.prefHeight(-1);
                double height = Math.min(260, Math.max(96, content));
                approvals.setMinHeight(height);
                approvals.setPrefHeight(height);
            }
        });
    }

    private void respond(SessionHandle handle, SessionHandle.Interaction item, String answer, Runnable onFailure) {
        async(handle.respond(item.id(), item.runId(), answer).thenReturn(true), ignored -> flash("已发送响应"),
                error -> {
                    onFailure.run();
                    showError(error);
                });
    }

    /**
     * 运行终态错误卡：持久展示错误原文与排查指引，直到新提交/切换会话/手动关闭。
     */
    private void showRunError(String error) {
        Label title = new Label("⚠ 任务已结束，但未产生模型回复");
        title.getStyleClass().add("interactions-title");
        Label detail = new Label(error);
        detail.setWrapText(true);
        detail.setMaxWidth(760);
        detail.getStyleClass().add("muted");
        Label guide = new Label("常见原因：未配置模型、API Key 无效（401）或网络不可达。可在侧边栏底部 ⚙ “模型设置”中添加模型，或编辑 ~/.jimi/config.yml 后重试。");
        guide.setWrapText(true);
        guide.setMaxWidth(760);
        guide.getStyleClass().add("muted");
        runErrorCard.getChildren().setAll(title, detail, guide,
                new HBox(8, ghostButton("打开模型设置", this::settings), ghostButton("关闭", this::hideRunError)));
        runErrorCard.setVisible(true);
        runErrorCard.setManaged(true);
    }

    private void hideRunError() {
        runErrorCard.setVisible(false);
        runErrorCard.setManaged(false);
    }

    // ==================== 改动 / 回滚 / 会话操作 ====================

    private void refreshChanges() {
        SessionHandle handle = selected;
        if (handle == null) return;
        async(changes.preview(handle), value -> {
            if (selected != handle) return;
            preview = value;
            applyDiffView();
            rebuildFileMenu();
            Checkpoint current = checkpoint.getValue();
            checkpoint.getItems().setAll(value.checkpoints());
            if (current != null && value.checkpoints().contains(current)) checkpoint.setValue(current);
        });
    }

    /**
     * Diff 视图应用：默认过滤系统噪声文件；单文件切片由 fileMenu 直接展示。
     */
    private void applyDiffView() {
        if (preview == null) {
            diff.clear();
            return;
        }
        String base = preview.diff();
        if (!hideNoise.isSelected()) {
            diff.show(base);
            return;
        }
        StringBuilder kept = new StringBuilder();
        for (Map.Entry<String, String> section : splitDiff(base).entrySet())
            if (!noiseFile(section.getKey())) kept.append(section.getValue());
        diff.show(kept.toString());
    }

    private void rebuildFileMenu() {
        fileMenu.getItems().clear();
        MenuItem all = new MenuItem("全部文件");
        all.setOnAction(e -> applyDiffView());
        fileMenu.getItems().add(all);
        if (preview == null) return;
        for (Map.Entry<String, String> section : splitDiff(preview.diff()).entrySet()) {
            if (section.getKey().isEmpty()) continue;
            MenuItem item = new MenuItem(section.getKey());
            item.setOnAction(e -> diff.show(section.getValue()));
            fileMenu.getItems().add(item);
        }
    }

    /**
     * 按文件切分 unified diff：key 为文件路径（空串=头部/未跟踪杂项）。
     */
    private static Map<String, String> splitDiff(String text) {
        Map<String, String> sections = new LinkedHashMap<>();
        String current = "";
        StringBuilder buffer = new StringBuilder();
        for (String line : text.lines().toList()) {
            if (line.startsWith("diff --git ")) {
                sections.merge(current, buffer.toString(), (a, b) -> a + b);
                buffer.setLength(0);
                int idx = line.indexOf(" b/");
                current = idx >= 0 ? line.substring(idx + 3) : line;
            }
            buffer.append(line).append('\n');
        }
        sections.merge(current, buffer.toString(), (a, b) -> a + b);
        return sections;
    }

    private static boolean noiseFile(String path) {
        return path.endsWith(".DS_Store") || path.startsWith(".jimi/") || path.contains("/.jimi/")
                || path.contains("jimi/memory/");
    }

    /**
     * 活动事件语义化标签：wire 事件名直出对用户无信息量。
     */
    private static String activityLabel(String type) {
        return switch (type == null ? "" : type) {
            case "run" -> "运行";
            case "StepBegin" -> "步骤开始";
            case "StepEnd" -> "步骤结束";
            case "tool" -> "工具调用";
            case "result" -> "工具结果";
            case "output" -> "工具输出";
            case "agent" -> "子代理";
            case "error" -> "错误";
            default -> type.contains("compaction") ? "上下文压缩" : type;
        };
    }

    /**
     * 运行徽章文本：运行中含已用时与当前步骤；等待审批时显示待响应数。
     */
    private String badgeText(SessionHandle.Snapshot snap) {
        var run = snap.run();
        if (!snap.interactions().isEmpty()) return "等待响应 (" + snap.interactions().size() + ")";
        boolean running = run.runId() != null && !run.terminal();
        if (!running) return run.status();
        String elapsed = run.startedAt() == null ? ""
                : " · " + fmtElapsed(java.time.Duration.between(run.startedAt(), java.time.Instant.now()));
        return "运行中" + elapsed + " · " + currentStep(snap);
    }

    private static String fmtElapsed(java.time.Duration duration) {
        long seconds = Math.max(0, duration.getSeconds());
        return seconds < 60 ? seconds + "s" : seconds / 60 + "m" + seconds % 60 + "s";
    }

    /**
     * 当前步骤：取最近一条工具/步骤/错误活动的首行摘要；无则“思考中”。
     */
    private static String currentStep(SessionHandle.Snapshot snap) {
        var acts = snap.activities();
        for (int i = acts.size() - 1; i >= 0; i--) {
            String type = acts.get(i).type();
            if ("tool".equals(type) || "StepBegin".equals(type) || "error".equals(type)) {
                String first = acts.get(i).text() == null ? "" : acts.get(i).text().lines().findFirst().orElse("");
                return activityLabel(type) + (first.isBlank() ? "" : " " + (first.length() > 18 ? first.substring(0, 18) + "…" : first));
            }
        }
        return "思考中";
    }

    /**
     * 运行中每秒刷新徽章已用时；终态立即停止计时器。
     */
    private void syncRunTicker(boolean running) {
        if (!running) {
            runTicker.stop();
            return;
        }
        if (runTicker.getStatus() != javafx.animation.Animation.Status.RUNNING) {
            runTicker.setCycleCount(1);
            runTicker.setOnFinished(e -> {
                if (selected != null && !closing) runBadge.setText(badgeText(selected.snapshot()));
                runTicker.playFromStart();
            });
            runTicker.play();
        }
    }

    private static String fmtRelative(long epochMilli) {
        if (epochMilli <= 0) return "时间未知";
        long minutes = (System.currentTimeMillis() - epochMilli) / 60000;
        if (minutes < 1) return "刚刚";
        if (minutes < 60) return minutes + " 分钟前";
        long hours = minutes / 60;
        if (hours < 24) return hours + " 小时前";
        long days = hours / 24;
        if (days < 30) return days + " 天前";
        return days / 30 + " 个月前";
    }

    private void rewind() {
        SessionHandle handle = selected;
        ChangeService.Preview expected = preview;
        Checkpoint target = checkpoint.getValue();
        if (handle == null || expected == null || target == null) {
            flash("请先刷新改动并选择检查点");
            return;
        }
        String fileList = target.files().stream().limit(6).map(FileSnapshot::path)
                .reduce("", (a, b) -> a + (a.isEmpty() ? "" : "\n") + b);
        confirm("回滚文件", "将回滚到检查点 #" + target.id() + "（" + target.summary() + "），覆盖其后 "
                + target.files().size() + " 个涉及文件；对话历史保留。"
                + (fileList.isEmpty() ? "" : "\n" + fileList + (target.files().size() > 6 ? " …" : "")), () ->
                async(changes.restore(handle, target.id(), expected.fingerprint()), result -> {
                    flash(result.toString());
                    refreshChanges();
                }));
    }

    private void rename(String id, String currentTitle) {
        if (id == null) return;
        TextInputDialog dialog = new TextInputDialog(currentTitle);
        dialog.initOwner(stage);
        dialog.setHeaderText("会话标题");
        dialog.setOnHidden(e -> {
            if (dialog.getResult() != null)
                async(service.rename(id, dialog.getResult(), false).thenReturn(true), ok -> {
                    if (id.equals(selectedId)) sessionTitle.setText(dialog.getResult());
                    refreshSessions("");
                });
        });
        dialog.show();
    }

    /**
     * 删除会话：物理删除历史/运行记录/投影与索引，不可恢复；确认文案明示风险。
     */
    private void deleteSession(String id, String title) {
        if (id == null) return;
        boolean running = service.opened(id).isPresent();
        confirm("删除会话", running ? "将取消运行中的任务，并永久删除该会话的历史、运行记录与检查点，不可恢复。"
                : "将永久删除该会话的历史、运行记录与检查点，不可恢复；Worktree 目录保留。", () ->
                async(service.delete(id).thenReturn(true), ok -> {
                    if (id.equals(selectedId)) showWelcome();
                    refreshSessions("");
                    flash("会话已删除");
                }));
    }

    private void closeSelected() {
        SessionHandle handle = selected;
        if (handle == null) return;
        confirm("关闭会话", "取消此会话的任务并释放运行资源？历史和改动将保留。", () -> async(service.closeSession(handle.id()).thenReturn(true), ok -> {
            showWelcome();
            flash("会话已关闭，可随时恢复");
        }));
    }

    private void referenceFile(TextArea target) {
        javafx.stage.FileChooser chooser = new javafx.stage.FileChooser();
        java.io.File file = chooser.showOpenDialog(stage);
        if (file != null) target.appendText("\n请查看文件：" + file.toPath().toAbsolutePath() + "\n");
    }

    private void sessionSettings() {
        SessionHandle handle = selected;
        if (handle == null) {
            flash("请先打开会话");
            return;
        }
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("重建当前会话配置");
        ComboBox<String> model = new ComboBox<>(FXCollections.observableArrayList(service.modelNames()));
        model.setPromptText("选择模型配置（留空使用默认）");
        model.setMaxWidth(Double.MAX_VALUE);
        if (service.modelNames().contains(handle.client().getModelName()))
            model.setValue(handle.client().getModelName());
        TextField agent = new TextField();
        agent.setPromptText("Agent 文件（留空使用默认）");
        dialog.getDialogPane().setContent(new VBox(12, new Label("仅空闲会话可重建。历史保留，临时授权清空，Loop/Goal 调度停止。"), model, agent));
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.setOnHidden(event -> {
            if (dialog.getResult() != ButtonType.OK) return;
            try {
                async(service.reconfigureSession(handle.id(), model.getValue(), agent.getText().isBlank() ? null : Path.of(agent.getText())),
                        next -> {
                            selectOpened(next);
                            flash("会话配置已更新，历史已保留");
                        });
            } catch (RuntimeException error) {
                showError(error);
            }
        });
        dialog.show();
    }

    private void settings() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle("模型设置");
        TextField name = new TextField();
        name.setPromptText("配置名称，例如 my-model");
        TextField model = new TextField();
        model.setPromptText("服务商模型 ID");
        ComboBox<LLMProviderConfig.ProviderType> type = new ComboBox<>(FXCollections.observableArrayList(LLMProviderConfig.ProviderType.values()));
        type.setValue(LLMProviderConfig.ProviderType.OPENAI);
        type.setMaxWidth(Double.MAX_VALUE);
        TextField url = new TextField("https://api.openai.com/v1");
        PasswordField key = new PasswordField();
        key.setPromptText("API Key（不展示已保存值）");
        TextField tokens = new TextField("32768");
        VBox form = new VBox(10, new Label("保存到 ~/.jimi/config.yml，仅影响之后打开的会话"), name, model, type, url, key, new Label("上下文 Token 上限"), tokens);
        form.setPrefWidth(460);
        dialog.getDialogPane().setContent(form);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.setOnHidden(e -> {
            if (dialog.getResult() == ButtonType.OK) {
                try {
                    async(models.save(name.getText(), model.getText(), type.getValue(), url.getText(), key.getText(), Integer.parseInt(tokens.getText())).thenReturn(true), ok -> flash("模型配置已保存，请打开新会话"));
                } catch (RuntimeException error) {
                    showError(error);
                }
            }
            key.clear();
        });
        dialog.show();
    }

    // ==================== 退出与通用 ====================

    private void requestExit() {
        if (closing) return;
        confirm("退出 Jimi", "将取消所有后台任务、保存会话并退出。未提交代码和 Worktree 会保留。", () -> {
            closing = true;
            watcher.stop();
            searchDebounce.stop();
            statusReset.stop();
            toastLayer.clear();
            MessageCell.clearCache();
            root.setDisable(true);
            if (selectedId != null) drafts.put(selectedId, composer.getText());
            preferences.save(preferencesState()).then(service.shutdown()).subscribeOn(Schedulers.boundedElastic()).subscribe(v -> {
            }, error -> Platform.runLater(() -> {
                closing = false;
                root.setDisable(false);
                watcher.start();
                showError(error);
            }), finish);
        });
    }

    private void applyTheme() {
        workbench.getStyleClass().remove("dark");
        if (dark) workbench.getStyleClass().add("dark");
        // 短促淡入缓冲整窗换色的视觉跳变，让主题切换更平滑。
        FadeTransition fade = new FadeTransition(Duration.millis(140), workbench);
        fade.setFromValue(0.86);
        fade.setToValue(1);
        fade.play();
    }

    private Button ghostButton(String text, Runnable action) {
        Button button = new Button(text);
        button.getStyleClass().add("ghost-btn");
        button.setOnAction(e -> action.run());
        return button;
    }

    private Button primaryButton(String text, Runnable action) {
        Button button = new Button(text);
        button.getStyleClass().add("primary-btn");
        button.setOnAction(e -> action.run());
        return button;
    }

    private void confirm(String title, String message, Runnable yes) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(stage);
        alert.setTitle(title);
        alert.setHeaderText(title);
        alert.setOnHidden(e -> {
            if (alert.getResult() == ButtonType.OK) yes.run();
        });
        alert.show();
    }

    private <T> void async(Mono<T> operation, Consumer<T> success) {
        async(operation, success, this::showError);
    }

    private <T> void async(Mono<T> operation, Consumer<T> success, Consumer<Throwable> failure) {
        operation.subscribeOn(Schedulers.boundedElastic()).subscribe(value -> Platform.runLater(() -> {
                    if (!closing) success.accept(value);
                }),
                error -> Platform.runLater(() -> {
                    if (!closing) failure.accept(error);
                }));
    }

    /**
     * 状态栏瞬时提示：8 秒后自动回落到“就绪”，避免旧消息长期滞留。
     */
    private void flash(String message) {
        status.setText(message);
        statusReset.playFromStart();
    }

    private void showError(Throwable error) {
        String message = error.getMessage() == null || error.getMessage().isBlank() ? error.toString() : error.getMessage();
        flash("操作失败：" + message);
        toastLayer.show("操作失败：" + message, "error");
    }

    /**
     * 延后两帧滚到历史末尾：同帧/单帧内 VirtualFlow 尚未完成新单元格的布局，直接 scrollTo 会被忽略。
     */
    private void scrollHistoryToEnd() {
        PauseTransition nextFrames = new PauseTransition(Duration.millis(30));
        nextFrames.setOnFinished(e -> {
            if (!history.getItems().isEmpty()) history.scrollTo(history.getItems().size() - 1);
        });
        nextFrames.play();
    }

    /**
     * 前置旧分页后把阅读位置恢复到原首条，同样延后到布局完成之后。
     */
    private void scrollHistoryTo(int index) {
        PauseTransition nextFrames = new PauseTransition(Duration.millis(30));
        nextFrames.setOnFinished(e -> history.scrollTo(index));
        nextFrames.play();
    }

    /**
     * 输入框随内容自动增高（行数夹在 min–max），多行任务描述不必拖滚动条。
     */
    private static void bindAutoGrow(TextArea area, int minRows, int maxRows) {
        area.textProperty().addListener((observable, previous, value) -> {
            int lines = value == null ? 0 : (int) value.chars().filter(c -> c == '\n').count() + 1;
            area.setPrefRowCount(Math.max(minRows, Math.min(maxRows, lines)));
        });
    }

    /**
     * Live Card 可滚动上限：内容高度减去可视高度，用于“回底恢复跟随”判定与平滑滚动目标。
     */
    private double liveScrollMax() {
        Node content = live.lookup(".content");
        if (content == null) return 0;
        return Math.max(0, content.getBoundsInLocal().getHeight() - live.getHeight());
    }

    /**
     * 平滑滚到流式输出末尾：复用单条 Timeline，避免逐帧新建动画互相叠加。
     */
    private void scrollLiveToEnd(boolean smooth) {
        double max = liveScrollMax();
        if (!smooth) {
            if (liveScroll != null) liveScroll.stop();
            live.setScrollTop(max);
            return;
        }
        KeyFrame frame = new KeyFrame(Duration.millis(140), new KeyValue(live.scrollTopProperty(), max, Interpolator.EASE_OUT));
        if (liveScroll == null) liveScroll = new Timeline(frame);
        else {
            liveScroll.stop();
            liveScroll.getKeyFrames().setAll(frame);
        }
        liveScroll.play();
    }

    /**
     * 淡入：用于面板/搜索框等结构切换，短时长完成不阻塞输入。
     */
    private static void animateIn(Node node) {
        FadeTransition fade = new FadeTransition(Duration.millis(140), node);
        fade.setFromValue(0);
        fade.setToValue(1);
        fade.play();
    }

    /**
     * 淡入 + 上浮：用于流式卡片与审批卡片出现时的入场反馈。
     */
    static void slideIn(Node node) {
        node.setTranslateY(8);
        FadeTransition fade = new FadeTransition(Duration.millis(180), node);
        fade.setFromValue(0);
        fade.setToValue(1);
        TranslateTransition move = new TranslateTransition(Duration.millis(180), node);
        move.setFromY(8);
        move.setToY(0);
        ParallelTransition together = new ParallelTransition(fade, move);
        together.setOnFinished(e -> node.setTranslateY(0));
        together.play();
    }

    /**
     * 底部上下文栏：工作区目录、隔离方式与当前 Git 分支，对齐参考桌面端输入框下方状态行。
     */
    private final class ContextFooter extends HBox {
        private final Label dir = new Label();
        private final Label isolation = new Label();
        private final Label branch = new Label();
        private Path current;

        ContextFooter() {
            super(16);
            getStyleClass().add("context-footer");
            setAlignment(Pos.CENTER_LEFT);
            dir.getStyleClass().add("clickable");
            dir.setOnMouseClicked(e -> chooseWorkspace());
            getChildren().addAll(dir, isolation, branch);
        }

        void update(Path directory, String isolationMode) {
            current = directory;
            dir.setText("📁 " + (directory == null ? "未选择工作区" : dirName(directory)));
            isolation.setText("🖥 " + isolationMode);
            branch.setText("");
            if (directory == null) return;
            async(Mono.fromCallable(() -> {
                try {
                    return worktrees.isGitRepo(directory) ? worktrees.getCurrentBranch(directory) : null;
                } catch (Exception e) {
                    return null;
                }
            }), value -> {
                if (current != directory) return;
                branch.setText("⎇ " + (value == null || value.isBlank() ? "没有可用的本地分支" : value));
            });
        }
    }
}

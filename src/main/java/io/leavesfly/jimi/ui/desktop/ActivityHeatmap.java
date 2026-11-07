package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.JimiApplicationService;
import javafx.geometry.Pos;
import javafx.scene.Group;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.*;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * 活跃度热力图：列 = 周，行 = 星期一至星期日，格子颜色深浅表示当天有活动的会话数。
 * 年视图（53 周）对齐参考桌面端首页卡片，底部为月份刻度轴。
 * 数据由应用服务在后台线程统计（会话历史文件修改时间），纯只读。
 */
final class ActivityHeatmap extends VBox {
    private static final int WEEKS = 53;
    private static final double CELL = 9;
    private final GridPane grid = new GridPane();
    private final HBox axis = new HBox(3);
    private final Label summary = new Label();
    private int activeDays;
    private int totalSessions;

    ActivityHeatmap() {
        getStyleClass().add("heatmap");
        grid.getStyleClass().add("heatmap-grid");
        grid.setHgap(3);
        grid.setVgap(3);
        summary.getStyleClass().add("muted");
        HBox footer = new HBox(8, legendCell("heat-0"), legendCell("heat-1"),
                legendCell("heat-2"), legendCell("heat-3"), summary);
        footer.setAlignment(Pos.CENTER_LEFT);
        getChildren().addAll(grid, axis, footer);
        setSpacing(6);
        // 左对齐保证格子网格与月份轴同起点（数据不足 53 周时两者仍对齐）。
        setAlignment(Pos.CENTER_LEFT);
    }

    int getActiveDays() {
        return activeDays;
    }

    int getTotalSessions() {
        return totalSessions;
    }

    void update(List<JimiApplicationService.DailyActivity> activity) {
        grid.getChildren().clear();
        axis.getChildren().clear();
        activeDays = 0;
        totalSessions = 0;
        if (activity == null || activity.isEmpty()) {
            summary.setText("暂无会话记录");
            return;
        }
        LocalDate first = activity.get(0).date();
        LocalDate start = first.minusDays(first.getDayOfWeek().getValue() - 1L); // 对齐到周一
        for (var day : activity) {
            int column = (int) java.time.temporal.ChronoUnit.DAYS.between(start, day.date()) / 7;
            int row = day.date().getDayOfWeek().getValue() - 1;
            if (column < 0 || column >= WEEKS) continue;
            Region cell = new Region();
            cell.getStyleClass().addAll("heatmap-cell", level(day.sessions()));
            cell.setPrefSize(CELL, CELL);
            cell.setMinSize(CELL, CELL);
            Tooltip.install(cell, new Tooltip(day.date().format(DateTimeFormatter.ofPattern("M月d日"))
                    + " · " + day.sessions() + " 个会话活动"));
            grid.add(cell, column, row);
            if (day.sessions() > 0) {
                activeDays++;
                totalSessions += day.sessions();
            }
        }
        // 月份刻度：独立轴行，每列一个 9px 槽位；标签包在 Group 中免被槽位压缩裁剪，
        // 文本自起始列向右溢出，对齐参考桌面端热力图底部坐标轴。
        int previousMonth = -1;
        for (int column = 0; column < WEEKS; column++) {
            StackPane slot = new StackPane();
            slot.setPrefWidth(CELL);
            slot.setMinWidth(CELL);
            slot.setMaxWidth(CELL);
            int month = start.plusDays(column * 7L).getMonthValue();
            if (month != previousMonth) {
                Label label = new Label(month + "月");
                label.getStyleClass().add("heatmap-month");
                Group group = new Group(label);
                slot.getChildren().add(group);
                StackPane.setAlignment(group, Pos.CENTER_LEFT);
                previousMonth = month;
            }
            axis.getChildren().add(slot);
        }
        summary.setText(String.format(Locale.ROOT, "%d 天活跃 · 共 %d 次会话", activeDays, totalSessions));
    }

    private static String level(int sessions) {
        if (sessions <= 0) return "heat-0";
        if (sessions == 1) return "heat-1";
        if (sessions <= 3) return "heat-2";
        return "heat-3";
    }

    private static Region legendCell(String level) {
        Region cell = new Region();
        cell.getStyleClass().addAll("heatmap-cell", level);
        cell.setPrefSize(CELL, CELL);
        cell.setMinSize(CELL, CELL);
        return cell;
    }
}

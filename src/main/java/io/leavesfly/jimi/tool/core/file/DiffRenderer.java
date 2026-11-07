package io.leavesfly.jimi.tool.core.file;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一 diff 渲染器
 * <p>
 * 为文件编辑类工具生成 unified diff 文本，用于两个场景：
 * <ul>
 *   <li>审批前预览 —— 让用户看到"到底改了什么"，而不是只看到一个文件名</li>
 *   <li>执行后回显 —— 让模型确认改动落在了预期位置</li>
 * </ul>
 * 采用标准 LCS 求最长公共子序列后回溯生成编辑脚本，因此结果与 {@code git diff}
 * 的分组方式一致；再按上下文行数裁剪成 hunk，避免把整个文件塞进上下文。
 * <p>
 * 为避免大文件把 diff 算成 O(n²) 内存爆炸，超过 {@link #MAX_DIFF_LINES} 行的
 * 文件直接退化为摘要，不再逐行比对。
 */
public final class DiffRenderer {

    /**
     * 参与逐行比对的最大行数；超过则退化为摘要
     */
    private static final int MAX_DIFF_LINES = 4000;

    /**
     * hunk 保留的上下文行数，与 git 默认一致
     */
    private static final int CONTEXT_LINES = 3;

    /**
     * diff 输出的最大行数，超出后截断并提示
     */
    private static final int MAX_OUTPUT_LINES = 200;

    private DiffRenderer() {
    }

    /**
     * 生成 unified diff
     *
     * @param path       展示用的文件路径
     * @param oldContent 修改前内容，null 视为新建文件
     * @param newContent 修改后内容
     * @return unified diff 文本；内容完全一致时返回"无变更"提示
     */
    public static String render(String path, String oldContent, String newContent) {
        String before = oldContent != null ? oldContent : "";
        String after = newContent != null ? newContent : "";

        if (before.equals(after)) {
            return "(无变更)";
        }

        List<String> oldLines = splitLines(before);
        List<String> newLines = splitLines(after);

        if (oldLines.size() > MAX_DIFF_LINES || newLines.size() > MAX_DIFF_LINES) {
            return renderSummary(path, oldLines.size(), newLines.size());
        }

        List<Edit> edits = diff(oldLines, newLines);
        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(path).append('\n');
        sb.append("+++ ").append(path).append('\n');
        appendHunks(sb, edits);
        return sb.toString().stripTrailing();
    }

    /**
     * 新建文件的预览：没有旧内容可比，直接给出行数与首屏内容
     */
    public static String renderNewFile(String path, String content) {
        List<String> lines = splitLines(content != null ? content : "");
        StringBuilder sb = new StringBuilder();
        sb.append("--- /dev/null\n");
        sb.append("+++ ").append(path).append('\n');
        sb.append("@@ -0,0 +1,").append(lines.size()).append(" @@\n");

        int shown = Math.min(lines.size(), MAX_OUTPUT_LINES);
        for (int i = 0; i < shown; i++) {
            sb.append('+').append(lines.get(i)).append('\n');
        }
        if (shown < lines.size()) {
            sb.append("... 省略 ").append(lines.size() - shown).append(" 行");
        }
        return sb.toString().stripTrailing();
    }

    private static String renderSummary(String path, int oldLineCount, int newLineCount) {
        return String.format("%s：文件过大（%d 行 → %d 行），已跳过逐行 diff",
                path, oldLineCount, newLineCount);
    }

    private static List<String> splitLines(String content) {
        if (content.isEmpty()) {
            return new ArrayList<>();
        }
        // -1 保留末尾空串，使"文件末尾少一个换行"这类改动也能体现在 diff 里
        return new ArrayList<>(List.of(content.split("\n", -1)));
    }

    /**
     * 基于 LCS 长度表回溯生成编辑脚本
     */
    private static List<Edit> diff(List<String> oldLines, List<String> newLines) {
        int m = oldLines.size();
        int n = newLines.size();

        int[][] lcs = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                lcs[i][j] = oldLines.get(i).equals(newLines.get(j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }

        List<Edit> edits = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (oldLines.get(i).equals(newLines.get(j))) {
                edits.add(new Edit(EditType.KEEP, oldLines.get(i), i + 1, j + 1));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                edits.add(new Edit(EditType.DELETE, oldLines.get(i), i + 1, -1));
                i++;
            } else {
                edits.add(new Edit(EditType.INSERT, newLines.get(j), -1, j + 1));
                j++;
            }
        }
        while (i < m) {
            edits.add(new Edit(EditType.DELETE, oldLines.get(i), i + 1, -1));
            i++;
        }
        while (j < n) {
            edits.add(new Edit(EditType.INSERT, newLines.get(j), -1, j + 1));
            j++;
        }
        return edits;
    }

    /**
     * 把编辑脚本按上下文行数切成 hunk 输出
     */
    private static void appendHunks(StringBuilder sb, List<Edit> edits) {
        boolean[] nearChange = markNearChange(edits);

        int index = 0;
        int emitted = 0;
        while (index < edits.size()) {
            if (!nearChange[index]) {
                index++;
                continue;
            }

            int start = index;
            int end = index;
            while (end < edits.size() && nearChange[end]) {
                end++;
            }

            sb.append(buildHunkHeader(edits, start, end)).append('\n');
            for (int k = start; k < end; k++) {
                if (emitted >= MAX_OUTPUT_LINES) {
                    sb.append("... diff 过长已截断\n");
                    return;
                }
                Edit edit = edits.get(k);
                sb.append(edit.type.marker).append(edit.line).append('\n');
                emitted++;
            }
            index = end;
        }
    }

    /**
     * 标记哪些位置需要输出：变更行本身，以及其前后各 {@link #CONTEXT_LINES} 行
     */
    private static boolean[] markNearChange(List<Edit> edits) {
        boolean[] nearChange = new boolean[edits.size()];
        for (int k = 0; k < edits.size(); k++) {
            if (edits.get(k).type == EditType.KEEP) {
                continue;
            }
            int from = Math.max(0, k - CONTEXT_LINES);
            int to = Math.min(edits.size() - 1, k + CONTEXT_LINES);
            for (int c = from; c <= to; c++) {
                nearChange[c] = true;
            }
        }
        return nearChange;
    }

    private static String buildHunkHeader(List<Edit> edits, int start, int end) {
        int oldStart = 0;
        int newStart = 0;
        int oldCount = 0;
        int newCount = 0;

        for (int k = start; k < end; k++) {
            Edit edit = edits.get(k);
            if (edit.oldLineNo > 0) {
                if (oldStart == 0) {
                    oldStart = edit.oldLineNo;
                }
                oldCount++;
            }
            if (edit.newLineNo > 0) {
                if (newStart == 0) {
                    newStart = edit.newLineNo;
                }
                newCount++;
            }
        }

        return String.format("@@ -%d,%d +%d,%d @@", oldStart, oldCount, newStart, newCount);
    }

    private enum EditType {
        KEEP(' '),
        DELETE('-'),
        INSERT('+');

        private final char marker;

        EditType(char marker) {
            this.marker = marker;
        }
    }

    private record Edit(EditType type, String line, int oldLineNo, int newLineNo) {
    }
}

package io.leavesfly.jimi.tool.core.file;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DiffRenderer 单元测试
 */
class DiffRendererTest {

    @Test
    @DisplayName("内容一致时明确返回无变更，而不是空 diff")
    void identicalContentReportsNoChange() {
        assertEquals("(无变更)", DiffRenderer.render("a.txt", "same", "same"));
    }

    @Test
    @DisplayName("单行修改同时给出删除行与新增行")
    void singleLineChangeShowsBothSides() {
        String diff = DiffRenderer.render("a.txt", "hello\nworld\n", "hello\njimi\n");

        assertTrue(diff.contains("-world"), diff);
        assertTrue(diff.contains("+jimi"), diff);
        // 未改动的行作为上下文保留，且不带 +/- 标记
        assertTrue(diff.contains(" hello"), diff);
    }

    @Test
    @DisplayName("hunk 头包含新旧行号区间")
    void hunkHeaderCarriesLineRanges() {
        String diff = DiffRenderer.render("a.txt", "a\nb\nc\n", "a\nB\nc\n");

        assertTrue(diff.contains("@@ -"), diff);
        assertTrue(diff.contains("+++ a.txt"), diff);
        assertTrue(diff.contains("--- a.txt"), diff);
    }

    @Test
    @DisplayName("远离改动的行不会被输出，避免整文件进上下文")
    void farAwayLinesAreOmitted() {
        StringBuilder before = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            before.append("line").append(i).append('\n');
        }
        String after = before.toString().replace("line30", "CHANGED30");

        String diff = DiffRenderer.render("big.txt", before.toString(), after);

        assertTrue(diff.contains("+CHANGED30"), diff);
        assertTrue(diff.contains(" line29"), diff);
        // 距离改动 3 行以上的内容应被裁掉
        assertFalse(diff.contains("line10"), diff);
        assertFalse(diff.contains("line50"), diff);
    }

    @Test
    @DisplayName("纯新增内容全部标记为新增行")
    void pureInsertionMarksAllAsAdded() {
        String diff = DiffRenderer.render("a.txt", "a\n", "a\nb\nc\n");

        assertTrue(diff.contains("+b"), diff);
        assertTrue(diff.contains("+c"), diff);
        assertFalse(diff.contains("-a"), diff);
    }

    @Test
    @DisplayName("纯删除内容全部标记为删除行")
    void pureDeletionMarksAllAsRemoved() {
        String diff = DiffRenderer.render("a.txt", "a\nb\nc\n", "a\n");

        assertTrue(diff.contains("-b"), diff);
        assertTrue(diff.contains("-c"), diff);
    }

    @Test
    @DisplayName("新建文件预览使用 /dev/null 作为源")
    void newFilePreviewUsesDevNull() {
        String diff = DiffRenderer.renderNewFile("new.txt", "x\ny\n");

        assertTrue(diff.contains("--- /dev/null"), diff);
        assertTrue(diff.contains("+++ new.txt"), diff);
        assertTrue(diff.contains("+x"), diff);
        assertTrue(diff.contains("+y"), diff);
    }

    @Test
    @DisplayName("超大文件退化为摘要，不做逐行比对")
    void oversizedFileFallsBackToSummary() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            huge.append("l").append(i).append('\n');
        }

        String diff = DiffRenderer.render("huge.txt", huge.toString(), huge + "tail\n");

        assertTrue(diff.contains("文件过大"), diff);
    }

    @Test
    @DisplayName("null 内容按空文件处理，不抛异常")
    void nullContentIsTreatedAsEmpty() {
        String diff = DiffRenderer.render("a.txt", null, "new\n");

        assertTrue(diff.contains("+new"), diff);
    }
}

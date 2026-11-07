package io.leavesfly.jimi.tool.core.file;

import io.leavesfly.jimi.core.engine.context.BuiltinSystemPromptArgs;
import io.leavesfly.jimi.core.permission.ToolRisk;
import io.leavesfly.jimi.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StrReplaceFile 编辑语义测试
 * <p>
 * 覆盖 replace_all 语义、唯一性约束，以及"预览与实际写入必须一致"这条不变量。
 */
class StrReplaceFileTest {

    @TempDir
    Path workDir;

    private StrReplaceFile tool;

    @BeforeEach
    void setUp() {
        tool = new StrReplaceFile();
        tool.setBuiltinArgs(BuiltinSystemPromptArgs.builder().jimiWorkDir(workDir).build());
    }

    private Path writeFile(String name, String content) throws IOException {
        Path file = workDir.resolve(name);
        Files.writeString(file, content);
        return file;
    }

    private ToolResult run(StrReplaceFile.Params params) {
        return tool.execute(params).block(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("声明为写入风险并以 path 作为权限目标")
    void declaresWriteRiskAndPathTarget() {
        assertEquals(ToolRisk.WRITE, tool.getRisk());
        assertEquals(List.of("path"), tool.getPermissionTargetFields());
    }

    @Test
    @DisplayName("唯一匹配时正常替换并回显 diff")
    void uniqueMatchIsReplacedAndDiffReturned() throws IOException {
        Path file = writeFile("a.txt", "alpha\nbeta\ngamma\n");

        ToolResult result = run(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("beta")
                .new_str("BETA")
                .build());

        assertNotNull(result);
        assertTrue(result.isOk(), result.getMessage());
        assertEquals("alpha\nBETA\ngamma\n", Files.readString(file));
        assertTrue(result.getOutput().contains("+BETA"), result.getOutput());
    }

    @Test
    @DisplayName("多处匹配且未开启 replace_all 时报错，且不改动文件")
    void multipleMatchesWithoutReplaceAllFails() throws IOException {
        Path file = writeFile("a.txt", "x\nx\n");
        String original = Files.readString(file);

        ToolResult result = run(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("x")
                .new_str("y")
                .build());

        assertNotNull(result);
        assertTrue(result.isError());
        assertTrue(result.getMessage().contains("replace_all"), result.getMessage());
        assertEquals(original, Files.readString(file), "报错路径不得留下半成品修改");
    }

    @Test
    @DisplayName("replace_all=true 时替换全部匹配并报告次数")
    void replaceAllReplacesEveryOccurrence() throws IOException {
        Path file = writeFile("a.txt", "foo\nbar\nfoo\nfoo\n");

        ToolResult result = run(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("foo")
                .new_str("baz")
                .replace_all(true)
                .build());

        assertNotNull(result);
        assertTrue(result.isOk(), result.getMessage());
        assertEquals("baz\nbar\nbaz\nbaz\n", Files.readString(file));
        assertTrue(result.getMessage().contains("3"), result.getMessage());
    }

    @Test
    @DisplayName("replace_all 使用字面量替换，不把 old_str 当正则")
    void replaceAllTreatsOldStrAsLiteral() throws IOException {
        Path file = writeFile("a.txt", "a.c\nabc\na.c\n");

        ToolResult result = run(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("a.c")
                .new_str("X")
                .replace_all(true)
                .build());

        assertNotNull(result);
        assertTrue(result.isOk(), result.getMessage());
        // 若按正则处理，abc 也会被替换
        assertEquals("X\nabc\nX\n", Files.readString(file));
    }

    @Test
    @DisplayName("预览与实际写入结果一致，且预览不落盘")
    void previewMatchesActualWriteAndDoesNotTouchDisk() throws IOException {
        Path file = writeFile("a.txt", "one\ntwo\n");
        StrReplaceFile.Params params = StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("two")
                .new_str("TWO")
                .build();

        String preview = tool.previewChange(params);

        assertNotNull(preview);
        assertTrue(preview.contains("+TWO"), preview);
        assertEquals("one\ntwo\n", Files.readString(file), "预览阶段绝不能写盘");

        ToolResult result = run(params);
        assertTrue(result.isOk());
        assertEquals(preview, result.getOutput(), "预览与执行后的 diff 必须一致");
    }

    @Test
    @DisplayName("匹配失败时预览返回 null 而不是抛异常")
    void previewReturnsNullWhenMatchFails() throws IOException {
        Path file = writeFile("a.txt", "one\n");

        String preview = tool.previewChange(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("nonexistent")
                .new_str("x")
                .build());

        assertNull(preview);
    }

    @Test
    @DisplayName("old_str 与 new_str 相同时判为无意义替换")
    void identicalStringsAreRejected() throws IOException {
        Path file = writeFile("a.txt", "same\n");

        ToolResult result = run(StrReplaceFile.Params.builder()
                .path(file.toString())
                .old_str("same")
                .new_str("same")
                .build());

        assertNotNull(result);
        assertTrue(result.isError());
    }

    @Test
    @DisplayName("工作目录外的路径被拒绝")
    void pathOutsideWorkDirIsRejected() throws IOException {
        Path outside = Files.createTempFile("outside", ".txt");
        Files.writeString(outside, "data\n");
        try {
            ToolResult result = run(StrReplaceFile.Params.builder()
                    .path(outside.toString())
                    .old_str("data")
                    .new_str("hacked")
                    .build());

            assertNotNull(result);
            assertTrue(result.isError());
            assertEquals("data\n", Files.readString(outside));
        } finally {
            Files.deleteIfExists(outside);
        }
    }
}

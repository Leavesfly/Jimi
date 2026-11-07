package io.leavesfly.jimi.tool.core.file;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.leavesfly.jimi.core.engine.context.BuiltinSystemPromptArgs;
import io.leavesfly.jimi.core.permission.ToolRisk;
import io.leavesfly.jimi.tool.AbstractTool;
import io.leavesfly.jimi.tool.ToolResult;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * StrReplaceFile 工具 - 字符串替换文件内容
 * <p>
 * 参数设计参考 Claude Code 的 str_replace_editor，采用扁平化结构：
 * - path: 文件路径
 * - old_str: 要替换的旧字符串
 * - new_str: 替换后的新字符串
 * - replace_all: 是否替换全部匹配
 * <p>
 * 审批与沙箱判定不在本工具内部，而是统一由
 * {@link io.leavesfly.jimi.core.permission.PermissionGate} 在调度层完成，
 * 本工具只需通过 {@link #getRisk()} 声明风险、通过 {@link #previewChange} 提供 diff。
 * <p>
 * 使用 @Scope("prototype") 使每次获取都是新实例
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class StrReplaceFile extends AbstractTool<StrReplaceFile.Params> {

    private Path workDir;

    /**
     * 参数模型 - 扁平化设计，便于 LLM 生成正确的 JSON
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Params {
        /**
         * 文件绝对路径
         */
        @JsonPropertyDescription("要编辑的文件绝对路径。支持绝对路径或相对于工作目录的相对路径")
        private String path;

        /**
         * 要替换的旧字符串（精确匹配）
         */
        @JsonPropertyDescription("要替换的原始字符串，必须与文件中的内容完全一致（包括缩进、空格和换行），且必须在文件中唯一。建议先用 ReadFile 确认文件内容后再填写")
        private String old_str;

        /**
         * 替换后的新字符串
         */
        @JsonPropertyDescription("替换后的新字符串。如果要删除 old_str，传空字符串 \"\" 即可。不传此参数等同于空字符串")
        @Builder.Default
        private String new_str = "";

        /**
         * 是否替换所有匹配
         */
        @JsonPropertyDescription("是否替换文件中所有匹配项。默认 false（要求 old_str 唯一匹配）；需要批量重命名或批量替换时传 true")
        @Builder.Default
        private boolean replace_all = false;
    }

    public StrReplaceFile() {
        super(
                "StrReplaceFile",
                "替换文件中的字符串。old_str 必须与文件内容完全一致（包括缩进和换行）；" +
                        "默认要求在文件中唯一匹配，匹配到多处时会报错，需补充更多上下文；" +
                        "若确实需要批量替换所有匹配项，传 replace_all=true。" +
                        "如果替换失败，工具会返回最相似的片段帮助你修正。" +
                        "建议先用 ReadFile 查看文件内容，再调用本工具。",
                Params.class
        );
    }

    @Override
    public boolean isConcurrentSafe() {
        return false;
    }

    @Override
    public ToolRisk getRisk() {
        return ToolRisk.WRITE;
    }

    @Override
    public List<String> getPermissionTargetFields() {
        return List.of("path");
    }

    /**
     * 审批前的变更预览：在不落盘的前提下算出替换后的内容并生成 unified diff
     */
    @Override
    public String previewChange(Params params) {
        if (params == null || params.path == null || params.old_str == null) {
            return null;
        }
        try {
            Path targetPath = resolvePath(params.path);
            if (!Files.isRegularFile(targetPath)) {
                return null;
            }
            String content = Files.readString(targetPath);
            ReplaceOutcome outcome = computeNewContent(content, params);
            if (outcome.error() != null) {
                return null;
            }
            return DiffRenderer.render(params.path, content, outcome.newContent());
        } catch (Exception e) {
            log.debug("Failed to preview edit for {}", params.path, e);
            return null;
        }
    }

    public void setBuiltinArgs(BuiltinSystemPromptArgs builtinArgs) {
        this.workDir = builtinArgs.getJimiWorkDir();
    }

    @Override
    public Mono<ToolResult> execute(Params params) {
        return Mono.defer(() -> {
            try {
                // 验证参数
                if (params.path == null || params.path.trim().isEmpty()) {
                    return Mono.just(ToolResult.error(
                            "File path is required. Please provide a valid file path.",
                            "Missing path"
                    ));
                }

                if (params.old_str == null || params.old_str.isEmpty()) {
                    return Mono.just(ToolResult.error(
                            "old_str is required and cannot be empty. " +
                                    "If you want to insert content, use WriteFile with append mode instead.",
                            "Missing old_str"
                    ));
                }

                // new_str 为 null 时视为空字符串（删除操作）
                if (params.new_str == null) {
                    params.new_str = "";
                }

                // 检查是否为无意义替换
                if (params.old_str.equals(params.new_str)) {
                    return Mono.just(ToolResult.error(
                            "old_str and new_str are identical. No changes needed.",
                            "No-op replacement"
                    ));
                }

                Path targetPath = resolvePath(params.path);

                // 先检查文件是否存在（必须在 validatePath 之前）
                if (!Files.exists(targetPath)) {
                    return Mono.just(ToolResult.error(
                            String.format("`%s` does not exist.", params.path),
                            "File not found"
                    ));
                }

                if (!Files.isRegularFile(targetPath)) {
                    return Mono.just(ToolResult.error(
                            String.format("`%s` is not a file.", params.path),
                            "Invalid path"
                    ));
                }

                // 现在验证路径安全性（文件已存在，toRealPath() 才能成功）
                ToolResult pathError = validatePath(targetPath);
                if (pathError != null) {
                    return Mono.just(pathError);
                }

                return doReplaceString(targetPath, params);

            } catch (Exception e) {
                log.error("Error in StrReplaceFile.execute", e);
                return Mono.just(ToolResult.error(
                        String.format("Failed to edit file. Error: %s", e.getMessage()),
                        "Edit failed"
                ));
            }
        });
    }

    /**
     * 解析目标路径，支持相对工作目录的相对路径
     */
    private Path resolvePath(String rawPath) {
        Path path = Path.of(rawPath);
        return path.isAbsolute() ? path : workDir.resolve(path).normalize();
    }

    /**
     * 验证路径安全性
     * 注意：调用此方法前必须确保文件存在，否则 toRealPath() 会失败
     */
    private ToolResult validatePath(Path targetPath) {
        try {
            Path resolvedPath = targetPath.toRealPath();
            Path resolvedWorkDir = workDir.toRealPath();

            if (!resolvedPath.startsWith(resolvedWorkDir)) {
                return ToolResult.error(
                        String.format("`%s` is outside the working directory. You can only edit files within the working directory.", targetPath),
                        "Path outside working directory"
                );
            }
        } catch (Exception e) {
            // 路径验证失败应该返回错误，而不是默认通过
            log.error("Path validation failed for: {}", targetPath, e);
            return ToolResult.error(
                    String.format("Failed to validate path safety: %s", e.getMessage()),
                    "Path validation failed"
            );
        }

        return null;
    }

    /**
     * 执行字符串替换
     */
    private Mono<ToolResult> doReplaceString(Path targetPath, Params params) {
        try {
            String content = Files.readString(targetPath);

            ReplaceOutcome outcome = computeNewContent(content, params);
            if (outcome.error() != null) {
                return Mono.just(outcome.error());
            }

            Files.writeString(targetPath, outcome.newContent());

            // 回显 diff：让模型能确认改动落在了预期位置，而不是只得到一句“成功”
            String diff = DiffRenderer.render(params.path, content, outcome.newContent());
            String message = params.replace_all
                    ? String.format("File edited successfully (%d occurrences replaced).", outcome.occurrences())
                    : "File edited successfully.";

            return Mono.just(ToolResult.ok(diff, message));

        } catch (Exception e) {
            log.error("Failed to edit file: {}", params.path, e);
            return Mono.just(ToolResult.error(
                    String.format("Failed to edit. Error: %s", e.getMessage()),
                    "Edit failed"
            ));
        }
    }

    /**
     * 计算替换后的内容
     * <p>
     * 纯函数，不碰磁盘：审批前的预览与实际写入共用同一套逻辑，
     * 避免“预览看到的”和“实际写入的”不一致。
     */
    private ReplaceOutcome computeNewContent(String content, Params params) {
        int index = content.indexOf(params.old_str);

        if (index == -1) {
            // 匹配失败，尝试提供诊断信息帮助大模型自我修正
            return ReplaceOutcome.failed(buildNotFoundError(content, params.old_str));
        }

        int occurrences = countOccurrences(content, params.old_str);

        // 多处匹配且未显式要求全量替换时必须报错：静默只改第一处会让调用方
        // 误以为全部生效，留下一个看不见的半成品修改
        if (occurrences > 1 && !params.replace_all) {
            return ReplaceOutcome.failed(ToolResult.error(
                    String.format("old_str is not unique: found %d occurrences in the file. "
                            + "Include more surrounding context so it matches exactly one location, "
                            + "or set replace_all=true to replace all of them.", occurrences),
                    String.format("old_str matched %d times", occurrences)
            ));
        }

        String newContent = params.replace_all
                ? content.replace(params.old_str, params.new_str)
                : content.substring(0, index) + params.new_str
                + content.substring(index + params.old_str.length());

        return new ReplaceOutcome(newContent, occurrences, null);
    }

    /**
     * 替换计算结果：成功时带新内容与匹配数，失败时带错误
     */
    private record ReplaceOutcome(String newContent, int occurrences, ToolResult error) {

        static ReplaceOutcome failed(ToolResult error) {
            return new ReplaceOutcome(null, 0, error);
        }
    }

    /**
     * 构建匹配失败的诊断错误信息
     * 帮助大模型理解为什么匹配失败，并给出修正建议
     */
    private ToolResult buildNotFoundError(String fileContent, String oldStr) {
        StringBuilder errorMsg = new StringBuilder();
        errorMsg.append("The old_str was not found in the file. ");

        // 尝试忽略前后空白的匹配
        String trimmedOldStr = oldStr.trim();
        if (!trimmedOldStr.isEmpty()) {
            // 按行搜索，找最相似的片段
            String bestMatch = findMostSimilarFragment(fileContent, oldStr);
            if (bestMatch != null) {
                errorMsg.append("Did you mean this similar content?\n\n");
                errorMsg.append("```\n").append(bestMatch).append("\n```\n\n");
                errorMsg.append("Make sure old_str matches the file content exactly, ");
                errorMsg.append("including whitespace and indentation.");
            } else {
                // 尝试找到第一行是否存在
                String firstLine = oldStr.split("\n", 2)[0].trim();
                if (!firstLine.isEmpty() && fileContent.contains(firstLine)) {
                    int lineIndex = findLineNumber(fileContent, firstLine);
                    errorMsg.append(String.format(
                            "The first line \"%s\" was found at line %d, " +
                                    "but the full old_str does not match. " +
                                    "Please use ReadFile to check the exact content around line %d, " +
                                    "then retry with the correct old_str.",
                            truncateForDisplay(firstLine, 60), lineIndex, lineIndex
                    ));
                } else {
                    errorMsg.append("The content does not exist in this file. " +
                            "Please use ReadFile to verify the file content first.");
                }
            }
        }

        return ToolResult.error(errorMsg.toString(), "String not found");
    }

    /**
     * 在文件内容中查找与 oldStr 最相似的片段
     * 使用滑动窗口 + 行级别匹配
     */
    private String findMostSimilarFragment(String fileContent, String oldStr) {
        String[] oldLines = oldStr.split("\n");
        String[] fileLines = fileContent.split("\n");

        if (oldLines.length == 0 || fileLines.length == 0) {
            return null;
        }

        // 找到第一行的最佳匹配位置
        String firstOldLine = oldLines[0].trim();
        if (firstOldLine.isEmpty()) {
            return null;
        }

        int bestStartLine = -1;
        double bestSimilarity = 0;

        for (int i = 0; i <= fileLines.length - oldLines.length; i++) {
            if (fileLines[i].trim().contains(firstOldLine) || firstOldLine.contains(fileLines[i].trim())) {
                // 计算从这个位置开始的相似度
                double similarity = calculateBlockSimilarity(fileLines, i, oldLines);
                if (similarity > bestSimilarity && similarity >= 0.5) {
                    bestSimilarity = similarity;
                    bestStartLine = i;
                }
            }
        }

        if (bestStartLine == -1) {
            return null;
        }

        // 提取匹配的片段
        int endLine = Math.min(bestStartLine + oldLines.length, fileLines.length);
        List<String> matchedLines = new ArrayList<>();
        for (int i = bestStartLine; i < endLine; i++) {
            matchedLines.add(fileLines[i]);
        }
        return String.join("\n", matchedLines);
    }

    /**
     * 计算两个代码块的相似度（0.0 ~ 1.0）
     */
    private double calculateBlockSimilarity(String[] fileLines, int startIndex, String[] oldLines) {
        int matchCount = 0;
        int compareLength = Math.min(oldLines.length, fileLines.length - startIndex);

        for (int i = 0; i < compareLength; i++) {
            String fileLine = fileLines[startIndex + i].trim();
            String oldLine = oldLines[i].trim();
            if (fileLine.equals(oldLine)) {
                matchCount++;
            }
        }

        return (double) matchCount / oldLines.length;
    }

    /**
     * 统计字符串出现次数
     */
    private int countOccurrences(String content, String target) {
        int count = 0;
        int index = 0;
        while ((index = content.indexOf(target, index)) != -1) {
            count++;
            index += target.length();
        }
        return count;
    }

    /**
     * 查找内容所在行号（1-based）
     */
    private int findLineNumber(String content, String target) {
        int index = content.indexOf(target);
        if (index == -1) {
            return -1;
        }
        int lineNumber = 1;
        for (int i = 0; i < index; i++) {
            if (content.charAt(i) == '\n') {
                lineNumber++;
            }
        }
        return lineNumber;
    }

    /**
     * 截断字符串用于显示
     */
    private String truncateForDisplay(String str, int maxLength) {
        if (str.length() <= maxLength) {
            return str;
        }
        return str.substring(0, maxLength - 3) + "...";
    }
}

package io.leavesfly.jimi.tool.core.file;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.leavesfly.jimi.config.info.SandboxConfig;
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
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * WriteFile 工具 - 写入文件内容
 * 支持覆盖（overwrite）和追加（append）两种模式
 * <p>
 * 审批与路径沙箱判定统一由
 * {@link io.leavesfly.jimi.core.permission.PermissionGate} 在调度层完成；
 * 本工具只保留与内容相关的体积上限检查（闸门拿不到待写入内容）。
 * <p>
 * 使用 @Scope("prototype") 使每次获取都是新实例
 */
@Slf4j
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class WriteFile extends AbstractTool<WriteFile.Params> {

    private Path workDir;

    /**
     * 沙箱配置，仅用于文件体积上限检查；可为 null
     */
    private SandboxConfig sandboxConfig;

    /**
     * 参数模型
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Params {
        /**
         * 文件绝对路径
         */
        @JsonPropertyDescription("文件的绝对路径，必须是完整路径（例如：/home/user/file.txt）")
        private String path;

        /**
         * 要写入的内容
         */
        @JsonPropertyDescription("需要写入文件的文本内容")
        private String content;

        /**
         * 写入模式：overwrite（覆盖）或 append（追加）
         */
        @JsonPropertyDescription("写入模式：overwrite（覆盖原有内容）或 append（追加到文件末尾）。默认为 overwrite")
        @Builder.Default
        private String mode = "overwrite";
    }

    /**
     * 默认构造函数（Spring 调用）
     */
    public WriteFile() {
        super(
                "WriteFile",
                "将内容写入文件。支持覆盖（overwrite）和追加（append）模式。",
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
     * 审批前的变更预览：新建文件展示全量新增，覆盖已有文件展示 diff
     */
    @Override
    public String previewChange(Params params) {
        if (params == null || params.path == null || params.content == null) {
            return null;
        }
        try {
            Path targetPath = Path.of(params.path);
            if (!Files.isRegularFile(targetPath)) {
                return DiffRenderer.renderNewFile(params.path, params.content);
            }
            String existing = Files.readString(targetPath);
            String updated = "append".equals(params.mode) ? existing + params.content : params.content;
            return DiffRenderer.render(params.path, existing, updated);
        } catch (Exception e) {
            log.debug("Failed to preview write for {}", params.path, e);
            return null;
        }
    }

    /**
     * 设置运行时参数
     */
    public void setBuiltinArgs(BuiltinSystemPromptArgs builtinArgs) {
        this.workDir = builtinArgs.getJimiWorkDir();
    }

    public void setSandboxConfig(SandboxConfig sandboxConfig) {
        this.sandboxConfig = sandboxConfig;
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

                if (params.content == null) {
                    return Mono.just(ToolResult.error(
                            "Content is required. Please provide content to write.",
                            "Missing content"
                    ));
                }

                Path targetPath = Path.of(params.path);

                // 验证路径
                if (!targetPath.isAbsolute()) {
                    return Mono.just(ToolResult.error(
                            String.format("`%s` is not an absolute path. You must provide an absolute path to write a file.", params.path),
                            "Invalid path"
                    ));
                }

                ToolResult pathError = validatePath(targetPath);
                if (pathError != null) {
                    return Mono.just(pathError);
                }

                if (!Files.exists(targetPath.getParent())) {
                    return Mono.just(ToolResult.error(
                            String.format("`%s` parent directory does not exist.", params.path),
                            "Parent directory not found"
                    ));
                }

                // 验证模式
                if (!"overwrite".equals(params.mode) && !"append".equals(params.mode)) {
                    return Mono.just(ToolResult.error(
                            String.format("Invalid write mode: `%s`. Mode must be either `overwrite` or `append`.", params.mode),
                            "Invalid write mode"
                    ));
                }

                // 文件体积上限：依赖待写入内容，权限闸门拿不到这个信息，所以留在工具内
                ToolResult sizeError = validateContentSize(params.content);
                if (sizeError != null) {
                    return Mono.just(sizeError);
                }

                return doWriteFile(targetPath, params);

            } catch (Exception e) {
                log.error("Error in WriteFile.execute", e);
                return Mono.just(ToolResult.error(
                        String.format("Failed to write file. Error: %s", e.getMessage()),
                        "Failed to write file"
                ));
            }
        });
    }

    /**
     * 校验待写入内容是否超出沙箱配置的体积上限
     */
    private ToolResult validateContentSize(String content) {
        if (sandboxConfig == null || !sandboxConfig.isEnabled()) {
            return null;
        }
        long maxSize = sandboxConfig.getFilesystem().getMaxFileSize();
        if (content.length() > maxSize) {
            return ToolResult.error(
                    String.format("SANDBOXING: File size (%d bytes) exceeds limit (%d bytes)",
                            content.length(), maxSize),
                    "Sandbox violation"
            );
        }
        return null;
    }


    /**
     * 验证路径安全性
     */
    private ToolResult validatePath(Path targetPath) {
        try {
            Path resolvedPath = targetPath.toRealPath();
            Path resolvedWorkDir = workDir.toRealPath();

            if (!resolvedPath.startsWith(resolvedWorkDir)) {
                return ToolResult.error(
                        String.format("`%s` is outside the working directory. You can only write files within the working directory.", targetPath),
                        "Path outside working directory"
                );
            }
        } catch (Exception e) {
            // 文件不存在时，检查父目录
            try {
                Path parentPath = targetPath.getParent();
                if (parentPath != null && Files.exists(parentPath)) {
                    Path resolvedParent = parentPath.toRealPath();
                    Path resolvedWorkDir = workDir.toRealPath();

                    if (!resolvedParent.startsWith(resolvedWorkDir)) {
                        return ToolResult.error(
                                String.format("`%s` is outside the working directory. You can only write files within the working directory.", targetPath),
                                "Path outside working directory"
                        );
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to validate path: {}", targetPath, ex);
            }
        }

        return null;
    }

    /**
     * 执行文件写入
     */
    private Mono<ToolResult> doWriteFile(Path targetPath, Params params) {
        try {
            // 直接写入文件内容（Jackson已正确处理JSON层的转义）
            if ("overwrite".equals(params.mode)) {
                Files.writeString(targetPath, params.content);
            } else {
                Files.writeString(targetPath, params.content,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }

            // 获取文件大小
            long fileSize = Files.size(targetPath);
            String action = "overwrite".equals(params.mode) ? "overwritten" : "appended to";

            return Mono.just(ToolResult.ok(
                    "",
                    String.format("File successfully %s. Current size: %d bytes.", action, fileSize)
            ));

        } catch (Exception e) {
            log.error("Failed to write file: {}", params.path, e);
            return Mono.just(ToolResult.error(
                    String.format("Failed to write to %s. Error: %s", params.path, e.getMessage()),
                    "Failed to write file"
            ));
        }
    }

}

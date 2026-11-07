package io.leavesfly.jimi.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.leavesfly.jimi.config.info.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.HashMap;
import java.util.Map;

/**
 * Jimi 全局配置
 * 统一管理所有配置信息
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JimiConfig {

    /**
     * 默认模型名称
     */
    @JsonProperty("default_model")
    @Builder.Default
    private String defaultModel = "";

    /**
     * 模型配置映射
     */
    @JsonProperty("models")
    @NotNull
    @Valid
    @Builder.Default
    private Map<String, LLMModelConfig> models = new HashMap<>();

    /**
     * 提供商配置映射
     */
    @JsonProperty("providers")
    @NotNull
    @Valid
    @Builder.Default
    private Map<String, LLMProviderConfig> providers = new HashMap<>();

    /**
     * 循环控制配置
     */
    @JsonProperty("loop_control")
    @NotNull
    @Valid
    @Builder.Default
    private LoopControlConfig loopControl = new LoopControlConfig();

    /**
     * Web搜索配置
     */
    @JsonProperty("web_search")
    @Valid
    @Builder.Default
    private WebSearchConfig webSearch = new WebSearchConfig();

    /**
     * Shell UI 配置
     */
    @JsonProperty("shell_ui")
    @Valid
    @Builder.Default
    private ShellUIConfig shellUI = new ShellUIConfig();

    /**
     * 记忆系统配置
     */
    @JsonProperty("memory")
    @Valid
    @Builder.Default
    private MemoryConfig memory = new MemoryConfig();

    /**
     * MetaTool 配置
     */
    @JsonProperty("meta_tool")
    @Valid
    @Builder.Default
    private MetaToolConfig metaTool = new MetaToolConfig();

    /**
     * 沙箱配置
     */
    @JsonProperty("sandbox")
    @Valid
    @Builder.Default
    private SandboxConfig sandbox = new SandboxConfig();

    /**
     * 工具权限配置（allow / deny / ask 规则与权限模式）
     */
    @JsonProperty("permission")
    @Valid
    @Builder.Default
    private PermissionConfig permission = new PermissionConfig();

    /**
     * 检查点配置（文件改动前自动快照，供 /rewind 回滚）
     */
    @JsonProperty("checkpoint")
    @Valid
    @Builder.Default
    private CheckpointConfig checkpoint = new CheckpointConfig();

    /**
     * Loop Engineering 配置
     */
    @JsonProperty("loop_engineering")
    @Valid
    @Builder.Default
    private LoopEngineeringConfig loopEngineering = new LoopEngineeringConfig();

    /**
     * 工具输出配置（大输出落盘）
     */
    @JsonProperty("tool_output")
    @Valid
    @Builder.Default
    private ToolOutputConfig toolOutput = new ToolOutputConfig();

    /**
     * 自我改进配置（默认关闭）
     */
    @JsonProperty("refine")
    @Valid
    @Builder.Default
    private RefineConfig refine = new RefineConfig();

    /**
     * 子 Agent 编排配置
     */
    @JsonProperty("subagent")
    @Valid
    @Builder.Default
    private SubagentConfig subagent = new SubagentConfig();


    /**
     * 验证配置的一致性
     */
    public void validate() {
        // 验证默认模型存在
        if (!defaultModel.isEmpty() && !models.containsKey(defaultModel)) {
            throw new IllegalStateException(
                    String.format("Default model '%s' not found in models", defaultModel)
            );
        }

        // 验证每个模型的提供商存在
        for (Map.Entry<String, LLMModelConfig> entry : models.entrySet()) {
            String modelName = entry.getKey();
            LLMModelConfig modelConfig = entry.getValue();
            if (!providers.containsKey(modelConfig.getProvider())) {
                throw new IllegalStateException(
                        String.format("Provider '%s' for model '%s' not found in providers",
                                modelConfig.getProvider(), modelName)
                );
            }
        }

    }
}

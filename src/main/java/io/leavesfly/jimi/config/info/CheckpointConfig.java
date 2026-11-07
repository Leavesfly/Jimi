package io.leavesfly.jimi.config.info;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 检查点配置
 * <p>
 * 检查点在每次文件写入类工具执行前自动快照目标文件，供 {@code /rewind} 回滚。
 * 快照只覆盖工具声明的目标文件，不做全仓库扫描，因此开销与改动规模成正比。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CheckpointConfig {

    /**
     * 是否启用检查点
     */
    @JsonProperty("enabled")
    @Builder.Default
    private boolean enabled = true;

    /**
     * 保留的检查点数量上限，超出后丢弃最旧的
     */
    @JsonProperty("max_checkpoints")
    @Builder.Default
    private int maxCheckpoints = 100;

    /**
     * 单个文件参与快照的体积上限（字节）
     * <p>
     * 超过上限的文件不快照并记录警告：把大文件反复拷进检查点目录，
     * 换来的回滚价值远低于磁盘与耗时代价。
     */
    @JsonProperty("max_file_size_bytes")
    @Builder.Default
    private long maxFileSizeBytes = 2 * 1024 * 1024L;
}

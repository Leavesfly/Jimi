package io.leavesfly.jimi.core.permission;

import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.function.Supplier;

/**
 * 一次工具调用的安全画像
 * <p>
 * 由 {@code ToolRegistry} 在真正执行前从工具声明与调用参数中解析出来，
 * 供 {@link PermissionGate} 做决策与展示。不含任何执行逻辑。
 *
 * @param toolName        工具名
 * @param risk            工具声明的风险等级
 * @param rawTargets      从参数中提取的权限目标原文（文件路径 / 命令 / URL），可为空
 * @param previewSupplier 变更预览的懒计算入口；仅在需要审批时才会被调用，可为 null
 */
@Slf4j
public record ToolInvocation(String toolName,
                             ToolRisk risk,
                             List<String> rawTargets,
                             Supplier<String> previewSupplier) {

    public ToolInvocation {
        risk = risk != null ? risk : ToolRisk.READ_ONLY;
        rawTargets = rawTargets != null ? List.copyOf(rawTargets) : List.of();
    }

    /**
     * 无法解析参数时的兜底画像
     * <p>
     * 刻意不降级为只读：参数解析失败说明我们并不了解这次调用要做什么，
     * 此时按 {@link ToolRisk#EXTERNAL} 处理会走审批，而非静默放行。
     */
    public static ToolInvocation unknown(String toolName) {
        return new ToolInvocation(toolName, ToolRisk.EXTERNAL, List.of(), null);
    }

    /**
     * 首个权限目标，用于审批提示展示；无目标时返回 null
     */
    public String displayTarget() {
        return rawTargets.isEmpty() ? null : rawTargets.get(0);
    }

    /**
     * 安全地取变更预览：预览只是辅助信息，任何异常都不应影响审批本身
     */
    public String preview() {
        if (previewSupplier == null) {
            return null;
        }
        try {
            return previewSupplier.get();
        } catch (Exception e) {
            log.debug("Failed to build change preview for tool {}", toolName, e);
            return null;
        }
    }
}

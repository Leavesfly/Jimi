package io.leavesfly.jimi.core.permission;

/**
 * 权限模式
 * <p>
 * 对齐 Claude Code 的 permission mode，用于在不改动规则列表的前提下
 * 整体调整交互强度。模式只影响"未被 deny 规则命中"的调用：
 * deny 规则始终是最高优先级的硬拒绝。
 */
public enum PermissionMode {

    /**
     * 默认模式：只读放行，有副作用的操作逐次询问
     */
    DEFAULT,

    /**
     * 自动接受文件编辑：写文件不再询问，执行命令与外部调用仍需审批
     */
    ACCEPT_EDITS,

    /**
     * 全部放行（等价于原有 YOLO 模式），仅适合完全可信的隔离环境
     */
    BYPASS_PERMISSIONS,

    /**
     * 计划模式：只允许只读工具，任何有副作用的调用直接拒绝
     */
    PLAN;

    /**
     * 解析配置值，无法识别时回退到 {@link #DEFAULT}
     * <p>
     * 同时兼容 camelCase、kebab-case 与 snake_case 写法
     * （{@code acceptEdits} / {@code accept-edits} / {@code ACCEPT_EDITS}）：
     * 分隔符在比较前一律剔除，避免因书写风格不同而静默退回默认模式——
     * 那会让用户以为设了 bypassPermissions 却仍在逆次审批。
     */
    public static PermissionMode from(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT;
        }
        String normalized = canonicalize(value);
        for (PermissionMode mode : values()) {
            if (canonicalize(mode.name()).equals(normalized)) {
                return mode;
            }
        }
        return DEFAULT;
    }

    private static String canonicalize(String value) {
        return value.trim()
                .replace("-", "")
                .replace("_", "")
                .toUpperCase();
    }
}

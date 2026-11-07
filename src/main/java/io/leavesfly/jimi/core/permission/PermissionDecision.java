package io.leavesfly.jimi.core.permission;

/**
 * 权限决策结果
 * <p>
 * 语义对齐 Claude Code 的 allow / deny / ask 三态：
 * - {@link #ALLOW} 直接执行，不打扰用户
 * - {@link #ASK} 交给用户审批
 * - {@link #DENY} 直接拒绝，不询问、不执行
 */
public enum PermissionDecision {

    ALLOW,

    ASK,

    DENY
}

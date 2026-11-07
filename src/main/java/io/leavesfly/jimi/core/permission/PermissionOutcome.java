package io.leavesfly.jimi.core.permission;

/**
 * 权限检查结果
 *
 * @param kind   结果类别
 * @param reason 供用户与模型理解的原因说明
 */
public record PermissionOutcome(Kind kind, String reason) {

    public enum Kind {

        /**
         * 放行
         */
        ALLOWED,

        /**
         * 被策略/沙箱拒绝：不询问用户，直接失败
         */
        DENIED_BY_POLICY,

        /**
         * 用户在审批中拒绝
         */
        REJECTED_BY_USER
    }

    public static PermissionOutcome allowed(String reason) {
        return new PermissionOutcome(Kind.ALLOWED, reason);
    }

    public static PermissionOutcome deniedByPolicy(String reason) {
        return new PermissionOutcome(Kind.DENIED_BY_POLICY, reason);
    }

    public static PermissionOutcome rejectedByUser() {
        return new PermissionOutcome(Kind.REJECTED_BY_USER, "用户拒绝了本次工具调用");
    }

    public boolean isAllowed() {
        return kind == Kind.ALLOWED;
    }
}

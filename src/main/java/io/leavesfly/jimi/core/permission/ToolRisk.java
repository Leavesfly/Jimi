package io.leavesfly.jimi.core.permission;

/**
 * 工具风险等级
 * <p>
 * 由工具自身声明，权限闸门据此决定：
 * - 未命中任何权限规则时的兜底决策（只读放行，其余询问）
 * - 需要执行哪一类沙箱校验（文件路径 / Shell 命令 / 网络）
 * - Plan 模式下是否直接拒绝
 * <p>
 * 默认值刻意选择最保守可用的 {@link #READ_ONLY}：新工具若忘记声明，
 * 只会被当作只读工具放行，而真正有副作用的工具必须显式声明，
 * 避免"忘记声明就等于拿到最高权限"的失效模式。
 */
public enum ToolRisk {

    /**
     * 只读：读文件、搜索、列目录等，不改变任何状态
     */
    READ_ONLY(false, false),

    /**
     * 写入本地文件系统
     */
    WRITE(true, true),

    /**
     * 执行任意代码或命令（Bash、JShell 等），风险最高
     */
    EXECUTE(true, false),

    /**
     * 访问网络
     */
    NETWORK(true, false),

    /**
     * 调用外部服务（MCP、插件工具），副作用不可知
     */
    EXTERNAL(true, false);

    /**
     * 是否有副作用（决定 Plan 模式是否拒绝、默认是否需要询问）
     */
    private final boolean mutating;

    /**
     * 是否属于"文件编辑"类操作（决定 acceptEdits 模式是否自动放行）
     */
    private final boolean fileEdit;

    ToolRisk(boolean mutating, boolean fileEdit) {
        this.mutating = mutating;
        this.fileEdit = fileEdit;
    }

    public boolean isMutating() {
        return mutating;
    }

    public boolean isFileEdit() {
        return fileEdit;
    }
}

package io.leavesfly.jimi.core.permission;

import io.leavesfly.jimi.config.info.PermissionConfig;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 权限策略
 * <p>
 * 把配置里的规则列表编译成可复用的匹配器，并按固定优先级给出决策：
 * <ol>
 *   <li>deny 规则 —— 硬拒绝。<b>包括 bypassPermissions 模式也不可越过</b>，
 *       让 deny 列表成为一条无论如何都成立的下界</li>
 *   <li>模式硬约束 —— plan 模式拒绝一切有副作用的调用；
 *       bypassPermissions 模式放行其余全部</li>
 *   <li>allow 规则 —— 免审批放行</li>
 *   <li>ask 规则 —— 强制审批</li>
 *   <li>按工具风险等级兜底 —— 只读放行，其余审批；
 *       acceptEdits 模式下文件编辑一并放行</li>
 * </ol>
 * 本类不可变，可安全地在多个反应式线程间共享。
 */
@Slf4j
public final class PermissionPolicy {

    private final PermissionMode mode;
    private final List<PermissionRule> denyRules;
    private final List<PermissionRule> allowRules;
    private final List<PermissionRule> askRules;

    public PermissionPolicy(PermissionMode mode,
                            List<PermissionRule> denyRules,
                            List<PermissionRule> allowRules,
                            List<PermissionRule> askRules) {
        this.mode = mode != null ? mode : PermissionMode.DEFAULT;
        this.denyRules = List.copyOf(denyRules);
        this.allowRules = List.copyOf(allowRules);
        this.askRules = List.copyOf(askRules);
    }

    /**
     * 从配置构建策略
     *
     * @param config 权限配置，null 时使用全默认值
     * @param yolo   历史的 YOLO 开关；为 true 时等价于 bypassPermissions 模式
     */
    public static PermissionPolicy from(PermissionConfig config, boolean yolo) {
        PermissionConfig effective = config != null ? config : new PermissionConfig();
        PermissionMode mode = yolo ? PermissionMode.BYPASS_PERMISSIONS
                : PermissionMode.from(effective.getMode());

        PermissionPolicy policy = new PermissionPolicy(
                mode,
                compile(effective.getDeny()),
                compile(effective.getAllow()),
                compile(effective.getAsk()));

        log.info("Permission policy initialized: mode={}, deny={}, allow={}, ask={}",
                mode, policy.denyRules.size(), policy.allowRules.size(), policy.askRules.size());
        return policy;
    }

    private static List<PermissionRule> compile(List<String> patterns) {
        if (patterns == null) {
            return List.of();
        }
        return patterns.stream()
                .map(PermissionRule::parse)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * 评估一次工具调用
     *
     * @param toolName 工具名
     * @param targets  权限目标的等价写法集合（绝对路径 / 相对路径 / 命令原文），可为空
     * @param risk     工具声明的风险等级
     */
    public Evaluation evaluate(String toolName, Collection<String> targets, ToolRisk risk) {
        ToolRisk effectiveRisk = risk != null ? risk : ToolRisk.READ_ONLY;

        PermissionRule denied = firstMatch(denyRules, toolName, targets);
        if (denied != null) {
            return new Evaluation(PermissionDecision.DENY,
                    "命中 deny 规则：" + denied.getRaw());
        }

        if (mode == PermissionMode.PLAN && effectiveRisk.isMutating()) {
            return new Evaluation(PermissionDecision.DENY,
                    "当前处于 plan 计划模式，仅允许只读工具；如需执行请先切换权限模式");
        }

        if (mode == PermissionMode.BYPASS_PERMISSIONS) {
            return new Evaluation(PermissionDecision.ALLOW, "bypassPermissions 模式放行");
        }

        PermissionRule allowed = firstMatch(allowRules, toolName, targets);
        if (allowed != null) {
            return new Evaluation(PermissionDecision.ALLOW, "命中 allow 规则：" + allowed.getRaw());
        }

        PermissionRule asked = firstMatch(askRules, toolName, targets);
        if (asked != null) {
            return new Evaluation(PermissionDecision.ASK, "命中 ask 规则：" + asked.getRaw());
        }

        if (!effectiveRisk.isMutating()) {
            return new Evaluation(PermissionDecision.ALLOW, "只读工具默认放行");
        }

        if (mode == PermissionMode.ACCEPT_EDITS && effectiveRisk.isFileEdit()) {
            return new Evaluation(PermissionDecision.ALLOW, "acceptEdits 模式自动接受文件编辑");
        }

        return new Evaluation(PermissionDecision.ASK,
                "工具风险等级为 " + effectiveRisk + "，默认需要审批");
    }

    private static PermissionRule firstMatch(List<PermissionRule> rules, String toolName,
                                             Collection<String> targets) {
        for (PermissionRule rule : rules) {
            if (rule.matches(toolName, targets)) {
                return rule;
            }
        }
        return null;
    }

    public PermissionMode getMode() {
        return mode;
    }

    /**
     * 评估结果：决策 + 可展示给用户和模型的理由
     */
    public record Evaluation(PermissionDecision decision, String reason) {
    }
}

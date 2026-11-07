package io.leavesfly.jimi.core.permission;

import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.approval.ApprovalResponse;
import io.leavesfly.jimi.core.sandbox.SandboxValidator;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 统一权限闸门
 * <p>
 * 这是所有工具调用的<b>唯一</b>安全收口点，串起三层判断：
 * <ol>
 *   <li>{@link PermissionPolicy} —— 用户配置的 allow / deny / ask 规则与权限模式</li>
 *   <li>{@link SandboxValidator} —— 路径、命令、网络的沙箱边界</li>
 *   <li>{@link Approval} —— 需要时向用户发起审批，并展示变更预览</li>
 * </ol>
 * 之所以必须集中在这里而不是各工具内部：审批逻辑一旦散落到工具里，
 * 任何新增工具（尤其是 MCP 工具与插件注入的工具）只要忘记调用审批
 * 就会静默获得完整权限，而这种失效不会抛异常、也不会有日志，
 * 只能靠人工审计发现。
 */
@Slf4j
public class PermissionGate {

    private final PermissionPolicy policy;
    private final Approval approval;

    /**
     * 沙箱校验器，可为 null（未启用沙箱能力时）
     */
    private final SandboxValidator sandboxValidator;

    /**
     * 工作目录，用于把相对路径目标展开成绝对路径参与规则匹配
     */
    private final Path workDir;

    public PermissionGate(PermissionPolicy policy,
                          Approval approval,
                          SandboxValidator sandboxValidator,
                          Path workDir) {
        this.policy = policy != null ? policy : PermissionPolicy.from(null, false);
        this.approval = approval;
        this.sandboxValidator = sandboxValidator;
        this.workDir = workDir;
    }

    /**
     * 检查一次工具调用是否可以执行
     *
     * @param invocation 工具调用画像
     * @param toolCallId 工具调用 ID，用于关联审批请求
     */
    public Mono<PermissionOutcome> check(ToolInvocation invocation, String toolCallId) {
        return Mono.defer(() -> {
            Set<String> targets = expandTargets(invocation);

            // === 1. 规则与模式 ===
            PermissionPolicy.Evaluation evaluation =
                    policy.evaluate(invocation.toolName(), targets, invocation.risk());
            if (evaluation.decision() == PermissionDecision.DENY) {
                log.warn("Permission denied for tool {}: {}", invocation.toolName(), evaluation.reason());
                return Mono.just(PermissionOutcome.deniedByPolicy(evaluation.reason()));
            }

            // === 2. 沙箱边界 ===
            SandboxOutcome sandbox = validateSandbox(invocation);
            if (sandbox.denied()) {
                log.warn("Sandbox denied tool {}: {}", invocation.toolName(), sandbox.reason());
                return Mono.just(PermissionOutcome.deniedByPolicy("SANDBOXING: " + sandbox.reason()));
            }

            // 沙箱要求审批时必须升级为 ASK：即使规则命中 allow，也不能绕过沙箱的
            // "越界但可授权" 判定，否则沙箱配置形同虚设
            boolean needApproval = evaluation.decision() == PermissionDecision.ASK
                    || sandbox.requiresApproval();
            if (!needApproval) {
                log.debug("Permission allowed for tool {}: {}", invocation.toolName(), evaluation.reason());
                return Mono.just(PermissionOutcome.allowed(evaluation.reason()));
            }

            // === 3. 用户审批 ===
            if (invocation.risk() != ToolRisk.WRITE) return requestApproval(invocation, toolCallId, sandbox.reason());
            return Mono.fromCallable(() -> fileFingerprint(invocation)).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                    .flatMap(before -> requestApproval(invocation, toolCallId, sandbox.reason())
                            .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                            .map(outcome -> {
                                if (!outcome.isAllowed()) return outcome;
                                return before.equals(fileFingerprint(invocation)) ? outcome
                                        : PermissionOutcome.deniedByPolicy("预览已失效：文件在审批期间被修改，请重新提交工具调用并确认新 Diff");
                            }));
        });
    }

    /**
     * 发起审批：审批粒度按<b>工具名</b>缓存，而非粗粒度的操作类别。
     * 用户选择"本次会话全部批准"时只会放开这一个工具，不会顺带放开
     * 同类别的其他工具。
     */
    private Mono<PermissionOutcome> requestApproval(ToolInvocation invocation, String toolCallId,
                                                    String sandboxReason) {
        if (approval == null) {
            // 没有审批通道意味着无人可问，此时放行等于默认同意，必须拒绝
            log.error("Tool {} requires approval but no approval channel is available", invocation.toolName());
            return Mono.just(PermissionOutcome.deniedByPolicy(
                    "本次调用需要审批，但当前会话没有可用的审批通道"));
        }

        String description = buildDescription(invocation, sandboxReason);
        return approval.requestApproval(toolCallId, invocation.toolName(), description, invocation.preview())
                .map(response -> response == ApprovalResponse.REJECT
                        ? PermissionOutcome.rejectedByUser()
                        : PermissionOutcome.allowed("用户批准"));
    }

    private String fileFingerprint(ToolInvocation invocation) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (String target : invocation.rawTargets()) {
                Path file = resolve(target);
                digest.update(file.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (!java.nio.file.Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    digest.update((byte) 0);
                    continue;
                }
                digest.update((byte) 1);
                digest.update(file.toRealPath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                try (var input = java.nio.file.Files.newInputStream(file)) {
                    byte[] buffer = new byte[8192];
                    int size;
                    while ((size = input.read(buffer)) != -1) digest.update(buffer, 0, size);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("无法核验审批文件版本", e);
        }
    }

    private String buildDescription(ToolInvocation invocation, String sandboxReason) {
        StringBuilder sb = new StringBuilder();
        sb.append(invocation.toolName());
        String target = invocation.displayTarget();
        if (target != null && !target.isBlank()) {
            sb.append("  ").append(truncate(target, 200));
        }
        if (sandboxReason != null && !sandboxReason.isBlank()) {
            sb.append("  (沙箱: ").append(sandboxReason).append(')');
        }
        return sb.toString();
    }

    private static String truncate(String value, int maxLength) {
        String singleLine = value.replace('\n', ' ');
        return singleLine.length() <= maxLength
                ? singleLine
                : singleLine.substring(0, maxLength - 3) + "...";
    }

    /**
     * 按风险等级选择对应的沙箱校验
     * <p>
     * 目标语义由风险等级推断：文件类风险（读/写）的目标是路径，
     * EXECUTE 的目标是命令或代码，NETWORK 的目标是 URL。
     */
    private SandboxOutcome validateSandbox(ToolInvocation invocation) {
        if (sandboxValidator == null) {
            return SandboxOutcome.pass();
        }
        String target = invocation.displayTarget();
        if (target == null || target.isBlank()) {
            return SandboxOutcome.pass();
        }

        SandboxValidator.ValidationResult result = switch (invocation.risk()) {
            case WRITE -> sandboxValidator.validateFilePath(
                    resolve(target), SandboxValidator.FileOperation.WRITE);
            case READ_ONLY -> sandboxValidator.validateFilePath(
                    resolve(target), SandboxValidator.FileOperation.READ);
            case EXECUTE -> sandboxValidator.validateShellCommand(target);
            case NETWORK -> sandboxValidator.validateNetworkAccess(target);
            case EXTERNAL -> null;
        };

        if (result == null) {
            return SandboxOutcome.pass();
        }
        if (!result.isAllowed() && !result.isRequiresApproval()) {
            return SandboxOutcome.denied(result.getReason());
        }
        if (result.isRequiresApproval()) {
            return SandboxOutcome.needsApproval(result.getReason());
        }
        return SandboxOutcome.pass();
    }

    /**
     * 把权限目标展开成多种等价写法，让 {@code WriteFile(src/**)} 这类
     * 相对路径规则既能匹配模型给出的相对路径，也能匹配绝对路径。
     * <p>
     * 仅对文件类风险做路径展开：命令、URL 等目标做路径解析会产生
     * 无意义的派生串，反而可能误命中路径规则。
     */
    private Set<String> expandTargets(ToolInvocation invocation) {
        Set<String> targets = new LinkedHashSet<>(invocation.rawTargets());
        if (workDir == null || !isPathLike(invocation.risk())) {
            return targets;
        }

        for (String raw : invocation.rawTargets()) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                Path absolute = resolve(raw);
                targets.add(absolute.toString());
                if (absolute.startsWith(workDir)) {
                    targets.add(workDir.relativize(absolute).toString());
                }
            } catch (Exception e) {
                log.trace("Skip path expansion for target {}: {}", raw, e.getMessage());
            }
        }
        return targets;
    }

    private static boolean isPathLike(ToolRisk risk) {
        return risk == ToolRisk.WRITE || risk == ToolRisk.READ_ONLY;
    }

    private Path resolve(String target) {
        Path path = Path.of(target);
        if (path.isAbsolute() || workDir == null) {
            return path.normalize();
        }
        return workDir.resolve(path).normalize();
    }

    public PermissionMode getMode() {
        return policy.getMode();
    }

    /**
     * 沙箱校验的三态结果
     */
    private record SandboxOutcome(boolean denied, boolean requiresApproval, String reason) {

        static SandboxOutcome pass() {
            return new SandboxOutcome(false, false, null);
        }

        static SandboxOutcome denied(String reason) {
            return new SandboxOutcome(true, false, reason);
        }

        static SandboxOutcome needsApproval(String reason) {
            return new SandboxOutcome(false, true, reason);
        }
    }
}

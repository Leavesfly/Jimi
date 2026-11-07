package io.leavesfly.jimi.core.permission;

import io.leavesfly.jimi.config.info.PermissionConfig;
import io.leavesfly.jimi.config.info.SandboxConfig;
import io.leavesfly.jimi.core.approval.Approval;
import io.leavesfly.jimi.core.approval.ApprovalRequest;
import io.leavesfly.jimi.core.approval.ApprovalResponse;
import io.leavesfly.jimi.core.sandbox.SandboxValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限闸门单元测试
 * <p>
 * 重点覆盖三件容易静默失效的事：
 * - 高风险工具（MetaTool / MCP）必须走审批，不能因为没在工具里写审批就放行
 * - 沙箱要求审批时不得被 allow 规则绕过
 * - 相对路径规则要能匹配模型给出的绝对路径
 */
class PermissionGateTest {

    @TempDir
    Path workDir;

    private Approval approval;

    @BeforeEach
    void setUp() {
        approval = new Approval(false);
    }

    private PermissionGate gate(PermissionConfig config, SandboxConfig sandboxConfig) {
        PermissionPolicy policy = PermissionPolicy.from(config, false);
        SandboxValidator validator = sandboxConfig != null
                ? new SandboxValidator(sandboxConfig, workDir)
                : null;
        return new PermissionGate(policy, approval, validator, workDir);
    }

    /**
     * 自动应答审批请求，返回被捕获的请求以便断言展示内容
     */
    private AtomicReference<ApprovalRequest> autoRespond(ApprovalResponse response) {
        AtomicReference<ApprovalRequest> captured = new AtomicReference<>();
        approval.asFlux().subscribe(request -> {
            captured.set(request);
            request.resolve(response);
        });
        return captured;
    }

    @Test
    @DisplayName("只读工具直接放行，不发起审批")
    void readOnlyToolIsAllowedWithoutApproval() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        ToolInvocation invocation = new ToolInvocation(
                "Glob", ToolRisk.READ_ONLY, List.of("**/*.java"), null);

        PermissionOutcome outcome = gate.check(invocation, "call-1").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
    }

    @Test
    @DisplayName("MetaTool 这类 EXECUTE 工具必须经过审批")
    void executeToolRequiresApproval() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        ToolInvocation invocation = new ToolInvocation(
                "MetaTool", ToolRisk.EXECUTE, List.of("Runtime.getRuntime()"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-2").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertNotNull(captured.get(), "EXECUTE 风险的工具必须发起审批请求");
        // 审批粒度按工具名，避免"批准一次编辑"顺带放开所有编辑类工具
        assertEquals("MetaTool", captured.get().getAction());
    }

    @Test
    @DisplayName("MCP 工具默认按外部调用处理，需要审批")
    void mcpToolRequiresApprovalByDefault() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        ToolInvocation invocation = new ToolInvocation(
                "mcp__db__query", ToolRisk.EXTERNAL, List.of(), null);
        PermissionOutcome outcome = gate.check(invocation, "call-3").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertNotNull(captured.get());
    }

    @Test
    @DisplayName("用户拒绝时返回 REJECTED_BY_USER")
    void userRejectionIsDistinguishable() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        autoRespond(ApprovalResponse.REJECT);

        ToolInvocation invocation = new ToolInvocation(
                "BashTool", ToolRisk.EXECUTE, List.of("rm x"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-4").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertEquals(PermissionOutcome.Kind.REJECTED_BY_USER, outcome.kind());
    }

    @Test
    @DisplayName("deny 规则直接拒绝，不发起审批")
    void deniedToolIsRefusedWithoutAsking() {
        PermissionConfig config = PermissionConfig.builder()
                .deny(List.of("BashTool(rm -rf /:*)"))
                .build();
        PermissionGate gate = gate(config, null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        ToolInvocation invocation = new ToolInvocation(
                "BashTool", ToolRisk.EXECUTE, List.of("rm -rf /"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-5").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertEquals(PermissionOutcome.Kind.DENIED_BY_POLICY, outcome.kind());
        assertEquals(null, captured.get(), "被 deny 的调用不应该去打扰用户");
    }

    @Test
    @DisplayName("allow 规则中的相对路径能匹配模型给出的绝对路径")
    void relativeRuleMatchesAbsoluteTarget() {
        PermissionConfig config = PermissionConfig.builder()
                .allow(List.of("WriteFile(sub/**)"))
                .build();
        PermissionGate gate = gate(config, null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        String absolute = workDir.resolve("sub/A.java").toString();
        ToolInvocation invocation = new ToolInvocation(
                "WriteFile", ToolRisk.WRITE, List.of(absolute), null);
        PermissionOutcome outcome = gate.check(invocation, "call-6").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertEquals(null, captured.get(), "命中 allow 规则不应再发起审批");
    }

    @Test
    @DisplayName("沙箱判定为越界拒绝时，闸门直接拒绝")
    void sandboxDenialIsRespected() {
        SandboxConfig sandboxConfig = new SandboxConfig();
        sandboxConfig.setEnabled(true);
        sandboxConfig.getShell().setAllowDangerousCommands(false);
        sandboxConfig.getShell().setDangerousPatterns(List.of("rm -rf"));

        PermissionGate gate = gate(new PermissionConfig(), sandboxConfig);

        ToolInvocation invocation = new ToolInvocation(
                "BashTool", ToolRisk.EXECUTE, List.of("rm -rf /tmp/x"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-7").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertEquals(PermissionOutcome.Kind.DENIED_BY_POLICY, outcome.kind());
        assertTrue(outcome.reason().contains("SANDBOXING"));
    }

    @Test
    @DisplayName("沙箱要求审批时不能被 allow 规则绕过")
    void sandboxApprovalCannotBeBypassedByAllowRule() {
        SandboxConfig sandboxConfig = new SandboxConfig();
        sandboxConfig.setEnabled(true);
        sandboxConfig.getFilesystem().setAllowWriteOutsideWorkspace(false);

        PermissionConfig config = PermissionConfig.builder()
                .allow(List.of("WriteFile"))
                .build();
        PermissionGate gate = gate(config, sandboxConfig);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        // 工作区之外的绝对路径：沙箱判定为"越界但可授权"
        ToolInvocation invocation = new ToolInvocation(
                "WriteFile", ToolRisk.WRITE, List.of("/tmp/outside-workspace.txt"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-8").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertNotNull(captured.get(), "沙箱要求审批时必须升级为 ASK，不能被 allow 规则吞掉");
        assertTrue(captured.get().getDescription().contains("沙箱"));
    }

    @Test
    @DisplayName("变更预览会随审批请求一起送到 UI")
    void previewIsCarriedToApprovalRequest() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        ToolInvocation invocation = new ToolInvocation(
                "WriteFile", ToolRisk.WRITE, List.of("a.txt"), () -> "@@ -1 +1 @@\n-old\n+new");
        gate.check(invocation, "call-9").block(Duration.ofSeconds(2));

        assertNotNull(captured.get());
        assertTrue(captured.get().getPreview().contains("+new"));
    }

    @Test
    @DisplayName("预览计算抛异常不影响审批本身")
    void previewFailureDoesNotBreakApproval() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        ToolInvocation invocation = new ToolInvocation(
                "WriteFile", ToolRisk.WRITE, List.of("a.txt"),
                () -> {
                    throw new IllegalStateException("preview boom");
                });
        PermissionOutcome outcome = gate.check(invocation, "call-10").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertNotNull(captured.get());
    }

    @Test
    @DisplayName("需要审批但没有审批通道时必须拒绝，而不是默认放行")
    void missingApprovalChannelDenies() {
        PermissionPolicy policy = PermissionPolicy.from(new PermissionConfig(), false);
        PermissionGate gate = new PermissionGate(policy, null, null, workDir);

        ToolInvocation invocation = new ToolInvocation(
                "BashTool", ToolRisk.EXECUTE, List.of("ls"), null);
        PermissionOutcome outcome = gate.check(invocation, "call-11").block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertEquals(PermissionOutcome.Kind.DENIED_BY_POLICY, outcome.kind());
    }

    @Test
    @DisplayName("参数解析失败的调用按需审批处理，不静默放行")
    void unknownInvocationRequiresApproval() {
        PermissionGate gate = gate(new PermissionConfig(), null);
        AtomicReference<ApprovalRequest> captured = autoRespond(ApprovalResponse.APPROVE);

        PermissionOutcome outcome = gate.check(ToolInvocation.unknown("MysteryTool"), "call-12")
                .block(Duration.ofSeconds(2));

        assertNotNull(outcome);
        assertTrue(outcome.isAllowed());
        assertNotNull(captured.get(), "看不懂的调用必须问一句，而不是默认放行");
    }
}

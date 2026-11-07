package io.leavesfly.jimi.core.permission;

import io.leavesfly.jimi.config.info.PermissionConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限规则与策略单元测试
 * <p>
 * 这里守护的是安全语义，破坏了不会抛异常、只会静默放行或静默拦截，
 * 因此每条优先级规则都必须有对应用例。
 */
class PermissionPolicyTest {

    // ==================== 规则解析与匹配 ====================

    @Test
    @DisplayName("不带限定符的规则匹配该工具的任意调用")
    void ruleWithoutSpecifierMatchesAnyInvocation() {
        PermissionRule rule = PermissionRule.parse("BashTool");

        assertTrue(rule.matches("BashTool", Set.of("git status")));
        assertTrue(rule.matches("BashTool", Set.of()));
        assertFalse(rule.matches("WriteFile", Set.of("a.txt")));
    }

    @Test
    @DisplayName("冒号星号后缀表示命令前缀匹配")
    void colonStarSuffixMatchesCommandPrefix() {
        PermissionRule rule = PermissionRule.parse("BashTool(mvn test:*)");

        assertTrue(rule.matches("BashTool", Set.of("mvn test")));
        assertTrue(rule.matches("BashTool", Set.of("mvn test -Dtest=Foo")));
        assertFalse(rule.matches("BashTool", Set.of("mvn deploy")));
    }

    @Test
    @DisplayName("无通配符的限定符要求整串精确相等")
    void plainSpecifierRequiresExactMatch() {
        PermissionRule rule = PermissionRule.parse("BashTool(git status)");

        assertTrue(rule.matches("BashTool", Set.of("git status")));
        assertFalse(rule.matches("BashTool", Set.of("git status --short")));
    }

    @Test
    @DisplayName("路径 glob 规则可匹配相对路径目标")
    void pathGlobMatchesRelativeTarget() {
        PermissionRule rule = PermissionRule.parse("WriteFile(src/**)");

        assertTrue(rule.matches("WriteFile", Set.of("src/main/java/A.java")));
        assertFalse(rule.matches("WriteFile", Set.of("docs/a.md")));
    }

    @Test
    @DisplayName("以斜杠结尾的限定符按目录前缀匹配")
    void trailingSlashMatchesDirectoryPrefix() {
        PermissionRule rule = PermissionRule.parse("WriteFile(target/)");

        assertTrue(rule.matches("WriteFile", Set.of("target/classes/A.class")));
        assertFalse(rule.matches("WriteFile", Set.of("src/A.java")));
    }

    @Test
    @DisplayName("带限定符的规则在无法提取目标时不得命中")
    void ruleWithSpecifierDoesNotMatchWhenTargetMissing() {
        PermissionRule rule = PermissionRule.parse("WriteFile(docs/**)");

        // 提取不到目标时若判定命中，窄规则会退化成放行整个工具
        assertFalse(rule.matches("WriteFile", Set.of()));
    }

    @Test
    @DisplayName("星号工具名匹配所有工具")
    void wildcardToolNameMatchesEverything() {
        PermissionRule rule = PermissionRule.parse("*");

        assertTrue(rule.matches("BashTool", Set.of("ls")));
        assertTrue(rule.matches("AnyFutureTool", Set.of()));
    }

    @Test
    @DisplayName("非法规则解析为 null 而不是抛异常")
    void malformedRuleParsesToNull() {
        assertNull(PermissionRule.parse("BashTool(unclosed"));
        assertNull(PermissionRule.parse("(noToolName)"));
        assertNull(PermissionRule.parse("  "));
        assertNull(PermissionRule.parse(null));
    }

    // ==================== 策略优先级 ====================

    @Test
    @DisplayName("只读工具默认放行")
    void readOnlyToolIsAllowedByDefault() {
        PermissionPolicy policy = PermissionPolicy.from(new PermissionConfig(), false);

        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("Glob", Set.of(), ToolRisk.READ_ONLY).decision());
    }

    @Test
    @DisplayName("有副作用的工具默认需要审批")
    void mutatingToolAsksByDefault() {
        PermissionPolicy policy = PermissionPolicy.from(new PermissionConfig(), false);

        assertEquals(PermissionDecision.ASK,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
        assertEquals(PermissionDecision.ASK,
                policy.evaluate("MetaTool", Set.of("code"), ToolRisk.EXECUTE).decision());
        assertEquals(PermissionDecision.ASK,
                policy.evaluate("some-mcp-tool", Set.of(), ToolRisk.EXTERNAL).decision());
    }

    @Test
    @DisplayName("deny 优先于 allow")
    void denyBeatsAllow() {
        PermissionConfig config = PermissionConfig.builder()
                .allow(List.of("BashTool"))
                .deny(List.of("BashTool(rm:*)"))
                .build();
        PermissionPolicy policy = PermissionPolicy.from(config, false);

        assertEquals(PermissionDecision.DENY,
                policy.evaluate("BashTool", Set.of("rm -rf build"), ToolRisk.EXECUTE).decision());
        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
    }

    @Test
    @DisplayName("deny 规则连 bypassPermissions 模式也无法越过")
    void denyIsHardFloorEvenInBypassMode() {
        PermissionConfig config = PermissionConfig.builder()
                .mode("bypassPermissions")
                .deny(List.of("ReadFile(**/.ssh/id_*)"))
                .build();
        PermissionPolicy policy = PermissionPolicy.from(config, false);

        assertEquals(PermissionDecision.DENY,
                policy.evaluate("ReadFile", Set.of("/home/u/.ssh/id_rsa"), ToolRisk.READ_ONLY).decision());
        // 未被 deny 命中的调用照常放行
        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
    }

    @Test
    @DisplayName("YOLO 开关等价于 bypassPermissions 模式")
    void yoloMapsToBypassMode() {
        PermissionPolicy policy = PermissionPolicy.from(new PermissionConfig(), true);

        assertEquals(PermissionMode.BYPASS_PERMISSIONS, policy.getMode());
        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
    }

    @Test
    @DisplayName("plan 模式拒绝一切有副作用的调用，只读仍可用")
    void planModeDeniesMutatingTools() {
        PermissionConfig config = PermissionConfig.builder().mode("plan").build();
        PermissionPolicy policy = PermissionPolicy.from(config, false);

        assertEquals(PermissionDecision.DENY,
                policy.evaluate("WriteFile", Set.of("a.txt"), ToolRisk.WRITE).decision());
        assertEquals(PermissionDecision.DENY,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("ReadFile", Set.of("a.txt"), ToolRisk.READ_ONLY).decision());
    }

    @Test
    @DisplayName("acceptEdits 模式只自动放行文件编辑，不放行命令执行")
    void acceptEditsOnlyAllowsFileEdits() {
        PermissionConfig config = PermissionConfig.builder().mode("acceptEdits").build();
        PermissionPolicy policy = PermissionPolicy.from(config, false);

        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("WriteFile", Set.of("a.txt"), ToolRisk.WRITE).decision());
        assertEquals(PermissionDecision.ASK,
                policy.evaluate("BashTool", Set.of("ls"), ToolRisk.EXECUTE).decision());
        assertEquals(PermissionDecision.ASK,
                policy.evaluate("FetchURL", Set.of("http://x"), ToolRisk.NETWORK).decision());
    }

    @Test
    @DisplayName("ask 规则可收紧默认放行的只读工具")
    void askRuleTightensReadOnlyTool() {
        PermissionConfig config = PermissionConfig.builder()
                .ask(List.of("ReadFile(**/.env)"))
                .build();
        PermissionPolicy policy = PermissionPolicy.from(config, false);

        assertEquals(PermissionDecision.ASK,
                policy.evaluate("ReadFile", Set.of("app/.env"), ToolRisk.READ_ONLY).decision());
        assertEquals(PermissionDecision.ALLOW,
                policy.evaluate("ReadFile", Set.of("app/A.java"), ToolRisk.READ_ONLY).decision());
    }

    @Test
    @DisplayName("默认 deny 列表拦截私钥与云凭据读取")
    void defaultDenyListBlocksCredentialReads() {
        PermissionPolicy policy = PermissionPolicy.from(new PermissionConfig(), false);

        assertEquals(PermissionDecision.DENY,
                policy.evaluate("ReadFile", Set.of("/home/u/.ssh/id_ed25519"), ToolRisk.READ_ONLY).decision());
        assertEquals(PermissionDecision.DENY,
                policy.evaluate("ReadFile", Set.of("/home/u/.aws/credentials"), ToolRisk.READ_ONLY).decision());
    }

    @Test
    @DisplayName("未识别的模式名回退到 default 而不是抛异常")
    void unknownModeFallsBackToDefault() {
        assertEquals(PermissionMode.DEFAULT, PermissionMode.from("no-such-mode"));
        assertEquals(PermissionMode.DEFAULT, PermissionMode.from(null));
        // kebab-case 与 camelCase 都要能识别
        assertEquals(PermissionMode.ACCEPT_EDITS, PermissionMode.from("accept-edits"));
        assertEquals(PermissionMode.ACCEPT_EDITS, PermissionMode.from("acceptEdits"));
    }
}

package io.leavesfly.jimi.config.info;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具权限配置
 * <p>
 * 规则语法与优先级对齐 Claude Code：
 * <pre>
 * permission:
 *   mode: default            # default | acceptEdits | bypassPermissions | plan
 *   deny:                    # 硬拒绝，优先级最高，任何模式都不可越过
 *     - "ReadFile(**&#47;.ssh/id_*)"
 *   allow:                   # 免审批放行
 *     - "BashTool(mvn test:*)"
 *     - "BashTool(git status)"
 *   ask:                     # 强制审批（用于收紧默认放行的只读工具）
 *     - "FetchURL"
 * </pre>
 * 优先级：deny &gt; 模式硬约束 &gt; allow &gt; ask &gt; 按工具风险等级兜底。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PermissionConfig {

    /**
     * 权限模式，取值见 {@link io.leavesfly.jimi.core.permission.PermissionMode}
     */
    @JsonProperty("mode")
    @Builder.Default
    private String mode = "default";

    /**
     * 免审批放行规则
     */
    @JsonProperty("allow")
    @Builder.Default
    private List<String> allow = new ArrayList<>();

    /**
     * 硬拒绝规则
     * <p>
     * 默认只收敛最容易造成凭据外泄的读取路径：这类文件几乎不会是编码任务的
     * 合法目标，而一旦被读进上下文就等同于泄露。其余边界交给 allow/ask 与
     * 工具风险等级，避免默认配置干扰正常开发流程。
     */
    @JsonProperty("deny")
    @Builder.Default
    private List<String> deny = new ArrayList<>(List.of(
            "ReadFile(**/.ssh/id_*)",
            "ReadFile(**/.aws/credentials)",
            "ReadFile(**/.gnupg/**)"
    ));

    /**
     * 强制审批规则
     */
    @JsonProperty("ask")
    @Builder.Default
    private List<String> ask = new ArrayList<>();
}

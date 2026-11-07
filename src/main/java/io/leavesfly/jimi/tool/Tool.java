package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.leavesfly.jimi.core.permission.ToolRisk;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 工具接口
 * 所有工具必须实现此接口
 *
 * @param <P> 参数类型
 */
public interface Tool<P> {

    /**
     * 获取工具名称
     */
    String getName();

    /**
     * 获取工具描述
     */
    String getDescription();

    /**
     * 获取参数类型
     */
    Class<P> getParamsType();

    /**
     * 执行工具调用
     *
     * @param params 工具参数
     * @return 工具执行结果的Mono
     */
    Mono<ToolResult> execute(P params);

    /**
     * 验证参数（可选，默认不验证）
     *
     * @param params 工具参数
     * @return 验证是否通过
     */
    default boolean validateParams(P params) {
        return true;
    }

    /**
     * 是否支持并发执行
     * <p>
     * 当 LLM 返回多个工具调用时，标记为并发安全的工具可以并行执行，
     * 从而大幅提升 IO 密集型操作（如文件读取、搜索）的效率。
     * <p>
     * 默认为 true（大多数只读工具是并发安全的）。
     * 文件写入类工具应覆盖此方法返回 false。
     *
     * @return true 表示可以与其他工具并发执行
     */
    default boolean isConcurrentSafe() {
        return true;
    }

    /**
     * 获取自定义的参数 JSON Schema
     * <p>
     * 当工具的参数不能通过反射 paramsType 自动生成 schema 时（如 MCP 工具使用 Map 作为参数类型），
     * 可以覆写此方法直接提供参数的 JSON Schema。
     * <p>
     * ToolRegistry 在生成工具 schema 时会优先使用此方法返回的值，
     * 如果返回 null 则回退到基于反射的自动生成。
     *
     * @return 参数的 JSON Schema 节点，返回 null 表示使用默认的反射生成
     */
    default JsonNode getCustomParametersSchema() {
        return null;
    }

    /**
     * 声明本工具的风险等级
     * <p>
     * 由 {@link io.leavesfly.jimi.core.permission.PermissionGate} 用于决定默认是否
     * 需要审批、以及要跑哪一类沙箱校验。有副作用的工具<b>必须</b>覆写此方法：
     * 默认值是最保守可用的 {@link ToolRisk#READ_ONLY}，忘记覆写只会让工具被当作
     * 只读处理，而不会让它悄悄拿到写入或执行权限。
     *
     * @return 风险等级，默认只读
     */
    default ToolRisk getRisk() {
        return ToolRisk.READ_ONLY;
    }

    /**
     * 声明参数中承载「权限目标」的字段名
     * <p>
     * 权限闸门用这些字段从原始 JSON 参数里取出目标（文件路径、shell 命令、URL），
     * 用于匹配 {@code WriteFile(src/**)}、{@code BashTool(mvn test:*)} 这类规则，
     * 并展示在审批提示里。返回空列表表示本工具没有可供规则匹配的目标，
     * 此时只有不带限定符的规则（如 {@code SkillsTool}）能命中它。
     *
     * @return 字段名列表，按优先级排列（第一个用于审批展示）
     */
    default List<String> getPermissionTargetFields() {
        return List.of();
    }

    /**
     * 生成本次调用的变更预览，供审批前展示
     * <p>
     * 仅在确实需要用户审批时才会被调用，因此可以做读文件、算 diff 这类稍重的工作。
     * 实现必须是<b>只读</b>的：这一步发生在用户批准之前，任何落盘副作用都会变成
     * 「还没批准就已经改了」。
     *
     * @param params 已反序列化的调用参数
     * @return 预览文本（如 unified diff），无预览时返回 null
     */
    default String previewChange(P params) {
        return null;
    }
}

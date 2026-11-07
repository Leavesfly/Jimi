package io.leavesfly.jimi.core.permission;

import lombok.extern.slf4j.Slf4j;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.Collection;
import java.util.regex.Pattern;

/**
 * 单条权限规则
 * <p>
 * 语法对齐 Claude Code 的 {@code Tool(specifier)}：
 * <ul>
 *   <li>{@code BashTool} —— 匹配该工具的任意调用</li>
 *   <li>{@code BashTool(mvn test:*)} —— 前缀匹配，命令以 {@code mvn test} 开头即命中</li>
 *   <li>{@code BashTool(git status)} —— 精确匹配整条命令</li>
 *   <li>{@code WriteFile(src/**)} —— glob 匹配文件路径</li>
 *   <li>{@code WriteFile(target/)} —— 目录前缀匹配</li>
 *   <li>{@code *} —— 匹配所有工具</li>
 * </ul>
 * 规则不区分 allow / deny，归属由所在的列表决定。
 */
@Slf4j
public final class PermissionRule {

    /**
     * 前缀匹配后缀标记：{@code mvn test:*} 表示"以 mvn test 开头"
     */
    private static final String PREFIX_SUFFIX = ":*";

    private static final String WILDCARD_TOOL = "*";

    private final String toolPattern;

    /**
     * 目标限定符；null 表示不限定目标，命中工具名即命中规则
     */
    private final String specifier;

    private final String raw;

    private PermissionRule(String toolPattern, String specifier, String raw) {
        this.toolPattern = toolPattern;
        this.specifier = specifier;
        this.raw = raw;
    }

    /**
     * 解析规则字符串，非法输入返回 null（调用方负责记录并忽略）
     */
    public static PermissionRule parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();

        int open = trimmed.indexOf('(');
        if (open < 0) {
            return new PermissionRule(trimmed, null, trimmed);
        }
        if (!trimmed.endsWith(")")) {
            log.warn("Ignoring malformed permission rule (missing closing paren): {}", raw);
            return null;
        }

        String toolPattern = trimmed.substring(0, open).trim();
        String specifier = trimmed.substring(open + 1, trimmed.length() - 1).trim();
        if (toolPattern.isEmpty()) {
            log.warn("Ignoring malformed permission rule (empty tool name): {}", raw);
            return null;
        }
        // Tool() 等价于不限定目标
        return new PermissionRule(toolPattern, specifier.isEmpty() ? null : specifier, trimmed);
    }

    /**
     * 判断规则是否命中本次调用
     *
     * @param toolName 工具名
     * @param targets  权限目标的多种等价写法（如绝对路径与工作区相对路径），可为空
     */
    public boolean matches(String toolName, Collection<String> targets) {
        if (!matchesToolName(toolName)) {
            return false;
        }
        // 不限定目标的规则：命中工具名即生效
        if (specifier == null) {
            return true;
        }
        if (targets == null || targets.isEmpty()) {
            // 规则要求限定目标，但本次调用无法提取目标 —— 不能假定命中，
            // 否则 WriteFile(docs/**) 这类窄规则会退化成放行整个工具
            return false;
        }
        return targets.stream().anyMatch(this::matchesTarget);
    }

    private boolean matchesToolName(String toolName) {
        if (WILDCARD_TOOL.equals(toolPattern)) {
            return true;
        }
        return toolPattern.equalsIgnoreCase(toolName);
    }

    private boolean matchesTarget(String target) {
        if (target == null || target.isEmpty()) {
            return false;
        }

        // 1. 前缀语义：mvn test:*
        if (specifier.endsWith(PREFIX_SUFFIX)) {
            String prefix = specifier.substring(0, specifier.length() - PREFIX_SUFFIX.length());
            return target.startsWith(prefix);
        }

        // 2. 目录前缀语义：target/
        if (specifier.endsWith("/")) {
            return target.startsWith(specifier);
        }

        // 3. 精确相等
        if (specifier.equals(target)) {
            return true;
        }

        // 4. glob 语义
        if (isGlob(specifier)) {
            return matchesAsPathGlob(target) || matchesAsStringGlob(target);
        }

        return false;
    }

    private static boolean isGlob(String value) {
        return value.indexOf('*') >= 0 || value.indexOf('?') >= 0 || value.indexOf('[') >= 0;
    }

    /**
     * 按文件路径 glob 匹配（{@code src/**} 这类规则走这里）
     */
    private boolean matchesAsPathGlob(String target) {
        try {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + specifier);
            return matcher.matches(Path.of(target));
        } catch (Exception e) {
            // 目标不是合法路径，或 glob 语法不被 PathMatcher 接受，交给字符串 glob 兜底
            log.trace("Path glob match skipped for rule {} on target {}: {}", raw, target, e.getMessage());
            return false;
        }
    }

    /**
     * 按普通字符串 glob 匹配（命令、URL 等非路径目标走这里）
     */
    private boolean matchesAsStringGlob(String target) {
        StringBuilder regex = new StringBuilder();
        for (char c : specifier.toCharArray()) {
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                default -> regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        try {
            return Pattern.compile(regex.toString(), Pattern.DOTALL).matcher(target).matches();
        } catch (Exception e) {
            log.debug("Invalid permission rule pattern: {}", raw, e);
            return false;
        }
    }

    public String getRaw() {
        return raw;
    }

    @Override
    public String toString() {
        return raw;
    }
}

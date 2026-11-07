package io.leavesfly.jimi.loop;

import io.leavesfly.jimi.config.info.LoopEngineeringConfig;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Git Worktree 生命周期管理器
 * <p>
 * 为多 Agent 并行执行提供文件系统级别的隔离。
 * 每个 Agent 在独立的 git worktree 中工作，避免文件冲突。
 */
@Slf4j
@Service
public class WorktreeManager {

    @Autowired
    private LoopEngineeringConfig config;

    /**
     * 为指定 Agent 创建隔离的 worktree
     *
     * @param agentName Agent 名称（用于分支命名）
     * @param baseDir   主仓库目录
     * @return worktree 的工作目录路径
     * @throws IOException 创建失败时抛出
     */
    public Path createWorktree(String agentName, Path baseDir) throws IOException {
        if (agentName == null || !agentName.matches("[a-zA-Z0-9_-]{1,100}")) {
            throw new IOException("非法工作树标识");
        }
        if (!isGitRepo(baseDir)) {
            throw new IOException("Not a git repository: " + baseDir);
        }

        String branchSuffix = UUID.randomUUID().toString().substring(0, 8);
        String branchName = config.getWorktreeBranchPrefix() + agentName + "-" + branchSuffix;
        Path worktreeDir = baseDir.resolve(config.getWorktreeBaseDir()).resolve(agentName);

        // 确保目录不存在
        if (Files.exists(worktreeDir)) {
            throw new IOException("工作树目录已存在，保留原目录: " + worktreeDir);
        }

        String baseCommit = getHeadCommit(baseDir);
        // 创建 worktree
        int exitCode = executeGitCommand(baseDir,
                "git", "worktree", "add", "-b", branchName,
                worktreeDir.toAbsolutePath().toString(), baseCommit);

        if (exitCode != 0) {
            throw new IOException("Failed to create worktree, exit code: " + exitCode);
        }

        log.info("Created worktree for agent '{}' at: {} (branch: {})", agentName, worktreeDir, branchName);
        return worktreeDir;
    }

    /**
     * 清理 worktree 并删除临时分支
     *
     * @param worktreeDir worktree 工作目录
     * @param baseDir     主仓库目录
     */
    public void cleanupWorktree(Path worktreeDir, Path baseDir) {
        try {
            // 获取分支名（在删除 worktree 之前）
            String branch = getBranchName(worktreeDir);

            String status = readGitOutput(worktreeDir, "无法检查工作树状态", "git", "status", "--porcelain");
            if (status == null || !status.isBlank()) {
                log.warn("工作树包含未提交改动或状态未知，保留: {}", worktreeDir);
                return;
            }
            // 不使用 force，不删除分支，未合并提交仍可从分支找回。
            int result = executeGitCommand(baseDir, "git", "worktree", "remove", worktreeDir.toAbsolutePath().toString());
            if (result != 0) throw new IOException("工作树移除失败，已保留: " + worktreeDir);
            log.info("Cleaned up worktree: {} (branch retained: {})", worktreeDir, branch);
        } catch (Exception e) {
            log.error("Failed to cleanup worktree: {}", worktreeDir, e);
        }
    }

    /**
     * 合并 worktree 的变更到目标分支
     *
     * @param worktreeDir  worktree 工作目录
     * @param baseDir      主仓库目录
     * @param targetBranch 目标分支
     * @return 合并结果
     */
    public MergeResult mergeWorktree(Path worktreeDir, Path baseDir, String targetBranch) {
        try {
            String branch = getBranchName(worktreeDir);
            if (branch == null) {
                return MergeResult.failure("Cannot determine worktree branch");
            }

            // 切换到目标分支
            int checkoutExit = executeGitCommand(baseDir, "git", "checkout", targetBranch);
            if (checkoutExit != 0) {
                return MergeResult.failure("Failed to checkout target branch: " + targetBranch);
            }

            // 合并
            ProcessBuilder pb = new ProcessBuilder(
                    "git", "merge", "--no-ff", branch, "-m",
                    "Merge agent work from " + branch);
            pb.directory(baseDir.toFile());
            pb.redirectErrorStream(true);
            Process process = pb.start();

            // 异步读取输出，避免同步读取阻塞导致超时检查失效（参照 HookExecutor）
            CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());
            boolean completed = process.waitFor(30, TimeUnit.SECONDS);

            if (!completed) {
                process.destroyForcibly();
                return MergeResult.failure("Merge timed out");
            }

            if (process.exitValue() != 0) {
                return MergeResult.failure("Merge conflict: " + outputFuture.get(5, TimeUnit.SECONDS));
            }

            return MergeResult.success("Merged " + branch + " into " + targetBranch);

        } catch (Exception e) {
            return MergeResult.failure("Merge error: " + e.getMessage());
        }
    }

    /**
     * 提交 worktree 中的所有变更（git add -A + commit）
     * <p>
     * Agent 在 worktree 中的修改未必已提交，合并或清理前必须先提交，
     * 否则未提交的变更会随 worktree 删除而丢失。
     *
     * @param worktreeDir worktree 工作目录
     * @param message     提交信息
     * @return 是否有变更被提交（无变更时返回 false，不视为错误）
     */
    public boolean commitAll(Path worktreeDir, String message) {
        int addExit = executeGitCommand(worktreeDir, "git", "add", "-A");
        if (addExit != 0) {
            log.warn("git add -A failed in worktree: {}", worktreeDir);
            return false;
        }

        // 检查是否有暂存的变更
        int diffExit = executeGitCommand(worktreeDir, "git", "diff", "--cached", "--quiet");
        if (diffExit == 0) {
            log.info("No changes to commit in worktree: {}", worktreeDir);
            return false;
        }

        int commitExit = executeGitCommand(worktreeDir, "git", "commit", "-m", message);
        if (commitExit != 0) {
            log.warn("git commit failed in worktree: {}", worktreeDir);
            return false;
        }
        log.info("Committed all changes in worktree: {}", worktreeDir);
        return true;
    }

    /**
     * 获取主仓库当前分支名（作为 worktree 合并的目标分支）
     *
     * @param baseDir 主仓库目录
     * @return 当前分支名，失败时返回 null
     */
    public String getCurrentBranch(Path baseDir) {
        return readGitOutput(baseDir, "Failed to get current branch",
                "git", "rev-parse", "--abbrev-ref", "HEAD");
    }

    /**
     * 列出当前活跃的 worktrees
     *
     * @param baseDir 主仓库目录
     * @return worktree 信息列表
     */
    public List<WorktreeInfo> listWorktrees(Path baseDir) {
        List<WorktreeInfo> result = new ArrayList<>();
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "worktree", "list", "--porcelain");
            pb.directory(baseDir.toFile());
            Process process = pb.start();

            CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());
            boolean completed = process.waitFor(10, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                log.warn("git worktree list timed out in: {}", baseDir);
                return result;
            }
            String output = outputFuture.get(5, TimeUnit.SECONDS);

            // 解析 porcelain 输出
            String currentDir = null;
            String currentBranch = null;
            for (String line : output.split("\n")) {
                if (line.startsWith("worktree ")) {
                    currentDir = line.substring("worktree ".length());
                } else if (line.startsWith("branch refs/heads/")) {
                    currentBranch = line.substring("branch refs/heads/".length());
                } else if (line.isEmpty() && currentDir != null) {
                    result.add(new WorktreeInfo(currentBranch, Path.of(currentDir)));
                    currentDir = null;
                    currentBranch = null;
                }
            }
            // 处理最后一个条目
            if (currentDir != null) {
                result.add(new WorktreeInfo(currentBranch, Path.of(currentDir)));
            }

        } catch (Exception e) {
            log.error("Failed to list worktrees: {}", e.getMessage());
        }
        return result;
    }

    /**
     * 检查指定目录是否为 git 仓库
     *
     * @param dir 目录路径
     * @return 是否为 git 仓库
     */
    public boolean isGitRepo(Path dir) {
        return Files.exists(dir.resolve(".git")) || Files.exists(dir.resolve(".git/HEAD"));
    }

    public String getHeadCommit(Path directory) throws IOException {
        String commit = readGitOutput(directory, "无法解析工作树基线", "git", "rev-parse", "--verify", "HEAD^{commit}");
        if (commit == null || !commit.matches("[a-fA-F0-9]{40,64}")) throw new IOException("项目尚无可用的 Git commit");
        return commit;
    }

    // ==================== 内部方法 ====================

    /**
     * 获取 worktree 当前所在分支名
     *
     * @param worktreeDir worktree 工作目录
     * @return 分支名，失败时返回 null
     */
    public String getBranchName(Path worktreeDir) {
        return readGitOutput(worktreeDir, "Failed to get worktree branch",
                "git", "rev-parse", "--abbrev-ref", "HEAD");
    }

    /**
     * 执行只读 git 命令并限时读取输出，超时或失败时返回 null
     */
    private String readGitOutput(Path workDir, String errorDesc, String... command) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workDir.toFile());
            Process process = pb.start();
            CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());
            boolean completed = process.waitFor(5, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                log.debug("{}: command timed out", errorDesc);
                return null;
            }
            String output = outputFuture.get(5, TimeUnit.SECONDS).trim();
            return process.exitValue() == 0 ? output : null;
        } catch (Exception e) {
            log.debug("{}: {}", errorDesc, e.getMessage());
            return null;
        }
    }

    private int executeGitCommand(Path workDir, String... command) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            Process process = pb.start();
            // 异步消耗输出防止管道填满导致阻塞，同时保证超时检查能真正执行
            CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());
            boolean completed = process.waitFor(30, TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                return -1;
            }
            outputFuture.get(5, TimeUnit.SECONDS);
            return process.exitValue();
        } catch (Exception e) {
            log.error("Git command failed: {}", String.join(" ", command), e);
            return -1;
        }
    }

    /**
     * 在独立线程中异步读取进程流，避免同步读取导致超时机制失效
     */
    private CompletableFuture<String> readStreamAsync(InputStream inputStream) {
        return CompletableFuture.supplyAsync(
                () -> readStream(inputStream), Schedulers.boundedElastic()::schedule);
    }

    private String readStream(InputStream inputStream) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
            return reader.lines().collect(Collectors.joining("\n"));
        } catch (IOException e) {
            return "";
        }
    }

    // ==================== 辅助类 ====================

    /**
     * 合并结果
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MergeResult {
        private boolean success;
        private String message;

        public static MergeResult success(String message) {
            return new MergeResult(true, message);
        }

        public static MergeResult failure(String message) {
            return new MergeResult(false, message);
        }
    }

    /**
     * Worktree 信息
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WorktreeInfo {
        private String branch;
        private Path dir;
    }
}

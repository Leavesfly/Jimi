package io.leavesfly.jimi.command.handlers;

import io.leavesfly.jimi.command.CommandContext;
import io.leavesfly.jimi.command.CommandHandler;
import io.leavesfly.jimi.command.CommandOutput;
import io.leavesfly.jimi.config.JimiConfig;
import io.leavesfly.jimi.core.checkpoint.Checkpoint;
import io.leavesfly.jimi.core.checkpoint.CheckpointManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * /rewind 命令处理器
 * <p>
 * 把工作区回滚到某次文件改动之前的状态。检查点由 {@code ToolDispatcher} 在写入类
 * 工具执行前自动创建，因此这里只负责展示与回滚，不参与快照。
 * <p>
 * 回滚的是<b>文件</b>而非对话历史：清理对话请用 {@code /clear}。
 * 两者刻意分开——用户往往只想撤掉改坏的代码，同时保留"刚才为什么这么改"的上下文。
 */
@Slf4j
@Component
public class RewindCommandHandler implements CommandHandler {

    private final JimiConfig jimiConfig;
    private final io.leavesfly.jimi.app.ChangeService changes;
    private final org.springframework.beans.factory.ObjectProvider<io.leavesfly.jimi.app.JimiApplicationService> application;

    public RewindCommandHandler(JimiConfig jimiConfig, io.leavesfly.jimi.app.ChangeService changes,
                                org.springframework.beans.factory.ObjectProvider<io.leavesfly.jimi.app.JimiApplicationService> application) {
        this.jimiConfig = jimiConfig;
        this.changes = changes;
        this.application = application;
    }

    @Override
    public String getName() {
        return "rewind";
    }

    @Override
    public String getDescription() {
        return "查看检查点并把文件回滚到某次改动之前";
    }

    @Override
    public List<String> getAliases() {
        return List.of("undo");
    }

    @Override
    public String getUsage() {
        return "/rewind            列出本会话的检查点\n"
                + "/rewind <编号>     回滚到该检查点创建之前的状态";
    }

    @Override
    public String getCategory() {
        return "session";
    }

    @Override
    public void execute(CommandContext context) {
        CommandOutput out = context.getOutputFormatter();

        if (jimiConfig.getCheckpoint() != null && !jimiConfig.getCheckpoint().isEnabled()) {
            out.println();
            out.printWarning("检查点功能已关闭（checkpoint.enabled=false），无可回滚的记录");
            out.println();
            return;
        }

        CheckpointManager manager = new CheckpointManager(
                context.getEngineClient().getWorkDir(),
                context.getEngineClient().getSessionId(),
                jimiConfig.getCheckpoint());

        if (context.getArgCount() == 0) {
            printCheckpoints(out, manager.list());
            return;
        }

        Integer checkpointId = parseCheckpointId(out, context.getArg(0));
        if (checkpointId == null) {
            return;
        }
        restore(context, out, manager, checkpointId);
    }

    private void printCheckpoints(CommandOutput out, List<Checkpoint> checkpoints) {
        out.println();
        if (checkpoints.isEmpty()) {
            out.printInfo("本会话还没有检查点（首次编辑文件后自动生成）");
            out.println();
            return;
        }

        out.printSuccess("检查点（回滚将还原到所选检查点创建之前的状态）:");
        for (Checkpoint checkpoint : checkpoints) {
            out.println(String.format("  #%-3d %s  %s",
                    checkpoint.id(), checkpoint.getFormattedTime(), checkpoint.summary()));
        }
        out.println();
        out.printInfo("用法: /rewind <编号>");
        out.println();
    }

    /**
     * 解析检查点编号
     * <p>
     * 容忍用户直接复制列表里的 {@code #3} 形式。
     */
    private Integer parseCheckpointId(CommandOutput out, String arg) {
        String raw = arg.trim();
        if (raw.startsWith("#")) {
            raw = raw.substring(1);
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            out.println();
            out.printError("无效的检查点编号: " + arg);
            out.printInfo("用 /rewind 查看可用编号");
            out.println();
            return null;
        }
    }

    private void restore(CommandContext context, CommandOutput out,
                         CheckpointManager manager, int checkpointId) {
        List<Checkpoint> checkpoints = manager.list();
        Checkpoint target = checkpoints.stream()
                .filter(checkpoint -> checkpoint.id() == checkpointId)
                .findFirst()
                .orElse(null);
        if (target == null) {
            out.println();
            out.printError("找不到检查点 #" + checkpointId);
            printCheckpoints(out, checkpoints);
            return;
        }

        // 回滚会覆盖磁盘上的文件，属于不可从界面上直观看出后果的操作，必须先确认。
        // 展示"将波及多少个文件"而不只是检查点编号，让用户知道影响范围。
        long affectedFiles = checkpoints.stream()
                .filter(checkpoint -> checkpoint.id() >= checkpointId)
                .flatMap(checkpoint -> checkpoint.files().stream())
                .map(snapshot -> snapshot.path())
                .distinct()
                .count();

        out.println();
        out.printWarning(String.format(
                "将回滚到 #%d（%s）之前的状态，波及 %d 个文件",
                target.id(), target.summary(), affectedFiles));

        var handle = application.getObject().opened(context.getEngineClient().getSessionId())
                .orElseThrow(() -> new IllegalStateException("会话未打开"));
        var preview = changes.preview(handle).block();
        out.println(preview.diff());
        String confirmation = context.readLine("确认回滚? (y/n): ");
        if (!"y".equalsIgnoreCase(confirmation.trim())) {
            out.println();
            out.printInfo("已取消回滚");
            out.println();
            return;
        }

        CheckpointManager.RestoreResult result = changes.restore(handle, checkpointId, preview.fingerprint()).block();
        printResult(out, result);
    }

    private void printResult(CommandOutput out, CheckpointManager.RestoreResult result) {
        out.println();
        if (!result.success()) {
            out.printError("回滚失败: " + result.error());
            out.println();
            return;
        }

        out.printSuccess("回滚完成，共处理 " + result.totalAffected() + " 个文件");
        result.restoredFiles().forEach(path -> out.println("  已还原  " + path));
        result.deletedFiles().forEach(path -> out.println("  已删除  " + path));

        if (!result.failures().isEmpty()) {
            out.printWarning("以下文件未能处理:");
            result.failures().forEach(failure -> out.println("  " + failure));
        }

        if (result.undoCheckpoint() > 0) {
            out.printInfo("如需撤销本次回滚: /rewind " + result.undoCheckpoint());
        }

        // 对话历史里仍留有回滚前的编辑记录，模型不知道文件已经变了。
        // 不提示的话，它会基于过期认知继续改，产生难以定位的冲突。
        out.printInfo("提示: 文件已变化，建议告知模型当前状态，或用 /clear 重开上下文");
        out.println();
    }
}

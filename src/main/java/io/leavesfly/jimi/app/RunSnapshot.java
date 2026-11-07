package io.leavesfly.jimi.app;

import io.leavesfly.jimi.wire.message.WireMessage;

import java.time.Instant;

/**
 * UI 中立的任务状态；终态只由运行控制器提交。
 */
public record RunSnapshot(String runId, String requestId, String status, Instant startedAt,
                          Instant finishedAt, String error) implements WireMessage {
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Override
    public String getMessageType() {
        return "run.state";
    }

    public boolean terminal() {
        return finishedAt != null;
    }
}

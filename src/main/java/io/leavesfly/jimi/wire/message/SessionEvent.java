package io.leavesfly.jimi.wire.message;

import java.time.Instant;

/**
 * 事件归属在发送源确定，UI 不根据当前标签推断来源。
 */
public record SessionEvent(String sessionId, String runId, String agentExecutionId,
                           String parentExecutionId, long sequence, Instant timestamp,
                           WireMessage payload) implements WireMessage {
    @Override
    public String getMessageType() {
        return "session.event";
    }

    public static WireMessage unwrap(WireMessage message) {
        return message instanceof SessionEvent event ? event.payload() : message;
    }
}

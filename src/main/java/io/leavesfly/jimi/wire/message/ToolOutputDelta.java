package io.leavesfly.jimi.wire.message;

/**
 * 工具输出块；标识来自调用上下文，不能由 UI 猜测。
 */
public record ToolOutputDelta(String toolCallId, String text) implements WireMessage {
    @Override
    public String getMessageType() {
        return "tool.output";
    }
}

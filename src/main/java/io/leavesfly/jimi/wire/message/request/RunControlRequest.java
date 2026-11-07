package io.leavesfly.jimi.wire.message.request;

import io.leavesfly.jimi.app.RunSnapshot;
import io.leavesfly.jimi.llm.message.ContentPart;
import io.leavesfly.jimi.wire.message.WireRequest;

import java.util.List;

/**
 * 单独的控制通道，不在任务执行队列后等待取消。
 */
public final class RunControlRequest extends WireRequest<RunSnapshot> {
    public enum Action {SUBMIT, CANCEL, QUERY, CLOSE_IF_IDLE}

    private final Action action;
    private final String id;
    private final List<ContentPart> input;

    public RunControlRequest(Action action, String id, List<ContentPart> input) {
        this.action = action;
        this.id = id;
        this.input = input == null ? List.of() : List.copyOf(input);
    }

    public Action action() {
        return action;
    }

    public String id() {
        return id;
    }

    public List<ContentPart> input() {
        return input;
    }

    @Override
    public String getMessageType() {
        return "request.run_control";
    }
}

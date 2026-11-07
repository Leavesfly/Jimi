package io.leavesfly.jimi.ui.desktop;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * 欢迎页与会话视图之间的后退/前进栈，对齐参考桌面端标题栏的导航箭头手感。
 */
final class NavHistory {
    static final String WELCOME = "";
    private final Deque<String> back = new ArrayDeque<>();
    private final Deque<String> forward = new ArrayDeque<>();
    private String current = WELCOME;

    /**
     * 用户驱动的视图切换才压栈；导航动作自身通过 navigating 标志跳过。
     */
    void record(String view) {
        String target = view == null ? WELCOME : view;
        if (Objects.equals(current, target)) return;
        back.push(current);
        current = target;
        forward.clear();
    }

    String back() {
        return move(back, forward);
    }

    String forward() {
        return move(forward, back);
    }

    private String move(Deque<String> from, Deque<String> to) {
        if (from.isEmpty()) return null;
        to.push(current);
        current = from.pop();
        return current;
    }

    boolean canBack() {
        return !back.isEmpty();
    }

    boolean canForward() {
        return !forward.isEmpty();
    }
}

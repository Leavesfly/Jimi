package io.leavesfly.jimi.ui.desktop;

import io.leavesfly.jimi.app.JimiApplicationService;
import io.leavesfly.jimi.app.SessionHandle;
import javafx.animation.AnimationTimer;

import java.util.*;
import java.util.function.BiConsumer;

/**
 * 会话状态节流轮询：250ms 一拍，且仅对 revision 变化的会话取快照，
 * 避免旧实现 30fps 全量 snapshot（最大 1MB 文本拷贝 + 活动列表拷贝）造成的 CPU/GC/布局压力。
 * AnimationTimer 的 handle 在 JavaFX 脉冲线程执行，回调可直接修改 UI。
 */
final class SessionWatcher {
    private static final long INTERVAL_NANOS = 250_000_000L;
    private final BiConsumer<List<SessionHandle>, Map<SessionHandle, SessionHandle.Snapshot>> listener;
    private final Map<String, Long> lastRevisions = new HashMap<>();
    private final AnimationTimer timer;

    SessionWatcher(JimiApplicationService service,
                   BiConsumer<List<SessionHandle>, Map<SessionHandle, SessionHandle.Snapshot>> listener) {
        this.listener = listener;
        timer = new AnimationTimer() {
            private long last;

            @Override
            public void handle(long now) {
                if (now - last < INTERVAL_NANOS) return;
                last = now;
                poll(service);
            }
        };
    }

    void start() {
        timer.start();
    }

    void stop() {
        timer.stop();
        lastRevisions.clear();
    }

    /**
     * 切换选中会话时强制下一拍重新投递快照，保证视图切换后审批卡与流式区立即重建。
     */
    void invalidate(String sessionId) {
        lastRevisions.remove(sessionId);
    }

    private void poll(JimiApplicationService service) {
        List<SessionHandle> opened = service.openedSessions().stream()
                .sorted(Comparator.comparing(SessionHandle::id)).toList();
        Set<String> ids = new HashSet<>();
        Map<SessionHandle, SessionHandle.Snapshot> changed = new LinkedHashMap<>();
        for (SessionHandle handle : opened) {
            ids.add(handle.id());
            long revision = handle.revision();
            Long previous = lastRevisions.put(handle.id(), revision);
            if (previous == null || previous != revision) changed.put(handle, handle.snapshot());
        }
        lastRevisions.keySet().retainAll(ids);
        listener.accept(opened, changed);
    }
}

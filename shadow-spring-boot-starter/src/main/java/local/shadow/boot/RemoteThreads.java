package local.shadow.boot;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

final class RemoteThreads {
    private RemoteThreads() {}

    static ThreadFactory factory(String prefix) {
        var sequence = new AtomicLong();
        return task -> daemon(prefix + sequence.incrementAndGet(), task);
    }

    static Thread daemon(String name, Runnable task) {
        var thread = new Thread(null, task, name, 0, false);
        thread.setDaemon(true);
        return thread;
    }
}

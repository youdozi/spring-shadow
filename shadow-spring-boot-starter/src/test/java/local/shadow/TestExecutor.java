package local.shadow;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class TestExecutor extends ThreadPoolExecutor implements AutoCloseable {
    private TestExecutor(int size) {
        super(size, size, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    }

    private TestExecutor() {
        super(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS, new SynchronousQueue<>());
    }

    public static TestExecutor fixed(int size) {
        return new TestExecutor(size);
    }

    public static TestExecutor cached() {
        return new TestExecutor();
    }

    @Override
    public void close() {
        shutdown();
        try {
            if (!awaitTermination(10, TimeUnit.SECONDS)) {
                shutdownNow();
                throw new AssertionError("Test executor did not terminate");
            }
        } catch (InterruptedException interrupted) {
            shutdownNow();
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}

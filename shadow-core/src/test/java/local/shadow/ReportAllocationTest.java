package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReportAllocationTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final long WINDOW = ReportAllocation.WINDOW_NANOS;

    @Test
    void borrowsForDrainableReportsAndGivesCapacityBackToCapture() {
        var allocation = new ReportAllocation(settings(256, true));
        long first = System.nanoTime();
        for (int tick = 0; tick < 15; tick++) {
            long now = first + tick * WINDOW;
            allocation.collected(now, TimeUnit.MILLISECONDS.toNanos(12), TimeUnit.SECONDS.toNanos(1));
            allocation.observeReport(now, 1, allocation.reportLimit + 1);
        }
        assertEquals(250, allocation.reportLimit);
        long burst = first + 15 * WINDOW;
        allocation.observeCapture(burst, 222);
        assertEquals(226, allocation.reportLimit);
        allocation.observeCapture(burst + WINDOW, 224);
        assertEquals(202, allocation.reportLimit);
        assertTrue(allocation.reportLimit >= 145);
        long changes = allocation.limitChanges;
        allocation.observeCapture(burst + WINDOW + 1, 224);
        assertEquals(changes, allocation.limitChanges);
    }

    @Test
    void staleAndOverBudgetCollectionCannotBorrow() {
        var allocation = new ReportAllocation(settings(256, true));
        long first = System.nanoTime();
        allocation.collected(first, TimeUnit.MILLISECONDS.toNanos(1), 0);
        allocation.observeReport(first, 4, 194);
        allocation.observeReport(first + WINDOW, 4, 194);
        assertEquals(193, allocation.reportLimit);
        var late = new ReportAllocation(settings(256, true));
        long now = System.nanoTime();
        late.observeReport(now, 4, 194);
        late.collected(now + WINDOW, TimeUnit.MILLISECONDS.toNanos(12), TimeUnit.SECONDS.toNanos(4));
        late.observeReport(now + WINDOW, 4, 194);
        assertEquals(193, late.reportLimit);
        assertThrows(IllegalArgumentException.class, () -> settings(0, true));
        assertFalse(settings(0, false).dynamicReportAllocation());
    }

    private static ShadowSettings settings(int capture, boolean dynamic) {
        return new ShadowSettings(true, 1, Duration.ofMillis(250), 8, 128, 4,
                VALUE, Map.of(), 193, Duration.ofSeconds(5), capture, dynamic);
    }
}

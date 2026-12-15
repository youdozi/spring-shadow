package local.shadow;

import java.util.concurrent.TimeUnit;

// All observations and limit changes run under Shadow's admission lock.
final class ReportAllocation {
    static final long WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long WAIT_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final int baseReport;
    private final int total;
    private final int captureFloor;
    private final int reportFloor;
    private final int step;
    private long windowStart = System.nanoTime();
    private int capturePeak;
    private int previousCapturePeak;
    private int reportDemand;
    private long lastCollectionNanos;
    private boolean waitLimited;
    int reportLimit;
    long collectionEstimateNanos;
    long deliveryWaitEstimateNanos;
    long limitChanges;
    long lastLimitChangeNanos;

    ReportAllocation(ShadowSettings settings) {
        baseReport = settings.reportCapacity();
        int capture = settings.reportCaptureCapacity();
        total = baseReport + capture;
        captureFloor = Math.max(1, capture / 4);
        reportFloor = baseReport - baseReport / 4;
        step = Math.max(1, Math.min(capture, baseReport) / 8);
        reportLimit = baseReport;
    }

    int maxReportLimit() {
        return total - captureFloor;
    }

    void observeCapture(long now, int demand) {
        rebalance(now, demand);
        capturePeak = Math.max(capturePeak, demand);
    }

    void observeReport(long now, int capturing, int demand) {
        rebalance(now, capturing);
        reportDemand = Math.max(reportDemand, demand);
        capturePeak = Math.max(capturePeak, capturing);
    }

    void collected(long now, long serviceNanos, long waitNanos) {
        lastCollectionNanos = now;
        collectionEstimateNanos = smooth(collectionEstimateNanos, serviceNanos);
        deliveryWaitEstimateNanos = smooth(deliveryWaitEstimateNanos, waitNanos);
    }

    private void rebalance(long now, int capturing) {
        long elapsed = now - windowStart;
        if (elapsed < WINDOW_NANOS) {
            return;
        }
        boolean recent = elapsed < 2 * WINDOW_NANOS;
        int demand = recent ? Math.max(capturing, Math.max(capturePeak, previousCapturePeak)) : capturing;
        int captureReserve = (int) Math.min(total - reportFloor,
                Math.max(captureFloor, (long) demand + 2L * step));
        int ceiling = total - captureReserve;
        int target = Math.min(baseReport, ceiling);
        waitLimited = deliveryWaitEstimateNanos >= WAIT_BUDGET_NANOS
                + (waitLimited ? -WINDOW_NANOS : WINDOW_NANOS);
        boolean reportBusy = recent && reportDemand >= reportLimit - step;
        if (reportBusy && collectionEstimateNanos > 0
                && now - lastCollectionNanos < WINDOW_NANOS && !waitLimited) {
            // Bound borrowing using measured serial service time and observed queue delay.
            long budgetSlots = WAIT_BUDGET_NANOS / collectionEstimateNanos;
            target = (int) Math.min(ceiling, Math.max(baseReport, budgetSlots));
        }
        long delta = (long) target - reportLimit;
        int next = reportLimit + (int) Math.max(-step, Math.min(step, delta));
        boolean returningToBase = target == baseReport && !reportBusy && ceiling >= (long) baseReport + step;
        if (next != reportLimit && (Math.abs(delta) >= Math.max(1, step / 4) || returningToBase)) {
            reportLimit = next;
            lastLimitChangeNanos = now;
            limitChanges++;
        }
        windowStart = now;
        previousCapturePeak = recent ? capturePeak : 0;
        capturePeak = 0;
        reportDemand = 0;
    }

    private static long smooth(long estimate, long measured) {
        return estimate == 0 ? measured : estimate + (measured - estimate) / 8;
    }
}

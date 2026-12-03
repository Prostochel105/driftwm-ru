package dev.drift.launcher;

import android.os.Process;
import android.os.SystemClock;

import java.util.ArrayDeque;

/**
 * Last few lifecycle/frame timings, shown in the diagnostics report. Deliberately
 * in-memory only: it must never add disk I/O to the resume path it measures.
 */
final class Perf {
    private static final long PROCESS_START = Process.getStartUptimeMillis();
    private static final ArrayDeque<String> MARKS = new ArrayDeque<>();
    private static long lastMark = PROCESS_START;
    private static int creates;
    private static int resumes;
    private static int pauses;
    private static long frames;
    private static long renderTotalNs;
    private static long renderMaxNs;
    private static long slowFrames;
    private static long drawFrames;
    private static long drawTotalNs;
    private static long drawMaxNs;
    private static boolean firstDrawMarked;
    private static final ArrayDeque<Long> FRAME_GAPS = new ArrayDeque<>();
    private static long lastFrameAt;
    private static float refreshRate = -1f;
    private static String supportedRates = "";

    private Perf() {}

    static synchronized void mark(String event) {
        long now = SystemClock.uptimeMillis();
        long sinceProcess = Math.max(0, now - PROCESS_START);
        String line = sinceProcess + " ms (+" + Math.max(0, now - lastMark) + " ms)  " + event;
        lastMark = now;
        MARKS.addLast(line);
        while (MARKS.size() > 40) MARKS.removeFirst();
    }

    static void created() {
        synchronized (Perf.class) { creates++; }
        mark("LauncherActivity.onCreate");
    }

    static void resumed() {
        synchronized (Perf.class) { resumes++; }
        mark("onResume");
    }

    static void paused() {
        synchronized (Perf.class) { pauses++; }
        mark("onPause");
    }

    static synchronized void firstDraw() {
        if (firstDrawMarked) return;
        firstDrawMarked = true;
        mark("first canvas draw");
    }

    static synchronized void frame(long renderNs) {
        frames++;
        renderTotalNs += renderNs;
        if (renderNs > renderMaxNs) renderMaxNs = renderNs;
        if (renderNs > 16_000_000L) slowFrames++;
        // Idle periods have no frames at all; only count gaps that look like a
        // real animation sequence so the average is not spoiled by pauses.
        long now = SystemClock.uptimeMillis();
        if (lastFrameAt > 0L && now > lastFrameAt) {
            long gap = now - lastFrameAt;
            if (gap <= 100L) {
                FRAME_GAPS.addLast(gap);
                while (FRAME_GAPS.size() > 180) FRAME_GAPS.removeFirst();
            }
        }
        lastFrameAt = now;
    }

    /** Display refresh rate, shown next to the measured frame interval. */
    static synchronized void displayRefresh(float hz, String supported) {
        refreshRate = hz;
        supportedRates = supported == null ? "" : supported;
    }

    /** Time spent in CanvasView.onDraw outside the native display-list copy. */
    static synchronized void draw(long drawNs) {
        drawFrames++;
        drawTotalNs += drawNs;
        if (drawNs > drawMaxNs) drawMaxNs = drawNs;
    }

    static synchronized String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("activity creates: ").append(creates)
            .append(", resumes: ").append(resumes)
            .append(", pauses: ").append(pauses).append('\n');
        if (frames > 0) {
            double avg = renderTotalNs / 1_000_000.0 / frames;
            double max = renderMaxNs / 1_000_000.0;
            sb.append("native render: frames=").append(frames)
                .append(", avg=").append(String.format(java.util.Locale.ROOT, "%.2f", avg))
                .append(" ms, max=").append(String.format(java.util.Locale.ROOT, "%.2f", max))
                .append(" ms, >16 ms=").append(slowFrames).append('\n');
            if (drawFrames > 0) {
                sb.append("java draw: frames=").append(drawFrames)
                    .append(", avg=")
                    .append(String.format(java.util.Locale.ROOT, "%.2f", drawTotalNs / 1_000_000.0 / drawFrames))
                    .append(" ms, max=")
                    .append(String.format(java.util.Locale.ROOT, "%.2f", drawMaxNs / 1_000_000.0))
                    .append(" ms\n");
            }
        }
        if (refreshRate > 0f) {
            sb.append("display refresh: ").append(String.format(java.util.Locale.ROOT, "%.1f", refreshRate)).append(" Hz");
            if (!supportedRates.isEmpty()) sb.append(" (supported ").append(supportedRates).append(')');
            sb.append('\n');
        }
        if (!FRAME_GAPS.isEmpty()) {
            long sum = 0L;
            long worst = 0L;
            for (long gap : FRAME_GAPS) {
                sum += gap;
                if (gap > worst) worst = gap;
            }
            double avgMs = sum / (double) FRAME_GAPS.size();
            sb.append("frame interval: ")
                .append(String.format(java.util.Locale.ROOT, "%.2f", avgMs))
                .append(" ms (~")
                .append(String.format(java.util.Locale.ROOT, "%.0f", 1000.0 / avgMs))
                .append(" fps), worst ")
                .append(worst)
                .append(" ms (n=").append(FRAME_GAPS.size()).append(")\n");
        }
        sb.append("last events:\n");
        for (String line : MARKS) sb.append("  ").append(line).append('\n');
        return sb.toString();
    }
}

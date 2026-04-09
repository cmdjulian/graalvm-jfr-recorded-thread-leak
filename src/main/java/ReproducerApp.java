import jdk.jfr.consumer.RecordingStream;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/**
 * Reproducer for unbounded RecordedThread accumulation in GraalVM Native Image.
 * <p>
 * When a {@link RecordingStream} is active and virtual threads are created,
 * SubstrateVM eagerly registers every virtual thread in a global JFR thread
 * constant pool. These entries are never evicted, causing heap to grow linearly
 * until the process is OOMKilled.
 * <p>
 * This mimics the real-world setup of a Spring Boot application using
 * {@code io.micrometer:micrometer-java21}'s {@code VirtualThreadMetrics},
 * which opens a {@link RecordingStream} for {@code jdk.VirtualThreadPinned} events.
 * <p>
 * Expected behavior:
 * <ul>
 *   <li>Native Image (GraalVM 25): heap grows linearly, RSS climbs until OOM</li>
 *   <li>HotSpot JVM: heap stays flat (thread constant pool handled differently)</li>
 *   <li>Native Image without RecordingStream: heap stays flat</li>
 * </ul>
 * <p>
 * Related issues:
 * <ul>
 *   <li><a href="https://github.com/oracle/graal/pull/9570">GR-57064</a> — Lazy virtual thread JFR registration (reverted to eager)</li>
 *   <li><a href="https://github.com/graalvm/mandrel/issues/894">Mandrel #894</a> — JFR RSS overhead in GraalVM 25</li>
 *   <li><a href="https://github.com/oracle/graal/pull/11530">GR-67169</a> — Resource leaks in JfrTypeRepository/JfrSymbolRepository</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>
 * # Build native image
 * ./gradlew nativeCompile
 *
 * # Run native image (will show linear heap growth)
 * ./build/native/nativeCompile/graalvm-jfr-recorded-thread-leak
 *
 * # Compare: run on JVM (heap stays flat)
 * ./gradlew run
 *
 * # Compare: disable recording stream via flag (heap stays flat even as native image)
 * ./build/native/nativeCompile/graalvm-jfr-recorded-thread-leak --no-recording-stream
 * </pre>
 */
public class ReproducerApp {

    // Exactly what micrometer-java21 VirtualThreadMetrics uses
    private static final String PINNED_EVENT = "jdk.VirtualThreadPinned";
    private static final String SUBMIT_FAILED_EVENT = "jdk.VirtualThreadSubmitFailed";

    private static final int BATCH_SIZE = 1_000;
    private static final Duration REPORT_INTERVAL = Duration.ofSeconds(10);

    public static void main(String[] args) throws Exception {
        boolean useRecordingStream = true;
        for (String arg : args) {
            if ("--no-recording-stream".equals(arg)) {
                useRecordingStream = false;
            }
        }

        System.out.println("=== GraalVM JFR RecordedThread Leak Reproducer ===");
        System.out.println("VM:                " + System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version"));
        System.out.println("Java version:      " + Runtime.version());
        System.out.println("RecordingStream:   " + (useRecordingStream ? "ENABLED" : "DISABLED"));
        System.out.println("Batch size:        " + BATCH_SIZE + " virtual threads per batch");
        System.out.println("Report interval:   " + REPORT_INTERVAL.toSeconds() + "s");
        System.out.println();

        RecordingStream rs = null;
        if (useRecordingStream) {
            // Mimics VirtualThreadMetrics constructor exactly
            rs = new RecordingStream();
            rs.enable(PINNED_EVENT).withThreshold(Duration.ofMillis(20));
            rs.enable(SUBMIT_FAILED_EVENT);
            rs.setMaxAge(Duration.ofSeconds(5));
            rs.setMaxSize(10L * 1024 * 1024);
            rs.onEvent(PINNED_EVENT, event -> { /* consume like micrometer does */ });
            rs.onEvent(SUBMIT_FAILED_EVENT, event -> { /* consume like micrometer does */ });
            rs.startAsync();
            System.out.println("RecordingStream started (mirroring micrometer-java21 VirtualThreadMetrics)");
        }

        System.out.println();
        System.out.printf("%-12s %15s %15s %15s %15s%n", "Elapsed", "VThreads", "Heap Used", "Heap Total", "RSS");
        System.out.println("-".repeat(75));

        long totalThreads = 0;
        long startTime = System.currentTimeMillis();
        long lastReport = startTime;

        while (true) {
            // Spawn a batch of short-lived virtual threads (mimics request processing)
            var latch = new CountDownLatch(BATCH_SIZE);
            for (int i = 0; i < BATCH_SIZE; i++) {
                Thread.startVirtualThread(() -> {
                    // Minimal work — simulate a short task
                    Thread.yield();
                    latch.countDown();
                });
            }
            // Wait for all threads to finish so we know they're dead
            latch.await();
            totalThreads += BATCH_SIZE;

            long now = System.currentTimeMillis();
            if (now - lastReport >= REPORT_INTERVAL.toMillis()) {
                // Trigger GC to prove surviving objects are strongly reachable
                System.gc();
                Thread.sleep(100); // brief pause for GC to complete

                Runtime rt = Runtime.getRuntime();
                long heapUsed = rt.totalMemory() - rt.freeMemory();
                long heapTotal = rt.totalMemory();
                long rss = readRssKb();

                long elapsed = (now - startTime) / 1000;
                System.out.printf("%-12s %,15d %12s MB %12s MB %12s MB%n",
                        formatDuration(elapsed),
                        totalThreads,
                        formatMb(heapUsed),
                        formatMb(heapTotal),
                        rss > 0 ? formatMb(rss * 1024) : "N/A");

                lastReport = now;
            }
        }
    }

    /**
     * Read RSS from /proc/self/status (Linux only).
     * Returns RSS in KB, or -1 if unavailable.
     */
    private static long readRssKb() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    return Long.parseLong(line.replaceAll("[^0-9]", ""));
                }
            }
        } catch (IOException | NumberFormatException e) {
            // Not on Linux or /proc not available
        }
        return -1;
    }

    private static String formatDuration(long totalSeconds) {
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format("%dh%02dm%02ds", hours, minutes, seconds);
        } else if (minutes > 0) {
            return String.format("%dm%02ds", minutes, seconds);
        } else {
            return String.format("%ds", seconds);
        }
    }

    private static String formatMb(long bytes) {
        return String.format("%.1f", bytes / (1024.0 * 1024.0));
    }
}

package com.prodigalgal.remotecontrolmcp.agent;

import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ultra-lightweight, event-driven host telemetry sampler.
 *
 * <p>Invoked only on heartbeat boundaries and throttled to at most one sample
 * per 30 seconds so rapid task bursts incur zero syscalls and zero allocations.
 * On Linux, reads {@code /proc/stat} and {@code /proc/meminfo} ({@code MemAvailable})
 * with a small 1 KiB byte buffer for true page-cache-aware memory reporting and
 * sub-50us overhead; falls back to {@code OperatingSystemMXBean} on Windows/macOS.</p>
 */
final class HostTelemetryCollector {
    private static final long MIN_SAMPLE_INTERVAL_NANOS = Duration.ofSeconds(30).toNanos();
    private static final boolean IS_LINUX = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("linux");
    private static final Path PROC_STAT = Path.of("/proc/stat");
    private static final Path PROC_MEMINFO = Path.of("/proc/meminfo");

    private static final AtomicReference<CachedSample> CACHE = new AtomicReference<>();
    private static final AtomicReference<CpuTicks> PREV_LINUX_CPU = new AtomicReference<>();

    private HostTelemetryCollector() {
    }

    static AgentTelemetry sample(String defaultCwd) {
        var nowNanos = System.nanoTime();
        var cached = CACHE.get();
        if (cached != null && (nowNanos - cached.sampledNanos()) < MIN_SAMPLE_INTERVAL_NANOS
                && equalsPathKey(cached.cwdKey(), defaultCwd)) {
            return cached.telemetry();
        }
        var fresh = sampleNow(defaultCwd);
        if (fresh != null) {
            CACHE.set(new CachedSample(nowNanos, defaultCwd == null ? "" : defaultCwd, fresh));
        }
        return fresh;
    }

    static AgentTelemetry sampleNow(String defaultCwd) {
        Double cpuPercent = null;
        Long memoryUsed = null;
        Long memoryTotal = null;
        Long diskFree = null;
        Long diskTotal = null;

        if (IS_LINUX) {
            cpuPercent = sampleLinuxCpu();
            var linuxMem = sampleLinuxMemory();
            if (linuxMem != null) {
                memoryUsed = linuxMem[0];
                memoryTotal = linuxMem[1];
            }
        }

        if (cpuPercent == null || memoryTotal == null) {
            try {
                var mxBean = ManagementFactory.getOperatingSystemMXBean();
                if (mxBean instanceof com.sun.management.OperatingSystemMXBean osBean) {
                    if (cpuPercent == null) {
                        var load = osBean.getCpuLoad();
                        if (!Double.isNaN(load) && !Double.isInfinite(load) && load >= 0.0 && load <= 1.0) {
                            cpuPercent = Math.round(load * 1000.0) / 10.0;
                        }
                    }
                    if (memoryTotal == null) {
                        var total = osBean.getTotalMemorySize();
                        var free = osBean.getFreeMemorySize();
                        if (total > 0 && free >= 0) {
                            memoryTotal = total;
                            memoryUsed = Math.max(0L, total - Math.min(total, free));
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Best-effort hint; never disrupt heartbeats.
            }
        }

        try {
            var probe = existingPath(defaultCwd);
            if (probe != null) {
                var store = Files.getFileStore(probe);
                var total = store.getTotalSpace();
                var usable = store.getUsableSpace();
                if (total > 0 && usable >= 0) {
                    diskTotal = total;
                    diskFree = Math.min(total, usable);
                }
            }
        } catch (Throwable ignored) {
            // Restricted or unmounted paths degrade cleanly to null disk telemetry.
        }

        if (cpuPercent == null && memoryTotal == null && diskTotal == null) {
            return null;
        }
        return new AgentTelemetry(cpuPercent, memoryUsed, memoryTotal, diskFree, diskTotal, Instant.now());
    }

    private static Double sampleLinuxCpu() {
        try (var in = Files.newInputStream(PROC_STAT)) {
            var bytes = in.readNBytes(256);
            var lineEnd = 0;
            while (lineEnd < bytes.length && bytes[lineEnd] != '\n') lineEnd++;
            var line = new String(bytes, 0, lineEnd, StandardCharsets.US_ASCII).trim();
            if (!line.startsWith("cpu ")) return null;
            long total = 0L;
            long idle = 0L;
            int col = 0;
            int i = 4;
            while (i < line.length()) {
                while (i < line.length() && line.charAt(i) == ' ') i++;
                if (i >= line.length()) break;
                int start = i;
                while (i < line.length() && Character.isDigit(line.charAt(i))) i++;
                if (i == start) break;
                long val = Long.parseLong(line.substring(start, i));
                total += val;
                if (col == 3 || col == 4) idle += val; // idle + iowait
                col++;
            }
            if (col < 4 || total <= 0) return null;
            var current = new CpuTicks(total, idle);
            var previous = PREV_LINUX_CPU.getAndSet(current);
            if (previous == null) return null;
            long totalDelta = current.total() - previous.total();
            long idleDelta = current.idle() - previous.idle();
            if (totalDelta <= 0) return null;
            double busyRatio = Math.max(0.0, Math.min(1.0, (double) (totalDelta - idleDelta) / totalDelta));
            return Math.round(busyRatio * 1000.0) / 10.0;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static long[] sampleLinuxMemory() {
        try (var in = Files.newInputStream(PROC_MEMINFO)) {
            var text = new String(in.readNBytes(512), StandardCharsets.US_ASCII);
            long memTotalKb = parseMeminfoKb(text, "MemTotal:");
            long memAvailKb = parseMeminfoKb(text, "MemAvailable:");
            if (memAvailKb < 0) memAvailKb = parseMeminfoKb(text, "MemFree:");
            if (memTotalKb <= 0 || memAvailKb < 0) return null;
            long totalBytes = memTotalKb * 1024L;
            long availBytes = Math.min(totalBytes, memAvailKb * 1024L);
            return new long[]{Math.max(0L, totalBytes - availBytes), totalBytes};
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static long parseMeminfoKb(String text, String key) {
        int idx = text.indexOf(key);
        if (idx < 0) return -1L;
        int i = idx + key.length();
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) i++;
        int start = i;
        while (i < text.length() && Character.isDigit(text.charAt(i))) i++;
        if (i == start) return -1L;
        return Long.parseLong(text.substring(start, i));
    }

    private static boolean equalsPathKey(String a, String b) {
        var left = a == null ? "" : a;
        var right = b == null ? "" : b;
        return left.equals(right);
    }

    private static Path existingPath(String rawPath) {
        Path current;
        try {
            current = (rawPath == null || rawPath.isBlank() ? Path.of(".") : Path.of(rawPath))
                    .toAbsolutePath().normalize();
        } catch (RuntimeException ignored) {
            current = Path.of(".").toAbsolutePath().normalize();
        }
        while (current != null && !Files.exists(current)) {
            current = current.getParent();
        }
        return current;
    }

    private record CachedSample(long sampledNanos, String cwdKey, AgentTelemetry telemetry) {
    }

    private record CpuTicks(long total, long idle) {
    }
}

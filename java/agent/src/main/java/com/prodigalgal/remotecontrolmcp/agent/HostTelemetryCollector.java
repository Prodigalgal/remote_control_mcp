package com.prodigalgal.remotecontrolmcp.agent;

import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ultra-lightweight, event-driven host and Agent runtime telemetry sampler.
 *
 * <p>Invoked only on heartbeat boundaries and throttled to at most one sample
 * per configured interval (default 30s, range 15..300s) so rapid task bursts
 * incur zero syscalls and zero allocations. Uses procfs on Linux and in-process
 * JDK 25 FFM {@code K32GetProcessMemoryInfo} on Windows — zero background
 * threads and zero subprocess spawns.</p>
 */
final class HostTelemetryCollector {
    private static final long PROCESS_START_NANOS = System.nanoTime();
    private static final String OS_LOWER = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean IS_LINUX = OS_LOWER.contains("linux");
    private static final boolean IS_WINDOWS = OS_LOWER.contains("win");
    private static final Path PROC_STAT = Path.of("/proc/stat");
    private static final Path PROC_MEMINFO = Path.of("/proc/meminfo");
    private static final Path PROC_SELF_STATUS = Path.of("/proc/self/status");
    private static final Path PROC_LOADAVG = Path.of("/proc/loadavg");
    private static final Path PROC_UPTIME = Path.of("/proc/uptime");

    private static final AtomicReference<CachedSample> CACHE = new AtomicReference<>();
    private static final AtomicReference<CpuTicks> PREV_LINUX_CPU = new AtomicReference<>();
    private static final AtomicReference<ProcessCpuTicks> PREV_PROC_CPU = new AtomicReference<>();
    private static final AtomicBoolean WINDOWS_FFM_INIT = new AtomicBoolean();
    private static volatile MethodHandle WIN_GET_CURRENT_PROCESS;
    private static volatile MethodHandle WIN_GET_PROCESS_MEMORY_INFO;

    private HostTelemetryCollector() {
    }

    static void clearCache() {
        CACHE.set(null);
    }

    static AgentTelemetry sample(String defaultCwd) {
        return sample(defaultCwd, AgentConfigUpdate.DEFAULT_TELEMETRY_INTERVAL_SECONDS, null, null, null, null);
    }

    static AgentTelemetry sample(String defaultCwd, int intervalSeconds, Integer activeTasks,
                                 Integer shellSessions, String wakeTransport, Integer pollRttMs) {
        var clampedSec = Math.max(AgentConfigUpdate.MIN_TELEMETRY_INTERVAL_SECONDS,
                Math.min(AgentConfigUpdate.MAX_TELEMETRY_INTERVAL_SECONDS, intervalSeconds));
        var minIntervalNanos = Duration.ofSeconds(clampedSec).toNanos();
        var nowNanos = System.nanoTime();
        var cached = CACHE.get();
        if (cached != null && (nowNanos - cached.sampledNanos()) < minIntervalNanos
                && equalsPathKey(cached.cwdKey(), defaultCwd)) {
            return cached.telemetry();
        }
        var fresh = sampleNow(defaultCwd, activeTasks, shellSessions, wakeTransport, pollRttMs);
        if (fresh != null) {
            CACHE.set(new CachedSample(nowNanos, defaultCwd == null ? "" : defaultCwd, fresh));
        }
        return fresh;
    }

    static AgentTelemetry sampleNow(String defaultCwd) {
        return sampleNow(defaultCwd, null, null, null, null);
    }

    static AgentTelemetry sampleNow(String defaultCwd, Integer activeTasks, Integer shellSessions,
                                    String wakeTransport, Integer pollRttMs) {
        Double cpuPercent = null;
        Long memoryUsed = null;
        Long memoryTotal = null;
        Long diskFree = null;
        Long diskTotal = null;
        Long agentRssBytes = null;
        Integer agentThreads = null;
        Double agentCpuPercent = null;
        Double hostLoad1m = null;
        Long hostUptimeSeconds = null;
        int hostCpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());

        if (IS_LINUX) {
            cpuPercent = sampleLinuxCpu();
            var linuxMem = sampleLinuxMemory();
            if (linuxMem != null) {
                memoryUsed = linuxMem[0];
                memoryTotal = linuxMem[1];
            }
            var selfStatus = sampleLinuxSelfStatus();
            if (selfStatus != null) {
                if (selfStatus[0] > 0) agentRssBytes = selfStatus[0];
                if (selfStatus[1] > 0) agentThreads = (int) Math.min(Integer.MAX_VALUE, selfStatus[1]);
            }
            hostLoad1m = sampleLinuxLoad1m();
            hostUptimeSeconds = sampleLinuxHostUptime();
        } else if (IS_WINDOWS) {
            agentRssBytes = sampleWindowsSelfRss();
        }

        try {
            var mxBean = ManagementFactory.getOperatingSystemMXBean();
            if (hostLoad1m == null) {
                var loadAvg = mxBean.getSystemLoadAverage();
                if (!Double.isNaN(loadAvg) && !Double.isInfinite(loadAvg) && loadAvg >= 0.0) {
                    hostLoad1m = Math.round(loadAvg * 100.0) / 100.0;
                }
            }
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
                var procLoad = osBean.getProcessCpuLoad();
                if (!Double.isNaN(procLoad) && !Double.isInfinite(procLoad) && procLoad >= 0.0 && procLoad <= 1.0) {
                    agentCpuPercent = Math.round(procLoad * 1000.0) / 10.0;
                }
            }
        } catch (Throwable ignored) {
            // Best-effort hint; never disrupt heartbeats.
        }

        if (agentCpuPercent == null) {
            agentCpuPercent = sampleProcessCpuDelta(hostCpuCores);
        }
        if (agentThreads == null) {
            try {
                int count = ManagementFactory.getThreadMXBean().getThreadCount();
                if (count > 0) agentThreads = count;
            } catch (Throwable ignored) {
            }
        }

        var runtime = Runtime.getRuntime();
        long heapCommitted = Math.max(0L, runtime.totalMemory());
        long heapUsed = Math.max(0L, heapCommitted - runtime.freeMemory());
        long agentUptimeSeconds = Duration.ofNanos(Math.max(0L, System.nanoTime() - PROCESS_START_NANOS)).toSeconds();

        Long gcCount = null;
        Long gcTimeMs = null;
        try {
            long totalCount = 0L;
            long totalTime = 0L;
            boolean sawAny = false;
            for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long c = gc.getCollectionCount();
                long t = gc.getCollectionTime();
                if (c >= 0) {
                    totalCount += c;
                    sawAny = true;
                }
                if (t >= 0) {
                    totalTime += t;
                    sawAny = true;
                }
            }
            if (sawAny) {
                gcCount = totalCount;
                gcTimeMs = totalTime;
            }
        } catch (Throwable ignored) {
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

        if (cpuPercent == null && memoryTotal == null && diskTotal == null && agentRssBytes == null) {
            return null;
        }
        return new AgentTelemetry(
                cpuPercent, memoryUsed, memoryTotal, diskFree, diskTotal, Instant.now(),
                agentRssBytes, heapUsed, heapCommitted, agentCpuPercent, agentUptimeSeconds, agentThreads,
                hostLoad1m, hostCpuCores, hostUptimeSeconds,
                activeTasks, shellSessions, wakeTransport, pollRttMs, gcCount, gcTimeMs);
    }

    private static Double sampleProcessCpuDelta(int cores) {
        try {
            var cpuDur = ProcessHandle.current().info().totalCpuDuration();
            if (cpuDur.isEmpty()) return null;
            var current = new ProcessCpuTicks(System.nanoTime(), cpuDur.get().toNanos());
            var prev = PREV_PROC_CPU.getAndSet(current);
            if (prev == null) return null;
            long wallDelta = current.wallNanos() - prev.wallNanos();
            long cpuDelta = current.cpuNanos() - prev.cpuNanos();
            if (wallDelta <= 0 || cpuDelta < 0) return null;
            double ratio = Math.max(0.0, Math.min(1.0, (double) cpuDelta / (wallDelta * (double) Math.max(1, cores))));
            return Math.round(ratio * 1000.0) / 10.0;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long[] sampleLinuxSelfStatus() {
        try (var in = Files.newInputStream(PROC_SELF_STATUS)) {
            var text = new String(in.readNBytes(2048), StandardCharsets.US_ASCII);
            long rssKb = parseKeyNumber(text, "VmRSS:");
            long threads = parseKeyNumber(text, "Threads:");
            if (rssKb < 0 && threads < 0) return null;
            return new long[]{rssKb > 0 ? rssKb * 1024L : -1L, threads};
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static Double sampleLinuxLoad1m() {
        try (var in = Files.newInputStream(PROC_LOADAVG)) {
            var text = new String(in.readNBytes(48), StandardCharsets.US_ASCII).trim();
            int sp = text.indexOf(' ');
            var token = sp > 0 ? text.substring(0, sp) : text;
            double val = Double.parseDouble(token);
            if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) return null;
            return Math.round(val * 100.0) / 100.0;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static Long sampleLinuxHostUptime() {
        try (var in = Files.newInputStream(PROC_UPTIME)) {
            var text = new String(in.readNBytes(48), StandardCharsets.US_ASCII).trim();
            int sp = text.indexOf(' ');
            var token = sp > 0 ? text.substring(0, sp) : text;
            double sec = Double.parseDouble(token);
            if (Double.isNaN(sec) || Double.isInfinite(sec) || sec < 0.0) return null;
            return (long) sec;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * In-process Windows WorkingSetSize lookup via JDK 25 FFM API
     * ({@code kernel32.dll!K32GetProcessMemoryInfo}) — ~2us, zero subprocesses.
     */
    private static Long sampleWindowsSelfRss() {
        try {
            if (WINDOWS_FFM_INIT.compareAndSet(false, true)) {
                var linker = Linker.nativeLinker();
                var k32 = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
                var getCurSym = k32.find("GetCurrentProcess");
                var getMemSym = k32.find("K32GetProcessMemoryInfo");
                if (getCurSym.isPresent() && getMemSym.isPresent()) {
                    WIN_GET_CURRENT_PROCESS = linker.downcallHandle(
                            getCurSym.get(), FunctionDescriptor.of(ValueLayout.ADDRESS));
                    WIN_GET_PROCESS_MEMORY_INFO = linker.downcallHandle(
                            getMemSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                }
            }
            var getCur = WIN_GET_CURRENT_PROCESS;
            var getMem = WIN_GET_PROCESS_MEMORY_INFO;
            if (getCur == null || getMem == null) return null;
            // PROCESS_MEMORY_COUNTERS on 64-bit Windows: cb(4), PageFaultCount(4),
            // PeakWorkingSetSize(8), WorkingSetSize(8 at offset 16)... total 72 bytes.
            try (var arena = Arena.ofConfined()) {
                MemorySegment proc = (MemorySegment) getCur.invokeExact();
                MemorySegment counters = arena.allocate(72, 8);
                counters.set(ValueLayout.JAVA_INT, 0, 72);
                int ok = (int) getMem.invokeExact(proc, counters, 72);
                if (ok != 0) {
                    long ws = counters.get(ValueLayout.JAVA_LONG, 16);
                    if (ws > 0) return ws;
                }
            }
        } catch (Throwable ignored) {
            // Gracefully degrade when native access is unavailable.
        }
        return null;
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
            long memTotalKb = parseKeyNumber(text, "MemTotal:");
            long memAvailKb = parseKeyNumber(text, "MemAvailable:");
            if (memAvailKb < 0) memAvailKb = parseKeyNumber(text, "MemFree:");
            if (memTotalKb <= 0 || memAvailKb < 0) return null;
            long totalBytes = memTotalKb * 1024L;
            long availBytes = Math.min(totalBytes, memAvailKb * 1024L);
            return new long[]{Math.max(0L, totalBytes - availBytes), totalBytes};
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static long parseKeyNumber(String text, String key) {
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

    private record ProcessCpuTicks(long wallNanos, long cpuNanos) {
    }
}

package com.triumphinteractive.reload.verification.proof;

import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/** Sample host load separately from the HTTP clock. Percentages refer to the whole machine. */
final class ComparisonCpu implements AutoCloseable {
    static final int QUIET_SECONDS = 5;
    static final double QUIET_LIMIT = 15;
    static final double BUSY_LIMIT = 85;
    private static final long SECOND = Duration.ofSeconds(1).toNanos();
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final long EDIT_INTERVAL = WINDOWS ? SECOND / 5 : SECOND;
    private final OperatingSystemMXBean os;
    private final Set<ProcessHandle> owned = new HashSet<>();
    private final List<Window> samples = new CopyOnWriteArrayList<>();
    private final Thread sampler;
    private final double idlePeak;
    private final long waitedMillis;
    private volatile Throwable failed;
    private final int processors;

    record Summary(double idlePeak, long waitedMillis, double totalPeak, double backgroundPeak, int windows) {
        String csv() {
            return String.format(Locale.ROOT, "%.2f,%d,%.2f,%.2f,%d",
                idlePeak, waitedMillis, totalPeak, backgroundPeak, windows);
        }
    }

    record Window(long end, long elapsed, double total, double background) {
        static Window invalid(final long end, final long elapsed) {
            return new Window(end, elapsed, Double.NaN, Double.NaN);
        }

        boolean valid(final long interval) {
            return elapsed >= interval && elapsed <= interval * 3 / 2 && total >= 0 && total <= 100
                && background >= 0 && background <= total;
        }
    }

    static final class QuietPeriod {
        private int consecutive;
        private double peak;

        boolean add(final Window window) {
            if (!window.valid(SECOND) || window.total() > QUIET_LIMIT) {
                consecutive = 0;
                peak = 0;
                return false;
            }
            peak = Math.max(peak, window.total());
            return ++consecutive >= QUIET_SECONDS;
        }
    }

    record Reading(long when, double load, Map<ProcessHandle, Long> cpu, WindowsTimes times) {
        Reading(final long when, final double load, final Map<ProcessHandle, Long> cpu) {
            this(when, load, cpu, null);
        }
    }

    // The JVM's Windows load counter can return a cached value on short intervals.
    // GetSystemTimes returns cumulative FILETIMEs in 100 ns ticks, including idle in kernel.
    record WindowsTimes(long idle, long kernel, long user) {
        private interface Kernel extends com.sun.jna.win32.StdCallLibrary {
            Kernel API = com.sun.jna.Native.load("kernel32", Kernel.class);
            boolean GetSystemTimes(long[] idle, long[] kernel, long[] user);
        }

        static WindowsTimes current() {
            final long[] idle = new long[1];
            final long[] kernel = new long[1];
            final long[] user = new long[1];
            if (!Kernel.API.GetSystemTimes(idle, kernel, user)) {
                throw new IllegalStateException("GetSystemTimes failed");
            }
            return new WindowsTimes(idle[0], kernel[0], user[0]);
        }
    }

    private Reading read() {
        final Map<ProcessHandle, Long> cpu = new HashMap<>();
        for (final ProcessHandle process : owned) {
            process.info().totalCpuDuration().ifPresent(time -> cpu.put(process, time.toNanos()));
        }
        if (WINDOWS) {
            final WindowsTimes times = WindowsTimes.current();
            return new Reading(System.nanoTime(), Double.NaN, cpu, times);
        }
        final double load = os.getCpuLoad() * 100;
        return new Reading(System.nanoTime(), load, cpu);
    }

    static Window next(final Reading before, final Reading after, final int processors) {
        long used = 0;
        for (final var entry : after.cpu().entrySet()) {
            final Long start = before.cpu().get(entry.getKey());
            if (start != null) {
                used += Math.max(0, entry.getValue() - start);
            }
        }
        final long elapsed = after.when() - before.when();
        final double capacity = (double) elapsed * processors;
        double total = after.load();
        double share = 100.0 * used / capacity;
        if (after.times() != null && before.times() != null) {
            final long idle = after.times().idle() - before.times().idle();
            final long kernel = after.times().kernel() - before.times().kernel();
            final long user = after.times().user() - before.times().user();
            final double ticks = (double) kernel + user;
            if (idle < 0 || kernel < idle || user < 0 || ticks <= 0
                || Math.abs(ticks * 100 - capacity) > capacity * 0.15) {
                return Window.invalid(after.when(), elapsed);
            }
            total = 100.0 * (ticks - idle) / ticks;
            share = used / ticks;
            // The process and host counters can straddle one Windows accounting tick.
            final double tickPercent = 100.0 * 15_625_000 / elapsed;
            if (share > total + tickPercent) {
                return Window.invalid(after.when(), elapsed);
            }
        }
        return new Window(after.when(), elapsed, total, Math.max(0, total - share));
    }

    ComparisonCpu(final Long daemonPid) throws InterruptedException {
        os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        if (os == null) {
            throw new IllegalStateException("System CPU measurements unavailable");
        }
        processors = os.getAvailableProcessors();
        if (WINDOWS) {
            final String host = System.getenv("NUMBER_OF_PROCESSORS");
            if (host == null || Integer.parseInt(host) != processors || processors > 64) {
                throw new IllegalStateException("Cannot reconcile JVM and Windows processor counts");
            }
        }
        // Freeze the driver, application and worker after startup. Unknown or newly started
        // processes receive no CPU credit. A detached Gradle compiler has separate ownership.
        final ProcessHandle driver = ProcessHandle.current();
        owned.add(driver);
        driver.descendants().forEach(owned::add);
        if (daemonPid != null) {
            final var daemon = ProcessHandle.of(daemonPid).orElseThrow(
                () -> new IllegalStateException("Comparison compiler daemon is unavailable"));
            owned.add(daemon);
            daemon.descendants().forEach(owned::add);
        }
        final var quiet = new QuietPeriod();
        final long start = read().when();
        // Prime the host counters even when a previous session step sampled very recently.
        Thread.sleep(1010);
        Reading previous = read();
        int invalid = 0;
        while (true) {
            Thread.sleep(1010);
            final Reading current = read();
            final Window sample = next(previous, current, processors);
            previous = current;
            invalid = sample.valid(SECOND) ? 0 : invalid + 1;
            if (invalid >= 3) {
                throw new IllegalStateException("Three missing or invalid CPU samples during idle check");
            }
            if (current.when() - start > 120 * SECOND) {
                throw new IllegalStateException("No five-second idle CPU window within two minutes. Retry when idle.");
            }
            if (quiet.add(sample)) {
                break;
            }
        }
        idlePeak = quiet.peak;
        waitedMillis = (previous.when() - start) / 1_000_000;
        final Reading initial = previous;
        sampler = Thread.ofPlatform().daemon(true).name("comparison-cpu").start(() -> sample(initial));
    }

    void requireOwned(final long pid) {
        if (owned.stream().noneMatch(process -> process.pid() == pid)) {
            throw new IllegalStateException("CPU monitor did not track benchmark process " + pid);
        }
    }

    private void sample(Reading previous) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(Duration.ofNanos(EDIT_INTERVAL).plusMillis(5));
                final Reading current = read();
                samples.add(next(previous, current, processors));
                previous = current;
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (final RuntimeException | Error failure) {
            failed = failure;
        }
    }

    Summary through(final long started, final long received) throws InterruptedException {
        // Normally the 60-second HTTP follow-up has already supplied the last window.
        final long deadline = System.nanoTime() + 3 * SECOND;
        while ((samples.isEmpty() || samples.getLast().end() < received) && System.nanoTime() < deadline) {
            if (failed != null) {
                break;
            }
            Thread.sleep(50);
        }
        // A failure during the subsequent minute of HTTP follow-up cannot
        // invalidate samples that already cover the entire measured edit.
        if (failed != null && (samples.isEmpty() || samples.getLast().end() < received)) {
            throw new IllegalStateException("CPU sampler failed", failed);
        }
        final Summary result = validate(samples, started, received, idlePeak, waitedMillis, EDIT_INTERVAL);
        System.out.println("CPU idlePeakPct,waitMillis,totalPeakPct,backgroundPeakPct,windows=" + result.csv());
        return result;
    }

    static Summary validate(final List<Window> windows, final long started, final long received,
                            final double idlePeak, final long waitedMillis) {
        return validate(windows, started, received, idlePeak, waitedMillis, SECOND);
    }

    static Summary validate(final List<Window> windows, final long started, final long received,
                            final double idlePeak, final long waitedMillis, final long interval) {
        double total = 0;
        double background = 0;
        int count = 0;
        if (received <= started || windows.isEmpty()) {
            throw new IllegalStateException("No timed CPU interval");
        }
        long covered = windows.getFirst().end() - windows.getFirst().elapsed();
        if (covered > started || started - covered >= SECOND) {
            throw new IllegalStateException("Idle check expired before the source write");
        }
        for (final Window sample : windows) {
            if (!sample.valid(interval) || sample.end() - sample.elapsed() != covered) {
                throw new IllegalStateException("Missing or invalid CPU sample during edit");
            }
            covered = sample.end();
            if (sample.end() <= started) {
                if (sample.total() > QUIET_LIMIT) {
                    throw new IllegalStateException("Idle check expired before the source write");
                }
                continue;
            }
            total = Math.max(total, sample.total());
            background = Math.max(background, sample.background());
            count++;
            if (total >= BUSY_LIMIT || background > QUIET_LIMIT) {
                throw new IllegalStateException(String.format(Locale.ROOT,
                    "CPU contention during edit (window %d, total %.2f%%, estimated background %.2f%%). Retry when idle.",
                    count, sample.total(), sample.background()));
            }
            if (covered >= received) {
                return new Summary(idlePeak, waitedMillis, total, background, count);
            }
        }
        throw new IllegalStateException("CPU samples did not cover the complete HTTP timing");
    }

    @Override
    public void close() {
        sampler.interrupt();
        final long deadline = System.nanoTime() + 3 * SECOND;
        boolean interrupted = Thread.interrupted();
        try {
            while (sampler.isAlive()) {
                final long left = deadline - System.nanoTime();
                if (left <= 0) {
                    break;
                }
                try {
                    sampler.join(Duration.ofNanos(left));
                } catch (final InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (sampler.isAlive()) {
            throw new IllegalStateException("CPU sampler did not stop");
        }
    }
}

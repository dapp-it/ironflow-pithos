// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.heap;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.ref.Reference;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * What one call costs the heap, measured in the JVM that runs it (a heap-bounded test JVM, {@code -Xmx} sized like the
 * service's container), so a memory finding carries bytes that were measured, not guessed.
 *
 * <p>Two numbers per call. RETAINED is the heap still used after a full collection while the call's answer is held (what the answer
 * itself occupies). PEAK is the highest heap use sampled every millisecond while the call ran, less the heap in use before it: a
 * LOWER bound of what the call needed at once (a sample can miss the instant before a collection). A call that ran out of heap, or
 * whose driver refused to finish for want of heap, is recorded with that outcome and the bytes it had reached; the measurement goes on.
 */
public final class HeapMeter {

    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

    private HeapMeter() {
    }

    /** One measured call. {@code outcome} is {@code ok} or the failure, class and message. */
    public record Reading(String what, String size, long retainedBytes, long peakBytes, long millis, String outcome) {

        /** A markdown table row: what, answer size, retained MiB, peak MiB, ms, outcome. */
        public String row() {
            return "| " + what + " | " + size + " | " + mib(retainedBytes) + " | " + mib(peakBytes) + " | " + millis + " | " + outcome + " |";
        }
    }

    /** The table header that {@link Reading#row()} rows sit under. */
    public static String header() {
        return "| call | answer | retained MiB | peak MiB (sampled, lower bound) | ms | outcome |\n|---|---|---:|---:|---:|---|";
    }

    /** The JVM's heap bound, as {@code -Xmx} set it. */
    public static long maxHeap() {
        return Runtime.getRuntime().maxMemory();
    }

    /** Heap in use after a full collection. */
    public static long usedAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return MEMORY.getHeapMemoryUsage().getUsed();
    }

    /** Measures {@code call}; {@code describe} names the size of its answer (rows, tables, columns). */
    public static <T> Reading measure(String what, Callable<T> call, Function<T, String> describe) {
        long base = usedAfterGc();
        AtomicLong high = new AtomicLong(base);
        AtomicBoolean running = new AtomicBoolean(true);
        Thread sampler = Thread.ofPlatform().daemon().name("heap-meter").start(() -> {
            while (running.get()) {
                high.accumulateAndGet(MEMORY.getHeapMemoryUsage().getUsed(), Math::max);
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
        long started = System.nanoTime();
        long ended;
        T answer = null;
        String outcome = "ok";
        try {
            answer = call.call();
        } catch (OutOfMemoryError | Exception e) {
            outcome = describeFailure(e);
        } finally {                       // an assertion that fails in the call leaves this method: the sampler ends with it
            ended = System.nanoTime();
            running.set(false);
            try {
                sampler.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        long millis = (ended - started) / 1_000_000;
        long retained = usedAfterGc() - base;
        String size = answer == null ? "-" : describe.apply(answer);
        Reference.reachabilityFence(answer);
        return new Reading(what, size, Math.max(0, retained), Math.max(0, high.get() - base), millis, outcome);
    }

    /** The failure and its causes, one line, so an OutOfMemoryError a driver wrapped is still seen as one. */
    private static String describeFailure(Throwable failure) {
        StringBuilder out = new StringBuilder();
        for (Throwable t = failure; t != null && out.length() < 400; t = t.getCause()) {
            if (!out.isEmpty()) {
                out.append(" <- ");
            }
            out.append(t.getClass().getSimpleName()).append(": ").append(String.valueOf(t.getMessage()).replace('\n', ' ').replace('|', '/'));
        }
        return out.toString();
    }

    /** Bytes as MiB, one decimal. */
    public static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1048576.0);
    }

    /** A report: a title line, the JVM's bound, the readings. */
    public static String report(String title, List<Reading> readings) {
        StringBuilder sb = new StringBuilder("# ").append(title).append("\n\n")
                .append("JVM heap bound (-Xmx): ").append(mib(maxHeap())).append(" MiB; ")
                .append(Runtime.version()).append("; GC ")
                .append(ManagementFactory.getGarbageCollectorMXBeans().stream().map(b -> b.getName()).toList()).append("\n\n")
                .append(header()).append('\n');
        readings.forEach(r -> sb.append(r.row()).append('\n'));
        return sb.toString();
    }
}

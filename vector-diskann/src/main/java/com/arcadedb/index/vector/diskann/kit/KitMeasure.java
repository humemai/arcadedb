/*
 * Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.arcadedb.index.vector.diskann.kit;

import com.arcadedb.serializer.json.JSONObject;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/** Time, CPU, bytes written, and memory of this process. */
final class KitMeasure {
  private KitMeasure() {
  }

  static double seconds(final long nanos) {
    return Math.round(nanos / 1e3) / 1e6;
  }

  static final class Latencies {
    private long[] nanos = new long[1024];
    private int    size;

    synchronized void add(final long value) {
      if (size == nanos.length)
        nanos = Arrays.copyOf(nanos, size * 2);
      nanos[size++] = value;
    }

    synchronized void addAll(final Latencies other) {
      for (int i = 0; i < other.size; i++)
        add(other.nanos[i]);
    }

    synchronized int size() {
      return size;
    }

    /** Count, p50, p99, mean, and the slowest, in microseconds, since the last call. With fewer than 100 values p99 is the slowest. */
    synchronized JSONObject drain() {
      final long[] sorted = Arrays.copyOf(nanos, size);
      Arrays.sort(sorted);
      final JSONObject json = new JSONObject().put("count", size);
      if (size > 0)
        json.put("p50_us", sorted[size / 2] / 1000.0).put("p99_us", sorted[(int) Math.min(size - 1, Math.floor(size * 0.99))] / 1000.0)
            .put("mean_us", Math.round(Arrays.stream(sorted).average().orElse(0)) / 1000.0).put("max_us", sorted[size - 1] / 1000.0);
      size = 0;
      return json;
    }
  }

  /** What the process has used up to now. {@link #since} gives the difference. */
  record Usage(long nanos, long cpuNanos, long writeCalls, long writtenBack) {
    static Usage now() {
      long calls = 0;
      long back = 0;
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/io"))) {
          if (line.startsWith("wchar:"))
            calls = Long.parseLong(line.substring(6).trim());
          if (line.startsWith("write_bytes:"))
            back = Long.parseLong(line.substring(12).trim());
        }
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
      final long cpu = ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
      return new Usage(System.nanoTime(), cpu, calls, back);
    }

    Usage since(final Usage start) {
      return new Usage(nanos - start.nanos, cpuNanos - start.cpuNanos, writeCalls - start.writeCalls, writtenBack - start.writtenBack);
    }

    double wall() {
      return seconds(nanos);
    }

    double cpu() {
      return seconds(cpuNanos);
    }
  }

  /**
   * Samples this process every 50 ms. The heap is fixed and touched at start ({@code -Xms} = {@code -Xmx}, {@code -XX:+AlwaysPreTouch}), so
   * anonymous memory above the heap size is what lies outside the heap: the JVM's own, direct buffers, and native libraries (Rust included).
   * <p>
   * Per named step it keeps the highest {@code heap used + outside} of one sample (both read at that instant), and the highest of each
   * figure on its own. PSS comes from {@code smaps_rollup}, which walks the page tables: every 2 s and at the ends of a step, and not at all
   * while {@link #detail(boolean)} is off, which the callers set around the loops they time.
   */
  static final class Memory {
    private long peakAnon;
    private long peakHeap;
    private long peakThreads;

    private final List<Step>      steps   = new ArrayList<>();
    private final Path            cgroup  = cgroup();
    private       Step            step;
    private       boolean         detail  = true;
    private       long            detailAt;
    private       BooleanSupplier until;
    private       String          next;

    private static final class Step {
      final String name;
      final long   from = System.nanoTime();
      long         to;
      long         samples, detailed, sum, sumHeap, sumOutside, heap, outside, rssAnon, rssFile, rssShmem, pss, pssAnon, pssFile, cgroupNow;

      Step(final String name) {
        this.name = name;
      }
    }

    Memory() {
      final Thread sampler = new Thread(() -> {
        while (true) {
          sample(false);
          LockSupport.parkNanos(50_000_000);
        }
      });
      sampler.setDaemon(true);
      sampler.start();
    }

    private synchronized void sample(final boolean edge) {
      long anon = 0, file = 0, shmem = 0, threads = 0;
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/status"))) {
          if (line.startsWith("RssAnon:"))
            anon = kib(line);
          else if (line.startsWith("RssFile:"))
            file = kib(line);
          else if (line.startsWith("RssShmem:"))
            shmem = kib(line);
          else if (line.startsWith("Threads:"))
            threads = Long.parseLong(line.substring(8).trim());
        }
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
      anon *= 1024;
      file *= 1024;
      shmem *= 1024;
      final long used = heapUsed();
      peakAnon = Math.max(peakAnon, anon);
      peakThreads = Math.max(peakThreads, threads);
      peakHeap = Math.max(peakHeap, used);
      if (step == null)
        return;
      final long outside = Math.max(0, anon - Runtime.getRuntime().maxMemory());
      step.samples++;
      if (used + outside > step.sum) {
        step.sum = used + outside;
        step.sumHeap = used;
        step.sumOutside = outside;
      }
      step.heap = Math.max(step.heap, used);
      step.outside = Math.max(step.outside, outside);
      step.rssAnon = Math.max(step.rssAnon, anon);
      step.rssFile = Math.max(step.rssFile, file);
      step.rssShmem = Math.max(step.rssShmem, shmem);
      final long now = System.nanoTime();
      if (edge || detail && now - detailAt >= 2_000_000_000L) {
        detailAt = now;
        rollup();
      }
      if (!edge && until != null && until.getAsBoolean()) {
        until = null;
        phase(next);
      }
    }

    private void rollup() {
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/smaps_rollup"))) {
          if (line.startsWith("Pss:"))
            step.pss = Math.max(step.pss, kib(line) * 1024);
          else if (line.startsWith("Pss_Anon:"))
            step.pssAnon = Math.max(step.pssAnon, kib(line) * 1024);
          else if (line.startsWith("Pss_File:"))
            step.pssFile = Math.max(step.pssFile, kib(line) * 1024);
        }
        step.detailed++;
        if (cgroup != null)
          step.cgroupNow = Math.max(step.cgroupNow, Long.parseLong(Files.readString(cgroup.resolve("memory.current")).trim()));
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
    }

    private static long kib(final String line) {
      return Long.parseLong(line.substring(line.indexOf(':') + 1).replace("kB", "").trim());
    }

    private static Path cgroup() {
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/cgroup")))
          if (line.startsWith("0::")) {
            final Path path = Path.of("/sys/fs/cgroup" + line.substring(3));
            return Files.isReadable(path.resolve("memory.current")) ? path : null;
          }
        return null;
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
    }

    /** Ends the step that runs, if one does, and starts the named one. */
    synchronized void phase(final String name) {
      end();
      step = new Step(name);
      steps.add(step);
      sample(true);
    }

    /** Ends the step that runs and starts {@code then} as soon as {@code condition} holds. */
    synchronized void phaseWhen(final BooleanSupplier condition, final String then) {
      until = condition;
      next = then;
    }

    synchronized void detail(final boolean on) {
      detail = on;
    }

    synchronized void end() {
      if (step != null) {
        sample(true);
        step.to = System.nanoTime();
        step = null;
      }
    }

    /** One line per step, in the order they ran. */
    synchronized List<JSONObject> steps() {
      end();
      final List<JSONObject> lines = new ArrayList<>();
      for (final Step s : steps)
        lines.add(new JSONObject().put("phase", "peak").put("step", s.name).put("seconds", seconds(s.to - s.from))
            .put("heap_max_bytes", Runtime.getRuntime().maxMemory()).put("samples", s.samples).put("pss_samples", s.detailed)
            .put("simultaneous_bytes", s.sum).put("heap_at_simultaneous_bytes", s.sumHeap).put("outside_at_simultaneous_bytes", s.sumOutside)
            .put("heap_bytes", s.heap).put("outside_bytes", s.outside).put("rss_anon_bytes", s.rssAnon).put("rss_file_bytes", s.rssFile)
            .put("rss_shmem_bytes", s.rssShmem).put("pss_bytes", s.pss).put("pss_anon_bytes", s.pssAnon).put("pss_file_bytes", s.pssFile)
            .put("cgroup_bytes", s.cgroupNow));
      return lines;
    }

    synchronized void reset() {
      peakAnon = 0;
      peakHeap = 0;
      peakThreads = 0;
      sample(false);
    }

    /** Peaks since the last {@link #reset()}. */
    synchronized void peaks(final JSONObject line) {
      sample(false);
      final long heap = Runtime.getRuntime().maxMemory();
      line.put("heap_max_bytes", heap).put("peak_heap_used_bytes", peakHeap)
          .put("peak_outside_heap_bytes", Math.max(0, peakAnon - heap)).put("peak_process_threads", peakThreads);
    }

    /** What is held now: the heap in use after two collections, and the memory outside the heap. */
    static void held(final JSONObject line) {
      System.gc();
      System.gc();
      line.put("live_heap_after_gc_bytes", heapUsed())
          .put("outside_heap_bytes", Math.max(0, status("RssAnon:") * 1024 - Runtime.getRuntime().maxMemory()));
    }

    private static long heapUsed() {
      return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    /** A line of /proc/self/status: KiB, or a count. */
    static long status(final String key) {
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/status")))
          if (line.startsWith(key))
            return Long.parseLong(line.substring(key.length()).replace("kB", "").trim());
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
      return 0;
    }
  }
}

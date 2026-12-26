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
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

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
   * anonymous memory above the heap size is what lies outside the heap: the JVM's own, direct buffers, and native libraries.
   */
  static final class Memory {
    private long peakAnon;
    private long peakHeap;
    private long peakThreads;

    Memory() {
      final Thread sampler = new Thread(() -> {
        while (true) {
          sample();
          LockSupport.parkNanos(50_000_000);
        }
      });
      sampler.setDaemon(true);
      sampler.start();
    }

    private synchronized void sample() {
      peakAnon = Math.max(peakAnon, status("RssAnon:") * 1024);
      peakThreads = Math.max(peakThreads, status("Threads:"));
      peakHeap = Math.max(peakHeap, heapUsed());
    }

    synchronized void reset() {
      peakAnon = 0;
      peakHeap = 0;
      peakThreads = 0;
      sample();
    }

    /** Peaks since the last {@link #reset()}. */
    synchronized void peaks(final JSONObject line) {
      sample();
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

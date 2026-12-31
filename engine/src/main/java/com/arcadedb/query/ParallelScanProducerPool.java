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
 *
 * SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
 * SPDX-License-Identifier: Apache-2.0
 */
package com.arcadedb.query;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.utility.DedicatedThreadPool;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM-wide dedicated executor for the BLOCKING producer tasks of parallel bucket scans
 * ({@code FetchFromTypeExecutionStep.syncPullParallel}). Lazy singleton; daemon threads, so the
 * JVM exits cleanly even if nothing ever shuts it down.
 * <p>
 * <b>Why not the {@link QueryEngineManager} pool (issues #4948, #4950).</b> Scan producers hold
 * a pool thread for a whole bucket scan and BLOCK on the per-query bounded result queue whenever
 * the consumer is slower than the producers - which is the common case. On the shared pool this
 * had two failure modes:
 * <ul>
 * <li><b>Self-deadlock (#4948):</b> the shared pool's caller-runs rejection ran the whole bucket
 * scan synchronously on the CONSUMER thread, before the ResultSet was even returned. For any
 * bucket larger than the result queue, {@code put()} filled the queue and blocked forever: the
 * only thread that could drain it was the thread doing the {@code put()}. Under sustained load
 * the wedged HTTP workers accumulated until the server stopped answering.</li>
 * <li><b>Pool colonization (#4950):</b> a few concurrent parallel-scan queries pinned every
 * shared worker in a blocked {@code put()}, so non-blocking compute users (graph algorithms,
 * Cypher operators) stalled behind them and their p99 became coupled to the slowest scan
 * consumer in the JVM.</li>
 * </ul>
 * Isolating the blocking producers here keeps {@link QueryEngineManager} strictly for
 * non-blocking compute chunks.
 * <p>
 * <b>Why the task queue is UNBOUNDED with no caller-runs policy</b> (a deliberate deviation from
 * the "bounded queue + caller-runs" rule documented on {@link QueryEngineManager}): caller-runs
 * on a BLOCKING producer is exactly the #4948 self-deadlock, and aborting would fail queries
 * spuriously under load. The queued items are small task objects - one per bucket per in-flight
 * query, each also holding its per-worker context copy (a shallow copy of the caller's variables
 * map) - so the queue cannot grow past (concurrent queries x buckets); the actual memory
 * backpressure is enforced by each query's bounded RESULT queue, which stalls producers until
 * the consumer drains. A queued task simply starts later; progress is guaranteed because every
 * consumer drains its own queue independently of this pool. That guarantee assumes a producer
 * thread never becomes the CONSUMER of another parallel scan; today sub-steps are plain bucket
 * iterators so it cannot happen, and {@code FetchFromTypeExecutionStep} additionally degrades to a
 * sequential scan when planned on a {@link ProducerThread}, keeping the assumption structural.
 * <p>
 * <b>Why one scan takes only a part of the pool.</b> A statement can start a scan while another one of its own is open: a
 * subquery that is run when the first row asks for it, or the build side of a join above a scan. The producers of the outer
 * scan are parked by then, on queues that nobody reads until the inner scan is over. When they held every thread of the
 * pool, the inner scan ran on the thread of its consumer alone. So a scan has at most {@link #getScanWidth()} producers, one
 * for each core, and the pool has twice as many threads by default. A parked thread costs no CPU. This is enough for one scan
 * inside another: when two are open, or when a setting under twice the number of cores leaves no thread, the next one still ends,
 * on the thread of its consumer.
 * <p>
 * <b>Why callers that run at the same time share the width (fork issue #962).</b> A caller that waits for its parallel work to end,
 * such as an aggregation, is one of the workers of it. With several of them, a full width each gives more runnable threads than cores:
 * each statement then needs more CPU time, and fewer of them finish. So each takes {@link #getScanWidth()} divided by the number of
 * such callers, at least itself, decided when the work starts (see {@link #share()}). The width does not change while the work runs: work that
 * starts alone keeps it all after others come, and work that starts beside others keeps its part after they end, so a long one can
 * then leave cores idle. A scan that hands out its rows is not counted and keeps the full width: its consumer can leave it open for any
 * time, with its producers parked, which costs no CPU.
 * <p>
 * <b>Why more callers than cores take turns (fork issue #962).</b> A share is at least the caller itself, so with more callers than
 * cores the width cannot make the runnable threads fit. So as many callers as there are cores hold a turn, and the others wait for
 * one. A caller hands its turn over between two batches of rows once it has had it for {@link #TURN_NANOS}, so a short statement
 * waits for turns, not for a long statement to end. The wait is bounded: a holder can depend on a waiter (a function that runs a
 * query on another thread and waits for it), so after {@link #MAX_WAIT_NANOS} a caller runs without a turn.
 * <p>
 * <b>Operator note: concurrency ceiling.</b> Each producer occupies its thread for the whole
 * bucket scan whenever its consumer is slower (the common case), so the number of concurrently
 * PROGRESSING parallel scans is roughly (pool threads / producers of one scan); further queries'
 * producers wait in the queue until threads free up - they are delayed, never deadlocked, since
 * every consumer drains independently of this pool. Producers of an abandoned (never drained nor
 * closed) ResultSet release their thread after an inactivity timeout. Size the pool with
 * {@code arcadedb.parallelScanProducerPoolThreads} if scan-heavy concurrency needs more headroom;
 * the setting is read ONCE at the pool's lazy initialization (first parallel scan in the JVM), so
 * changing it later has no effect until restart. The {@code pool=parallel_scan} queue-depth gauge
 * is the saturation signal to watch.
 * <p>
 * <b>"No JDK common ForkJoinPool" rule.</b> See the {@link QueryEngineManager} class javadoc;
 * blocking producer work belongs on its own dedicated pool, never on the common pool.
 *
 * @author Luca Garulli (l.garulli@arcadedata.com)
 */
public final class ParallelScanProducerPool extends DedicatedThreadPool {

  private static final class Holder {
    static final ParallelScanProducerPool INSTANCE = new ParallelScanProducerPool();
  }

  /**
   * Marker thread type for this pool's workers, so the planner can recognize (and refuse) a parallel scan
   * whose consumer would run ON a producer thread - the one shape that would break the pool's progress
   * guarantee (see class javadoc). Mirrors the {@code DatabaseAsyncExecutorImpl.AsyncThread} pattern.
   */
  public static final class ProducerThread extends Thread {
    private ProducerThread(final Runnable target, final String name) {
      super(target, name);
    }
  }

  /** The threads that are in a {@link Share} now. */
  private final AtomicInteger        sharingCallers = new AtomicInteger();
  private final ThreadLocal<Share>   sharing        = new ThreadLocal<>();
  private final Semaphore            turns          = new Semaphore(Math.max(1, autoSizeThreads(0)), true);
  private static final long          TURN_NANOS     = TimeUnit.MILLISECONDS.toNanos(20);
  private static final long          MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);

  /** The part of the width that one caller of blocking parallel work has, from {@link #share()} until it is closed. */
  public final class Share implements AutoCloseable {
    private final int     width;
    private final boolean counted;
    private boolean       hasTurn;
    private long          turnStart;

    private Share() {
      // A SHARE WITHIN A SHARE OF THE SAME THREAD IS NOT ANOTHER CALLER: THE OUTER ONE WAITS FOR IT
      counted = sharing.get() == null;
      final int callers;
      if (counted) {
        sharing.set(this);
        callers = sharingCallers.incrementAndGet();
      } else
        callers = sharingCallers.get();
      width = Math.max(1, getScanWidth() / Math.max(1, callers));
      // A POOL THREAD DOES THE WORK OF A CALLER THAT HAS ITS TURN ALREADY
      if (counted && !(Thread.currentThread() instanceof ProducerThread))
        takeTurn();
    }

    private void takeTurn() {
      try {
        hasTurn = turns.tryAcquire(MAX_WAIT_NANOS, TimeUnit.NANOSECONDS);
      } catch (final InterruptedException e) {
        // THE WORK ITSELF LOOKS AT THE FLAG AND ENDS THE STATEMENT
        Thread.currentThread().interrupt();
      }
      turnStart = System.nanoTime();
    }

    /** The most threads to use, the caller included. */
    public int width() {
      return width;
    }

    @Override
    public void close() {
      if (counted) {
        if (hasTurn)
          turns.release();
        sharing.remove();
        sharingCallers.decrementAndGet();
      }
    }
  }

  private ParallelScanProducerPool() {
    // 0 = auto-size to twice the available cores (with a floor of DEFAULT_THREADS_FLOOR cores). An explicit positive value
    // wins, so an operator can cap the pool on very high core-count machines where that many blocking
    // producers would be excessive. Negative values are coerced to auto for safety.
    //
    // The one pool here with an UNBOUNDED queue and NO caller-runs policy, which the base class treats as a pair
    // because a queue that never rejects has nothing to hand back: the deviation, and the #4948 self-deadlock that
    // forces it, are argued in the class javadoc above. Its PoolStats therefore report queueCapacityRemaining=-1 and
    // a caller-runs count that stays at zero for ever; queueDepth is this pool's saturation signal.
    super("ArcadeDB-ParallelScanProducer-", threads(GlobalConfiguration.PARALLEL_SCAN_PRODUCER_POOL_THREADS.getValueAsInteger()),
        UNBOUNDED_QUEUE, SaturationPolicy.NONE, ProducerThread::new, "Parallel-scan producer pool", null);
  }

  public static ParallelScanProducerPool getInstance() {
    return Holder.INSTANCE;
  }

  private static int threads(final int configured) {
    return configured > 0 ? configured : 2 * autoSizeThreads(0);
  }

  /** Counts the current thread as a caller of blocking parallel work until the result is closed, on the same thread. */
  public Share share() {
    return new Share();
  }

  /**
   * Called by a caller of blocking parallel work between two pieces of it: lets a waiting caller have its turn when this one has
   * had it long enough. Does nothing on a thread that holds no turn.
   */
  public void yieldTurn() {
    if (!turns.hasQueuedThreads())
      return;
    final Share share = sharing.get();
    if (share != null && share.hasTurn && System.nanoTime() - share.turnStart >= TURN_NANOS) {
      share.hasTurn = false;
      turns.release();
      share.takeTurn();
    }
  }

  /** How many threads are in a {@link #share()} now. */
  public int getSharingCallers() {
    return sharingCallers.get();
  }

  /**
   * The most producers of one scan: one for each core, so that a pool of the default size has threads left while it is open. A pool
   * that was set larger, for scans that wait for a disk, gives one scan half of its threads.
   */
  public int getScanWidth() {
    return Math.max(Math.min(getMaxParallelism(), autoSizeThreads(0)), getMaxParallelism() / 2);
  }
}

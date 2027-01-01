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
package com.arcadedb.index.vector;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.CommittedReadScope;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.engine.ComponentFile;
import com.arcadedb.engine.NodeLocalFiles;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.QueryEngineManager;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.utility.IntHashSet;
import com.arcadedb.utility.Pair;
import com.arcadedb.utility.VectorApiSupport;
import com.sun.management.OperatingSystemMXBean;
import io.github.jbellis.jvector.vector.VectorSimilarityFunction;
import io.github.jbellis.jvector.vector.types.VectorFloat;
import io.github.jbellis.jvector.vector.types.VectorTypeSupport;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Everything an {@link LSMVectorIndex} does with a {@link NativeVectorGraph} instead of its JVector graph (prototype).
 * <p>
 * The graph is loaded or built from the index's pages by {@code CREATE INDEX}, or else on first use. A committed put is inserted
 * before the index write lock is taken and before its id is published; a delete is applied only once the commit can no longer be
 * undone; a rollback deletes what its commit had inserted. The delta buffer stays empty. Commits are kept
 * out by the data file lock while the first graph is built.
 * <p>
 * A commit only notes the ids it deletes: taking a row out of the graph repairs the links around it, one row at a time and alone among
 * writes, which would keep every other commit waiting. A thread of its own does that; a search drops the ids that are not live meanwhile.
 * <p>
 * On a replicated database, the entries of other nodes reach the pages without any of that and without those locks: the index notes the
 * rows they change ({@link #arrived}, {@link #departed}), and {@link #absorb} brings the graph up to date once the entry is applied. A
 * row stays noted until the graph has it, and a search ranks the noted rows beside what the graph answers.
 * <p>
 * The graph is saved with commits kept out after a build, after a compaction, and at close, and beside the commits, on a thread of
 * its own, when many rows changed since.
 */
final class NativeGraphPath {
  /**
   * The codes of fewer than 16 bits take their center and scale once, from the first sample (32 and 16 bits keep the row itself, and take
   * nothing). At 8 bits every row brings its own range besides; at fewer bits vectors that do not differ give no spread, and most of the graph is then unreachable, without an error. So there is no graph, and
   * searches score every row, which costs little at this size, until this many vectors are apart from each other.
   */
  static final int MIN_DISTINCT = 256;
  /** Apart: a cosine distance above this, or for Euclidean a squared distance above this share of the squared lengths. */
  private static final float APART = 1e-4f;
  private static final int SAMPLE = 25_000;
  /**
   * A filter that lets no more rows pass has each of them compared by its code, which finds the nearest for certain. At 990,000 rows of 768
   * dimensions a filtered walk is as fast from 10,000 on, but still misses rows there.
   */
  private static final int COMPARED = 40_000;
  /** A place in the beam of a walk costs about as much as this many compared codes. */
  private static final int WALKED_PER_COMPARED = 16;
  static final String SNAPSHOT_EXTENSION = "." + NodeLocalFiles.NATIVE_GRAPH_EXTENSION;
  /** A save beside the commits begins when more rows changed since the last one than this, and than a tenth of the live rows. */
  private static final int    SAVE_AFTER = 10_000;
  /** Rows deleted and still in the graph: with more than this, and than a fifth of the live rows, a commit takes as many as it deletes out itself. */
  private static final int    MOST_DEAD = 10_000;
  private static final String SNAPSHOT_MARK_EXTENSION = ".mark";
  /** Id, bucket, and position. */
  private static final int SNAPSHOT_ROW_BYTES = Integer.BYTES + Integer.BYTES + Long.BYTES;

  private static final VectorTypeSupport vts = VectorApiSupport.jvectorProvider().getVectorTypeSupport();

  private static NativeVectorGraph.Provider provider;
  private static boolean                    providerResolved;

  private final    LSMVectorIndex             index;
  private final    NativeVectorGraph.Provider implementation;
  private volatile NativeVectorGraph          graph;
  private volatile boolean                    closed;
  private volatile long                       buildMillis;
  private volatile int                        builds;
  private volatile int                        loads;
  private volatile int                        saves;
  private volatile long                       loadMillis;
  private volatile int                        readers;
  private volatile long                       inserted;
  private volatile long                       deleted;
  private volatile long                       relinked;
  // the filtered searches, by what answered them
  private final    LongAdder                  compared = new LongAdder();
  private final    LongAdder                  walked   = new LongAdder();
  private final    LongAdder                  scored   = new LongAdder();
  /** Stored vectors that searches have read. */
  private final    LongAdder                  storedReads = new LongAdder();
  /** Live ids the graph does not hold: unreadable or unscorable. */
  private final    Set<Integer>               absent  = ConcurrentHashMap.newKeySet();
  private volatile boolean stale;// a saved graph that must not be taken: a read-only handle cannot delete it, or it did not fit
  /** Vectors apart from each other, at most {@link #MIN_DISTINCT}; their number is read without the lock. */
  private final List<float[]> apart = new CopyOnWriteArrayList<>();
  private volatile boolean    rowsRead;
  /** One thread at a time reads the rows for them; writers offer theirs meanwhile. */
  private final Object        rowReading = new Object();
  /** A query's timeout stopped a build once: the next one is not bound to a deadline, or there would never be a graph. */
  private volatile boolean    stoppedByDeadline;
  /** The value of the setting that the library knows; it is the same for all indexes. */
  private static volatile long limitTold = -1;
  /** After no memory for a row, how long until such rows are tried again. */
  static volatile long        roomAgainNanos = TimeUnit.SECONDS.toNanos(10);
  /** While not 0, the graph had no memory for a row, and the rows of {@link #unread} are not tried again before this {@link System#nanoTime}. */
  private volatile long       noRoomUntil;
  /** The live rows when there was no memory for the graph: no build until there are fewer, or a REBUILD. */
  private volatile long       noRoomRows = Long.MAX_VALUE;
  /** A temporary second graph can exhaust the process-wide budget while a different index first opens. */
  private static final AtomicLong replacementsReleased = new AtomicLong();
  private volatile long blockedAt;
  private int                 noRoom;
  /** The rows changed, and other changes of the graph, ever; how many of them the saved file has, and how many a save began with. */
  private final    AtomicLong                 changes = new AtomicLong();
  private volatile long                       savedChanges;
  private volatile long                       triedChanges;
  /** Center of the sample used by the spherical quantizer. Empty at 8 bits. Replaced with the graph under the build lock. */
  private volatile double[]                   trained = new double[0];
  private volatile long                       checkedChanges;
  private volatile long                       retryAfter;
  /** A jump may exceed the old quantizer's range before even one new row can be inserted. */
  private volatile boolean                    failedInsert;
  private volatile long                       driftChecks;
  private volatile long                       retrained;
  /** Only the build lock holder and its fill workers see this flag. A flush can ask the automatic build to give way. */
  private volatile boolean                    automatic;
  private volatile boolean                    flushing;
  /** Held while the saved files are replaced, and for {@link #beside} and {@link #saver}. */
  private final    Object                     files   = new Object();
  /** The save beside the commits whose file is still wanted. */
  private          NativeVectorGraph.Save     beside;
  private volatile Thread                     saver;
  /** Deleted, and not yet taken out of the graph. */
  private final    Queue<Integer>             dead      = new ConcurrentLinkedQueue<>();
  /**
   * Shared by the threads that take an id from {@link #dead} and out of the graph; whoever has it alone sees each id in one of the two or in
   * neither. Fair: a save waits for one row of each thread, not for all of them.
   */
  private final    ReadWriteLock              sweeping  = new ReentrantReadWriteLock(true);
  private final    AtomicInteger              deadCount = new AtomicInteger();
  private final    ThreadPoolExecutor         sweeper;
  /** Rows that replicated entries made live, and deleted, and the graph has not taken yet. Added under the index write lock. */
  private final    Queue<Integer>             arrived   = new ConcurrentLinkedQueue<>();
  private final    Queue<Integer>             departed  = new ConcurrentLinkedQueue<>();
  /** Rows of {@link #arrived} whose vector could not be read: searches still rank them, and every search has them tried again. */
  private final    Set<Integer>               unread    = ConcurrentHashMap.newKeySet();
  /**
   * Held while noted rows are taken in, and while they must wait: from the list of live rows of a build or a load to its publication, and
   * while a save takes its row table.
   */
  private final    ReentrantLock              absorbing = new ReentrantLock();
  /** Rows read and inserted at a time, so that their vectors are not all in memory at once. */
  private static final int                    ABSORBED_AT_ONCE = 1024;

  NativeGraphPath(final LSMVectorIndex index, final NativeVectorGraph.Provider implementation) {
    this.index = index;
    this.implementation = implementation;
    this.sweeper = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), task -> {
      final Thread thread = new Thread(task, "ArcadeDB-NativeGraphUpkeep-" + index.getName());
      thread.setDaemon(true);
      return thread;
    }, new ThreadPoolExecutor.DiscardPolicy());
    sweeper.allowCoreThreadTimeOut(true);
  }

  /**
   * The provider of {@code name}, or null when it cannot run here: the index then keeps its JVector graph. Resolved once per
   * process, so a missing library is reported once.
   */
  static synchronized NativeVectorGraph.Provider provider(final String name) {
    if (!providerResolved) {
      providerResolved = true;
      String reason = "no implementation is on the classpath";
      if (Runtime.version().feature() < 22)
        reason = "it needs Java 22 or later";
      else
        try {
          for (final NativeVectorGraph.Provider candidate : ServiceLoader.load(NativeVectorGraph.Provider.class,
              NativeGraphPath.class.getClassLoader()))
            if (candidate.name().equals(name))
              provider = candidate;
        } catch (final Throwable t) {
          Throwable cause = t;
          while (cause.getCause() != null)
            cause = cause.getCause();
          reason = cause.toString();
        }
      if (provider == null)
        LogManager.instance().log(NativeGraphPath.class, Level.WARNING,
            "Vector graph implementation '%s' is not available (%s): using JVector for the indexes that ask for it", name, reason);
    }
    return provider;
  }

  static synchronized void forgetProviderForTest() {
    provider = null;
    providerResolved = false;
    limitTold = -1;
  }

  boolean isBuilt() {
    return graph != null;
  }

  boolean isSaved() {
    return Files.exists(snapshotFile());
  }

  // ---------------------------------------------------------------- what the codes can be trained on

  /** Whether writes still have to show their vectors while there is no graph. */
  boolean wantsTrainingVectors() {
    return graph == null && apart.size() < MIN_DISTINCT;
  }

  /** Keeps {@code vector} when it is apart from every one kept, up to {@link #MIN_DISTINCT}. */
  void offerTrainingVector(final float[] vector) {
    if (apart.size() >= MIN_DISTINCT || index.isUnscorable(vector))
      return;
    final float[] candidate = vector.clone();
    if (index.getMetadata().similarityFunction == VectorSimilarityFunction.COSINE)
      normalize(candidate);
    synchronized (apart) {
      if (apart.size() < MIN_DISTINCT && apartFrom(candidate, apart))
        apart.add(candidate);
    }
  }

  private static boolean apartFrom(final float[] candidate, final List<float[]> others) {
    for (final float[] kept : others) {
      double distance = 0, lengths = 0;
      for (int i = 0; i < candidate.length; i++) {
        final double d = (double) candidate[i] - kept[i];
        distance += d * d;
        lengths += (double) candidate[i] * candidate[i] + (double) kept[i] * kept[i];
      }
      if (distance <= APART * lengths)
        return false;
    }
    return true;
  }

  private static void normalize(final float[] v) {
    double sum = 0;
    for (final float x : v)
      sum += (double) x * x;
    final float by = (float) (1 / Math.sqrt(sum));
    for (int i = 0; i < v.length; i++)
      v[i] *= by;
  }

  /**
   * True once {@link #MIN_DISTINCT} vectors apart from each other were seen. The rows that are there are read once, until there are
   * enough; after that, writes show theirs ({@link #offerTrainingVector}), before they publish them, so none is missed.
   */
  private boolean enoughToTrain(final WorkGuard guard) {
    if (apart.size() >= MIN_DISTINCT)
      return true;
    if (!rowsRead)
      synchronized (rowReading) {
        if (!rowsRead) {
          boolean all = true;
          try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
            for (final int id : index.vectorIndex().getAllVectorIds().toArray()) {
              guard.check();
              final float[] v = index.readPersistedVectorArray(id);
              if (v != null)
                offerTrainingVector(v);
              else
                all = false;
              if (apart.size() >= MIN_DISTINCT)
                break;
            }
          }
          // a row not read, under a compaction for one, is read again next time
          rowsRead = all;
        }
      }
    return apart.size() >= MIN_DISTINCT;
  }

  // ---------------------------------------------------------------- writes

  /**
   * Without the index write lock, BEFORE the id is published in the locations: a search drops an id it has no location for,
   * so the graph is the one place a search looks, and it holds a row by the time the row can be seen. The commit's data file
   * lock keeps builds, saves, and compactions out until the publication.
   */
  void insert(final int id, final float[] vector) {
    final NativeVectorGraph current = graph;
    if (current == null)
      return;
    try {
      if (index.isUnscorable(vector))
        absent.add(id);
      else {
        limitMemory();
        current.insert(id, vector);
      }
      changes.incrementAndGet();
    } catch (final NativeVectorGraph.NoRoomException e) {
      leaveOut(id, e);
    } catch (final RuntimeException e) {
      discard(current, "insert", e);
    }
  }

  /** A row the graph has no memory for. The graph goes on without it, and searches rank the row by its vector, as one that could not be read. */
  private void leaveOut(final int id, final NativeVectorGraph.NoRoomException cause) {
    // not in a save's table of the rows that the graph has; one that was tried again and is still left out changes nothing
    if (absent.add(id))
      changes.incrementAndGet();
    unread.add(id);
    waitForRoom(cause.getMessage());
  }

  private synchronized void waitForRoom(final String cause) {
    if (noRoomUntil == 0) {
      noRoom++;
      LogManager.instance().log(this, Level.WARNING,
          "There is no memory for more rows in the native graph of index '%s' (%s): searches compare each of the rows it lacks, and get slower with their number. Raise %s, or use fewer bits per dimension",
          index.getName(), cause, GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.getKey());
    }
    // never 0
    noRoomUntil = System.nanoTime() + roomAgainNanos | 1;
  }

  /** Has the rows that could not be read, or that there was no memory for, tried again, once each. */
  private void retryUnread() {
    limitMemory();
    int before;
    do {
      before = unread.size();
      // with no room the last time, a few of them show whether there is some now
      final int most = noRoomUntil == 0 ? Integer.MAX_VALUE : ABSORBED_AT_ONCE;
      // the vector of a row whose commit has not ended yet is not to be read
      if (!index.tryWithCommitsKeptOut(1000, () -> {
        for (final int id : unread.stream().limit(most).toList()) {
          arrived.add(id);
          unread.remove(id);
        }
      }))
        return;
      absorb();
    } while (noRoomUntil != 0 && unreadDue() && unread.size() < before);
    synchronized (this) {
      if (unread.isEmpty() && !hasNotedRows())
        noRoomUntil = 0;
    }
  }

  /** Whether rows that the graph lacks are to be tried again. */
  private boolean unreadDue() {
    final long until = noRoomUntil;
    return !unread.isEmpty() && (until == 0 || System.nanoTime() - until > 0);
  }

  /**
   * {@link #insert} for every row of a commit; a null vector is left out. The rows go in side by side, as in a build. The calling thread
   * works too and waits only for helpers that have begun, so a commit never depends on a free worker.
   */
  void insertAll(final int[] ids, final float[][] vectors) {
    final AtomicInteger next = new AtomicInteger();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Runnable work = () -> {
      try {
        for (int i = next.getAndIncrement(); i < ids.length && failure.get() == null; i = next.getAndIncrement())
          if (vectors[i] != null)
            insert(ids[i], vectors[i]);
      } catch (final Throwable e) {
        failure.compareAndSet(null, e);
      }
    };
    // an insert takes far longer than handing it over, so two rows are worth a thread
    together(ids.length / 2, work);
    saveWhenDue();
    if (failure.get() instanceof RuntimeException e)
      throw e;
    if (failure.get() instanceof Error e)
      throw e;
  }

  /** Runs {@code work}, which must not throw, on this thread and on others of the query pool that are free, at most {@code most} in all. */
  private void together(final int most, final Runnable work) {
    final QueryEngineManager pool = QueryEngineManager.getInstance();
    final List<Future<?>> helpers = new ArrayList<>();
    final Phaser running = new Phaser(1);
    try {
      for (int i = Math.min(threads(), most) - 1; i > 0; i--)
        helpers.add(pool.getExecutorService().submit(() -> {
          // negative: the commit went on without this one
          if (running.register() >= 0)
            try {
              work.run();
            } finally {
              running.arriveAndDeregister();
            }
        }));
    } catch (final RejectedExecutionException e) {
      // the pool is closing: the calling thread does the rest
    } finally {
      // also when there was no memory for another helper: those that run already must not outlive this call
      try {
        work.run();
      } finally {
        running.arriveAndDeregister();
        // a helper still in the queue would keep what the work holds until a worker takes it
        pool.dropQueuedTasks(helpers);
        running.awaitAdvance(0);
      }
    }
  }

  private int threads() {
    final int threads = index.getDatabase().getConfiguration().getValueAsInteger(GlobalConfiguration.VECTOR_INDEX_GRAPH_BUILD_PARALLELISM);
    return threads > 0 ? threads : Runtime.getRuntime().availableProcessors();
  }

  /** The ids are not in the locations any more, or never were. */
  void delete(final int[] ids, final int count) {
    if (graph == null)
      return;
    for (int i = 0; i < count; i++) {
      absent.remove(ids[i]);
      unread.remove(ids[i]);
    }
    bury(ids, count);
    changes.addAndGet(count);
    final int most = Math.max(MOST_DEAD, index.vectorIndex().size() / 5);
    takeOut(Math.min(count, deadCount.get() - most));
    saveWhenDue();
  }

  private void bury(final int[] ids, final int count) {
    for (int i = 0; i < count; i++) {
      deadCount.incrementAndGet();
      dead.add(ids[i]);
    }
    if (count > 0)
      sweepLater();
  }

  /** Refused when a sweep waits already: that one begins after this and sees everything there is now. */
  private void sweepLater() {
    sweeper.execute(() -> {
      if (hasNotedRows() || unreadDue()) {
        DatabaseContext.INSTANCE.init(index.getDatabase());
        if (unreadDue())
          retryUnread();
        absorb();
      }
      while (takeOutOne())
        // between the deletes too, each of which takes long
        if (hasNotedRows()) {
          DatabaseContext.INSTANCE.init(index.getDatabase());
          absorb();
        }
    });
  }

  /** Takes every deleted row out of the graph; when it returns, no other thread is at one that was deleted before. */
  void takeOutDead() {
    takeOut(deadCount.get());
    while (takeOutOne())
      ;
    // other threads may be at the last ones
    sweeping.writeLock().lock();
    sweeping.writeLock().unlock();
  }

  /** Takes out as many as there are now, while commits may add others. */
  void takeOutDeadOfNow() {
    // Compaction has set its flag. Let the automatic build give way BEFORE opening a replication recording session.
    if (automatic)
      index.underGraphBuildLock(WorkGuard.forCommandDeadline(null), () -> { });
    for (int i = deadCount.get(); i > 0 && takeOutOne(); i--)
      ;
  }

  /** A delete that failed, and the graph it failed in. */
  private record Failed(NativeVectorGraph graph, Throwable cause) {
  }

  /** Takes out {@code most} at most, on several threads. */
  private void takeOut(final int most) {
    if (most <= 0)
      return;
    final AtomicInteger left = new AtomicInteger(most);
    final AtomicReference<Failed> failed = new AtomicReference<>();
    together(most / 2, () -> {
      while (failed.get() == null && left.getAndDecrement() > 0 && takeOutOne(failed))
        ;
    });
    // not by a helper: it would wait for a lock that this thread may hold
    settle(failed.get());
  }

  private boolean takeOutOne() {
    final AtomicReference<Failed> failed = new AtomicReference<>();
    final boolean took = takeOutOne(failed);
    settle(failed.get());
    return took;
  }

  private void settle(final Failed failed) {
    // a graph that was replaced or closed meanwhile has failed at nothing
    if (failed != null && graph == failed.graph())
      discard(failed.graph(), "delete", failed.cause());
    if (failed != null && failed.cause() instanceof Error e)
      throw e;
  }

  private boolean takeOutOne(final AtomicReference<Failed> failed) {
    sweeping.readLock().lock();
    try {
      final Integer id = dead.poll();
      if (id == null)
        return false;
      final NativeVectorGraph current = graph;
      try {
        if (current != null)
          current.delete(id);
      } catch (final Throwable e) {
        // the row may still be in the graph, and nothing would take it out any more
        // of several, an error, which the caller gets
        failed.accumulateAndGet(new Failed(current, e),
            (first, other) -> first == null || other.cause() instanceof Error && !(first.cause() instanceof Error) ? other : first);
      } finally {
        deadCount.decrementAndGet();
      }
      return true;
    } finally {
      sweeping.readLock().unlock();
    }
  }

  /** Under the index write lock and the data file lock, while a compaction renumbers: the new id of {@code oldIds[i]} is i. */
  void renumber(final int[] oldIds) {
    // never waited for under the index write lock: an absorber mid-way holds old ids, so the graph goes and is built anew
    if (!absorbing.tryLock()) {
      final NativeVectorGraph busy = graph;
      arrived.clear();
      departed.clear();
      unread.clear();
      if (busy != null)
        discard(busy, "remap", new IllegalStateException("rows of other nodes were being taken in"));
      return;
    }
    try {
      renumberHeld(oldIds);
    } finally {
      absorbing.unlock();
    }
  }

  private void renumberHeld(final int[] oldIds) {
    arrived.addAll(unread);
    unread.clear();
    for (Integer id = departed.poll(); id != null; id = departed.poll()) {
      deadCount.incrementAndGet();
      dead.add(id);
    }
    // their ids are about to be given to other rows
    takeOutDead();
    for (int i = arrived.size(); i > 0; i--) {
      final int renamed = Arrays.binarySearch(oldIds, arrived.poll());
      if (renamed >= 0)
        arrived.add(renamed);
    }
    final NativeVectorGraph current = graph;
    if (current == null)
      return;
    final long[] from = new long[oldIds.length];
    final long[] to = new long[oldIds.length];
    for (int i = 0; i < oldIds.length; i++) {
      from[i] = oldIds[i];
      to[i] = i;
    }
    try {
      current.remap(from, to);
      if (!absent.isEmpty()) {
        final List<Integer> renamed = new ArrayList<>();
        for (int i = 0; i < oldIds.length; i++)
          if (absent.contains(oldIds[i]))
            renamed.add(i);
        absent.clear();
        absent.addAll(renamed);
      }
      changes.incrementAndGet();
    } catch (final RuntimeException e) {
      discard(current, "remap", e);
    }
  }

  private synchronized void noRoom(final NativeVectorGraph.NoRoomException cause) {
    // a real drop, not one delete, before the whole graph is tried again
    final long rows = index.vectorIndex().size();
    noRoomRows = Math.max(1, rows - rows / 10);
    noRoom++;
    LogManager.instance().log(this, Level.SEVERE,
        "There is no memory for the native graph of index '%s' (%s): searches score every row until it has fewer than %d rows or is rebuilt",
        index.getName(), cause.getMessage(), noRoomRows);
  }

  /** A graph that failed is never used again: the next search builds another from the pages. A commit does not fail on it. */
  private synchronized void discard(final NativeVectorGraph failed, final String operation, final Throwable cause) {
    LogManager.instance().log(this, Level.SEVERE, "The %s in the native graph of index '%s' failed: the graph is dropped",
        cause, operation, index.getName());
    if (graph == failed) {
      failedInsert = trained.length > 0 && "insert".equals(operation);
      graph = null;
      stopSaveBeside();
      failed.close();
      // whatever was wrong with it must not come back from the file
      if (index.getDatabase().getMode() == ComponentFile.MODE.READ_WRITE)
        deleteSnapshot(index.getDatabase(), index.getName());
      else
        stale = true;
    }
  }

  // ---------------------------------------------------------------- rows of other nodes

  private boolean hasNotedRows() {
    return !arrived.isEmpty() || !departed.isEmpty();
  }

  /**
   * Lets the thread of the deletes take the noted rows in: called when an entry is applied, and after whatever kept that thread from it.
   * Not done by the applying thread, which every database of the server waits for.
   */
  void takeInLater() {
    if (hasNotedRows() || unreadDue())
      sweepLater();
  }

  /**
   * Under the index write lock, after the locations have it. Also for a row whose delete was taken back: the graph may have lost it, or
   * never got it, while it was not live. One it still has is ignored.
   */
  void arrived(final int id) {
    arrived.add(id);
  }

  /** Under the index write lock, after the locations dropped it. */
  void departed(final int id) {
    departed.add(id);
  }

  /**
   * Brings the graph up to date with the noted rows. Never waits for a build, a save, or a schema change that holds what it needs, and
   * never fails: the rows stay noted then, and the next call takes them.
   */
  private void absorb() {
    try {
      if (!(index.getDatabase().getEmbedded() instanceof final LocalDatabase database))
        return;
      while (!closed && hasNotedRows()) {
        final boolean[] taken = new boolean[1];
        database.tryExecuteInReadLock(() -> {
          if (absorbing.tryLock())
            try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
              takeIn();
              taken[0] = true;
            } finally {
              absorbing.unlock();
            }
        });
        if (!taken[0])
          return;
      }
    } catch (final RuntimeException e) {
      LogManager.instance().log(this, Level.WARNING, "The native graph of index '%s' did not take in replicated rows: %s", e,
          index.getName(), e.toString());
    }
  }

  /**
   * Under {@link #absorbing}. Takes in every noted delete and a part of the new rows, so that the locks are free in between. A row leaves
   * its queue only after the graph has it, so a search finds it in one of the two. Which of a new row's insert and delete was noted first
   * does not matter: one that is not live is not read, and so not inserted.
   */
  private void takeIn() {
    final int[] gone = firstOf(departed, Integer.MAX_VALUE);
    delete(gone, gone.length);
    drop(departed, gone.length);
    // empty when a compaction renumbered meanwhile: it dropped the graph too, and the next build reads every row
    final int[] ids = firstOf(arrived, ABSORBED_AT_ONCE);
    if (ids.length == 0)
      return;
    if (graph == null)
      // the next build or load reads it from the pages; only what the codes can be trained on is kept
      for (int i = 0; i < ids.length && wantsTrainingVectors(); i++) {
        final float[] v = index.readPersistedVectorArray(ids[i]);
        if (v != null)
          offerTrainingVector(v);
      }
    else {
      takeOutDeadOf(ids);
      final VectorLocationIndex locations = index.vectorIndex();
      final float[][] vectors = new float[ids.length][];
      for (int i = 0; i < ids.length; i++) {
        try {
          vectors[i] = index.readPersistedVectorOrFail(ids[i], null, null);
        } catch (final RuntimeException e) {
          if (locations.getRid(ids[i]) != null)
            unread.add(ids[i]);
        }
        if (vectors[i] == null && locations.getRid(ids[i]) != null)
          // a save leaves it out
          absent.add(ids[i]);
      }
      insertAll(ids, vectors);
      for (int i = 0; i < ids.length; i++)
        if (vectors[i] != null) {
          if (!unread.contains(ids[i]))
            absent.remove(ids[i]);
          // deleted while it was inserted
          if (locations.getRid(ids[i]) == null)
            delete(new int[] { ids[i] }, 1);
        }
    }
    drop(arrived, ids.length);
  }

  private static void drop(final Queue<Integer> queue, final int count) {
    for (int i = 0; i < count; i++)
      queue.poll();
  }

  /** The rows of other nodes that the graph may lack. Twice the unread ones: they go back and forth between the two. */
  private int[] noted() {
    return Stream.of(unread, arrived, unread).flatMap(Collection::stream).mapToInt(Integer::intValue).toArray();
  }

  /** The pending deletes, when one of them is of an id that is live again: only then do they have to come before the insert. */
  private void takeOutDeadOf(final int[] ids) {
    final boolean live;
    // others take one out of the queue and out of the graph under the shared lock
    sweeping.writeLock().lock();
    try {
      if (dead.isEmpty())
        return;
      final IntHashSet inserted = new IntHashSet(ids.length * 2);
      for (final int id : ids)
        inserted.add(id);
      live = dead.stream().anyMatch(inserted::contains);
    } finally {
      sweeping.writeLock().unlock();
    }
    if (live)
      takeOutDead();
  }

  private static int[] firstOf(final Queue<Integer> queue, final int most) {
    return queue.stream().limit(most).mapToInt(Integer::intValue).toArray();
  }

  // ---------------------------------------------------------------- build

  /** Builds the graph from the pages unless it is there, or its vectors do not differ enough to train the codes on. */
  void ensureBuilt(final WorkGuard guard) {
    if (graph != null || closed)
      return;
    index.vectorIndex();
    index.deriveDimensionsFromData();
    if (index.getMetadata().dimensions < 1 || blockedForMemory())
      return;
    // still stopped by a cancel of the statement
    final WorkGuard bound = stoppedByDeadline ? WorkGuard.forDeadline("the build of the native graph", Long.MAX_VALUE) : guard;
    try {
      // a saved graph was trained when it was built
      if ((stale || !Files.exists(snapshotFile())) && !enoughToTrain(bound))
        return;
      index.underNativeBuildLocks(bound, () -> {
        if (graph == null && !closed && !blockedForMemory()) {
          blockedAt = replacementsReleased.get();
          build(true, bound);
        }
      });
    } catch (final TimeoutException e) {
      stoppedByDeadline = true;
      throw e;
    } finally {
      takeInLater();
    }
  }

  private boolean blockedForMemory() {
    return index.vectorIndex().size() >= noRoomRows && blockedAt == replacementsReleased.get();
  }

  /**
   * Builds a new graph from the pages beside the one that answers, and takes its place ({@code REBUILD INDEX}). Commits go on
   * while it is built, into the old graph, and are kept out only while the new one catches up with them.
   */
  void rebuild(final WorkGuard guard) {
    if (closed)
      return;
    index.vectorIndex();
    index.deriveDimensionsFromData();
    if (index.getMetadata().dimensions < 1 || !enoughToTrain(guard))
      return;
    noRoomRows = Long.MAX_VALUE;
    replace(guard, false);
  }

  private void replace(final WorkGuard guard, final boolean retrain) {
    index.underGraphBuildLock(guard, () -> {
      if (closed)
        return;
      automatic = retrain;
      try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
        if (automatic && index.isCompacting())
          throw new TimeoutException("The graph is being compacted");
        final long start = System.currentTimeMillis();
        // Taken with commits kept out: an id that is published and not committed yet would be read with its row's old vector, and
        // then counted as held. No compaction renames ids while the graph build lock is held
        final int[][] taken = new int[1][];
        final ByteBuffer[] table = new ByteBuffer[1];
        index.withCommitsKeptOut(() -> {
          final WorkGuard bound = commitGuard(guard);
          table[0] = rowTable(index.idsOfWholeEntries(bound), Set.of(), bound);
          // not one that a replicated entry deleted in between: the table would not say that the graph has it
          taken[0] = idsOf(table[0], bound);
        });
        final int[] ids = taken[0];
        final ByteBuffer rows = table[0];
        final Made made;
        try {
          made = make(ids, guard);
        } catch (final NativeVectorGraph.NoRoomException e) {
          if (graph == null)
            noRoom(e);
          else
            noRoom++;
          throw e;
        }
        if (made == null)
          return;
        boolean done = false;
        try {
          // Repair the replacement before taking the commit lock. Catch-up inserts link themselves.
          if (automatic)
            relinked += made.graph().relink();
          final Set<Integer> unread = ConcurrentHashMap.newKeySet();
          unread.addAll(made.filled().unreadable());
          final Queue<ByteBuffer> added = new java.util.ArrayDeque<>();
          if (automatic)
            fillNewRows(made.graph(), ids, added, unread, guard);
          index.withCommitsKeptOut(() -> {
            final WorkGuard bound = commitGuard(guard);
            // rows of other nodes wait from the list of live rows to the publication, so that the new graph gets them
            if (automatic) {
              try {
                if (!absorbing.tryLock(bound.millisToDeadline() / 2, TimeUnit.MILLISECONDS))
                  throw new TimeoutException("The graph is taking in replicated rows");
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TimeoutException("Interrupted waiting for replicated rows");
              }
            } else
              absorbing.lock();
            try {
              if (graph == null)
                // as in a build
                takeOutDead();
              final CaughtUp caught = catchUp(made.graph(), rows.flip(), added, index.idsOfWholeEntries(bound), unread, bound);
              bound.check();
              done(made, ids.length, unread, caught, start);
            } finally {
              absorbing.unlock();
            }
          });
          done = true;
        } finally {
          if (!done && made.graph() != graph)
            made.graph().close();
          if (automatic)
            replacementsReleased.incrementAndGet();
        }
      } finally {
        automatic = false;
      }
    });
    takeInLater();
  }

  /** Leave at least half the commit wait budget for writers when the background build catches up. */
  private WorkGuard commitGuard(final WorkGuard guard) {
    if (!automatic)
      return guard;
    final long timeout = index.getDatabase().getConfiguration().getValueAsLong(GlobalConfiguration.COMMIT_LOCK_TIMEOUT);
    return WorkGuard.forDeadline("automatic native graph catch-up", System.currentTimeMillis() + Math.max(1, timeout / 2));
  }

  /**
   * A long build can accumulate more inserts than will fit in the final commit pause. Take successive snapshots of just the
   * new ids, then read and insert beside the commits. Each table extends the previous one in id order (the build lock excludes
   * renumbering). The final pass still checks every id and RID, including those deleted or changed since each snapshot.
   */
  private void fillNewRows(final NativeVectorGraph target, final int[] original, final Queue<ByteBuffer> added,
      final Set<Integer> unread, final WorkGuard guard) {
    int last = original.length == 0 ? -1 : original[original.length - 1];
    for (int round = 0; round < 4 && (long) index.highestVectorId() - last >= 64; round++) {
      final int after = last;
      final ByteBuffer[] table = new ByteBuffer[1];
      index.withCommitsKeptOut(() -> {
        final WorkGuard bound = commitGuard(guard);
        final int[] live = index.idsOfWholeEntries(bound);
        final int position = Arrays.binarySearch(live, after);
        final int first = position < 0 ? -position - 1 : position + 1;
        table[0] = rowTable(Arrays.copyOfRange(live, first, live.length), Set.of(), bound);
      });
      final int[] ids = idsOf(table[0], guard);
      if (ids.length == 0)
        return;
      unread.addAll(fill(target, ids, null, guard).unreadable());
      added.add(table[0].flip());
      last = ids[ids.length - 1];
    }
  }

  /**
   * The saved graph brought up to date, or a new one from the pages. Runs with the commits of the index kept out. What is read is
   * the committed state, not what a caller's transaction has written.
   */
  private void build(final boolean mayLoad, final WorkGuard guard) {
    // rows of other nodes wait from the list of live rows to the publication: a replicated apply does not take the commits' locks
    absorbing.lock();
    try {
      buildFromPages(mayLoad, guard);
    } finally {
      absorbing.unlock();
    }
  }

  private void buildFromPages(final boolean mayLoad, final WorkGuard guard) {
    final long start = System.currentTimeMillis();
    // of a graph that is gone, whose ids a compaction may have given to other rows
    takeOutDead();
    try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
      final int[] ids = index.idsOfWholeEntries(guard);
      if (mayLoad && load(ids, start, guard))
        return;
      // a file that could not be used was not counted on above; a load that a close cut short is not made up for by a build
      if (closed || !enoughToTrain(guard))
        return;
      try {
        final Made made = make(ids, guard);
        if (made != null)
          try {
            final Set<Integer> unread = ConcurrentHashMap.newKeySet();
            unread.addAll(made.filled().unreadable());
            done(made, ids.length, unread, null, start);
          } finally {
            if (made.graph() != graph)
              made.graph().close();
          }
      } catch (final NativeVectorGraph.NoRoomException e) {
        noRoom(e);
      }
    }
  }

  private record Made(NativeVectorGraph graph, Filled filled, double[] center) {
  }

  /** A new graph holding the rows of {@code ids}, not yet published; null when no vector of them can be read. */
  private Made make(final int[] ids, final WorkGuard guard) {
      // training rows spread over the whole index, not its first rows
      final int wanted = Math.min(SAMPLE, ids.length);
      // each vector once, so that a great many of one kind do not narrow the spread; the ones known to differ are part of it
      final Set<FloatBuffer> once = new LinkedHashSet<>();
      for (int i = 0; i < wanted; i++) {
        final float[] v = readForBuild(ids[(int) ((long) i * ids.length / wanted)], null, null);
        if (v != null)
          once.add(FloatBuffer.wrap(v));
      }
      if (once.isEmpty())
        return null;
      // A replacement needs the live distribution. The first distinct rows may all be gone by now.
      if (!automatic && !failedInsert)
        synchronized (apart) {
          for (final float[] v : apart)
            once.add(FloatBuffer.wrap(v));
        }
      final Distribution distribution = spherical() ? distribution(once) : null;
      // Confirm on the actual training sample: deduplication can weight clusters differently at different sample sizes.
      if (automatic && (!distribution.farFrom(trained) || !enoughSpread(once, distribution.center())))
        return null;
      final double[] center = distribution == null ? new double[0] : distribution.center();
      final List<float[]> sample = new ArrayList<>(once.size());
      for (final FloatBuffer v : once)
        sample.add(v.array());
      once.clear();

      final var metadata = index.getMetadata();
      limitMemory();
      final NativeVectorGraph built = implementation.create(distance(), degree(), metadata.maxConnections, metadata.beamWidth,
          metadata.alphaDiversityRelaxation, metadata.graphCodeBits, sample.toArray(float[][]::new), ids.length);
      sample.clear();
      boolean done = false;
      try {
        final Made made = new Made(built, fill(built, ids, null, guard), center);
        done = true;
        return made;
      } finally {
        if (!done) {
          built.close();
          if (automatic)
            replacementsReleased.incrementAndGet();
        }
      }
  }

  /** Tells the library how much memory the graphs may take, when the setting has changed. */
  private void limitMemory() {
    final long configured = Math.max(0, GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.getValueAsLong());
    if (configured != limitTold)
      tellLimit(implementation, configured);
  }

  private static synchronized void tellLimit(final NativeVectorGraph.Provider implementation, final long configured) {
    implementation.limit(configured > 0 ? Math.multiplyExact(configured, 1024L * 1024) : defaultLimit(
        ((OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize(), Runtime.getRuntime().maxMemory()));
    // only now: who sees it goes on to ask for memory
    limitTold = configured;
  }

  /**
   * Half of what the heap leaves of the machine's, or the container's, memory: the other half is for the file cache and the JVM's own. A
   * tenth of all where the heap leaves next to nothing.
   */
  static long defaultLimit(final long memory, final long heap) {
    return Math.max((memory - heap) / 2, memory / 10);
  }

  /** Publishes a graph just built and saves it. Commits are kept out. {@code caught}: with what came meanwhile, or null. */
  private void done(final Made made, final int rows, final Set<Integer> unread, final CaughtUp caught, final long start) {
    final NativeVectorGraph built = made.graph();
    if (!automatic)
      relinked += built.relink();
    if (!publish(built, rows + 1L, unread, caught, made.center()))
      return;
    buildMillis = System.currentTimeMillis() - start;
    readers = made.filled().readers();
    builds++;
    LogManager.instance().log(this, Level.INFO,
        "Built the native graph of index '%s' from its pages: %d rows (%d unreadable) in %d ms, reading on %d thread(s)",
        index.getName(), rows, unread.size(), buildMillis, readers);
    if (!automatic)
      write();
  }

  private NativeVectorGraph.Distance distance() {
    return switch (index.getMetadata().similarityFunction) {
      case COSINE -> NativeVectorGraph.Distance.COSINE;
      case DOT_PRODUCT -> NativeVectorGraph.Distance.DOT_PRODUCT;
      case EUCLIDEAN -> NativeVectorGraph.Distance.EUCLIDEAN;
    };
  }

  private int degree() {
    return Math.max(1, index.getMetadata().maxConnections * 7 / 8);
  }

  /**
   * Puts {@code next} in place, which still holds the deleted rows of {@code caught} and has no memory for others of it; false when a close
   * or a drop came meanwhile.
   */
  private boolean publish(final NativeVectorGraph next, final long changed, final Set<Integer> unread, final CaughtUp caught,
      final double[] center) {
    final NativeVectorGraph old;
    synchronized (this) {
      if (closed) {
        next.close();
        return false;
      }
      // A search asks for them after it has seen which graph there is: those the new one lacks are noted before it can be seen, and those
      // the old one lacks stay noted until it is gone
      final Set<Integer> waiting = caught == null ? Set.of() : caught.waiting();
      final Set<Integer> lacked = new HashSet<>(waiting);
      lacked.addAll(unread);
      // a read that failed may work the next time: tried again like that of a replicated row, and dropped there if it has no vector
      this.unread.addAll(lacked);
      old = graph;
      graph = next;
      noRoomRows = Long.MAX_VALUE;
      if (changed == 0)
        savedChanges = changes.get();
      else
        changes.addAndGet(changed);
      trained = center;
      failedInsert = false;
      retryAfter = 0;
      checkedChanges = changes.get() - (caught == null ? 0L : (long) caught.inserted() + caught.deleted());
      absent.clear();
      absent.addAll(unread);
      this.unread.retainAll(lacked);
      noRoomUntil = 0;
      if (caught != null && !caught.waiting().isEmpty()) {
        absent.addAll(caught.waiting());
        waitForRoom(caught.waiting().size() + " rows wait");
      }
    }
    // close waits for the searches that run on it; one that comes later finds it closed and reads the new one's absence as a scan
    if (old != null) {
      stopSaveBeside();
      old.close();
    }
    if (caught != null)
      bury(caught.gone(), caught.gone().length);
    return true;
  }

  private record Filled(List<Integer> unreadable, int readers) {
  }

  private float[] readForBuild(final int id, final StoredVectorReader reader, final float[] scratch) {
    if (automatic)
      return readBeside(id, reader, scratch);
    if (reader == null)
      return index.readPersistedVectorArray(id);
    return index.getDatabase().executeInReadLock(() -> index.readPersistedVectorArray(id, reader, scratch));
  }

  /** Do not wait behind an exclusive schema operation that could itself be waiting for the build lock. */
  private float[] readBeside(final int id, final StoredVectorReader reader, final float[] scratch) {
    final float[][] result = new float[1][];
    if (closed || flushing || index.isCompacting() || !(index.getDatabase().getEmbedded() instanceof final LocalDatabase database)
        || !database.tryExecuteInReadLock(() -> result[0] = index.readPersistedVectorArray(id, reader, scratch)))
      throw new TimeoutException("The automatic native graph build gave way to a flush or schema change");
    return result[0];
  }

  /**
   * Inserts the rows of {@code ids}. The workers read their own vectors unless the calling thread holds the database lock (a build
   * inside {@code CREATE INDEX}): a worker would then wait for it for ever, so the caller reads and the workers only insert.
   */
  private Filled fill(final NativeVectorGraph built, final int[] ids, final Set<Integer> waiting, final WorkGuard guard) {
    // the workers see the deadline and a cancel; an interrupt is the caller's
    final WorkGuard theirs = guard.withoutInterrupt();
    final int threads = threads();
    final boolean workersRead = index.getDatabase().getEmbedded() instanceof LocalDatabase local && !local.isLockedByCurrentThread();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    // ids a worker could not read: the caller tries them once more
    final Queue<Integer> missed = new ConcurrentLinkedQueue<>();
    final List<Integer> unreadable = new ArrayList<>();
    try (final ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      if (workersRead) {
        final AtomicInteger next = new AtomicInteger();
        for (int t = 0; t < threads; t++)
          pool.execute(() -> {
            final DatabaseInternal database = index.getDatabase();
            DatabaseContext.INSTANCE.init(database);
            try {
              final StoredVectorReader reader = index.storedVectorReader();
              final float[] scratch = new float[index.getMetadata().dimensions];
              for (int i = next.getAndIncrement(); i < ids.length && failure.get() == null && !closed; i = next.getAndIncrement()) {
                theirs.check();
                final int id = ids[i];
                final float[] v = readForBuild(id, reader, scratch);
                if (v == null)
                  missed.add(id);
                else
                  insert(built, id, v, waiting);
              }
            } catch (final Throwable e) {
              failure.compareAndSet(null, e);
            } finally {
              DatabaseContext.INSTANCE.removeCurrentThreadContexts();
            }
          });
      } else {
        // the vectors read and not yet inserted, and the arrays of those that are
        final Semaphore room = new Semaphore(threads * 64);
        final Queue<float[]> spare = new ConcurrentLinkedQueue<>();
        final StoredVectorReader reader = index.storedVectorReader();
        for (int i = 0; i < ids.length && failure.get() == null && !closed; i++) {
          try {
            guard.check();
          } catch (final RuntimeException e) {
            failure.compareAndSet(null, e);
            break;
          }
          final int id = ids[i];
          room.acquireUninterruptibly();
          final float[] given = spare.poll();
          final float[] scratch = given != null ? given : new float[index.getMetadata().dimensions];
          final float[] v = readForBuild(id, reader, scratch);
          if (v == null) {
            unreadable.add(id);
            spare.add(scratch);
            room.release();
            continue;
          }
          // an array of its own when the record layer read it: the other one is free again
          final boolean own = v != scratch;
          if (own)
            spare.add(scratch);
          pool.execute(() -> {
            try {
              insert(built, id, v, waiting);
            } catch (final Throwable e) {
              failure.compareAndSet(null, e);
            } finally {
              if (!own)
                spare.add(scratch);
              room.release();
            }
          });
        }
      }
    }
    // an interrupted close of the pool drops what was queued, without a failure
    if (failure.get() == null && Thread.currentThread().isInterrupted())
      failure.set(new InterruptedException("interrupted while building"));
    // the query's timeout and a lack of memory as they are, for the caller to tell them apart
    if (failure.get() instanceof NativeVectorGraph.NoRoomException e)
      throw e;
    if (failure.get() instanceof RuntimeException e && WorkGuard.isAbort(e))
      throw e;
    if (failure.get() != null)
      throw new IllegalStateException("The build of the native graph of index '" + index.getName() + "' failed", failure.get());
    for (final int id : missed) {
      guard.check();
      final float[] v = readForBuild(id, null, null);
      if (v == null)
        unreadable.add(id);
      else
        insert(built, id, v, waiting);
    }
    return new Filled(unreadable, workersRead ? threads : 1);
  }

  /** {@code waiting}: takes the rows there is no memory for; null when the graph is no good without them. */
  private static void insert(final NativeVectorGraph graph, final int id, final float[] vector, final Set<Integer> waiting) {
    try {
      graph.insert(id, vector);
    } catch (final NativeVectorGraph.NoRoomException e) {
      if (waiting == null)
        throw e;
      waiting.add(id);
    }
  }

  // ---------------------------------------------------------------- the saved graph

  /** Beside the data file and named after it: a compaction writes a new data file, so an older graph is never found. */
  private static Path snapshotFile(final DatabaseInternal database, final String dataFile) {
    return Path.of(database.getDatabasePath(), dataFile + SNAPSHOT_EXTENSION);
  }

  private Path snapshotFile() {
    return snapshotFile(index.getDatabase(), index.getName());
  }

  /** What a saved graph must have been built with to be taken. */
  private String tag() {
    final var metadata = index.getMetadata();
    return index.getName() + '|' + metadata.similarityFunction + '|' + metadata.dimensions + '|' + degree() + '|'
        + metadata.maxConnections + '|' + metadata.beamWidth + '|' + metadata.alphaDiversityRelaxation + '|' + metadata.graphCodeBits
        + (spherical() ? "|center1" : "");
  }

  /** Whether the codes are spherical ones, whose center is trained once: a shift of the live rows is then looked for. */
  private boolean spherical() {
    return index.getMetadata().graphCodeBits < 8;
  }

  /**
   * How many candidates per wanted row are scored again on the stored vectors: {@code graphRerankFactor} when the index sets one (0: none),
   * else what the width of the codes needs (fewer bits order the candidates worse).
   */
  int overfetch() {
    final var metadata = index.getMetadata();
    if (metadata.graphRerankFactor >= 0)
      return metadata.graphRerankFactor;
    // at a search beam of 96, 3 reaches recall@10 of .97 on 768d and 1536d text embeddings down to 2 bits, and 1 bit needs 10
    return metadata.graphCodeBits == 1 ? 10 : 3;
  }

  private Path markFile() {
    return Path.of(snapshotFile() + SNAPSHOT_MARK_EXTENSION);
  }

  /**
   * How far the data file has been written: its pages and the version of the last one. Both are durable with the pages, and every
   * new id is an entry appended to the last page, so pages that a power cut took leave a lower mark.
   */
  private long mark() throws IOException {
    final int pages = index.getDataPages();
    final long version = pages == 0 ? 0 : index.getDataPageVersion(pages - 1);
    return (long) pages << 32 | version & 0xffffffffL;
  }

  /**
   * At open, before any write: a saved graph that is ahead of the pages holds ids which they will give out again, to other
   * vectors, possibly of the same records. It is removed (kept and not read on a read-only handle), as is one without a mark.
   * Loading is lazy, and by then new writes may have caught up with the mark.
   */
  void opened() {
    if (!Files.exists(snapshotFile()))
      return;
    try {
      final long saved = Long.parseLong(Files.readString(markFile()).trim());
      final long now = mark();
      if (saved <= now)
        return;
      LogManager.instance().log(this, Level.WARNING,
          "The saved graph of index '%s' is ahead of its pages (%d pages at version %d, saved at %d and %d): committed pages were lost, "
              + "building from the pages", index.getName(), now >>> 32, now & 0xffffffffL, saved >>> 32, saved & 0xffffffffL);
    } catch (final IOException | NumberFormatException e) {
      LogManager.instance().log(this, Level.WARNING,
          "The saved graph of index '%s' cannot be matched to its pages (%s): building from the pages", index.getName(), e.toString());
    }
    if (index.getDatabase().getMode() == ComponentFile.MODE.READ_WRITE)
      deleteSnapshot(index.getDatabase(), index.getName());
    else
      stale = true;
  }

  /** Removes the saved graph of a data file that is gone, and what an interrupted save of it left. */
  static void deleteSnapshot(final DatabaseInternal database, final String dataFile) {
    final Path file = snapshotFile(database, dataFile);
    for (final Path part : List.of(file, Path.of(file + SNAPSHOT_MARK_EXTENSION)))
      try {
        Files.deleteIfExists(part);
      } catch (final IOException e) {
        LogManager.instance().log(NativeGraphPath.class, Level.WARNING, "Cannot delete '%s': %s", part, e.toString());
      }
    deleteTemporaries(file);
  }

  private static void deleteTemporaries(final Path file) {
    try (final DirectoryStream<Path> left = Files.newDirectoryStream(file.getParent(), file.getFileName() + ".tmp.*")) {
      for (final Path temporary : left)
        Files.deleteIfExists(temporary);
    } catch (final IOException e) {
      LogManager.instance().log(NativeGraphPath.class, Level.WARNING, "Cannot clear the temporaries of '%s': %s", file, e.toString());
    }
  }

  /** Writes the graph if it changed since it was last written. Commits are kept out meanwhile. A failure is logged, not thrown. */
  void save() {
    if (graph == null || changes.get() == savedChanges || closed)
      return;
    flushing = true;
    try {
      index.underNativeBuildLocks(WorkGuard.forCommandDeadline(null), this::write);
      takeInLater();
    } catch (final RuntimeException e) {
      LogManager.instance().log(this, Level.WARNING,
          "The native graph of index '%s' was not saved (%s): the next open brings an older one up to date, or builds", index.getName(),
          e.toString());
    } finally {
      flushing = false;
    }
  }

  private void write() {
    final NativeVectorGraph current = graph;
    final DatabaseInternal database = index.getDatabase();
    final long count = changes.get();
    if (current == null || count == savedChanges || closed || database.getMode() != ComponentFile.MODE.READ_WRITE)
      return;
    stopSaveBeside();
    final long start = System.currentTimeMillis();
    // the graph must not take rows of other nodes while it is written
    absorbing.lock();
    try {
      // the rows the graph holds: one it could not take is left out, so that a load tries it again
      final int[][] ids = new int[1][];
      final ByteBuffer[] table = new ByteBuffer[1];
      index.withReplicatedRowsKeptOut(() -> {
        ids[0] = index.vectorIndex().getAllVectorIds().toArray();
        table[0] = heldRows(ids[0]);
      });
      final ByteBuffer rows = table[0];
      final long mark = mark();
      // no mark while the file is replaced: a stop in between leaves a graph that the next open does not take
      Files.deleteIfExists(markFile());
      current.save(snapshotFile(), tag(), bytes(rows));
      Files.writeString(markFile(), Long.toString(mark));
      savedChanges = count;
      saves++;
      LogManager.instance().log(this, Level.INFO, "Saved the native graph of index '%s': %d rows in %d ms", index.getName(),
          ids[0].length, System.currentTimeMillis() - start);
    } catch (final RuntimeException | IOException e) {
      LogManager.instance().log(this, Level.WARNING, "The native graph of index '%s' was not saved: %s", index.getName(), e.toString());
    } finally {
      absorbing.unlock();
    }
  }

  // ---------------------------------------------------------------- drift of the spherical codes

  private record Distribution(double[] center, double variance) {
    boolean farFrom(final double[] origin) {
      double squared = 0;
      for (int d = 0; d < center.length; d++) {
        final double difference = center[d] - origin[d];
        squared += difference * difference;
      }
      // One current RMS radius. A few outliers increase the radius faster than they move the mean.
      return variance > 0 && squared > variance;
    }
  }

  /** Mean and mean squared distance to it, in the coordinates the quantizer sees (unit rows for cosine). */
  private Distribution distribution(final Set<FloatBuffer> sample) {
    final boolean cosine = distance() == NativeVectorGraph.Distance.COSINE;
    final double[] mean = new double[index.getMetadata().dimensions];
    double sum = 0;
    int n = 0;
    for (final FloatBuffer row : sample) {
      final float[] v = row.array();
      double scale = 1;
      if (cosine) {
        double squared = 0;
        for (final float x : v)
          squared += (double) x * x;
        scale = 1 / Math.sqrt(squared);
      }
      n++;
      for (int d = 0; d < mean.length; d++) {
        final double value = v[d] * scale;
        final double delta = value - mean[d];
        mean[d] += delta / n;
        sum += delta * (value - mean[d]);
      }
    }
    return new Distribution(mean, sum / n);
  }

  /** A large shift toward almost identical rows is not a suitable sample to train on. */
  private boolean enoughSpread(final Set<FloatBuffer> sample, final double[] center) {
    final List<float[]> distinct = new ArrayList<>();
    for (final FloatBuffer row : sample) {
      final float[] v = row.array().clone();
      if (distance() == NativeVectorGraph.Distance.COSINE)
        normalize(v);
      else if (distance() == NativeVectorGraph.Distance.EUCLIDEAN)
        // A translation changes no Euclidean distance. Compare separation relative to the new center.
        for (int d = 0; d < v.length; d++)
          v[d] = (float) (v[d] - center[d]);
      if (apartFrom(v, distinct)) {
        distinct.add(v);
        if (distinct.size() == MIN_DISTINCT)
          return true;
      }
    }
    return false;
  }

  private boolean checkDue() {
    final long count = changes.get();
    return trained.length > 0 && count >= retryAfter
        && (failedInsert || graph != null && count - checkedChanges >= Math.max(64, index.vectorIndex().size() / 5));
  }

  /** The count only schedules a check. Look at live rows, so deletes, aborted commits and a brief burst of unusual inserts cannot
   * pass for a lasting move. Hold the build lock through the decision and replacement, just as for REBUILD INDEX. */
  private void checkDrift() {
    final WorkGuard guard = WorkGuard.forCommandDeadline(null);
    index.underGraphBuildLock(guard, () -> {
      if (checkDue() && !flushing && !index.isCompacting())
        checkDrift(guard);
    });
  }

  private void checkDrift(final WorkGuard guard) {
    final NativeVectorGraph current = graph;
    if (closed || current == null && !failedInsert || trained.length == 0)
      return;
    final Set<FloatBuffer> sample = new LinkedHashSet<>();
    // Wait for the commit that scheduled us. Reading the vectors themselves does not keep commits out.
    final long[] at = new long[1];
    index.withCommitsKeptOut(() -> at[0] = changes.get());
    try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
      final VectorLocationIndex locations = index.vectorIndex();
      final int size = locations.size();
      final int wanted = Math.min(1024, size);
      final var ids = locations.getAllVectorIds().iterator();
      final var random = new java.util.Random(0x417263616465L);
      int position = 0;
      for (int i = 0; i < wanted && !closed; i++) {
        final int target = random.nextInt((int) ((long) i * size / wanted), (int) ((long) (i + 1) * size / wanted));
        while (position < target && ids.hasNext()) {
          ids.nextInt();
          position++;
        }
        if (!ids.hasNext())
          break;
        final float[] v = readBeside(ids.nextInt(), null, null);
        position++;
        if (v != null)
          sample.add(FloatBuffer.wrap(v));
      }
    }
    driftChecks++;
    if (sample.size() >= MIN_DISTINCT && distribution(sample).farFrom(trained) && graph == current && !closed) {
      sample.clear();
      final int before = builds;
      try {
        replace(guard, true);
      } catch (final RuntimeException | OutOfMemoryError e) {
        // A second graph may not fit. Avoid attempting the same build on every insert. A reopen tries again.
        retryAfter = changes.get() + Math.max(64, index.vectorIndex().size() / 5);
        throw e;
      }
      if (builds != before) {
        retrained++;
        return;
      }
    }
    checkedChanges = at[0];
    failedInsert = false;
  }

  // ---------------------------------------------------------------- the save beside the commits

  private boolean saveDue() {
    final long since = changes.get() - Math.max(savedChanges, triedChanges);
    return since > SAVE_AFTER && since > index.vectorIndex().size() / 10;
  }

  /** Starts a save on a thread of its own when enough rows changed; the calling thread may be committing, and goes on. */
  private void saveWhenDue() {
    if (closed || (!saveDue() && !checkDue()))
      return;
    synchronized (files) {
      if (closed || saver != null || index.getDatabase().getMode() != ComponentFile.MODE.READ_WRITE)
        return;
      final Thread thread = new Thread(this::saveBeside, "ArcadeDB-NativeGraphSave-" + index.getName());
      thread.setDaemon(true);
      thread.start();
      saver = thread;
    }
  }

  /** What a save beside the commits took while they were kept out. */
  private record Taken(NativeVectorGraph.Save save, Path file, Path temporary, long changes, int rows) {
  }

  private void saveBeside() {
    final DatabaseInternal database = index.getDatabase();
    final long start = System.currentTimeMillis();
    final long atStart = changes.get();
    final long before = retrained;
    Taken taken = null;
    try {
      DatabaseContext.INSTANCE.init(database);
      if (checkDue())
        try {
          checkDrift();
        } catch (final RuntimeException | OutOfMemoryError e) {
          if (e instanceof OutOfMemoryError)
            retryAfter = changes.get() + Math.max(64, index.vectorIndex().size() / 5);
          LogManager.instance().log(this, Level.WARNING, "Could not check or retrain the native graph of index '%s': %s",
              index.getName(), e.toString());
        }
      if (closed || (before == retrained && !saveDue()))
        return;
      // a failed save is not tried again before as many rows changed once more
      triedChanges = changes.get();
      final Taken[] out = new Taken[1];
      index.underNativeBuildLocks(WorkGuard.forCommandDeadline(null), () -> {
        absorbing.lock();
        try {
          index.withReplicatedRowsKeptOut(() -> out[0] = take());
        } finally {
          absorbing.unlock();
        }
      });
      takeInLater();
      taken = out[0];
      if (taken == null)
        return;
      taken.save().run();
      synchronized (files) {
        if (beside != taken.save() || closed)
          return;
        // read now, not when the rows were taken: the file lacks rows deleted since, which pages behind their deletes would bring back
        final long mark = mark();
        Files.deleteIfExists(Path.of(taken.file() + SNAPSHOT_MARK_EXTENSION));
        Files.move(taken.temporary(), taken.file(), StandardCopyOption.ATOMIC_MOVE);
        Files.writeString(Path.of(taken.file() + SNAPSHOT_MARK_EXTENSION), Long.toString(mark));
        savedChanges = taken.changes();
        saves++;
      }
      LogManager.instance().log(this, Level.INFO, "Saved the native graph of index '%s' beside its commits: %d rows in %d ms",
          index.getName(), taken.rows(), System.currentTimeMillis() - start);
    } catch (final RuntimeException | IOException e) {
      final boolean stopped;
      synchronized (files) {
        stopped = closed || (taken != null && beside != taken.save());
      }
      LogManager.instance().log(this, stopped ? Level.FINE : Level.WARNING,
          "The native graph of index '%s' was not saved beside its commits: %s", index.getName(), e.toString());
    } finally {
      if (taken != null)
        try {
          Files.deleteIfExists(taken.temporary());
        } catch (final IOException e) {
          LogManager.instance().log(this, Level.WARNING, "Cannot delete '%s': %s", taken.temporary(), e.toString());
        }
      DatabaseContext.INSTANCE.removeCurrentThreadContexts();
      synchronized (files) {
        // it holds the row table
        if (taken != null && beside == taken.save())
          beside = null;
        saver = null;
      }
      // as many rows may have changed meanwhile
      if (changes.get() != atStart)
        saveWhenDue();
    }
  }

  /** The row table and the highest id of one moment: commits are kept out. Null without a graph. */
  private Taken take() {
    final NativeVectorGraph current = graph;
    if (current == null)
      return null;
    final long count = changes.get();
    final int[] ids = index.vectorIndex().getAllVectorIds().toArray();
    final Path file = snapshotFile();
    final Path temporary = Path.of(file + ".tmp.beside");
    final NativeVectorGraph.Save save = current.saveBeside(temporary, tag(), bytes(heldRows(ids)), index.highestVectorId());
    synchronized (files) {
      // a graph dropped or closed just now has already stopped what there was to stop
      if (closed || graph != current)
        return null;
      beside = save;
    }
    return new Taken(save, file, temporary, count, ids.length);
  }

  /** The file of a save beside the commits is not wanted any more: one that runs gives up, and none of it is renamed into place. */
  void stopSaveBeside() {
    synchronized (files) {
      if (beside != null) {
        beside.stop();
        beside = null;
      }
    }
  }

  private byte[] bytes(final ByteBuffer rows) {
    if (trained.length > 0)
      rows.putLong(changes.get() - checkedChanges);
    for (final double value : trained)
      rows.putDouble(value);
    return rows.position() == rows.capacity() ? rows.array() : Arrays.copyOf(rows.array(), rows.position());
  }

  /**
   * The table of a saved graph: the rows of the live {@code ids} that it holds, and with no record the deleted ones still in it and the
   * noted ones of other nodes, which it may or may not hold. A load takes those out, and inserts the live ones again.
   */
  private ByteBuffer heldRows(final int[] ids) {
    final int[] gone;
    final Set<Integer> except = new HashSet<>(absent);
    sweeping.writeLock().lock();
    try {
      gone = Stream.of(dead, arrived, departed).flatMap(Queue::stream).mapToInt(Integer::intValue).sorted().distinct().toArray();
    } finally {
      sweeping.writeLock().unlock();
    }
    for (final int id : gone)
      except.add(id);
    final ByteBuffer live = rowTable(ids, except, WorkGuard.forCommandDeadline(null));
    if (gone.length == 0)
      return live;
    live.flip();
    final ByteBuffer rows = rowBuffer(Math.addExact(live.limit() / SNAPSHOT_ROW_BYTES, gone.length));
    int i = 0;
    while (live.hasRemaining() || i < gone.length)
      if (i == gone.length || live.hasRemaining() && live.getInt(live.position()) < gone[i])
        rows.putInt(live.getInt()).putInt(live.getInt()).putLong(live.getLong());
      else
        rows.putInt(gone[i++]).putInt(-1).putLong(-1);
    return rows;
  }

  private ByteBuffer rowBuffer(final int count) {
    final int extra = trained.length == 0 ? 0 : Long.BYTES + trained.length * Double.BYTES;
    return ByteBuffer.allocate(Math.addExact(Math.multiplyExact(count, SNAPSHOT_ROW_BYTES), extra));
  }

  /** Id and record of the rows of {@code ids}, ascending, without those of {@code except}. */
  private ByteBuffer rowTable(final int[] ids, final Set<Integer> except, final WorkGuard guard) {
    final VectorLocationIndex locations = index.vectorIndex();
    final ByteBuffer rows = rowBuffer(ids.length);
    for (int i = 0; i < ids.length; i++) {
      guard.checkPeriodically(i);
      final int id = ids[i];
      final RID rid = except.contains(id) ? null : locations.getRid(id);
      if (rid != null)
        rows.putInt(id).putInt(rid.getBucketId()).putLong(rid.getPosition());
    }
    return rows;
  }

  private static int[] idsOf(final ByteBuffer table, final WorkGuard guard) {
    final int[] ids = new int[table.position() / SNAPSHOT_ROW_BYTES];
    for (int i = 0; i < ids.length; i++) {
      guard.checkPeriodically(i);
      ids[i] = table.getInt(i * SNAPSHOT_ROW_BYTES);
    }
    return ids;
  }

  /** {@code gone}: the rows it still holds that the pages do not. */
  private record CaughtUp(int inserted, int deleted, int unreadable, int[] gone, Set<Integer> waiting) {
  }

  /**
   * Inserts into {@code target} the live rows that {@code rows} lacks, and lists the ones that the pages no longer hold. Ids that cannot be
   * read are added to {@code unread}.
   */
  private CaughtUp catchUp(final NativeVectorGraph target, ByteBuffer rows, final Queue<ByteBuffer> added, final int[] ids,
      final Set<Integer> unread, final WorkGuard guard) {
    final VectorLocationIndex locations = index.vectorIndex();
    // the live ids the graph lacks: never more than the live ones
    final int[] missing = new int[ids.length];
    int missingCount = 0;
    final IntStream.Builder gone = IntStream.builder();
    int removed = 0;
    int i = 0;
    // both ascend by id
    int prefilled = 0;
    while (rows.hasRemaining() || !added.isEmpty() || i < ids.length) {
      guard.checkPeriodically(i + removed);
      if (!rows.hasRemaining() && !added.isEmpty()) {
        rows = added.remove();
        prefilled += rows.remaining() / SNAPSHOT_ROW_BYTES;
      }
      final int heldId = rows.hasRemaining() ? rows.getInt(rows.position()) : Integer.MAX_VALUE;
      if (i < ids.length && ids[i] < heldId) {
        missing[missingCount++] = ids[i++];
        continue;
      }
      rows.getInt();
      final int bucket = rows.getInt();
      final long position = rows.getLong();
      final RID rid = i < ids.length && ids[i] == heldId ? locations.getRid(heldId) : null;
      if (rid == null) {
        // an id that no page has, of a commit that failed, is given out again, so the row cannot wait to be taken out
        if (heldId > index.highestVectorId())
          target.delete(heldId);
        else
          gone.add(heldId);
        unread.remove(heldId);
        removed++;
      } else if (rid.getBucketId() != bucket || rid.getPosition() != position) {
        // the id was given out again after a crash: another row has it
        target.delete(heldId);
        removed++;
        missing[missingCount++] = heldId;
      }
      if (i < ids.length && ids[i] == heldId)
        i++;
    }
    final Set<Integer> waiting = ConcurrentHashMap.newKeySet();
    final Filled filled = fill(target, Arrays.copyOf(missing, missingCount), waiting, guard);
    unread.addAll(filled.unreadable());
    return new CaughtUp(prefilled + missingCount, removed, filled.unreadable().size(), gone.build().toArray(), waiting);
  }

  /**
   * Takes the saved graph, deletes the rows the pages no longer hold, and inserts the ones it lacks. False, and nothing is
   * published, when there is no file or it cannot be used: the caller then builds.
   */
  private boolean load(final int[] ids, final long start, final WorkGuard guard) {
    final Path file = snapshotFile();
    if (index.getDatabase().getMode() == ComponentFile.MODE.READ_WRITE)
      deleteTemporaries(file);
    if (stale || !Files.exists(file))
      return false;
    NativeVectorGraph loaded = null;
    boolean taken = false;
    try {
      limitMemory();
      final NativeVectorGraph.Saved saved = implementation.load(file, distance(), index.getMetadata().dimensions, tag());
      loaded = saved.graph();
      final ByteBuffer rows = ByteBuffer.wrap(saved.payload());
      final double[] center = new double[spherical() ? index.getMetadata().dimensions : 0];
      final int end = rows.limit() - (center.length == 0 ? 0 : Long.BYTES + center.length * Double.BYTES);
      if (end < 0 || end % SNAPSHOT_ROW_BYTES != 0)
        throw new IllegalStateException("its row table is cut short");
      final long unchecked = center.length == 0 ? 0 : rows.getLong(end);
      for (int i = 0; i < center.length; i++)
        center[i] = rows.getDouble(end + Long.BYTES + i * Double.BYTES);
      rows.limit(end);
      final Set<Integer> unread = ConcurrentHashMap.newKeySet();
      final CaughtUp caught = catchUp(loaded, rows, new java.util.ArrayDeque<>(), ids, unread, guard);
      if (loaded.size() > (long) ids.length + caught.gone().length)
        throw new IllegalStateException("it holds " + loaded.size() + " rows, the pages " + ids.length);
      // also when no row had to be caught up: a graph saved beside writes is a picture of no single moment
      final long linked = loaded.relink();
      relinked += linked;
      taken = true;
      if (publish(loaded, linked + caught.inserted() + caught.deleted(), unread, caught, center)) {
        // Even a clean close may have saved the old graph before the check could run.
        if (center.length > 0) {
          checkedChanges -= unchecked;
          saveWhenDue();
        }
        loadMillis = System.currentTimeMillis() - start;
        loads++;
        inserted = caught.inserted();
        deleted = caught.deleted();
        LogManager.instance().log(this, Level.INFO,
            "Loaded the native graph of index '%s': %d rows, %d inserted and %d deleted to match the pages, %d unreadable, in %d ms",
            index.getName(), ids.length, caught.inserted(), caught.deleted(), caught.unreadable(), loadMillis);
      }
      return true;
    } catch (final NativeVectorGraph.NoRoomException e) {
      // it has the places of deleted rows too: a new one of the live rows may fit
      LogManager.instance().log(this, Level.WARNING, "There is no memory for the saved graph '%s' (%s): building from the pages", file,
          e.getMessage());
      // every search would read it again while there are too few rows for a new one
      stale = true;
      return false;
    } catch (final RuntimeException e) {
      // interrupted by a close: nothing is wrong with the file
      if (WorkGuard.isAbort(e) || Thread.currentThread().isInterrupted())
        throw e;
      LogManager.instance().log(this, Level.WARNING, "The saved graph '%s' cannot be used (%s): building from the pages", file,
          e.toString());
      stale = true;
      return false;
    } finally {
      if (!taken && loaded != null)
        loaded.close();
    }
  }

  // ---------------------------------------------------------------- search

  /**
   * {@code rerank}: the query's own candidates per wanted row, or -1 for the index's. With 0 nothing is scored again: the rows of the graph
   * are ranked and returned by the distances of their codes, and only a row without a code (not in the graph yet) has its vector read.
   */
  List<Pair<RID, Float>> search(final float[] query, final int requestedK, final int efSearch, final int rerank,
      final Set<RID> allowList, final WorkGuard guard) {
    ensureBuilt(guard);
    // rows that something kept out of the graph: ranked below
    takeInLater();
    final TransactionVectorOverlay overlay = index.transactionOverlay();
    return index.underSearchLocks("Error performing vector search", null, () -> {
      final VectorLocationIndex locations = index.vectorIndex();
      final int k = Math.min(requestedK, Math.max(locations.size(), 0) + LSMVectorIndex.pendingCount(overlay));
      final VectorFloat<?> vector = vts.createFloatVector(query);
      final int factor = rerank < 0 ? overfetch() : rerank;
      final int best = (int) Math.min(Integer.MAX_VALUE, (long) k * Math.max(1, factor));
      final Ranking ranking = new Ranking(vector, locations, allowList, overlay, guard, factor == 0, Math.max(1, best));
      final int beam = beam(efSearch);
      final boolean byGraph = graph != null && !index.isUnscorable(query);
      // read before the graph is asked: a row leaves the queue only once the graph has it
      final int rows = locations.size();
      int[] listed = null;
      Gathered gathered = Gathered.GIVEN_UP;
      boolean byCodes = false;
      if (!ranking.filtered) {
        if (byGraph)
          gathered = gather((g, wanted, effort, distances) -> g.search(query, wanted, effort, distances), k, best, beam, 1, rows, Integer.MAX_VALUE, ranking);
      } else {
        listed = listed(allowList, locations, COMPARED, guard);
        if (listed == null && byGraph) {
          // the walk goes through rows the filter refuses, so it is wider the fewer it lets pass; one it proves too narrow for is given up
          final boolean predicate = allowList instanceof PredicateRidSet;
          final double share = predicate ? 1 : Math.min(1.0, (double) allowList.size() / Math.max(1, rows));
          final int limit = predicate ? rows / 4 : allowList.size() / WALKED_PER_COMPARED;
          // a list can be compared instead of a walk with less than its beam; a predicate has only the scan of every row left
          if (predicate || beam / share <= limit)
            gathered = gather((g, wanted, effort, distances) -> g.search(query, wanted, effort, distances), best, best, beam, share, rows, limit, ranking);
        }
        if (gathered != Gathered.ENOUGH && listed == null)
          listed = listed(allowList, locations, Integer.MAX_VALUE, guard);
        if (gathered == Gathered.GIVEN_UP && listed != null && listed.length > (factor == 0 ? 0 : best) && byGraph) {
          byCodes = true;
          final long[] among = Arrays.stream(listed).asLongStream().toArray();
          gathered = gather((g, wanted, effort, distances) -> g.nearestAmong(query, among, wanted, distances), best, best, 0, 1, among.length,
              Integer.MAX_VALUE, ranking);
        }
      }
      // rows no path of the graph reaches, or a graph that went away: score what is left, as a JVector search does. What a graph that failed
      // answered before is no reason to stop, however many rows it was
      final boolean scan = ranking.results.size() < k || gathered == Gathered.FAILED;
      // after that question: they say nothing about the other rows, and a scan of a short list has not looked at any yet
      for (final int[] noted : ranking.noted)
        for (final int id : noted)
          ranking.add(id);
      if (ranking.filtered && k > 0)
        (scan ? scored : byCodes ? compared : walked).increment();
      if (scan)
        if (listed != null)
          for (final int id : listed)
            ranking.add(id);
        else
          ranking.addAll();
      final List<Pair<RID, Float>> results = ranking.results;
      results.sort(NEAREST_FIRST);
      if (results.size() > k)
        results.subList(k, results.size()).clear();
      // the rows the calling transaction wrote and has not committed
      if (LSMVectorIndex.pendingCount(overlay) > 0)
        index.exactScan().mergeWithDeltaScan(vector, k, allowList, results, overlay, guard);
      return results;
    });
  }

  int beam(final int efSearch) {
    return efSearch > 0 ? efSearch : index.getMetadata().efSearchConfigured ? index.getMetadata().efSearch :
        LSMVectorIndex.DEFAULT_SEARCH_BEAM_FLOOR;
  }

  /** The ids of the rows a filter may let pass; null when they are more than {@code most}, or it cannot tell without a test of every row. */
  private int[] listed(final Set<RID> allowList, final VectorLocationIndex locations, final int most, final WorkGuard guard) {
    Set<RID> rids = allowList;
    if (allowList instanceof final PredicateRidSet predicate) {
      final PredicateRidSet.Candidates candidates = predicate.listCandidates(index.getAssociatedBucketId(), most);
      rids = candidates == null ? null : candidates.rids();
    }
    if (rids == null || rids.size() > most)
      return null;
    final IntStream.Builder ids = IntStream.builder();
    int read = 0;
    for (final RID rid : rids) {
      guard.checkPeriodically(++read);
      for (final int id : locations.getVectorIdsForRid(rid))
        ids.add(id);
    }
    return ids.build().toArray();
  }

  private enum Gathered {
    /** What the graph has to say is ranked. */
    ENOUGH,
    /** Asking for more costs more than another way. */
    GIVEN_UP,
    /** The graph went away while it was asked. */
    FAILED
  }

  private interface Question {
    long[] ask(NativeVectorGraph graph, int wanted, int effort, float[] distances);
  }

  /**
   * Ranks what the graph answers until {@code enough} rows are: deleted, unreadable, and refused rows take places, so it is asked for more
   * until then.
   *
   * @param best  the rows to rank for a good answer, when every one counts
   * @param share the part of the rows that is expected to count
   * @param rows  there are not more
   * @param limit asking for more rows than this is not worth it, nor is a wider beam, which is what a walk and its memory grow with
   */
  private Gathered gather(final Question question, final int enough, final int best, final int beam, final double share, final int rows,
      final int limit, final Ranking ranking) {
    double part = share;
    while (true) {
      final int wanted = (int) Math.min(rows, Math.ceil(best / part));
      if (wanted < 1 || wanted > limit)
        return Gathered.GIVEN_UP;
      // one more than asked: the start point takes a place in the beam and is never returned
      final int effort = (int) Math.min(Integer.MAX_VALUE, Math.max(Math.min(limit, Math.ceil(beam / part)), wanted + 1.0));
      ranking.guard.check();
      final float[] distances = ranking.byCodes ? new float[wanted] : null;
      final long[] found = ask(question, wanted, effort, distances, ranking);
      if (found == null)
        return Gathered.FAILED;
      for (int i = 0; i < found.length; i++)
        if (distances == null)
          ranking.add((int) found[i]);
        else
          ranking.add((int) found[i], distances[i]);
      final int counted = ranking.results.size();
      if (counted >= enough || found.length < wanted || wanted == rows)
        return Gathered.ENOUGH;
      part = Math.max(part / 8, Math.min(part / 2, (double) counted / found.length));
    }
  }

  /** Asks the current graph, again when it was replaced meanwhile. Null without one, and when it failed: it is dropped then. */
  private long[] ask(final Question question, final int wanted, final int effort, final float[] distances, final Ranking ranking) {
    while (true) {
      final NativeVectorGraph current = graph;
      if (current == null)
        return null;
      if (current != ranking.asked) {
        // before the question: a row that leaves the noted ones is in the graph by then
        ranking.noted.add(noted());
        ranking.asked = current;
        // they may be those of a graph that has taken its place
        if (graph != current)
          continue;
      }
      try {
        return question.ask(current, wanted, effort, distances);
      } catch (final IllegalStateException e) {
        if (graph == current)
          throw e;
      } catch (final IllegalArgumentException e) {
        throw e;
      } catch (final RuntimeException e) {
        // after a panic, for one, it answers nothing any more
        discard(current, "search", e);
        return null;
      }
    }
  }

  private static final Comparator<Pair<RID, Float>> NEAREST_FIRST = Comparator.comparing(Pair::getSecond);

  /** The candidates of one search, each scored once: on its stored vector, or with no rescoring by the distance of its code. */
  private final class Ranking {
    final  List<Pair<RID, Float>>   results = new ArrayList<>();
    /** The nearest rows that are kept; {@link #results} holds less than twice as many, also when every row is scored. */
    private final int                      kept;
    final  boolean                  filtered;
    /** No rescoring: what the graph answers keeps the distances of its codes. */
    final  boolean                  byCodes;
    private final IntHashSet               seen    = new IntHashSet();
    private final VectorFloat<?>           query;
    private final VectorLocationIndex      locations;
    private final Set<RID>                 allowList;
    private final TransactionVectorOverlay overlay;
    private final WorkGuard                guard;
    // one for all candidates: the search holds the database read lock, and a vector is done with once it is scored
    private final StoredVectorReader       reader  = index.storedVectorReader();
    private final float[]                  scratch = new float[index.getMetadata().dimensions];
    private int                            scored;
    /** The rows that the graphs asked may have lacked, and the last of those graphs. */
    final   List<int[]>                    noted   = new ArrayList<>();
    private NativeVectorGraph              asked;

    Ranking(final VectorFloat<?> query, final VectorLocationIndex locations, final Set<RID> allowList,
        final TransactionVectorOverlay overlay, final WorkGuard guard, final boolean byCodes, final int kept) {
      this.kept = kept;
      this.byCodes = byCodes;
      this.query = query;
      this.locations = locations;
      this.allowList = allowList;
      this.filtered = allowList != null && !allowList.isEmpty();
      this.overlay = overlay;
      this.guard = guard;
    }

    void addAll() {
      for (final int id : locations.getAllVectorIds().toArray())
        add(id);
    }

    /** The row of an id that this search has not met yet and may return, else null. */
    private RID wanted(final int id) {
      guard.checkPeriodically(++scored);
      if (!seen.add(id))
        return null;
      final RID rid = locations.getRid(id);
      return rid == null || (overlay != null && overlay.supersedes(rid)) || (filtered && !allowList.contains(rid)) ? null : rid;
    }

    void add(final int id, final float codeDistance) {
      final RID rid = wanted(id);
      if (rid != null)
        keep(index.scoredNeighbor(rid, id, locations, codeDistance));
    }

    void add(final int id) {
      final RID rid = wanted(id);
      if (rid == null)
        return;
      storedReads.increment();
      final float[] stored = index.readPersistedVectorArray(id, reader, scratch);
      if (stored == null)
        return;
      final var similarity = index.getMetadata().similarityFunction;
      final float distance = FlatVectorCache.distance(similarity, query, vts.createFloatVector(stored));
      keep(index.scoredNeighbor(rid, id, locations, distance));
    }

    private void keep(final Pair<RID, Float> row) {
      results.add(row);
      // the sort is stable, so what is behind the first `kept` now would be behind them in the answer too
      if (results.size() >= 2L * kept) {
        results.sort(NEAREST_FIRST);
        results.subList(kept, results.size()).clear();
      }
    }
  }

  // ---------------------------------------------------------------- the rest

  NativeVectorGraph.Walk walk() {
    takeOutDead();
    return onGraph(NativeVectorGraph::walk, null);
  }

  /** Asks the current graph, again when it was replaced meanwhile; {@code none} without one. */
  private <T> T onGraph(final Function<NativeVectorGraph, T> question, final T none) {
    while (true) {
      final NativeVectorGraph current = graph;
      if (current == null)
        return none;
      try {
        return question.apply(current);
      } catch (final IllegalStateException e) {
        if (graph == current)
          throw e;
      }
    }
  }

  void stats(final Map<String, Long> stats) {
    stats.put("nativeGraphBuilds", (long) builds);
    stats.put("nativeGraphDriftChecks", driftChecks);
    stats.put("nativeGraphRetrained", retrained);
    stats.put("nativeGraphBuildMillis", buildMillis);
    stats.put("nativeGraphReaderThreads", (long) readers);
    stats.put("nativeGraphLoads", (long) loads);
    stats.put("nativeGraphLoadMillis", loadMillis);
    stats.put("nativeGraphSaves", (long) saves);
    stats.put("nativeGraphNoRoom", (long) noRoom);
    // the ones that are being taken in too, which are in both for a moment
    stats.put("nativeGraphRowsOutside", (long) unread.size() + arrived.size());
    stats.put("nativeGraphLoadInserted", inserted);
    stats.put("nativeGraphLoadDeleted", deleted);
    stats.put("nativeGraphRelinked", relinked);
    stats.put("nativeGraphDeadRows", (long) deadCount.get());
    stats.put("nativeGraphFiltersCompared", compared.sum());
    stats.put("nativeGraphFiltersWalked", walked.sum());
    stats.put("nativeGraphFiltersScored", scored.sum());
    stats.put("nativeGraphStoredVectorReads", storedReads.sum());
    stats.put("nativeGraphRows", onGraph(NativeVectorGraph::size, 0L));
    stats.put("nativeGraphBytes", onGraph(NativeVectorGraph::nativeBytes, 0L));
  }

  void close() {
    final NativeVectorGraph current;
    synchronized (this) {
      closed = true;
      stopSaveBeside();
      current = graph;
      graph = null;
    }
    dead.clear();
    arrived.clear();
    departed.clear();
    unread.clear();
    sweeper.shutdown();
    if (current != null)
      current.close();
    // no interrupt: it would close the channels of the files it reads
    final Thread running = saver;
    if (running != null)
      try {
        running.join(5_000);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
  }
}

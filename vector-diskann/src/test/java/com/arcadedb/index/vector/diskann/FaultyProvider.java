package com.arcadedb.index.vector.diskann;

import com.arcadedb.index.vector.NativeVectorGraph;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * What the engine sees in this test run: {@link DiskAnnProvider}, with two faults the tests can switch on. It answers to the same name and
 * stands after the module on the test class path, where the engine takes the last one of a name. Nothing of it is in what ships.
 */
public final class FaultyProvider implements NativeVectorGraph.Provider {
  /** The next search fails as one does after a panic in the library. */
  static volatile boolean panicOnce;
  /** Inserts find no memory while set. */
  static volatile boolean noRoom;
  /** The first search with a wider beam panics; 0 for none. */
  static volatile int     panicAbove;
  /** While set, an insert waits until it is down to 0: with a count of 2, until a second insert is there beside the first. */
  static volatile CountDownLatch together;
  /** While not 0, how long a delete takes, in milliseconds. */
  static volatile int     slowDelete;
  /** The threads that deleted. */
  static final    Set<Thread> deleters = ConcurrentHashMap.newKeySet();
  /** Every delete fails. */
  static volatile boolean failDelete;
  /** The widest beam a search had. */
  static volatile int     widest;
  /** The times the engine asked for links to the rows that no search reaches. */
  static final AtomicInteger relinks = new AtomicInteger();
  /** While set, a save beside the commits counts {@link #saveHeld} down and waits for it before it writes. */
  static volatile CountDownLatch holdSave;
  static volatile CountDownLatch saveHeld;
  /** The same for a load of a saved graph. */
  static volatile CountDownLatch holdLoad;
  static volatile CountDownLatch loadHeld;
  static volatile CountDownLatch holdCreate;
  static volatile CountDownLatch createHeld;

  private final DiskAnnProvider real = new DiskAnnProvider();

  @Override
  public String name() {
    return real.name();
  }

  @Override
  public void limit(final long bytes) {
    real.limit(bytes);
  }

  @Override
  public NativeVectorGraph create(final NativeVectorGraph.Distance distance, final int degree, final int maxDegree, final int buildBeam, final float alpha,
      final int codeBits, final float[][] sample, final long rows) {
    final CountDownLatch hold = holdCreate;
    if (hold != null)
      try {
        createHeld.countDown();
        if (!hold.await(60, TimeUnit.SECONDS))
          throw new IllegalStateException("the replacement was never let go");
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    return faulty(real.create(distance, degree, maxDegree, buildBeam, alpha, codeBits, sample, rows));
  }

  @Override
  public NativeVectorGraph.Saved load(final Path file, final NativeVectorGraph.Distance distance, final int dimensions, final String tag) {
    final CountDownLatch hold = holdLoad;
    if (hold != null)
      try {
        loadHeld.countDown();
        if (!hold.await(60, TimeUnit.SECONDS))
          throw new IllegalStateException("the load was never let go");
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    final NativeVectorGraph.Saved saved = real.load(file, distance, dimensions, tag);
    return new NativeVectorGraph.Saved(faulty(saved.graph()), saved.payload());
  }

  private static NativeVectorGraph faulty(final NativeVectorGraph graph) {
    return new NativeVectorGraph() {
      @Override
      public void insert(final long id, final float[] vector) {
        if (noRoom)
          throw new NativeVectorGraph.NoRoomException("no memory, says the test");
        final CountDownLatch meeting = together;
        if (meeting != null)
          try {
            meeting.countDown();
            if (!meeting.await(30, TimeUnit.SECONDS))
              throw new IllegalStateException("no second insert came");
          } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
          }
        graph.insert(id, vector);
      }

      @Override
      public void delete(final long id) {
        deleters.add(Thread.currentThread());
        if (slowDelete > 0)
          LockSupport.parkNanos(slowDelete * 1_000_000L);
        if (failDelete)
          throw new IllegalStateException("a delete that fails");
        graph.delete(id);
      }

      @Override
      public long[] search(final float[] query, final int k, final int effort, final float[] distances) {
        widest = Math.max(widest, effort);
        if (panicOnce || (panicAbove > 0 && effort > panicAbove)) {
          panicAbove = 0;
          panicOnce = false;
          throw new DiskAnnGraph.DiskAnnException(-6, "a panic, says the test");
        }
        return graph.search(query, k, effort, distances);
      }

      @Override
      public long[] nearestAmong(final float[] query, final long[] among, final int k, final float[] distances) {
        return graph.nearestAmong(query, among, k, distances);
      }

      @Override
      public void remap(final long[] oldIds, final long[] newIds) {
        graph.remap(oldIds, newIds);
      }

      @Override
      public Walk walk() {
        return graph.walk();
      }

      @Override
      public long relink() {
        relinks.incrementAndGet();
        return graph.relink();
      }

      @Override
      public long size() {
        return graph.size();
      }

      @Override
      public void save(final Path file, final String tag, final byte[] payload) {
        graph.save(file, tag, payload);
      }

      @Override
      public Save saveBeside(final Path file, final String tag, final byte[] payload, final long highestId) {
        final Save save = graph.saveBeside(file, tag, payload, highestId);
        return new Save() {
          @Override
          public void run() {
            final CountDownLatch hold = holdSave;
            if (hold != null)
              try {
                saveHeld.countDown();
                if (!hold.await(60, TimeUnit.SECONDS))
                  throw new IllegalStateException("the save was never let go");
              } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
              }
            save.run();
          }

          @Override
          public void stop() {
            save.stop();
          }
        };
      }

      @Override
      public long nativeBytes() {
        return graph.nativeBytes();
      }

      @Override
      public void close() {
        graph.close();
      }
    };
  }
}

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
package com.arcadedb.index.vector.diskann;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.Document;
import com.arcadedb.database.RID;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.index.vector.LSMVectorIndex;
import com.arcadedb.index.vector.NativeVectorGraph;
import com.arcadedb.index.vector.VectorIndexReader;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.utility.Pair;
import io.github.jbellis.jvector.vector.VectorizationProvider;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The measuring program of the prototype, one arm per process: {@code load}, {@code search}, and {@code stream} (adds, updates, and deletes
 * beside searches). {@code graph=diskann} creates the index with that graph, or requires it of the index that is opened. A stream stops
 * after {@code rebuilds} rebuilds, measuring after each, or after {@code ops} operations, measuring after those listed in {@code at}.
 * Arguments are {@code key=value}; every result is one JSON line appended to {@code out}.
 */
public final class Bench {
  private static final int    K           = 10;
  private static final int    TUNE        = 500;
  private static final int    EVAL        = 500;
  private static final int[]  EFFORTS     = { 10, 16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512 };
  private static final String INDEX       = "Doc[vector]";
  private static final double TUNE_TARGET = 0.97;

  private final Map<String, String> args;
  private final Path                out;
  private final Memory              memory = new Memory();

  private Bench(final Map<String, String> args) {
    this.args = args;
    this.out = Path.of(required("out"));
  }

  public static void main(final String[] argv) throws Exception {
    final Map<String, String> args = new HashMap<>();
    for (int i = 1; i < argv.length; i++) {
      final int equals = argv[i].indexOf('=');
      args.put(argv[i].substring(0, equals), argv[i].substring(equals + 1));
    }
    final Bench bench = new Bench(args);
    switch (argv[0]) {
      case "load" -> bench.load();
      case "search" -> bench.search();
      case "stream" -> bench.stream();
      default -> throw new IllegalArgumentException("Unknown mode " + argv[0]);
    }
  }

  private String required(final String key) {
    final String value = args.get(key);
    if (value == null)
      throw new IllegalArgumentException("Missing " + key + "=");
    return value;
  }

  private int number(final String key, final int otherwise) {
    return args.containsKey(key) ? Integer.parseInt(args.get(key)) : otherwise;
  }

  // ---------------------------------------------------------------- arms

  private void load() throws IOException {
    final int n = Integer.parseInt(required("n"));
    final int threads = number("threads", 4);
    try (final Vectors base = new Vectors(Path.of(required("base")));
        final Vectors queries = new Vectors(Path.of(required("queries")));
        final DatabaseFactory factory = new DatabaseFactory(required("db"))) {
      if (n > base.rows)
        throw new IllegalArgumentException("The base file has " + base.rows + " rows, n=" + n);
      try (final Database db = factory.create()) {
        final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
        type.createProperty("id", Type.INTEGER);
        type.createProperty("row", Type.INTEGER);
        type.createProperty("vector", Type.ARRAY_OF_FLOATS);
        memory.reset();
        long start = System.nanoTime();
        for (int from = 0; from < n; from += 1000) {
          final int first = from;
          db.transaction(() -> {
            for (int i = first; i < Math.min(n, first + 1000); i++)
              db.newDocument("Doc").set("id", i, "row", i, "vector", base.row(i)).save();
          });
        }
        final double insertSeconds = seconds(start);
        memory.record(emit("load", "insert").put("n", n).put("seconds", insertSeconds));
        memory.reset();
        start = System.nanoTime();
        db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": " + base.dimensions + ", \"similarity\": \"COSINE\""
            + (nativeWanted() ? ", \"graphImplementation\": \"" + args.get("graph") + "\"" : "") + "}");
        requireGraph(index(db));
        index(db).buildVectorGraphAfterCreate();
        memory.record(emit("load", "index").put("n", n).put("seconds", seconds(start)).put("unreachable", unreachable(index(db))));
      }
      if (!args.containsKey("truth"))
        return;
      memory.reset();
      final int[] live = new int[n];
      Arrays.setAll(live, i -> i);
      final int[][] truth = truth(base, live, n, queries, 0, TUNE + EVAL, threads);
      try (final DataOutputStream file = new DataOutputStream(Files.newOutputStream(Path.of(required("truth"))))) {
        for (final int[] rows : truth)
          for (final int row : rows)
            file.writeInt(row);
      }
      memory.record(emit("load", "truth").put("n", n));
    }
  }

  private void search() throws IOException {
    try (final Vectors queries = new Vectors(Path.of(required("queries")));
        final DatabaseFactory factory = new DatabaseFactory(required("db"));
        final Database db = factory.open()) {
      final int[][] truth = readTruth();
      memory.reset();
      final LSMVectorIndex index = index(db);
      requireGraph(index);
      final long start = System.nanoTime();
      index.findNeighborsFromVector(queries.row(0), K);
      final JSONLine open = emit("search", "open").put("first_search_seconds", seconds(start)).put("jvector_provider", jvectorProvider());
      nativeStats(open, index);
      memory.record(open);
      final Search search = (query, effort) -> index.findNeighborsFromVector(query, K, effort);
      final int effort = tune("search", db, queries, truth, search);
      evaluate("search", db, queries, truth, search, effort);
      emit("search", "end").put("rebuilds", stat(index, "graphRebuildCount")).put("unreachable", unreachable(index)).write();
    }
  }

  private boolean nativeWanted() {
    return args.containsKey("graph");
  }

  /** An arm that asked for another graph must not measure JVector in its place. */
  private void requireGraph(final LSMVectorIndex index) {
    if (new VectorIndexReader(index).usesNativeGraph() != nativeWanted())
      throw new IllegalStateException("The index does not have the graph this arm asks for, graph=" + args.get("graph"));
  }

  private static long unreachable(final LSMVectorIndex index) {
    final VectorIndexReader reader = new VectorIndexReader(index);
    if (!reader.usesNativeGraph())
      return reader.jvectorUnreachable();
    final NativeVectorGraph.Walk walk = reader.nativeWalk();
    return walk == null ? -1 : walk.unreached();
  }

  private void nativeStats(final JSONLine line, final LSMVectorIndex index) {
    if (nativeWanted())
      line.put("native_graph_build_ms", stat(index, "nativeGraphBuildMillis")).put("native_graph_builds", stat(index, "nativeGraphBuilds"))
          .put("native_graph_bytes", stat(index, "nativeGraphBytes"));
  }

  /**
   * Adds, updates, and deletes in equal shares, one transaction each at a paced rate, with searches beside them, until the index has built its
   * graph {@code rebuilds} more times. After each build the writes stop while recall is measured against all live rows.
   */
  private void stream() throws Exception {
    final int threads = number("threads", 4);
    final int rate = number("rate", 200);
    final int wanted = number("rebuilds", 5);
    final int checked = number("checked", 200);
    try (final Vectors base = new Vectors(Path.of(required("base")));
        final Vectors queries = new Vectors(Path.of(required("queries")));
        final DatabaseFactory factory = new DatabaseFactory(required("db"));
        final Database db = factory.open()) {
      final int n = (int) db.countType("Doc", false);
      // adds and updates take rows of the file beyond the loaded ones: no more operations than there are of those
      final int maxOps = number("ops", (int) Math.min(6L * n, base.rows - n));
      if (maxOps <= 0)
        throw new IllegalArgumentException("The base file has no rows beyond the " + n + " loaded ones for the stream to write");
      // with a list of points the stream stops after ops operations; without one, after the wanted rebuilds
      final Set<Integer> at = new HashSet<>();
      if (args.containsKey("at"))
        for (final String point : args.get("at").split(","))
          at.add(Integer.parseInt(point));
      if (n + (long) maxOps > base.rows)
        throw new IllegalArgumentException("The stream needs " + (n + (long) maxOps) + " rows, the base file has " + base.rows);
      // ids n.. are the added rows; a live id has its file row, a deleted one -1
      final int[] rowOf = new int[n + maxOps];
      final RID[] ridOf = new RID[n + maxOps];
      Arrays.fill(rowOf, -1);
      for (final Iterator<?> it = db.iterateType("Doc", false); it.hasNext(); ) {
        final Document doc = (Document) ((com.arcadedb.database.Record) it.next());
        rowOf[doc.getInteger("id")] = doc.getInteger("row");
        ridOf[doc.getInteger("id")] = doc.getIdentity();
      }
      final int effort = Integer.parseInt(required("effort"));
      memory.reset();
      final LSMVectorIndex index = index(db);
      requireGraph(index);
      final long opened = System.nanoTime();
      index.findNeighborsFromVector(queries.row(0), K, effort);
      final JSONLine open = emit("stream", "open").put("first_search_seconds", seconds(opened));
      nativeStats(open, index);
      memory.record(open);
      final long startRebuilds = stat(index, "graphRebuildCount");

      final ReentrantReadWriteLock pause = new ReentrantReadWriteLock(true);
      final AtomicBoolean stop = new AtomicBoolean();
      final Latencies searches = new Latencies();
      final Latencies writes = new Latencies();
      final AtomicInteger searchErrors = new AtomicInteger();
      final AtomicInteger pauses = new AtomicInteger();
      final Thread searcher = new Thread(() -> {
        final Random random = new Random(2);
        long due = System.nanoTime();
        int seen = 0;
        while (!stop.get()) {
          due = await(due + 1_000_000_000L / 20);
          pause.readLock().lock();
          try {
            // a checkpoint's pause is ours, not the database's: the schedule starts again after it
            if (seen != pauses.get()) {
              seen = pauses.get();
              due = System.nanoTime();
            }
            index.findNeighborsFromVector(queries.row(random.nextInt(TUNE)), K, effort);
            searches.add(System.nanoTime() - due);
          } catch (final RuntimeException e) {
            searchErrors.incrementAndGet();
            e.printStackTrace();
          } finally {
            pause.readLock().unlock();
          }
        }
      });
      searcher.start();

      final Random random = new Random(1);
      int nextId = n;
      int nextRow = n;
      int ops = 0;
      int writeErrors = 0;
      long rebuildsMeasured = 0;
      int measuredAt = -1;
      long due = System.nanoTime();
      try {
        while (ops < maxOps && (!at.isEmpty() || rebuildsMeasured < wanted)) {
          due = await(due + 1_000_000_000L / rate);
          final int kind = ops % 3;
          int target = -1;
          if (kind != 0)
            do
              target = random.nextInt(nextId);
            while (rowOf[target] < 0);
          final int id = kind == 0 ? nextId : target;
          try {
            if (kind == 2) {
              db.transaction(() -> db.deleteRecord(db.lookupByRID(ridOf[id], true).asDocument()));
              rowOf[id] = -1;
            } else {
              final float[] vector = base.row(nextRow);
              final int row = nextRow;
              if (kind == 0) {
                final RID[] created = new RID[1];
                db.transaction(() -> created[0] = db.newDocument("Doc").set("id", id, "row", row, "vector", vector).save().getIdentity());
                ridOf[id] = created[0];
                nextId++;
              } else
                db.transaction(() -> db.lookupByRID(ridOf[id], true).asDocument().modify().set("row", row, "vector", vector).save());
              rowOf[id] = row;
              nextRow++;
            }
            writes.add(System.nanoTime() - due);
          } catch (final RuntimeException e) {
            writeErrors++;
            e.printStackTrace();
          }
          ops++;

          final long rebuilt = at.isEmpty() && ops % 100 == 0 ? stat(index, "graphRebuildCount") - startRebuilds : rebuildsMeasured;
          final boolean last = ops == maxOps || at.isEmpty() && rebuilt >= wanted;
          if (rebuilt > rebuildsMeasured || at.contains(ops) || last && measuredAt != ops) {
            pause.writeLock().lock();
            try {
              pauses.incrementAndGet();
              rebuildsMeasured = rebuilt;
              measuredAt = ops;
              final JSONLine line = emit("stream", "checkpoint").put("rebuilds", stat(index, "graphRebuildCount") - startRebuilds)
                  .put("ops", ops);
              // memory first: what the measuring below allocates is not the database's
              memory.record(line.put("search", searches.drain()).put("write", writes.drain()), false);
              final long checking = System.nanoTime();
              final int[][] truth = truth(base, rowOf, nextId, queries, TUNE, checked, threads);
              check(line, index, base, queries, rowOf, ridOf, nextId, truth, effort, threads);
              line.put("check_seconds", seconds(checking));
              nativeStats(line, index);
              line.put("unreachable", unreachable(index)).put("delta_rows", stat(index, "deltaVectorsCount")).write();
              memory.reset();
            } finally {
              pause.writeLock().unlock();
            }
            due = System.nanoTime();
          }
        }
      } finally {
        stop.set(true);
        searcher.join();
      }
      final JSONLine end = emit("stream", "end").put("ops", ops).put("ops_wanted", at.isEmpty() ? -1 : maxOps).put("rebuilds", stat(index, "graphRebuildCount") - startRebuilds)
          .put("search_errors", searchErrors.get()).put("write_errors", writeErrors).put("search", searches.drain()).put("write", writes.drain());
      memory.record(end);
    }
  }

  /**
   * With the writes stopped: recall of {@code truth}; live rows that a search for their own vector does not return (a sample of
   * {@code selfsample} of them); and rows returned that are deleted, over all of these searches.
   */
  private void check(final JSONLine line, final LSMVectorIndex index, final Vectors base, final Vectors queries, final int[] rowOf,
      final RID[] ridOf, final int ids, final int[][] truth, final int effort, final int threads) throws Exception {
    final Map<RID, Integer> live = new HashMap<>();
    for (int id = 0; id < ids; id++)
      if (rowOf[id] >= 0)
        live.put(ridOf[id], rowOf[id]);
    int hits = 0;
    int deletedReturned = 0;
    for (int q = 0; q < truth.length; q++)
      for (final Pair<RID, Float> hit : index.findNeighborsFromVector(queries.row(TUNE + q), K, effort)) {
        final Integer row = live.get(hit.getFirst());
        if (row == null)
          deletedReturned++;
        else
          for (final int wanted : truth[q])
            if (wanted == row) {
              hits++;
              break;
            }
      }

    final List<Map.Entry<RID, Integer>> sample = new ArrayList<>(live.entrySet());
    sample.sort(Map.Entry.comparingByValue());
    Collections.shuffle(sample, new Random(3));
    final int checked = Math.min(sample.size(), number("selfsample", 100_000));
    final AtomicInteger next = new AtomicInteger();
    final AtomicInteger missed = new AtomicInteger();
    final AtomicInteger dead = new AtomicInteger();
    try (final ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      final List<Future<?>> workers = new ArrayList<>();
      for (int t = 0; t < threads; t++)
        workers.add(pool.submit(() -> {
          for (int i = next.getAndIncrement(); i < checked; i = next.getAndIncrement()) {
            boolean found = false;
            for (final Pair<RID, Float> hit : index.findNeighborsFromVector(base.row(sample.get(i).getValue()), K, effort)) {
              if (!live.containsKey(hit.getFirst()))
                dead.incrementAndGet();
              found |= hit.getFirst().equals(sample.get(i).getKey());
            }
            if (!found)
              missed.incrementAndGet();
          }
        }));
      for (final Future<?> worker : workers)
        worker.get();
    }
    line.put("recall", (double) hits / (K * truth.length)).put("live_rows", live.size()).put("live_rows_searched_for", checked)
        .put("live_rows_never_returned", missed.get()).put("deleted_rows_returned", deletedReturned + dead.get());
  }

  // ---------------------------------------------------------------- search and recall

  private interface Search {
    List<Pair<RID, Float>> search(float[] query, int effort);
  }

  private int tune(final String arm, final Database db, final Vectors queries, final int[][] truth, final Search search) throws IOException {
    for (final int effort : EFFORTS) {
      final double recall = recall(db, queries, truth, 0, search, effort, null, TUNE);
      emit(arm, "tune").put("effort", effort).put("recall", recall).write();
      if (recall >= TUNE_TARGET || effort == EFFORTS[EFFORTS.length - 1])
        return effort;
    }
    throw new IllegalStateException();
  }

  private void evaluate(final String arm, final Database db, final Vectors queries, final int[][] truth, final Search search,
      final int effort) throws IOException {
    final Latencies latencies = new Latencies();
    final double recall = recall(db, queries, truth, TUNE, search, effort, latencies, EVAL);
    memory.record(emit(arm, "search").put("effort", effort).put("recall", recall).put("search", latencies.drain()));
  }

  private static double recall(final Database db, final Vectors queries, final int[][] truth, final int from, final Search search,
      final int effort, final Latencies latencies) {
    return recall(db, queries, truth, from, search, effort, latencies, truth.length);
  }

  /** recall@10 of {@code count} queries from query {@code from}; {@code truth} starts at query 0, or at {@code from} when it is that short. */
  private static double recall(final Database db, final Vectors queries, final int[][] truth, final int from, final Search search,
      final int effort, final Latencies latencies, final int count) {
    final int offset = truth.length == count ? 0 : from;
    int hits = 0;
    for (int q = 0; q < count; q++) {
      final float[] query = queries.row(from + q);
      final long start = System.nanoTime();
      final List<Pair<RID, Float>> found = search.search(query, effort);
      if (latencies != null)
        latencies.add(System.nanoTime() - start);
      for (final Pair<RID, Float> hit : found) {
        final int row = db.lookupByRID(hit.getFirst(), true).asDocument().getInteger("row");
        for (final int wanted : truth[offset + q])
          if (wanted == row) {
            hits++;
            break;
          }
      }
    }
    return (double) hits / (K * count);
  }

  /** The exact nearest file rows (cosine) of queries {@code from..from+count} among the rows of the live ids. */
  private static int[][] truth(final Vectors base, final int[] rowOf, final int ids, final Vectors queries, final int from, final int count,
      final int threads) {
    final float[][] unit = new float[count][];
    for (int q = 0; q < count; q++)
      unit[q] = normalize(queries.row(from + q));
    final float[][][] scores = new float[threads][count][K];
    final int[][][] rows = new int[threads][count][K];
    final Thread[] workers = new Thread[threads];
    for (int t = 0; t < threads; t++) {
      final int worker = t;
      for (int q = 0; q < count; q++)
        Arrays.fill(scores[t][q], Float.NEGATIVE_INFINITY);
      workers[t] = new Thread(() -> {
        final float[] vector = new float[base.dimensions];
        for (int id = worker; id < ids; id += threads) {
          if (rowOf[id] < 0)
            continue;
          base.read(rowOf[id], vector);
          normalize(vector);
          for (int q = 0; q < count; q++) {
            float dot = 0;
            for (int i = 0; i < vector.length; i++)
              dot += vector[i] * unit[q][i];
            insert(scores[worker][q], rows[worker][q], dot, rowOf[id]);
          }
        }
      });
      workers[t].start();
    }
    for (final Thread worker : workers)
      try {
        worker.join();
      } catch (final InterruptedException e) {
        throw new IllegalStateException(e);
      }
    final int[][] result = new int[count][K];
    for (int q = 0; q < count; q++) {
      final float[] best = new float[K];
      Arrays.fill(best, Float.NEGATIVE_INFINITY);
      for (int t = 0; t < threads; t++)
        for (int i = 0; i < K; i++)
          insert(best, result[q], scores[t][q][i], rows[t][q][i]);
    }
    return result;
  }

  /** Keeps {@code scores} descending, its {@code rows} beside it. */
  private static void insert(final float[] scores, final int[] rows, final float score, final int row) {
    int i = scores.length - 1;
    if (score <= scores[i])
      return;
    for (; i > 0 && scores[i - 1] < score; i--) {
      scores[i] = scores[i - 1];
      rows[i] = rows[i - 1];
    }
    scores[i] = score;
    rows[i] = row;
  }

  private static float[] normalize(final float[] v) {
    double sum = 0;
    for (final float x : v)
      sum += (double) x * x;
    final float scale = (float) (1 / Math.sqrt(sum));
    for (int i = 0; i < v.length; i++)
      v[i] *= scale;
    return v;
  }

  private int[][] readTruth() throws IOException {
    final int[][] truth = new int[TUNE + EVAL][K];
    try (final DataInputStream file = new DataInputStream(Files.newInputStream(Path.of(required("truth"))))) {
      for (final int[] rows : truth)
        for (int i = 0; i < K; i++)
          rows[i] = file.readInt();
    }
    return truth;
  }

  // ---------------------------------------------------------------- helpers

  private static LSMVectorIndex index(final Database db) {
    final Schema schema = db.getSchema();
    return (LSMVectorIndex) ((TypeIndex) schema.getIndexByName(INDEX)).getIndexesOnBuckets()[0];
  }

  private static long stat(final LSMVectorIndex index, final String name) {
    return index.getStats().get(name);
  }

  private static String jvectorProvider() {
    return VectorizationProvider.getInstance().getClass().getSimpleName();
  }

  private static double seconds(final long start) {
    return (System.nanoTime() - start) / 1e9;
  }

  private static long await(final long due) {
    for (long left = due - System.nanoTime(); left > 0; left = due - System.nanoTime())
      LockSupport.parkNanos(left);
    return due;
  }

  private JSONLine emit(final String arm, final String phase) {
    return new JSONLine(new JSONObject().put("arm", args.getOrDefault("label", arm)).put("phase", phase));
  }

  private final class JSONLine {
    private final JSONObject json;

    private JSONLine(final JSONObject json) {
      this.json = json;
    }

    JSONLine put(final String key, final Object value) {
      json.put(key, value);
      return this;
    }

    void write() throws IOException {
      try (final PrintStream stream = new PrintStream(Files.newOutputStream(out, StandardOpenOption.CREATE,
          StandardOpenOption.APPEND), true)) {
        stream.println(json.toString());
      }
      System.out.println(json);
    }
  }

  private static final class Latencies {
    private long[] nanos = new long[1024];
    private int    size;

    synchronized void add(final long value) {
      if (size == nanos.length)
        nanos = Arrays.copyOf(nanos, size * 2);
      nanos[size++] = value;
    }

    /** Count, p50, p99, and the slowest in microseconds since the last call. */
    synchronized JSONObject drain() {
      final long[] sorted = Arrays.copyOf(nanos, size);
      Arrays.sort(sorted);
      final JSONObject json = new JSONObject().put("count", size);
      if (size > 0)
        json.put("p50_us", sorted[size / 2] / 1000).put("p99_us", sorted[(int) (size * 0.99)] / 1000)
            .put("max_us", sorted[size - 1] / 1000);
      size = 0;
      return json;
    }
  }

  /**
   * Samples this process every 50 ms. The heap is fixed and touched at start ({@code -Xms} = {@code -Xmx}, {@code -XX:+AlwaysPreTouch}), so
   * anonymous memory above the heap size is what lies outside the heap: the JVM's own, direct buffers, and native libraries.
   */
  private static final class Memory {
    private volatile long peakAnonKiB;
    private volatile long peakHeapBytes;
    private          long since = System.nanoTime();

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
      peakAnonKiB = Math.max(peakAnonKiB, statusKiB("RssAnon:"));
      peakHeapBytes = Math.max(peakHeapBytes, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }

    synchronized void reset() {
      peakAnonKiB = 0;
      peakHeapBytes = 0;
      since = System.nanoTime();
      sample();
    }

    void record(final JSONLine line) throws IOException {
      record(line, true);
      line.write();
    }

    /** Adds the peaks since the last {@link #reset()} to the line. */
    synchronized void record(final JSONLine line, final boolean liveHeap) {
      sample();
      final long heap = Runtime.getRuntime().maxMemory();
      // since the last reset or record
      line.put("phase_seconds", (System.nanoTime() - since) / 1e9).put("heap_max_bytes", heap).put("peak_heap_used_bytes", peakHeapBytes).put("peak_anon_bytes", peakAnonKiB * 1024)
          .put("peak_outside_heap_bytes", Math.max(0, peakAnonKiB * 1024 - heap)).put("cgroup_peak_bytes", cgroupPeak());
      if (liveHeap) {
        System.gc();
        line.put("live_heap_after_gc_bytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
      }
      since = System.nanoTime();
    }

    private static long statusKiB(final String key) {
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/status")))
          if (line.startsWith(key))
            return Long.parseLong(line.substring(key.length()).replace("kB", "").trim());
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
      return 0;
    }

    private static long cgroupPeak() {
      try {
        for (final String line : Files.readAllLines(Path.of("/proc/self/cgroup")))
          if (line.startsWith("0::"))
            return Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup" + line.substring(3), "memory.peak")).trim());
      } catch (final IOException | NumberFormatException e) {
        return -1;
      }
      return -1;
    }
  }

  /** A file of float vectors: two little-endian ints (rows, dimensions), then the rows. Mapped, so it is not anonymous memory. */
  private static final class Vectors implements AutoCloseable {
    private static final ValueLayout.OfFloat FLOAT = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private final Arena         arena = Arena.ofShared();
    private final MemorySegment map;
    final         int           dimensions;
    final         long          rows;

    Vectors(final Path file) throws IOException {
      try (final FileChannel channel = FileChannel.open(file)) {
        map = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      }
      dimensions = map.get(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), 4);
      // from the size: a prefix of a file keeps the header of the whole one
      rows = (map.byteSize() - 8) / (4L * dimensions);
    }

    void read(final long row, final float[] into) {
      MemorySegment.copy(map, FLOAT, 8 + row * 4 * dimensions, into, 0, dimensions);
    }

    float[] row(final long row) {
      final float[] vector = new float[dimensions];
      read(row, vector);
      return vector;
    }

    @Override
    public void close() {
      arena.close();
    }
  }
}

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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.index.vector.LSMVectorIndex;
import com.arcadedb.index.vector.NativeVectorGraph;
import com.arcadedb.index.vector.VectorIndexReader;
import com.arcadedb.index.vector.VectorIndexSizes;
import com.arcadedb.index.vector.diskann.kit.KitData.Live;
import com.arcadedb.index.vector.diskann.kit.KitData.Vectors;
import com.arcadedb.index.vector.diskann.kit.KitMeasure.Latencies;
import com.arcadedb.index.vector.diskann.kit.KitMeasure.Memory;
import com.arcadedb.index.vector.diskann.kit.KitMeasure.Usage;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Type;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.utility.Pair;
import io.github.jbellis.jvector.vector.VectorizationProvider;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * The measuring program of kits e and f: one mode of one arm per process, {@code KitE MODE key=value ...}. Every result is one JSON line appended
 * to {@code out}. {@code KitSummary} turns the lines into the tables. kit/run_ab_e.sh says which modes a group runs, in which order.
 */
public final class KitE {
  private static final int    K     = KitData.K;
  private static final String INDEX = "Doc[vector]";
  /** Search beams of the full curve. */
  static final int[]          CURVE = { 10, 16, 24, 32, 40, 48, 64, 80, 96, 128, 160, 192, 256, 384, 512, 768 };
  private static final int    MAX_EFFORT = 4096;
  /** Exit code of an arm this build does not have. */
  private static final int    SKIPPED = 3;

  private final Map<String, String> args;
  private final Path                out;
  private final String              arm;
  private final Memory              memory = new Memory();
  /** Candidates of a search that rescores them on the stored vectors; 0 for none, which is what every run but {@code rescore} takes. */
  private volatile int              candidates;

  private KitE(final Map<String, String> args) {
    this.args = args;
    this.out = Path.of(text("out"));
    this.arm = args.getOrDefault("arm", "all");
  }

  public static void main(final String[] argv) throws Exception {
    final Map<String, String> args = new HashMap<>();
    for (int i = 1; i < argv.length; i++) {
      final int equals = argv[i].indexOf('=');
      args.put(argv[i].substring(0, equals), argv[i].substring(equals + 1));
    }
    try {
      run(argv[0], args);
    } catch (final Throwable e) {
      e.printStackTrace();
      System.exit(1);
    }
    // a background rebuild that nobody waits for must not keep the process
    System.exit(0);
  }

  private static void run(final String mode, final Map<String, String> args) throws Exception {
    final KitE kit = new KitE(args);
    switch (mode) {
      case "rows" -> kit.rows();
      case "truth" -> kit.truth();
      case "build" -> kit.build();
      case "curve" -> kit.curve();
      case "match" -> KitSummary.match(kit.out);
      case "ceiling" -> kit.ceiling();
      case "tune" -> kit.tune();
      case "search" -> kit.search();
      case "write" -> kit.write();
      case "churn" -> kit.churn();
      case "prepare" -> kit.prepare();
      case "open" -> kit.open();
      case "still" -> kit.still();
      case "filter" -> kit.filter();
      case "summary" -> KitSummary.write(args);
      default -> throw new IllegalArgumentException("Unknown mode " + mode);
    }
    for (final JSONObject step : kit.memory.steps())
      kit.emit(step.put("arm", kit.arm));
  }

  // ---------------------------------------------------------------- arguments and lines

  private String text(final String key) {
    final String value = args.get(key);
    if (value == null)
      throw new IllegalArgumentException("Missing " + key + "=");
    return value;
  }

  private int number(final String key) {
    return Integer.parseInt(text(key));
  }

  private double real(final String key) {
    return Double.parseDouble(text(key));
  }

  private JSONObject line(final String phase) {
    return new JSONObject().put("arm", arm).put("phase", phase);
  }

  private void emit(final JSONObject line) throws IOException {
    Files.writeString(out, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.out.println(line);
  }

  /** The point ({@code int8}, {@code binary}) whose target this arm was tuned to, and its effort, put into {@code line}. */
  private int workingEffort(final JSONObject line) throws IOException {
    JSONObject tuned = null;
    for (final JSONObject one : KitSummary.lines(out))
      if (arm.equals(one.getString("arm")) && "effort".equals(one.getString("phase")))
        tuned = one;
    if (tuned == null)
      throw new IllegalStateException("no effort for " + arm + ": it was not tuned");
    line.put("point", tuned.getString("point")).put("effort", tuned.getInt("effort"));
    return tuned.getInt("effort");
  }

  /**
   * How many rows a rescoring search of this arm scores again: {@code max(10 k, effort)} with the larger effort of the two sides of the pair,
   * so that both sides score the same number.
   */
  private int rescoreCandidates(final String point) throws IOException {
    int most = 10 * K;
    for (final JSONObject one : KitSummary.lines(out))
      if ("effort".equals(one.getString("phase")) && point.equals(one.getString("point")) && !"jvector-float".equals(one.getString("arm")))
        most = Math.max(most, one.getInt("effort"));
    return most;
  }

  // ---------------------------------------------------------------- arms

  private boolean cosine() {
    return text("similarity").equals("COSINE");
  }

  private boolean diskann() {
    return arm.startsWith("diskann");
  }

  /** The METADATA of the arm's index. */
  private JSONObject metadata(final int dimensions) {
    final JSONObject json = new JSONObject().put("dimensions", dimensions).put("similarity", text("similarity")).put("maxConnections", number("degree"))
        .put("beamWidth", number("beam"));
    if (diskann()) {
      json.put("graphImplementation", "diskann");
      final int bits = Integer.parseInt(arm.substring("diskann-".length()));
      if (bits != 8)
        json.put(text("bits_key"), bits);
    } else {
      final String[] parts = arm.split("-");
      json.put("addHierarchy", true).put("quantization", parts[1].equals("float") ? "NONE" : parts[1].toUpperCase());
      if (parts.length > 2)
        json.put("storeVectorsInGraph", true);
    }
    return json;
  }

  private static LSMVectorIndex index(final Database db) {
    return (LSMVectorIndex) ((TypeIndex) db.getSchema().getIndexByName(INDEX)).getIndexesOnBuckets()[0];
  }

  /** The opened index, refused when it is not the one this arm is named after: an arm must not measure the other index in its place. */
  private LSMVectorIndex checkedIndex(final Database db) {
    final LSMVectorIndex index = index(db);
    if (new VectorIndexReader(index).usesNativeGraph() != diskann())
      throw new IllegalStateException("The index does not have the graph of " + arm);
    return index;
  }

  private static long stat(final LSMVectorIndex index, final String name) {
    return index.getStats().getOrDefault(name, 0L);
  }

  private static long unreachable(final LSMVectorIndex index) {
    final VectorIndexReader reader = new VectorIndexReader(index);
    if (!reader.usesNativeGraph())
      return reader.jvectorUnreachable();
    final NativeVectorGraph.Walk walk = reader.nativeWalk();
    return walk == null ? -1 : walk.unreached();
  }

  /** What the index holds in memory. */
  private void sizes(final JSONObject line, final LSMVectorIndex index) {
    final VectorIndexSizes sizes = new VectorIndexSizes(index);
    if (diskann())
      line.put("native_graph_bytes", stat(index, "nativeGraphBytes"));
    else
      line.put("jvector_graph_bytes", sizes.jvectorGraphBytes()).put("jvector_graph_kind", sizes.jvectorGraphKind())
          .put("jvector_vector_cache_bytes", sizes.vectorCacheBytes()).put("jvector_binary_code_bytes", sizes.binaryCodeBytes());
    line.put("location_index_bytes", stat(index, "estimatedLocationIndexBytes"));
  }

  /** Bytes of the files of the database: rows, index pages, graph, and the write-ahead log. */
  private static void files(final JSONObject line, final Path database) throws IOException {
    long rows = 0;
    long pages = 0;
    long graph = 0;
    long log = 0;
    long other = 0;
    try (final Stream<Path> all = Files.walk(database)) {
      for (final Path file : (Iterable<Path>) all.filter(Files::isRegularFile)::iterator) {
        final String name = file.getFileName().toString();
        final long size = Files.size(file);
        if (name.endsWith(".wal"))
          log += size;
        else if (name.endsWith(".bucket"))
          rows += size;
        else if (name.contains(".diskann") || name.contains("vecgraph") || name.contains("vecordmap") || name.contains("vecpq"))
          graph += size;
        else if (name.contains("lsmvec"))
          pages += size;
        else
          other += size;
      }
    }
    line.put("row_file_bytes", rows).put("index_page_file_bytes", pages).put("graph_file_bytes", graph).put("log_file_bytes", log)
        .put("other_file_bytes", other);
  }

  /** Every page and file of the database on the disk, so that what one index syncs and the other leaves to later costs both the same. */
  private static void makeDurable(final Database db, final Path database) throws IOException {
    final DatabaseInternal internal = (DatabaseInternal) db;
    internal.getPageManager().waitAllPagesOfDatabaseAreFlushed(db);
    try (final Stream<Path> all = Files.walk(database)) {
      for (final Path file : (Iterable<Path>) all.filter(Files::isRegularFile)::iterator)
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
          channel.force(true);
        }
    }
  }

  // ---------------------------------------------------------------- rows, truth, build

  /** The database without an index, and the place of every row. */
  private void rows() throws IOException {
    final int n = number("n");
    try (final Vectors base = new Vectors(Path.of(text("base"))); final DatabaseFactory factory = new DatabaseFactory(text("db"));
        final Database db = factory.create();
        final DataOutputStream places = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(text("rids"))), 1 << 20))) {
      final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
      type.createProperty("id", Type.INTEGER);
      type.createProperty("row", Type.INTEGER);
      final Property vector = type.createProperty("vector", Type.ARRAY_OF_FLOATS);
      if (number("row_bits") == 16)
        vector.setEncoding("FLOAT16");
      places.writeInt(type.getBuckets(false).getFirst().getFileId());
      places.writeInt(n);
      final long start = System.nanoTime();
      for (int from = 0; from < n; from += 1000) {
        db.begin();
        for (int i = from; i < Math.min(n, from + 1000); i++)
          places.writeLong(db.newDocument("Doc").set("id", i, "row", i, "vector", base.row(i)).save().getIdentity().getPosition());
        db.commit();
      }
      emit(line("rows").put("n", n).put("seconds", KitMeasure.seconds(System.nanoTime() - start)));
    }
  }

  private void truth() throws IOException {
    final int n = number("n");
    try (final Vectors base = new Vectors(Path.of(text("base"))); final Vectors queries = new Vectors(Path.of(text("queries")))) {
      final int[] rowOf = new int[n];
      for (int i = 0; i < n; i++)
        rowOf[i] = i;
      final long start = System.nanoTime();
      KitData.writeTruth(Path.of(text("truth")), KitData.truth(cosine(), base, rowOf, n, null, queries, 0, 2 * number("q"), number("threads")));
      emit(line("truth").put("n", n).put("queries", number("q")).put("seconds", KitMeasure.seconds(System.nanoTime() - start)));
    }
  }

  /**
   * From {@code CREATE INDEX} on a type that holds its rows, to a graph that holds every row and is in its file. The rows are read once
   * before, so that both indexes find them in the file cache.
   */
  private void build() throws IOException {
    final Path path = Path.of(text("db"));
    final JSONObject line = line("build");
    try (final Vectors base = new Vectors(Path.of(text("base"))); final DatabaseFactory factory = new DatabaseFactory(path.toString())) {
      final JSONObject metadata = metadata(base.dimensions);
      try (final Database db = factory.open()) {
        long n = 0;
        for (final var it = db.iterateType("Doc", false); it.hasNext(); it.next())
          n++;
        System.gc();
        memory.reset();
        memory.phase("build");
        memory.phaseWhen(() -> graphBytes(path) > 65_536, "save");
        final Usage start = Usage.now();
        try {
          db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA " + metadata);
        } catch (final RuntimeException e) {
          if (diskann() && !arm.equals("diskann-8") && String.valueOf(e.getMessage()).contains(text("bits_key"))) {
            emit(line("skipped").put("reason", "this build has no such codes: CREATE INDEX does not know " + text("bits_key")));
            System.exit(SKIPPED);
          }
          throw e;
        }
        final Usage created = Usage.now();
        final LSMVectorIndex index = checkedIndex(db);
        final VectorIndexSizes sizes = new VectorIndexSizes(index);
        // nothing to do when CREATE INDEX has built the graph
        final long buildsInCreate = diskann() ? stat(index, "nativeGraphBuilds") : sizes.rebuilds();
        if (diskann())
          index.buildVectorGraphIfPending(null);
        else
          index.buildVectorGraphIfPending(null);
        final boolean saved = diskann() ? stat(index, "nativeGraphSaves") > 0 && hasFile(path, ".diskann") :
            stat(index, "persistedGraphNodeCount") == n;
        final Usage complete = Usage.now();
        makeDurable(db, path);
        final Usage durable = Usage.now();
        memory.end();
        final Usage used = complete.since(start);
        final Usage all = durable.since(start);
        line.put("n", n).put("metadata", metadata).put("graph_saved", saved).put("create_index_seconds", created.since(start).wall())
            .put("complete_seconds", used.wall()).put("on_disk_seconds", all.wall()).put("cpu_seconds", used.cpu())
            .put("mean_cores", Math.round(100.0 * used.cpuNanos() / used.nanos()) / 100.0)
            .put("build_threads", stat(index, "graphBuildParallelism")).put("written_bytes", all.writeCalls())
            .put("written_back_bytes", all.writtenBack())
            .put("builds", diskann() ? stat(index, "nativeGraphBuilds") : sizes.rebuilds()).put("builds_in_create_index", buildsInCreate);
        if (diskann())
          line.put("reader_threads", stat(index, "nativeGraphReaderThreads")).put("native_build_ms", stat(index, "nativeGraphBuildMillis"));
        memory.peaks(line);
        Memory.held(line);
        sizes(line, index);
        line.put("unreachable", unreachable(index));
        if (diskann() && !arm.equals("diskann-8")) {
          // a setting that was taken and ignored would measure 8 bits under another name
          final double bits = Double.parseDouble(arm.substring("diskann-".length()));
          final double rowBytes = (double) line.getLong("native_graph_bytes") / n;
          final double most = base.dimensions * bits / 8 + (number("degree") + 2) * 4 + 64 + 0.25 * base.dimensions * bits / 8;
          if (rowBytes > most)
            throw new IllegalStateException(arm + " takes " + rowBytes + " native bytes per row, more than " + bits + "-bit codes and links need");
          // 16 and 32 bits hold the vector itself: less than it would be narrower codes under this name. A graph that was not saved (no memory
          // for it) has no bytes, and is the arm's result
          if (saved && bits >= 16 && rowBytes < base.dimensions * bits / 8)
            throw new IllegalStateException(arm + " takes " + rowBytes + " native bytes per row, less than its " + bits + "-bit vectors");
        }
      }
      files(line, path);
      emit(line);
    }
  }

  private int[][] tuningTruth() throws IOException {
    return Arrays.copyOfRange(KitData.readTruth(Path.of(text("truth"))), 0, number("q"));
  }

  private static long graphBytes(final Path database) {
    final File[] files = database.toFile().listFiles();
    long bytes = 0;
    if (files != null)
      for (final File file : files) {
        final String name = file.getName();
        if (name.contains(".diskann") || name.contains("vecgraph"))
          bytes += file.length();
      }
    return bytes;
  }

  private static boolean hasFile(final Path database, final String extension) throws IOException {
    try (final Stream<Path> all = Files.list(database)) {
      return all.anyMatch(f -> f.getFileName().toString().endsWith(extension));
    }
  }

  // ---------------------------------------------------------------- an opened database

  private interface Body {
    void run(Database db, LSMVectorIndex index, Vectors base, Vectors queries, Live live) throws Exception;
  }

  private void opened(final int room, final Body body) throws Exception {
    try (final Vectors base = new Vectors(Path.of(text("base"))); final Vectors queries = new Vectors(Path.of(text("queries")));
        final DatabaseFactory factory = new DatabaseFactory(text("db"))) {
      memory.phase("load");
      final Database db = factory.open();
      final Usage start;
      try {
        final Live live = new Live(Path.of(text("rids")), room);
        body.run(db, checkedIndex(db), base, queries, live);
      } finally {
        memory.phase("close");
        start = Usage.now();
        db.close();
      }
      final Usage used = Usage.now().since(start);
      memory.end();
      emit(line("close").put("seconds", used.wall()).put("cpu_seconds", used.cpu()));
    }
  }

  /**
   * The search of every phase: with rescoring off on a quantized index ({@code rerank} 0), or on, with {@link #candidates} rows scored on the
   * stored vectors and the nearest {@code K} of them kept. A float index has no codes and searches the same way both times.
   */
  private List<Pair<RID, Float>> find(final LSMVectorIndex index, final float[] query, final int effort, final Set<RID> allowed) {
    final int rescored = arm.equals("jvector-float") ? 0 : candidates;
    final List<Pair<RID, Float>> found = index.findNeighbors(query, rescored > 0 ? rescored : K, effort, rescored > 0 ? 1 : 0, allowed,
        WorkGuard.forCommandDeadline(null));
    return found.size() > K ? found.subList(0, K) : found;
  }

  private static long storedReads(final LSMVectorIndex index) {
    return stat(index, "rerankStoredVectorReads") + stat(index, "nativeGraphStoredVectorReads");
  }

  /**
   * Searches with the queries that are not measured, until {@code warm} seconds are over and each was used once: fills the caches that
   * searches fill, and lets the JVM compile.
   */
  private void warmUp(final LSMVectorIndex index, final Vectors queries, final int effort) {
    // past the queries that tune (the first q) and those that score (the next q)
    final int from = 2 * number("q");
    final long start = System.nanoTime();
    final long until = start + (long) (real("warm") * 1e9);
    for (int i = 0; ; i++) {
      final long now = System.nanoTime();
      if (now >= until && i >= queries.rows - from || now >= start + (long) (20 * real("warm") * 1e9))
        return;
      find(index, queries.row(from + i % (queries.rows - from)), effort, null);
    }
  }

  private static int hits(final Live live, final List<Pair<RID, Float>> found, final int[] truth) {
    int hits = 0;
    for (final Pair<RID, Float> hit : found) {
      final int row = live.rowAt(hit.getFirst());
      if (row >= 0)
        for (final int wanted : truth)
          if (wanted == row) {
            hits++;
            break;
          }
    }
    return hits;
  }

  /** recall@10 of queries {@code from..} against {@code truth}, on several threads. */
  private double recall(final LSMVectorIndex index, final Vectors queries, final Live live, final int from, final int[][] truth, final int effort,
      final Set<RID> allowed) {
    final AtomicInteger next = new AtomicInteger();
    final AtomicLong hits = new AtomicLong();
    onThreads(number("threads"), () -> {
      for (int q = next.getAndIncrement(); q < truth.length; q = next.getAndIncrement())
        hits.addAndGet(hits(live, find(index, queries.row(from + q), effort, allowed), truth[q]));
    });
    return hits.get() / (double) (K * truth.length);
  }

  private interface Work {
    void run() throws Exception;
  }

  private static void onThreads(final int count, final Work work) {
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final List<Thread> threads = new ArrayList<>();
    for (int t = 0; t < count; t++) {
      final Thread thread = new Thread(() -> {
        try {
          work.run();
        } catch (final Throwable e) {
          failure.compareAndSet(null, e);
        }
      });
      threads.add(thread);
      thread.start();
    }
    for (final Thread thread : threads)
      join(thread);
    if (failure.get() != null)
      throw new IllegalStateException(failure.get());
  }

  private static void join(final Thread thread) {
    try {
      thread.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------------------------------------------------------------- recall by effort

  /** The full curve: recall and the time of one search at a time, for every effort of {@link #CURVE}. */
  private void curve() throws Exception {
    opened(0, (db, index, base, queries, live) -> {
      final int[][] truth = tuningTruth();
      index.findNeighborsFromVector(queries.row(queries.rows - 1), K, 100);
      warmUp(index, queries, 100);
      for (final int effort : CURVE) {
        final Latencies latencies = new Latencies();
        int hits = 0;
        for (int q = 0; q < truth.length; q++) {
          final float[] query = queries.row(q);
          final long start = System.nanoTime();
          final List<Pair<RID, Float>> found = index.findNeighborsFromVector(query, K, effort);
          latencies.add(System.nanoTime() - start);
          hits += hits(live, found, truth[q]);
        }
        emit(line("curve").put("effort", effort).put("recall", hits / (double) (K * truth.length)).put("search", latencies.drain()));
      }
    });
  }

  /** The highest recall that this arm reaches at any effort, on the tuning queries, without rescoring. */
  private void ceiling() throws Exception {
    opened(0, (db, index, base, queries, live) -> {
      final double recall = recall(index, queries, live, 0, tuningTruth(), MAX_EFFORT, null);
      emit(line("ceiling").put("effort", MAX_EFFORT).put("recall", recall));
    });
  }

  /** The effort whose recall is closest to the common one, for every point this arm takes part in. */
  private void tune() throws Exception {
    opened(0, (db, index, base, queries, live) -> {
      final int[][] truth = tuningTruth();
      for (final JSONObject target : KitSummary.lines(out)) {
        if (!"target".equals(target.getString("phase")) || !target.getJSONArray("arms").toList().contains(arm))
          continue;
        final double wanted = target.getDouble("recall");
        final Map<Integer, Double> seen = new HashMap<>();
        int low = K;
        int high = MAX_EFFORT;
        // the smallest effort that reaches it
        while (low < high) {
          final int middle = (low + high) >>> 1;
          final double recall = recall(index, queries, live, 0, truth, middle, null);
          seen.put(middle, recall);
          if (recall >= wanted)
            high = middle;
          else
            low = middle + 1;
        }
        for (final int near : new int[] { low - 1, low })
          if (near >= K && !seen.containsKey(near))
            seen.put(near, recall(index, queries, live, 0, truth, near, null));
        int best = low;
        for (final Map.Entry<Integer, Double> one : seen.entrySet()) {
          final double distance = Math.abs(one.getValue() - wanted);
          final double held = Math.abs(seen.get(best) - wanted);
          // of efforts that answer alike, the smallest: a beam below an index's own least one changes nothing
          if (distance < held || distance == held && one.getKey() < best)
            best = one.getKey();
        }
        emit(line("effort").put("point", target.getString("point")).put("effort", best).put("recall", seen.get(best)));
      }
    });
  }

  // ---------------------------------------------------------------- search

  private void search() throws Exception {
    opened(0, (db, index, base, queries, live) -> {
      // held out: none of these queries tuned an effort
      final int scoring = number("q");
      final int[][] truth = Arrays.copyOfRange(KitData.readTruth(Path.of(text("truth"))), scoring, 2 * scoring);
      memory.reset();
      // the first search reads the graph
      find(index, queries.row(queries.rows - 1), 100, null);
      memory.phase("search");
      final JSONObject tuned = new JSONObject();
      final int effort = workingEffort(tuned);
      final String point = tuned.getString("point");
      for (final boolean rescore : "true".equals(args.get("rescore")) ? new boolean[] { false, true } : new boolean[] { false }) {
        candidates = rescore ? rescoreCandidates(point) : 0;
        final long readBefore = storedReads(index);
        warmUp(index, queries, effort);
        for (final int threads : new int[] { 1, 2, 4 }) {
          final AtomicInteger next = new AtomicInteger();
          final Latencies all = new Latencies();
          memory.detail(false);
          final Usage start = Usage.now();
          final long until = start.nanos() + (long) (real("seconds") * 1e9);
          onThreads(threads, () -> {
            final Latencies mine = new Latencies();
            for (int i = next.getAndIncrement(); i < truth.length || System.nanoTime() < until; i = next.getAndIncrement()) {
              final float[] query = queries.row(scoring + i % truth.length);
              final long from = System.nanoTime();
              find(index, query, effort, null);
              mine.add(System.nanoTime() - from);
            }
            all.addAll(mine);
          });
          final Usage used = Usage.now().since(start);
          memory.detail(true);
          final int count = all.size();
          emit(line("search").put("rescore", rescore).put("point", point).put("effort", effort).put("threads", threads).put("search", all.drain())
              .put("cpu_us_per_search", Math.round(used.cpuNanos() / 100.0 / count) / 10.0)
              .put("searches_per_second", Math.round(10 * count / used.wall()) / 10.0));
        }
        final double found = recall(index, queries, live, scoring, truth, effort, null);
        emit(line("recall").put("rescore", rescore).put("point", point).put("effort", effort).put("candidates", candidates).put("recall", found)
            .put("stored_vectors_read", storedReads(index) - readBefore));
      }
      candidates = 0;
      final JSONObject held = line("memory");
      memory.peaks(held);
      Memory.held(held);
      sizes(held, index);
      held.put("jvector_provider", VectorizationProvider.getInstance().getClass().getSimpleName()).put("cores_allowed", allowedCores());
      emit(held);
    });
  }

  private static String allowedCores() throws IOException {
    for (final String line : Files.readAllLines(Path.of("/proc/self/status")))
      if (line.startsWith("Cpus_allowed_list:"))
        return line.substring(18).trim();
    return "?";
  }

  // ---------------------------------------------------------------- writes

  private interface Change {
    void run();
  }

  /** One transaction, again when the database asks for it; the retries are counted. */
  private static void commit(final Database db, final Change change, final AtomicInteger retries) {
    while (true)
      try {
        db.begin();
        change.run();
        db.commit();
        return;
      } catch (final NeedRetryException e) {
        if (db.isTransactionActive())
          db.rollback();
        if (retries.incrementAndGet() > 100_000)
          throw e;
      }
  }

  /** How often the JVector graph is rebuilt beside the work, and for how long. */
  private static final class RebuildWatch implements AutoCloseable {
    private final VectorIndexSizes sizes;
    private final long             before;
    private final Thread           thread;
    private volatile boolean       stop;
    private volatile long          nanos;

    RebuildWatch(final LSMVectorIndex index) {
      sizes = new VectorIndexSizes(index);
      before = sizes.rebuilds();
      thread = new Thread(() -> {
        long last = System.nanoTime();
        while (!stop) {
          LockSupport.parkNanos(5_000_000);
          final long now = System.nanoTime();
          if (sizes.rebuilding())
            nanos += now - last;
          last = now;
        }
      });
      thread.setDaemon(true);
      thread.start();
    }

    void record(final JSONObject line) {
      line.put("rebuilds", sizes.rebuilds() - before).put("rebuild_seconds", KitMeasure.seconds(nanos));
    }

    @Override
    public void close() {
      stop = true;
      join(thread);
    }
  }

  /**
   * Waits until every row is in the graph and nothing is rebuilt, for DiskANN3 until the deleted rows are out of it. False when the limit came
   * first.
   */
  private boolean settle(final LSMVectorIndex index) {
    final VectorIndexSizes sizes = new VectorIndexSizes(index);
    final long until = System.nanoTime() + (long) ((diskann() ? Math.max(600, real("settle")) : real("settle")) * 1e9);
    if (diskann()) {
      while (stat(index, "nativeGraphDeadRows") > 0 && System.nanoTime() < until)
        LockSupport.parkNanos(1_000_000);
      return stat(index, "nativeGraphDeadRows") == 0;
    }
    int quiet = 0;
    while (System.nanoTime() < until) {
      quiet = sizes.complete() ? quiet + 1 : 0;
      if (quiet >= 3)
        return true;
      LockSupport.parkNanos(20_000_000);
    }
    return false;
  }

  /** The next rows of the file, read before the clock starts. */
  private static final class Fresh {
    private final Vectors base;
    private       int     row;

    Fresh(final Vectors base, final int row) {
      this.base = base;
      this.row = row;
    }

    synchronized int take(final int count) {
      final int first = row;
      row += count;
      if (row > base.rows)
        throw new IllegalStateException("the file of vectors has no more rows to write");
      return first;
    }

    float[][] vectors(final int first, final int count) {
      final float[][] vectors = new float[count][];
      for (int i = 0; i < count; i++)
        vectors[i] = base.row(first + i);
      return vectors;
    }
  }

  /** Writes of one kind: {@code count} rows in one commit; the time of the transaction alone goes to {@code latencies}. */
  private static void writeRows(final Database db, final Live live, final Fresh fresh, final String kind, final int count, final int[] targets,
      final Latencies latencies, final AtomicInteger retries) {
    final int first = kind.equals("delete") ? 0 : fresh.take(count);
    final float[][] vectors = kind.equals("delete") ? null : fresh.vectors(first, count);
    final RID[] rids = new RID[count];
    if (!kind.equals("insert"))
      for (int i = 0; i < count; i++)
        rids[i] = live.rid(targets[i]);
    final int firstId = live.ids;
    final long start = System.nanoTime();
    commit(db, () -> {
      for (int i = 0; i < count; i++)
        switch (kind) {
          case "insert" -> rids[i] = db.newDocument("Doc").set("id", firstId + i, "row", first + i, "vector", vectors[i]).save().getIdentity();
          case "update" -> db.lookupByRID(rids[i], true).asDocument().modify().set("row", first + i, "vector", vectors[i]).save();
          default -> db.deleteRecord(db.lookupByRID(rids[i], true).asDocument());
        }
    }, retries);
    latencies.add(System.nanoTime() - start);
    for (int i = 0; i < count; i++)
      switch (kind) {
        case "insert" -> live.insert(first + i, rids[i]);
        case "update" -> live.update(targets[i], first + i);
        default -> live.delete(targets[i]);
      }
  }

  /** {@code count} different live ids, none of the first {@code reserved}. */
  private static int[] pick(final Live live, final Random random, final int count, final int reserved) {
    final Set<Integer> picked = new HashSet<>();
    final int[] ids = new int[count];
    while (picked.size() < count) {
      final int id = reserved + random.nextInt(live.ids - reserved);
      if (live.rowOf[id] >= 0 && picked.add(id))
        ids[picked.size() - 1] = id;
    }
    return ids;
  }

  /**
   * One kind of write with one size of commit, on its own copy of the database, twice as many times: first alone, then, once the index has
   * caught up, beside a thread that searches (100 a second) and one that updates one row at a time (20 a second) of rows nobody else writes.
   */
  private void write() throws Exception {
    final String kind = text("op");
    final int wanted = number("batch");
    final int n = number("n");
    final int reserved = Math.min(1000, n / 10);
    // a third of the rows at most in each of the two parts; the smoke's commits are smaller for that
    final int most = (int) (0.35 * n);
    final int batch = Math.min(wanted, most);
    final int commits = Math.max(1, Math.min(wanted == 1 ? 10_000 : wanted == 100 ? 300 : 10, most / batch));
    opened(2 * commits * batch, (db, index, base, queries, live) -> {
      final JSONObject line = line("write").put("op", kind).put("rows_per_commit", batch).put("rows_per_commit_wanted", wanted).put("commits", commits)
          .put("rows", (long) commits * batch);
      final int effort = workingEffort(line);
      find(index, queries.row(0), effort, null);
      warmUp(index, queries, effort);
      final Fresh fresh = new Fresh(base, n);
      final Random random = new Random(1);
      final AtomicInteger retries = new AtomicInteger();

      // alone
      final Latencies latencies = new Latencies();
      try (final RebuildWatch watch = new RebuildWatch(index)) {
        memory.reset();
        memory.phase("insert");
        memory.detail(false);
        final Usage start = Usage.now();
        for (int c = 0; c < commits; c++)
          writeRows(db, live, fresh, kind, batch, kind.equals("insert") ? null : pick(live, random, batch, reserved), latencies, retries);
        final Usage used = Usage.now().since(start);
        watch.record(line);
        memory.phase("catch-up");
        memory.detail(true);
        final boolean settled = settle(index);
        final Usage all = Usage.now().since(start);
        final JSONObject settling = new JSONObject();
        watch.record(settling);
        final double rows = (double) commits * batch;
        line.put("commit", latencies.drain()).put("retries", retries.get()).put("rows_per_second", Math.round(10 * rows / used.wall()) / 10.0)
            .put("cpu_us_per_row", Math.round(used.cpuNanos() / 100.0 / rows) / 10.0).put("written_bytes_per_row", Math.round(used.writeCalls() / rows))
            .put("settled", settled).put("settle_seconds", KitMeasure.seconds(all.nanos() - used.nanos()))
            .put("insert_seconds", used.wall()).put("insert_cpu_seconds", used.cpu())
            .put("settle_cpu_seconds", KitMeasure.seconds(all.cpuNanos() - used.cpuNanos()))
            .put("cpu_us_per_row_settled", Math.round(all.cpuNanos() / 100.0 / rows) / 10.0)
            .put("written_bytes_per_row_settled", Math.round(all.writeCalls() / rows))
            .put("written_back_bytes_per_row_settled", Math.round(all.writtenBack() / rows))
            .put("rebuilds_settled", settling.getLong("rebuilds")).put("rebuild_seconds_settled", settling.getDouble("rebuild_seconds"));
        memory.peaks(line);
      }

      // the second writer and the searcher alone, for comparison
      final Latencies otherWriter = new Latencies();
      final Latencies searches = new Latencies();
      final AtomicInteger otherRetries = new AtomicInteger();
      for (int i = 0; i < 50; i++)
        writeRows(db, live, fresh, "update", 1, new int[] { i % reserved }, otherWriter, otherRetries);
      for (int i = 0; i < 200; i++) {
        final long start = System.nanoTime();
        find(index, queries.row(i), effort, null);
        searches.add(System.nanoTime() - start);
      }
      line.put("other_writer_alone", otherWriter.drain()).put("search_alone", searches.drain());

      // beside a searcher and a second writer
      memory.phase("insert-beside");
      memory.detail(false);
      final AtomicBoolean stop = new AtomicBoolean();
      final AtomicReference<Throwable> failure = new AtomicReference<>();
      final Thread searcher = paced(100, stop, failure, i -> find(index, queries.row(i % number("q")), effort, null), searches);
      final Thread writer = paced(20, stop, failure, i -> {
        final int row = fresh.take(1);
        final float[] vector = base.row(row);
        final int id = i % reserved;
        commit(db, () -> db.lookupByRID(live.rid(id), true).asDocument().modify().set("row", row, "vector", vector).save(), otherRetries);
        live.update(id, row);
      }, otherWriter);
      final AtomicInteger besideRetries = new AtomicInteger();
      try (final RebuildWatch watch = new RebuildWatch(index)) {
        searcher.start();
        writer.start();
        LockSupport.parkNanos(200_000_000);
        final Usage start = Usage.now();
        for (int c = 0; c < commits; c++)
          writeRows(db, live, fresh, kind, batch, kind.equals("insert") ? null : pick(live, random, batch, reserved), latencies, besideRetries);
        final Usage used = Usage.now().since(start);
        stop.set(true);
        join(searcher);
        join(writer);
        if (failure.get() != null)
          throw new IllegalStateException(failure.get());
        final JSONObject beside = new JSONObject().put("commit", latencies.drain()).put("retries", besideRetries.get())
            .put("rows_per_second", Math.round(10.0 * commits * batch / used.wall()) / 10.0).put("other_writer", otherWriter.drain())
            .put("other_writer_retries", otherRetries.get()).put("search", searches.drain());
        watch.record(beside);
        line.put("beside", beside);
      }
      memory.detail(true);
      final long counted = db.countType("Doc", false);
      line.put("rows_expected", live.live).put("rows_counted", counted);
      sizes(line, index);
      emit(line);
    });
  }

  private interface Numbered {
    void run(int i) throws Exception;
  }

  /** {@code rate} calls a second; a call that starts late counts its wait. */
  private static Thread paced(final int rate, final AtomicBoolean stop, final AtomicReference<Throwable> failure, final Numbered call,
      final Latencies latencies) {
    final Thread thread = new Thread(() -> {
      try {
        long due = System.nanoTime();
        for (int i = 0; !stop.get(); i++) {
          for (long left = due - System.nanoTime(); left > 0; left = due - System.nanoTime())
            LockSupport.parkNanos(left);
          call.run(i);
          latencies.add(System.nanoTime() - due);
          due += 1_000_000_000L / rate;
        }
      } catch (final Throwable e) {
        failure.compareAndSet(null, e);
      }
    });
    thread.setDaemon(true);
    return thread;
  }

  // ---------------------------------------------------------------- after many changes

  /** Inserts, updates, and deletes in equal shares, 100 to a commit, as fast as they go; measured after each of {@code points} parts. */
  private void churn() throws Exception {
    final int n = number("n");
    final int points = number("points");
    final int part = (int) (real("ratio") * n / points / 100) * 100;
    opened(part * points, (db, index, base, queries, live) -> {
      final JSONObject first = line("churn");
      final int effort = workingEffort(first);
      index.findNeighborsFromVector(queries.row(0), K, effort);
      final Fresh fresh = new Fresh(base, n);
      final Random random = new Random(4);
      final AtomicInteger retries = new AtomicInteger();
      try (final RebuildWatch watch = new RebuildWatch(index)) {
        check(first.put("at", "start").put("changes", 0), db, index, base, queries, live, effort);
        for (int p = 1; p <= points; p++) {
          final Latencies latencies = new Latencies();
          memory.reset();
          final Usage start = Usage.now();
          for (int done = 0; done < part; done += 100) {
            final int[] targets = pick(live, random, 66, 0);
            final int row = fresh.take(67);
            final float[][] vectors = fresh.vectors(row, 67);
            final RID[] created = new RID[34];
            final int firstId = live.ids;
            final long from = System.nanoTime();
            commit(db, () -> {
              for (int i = 0; i < 34; i++)
                created[i] = db.newDocument("Doc").set("id", firstId + i, "row", row + i, "vector", vectors[i]).save().getIdentity();
              for (int i = 0; i < 33; i++)
                db.lookupByRID(live.rid(targets[i]), true).asDocument().modify().set("row", row + 34 + i, "vector", vectors[34 + i]).save();
              for (int i = 33; i < 66; i++)
                db.deleteRecord(db.lookupByRID(live.rid(targets[i]), true).asDocument());
            }, retries);
            latencies.add(System.nanoTime() - from);
            for (int i = 33; i < 66; i++)
              live.delete(targets[i]);
            for (int i = 0; i < 33; i++)
              live.update(targets[i], row + 34 + i);
            for (int i = 0; i < 34; i++)
              live.insert(row + i, created[i]);
          }
          final Usage used = Usage.now().since(start);
          final JSONObject line = line("churn").put("at", "changes").put("changes", p * part).put("effort", effort).put("commit", latencies.drain())
              .put("rows_per_second", Math.round(10 * part / used.wall()) / 10.0);
          watch.record(line);
          memory.peaks(line);
          Memory.held(line);
          check(line, db, index, base, queries, live, effort);
        }
        final long start = System.nanoTime();
        final boolean settled = settle(index);
        final JSONObject line = line("churn").put("at", "settled").put("changes", points * part).put("effort", effort).put("settled", settled)
            .put("settle_seconds", KitMeasure.seconds(System.nanoTime() - start)).put("retries", retries.get());
        watch.record(line);
        Memory.held(line);
        sizes(line, index);
        check(line, db, index, base, queries, live, effort);
      }
    });
  }

  /**
   * Recall against all live rows; live rows a search for their own vector does not return, at the effort in use and then at a beam of 1,000
   * (rows with ten others at the same place are not counted); and rows returned that are deleted.
   */
  private void check(final JSONObject line, final Database db, final LSMVectorIndex index, final Vectors base, final Vectors queries,
      final Live live, final int effort) throws IOException {
    line.put("not_in_graph", diskann() ? 0 : stat(index, "deltaVectorsCount")).put("rows_expected", live.live)
        .put("rows_counted", db.countType("Doc", false));
    final int[][] truth = KitData.truth(cosine(), base, live.rowOf, live.ids, null, queries, 0, Math.min(1000, number("q")), number("threads"));
    line.put("recall", recall(index, queries, live, 0, truth, effort, null));
    final int sample = Math.min(live.live, number("selfsample"));
    final int[] ids = pick(live, new Random(3), sample, 0);
    final AtomicInteger next = new AtomicInteger();
    final AtomicInteger missed = new AtomicInteger();
    final AtomicInteger never = new AtomicInteger();
    final AtomicInteger dead = new AtomicInteger();
    onThreads(number("threads"), () -> {
      for (int i = next.getAndIncrement(); i < sample; i = next.getAndIncrement())
        if (!findsItself(index, base, live, ids[i], effort, dead)) {
          missed.incrementAndGet();
          if (!findsItself(index, base, live, ids[i], 1000, dead))
            never.incrementAndGet();
        }
    });
    emit(line.put("rows_searched_for", sample).put("not_returned", missed.get()).put("never_returned", never.get())
        .put("deleted_returned", dead.get()));
  }

  private static boolean findsItself(final LSMVectorIndex index, final Vectors base, final Live live, final int id, final int effort,
      final AtomicInteger dead) {
    final List<Pair<RID, Float>> found = index.findNeighborsFromVector(base.row(live.rowOf[id]), K, effort);
    boolean itself = false;
    float farthest = 0;
    for (final Pair<RID, Float> hit : found) {
      if (live.rowAt(hit.getFirst()) < 0)
        dead.incrementAndGet();
      itself |= hit.getFirst().getPosition() == live.positionOf[id];
      farthest = Math.max(farthest, hit.getSecond());
    }
    return itself || found.size() == K && farthest < 1e-5f;
  }

  // ---------------------------------------------------------------- opening

  /** Inserts {@code rows} rows, 100 to a commit, after a first search; then closes the database, or ends the process without a close. */
  private void prepare() throws Exception {
    final int n = number("n");
    final int rows = number("rows");
    final boolean kill = text("end").equals("kill");
    final JSONObject line = line("prepared").put("end", text("end")).put("rows", rows);
    final long[] closing = new long[1];
    opened(rows, (db, index, base, queries, live) -> {
      index.findNeighborsFromVector(queries.row(0), K, 100);
      final Fresh fresh = new Fresh(base, n);
      try (final RebuildWatch watch = new RebuildWatch(index)) {
        for (int done = 0; done < rows; done += 100)
          writeRows(db, live, fresh, "insert", 100, null, new Latencies(), new AtomicInteger());
        watch.record(line);
        line.put("rebuild_running", new VectorIndexSizes(index).rebuilding()).put("not_in_graph", diskann() ? 0 : stat(index, "deltaVectorsCount"));
      }
      live.saveAdded(Path.of(text("added")));
      if (kill) {
        emit(line);
        new ProcessBuilder("kill", "-9", Long.toString(ProcessHandle.current().pid())).start().waitFor();
        LockSupport.parkNanos(60_000_000_000L);
        throw new IllegalStateException("still running after kill -9");
      }
      closing[0] = System.nanoTime();
    });
    emit(line.put("close_seconds", KitMeasure.seconds(System.nanoTime() - closing[0])));
  }

  /** From the call that opens the database to the first search that returns the row written last; then what the next searches cost. */
  private void open() throws Exception {
    final int n = number("n");
    final int rows = number("rows");
    final JSONObject line = line("open").put("end", text("end")).put("rows", rows);
    final int effort = workingEffort(line);
    try (final Vectors base = new Vectors(Path.of(text("base"))); final Vectors queries = new Vectors(Path.of(text("queries")));
        final DatabaseFactory factory = new DatabaseFactory(text("db"))) {
      final Live live = new Live(Path.of(text("rids")), rows);
      live.loadAdded(Path.of(text("added")));
      final int last = live.ids - 1;
      final float[] query = base.row(live.rowOf[last]);
      // before the clock starts: it takes the cores a rebuild would run on
      final int[][] truth = KitData.truth(cosine(), base, live.rowOf, live.ids, null, queries, 0, 500, number("threads"));
      System.gc();
      memory.reset();
      final Usage start = Usage.now();
      try (final Database db = factory.open()) {
        final Usage opened = Usage.now();
        final LSMVectorIndex index = checkedIndex(db);
        final long until = start.nanos() + (long) (real("right") * 1e9);
        int tries = 0;
        boolean right = false;
        Usage answered = null;
        // when every row is in the graph, seen from the first answer on, whatever else goes on: 0 until then
        final AtomicLong complete = new AtomicLong();
        final VectorIndexSizes sizes = new VectorIndexSizes(index);
        final Thread ready = new Thread(() -> {
          for (long since = 0; complete.get() == 0; LockSupport.parkNanos(5_000_000)) {
            final long now = System.nanoTime();
            if (!sizes.complete())
              since = 0;
            else if (since == 0)
              since = now;
            // a rebuild that is about to start shows within this
            else if (now - since >= 50_000_000)
              complete.set(since);
          }
        });
        ready.setDaemon(true);
        while (!right && System.nanoTime() < until) {
          tries++;
          final List<Pair<RID, Float>> found = index.findNeighborsFromVector(query, K, effort);
          if (answered == null) {
            answered = Usage.now();
            ready.start();
          }
          right = !found.isEmpty() && (found.getFirst().getFirst().getPosition() == live.positionOf[last]
              || found.stream().anyMatch(f -> f.getFirst().getPosition() == live.positionOf[last] && f.getSecond() < 1e-5f));
        }
        final Usage correct = Usage.now();
        final Latencies after = new Latencies();
        for (int q = 0; q < 200; q++) {
          final float[] next = queries.row(q);
          final long from = System.nanoTime();
          index.findNeighborsFromVector(next, K, effort);
          after.add(System.nanoTime() - from);
        }
        line.put("open_seconds", opened.since(start).wall()).put("first_answer_seconds", answered.since(start).wall())
            .put("first_right_answer_seconds", correct.since(start).wall()).put("right", right).put("searches_until_right", tries)
            .put("cpu_seconds", correct.since(start).cpu()).put("next_200_searches", after.drain());
        memory.peaks(line);
        final long pause = System.nanoTime();
        Memory.held(line);
        final long resumed = System.nanoTime();
        if (diskann())
          line.put("graph_loaded", stat(index, "nativeGraphLoads")).put("graph_load_ms", stat(index, "nativeGraphLoadMillis")).put("graph_built", stat(index, "nativeGraphBuilds"))
              .put("rows_inserted_at_load", stat(index, "nativeGraphLoadInserted"));
        line.put("recall", recall(index, queries, live, 0, truth, effort, null)).put("rows_expected", live.live)
            .put("rows_counted", db.countType("Doc", false));
        final long latest = System.nanoTime() + (long) (real("settle") * 1e9);
        while (complete.get() == 0 && System.nanoTime() < latest)
          LockSupport.parkNanos(5_000_000);
        final long at = complete.getAndSet(-1); // -1 ends the thread
        join(ready);
        // without the part of the garbage collections above that it waited through
        line.put("caught_up", at > 0).put("caught_up_seconds", at <= 0 ? -1 : KitMeasure.seconds(at - start.nanos() - Math.max(0, Math.min(at, resumed) - pause)))
            .put("rebuilds", diskann() ? 0 : sizes.rebuilds());
        emit(line);
      }
    }
  }

  /**
   * A database that is opened and never searched: what it holds, and what its first writes cost, one row to a commit. {@code rows}: how
   * many are written, 0 for none.
   */
  private void still() throws Exception {
    final int rows = number("rows");
    final JSONObject line = line("still").put("rows", rows);
    try (final Vectors base = new Vectors(Path.of(text("base"))); final DatabaseFactory factory = new DatabaseFactory(text("db"))) {
      final Live live = new Live(Path.of(text("rids")), rows);
      System.gc();
      memory.reset();
      final Usage start = Usage.now();
      final long closing;
      try (final Database db = factory.open()) {
        line.put("open_seconds", Usage.now().since(start).wall());
        final LSMVectorIndex index = checkedIndex(db);
        final Fresh fresh = new Fresh(base, number("n"));
        final Latencies rest = new Latencies();
        for (int i = 0; i < rows; i++) {
          final Latencies one = i == 0 ? new Latencies() : rest;
          writeRows(db, live, fresh, "insert", 1, null, one, new AtomicInteger());
          if (i == 0)
            line.put("first_commit", one.drain());
        }
        line.put("next_commits", rest.drain());
        memory.peaks(line);
        Memory.held(line);
        line.put("graph_loaded", diskann() ? stat(index, "nativeGraphLoads") : -1);
        closing = System.nanoTime();
      }
      emit(line.put("close_seconds", KitMeasure.seconds(System.nanoTime() - closing)));
    }
  }

  // ---------------------------------------------------------------- filters

  /** Searches among a list of allowed records that holds 1, 10, or 50 percent of the rows; the list is made before the clock starts. */
  private void filter() throws Exception {
    opened(0, (db, index, base, queries, live) -> {
      final JSONObject point = new JSONObject();
      final int working = workingEffort(point);
      warmUp(index, queries, working);
      final VectorIndexSizes sizes = new VectorIndexSizes(index);
      for (final int percent : new int[] { 1, 10, 50 }) {
        final Set<RID> allowed = new HashSet<>();
        for (int id = 0; id < live.ids; id++)
          if (KitData.passes(id, percent))
            allowed.add(live.rid(id));
        final int count = 200;
        final int[][] truth = KitData.truth(cosine(), base, live.rowOf, live.ids, id -> KitData.passes(id, percent), queries, 0, count, number("threads"));
        // from the effort of the plain searches upwards, until the answers are as good as exact ones
        double before = -1;
        for (int effort = working; ; effort *= 2) {
          for (int i = 0; i < 5; i++)
            index.findNeighborsFromVector(queries.row(number("q") + i), K, effort, allowed);
          final Latencies latencies = new Latencies();
          final long comparedBefore = diskann() ? stat(index, "nativeGraphFiltersCompared") : 0;
          final long walkedBefore = diskann() ? stat(index, "nativeGraphFiltersWalked") : -sizes.preFilterSearches();
          final Usage start = Usage.now();
          final long until = start.nanos() + (long) (30 * real("seconds") * 1e9);
          int hits = 0;
          int asked = 0;
          for (int q = 0; q < count && (q < 20 || System.nanoTime() < until); q++, asked++) {
            final float[] query = queries.row(q);
            final long from = System.nanoTime();
            final List<Pair<RID, Float>> found = index.findNeighborsFromVector(query, K, effort, allowed);
            latencies.add(System.nanoTime() - from);
            hits += hits(live, found, truth[q]);
          }
          final Usage used = Usage.now().since(start);
          final double recall = hits / (double) (K * asked);
          final long compared = diskann() ? stat(index, "nativeGraphFiltersCompared") - comparedBefore : 0;
          final long walked = diskann() ? stat(index, "nativeGraphFiltersWalked") - walkedBefore : asked - sizes.preFilterSearches() - walkedBefore;
          final List<String> ways = new ArrayList<>();
          if (walked > 0)
            ways.add("graph walk that skips the others");
          if (compared > 0)
            ways.add("compares the code of every allowed row");
          if (walked + compared < asked)
            ways.add("scores every allowed row");
          final String way = ways.size() == 1 ? ways.getFirst() : ways + " (" + walked + ", " + compared + ", " + (asked - walked - compared) + " of the searches walk, compare, score)";
          final boolean scan = walked == 0;
          emit(line("filter").put("percent", percent).put("allowed_rows", allowed.size()).put("effort", effort)
              .put("way", way).put("recall", recall).put("search", latencies.drain())
              .put("cpu_us_per_search", Math.round(used.cpuNanos() / 100.0 / asked) / 10.0));
          // or until a wider beam gives no more: the codes set the limit then
          if (scan || recall >= 0.995 || recall < before + 0.001 || effort * 2 > MAX_EFFORT)
            break;
          before = recall;
        }
      }
    });
  }
}

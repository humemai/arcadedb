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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.engine.PageManager;
import com.arcadedb.event.BeforeRecordReadListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.index.IndexInternal;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.index.vector.LSMVectorIndex;
import com.arcadedb.index.vector.NativeGraphRoom;
import com.arcadedb.index.vector.NativeVectorGraph;
import com.arcadedb.index.vector.PredicateRidSet;
import com.arcadedb.index.vector.VectorIndexReader;
import com.arcadedb.index.vector.VectorQuantizationType;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.index.vector.VectorUtils;
import com.arcadedb.log.DefaultLogger;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.log.Logger;
import com.arcadedb.schema.LSMVectorIndexMetadata;
import com.arcadedb.schema.Type;
import com.arcadedb.utility.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.stream.Stream;
import javax.management.JMException;
import javax.management.ObjectName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** The write path of an index with {@code graphImplementation: diskann}. Takes the library the provider takes. */
@Timeout(value = 4, unit = TimeUnit.MINUTES)
class DiskAnnIndexTest {
  private static final int DIMENSIONS = 32;
  private static final int ROWS       = 2000;
  private static final String NATIVE  = ", \"graphImplementation\": \"diskann\"";

  @TempDir
  Path directory;

  private static float[][] vectors(final int n, final long seed) {
    final Random centreRandom = new Random(99);
    final float[][] centres = new float[20][DIMENSIONS];
    for (final float[] centre : centres)
      for (int i = 0; i < DIMENSIONS; i++)
        centre[i] = centreRandom.nextFloat() - 0.5f;
    final Random random = new Random(seed);
    final float[][] result = new float[n][DIMENSIONS];
    for (int row = 0; row < n; row++)
      for (int i = 0; i < DIMENSIONS; i++)
        result[row][i] = centres[row % 20][i] + 0.6f * (random.nextFloat() - 0.5f);
    return result;
  }

  private static float[] one(final long seed) {
    return vectors(1, seed)[0];
  }

  private static LSMVectorIndex index(final Database db) {
    return (LSMVectorIndex) ((TypeIndex) db.getSchema().getIndexByName("Doc[vector]")).getIndexesOnBuckets()[0];
  }

  private static VectorIndexReader reader(final Database db) {
    return new VectorIndexReader(index(db));
  }

  private static List<RID> search(final Database db, final float[] query) {
    return index(db).findNeighborsFromVector(query, 10).stream().map(Pair::getFirst).toList();
  }

  private static float distance(final Database db, final float[] query, final RID rid) {
    return index(db).findNeighborsFromVector(query, 10).stream().filter(p -> p.getFirst().equals(rid)).findFirst().orElseThrow()
        .getSecond();
  }

  /** A database with {@code rows} rows and the index created over them. */
  private Database create(final DatabaseFactory factory, final float[][] data, final List<RID> rids, final String metadata) {
    return create(factory, data, rids, "COSINE", metadata);
  }

  private Database create(final DatabaseFactory factory, final float[][] data, final List<RID> rids, final String similarity,
      final String metadata) {
    final Database db = factory.create();
    final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
    type.createProperty("vector", Type.ARRAY_OF_FLOATS);
    type.createProperty("n", Type.INTEGER);
    db.transaction(() -> {
      for (final float[] v : data)
        rids.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
    });
    db.command("sql",
        "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"" + similarity + "\"" + metadata + "}");
    return db;
  }

  private static RID add(final Database db, final float[] v) {
    final RID[] rid = new RID[1];
    db.transaction(() -> rid[0] = db.newDocument("Doc").set("vector", v).save().getIdentity());
    return rid[0];
  }

  private static void update(final Database db, final RID rid, final float[] v) {
    db.lookupByRID(rid, true).asDocument().modify().set("vector", v).save();
  }

  private static void delete(final Database db, final RID rid) {
    db.deleteRecord(db.lookupByRID(rid, true).asDocument());
  }

  private static int conflicts;

  /** Commits {@code work} after another thread changed {@code victim}: the commit fails after the index replay. */
  private static void commitThatFails(final Database db, final RID victim, final Runnable work) throws Exception {
    // new values every time: a write of the value already there changes nothing to conflict with
    final int n = conflicts += 2;
    db.begin();
    work.run();
    db.lookupByRID(victim, true).asDocument().modify().set("n", n).save();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread other = new Thread(() -> {
      try {
        db.transaction(() -> db.lookupByRID(victim, true).asDocument().modify().set("n", n + 1).save());
      } catch (final Throwable t) {
        failure.set(t);
      }
    });
    other.start();
    other.join();
    assertThat(failure.get()).isNull();
    assertThatThrownBy(db::commit).isInstanceOf(ConcurrentModificationException.class);
  }

  @AfterEach
  void restoreLogger() {
    LogManager.instance().setLogger(new DefaultLogger());
    FaultyProvider.slowDelete = 0;
    FaultyProvider.failDelete = false;
  }

  @ParameterizedTest
  @ValueSource(booleans = { false, true })
  void cypherFollowsTheNativeIndexAcrossChangesAndReopen(final boolean edges) {
    final float[][] data = vectors(512, 38);
    final String name = directory.resolve("db").toString();
    final List<RID> rows = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(name);
        final Database db = factory.create()) {
      db.command("sql", "CREATE " + (edges ? "EDGE" : "VERTEX") + " TYPE Doc BUCKETS 1");
      db.command("sql", "CREATE PROPERTY Doc.vector ARRAY_OF_FLOATS");
      db.command("sql", "CREATE PROPERTY Doc.n INTEGER");
      if (edges)
        db.command("sql", "CREATE VERTEX TYPE Endpoint");
      db.transaction(() -> {
        final var from = edges ? db.newVertex("Endpoint").save() : null;
        final var to = edges ? db.newVertex("Endpoint").save() : null;
        for (int i = 0; i < data.length; i++) {
          final var record = edges ? from.newEdge("Doc", to) : db.newVertex("Doc");
          rows.add(record.set("n", i, "vector", data[i]).save().getIdentity());
        }
      });
      db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"COSINE\"" + NATIVE + "}");
      checkCypherNeighbors(db, edges, data[9], 9);
      // The exact match moves to a different record in the same commit that removes the original.
      db.transaction(() -> {
        delete(db, rows.get(9));
        update(db, rows.get(7), data[9]);
      });
      checkCypherNeighbors(db, edges, data[9], 7);
    }
    try (final DatabaseFactory factory = new DatabaseFactory(name);
        final Database db = factory.open()) {
      checkCypherNeighbors(db, edges, data[9], 7);
      assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
    }
  }

  private static void checkCypherNeighbors(final Database db, final boolean edges, final float[] query, final int expected) {
    assertThat(reader(db).usesNativeGraph()).isTrue();
    final String procedure = edges ? "queryRelationships" : "queryNodes";
    final String item = edges ? "relationship" : "node";
    final String call = "CALL db.index.vector." + procedure + "('Doc[vector]', 10, $v) YIELD " + item
        + " AS hit, score RETURN hit.n AS n, score";
    final List<Integer> ids = new ArrayList<>();
    try (final ResultSet rs = db.query("opencypher", call, Map.of("v", query))) {
      while (rs.hasNext()) {
        final var row = rs.next();
        if (ids.isEmpty())
          assertThat(((Number) row.getProperty("score")).doubleValue()).isCloseTo(1.0, within(1e-5));
        ids.add(row.getProperty("n"));
      }
    }
    assertThat(ids).hasSize(10).doesNotHaveDuplicates().startsWith(expected);
    if (expected != 9)
      assertThat(ids).doesNotContain(9);
    // The result must change immediately. The graph can still contain tombstones until the sweeper runs.
    assertThat(stat(db, "nativeGraphBytes")).isPositive();
  }

  @Test
  void cypherRecreatesTheNativeIndexFromShowIndexes() {
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = factory.create()) {
      db.command("sql", "CREATE VERTEX TYPE Doc BUCKETS 1");
      db.command("sql", "CREATE PROPERTY Doc.vector ARRAY_OF_FLOATS");
      db.command("sql", "CREATE PROPERTY Doc.n INTEGER");
      final float[][] data = vectors(512, 38);
      db.transaction(() -> {
        for (int i = 0; i < data.length; i++)
          db.newVertex("Doc").set("n", i, "vector", data[i]).save();
      });
      cypherDdl(db, "CREATE VECTOR INDEX `Doc[vector]` FOR (n:Doc) ON n.vector OPTIONS {indexConfig: {"
          + "`vector.dimensions`: 32, `vector.similarity_function`: 'cosine', graphImplementation: 'diskann', graphCodeBits: 4}}");
      checkCypherNeighbors(db, false, data[9], 9);
      final String recreate;
      try (final ResultSet rs = db.query("opencypher", "SHOW INDEXES YIELD name, createStatement WHERE name = $name",
          Map.of("name", "Doc[vector]"))) {
        recreate = rs.next().getProperty("createStatement");
        assertThat(rs.hasNext()).isFalse();
      }
      cypherDdl(db, "DROP INDEX `Doc[vector]`");
      assertThat(db.getSchema().existsIndex("Doc[vector]")).isFalse();
      cypherDdl(db, recreate);
      checkCypherNeighbors(db, false, data[9], 9);
      assertThat(index(db).toJSON().getInt("graphCodeBits")).isEqualTo(4);
    }
  }

  private static void cypherDdl(final Database db, final String statement) {
    try (final ResultSet rs = db.command("opencypher", statement)) {
      while (rs.hasNext())
        rs.next();
    }
  }

  @Test
  void theDefaultKeepsJVector() {
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, vectors(300, 1), rids, "")) {
      assertThat(reader(db).usesNativeGraph()).isFalse();
      assertThat(search(db, one(5))).hasSize(10);
      assertThat(index(db).getStats()).doesNotContainKey("nativeGraphBuilds");
      assertThat(index(db).toJSON().has("graphImplementation")).isFalse();
    }
  }

  @Test
  void euclideanDistancesAndSqlBoundsUseSquaredDistance() {
    final float[][] data = vectors(ROWS, 1);
    // Keep enough distinct training rows away from the three nearest neighbors.
    for (int i = 3; i < data.length; i++)
      data[i][0] += 60;
    for (int i = 0; i < 3; i++) {
      data[i] = new float[DIMENSIONS];
      data[i][0] = 50;
    }
    data[1][1] = 0x1p-14f;
    data[2][1] = 3;
    data[2][2] = 4;
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, "EUCLIDEAN", NATIVE)) {
      assertThat(reader(db).usesNativeGraph()).isTrue();
      final float near = 0x1p-28f;
      final var neighbors = index(db).findNeighborsFromVector(data[0], 3);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(data.length);
      assertThat(neighbors).extracting(Pair::getFirst).containsExactly(rids.get(0), rids.get(1), rids.get(2));
      assertThat(neighbors).extracting(Pair::getSecond).containsExactly(0f, near, 25f);

      try (final ResultSet results = db.query("sql",
          "SELECT @rid AS r, distance FROM (SELECT expand(vectorNeighbors('Doc[vector]', ?, 3, { maxDistance: ? })))",
          data[0], near)) {
        final var rows = results.stream().toList();
        assertThat(rows).extracting(row -> (RID) row.getProperty("r")).containsExactly(rids.get(0), rids.get(1));
        assertThat(rows).extracting(row -> (Float) row.getProperty("distance")).containsExactly(0f, near);
      }
    }
  }

  @Test
  void dotProductsFindTheLargestAlsoOfRowsOfDifferentLengths() {
    for (final boolean unit : new boolean[] { true, false })
      for (final int bits : new int[] { 32, 16, 8, 4, 2, 1 }) {
        final Random random = new Random(7);
        final float[][] data = vectors(ROWS, 1);
        for (final float[] v : data)
          // 1, or anything from 1/4 to 4
          stretch(v, unit ? 1 : (float) Math.pow(4, 2 * random.nextDouble() - 1));
        final List<RID> rids = new ArrayList<>();
        final String what = (unit ? "unit rows, " : "rows of different lengths, ") + bits + " bits";
        try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db" + unit + bits).toString());
            final Database db = create(factory, data, rids, "DOT_PRODUCT", NATIVE + ", \"graphCodeBits\": " + bits)) {
          assertThat(reader(db).usesNativeGraph()).isTrue();
          int found = 0;
          final float[][] queries = vectors(100, 5);
          for (final float[] query : queries) {
            final Set<RID> nearest = new HashSet<>();
            IntStream.range(0, ROWS).boxed().sorted(Comparator.comparingDouble(i -> -dot(query, data[i]))).limit(10)
                .forEach(i -> nearest.add(rids.get(i)));
            found += (int) search(db, query).stream().filter(nearest::contains).count();
          }
          // 2 bits are few for 32 dimensions, for cosine and Euclidean too
          assertThat(found / 1000.0).as(what).isGreaterThan(bits == 2 ? 0.85 : 0.98);

          // a longer one than all others, after the search has looked how long they are
          final float[] longer = queries[3].clone();
          stretch(longer, 40);
          final RID rid = add(db, longer);
          assertThat(search(db, queries[3])).first().isEqualTo(rid);
          assertThat(distance(db, queries[3], rid)).isCloseTo((float) -(1 + dot(queries[3], longer)) / 2, within(1e-3f));
          assertThat(search(db, new float[DIMENSIONS])).as("a query of zeros").hasSize(10);
        }
      }
  }

  @Test
  void aGroupedSearchFillsTheNearestGroupsWithTheirNearestRows() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    // rows of one centre are near each other: 20 groups that are, where the first is far behind the rows of others, or 400 that are not
    for (final int groups : new int[] { 20, 401 })
      try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db" + groups).toString());
          final Database db = create(factory, data, rids, NATIVE)) {
        final Map<RID, Integer> rowOf = new HashMap<>();
        for (int i = 0; i < ROWS; i++)
          rowOf.put(rids.get(i), i);
        final AtomicInteger asked = new AtomicInteger();
        final Function<RID, Object> key = rid -> {
          asked.incrementAndGet();
          final int group = rowOf.get(rid) % groups;
          // null is a group of its own
          return group == 7 ? null : group;
        };
        int found = 0, wanted = 0;
        for (final float[] query : vectors(50, 5)) {
          final Map<Object, Integer> taken = new HashMap<>();
          final Set<RID> nearest = new HashSet<>();
          for (final int i : IntStream.range(0, ROWS).boxed().sorted(Comparator.comparingDouble(i -> -dot(query, data[i]) / Math.sqrt(dot(data[i], data[i]))))
              .toList()) {
            final Object group = key.apply(rids.get(i));
            if (taken.getOrDefault(group, 0) < 3 && (taken.containsKey(group) || taken.size() < 5)) {
              taken.merge(group, 1, Integer::sum);
              nearest.add(rids.get(i));
            }
          }
          asked.set(0);
          final List<Pair<RID, Float>> answer = index(db).findNeighborsFromVectorGrouped(query, 5, 3, 0, null, key);
          assertThat(asked.get()).as("keys read").isLessThanOrEqualTo(ROWS);
          assertThat(answer).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
          wanted += nearest.size();
          found += (int) answer.stream().map(Pair::getFirst).filter(nearest::contains).count();

          // only two groups, and nothing beyond a distance
          final Set<Object> two = new HashSet<>(List.of(1, 2));
          final float bound = answer.get(answer.size() - 1).getSecond();
          assertThat(index(db).findNeighborsFromVectorForGroups(query, two, 3, 0, null, key, Float.POSITIVE_INFINITY)).hasSize(6)
              .allMatch(p -> rowOf.get(p.getFirst()) % groups == 1 || rowOf.get(p.getFirst()) % groups == 2);
          assertThat(index(db).findNeighborsFromVectorForGroups(query, two, 3, 0, null, key, bound))
              .allMatch(p -> p.getSecond() < bound);
        }
        assertThat(found / (double) wanted).as("%d groups", groups).isGreaterThan(0.95);
        rids.clear();
      }
  }

  @Test
  void aGroupedSearchWithoutAGraphLooksAtEveryRow() {
    // two vectors only: nothing to train codes on. The nearest 9,000 rows are of one group
    final float[][] data = new float[9010][];
    for (int i = 0; i < data.length; i++)
      data[i] = one(i < 9000 ? 1 : 2);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Set<RID> far = new HashSet<>(rids.subList(9000, 9010));
      assertThat(index(db).findNeighborsFromVectorGrouped(one(1), 2, 1, 10, null, far::contains)).hasSize(2);
      assertThat(stat(db, "nativeGraphBuilds")).isZero();
    }
  }

  @Test
  void aRowWhoseGroupCannotBeReadIsLeftOut() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final RID nearest = search(db, data[5]).getFirst();
      final Set<RID> asked = new HashSet<>();
      final List<Pair<RID, Float>> answer = index(db).findNeighborsFromVectorGrouped(data[5], 5, 1, 0, null, rid -> {
        assertThat(asked.add(rid)).as("asked once").isTrue();
        if (rid.equals(nearest))
          throw new IllegalStateException("the record is gone");
        return rid;
      });
      assertThat(answer).hasSize(5).extracting(Pair::getFirst).doesNotContain(nearest);
    }
  }

  @Test
  void theLongestRowsAreAtTheEnd() {
    final float[][] data = vectors(ROWS, 1);
    for (int i = 0; i < ROWS; i++)
      stretch(data[i], i < ROWS / 2 ? 1 : 100);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, "DOT_PRODUCT", NATIVE)) {
        checkLargest(db, data, rids);
      }
      // from the file, so that no row was measured on its way into the graph; and what a transaction writes is no measure
      try (final Database db = factory.open()) {
        db.begin();
        final float[] shorter = new float[DIMENSIONS];
        shorter[0] = 1e-3f;
        for (final RID rid : rids)
          update(db, rid, shorter);
        search(db, data[3]);
        db.rollback();
        checkLargest(db, data, rids);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
      }
    }
  }

  private static void checkLargest(final Database db, final float[][] data, final List<RID> rids) {
    for (final float[] query : vectors(50, 5)) {
      final int largest = IntStream.range(0, ROWS).boxed().max(Comparator.comparingDouble(i -> dot(query, data[i]))).orElseThrow();
      assertThat(search(db, query)).first().isEqualTo(rids.get(largest));
    }
  }

  @Test
  void byteVectorsGetAGraph() {
    final Random random = new Random(3);
    final List<byte[]> data = new ArrayList<>();
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = factory.create()) {
        final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
        type.createProperty("vector", Type.BINARY);
        db.transaction(() -> {
          for (int i = 0; i < ROWS; i++) {
            final byte[] v = new byte[DIMENSIONS];
            random.nextBytes(v);
            data.add(v);
            rids.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
          }
        });
        db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"COSINE\", \"encoding\": \"INT8\"" + NATIVE + "}");
        assertThat(reader(db).usesNativeGraph()).isTrue();
        final byte[] added = new byte[DIMENSIONS];
        random.nextBytes(added);
        data.add(added);
        db.transaction(() -> rids.add(db.newDocument("Doc").set("vector", added).save().getIdentity()));
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + 1);
        checkBytes(db, data, rids);
      }
      try (final Database db = factory.open()) {
        checkBytes(db, data, rids);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
      }
    }
  }

  private static void checkBytes(final Database db, final List<byte[]> data, final List<RID> rids) {
    for (int i = 0; i <= ROWS; i += 50)
      assertThat(search(db, VectorUtils.dequantizeInt8ToFloat(data.get(i)))).first().isEqualTo(rids.get(i));
  }

  private static void stretch(final float[] v, final float length) {
    final float by = (float) (length / Math.sqrt(dot(v, v)));
    for (int i = 0; i < v.length; i++)
      v[i] *= by;
  }

  private static double dot(final float[] a, final float[] b) {
    double sum = 0;
    for (int i = 0; i < a.length; i++)
      sum += (double) a[i] * b[i];
    return sum;
  }

  @Test
  void theCodeWidthIsASettingOfTheIndex() throws IOException {
    final float[][] data = vectors(ROWS, 1);
    long eightBits = Long.MAX_VALUE;
    for (final int bits : new int[] { 8, 32, 16, 4, 2, 1 }) {
      final List<RID> rids = new ArrayList<>();
      final Path path = directory.resolve("db" + bits);
      try (final DatabaseFactory factory = new DatabaseFactory(path.toString())) {
        try (final Database db = create(factory, data, rids, NATIVE + ", \"graphCodeBits\": " + bits)) {
          assertThat(index(db).getMetadata().graphCodeBits).isEqualTo(bits);
          assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
          // fewer bits, less memory than 8 (at 32 dimensions the codes of 4, 2, and 1 bits round to the same size)
          if (bits == 8)
            eightBits = stat(db, "nativeGraphBytes");
          else if (bits > 8)
            // 32 links and their count, 9 bytes of state and id, and 32 numbers; the start point has a slot too
            assertThat(stat(db, "nativeGraphBytes")).isEqualTo((ROWS + 1L) * (32 * bits / 8 + 33 * 4 + 9));
          else
            assertThat(stat(db, "nativeGraphBytes")).isLessThan(eightBits);
          final float[] added = one(11);
          final RID rid = add(db, added);
          assertThat(search(db, added)).first().isEqualTo(rid);
          db.transaction(() -> delete(db, rid));
          assertThat(search(db, added)).hasSize(10).doesNotContain(rid);
        }
        try (final Database db = factory.open()) {
          assertThat(index(db).getMetadata().graphCodeBits).isEqualTo(bits);
          assertThat(search(db, data[7])).first().isEqualTo(rids.get(7));
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          assertThat(stat(db, "nativeGraphBuilds")).isZero();
        }
      }
    }
  }

  @Test
  void onlySphericalCodesRetrainWhenTheLiveRowsMoveFar() throws InterruptedException {
    for (final int bits : new int[] { 4, 2, 1, 8, 16, 32 }) {
      final List<RID> rids = new ArrayList<>();
      final float[][] data = vectors(512, 1);
      try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("shift" + bits).toString())) {
        try (final Database db = create(factory, data, rids, NATIVE + ", \"graphCodeBits\": " + bits)) {
          final float[][] still = vectors(data.length, 2);
          // A whole replacement from the original distribution, with one outlier.
          still[0][0] = 1000;
          db.transaction(() -> {
            for (int i = 0; i < still.length; i++)
              update(db, rids.get(i), still[i]);
          });
          awaitNoSaveBeside();
          assertThat(stat(db, "nativeGraphDriftChecks")).isEqualTo(bits >= 8 ? 0 : 1);
          assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
        }
        try (final Database db = factory.open()) {
          search(db, data[1]);
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          final float[][] moved = vectors(data.length, 3);
          db.transaction(() -> {
            for (int i = 0; i < moved.length; i++) {
              for (int d = 0; d < DIMENSIONS; d++)
                moved[i][d] += 3;
              update(db, rids.get(i), moved[i]);
            }
          });
          awaitNoSaveBeside();
          assertThat(stat(db, "nativeGraphBuilds")).as("%d bits", bits).isEqualTo(bits >= 8 ? 0 : 1);
          assertThat(stat(db, "nativeGraphRetrained")).isEqualTo(bits >= 8 ? 0 : 1);
          assertThat(search(db, moved[17])).contains(rids.get(17));
        }
        try (final Database db = factory.open()) {
          search(db, data[0]);
          awaitNoSaveBeside();
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          assertThat(stat(db, "nativeGraphBuilds")).isZero();
        }
      }
    }
  }

  @Test
  void aLargeEuclideanOffsetStillRetrainsAndTakesWritesDuringTheBuild() throws InterruptedException {
    final float[][] data = vectors(512, 1);
    final List<RID> rids = new ArrayList<>();
    final float[][] more = vectors(100, 8);
    for (final float[][] group : List.of(data, more))
      for (final float[] row : group)
        for (int d = 0; d < DIMENSIONS; d++)
          row[d] += 200;
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("offset").toString())) {
      try (final Database db = create(factory, vectors(data.length, 1), rids, "EUCLIDEAN", NATIVE + ", \"graphCodeBits\": 2")) {
        FaultyProvider.createHeld = new CountDownLatch(1);
        FaultyProvider.holdCreate = new CountDownLatch(1);
        try {
          db.transaction(() -> {
            for (int i = 0; i < data.length; i++)
              update(db, rids.get(i), data[i]);
          });
          assertThat(FaultyProvider.createHeld.await(10, TimeUnit.SECONDS)).isTrue();
          db.transaction(() -> {
            for (final float[] row : more)
              rids.add(db.newDocument("Doc").set("vector", row).save().getIdentity());
            delete(db, rids.get(0));
          });
        } finally {
          FaultyProvider.holdCreate.countDown();
          FaultyProvider.holdCreate = null;
        }
        awaitNoSaveBeside();
        assertThat(stat(db, "nativeGraphRetrained")).isEqualTo(1);
        assertThat(reader(db).nativeWalk().live()).isEqualTo(rids.size() - 1);
        assertThat(search(db, more[7])).contains(rids.get(data.length + 7));
      }
      try (final Database db = factory.open()) {
        assertThat(search(db, more[7])).contains(rids.get(data.length + 7));
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
      }
    }
  }

  @Test
  void aTightClusterDoesNotTrainTheReplacementOrPreventALaterCheck() throws InterruptedException {
    final float[][] data = vectors(512, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("spread").toString())) {
      create(factory, data, rids, NATIVE + ", \"graphCodeBits\": 2").close();
      try (final Database db = factory.open()) {
        search(db, data[1]);
        for (final boolean tight : new boolean[] { true, false }) {
          final float[][] moved = vectors(data.length, 2);
          db.transaction(() -> {
            for (int i = 0; i < moved.length; i++) {
              for (int d = 0; d < DIMENSIONS; d++)
                moved[i][d] = 3 + moved[i][d] * (tight ? 0.0001f : 1);
              update(db, rids.get(i), moved[i]);
            }
          });
          awaitNoSaveBeside();
          assertThat(stat(db, "nativeGraphRetrained")).isEqualTo(tight ? 0 : 1);
        }
      }
    }
  }

  @Test
  void aCheckBlockedByAnExclusiveOperationIsStillDueAfterReopen() throws InterruptedException {
    final float[][] data = vectors(512, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("deferred").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE + ", \"graphCodeBits\": 4")) {
        final LocalDatabase embedded = (LocalDatabase) ((DatabaseInternal) db).getEmbedded();
        embedded.executeInWriteLock(() -> {
          db.transaction(() -> {
            for (final float[] v : vectors(160, 2))
              db.newDocument("Doc").set("vector", v).save();
          });
          awaitNoSaveBeside();
          assertThat(stat(db, "nativeGraphDriftChecks")).isZero();
          return null;
        });
      }
      try (final Database db = factory.open()) {
        search(db, data[1]);
        awaitNoSaveBeside();
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphDriftChecks")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
      }
    }
  }

  @Test
  void gradualEuclideanDriftIsMeasuredFromTheTrainingRows() throws InterruptedException {
    final float[][] data = vectors(1200, 7);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("gradual").toString());
        final Database db = create(factory, data, rids, "EUCLIDEAN", NATIVE + ", \"graphCodeBits\": 2")) {
      for (int step = 1; step <= 5; step++) {
        db.transaction(() -> {
          for (int i = 0; i < data.length; i++) {
            for (int d = 0; d < DIMENSIONS; d++)
              data[i][d] += 0.1f;
            update(db, rids.get(i), data[i]);
          }
        });
        awaitNoSaveBeside();
        assertThat(stat(db, "nativeGraphRetrained")).as("step %d", step).isEqualTo(step < 4 ? 0 : 1);
      }
      assertThat(search(db, data[10])).contains(rids.get(10));
    }
  }

  @Test
  void theRerankFactorIsASettingOfTheIndexAndOfAQuery() {
    final float[][] data = vectors(ROWS, 1);
    final float[][] queries = vectors(50, 3);
    final List<RID> rids = new ArrayList<>();
    // 1-bit codes order the candidates badly, so that the factor shows in what is found
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE + ", \"graphCodeBits\": 1, \"graphRerankFactor\": 1")) {
      assertThat(index(db).getMetadata().graphRerankFactor).isEqualTo(1);
      final int index = found(db, data, rids, queries, "");
      // the query's own factor goes before the index's
      final int one = found(db, data, rids, queries, ", {rerank: 1}");
      final int twenty = found(db, data, rids, queries, ", {rerank: 20}");
      assertThat(one).isEqualTo(index);
      assertThat(twenty).isGreaterThan(one + 50);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "COSINE 32", "COSINE 16", "COSINE 8", "COSINE 1", "EUCLIDEAN 32", "EUCLIDEAN 16", "EUCLIDEAN 8",
      "EUCLIDEAN 2", "DOT_PRODUCT 32", "DOT_PRODUCT 16", "DOT_PRODUCT 8", "DOT_PRODUCT 2" })
  void withNoRescoringTheCodesRankAndNoStoredVectorIsRead(final String setting) {
    final String similarity = setting.split(" ")[0];
    final int bits = Integer.parseInt(setting.split(" ")[1]);
    final float[][] data = vectors(ROWS, 1);
    final float[][] queries = vectors(20, 3);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, similarity,
          NATIVE + ", \"graphCodeBits\": " + bits + ", \"graphRerankFactor\": 0")) {
        assertThat(index(db).getMetadata().graphRerankFactor).isZero();
      }
      try (final Database db = factory.open()) {
        assertThat(index(db).getMetadata().graphRerankFactor).isZero();
        assertThat(index(db).toJSON().getInt("graphRerankFactor")).isZero();
        // loads the graph
        search(db, queries[0]);
        final long before = stat(db, "nativeGraphStoredVectorReads");
        // the query's own value, 0, and the index's are the same search
        final List<Pair<RID, Float>> codes = index(db).findNeighborsFromVector(queries[0], 10, 100);
        assertThat(index(db).findNeighborsFromVectorApproximate(queries[0], 10, 100, 0)).isEqualTo(codes);
        assertThat(codes).hasSize(10).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
        assertThat(stat(db, "nativeGraphStoredVectorReads")).isEqualTo(before);
        // the query's own factor turns it on again, and its exact distances are on the same scale as the codes' ones
        final Map<RID, Float> exact = new HashMap<>();
        for (final Pair<RID, Float> p : index(db).findNeighborsFromVectorApproximate(queries[0], 100, 200, 2))
          exact.put(p.getFirst(), p.getSecond());
        assertThat(stat(db, "nativeGraphStoredVectorReads")).isGreaterThan(before);
        int compared = 0;
        for (final Pair<RID, Float> p : codes)
          if (exact.containsKey(p.getFirst())) {
            compared++;
            assertThat(p.getSecond()).isCloseTo(exact.get(p.getFirst()),
                within((float) ((bits == 32 ? 1e-4 : bits == 16 ? 3e-3 : bits == 8 ? 0.05 : 0.8)
                    * Math.max(0.3, Math.abs(exact.get(p.getFirst()))))));
          }
        assertThat(compared).isPositive();

        // a row of the calling transaction is found beside what the codes rank, and once committed it has a code
        db.begin();
        final RID pending = db.newDocument("Doc").set("vector", queries[5]).save().getIdentity();
        if (!similarity.equals("DOT_PRODUCT"))
          assertThat(search(db, queries[5])).contains(pending);
        db.commit();
        final long reads = stat(db, "nativeGraphStoredVectorReads");
        search(db, queries[5]);
        // a filter that few rows pass is compared by the codes too
        assertThat(index(db).findNeighborsFromVector(queries[0], 10, -1, Set.of(rids.get(7), rids.get(8)))).hasSize(2);
        assertThat(stat(db, "nativeGraphStoredVectorReads")).isEqualTo(reads);
      }
    }
  }

  @Test
  void rescoringIsOnUnlessItIsTurnedOff() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      assertThat(index(db).getMetadata().graphRerankFactor).isEqualTo(-1);
      assertThat(index(db).toJSON().has("graphRerankFactor")).isFalse();
      search(db, one(3));
      assertThat(stat(db, "nativeGraphStoredVectorReads")).isEqualTo(30);
    }
  }

  /** How many of the true 10 nearest rows of each query {@code vector.neighbors} returns, summed. */
  private static int found(final Database db, final float[][] data, final List<RID> rids, final float[][] queries, final String options) {
    int hits = 0;
    for (final float[] query : queries) {
      final Set<RID> truth = new HashSet<>();
      IntStream.range(0, data.length).boxed().sorted(Comparator.comparingDouble((Integer i) -> -cosine(query, data[i]))).limit(10)
          .forEach(i -> truth.add(rids.get(i)));
      // a beam no wider than asked for: the search takes the larger of the two
      try (final ResultSet result = db.query("sql",
          "SELECT expand(vector.neighbors('Doc[vector]', ?, 10" + (options.isEmpty() ? "" : options) + "))", (Object) query)) {
        while (result.hasNext())
          if (truth.contains(result.next().getIdentity().orElseThrow()))
            hits++;
      }
    }
    return hits;
  }

  private static double cosine(final float[] a, final float[] b) {
    double dot = 0, first = 0, second = 0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      first += a[i] * a[i];
      second += b[i] * b[i];
    }
    return dot / Math.sqrt(first * second);
  }

  @Test
  void aSnapshotOfAnotherWidthThanTheSettingIsNotLoaded() throws IOException {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final Path path = directory.resolve("db");
    try (final DatabaseFactory factory = new DatabaseFactory(path.toString())) {
      create(factory, data, rids, NATIVE + ", \"graphCodeBits\": 4").close();
      final Path schema = path.resolve("schema.json");
      final String text = Files.readString(schema);
      assertThat(text).containsPattern("\"graphCodeBits\"\\s*:\\s*4");
      Files.writeString(schema, text.replaceAll("(\"graphCodeBits\"\\s*:\\s*)4", "$12"));
      try (final Database db = factory.open()) {
        assertThat(index(db).getMetadata().graphCodeBits).isEqualTo(2);
        assertThat(search(db, data[7])).first().isEqualTo(rids.get(7));
        assertThat(stat(db, "nativeGraphLoads")).isZero();
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      }
    }
  }

  @Test
  void aQuantizationSaysHowSmallTheCodesOfTheGraphAre() {
    final float[][] data = vectors(ROWS, 1);
    final Map<String, Integer> widths = Map.of("\"quantization\": \"NONE\"", 8, "\"quantization\": \"INT8\"", 8,
        "\"quantization\": \"BINARY\"", 1, "\"quantization\": \"PRODUCT\"", 2,
        "\"quantization\": \"BINARY\", \"graphCodeBits\": 4", 4);
    int n = 0;
    for (final var width : widths.entrySet()) {
      final List<RID> rids = new ArrayList<>();
      try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db" + n++).toString())) {
        try (final Database db = create(factory, data, rids, NATIVE + ", " + width.getKey())) {
          assertThat(reader(db).usesNativeGraph()).as(width.getKey()).isTrue();
          assertThat(index(db).getMetadata().graphCodeBits).as(width.getKey()).isEqualTo(width.getValue());
          // no second set of codes in the pages
          assertThat(index(db).getMetadata().quantizationType).isEqualTo(VectorQuantizationType.NONE);
          assertSameDeclarationOnly(db, width.getKey());
        }
        try (final Database db = factory.open()) {
          assertSameDeclarationOnly(db, width.getKey());
          assertThat(index(db).getMetadata().graphCodeBits).as(width.getKey()).isEqualTo(width.getValue());
          for (int i = 0; i < 20; i++)
            assertThat(search(db, data[i])).first().isEqualTo(rids.get(i));
          assertThat(stat(db, "nativeGraphBuilds")).isZero();
        }
      }
    }
  }

  /** A guarded declaration passes with the quantization of the index, which is also the one the schema shows, and is refused with any other. */
  private void assertSameDeclarationOnly(final Database db, final String declared) {
    final Object shown = index(db).getMetadata().getUserSettings().get("quantization");
    for (final String quantization : List.of("NONE", "INT8", "BINARY", "PRODUCT")) {
      final String again = "CREATE INDEX IF NOT EXISTS ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32" + NATIVE
          + ", \"quantization\": \"" + quantization + "\"}";
      if (declared.contains("\"" + quantization + "\"")) {
        assertThat(shown).isEqualTo(quantization);
        db.command("sql", again);
      } else
        assertThatThrownBy(() -> db.command("sql", again)).hasStackTraceContaining("quantization");
    }
  }

  @Test
  void aQuantizationOfTheJavaBuilderCountsBeforeAndAfterTheGraph() {
    final JSONObject graph = new JSONObject("{\"graphImplementation\": \"diskann\"}");
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString()); final Database db = factory.create()) {
      for (final boolean before : new boolean[] { true, false }) {
        final var type = db.getSchema().createDocumentType("Doc" + before, 1);
        type.createProperty("vector", Type.ARRAY_OF_FLOATS);
        final var builder = db.getSchema().buildTypeIndex(type.getName(), new String[] { "vector" }).withLSMVectorType().withDimensions(32);
        if (before)
          builder.withQuantization(VectorQuantizationType.BINARY);
        builder.withMetadata(graph);
        if (!before)
          builder.withQuantization(VectorQuantizationType.BINARY);
        final LSMVectorIndex index = (LSMVectorIndex) builder.create().getIndexesOnBuckets()[0];
        assertThat(index.getMetadata().graphCodeBits).isEqualTo(1);
        assertThat(index.getMetadata().quantizationType).isEqualTo(VectorQuantizationType.NONE);
        assertThat(index.getMetadata().declaredQuantization()).isEqualTo(VectorQuantizationType.BINARY);
      }
      // a definition that the caller made, with a width set in its field: that counts, and the caller's definition stays as it is
      final var type = db.getSchema().createDocumentType("Given", 1);
      type.createProperty("vector", Type.ARRAY_OF_FLOATS);
      final LSMVectorIndexMetadata given = new LSMVectorIndexMetadata("Given", new String[] { "vector" }, -1);
      given.dimensions = 32;
      given.graphImplementation = "diskann";
      given.graphCodeBits = 4;
      given.quantizationType = VectorQuantizationType.BINARY;
      final LSMVectorIndex index = (LSMVectorIndex) db.getSchema().buildTypeIndex("Given", new String[] { "vector" }).withLSMVectorType()
          .withMetadata(given).create().getIndexesOnBuckets()[0];
      assertThat(index.getMetadata().graphCodeBits).isEqualTo(4);
      assertThat(given.quantizationType).isEqualTo(VectorQuantizationType.BINARY);
    }
  }

  @Test
  void aCodeWidthThatIsNotOneOfTheSixIsRefused() {
    for (final int bits : new int[] { 3, 24, 64 }) {
      final List<RID> rids = new ArrayList<>();
      try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db" + bits).toString())) {
        assertThatThrownBy(() -> create(factory, vectors(100, 1), rids, NATIVE + ", \"graphCodeBits\": " + bits))
            .hasStackTraceContaining("graphCodeBits");
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "COSINE 32", "COSINE 16", "EUCLIDEAN 32", "EUCLIDEAN 16" })
  void aGraphOfTheVectorsThemselvesStaysRightThroughChangesReopenAndRebuild(final String setting) throws IOException {
    final String similarity = setting.split(" ")[0];
    final int bits = Integer.parseInt(setting.split(" ")[1]);
    final boolean cosine = similarity.equals("COSINE");
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    // no rescoring: what is found and its order is the graph's own
    final String options = NATIVE + ", \"graphCodeBits\": " + bits + ", \"graphRerankFactor\": 0";
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, similarity, options)) {
        checkExact(db, cosine);
        final float[][] added = vectors(100, 21);
        db.transaction(() -> {
          for (final float[] v : added)
            db.newDocument("Doc").set("vector", v).save();
          for (int i = 0; i < 300; i++)
            delete(db, rids.get(i));
          for (int i = 300; i < 500; i++)
            update(db, rids.get(i), one(1000 + i));
        });
        assertThat(search(db, added[3])).doesNotContain(rids.get(0));
        checkExact(db, cosine);
      }
      try (final Database db = factory.open()) {
        assertThat(index(db).getMetadata().graphCodeBits).isEqualTo(bits);
        checkExact(db, cosine);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        db.command("sql", "REBUILD INDEX `Doc[vector]`");
        assertThat(index(db).getMetadata().graphCodeBits).isEqualTo(bits);
        checkExact(db, cosine);
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS - 200);
        assertThat(stat(db, "nativeGraphRetrained")).isZero();
        assertThat(stat(db, "nativeGraphStoredVectorReads")).isZero();
        // rescoring for one query reads the stored vectors and gives the exact distances
        final float[] query = one(77);
        final List<Pair<RID, Float>> again = index(db).findNeighborsFromVectorApproximate(query, 10, 100, 3);
        assertThat(stat(db, "nativeGraphStoredVectorReads")).isEqualTo(30);
        final Map<RID, float[]> stored = stored(db);
        for (final Pair<RID, Float> p : again)
          assertThat((double) p.getSecond()).isCloseTo(apart(cosine, query, stored.get(p.getFirst())), within(1e-4));
      }
    }
  }

  /** recall@10 of the graph alone against every row compared, with and without a filter. */
  private static void checkExact(final Database db, final boolean cosine) {
    final Map<RID, float[]> stored = stored(db);
    final Set<RID> members = new HashSet<>();
    int n = 0;
    for (final RID rid : stored.keySet())
      if (n++ % 3 == 0)
        members.add(rid);
    for (final Set<RID> filter : Arrays.asList(null, members)) {
      int hits = 0;
      for (final float[] query : vectors(40, 2)) {
        final Set<RID> exact = stored.entrySet().stream().filter(e -> filter == null || filter.contains(e.getKey()))
            .sorted(Comparator.comparingDouble(e -> apart(cosine, query, e.getValue()))).limit(10).map(Map.Entry::getKey)
            .collect(Collectors.toSet());
        final List<Pair<RID, Float>> found = filter == null ? index(db).findNeighborsFromVector(query, 10, 100) :
            index(db).findNeighborsFromVector(query, 10, 100, filter);
        assertThat(found).hasSize(10).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
        assertThat(found).extracting(Pair::getFirst).doesNotHaveDuplicates().allMatch(stored::containsKey);
        if (filter != null)
          assertThat(found).extracting(Pair::getFirst).allMatch(filter::contains);
        hits += (int) found.stream().filter(p -> exact.contains(p.getFirst())).count();
      }
      assertThat(hits / 400.0).as(filter == null ? "all rows" : "filtered").isGreaterThanOrEqualTo(0.97);
    }
  }

  /** The distance the database reports. */
  private static double apart(final boolean cosine, final float[] a, final float[] b) {
    if (cosine)
      return cosineDistance(a, b);
    double sum = 0;
    for (int i = 0; i < a.length; i++)
      sum += (double) (a[i] - b[i]) * (a[i] - b[i]);
    return sum;
  }

  @Test
  void committedWritesReachTheGraphAndTheDeltaBufferStaysEmpty() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      assertThat(reader(db).usesNativeGraph()).isTrue();
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);

      final float[] added = one(11);
      final RID rid = add(db, added);
      assertThat(search(db, added)).first().isEqualTo(rid);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + 1);

      final float[] replaced = one(12);
      db.transaction(() -> update(db, rid, replaced));
      assertThat(search(db, replaced)).first().isEqualTo(rid);
      assertThat((double) distance(db, replaced, rid)).isLessThan(1e-5);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + 1);

      db.transaction(() -> delete(db, rid));
      assertThat(search(db, replaced)).hasSize(10).doesNotContain(rid);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
      assertThat(reader(db).deltaRows()).isZero();
      assertThat(index(db).getStats().get("graphRebuildCount")).isZero();
      assertThat(index(db).getStats().get("nativeGraphBuilds")).isEqualTo(1);
    }
  }

  @Test
  void aFailedCommitTakesItsInsertsBackAndKeepsWhatItDeleted() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      // rollback after the graph insert
      final float[] added = one(21);
      final AtomicReference<RID> rid = new AtomicReference<>();
      commitThatFails(db, rids.get(0), () -> rid.set(db.newDocument("Doc").set("vector", added).save().getIdentity()));
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
      assertThat((double) index(db).findNeighborsFromVector(added, 1).getFirst().getSecond()).isGreaterThan(1e-5);

      // delete and update, then the commit fails
      commitThatFails(db, rids.get(0), () -> {
        delete(db, rids.get(5));
        update(db, rids.get(6), one(22));
      });
      assertThat(search(db, data[5])).first().isEqualTo(rids.get(5));
      assertThat(search(db, data[6])).first().isEqualTo(rids.get(6));
      assertThat((double) distance(db, data[6], rids.get(6))).isLessThan(1e-5);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);

      // delete, then an explicit rollback
      db.begin();
      delete(db, rids.get(7));
      db.rollback();
      assertThat(search(db, data[7])).first().isEqualTo(rids.get(7));
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
    }
  }

  @Test
  void aSearchInsideATransactionSeesItsOwnRows() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final float[] added = one(31);
      final float[] replaced = one(32);
      db.begin();
      final RID rid = db.newDocument("Doc").set("vector", added).save().getIdentity();
      delete(db, rids.get(3));
      update(db, rids.get(4), replaced);
      assertThat(search(db, added)).first().isEqualTo(rid);
      assertThat(search(db, data[3])).doesNotContain(rids.get(3));
      assertThat(search(db, replaced)).first().isEqualTo(rids.get(4));
      assertThat(search(db, data[4])).doesNotHaveDuplicates().hasSize(10);
      db.rollback();
      assertThat(search(db, data[3])).first().isEqualTo(rids.get(3));
      assertThat(search(db, data[4])).first().isEqualTo(rids.get(4));
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
    }
  }

  @Test
  void aReopenedIndexBuildsTheGraphFromThePagesAndRanksOnTheStoredVectors() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        db.transaction(() -> {
          delete(db, rids.get(1));
          update(db, rids.get(2), one(41));
        });
      }
      deleteSnapshots();
      try (final Database db = factory.open()) {
        assertThat(reader(db).usesNativeGraph()).isTrue();
        assertThat(reader(db).nativeWalk()).isNull();
        // a write before the graph exists is in the pages the build reads
        final float[] added = one(42);
        final RID rid = add(db, added);
        assertThat(search(db, added)).first().isEqualTo(rid);
        assertThat(search(db, one(41))).first().isEqualTo(rids.get(2));
        assertThat(search(db, data[1])).doesNotContain(rids.get(1));
        final NativeVectorGraph.Walk walk = reader(db).nativeWalk();
        assertThat(walk.live()).isEqualTo(ROWS);
        assertThat(walk.unreached()).isLessThanOrEqualTo(walk.live() / 200);

        // every live row, also those no path of the graph reaches
        assertThat(index(db).findNeighborsFromVector(data[0], ROWS)).extracting(Pair::getFirst).doesNotHaveDuplicates().hasSize(ROWS);

        final Map<RID, float[]> stored = stored(db);
        int hits = 0;
        for (final float[] query : vectors(40, 2)) {
          final Set<RID> exact = Set.copyOf(nearest(stored, query, r -> true));
          final List<Pair<RID, Float>> found = index(db).findNeighborsFromVector(query, 10, 100);
          assertThat(found).hasSize(10).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
          hits += (int) found.stream().filter(p -> exact.contains(p.getFirst())).count();
        }
        assertThat(hits / 400.0).isGreaterThanOrEqualTo(0.95);
        assertThat(index(db).findNeighborsFromVector(data[9], 3, -1, Set.of(rids.get(100), rids.get(1)))).extracting(Pair::getFirst)
            .containsExactly(rids.get(100));
      }
    }
  }

  private static Map<RID, float[]> stored(final Database db) {
    final Map<RID, float[]> stored = new HashMap<>();
    db.iterateType("Doc", false).forEachRemaining(r -> stored.put(r.getIdentity(), (float[]) r.asDocument().get("vector")));
    return stored;
  }

  /** The 10 rows nearest by cosine of those that {@code allowed} lets pass, every one compared. */
  private static List<RID> nearest(final Map<RID, float[]> stored, final float[] query, final Predicate<RID> allowed) {
    return stored.entrySet().stream().filter(e -> allowed.test(e.getKey()))
        .sorted(Comparator.comparingDouble(e -> cosineDistance(e.getValue(), query))).limit(10).map(Map.Entry::getKey).toList();
  }

  private static double cosineDistance(final float[] a, final float[] b) {
    double dot = 0, aa = 0, bb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += (double) a[i] * b[i];
      aa += (double) a[i] * a[i];
      bb += (double) b[i] * b[i];
    }
    return 1 - dot / Math.sqrt(aa * bb);
  }

  /** A filter that only answers whether it lets one row pass, as the {@code where} of a search without an index for it. */
  private static final class Asked extends AbstractSet<RID> implements PredicateRidSet {
    private final Set<RID> members;
    private final boolean  superset;// lists all rows, not only its members
    private final Set<RID> all;
    private int            tests;

    private Asked(final Set<RID> members, final Set<RID> all) {
      this.members = members;
      this.all = all;
      this.superset = all != null;
    }

    @Override
    public boolean contains(final Object rid) {
      tests++;
      return members.contains(rid);
    }

    @Override
    public Candidates listCandidates(final int bucketId, final int maxCandidates) {
      return superset && all.size() <= maxCandidates ? new Candidates(all, false) : null;
    }

    @Override
    public Iterator<RID> iterator() {
      throw new UnsupportedOperationException();
    }

    @Override
    public int size() {
      return Integer.MAX_VALUE;
    }
  }

  @Test
  void filteredNeighborsFollowAMoveAndAReusedIdAcrossReopen() {
    final float[][] data = vectors(4000, 17);
    // Two orthogonal queries. Give each a different set of close neighbors in each filter,
    // with an unambiguous order. A global top ten filtered afterwards cannot fill either filter.
    final float[][] queries = new float[2][DIMENSIONS];
    queries[0][0] = queries[1][1] = 1;
    data[0] = queries[0];
    data[1] = queries[1];
    for (final int start : new int[] { 2, 40, 400 })
      for (int i = 0; i < 24; i++) {
        final float[] v = queries[i % 2].clone();
        v[2 + i / 2] = (start == 2 ? 0.40f : start == 40 ? 0.22f : 0.04f) + 0.01f * (i / 2);
        data[start + i] = v;
      }

    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Map<RID, float[]> live;
      try (final Database db = create(factory, data, rids, NATIVE)) {
        live = expected(rids, data);
        db.transaction(() -> db.lookupByRID(rids.get(1), true).asDocument().modify().set("n", 1).save());
        checkEligibleNeighbors(db, queries, rids, live);
        db.transaction(() -> {
          update(db, rids.get(0), queries[1]);
          delete(db, rids.get(1));
        });
        live.put(rids.get(0), queries[1]);
        live.remove(rids.get(1));
        checkEligibleNeighbors(db, queries, rids, live);
      }
      try (final Database db = factory.open()) {
        checkEligibleNeighbors(db, queries, rids, live);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        // Reuse the application ID with a different vector, without assuming the RID is reused.
        db.transaction(() -> rids.set(1, db.newDocument("Doc").set("n", 1).set("vector", queries[0]).save().getIdentity()));
        live.put(rids.get(1), queries[0]);
        checkEligibleNeighbors(db, queries, rids, live);
      }
      try (final Database db = factory.open()) {
        checkEligibleNeighbors(db, queries, rids, live);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        try (final ResultSet rows = db.query("sql", "SELECT FROM Doc WHERE n = 1")) {
          assertThat(rows.next().getIdentity()).contains(rids.get(1));
          assertThat(rows.hasNext()).isFalse();
        }
      }
    }
  }

  private static void checkEligibleNeighbors(final Database db, final float[][] queries, final List<RID> rids,
      final Map<RID, float[]> live) {
    for (final int percent : new int[] { 1, 10, 100 }) {
      // Keep the deleted RID eligible until reinsertion. The index must exclude it itself.
      final Set<RID> allowed = percent == 100 ? null : Set.copyOf(rids.subList(0, rids.size() * percent / 100));
      for (final float[] query : queries) {
        final List<RID> exact = nearest(live, query, rid -> allowed == null || allowed.contains(rid));
        final List<Pair<RID, Float>> found = index(db).findNeighborsFromVector(query, 10, 200, allowed);
        assertThat(found).as("eligible %d%%, query %s", percent, query[1]).extracting(Pair::getFirst)
            .containsExactlyElementsOf(exact);
        for (final Pair<RID, Float> hit : found)
          assertThat(hit.getSecond()).isCloseTo((float) cosineDistance(live.get(hit.getFirst()), query), within(1e-5f));
      }
    }
  }

  @Test
  void aFilteredSearchFindsTheNearestOfTheRowsItLetsPass() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      db.transaction(() -> {
        for (int i = 0; i < 40; i++)
          delete(db, rids.get(i * 7));
      });
      final Map<RID, float[]> stored = stored(db);
      final Set<RID> all = Set.copyOf(rids);
      // of every 2, 10, and 100 rows one, and the rows of one of the 20 groups, which most queries are far from
      for (final int[] rule : new int[][] { { 2, 1 }, { 10, 3 }, { 100, 21 }, { 20, 5 } }) {
        final Set<RID> members = new HashSet<>();
        for (int i = rule[1]; i < ROWS; i += rule[0])
          members.add(rids.get(i));
        for (final Supplier<Set<RID>> filter : List.<Supplier<Set<RID>>>of(() -> members, () -> new Asked(members, null),
            () -> new Asked(members, all))) {
          int hits = 0, wanted = 0;
          for (final float[] query : vectors(40, 2)) {
            final List<RID> exact = nearest(stored, query, members::contains);
            final List<Pair<RID, Float>> found = index(db).findNeighborsFromVector(query, 10, -1, filter.get());
            assertThat(found).hasSameSizeAs(exact).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
            assertThat(found).extracting(Pair::getFirst).doesNotHaveDuplicates().allMatch(members::contains);
            hits += (int) found.stream().filter(p -> exact.contains(p.getFirst())).count();
            wanted += exact.size();
          }
          assertThat((double) hits / wanted).as("one of %d", rule[0]).isGreaterThanOrEqualTo(0.97);
        }
      }
      // the walk stops when it has enough
      final Asked most = new Asked(new HashSet<>(rids.subList(0, ROWS * 3 / 4)), null);
      index(db).findNeighborsFromVector(one(3), 10, -1, most);
      assertThat(most.tests).isLessThan(ROWS / 2);

      // one that lets nothing pass does not make it walk the whole graph, one row at a time
      FaultyProvider.widest = 0;
      assertThat(index(db).findNeighborsFromVector(one(3), 1, -1, new Asked(Set.of(), null))).isEmpty();
      assertThat(FaultyProvider.widest).isBetween(100, ROWS / 4 + 1);
    }
  }

  @Test
  void aGraphThatFailsAfterAFirstAnswerLeavesTheRestToTheScan() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      final Map<RID, float[]> stored = stored(db);
      final Set<RID> members = new HashSet<>();
      for (int i = 0; i < ROWS; i++)
        if (i / 20 % 2 == 0)// of each of the 20 groups half
          members.add(rids.get(i));
      final Asked half = new Asked(members, null);
      // half of the first 30 rows pass, more than the 10 asked for and fewer than are ranked: the second search has a wider beam
      FaultyProvider.panicAbove = 110;
      final List<Pair<RID, Float>> found = index(db).findNeighborsFromVector(one(3), 10, -1, half);
      assertThat(FaultyProvider.panicAbove).as("the panic").isZero();
      assertThat(half.tests).isGreaterThanOrEqualTo(ROWS);
      assertThat(found).extracting(Pair::getFirst).containsExactlyElementsOf(nearest(stored, one(3), members::contains));
      assertThat(stat(db, "nativeGraphBytes")).isZero();
    }
  }

  @Test
  void aFilterThatLetsManyRowsPassIsWalked() {
    final int rows = 45_000;
    final float[][] data = vectors(rows, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Map<RID, float[]> stored = stored(db);
      final Set<RID> members = new HashSet<>(rids);
      for (int i = 0; i < rows; i += 11)
        members.remove(rids.get(i));
      assertThat(members).hasSizeGreaterThan(40_000);
      int hits = 0;
      for (final float[] query : vectors(20, 2)) {
        final List<RID> exact = nearest(stored, query, members::contains);
        final List<RID> found = index(db).findNeighborsFromVector(query, 10, 200, members).stream().map(Pair::getFirst).toList();
        assertThat(found).hasSize(10).allMatch(members::contains);
        hits += (int) found.stream().filter(exact::contains).count();
      }
      assertThat(hits / 200.0).isGreaterThanOrEqualTo(0.9);
    }
  }

  private List<Path> snapshots() throws IOException {
    try (final Stream<Path> files = Files.list(directory.resolve("db"))) {
      return files.filter(f -> f.getFileName().toString().endsWith(".diskann")).toList();
    }
  }

  private Path snapshot() throws IOException {
    final List<Path> files = snapshots();
    assertThat(files).hasSize(1);
    return files.getFirst();
  }

  private void deleteSnapshots() {
    try {
      for (final Path file : snapshots())
        Files.delete(file);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static long stat(final Database db, final String name) {
    return index(db).getStats().get(name);
  }

  /** Every expected row is the first answer to its own vector, at distance zero, and no other row is in the graph. */
  private static void assertHolds(final Database db, final Map<RID, float[]> expected, final List<RID> sample) {
    for (final RID rid : sample)
      if (expected.containsKey(rid)) {
        assertThat(search(db, expected.get(rid))).first().isEqualTo(rid);
        assertThat((double) distance(db, expected.get(rid), rid)).isLessThan(1e-5);
      } else
        assertThat(search(db, one(77))).doesNotContain(rid);
    assertThat(reader(db).nativeWalk().live()).isEqualTo(expected.size());
  }

  private static Map<RID, float[]> expected(final List<RID> rids, final float[][] data) {
    final Map<RID, float[]> result = new HashMap<>();
    for (int i = 0; i < data.length; i++)
      result.put(rids.get(i), data[i]);
    return result;
  }

  /** Adds, updates, and deletes a handful of rows. */
  private static void change(final Database db, final List<RID> rids, final Map<RID, float[]> expected, final List<RID> touched) {
    db.transaction(() -> {
      for (int i = 0; i < 20; i++) {
        final float[] added = one(60_000 + i);
        final RID rid = db.newDocument("Doc").set("vector", added).save().getIdentity();
        expected.put(rid, added);
        touched.add(rid);
        final float[] changed = one(61_000 + i);
        update(db, rids.get(100 + i), changed);
        expected.put(rids.get(100 + i), changed);
        touched.add(rids.get(100 + i));
        delete(db, rids.get(200 + i));
        expected.remove(rids.get(200 + i));
        touched.add(rids.get(200 + i));
      }
    });
  }

  @Test
  void aCleanRestartLoadsTheSavedGraph() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> touched = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Map<RID, float[]> expected;
      try (final Database db = create(factory, data, rids, NATIVE)) {
        assertThat(stat(db, "nativeGraphReaderThreads")).isEqualTo(1);
        expected = expected(rids, data);
        change(db, rids, expected, touched);
        // takes the deleted rows out first: none is left for the file
        reader(db).nativeWalk();
      }
      snapshot();
      try (final Database db = factory.open()) {
        assertHolds(db, expected, touched);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        assertThat(stat(db, "nativeGraphLoadInserted")).isZero();
        assertThat(stat(db, "nativeGraphLoadDeleted")).isZero();
      }
    }
  }

  @Test
  void writesAfterTheSnapshotAreAppliedToIt() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> touched = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      final Path file = snapshot();
      final byte[] older = Files.readAllBytes(file);
      final Map<RID, float[]> expected = expected(rids, data);
      try (final Database db = factory.open()) {
        change(db, rids, expected, touched);
      }
      // as a process that died before it saved again would leave it
      Files.write(file, older);
      try (final Database db = factory.open()) {
        assertHolds(db, expected, touched);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphLoadInserted")).isEqualTo(40);
        assertThat(stat(db, "nativeGraphLoadDeleted")).isEqualTo(40);
      }
    }
  }

  @Test
  void aKilledProcessLeavesAGraphThatIsBroughtUpToDate() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> touched = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Database first = create(factory, data, rids, NATIVE);
      final Map<RID, float[]> expected = expected(rids, data);
      change(first, rids, expected, touched);
      ((DatabaseInternal) first).kill();
      // lets go of the instance; after a kill it writes nothing
      first.close();
      try (final Database db = factory.open()) {
        assertHolds(db, expected, touched);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphLoadInserted")).isEqualTo(40);
      }
    }
  }

  @Test
  void aDamagedOrHalfWrittenFileMeansABuild() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> sample = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      sample.addAll(rids.subList(0, 20));
      final Path file = snapshot();
      final byte[] good = Files.readAllBytes(file);
      final byte[] changed = good.clone();
      changed[changed.length / 2] ^= 1;
      final byte[] half = Arrays.copyOf(good, good.length / 2);
      for (final byte[] bad : List.of(changed, half, new byte[0])) {
        Files.write(file, bad);
        try (final Database db = factory.open()) {
          assertHolds(db, expected(rids, data), sample);
          assertThat(stat(db, "nativeGraphLoads")).isZero();
          assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
          // read on several threads: nothing holds the database lock here
          if (Runtime.getRuntime().availableProcessors() > 1)
            assertThat(stat(db, "nativeGraphReaderThreads")).isGreaterThan(1);
        }
      }
      // killed while writing the first one: only the temporary is there
      Files.delete(file);
      Files.write(file.resolveSibling(file.getFileName() + ".tmp.1.0"), half);
      try (final Database db = factory.open()) {
        assertHolds(db, expected(rids, data), sample);
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      }
      assertThat(snapshot()).isEqualTo(file);
    }
  }

  @Test
  void aFileFromBeforeACompactionIsNotTaken() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final Map<RID, float[]> expected;
    final List<RID> touched = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final byte[] older;
      final Path before;
      try (final Database db = create(factory, data, rids, NATIVE)) {
        before = snapshot();
        older = Files.readAllBytes(before);
        expected = expected(rids, data);
        change(db, rids, expected, touched);
        assertThat(index(db).scheduleCompaction()).isTrue();
        assertThat(index(db).compact()).isTrue();
      }
      final Path after = snapshot();
      assertThat(after).isNotEqualTo(before);
      Files.write(after, older);
      try (final Database db = factory.open()) {
        assertHolds(db, expected, touched);
        assertThat(stat(db, "nativeGraphLoads")).isZero();
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      }
    }
  }

  @Test
  void aRebuildInPlaceMakesTheGraphAnew() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> touched = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Map<RID, float[]> expected = expected(rids, data);
      change(db, rids, expected, touched);
      final long builds = stat(db, "nativeGraphBuilds");
      db.command("sql", "REBUILD INDEX `Doc[vector]`");
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(builds + 1);
      assertHolds(db, expected, touched);
      snapshot();
    }
  }

  @Test
  void writesGoOnBesideARebuild() throws Exception {
    final float[][] data = vectors(20_000, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Map<RID, float[]> expected = expected(rids, data);
      final List<RID> touched = new ArrayList<>();
      final AtomicReference<Throwable> failure = new AtomicReference<>();
      final Thread rebuild = new Thread(() -> {
        try {
          db.command("sql", "REBUILD INDEX `Doc[vector]`");
        } catch (final Throwable t) {
          failure.set(t);
        }
      });
      rebuild.start();
      int round = 0;
      while (rebuild.isAlive() || round == 0) {
        final float[] added = one(70_000 + round);
        final RID rid = add(db, added);
        expected.put(rid, added);
        touched.add(rid);
        final RID gone = rids.get(round % rids.size());
        db.transaction(() -> delete(db, gone), true, 100);
        expected.remove(gone);
        round++;
      }
      rebuild.join();
      assertThat(failure.get()).isNull();
      assertHolds(db, expected, touched.subList(0, Math.min(50, touched.size())));
    }
  }

  @Test
  void deletedRowsLeaveTheGraphAfterTheCommitAndNoSearchReturnsThemMeanwhile() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final List<RID> gone = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Map<RID, float[]> expected;
      try (final Database db = create(factory, data, rids, NATIVE)) {
        expected = expected(rids, data);
        // 300 deletes would take a commit 6 seconds
        FaultyProvider.slowDelete = 20;
        db.transaction(() -> {
          for (int i = 0; i < 300; i++)
            delete(db, rids.get(i));
        });
        for (int i = 0; i < 300; i++) {
          expected.remove(rids.get(i));
          gone.add(rids.get(i));
        }
        // it may take the place of a deleted one
        final float[] fresh = one(77);
        final RID added = add(db, fresh);
        expected.put(added, fresh);
        gone.remove(added);
        assertThat(stat(db, "nativeGraphDeadRows")).isGreaterThan(100);
        for (int i = 0; i < 30; i++)
          assertThat(search(db, data[i])).hasSize(10).doesNotContainAnyElementsOf(gone);
        assertThat(search(db, fresh)).first().isEqualTo(added);
        // closed with deleted rows still in the graph, and so in its file
        assertThat(stat(db, "nativeGraphDeadRows")).isGreaterThan(0);
      }
      FaultyProvider.slowDelete = 0;
      try (final Database db = factory.open()) {
        assertHolds(db, expected, List.copyOf(expected.keySet()));
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        assertThat(stat(db, "nativeGraphLoadDeleted")).isGreaterThan(0);
        assertThat(stat(db, "nativeGraphLoadInserted")).isZero();
        assertThat(reader(db).nativeWalk().live()).isEqualTo(expected.size());
        assertThat(stat(db, "nativeGraphDeadRows")).isZero();
      }
    }
  }

  @Test
  void whatWaitsForTheDeletedRowsTakesThemOutOnSeveralThreads() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      db.getConfiguration().setValue(GlobalConfiguration.VECTOR_INDEX_GRAPH_BUILD_PARALLELISM, 4);
      final Map<RID, float[]> expected = expected(rids, data);
      FaultyProvider.deleters.clear();
      FaultyProvider.slowDelete = 5;
      deleteFirst(db, rids, expected, 300);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS - 300);
      assertThat(stat(db, "nativeGraphDeadRows")).isZero();
      // this one and the background thread, and the free ones of the pool
      assertThat(FaultyProvider.deleters).hasSizeGreaterThan(2);
      assertHolds(db, expected, List.copyOf(expected.keySet()));
    }
  }

  @Test
  void aDeleteThatFailsOnOneOfSeveralThreadsDropsTheGraphAndTheNextSearchBuildsAnother() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      db.getConfiguration().setValue(GlobalConfiguration.VECTOR_INDEX_GRAPH_BUILD_PARALLELISM, 4);
      final Map<RID, float[]> expected = expected(rids, data);
      final long builds = stat(db, "nativeGraphBuilds");
      FaultyProvider.slowDelete = 5;
      deleteFirst(db, rids, expected, 300);
      FaultyProvider.failDelete = true;
      reader(db).nativeWalk();
      assertThat(stat(db, "nativeGraphDeadRows")).isZero();
      FaultyProvider.failDelete = false;
      assertHolds(db, expected, List.copyOf(expected.keySet()));
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(builds + 1);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS - 300);
    }
  }

  private static void deleteFirst(final Database db, final List<RID> rids, final Map<RID, float[]> expected, final int count) {
    db.transaction(() -> {
      for (int i = 0; i < count; i++)
        delete(db, rids.get(i));
    });
    for (int i = 0; i < count; i++)
      expected.remove(rids.get(i));
  }

  @Test
  void rowsThatTakeTheIdsOfAFailedCommitAfterAReopenStayInTheGraph() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final float[][] lost = vectors(100, 2);
    final float[][] added = vectors(100, 3);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        FaultyProvider.slowDelete = 20;
        commitThatFails(db, rids.get(0), () -> {
          for (final float[] v : lost)
            db.newDocument("Doc").set("vector", v).save();
        });
        assertThat(stat(db, "nativeGraphDeadRows")).isGreaterThan(0);
      }
      try (final Database db = factory.open()) {
        FaultyProvider.slowDelete = 2;
        // loads the graph, whose file has rows of the failed commit
        search(db, data[0]);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        final List<RID> fresh = new ArrayList<>();
        db.transaction(() -> {
          fresh.clear();
          for (final float[] v : added)
            fresh.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
        });
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + added.length);
        for (int i = 0; i < added.length; i++)
          assertThat(search(db, added[i])).first().isEqualTo(fresh.get(i));
      }
    }
  }

  @Test
  void aCompactionRightAfterManyDeletesRenamesNoRowToADeletedOne() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Map<RID, float[]> expected = expected(rids, data);
      FaultyProvider.slowDelete = 2;
      db.transaction(() -> {
        for (int i = 0; i < 500; i++)
          delete(db, rids.get(i));
      });
      for (int i = 0; i < 500; i++)
        expected.remove(rids.get(i));
      assertThat(stat(db, "nativeGraphDeadRows")).isGreaterThan(0);
      final IndexInternal index = index(db);
      assertThat(index.scheduleCompaction()).isTrue();
      assertThat(index.compact()).isTrue();
      FaultyProvider.slowDelete = 0;
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS - 500);
      assertHolds(db, expected, List.copyOf(expected.keySet()));
    }
  }

  @Test
  void aCompactionRenamesTheRowsOfTheGraph() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        db.transaction(() -> {
          for (int i = 0; i < ROWS; i += 3)
            delete(db, rids.get(i));
          for (int i = 1; i < ROWS; i += 3)
            update(db, rids.get(i), data[i] = one(5000 + i));
        });
        final long live = reader(db).nativeWalk().live();
        final int fileBefore = index(db).getFileId();
        final IndexInternal index = index(db);
        assertThat(index.scheduleCompaction()).isTrue();
        assertThat(index.compact()).isTrue();
        assertThat(index(db).getFileId()).isNotEqualTo(fileBefore);
        assertThat(reader(db).nativeWalk().live()).isEqualTo(live);
        assertThat(index(db).getStats().get("nativeGraphBuilds")).isEqualTo(1);
        for (int i = 1; i < 90; i += 3)
          assertThat(search(db, data[i])).first().isEqualTo(rids.get(i));
        final float[] added = one(51);
        final RID rid = add(db, added);
        assertThat(search(db, added)).first().isEqualTo(rid);
        db.transaction(() -> delete(db, rids.get(1)));
        assertThat(search(db, data[1])).doesNotContain(rids.get(1));
        assertThat(reader(db).nativeWalk().live()).isEqualTo(live);
      }
    }
  }

  @Test
  void twoWritersBesideASearcher() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Map<RID, float[]> expected = new ConcurrentHashMap<>();
      for (int i = 0; i < ROWS; i++)
        expected.put(rids.get(i), data[i]);
      final Set<RID> gone = ConcurrentHashMap.newKeySet();
      final List<Throwable> failures = new CopyOnWriteArrayList<>();
      final AtomicBoolean stop = new AtomicBoolean();
      final List<Thread> writers = new ArrayList<>();
      for (int t = 0; t < 2; t++) {
        final int writer = t;
        writers.add(new Thread(() -> {
          try {
            for (int i = 0; i < 150; i++) {
              // each writer has rows of its own, so only page conflicts are left, and those are retried
              final RID updated = rids.get(4 * i + writer);
              final RID deleted = rids.get(4 * i + 2 + writer);
              final float[] changed = one(10_000 + 1000L * writer + i);
              final float[] added = one(20_000 + 1000L * writer + i);
              final RID[] created = new RID[1];
              db.transaction(() -> {
                created[0] = db.newDocument("Doc").set("vector", added).save().getIdentity();
                update(db, updated, changed);
                delete(db, deleted);
              }, true, 100);
              expected.put(updated, changed);
              expected.remove(deleted);
              expected.put(created[0], added);
              gone.add(deleted);
            }
          } catch (final Throwable e) {
            failures.add(e);
          }
        }));
      }
      final Thread searcher = new Thread(() -> {
        final Random random = new Random(3);
        try {
          while (!stop.get()) {
            // near rows the writers are changing
            final int i = 4 * random.nextInt(150) + random.nextInt(2);
            final List<Pair<RID, Float>> found = index(db).findNeighborsFromVector(data[i], 200, 400);
            assertThat(found).extracting(Pair::getFirst).doesNotHaveDuplicates();
            assertThat(found).hasSize(200);
            final RID untouched = rids.get(1500 + random.nextInt(500));
            assertThat(search(db, expected.get(untouched))).contains(untouched);
          }
        } catch (final Throwable e) {
          failures.add(e);
        }
      });
      searcher.start();
      writers.forEach(Thread::start);
      for (final Thread writer : writers)
        writer.join();
      stop.set(true);
      searcher.join();

      assertThat(failures).isEmpty();
      assertThat(reader(db).nativeWalk().live()).isEqualTo(expected.size());
      assertThat(reader(db).deltaRows()).isZero();
      // a slot freed by a delete can be taken again, so a RID that is gone may name a later row
      gone.removeAll(expected.keySet());
      int returned = 0;
      int missed = 0;
      for (final var row : expected.entrySet()) {
        final List<RID> found = search(db, row.getValue());
        returned += (int) found.stream().filter(gone::contains).count();
        if (!found.contains(row.getKey()))
          missed++;
      }
      assertThat(returned).isZero();
      assertThat(missed).isLessThanOrEqualTo(expected.size() / 200);
    }
  }

  @Test
  void aRowUnderUpdateIsFoundExactlyOnce() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final RID row = rids.get(7);
      final List<Throwable> failures = new CopyOnWriteArrayList<>();
      final AtomicBoolean stop = new AtomicBoolean();
      final Thread writer = new Thread(() -> {
        final Random random = new Random(5);
        try {
          while (!stop.get()) {
            // a little off the same place each time: old and new version both rank first for the query
            final float[] next = data[7].clone();
            for (int d = 0; d < next.length; d++)
              next[d] += 0.001f * (random.nextFloat() - 0.5f);
            db.transaction(() -> update(db, row, next));
          }
        } catch (final Throwable e) {
          failures.add(e);
        }
      });
      writer.start();
      try {
        for (int i = 0; i < 2_000; i++)
          assertThat(search(db, data[7])).containsOnlyOnce(row);
      } finally {
        stop.set(true);
        writer.join();
      }
      assertThat(failures).isEmpty();
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
    }
  }

  /** A power cut takes committed pages and leaves the newer file: the same ids are then given to other vectors of the same rows. */
  @Test
  void aFileAheadOfThePagesIsNotTaken() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final Path db = directory.resolve("db");
    final Path older = directory.resolve("older");
    try (final DatabaseFactory factory = new DatabaseFactory(db.toString())) {
      create(factory, data, rids, NATIVE).close();
      copyFiles(db, older);
      // the lost and the new vector of a row are in different clusters: the codes of the one cannot pass for the other
      final float[][] lost = vectors(40, 30_000);
      final float[][] fresh = vectors(20, 40_000);
      // the writes that will be lost, and the graph saved over them
      try (final Database database = factory.open()) {
        search(database, data[0]);
        database.transaction(() -> {
          for (int i = 0; i < 20; i++)
            update(database, rids.get(i), lost[(i + 10) % 20]);
        });
      }
      final Path file = snapshot();
      final Path mark = Path.of(file + ".mark");
      final byte[] ahead = Files.readAllBytes(file);
      final byte[] aheadMark = Files.readAllBytes(mark);
      copyFiles(older, db);
      Files.write(file, ahead);
      Files.write(mark, aheadMark);
      try (final Database database = factory.open()) {
        // before anything loads the graph, so that the new writes take the ids of the lost ones
        database.transaction(() -> {
          for (int i = 0; i < 20; i++)
            update(database, rids.get(i), fresh[i]);
        });
        for (int i = 0; i < 20; i++)
          assertThat(search(database, fresh[i])).as("row %d", i).contains(rids.get(i));
        assertThat(stat(database, "nativeGraphLoads")).isZero();
      }
    }
  }

  @Test
  void rowsNoSearchReachesAreLinkedAfterABuildARebuildAndALoad() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    FaultyProvider.relinks.set(0);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        assertThat(FaultyProvider.relinks.get()).isEqualTo(1);
        add(db, one(5));
        assertThat(FaultyProvider.relinks.get()).as("not after a single write").isEqualTo(1);
        db.command("sql", "REBUILD INDEX `Doc[vector]`");
        assertThat(FaultyProvider.relinks.get()).isEqualTo(2);
        assertThat(index(db).getStats()).containsKey("nativeGraphRelinked");
        assertThat(reader(db).nativeWalk().unreached()).isZero();
      }
      try (final Database db = factory.open()) {
        search(db, data[0]);
        assertThat(FaultyProvider.relinks.get()).isEqualTo(3);
      }
    }
  }

  private static void awaitMore(final AtomicInteger count, final int more) throws InterruptedException {
    final int target = count.get() + more;
    final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    while (count.get() < target && System.nanoTime() < deadline)
      Thread.sleep(1);
    assertThat(count.get()).isGreaterThanOrEqualTo(target);
  }

  private static boolean savingBeside() {
    return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().startsWith("ArcadeDB-NativeGraphSave-"));
  }

  private static void awaitNoSaveBeside() throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    while (savingBeside() && System.nanoTime() < deadline)
      Thread.sleep(10);
    assertThat(savingBeside()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(longs = { 3, 4, 5 })
  void aGraphSavedBesideWritesIsBroughtUpToDateAfterAKill(final long seed) throws Exception {
    final float[][] data = vectors(ROWS, seed);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Database first = create(factory, data, rids, NATIVE);
      final Map<RID, float[]> expected = new ConcurrentHashMap<>(expected(rids, data));
      final List<RID> gone = new CopyOnWriteArrayList<>();
      final long saves = stat(first, "nativeGraphSaves");
      final AtomicBoolean stop = new AtomicBoolean();
      final AtomicReference<Throwable> failure = new AtomicReference<>();
      final AtomicInteger commits = new AtomicInteger();
      final Thread writer = new Thread(() -> {
        try {
          final Random random = new Random(seed);
          final List<RID> mine = new ArrayList<>(rids);
          for (int round = 0; !stop.get(); round++) {
            final float[][] fresh = vectors(300, seed * 100_000 + round);
            final Map<RID, float[]> put = new HashMap<>();
            final List<RID> removed = new ArrayList<>();
            first.transaction(() -> {
              put.clear();
              removed.clear();
              for (int i = 0; i < 200; i++)
                put.put(first.newDocument("Doc").set("vector", fresh[i]).save().getIdentity(), fresh[i]);
              for (int i = 200; i < 300; i++) {
                final RID changed = mine.get(random.nextInt(mine.size()));
                if (!removed.contains(changed)) {
                  update(first, changed, fresh[i]);
                  put.put(changed, fresh[i]);
                }
                final RID victim = mine.get(random.nextInt(mine.size()));
                if (!put.containsKey(victim) && !removed.contains(victim)) {
                  delete(first, victim);
                  removed.add(victim);
                }
              }
            });
            expected.putAll(put);
            removed.forEach(expected::remove);
            gone.addAll(removed);
            mine.removeAll(removed);
            put.keySet().stream().filter(rid -> !mine.contains(rid)).forEach(mine::add);
            commits.incrementAndGet();
          }
        } catch (final Throwable t) {
          failure.set(t);
        }
      });
      // hold the first save until more rows are written, so that the writer surely runs beside it
      FaultyProvider.saveHeld = new CountDownLatch(1);
      final CountDownLatch hold = FaultyProvider.holdSave = new CountDownLatch(1);
      try {
        writer.start();
        assertThat(FaultyProvider.saveHeld.await(2, TimeUnit.MINUTES)).isTrue();
        // rows written after the rows were taken and before the file is, and rows written beside and after its writing
        awaitMore(commits, 2);
        FaultyProvider.holdSave = null;
        hold.countDown();
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        while (stat(first, "nativeGraphSaves") == saves && System.nanoTime() < deadline)
          Thread.sleep(1);
        awaitMore(commits, 2);
      } finally {
        FaultyProvider.holdSave = null;
        hold.countDown();
        stop.set(true);
        writer.join();
      }
      assertThat(failure.get()).isNull();
      awaitNoSaveBeside();
      assertThat(stat(first, "nativeGraphSaves")).isGreaterThan(saves);
      ((DatabaseInternal) first).kill();
      // lets go of the instance; after a kill it writes nothing
      first.close();
      try (final Database db = factory.open()) {
        for (final Map.Entry<RID, float[]> row : expected.entrySet())
          assertThat(search(db, row.getValue())).as("row %s", row.getKey()).contains(row.getKey());
        // without the places that newer rows took
        final Set<RID> dead = new HashSet<>(gone);
        dead.removeAll(expected.keySet());
        assertThat(dead).isNotEmpty();
        for (int i = 0; i < 200; i++)
          assertThat(search(db, one(seed * 100 + i))).doesNotContainAnyElementsOf(dead);
        assertThat(reader(db).nativeWalk()).satisfies(walk -> {
          assertThat(walk.live()).isEqualTo(expected.size());
          assertThat(walk.unreached()).isZero();
        });
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        assertThat(stat(db, "nativeGraphLoadInserted")).isPositive();
      }
    }
  }

  @Test
  void aCompactionStopsASaveBesideWrites() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      final Map<RID, float[]> expected;
      final List<RID> touched = new ArrayList<>();
      try (final Database db = create(factory, data, rids, NATIVE)) {
        expected = expected(rids, data);
        final Path before = snapshot();
        FaultyProvider.saveHeld = new CountDownLatch(1);
        final CountDownLatch hold = FaultyProvider.holdSave = new CountDownLatch(1);
        final long saves = stat(db, "nativeGraphSaves");
        try {
          // 3 rounds of 2,000 updates, each an insert and a delete
          for (int round = 0; round < 3; round++) {
            final float[][] fresh = vectors(ROWS, 500 + round);
            db.transaction(() -> {
              for (int i = 0; i < ROWS; i++)
                update(db, rids.get(i), fresh[i]);
            });
            for (int i = 0; i < ROWS; i++)
              expected.put(rids.get(i), fresh[i]);
          }
          assertThat(FaultyProvider.saveHeld.await(1, TimeUnit.MINUTES)).isTrue();
          assertThat(index(db).scheduleCompaction()).isTrue();
          assertThat(index(db).compact()).isTrue();
        } finally {
          FaultyProvider.holdSave = null;
          hold.countDown();
        }
        awaitNoSaveBeside();
        // only the save after the compaction
        assertThat(stat(db, "nativeGraphSaves")).isEqualTo(saves + 1);
        assertThat(snapshot()).isNotEqualTo(before);
        try (final Stream<Path> files = Files.list(before.getParent())) {
          assertThat(files.map(f -> f.getFileName().toString()).filter(f -> f.startsWith(before.getFileName().toString()))
              .filter(f -> f.contains(".diskann"))).isEmpty();
        }
        touched.addAll(rids.subList(0, 30));
      }
      try (final Database db = factory.open()) {
        assertHolds(db, expected, touched);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
      }
    }
  }

  private static void awaitWarmUp(final Database db) {
    assertThat(((DatabaseInternal) db).getSchema().getEmbedded().awaitIndexWarmUp(60_000)).isTrue();
  }

  @Test
  void aSavedGraphIsLoadedAtOpenWhenTheSettingAsks() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      try (final Database db = factory.open()) {
        awaitWarmUp(db);
        assertThat(stat(db, "nativeGraphLoads")).as("off: on first use").isZero();
      }
      GlobalConfiguration.VECTOR_INDEX_NATIVE_GRAPH_LOAD_AT_OPEN.setValue(true);
      try {
        try (final Database db = factory.open()) {
          awaitWarmUp(db);
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          assertThat(search(db, data[7])).first().isEqualTo(rids.get(7));
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        }

        // a search waits for the load that runs
        FaultyProvider.loadHeld = new CountDownLatch(1);
        CountDownLatch hold = FaultyProvider.holdLoad = new CountDownLatch(1);
        try (final Database db = factory.open()) {
          assertThat(FaultyProvider.loadHeld.await(1, TimeUnit.MINUTES)).isTrue();
          final CompletableFuture<List<RID>> answer = CompletableFuture.supplyAsync(() -> search(db, data[7]));
          assertThatThrownBy(() -> answer.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
          FaultyProvider.holdLoad = null;
          hold.countDown();
          assertThat(answer.get(1, TimeUnit.MINUTES)).first().isEqualTo(rids.get(7));
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          assertThat(stat(db, "nativeGraphBuilds")).isZero();
        }

        // a close while the load runs
        FaultyProvider.loadHeld = new CountDownLatch(1);
        hold = FaultyProvider.holdLoad = new CountDownLatch(1);
        final Database closing = factory.open();
        assertThat(FaultyProvider.loadHeld.await(1, TimeUnit.MINUTES)).isTrue();
        closing.close();
        FaultyProvider.holdLoad = null;
        // and at whatever point of the load a close comes
        for (int i = 0; i < 20; i++) {
          final Database db = factory.open();
          Thread.sleep(i % 5);
          db.close();
        }
        try (final Database db = factory.open()) {
          awaitWarmUp(db);
          assertHolds(db, expected(rids, data), rids.subList(0, 20));
          assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
          assertThat(stat(db, "nativeGraphBuilds")).isZero();
        }
      } finally {
        FaultyProvider.holdLoad = null;
        GlobalConfiguration.VECTOR_INDEX_NATIVE_GRAPH_LOAD_AT_OPEN.reset();
      }
    }
  }

  private static void copyFiles(final Path from, final Path to) throws IOException {
    Files.createDirectories(to);
    try (final Stream<Path> old = Files.list(to)) {
      for (final Path file : old.filter(Files::isRegularFile).toList())
        Files.delete(file);
    }
    try (final Stream<Path> files = Files.list(from)) {
      for (final Path file : files.filter(Files::isRegularFile).toList())
        Files.copy(file, to.resolve(file.getFileName()));
    }
  }

  @Test
  void everyRowDeletedAndThenNewOnes() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      db.transaction(() -> rids.forEach(rid -> delete(db, rid)));
      assertThat(search(db, data[0])).isEmpty();
      final RID first = add(db, data[1]);
      assertThat(search(db, data[1])).containsExactly(first);
      final float[][] more = vectors(100, 7);
      final List<RID> added = new ArrayList<>();
      db.transaction(() -> {
        for (final float[] v : more)
          added.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
      });
      for (int i = 0; i < more.length; i += 9)
        assertThat(search(db, more[i])).contains(added.get(i));
      assertThat(reader(db).nativeWalk().live()).isEqualTo(101);
    }
  }

  @Test
  void manyIdenticalVectorsWithSomeDeleted() {
    final float[][] data = vectors(ROWS, 1);
    for (int i = 0; i < ROWS / 2; i++)
      data[i] = data[0].clone();
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Set<RID> same = new HashSet<>(rids.subList(0, ROWS / 2));
      assertThat(search(db, data[0])).hasSize(10).doesNotHaveDuplicates().allMatch(same::contains);
      db.transaction(() -> {
        for (int i = 0; i < ROWS / 2; i += 2) {
          delete(db, rids.get(i));
          same.remove(rids.get(i));
        }
      });
      // the nearest ten; the next test asks for all of them
      assertThat(search(db, data[0])).hasSize(10).doesNotHaveDuplicates().allMatch(same::contains);
      // the case that failed without saturation: 82 of the 500 that are left
      final long left = index(db).findNeighborsFromVector(data[0], 100).stream().map(Pair::getFirst).filter(same::contains).count();
      System.out.println("IDENTICAL after deletes: " + left + " of 100, unreached " + reader(db).nativeWalk().unreached());
      assertThat(left).isGreaterThanOrEqualTo(99);
      // the rows that differ are still found
      for (int i = ROWS / 2 + 1; i < ROWS; i += 97)
        assertThat(search(db, data[i])).contains(rids.get(i));
    }
  }

  @Test
  void everyOneOfManyIdenticalVectorsIsFound() {
    final float[][] data = vectors(ROWS, 1);
    for (int i = 0; i < ROWS / 2; i++)
      data[i] = data[0].clone();
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final Set<RID> same = new HashSet<>(rids.subList(0, ROWS / 2));
      // an approximate graph built on several threads: a row or two of the thousand can be on no path
      assertThat(index(db).findNeighborsFromVector(data[0], ROWS / 2).stream().map(Pair::getFirst).filter(same::contains).count())
          .isGreaterThanOrEqualTo(ROWS / 2 - 5);
    }
  }

  @Test
  void anIndexDroppedBesideSearchesAndWrites() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final LSMVectorIndex index = index(db);
      search(db, data[0]);
      final AtomicBoolean stop = new AtomicBoolean();
      final List<Throwable> failures = new CopyOnWriteArrayList<>();
      final Thread writer = new Thread(() -> {
        try {
          for (int i = 0; !stop.get(); i++)
            add(db, one(50_000 + i));
        } catch (final Throwable e) {
          failures.add(e);
        }
      });
      final Thread searcher = new Thread(() -> {
        try {
          while (!stop.get())
            index.findNeighborsFromVector(data[3], 10);
        } catch (final ConcurrentModificationException e) {
          // the engine's own answer to a search on an index that a schema change retired
        } catch (final Throwable e) {
          // a search on the index that is going may be refused; it must not crash
          if (!stop.get() && db.getSchema().existsIndex("Doc[vector]"))
            failures.add(e);
        }
      });
      writer.start();
      searcher.start();
      Thread.sleep(200);
      db.command("sql", "DROP INDEX `Doc[vector]`");
      Thread.sleep(200);
      stop.set(true);
      writer.join();
      searcher.join();
      assertThat(failures).isEmpty();
      assertThat(snapshots()).isEmpty();
    }
  }

  @Test
  void aTruncatedTypeStartsAnEmptyGraph() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      db.command("sql", "TRUNCATE TYPE Doc UNSAFE");
      assertThat(search(db, data[0])).isEmpty();
      final RID first = add(db, data[1]);
      assertThat(search(db, data[1])).containsExactly(first);
    }
  }

  @Test
  void tenThousandInsertsRolledBack() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      final float[][] more = vectors(10_000, 9);
      db.begin();
      for (final float[] v : more)
        db.newDocument("Doc").set("vector", v).save();
      db.rollback();
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
      assertThat(search(db, more[0])).isSubsetOf(rids);
      // and one that fails at commit, after its rows went into the graph
      try {
        commitThatFails(db, rids.get(5), () -> {
          for (final float[] v : more)
            db.newDocument("Doc").set("vector", v).save();
        });
      } catch (final Exception e) {
        throw new AssertionError(e);
      }
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
      assertThat(search(db, more[0])).isSubsetOf(rids);
    }
  }

  @Test
  void aTableOfOneVectorGetsItsGraphWhenOthersArrive() {
    othersArriveAfter(one(60_000), one(60_000), 0f);
  }

  /** Rows that differ by less than the codes could tell apart give as little to train on as equal ones. */
  @Test
  void aTableOfNearlyOneVectorGetsItsGraphWhenOthersArrive() {
    othersArriveAfter(one(60_000), one(60_000), 0.0001f);
  }

  @Test
  void aTableOfTwoNearlyEqualGroupsGetsItsGraphWhenOthersArrive() {
    othersArriveAfter(one(60_000), one(60_001), 0.0001f);
  }

  private void othersArriveAfter(final float[] even, final float[] odd, final float noise) {
    final Random random = new Random(11);
    final float[][] data = new float[ROWS][];
    for (int i = 0; i < ROWS; i++) {
      data[i] = (i % 2 == 0 ? even : odd).clone();
      for (int d = 0; d < DIMENSIONS; d++)
        data[i][d] += noise * (random.nextFloat() - 0.5f);
    }
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      assertThat(search(db, even)).hasSize(10);
      assertThat(stat(db, "nativeGraphBuilds")).as("nothing to train on yet").isZero();
      final float[][] others = vectors(500, 61_000);
      final List<RID> added = new ArrayList<>();
      db.transaction(() -> {
        for (final float[] v : others)
          added.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
      });
      int missed = 0;
      for (int i = 0; i < others.length; i++)
        if (!search(db, others[i]).contains(added.get(i)))
          missed++;
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      assertThat(missed).isLessThanOrEqualTo(5);
    }
  }

  @Test
  void aPanicInASearchDropsTheGraphAndTheScanAnswers() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      FaultyProvider.panicOnce = true;
      assertThat(search(db, data[7])).contains(rids.get(7));
      assertThat(stat(db, "nativeGraphBytes")).isZero();
      // and the next one builds another
      assertThat(search(db, data[8])).contains(rids.get(8));
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(2);
    }
  }

  @Test
  void theRowsOfALargeCommitGoInSideBySide() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      db.getConfiguration().setValue(GlobalConfiguration.VECTOR_INDEX_GRAPH_BUILD_PARALLELISM, 4);
      final float[][] more = vectors(400, 62_000);
      final List<RID> added = new ArrayList<>();
      // an insert that no second one joins fails, and its graph is dropped: another build
      FaultyProvider.together = new CountDownLatch(2);
      try {
        db.transaction(() -> {
          for (final float[] v : more)
            added.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
        });
        assertThat(FaultyProvider.together.getCount()).isZero();
      } finally {
        FaultyProvider.together = null;
      }
      int missed = 0;
      for (int i = 0; i < more.length; i++)
        if (!search(db, more[i]).contains(added.get(i)))
          missed++;
      assertThat(missed).isLessThanOrEqualTo(4);
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + 400);
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
    }
  }

  @Test
  void aGraphWithoutMemoryForMoreRowsGoesOnAndTheOthersAreCompared() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final float[][] more = vectors(50, 70_000);
    final List<RID> added = new ArrayList<>();
    final long again = NativeGraphRoom.again(0);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        search(db, data[0]);
        FaultyProvider.noRoom = true;
        db.transaction(() -> {
          for (final float[] v : more)
            added.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
        });
        for (int round = 0; round < 3; round++)
          for (int i = 0; i < more.length; i++)
            assertThat(search(db, more[i])).contains(added.get(i));
        assertThat(search(db, data[20])).contains(rids.get(20));
        assertThat(stat(db, "nativeGraphNoRoom")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
        // taken out of the waiting ones too
        db.transaction(() -> delete(db, added.get(7)));
        assertThat(search(db, more[7])).doesNotContain(added.get(7));
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
      }
      // the saved graph knows that it lacks them, and there is no room yet
      try (final Database db = factory.open()) {
        for (int i = 0; i < more.length; i++)
          if (i != 7)
            assertThat(search(db, more[i])).contains(added.get(i));
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS);
        FaultyProvider.noRoom = false;
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (reader(db).nativeWalk().live() < ROWS + more.length - 1 && System.nanoTime() < end) {
          search(db, data[0]);
          Thread.sleep(20);
        }
        assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + more.length - 1);
        assertThat(stat(db, "nativeGraphRowsOutside")).isZero();
        for (int i = 0; i < more.length; i++)
          assertThat(search(db, more[i]).contains(added.get(i))).isEqualTo(i != 7);
      }
      // now it has them
      try (final Database db = factory.open()) {
        search(db, data[0]);
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphLoadInserted")).isZero();
      }
    } finally {
      FaultyProvider.noRoom = false;
      NativeGraphRoom.again(again);
    }
  }

  @Test
  void aGraphThatWouldNotFitIsNotBuiltUntilItCouldOrIsAskedFor() {
    final int rows = 24_000;
    final float[][] data = vectors(rows, 1);
    final List<RID> rids = new ArrayList<>();
    GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(1);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      for (int i = 0; i < 3; i++)
        assertThat(search(db, data[i])).contains(rids.get(i));
      assertThat(stat(db, "nativeGraphNoRoom")).isEqualTo(1);
      assertThat(stat(db, "nativeGraphBuilds")).isZero();
      // with fewer rows it fits
      db.transaction(() -> {
        for (int i = 100; i < rows - 2000; i++)
          delete(db, rids.get(i));
      });
      assertThat(search(db, data[20])).contains(rids.get(20));
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
    } finally {
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.reset();
    }
  }

  @Test
  void aRebuildWithMoreMemoryBuildsWhatDidNotFit() {
    final float[][] data = vectors(24_000, 1);
    final List<RID> rids = new ArrayList<>();
    GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(1);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      assertThat(stat(db, "nativeGraphBuilds")).isZero();
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(100);
      db.command("sql", "REBUILD INDEX `" + index(db).getName() + "`").close();
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      assertThat(search(db, data[20])).contains(rids.get(20));
    } finally {
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.reset();
    }
  }

  @Test
  void rowsThatDidNotFitGoInWhenTheLimitIsRaised() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final float[][] more = vectors(3000, 70_000);
    final List<RID> added = new ArrayList<>();
    final long again = NativeGraphRoom.again(0);
    GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(1);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      search(db, data[0]);
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      db.transaction(() -> {
        for (final float[] v : more)
          added.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
      });
      // 4,096 rows fit, less the start point
      assertThat(stat(db, "nativeGraphRowsOutside")).isEqualTo(ROWS + more.length - 4095);
      for (int i = 0; i < more.length; i += 100)
        assertThat(search(db, more[i])).contains(added.get(i));
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(100);
      final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (stat(db, "nativeGraphRowsOutside") > 0 && System.nanoTime() < end) {
        search(db, data[0]);
        Thread.sleep(20);
      }
      assertThat(reader(db).nativeWalk().live()).isEqualTo(ROWS + more.length);
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
    } finally {
      NativeGraphRoom.again(again);
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.reset();
    }
  }

  @Test
  void aSavedGraphThatDoesNotFitForItsDeletedRowsIsBuiltAnew() {
    final int rows = 12_000;
    final float[][] data = vectors(rows, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = create(factory, data, rids, NATIVE)) {
        search(db, data[0]);
        db.transaction(() -> {
          for (int i = 100; i < rows - 1000; i++)
            delete(db, rids.get(i));
        });
      }
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(1);
      try (final Database db = factory.open()) {
        assertThat(search(db, data[20])).contains(rids.get(20));
        assertThat(stat(db, "nativeGraphLoads")).isZero();
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
        assertThat(reader(db).nativeWalk().live()).isEqualTo(1100);
      }
    } finally {
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.reset();
    }
  }

  @Test
  void theMemoryForGraphsIsHalfOfWhatTheHeapLeaves() {
    final long gb = 1L << 30;
    assertThat(NativeGraphRoom.byDefault(64 * gb, 16 * gb)).isEqualTo(24 * gb);
    // a container that gives the heap three quarters
    assertThat(NativeGraphRoom.byDefault(4 * gb, 3 * gb)).isEqualTo(gb / 2);
    assertThat(NativeGraphRoom.byDefault(10 * gb, 10 * gb)).isEqualTo(gb);
    assertThat(NativeGraphRoom.byDefault(10 * gb, 30 * gb)).isEqualTo(gb);
  }

  @Test
  void aBuildAndALoadWaitForTheReplicatedEntryThatIsBeingApplied() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      for (final String made : List.of("nativeGraphLoads", "nativeGraphBuilds")) {
        try (final Database db = factory.open()) {
          final LSMVectorIndex index = index(db);
          // half applied: its vectors can be in the locations before its records are written
          final Thread applying = new Thread(index::replicatedApplyStarted);
          applying.start();
          applying.join();
          final CompletableFuture<List<RID>> found = CompletableFuture.supplyAsync(() -> search(db, data[0]));
          assertThatThrownBy(() -> found.get(1, TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
          assertThat(stat(db, made)).isZero();
          index.replicatedApplyConcluded();
          assertThat(found.get(1, TimeUnit.MINUTES)).contains(rids.get(0));
          assertThat(stat(db, made)).isEqualTo(1);
          // and one that stands still stops no search that has a graph
          index.replicatedApplyStarted();
          assertThat(search(db, data[1])).contains(rids.get(1));
          index.replicatedApplyConcluded();
        }
        deleteSnapshots();
      }
    }
  }

  @Test
  void aRowThatCouldNotBeReadDuringABuildIsTriedAgain() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      deleteSnapshots();
      try (final Database db = factory.open()) {
        final RID victim = rids.get(5);
        final AtomicBoolean broken = new AtomicBoolean(true);
        final AtomicInteger refused = new AtomicInteger();
        final BeforeRecordReadListener listener = rid -> {
          if (broken.get() && rid.equals(victim)) {
            refused.incrementAndGet();
            throw new IllegalStateException("not readable now");
          }
          return true;
        };
        db.getEvents().registerListener(listener);
        search(db, data[0]);
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
        assertThat(refused.get()).isPositive();
        broken.set(false);
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!search(db, data[5]).contains(victim) && System.nanoTime() < deadline)
          Thread.sleep(20);
        assertThat(search(db, data[5])).contains(victim);
        db.getEvents().unregisterListener(listener);
      }
    }
  }

  /** A search that sees the new graph must also see the rows it lacks; one still on the old graph keeps the old one's. */
  @Test
  void theRowsANewGraphLacksAreNotedBeforeItAnswers() {
    final float[][] data = vectors(ROWS, 1);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, new ArrayList<>(), NATIVE)) {
      final LSMVectorIndex index = index(db);
      final int lackedByOld = 7;
      final int lackedByNew = 11;
      NativeGraphRoom.unread(index, lackedByOld);
      final NativeVectorGraph next = new FaultyProvider().create(NativeVectorGraph.Distance.COSINE, 28, 32, 100, 1.2f, 8,
          Arrays.copyOf(data, 256), ROWS);
      final List<String> missing = new ArrayList<>();
      final AtomicInteger seenNew = new AtomicInteger();
      // publish() reads the set on both sides of the swap: look at what a search would see each time
      final Set<Integer> lacked = new AbstractSet<>() {
        @Override
        public Iterator<Integer> iterator() {
          final boolean swapped = NativeGraphRoom.graph(index) == next;
          final int wanted = swapped ? lackedByNew : lackedByOld;
          if (swapped)
            seenNew.incrementAndGet();
          if (IntStream.of(NativeGraphRoom.noted(index)).noneMatch(id -> id == wanted))
            missing.add(swapped ? "new graph without its unread row" : "old graph without its unread row");
          return List.of(lackedByNew).iterator();
        }

        @Override
        public int size() {
          return 1;
        }
      };
      NativeGraphRoom.publish(index, next, lacked);
      assertThat(seenNew.get()).isPositive();
      assertThat(missing).isEmpty();
      assertThat(NativeGraphRoom.noted(index)).containsOnly(lackedByNew);
    }
  }

  @Test
  void anExplicitBuildOfALoadedGraphBuildsItAnew() {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      // CREATE INDEX builds once
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      // nothing is pending: the graph covers every row
      assertThat(index(db).buildVectorGraphIfPending(null)).isFalse();
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
      index(db).buildVectorGraphNow();
      assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(2);
      assertThat(search(db, data[7])).contains(rids.get(7));
    }
  }

  @Test
  void aGraphThatIsAheadOfThePagesOnlyUntilTheWalIsReplayedIsKept() throws Exception {
    final float[][] data = vectors(ROWS, 1);
    final float[][] more = vectors(40, 30_000);
    final List<RID> rids = new ArrayList<>();
    final List<RID> added = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      final Database first = factory.open();
      search(first, data[0]);
      // the commits reach the WAL and not the data files, and the graph is saved over them
      PageManager.INSTANCE.suspendFlushAndExecute(first, () -> {
        for (final float[] v : more)
          added.add(add(first, v));
        index(first).flush();
        ((DatabaseInternal) first).kill();
      });
      first.close();
      try (final Database db = factory.open()) {
        for (int i = 0; i < more.length; i++)
          assertThat(search(db, more[i])).as("row %d", i).contains(added.get(i));
        assertThat(stat(db, "nativeGraphLoads")).isEqualTo(1);
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
      }
    }
  }

  @Test
  void aScanWithoutAGraphKeepsOnlyTheRowsItCanReturn() throws Exception {
    final int rows = 24_000;
    final float[][] data = vectors(rows, 1);
    final List<RID> rids = new ArrayList<>();
    GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.setValue(1);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString());
        final Database db = create(factory, data, rids, NATIVE)) {
      final List<RID> expected = search(db, data[3]);
      assertThat(expected).hasSize(10).contains(rids.get(3));
      assertThat(stat(db, "nativeGraphBuilds")).isZero();
      // a filter that lets every row pass is asked once for each row the scan meets: at the last one, count what is held
      final String row = LSMVectorIndex.class.getName() + "$ScoredNeighbor";
      final long before = liveInstances(row);
      final long[] held = new long[1];
      final AtomicInteger asked = new AtomicInteger();
      final Set<RID> all = new HashSet<>(rids) {
        @Override
        public boolean contains(final Object o) {
          if (asked.incrementAndGet() == rows)
            held[0] = liveInstances(row) - before;
          return super.contains(o);
        }
      };
      assertThat(index(db).findNeighborsFromVector(data[3], 10, all).stream().map(Pair::getFirst).toList()).isEqualTo(expected);
      assertThat(asked.get()).isEqualTo(rows);
      // the rows are held as ScoredNeighbor: at least the ten best, and not one for each row
      assertThat(held[0]).isBetween(10L, 1_000L);
    } finally {
      GlobalConfiguration.VECTOR_INDEX_NATIVE_MAX_RAM.reset();
    }
  }

  private static long liveInstances(final String type) {
    try {
      final String histogram = (String) ManagementFactory.getPlatformMBeanServer().invoke(
          new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram", new Object[] { new String[0] },
          new String[] { String[].class.getName() });
      for (final String line : histogram.split("\n")) {
        final String[] columns = line.trim().split("\\s+");
        if (columns.length >= 4 && columns[3].equals(type))
          return Long.parseLong(columns[1]);
      }
      return 0;
    } catch (final JMException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aBuildStopsAtTheQuerysTimeout() {
    // enough rows that a build takes far longer than the timeout
    final float[][] data = vectors(20_000, 1);
    final List<RID> rids = new ArrayList<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      create(factory, data, rids, NATIVE).close();
      // CREATE INDEX built it: without the file the next search builds again
      deleteSnapshots();
      try (final Database db = factory.open()) {
        // still in time when the search starts (an expired guard is refused before anything is built), expired during the build
        assertThatThrownBy(() -> index(db).findNeighborsFromVector(data[0], 10, 0, null,
            WorkGuard.forDeadline("the test", System.currentTimeMillis() + 100))).hasMessageContaining("the test");
        assertThat(stat(db, "nativeGraphBuilds")).isZero();
        // the second build is not stopped by the deadline, or a build longer than the timeout would never end
        try {
          index(db).findNeighborsFromVector(data[0], 10, 0, null, WorkGuard.forDeadline("the test", System.currentTimeMillis() + 100));
        } catch (final TimeoutException e) {
          // the search after the build may be too late
        }
        assertThat(stat(db, "nativeGraphBuilds")).isEqualTo(1);
        assertThat(search(db, data[0])).contains(rids.get(0));
      }
    }
  }

  @Test
  void aMissingLibraryLeavesJVectorAndSaysSoOnce() {
    final String file = System.getProperty("arcadedb.diskann.library");
    final List<String> messages = new CopyOnWriteArrayList<>();
    System.setProperty("arcadedb.diskann.library", directory.resolve("nothing.so").toString());
    VectorIndexReader.forgetNativeProviderForTest();
    LogManager.instance().setLogger(new Logger() {
      @Override
      public void log(final Object requester, final Level level, final String message, final Throwable exception, final String context,
          final Object arg1, final Object arg2, final Object arg3, final Object arg4, final Object arg5, final Object arg6,
          final Object arg7, final Object arg8, final Object arg9, final Object arg10, final Object arg11, final Object arg12,
          final Object arg13, final Object arg14, final Object arg15, final Object arg16, final Object arg17) {
        messages.add(message);
      }

      @Override
      public void log(final Object requester, final Level level, final String message, final Throwable exception, final String context,
          final Object... args) {
        messages.add(message);
      }

      @Override
      public void flush() {
        // nothing is held
      }
    });
    try {
      final List<RID> rids = new ArrayList<>();
      final float[][] data = vectors(300, 1);
      try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
        try (final Database db = create(factory, data, rids, NATIVE)) {
          assertThat(reader(db).usesNativeGraph()).isFalse();
          assertThat(search(db, data[1])).first().isEqualTo(rids.get(1));
        }
        try (final Database db = factory.open()) {
          assertThat(reader(db).usesNativeGraph()).isFalse();
          assertThat(search(db, data[2])).first().isEqualTo(rids.get(2));
          // what was asked for is still what the schema says
          assertThat(index(db).toJSON().getString("graphImplementation")).isEqualTo("diskann");
        }
      }
      assertThat(messages.stream().filter(m -> m.contains("is not available"))).hasSize(1);
    } finally {
      if (file != null)
        System.setProperty("arcadedb.diskann.library", file);
      else
        System.clearProperty("arcadedb.diskann.library");
      VectorIndexReader.forgetNativeProviderForTest();
    }
  }

  @Test
  void theBindingCarriesErrorsDeleteRemapSaveAndLoad(@TempDir final Path directory) {
    final DiskAnnGraph.Library library = DiskAnnProvider.library();
    final float[][] data = vectors(500, 3);
    final Path file = directory.resolve("graph");
    try (final DiskAnnGraph graph = DiskAnnGraph.create(library, DiskAnnGraph.Metric.COSINE, DiskAnnGraph.Settings.DEFAULT, data)) {
      for (int i = 0; i < data.length; i++)
        graph.insert(i, data[i]);
      assertThatThrownBy(() -> graph.insert(1, data[1])).isInstanceOf(DiskAnnGraph.DiskAnnException.class).hasMessageContaining("is in the graph");
      assertThatThrownBy(() -> graph.insert(900, new float[3])).isInstanceOf(IllegalArgumentException.class);
      graph.delete(1);
      assertThat(graph.search(data[1], 5, 64)).doesNotContain(1L);
      graph.remap(new long[] { 2 }, new long[] { 1 });
      assertThat(graph.search(data[2], 1, 64)).containsExactly(1L);
      assertThat(graph.nativeBytes()).isPositive();
      graph.save(file, "data-file-1", new byte[] { 1, 2, 3 });
    }
    try (final DiskAnnGraph graph = DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-1")) {
      assertThat(graph.search(data[2], 1, 64)).containsExactly(1L);
      assertThat(graph.payload()).containsExactly(1, 2, 3);
      assertThat(graph.size()).isEqualTo(499);
      assertThat(graph.walk()).isEqualTo(new DiskAnnGraph.Walk(499, 0));
    }
    assertThatThrownBy(() -> DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-2")).hasMessageContaining(
        "another tag");
    final DiskAnnGraph closed = DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-1");
    closed.close();
    assertThatThrownBy(() -> closed.search(data[0], 1, 10)).isInstanceOf(IllegalStateException.class);
  }
}

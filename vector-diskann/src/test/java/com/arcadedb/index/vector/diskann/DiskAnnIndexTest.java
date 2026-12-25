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

import org.assertj.core.data.Offset;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.RID;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.index.vector.LSMVectorIndex;
import com.arcadedb.index.vector.VectorIndexReader;
import com.arcadedb.schema.Type;
import com.arcadedb.utility.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The binding and the tool against a real database. Needs {@code -Darcadedb.diskann.library=<the built library>}. */
class DiskAnnIndexTest {
  private static final int DIMENSIONS = 32;
  private static final int ROWS       = 3000;

  private final DiskAnnGraph.Library library = new DiskAnnGraph.Library(Path.of(System.getProperty("arcadedb.diskann.library")));

  private static float[][] vectors(final int n, final long seed) {
    final Random random = new Random(seed);
    final float[][] centres = new float[20][DIMENSIONS];
    for (final float[] centre : centres)
      for (int i = 0; i < DIMENSIONS; i++)
        centre[i] = random.nextFloat() - 0.5f;
    final float[][] result = new float[n][DIMENSIONS];
    for (int row = 0; row < n; row++)
      for (int i = 0; i < DIMENSIONS; i++)
        result[row][i] = centres[row % 20][i] + 0.6f * (random.nextFloat() - 0.5f);
    return result;
  }

  private static double cosine(final float[] a, final float[] b) {
    double dot = 0, aa = 0, bb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      aa += a[i] * a[i];
      bb += b[i] * b[i];
    }
    return 1 - dot / Math.sqrt(aa * bb);
  }

  private static LSMVectorIndex index(final Database db) {
    return (LSMVectorIndex) ((TypeIndex) db.getSchema().getIndexByName("Doc[vector]")).getIndexesOnBuckets()[0];
  }

  private static List<RID> exact(final float[] query, final float[][] data, final List<RID> rids, final Set<RID> deleted) {
    final List<Integer> rows = new ArrayList<>();
    for (int i = 0; i < data.length; i++)
      if (!deleted.contains(rids.get(i)))
        rows.add(i);
    rows.sort(Comparator.comparingDouble(i -> cosine(query, data[i])));
    return rows.subList(0, 10).stream().map(rids::get).toList();
  }

  @Test
  void buildsFromAReopenedIndexAndRanksOnTheStoredVectors(@TempDir final Path directory) {
    final float[][] data = vectors(ROWS, 1);
    final List<RID> rids = new ArrayList<>();
    final Set<RID> deleted = new HashSet<>();
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = factory.create()) {
        final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
        type.createProperty("vector", Type.ARRAY_OF_FLOATS);
        db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"COSINE\"}");
        db.transaction(() -> {
          for (final float[] v : data)
            rids.add(db.newDocument("Doc").set("vector", v).save().getIdentity());
        });
        // deleted rows and replaced vectors are no longer the index's
        db.transaction(() -> {
          for (int i = 0; i < ROWS; i += 7) {
            db.deleteRecord(db.lookupByRID(rids.get(i), true).asDocument());
            deleted.add(rids.get(i));
          }
          for (int i = 1; i < ROWS; i += 7) {
            data[i] = vectors(1, 1000 + i)[0];
            db.lookupByRID(rids.get(i), true).asDocument().modify().set("vector", data[i]).save();
          }
        });
      }
      try (final Database db = factory.open()) {
        final VectorIndexReader reader = new VectorIndexReader(index(db));
        assertThat(reader.liveIds()).hasSize(ROWS - deleted.size());
        try (final DiskAnnIndex diskann = DiskAnnIndex.build(reader, library, DiskAnnGraph.Settings.DEFAULT, 4)) {
          final DiskAnnGraph.Walk walk = diskann.graph().walk();
          assertThat(walk.live()).isEqualTo(ROWS - deleted.size());
          // pruning can cut a few rows off (the library's own index does too), and which ones depends on the order of the inserting threads
          assertThat(walk.unreached()).isLessThanOrEqualTo(walk.live() / 200);
          int hits = 0;
          for (final float[] query : vectors(40, 2)) {
            final List<Pair<RID, Float>> found = diskann.search(query, 10, 100, 30);
            assertThat(found).hasSize(10);
            assertThat(found).noneMatch(p -> deleted.contains(p.getFirst()));
            assertThat(found).isSortedAccordingTo(Comparator.comparing(Pair::getSecond));
            final float[] first = data[rids.indexOf(found.getFirst().getFirst())];
            assertThat((double) found.getFirst().getSecond()).isCloseTo(cosine(query, first), Offset.offset(1e-5));
            final List<RID> truth = exact(query, data, rids, deleted);
            hits += (int) found.stream().filter(p -> truth.contains(p.getFirst())).count();
          }
          assertThat(hits / 400.0).isGreaterThanOrEqualTo(0.95);
        }
      }
    }
  }

  @Test
  void theBindingCarriesErrorsDeleteRemapSaveAndLoad(@TempDir final Path directory) {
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
      graph.save(file, "data-file-1");
    }
    try (final DiskAnnGraph graph = DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-1")) {
      assertThat(graph.search(data[2], 1, 64)).containsExactly(1L);
      assertThat(graph.walk()).isEqualTo(new DiskAnnGraph.Walk(499, 0));
    }
    assertThatThrownBy(() -> DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-2")).hasMessageContaining(
        "another tag");
    final DiskAnnGraph closed = DiskAnnGraph.load(library, file, DIMENSIONS, DiskAnnGraph.Metric.COSINE, "data-file-1");
    closed.close();
    assertThatThrownBy(() -> closed.search(data[0], 1, 10)).isInstanceOf(IllegalStateException.class);
  }
}

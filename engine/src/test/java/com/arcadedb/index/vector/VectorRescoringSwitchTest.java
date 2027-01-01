package com.arcadedb.index.vector;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** Rescoring on the stored vectors of a BINARY and an INT8 index, on and off. */
class VectorRescoringSwitchTest {
  @TempDir
  Path directory;

  @ParameterizedTest
  @ValueSource(strings = { "BINARY", "INT8" })
  void noStoredVectorIsReadWithRescoringOff(final String quantization) {
    final Random random = new Random(1);
    final float[] query = vector(random);
    final boolean binary = quantization.equals("BINARY");
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = factory.create()) {
        final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
        type.createProperty("vector", Type.ARRAY_OF_FLOATS);
        db.transaction(() -> {
          for (int i = 0; i < 2000; i++)
            db.newDocument("Doc").set("vector", vector(random)).save();
        });
        db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"COSINE\", "
            + "\"quantization\": \"" + quantization + "\"" + (binary ? ", \"rerankOversample\": 0" : "") + "}");
      }
      try (final Database db = factory.open()) {
        final LSMVectorIndex index = (LSMVectorIndex) ((TypeIndex) db.getSchema().getIndexByName("Doc[vector]")).getIndexesOnBuckets()[0];
        if (binary)
          assertThat(index.getMetadata().rerankOversample).isZero();
        final WorkGuard guard = WorkGuard.forCommandDeadline(null);
        // the index's own setting (BINARY: 0, INT8: never by default), and the query's 0
        assertThat(index.findNeighborsFromVector(query, 10, 100)).hasSize(10);
        assertThat(index.findNeighbors(query, 10, 100, -1, null, guard)).hasSize(10);
        assertThat(index.findNeighbors(query, 10, 100, 0, null, guard)).hasSize(10);
        assertThat(index.findNeighborsFromVectorApproximate(query, 10, 100, 0)).hasSize(10);
        assertThat(index.getStats().get("rerankStoredVectorReads")).isZero();
        // on: max(k * value, beam) candidates
        assertThat(index.findNeighbors(query, 10, 100, 1, null, guard)).hasSize(10);
        assertThat(index.getStats().get("rerankStoredVectorReads")).isEqualTo(100);
        assertThat(index.findNeighborsFromVectorApproximate(query, 150, 100, 1)).hasSize(150);
        assertThat(index.getStats().get("rerankStoredVectorReads")).isEqualTo(250);
      }
    }
  }

  /** Asking for no rows loads no graph, also with rescoring and a search beam. */
  @ParameterizedTest
  @ValueSource(strings = { "BINARY", "INT8" })
  void noRowsWantedLoadsNoGraph(final String quantization) {
    final Random random = new Random(1);
    final float[] query = vector(random);
    try (final DatabaseFactory factory = new DatabaseFactory(directory.resolve("db").toString())) {
      try (final Database db = factory.create()) {
        final var type = db.getSchema().buildDocumentType().withName("Doc").withTotalBuckets(1).create();
        type.createProperty("vector", Type.ARRAY_OF_FLOATS);
        db.transaction(() -> {
          for (int i = 0; i < 2000; i++)
            db.newDocument("Doc").set("vector", vector(random)).save();
        });
        db.command("sql", "CREATE INDEX ON Doc (vector) LSM_VECTOR METADATA {\"dimensions\": 32, \"similarity\": \"COSINE\", "
            + "\"quantization\": \"" + quantization + "\"}");
      }
      try (final Database db = factory.open()) {
        final LSMVectorIndex index = (LSMVectorIndex) ((TypeIndex) db.getSchema().getIndexByName("Doc[vector]")).getIndexesOnBuckets()[0];
        assertThat(index.findNeighborsFromVectorApproximate(query, 0, 100, 2)).isEmpty();
        assertThat(index.isWarm()).isFalse();
      }
    }
  }

  private static float[] vector(final Random random) {
    final float[] v = new float[32];
    for (int i = 0; i < v.length; i++)
      v[i] = random.nextFloat() - 0.5f;
    return v;
  }
}

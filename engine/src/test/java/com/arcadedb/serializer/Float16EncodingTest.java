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
package com.arcadedb.serializer;

import com.arcadedb.TestHelper;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.engine.Dictionary;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.GraphBatch;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The {@code FLOAT16} encoding of an {@code ARRAY_OF_FLOATS} property. */
class Float16EncodingTest extends TestHelper {
  private static final float[] VALUES = { 1.1f, -3.14159f, 1.0e-7f, 5.9e-8f, 1.0e-12f, -0.0f, 0.0f, 65504f, 65519f, -65519f, 1234.567f };

  @Test
  void valuesAreRoundedTheSameEverywhere() {
    createType("Doc", true);
    final float[] given = VALUES.clone();
    final RID[] rid = new RID[1];

    database.transaction(() -> {
      final MutableDocument doc = database.newDocument("Doc").set("v", given).save();
      rid[0] = doc.getIdentity();
      assertThat((float[]) doc.get("v")).containsExactly(rounded(VALUES));
      assertThat(vector(rid[0])).containsExactly(rounded(VALUES));
    });

    assertThat(given).as("the caller's array").containsExactly(VALUES);
    assertThat(vector(rid[0])).containsExactly(rounded(VALUES));
    reopenDatabase();
    assertThat(vector(rid[0])).containsExactly(rounded(VALUES));
  }

  @Test
  void aListABoxedArrayAndSqlAreRoundedToo() {
    createType("Doc", true);
    database.transaction(() -> {
      assertThat((float[]) database.newDocument("Doc").set("v", List.of(1.1d, 2.2d)).get("v")).containsExactly(rounded(1.1f, 2.2f));
      assertThat((float[]) database.newDocument("Doc").set("v", new Float[] { 1.1f }).get("v")).containsExactly(rounded(1.1f));
      database.command("sql", "INSERT INTO Doc SET v = [1.1, 2.2]");
    });
    try (final ResultSet rs = database.query("sql", "SELECT v FROM Doc")) {
      assertThat((float[]) rs.next().getProperty("v")).containsExactly(rounded(1.1f, 2.2f));
    }
  }

  /** An index must be given what the record stores, also when the caller changed the record's own array before saving. */
  @Test
  void anArrayChangedInPlaceIsRoundedBeforeItIsSaved() {
    createType("Doc", true);
    final RID[] rid = new RID[1];
    database.transaction(() -> {
      final MutableDocument doc = database.newDocument("Doc").set("v", new float[] { 1f, 2f });
      ((float[]) doc.get("v"))[0] = 1.1f;
      rid[0] = doc.save().getIdentity();
      assertThat((float[]) doc.get("v")).as("after the create").containsExactly(rounded(1.1f, 2f));
    });
    database.transaction(() -> {
      final MutableDocument doc = rid[0].asDocument().modify();
      ((float[]) doc.get("v"))[1] = 2.2f;
      doc.save();
      assertThat((float[]) doc.get("v")).as("after the update").containsExactly(rounded(1.1f, 2.2f));
    });
    assertThat(vector(rid[0])).containsExactly(rounded(1.1f, 2.2f));
  }

  /** A caller may keep the array it got from the record, and change it again after a save. */
  @Test
  void anArrayKeptByTheCallerStaysTheRecordsAfterASave() {
    createType("Doc", true);
    final RID[] rid = new RID[1];
    database.transaction(() -> rid[0] = database.newDocument("Doc").set("v", new float[] { 1f, 2f }).save().getIdentity());
    database.transaction(() -> {
      final MutableDocument doc = rid[0].asDocument().modify();
      final float[] v = (float[]) doc.get("v");
      v[0] = 1.1f;
      doc.save();
      assertThat((float[]) doc.get("v")).isSameAs(v).containsExactly(rounded(1.1f, 2f));
      v[1] = 2.2f;
      doc.save();
    });
    assertThat(vector(rid[0])).containsExactly(rounded(1.1f, 2.2f));

    // one value that cannot be held leaves the whole array as it was
    database.transaction(() -> {
      final MutableDocument doc = rid[0].asDocument().modify();
      final float[] v = (float[]) doc.get("v");
      v[0] = 3.3f;
      v[1] = 1.0e30f;
      assertThatThrownBy(doc::save).hasMessageContaining("FLOAT16");
      assertThat(v).containsExactly(3.3f, 1.0e30f);
      database.rollback();
      database.begin();
    });
  }

  @Test
  void anElementWrittenInPlaceIsRounded() {
    createType("Doc", true);
    database.transaction(() -> {
      final RID rid = database.newDocument("Doc").set("v", new float[] { 1f, 2f }).save().getIdentity();
      database.command("sql", "UPDATE Doc SET v[0] = ?", 1.1f);
      assertThat(vector(rid)).containsExactly(rounded(1.1f, 2f));
      // an integer and a double are rounded in the record before it is written, as a float is
      for (final Number value : new Number[] { 2049, 2049L, 2049d })
        try (final ResultSet rs = database.command("sql", "UPDATE Doc SET v[0] = ? RETURN AFTER", value)) {
          assertThat((float[]) rs.next().getProperty("v")).containsExactly(2048f, 2f);
        }
    });
  }

  @Test
  void aValueThatWouldBecomeInfiniteIsRefusedAndNonFiniteOnesAreKept() {
    createType("Doc", true);
    database.transaction(() -> {
      for (final float tooLarge : new float[] { 65520f, -65520f, 1.0e30f })
        assertThatThrownBy(() -> database.newDocument("Doc").set("v", new float[] { 1f, tooLarge }).save())
            .hasMessageContaining("FLOAT16").hasMessageContaining("property 'v'");
      database.newDocument("Doc").set("v", new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }).save();
    });
    assertThat(database.countType("Doc", false)).isEqualTo(1);
    assertThat((float[]) database.iterateType("Doc", false).next().asDocument().get("v"))
        .containsExactly(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY);
  }

  @Test
  void theRecordIsAboutHalfAsLarge() {
    createType("Doc", false);
    createType("Half", true);
    final float[] vector = randomVector(new Random(1), 256);
    final RID[] rids = new RID[2];
    database.transaction(() -> {
      rids[0] = database.newDocument("Doc").set("v", vector).save().getIdentity();
      rids[1] = database.newDocument("Half").set("v", vector).save().getIdentity();
    });
    assertThat(storedSize(rids[0])).isGreaterThanOrEqualTo(256 * 4);
    assertThat(storedSize(rids[1])).isBetween(256 * 2, 256 * 2 + 20);
  }

  @Test
  void existingRecordsKeepTheirFormUntilUpdated() {
    createType("Doc", false);
    final float[] vector = rounded(randomVector(new Random(2), 64));
    final RID[] rid = new RID[1];
    database.transaction(() -> rid[0] = database.newDocument("Doc").set("v", vector, "name", "a").save().getIdentity());
    final int full = storedSize(rid[0]);

    final Property property = database.getSchema().getType("Doc").getProperty("v");
    property.setEncoding("float16");
    assertThat(storedSize(rid[0])).isEqualTo(full);

    database.transaction(() -> rid[0].asDocument(true).modify().set("name", "b").save());
    assertThat(vector(rid[0])).containsExactly(vector);
    assertThat(storedSize(rid[0])).isLessThan(full - 100);

    property.setEncoding(null);
    assertThat(property.getEncoding()).isNull();
    database.transaction(() -> rid[0].asDocument(true).modify().set("name", "c").save());
    assertThat(storedSize(rid[0])).isEqualTo(full);
    assertThat(vector(rid[0])).containsExactly(vector);
  }

  @Test
  void aStoredValueThatRoundingWouldChangeRefusesTheEncoding() {
    createType("Doc", false);
    for (final float value : new float[] { 1.1f, 1.0e6f }) {
      database.transaction(() -> database.newDocument("Doc").set("v", new float[] { 1f, value }).save());
      assertThatThrownBy(() -> database.command("sql", "ALTER PROPERTY Doc.v encoding FLOAT16"))
          .hasStackTraceContaining("property 'Doc.v'").hasStackTraceContaining("create a new property with the encoding");
      assertThat(property().getEncoding()).isNull();
      database.transaction(() -> database.command("sql", "DELETE FROM Doc"));
    }
    assertThat(dictionaryLabel()).isEqualTo(Dictionary.FIXED_WIDTH_FLOAT_ARRAYS_VERSION);
    database.transaction(() -> database.newDocument("Doc").set("v", new float[] { 1.5f, Float.NaN, -0.0f }).save());
    property().setEncoding("float16");
  }

  @Test
  void creatingThePropertyOverUndeclaredValuesIsHeldToTheSameRule() {
    database.getSchema().createDocumentType("Doc");
    database.transaction(() -> database.newDocument("Doc").set("v", List.of(1.5d, 1.1d)).save());
    assertThatThrownBy(() -> database.command("sql", "CREATE PROPERTY Doc.v ARRAY_OF_FLOATS (encoding FLOAT16)"))
        .hasStackTraceContaining("create a new property with the encoding");
    assertThat(database.getSchema().getType("Doc").existsProperty("v")).isFalse();
    assertThat(dictionaryLabel()).isEqualTo(Dictionary.FIXED_WIDTH_FLOAT_ARRAYS_VERSION);
  }

  @Test
  void aSuperTypeWithTheEncodingIsHeldToTheSameRule() {
    createType("Half", true);
    createType("Doc", false);
    database.getSchema().getType("Doc").dropProperty("v");
    database.transaction(() -> database.newDocument("Doc").set("v", new float[] { 1.1f }).save());
    assertThatThrownBy(() -> database.command("sql", "ALTER TYPE Doc SUPERTYPE +Half"))
        .hasStackTraceContaining("create a new property with the encoding");
    assertThat(database.getSchema().getType("Doc").getSuperTypes()).isEmpty();
  }

  @Test
  void aSubtypeAndAnExternalPropertyTakeTheEncoding() {
    createType("Doc", true);
    database.getSchema().buildDocumentType().withName("Sub").withSuperType("Doc").create();
    createType("Ext", true);
    database.command("sql", "ALTER PROPERTY Ext.v EXTERNAL true");
    final float[] vector = randomVector(new Random(3), 64);
    final RID[] rids = new RID[2];
    database.transaction(() -> {
      rids[0] = database.newDocument("Sub").set("v", vector).save().getIdentity();
      rids[1] = database.newDocument("Ext").set("v", vector).save().getIdentity();
    });
    reopenDatabase();
    assertThat(storedSize(rids[0])).isLessThan(64 * 2 + 20);
    assertThat(vector(rids[0])).containsExactly(rounded(vector));
    assertThat(storedSize(rids[1])).isLessThan(64);
    assertThat(vector(rids[1])).containsExactly(rounded(vector));
  }

  @ParameterizedTest
  @ValueSource(strings = { "NONE", "INT8" })
  void aVectorIndexFindsTheRows(final String quantization) {
    createType("Doc", true);
    database.command("sql", "CREATE INDEX ON Doc (v) LSM_VECTOR METADATA {\"dimensions\": 16, \"similarity\": \"EUCLIDEAN\", "
        + "\"quantization\": \"" + quantization + "\"}");
    final Random random = new Random(4);
    final List<float[]> vectors = new ArrayList<>();
    database.transaction(() -> {
      for (int i = 0; i < 200; i++) {
        final float[] vector = randomVector(random, 16);
        vectors.add(vector);
        database.newDocument("Doc").set("v", vector, "n", i).save();
      }
    });
    assertNearestIsItself(vectors);
    reopenDatabase();
    assertNearestIsItself(vectors);
  }

  @Test
  void graphBatchEdgesAreStoredInTheEncoding() {
    database.getSchema().createVertexType("Node");
    database.getSchema().createEdgeType("Link").createProperty("v", Type.ARRAY_OF_FLOATS).setEncoding("float16");
    final float[] vector = randomVector(new Random(5), 64);
    final RID[] nodes = new RID[2];
    database.transaction(() -> {
      nodes[0] = database.newVertex("Node").save().getIdentity();
      nodes[1] = database.newVertex("Node").save().getIdentity();
    });
    try (final GraphBatch batch = database.batch().build()) {
      batch.newEdge(nodes[0], "Link", nodes[1], "v", vector);
    }
    database.transaction(() -> {
      final Edge edge = nodes[0].asVertex().getEdges(Vertex.DIRECTION.OUT, "Link").iterator().next();
      assertThat((float[]) edge.get("v")).containsExactly(rounded(vector));
      assertThat(storedSize(edge.getIdentity())).isLessThan(64 * 2 + 30);
    });
  }

  @Test
  void aRenamedPropertyKeepsTheEncoding() {
    createType("Doc", true);
    database.command("sql", "ALTER PROPERTY Doc.v name w");
    assertThat(database.getSchema().getType("Doc").getProperty("w").getEncoding()).isEqualTo("float16");
  }

  @Test
  void onlyTheOptionChangesTheDictionaryLabel() {
    createType("Doc", false);
    database.transaction(() -> database.newDocument("Doc").set("v", new float[] { 1f }).save());
    database.getSchema().getType("Doc").getProperty("v").setEncoding("float32");
    assertThat(dictionaryLabel()).isEqualTo(Dictionary.FIXED_WIDTH_FLOAT_ARRAYS_VERSION);

    database.getSchema().getType("Doc").getProperty("v").setEncoding("float16");
    // 3: a build that reads up to the label 2 refuses the database
    assertThat(dictionaryLabel()).isEqualTo(3);
    database.getSchema().getType("Doc").getProperty("v").setEncoding("none");
    reopenDatabase();
    assertThat(dictionaryLabel()).isEqualTo(3);
  }

  @Test
  void aStoredArrayOfDoublesRefusesTheEncoding() {
    database.getSchema().createDocumentType("Doc");
    database.transaction(() -> database.newDocument("Doc").set("v", new double[] { 1.5d }).save());
    assertThatThrownBy(() -> database.command("sql", "CREATE PROPERTY Doc.v ARRAY_OF_FLOATS (encoding FLOAT16)"))
        .hasStackTraceContaining("create a new property with the encoding");
  }

  @Test
  void valuesInsideAnotherRecordKeepTheirForm() {
    createType("Inner", false);
    database.getSchema().createDocumentType("Outer").createProperty("inner", Type.EMBEDDED);
    final RID[] rid = new RID[1];
    database.transaction(() -> {
      final MutableDocument outer = database.newDocument("Outer");
      outer.newEmbeddedDocument("Inner", "inner").set("v", new float[] { 1.1f });
      rid[0] = outer.save().getIdentity();
    });
    database.getSchema().getType("Inner").getProperty("v").setEncoding("float16");

    // the check of the stored values does not see this one, so a write of the outer record must not round it
    database.transaction(() -> rid[0].asDocument(true).modify().set("name", "b").save());
    assertThat((float[]) rid[0].asDocument(true).getEmbedded("inner").get("v")).containsExactly(1.1f);
  }

  @Test
  void sqlCreatesAltersAndShowsTheEncoding() {
    database.command("sql", "CREATE DOCUMENT TYPE Doc");
    database.command("sql", "CREATE PROPERTY Doc.v ARRAY_OF_FLOATS (encoding FLOAT16)");
    assertThat(property().getEncoding()).isEqualTo("float16");
    assertThat(shownEncoding()).isEqualTo("float16");
    reopenDatabase();
    assertThat(property().getEncoding()).isEqualTo("float16");

    database.command("sql", "ALTER PROPERTY Doc.v encoding null");
    assertThat(property().getEncoding()).isNull();
    assertThat(shownEncoding()).isNull();
    database.command("sql", "ALTER PROPERTY Doc.v encoding FLOAT16");
    assertThat(property().getEncoding()).isEqualTo("float16");
    database.command("sql", "ALTER PROPERTY Doc.v encoding 'float32'");
    assertThat(property().getEncoding()).isNull();
  }

  @Test
  void onlyAnArrayOfFloatsHasAnEncoding() {
    final DocumentType type = database.getSchema().createDocumentType("Doc");
    final Property property = type.createProperty("d", Type.ARRAY_OF_DOUBLES);
    assertThatThrownBy(() -> property.setEncoding("float16")).isInstanceOf(SchemaException.class)
        .hasMessageContaining("ARRAY_OF_FLOATS");
    assertThatThrownBy(() -> type.createProperty("f", Type.ARRAY_OF_FLOATS).setEncoding("int4")).isInstanceOf(SchemaException.class);
    property.setEncoding(null);
    assertThat(dictionaryLabel()).isEqualTo(Dictionary.FIXED_WIDTH_FLOAT_ARRAYS_VERSION);
  }

  private void createType(final String name, final boolean half) {
    final Property property = database.getSchema().createDocumentType(name).createProperty("v", Type.ARRAY_OF_FLOATS);
    if (half)
      property.setEncoding("float16");
  }

  private Property property() {
    return database.getSchema().getType("Doc").getProperty("v");
  }

  private Object shownEncoding() {
    try (final ResultSet rs = database.query("sql", "SELECT properties FROM schema:types WHERE name = 'Doc'")) {
      final List<Object> properties = rs.next().getProperty("properties");
      final Object first = properties.getFirst();
      return first instanceof Result result ? result.getProperty("encoding") : ((Map<?, ?>) first).get("encoding");
    }
  }

  private void assertNearestIsItself(final List<float[]> vectors) {
    for (int i = 0; i < vectors.size(); i += 20)
      try (final ResultSet rs = database.query("sql", "SELECT expand(vector.neighbors('Doc[v]', ?, 1))", (Object) vectors.get(i))) {
        assertThat(rs.next().<Integer>getProperty("n")).isEqualTo(i);
      }
  }

  private float[] vector(final RID rid) {
    return (float[]) ((Document) database.lookupByRID(rid, true)).get("v");
  }

  private int storedSize(final RID rid) {
    return ((LocalBucket) database.getSchema().getBucketById(rid.getBucketId())).getRecord(rid).size();
  }

  private int dictionaryLabel() {
    final File[] files = new File(database.getDatabasePath()).listFiles((dir, name) -> name.endsWith("." + Dictionary.DICT_EXT));
    assertThat(files).hasSize(1);
    final String name = files[0].getName().substring(0, files[0].getName().lastIndexOf('.'));
    return Integer.parseInt(name.substring(name.lastIndexOf('.') + 2));
  }

  private static float[] randomVector(final Random random, final int dimensions) {
    final float[] vector = new float[dimensions];
    for (int i = 0; i < dimensions; i++)
      vector[i] = random.nextFloat() * 2 - 1;
    return vector;
  }

  private static float[] rounded(final float... values) {
    final float[] rounded = new float[values.length];
    for (int i = 0; i < values.length; i++)
      rounded[i] = Float.float16ToFloat(Float.floatToFloat16(values[i]));
    return rounded;
  }
}

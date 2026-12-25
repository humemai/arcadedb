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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Type;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** What a step counts for the memory of its rows, when it knows the types of the columns (fork issue #879). */
class RowSizeTest extends TestHelper {
  private static final int WIDTH = 10;

  /** Values of each type, a new object for each number, in the class that a row holds: small ones and large ones. */
  private static Map<PgType, List<IntFunction<Object>>> values() {
    final Map<PgType, List<IntFunction<Object>>> values = new EnumMap<>(PgType.class);
    values.put(PgType.BOOL, List.of(i -> i % 2 == 0));
    values.put(PgType.INT2, List.of(i -> (short) (1000 + i)));
    values.put(PgType.INT4, List.of(i -> 1_000_000 + i));
    values.put(PgType.INT8, List.of(i -> 1_000_000_000_000L + i));
    values.put(PgType.FLOAT4, List.of(i -> i + 0.5f));
    values.put(PgType.FLOAT8, List.of(i -> i + 0.5));
    values.put(PgType.NUMERIC, List.of(decimals(2), decimals(7), decimals(8), decimals(16), decimals(50), decimals(5_000)));
    values.put(PgType.DATE, List.of(i -> LocalDate.of(2020, 1, 1 + i)));
    values.put(PgType.TIME, List.of(i -> LocalTime.of(1, 2, 3, 4000 + i)));
    values.put(PgType.TIMESTAMP, List.of(i -> LocalDateTime.of(2020, 1, 1 + i, 2, 3, 4)));
    values.put(PgType.TIMESTAMPTZ, List.of(i -> LocalDateTime.of(2020, 1, 1 + i, 2, 3, 4).atOffset(ZoneOffset.UTC)));
    values.put(PgType.INTERVAL, List.of(i -> new PgInterval(1, 2, i)));
    values.put(PgType.UUID, List.of(texts("0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f")));
    for (final PgType type : new PgType[] { PgType.TEXT, PgType.VARCHAR, PgType.UNKNOWN, PgType.JSONPATH, PgType.VOID })
      values.put(type, List.of(texts(""), texts("abc"), i -> "x".repeat(3_000), i -> "\u4e2d".repeat(3_000)));
    final IntFunction<Object> padded = texts("abc");
    values.put(PgType.BPCHAR, List.of(i -> new PaddedText((String) padded.apply(i), 10), i -> new PaddedText("x".repeat(3_000), 3_000)));
    final IntFunction<Object> small = texts("{\"a\": 1}");
    values.put(PgType.JSON, List.of(i -> new Json.Value((String) small.apply(i)), i -> new Json.Value("1".repeat(6_000))));
    final List<IntFunction<Object>> names = IntStream.range(0, 100).mapToObj(member -> texts("name" + member)).toList();
    values.put(PgType.JSONB, List.of(i -> new Jsonb.Scalar(small.apply(i)), i -> new Jsonb.Scalar("x".repeat(3_000)), i -> {
      final Map<String, Object> object = new LinkedHashMap<>();
      for (int member = 0; member < 100; member++)
        object.put((String) names.get(member).apply(i), small.apply(i));
      return object;
    }, i -> numbers(300)));
    values.put(PgType.ARRAY, List.of(i -> numbers(3), i -> numbers(300), i -> new Object[] { small.apply(i), small.apply(i) }, i -> new long[300],
        i -> new double[300]));
    values.put(PgType.BYTEA, List.of(i -> new byte[3], i -> new byte[3_000]));
    values.put(PgType.VECTOR, List.of(i -> new float[3], i -> new float[3_000]));
    // the type and the label belong to the schema
    values.put(PgType.ENUM, List.of(i -> new EnumValue("mood", "happy", i)));
    return values;
  }

  /** As a record gives them, from the bytes of the number, which are not made here: {@link #itIsNeverMuchLessThanTheRealSize} would count them. */
  private static IntFunction<Object> decimals(final int bytes) {
    final byte[] unscaled = new byte[bytes];
    Arrays.fill(unscaled, (byte) 17);
    return i -> new BigDecimal(new BigInteger(unscaled), 2);
  }

  /** A new text, likewise. */
  private static IntFunction<Object> texts(final String text) {
    final byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
    return i -> new String(bytes, StandardCharsets.ISO_8859_1);
  }

  private static List<Object> numbers(final int count) {
    final List<Object> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++)
      list.add(1_000_000 + i);
    return list;
  }

  private static Object[] row(final IntFunction<Object> value) {
    final Object[] row = new Object[WIDTH];
    for (int i = 0; i < WIDTH; i++)
      row[i] = value.apply(i);
    return row;
  }

  private static RowSize sizeOf(final PgType type) {
    final PgType[] types = new PgType[WIDTH];
    Arrays.fill(types, type);
    return RowSize.of(types);
  }

  @Test
  void itIsTheNumberThatALookAtEachValueGives() {
    final Map<PgType, List<IntFunction<Object>>> values = values();
    assertThat(values).as("a new type needs values here").containsOnlyKeys(PgType.values());
    values.forEach((type, all) -> all.forEach(value -> {
      final Object[] row = row(value);
      assertThat(sizeOf(type).of(row)).as("%s %s", type, row[0].getClass()).isEqualTo(BuildMemory.sizeOf(row));
      row[3] = null;
      row[7] = null;
      assertThat(sizeOf(type).of(row)).as("%s with NULL", type).isEqualTo(BuildMemory.sizeOf(row));
    }));
    // a row of another width is not of these columns
    assertThat(sizeOf(PgType.INT8).of(new Object[] { "abc" })).isEqualTo(BuildMemory.sizeOf(new Object[] { "abc" }));
  }

  @Test
  void aValueOfATypeOfOneSizeIsNotLookedAt() {
    for (final PgType type : List.of(PgType.BOOL, PgType.INT2, PgType.INT4, PgType.INT8, PgType.FLOAT4, PgType.FLOAT8, PgType.DATE,
        PgType.TIME, PgType.TIMESTAMP, PgType.TIMESTAMPTZ, PgType.INTERVAL, PgType.UUID)) {
      // a text that no such column holds: only who looks at it sees how long it is
      assertThat(sizeOf(type).of(row(i -> "x".repeat(10_000)))).as("%s", type).isLessThan(WIDTH * 1_000);
    }
  }

  /** The bytes that a thread allocates for a value are what it takes, or a little more. */
  @Test
  void itIsNeverMuchLessThanTheRealSize() {
    final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    values().forEach((type, all) -> {
      for (int number = 0; number < all.size(); number++) {
        final IntFunction<Object> value = all.get(number);
        long real = Long.MAX_VALUE;
        Object[] row = null;
        // the first rounds also load classes
        for (int round = 0; round < 10; round++) {
          final long before = threads.getCurrentThreadAllocatedBytes();
          row = row(value);
          real = Math.min(real, threads.getCurrentThreadAllocatedBytes() - before);
        }
        assertThat(sizeOf(type).of(row)).as("%s, values %d, take %d bytes", type, number, real).isGreaterThanOrEqualTo(real * 3 / 4);
      }
    });
  }

  @Test
  void anEmbeddedDocumentIsCountedWithWhatItHolds() {
    database.transaction(() -> {
      final DocumentType part = database.getSchema().createDocumentType("part");
      part.createProperty("name", Type.STRING);
      database.getSchema().createDocumentType("whole").createProperty("part", Type.EMBEDDED);
      for (final int length : new int[] { 10, 50_000 }) {
        final MutableDocument whole = database.newDocument("whole");
        whole.newEmbeddedDocument("part", "part").set("name", "x".repeat(length));
        whole.save();
      }
    });
    assertThat(sizesOfParts()).as("stored").satisfiesExactly(small -> assertThat(small).isLessThan(5_000),
        large -> assertThat(large).isBetween(50_000L, 200_000L));
    database.transaction(() -> {
      final MutableDocument whole = database.newDocument("whole");
      whole.newEmbeddedDocument("part", "part").set("name", "x".repeat(50_000));
      whole.save();
      assertThat(sizesOfParts().getLast()).as("made in the open transaction").isBetween(50_000L, 200_000L);
    });
    database.transaction(() -> {
      final Document small = database.iterateType("whole", false).next().asDocument();
      final MutableDocument part = ((Document) small.get("part")).modify();
      part.set("name", "x".repeat(50_000));
      assertThat(part.getLoadedSize()).isPositive();
      assertThat(BuildMemory.sizeOf(part)).as("read and then changed").isBetween(100_000L, 200_000L);
    });
  }

  /** All rows of a walk over the edges of a vertex hold the same object, and each of them is charged. */
  @Test
  void aVertexIsNotCountedWithWhatItHolds() {
    database.transaction(() -> {
      database.getSchema().createVertexType("hub");
      database.newVertex("hub").set("name", "x".repeat(50_000)).save();
      assertThat(BuildMemory.sizeOf(database.iterateType("hub", false).next())).isEqualTo(256);
      assertThat(BuildMemory.sizeOf(database.newVertex("hub").set("name", "x".repeat(50_000)))).isEqualTo(256);
    });
  }

  private List<Long> sizesOfParts() {
    final List<Long> sizes = new ArrayList<>();
    final RelationSource source = source("SELECT part FROM whole");
    final RowSize size = RowSize.of(source.types());
    for (final Iterator<Object[]> rows = source.open(); rows.hasNext(); )
      sizes.add(size.of(rows.next()));
    return sizes;
  }

  /** The rows of a table and of a join hold the classes that the types say, read by the statement or by the workers of a scan. */
  @Test
  void theRowsOfATableAreCountedAsWhenEachValueIsLookedAt() {
    database.command("postgresql", "CREATE TABLE every (id int PRIMARY KEY, b boolean, s smallint, l bigint, r real, d double precision, "
        + "n numeric(15,2), t text, v varchar(10), da date, ti time, ts timestamp, tz timestamptz, iv interval, u uuid, j json, "
        + "jb jsonb, by bytea, ar int[], ta text[])").close();
    database.transaction(() -> {
      for (int i = 0; i < 200; i++)
        database.command("postgresql", "INSERT INTO every VALUES (" + i + ", true, 2, 3, 1.5, 2.5, 12.50, 'text', 'v', '2020-01-02', "
            + "'10:11:12', '2020-01-02 03:04:05', '2020-01-02 03:04:05+00', '1 day', '0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f', '{\"a\": 1}', "
            + "'{\"b\": [1, 2]}', '\\x0102', '{1,2}', '{a,b}')").close();
      database.command("postgresql", "INSERT INTO every (id) VALUES (1000)").close();
    });
    for (final String sql : List.of("SELECT * FROM every", "SELECT * FROM every WHERE s = 2",
        "SELECT * FROM every a JOIN every b ON a.id = b.id", "SELECT * FROM every a LEFT JOIN every b ON a.id = b.id + 1",
        "SELECT * FROM every a FULL JOIN every b USING (id)", "SELECT * FROM (SELECT * FROM every OFFSET 0) a")) {
      final RelationSource source = source(sql);
      final RowSize size = RowSize.of(source.types());
      int read = 0;
      for (final Iterator<Object[]> rows = source.open(); rows.hasNext(); read++) {
        final Object[] row = rows.next();
        assertThat(row).as(sql).hasSameSizeAs(source.columns());
        assertThat(size.of(row)).as(sql).isEqualTo(BuildMemory.sizeOf(row));
      }
      assertThat(read).as(sql).isGreaterThanOrEqualTo(200);
    }
  }

  private RelationSource source(final String sql) {
    return ((SelectPlan) new SelectPlanner((DatabaseInternal) database, Parameters.NONE, 1L << 30).planQuery(StatementParser.parse(sql)))
        .source();
  }
}

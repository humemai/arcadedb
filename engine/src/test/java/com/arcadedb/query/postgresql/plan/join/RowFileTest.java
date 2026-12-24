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
import com.arcadedb.database.DatabaseRID;
import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.JsonbText;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** The rows of a temporary file (fork issue #699): each value reads back with its class and value, or the row is not written. */
class RowFileTest extends TestHelper {

  @Test
  void everyValueReadsBackWithItsClassAndValue() {
    final Map<String, Object> object = new LinkedHashMap<>();
    object.put("z", 1L);
    object.put("a", new ArrayList<>(Arrays.asList(null, "x", new LinkedHashMap<>(Map.of("n", new BigDecimal("1.50"))))));
    final Object[] values = { null, true, false, Short.MIN_VALUE, Integer.MAX_VALUE, Long.MIN_VALUE, -0.0f, Float.NaN, -0.0, Double.NaN,
        Double.NEGATIVE_INFINITY, new BigDecimal("1.0"), new BigDecimal("1.00"), new BigDecimal("-0.000"), new BigDecimal("1E+30"),
        new BigDecimal(BigInteger.TEN.pow(500).negate(), 7), "", "plain", "Zoë", "漢字 😀", "a\uD800b\uDC00", "x".repeat(100_000),
        "é€".repeat(10_000), LocalDate.MIN, LocalDate.MAX, LocalTime.MIDNIGHT, LocalTime.MAX, LocalDateTime.MIN, LocalDateTime.MAX,
        OffsetDateTime.MIN, OffsetDateTime.MAX, OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 6000, ZoneOffset.ofHoursMinutesSeconds(5, 30, 15)),
        PgInfinity.DATE_POSITIVE, PgInfinity.DATE_NEGATIVE, PgInfinity.TIMESTAMP_POSITIVE, PgInfinity.TIMESTAMP_NEGATIVE,
        PgInfinity.INSTANT_POSITIVE, PgInfinity.INSTANT_NEGATIVE, new PgInterval(-1, 2, Long.MAX_VALUE), new EnumValue("mood", "ok", 2),
        new byte[] { 0, -1, 127 }, new float[] { -0.0f, Float.NaN, 1.5f }, new double[] { -0.0, Double.NaN }, new short[] { -1, 2 },
        new int[] {}, new long[] { Long.MAX_VALUE }, new ArrayList<>(Arrays.asList(1, null, new ArrayList<>(List.of("a")))),
        new ArrayList<>(), List.of(), List.of(1), List.of(1, 2), List.of(1, 2, 3), Stream.of(1, null).toList(),
        Collections.unmodifiableList(new ArrayList<>(Arrays.asList(1, null))), Arrays.asList(1, null), new Object[] { 1, "a", null },
        new String[] { "a", null }, object, new RID(3, 4), new RID(-1, -1),
        new DatabaseRID(database, 5, 6L), new Json.Value("{ \"a\" : 1 }"),
        new Jsonb.Scalar("a"), new Jsonb.Scalar(new BigDecimal("1.0")), new Jsonb.Scalar(JSONObject.NULL), new Jsonb.Scalar(true),
        new JsonbText("[1]"), JSONObject.NULL };

    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final RowFile file = new RowFile(files, 256);
      assertThat(file.write(values)).isTrue();
      assertThat(file.write(new Object[0])).isTrue();
      assertThat(file.write(new Object[] { "second" })).isTrue();
      assertThat(file.rows()).isEqualTo(3);
      assertThat(spillFiles()).as("on this system the name is gone at once").isEmpty();

      final Iterator<Object[]> rows = file.read();
      final Object[] read = rows.next();
      assertThat(read).hasSameSizeAs(values);
      for (int i = 0; i < values.length; i++)
        same(values[i], read[i]);
      assertThat(rows.next()).isEmpty();
      assertThat(files.openFiles()).isEqualTo(1);
      assertThat(rows.next()).containsExactly("second");
      assertThat(rows.hasNext()).isFalse();
      assertThat(files.openFiles()).as("closed with its last row").isZero();
    }
  }

  /** Values that end at, before, and after the end of a buffer, and some that no buffer holds. */
  @Test
  void aBufferOfAnySize() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      for (int size = 1; size <= 70; size++) {
        final RowFile file = new RowFile(files, size);
        final List<Object[]> written = new ArrayList<>();
        final List<Long> offsets = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
          offsets.add(i % 7 == 0 ? file.offset() : -1L);
          written.add(new Object[] { i, "x".repeat(i), (long) i << 40, (short) -i, new BigDecimal(BigInteger.TEN.pow(i).negate(), i),
              i % 2 == 0, new BigDecimal(BigInteger.valueOf(i - 30), -i), new byte[i * 3], (double) i });
          assertThat(file.write(written.get(i))).isTrue();
        }
        final long end = file.offset();
        final List<Object[]> between = file.readBetween(offsets.get(7), offsets.get(21));
        assertThat(between).hasSize(14);
        for (int i = 0; i < 14; i++)
          same(written.get(7 + i), between.get(i));
        assertThat(file.readBetween(offsets.get(56), end)).hasSize(4);
        assertThat(file.readBetween(end, end)).isEmpty();
        final Iterator<Object[]> rows = file.read();
        for (final Object[] row : written)
          same(row, rows.next());
        assertThat(rows.hasNext()).isFalse();
      }
    }
  }

  @Test
  void aValueThatWouldReadBackDifferentlyIsNotWritten() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final RowFile file = new RowFile(files, 256);
      database.getSchema().createDocumentType("d");
      database.transaction(() -> {
        assertThat(file.write(new Object[] { 1, database.newDocument("d") })).isFalse();
      });
      assertThat(file.write(new Object[] { new Object() })).isFalse();
      assertThat(file.write(new Object[] { new ArrayList<>(List.of(new StringBuilder("x"))) })).isFalse();
      assertThat(file.write(new Object[] { Map.of("a", 1) })).isFalse();
      assertThat(file.write(new Object[] { new JSONObject() })).isFalse();
      assertThat(file.rows()).isZero();
      assertThat(files.openFiles()).as("nothing was opened").isZero();
      assertThat(file.read().hasNext()).isFalse();
    }
  }

  private String[] spillFiles() {
    return new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION));
  }

  private static void same(final Object expected, final Object actual) {
    if (expected == null || expected == JSONObject.NULL) {
      assertThat(actual).isSameAs(expected);
      return;
    }
    assertThat(actual).isNotNull();
    assertThat(actual.getClass()).as("class of %s", expected).isEqualTo(expected.getClass());
    switch (expected) {
    case Object[] items -> {
      assertThat((Object[]) actual).hasSameSizeAs(items);
      for (int i = 0; i < items.length; i++)
        same(items[i], ((Object[]) actual)[i]);
    }
    case List<?> items -> {
      assertThat((List<?>) actual).hasSameSizeAs(items);
      for (int i = 0; i < items.size(); i++)
        same(items.get(i), ((List<?>) actual).get(i));
    }
    case Map<?, ?> map -> {
      assertThat(new ArrayList<Object>(((Map<?, ?>) actual).keySet())).isEqualTo(new ArrayList<Object>(map.keySet()));
      map.forEach((key, value) -> same(value, ((Map<?, ?>) actual).get(key)));
    }
    case byte[] bytes -> assertThat((byte[]) actual).isEqualTo(bytes);
    case float[] numbers -> assertThat(Arrays.equals((float[]) actual, numbers)).isTrue();
    case double[] numbers -> assertThat(Arrays.equals((double[]) actual, numbers)).isTrue();
    case short[] numbers -> assertThat((short[]) actual).isEqualTo(numbers);
    case int[] numbers -> assertThat((int[]) actual).isEqualTo(numbers);
    case long[] numbers -> assertThat((long[]) actual).isEqualTo(numbers);
    // equals of the boxed floating types and of BigDecimal tells -0.0 from 0.0, NaN from a number and 1.0 from 1.00
    default -> assertThat(actual.equals(expected)).as("%s read back as %s", expected, actual).isTrue();
    }
  }
}

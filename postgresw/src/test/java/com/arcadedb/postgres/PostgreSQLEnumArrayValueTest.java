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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.util.PGBinaryObject;
import org.postgresql.util.PGobject;
import org.testcontainers.containers.GenericContainer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Arrays of the labels of an enum type as values, parameters in both formats and written ones (fork issues #994 and #999). */
class PostgreSQLEnumArrayValueTest extends PostgreSQLSideBySideTestBase {

  /** The array of an enum type in the binary format of an array, its elements their labels. */
  public static class LabelArray extends PGobject implements PGBinaryObject {
    private byte[] bytes;

    private LabelArray(final int elementOid, final String... labels) throws IOException, SQLException {
      final ByteArrayOutputStream out = new ByteArrayOutputStream();
      final DataOutputStream data = new DataOutputStream(out);
      // one dimension, no NULL, the type of the elements, the length, and the lower bound
      final boolean nulls = Arrays.asList(labels).contains(null);
      for (final int word : labels.length == 0 ? new int[] { 0, 0, elementOid }
          : new int[] { 1, nulls ? 1 : 0, elementOid, labels.length, 1 })
        data.writeInt(word);
      for (final String label : labels) {
        if (label == null) {
          data.writeInt(-1);
          continue;
        }
        final byte[] text = label.getBytes(StandardCharsets.UTF_8);
        data.writeInt(text.length);
        data.write(text);
      }
      bytes = out.toByteArray();
      setType("_mood");
    }

    @Override
    public int lengthInBytes() {
      return bytes.length;
    }

    @Override
    public void toBytes(final byte[] target, final int offset) {
      System.arraycopy(bytes, 0, target, offset, bytes.length);
    }

    @Override
    public void setByteValue(final byte[] value, final int offset) {
      throw new UnsupportedOperationException("only sent");
    }
  }

  private static final List<String> SETUP = List.of("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')",
      "CREATE TABLE t (id int PRIMARY KEY, m mood)", "CREATE INDEX t_m_idx ON t (m)",
      "INSERT INTO t VALUES (1, 'sad'), (2, 'ok'), (3, 'happy'), (4, NULL)");

  private static final List<String> PARAMETER_QUERIES = List.of("SELECT cardinality(CAST(? AS text[]))", "SELECT CAST(? AS text[])",
      "SELECT id FROM t WHERE m::text = ANY(CAST(? AS text[])) ORDER BY id", "SELECT CAST(? AS text)", "SELECT ?",
      "SELECT 1 WHERE ? IS NOT NULL", "SELECT cardinality(?)", "SELECT array_to_string(?, ',')", "SELECT unnest(?)",
      "SELECT array_length(?, 1)", "SELECT id FROM t WHERE m = ANY(?) ORDER BY id", "SELECT id FROM t WHERE m <> ALL(?) ORDER BY id",
      "SELECT id FROM t WHERE m = ANY(CAST(? AS mood[])) ORDER BY id", "SELECT 'sad' = ANY(?)", "SELECT 'ok'::mood = ANY(?)",
      "SELECT id FROM t WHERE id::text = ANY(?)",
      "SELECT array_position(CAST(? AS mood[])::text[], 'ok')", "SELECT (CAST(? AS text[]))[1]");

  @Test
  void anEnumArrayParameterIsReadAsOnPostgreSqlInBothFormats() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      setUp(container);
      final String[] oids = new String[2];
      final String[] arrays = new String[2];
      for (int server = 0; server < 2; server++)
        try (final Connection connection = server == 0 ? postgres(container, "") : arcade("");
            final Statement statement = connection.createStatement();
            final ResultSet row = statement.executeQuery("SELECT oid, typarray FROM pg_type WHERE typname = 'mood'")) {
          assertThat(row.next()).isTrue();
          oids[server] = row.getString(1);
          arrays[server] = row.getString(2);
        }
      // the text format, the binary format, and a statement that the server prepares, which a Describe asks about first
      for (final String format : new String[] { "text", "binary", "prepared" })
        try (final Connection postgres = postgres(container, parameters(format, arrays[0]));
            final Connection arcade = arcade(parameters(format, arrays[1]))) {
          for (final String[] labels : new String[][] { { "ok", "happy" }, {}, { null }, { "sad", null }, { "nope" } })
            for (final String query : PARAMETER_QUERIES)
              if (!knownDifference(format, query, labels))
                compare(format + " " + query + " of " + Arrays.toString(labels),
                    answer(postgres, format, Integer.parseInt(oids[0]), query, labels),
                    answer(arcade, format, Integer.parseInt(oids[1]), query, labels));
        }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  void aWrittenEnumArrayIsReadAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      setUp(container);
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String query : new String[] { "SELECT id FROM t WHERE m = ANY('{sad,ok}'::mood[]) ORDER BY id",
            "SELECT id FROM t WHERE m = ANY('{sad,ok}') ORDER BY id",
            "SELECT id FROM t WHERE m = ANY(ARRAY['sad','happy']::mood[]) ORDER BY id",
            "SELECT id FROM t WHERE m <> ALL('{sad}'::mood[]) ORDER BY id",
            "SELECT id FROM t WHERE m <> ALL(ARRAY['sad','ok']::public.mood[]) ORDER BY id", "SELECT 'sad' = ANY('{sad}'::mood[])",
            "SELECT cardinality('{sad,ok}'::mood[])", "SELECT unnest('{happy,sad}'::mood[]) ORDER BY 1",
            "SELECT 'sad' = ANY(ARRAY['{sad,ok}'::mood[]])", "SELECT 'ok' = ANY(ARRAY['{sad,NULL}'::mood[]])",
            "SELECT 'ok' <> ALL(ARRAY[ARRAY['sad'::mood], ARRAY['ok'::mood]])",
            "SELECT unnest(ARRAY['{ok}'::mood[], '{sad}'::mood[]]) ORDER BY 1",
            "SELECT a = ARRAY['{sad,ok}'::mood[]], a < ARRAY['{sad}'::mood[], '{ok}'::mood[]], a > '{sad,ok}'::mood[] "
                + "FROM (SELECT ARRAY[ARRAY['sad'::mood, 'ok'::mood]] AS a) s",
            "SELECT cardinality(a), array_ndims(a), array_dims(a), array_length(a, 2), array_to_string(a, ','), a @> '{ok}' "
                + "FROM (SELECT ARRAY[ARRAY['sad'::mood, 'ok'::mood]] AS a) s",
            "SELECT ('{sad,ok}'::mood[])[1] < ('{sad,ok}'::mood[])[2]", "SELECT pg_typeof(('{sad}'::mood[])[2])::text",
            "SELECT ('{NULL,ok}'::mood[])[1]", "SELECT ('{sad,ok}'::mood[])[2]",
            "SELECT (('{sad,ok}'::mood[])[1:2])[1]::text", "SELECT to_jsonb(('{sad}'::mood[])[1])",
            "SELECT labels[1]::text FROM (SELECT '{sad}'::mood[] AS labels) s",
            "SELECT array_position('{sad,ok}'::mood[], ('{ok}'::mood[])[1])",
            "SELECT pg_typeof(array_agg(('{sad}'::mood[])[1]))::text", "SELECT '{sad}'::mood[] || ('{ok}'::mood[])[1]",
            "SELECT '{sad,ok}'::mood[]", "SELECT CAST(ARRAY[]::mood[] AS text)" })
          sameValues(postgres, arcade, query);
        for (final String query : new String[] { "SELECT id FROM t WHERE m = ANY('{sad,nope}'::mood[])",
            "SELECT id FROM t WHERE m = ANY('{nope}')", "SELECT ARRAY['nope']::mood[]", "SELECT 'nope' = ANY('{sad}'::mood[])",
            "SELECT ('{sad}'::mood[])[1] = 'missing'" })
          sameError(postgres, arcade, query, "22P02");
        sameError(postgres, arcade, "SELECT id FROM t WHERE id::text = ANY('{sad}'::mood[])", "42883");
        sameValues(postgres, arcade, "SELECT '{sad}'::mood[] < '{ok}'::mood[]");
        sameValues(postgres, arcade, "SELECT array_remove('{sad,ok}'::mood[], 'sad') = '{ok}'");
        sameError(postgres, arcade, "SELECT '{sad}'::mood[] = '{missing}'", "22P02");
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  /**
   * Two differences that are not of the values: the column of {@code SELECT ?} is a {@code text[]}, which a driver that knows
   * the type asks for in binary and writes with quotes, and a label that the type has not is refused ({@code 22P02}) ahead of
   * the operator that is missing ({@code 42883}).
   */
  private static boolean knownDifference(final String format, final String query, final String[] labels) {
    return "prepared".equals(format) && "SELECT ?".equals(query)
        || "SELECT id FROM t WHERE id::text = ANY(?)".equals(query) && Arrays.asList(labels).contains("nope");
  }

  @Test
  void aDeclaredEnumArrayIsReadByTheOtherArrayOperationsAndStoredAsText() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      setUp(container);
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE notes (id int PRIMARY KEY, note text)");
        final PGobject value = new PGobject();
        value.setType("_mood");
        value.setValue("{sad,ok}");
        for (final Connection connection : new Connection[] { postgres, arcade })
          try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO notes VALUES (1, ?)")) {
            insert.setObject(1, value);
            insert.execute();
          }
        sameValues(postgres, arcade, "SELECT note FROM notes");
        value.setValue("{}");
        for (final Connection connection : new Connection[] { postgres, arcade })
          try (final PreparedStatement update = connection.prepareStatement("UPDATE notes SET note = ?")) {
            update.setObject(1, value);
            update.execute();
          }
        sameValues(postgres, arcade, "SELECT note FROM notes");
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  void aPreparedStatementWithAnEnumArrayOutlivesAChangeOfTheSchema() throws Exception {
    try (final Connection arcade = arcade("?prepareThreshold=-1"); final Connection other = arcade("")) {
      run(other, "CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
      final PGobject value = new PGobject();
      value.setType("_mood");
      value.setValue("{sad,ok}");
      final List<PreparedStatement> statements = new ArrayList<>();
      for (final String query : new String[] { "SELECT unnest(?)", "SELECT cardinality(?)" })
        statements.add(arcade.prepareStatement(query));
      final List<String> before = new ArrayList<>();
      for (int round = 0; round < 2; round++) {
        final List<String> answers = new ArrayList<>();
        for (final PreparedStatement statement : statements) {
          statement.setObject(1, value);
          try (final ResultSet rows = statement.executeQuery()) {
            answers.add(text(rows, false));
          }
        }
        if (round == 0) {
          before.addAll(answers);
          run(other, "CREATE TABLE unrelated (id int)");
        } else
          assertThat(answers).isEqualTo(before);
      }
    }
  }

  private void setUp(final GenericContainer<?> container) throws Exception {
    try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
      for (final String setup : SETUP)
        both(postgres, arcade, setup);
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  private static String parameters(final String format, final String arrayOid) {
    return "binary".equals(format) ? "?binaryTransferEnable=" + arrayOid : "prepared".equals(format) ? "?prepareThreshold=-1" : "";
  }

  private static String answer(final Connection connection, final String format, final int elementOid, final String query,
      final String[] labels) throws Exception {
    final PGobject value;
    if ("binary".equals(format)) {
      ((PGConnection) connection).addDataType("_mood", LabelArray.class);
      value = new LabelArray(elementOid, labels);
    } else {
      value = new PGobject();
      value.setType("_mood");
      value.setValue("{" + Arrays.stream(labels).map(label -> label == null ? "NULL" : label).collect(Collectors.joining(",")) + "}");
    }
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setObject(1, value);
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, false);
      }
    } catch (final SQLException e) {
      // the messages name the type of the elements, which is text here
      return "    error " + e.getSQLState() + "\n";
    }
  }
}

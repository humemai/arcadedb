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
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A parameter of the array type of an enum type that a client sends in the binary format (fork issue #994), as PostgreSQL 18. */
class PostgreSQLEnumArrayBinaryParameterTest extends PostgreSQLSideBySideTestBase {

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

  @Test
  void aBinaryEnumArrayParameterIsReadAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String setup : List.of("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')", "CREATE TABLE t (id int, m mood)",
            "INSERT INTO t VALUES (1, 'sad'), (2, 'ok'), (3, 'happy')"))
          both(postgres, arcade, setup);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
      final List<String> queries = List.of("SELECT cardinality(CAST(? AS text[]))", "SELECT CAST(? AS text[])",
          "SELECT id FROM t WHERE m::text = ANY(CAST(? AS text[])) ORDER BY id", "SELECT CAST(? AS text)", "SELECT ?",
          "SELECT 1 WHERE ? IS NOT NULL", "SELECT cardinality(?)", "SELECT array_to_string(?, ',')", "SELECT unnest(?)",
          "SELECT array_length(?, 1)");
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
      try (final Connection postgres = postgres(container, "?binaryTransferEnable=" + arrays[0]);
          final Connection arcade = arcade("?binaryTransferEnable=" + arrays[1])) {
        for (final String[] labels : new String[][] { { "ok", "happy" }, {}, { null } })
          for (final String query : queries)
            compare(query + " of " + Arrays.toString(labels), answer(postgres, Integer.parseInt(oids[0]), query, labels),
                answer(arcade, Integer.parseInt(oids[1]), query, labels));
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  private static String answer(final Connection connection, final int elementOid, final String query, final String[] labels)
      throws Exception {
    ((PGConnection) connection).addDataType("_mood", LabelArray.class);
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setObject(1, new LabelArray(elementOid, labels));
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, false);
      }
    } catch (final SQLException e) {
      // the messages name the type of the elements, which is text here
      return "    error " + e.getSQLState() + "\n";
    }
  }
}

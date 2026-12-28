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

import com.arcadedb.database.Database;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Type;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code JSON} property read by the {@code sql} and openCypher languages over the PostgreSQL protocol (fork issue #352), for every
 * kind of JSON value. A column announced as {@code json} holds the JSON text of the value, so that a client that parses it reads
 * the value that the record holds.
 */
class PostgreSQLJsonPropertyWireTest extends PostgresWireProtocolTestBase {
  /** The extended protocol as the driver uses it, and the simple protocol. */
  private static final List<String> MODES     = List.of("", "?preferQueryMode=simple");
  /** For sql, also with every statement prepared on the server, which is described before it runs. */
  private static final List<String> SQL_MODES = List.of("", "?preferQueryMode=simple", "?prepareThreshold=-1");

  /** A value, by the key of its record. */
  private static final Map<Integer, Object> VALUES = new TreeMap<>();
  /** The JSON text of each value, {@code null} for the record that has none. */
  private static final Map<Integer, String> TEXTS  = new TreeMap<>();
  private static final int                  NONE   = 27;

  static {
    value(1, "text", "\"text\"");
    value(2, "", "\"\"");
    value(3, "null", "\"null\"");
    value(4, "true", "\"true\"");
    value(5, "{\"a\": 1}", "\"{\\\"a\\\": 1}\"");
    value(6, "é \"q\" \\ \n <&>", "\"é \\\"q\\\" \\\\ \\n <&>\"");
    value(7, true, "true");
    value(8, false, "false");
    value(9, 0, "0");
    value(10, -3, "-3");
    value(11, 10_000_000_000L, "10000000000");
    value(12, 2.5d, "2.5");
    value(13, 1.5f, "1.5");
    value(14, new BigDecimal("123456789012345678901234567890"), "123456789012345678901234567890");
    value(15, new BigDecimal("0.12345678901234567890123"), "0.12345678901234567890123");
    value(16, JSONObject.NULL, "null");
    value(17, Map.of(), "{}");
    value(18, Map.of("a", 1), "{\"a\":1}");
    final Map<String, Object> object = new LinkedHashMap<>();
    object.put("s", "x");
    object.put("n", null);
    object.put("l", Arrays.asList(true, "y"));
    value(19, object, "{\"s\":\"x\",\"n\":null,\"l\":[true,\"y\"]}");
    value(20, List.of(), "[]");
    value(21, List.of(1, 2), "[1,2]");
    value(22, List.of("a", "b"), "[\"a\",\"b\"]");
    value(23, List.of(true, false), "[true,false]");
    value(24, Arrays.asList(1, "a", true, null, 2.5d), "[1,\"a\",true,null,2.5]");
    value(25, List.of(Map.of("k", 1), Map.of("k", 2)), "[{\"k\":1},{\"k\":2}]");
    value(26, List.of(List.of(1, 2), List.of(3), List.of()), "[[1,2],[3],[]]");
    TEXTS.put(NONE, null);
  }

  private static void value(final int key, final Object value, final String text) {
    VALUES.put(key, value);
    TEXTS.put(key, text);
  }

  @Test
  void sqlSendsAJsonPropertyAsJson() throws Exception {
    createRecords();
    for (final String mode : SQL_MODES)
      try (final Connection connection = connect(mode)) {
        for (final String query : List.of("SELECT k, v FROM doc ORDER BY k", "SELECT k, v FROM doc", "SELECT v, k FROM doc ORDER BY k",
            "SELECT FROM doc", "SELECT FROM doc ORDER BY k"))
          assertThat(json(connection, query, "v")).as(query + mode).isEqualTo(TEXTS);
        assertThat(json(connection, "SELECT v AS w, k FROM doc ORDER BY k", "w")).as("alias" + mode).isEqualTo(TEXTS);

        // each value alone in its answer
        for (final Map.Entry<Integer, String> expected : TEXTS.entrySet())
          assertThat(json(connection, "SELECT k, v FROM doc WHERE k = " + expected.getKey(), "v")).as(
              "key " + expected.getKey() + mode).containsOnly(expected);

        // a cursor, which writes its rows as it reads them
        connection.setAutoCommit(false);
        try (final Statement statement = connection.createStatement()) {
          statement.setFetchSize(4);
          try (final ResultSet rows = statement.executeQuery("SELECT k, v FROM doc")) {
            assertThat(json(rows, "v")).as("cursor" + mode).isEqualTo(TEXTS);
          }
        }
        connection.commit();
      }

    // a statement described before it has a value for its parameter
    try (final Connection connection = connect("?prepareThreshold=-1");
        final PreparedStatement statement = connection.prepareStatement("SELECT k, v FROM doc WHERE k = ?")) {
      assertThat(statement.getMetaData().getColumnTypeName(2)).isEqualTo("json");
      for (final Map.Entry<Integer, String> expected : TEXTS.entrySet()) {
        statement.setInt(1, expected.getKey());
        try (final ResultSet rows = statement.executeQuery()) {
          assertThat(json(rows, "v")).as("bound key " + expected.getKey()).containsOnly(expected);
        }
      }
    }

    try (final Connection connection = connect("")) {
      for (final int key : new int[] { 1, 7, 16, NONE }) {
        final StringWriter out = new StringWriter();
        connection.unwrap(PGConnection.class).getCopyAPI().copyOut("COPY (SELECT v FROM doc WHERE k = " + key + ") TO STDOUT", out);
        assertThat(out.toString()).as("COPY of key " + key).isEqualTo((TEXTS.get(key) == null ? "\\N" : TEXTS.get(key)) + "\n");
      }
      // the records that a write returns
      assertThat(json(connection, "UPDATE doc SET v = 'new' RETURN AFTER WHERE k = " + NONE, "v")).containsExactly(
          Map.entry(NONE, "\"new\""));
    }
  }

  @Test
  void openCypherSendsAJsonPropertyOfARecordAsJson() throws Exception {
    createRecords();
    for (final String mode : MODES)
      try (final Connection connection = connect(mode)) {
        // a whole record: its properties are columns, typed as they are declared
        assertThat(json(connection, "{opencypher}MATCH (n:doc) RETURN n ORDER BY n.k", "v")).as(mode).isEqualTo(TEXTS);

        for (final Map.Entry<Integer, String> expected : TEXTS.entrySet()) {
          final int key = expected.getKey();
          if (key != NONE)
            assertThat(json(connection, "{opencypher}MATCH (n:doc) WHERE n.k = " + key + " RETURN n", "v")).as(
                "record " + key + mode).containsOnly(expected);
        }

        // inside a map that the query builds; openCypher has its own number types, so the numbers that no double holds are left out
        for (final Map.Entry<Integer, String> expected : TEXTS.entrySet()) {
          final int key = expected.getKey();
          if (key < 13 || key > 15) {
            final String query = "{opencypher}MATCH (n:doc) WHERE n.k = " + key + " RETURN {x: n.v} AS m";
            assertThat(column(connection, query)).as(query + mode)
                .isEqualTo("json " + "{\"x\":" + (expected.getValue() == null ? "null" : expected.getValue()) + "}");
          }
        }
      }
  }

  /** A property that openCypher returns by itself is typed from its value, as every property of a record is. */
  @Test
  void openCypherTypesAReturnedJsonPropertyFromItsValue() throws Exception {
    createRecords();
    for (final String mode : MODES)
      try (final Connection connection = connect(mode)) {
        for (int key = 1; key <= 6; key++)
          assertThat(column(connection, returned(key))).as(key + mode).isEqualTo("varchar " + VALUES.get(key));
        assertThat(column(connection, returned(7))).as(mode).isEqualTo("bool t");
        assertThat(column(connection, returned(8))).as(mode).isEqualTo("bool f");
        // a number is sent as a number
        for (int key = 9; key <= 15; key++)
          assertThat(column(connection, returned(key))).as(key + mode).doesNotStartWith("json ");
        // the JSON null, objects, and arrays of objects or of arrays
        for (final int key : new int[] { 16, 17, 18, 19, 25, 26 })
          assertThat(column(connection, returned(key))).as(key + mode).isEqualTo("json " + TEXTS.get(key));
        // arrays of scalars are arrays of the protocol
        for (int key = 20; key <= 24; key++)
          assertThat(column(connection, returned(key))).as(key + mode).startsWith("_");
        assertThat(column(connection, returned(NONE))).as(mode).endsWith(" null");
      }
  }

  private static String returned(final int key) {
    return "{opencypher}MATCH (n:doc) WHERE n.k = " + key + " RETURN n.v AS v";
  }

  private void createRecords() {
    final Database database = getServerDatabase(0, getDatabaseName());
    final DocumentType type = database.getSchema().createVertexType("doc");
    type.createProperty("k", Type.INTEGER);
    type.createProperty("v", Type.JSON);
    database.transaction(() -> {
      for (final Integer key : TEXTS.keySet()) {
        final MutableDocument record = database.newVertex("doc").set("k", key);
        if (VALUES.containsKey(key))
          record.set("v", VALUES.get(key));
        record.save();
      }
    });
  }

  private Connection connect(final String parameters) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("socketTimeout", "60");
    return DriverManager.getConnection(getServerPostgresJdbcUrl() + parameters, properties);
  }

  /** The text of the column {@code name}, announced as {@code json}, in every row of the answer, by the key of the record. */
  private static Map<Integer, String> json(final Connection connection, final String query, final String name) throws SQLException {
    try (final Statement statement = connection.createStatement(); final ResultSet rows = statement.executeQuery(query)) {
      return json(rows, name);
    }
  }

  private static Map<Integer, String> json(final ResultSet rows, final String name) throws SQLException {
    final int column = rows.findColumn(name);
    assertThat(rows.getMetaData().getColumnTypeName(column)).isEqualTo("json");
    final Map<Integer, String> texts = new TreeMap<>();
    final List<Integer> keys = new ArrayList<>();
    while (rows.next()) {
      final int key = rows.getInt("k");
      keys.add(key);
      texts.put(key, rows.getString(column));
    }
    assertThat(keys).doesNotHaveDuplicates();
    return texts;
  }

  /** The type of the only column of the only row of an answer, a space, and its text. */
  private static String column(final Connection connection, final String query) throws SQLException {
    try (final Statement statement = connection.createStatement(); final ResultSet rows = statement.executeQuery(query)) {
      assertThat(rows.next()).isTrue();
      final String result = rows.getMetaData().getColumnTypeName(1) + " " + rows.getString(1);
      assertThat(rows.next()).isFalse();
      return result;
    }
  }
}

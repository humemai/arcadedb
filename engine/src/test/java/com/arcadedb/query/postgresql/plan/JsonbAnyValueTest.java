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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A {@code jsonb} column stores any JSON value (fork issue #288). */
class JsonbAnyValueTest extends TestHelper {

  private List<String> texts(final String query) {
    return texts("postgresql", query);
  }

  private List<String> texts(final String language, final String query) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.query(language, query)) {
      while (rows.hasNext())
        out.add(String.valueOf(rows.next().<Object>getProperty("v")));
    }
    return out;
  }

  /** A write in a transaction of its own, its rows read to the end. */
  private void write(final String language, final String command) {
    database.transaction(() -> {
      try (final ResultSet rows = database.command(language, command)) {
        while (rows.hasNext())
          rows.next();
      }
    });
  }

  private void create() {
    database.command("postgresql", "CREATE TABLE doc (k int PRIMARY KEY, v jsonb)");
    write("postgresql",
        "INSERT INTO doc (k, v) VALUES (1, '[\"a\", \"b\"]'), (2, '\"a\"'), (3, '2.5'), (4, 'true'), (5, 'null'), (6, NULL),"
            + " (7, '{\"@type\": \"x\"}')");
  }

  @Test
  void everyJsonValueReadsBackAsPostgresqlWritesIt() {
    create();
    assertThat(database.getSchema().getType("doc").getProperty("v").getType()).isEqualTo(Type.JSON);
    assertThat(texts("SELECT v::text AS v FROM doc ORDER BY k")).containsExactly("[\"a\", \"b\"]", "\"a\"", "2.5", "true",
        "null", "null", "{\"@type\": \"x\"}");
    // the sixth row above is SQL NULL, the fifth the JSON null
    assertThat(texts("SELECT k AS v FROM doc WHERE v IS NULL")).containsExactly("6");
    assertThat(texts("SELECT k AS v FROM doc WHERE v = 'null'::jsonb")).containsExactly("5");
    assertThat(texts("SELECT k AS v FROM doc WHERE v @> '\"a\"'::jsonb ORDER BY k")).containsExactly("1", "2");
    assertThat(texts("SELECT v ->> 0 AS v FROM doc WHERE k = 1")).containsExactly("a");
  }

  /** A number of a jsonb value is a double when a double holds it, in a scalar as in an object: PostgreSQL writes 1.50 and 100. */
  @Test
  void aNumberIsADoubleWhenADoubleHoldsIt() {
    database.command("postgresql", "CREATE TABLE num (k int, v jsonb)");
    write("postgresql", "INSERT INTO num (k, v) VALUES (1, '1.50'), (2, '1e2'), (3, '0.12345678901234567890123'),"
        + " (4, '123456789012345678901234567890'), (5, '-3')");
    assertThat(texts("SELECT v::text AS v FROM num ORDER BY k")).containsExactly("1.5", "100.0", "0.12345678901234567890123",
        "123456789012345678901234567890", "-3");
  }

  @Test
  void sqlReadsArraysAsListsAndTheJsonNullAsAValue() {
    create();
    try (final ResultSet rows = database.query("sql", "SELECT v FROM doc WHERE k = 1")) {
      assertThat(rows.next().<Object>getProperty("v")).isEqualTo(List.of("a", "b"));
    }
    try (final ResultSet rows = database.query("sql", "SELECT k, v FROM doc WHERE v IS NULL")) {
      final Result row = rows.next();
      assertThat(row.<Integer>getProperty("k")).isEqualTo(6);
      assertThat(rows.hasNext()).isFalse();
    }
    // equal to nothing but itself, and neither below nor above a value
    assertThat(texts("sql", "SELECT k AS v FROM doc WHERE v = 'null'")).isEmpty();
    assertThat(texts("sql", "SELECT k AS v FROM doc WHERE k = 5 AND (v < 'a' OR v > 'a' OR v <= 'a' OR v >= 'a')")).isEmpty();
    assertThat(texts("sql", "SELECT k AS v FROM doc WHERE k = 5 AND v = v")).containsExactly("5");
    try (final ResultSet rows = database.query("sql", "SELECT v FROM doc ORDER BY v")) {
      assertThat(rows.stream().count()).isEqualTo(7);
    }
    // SQL NULL, then the JSON null, then a value
    try (final ResultSet rows = database.query("sql", "SELECT FROM doc WHERE k IN [2, 5, 6] ORDER BY v")) {
      assertThat(rows.stream().map(row -> row.<Integer>getProperty("k")).toList()).containsExactly(6, 5, 2);
    }
  }

  @Test
  void openCypherReadsTheJsonNullAsAValueThatIsNotNull() {
    create();
    assertThat(texts("opencypher", "MATCH (n:doc) WHERE 'b' IN n.v AND n.k = 1 RETURN n.k AS v")).containsExactly("1");
    assertThat(texts("opencypher", "MATCH (n:doc) WHERE n.v IS NULL RETURN n.k AS v")).containsExactly("6");
    assertThat(texts("opencypher", "MATCH (a:doc), (b:doc) WHERE a.k = 5 AND b.k = 5 RETURN a.v = b.v AS v"))
        .containsExactly("true");
    assertThat(texts("opencypher", "MATCH (a:doc), (b:doc) WHERE a.k = 5 AND b.k = 2 RETURN a.v = b.v AS v"))
        .containsExactly("false");
    assertThat(texts("opencypher", "MATCH (n:doc) WHERE n.v = 'null' RETURN n.k AS v")).isEmpty();
    // the order of the types of openCypher (a map, a list, a string, a boolean, a number), then the JSON null, then null
    assertThat(texts("opencypher", "MATCH (n:doc) RETURN n.k AS v ORDER BY n.v")).containsExactly("7", "1", "2", "4", "3", "5",
        "6");
  }

  @Test
  void openCypherCopiesTheJsonNullIntoAJsonColumn() {
    create();
    database.command("postgresql", "CREATE TABLE dup (k int, v jsonb)");
    write("opencypher", "MATCH (n:doc) WHERE n.k < 7 CREATE (:dup {k: n.k, v: n.v})");
    assertThat(texts("SELECT v::text AS v FROM dup ORDER BY k")).containsExactly("[\"a\", \"b\"]", "\"a\"", "2.5", "true",
        "null", "null");
    assertThat(texts("SELECT k AS v FROM dup WHERE v IS NULL")).containsExactly("6");
    // openCypher takes no map as the value of a property, in a JSON property too
    assertThatThrownBy(() -> write("opencypher", "MATCH (n:doc) WHERE n.k = 7 CREATE (:dup {k: 7, v: n.v})"))
        .hasStackTraceContaining("InvalidPropertyType");
    // a property that is not declared JSON takes the JSON null as null
    write("opencypher", "MATCH (n:doc) WHERE n.k = 5 SET n.other = n.v");
    assertThat(texts("opencypher", "MATCH (n:doc) WHERE n.k = 5 RETURN n.other IS NULL AS v")).containsExactly("true");
    write("opencypher", "MATCH (a:doc), (b:doc) WHERE a.k = 6 AND b.k = 5 SET a.v = b.v");
    assertThat(texts("SELECT k AS v FROM doc WHERE v = 'null'::jsonb ORDER BY k")).containsExactly("5", "6");
  }

  @Test
  void notNullTakesTheJsonNullAndRefusesAMissingValue() {
    database.command("postgresql", "CREATE TABLE strict (v jsonb NOT NULL)");
    write("postgresql", "INSERT INTO strict (v) VALUES ('null')");
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "INSERT INTO strict SET v = null")))
        .hasMessageContaining("cannot be null");
    assertThat(texts("SELECT v::text AS v FROM strict")).containsExactly("null");
  }

  /** A constant of any JSON value but {@code null} is a default, of a record that any language creates. */
  @Test
  void aJsonScalarOrArrayIsADefault() {
    database.command("postgresql", "CREATE TABLE d (k int, a jsonb DEFAULT '[]', b jsonb DEFAULT '1.50', c jsonb DEFAULT '5',"
        + " e jsonb DEFAULT '123456789012345678901234567890', f jsonb DEFAULT '[0.10000000000000000001, {\"x\": -2.5}]',"
        + " g jsonb DEFAULT '\"it''s\"', h jsonb DEFAULT 'false', i jsonb DEFAULT '\"null\"')");
    write("postgresql", "INSERT INTO d (k) VALUES (1)");
    write("sql", "INSERT INTO d SET k = 2");
    final Map<String, String> expected = Map.of("a", "[]", "b", "1.5", "c", "5", "e", "123456789012345678901234567890", "f",
        "[0.10000000000000000001, {\"x\": -2.5}]", "g", "\"it's\"", "h", "false", "i", "\"null\"");
    expected.forEach((column, text) -> assertThat(texts("SELECT " + column + "::text AS v FROM d ORDER BY k")).as(column)
        .containsExactly(text, text));
    assertThatThrownBy(() -> database.command("postgresql", "CREATE TABLE e (a jsonb DEFAULT 'null')"))
        .hasStackTraceContaining("A DEFAULT of the JSON null");
    assertThat(database.getSchema().existsType("e")).isFalse();
  }

  /** A jsonb column made before the JSON type is a MAP property, and the way to a column of any value is the one the error names. */
  @Test
  void aColumnHeldAsAMapHasAWayOut() {
    database.command("postgresql", "CREATE TABLE legacy (k int PRIMARY KEY)");
    database.getSchema().getType("legacy").createProperty("v", Type.MAP);
    write("postgresql", "INSERT INTO legacy (k, v) VALUES (1, '{\"a\": 1}'), (2, NULL)");
    assertThatThrownBy(() -> write("postgresql", "INSERT INTO legacy (k, v) VALUES (3, '[1]')"))
        .hasStackTraceContaining("add one, copy the values with UPDATE, and drop this one");
    assertThatThrownBy(() -> database.command("postgresql", "ALTER TABLE legacy ALTER COLUMN v SET DEFAULT '[]'"))
        .hasStackTraceContaining("A DEFAULT that is not a JSON object on a jsonb column held as a MAP");

    database.command("postgresql", "ALTER TABLE legacy ADD COLUMN w jsonb");
    write("postgresql", "UPDATE legacy SET w = v");
    database.command("postgresql", "ALTER TABLE legacy DROP COLUMN v");
    database.command("postgresql", "ALTER TABLE legacy RENAME COLUMN w TO v");

    assertThat(database.getSchema().getType("legacy").getProperty("v").getType()).isEqualTo(Type.JSON);
    write("postgresql", "INSERT INTO legacy (k, v) VALUES (3, '[1]'), (4, 'null')");
    assertThat(texts("SELECT v::text AS v FROM legacy ORDER BY k")).containsExactly("{\"a\": 1}", "null", "[1]", "null");
    assertThat(texts("SELECT k AS v FROM legacy WHERE v IS NULL")).containsExactly("2");
  }

  @Test
  void theEngineKeepsValuesAndRefusesWhatIsNoJson() {
    database.getSchema().createDocumentType("raw").createProperty("v", Type.JSON);
    database.transaction(() -> database.newDocument("raw").set("v", JSONObject.NULL).save());
    database.transaction(() -> {
      assertThat(database.iterateType("raw", false).next().asDocument().get("v")).isSameAs(JSONObject.NULL);
      database.command("sql", "UPDATE raw SET v = {'a': [1, null]}");
    });
    database.transaction(() -> assertThat(database.iterateType("raw", false).next().asDocument().get("v"))
        .isInstanceOf(Map.class));
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "UPDATE raw SET v = date()")))
        .hasStackTraceContaining("declared as JSON");
    assertThatThrownBy(() -> database.getSchema().getType("raw").createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "v"))
        .hasMessageContaining("JSON property");
    for (final String declaration : List.of("a LIST OF JSON", "b MAP OF JSON", "c JSON OF STRING", "d JSON (min 1)",
        "e JSON (max 1)", "f JSON (regexp 'a')"))
      assertThatThrownBy(() -> database.command("sql", "CREATE PROPERTY raw." + declaration)).as(declaration)
          .hasStackTraceContaining("JSON");
  }
}

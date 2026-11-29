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
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", query)) {
      while (rows.hasNext())
        out.add(String.valueOf(rows.next().<Object>getProperty("v")));
    }
    return out;
  }

  private void create() {
    database.command("postgresql", "CREATE TABLE doc (k int PRIMARY KEY, v jsonb)");
    database.transaction(() -> database.command("postgresql",
        "INSERT INTO doc (k, v) VALUES (1, '[\"a\", \"b\"]'), (2, '\"a\"'), (3, '1.50'), (4, 'true'), (5, 'null'), (6, NULL),"
            + " (7, '{\"@type\": \"x\"}')"));
  }

  @Test
  void everyJsonValueReadsBackAsPostgresqlWritesIt() {
    create();
    assertThat(database.getSchema().getType("doc").getProperty("v").getType()).isEqualTo(Type.JSON);
    assertThat(texts("SELECT v::text AS v FROM doc ORDER BY k")).containsExactly("[\"a\", \"b\"]", "\"a\"", "1.50", "true",
        "null", "null", "{\"@type\": \"x\"}");
    // the sixth row above is SQL NULL, the fifth the JSON null
    assertThat(texts("SELECT k AS v FROM doc WHERE v IS NULL")).containsExactly("6");
    assertThat(texts("SELECT k AS v FROM doc WHERE v = 'null'::jsonb")).containsExactly("5");
    assertThat(texts("SELECT k AS v FROM doc WHERE v @> '\"a\"'::jsonb ORDER BY k")).containsExactly("1", "2");
    assertThat(texts("SELECT v ->> 0 AS v FROM doc WHERE k = 1")).containsExactly("a");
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
    try (final ResultSet rows = database.query("sql", "SELECT k FROM doc WHERE v = 'null'")) {
      assertThat(rows.hasNext()).isFalse();
    }
    try (final ResultSet rows = database.query("sql", "SELECT v FROM doc ORDER BY v")) {
      assertThat(rows.stream().count()).isEqualTo(7);
    }
    try (final ResultSet rows = database.query("opencypher", "MATCH (n:doc) WHERE 'b' IN n.v AND n.k = 1 RETURN n.k AS k")) {
      assertThat(rows.hasNext()).isTrue();
    }
  }

  @Test
  void notNullTakesTheJsonNullAndRefusesAMissingValue() {
    database.command("postgresql", "CREATE TABLE strict (v jsonb NOT NULL)");
    database.transaction(() -> database.command("postgresql", "INSERT INTO strict (v) VALUES ('null')"));
    assertThatThrownBy(() -> database.transaction(() -> database.command("sql", "INSERT INTO strict SET v = null")))
        .hasMessageContaining("cannot be null");
    assertThat(texts("SELECT v::text AS v FROM strict")).containsExactly("null");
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
  }
}

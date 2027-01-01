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
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A table that {@code CREATE TABLE} did not make shows its record id as the column {@code id} (fork issue #1097). A type that
 * declares its own {@code id} has it as {@code rid} only, which is not a column of {@code *} (fork issue #1077).
 */
class PostgreSQLRecordIdHiddenTest extends TestHelper {

  private List<String> columns(final String statement) {
    final List<String> names = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet rows = database.query("postgresql", statement)) {
        final Result row = rows.next();
        names.addAll(row.getPropertyNames());
      }
    });
    return names;
  }

  private List<Object> values(final String statement) {
    final List<Object> values = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet rows = database.query("postgresql", statement)) {
        while (rows.hasNext()) {
          final Result row = rows.next();
          for (final String name : row.getPropertyNames())
            values.add(row.getProperty(name));
        }
      }
    });
    return values;
  }

  @Test
  void theRelationshipsOfOpenCypherJoinOnId() {
    database.transaction(() -> database.command("opencypher", "CREATE (:person)-[:likes]->(:movie)").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("id");
    assertThat(columns("SELECT * FROM likes")).containsExactly("id", "source_id", "target_id");
    assertThat(values("SELECT count(*) FROM likes l JOIN person p ON l.source_id = p.id JOIN movie m ON l.target_id = m.id"))
        .containsExactly(1L);
    // rid stays readable by name, and holds the same
    assertThat(values("SELECT count(*) FROM person WHERE rid = id")).containsExactly(1L);
    assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO person (id) VALUES ('#1:0')"))
        .hasMessageContaining("\"id\"");
  }

  @Test
  void anInsertWithoutColumnNamesFillsTheDeclaredColumns() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO person VALUES ('Ada')").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("id", "name");
    assertThat(values("SELECT name FROM person")).containsExactly("Ada");
  }

  @Test
  void aGroupByRidStillDeterminesTheOtherColumns() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("sql", "CREATE VERTEX person SET name = 'Ada'").close());

    assertThat(values("SELECT name FROM person p GROUP BY p.rid")).containsExactly("Ada");
    assertThat(values("SELECT name FROM person p GROUP BY p.id")).containsExactly("Ada");
  }

  @Test
  void aTypeThatDeclaresItsOwnIdKeepsRid() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.id INTEGER").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO person VALUES (7, 'Ada')").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("id", "name");
    assertThat(columns("SELECT rid, id FROM person")).containsExactly("rid", "id");
  }

  @Test
  void aTypeThatDeclaresRidStillShowsTheRecordIdAsId() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.rid INTEGER").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO person VALUES (7)").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("id", "rid");
    assertThat(values("SELECT rid FROM person")).containsExactly(7);
  }

  @Test
  void anEndThatADeclarationNamesRidIsStillTheRecordId() {
    database.command("sql", "CREATE VERTEX TYPE v").close();
    database.command("sql", "CREATE EDGE TYPE e").close();
    database.command("sql", "ALTER TYPE e CUSTOM source_table = 'v'").close();
    database.command("sql", "ALTER TYPE e CUSTOM source_column = 'rid'").close();
    database.transaction(() -> database.command("opencypher", "CREATE (:v)-[:e]->(:v)").close());

    assertThat(values("SELECT count(*) FROM e JOIN v ON e.source_id = v.id")).containsExactly(1L);
  }

  @Test
  void anEdgeTypeWithALightweightSubtypeShowsIt() {
    for (final String statement : List.of("CREATE VERTEX TYPE v", "CREATE EDGE TYPE base", "CREATE EDGE TYPE light EXTENDS base LIGHTWEIGHT",
        "CREATE VERTEX v", "CREATE EDGE base FROM (SELECT FROM v) TO (SELECT FROM v)"))
      database.transaction(() -> database.command("sql", statement).close());

    assertThat(columns("SELECT * FROM base")).containsExactly("id", "source_id", "target_id");
  }

  @Test
  void anEdgeTypeWithALightweightSubtypeAndItsOwnIdKeepsRidOutOfStar() {
    for (final String statement : List.of("CREATE VERTEX TYPE v", "CREATE EDGE TYPE base", "CREATE PROPERTY base.id INTEGER",
        "CREATE EDGE TYPE light EXTENDS base LIGHTWEIGHT", "CREATE VERTEX v", "CREATE EDGE base FROM (SELECT FROM v) TO (SELECT FROM v)"))
      database.transaction(() -> database.command("sql", statement).close());
    final String vertex = database.iterateType("v", false).next().getIdentity().toString();

    assertThat(columns("SELECT * FROM base")).containsExactly("source_id", "target_id", "id");
    database.transaction(
        () -> database.command("postgresql", "INSERT INTO base VALUES ('" + vertex + "', '" + vertex + "', 7)").close());
    assertThat(values("SELECT id FROM base WHERE id = 7")).containsExactly(7);
  }

  @Test
  void aPropertyIdOfAnotherLetterCaseIsStillWhatIdNames() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.ID INTEGER").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO person VALUES (7)").close());
    database.transaction(() -> database.command("postgresql", "UPDATE person SET id = 8 WHERE id = 7").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("ID");
    assertThat(values("SELECT id FROM person")).containsExactly(8);
  }

  @Test
  void ridBesideIdStillBindsAsAColumnOfItsTable() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.transaction(() -> database.command("sql", "CREATE VERTEX person").close());
    database.command("postgresql", "CREATE TABLE refs (rid text)").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO refs VALUES ('#999:9')").close());

    // the local rid wins over the column of the query around
    assertThat(values("SELECT count(*) FROM refs r WHERE EXISTS (SELECT 1 FROM person p WHERE rid = r.rid)")).containsExactly(0L);
    assertThat(values("SELECT (SELECT rid <> '#999:9' FROM person) FROM refs")).containsExactly(true);
    assertThat(values("SELECT count(*) FROM person JOIN refs USING (rid)")).containsExactly(0L);
    assertThat(values("SELECT count(*) FROM person a JOIN person b USING (rid)")).containsExactly(1L);
    for (final String statement : List.of("SELECT rid FROM person, refs", "SELECT rid FROM refs, person",
        "SELECT rid FROM person a, person b"))
      assertThatThrownBy(() -> values(statement)).as(statement).hasMessageContaining("ambiguous");
    // and stays out of * and of the catalog
    assertThat(columns("SELECT * FROM person")).containsExactly("id");
    assertThat(values("SELECT column_name FROM information_schema.columns WHERE table_name = 'person'")).containsExactly("id");
  }

  @Test
  void aMergeSourceStillGivesItsRecordIdByABareName() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("sql", "CREATE VERTEX person SET name = 'Ada'").close());
    database.command("postgresql", "CREATE TABLE seen (ref text, name text)").close();

    database.transaction(() -> database.command("postgresql",
        "MERGE INTO seen s USING person p ON s.ref = p.id WHEN NOT MATCHED THEN INSERT (ref, name) VALUES (id, p.name)").close());

    assertThat(columns("SELECT ref, name FROM seen WHERE ref IN (SELECT id FROM person)")).containsExactly("ref", "name");
  }
}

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

/** Fork issue #1077: the record id of a table that {@code CREATE TABLE} did not make is not a column of {@code *}. */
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

  @Test
  void anInsertWithoutColumnNamesFillsTheDeclaredColumns() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO person VALUES ('Ada')").close());

    assertThat(columns("SELECT * FROM person")).containsExactly("name");
    assertThat(columns("SELECT rid, name FROM person")).containsExactly("rid", "name");
  }

  @Test
  void anEdgeTypeWithALightweightSubtypeHidesItToo() {
    for (final String statement : List.of("CREATE VERTEX TYPE v", "CREATE EDGE TYPE base", "CREATE EDGE TYPE light EXTENDS base LIGHTWEIGHT",
        "CREATE VERTEX v", "CREATE EDGE base FROM (SELECT FROM v) TO (SELECT FROM v)"))
      database.transaction(() -> database.command("sql", statement).close());

    assertThat(columns("SELECT * FROM base")).containsExactly("source_id", "target_id");
  }

  @Test
  void aMergeSourceStillGivesItsRecordIdByABareName() {
    database.command("sql", "CREATE VERTEX TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.name STRING").close();
    database.transaction(() -> database.command("sql", "CREATE VERTEX person SET name = 'Ada'").close());
    database.command("postgresql", "CREATE TABLE seen (ref text, name text)").close();

    database.transaction(() -> database.command("postgresql",
        "MERGE INTO seen s USING person p ON s.ref = p.rid WHEN NOT MATCHED THEN INSERT (ref, name) VALUES (rid, p.name)").close());

    assertThat(columns("SELECT ref, name FROM seen WHERE ref IN (SELECT rid FROM person)")).containsExactly("ref", "name");
  }

  @Test
  void aTableWithNoOtherColumnStillShowsTheRecordId() {
    database.command("sql", "CREATE VERTEX TYPE thing").close();
    database.transaction(() -> database.command("sql", "CREATE VERTEX thing").close());

    assertThat(columns("SELECT * FROM thing")).containsExactly("rid");
  }
}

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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * ALTER TABLE of a column that a super type declares (fork issue #863). Every SQLSTATE and message is the one of a PostgreSQL 18
 * server, which refuses the change in a table that inherits the column, also when the table declares it itself.
 */
class AlterTableInheritedColumnTest extends TestHelper {

  @ParameterizedTest
  @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
      // v is declared by both tables
      "DROP COLUMN v; drop; v",
      "DROP COLUMN IF EXISTS v CASCADE; drop; v",
      "RENAME COLUMN v TO x; rename; v",
      "ALTER COLUMN v TYPE bigint; alter; v",
      "DROP COLUMN w, DROP COLUMN v; drop; v",
      // k is declared by the parent only
      "DROP COLUMN k; drop; k",
      "RENAME COLUMN k TO x; rename; k",
      "ALTER COLUMN k TYPE bigint; alter; k" })
  void anInheritedColumnIsNeitherDroppedNorRenamedNorRetyped(final String action, final String change, final String column) {
    run("CREATE TABLE p (k int, v int)");
    run("CREATE TABLE c (v int, w int)");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
    run("INSERT INTO c (k, v, w) VALUES (1, 2, 3)");

    final Throwable failure = failure("ALTER TABLE c " + action);
    assertThat(failure).hasMessageContaining("cannot " + change + " inherited column \"" + column + "\"");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    assertThat(rows("SELECT k, v, w FROM c")).containsExactly("1|2|3");
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "DROP COLUMN w; SELECT k, v FROM c; 1|2", "RENAME COLUMN w TO x; SELECT k, v, x FROM c; 1|2|3" })
  void aColumnOfTheTableAloneStillChanges(final String action, final String query, final String row) {
    run("CREATE TABLE p (k int, v int)");
    run("CREATE TABLE c (v int, w int)");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
    run("INSERT INTO c (k, v, w) VALUES (1, 2, 3)");

    run("ALTER TABLE c " + action);
    assertThat(rows(query)).containsExactly(row);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private Throwable failure(final String statement) {
    return catchThrowable(() -> run(statement));
  }

  private List<String> rows(final String query) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", query)) {
      while (rows.hasNext()) {
        final var row = rows.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(String.valueOf((Object) row.getProperty(name)));
        out.add(String.join("|", values));
      }
    }
    return out;
  }
}

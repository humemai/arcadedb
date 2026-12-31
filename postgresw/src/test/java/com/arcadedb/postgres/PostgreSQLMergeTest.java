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
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code MERGE} against PostgreSQL 18 (fork issue #391): after every statement both servers give the same count or SQLSTATE, and
 * the same rows in the table.
 */
class PostgreSQLMergeTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> STATEMENTS = List.of(
      // a row that is not there is inserted, one that is there is left alone
      "MERGE INTO inventory t USING (VALUES (1, 5), (2, 7)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, s.qty)",
      "MERGE INTO inventory t USING (VALUES (1, 5), (2, 7)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, s.qty)",
      // an upsert: the matched row is changed, the other is inserted
      "MERGE INTO inventory t USING (VALUES (1, 5), (3, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN UPDATE SET qty = t.qty + s.qty "
          + "WHEN NOT MATCHED THEN INSERT VALUES (s.id, s.qty)",
      // the first clause that fits decides
      "MERGE INTO inventory t USING (VALUES (1, 500), (2, 1), (4, 9)) AS s(id, qty) ON t.id = s.id WHEN MATCHED AND s.qty > 100 THEN DELETE "
          + "WHEN MATCHED THEN UPDATE SET qty = s.qty, note = 'seen' WHEN NOT MATCHED AND s.qty > 100 THEN DO NOTHING "
          + "WHEN NOT MATCHED THEN INSERT (id, qty, note) VALUES (s.id, s.qty, 'new')",
      "MERGE INTO inventory t USING (VALUES (2, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DO NOTHING",
      "MERGE INTO inventory t USING (VALUES (9, 9)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id) VALUES (s.id)",
      "MERGE INTO inventory t USING (VALUES (10, 9)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty, note) VALUES (s.id, DEFAULT, 'd')",
      // a table as the source, and the alias of the table
      "MERGE INTO inventory AS t USING stock_in AS s ON t.id = s.id WHEN MATCHED THEN UPDATE SET qty = t.qty + s.qty "
          + "WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, s.qty)",
      "MERGE INTO inventory USING stock_in ON inventory.id = stock_in.id WHEN MATCHED THEN DELETE",
      // the rows of the table that the source does not have
      "MERGE INTO inventory t USING (VALUES (4, 0)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DO NOTHING "
          + "WHEN NOT MATCHED BY SOURCE AND t.qty > 5 THEN UPDATE SET note = 'gone' WHEN NOT MATCHED BY SOURCE THEN DELETE",
      "MERGE INTO inventory t USING (VALUES (4, 0)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED BY TARGET THEN INSERT (id, qty) VALUES (s.id, s.qty) "
          + "WHEN NOT MATCHED BY SOURCE THEN DELETE",
      // a row of the table that two rows of the source reach
      "MERGE INTO inventory t USING (VALUES (4, 1), (4, 2)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN UPDATE SET qty = s.qty",
      "MERGE INTO inventory t USING (VALUES (4, 1), (4, 2)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DELETE",
      "MERGE INTO inventory t USING (VALUES (4, 1), (4, 2)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DO NOTHING",
      // two rows of the source that insert one key
      "MERGE INTO inventory t USING (VALUES (20, 1), (20, 2)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, s.qty)",
      // a key that is taken
      "MERGE INTO inventory t USING (VALUES (4, 1)) AS s(id, qty) ON t.qty = s.qty AND t.id <> s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, s.qty)",
      // NOT MATCHED has no row of the table: a bare name of both tables is the one of the source (fork issue #621)
      "MERGE INTO inventory t USING (VALUES (30, 3), (31, 4)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED AND qty > 3 THEN INSERT VALUES (id + 1, qty) "
          + "WHEN NOT MATCHED THEN INSERT (id, qty, note) VALUES (id, qty * 2, 'bare')",
      "MERGE INTO inventory t USING stock_in ON t.id = stock_in.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (id + 100, qty)",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED AND qty > 0 THEN DELETE",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty, note) VALUES (id, qty, note)",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (s.id, t.qty)",
      // errors
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.nope = s.id WHEN MATCHED THEN DELETE",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN UPDATE SET nope = 1",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN UPDATE SET qty = 1, qty = 2",
      "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN NOT MATCHED THEN INSERT (id, qty) VALUES (1)",
      "MERGE INTO nosuch t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DELETE",
      "MERGE INTO inventory t USING nosuch s ON t.id = s.id WHEN MATCHED THEN DELETE",
      // the example of an agent: a link row that is there once
      "MERGE INTO memory_tags t USING (VALUES (1, 'ui')) AS s(memory_id, tag) ON t.memory_id = s.memory_id AND t.tag = s.tag "
          + "WHEN NOT MATCHED THEN INSERT (memory_id, tag) VALUES (s.memory_id, s.tag)",
      "MERGE INTO memory_tags t USING (VALUES (1, 'ui'), (1, 'api')) AS s(memory_id, tag) ON t.memory_id = s.memory_id AND t.tag = s.tag "
          + "WHEN NOT MATCHED THEN INSERT (memory_id, tag) VALUES (s.memory_id, s.tag)");

  @Test
  void aMergeAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : List.of("CREATE TABLE inventory (id int PRIMARY KEY, qty int NOT NULL DEFAULT 0, note text)",
            "CREATE TABLE stock_in (id int PRIMARY KEY, qty int)", "INSERT INTO stock_in VALUES (3, 4), (4, 1)",
            "CREATE TABLE memory_tags (memory_id int, tag text, PRIMARY KEY (memory_id, tag))"))
          both(postgres, arcade, statement);
        for (final String statement : STATEMENTS) {
          final String expected = outcome(postgres, statement);
          final String actual = outcome(arcade, statement);
          if (!expected.equals(actual))
            failures.add(statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual);
          sameValues(postgres, arcade, "SELECT id, qty, note FROM inventory ORDER BY id");
          sameValues(postgres, arcade, "SELECT memory_id, tag FROM memory_tags ORDER BY memory_id, tag");
        }
        // RETURNING is refused, and says what to do
        refused(arcade, "MERGE INTO inventory t USING (VALUES (1, 1)) AS s(id, qty) ON t.id = s.id WHEN MATCHED THEN DELETE RETURNING t.id",
            "RETURNING of MERGE");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  /** The count, or the SQLSTATE, of one statement. */
  private static String outcome(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement()) {
      return "count " + statement.executeUpdate(sql);
    } catch (final SQLException e) {
      return "error " + e.getSQLState();
    }
  }
}

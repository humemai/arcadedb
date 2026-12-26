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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code CREATE UNIQUE INDEX ... WHERE} of the postgresql language, and what later statements do with it (fork issue #978). */
class PartialUniqueIndexTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE account (id int PRIMARY KEY, email text NOT NULL, deleted_at timestamp)");
    run("CREATE UNIQUE INDEX account_live_email ON account (email) WHERE deleted_at IS NULL");
    run("INSERT INTO account VALUES (1, 'a', NULL), (2, 'a', '2026-01-01')");
  }

  @Test
  void theKeyIsUniqueAmongTheLiveRows() {
    refused("INSERT INTO account VALUES (3, 'a', NULL)", "23505", "\"account_live_email\"");
    refused("UPDATE account SET deleted_at = NULL WHERE id = 2", "23505", "\"account_live_email\"");
    run("UPDATE account SET deleted_at = '2026-02-02' WHERE id = 1");
    run("INSERT INTO account VALUES (3, 'a', NULL)");
    refused("UPDATE account SET deleted_at = NULL WHERE id = 1", "23505", "\"account_live_email\"");
    // no constraint, so no name to drop and none in the list of them
    refused("ALTER TABLE account DROP CONSTRAINT account_live_email", "42704", "account_live_email");
    assertThat(values("SELECT constraint_name AS v FROM information_schema.table_constraints WHERE table_name = 'account'"
        + " AND constraint_type = 'UNIQUE'")).isEmpty();
  }

  @Test
  void onConflictInfersItByItsWhere() {
    refused("INSERT INTO account VALUES (3, 'a', NULL) ON CONFLICT (email) DO NOTHING", "42P10", "ON CONFLICT");
    run("INSERT INTO account VALUES (3, 'a', NULL) ON CONFLICT (email) WHERE deleted_at IS NULL DO NOTHING");
    run("INSERT INTO account VALUES (3, 'a', NULL) ON CONFLICT DO NOTHING");
    assertThat(values("SELECT id AS v FROM account ORDER BY id")).containsExactly("1", "2");
    run("INSERT INTO account VALUES (3, 'a', NULL) ON CONFLICT (email) WHERE deleted_at IS NULL AND id > 0 DO UPDATE SET id = 4");
    assertThat(values("SELECT id AS v FROM account ORDER BY id")).containsExactly("2", "4");
    // a row outside the condition conflicts with nothing
    run("INSERT INTO account VALUES (5, 'a', '2026-03-03') ON CONFLICT (email) WHERE deleted_at IS NULL DO NOTHING");
    assertThat(values("SELECT id AS v FROM account ORDER BY id")).containsExactly("2", "4", "5");
    // the condition is the same with its names quoted, or with the table before them
    run("INSERT INTO account VALUES (9, 'a', NULL) ON CONFLICT (email) WHERE \"deleted_at\" IS NULL DO NOTHING");
    run("INSERT INTO account VALUES (9, 'a', NULL) ON CONFLICT (email) WHERE account.deleted_at IS NULL DO NOTHING");
    assertThat(values("SELECT id AS v FROM account ORDER BY id")).containsExactly("2", "4", "5");
    // two rows of one statement
    run("INSERT INTO account VALUES (6, 'b', NULL), (7, 'b', NULL), (8, 'b', '2026-03-03')"
        + " ON CONFLICT (email) WHERE deleted_at IS NULL DO NOTHING");
    assertThat(values("SELECT id AS v FROM account WHERE email = 'b' ORDER BY id")).containsExactly("6", "8");
  }

  @Test
  void theNameAndTheColumnsAreFollowed() {
    run("ALTER INDEX account_live_email RENAME TO live");
    refused("INSERT INTO account VALUES (3, 'a', NULL)", "23505", "\"live\"");
    refused("ALTER TABLE account RENAME COLUMN deleted_at TO gone_at", "0A000", "the condition of a unique index reads");
    refused("CREATE UNIQUE INDEX other ON account (id) WHERE account.deleted_at IS NULL", "0A000", "before a column");
    run("ALTER TABLE account RENAME COLUMN email TO mail");
    refused("INSERT INTO account VALUES (3, 'a', NULL)", "23505", "\"live\"");
    run("ALTER TABLE account RENAME TO member");
    reopenDatabase();
    refused("INSERT INTO member VALUES (3, 'a', NULL)", "23505", "\"live\"");
    run("INSERT INTO member VALUES (3, 'a', '2026-04-04')");
    run("DROP INDEX live");
    run("INSERT INTO member VALUES (4, 'a', NULL)");
    assertThat(indexes()).containsExactly("member[id]");
  }

  @Test
  void aDroppedColumnOfTheConditionTakesTheIndex() {
    run("ALTER TABLE account DROP COLUMN deleted_at");
    assertThat(indexes()).containsExactly("account[id]");
    run("INSERT INTO account VALUES (3, 'a')");
  }

  @Test
  void theRestOfTheStatements() {
    refused("CREATE UNIQUE INDEX account_live_email ON account (id) WHERE id > 0", "42P07", "account_live_email");
    run("CREATE UNIQUE INDEX IF NOT EXISTS account_live_email ON account (email) WHERE deleted_at IS NULL");
    // the same key and condition under a second name, and the first name goes
    run("CREATE UNIQUE INDEX second ON account (email) WHERE deleted_at IS NULL");
    run("DROP INDEX account_live_email");
    refused("INSERT INTO account VALUES (3, 'a', NULL)", "23505", "second");
    run("DROP INDEX second");
    run("INSERT INTO account VALUES (3, 'a', NULL)");
    refused("CREATE UNIQUE INDEX account_live_email ON account (email) WHERE deleted_at IS NULL", "23505",
        "could not create unique index");
    assertThat(indexes()).containsExactly("account[id]");
    // no foreign key reads a partial index
    run("DELETE FROM account WHERE id = 3");
    run("CREATE UNIQUE INDEX third ON account (email) WHERE deleted_at IS NULL");
    refused("CREATE TABLE child (email text REFERENCES account (email))", "42830", "account");
    run("TRUNCATE TABLE account");
    run("INSERT INTO account VALUES (1, 'a', NULL)");
    refused("INSERT INTO account VALUES (2, 'a', NULL)", "23505", "third");
  }

  @Test
  void aWordForTheDayOfTodayIsRefused() {
    run("CREATE TABLE task (id int PRIMARY KEY, a int, d date, at timestamp, state text)");
    for (final String condition : new String[] { "d >= 'today'", "d >= 'Today'::date", "d > date 'tomorrow'", "at > 'now'",
        "d >= CAST('yesterday' AS date)", "d IN ('2026-01-01', 'today')", "d BETWEEN 'yesterday' AND '2027-01-01'" })
      refused("CREATE UNIQUE INDEX task_open ON task (a) WHERE " + condition, "0A000", "Write the date itself");
    // a text is a text
    run("CREATE UNIQUE INDEX task_open ON task (a) WHERE state = 'today' AND d IS NOT NULL");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void refused(final String statement, final String state, final String message) {
    assertThatThrownBy(() -> run(statement)).as(statement).hasStackTraceContaining(message)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(state));
  }

  private List<String> values(final String query) {
    try (final ResultSet result = database.query("postgresql", query)) {
      return result.stream().map(row -> String.valueOf(row.<Object>getProperty("v"))).toList();
    }
  }

  private List<String> indexes() {
    return database.getSchema().getTypes().stream().flatMap(type -> type.getMaintainedIndexes(false).stream())
        .map(index -> index.getName()).sorted().toList();
  }
}

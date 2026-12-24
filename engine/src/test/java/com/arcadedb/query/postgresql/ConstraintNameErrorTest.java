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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A duplicate key names the constraint as {@code information_schema.table_constraints} lists it, and {@code ON CONFLICT ON
 * CONSTRAINT} accepts that name (fork issue #246). Agents and applications tell errors apart by this name; PostgreSQL 18 answers
 * {@code users_pkey} and {@code users_email_key} for the tables below.
 */
class ConstraintNameErrorTest extends TestHelper {
  private void create() {
    database.command("postgresql", "CREATE TABLE users (id int PRIMARY KEY, email text UNIQUE, name text,"
        + " a int, b int, CONSTRAINT users_ab_uq UNIQUE (a, b))").close();
  }

  private List<Object[]> run(final String statement) {
    final List<Object[]> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.command("postgresql", statement)) {
        while (result.hasNext()) {
          final var row = result.next();
          rows.add(row.getPropertyNames().stream().map(row::getProperty).toArray());
        }
      }
    });
    return rows;
  }

  private static void refused(final ThrowingCallable write, final String state, final String text) {
    assertThatThrownBy(write).satisfies(error -> {
      Throwable cause = error;
      while (cause != null && !(cause instanceof PostgreSQLEvaluationException))
        cause = cause.getCause();
      assertThat(cause).isInstanceOf(PostgreSQLEvaluationException.class);
      assertThat(((PostgreSQLEvaluationException) cause).getSqlState()).isEqualTo(state);
      assertThat(cause.getMessage()).contains(text);
    });
  }

  @Test
  void aDuplicateKeyNamesTheConstraintOfInformationSchema() {
    create();
    run("INSERT INTO users (id, email, a, b) VALUES (1, 'a@x', 1, 1)");
    refused(() -> run("INSERT INTO users (id, email, a, b) VALUES (1, 'b@x', 2, 2)"), "23505", "unique constraint \"users_pkey\"");
    refused(() -> run("INSERT INTO users (id, email, a, b) VALUES (2, 'a@x', 2, 2)"), "23505",
        "unique constraint \"users_email_key\"");
    refused(() -> run("INSERT INTO users (id, email, a, b) VALUES (3, 'c@x', 1, 1)"), "23505", "unique constraint \"users_ab_uq\"");
  }

  @Test
  void theNamesAreThoseThatInformationSchemaLists() {
    create();
    final List<Object> listed = run("SELECT constraint_name FROM information_schema.table_constraints"
        + " WHERE table_name = 'users' AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') ORDER BY 1").stream().map(row -> row[0])
        .toList();
    assertThat(listed).containsExactly("users_ab_uq", "users_email_key", "users_pkey");
  }

  @Test
  void onConflictOnConstraintUpdatesAndSkips() {
    create();
    run("INSERT INTO users (id, email, name) VALUES (1, 'a@x', 'old')");
    final List<Object[]> upserted = run("INSERT INTO users (id, email, name) VALUES (9, 'a@x', 'new')"
        + " ON CONFLICT ON CONSTRAINT users_email_key DO UPDATE SET name = excluded.name RETURNING id, name");
    assertThat(upserted).hasSize(1);
    assertThat(upserted.get(0)).containsExactly(1, "new");
    assertThat(run("INSERT INTO users (id, email, name) VALUES (9, 'a@x', 'again')"
        + " ON CONFLICT ON CONSTRAINT users_email_key DO NOTHING RETURNING id")).isEmpty();
    assertThat(run("SELECT count(*) FROM users").get(0)[0]).isEqualTo(1L);
    // a key of two columns
    run("INSERT INTO users (id, email, a, b) VALUES (2, 'b@x', 5, 6)");
    assertThat(run("INSERT INTO users (id, email, a, b) VALUES (3, 'c@x', 5, 6)"
        + " ON CONFLICT ON CONSTRAINT users_ab_uq DO NOTHING RETURNING id")).isEmpty();
    // a quoted name
    run("INSERT INTO users (id, email, name) VALUES (1, 'a@x', 'q') ON CONFLICT ON CONSTRAINT \"users_pkey\" DO UPDATE SET name = 'q'");
  }

  @Test
  void aConstraintThatIsNotThereIs42704() {
    create();
    refused(() -> run("INSERT INTO users (id) VALUES (1) ON CONFLICT ON CONSTRAINT nope DO NOTHING"), "42704",
        "constraint \"nope\" for table \"users\" does not exist");
  }

  @Test
  void anotherKeyThanTheNamedOneStillFails() {
    create();
    run("INSERT INTO users (id, email) VALUES (1, 'a@x')");
    // the named constraint is not the one that the new row breaks
    refused(() -> run("INSERT INTO users (id, email) VALUES (1, 'b@x') ON CONFLICT ON CONSTRAINT users_email_key DO NOTHING"),
        "23505", "unique constraint \"users_pkey\"");
  }
}

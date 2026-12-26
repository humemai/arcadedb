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
import com.arcadedb.database.async.AsyncResultsetCallback;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A change that drops an index is refused on a worker of {@code database.async()}, which could not build the index again when
 * the change is taken back (fork issue #953).
 */
class AsyncDroppedIndexRefusalTest extends TestHelper {

  private final List<Throwable> failures = new CopyOnWriteArrayList<>();

  @Test
  void aTypeChangeOfAnIndexedColumn() {
    table();
    refusedInsideAndAllowedOutside("ALTER TABLE u ALTER COLUMN v TYPE bigint");
  }

  @Test
  void aDroppedKey() {
    table();
    refusedInsideAndAllowedOutside("ALTER TABLE u DROP CONSTRAINT uq");
  }

  @Test
  void aDroppedIndexedColumn() {
    table();
    refusedInsideAndAllowedOutside("ALTER TABLE u DROP COLUMN v");
  }

  @Test
  void aRenamedIndexedColumn() {
    table();
    refusedInsideAndAllowedOutside("ALTER TABLE u RENAME COLUMN v TO y");
  }

  @Test
  void aKeyThatReplacesAnIndex() {
    table();
    refusedInsideAndAllowedOutside("ALTER TABLE u ADD CONSTRAINT u2 UNIQUE (w)");
  }

  @Test
  void theActionsBeforeTheRefusedOneAreTakenBack() {
    table();
    final String before = schema();

    block("ALTER TABLE u ADD COLUMN x integer DEFAULT 1, DROP COLUMN v");

    assertRefused();
    assertThat(schema()).isEqualTo(before);
    assertThat(rows("SELECT * FROM u WHERE id = 1")).containsExactly("id=1,v=1,w=1,z=1");
  }

  /** A command of a batch runs on a worker too, in a transaction that a later command of the batch can roll back. */
  @Test
  void aCommandOfABatchIsRefusedToo() {
    table();
    final String before = schema();

    database.async().command("postgresql", "ALTER TABLE u DROP COLUMN v", new AsyncResultsetCallback() {
      @Override
      public void onComplete(final ResultSet result) {
      }

      @Override
      public void onError(final Exception e) {
        failures.add(e);
      }
    });
    assertThat(database.async().waitCompletion(30_000)).isTrue();

    assertRefused();
    assertThat(schema()).isEqualTo(before);
  }

  @Test
  void theChangesThatDropNoIndexGoOn() {
    table();
    sql("ALTER TABLE u ADD CONSTRAINT positive CHECK (z > 0)");

    for (final String statement : List.of("ALTER TABLE u ALTER COLUMN z TYPE bigint", "ALTER TABLE u DROP CONSTRAINT positive",
        "ALTER TABLE u ADD COLUMN x integer", "ALTER TABLE u DROP COLUMN x"))
      block(statement);

    assertThat(failures).isEmpty();
    assertThatThrownBy(() -> sql("INSERT INTO u VALUES (101, 1, 101, 101)")).hasMessageContaining("duplicate key");
  }

  private void table() {
    sql("CREATE TABLE u (id integer, v integer CONSTRAINT uq UNIQUE, w integer, z integer)");
    sql("CREATE INDEX i ON u (w)");
    for (int i = 1; i <= 100; i++)
      sql("INSERT INTO u VALUES (" + i + ", " + i + ", " + i + ", " + i + ")");
  }

  private void refusedInsideAndAllowedOutside(final String statement) {
    final String before = schema();
    final List<String> data = rows("SELECT * FROM u ORDER BY id");

    block(statement);

    assertRefused();
    assertThat(schema()).isEqualTo(before);
    assertThat(rows("SELECT * FROM u ORDER BY id")).isEqualTo(data);
    assertThatThrownBy(() -> sql("INSERT INTO u VALUES (101, 1, 101, 101)")).hasMessageContaining("duplicate key");

    sql(statement);
    assertThat(schema()).isNotEqualTo(before);
  }

  private void block(final String statement) {
    database.async().transaction(() -> sql(statement), 0, null, failures::add);
    assertThat(database.async().waitCompletion(30_000)).isTrue();
  }

  private void assertRefused() {
    assertThat(failures).singleElement().satisfies(e -> {
      assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000");
      assertThat(e.getMessage()).contains("in an asynchronous transaction");
    });
  }

  /** The columns with their types, and the indexes. */
  private String schema() {
    final var type = database.getSchema().getType("u");
    return type.getProperties().stream().map(p -> p.getName() + ":" + p.getType()).sorted().collect(Collectors.joining(","))
        + " " + type.getAllIndexes(false).stream().map(i -> i.getPropertyNames() + (i.isUnique() ? " unique" : ""))
        .sorted().collect(Collectors.joining(","));
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> rows(final String query) {
    final List<String> found = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        found.add(row.getPropertyNames().stream().map(n -> n + "=" + row.getProperty(n)).collect(Collectors.joining(",")));
      }
    }
    return found;
  }
}

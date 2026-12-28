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
import com.arcadedb.query.postgresql.SmallFixture;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code x op ANY}, {@code x op SOME} and {@code x op ALL} of a subquery for every comparison operator (fork issue #490), on the
 * {@code small} fixture: the answers of the statements below are the ones PostgreSQL 18.7 gave on the same data
 * ({@code small-schema.sql}), with the {@code NULL} rules of {@code ANY} and {@code ALL}: an empty subquery is false for
 * {@code ANY} and true for {@code ALL}, a {@code NULL} row or operand makes the answer {@code NULL} unless another row decides it.
 */
class QuantifiedSubqueryTest extends TestHelper {
  @Override
  protected void beginTest() {
    SmallFixture.createSchema(database);
    SmallFixture.load(database);
  }

  private List<List<String>> rows(final String sql) {
    final List<List<String>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(cells);
      }
    }
    return rows;
  }

  private static List<String> row(final String... cells) {
    return List.of(cells);
  }

  @Test
  void everyComparisonWorksWithAnyAndAllOfASubquery() {
    assertThat(rows("SELECT name FROM person WHERE age > ANY (SELECT age FROM person WHERE pid IN (1, 4)) ORDER BY pid"))
        .containsExactly(row("Ada"), row("Bo"), row("Ed"));
    assertThat(rows("SELECT name FROM person WHERE age < ALL (SELECT age FROM person WHERE pid IN (1, 2)) ORDER BY pid"))
        .containsExactly(row("Di"));
    assertThat(rows("SELECT name FROM person WHERE age >= ALL (SELECT age FROM person) ORDER BY pid"))
        .isEmpty();
    assertThat(rows("SELECT name FROM person WHERE age < ANY (SELECT age FROM person) ORDER BY pid"))
        .containsExactly(row("Ada"), row("Bo"), row("Di"));
    assertThat(rows("SELECT name FROM person WHERE NOT (age < ANY (SELECT age FROM person)) ORDER BY pid"))
        .isEmpty();
    assertThat(rows("SELECT name FROM person WHERE age > ALL (SELECT age FROM person WHERE pid > 99) ORDER BY pid"))
        .containsExactly(row("Ada"), row("Bo"), row("Cy"), row("Di"), row("Ed"));
    assertThat(rows("SELECT name FROM person WHERE age > ANY (SELECT age FROM person WHERE pid > 99) ORDER BY pid"))
        .isEmpty();
    assertThat(rows("SELECT name FROM person WHERE age <> SOME (SELECT 36) ORDER BY pid"))
        .containsExactly(row("Bo"), row("Di"), row("Ed"));
    assertThat(rows("SELECT name FROM person WHERE age = ALL (SELECT 36) ORDER BY pid"))
        .containsExactly(row("Ada"));
    assertThat(rows("SELECT name FROM person WHERE age <= ANY (SELECT 29 UNION ALL SELECT NULL) ORDER BY pid"))
        .containsExactly(row("Di"));
    assertThat(rows("SELECT pid, age < ALL (SELECT 40) AS v FROM person ORDER BY pid"))
        .containsExactly(row("1", "true"), row("2", "false"), row("3", "null"), row("4", "true"), row("5", "false"));
    assertThat(rows("SELECT pid, age > ANY (SELECT age FROM person WHERE pid = 3) AS v FROM person ORDER BY pid"))
        .containsExactly(row("1", "null"), row("2", "null"), row("3", "null"), row("4", "null"), row("5", "null"));
    assertThat(rows("SELECT p.name FROM person p WHERE p.age > ALL (SELECT o.total FROM orders o WHERE o.pid = p.pid) ORDER BY p.pid"))
        .containsExactly(row("Ada"), row("Cy"), row("Di"), row("Ed"));
    assertThat(rows("SELECT p.name FROM person p WHERE p.age < ANY (SELECT o.total FROM orders o WHERE o.pid = p.pid) ORDER BY p.pid"))
        .containsExactly(row("Bo"));
    assertThat(rows("SELECT oid FROM orders WHERE total >= ALL (SELECT total FROM orders WHERE total IS NOT NULL) ORDER BY oid"))
        .containsExactly(row("102"));
    assertThat(rows("SELECT oid FROM orders WHERE total > ANY (SELECT total FROM orders WHERE pid = 4) ORDER BY oid"))
        .containsExactly(row("100"), row("101"), row("102"), row("104"));
    assertThat(rows("SELECT count(*) FROM person WHERE age > ALL (SELECT total FROM orders)"))
        .containsExactly(row("0"));  }

  @Test
  void aSubqueryOfOneColumnOfAComparableType() {
    assertThatThrownBy(() -> rows("SELECT name FROM person WHERE age > ANY (SELECT pid, age FROM person)")).as("two columns")
        .hasMessageContaining("subquery has too many columns");
    assertThatThrownBy(() -> rows("SELECT name FROM person WHERE name > ALL (SELECT age FROM person)")).as("types that do not compare")
        .hasMessageContaining("operator does not exist");
  }
}

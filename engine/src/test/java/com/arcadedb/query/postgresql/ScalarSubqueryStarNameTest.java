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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Fork issue #1091: an unaliased scalar subquery over {@code SELECT *} is named after its column, as in PostgreSQL 18. */
class ScalarSubqueryStarNameTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.transaction(() -> {
      database.command("postgresql", "CREATE TABLE one (name text)").close();
      database.command("postgresql", "INSERT INTO one VALUES ('Ada')").close();
    });
  }

  private List<String> rows(final String statement) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.query("postgresql", statement)) {
        result.stream().forEach(row -> rows.add(row.getPropertyNames().stream().map(name -> name + "=" + row.getProperty(name))
            .reduce((one, two) -> one + " " + two).orElse("")));
      }
    });
    return rows;
  }

  @Test
  void takesTheNameOfTheColumn() {
    assertThat(rows("SELECT (SELECT * FROM one)")).containsExactly("name=Ada");
    assertThat(rows("SELECT (SELECT o.* FROM one o)")).containsExactly("name=Ada");
    assertThat(rows("SELECT (SELECT (SELECT * FROM one))")).containsExactly("name=Ada");
    assertThat(rows("SELECT (SELECT * FROM one)::varchar")).containsExactly("name=Ada");
    assertThat(rows("SELECT (SELECT * FROM one UNION SELECT * FROM one)")).containsExactly("name=Ada");
    assertThat(rows("SELECT (WITH w AS (SELECT * FROM one) SELECT * FROM w)")).containsExactly("name=Ada");
    assertThat(rows("SELECT (SELECT * FROM one i WHERE i.name = o.name) FROM one o")).containsExactly("name=Ada");
  }

  @Test
  void aNaturalJoinIsOnThatColumn() {
    assertThat(rows("SELECT 1 AS marker FROM (SELECT (SELECT * FROM one)) s NATURAL JOIN (SELECT 'Grace'::varchar AS name) t"))
        .isEmpty();
    assertThat(rows("SELECT 1 AS marker FROM (SELECT (SELECT * FROM one)) s NATURAL JOIN (SELECT 'Ada'::varchar AS name) t"))
        .containsExactly("marker=1");
  }

  @Test
  void anExistsWithoutAnItemIsABoolean() {
    assertThat(rows("SELECT EXISTS (SELECT FROM one)")).containsExactly("exists=true");
    assertThat(rows("SELECT EXISTS (SELECT FROM one WHERE name = 'Grace')")).containsExactly("exists=false");
  }

  @Test
  void distinctOnBesideAFunctionThatReturnsRows() {
    assertThat(rows("SELECT DISTINCT ON (1) (SELECT * FROM one), generate_series(1, 2) FROM one ORDER BY 1"))
        .containsExactly("name=Ada generate_series=1", "name=Ada generate_series=2");
    assertThat(rows("SELECT DISTINCT ON (1) (SELECT * FROM one)::varchar, generate_series(1, 2) ORDER BY 1"))
        .containsExactly("name=Ada generate_series=1", "name=Ada generate_series=2");
    assertThat(rows("SELECT DISTINCT ON (1) (SELECT * FROM one)::varchar AS given, generate_series(1, 2) ORDER BY 1"))
        .containsExactly("given=Ada generate_series=1", "given=Ada generate_series=2");
  }

  @Test
  void aStarOfOneScopeDoesNotNameAnEqualOneOfAnother() {
    database.transaction(() -> database.command("postgresql",
        "CREATE VIEW v AS WITH x(b) AS (SELECT ARRAY[1]) SELECT ((SELECT * FROM x))[1]").close());
    assertThat(rows("WITH x(a) AS (SELECT ARRAY[1]) SELECT ((SELECT * FROM x))[(SELECT * FROM v)]")).containsExactly("a=1");
  }
}

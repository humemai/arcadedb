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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A recursive term of {@code WITH RECURSIVE} whose column has another type than the first term: its values become the type of the
 * first term when that is the type of both together, as of a {@code UNION}, and else the query is refused. The answers and the
 * messages are those of PostgreSQL 18.
 */
class RecursiveUnionTypesTest extends TestHelper {
  @Test
  void theValuesBecomeTheTypeOfTheFirstTerm() {
    assertRows("1::bigint", "2::int", "n < 2", "1 bigint", "2 bigint");
    assertRows("1::int", "2::smallint", "n < 2", "1 integer", "2 integer");
    assertRows("1::numeric", "2::int", "n < 2", "1 numeric", "2 numeric");
    assertRows("1::float8", "2.5", "n < 2", "1.0 double precision", "2.5 double precision");
    assertRows("1::float4", "2.5::numeric", "n < 2", "1.0 real", "2.5 real");
    assertRows("'a'::text", "'b'::varchar", "n < 'b'", "a text", "b text");
    assertRows("'a'::varchar", "'b'::text", "n < 'b'", "a character varying", "b character varying");
    assertRows("'a'::text", "'b'::varchar(5)", "n < 'b'", "a text", "b text");
    assertRows("'2020-01-01'::timestamp", "'2020-01-02'::date", "n < '2020-01-02'", "2020-01-01T00:00 timestamp without time zone",
        "2020-01-02T00:00 timestamp without time zone");
    assertRows("ARRAY[1]::bigint[]", "ARRAY[n[1] + 1]::int[]", "n[1] < 2", "[1] bigint[]", "[2] bigint[]");
  }

  @Test
  void aCharacterLosesItsSpaces() {
    for (final String type : List.of("text", "varchar"))
      assertThat(rows("WITH RECURSIVE r(n) AS (SELECT 'a'::" + type + " UNION ALL SELECT 'b'::char(3) FROM r WHERE n < 'b')"
          + " SELECT n || '|' AS a FROM r")).as(type).containsExactly("a|", "b|");
  }

  @Test
  void theNextRoundAndUnionReadTheConvertedValue() {
    assertThat(rows("WITH RECURSIVE r(n) AS (SELECT 1::bigint UNION ALL SELECT n::int + 1 FROM r WHERE n < 4) SELECT sum(n) AS a FROM r"))
        .containsExactly("10");
    // the value is the same one in both types, so UNION drops it
    for (final String[] terms : new String[][] { { "1::bigint", "1::int" }, { "1::numeric", "1::int" }, { "'a'::text", "'a'::char(3)" } })
      assertThat(rows("WITH RECURSIVE r(n) AS (SELECT " + terms[0] + " UNION SELECT " + terms[1] + " FROM r) SELECT n FROM r"))
          .as(terms[0]).hasSize(1);
    // a row that a WITH of the recursive term keeps is read a second time as it was made
    assertThat(rows("WITH RECURSIVE r(n) AS (SELECT 'a'::text UNION ALL (WITH k AS (SELECT 'b'::char(3) AS c FROM r WHERE n < 'b')"
        + " SELECT c FROM k WHERE EXISTS (SELECT 1 FROM k z WHERE z.c = k.c))) SELECT n FROM r")).containsExactly("a", "b");
  }

  @Test
  void aWiderTypeInTheRecursiveTermIsRefused() {
    assertRefused("1::int", "2::bigint", "42804", "column 1 has type integer in non-recursive term but type bigint overall");
    assertRefused("1::int", "2.5", "42804", "column 1 has type integer in non-recursive term but type numeric overall");
    assertRefused("1::float4", "2::float8", "42804", "column 1 has type real in non-recursive term but type double precision overall");
    assertRefused("'2020-01-01'::date", "n + interval '1 day'", "42804",
        "column 1 has type date in non-recursive term but type timestamp without time zone overall");
    assertRefused("ARRAY[1]::int[]", "ARRAY[2]::bigint[]", "42804",
        "column 1 has type integer[] in non-recursive term but type bigint[] overall");
  }

  @Test
  void aModifierOfTheFirstTermIsLost() {
    assertRefused("1::numeric(5,2)", "2::int", "42804", "column 1 has type numeric(5,2) in non-recursive term but type numeric overall");
    assertRefused("1::numeric(5,2)", "2::float8", "42804",
        "column 1 has type numeric(5,2) in non-recursive term but type double precision overall");
    assertRefused("'a'::varchar(3)", "'b'::text", "42804",
        "column 1 has type character varying(3) in non-recursive term but type character varying overall");
    assertRefused("'a'::char(3)", "'b'::text", "42804", "column 1 has type character(3) in non-recursive term but type bpchar overall");
  }

  @Test
  void typesOfTwoFamiliesDoNotMatch() {
    assertRefused("1::int", "'x'::text", "42804", "UNION types integer and text cannot be matched");
    assertRefused("'x'::text", "1", "42804", "UNION types text and integer cannot be matched");
  }

  private void assertRows(final String first, final String next, final String condition, final String... expected) {
    assertThat(rows("WITH RECURSIVE r(n) AS (SELECT " + first + " UNION ALL SELECT " + next + " FROM r WHERE " + condition
        + ") SELECT n, pg_typeof(n)::text AS t FROM r")).as(first + ", " + next).containsExactly(expected);
  }

  private void assertRefused(final String first, final String next, final String sqlState, final String message) {
    assertThatThrownBy(() -> rows("WITH RECURSIVE r(n) AS (SELECT " + first + " UNION ALL SELECT " + next + " FROM r) SELECT n FROM r"))
        .as(first + ", " + next).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).isEqualTo(sqlState)).hasMessageContaining(message);
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(String.join(" ", cells));
      }
    }
    return rows;
  }
}

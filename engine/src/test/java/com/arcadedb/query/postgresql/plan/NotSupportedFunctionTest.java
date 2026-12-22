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
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.postgresql.SmallFixture;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A function or operator that PostgreSQL 18 has and the language lacks is {@code 0A000}, not supported (fork issue #198). A name
 * that PostgreSQL does not have either, and argument types that no function or operator of PostgreSQL takes, keep PostgreSQL's
 * code, {@code 42883}.
 */
class NotSupportedFunctionTest extends TestHelper {
  @Override
  protected void beginTest() {
    SmallFixture.createSchema(database);
    SmallFixture.load(database);
    database.transaction(() -> database.command("postgresql", "CREATE TYPE mood AS ENUM ('sad', 'ok')"));
    database.transaction(() -> database.command("postgresql", "CREATE TYPE other AS ENUM ('sad', 'ok')"));
  }

  private void assertState(final String sql, final String sqlState) {
    assertThatThrownBy(() -> {
      try (final ResultSet resultSet = database.query("postgresql", sql)) {
        while (resultSet.hasNext())
          resultSet.next();
      }
    }).as(sql).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(sql + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // functions that the language does not have at all
      "SELECT make_time(1, 2, 3)",
      "SELECT date_add(now(), INTERVAL '1 day')",
      "SELECT parse_ident(' ')",
      "SELECT jsonb_path_query_tz('[1]', 'strict $[1]')",
      "SELECT pg_size_bytes('1')",
      "SELECT pg_catalog.sind(30)",
      // an implicit cast leads to the types of PostgreSQL's function: integer to numeric
      "SELECT cosd(1)",
      // VARIADIC "any"
      "SELECT num_nulls(1)",
      // a regclass, which PostgreSQL passes to an oid (fork issue #616): the calls of its regression test hash_part
      "SELECT satisfies_hash_partition('person'::regclass, 4, 0, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 0, 0, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 1, -1, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 1, 1, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 4, 0, NULL::int, NULL::text, NULL::json)",
      "SELECT satisfies_hash_partition('person'::regclass, 3, 1, NULL::int)",
      "SELECT satisfies_hash_partition('person'::regclass, 2, 1, NULL::int, NULL::int)",
      "SELECT satisfies_hash_partition(to_regclass('person'), 4, 0, NULL)",
      // a regtype, also in FROM
      "SELECT * FROM array_in('{1,2,3}', 'int4'::regtype, -1)",
      "SELECT anyrange_in('[10,20)', 'int4range'::regtype, -1)",
      // an enum, which fits anyenum
      "SELECT enum_first(NULL::mood)",
      "SELECT enum_last(NULL::mood)",
      "SELECT enum_range(NULL::mood)",
      "SELECT enum_range(NULL::mood, 'ok'::mood)",
      // a cast written as a call, to a type that the language lacks
      "SELECT regrole('x')",
      // aggregates and window functions
      "SELECT rank(1) OVER () FROM person",
      // functions that the language has, with types that only PostgreSQL's function takes
      "SELECT substr('a'::bytea, 1, 1)",
      "SELECT abs('1')",
      "SELECT max(ARRAY[1, 2])",
      "SELECT sum(interval '1' day)",
      // operators
      "SELECT 'a'::bytea || 'b'::bytea",
      "SELECT 'a'::bytea LIKE 'a'::bytea" })
  void whatPostgreSQLHasAndTheLanguageLacksIsNotSupported(final String sql) {
    assertState(sql, "0A000");
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // names that PostgreSQL does not have
      "SELECT no_such_function(1)",
      "SELECT no_such_function(name) OVER () FROM person",
      "SELECT no_such_aggregate(DISTINCT name) FROM person",
      // a function of the pgvector extension, which the catalog of PostgreSQL alone does not have
      "SELECT l2_distance(1, 2)",
      // argument types that no function of PostgreSQL takes, for a function that the language has
      "SELECT lower(1)",
      "SELECT gen_random_uuid(1)",
      "SELECT concat()",
      "SELECT sum(name) FROM person",
      "SELECT string_agg(name) FROM person",
      "SELECT row_number(1) OVER () FROM person",
      // and for one that it does not have
      "SELECT make_date('a', 'b')",
      "SELECT make_date(1.5, 2, 3)",
      "SELECT regrole(1, 2)",
      // a regclass, a regtype, and an enum where PostgreSQL has no function that takes them (fork issue #616)
      "SELECT satisfies_hash_partition('person'::text, 4, 0, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 'a'::text, 0, NULL)",
      "SELECT satisfies_hash_partition('person'::regclass, 4, 0)",
      "SELECT * FROM array_in('{1}', 'int4'::text, -1)",
      "SELECT parse_ident('int4'::regtype)",
      "SELECT pg_size_bytes(NULL::mood)",
      "SELECT enum_last(1)",
      "SELECT enum_last('a'::text)",
      "SELECT enum_range('person'::regclass)",
      // two enum types: anyenum is one of them
      "SELECT enum_range(NULL::mood, NULL::other)",
      "SELECT 'ok'::mood = 'ok'::other",
      "SELECT 'ok'::mood < 'ok'::other",
      // operators
      "SELECT 1 || 2",
      "SELECT 1 + true",
      "SELECT -true",
      "SELECT 1 LIKE '1'",
      "SELECT name FROM person WHERE name = 1" })
  void whatPostgreSQLRefusesTooKeepsItsCode(final String sql) {
    assertState(sql, "42883");
  }
}

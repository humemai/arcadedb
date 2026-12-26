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
import com.arcadedb.query.postgresql.catalog.CatalogOids;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code oid}, {@code regclass}, {@code regtype}, and {@code regnamespace} as types whose values are OIDs that print as names
 * (fork issue #1011). The answers and the SQLSTATEs are those of PostgreSQL 18.
 */
class ObjectIdentifierTypeTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE person (id int PRIMARY KEY, name text UNIQUE, n serial, i int GENERATED ALWAYS AS IDENTITY)");
    run("CREATE INDEX person_n ON person (n)");
    run("CREATE TYPE mood AS ENUM ('a')");
    run("CREATE VIEW v AS SELECT 1 AS x");
    run("CREATE SEQUENCE s");
    run("INSERT INTO person (id, name) VALUES (1, 'a'), (2, 'b')");
  }

  @Test
  void theNumberOfAnObject() {
    assertThat(value("'person'::regclass::oid")).isEqualTo(String.valueOf(CatalogOids.relation("person")));
    assertThat(value("'v'::regclass::int")).isEqualTo(String.valueOf(CatalogOids.relation("v")));
    assertThat(value("'s'::regclass::bigint")).isEqualTo(String.valueOf(CatalogOids.sequence("s")));
    assertThat(value("'person_n_seq'::regclass::oid")).isEqualTo(String.valueOf(CatalogOids.sequence("person_n_seq")));
    assertThat(value("'person_i_seq'::regclass::oid")).isEqualTo(String.valueOf(CatalogOids.sequence("person_i_seq")));
    assertThat(value("'mood'::regtype::oid")).isEqualTo(String.valueOf(CatalogOids.enumType("mood")));
    assertThat(value("'person'::regtype::oid")).isEqualTo(String.valueOf(CatalogOids.rowType("person")));
    assertThat(value("'person[]'::regtype::oid")).isEqualTo(
        String.valueOf(CatalogOids.arrayType(CatalogOids.rowType("person"))));
    assertThat(row("SELECT 'integer'::regtype::oid, 'int4[]'::regtype::oid, 'jsonb'::regtype::bigint, 'public'::regnamespace::oid,"
        + " 'pg_catalog'::regnamespace::int")).isEqualTo("23|1007|3802|2200|11");
  }

  @Test
  void theNameOfANumber() {
    assertThat(row("SELECT 23::regtype, 1007::regtype, 2200::regnamespace, 11::oid::regnamespace, '23'::regtype"))
        .isEqualTo("integer|integer[]|public|pg_catalog|integer");
    assertThat(row("SELECT 0::regclass, 999999::regclass, '-'::regclass, '-'::regtype::oid")).isEqualTo("-|999999|-|0");
    for (final String name : new String[] { "person", "v", "s", "person_n", "person_n_seq", "person_i_seq" })
      assertThat(value("('" + name + "'::regclass::oid)::regclass")).as(name).isEqualTo(name);
    for (final String name : new String[] { "mood", "mood[]", "person", "person[]", "text" })
      assertThat(value("('" + name + "'::regtype::oid)::regtype")).as(name).isEqualTo(name);
  }

  /** The index of a primary key and of a unique key has the name of the key. */
  @Test
  void theIndexOfAKey() {
    for (final String name : new String[] { "person_pkey", "person_name_key" })
      assertThat(value("('" + name + "'::regclass::oid)::regclass")).as(name).isEqualTo(name);
    assertThat(row("SELECT pg_relation_size('person_pkey') > 0, pg_relation_size('person_name_key') > 0")).isEqualTo("true|true");
  }

  @Test
  void theOidType() {
    assertThat(row("SELECT (-1)::oid, '-1'::oid, 4294967295::oid, 5::oid::int, 4294967295::oid::int"))
        .isEqualTo("4294967295|4294967295|4294967295|5|-1");
    assertThat(row("SELECT 'a' || 'person'::regclass, 'x' || 5::oid, pg_typeof(1::oid), pg_typeof('person'::regclass)"))
        .isEqualTo("aperson|x5|oid|regclass");
    assertThat(rows("SELECT min(o), max(o), count(DISTINCT o) FROM (VALUES (2::oid), (10::oid), (2::oid)) x(o)"))
        .containsExactly("2|10|2");
    assertRefused("4294967296::oid", "22003", "OID out of range");
    assertRefused("'4294967296'::oid", "22003", "out of range for type oid");
    assertRefused("'x'::oid", "22P02", "invalid input syntax for type oid");
    assertRefused("1::oid + 1", "42883", "operator does not exist");
    assertRefused("1.5::oid", "42846", "cannot cast type");
    assertRefused("true::regclass", "42846", "cannot cast type");
    assertRefused("'person'::regclass::regtype", "42846", "cannot cast type regclass to regtype");
    assertRefused("'person'::regclass::int2", "42846", "cannot cast type regclass");
    assertRefused("'person'::regclass::numeric", "42846", "cannot cast type regclass");
    assertRefused("'nosuch'::regnamespace", "3F000", "schema \"nosuch\" does not exist");
  }

  @Test
  void aComparisonIsOneOfOids() {
    assertThat(row("SELECT 'person'::regclass::oid = 'person'::regclass, 'person'::regclass = 'integer'::regtype,"
        + " 1::oid = 1, 1::oid < 2::bigint, 1::oid = '1', 23 = 'integer'::regtype, 'integer'::regtype = 23::oid"))
        .isEqualTo("true|false|true|true|true|true|true");
    assertThat(row("SELECT pg_typeof(1) = 'integer'::regtype, pg_typeof(1) = 23, 'person'::regclass = 0, 1::oid IN (1, 2)"))
        .isEqualTo("true|true|false|true");
    assertThat(row("SELECT 'person'::regclass IN ('v'::regclass, 'person'::regclass),"
        + " 'person'::regclass = ANY (ARRAY['v'::regclass, 'person']),"
        + " 'person'::regclass::oid = ANY (ARRAY['v'::regclass::oid, 'person'::regclass::oid])")).isEqualTo("true|true|true");
    assertRefused("'person'::regclass = 'person'", "22P02", "invalid input syntax for type oid");
    assertRefused("'integer'::regtype = 'int4'", "22P02", "invalid input syntax for type oid");
    assertRefused("'person'::regclass = 'person'::text", "42883", "operator does not exist");
    assertRefused("1::oid = 1.0", "42883", "operator does not exist");
  }

  /** The number of a name of each row, and joins and subqueries over the two. */
  @Test
  void overRows() {
    final String oid = String.valueOf(CatalogOids.relation("person"));
    assertThat(rows("WITH a(o) AS (SELECT " + oid + "::oid), b(r) AS (SELECT 'person'::regclass)"
        + " SELECT b.r, a.o FROM a JOIN b ON a.o = b.r")).containsExactly("person|" + oid);
    assertThat(rows("WITH b(r) AS (SELECT 'person'::regclass) SELECT r FROM b WHERE r IN (SELECT " + oid + "::oid)"))
        .containsExactly("person");
    assertThat(rows("WITH b(r) AS (SELECT 'person'::regclass) SELECT count(*) FROM b WHERE EXISTS (SELECT 1 FROM b c WHERE c.r = b.r)"))
        .containsExactly("1");
    assertThat(rows("SELECT id::oid::regclass FROM person ORDER BY id")).containsExactly("1", "2");
    assertThat(rows("SELECT o::oid FROM (SELECT ('p' || 'erson')::regclass AS o FROM person) x")).containsExactly(oid, oid);
  }

  /** The expressions that take the type of their arguments keep it, and {@code IN} reads its literals as that type. */
  @Test
  void theTypeStaysThroughExpressions() {
    assertThat(row("SELECT nullif('person'::regclass, 'v'::regclass), pg_typeof(nullif('person'::regclass, 'v'::regclass))"))
        .isEqualTo("person|regclass");
    assertThat(row("SELECT coalesce(to_regclass('nosuch'), to_regclass('person'))::oid = 'person'::regclass,"
        + " pg_typeof(CASE WHEN true THEN pg_typeof(1) END) = 'regtype'::regtype,"
        + " coalesce(pg_typeof(1), pg_typeof(2)) = 'integer'::regtype, greatest(1::oid, NULL) = 1")).isEqualTo("true|true|true|true");
    assertThat(row("SELECT pg_typeof('person'::regclass::oid)")).isEqualTo("oid");
    assertRefused("'person'::regclass::oid + 1", "42883", "operator does not exist");
    assertThat(row("SELECT pg_typeof(1) IN ('integer', 'bigint'), 'person'::regclass IN ('v', 'person'),"
        + " 'person'::regclass IN ('v', 's')")).isEqualTo("true|true|false");
    assertRefused("'person'::regclass IN ('person')", "22P02", "invalid input syntax for type oid");
  }

  /** A table and its row type have a name in common and two OIDs. */
  @Test
  void twoTypesCompareTheirOids() {
    final String two = "WITH a(c) AS (SELECT 'person'::regclass), b(t) AS (SELECT 'person'::regtype) ";
    assertThat(rows(two + "SELECT count(*) FROM a JOIN b ON a.c = b.t")).containsExactly("0");
    assertThat(rows(two + "SELECT count(*) FROM a WHERE c IN (SELECT t FROM b)")).containsExactly("0");
    assertThat(rows(two + "SELECT count(*) FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.t = a.c)")).containsExactly("0");
    assertThat(rows(two + "SELECT count(*) FROM a WHERE c NOT IN (SELECT t FROM b)")).containsExactly("1");
  }

  /** The names of types that need quotes, and those that the search_path leaves out. */
  @Test
  void theNamesOfTypesOfTheSchema() {
    run("CREATE TYPE \"Role\" AS ENUM ('a')");
    run("CREATE TABLE \"Up\" (i int)");
    for (final String name : new String[] { "\"Role\"", "\"Role\"[]", "\"Up\"", "\"Up\"[]" })
      assertThat(value("('" + name + "'::regtype::oid)::regtype")).as(name).isEqualTo(name);
    SessionSettings.set(name -> "search_path".equals(name) ? "pg_catalog" : null);
    try {
      assertThat(row("SELECT 23::regtype, 'public.person'::regclass = 'public.person'::regclass,"
          + " ('public.person'::regtype::oid)::regtype")).isEqualTo("integer|true|public.person");
    } finally {
      SessionSettings.set(null);
    }
  }

  /** Every name that a regclass finds has a number, also the second index over the columns of a key. */
  @Test
  void everyRelationThatRegclassFindsHasANumber() {
    run("CREATE INDEX person_id_again ON person (id)");
    assertThat(row("SELECT to_regclass('person_id_again') = 'person'::regclass")).isEqualTo("false");
  }

  /** An {@code oid} beside a name that has one, the pseudo-types, lists of parameters, and the index of a key. */
  @Test
  void theEdgesOfTheTypes() {
    assertThat(rows("WITH a(r) AS (SELECT 'person'::regclass), b(o) AS (SELECT 'person'::regclass::oid)"
        + " SELECT r FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.o = a.r)")).containsExactly("person");
    assertThat(row("SELECT pg_typeof('a') = 'text'::regtype, pg_typeof(NULL) = 705")).isEqualTo("false|true");
    run("CREATE TYPE \"Role\" AS ENUM ('a')");
    assertThat(row("SELECT pg_typeof('a'::\"Role\") = '\"Role\"'::regtype, pg_typeof('a'::\"Role\")"))
        .isEqualTo("true|\"Role\"");
    assertThat(Answers.rows(database, "SELECT 'person'::regclass IN ($1, $2)", "person", "v")).containsExactly("true");
    assertRefused("-(1::oid)", "42883", "operator does not exist");
    assertRefused("1::oid & 1", "42883", "operator does not exist");
    run("CREATE TABLE two (a int, b int, PRIMARY KEY (b, a))");
    run("INSERT INTO two VALUES (1, 2)");
    assertThat(value("pg_relation_size('two_pkey') > 0")).isEqualTo("true");
  }

  private String value(final String expression) {
    return row("SELECT " + expression);
  }

  private String row(final String sql) {
    return rows(sql).getFirst();
  }

  private List<String> rows(final String sql) {
    return Answers.rows(database, sql);
  }

  private void assertRefused(final String expression, final String state, final String message) {
    Answers.assertRefused(database, "SELECT " + expression, state, message);
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }
}

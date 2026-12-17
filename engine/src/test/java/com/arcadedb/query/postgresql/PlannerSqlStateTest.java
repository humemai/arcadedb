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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Statements that succeeded, or failed with another SQLSTATE, where PostgreSQL 18.7 answers differently. Every code and value
 * here is the one of a PostgreSQL 18.7 server, except {@code 0A000} where a comment says that PostgreSQL answers the statement.
 */
class PlannerSqlStateTest extends TestHelper {

  /** The SQLSTATE of an error of the language: its classes have no common type that returns it. */
  private static String sqlState(final Throwable error) {
    if (error instanceof PostgreSQLFeatureNotSupportedException)
      return "0A000";
    try {
      return (String) error.getClass().getMethod("getSqlState").invoke(error);
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError("No SQLSTATE on " + error, error);
    }
  }

  /** The values of the first column, or the SQLSTATE of the error. */
  private String answer(final String statement) {
    final List<String> out = new ArrayList<>();
    try {
      database.transaction(() -> {
        out.clear();
        try (final ResultSet rows = database.command("postgresql", statement)) {
          while (rows.hasNext()) {
            final var row = rows.next();
            out.add(String.valueOf((Object) row.getProperty(row.getPropertyNames().iterator().next())));
          }
        }
      });
    } catch (final RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause())
        if (cause instanceof PostgreSQLError)
          return sqlState(cause);
      throw e;
    }
    return String.join(",", out);
  }

  private String state(final String statement) {
    final String answer = answer(statement);
    return answer.matches("[0-9][0-9A-Z]{4}") ? answer : "00000";
  }

  private void expect(final String code, final String... statements) {
    for (final String statement : statements)
      assertThat(state(statement)).as(statement).isEqualTo(code);
  }

  /** Fork issue #207: the table, or its alias, and the proposed row have one name. */
  @Test
  void aTargetNamedExcludedIsAmbiguous() {
    expect("00000", "CREATE TABLE excluded (key int PRIMARY KEY, data text)", "INSERT INTO excluded VALUES (1, 'a')",
        "CREATE TABLE u (key int PRIMARY KEY, data text)", "INSERT INTO u VALUES (1, 'a')");
    final String conflict = " VALUES (1, 'b') ON CONFLICT (key) DO UPDATE SET data = ";
    expect("42P09", "INSERT INTO excluded" + conflict + "excluded.data",
        "INSERT INTO excluded" + conflict + "'y' WHERE excluded.key = 1", "INSERT INTO excluded" + conflict + "excluded.nocol",
        "INSERT INTO excluded" + conflict + "(SELECT excluded.data)", "INSERT INTO u AS excluded" + conflict + "excluded.data");
    expect("42702", "INSERT INTO excluded" + conflict + "data");
    expect("00000", "INSERT INTO excluded" + conflict + "'x'", "INSERT INTO excluded AS e" + conflict + "excluded.data",
        // a relation of the subquery has the name there
        "INSERT INTO excluded" + conflict + "(SELECT max(excluded.data) FROM u AS excluded)",
        "INSERT INTO excluded VALUES (3, 'c') ON CONFLICT (key) DO UPDATE SET data = 'z' RETURNING excluded.data");
  }

  /** Fork issue #205: a relation used as a value, which the language does not have. */
  @Test
  void aWholeRowIsNotSupported() {
    final String r = " FROM (SELECT 1 AS a, 2 AS b) AS r";
    // PostgreSQL answers these, or refuses json_build_object for the type of its key
    expect("0A000", "SELECT json_build_object(r, 2)" + r, "SELECT r" + r, "SELECT (SELECT r)" + r, "SELECT count(r)" + r,
        "SELECT 1" + r + " WHERE EXISTS (SELECT 1 FROM (SELECT 1 AS y) AS s WHERE r IS NULL)");
    expect("42703", "SELECT nosuch" + r, "SELECT r.nosuch" + r);
    expect("42803", "SELECT r, count(*)" + r);
    // a column of any level comes before a row of any level
    assertThat(answer("SELECT a FROM (SELECT 1 AS a) AS a")).isEqualTo("1");
    assertThat(answer("SELECT x FROM (SELECT 1 AS x) AS o WHERE EXISTS (SELECT 1 FROM (SELECT 2 AS y) AS x WHERE x = 1)"))
        .isEqualTo("1");
    assertThat(answer("SELECT (SELECT x FROM (SELECT 2 AS y) AS x) FROM (SELECT 1 AS x) AS o")).isEqualTo("1");
    assertThat(answer("SELECT 2 AS r, count(*)" + r + " GROUP BY r")).isEqualTo("2");
  }

  /** Fork issue #194: an aggregate that belongs to the outer query, over a query inside this one. */
  @Test
  void anOuterAggregateOverANestedQueryIsNotSupported() {
    expect("00000", "CREATE TABLE t (f1 int)", "INSERT INTO t VALUES (1), (2)");
    // PostgreSQL refuses these too: the aggregate is the outer query's and reads a name of the inner WITH
    expect("0A000", "SELECT f1, (WITH c (x) AS (SELECT 1) SELECT count((SELECT i.f1 FROM c))) FROM t AS i",
        "SELECT (WITH c (x) AS (SELECT 1) SELECT count(EXISTS (SELECT 1 FROM c WHERE c.x = i.f1))) FROM t AS i");
    // PostgreSQL answers these, over the rows of t
    expect("0A000", "SELECT (SELECT count((SELECT i.f1))) FROM t AS i", "SELECT (SELECT count((SELECT (SELECT i.f1)))) FROM t AS i",
        "SELECT (WITH c (x) AS (SELECT 1) SELECT count(i.f1) FROM c) FROM t AS i");
    assertThat(answer("SELECT (WITH c (x) AS (SELECT 1) SELECT count(x) FROM c) FROM t AS i")).isEqualTo("1,1");
    assertThat(answer("SELECT (SELECT count((SELECT 1)) WHERE i.f1 > 0) FROM t AS i")).isEqualTo("1,1");
    assertThat(answer("SELECT (SELECT count((SELECT s.x FROM (SELECT 1 AS x) AS s)) WHERE i.f1 > 0) FROM t AS i")).isEqualTo("1,1");
    assertThat(answer("SELECT (WITH c (x) AS (SELECT 1) SELECT count((SELECT x FROM c)) WHERE i.f1 > 0) FROM t AS i"))
        .isEqualTo("1,1");
  }

  /**
   * Fork issue #372: an aggregate that belongs to the outer query, in a subquery with a FROM clause or in an operand of a set
   * operation. PostgreSQL 18 answers each refused statement with one row, the aggregate over the rows of the table.
   */
  @Test
  void anOuterAggregateUnderAFromClauseOrASetOperationIsNotSupported() {
    expect("00000", "CREATE TABLE t2 (f1 int)", "INSERT INTO t2 VALUES (1), (2)");
    final String s = " FROM (SELECT 1 AS y) AS s";
    // the two statements of the issue (PostgreSQL: 2 and 1), then the other set operations (PostgreSQL: 2, 2, 1, 2)
    expect("0A000", "SELECT (SELECT count((SELECT i.f1))" + s + ") FROM t2 AS i",
        "SELECT (SELECT 1 UNION SELECT count(i.f1) ORDER BY 1 LIMIT 1) FROM t2 AS i",
        "SELECT (SELECT count(i.f1) UNION ALL SELECT 5 ORDER BY 1 LIMIT 1) FROM t2 AS i",
        "SELECT (SELECT 2 INTERSECT SELECT count(i.f1)) FROM t2 AS i", "SELECT (SELECT 1 EXCEPT SELECT count(i.f1)) FROM t2 AS i",
        "SELECT (SELECT count(i.f1)" + s + " UNION SELECT 9 ORDER BY 1 LIMIT 1) FROM t2 AS i",
        // two levels down (PostgreSQL: 1 and 2)
        "SELECT (SELECT (SELECT 1 UNION SELECT count(i.f1) ORDER BY 1 LIMIT 1)" + s + ") FROM t2 AS i",
        "SELECT (SELECT (SELECT count((SELECT i.f1))" + s + ")" + s + ") FROM t2 AS i");
    // an aggregate that reads a column of the FROM clause of its own query is that query's: one row of s for each row of t2
    assertThat(answer("SELECT (SELECT count((SELECT s.y))" + s + " WHERE i.f1 > 0) FROM t2 AS i")).isEqualTo("1,1");
    assertThat(answer("SELECT (SELECT count((SELECT s.y + i.f1))" + s + ") FROM t2 AS i")).isEqualTo("1,1");
    assertThat(answer("SELECT (SELECT count(s.y)" + s + " WHERE i.f1 > 0 UNION ALL SELECT 7 ORDER BY 1 LIMIT 1) FROM t2 AS i"))
        .isEqualTo("1,1");
  }

  /**
   * Fork issue #450: edges of the check of #372, each with the answer of PostgreSQL 18. An aggregate of the outer query inside a
   * derived table of the FROM clause is the outer query's (one row), and so is one in an operand of a set operation next to an
   * operand that has a table of the same alias of its own.
   */
  @Test
  void anOuterAggregateInADerivedTableOrNextToALocalAliasIsAnsweredAsPostgreSqlDoes() {
    expect("00000", "CREATE TABLE t3 (f1 int)", "INSERT INTO t3 VALUES (1), (2)");
    final Map<String, String> wanted = new LinkedHashMap<>();
    // PostgreSQL: one row, the aggregate over the rows of t3 (2, 1, 2)
    for (final String statement : List.of("SELECT (SELECT d.c FROM (SELECT count(i.f1) AS c) AS d) FROM t3 AS i",
        "SELECT (SELECT 1 FROM (SELECT count(i.f1) AS c) AS d) FROM t3 AS i",
        "SELECT (SELECT d.c FROM (SELECT count(i.f1) AS c) AS d, t3 AS j LIMIT 1) FROM t3 AS i",
        "SELECT (SELECT count(i.f1) FROM t3 AS i WHERE i.f1 = 1 UNION ALL SELECT count(i.f1) ORDER BY 1 DESC LIMIT 1) FROM t3 AS i",
        // a query inside the argument of the aggregate
        "SELECT (SELECT count(EXISTS (SELECT 1 WHERE i.f1 = 1)) FROM (SELECT 1 AS y) AS s) FROM t3 AS i",
        "SELECT (SELECT count(1 IN (SELECT i.f1)) FROM (SELECT 1 AS y) AS s) FROM t3 AS i"))
      wanted.put(statement, "0A000");
    // PostgreSQL: one row for each row of t3, the aggregate belongs to the query that has the table
    wanted.put("SELECT (SELECT d.c FROM (SELECT count(i.f1) AS c FROM t3 AS i) AS d) FROM t3 AS i", "2,2");
    wanted.put("SELECT (SELECT d.c FROM (SELECT count(j.f1) AS c FROM t3 AS j) AS d) FROM t3 AS i", "2,2");
    wanted.put("SELECT (SELECT count(s.y IN (SELECT i.f1)) FROM (SELECT 1 AS y) AS s) FROM t3 AS i", "1,1");
    wanted.put("SELECT (SELECT count(i.f1) FROM t3 AS i UNION ALL SELECT 5 ORDER BY 1 LIMIT 1) FROM t3 AS i", "2,2");
    wanted.put("SELECT (SELECT count(i.f1) FROM t3 AS i UNION ALL SELECT i.f1 ORDER BY 1 LIMIT 1) FROM t3 AS i", "1,2");
    wanted.put("SELECT (SELECT i.f1 UNION ALL SELECT count(i.f1) FROM t3 AS i ORDER BY 1 LIMIT 1) FROM t3 AS i ORDER BY 1", "1,2");
    wanted.put("SELECT (SELECT count(i.f1) FROM t3 AS i WHERE i.f1 > 1 UNION ALL SELECT i.f1 ORDER BY 1 LIMIT 1) FROM t3 AS i", "1,1");
    final List<String> different = new ArrayList<>();
    for (final Map.Entry<String, String> entry : wanted.entrySet()) {
      final String got = answer(entry.getKey());
      if (!got.equals(entry.getValue()))
        different.add(entry.getKey() + " -> " + got + ", PostgreSQL " + entry.getValue());
    }
    assertThat(different).isEmpty();
  }

  /** Fork issue #195: the names of the constraints of a table, NOT NULL ones too, are different. */
  @Test
  void twoConstraintsOfOneNameAreRefused() {
    expect("00000", "CREATE TABLE p (id int PRIMARY KEY)");
    expect("42710", "CREATE TABLE a1 (a int CONSTRAINT blah NOT NULL, b int CONSTRAINT blah NOT NULL)",
        "CREATE TABLE a3 (a int CONSTRAINT blah NOT NULL, b int CONSTRAINT blah2 CHECK (b > 0) CONSTRAINT blah NOT NULL)",
        "CREATE TABLE a5 (a int CONSTRAINT blah5 PRIMARY KEY, b int CONSTRAINT blah5 CHECK (b > 0))",
        "CREATE TABLE a6 (a int CONSTRAINT blah6 UNIQUE, b int CONSTRAINT blah6 NOT NULL)",
        "CREATE TABLE a8 (a int CONSTRAINT blah8 REFERENCES p, b int CONSTRAINT blah8 NOT NULL)",
        "CREATE TABLE a9 (a int CONSTRAINT blah9 REFERENCES p, b int CONSTRAINT blah9 UNIQUE)",
        "CREATE TABLE c2 (a int, CONSTRAINT k2 CHECK (a > 0), CONSTRAINT k2 UNIQUE (a))",
        "CREATE TABLE c3 (a int, b int, CONSTRAINT k3 UNIQUE (a), CONSTRAINT k3 FOREIGN KEY (b) REFERENCES p)",
        "CREATE TABLE h3 (a int CONSTRAINT h3x UNIQUE CONSTRAINT h3x NOT NULL)");
    expect("23505", "CREATE TABLE n1 (a int CONSTRAINT n1x NOT NULL, b int CONSTRAINT n1x CHECK (b > 0))",
        "CREATE TABLE n2 (a int CONSTRAINT n2x CHECK (a > 0) CONSTRAINT n2x NOT NULL)",
        "CREATE TABLE n3 (a int CONSTRAINT n3_b_check NOT NULL, b int CHECK (b > 0))");
    expect("00000", "CREATE TABLE b1 (a int CONSTRAINT same NOT NULL CONSTRAINT same NOT NULL)",
        "CREATE TABLE b2 (a int CONSTRAINT b2_pkey NOT NULL, b int PRIMARY KEY)",
        "CREATE TABLE b6 (a int CONSTRAINT n NULL, b int CONSTRAINT n NULL)",
        "CREATE TABLE b7 (a int CONSTRAINT d DEFAULT 1, b int CONSTRAINT d DEFAULT 2)");
  }

  /** Fork issue #195: ALTER TABLE knows the name of a NOT NULL, until the NOT NULL or its column goes. */
  @Test
  void aNameOfANotNullIsTakenWhileItsColumnHasIt() {
    expect("00000", "CREATE TABLE e (a int CONSTRAINT nn NOT NULL, b int CONSTRAINT ee CHECK (b > 0))");
    expect("42710", "ALTER TABLE e ADD COLUMN c int CONSTRAINT ee NOT NULL",
        "ALTER TABLE e ADD COLUMN c int CONSTRAINT nn NOT NULL",
        "ALTER TABLE e ADD COLUMN c int CONSTRAINT x NOT NULL CONSTRAINT x CHECK (c > 0)",
        "ALTER TABLE e ADD CONSTRAINT nn CHECK (b > 0)", "ALTER TABLE e ADD CONSTRAINT nn UNIQUE (b)");
    expect("00000", "ALTER TABLE e ADD COLUMN c int CONSTRAINT y NOT NULL CONSTRAINT y NOT NULL",
        "ALTER TABLE e ADD COLUMN IF NOT EXISTS a int CONSTRAINT other NOT NULL",
        "ALTER TABLE e ADD CONSTRAINT other CHECK (b > 0)", "ALTER TABLE e RENAME COLUMN a TO aa");
    expect("42710", "ALTER TABLE e ADD CONSTRAINT nn CHECK (b > 0)");
    expect("00000", "ALTER TABLE e ALTER COLUMN aa DROP NOT NULL", "ALTER TABLE e ADD CONSTRAINT nn CHECK (b > 0)",
        "ALTER TABLE e DROP COLUMN c", "ALTER TABLE e ADD CONSTRAINT y CHECK (b > 0)");
  }

  // A NOT NULL that names no constraint still has one, "<table>_<column>_not_null", and the name is in the table's namespace
  // (constraints:632, fork issues #620 and #632). The codes are those of a postgres:18 container.
  @Test
  void aDefaultNameOfANotNullIsTaken() {
    expect("00000", "CREATE TABLE notnull_tbl1 (a INTEGER NOT NULL NOT NULL)");
    expect("42710", "ALTER TABLE notnull_tbl1 ADD COLUMN b INT CONSTRAINT notnull_tbl1_a_not_null NOT NULL",
        "ALTER TABLE notnull_tbl1 ADD COLUMN b INT CONSTRAINT notnull_tbl1_a_not_null CHECK (b > 0)");
    // the column was not added: PostgreSQL answers 42703 to the next statement
    expect("42703", "SELECT b FROM notnull_tbl1");

    expect("00000", "CREATE TABLE t2 (a int NOT NULL)");
    expect("42710", "ALTER TABLE t2 ADD COLUMN c int CONSTRAINT t2_a_not_null NOT NULL",
        "ALTER TABLE t2 ADD COLUMN c int CONSTRAINT t2_a_not_null UNIQUE", "ALTER TABLE t2 ADD CONSTRAINT t2_a_not_null CHECK (a > 0)");
    // a column added in one statement takes its default name, and the next statement finds it taken
    expect("00000", "ALTER TABLE t2 ADD COLUMN c int NOT NULL, ADD COLUMN d int");
    expect("42710", "ALTER TABLE t2 ADD COLUMN e int CONSTRAINT t2_c_not_null NOT NULL");
    // a column keeps the name of its NOT NULL when it is renamed: the default name goes with it
    expect("00000", "CREATE TABLE r (a int)", "ALTER TABLE r ALTER COLUMN a SET NOT NULL", "ALTER TABLE r RENAME COLUMN a TO c",
        "ALTER TABLE r ADD CONSTRAINT r_c_not_null CHECK (c > 0)");
    expect("42710", "ALTER TABLE r ADD CONSTRAINT r_a_not_null CHECK (c > 0)");
    // a name that the same statement gives back is free, in either order
    expect("00000", "CREATE TABLE q (a int NOT NULL)", "ALTER TABLE q ALTER COLUMN a DROP NOT NULL,"
        + " ADD COLUMN b int CONSTRAINT q_a_not_null NOT NULL", "CREATE TABLE q2 (a int NOT NULL)",
        "ALTER TABLE q2 ADD COLUMN b int CONSTRAINT q2_a_not_null NOT NULL, ALTER COLUMN a DROP NOT NULL");
    // the name of the column's own default is free when the column is new
    expect("00000", "ALTER TABLE t2 ADD COLUMN f int CONSTRAINT t2_f_not_null NOT NULL");
  }
}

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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.UnknownText;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The types of the arguments of {@code lag}, {@code lead}, {@code nth_value}, {@code ntile}, {@code first_value} and
 * {@code last_value}, and of an aggregate in a frame offset. The expected answers are the ones PostgreSQL 18.7 gave for the same
 * statements on the same tables.
 */
class WindowArgumentTypesTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : List.of(
        "CREATE TABLE w (id int PRIMARY KEY, s smallint, b bigint, n numeric(10,2), r real, f float8, t text, vc varchar(10))",
        "INSERT INTO w VALUES (1,1,1,1.50,1.5,1.5,'a','p'),(2,2,2,2.00,2.5,2.5,'b','q'),(3,1,3,3.00,3.5,3.5,'c','r')",
        "CREATE TABLE x (id int PRIMARY KEY)", "INSERT INTO x VALUES (1),(2)", "CREATE TYPE mood AS ENUM ('sad','ok')",
        "CREATE TABLE e (id int PRIMARY KEY, m mood, j jsonb, js json, ia int[], ta text[])",
        "INSERT INTO e VALUES (1,'sad','[5]','2','{1}','{z}'),(2,'ok','[1]','3','{3}','{y}')"))
      run(sql);
  }

  /** The first column of each row, {@code -} for NULL. */
  private String run(final String sql, final Object... parameters) {
    final List<String> cells = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final Object value = row.getPropertyNames().isEmpty() ? null
            : row.getProperty(row.getPropertyNames().iterator().next());
        cells.add(value == null ? "-" : value.toString());
      }
    }
    return String.join(" ", cells);
  }

  private String over(final String call, final Object... parameters) {
    return run("SELECT " + call + " OVER (ORDER BY id) FROM w ORDER BY id", parameters);
  }

  private String type(final String call, final PgType... parameters) {
    return describe(call, parameters).columns().get(0).typeName();
  }

  private PostgreSQLQueryEngine.Description describe(final String call, final PgType... parameters) {
    return ((PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql")).describeStatement(
        "SELECT " + call + " OVER (ORDER BY id) FROM w", parameters);
  }

  private void fails(final String sqlState, final String statement, final Object... parameters) {
    assertThatThrownBy(() -> run(statement, parameters)).as(statement)
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).as(statement + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  private void refuses(final String sqlState, final String... calls) {
    for (final String call : calls)
      fails(sqlState, "SELECT " + call + " OVER (ORDER BY id) FROM w");
  }

  @Test
  void theNumberParametersAreIntegers() {
    refuses("42883", "lag(id, 1::bigint)", "lag(id, 1::numeric)", "lag(id, 1.5)", "lead(id, b)", "lead(id, NULL::bigint)",
        "lag(id, t)", "lag(id, true)", "lag(id, 1::bigint, 0)", "lag('x', 1::bigint)", "nth_value(id, 1::bigint)",
        "nth_value(id, b)", "nth_value('a', 1::bigint)", "ntile(1::bigint)", "ntile(b)", "ntile(n)", "ntile(t)", "ntile(1.5)");
    assertThatThrownBy(() -> over("ntile(b)")).hasMessageStartingWith("function ntile(bigint) does not exist");
    assertThat(over("lag(id, s)")).isEqualTo("- - 2");
    assertThat(over("lead(id, 1::smallint)")).isEqualTo("2 3 -");
    assertThat(over("ntile(s)")).isEqualTo("1 1 1");
  }

  @Test
  void anUntypedLiteralIsReadAsAnInteger() {
    assertThat(over("lag(id, '1')")).isEqualTo("- 1 2");
    assertThat(over("lag(id, ' 2 ')")).isEqualTo("- - 1");
    assertThat(over("lead(id, '1')")).isEqualTo("2 3 -");
    assertThat(over("nth_value(id, '1')")).isEqualTo("1 1 1");
    assertThat(over("ntile(' 2 ')")).isEqualTo("1 1 2");
    assertThat(over("lag(id, NULL)")).isEqualTo("- - -");
    assertThat(over("ntile(NULL)")).isEqualTo("- - -");
    refuses("22P02", "lag(id, 'x')", "lead(id, '1.5')", "nth_value(id, 'x')", "ntile('x')", "lag(id, 'x', 'y')");
    refuses("22003", "lag(id, '99999999999')", "nth_value(id, '99999999999')", "ntile('99999999999')");
    // the literal is read when the statement is, rows or none
    fails("22P02", "SELECT ntile('x') OVER (ORDER BY id) FROM w WHERE false");
    refuses("22014", "ntile('0')");
    refuses("22016", "nth_value(id, '0')");
  }

  @Test
  void aBoundParameterHasItsType() {
    for (final String call : List.of("lag(id, $1)", "lead(id, $1)", "nth_value(id, $1)", "ntile($1)")) {
      final String statement = "SELECT " + call + " OVER (ORDER BY id) FROM w ORDER BY id";
      final String expected = call.startsWith("lag") ? "- 1 2" : call.startsWith("lead") ? "2 3 -" : "1 1 1";
      for (final Object one : new Object[] { (short) 1, 1, new UnknownText("1") })
        assertThat(run(statement, one)).as(call).isEqualTo(expected);
      for (final Object one : new Object[] { 1L, BigDecimal.ONE, "1" })
        fails("42883", statement, one);
      fails("22P02", statement, new UnknownText("x"));
      assertThat(describe(call, PgType.UNKNOWN).parameterTypes()).as(call).containsExactly(PgType.INT4);
      assertThat(describe(call, PgType.INT2).parameterTypes()).as(call).containsExactly(PgType.INT2);
    }
    assertThat(over("lag(id, 1, $1)", new UnknownText("7"))).isEqualTo("7 1 2");
    assertThat(over("lag(id, 1, $1)", 7L)).isEqualTo("7 1 2");
    assertThat(type("lag(id, 1, $1)", PgType.INT8)).isEqualTo("int8");
    fails("22P02", "SELECT lag(id, 1, $1) OVER (ORDER BY id) FROM w", new UnknownText("x"));
    fails("42883", "SELECT lag(id, 1, $1) OVER (ORDER BY id) FROM w", "7");
    fails("42804", "SELECT lag($1) OVER (ORDER BY id) FROM w", new UnknownText("a"));
    assertThat(describe("lag($1, 1, 0)", PgType.UNKNOWN).parameterTypes()).containsExactly(PgType.INT4);
    for (final String call : List.of("lag(m, 1, $1)", "lag($1, 1, m)")) {
      final PostgreSQLQueryEngine.Description described = ((PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine(
          "postgresql")).describeStatement("SELECT " + call + " OVER (ORDER BY id) FROM e", PgType.UNKNOWN);
      assertThat(described.parameterTypes()).as(call).containsExactly(PgType.ENUM);
      assertThat(described.columns().get(0).typeName()).as(call).isEqualTo("mood");
    }
  }

  /** The type that the client declared for it does not arrive with the value. */
  @Test
  void aBoundNull() {
    for (final String call : List.of("lag($1)", "lead($1)", "first_value($1)", "last_value($1)", "nth_value($1, 1)", "lag(id, $1)",
        "nth_value(id, $1)", "ntile($1)", "lag($1, 1, NULL)"))
      assertThat(over(call, new Object[] { null })).as(call).isEqualTo("- - -");
    assertThat(over("lag(id, 1, $1)", new Object[] { null })).isEqualTo("- 1 2");
    assertThat(over("lag($1, 1, 7)", new Object[] { null })).isEqualTo("7 - -");
  }

  /** The value and the default are {@code anycompatible}: both take the common type, which is the type of the result. */
  @Test
  void theDefaultAndTheValueShareAType() {
    assertThat(over("lag(id, 1, 0)")).isEqualTo("0 1 2");
    assertThat(over("lag(id, 1, 1.5)")).isEqualTo("1.5 1 2");
    assertThat(type("lag(id, 1, 1.5)")).isEqualTo("numeric");
    assertThat(over("lead(id, 1, b)")).isEqualTo("2 3 3");
    assertThat(type("lead(id, 1, b)")).isEqualTo("int8");
    assertThat(type("lag(s, 1, 0)")).isEqualTo("int4");
    assertThat(over("lag(id, 1, n)")).isEqualTo("1.50 1 2");
    assertThat(over("lag(n, 1, f)")).isEqualTo("1.5 1.5 2.0");
    assertThat(type("lag(r, 1, n)")).isEqualTo("float4");
    assertThat(over("lag(id, 1, '7')")).isEqualTo("7 1 2");
    assertThat(over("lag(id, '1', '9')")).isEqualTo("9 1 2");
    assertThat(over("lag(t, 1, vc)")).isEqualTo("p a b");
    assertThat(type("lag(t, 1, vc)")).isEqualTo("text");
    assertThat(type("lag(vc, 1, t)")).isEqualTo("varchar");
    assertThat(over("lag(NULL, 1, 2)")).isEqualTo("2 - -");
    assertThat(type("lag(NULL, 1, 2)")).isEqualTo("int4");
    assertThat(over("lag('1', 1, id)")).isEqualTo("1 1 1");
    assertThat(over("lead('x', 1, 'y')")).isEqualTo("x x y");
    assertThat(type("lag(NULL, 1, '2')")).isEqualTo("text");
    assertThat(over("lag(id, 1, NULL)")).isEqualTo("- 1 2");
    assertThat(type("lag(id, 1, NULL::bigint)")).isEqualTo("int8");
    refuses("22P02", "lag(id, 1, 'x')", "lag(id, 1, '1.5')");
    refuses("22003", "lag(s, 1, '40000')");
    refuses("42883", "lag(id, 1, t)", "lag(t, 1, 1)", "lag(id, 1, true)", "lag(id, 1, NULL::text)", "lag(t, 'x', 1)");
  }

  @Test
  void theDefaultOfOtherTypes() {
    final String from = " OVER (ORDER BY id) FROM e ORDER BY id";
    assertThat(run("SELECT lag(m, 1, 'ok')" + from)).isEqualTo("ok sad");
    assertThat(run("SELECT (lag(ia, 1, '{9}') OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo("{9} {1}");
    fails("22P02", "SELECT lag(m, 1, 'nope')" + from);
    // two arrays of numbers: the elements take the wider type, whichever array has it
    assertThat(run("SELECT (lag(ia, 1, ARRAY[2]::bigint[]) OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo("{2} {1}");
    assertThat(run("SELECT (lag(ARRAY[id]::bigint[], 1, ia) OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo("{1} {1}");
    assertThat(run("SELECT (lag(ia, 1, ARRAY[1.5]) OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo("{1.5} {1}");
    try (final ResultSet resultSet = database.query("postgresql", "SELECT lag(ia, 1, ARRAY[2]::bigint[]) OVER (ORDER BY id) AS l FROM e")) {
      while (resultSet.hasNext())
        assertThat(resultSet.next().<List<Object>>getProperty("l")).hasOnlyElementsOfType(Long.class);
    }
    for (final String call : List.of("lag(m, 1, 'ok'::text)", "lag(j, 1, js)", "lag(ia, 1, ta)", "lag(ia, 1, 1)"))
      fails("42883", "SELECT " + call + from);
    assertThatThrownBy(() -> run("SELECT lag(m, 1, 'ok'::text)" + from))
        .hasMessageStartingWith("function lag(mood, integer, text) does not exist");
    assertThatThrownBy(() -> run("SELECT lag(ia, 1, ta)" + from)).hasMessageStartingWith(
        "function lag(integer[], integer, text[]) does not exist");
    // two arrays of dates and times take the wider type too
    final String dates = "ARRAY['2026-01-01'::date]";
    final String times = "ARRAY['2026-02-03 04:05:06'::timestamp]";
    assertThat(run("SELECT (lag(" + dates + ", 1, " + times + ") OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo(
        "{\"2026-02-03 04:05:06\"} {\"2026-01-01 00:00:00\"}");
    assertThat(run("SELECT (lag(" + times + ", 1, " + dates + ") OVER (ORDER BY id))::text FROM e ORDER BY id")).isEqualTo(
        "{\"2026-01-01 00:00:00\"} {\"2026-02-03 04:05:06\"}");
  }

  /** The first literal that cannot be read is the one that the error names. */
  @Test
  void literalsAreReadInTheOrderOfTheArguments() {
    assertThatThrownBy(() -> over("lag(id, 'x', 'y')")).hasMessageContaining("\"x\"");
    assertThatThrownBy(() -> over("lag('v', 'x', 1)")).hasMessageContaining("\"v\"");
    assertThatThrownBy(() -> over("lag(id, 1, 'y')")).hasMessageContaining("\"y\"");
  }

  /** {@code anyelement}: a value with no type gives the function none. */
  @Test
  void aValueWithNoTypeAlone() {
    refuses("42804", "lag('x')", "lead(NULL)", "lag('x', 'y')", "nth_value('a', 1)", "first_value('a')", "last_value(NULL)");
    assertThat(run("SELECT lag(a) OVER () FROM (SELECT 'z' AS a) q")).isEqualTo("-");
  }

  @Test
  void wrongArgumentCounts() {
    refuses("42883", "lag()", "lag(id, 1, 0, 1)", "lead()", "nth_value(id)", "nth_value(id, 1, 2)", "ntile()", "ntile(1, 2)",
        "first_value(1, 2)");
  }

  /** An aggregate over columns of the window's query is that query's aggregate, which a frame offset may not hold. */
  @Test
  void anAggregateInAFrameOffset() {
    for (final String mode : List.of("ROWS", "RANGE", "GROUPS"))
      assertThatThrownBy(() -> frame("(SELECT max(w.id) FROM x)", mode)).hasMessageStartingWith(
          "aggregate functions are not allowed in window " + mode);
    for (final String offset : List.of("(SELECT count(w.id) FROM x)", "(SELECT max(w.id) FROM x WHERE x.id = 1)",
        "(SELECT (SELECT max(w.id) FROM x) FROM x LIMIT 1)", "(SELECT max(w.id) + max(x.id) FROM x)", "max(w.id)"))
      fails("42803", statement(offset, "ROWS"));
    for (final String offset : List.of("w.id", "(SELECT w.id FROM x LIMIT 1)", "(SELECT max(w.id + x.id) FROM x)",
        "(SELECT max(x.id) FROM x WHERE x.id = w.id)", "(SELECT max(1) FROM x WHERE w.id > 0)"))
      fails("42P10", statement(offset, "ROWS"));
    assertThat(frame("(SELECT max(x.id) FROM x)", "ROWS")).isEqualTo("1 2 3");
    // the start of the frame is settled before the end is read
    for (final String end : List.of("nosuch", "(SELECT max(w.id) FROM x)", "(SELECT nosuch FROM x)"))
      fails("42P10", between("id", end));
    fails("42803", between("(SELECT max(w.id) FROM x)", "nosuch"));
    fails("42803", between("1", "(SELECT max(w.id) FROM x)"));
    fails("42P10", between("1", "id"));
  }

  private static String between(final String start, final String end) {
    return "SELECT count(*) OVER (ORDER BY id ROWS BETWEEN " + start + " PRECEDING AND " + end + " FOLLOWING) FROM w";
  }

  private static String statement(final String offset, final String mode) {
    return "SELECT count(*) OVER (ORDER BY id " + mode + " BETWEEN " + offset + " PRECEDING AND CURRENT ROW) FROM w";
  }

  private String frame(final String offset, final String mode) {
    return run(statement(offset, mode));
  }
}

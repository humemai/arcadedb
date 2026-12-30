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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.CheckExpression;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Arrays of the labels of an enum type for a caller outside the PostgreSQL protocol (fork issue #999). The comparison with
 * PostgreSQL 18 is {@code PostgreSQLEnumArrayValueTest} of the {@code postgresw} module.
 */
class EnumArrayEmbeddedTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Object> column(final String statement) {
    final List<Object> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", statement)) {
      while (rows.hasNext())
        out.add(rows.next().getProperty("a"));
    }
    return out;
  }

  private void fails(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).as(statement + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  @Test
  void theLabelsAreStringsAndAnArrayOfThemIsStoredAsText() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(column("SELECT '{sad,ok}'::mood[] AS a")).containsExactly(List.of("sad", "ok"));
    command("CREATE TABLE c (id int PRIMARY KEY, a char(20))");
    command("INSERT INTO c VALUES (1, '{sad,ok}'::mood[])");
    assertThat(column("SELECT rtrim(a) AS a FROM c")).containsExactly("{sad,ok}");
  }

  @Test
  void aSubscriptKeepsTheEnumTypeAndItsDeclaredOrder() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(column("SELECT ('{sad,ok}'::mood[])[1] < ('{sad,ok}'::mood[])[2] AS a")).containsExactly(true);
    assertThat(column("SELECT pg_typeof(('{sad}'::mood[])[2])::text AS a")).containsExactly("mood");
    assertThat(column("SELECT ('{NULL,ok}'::mood[])[1] AS a")).containsOnlyNulls();
    assertThat(column("SELECT ('{sad,ok}'::mood[])[2] AS a")).containsExactly("ok");
    fails("SELECT ('{sad}'::mood[])[1] = 'missing'", "22P02");
  }

  @Test
  void aSubscriptOfASliceOrASetResultStillReadsALabel() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(column("SELECT (('{sad,ok}'::mood[])[1:2])[1]::text AS a")).containsExactly("sad");
    assertThat(column("SELECT vals[1]::text AS a FROM (SELECT '{sad}'::mood[] AS vals UNION ALL SELECT '{ok}') s"))
        .containsExactlyInAnyOrder("sad", "ok");
    assertThat(column("SELECT ('{sad,ok}'::mood[])[1:1] AS a UNION SELECT '{sad}'")).containsExactly(List.of("sad"));
    assertThat(column("SELECT 'ok' = ANY(v) AS a FROM (SELECT ARRAY[('{sad}'::mood[])[1]] AS v UNION ALL SELECT '{ok}') s"))
        .containsExactlyInAnyOrder(false, true);
    assertThat(column("SELECT array_agg(('{sad,ok}'::mood[])[1:2]) AS a")).containsExactly(List.of(List.of("sad", "ok")));
    assertThat(column("SELECT pg_typeof(ARRAY[ARRAY['sad'::mood]])::text AS a")).containsExactly("mood[]");
    assertThat(column("SELECT 'sad' = ANY(ARRAY['{sad,ok}'::mood[]]) AS a")).containsExactly(true);
    assertThat(column("SELECT 'ok' <> ALL(ARRAY[ARRAY['sad'::mood], ARRAY['ok'::mood]]) AS a")).containsExactly(false);
    assertThat(column("SELECT 'ok' = ANY(ARRAY['{sad,NULL}'::mood[]]) AS a")).containsOnlyNulls();
    assertThat(column("SELECT unnest(ARRAY['{ok}'::mood[], '{sad}'::mood[]]) AS a ORDER BY 1")).containsExactly("sad", "ok");
    assertThat(column("SELECT to_jsonb(('{sad}'::mood[])[1]) AS a")).containsExactly("sad");
    assertThat(column("SELECT json_build_array(('{sad}'::mood[])[1]) AS a")).containsExactly("[\"sad\"]");
  }

  @Test
  void labelsWorkInArrayExpressions() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TYPE colour AS ENUM ('red')");
    final String item = "('{ok}'::mood[])[1]";
    assertThat(column("SELECT array_position('{sad,ok}'::mood[], " + item + ") AS a")).containsExactly(2);
    assertThat(column("SELECT " + item + " = ANY(COALESCE('{ok}'::mood[], '{}')) AS a")).containsExactly(true);
    assertThat(column("SELECT ('{sad}'::mood[] || '{ok}'::mood[]) || " + item + " AS a"))
        .containsExactly(List.of("sad", "ok", "ok"));
    for (final String array : List.of("ARRAY[" + item + "]", "array_agg(" + item + ")", "ARRAY(SELECT " + item + ")",
        "array_append('{}'::mood[], " + item + ")", "array_prepend(" + item + ", '{}'::mood[])",
        "array_remove('{sad,ok}'::mood[], 'sad')", "'{}'::mood[] || " + item, item + " || '{}'::mood[]")) {
      assertThat(column("SELECT " + array + " AS a")).as(array).containsExactly(List.of("ok"));
      assertThat(column("SELECT pg_typeof(" + array + ")::text AS a")).as(array).containsExactly("mood[]");
    }
    fails("SELECT array_append('{red}'::colour[], " + item + ")", "42883");
    assertThatThrownBy(() -> command("SELECT array_append('{red}'::colour[], " + item + ")"))
        .hasMessageContaining("array_append(colour[], mood)");
    assertThatThrownBy(() -> command("SELECT ARRAY['sad']::text[] @> ARRAY['sad'::mood]"))
        .hasMessageContaining("text[] @> mood[]");
    assertThatThrownBy(() -> command("SELECT '{sad}'::text[] || 'sad'::mood"))
        .hasMessageContaining("text[] || mood");
    fails("SELECT '{red}'::colour[] || " + item, "42883");
  }

  @Test
  void enumOperatorsKeepTheTypeAndArrayFunctionsReadTheShape() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TYPE colour AS ENUM ('sad')");
    final String a = "ARRAY[ARRAY['sad'::mood, 'ok'::mood]]";
    assertThat(column("SELECT cardinality(" + a + ") AS a")).containsExactly(2);
    assertThat(column("SELECT array_ndims(" + a + ") AS a")).containsExactly(2);
    assertThat(column("SELECT array_dims(" + a + ") AS a")).containsExactly("[1:1][1:2]");
    assertThat(column("SELECT array_length(" + a + ", 2) AS a")).containsExactly(2);
    assertThat(column("SELECT array_to_string(" + a + ", ',') AS a")).containsExactly("sad,ok");
    assertThat(column("SELECT " + a + " @> '{ok}' AS a")).containsExactly(true);
    assertThat(column("SELECT " + a + " = ARRAY['{sad,ok}'::mood[]] AS a")).containsExactly(true);
    assertThat(column("SELECT " + a + " < ARRAY['{sad}'::mood[], '{ok}'::mood[]] AS a")).containsExactly(true);
    assertThat(column("SELECT " + a + " > '{sad,ok}'::mood[] AS a")).containsExactly(true);
    assertThat(column("SELECT ARRAY['{sad,NULL}'::mood[]] < ARRAY['{ok,sad}'::mood[]] AS a")).containsExactly(true);
    fails("SELECT ARRAY['sad'::mood] && '{typo}'", "22P02");
    fails("SELECT ARRAY['sad'::mood] && ARRAY['sad'::colour]", "42883");
    fails("SELECT ARRAY['sad'::mood] @> ARRAY['sad']::text[]", "42883");
    fails("SELECT '{}'::jsonb ?| ARRAY['sad'::mood]", "42883");
    assertThatThrownBy(() -> command("SELECT '{}'::jsonb ?& '{sad}'::mood[]")).hasMessageContaining("jsonb ?& mood[]");
  }

  @Test
  void boundArraysAndSetsKeepAnyDeclaredElementType() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    final String query = "SELECT '{sad}'::mood[] @> $1 AS contained";
    for (final Object input : List.of(new Object[0], Set.of(), new Object[] { null }, java.util.Collections.singleton(null))) {
      try (final ResultSet rows = database.query("postgresql", query, input)) {
        final boolean empty = input instanceof Object[] array ? array.length == 0 : ((Set<?>) input).isEmpty();
        assertThat((Object) rows.next().getProperty("contained")).isEqualTo(empty);
      }
    }
    for (final Object typed : List.of(new String[0], new String[] { null }, new Integer[0]))
      assertThatThrownBy(() -> {
        try (final ResultSet rows = database.query("postgresql", query, typed)) {
          rows.next();
        }
      }).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, error -> assertThat(error.getSqlState()).isEqualTo("42883"));
  }

  @Test
  void anEmptyOrAllNullListTakesTheEnumArrayTypeFromTheOtherOperand() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    final String query = "SELECT '{sad}'::mood[] @> $1 AS contains_list, $1 <@ '{sad}'::mood[] AS contained, "
        + "'{sad}'::mood[] && $1 AS overlaps_list, ('{sad}'::mood[])[1] = ANY($1) AS any_list, "
        + "('{sad}'::mood[])[1] <> ALL($1) AS all_list";
    for (final List<?> list : List.of(List.of(), java.util.Collections.singletonList(null))) {
      try (final ResultSet rows = database.query("postgresql", query, list)) {
        final var row = rows.next();
        assertThat((Object) row.getProperty("contains_list")).isEqualTo(list.isEmpty());
        assertThat((Object) row.getProperty("contained")).isEqualTo(list.isEmpty());
        assertThat((Object) row.getProperty("overlaps_list")).isEqualTo(false);
        assertThat((Object) row.getProperty("any_list")).isEqualTo(list.isEmpty() ? false : null);
        assertThat((Object) row.getProperty("all_list")).isEqualTo(list.isEmpty() ? true : null);
      }
      for (final String branch : List.of("COALESCE(a, '{sad}'::mood[])", "CASE WHEN a IS NULL THEN '{sad}'::mood[] ELSE a END")) {
        try (final ResultSet rows = database.query("postgresql",
            "SELECT " + branch + " AS labels FROM (SELECT $1 AS a) s", list)) {
          assertThat((Object) rows.next().getProperty("labels")).as(branch).isEqualTo(list);
        }
      }
    }
    assertThatThrownBy(() -> command("SELECT '{sad}'::mood[] && '{}'::text[]"))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, error -> assertThat(error.getSqlState()).isEqualTo("42883"));
  }

  @Test
  void setOperationsConvertUntypedListsToTheDeclaredEnumArray() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    final String source = "(SELECT $1 AS a UNION ALL SELECT '{ok}'::mood[]) q";
    for (final String query : List.of(
        "SELECT v @> '{ok}' AS hit FROM (SELECT '{sad}'::mood[] AS v UNION ALL SELECT a FROM " + source + ") s",
        "WITH RECURSIVE t(v) AS (SELECT '{sad}'::mood[] UNION SELECT q.a FROM t, " + source + ") SELECT v @> '{ok}' AS hit FROM t")) {
      try (final ResultSet rows = database.query("postgresql", query, List.of())) {
        final List<Boolean> hits = new ArrayList<>();
        while (rows.hasNext())
          hits.add(rows.next().getProperty("hit"));
        assertThat(hits).as(query).containsExactlyInAnyOrder(false, false, true);
      }
    }
  }

  @Test
  void describeKeepsTheEnumNameWhenAnArrayFunctionTypesARepeatedParameter() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String query : List.of(
        "SELECT array_position('{sad,ok}'::mood[], $1) = 1 AND ('{sad,ok}'::mood[])[1] = $1",
        "SELECT array_position('{sad,ok}'::mood[], $1), $1 = 'ok'",
        "SELECT ('{sad,ok}'::mood[])[1] = $1 AND array_position('{sad,ok}'::mood[], $1) = 1")) {
      final var description = engine.describeStatement(query);
      assertThat(description.parameterTypes()).as(query).containsExactly(PgType.ENUM);
      assertThat(description.parameterTypeNames()).as(query).containsExactly("mood");
    }
  }

  @Test
  void explicitlyCastEmbeddedTextParametersToTheArrayElementType() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    try (final ResultSet rows = database.query("postgresql",
        "SELECT ('{sad}'::mood[])[1] = $1::mood AS same_label, '{sad}'::mood[] @> $2::mood[] AS has_labels", "sad", List.of("sad"))) {
      final var row = rows.next();
      assertThat((Object) row.getProperty("same_label")).isEqualTo(true);
      assertThat((Object) row.getProperty("has_labels")).isEqualTo(true);
    }
  }

  @Test
  void aParameterWithoutAnEnumNameCannotTypeAnArrayLiteral() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String query : List.of("SELECT ARRAY[$1] || '{ok}'", "SELECT '{ok}' || ARRAY[$1]",
        "WITH RECURSIVE t(a) AS (SELECT ARRAY[$1] UNION ALL SELECT '{ok}' FROM t WHERE false) SELECT * FROM t"))
      assertThatThrownBy(() -> engine.describeStatement(query, PgType.ENUM)).as(query)
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, error -> assertThat(error.getSqlState()).isEqualTo("0A000"));
  }

  @Test
  void patternsRequireTextButAStoredSliceStillMatchesLabels() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (name text, m mood)");
    final String slice = "('{sad,ok}'::mood[])[1:1]";
    fails("SELECT 'sad' LIKE ANY (" + slice + ")", "42883");
    fails("SELECT 'sad' ILIKE ALL ('{sad}'::mood[] || '{ok}'::mood[])", "42883");
    fails("SELECT name LIKE ANY (ARRAY[m]) FROM t", "42883");
    assertThat(column("SELECT 'sad' LIKE ANY ((" + slice + ")::text[]) AS a")).containsExactly(true);
    final var table = database.getSchema().getType("t");
    final CheckExpression old = CheckExpression.of(table, table, "name LIKE ANY (" + slice + ")");
    final CheckExpression wrapped = CheckExpression.of(table, table, "name LIKE ANY (COALESCE(" + slice + ", '{}'))");
    assertThat(wrapped.isViolatedBy(database.newVertex("t").set("name", "sad"))).isFalse();
    assertThat(wrapped.isViolatedBy(database.newVertex("t").set("name", "ok"))).isTrue();
    final CheckExpression fallback = CheckExpression.of(table, table, "name = ANY(COALESCE('{sad}'::mood[], '{}'))");
    assertThat(fallback.isViolatedBy(database.newVertex("t").set("name", "sad"))).isFalse();
    assertThat(fallback.isViolatedBy(database.newVertex("t").set("name", "ok"))).isTrue();
    assertThat(old.isViolatedBy(database.newVertex("t").set("name", "sad"))).isFalse();
    assertThat(old.isViolatedBy(database.newVertex("t").set("name", "ok"))).isTrue();
  }

  @Test
  void anUpsertCanRepeatTheExactPredicateOfAnOlderPartialIndex() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (k int, name text)");
    final String predicate = "name <> ('{sad}'::mood[])[1]";
    fails("CREATE UNIQUE INDEX bad ON t (k) WHERE " + predicate, "42883");
    database.getSchema().buildTypeIndex("t", new String[] { "k" }).withCondition(predicate)
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName("old_partial").create();
    final String insert = "INSERT INTO t (k, name) VALUES (1, 'ok') ON CONFLICT (k) WHERE " + predicate;
    final String upsert = insert + " DO UPDATE SET name = 'x'";
    command(upsert);
    command(upsert);
    assertThat(column("SELECT name AS a FROM t")).containsExactly("x");
    fails(insert + " AND k > 0 DO NOTHING", "42883");
  }

  @Test
  void readingAnOldArrayExpressionKeepsItsAssignmentAndJsonSemantics() {
    command("CREATE TABLE arrays (tags text[], nums int[])");
    final var arrays = database.getSchema().getType("arrays");
    final CheckExpression generated = CheckExpression.ofColumn(arrays, arrays, new GeneratedColumn("nums", "tags"));
    assertThat(generated.valueFor(database.newVertex("arrays").set("tags", List.of("1", "2")))).isEqualTo(new int[] { 1, 2 });
    final var mixed = database.getSchema().createVertexType("mixed");
    mixed.createProperty("items", Type.LIST);
    final CheckExpression check = CheckExpression.of(mixed, mixed, "jsonb_typeof(to_jsonb(items) -> 0) = 'number'");
    assertThat(check.isViolatedBy(database.newVertex("mixed").set("items", List.of(1)))).isFalse();
    assertThat(check.isViolatedBy(database.newVertex("mixed").set("items", List.of("1")))).isTrue();
  }

  @Test
  void storedArrayPredicatesAndJsonPathsCanStillReadLabelsAsText() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (tags text[], b boolean, label text)");
    final var table = database.getSchema().getType("t");
    final var sad = database.newVertex("t").set("tags", List.of("sad"));
    final var other = database.newVertex("t").set("tags", List.of("other"));
    for (final String branch : List.of("COALESCE(tags, '{sad}'::mood[])",
        "CASE WHEN tags IS NULL THEN '{sad}'::mood[] ELSE tags END")) {
      final String check = "'sad' = ANY (" + branch + ")";
      final CheckExpression stored = CheckExpression.of(table, table, check);
      assertThat(stored.isViolatedBy(sad)).isFalse();
      assertThat(stored.isViolatedBy(other)).isTrue();
      assertThat(stored.isViolatedBy(database.newVertex("t"))).isFalse();
      fails("SELECT " + check + " FROM t", "42804");
    }
    final CheckExpression allowed = CheckExpression.of(table, table, "tags <@ '{sad,ok}'::mood[]");
    final CheckExpression nested = CheckExpression.of(table, table, "ARRAY['{sad}'::mood[]] = ARRAY['{sad}'::mood[]]");
    assertThat(nested.isViolatedBy(sad)).isFalse();
    final String slice = " AND ('{sad,ok}'::mood[])[1:1] = '{sad}'::mood[]";
    assertThatThrownBy(() -> CheckExpression.of(table, table, "upper(('{sad}'::mood[])[1]) = 'SAD'" + slice))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, error -> assertThat(error.getSqlState()).isEqualTo("0A000"));
    assertThat(CheckExpression.of(table, table, "upper(('{sad}'::mood[])[1]::text) = 'SAD'" + slice).isViolatedBy(sad)).isFalse();
    assertThat(allowed.isViolatedBy(sad)).isFalse();
    assertThat(allowed.isViolatedBy(other)).isTrue();
    final CheckExpression generated = CheckExpression.ofColumn(table, table,
        new GeneratedColumn("b", "tags && '{sad}'::mood[]"));
    assertThat(generated.valueFor(sad)).isEqualTo(true);
    assertThat(generated.valueFor(other)).isEqualTo(false);
    assertThat(CheckExpression.of(table, table, "NOT ('{sad}'::mood[] && '{typo}')").isViolatedBy(sad)).isFalse();
    final String data = "'{\"sad\":1}'::jsonb";
    assertThat(CheckExpression.of(table, table, data + " ?| '{sad,ok}'::mood[]").isViolatedBy(sad)).isFalse();
    assertThat(CheckExpression.of(table, table, data + " ?| '{ok}'::mood[]").isViolatedBy(sad)).isTrue();
    final CheckExpression path = CheckExpression.ofColumn(table, table,
        new GeneratedColumn("label", data + " #>> '{sad}'::mood[]"));
    assertThat(path.valueFor(sad)).isEqualTo("1");
    fails("SELECT tags <@ '{sad,ok}'::mood[] FROM t", "42883");
    fails("SELECT " + data + " #>> '{sad}'::mood[]", "42883");
  }

  @Test
  void aStoredCheckThatReadTheLabelAsTextCanStillBeEnforced() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (name text, m mood, b boolean)");
    final var table = database.getSchema().getType("t");
    final CheckExpression old = CheckExpression.of(table, table, "name <> ('{sad}'::mood[])[1]");
    assertThat(old.isViolatedBy(database.newVertex("t").set("name", "sad"))).isTrue();
    assertThat(old.isViolatedBy(database.newVertex("t").set("name", "ok"))).isFalse();
    final CheckExpression mixed = CheckExpression.of(table, table, "m >= 'ok' AND name <> ('{sad}'::mood[])[1]");
    assertThat(mixed.isViolatedBy(database.newVertex("t").set("name", "ok").set("m", "sad"))).isTrue();
    final CheckExpression joined = CheckExpression.of(table, table, "name = ANY('{sad}'::mood[] || '{ok}'::mood[])");
    assertThat(joined.isViolatedBy(database.newVertex("t").set("name", "ok"))).isFalse();
    assertThat(joined.isViolatedBy(database.newVertex("t").set("name", "other"))).isTrue();
    final CheckExpression generated = CheckExpression.ofColumn(table, table,
        new GeneratedColumn("name", "upper(('{sad,ok}'::mood[])[1])"));
    assertThat(generated.valueFor(database.newVertex("t"))).isEqualTo("SAD");
    final CheckExpression generatedArray = CheckExpression.ofColumn(table, table,
        new GeneratedColumn("b", "name = ANY (CAST('{sad}' AS mood ARRAY) || CAST('{ok}' AS mood ARRAY))"));
    assertThat(generatedArray.valueFor(database.newVertex("t").set("name", "ok"))).isEqualTo(true);
    assertThat(generatedArray.valueFor(database.newVertex("t").set("name", "other"))).isEqualTo(false);
  }

  @Test
  void anEnumArrayIsToldFromOtherArraysByItsType() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TYPE color AS ENUM ('red')");
    assertThat(column("SELECT pg_typeof('{sad}'::mood[])::text AS a")).containsExactly("mood[]");
    fails("SELECT '{sad}'::mood[] UNION SELECT '{red}'::color[]", "42846");
    fails("SELECT '{sad}'::mood[] UNION SELECT '{1}'::int4[]", "42846");
    assertThat(column("SELECT '{sad}'::mood[] = '{sad}'::mood[] AS a")).containsExactly(true);
    assertThat(column("SELECT '{sad}'::mood[] < '{ok}'::mood[] AS a")).containsExactly(true);
    assertThat(column("SELECT array_remove('{sad,ok}'::mood[], 'sad') = '{ok}' AS a")).containsExactly(true);
    fails("SELECT '{sad}'::mood[] = '{red}'::color[]", "42883");
    fails("SELECT '{sad}'::mood[] = '{missing}'", "22P02");
    // two arrays of which one is of enum labels are of one type, or they are not put together
    fails("SELECT CASE WHEN true THEN '{sad}'::mood[] ELSE '{red}'::color[] END", "42804");
    fails("SELECT COALESCE('{sad}'::mood[], '{x}'::text[])", "42804");
    fails("SELECT '{sad}'::mood[] || '{red}'::color[]", "42883");
    assertThatThrownBy(() -> command("SELECT array_cat('{sad}'::mood[], '{x}'::text[])"))
        .hasMessageContaining("function array_cat");
    assertThat(column("SELECT '{sad}'::mood[] || '{ok}'::mood[] AS a")).containsExactly(List.of("sad", "ok"));
    assertThatThrownBy(() -> command("CREATE TABLE copied AS SELECT '{sad}'::mood[] AS a"))
        .hasMessageContaining("A column of type mood[] is not supported");
    // the arrays of the other types are compared as before
    command("CREATE TABLE t (a text[], b int4[])");
    command("INSERT INTO t VALUES ('{y}', '{1}')");
    assertThat(column("SELECT (a <> '{x}' AND b < '{9}') AS a FROM t")).containsExactly(true);
  }
}

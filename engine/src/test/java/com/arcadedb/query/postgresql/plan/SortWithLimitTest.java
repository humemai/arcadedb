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
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ORDER BY} with a {@code LIMIT} keeps only the rows that can be in the answer (fork issue #698): the answer is the one of
 * the whole sort, with tied rows in the order of the input, and the rows that are dropped do not count against the memory cap.
 */
class SortWithLimitTest extends TestHelper {
  private static final int ROWS = 1000;

  @Override
  protected void beginTest() {
    command("CREATE TABLE s (id int PRIMARY KEY, k int, t text)");
    final Random random = new Random(698);
    final StringBuilder insert = new StringBuilder("INSERT INTO s VALUES ");
    for (int i = 0; i < ROWS; i++)
      insert.append(i == 0 ? "" : ", ").append('(').append(i).append(", ").append(random.nextInt(10) == 0 ? "NULL" : random.nextInt(20))
          .append(", 'x").append(random.nextInt(50)).append("')");
    command(insert.toString());
  }

  private void command(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final StringBuilder text = new StringBuilder();
        for (final String name : row.getPropertyNames())
          text.append((Object) row.getProperty(name)).append('|');
        rows.add(text.toString());
      }
    }
    return rows;
  }

  @Test
  void theAnswerIsTheFirstPartOfTheWholeSort() {
    for (final String query : List.of("SELECT id, k FROM s ORDER BY k", "SELECT id, k FROM s ORDER BY k DESC",
        "SELECT id FROM s ORDER BY k NULLS FIRST, t DESC", "SELECT id FROM s ORDER BY id DESC", "SELECT id FROM s ORDER BY id",
        "SELECT DISTINCT k, t FROM s ORDER BY t, k", "SELECT DISTINCT ON (k) k, id FROM s ORDER BY k, t",
        "SELECT k, count(*) FROM s GROUP BY k ORDER BY count(*) DESC, k",
        "SELECT id, row_number() OVER (ORDER BY id) FROM s ORDER BY k")) {
      final List<String> whole = rows(query);
      for (final int limit : new int[] { 0, 1, 2, 31, 32, 33, 64, 500, ROWS - 1, ROWS, ROWS + 1 })
        for (final int offset : new int[] { 0, 1, 40, ROWS - 1, ROWS + 5 }) {
          final int from = Math.min(offset, whole.size());
          assertThat(rows(query + " LIMIT " + limit + " OFFSET " + offset)).as(query + " LIMIT " + limit + " OFFSET " + offset)
              .isEqualTo(whole.subList(from, Math.min(from + limit, whole.size())));
        }
      assertThat(rows(query + " LIMIT 9223372036854775807 OFFSET 3")).isEqualTo(whole.subList(3, whole.size()));
    }
  }

  @Test
  void droppedRowsDoNotCountAgainstTheMemoryCap() {
    // the rows that are held at one time are far under the cap, all of them together are far over it
    final long cap = 32 * 1024;
    // the worst order of the input: every row is before the ones that are held
    assertThat(derived("SELECT id, t FROM s ORDER BY id DESC LIMIT 5", cap)).hasSize(5);
    assertThat(derived("SELECT id, t FROM s ORDER BY k LIMIT 5", cap)).hasSize(5);
    assertThatThrownBy(() -> derived("SELECT id, t FROM s ORDER BY k", cap)).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  @Test
  void theValuesThatDistinctHasSeenCountAgainstTheMemoryCap() {
    // DISTINCT remembers every value it has seen, also of the rows that the limit drops
    assertThatThrownBy(() -> derived("SELECT DISTINCT id, t FROM s ORDER BY id LIMIT 1", 32 * 1024)).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    assertThat(derived("SELECT DISTINCT k FROM s ORDER BY k LIMIT 1", 32 * 1024)).hasSize(1);
  }

  @Test
  void wideRowsAreDroppedWhenTheMemoryIsFull() {
    // one row is about 8 KiB, so the cap is reached long before 64 rows are held
    final String wide = "SELECT id, repeat('x', 4000) AS w FROM s ORDER BY id DESC LIMIT ";
    assertThat(derived(wide + 1, 32 * 1024)).hasSize(1);
    assertThat(derived(wide + 2, 32 * 1024)).hasSize(2);
    assertThatThrownBy(() -> derived(wide + 10, 32 * 1024)).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  @Test
  void theRowsOfASetOperationThatTheLimitDropsAreNotCounted() {
    // what an operand held beyond its answer does not count for the ones after it
    final String operand = "(SELECT id, repeat('x', 200) FROM s ORDER BY id DESC LIMIT 1)";
    assertThat(derived(String.join(" UNION ALL ", Collections.nCopies(12, operand)), 32 * 1024)).hasSize(12);
  }

  @Test
  void rowsOfALimitThatNearlyFillTheCapAreNotRefused() {
    // about 180 rows fit the cap, less than the fifth more that the sort asked for before it drops rows
    final long cap = 32 * 1024;
    for (final String order : List.of("id DESC", "k", "k DESC, t")) {
      final String query = "SELECT id, t FROM s ORDER BY " + order + " LIMIT 170";
      assertThat(derived(query, cap).stream().map(row -> ((Result) row).<Object>getProperty("id")).toList()).as(query)
          .isEqualTo(database.query("postgresql", query).stream().map(row -> row.<Object>getProperty("id")).toList());
    }
    assertThatThrownBy(() -> derived("SELECT id, t FROM s ORDER BY k LIMIT 400", cap)).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  @Test
  void theFirstRowsOfAFullMemoryAreThoseOfTheWholeSort() {
    final Comparator<Object[]> order = Comparator.comparing(row -> (Integer) row[0]);
    final Random random = new Random(698);
    for (final int wanted : new int[] { 1, 2, 63, 64, 100, 257 }) {
      final List<Object[]> input = new ArrayList<>();
      for (int i = 0; i < 2000; i++)
        input.add(new Object[] { random.nextInt(50), i });
      // room for the wanted rows with their numbers in the input, and not for one more
      final BuildMemory memory = new BuildMemory(wanted * (BuildMemory.sizeOf(input.get(0)) + Long.BYTES));
      final SelectPlan.FirstRows first = new SelectPlan.FirstRows(wanted, memory, order);
      input.forEach(first::add);
      assertThat(first.sorted()).as("first %d", wanted).containsExactlyElementsOf(input.stream().sorted(order).limit(wanted).toList());
      assertThat(memory.used()).isEqualTo(wanted * BuildMemory.sizeOf(input.get(0)));
    }
  }

  @Test
  void theRowsThatAreHeldBeyondTheLimitAreDroppedBeforeTheyAreCounted() {
    final Comparator<Object[]> order = Comparator.comparing(row -> (Integer) row[0]);
    final SelectPlan.FirstRows first = new SelectPlan.FirstRows(100, null, order);
    for (int i = 0; i < 180; i++)
      first.add(new Object[] { -i });
    final BuildMemory memory = new BuildMemory(100 * BuildMemory.sizeOf(new Object[] { 1 }));
    first.count(memory);
    assertThat(first.sorted()).hasSize(100);
    assertThat(memory.used()).isEqualTo(memory.cap());
  }

  @Test
  void aFullMemoryTakesFewComparisonsForEachRow() {
    final int wanted = 20_000;
    final int input = 400_000;
    final long[] comparisons = new long[1];
    final Comparator<Object[]> descending = (a, b) -> {
      comparisons[0]++;
      return Integer.compare((Integer) b[0], (Integer) a[0]);
    };
    // every row of the ascending input is before all that are held, and there is room for 100 rows more than the wanted ones
    final String text = "x".repeat(1000);
    final BuildMemory memory = new BuildMemory((wanted + 100) * BuildMemory.sizeOf(new Object[] { 0, text }));
    final SelectPlan.FirstRows first = new SelectPlan.FirstRows(wanted, memory, descending);
    for (int i = 0; i < input; i++)
      first.add(new Object[] { i, text });
    final List<Object[]> rows = first.sorted();
    assertThat(rows).hasSize(wanted);
    assertThat(rows.getFirst()[0]).isEqualTo(input - 1);
    assertThat(rows.getLast()[0]).isEqualTo(input - wanted);
    // three times n log2 of the wanted number
    assertThat(comparisons[0]).isLessThan(3L * input * 15);
  }

  @Test
  void aSortWritesNoFileWhenTheWantedRowsFit() {
    // no file keeps such a value
    final Object value = new Object();
    final Comparator<Object[]> order = Comparator.comparing(row -> (Integer) row[0]);
    final long size = BuildMemory.sizeOf(new Object[] { 0, value });
    final List<Object> given = new ArrayList<>();
    try (final TemporaryFiles files = new TemporaryFiles(database);
        final ExternalSort sort = new ExternalSort(files, new BuildMemory(110 * size), order, 100)) {
      for (int i = 999; i >= 0; i--)
        sort.add(new Object[] { i, value });
      sort.forEach(0, row -> given.add(row[0]));
      assertThat(files.written()).isZero();
    }
    assertThat(given).containsExactlyElementsOf(IntStream.range(0, 100).boxed().collect(Collectors.toList()));
  }

  @Test
  void onlyTheAnswerStaysChargedToAMemoryThatIsShared() {
    for (final String query : List.of("SELECT id, t FROM s ORDER BY id OFFSET 990", "SELECT id, t FROM s OFFSET 990",
        "SELECT DISTINCT id, t FROM s ORDER BY id LIMIT 10", "SELECT DISTINCT id, t FROM s LIMIT 10",
        "SELECT DISTINCT id, t FROM s ORDER BY id", "SELECT id FROM s ORDER BY t", "SELECT id FROM s ORDER BY t OFFSET 990")) {
      final BuildMemory memory = new BuildMemory(1 << 20);
      final List<Object[]> answer = new SelectPlanner(database, Parameters.NONE).planQuery(StatementParser.parse(query))
          .rows(memory);
      assertThat(memory.used()).as(query).isEqualTo(answer.stream().mapToLong(BuildMemory::sizeOf).sum());
    }
  }

  @Test
  void rowsThatWereNeverCountedAreNotChargedAtTheEnd() {
    // the subquery of the last row writes the first temporary files: the wide rows before it were not counted, and are more than
    // the memory of an answer over written rows takes
    final String query = "SELECT id, repeat('x', 100000) AS w, CASE WHEN id = 399 THEN "
        + "(SELECT count(*) FROM (SELECT id, t FROM s ORDER BY t) d) END AS n FROM s WHERE id < 400 OFFSET 1";
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final List<Object[]> answer = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), 32 * 1024)
          .planQuery(StatementParser.parse(query)).rows(null);
      assertThat(answer).hasSize(399);
      assertThat(files.written()).isPositive();
    }
  }

  @Test
  void eachRowThatARecursiveQueryKeepsIsChargedOnce() {
    // about 100 bytes a row
    assertThat(recursive("SELECT g AS n FROM generate_series(1, 1000) g UNION ALL SELECT n FROM r WHERE n < 0", 150 * 1024))
        .isEqualTo(1000);
    // each round gives one new row a thousand times
    assertThat(recursive("SELECT 0 AS n UNION SELECT r.n + 1 FROM r, generate_series(1, 1000) g WHERE r.n < 3", 200 * 1024))
        .isEqualTo(4);
  }

  /** The number of rows of a recursive query. */
  private long recursive(final String terms, final long cap) {
    try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE, cap).planQuery(
        StatementParser.parse("WITH RECURSIVE r AS (" + terms + ") SELECT * FROM r")).execute(database)) {
      return resultSet.stream().count();
    }
  }

  /** The rows of the query as a derived table, whose rows count against the cap. */
  private List<Object> derived(final String query, final long cap) {
    final List<Object> rows = new ArrayList<>();
    try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE, cap).planQuery(
        StatementParser.parse("SELECT * FROM (" + query + ") q")).execute(database)) {
      while (resultSet.hasNext())
        rows.add(resultSet.next());
    }
    return rows;
  }
}

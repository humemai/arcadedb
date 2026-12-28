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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.engine.ScanReadAheadBudget;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.ParallelScanProducerPool;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.BasicCommandContext;
import com.arcadedb.query.sql.executor.ParallelRecordScan;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;

/**
 * A table scan of the postgresql language reads in parallel where sql does, with the same rows in the same order (fork issue #695).
 */
class ParallelTableScanTest extends TestHelper {
  private static final int ROWS = 20_000;

  @BeforeEach
  void createTables() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    database.transaction(() -> {
      // several buckets, and a single one that is large enough to be cut in page ranges
      final DocumentType item = database.getSchema().buildDocumentType().withName("item").withTotalBuckets(4).create();
      final DocumentType one = database.getSchema().buildDocumentType().withName("one").withTotalBuckets(1).create();
      for (final DocumentType type : List.of(item, one)) {
        type.createProperty("n", Type.INTEGER);
        type.createProperty("k", Type.INTEGER);
        type.createProperty("price", Type.DECIMAL);
        type.createProperty("name", Type.STRING);
        type.createProperty("day", Type.DATE);
        type.createProperty("tags", Type.LIST);
      }
      database.getSchema().buildDocumentType().withName("special").withTotalBuckets(2).create().addSuperType(item);
      for (int i = 0; i < ROWS; i++)
        for (final String type : i % 10 == 0 ? new String[] { "item", "one", "special" } : new String[] { "item", "one" })
          database.newDocument(type).set("n", i).set("k", i % 7).set("price", i % 11 == 0 ? null : BigDecimal.valueOf(i % 1000, 2))
              .set("name", "name-" + i % 500).set("day", LocalDate.of(2020, 1, 1).plusDays(i % 900)).set("tags", List.of("a" + i % 3))
              .save();
    });
  }

  @Test
  void sameRowsInTheSameOrderAsTheSequentialScan() {
    for (final String query : List.of(//
        "SELECT rid, n, price, name, day, tags FROM item",
        "SELECT n FROM ONLY item",
        "SELECT n, name FROM one",
        "SELECT * FROM one WHERE k = 3 AND price > 2.5",
        "SELECT sum(price), count(*), min(day) FROM one WHERE day >= DATE '2020-06-01' AND k BETWEEN 1 AND 3",
        // conditions that the workers apply: comparisons and arithmetic over plain columns
        "SELECT n FROM one WHERE day >= DATE '2020-01-01' + INTERVAL '1' year AND day < DATE '2022-01-01' AND price * 2 BETWEEN 1 AND 7",
        "SELECT n, name FROM one WHERE (n > 100 OR k IN (1, 2)) AND NOT (name = 'name-7') AND price IS NOT NULL",
        "SELECT n FROM one WHERE price IS NULL AND day - 3 > DATE '2021-01-01' AND -n < -500 AND n IS DISTINCT FROM 1100",
        "SELECT n FROM one WHERE upper(name) = 'NAME-7' OR name LIKE '%-12_' AND CASE k WHEN 3 THEN price ELSE 1 END > 0.5",
        // and one that stays on the thread of the statement
        "SELECT n FROM one WHERE random() >= 0 AND k = 2",
        "SELECT count(name) FROM item",
        "SELECT k, count(*), sum(price) FROM item GROUP BY k",
        "SELECT n, row_number() OVER (PARTITION BY k ORDER BY name), rank() OVER (ORDER BY k) FROM one WHERE n < 3000",
        "SELECT DISTINCT ON (k) k, n, name FROM one ORDER BY k",
        "SELECT DISTINCT name FROM one",
        "SELECT n FROM one ORDER BY k LIMIT 20",
        "SELECT n FROM one LIMIT 20 OFFSET 15000",
        "SELECT a.n, b.name FROM item a JOIN one b ON a.n = b.n WHERE a.k = 2 AND b.price < 1",
        "SELECT n FROM one WHERE n IN (SELECT n FROM item WHERE k = 1) AND k = 1",
        "WITH w AS (SELECT n, k FROM one WHERE k < 3) SELECT k, count(*) FROM w GROUP BY k",
        "SELECT n FROM one WHERE k = 1 UNION ALL SELECT n FROM item WHERE k = 2")) {
      final long before = parallelScans();
      final List<List<Object>> parallel = rows(query);
      assertThat(parallelScans()).as("parallel scans of %s", query).isGreaterThan(before);

      final long after = parallelScans();
      assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
      assertThat(parallelScans()).as("with the setting off: %s", query).isEqualTo(after);
    }
    assertNoWorkerLeft();
  }

  @Test
  void aStatementThatStopsEarlyLeavesNoWorker() {
    // a sequential scan left in part read gives its read-ahead back only when it is collected, so only parallel scans run here
    final long reserved = ScanReadAheadBudget.getReservedBytes();
    for (int i = 0; i < 20; i++) {
      final long before = parallelScans();
      assertThat(rows("SELECT n FROM one LIMIT 3")).hasSize(3);
      assertThat(rows("SELECT (SELECT n FROM item LIMIT 1)")).hasSize(1);
      assertThat(parallelScans()).isEqualTo(before + 2);
    }
    assertNoWorkerLeft();
    await().untilAsserted(() -> assertThat(ScanReadAheadBudget.getReservedBytes()).isLessThanOrEqualTo(reserved));
  }

  @Test
  void changesOfTheOpenTransactionAreSeen() {
    database.begin();
    try {
      database.newDocument("one").set("n", -1).set("k", 0).save();
      final long before = parallelScans();
      assertThat(rows("SELECT n FROM one WHERE n < 0")).containsExactly(List.of(-1));
      assertThat(parallelScans()).isEqualTo(before);
    } finally {
      database.rollback();
    }
  }

  @Test
  void anErrorOfARowIsTheSameAsInASequentialScan() {
    final String query = "SELECT n FROM one WHERE 100 / (n - 15000) > 0";
    final long before = parallelScans();
    final PostgreSQLEvaluationException parallel = catchThrowableOfType(PostgreSQLEvaluationException.class, () -> rows(query));
    assertThat(parallelScans()).isGreaterThan(before);
    assertThat(parallel.getSqlState()).isEqualTo("22012");
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class, () -> rows(query)).getSqlState()).isEqualTo("22012");
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    // a row past the LIMIT, which workers may have read already, raises nothing
    assertThat(rows("SELECT 100 / (n - 15000) FROM one LIMIT 5")).hasSize(5);
    assertNoWorkerLeft();
  }

  @Test
  void aConditionThatFailsInAWorkerFailsAsInASequentialScan() {
    // the arithmetic of the condition is pure: a worker evaluates it, and leaves the row that fails to the thread of the statement
    final String query = "SELECT n FROM one WHERE n / (k - k) = 1 AND n > 10";
    assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class, () -> rows(query)).getSqlState()).isEqualTo("22012");
    assertThat(rows("SELECT n FROM one WHERE 100 / (n - 15000) < 0 LIMIT 5")).hasSize(5);
    assertNoWorkerLeft();
  }

  @Test
  void aConditionIsPureOnlyWhenEveryOperationOfItIs() {
    assertThat(condition("day >= DATE '2021-01-01' AND day < DATE '2021-01-01' + INTERVAL '1' year AND price BETWEEN 1 AND 7")
        .isPure()).isTrue();
    assertThat(condition("n > 1 OR NOT (name = 'x') OR price IS NULL OR k IN (1, 2) OR n * 2 + 1 = k").isPure()).isTrue();
    assertThat(condition("upper(name) = 'X' OR name LIKE 'n%'").isPure()).isTrue();
    for (final String impure : List.of("concat(name, k) = 'X'", "n > 1 AND random() > 0", "name ~ 'n.*'", "upper(current_user) = name"))
      assertThat(condition(impure).isPure()).as(impure).isFalse();
  }

  private Evaluable condition(final String where) {
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(
        StatementParser.parse("SELECT count(*) FROM one WHERE " + where));
    return ((TableSource) plan.source()).scanFilter();
  }

  /** The subquery stops after its first row. Its workers end with it, so that the scan of the statement finds the pool free. */
  @Test
  void aSubqueryThatStopsEarlyEndsItsWorkersBeforeTheStatementIsOver() {
    final AtomicLong started = new AtomicLong();
    try (final TemporaryFiles files = new TemporaryFiles(database); final TableScans scans = new TableScans(started)) {
      for (final String query : List.of("SELECT n FROM one LIMIT 3", "SELECT * FROM (SELECT n FROM one LIMIT 3) d",
          "WITH w AS (SELECT n FROM one LIMIT 3) SELECT * FROM w", "SELECT 1 FROM (SELECT 1) x WHERE (SELECT n FROM one LIMIT 1) = 0")) {
        final long before = started.get();
        final QueryPlan plan = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files)).scanningInParallel(scans)
            .planQuery(StatementParser.parse(query));
        assertThat(plan.rows(new BuildMemory(BuildMemory.FLOOR_CAP_BYTES))).as(query).isNotEmpty();
        assertThat(started.get()).as("parallel scans of %s", query).isEqualTo(before + 1);
        // the statement is not over: nothing closed the scans of it
        assertThat(scans.mark()).as("scans still open after %s", query).isZero();
        assertNoWorkerLeft();
      }
    }
  }

  @Test
  void aCorrelatedSubqueryStartsNoWorkersForEachOuterRow() {
    final long before = parallelScans();
    final String query = "SELECT n, (SELECT count(*) FROM item i WHERE i.n < o.k) FROM one o WHERE o.n < 30";
    final List<List<Object>> parallel = rows(query);
    // the scan of the outer table only
    assertThat(parallelScans()).isEqualTo(before + 1);
    assertThat(sequential(query)).isEqualTo(parallel);
  }

  /** A subquery that runs once however many rows the statement has is scanned as the statement is (fork issue #737). */
  @Test
  void aSubqueryThatRunsOnceIsScannedInParallel() {
    // each with the parallel scans it starts: one of the table of the statement, when it has one, and one of the subquery
    for (final Map.Entry<String, Integer> each : Map.of(//
        "SELECT 1 WHERE EXISTS (SELECT 1 FROM one WHERE name = 'name-7')", 1,
        "SELECT o.n FROM item o WHERE EXISTS (SELECT 1 FROM one b WHERE b.n = o.n AND b.k = 2)", 2,
        "SELECT o.n FROM item o WHERE NOT EXISTS (SELECT 1 FROM one b WHERE b.n = o.n AND b.k = 2)", 2,
        "SELECT o.n FROM item o WHERE EXISTS (SELECT 1 FROM one b WHERE b.n = o.n AND EXISTS (SELECT 1 FROM one c WHERE c.n = b.n AND c.k = 1))", 3,
        "SELECT o.n, (SELECT sum(b.price) FROM one b WHERE b.k = o.n) FROM item o WHERE o.n < 5000", 2).entrySet()) {
      final String query = each.getKey();
      final long before = parallelScans();
      final List<List<Object>> parallel = rows(query);
      assertThat(parallelScans() - before).as("parallel scans of %s", query).isEqualTo((long) each.getValue());
      assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
    }
    assertNoWorkerLeft();
  }

  /** The workers group the rows that they read, and the answer is that of one thread, the order of the groups included (fork issue #757). */
  @Test
  void theWorkersGroupTheRows() {
    for (final Map.Entry<String, Boolean> each : Map.ofEntries(//
        Map.entry("SELECT sum(price), count(*), count(price), min(day), max(name), avg(price), avg(n), sum(n) FROM one WHERE k < 5", true),
        Map.entry("SELECT k, sum(price * 2 + 1), count(*) FILTER (WHERE n > 700), min(name) FROM item GROUP BY k", true),
        Map.entry("SELECT k + 1, price IS NULL, max(day) FROM one GROUP BY k + 1, price IS NULL HAVING k + 1 > 2", true),
        Map.entry("SELECT price, count(*) FROM one WHERE price < 0.5 GROUP BY price", true),
        Map.entry("SELECT k FROM one GROUP BY k", true),
        // no row passes: one group without a GROUP BY, none with it
        Map.entry("SELECT count(*), sum(n), min(day), avg(price) FROM one WHERE n < 0", true),
        Map.entry("SELECT coalesce((SELECT min(c) FROM (SELECT count(*) AS c FROM one WHERE n < 0 GROUP BY k) d), -1)", true),
        // these stay on the thread of the statement
        Map.entry("SELECT k, count(DISTINCT name) FROM one GROUP BY k", false),
        Map.entry("SELECT k, string_agg(name, ',' ORDER BY n) FROM one WHERE n < 2000 GROUP BY k", false),
        Map.entry("SELECT concat(name, k), count(*) FROM one GROUP BY concat(name, k)", false),
        Map.entry("SELECT k, max(tags[1]) FROM one GROUP BY k", false),
        Map.entry("SELECT k, name, count(*) FROM one GROUP BY ROLLUP (k, name)", false)).entrySet()) {
      final String query = each.getKey();
      final long scansBefore = parallelScans();
      final long groupedBefore = groupedScans();
      final List<List<Object>> parallel = rows(query);
      assertThat(parallelScans() - scansBefore).as("parallel scans of %s", query).isEqualTo(1);
      assertThat(groupedScans() - groupedBefore).as("scans grouped by the workers of %s", query).isEqualTo(each.getValue() ? 1 : 0);
      assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
    }
    // a group for each row: whether the workers give up depends on how many there are, the answer does not
    final String many = "SELECT n, count(*) FROM one GROUP BY n";
    assertThat(sequential(many)).isNotEmpty().isEqualTo(rows(many));
    // the workers begin, and give up at a row that fails
    assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class, () -> rows("SELECT k, sum(100 / (n - 15000)) FROM one GROUP BY k"))
        .getSqlState()).isEqualTo("22012");
    assertNoWorkerLeft();
  }

  /** About 6,700 groups of more than 400 estimated bytes do not fit in 2 MiB, so the workers write some to files (fork issue #766). */
  @Test
  void theWorkersWriteGroupsToFiles() {
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "2");
    try {
      final String states = "sum(price), count(*), min(price), max(price), avg(n)";
      for (final String query : List.of("SELECT n / 3, " + states + " FROM one GROUP BY n / 3",
          "SELECT n / 3, " + states + " FROM one GROUP BY n / 3 HAVING sum(price) > 20",
          "SELECT count(*), sum(count), max(sum) FROM (SELECT n / 3, " + states + " FROM one GROUP BY n / 3) d",
          "SELECT n / 3, " + states + ", count(*) OVER () FROM one GROUP BY n / 3")) {
        final long groupedBefore = groupedScans();
        final List<List<Object>> parallel = rows(query);
        assertThat(groupedScans() - groupedBefore).as("scans grouped by the workers of %s", query).isEqualTo(1);
        assertThat(parallel).as(query).isNotEmpty().containsExactlyInAnyOrderElementsOf(sequential(query));
      }
    } finally {
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
    assertNoWorkerLeft();
  }

  /** The functions that need nothing but their arguments run on the workers, the others on the thread of the statement (fork issue #759). */
  @Test
  void theWorkersComputeFunctionsOfTheRow() {
    for (final String function : List.of("extract(year FROM day)", "date_part('doy', day)", "extract(month FROM day::timestamp)",
        "date_trunc('month', day::timestamp)", "name LIKE '%7'", "name NOT ILIKE 'NAME-1_' ESCAPE '!'",
        "CASE WHEN price > 5 THEN 'high' WHEN price IS NULL THEN 'none' ELSE 'low' END", "CASE k % 3 WHEN 0 THEN price WHEN 1 THEN 1 END",
        "coalesce(price, k, -1)", "nullif(k, 3)", "greatest(k, 2)", "least(price, 0.5)", "lower(name)", "upper(name)", "initcap(name)",
        "reverse(name)", "length(name)", "octet_length(name)", "bit_length(name)", "strpos(name, '-2')", "position('9' IN name)",
        "btrim(name, 'na')", "ltrim(name, 'n')", "rtrim(name, '0')", "substring(name, 2, 5)", "substring(name FROM '-(.)')",
        "replace(name, 'name', 'x')", "left(name, 6)", "right(name, 2)", "split_part(name, '-', 2)",
        "starts_with(name, 'name-1')", "translate(name, 'nam', 'xyz')", "ascii(right(name, 1))",
        "chr(65 + k)", "md5(name)", "abs(k - 3)", "round(price)", "round(price, 1)", "trunc(price)", "floor(price)", "ceil(price)", "sqrt(k)",
        "mod(k, 4)", "power(k, 2)", "sign(price - 5)", "exp(k)", "ln(k + 1)", "log(k + 1)", "cbrt(k)", "degrees(k)", "sin(k)", "atan2(k, 2)",
        "div(price, 2)", "gcd(k, 6)", "lcm(k, 6)", "factorial(k)", "width_bucket(price, 0, 10, 5)", "scale(price)", "trim_scale(price)",
        "to_hex(k)", "k::text", "price::int", "right(name, 1)::int", "k::numeric(5, 2)", "(day::timestamp + INTERVAL '0' day)::date"))
      sameGroups(function, true);
    for (final String function : List.of("extract(hour FROM day::timestamptz)", "date_trunc('month', day)", "day::text", "concat(k, name)",
        "k + extract(day FROM now())", "k + floor(random())", "repeat(left(name, 6), 2)", "lpad(name, 9, '*')", "rpad(name, 9)",
        "to_char(day, 'YYYY')"))
      sameGroups(function, false);
    assertNoWorkerLeft();
  }

  private void sameGroups(final String expression, final boolean onWorkers) {
    // fewer rows than those after which a worker with many groups gives up, however few workers there are
    final String query = "SELECT " + expression + " AS e, count(*), min(n) FROM one WHERE n < 8000 GROUP BY " + expression;
    final long before = groupedScans();
    final List<List<Object>> parallel = rows(query);
    assertThat(groupedScans() - before).as("scans grouped by the workers of %s", query).isEqualTo(onWorkers ? 1 : 0);
    assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
  }

  /** The workers read a range through the index up to a share of the table, and all of the table past it (fork issues #757, #791). */
  @Test
  void aRangeOfAnIndexIsReadByTheWorkers() {
    database.getSchema().getType("one").createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "day");
    // 900 days, each in as many rows
    final double meeting = 900 * IndexRange.maxShare(workersOfOne());
    final int most = (int) (900 * IndexRange.MAX_SHARE) - 5;
    final int few = (int) Math.min(most, meeting / 2);
    for (final int days : new int[] { few, most }) {
      final String where = " FROM one WHERE day < DATE '2020-01-01' + " + days;
      final List<ParallelRecordScan.Positions> found = source("SELECT n" + where).recordsForWorkers();
      if (days < meeting - 5)
        assertThat(found).as("%d days", days).hasSize(1).first().extracting(ParallelRecordScan.Positions::count)
            .isEqualTo(sequential("SELECT n" + where).size());
      else if (days > meeting + 5)
        assertThat(found).as("%d days", days).isNull();
      for (final String query : List.of("SELECT k, count(*), sum(n)" + where + " GROUP BY k", "SELECT n, name" + where,
          "SELECT n" + where + " AND k = 3", "SELECT price, name" + where + " ORDER BY k")) {
        final long before = parallelScans();
        final List<List<Object>> parallel = rows(query);
        assertThat(parallelScans() - before).as("parallel reads of %s", query).isEqualTo(1);
        assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
      }
      final long before = groupedScans();
      assertThat(rows("SELECT k, count(*)" + where + " GROUP BY k")).hasSize(7);
      assertThat(groupedScans() - before).as("scans grouped by the workers for %d days", days).isEqualTo(1);
    }
    // the statement may stop before the range is over
    assertThat(rows("SELECT n FROM one WHERE day < DATE '2020-01-01' + " + few + " LIMIT 5")).hasSize(5);
    assertNoWorkerLeft();
    // two rows far from all others make the range look large: the entries are counted, and one is no work for the workers
    database.transaction(() -> {
      for (final int year : new int[] { 2060, 2070 })
        database.newDocument("one").set("n", year).set("k", 1).set("day", LocalDate.of(year, 1, 1)).save();
    });
    final long counted = parallelScans();
    assertThat(rows("SELECT k, count(*) FROM one WHERE day >= DATE '2062-01-01' GROUP BY k")).containsExactly(List.of(1, 1L));
    assertThat(parallelScans()).isEqualTo(counted);
    // a condition that stays on the thread of the statement leaves it the most of the work: it reads the index alone
    final long before = parallelScans();
    assertThat(rows("SELECT count(*) FROM one WHERE day < DATE '2020-01-01' + " + most + " AND concat(name, k) <> ''")).hasSize(1);
    assertThat(parallelScans()).isEqualTo(before);
    assertNoWorkerLeft();
  }

  /** Their addresses stay the same. */
  @Test
  void aRangeReadByTheWorkersHasTheRecordsThatMovedToAnotherPage() {
    database.getSchema().getType("one").createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "day");
    final int days = (int) (900 * IndexRange.maxShare(workersOfOne()) / 2);
    database.transaction(() -> database.command("postgresql", "UPDATE one SET name = repeat('long ', 600) || n WHERE n % 50 = 7").close());
    final String where = " FROM one WHERE day < DATE '2020-01-01' + " + days;
    for (final String query : List.of("SELECT n, name" + where, "SELECT n" + where + " AND name LIKE 'long%'",
        "SELECT length(name), count(*)" + where + " GROUP BY 1 ORDER BY 1")) {
      final long before = parallelScans();
      final List<List<Object>> parallel = rows(query);
      assertThat(parallelScans() - before).as("parallel reads of %s", query).isGreaterThanOrEqualTo(1);
      assertThat(sequential(query)).as(query).isNotEmpty().isEqualTo(parallel);
    }
    final long found = (long) rows("SELECT count(*)" + where + " AND name LIKE 'long%'").getFirst().getFirst();
    assertThat(found).isEqualTo(IntStream.range(0, ROWS).filter(i -> i % 50 == 7 && i % 900 < days).count());
    assertNoWorkerLeft();
  }

  /** The index of a type holds the records of the types under it too. */
  @Test
  void aRangeReadByTheWorkersLeavesOutTheTypesUnderTheTableWithOnly() {
    database.getSchema().getType("item").createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "day");
    final int days = (int) (900 * IndexRange.maxShare(ParallelScanProducerPool.getInstance().getScanWidth()) / 2);
    final String query = "SELECT n, name FROM ONLY item WHERE day < DATE '2020-01-01' + " + days;
    final List<Integer> buckets = database.getSchema().getType("item").getBucketIds(false);
    assertThat(source(query).recordsForWorkers()).isNotEmpty().allMatch(found -> buckets.contains(found.bucketId()));
    final long before = parallelScans();
    final List<List<Object>> parallel = rows(query);
    assertThat(parallelScans() - before).isEqualTo(1);
    assertThat(sequential(query)).isNotEmpty().isEqualTo(parallel);
    assertNoWorkerLeft();
  }

  private int workersOfOne() {
    final BasicCommandContext context = new BasicCommandContext();
    context.setDatabase((DatabaseInternal) database);
    return ParallelRecordScan.plannedWorkers(context, database.getSchema().getType("one").getBucketIds(true));
  }

  private TableSource source(final String query) {
    return (TableSource) ((SelectPlan) new SelectPlanner(database, Parameters.of(new Object[0])).planQuery(StatementParser.parse(query))).source();
  }

  private long groupedScans() {
    return ((PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql")).groupedScans();
  }

  /** The workers count the rows and hand none over (fork issue #820). */
  @Test
  void theWorkersGroupRowsOfNoColumn() {
    for (final String query : List.of("SELECT sum(1) FROM one", "SELECT sum(2), count(*), max('a') FROM item HAVING count(*) > 1",
        "SELECT sum(1) FROM ONLY item")) {
      final long before = groupedScans();
      final List<List<Object>> parallel = rows(query);
      assertThat(groupedScans() - before).as("scans grouped by the workers of %s", query).isEqualTo(1);
      assertThat(sequential(query)).as(query).hasSize(1).isEqualTo(parallel);
    }
    assertThat(rows("SELECT sum(1) FROM one")).containsExactly(List.of((long) ROWS));
    // the workers give up at the first row, and the thread of the statement raises the error
    assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class, () -> rows("SELECT sum(1 / 0) FROM one")).getSqlState())
        .isEqualTo("22012");
    assertNoWorkerLeft();
  }

  /** Handing the rows over costs more than reading them when no column of them is wanted (fork issue #740). */
  @Test
  void aScanThatHandsOverRowsOfNoColumnStaysSequential() {
    final long before = parallelScans();
    assertThat(rows("SELECT 1 FROM one")).hasSize(ROWS);
    assertThat(rows("SELECT count(*) FILTER (WHERE random() >= 0) FROM one")).containsExactly(List.of((long) ROWS));
    assertThat(parallelScans()).isEqualTo(before);
  }

  @Test
  void aReadListenerKeepsTheScanSequential() {
    final Thread caller = Thread.currentThread();
    final List<Thread> others = new ArrayList<>();
    final AfterRecordReadListener listener = record -> {
      if (Thread.currentThread() != caller)
        others.add(Thread.currentThread());
      return record;
    };
    database.getEvents().registerListener(listener);
    try {
      final long before = parallelScans();
      assertThat(rows("SELECT n FROM one")).hasSize(ROWS);
      assertThat(parallelScans()).isEqualTo(before);
      assertThat(others).isEmpty();
    } finally {
      database.getEvents().unregisterListener(listener);
    }
  }

  private long parallelScans() {
    return ((PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql")).parallelScans();
  }

  private List<List<Object>> sequential(final String query) {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    try {
      return rows(query);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    }
  }

  private List<List<Object>> rows(final String query) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        final List<Object> values = new ArrayList<>();
        for (final PostgreSQLResultSet.Column column : ((PostgreSQLResultSet) result).columns())
          values.add(row.getProperty(column.name()));
        rows.add(values);
      }
    }
    return rows;
  }

  private static void assertNoWorkerLeft() {
    final ThreadPoolExecutor pool = (ThreadPoolExecutor) ParallelScanProducerPool.getInstance().getExecutorService();
    await().untilAsserted(() -> {
      assertThat(pool.getActiveCount()).isZero();
      assertThat(pool.getQueue()).isEmpty();
    });
  }
}

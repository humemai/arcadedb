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
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.ParallelScanProducerPool;
import com.arcadedb.index.ConsistentKeyLookup;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A condition that names several values of an indexed column reads the records of those values only (fork issue #846). Each answer is
 * that of the same statement on a table without an index, and the records it read are counted.
 */
class InListByIndexTest extends TestHelper {
  private static final int ROWS = 2_000;

  @Override
  protected void beginTest() {
    for (final String table : List.of("p", "plain")) {
      run("CREATE TABLE " + table + " (id integer, big bigint, small smallint, name text, code varchar(10), grp integer, sub integer, d date, u uuid, x integer)");
      if (table.equals("p")) {
        run("ALTER TABLE p ADD PRIMARY KEY (id)");
        for (final String columns : List.of("big", "small", "name", "code", "grp, sub", "d", "u"))
          run("CREATE INDEX ON p (" + columns + ")");
      }
      run("INSERT INTO " + table + " SELECT g, g * 10::bigint, (g % 400)::smallint, 'n' || g, 'c' || g % 500, g % 100, g % 7, DATE '2020-01-01' + g, "
          + "lpad(g::text, 32, '0')::uuid, g FROM generate_series(0, " + (ROWS - 1) + ") g");
      run("INSERT INTO " + table + " (id, x) VALUES (5000, -1)");
    }
  }

  /** The condition gives the rows of the table without an index, and reads {@code records} records. */
  private void reads(final int records, final String where, final Object... parameters) {
    final String sql = "SELECT id, x FROM %s WHERE " + where;
    final List<List<Object>> expected = rows(sql.replace("%s", "plain"), parameters);
    final long before = recordsRead();
    assertThat(rows(sql.replace("%s", "p"), parameters)).as(where).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(recordsRead() - before).as("records read by %s", where).isEqualTo(records);
  }

  /** As {@link #reads}, for a condition that reads the whole table. */
  private void readsAll(final String where, final Object... parameters) {
    reads(ROWS + 1, where, parameters);
  }

  @Test
  void aListOfLiteralsReadsTheRowsItNames() {
    reads(1, "id IN (5)");
    reads(2, "id IN (5, 6)");
    reads(2, "id IN (6, 5)");
    reads(2, "id = ANY (ARRAY[5, 6])");
    reads(2, "id = SOME ('{5,6}')");
    reads(2, "id = 5 OR id = 6");
    reads(3, "id = 5 OR 6 = id OR id IN (7, 5) OR id = ANY ('{7}')");
    reads(2, "id IN (5, 6, 7000, -1)");
    reads(2, "(id IN (5, 6)) AND x > 0");
    reads(2, "id IN (5, 6) AND x = 6");
    reads(2, "id IN (2 + 3, '6'::integer, abs(-5))");
    reads(150, "id = ANY ('{" + IntStream.range(100, 250).mapToObj(String::valueOf).collect(Collectors.joining(",")) + "}')");
  }

  @Test
  void aListOfParametersReadsTheRowsItNames() {
    reads(2, "id IN ($1, $2)", 5, 6);
    reads(1, "id IN ($1, $2)", 5, null);
    reads(1, "id IN ($1, $2)", 5, 5L);
    reads(2, "id = ANY ($1)", List.of(5, 6));
    reads(2, "id = ANY ($1)", (Object) new int[] { 5, 6 });
    reads(2, "id = ANY ($1)", (Object) new Long[] { 5L, 6L, null });
    reads(2, "id = ANY ($1::integer[])", "{5,6}");
    reads(2, "id = $1 OR id = $2", 5, 6);
    reads(2, "name = ANY ($1)", List.of("n5", "n6"));
    reads(0, "id = ANY ($1)", Collections.emptyList());
  }

  @Test
  void eachRowComesOnce() {
    reads(1, "id IN (5, 5)");
    reads(1, "id IN (5, 5::bigint, 5::smallint)");
    reads(1, "id = 5 OR id = 5");
    reads(2, "id IN (5, 6) OR id IN (6, 5)");
    reads(2, "id IN (5, 6) AND id IN (5, 7)");
    reads(1, "id IN (5, 6) AND id = 6");
    reads(2, "id = ANY ($1) AND id IN (5, 6)", IntStream.range(0, 1000).boxed().toList());
  }

  /** An index that {@code sql} made without regard to case has one entry for two of the values. */
  @Test
  void eachRowComesOnceFromAnIndexThatIgnoresCase() {
    run("CREATE TABLE ci (name text, x integer)");
    run("INSERT INTO ci SELECT 'n' || g, g FROM generate_series(0, 99) g");
    database.command("sql", "CREATE INDEX ON ci (name COLLATE CI) NOTUNIQUE").close();
    final long before = recordsRead();
    assertThat(rows("UPDATE ci SET x = x + 1 WHERE name IN ('n5', 'N5', 'n6') RETURNING x")).containsExactlyInAnyOrder(List.of(6), List.of(7));
    assertThat(recordsRead() - before).isLessThan(20);
  }

  /** A {@code HASH} index is read for one value, as for an equality. */
  @Test
  void aListOfOneValueReadsAHashIndex() {
    database.command("sql", "CREATE INDEX ON p (x) UNIQUE_HASH").close();
    reads(1, "x = 5");
    reads(1, "x IN (5)");
    readsAll("x IN (5, 6)");
  }

  @Test
  void aNullOrAnEmptyListNamesNothing() {
    reads(1, "id IN (5, NULL)");
    reads(0, "id IN (NULL)");
    reads(0, "id IN (NULL, NULL)");
    reads(1, "id = 5 OR id = NULL");
    reads(0, "id = ANY ('{}')");
    reads(0, "id = ANY (NULL::integer[])");
    reads(1, "id = ANY ('{5,NULL}')");
    reads(0, "big IN (100000, NULL)");
  }

  /** What is no list of values that an index has is read as before, from the whole table. */
  @Test
  void otherConditionsReadTheTable() {
    readsAll("id = 5.0");
    readsAll("id IN (5, 6.0)");
    readsAll("id = ANY (ARRAY[5.0, 6.0])");
    readsAll("id NOT IN (5, 6)");
    readsAll("id NOT IN (5, NULL)");
    readsAll("id <> ALL (ARRAY[5, 6])");
    readsAll("id = ALL (ARRAY[5, 6])");
    readsAll("NOT (id IN (5, 6))");
    readsAll("coalesce(id IN (5, 6), false)");
    readsAll("id = 5 OR x = 6");
    readsAll("id = 5 OR name = 'n6'");
    readsAll("id IN (5, x)");
    readsAll("id IN (5, 6) OR id > 1990");
    readsAll("x IN (5, 6)");
  }

  @Test
  void theTypesOfTheKeys() {
    reads(2, "big IN (50, 60, 65)");
    reads(5, "small IN (5, 100000)");
    reads(10, "small IN (5, 6)");
    reads(2, "name IN ('n5', 'n6', 'N7', '')");
    reads(2, "name IN ('n5'::varchar, 'n6'::text)");
    reads(2, "name = 'n5' OR name = 'n6'");
    reads(8, "code IN ('c5', 'c6')");
    reads(8, "code = ANY (ARRAY['c5', 'c6'])");
    reads(8, "code = ANY ('{c5,c6}')");
    // an equality of these types is no lookup either
    readsAll("d = '2020-01-06'");
    readsAll("d IN ('2020-01-06', DATE '2020-01-07')");
    readsAll("u = '00000000-0000-0000-0000-000000000005'");
    readsAll("u IN ('00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-000000000006')");
  }

  /** The spaces at the end of a {@code char(n)} mean nothing, but beside a {@code text}. */
  @Test
  void theSpacesAtTheEndOfACharacterValue() {
    for (final String table : List.of("padded", "unindexed")) {
      run("CREATE TABLE " + table + " (code char(8), x integer)");
      run("INSERT INTO " + table + " SELECT 'd' || g, g FROM generate_series(0, 1999) g");
    }
    run("CREATE INDEX ON padded (code)");
    for (final String list : List.of("'d5  '", "'d5  ', 'd6'", "'d5  '::varchar, 'd6 '::varchar", "'d5  '::text, 'd6'::text", "'d5  '::char(5), 'd6'")) {
      final long before = recordsRead();
      final List<List<Object>> rows = rows("SELECT x FROM padded WHERE code IN (" + list + ")");
      assertThat(recordsRead() - before).as(list).isEqualTo(rows.size());
      assertThat(rows).as(list).isNotEmpty().isEqualTo(rows("SELECT x FROM unindexed WHERE code IN (" + list + ")"));
    }
  }

  @Test
  void aListInAnIndexOfSeveralColumns() {
    // 20 rows of each grp, of which 2 or 3 have a given sub
    reads(6, "grp IN (3, 4) AND sub = 5");
    reads(6, "sub = 5 AND grp IN (3, 4)");
    reads(6, "grp = 3 AND sub IN (4, 5)");
    reads(12, "grp IN (3, 4) AND sub IN (4, 5)");
    reads(40, "grp IN (3, 4)");
    reads(20, "grp = 3 AND x IN (4, 303)");
    reads(0, "grp IN (3, 4) AND sub = NULL::integer");
    readsAll("sub IN (4, 5)");
  }

  /** The lookup that finds the fewest rows is taken, and none for a large part of the table. */
  @Test
  void theSmallestLookupIsTaken() {
    reads(2, "grp IN (3, 4) AND id IN (3, 4)");
    reads(1, "grp IN (3, 4) AND id = 3");
    reads(4, "code = 'c5' AND grp IN (3, 5)");
    reads(2, "code = 'c5' AND id IN (5, 505)");
    reads(5, "d >= '2020-01-01' AND d < '2020-01-06' AND grp IN (3, 4)");
    reads(2, "d >= '2020-01-01' AND d < '2020-02-06' AND id IN (3, 4)");
    readsAll("id < 1000 AND id = ANY ($1)", IntStream.range(0, 1000).boxed().toList());
    readsAll("grp IN (" + IntStream.range(0, 30).mapToObj(String::valueOf).collect(Collectors.joining(", ")) + ")");
  }

  /** Rows are counted in the index up to some thousand, and estimated by a sample of the table beyond. */
  @Test
  @Tag("slow")
  void aListOfManyRowsOfALargeTable() {
    run("CREATE TABLE large (id integer PRIMARY KEY, kind integer)");
    run("INSERT INTO large SELECT g, g % 16 FROM generate_series(0, 119999) g");
    run("CREATE INDEX ON large (kind)");
    long before = recordsRead();
    assertThat(rows("SELECT count(*) FROM large WHERE kind IN (3, 4)")).containsExactly(List.of(15_000L));
    assertThat(recordsRead() - before).isEqualTo(15_000);
    // 22,500 rows, and those of the pages of the sample
    before = recordsRead();
    assertThat(rows("SELECT count(*) FROM large WHERE kind IN (3, 4, 5)")).containsExactly(List.of(22_500L));
    assertThat(recordsRead() - before).isLessThan(100_000);
    before = recordsRead();
    assertThat(rows("SELECT count(*) FROM large WHERE kind IN (1, 2, 3, 4, 5, 6, 7, 8)")).containsExactly(List.of(60_000L));
    assertThat(recordsRead() - before).isGreaterThanOrEqualTo(120_000);
    // a join that reads the table by its own key goes on doing so
    final String join = "SELECT l.id FROM p JOIN large l ON l.id = p.x WHERE p.id = 20 AND l.kind IN (3, 4)";
    assertThat(rows(join)).containsExactly(List.of(20));
    assertThat(plan(join)).contains("INDEX NESTED LOOP").contains("probe l by id");
    // the size of the table says how many keys a lookup has (fork issue #862)
    // against a scan by one thread, or the table is read from 2,400 keys on, below the fixed number of old
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    final String byKeys = "SELECT count(kind) FROM large WHERE id = ANY ($1)";
    for (final int[] keysAndRead : new int[][] { { 10_001, 10_001 }, { 11_999, 11_999 }, { 12_000, 120_000 } }) {
      before = recordsRead();
      assertThat(rows(byKeys, keys(keysAndRead[0]))).containsExactly(List.of((long) keysAndRead[0]));
      assertThat(recordsRead() - before).as("records read for %d keys", keysAndRead[0]).isEqualTo(keysAndRead[1]);
    }
    assertThat(plan(byKeys, keys(10_001))).contains("for 10001 keys");
    assertThat(plan(byKeys, keys(12_000))).contains("SCAN TYPE large");
  }

  /** The lookup of a key counts as much as 10 records of a scan, whether a row has the key or not. */
  @Test
  void aListOfManyKeysReadsTheTable() {
    run("CREATE TABLE middle (id integer PRIMARY KEY, a integer, b integer)");
    run("INSERT INTO middle SELECT g, g % 100, g / 100 FROM generate_series(0, 9999) g");
    run("CREATE INDEX ON middle (a, b)");
    final String sql = "SELECT count(*) FROM middle WHERE id = ANY ($1)";
    for (final int[] keysAndRead : new int[][] { { 999, 999 }, { 1_000, 10_000 } }) {
      final long before = recordsRead();
      assertThat(rows(sql, keys(keysAndRead[0]))).containsExactly(List.of((long) keysAndRead[0]));
      assertThat(recordsRead() - before).as("records read for %d keys", keysAndRead[0]).isEqualTo(keysAndRead[1]);
    }
    assertThat(plan(sql, keys(999))).contains("for 999 keys");
    // none of these is there, and to find that out for 1,000 keys costs more than the scan
    final List<Integer> missing = IntStream.range(20_000, 21_000).boxed().toList();
    assertThat(plan(sql, missing)).contains("SCAN TYPE middle");
    assertThat(plan(sql, missing.subList(0, 999))).contains("for 999 keys");
    // the keys of two lists are multiplied: 10 times 90 of both, and else those of the first one
    final String both = "SELECT id FROM middle WHERE a = ANY ($1) AND b = ANY ($2)";
    assertThat(plan(both, keys(10), keys(90))).contains("middle[a, b]").contains("for 900 keys");
    assertThat(plan(both, keys(10), keys(100))).contains("middle[a]").contains("for 10 keys");
  }

  /** A scan that workers read is cheap against the lookups, which one thread does: then a key counts as 50 records (fork issue #862). */
  @Test
  void aScanThatWorkersReadIsTakenForFewerKeys() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    run("CREATE TABLE middle (id integer PRIMARY KEY, a integer)");
    run("INSERT INTO middle SELECT g, g % 100 FROM generate_series(0, 9999) g");
    final String sql = "SELECT count(a) FROM middle WHERE id = ANY ($1)";
    // on one core the scan is read by one thread
    final int most = ParallelScanProducerPool.getInstance().getScanWidth() > 1 ? 200 : 1_000;
    assertThat(plan(sql, keys(most - 1))).contains("for " + (most - 1) + " keys");
    assertThat(plan(sql, keys(most))).contains("SCAN TYPE middle");
    assertThat(rows(sql, keys(most))).containsExactly(List.of((long) most));
    // in a transaction and with the setting off the scan is read by one thread
    database.transaction(() -> assertThat(plan(sql, keys(999))).contains("for 999 keys"));
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    assertThat(plan(sql, keys(999))).contains("for 999 keys");
    assertThat(plan(sql, keys(1_000))).contains("SCAN TYPE middle");
  }

  /** Only a scan of the whole table is read by workers: against another index a key counts as 10 records. */
  @Test
  void keysCountAsTenAgainstAnIndexThatFindsManyRows() {
    createMiddle();
    run("CREATE TABLE few (id integer)");
    run("INSERT INTO few SELECT g FROM generate_series(0, 499) g");
    assertThat(plan("SELECT count(r) FROM middle WHERE grp = 3 AND id = ANY ($1)", keys(500))).contains("for 500 keys");
    // the values of the subquery and a row for each: the index of grp would read 1,000 rows
    final long before = recordsRead();
    assertThat(rows("SELECT count(r) FROM middle WHERE grp = 3 AND id IN (SELECT id FROM few)")).containsExactly(List.of(50L));
    assertThat(recordsRead() - before).isEqualTo(1_000);
  }

  /** A range of the table may be read by one thread. */
  @Test
  void keysCountAsTenAgainstARange() {
    createMiddle();
    assertThat(plan("SELECT count(grp) FROM middle WHERE r BETWEEN 0 AND 1499 AND id = ANY ($1)", keys(80))).contains("for 80 keys");
  }

  /** A table with a read listener is read by one thread. */
  @Test
  void keysCountAsTenWithAReadListener() {
    createMiddle();
    final AfterRecordReadListener listener = record -> record;
    database.getSchema().getType("middle").getEvents().registerListener(listener);
    try {
      assertThat(plan("SELECT count(r) FROM middle WHERE id = ANY ($1)", keys(500))).contains("for 500 keys");
    } finally {
      database.getSchema().getType("middle").getEvents().unregisterListener(listener);
    }
  }

  private void createMiddle() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    run("CREATE TABLE middle (id integer PRIMARY KEY, grp integer, r integer)");
    run("INSERT INTO middle SELECT g, g % 10, g FROM generate_series(0, 9999) g");
    run("CREATE INDEX ON middle (grp)");
    run("CREATE INDEX ON middle (r)");
  }

  /** The keys of a lookup are kept in memory: over the cap of the statement the table is read (fork issue #862). */
  @Test
  void aListOfMoreKeysThanTheMemoryHolds() {
    run("CREATE TABLE middle (id integer PRIMARY KEY, a integer, b integer)");
    run("INSERT INTO middle SELECT g, g % 100, g / 100 FROM generate_series(0, 9999) g");
    run("CREATE INDEX ON middle (a, b)");
    final long key = BuildMemory.sizeOf(new Object[] { 1 });
    final String some = "SELECT id FROM middle WHERE id IN (" + keys(500).stream().map(String::valueOf).collect(Collectors.joining(", ")) + ")";
    assertThat(planWithin(500 * key, some)).contains("for 500 keys");
    assertThat(planWithin(499 * key, some)).contains("SCAN TYPE middle");
    // of two lists the keys of the first one are left
    final String both = "SELECT id FROM middle WHERE a IN (1, 2, 3) AND b IN (1, 2, 3, 4, 5)";
    assertThat(planWithin(100 * key, both)).contains("middle[a, b]").contains("for 15 keys");
    assertThat(planWithin(10 * key, both)).contains("middle[a]").contains("for 3 keys");
  }

  private String planWithin(final long cap, final String sql) {
    return String.join("\n", new SelectPlanner(database, Parameters.NONE, cap).planQuery(StatementParser.parse(sql)).steps());
  }

  /** A commit that shows its pages while no key was read yet costs another look at the index, not a scan (fork issue #862). */
  @Test
  void theLookupStartsAgainWhenNothingWasReadYet() {
    final long[] state = { 7 };
    final AtomicInteger looks = new AtomicInteger();
    // a commit goes on for longer than the wait, the next one starts after it, and then there is none
    final Iterator<Long> ends = List.of(1L, 2L, 4L).iterator();
    final Iterator<Long> sequences = List.of(3L, 4L).iterator();
    assertThat(TableSource.stateBetweenCommits(ends::next, sequences::next, () -> {
      looks.incrementAndGet();
      return state;
    })).isSameAs(state);
    assertThat(looks).hasValue(2);
    // a commit after the other, without an end
    looks.set(0);
    assertThat(TableSource.stateBetweenCommits(() -> 2L * looks.incrementAndGet() + 1, () -> 0L, () -> state)).isNull();
    assertThat(looks).hasValue(ConsistentKeyLookup.MAX_ATTEMPTS);
    // an index without a state is asked once
    looks.set(0);
    assertThat(TableSource.stateBetweenCommits(() -> 2L * looks.incrementAndGet(), () -> 0L, () -> null)).isNull();
    assertThat(looks).hasValue(1);
  }

  /** An index of {@code sql} over the items of a list has no entry for a row whose list is empty or {@code NULL}. */
  @Test
  void anIndexOverItemsIsNotReadByItsOtherColumn() {
    for (final String table : List.of("items", "bare")) {
      run("CREATE TABLE " + table + " (id integer, grp integer, sub integer, x integer, tags text[])");
      run("INSERT INTO " + table + " SELECT g, g % 100, g % 7, 0, CASE g % 3 WHEN 0 THEN ARRAY['a', 'b'] WHEN 1 THEN '{}'::text[] END "
          + "FROM generate_series(0, 1999) g");
    }
    run("CREATE INDEX ON items (grp, sub, x)");
    database.command("sql", "CREATE INDEX ON items (grp, tags BY ITEM) NOTUNIQUE").close();
    for (final String where : List.of("grp = 3", "grp IN (3, 4)")) {
      assertThat(plan("SELECT id FROM items WHERE " + where)).contains("FETCH FROM INDEX items[grp]");
      for (final String sql : List.of("SELECT id FROM %s WHERE ", "UPDATE %s SET x = x + 1 WHERE ", "DELETE FROM %s WHERE ")) {
        final String end = sql.startsWith("SELECT") ? "" : " RETURNING id, x";
        assertThat(rows(sql.formatted("items") + where + end)).as(sql + where).isNotEmpty()
            .containsExactlyInAnyOrderElementsOf(rows(sql.formatted("bare") + where + end));
      }
    }
    assertThat(rows("SELECT id, x FROM items ORDER BY id")).isEqualTo(rows("SELECT id, x FROM bare ORDER BY id")).hasSize(1_960);
  }

  @Test
  void theRowsAreInTheOrderThatIsAskedFor() {
    assertThat(rows("SELECT id FROM p WHERE id IN (7, 5, 6) ORDER BY id")).containsExactly(List.of(5), List.of(6), List.of(7));
    assertThat(rows("SELECT id FROM p WHERE id IN (7, 5, 6) ORDER BY id DESC LIMIT 2")).containsExactly(List.of(7), List.of(6));
    assertThat(rows("SELECT name FROM p WHERE name IN ('n7', 'n10') ORDER BY name")).containsExactly(List.of("n10"), List.of("n7"));
  }

  @Test
  void aCorrelatedSubqueryLooksUpTheValuesOfTheOuterRow() {
    final String sql = "SELECT o.id, (SELECT sum(i.x) FROM %1$s i WHERE i.id IN (o.id + 1, o.x, 9)), "
        + "(SELECT count(*) FROM %1$s i WHERE i.id = o.id OR i.id = o.small) FROM %1$s o WHERE o.id IN (5, 6, 5000) ORDER BY 1";
    final long before = recordsRead();
    final List<List<Object>> rows = rows(sql.formatted("p"));
    assertThat(recordsRead() - before).isLessThan(20);
    assertThat(rows).isEqualTo(rows(sql.formatted("plain"))).hasSize(3);
  }

  @Test
  void aJoinReadsTheRowsOfAList() {
    final String sql = "SELECT a.id, b.id FROM %1$s a JOIN %1$s b ON a.x = b.x WHERE a.id IN (5, 6) AND b.name IN ('n6', 'n7')";
    final long before = recordsRead();
    assertThat(rows(sql.formatted("p"))).containsExactly(List.of(6, 6));
    assertThat(recordsRead() - before).isEqualTo(4);
  }

  @Test
  void updateAndDeleteReadTheRowsTheyChange() {
    for (final String sql : List.of("UPDATE %s SET id = id + 1000000, x = 0 WHERE id IN (5, 6, 6) RETURNING x",
        "UPDATE %s SET grp = 4 WHERE grp IN (3, 4) AND sub = 5 RETURNING id", "DELETE FROM %s WHERE id = 7 OR id = 8 RETURNING id")) {
      final long before = recordsRead();
      final List<List<Object>> changed = rows(sql.formatted("p"));
      assertThat(recordsRead() - before).as(sql).isLessThan(30);
      assertThat(changed).as(sql).isNotEmpty().isEqualTo(rows(sql.formatted("plain")));
    }
    assertThat(rows("SELECT id, x, grp FROM p ORDER BY id")).isEqualTo(rows("SELECT id, x, grp FROM plain ORDER BY id"));
  }

  @Test
  void theChangesOfTheOpenTransactionAreSeen() {
    database.begin();
    try {
      for (final String table : List.of("p", "plain")) {
        rows("INSERT INTO " + table + " (id, grp, x) VALUES (6000, 3, 1)");
        rows("DELETE FROM " + table + " WHERE id = 5");
        rows("UPDATE " + table + " SET id = 6001 WHERE id = 6");
        rows("UPDATE " + table + " SET x = -7 WHERE id = 7");
      }
      final String sql = "SELECT id, x FROM %s WHERE id IN (5, 6, 7, 6000, 6001) ORDER BY id";
      assertThat(rows(sql.formatted("p"))).isEqualTo(rows(sql.formatted("plain"))).hasSize(3);
      assertThat(rows("SELECT id FROM p WHERE grp IN (3, 4) ORDER BY id")).isEqualTo(rows("SELECT id FROM plain WHERE grp IN (3, 4) ORDER BY id"));
    } finally {
      database.rollback();
    }
  }

  @Test
  void aPartialIndexIsReadAsForAnEquality() {
    run("CREATE INDEX ON p (x) WHERE x > 100");
    reads(1, "x = 5");
    reads(2, "x IN (5, 500)");
  }

  /** The other conditions are tested on the rows that are read, as with an equality; a mistake in the list is the error it was. */
  @Test
  void theErrorsOfTheConditions() {
    reads(2, "10 / (id - 100) = 0 AND id IN (5, 6)");
    fails("22012", "id IN (5, 6) AND 10 / (x - 6) = 0");
    fails("22012", "id IN (5, 1 / 0)");
    fails("22012", "id IN (5, 6) AND 1 / 0 = 1");
    fails("22P02", "id IN (5, 'a')");
    fails("22P02", "id = ANY ('{5,a}')");
    fails("42883", "id IN (5, true)");
    fails("42809", "id = ANY (5)");
    reads(0, "false AND id IN (5, 6)");
    reads(0, "false AND grp = 1 / 0 AND sub IN (5, 6)");
  }

  @Test
  void aTableWithSubtypesIsReadWholeUnlessItIsReadAlone() {
    database.getSchema().createVertexType("under").addSuperType("p");
    run("INSERT INTO under (id, x) VALUES (8000, 5)");
    assertThat(rows("SELECT x FROM p WHERE id IN (5, 8000) ORDER BY id")).containsExactly(List.of(5), List.of(5));
    final long before = recordsRead();
    assertThat(rows("SELECT x FROM ONLY p WHERE id IN (5, 6) ORDER BY id")).containsExactly(List.of(5), List.of(6));
    assertThat(recordsRead() - before).isEqualTo(2);
  }

  @Test
  void thePlanNamesTheIndex() {
    assertThat(plan("SELECT x FROM p WHERE id IN (5, 6)")).contains("FETCH FROM INDEX p[id] (id = key) for 2 keys");
    assertThat(plan("SELECT x FROM p WHERE id IN (5)")).contains("FETCH FROM INDEX p[id] (id = key)").doesNotContain("keys");
  }

  private void fails(final String state, final String where) {
    for (final String table : List.of("p", "plain"))
      assertThatThrownBy(() -> rows("SELECT id FROM " + table + " WHERE " + where)).as(where)
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo(state));
  }

  private long recordsRead() {
    return (Long) database.getStats().get("readRecord");
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private static List<Integer> keys(final int count) {
    return IntStream.range(0, count).boxed().toList();
  }

  private String plan(final String sql, final Object... parameters) {
    return rows("EXPLAIN " + sql, parameters).toString();
  }

  private List<List<Object>> rows(final String sql, final Object... parameters) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> (Object) row.getProperty(name)).toList());
      }
    }
    return rows;
  }
}

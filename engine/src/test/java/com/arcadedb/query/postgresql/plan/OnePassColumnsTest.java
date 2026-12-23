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
import com.arcadedb.database.Document;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A scan that reads several properties of a record locates them in one pass over its header (fork issue #692). The answers are those
 * of reading each column on its own.
 */
class OnePassColumnsTest extends TestHelper {
  private void sql(final String... statements) {
    database.transaction(() -> {
      for (final String statement : statements)
        database.command("sql", statement);
    });
  }

  private List<String> run(final String text) {
    try (final ResultSet rs = database.query("postgresql", text)) {
      final List<String> out = new ArrayList<>();
      while (rs.hasNext()) {
        final Result row = rs.next();
        out.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name)))
            .collect(Collectors.joining("|")));
      }
      return out;
    }
  }

  /** The source of a statement over one table, after the statement ran once. */
  private TableSource executed(final String text) {
    final Statement statement = StatementParser.parse(text);
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.of(new Object[0])).planQuery(statement);
    plan.execute(database);
    return (TableSource) plan.source();
  }

  @Test
  void theColumnsOfAStoredRecordAreLocatedInOnePass() {
    sql("CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.a INTEGER", "CREATE PROPERTY t.b STRING",
        "INSERT INTO t SET a = 1, b = 'one'", "INSERT INTO t SET a = 2, b = 'two'", "INSERT INTO t SET a = 3");

    assertThat(executed("SELECT a, b FROM t").onePassReads()).isEqualTo(3);
    // the column of the condition is one, read on its own; the two others of the rows that pass it are located together
    assertThat(executed("SELECT a, b, a FROM t WHERE b IS NOT NULL").onePassReads()).isZero();
    // one property is found by one walk anyway
    assertThat(executed("SELECT a FROM t").onePassReads()).isZero();
  }

  @Test
  void enumAndJsonbColumnsAreConvertedAfterOnePass() {
    database.transaction(() -> {
      database.command("postgresql", "CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')").close();
      database.command("postgresql", "CREATE TABLE m (n int, m mood, j jsonb)").close();
      database.command("postgresql", "INSERT INTO m (n, m, j) VALUES (1, 'happy', '{\"a\": [1, 2]}'), (2, 'sad', '[null, \"x\"]')")
          .close();
      database.command("postgresql", "INSERT INTO m (n) VALUES (3)").close();
    });

    assertThat(executed("SELECT n, m, j FROM m").onePassReads()).isEqualTo(3);
    assertThat(run("SELECT n, m, j FROM m")).containsExactlyElementsOf(List.of(columnByColumn("n", "m", "j")));
    // an enum compares by the order of its labels, and a jsonb operator reads the value
    assertThat(run("SELECT n FROM m WHERE m > 'sad'")).containsExactly("1");
    assertThat(run("SELECT j -> 'a', m FROM m WHERE n = 1")).containsExactly("[1, 2]|happy");
  }

  /** The rows as one column at a time gives them, which is never one pass. */
  private String[] columnByColumn(final String... names) {
    final List<List<String>> columns = new ArrayList<>();
    for (final String name : names)
      columns.add(run("SELECT " + name + " FROM m"));
    final String[] rows = new String[columns.get(0).size()];
    for (int i = 0; i < rows.length; i++) {
      final int row = i;
      rows[i] = columns.stream().map(column -> column.get(row)).collect(Collectors.joining("|"));
    }
    return rows;
  }

  @Test
  void highDictionaryIdsDoNotMakeALongArray() {
    database.transaction(() -> {
      for (int i = 0; i < 5_000; i++)
        database.getSchema().getDictionary().getIdByName("filler" + i, true);
    });
    sql("CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.k INTEGER", "CREATE PROPERTY t.late STRING",
        "CREATE PROPERTY t.later STRING", "CREATE INDEX ON t (k) UNIQUE", "INSERT INTO t SET k = 1, later = 'z', late = 'x', extra = 1",
        "INSERT INTO t SET k = 2, late = 'y'");
    assertThat(database.getSchema().getDictionary().getIdByName("late", false)).isGreaterThan(5_000);

    final TableSource source = executed("SELECT late, later, k FROM t WHERE k = 1");

    assertThat(source.onePassReads()).isEqualTo(1);
    assertThat(source.nameMatchLength()).isLessThanOrEqualTo(3);
    assertThat(run("SELECT late, later, k FROM t WHERE k = 1")).containsExactly("x|z|1");
    assertThat(run("SELECT later, late, k FROM t ORDER BY k")).containsExactly("z|x|1", "null|y|2");
  }

  @Test
  void aListenerThatFiltersALazyEdgeAwayRunsOnce() {
    sql("CREATE VERTEX TYPE v BUCKETS 1", "CREATE PROPERTY v.a INTEGER", "CREATE EDGE TYPE e BUCKETS 1",
        "CREATE PROPERTY e.w INTEGER", "CREATE PROPERTY e.note STRING", "CREATE INDEX ON v (a) UNIQUE", "CREATE VERTEX v SET a = 1",
        "CREATE VERTEX v SET a = 2");
    sql("ALTER TYPE e CUSTOM source_table = 'v'", "ALTER TYPE e CUSTOM target_table = 'v'",
        "CREATE EDGE e FROM (SELECT FROM v WHERE a = 1) TO (SELECT FROM v WHERE a = 2) SET note = 'n', w = 4");
    final String join = "SELECT e.w, e.note FROM v JOIN e ON e.source_id = v.rid WHERE v.a = 1";
    assertThat(run("EXPLAIN " + join)).anyMatch(line -> line.contains("WALK out EDGES e"));
    assertThat(run(join)).containsExactly("4|n");

    final AtomicInteger calls = new AtomicInteger();
    final AfterRecordReadListener filter = record -> {
      calls.incrementAndGet();
      return null;
    };
    database.getSchema().getType("e").getEvents().registerListener(filter);
    try {
      List<String> rows = null;
      RuntimeException failure = null;
      try {
        rows = run(join);
      } catch (final RuntimeException e) {
        failure = e;
      }
      assertThat(calls).as("the event runs once for the one edge").hasValue(1);
      // the walk takes an edge that an event filters away as one that is not there
      assertThat(failure).isNull();
      assertThat(rows).isEmpty();
    } finally {
      database.getSchema().getType("e").getEvents().unregisterListener(filter);
    }
  }

  @Test
  void lightweightEdgesHaveNoProperties() {
    lightweightEdges();
  }

  @Test
  void lightweightEdgesWithHighDictionaryIds() {
    database.transaction(() -> {
      for (int i = 0; i < 500; i++)
        database.getSchema().getDictionary().getIdByName("filler" + i, true);
    });
    lightweightEdges();
  }

  /** A lightweight edge has no record: each optional property of its super type is null, in a scan and in a walk. */
  private void lightweightEdges() {
    sql("CREATE VERTEX TYPE v BUCKETS 1", "CREATE PROPERTY v.a INTEGER", "CREATE INDEX ON v (a) UNIQUE",
        "CREATE EDGE TYPE base BUCKETS 1", "CREATE PROPERTY base.w INTEGER", "CREATE PROPERTY base.note STRING",
        "CREATE EDGE TYPE l EXTENDS base LIGHTWEIGHT", "ALTER TYPE base CUSTOM source_table = 'v'",
        "ALTER TYPE base CUSTOM target_table = 'v'", "ALTER TYPE l CUSTOM source_table = 'v'", "ALTER TYPE l CUSTOM target_table = 'v'",
        "CREATE VERTEX v SET a = 1", "CREATE VERTEX v SET a = 2");
    sql("CREATE EDGE l FROM (SELECT FROM v WHERE a = 1) TO (SELECT FROM v WHERE a = 2)");

    assertThat(run("SELECT w, note FROM l")).containsExactly("null|null");
    assertThat(run("SELECT w, note FROM base")).containsExactly("null|null");
    final String join = "SELECT e.w, e.note FROM v JOIN base e ON e.source_id = v.rid WHERE v.a = 1";
    assertThat(run("EXPLAIN " + join)).anyMatch(line -> line.contains("WALK out EDGES base"));
    assertThat(run(join)).containsExactly("null|null");
  }

  @Test
  void aMissingPropertyAndANullAreNullAndALaterDefaultIsNotApplied() {
    sql("CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.a INTEGER", "CREATE PROPERTY t.b STRING",
        "INSERT INTO t SET a = 1", "INSERT INTO t SET a = 2, b = null", "INSERT INTO t SET b = 'x'", "INSERT INTO t SET other = 1");
    sql("CREATE PROPERTY t.c INTEGER (default 7)", "INSERT INTO t SET a = 5");

    assertThat(run("SELECT a, b, c FROM t")).containsExactly("1|null|null", "2|null|null", "null|x|null", "null|null|null", "5|null|7");
    // the columns of the condition and those of the rest of the row are located apart
    assertThat(run("SELECT b, c FROM t WHERE a > 0 AND a < 9 AND b IS NULL")).containsExactly("null|null", "null|null", "null|7");
  }

  @Test
  void subtypesWithAnotherLayoutOfTheHeader() {
    sql("CREATE DOCUMENT TYPE base BUCKETS 1", "CREATE PROPERTY base.a INTEGER", "CREATE PROPERTY base.b STRING",
        "CREATE DOCUMENT TYPE sub EXTENDS base BUCKETS 1", "CREATE PROPERTY sub.z STRING", "INSERT INTO base SET a = 1, b = 'one'",
        "INSERT INTO sub SET z = 'z', b = 'two', a = 2", "INSERT INTO sub SET b = 'three', z = 'z'");

    assertThat(run("SELECT a, b FROM base ORDER BY b")).containsExactly("1|one", "null|three", "2|two");
    assertThat(run("SELECT b, a FROM base WHERE a IS NOT NULL AND b <> '' ORDER BY a")).containsExactly("one|1", "two|2");
  }

  @Test
  void valuesThatAreConvertedAfterTheyAreRead() {
    sql("CREATE DOCUMENT TYPE target BUCKETS 1", "CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.l LINK OF target",
        "CREATE PROPERTY t.items LIST OF STRING", "CREATE PROPERTY t.day STRING", "INSERT INTO target SET n = 1",
        "INSERT INTO t SET l = (SELECT FROM target), items = ['p', 'q'], day = '2024-03-01'");
    final String target = run("SELECT rid FROM target").get(0);

    assertThat(run("SELECT l, items, day FROM t")).containsExactly(target + "|[p, q]|2024-03-01");
  }

  @Test
  void recordsChangedInTheRunningTransaction() {
    sql("CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.a INTEGER", "CREATE PROPERTY t.b STRING",
        "INSERT INTO t SET a = 1, b = 'one'", "INSERT INTO t SET a = 2, b = 'two'");

    database.transaction(() -> {
      database.command("sql", "UPDATE t SET b = 'changed' WHERE a = 1");
      database.command("sql", "INSERT INTO t SET a = 3, b = 'new'");
      assertThat(run("SELECT a, b FROM t ORDER BY a")).containsExactly("1|changed", "2|two", "3|new");
      assertThat(run("SELECT b, a FROM t WHERE a > 0 AND b <> 'two' ORDER BY a")).containsExactly("changed|1", "new|3");
    });
  }

  @Test
  void aListenerThatHandsBackAnotherRecordIsRead() {
    sql("CREATE DOCUMENT TYPE t BUCKETS 1", "CREATE PROPERTY t.a INTEGER", "CREATE PROPERTY t.b STRING",
        "INSERT INTO t SET a = 1, b = 'stored'");
    final AfterRecordReadListener rewriter = record -> ((Document) record).modify().set("b", "rewritten");
    database.getSchema().getType("t").getEvents().registerListener(rewriter);
    try {
      assertThat(run("SELECT a, b FROM t")).containsExactly("1|rewritten");
    } finally {
      database.getSchema().getType("t").getEvents().unregisterListener(rewriter);
    }
  }

  @Test
  void verticesAndEdges() {
    sql("CREATE VERTEX TYPE v BUCKETS 1", "CREATE PROPERTY v.a INTEGER", "CREATE PROPERTY v.b STRING", "CREATE EDGE TYPE e BUCKETS 1",
        "CREATE PROPERTY e.w INTEGER", "CREATE PROPERTY e.note STRING", "CREATE VERTEX v SET a = 1, b = 'one'",
        "CREATE VERTEX v SET b = 'two', a = 2");
    sql("CREATE EDGE e FROM (SELECT FROM v WHERE a = 1) TO (SELECT FROM v WHERE a = 2) SET note = 'n', w = 4");

    assertThat(run("SELECT a, b FROM v ORDER BY a")).containsExactly("1|one", "2|two");
    assertThat(run("SELECT w, note FROM e")).containsExactly("4|n");
    assertThat(run("SELECT v.b, e.note, e.w FROM e JOIN v ON v.rid = e.target_id")).containsExactly("two|n|4");
  }
}

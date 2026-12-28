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
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A correlated aggregate whose groups do not fit the memory cap (fork issue #731): they are looked up in a temporary file, with
 * the answers of a large cap, and no file is left. The tables have no index, so a run for one key reads the whole table: the
 * records that a statement reads say whether the groups answered it.
 */
class CorrelatedGroupsSpillTest extends TestHelper {
  /** Far fewer bytes than the groups of {@code g} need. */
  private static final long SMALL = 100_000;
  private static final long LARGE = 1L << 30;
  private static final int  KEYS  = 3_000;
  /** The records of {@code g}, and of the outer table {@code o}. */
  private static final int  ROWS  = 2 * KEYS + 256;
  private static final int  OUTER = 600;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE g (k integer, s text, n numeric, d double precision, big bigint, v integer)")
        .close();
    database.command("postgresql", "CREATE TABLE o (i integer, k integer, s text, n numeric, f double precision, c text)")
        .close();
    database.transaction(() -> {
      for (int i = 0; i < 2 * KEYS; i++) {
        final int k = i % KEYS;
        // the groups of the NULL keys, which no row of the outer query is equal to
        final Object key = k % 101 == 7 ? null : k;
        database.command("postgresql", "INSERT INTO g VALUES ($1, $2, $3, $4, $5, $6)", key, key == null ? null : "s" + k,
            key == null ? null : k + ".50", key == null ? null : (double) k, key == null ? null : (long) k, i).close();
      }
      // 256 strings of one hash code: more than a block of the file, and every other one has no group
      for (int i = 0; i < 256; i++)
        database.command("postgresql", "INSERT INTO g (s, v) VALUES ($1, $2)", colliding(i - i % 2), i).close();
      for (int i = 0; i < OUTER; i++) {
        // keys that are not there from KEYS on, and NULL
        final Integer k = i % 53 == 5 ? null : i * 7 % (KEYS + 500);
        database.command("postgresql", "INSERT INTO o VALUES ($1, $2, $3, $4, $5, $6)", i, k, k == null ? null : "s" + k,
            k == null ? null : k + ".5", k == null ? null : (double) k, colliding(i % 256)).close();
      }
    });
  }

  private static String colliding(final int number) {
    final StringBuilder text = new StringBuilder(16);
    for (int bit = 7; bit >= 0; bit--)
      text.append((number >> bit & 1) == 0 ? "Aa" : "BB");
    return text.toString();
  }

  private static final class Run {
    List<String> rows;
    long         written;
    long         read;
    int          openAfter;
  }

  private Run run(final String sql, final long cap) {
    final Run run = new Run();
    final long before = (Long) database.getStats().get("readRecord");
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap)
          .planQuery(StatementParser.parse(sql)).execute(database)) {
        run.rows = new ArrayList<>();
        while (resultSet.hasNext()) {
          final Result result = resultSet.next();
          final StringBuilder row = new StringBuilder();
          for (final String name : result.getPropertyNames())
            row.append(Arrays.deepToString(new Object[] { result.getProperty(name) })).append('|');
          run.rows.add(row.toString());
        }
        run.rows.sort(null);
      }
      run.written = files.written();
      run.openAfter = files.openFiles();
    }
    run.read = (Long) database.getStats().get("readRecord") - before;
    return run;
  }

  private void assertNoFiles() {
    assertThat(new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION))).isEmpty();
  }

  /** The answers of the small cap are those of the large one, from groups in one file and not from a run for each key. */
  private void fromTheFile(final String sql) {
    final Run large = run(sql, LARGE);
    final Run small = run(sql, SMALL);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(small.rows).as(sql).hasSize(OUTER).isEqualTo(large.rows);
    // the first key runs on its own, one pass makes the groups, and the outer query reads its table once
    assertThat(small.read).as("records read by %s", sql).isLessThan(10L * ROWS);
    // one file for the groups of each subquery, kept until the statement ends
    assertThat(small.openAfter).as("files open after %s", sql).isEqualTo(sql.split("FROM g ", -1).length - 1);
    assertNoFiles();
  }

  /** The answers are right with no groups: a run for each key, and every file of the groups closed again. */
  private Run oneRunForEachKey(final String sql, final long cap) {
    final Run large = run(sql, LARGE);
    final Run small = run(sql, cap);
    assertThat(small.rows).as(sql).isNotEmpty().isEqualTo(large.rows);
    assertThat(small.read).as("records read by %s", sql).isGreaterThan(10L * ROWS);
    assertThat(small.openAfter).as("files open after %s", sql).isZero();
    assertNoFiles();
    return small;
  }

  @Test
  void numericAndTextKeysAndKeysWithoutAGroup() {
    for (final String condition : new String[] { "g.k = o.k", "g.s = o.s", "g.n = o.n", "g.d = o.f", "g.k = o.k AND g.s = o.s" })
      fromTheFile("SELECT o.i, (SELECT count(*) FROM g WHERE " + condition + "), (SELECT sum(v) FROM g WHERE " + condition
          + ") FROM o");
    fromTheFile("SELECT o.i, (SELECT coalesce(sum(v), 0) + count(*) * 1000000 + min(v) + max(v) FROM g WHERE g.k = o.k) FROM o");
    fromTheFile("SELECT o.i, (SELECT string_agg(s, ',') FROM g WHERE g.k = o.k) FROM o");
  }

  @Test
  void keysOfMixedNumberTypes() {
    for (final String condition : new String[] { "g.k = o.n", "g.k = o.f", "g.n = o.k", "g.big = o.k", "g.d = o.n",
        "g.k = o.n AND g.big = o.f" })
      fromTheFile("SELECT o.i, (SELECT count(*) FROM g WHERE " + condition + ") FROM o");
  }

  @Test
  void keysWithOneHashCodeInARunThatCrossesBlocks() {
    assertThat(colliding(0).hashCode()).isEqualTo(colliding(255).hashCode());
    fromTheFile("SELECT o.i, (SELECT sum(v) FROM g WHERE g.s = o.c), (SELECT count(*) FROM g WHERE g.s = o.c) FROM o");
  }

  @Test
  void twoGroupsThatBecomeOneKeyAreFoundInTheFile() {
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO g (big, v) VALUES (9007199254740992, 1), (9007199254740993, 2)").close();
      database.command("postgresql", "UPDATE o SET f = 9007199254740992 WHERE i = 3").close();
    });
    final Run run = oneRunForEachKey("SELECT o.i, (SELECT sum(v) FROM g WHERE g.big = o.f) FROM o WHERE o.i < 40", SMALL);
    assertThat(run.written).isPositive();
  }

  @Test
  void switchedOffFilesKeepOneRunForEachKey() {
    final String sql = "SELECT o.i, (SELECT sum(v) FROM g WHERE g.k = o.k) FROM o WHERE o.i < 40";
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      assertThat(oneRunForEachKey(sql, SMALL).written).isZero();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  /** The limit is reached at different points of the writing, by the GROUP BY or by the groups: the statement still answers. */
  @Test
  void overTheLimitOfTemporaryFilesTheKeysRunOneByOne() {
    database.transaction(() -> {
      for (int i = 0; i < 20_000; i++)
        database.command("postgresql", "INSERT INTO g (k, v) VALUES ($1, $2)", 10_000 + i, i).close();
    });
    final String sql = "SELECT o.i, (SELECT sum(v) FROM g WHERE g.k = o.k) FROM o WHERE o.i < 40";
    final long all = run(sql, SMALL).written;
    // the GROUP BY writes its rows and the groups are written twice, so a limit of half of that stops one of them
    assertThat(all).isGreaterThan(2L * 1024 * 1024);
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, all / 2 / (1024 * 1024));
    try {
      final Run limited = oneRunForEachKey(sql, SMALL);
      assertThat(limited.written).isPositive();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  /** A middle query that is planned again for each value of x, with the groups of the query inside it each time. */
  @Test
  void theGroupsOfAPlanThatIsThrownAwayAreClosed() {
    database.command("postgresql", "CREATE TABLE t (x integer, k integer)").close();
    database.transaction(() -> {
      for (int i = 0; i < 24; i++)
        database.command("postgresql", "INSERT INTO t VALUES ($1, $2)", i % 6, i).close();
    });
    for (final String end : new String[] { " LIMIT 1", "" }) {
      final String sql = "SELECT o.i, (SELECT sum((SELECT count(*) FROM g WHERE g.k = t.k)) FROM t WHERE t.x = o.i" + end
          + ") FROM o WHERE o.i < 6";
      final Run large = run(sql, LARGE);
      final Run small = run(sql, SMALL);
      assertThat(small.rows).as(sql).hasSize(6).isEqualTo(large.rows);
      assertThat(small.written).as("wrote files: %s", sql).isPositive();
      assertThat(small.openAfter).as("files open after %s", sql).isZero();
      assertNoFiles();
    }
  }

  /** The groups leave half of what is left of the limit, so a sort after them has room for its files. */
  @Test
  void theGroupsLeaveALaterSortItsShareOfTheLimit() {
    database.transaction(() -> {
      for (int i = 0; i < 20_000; i++)
        database.command("postgresql", "INSERT INTO g (k, s, v) VALUES ($1, $2, $3)", 10_000 + i, "y".repeat(40) + i, i).close();
    });
    final String sorted = "SELECT * FROM (SELECT o.i, repeat('x', 1000) || o.i AS w%s FROM o WHERE o.i < 600 ORDER BY w) z";
    final String sql = sorted.formatted(", (SELECT max(s) FROM g WHERE g.k = o.k) AS m");
    final Run large = run(sql, LARGE);
    final long all = run(sql, SMALL).written;
    final Run alone = run(sorted.formatted(""), SMALL);
    final long sort = alone.written;
    assertThat(sort).isGreaterThan(1024L * 1024);
    // room for the groups, and not for the groups and all of the sort
    final long limit = (all - 1) / (1024 * 1024);
    assertThat(limit * 1024 * 1024).isBetween(all - sort, all);
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, limit);
    try {
      final Run limited = run(sql, SMALL);
      assertThat(limited.rows).isEqualTo(large.rows);
      // the groups were given up, and only the rows of the derived table are still in a file
      assertThat(limited.read).isGreaterThan(10L * ROWS);
      assertThat(limited.openAfter).isEqualTo(alone.openAfter);
      assertNoFiles();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  /** The groups are made again for each run of the query around them: all of them share one half of the limit. */
  @Test
  void groupsThatAreMadeAgainShareOneHalfOfTheLimit() {
    database.command("postgresql", "CREATE TABLE t (x integer, k integer)").close();
    database.transaction(() -> {
      for (int i = 0; i < 160; i++)
        database.command("postgresql", "INSERT INTO t VALUES ($1, $2)", i % 40, i).close();
    });
    final String sorted = "SELECT * FROM (SELECT o.i, repeat('x', 1000) || o.i AS w%s FROM o WHERE o.i < 600 ORDER BY w) z";
    final String sql = sorted.formatted(", (SELECT sum((SELECT count(*) FROM g WHERE g.k = t.k)) FROM t WHERE t.x = o.i) AS m");
    final Run large = run(sql, LARGE);
    final long all = run(sql, SMALL).written;
    final long sort = run(sorted.formatted(""), SMALL).written;
    final long limit = 2 * sort / (1024 * 1024) + 1;
    // with no share, the groups of the 40 runs would leave nothing of this limit for the sort
    assertThat(all - sort).isGreaterThan(2 * limit * 1024 * 1024);
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, limit);
    try {
      final Run limited = run(sql, SMALL);
      assertThat(limited.rows).hasSize(OUTER).isEqualTo(large.rows);
      // the rows of this sort are a few bytes wider: they have the sum
      assertThat(limited.written).isBetween(sort + 1, sort + OUTER * 20 + limit * 1024 * 1024 / 2);
      assertNoFiles();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  @Test
  void optionalStepsShareHalfOfWhatIsLeftAndDoNotCountAsNeeded() {
    final byte[] bytes = new byte[256 * 1024];
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final TemporaryFiles.TemporaryFile file = files.create();
      files.optional(() -> {
        file.append(bytes, 0, bytes.length);
        assertThat(files.wroteWhatItNeeds()).as("inside the step its bytes count").isTrue();
      });
      assertThat(files.wroteWhatItNeeds()).isFalse();
      // the second step has the other quarter, and not half of the 768 KiB that are left
      files.optional(() -> file.append(bytes, 0, bytes.length - 1000));
      assertThatThrownBy(() -> files.optional(() -> file.append(bytes, 0, 1001)))
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53400"));
      // the half of the steps that need their files
      file.append(bytes, 0, bytes.length);
      file.append(bytes, 0, bytes.length);
      assertThat(files.wroteWhatItNeeds()).isTrue();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  @Test
  void keysOfTwoNumbersRarelyShareAHash() {
    final Set<Integer> hashes = new HashSet<>();
    for (int a = 0; a < 300; a++)
      for (int b = 0; b < 300; b++)
        hashes.add(GroupStore.hashOf(List.of(a, b)));
    assertThat(hashes).hasSizeGreaterThan(300 * 300 * 99 / 100);
  }

  @Test
  void anErrorLeavesNoFile() {
    // in the outer query, after the groups are in their file
    assertThatThrownBy(() -> run("SELECT o.i, (SELECT sum(v) FROM g WHERE g.k = o.k), 1 / (o.i - 500) FROM o", SMALL))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    assertNoFiles();
    // in a group that no row asks for, while the groups are written: given up
    database.transaction(() -> database.command("postgresql", "INSERT INTO g (k, v) VALUES (100000, 0)").close());
    final Run run = oneRunForEachKey("SELECT o.i, (SELECT 1000 / sum(v + 1 - 1) FROM g WHERE g.k = o.k) FROM o WHERE o.i < 40", SMALL);
    assertThat(run.written).isPositive();
  }
}

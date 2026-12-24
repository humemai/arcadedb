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
import com.arcadedb.database.Database;
import com.arcadedb.database.ImmutableDocument;
import com.arcadedb.database.Record;
import com.arcadedb.database.RecordEvents;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The rows that an {@code UPDATE} or a {@code DELETE} keeps until it writes them (fork issue #715). */
class MatchedRowsOfAWriteTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id integer PRIMARY KEY, v integer, s text)").close();
    database.transaction(() -> {
      for (int i = 0; i < 500; i++)
        database.command("postgresql", "INSERT INTO t VALUES ($1, $2, $3)", i, i % 5, "text " + i).close();
    });
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  /** A record of a scan is a view of its page; one that owns its content is not, and answers and writes the same. */
  @Test
  void aRecordOwnsItsContentWithoutThePage() {
    database.transaction(() -> {
      int records = 0;
      for (final Iterator<Record> scan = database.iterateType("t", false); scan.hasNext(); ++records) {
        final ImmutableDocument record = (ImmutableDocument) scan.next();
        final var before = record.toMap();
        assertThat(record.getBuffer().getContent().length).isGreaterThan(record.getBuffer().size());

        final int size = record.ownContent();
        assertThat(record.getBuffer().getContent()).hasSize(size);
        assertThat(record.ownContent()).isEqualTo(size);
        assertThat(record.toMap()).isEqualTo(before);
        record.modify().set("s", "new " + record.getInteger("id")).save();
      }
      assertThat(records).isEqualTo(500);
    });
    assertThat(rows("SELECT count(*) FROM t WHERE s = 'new ' || id")).containsExactly("500");
  }

  @Test
  void anUpdateOfTheColumnThatItFiltersOnChangesEachRowOnce() {
    database.command("postgresql", "CREATE INDEX tv ON t (v)").close();
    database.transaction(() -> assertThat(rows("UPDATE t SET v = v + 1 WHERE v >= 0")).containsExactly("500"));
    assertThat(rows("SELECT v, count(*) FROM t GROUP BY v ORDER BY v")).containsExactly("1|100", "2|100", "3|100", "4|100", "5|100");
    database.transaction(() -> assertThat(rows("DELETE FROM t WHERE v > 1 RETURNING v")).hasSize(400));
    assertThat(rows("SELECT count(*) FROM t")).containsExactly("100");
  }

  /** 300 rows of 256 KB are over the 64 MiB that such a list has at the least. */
  @Test
  void theRowsCountAgainstTheMemoryOfTheStatement() {
    database.command("postgresql", "CREATE TABLE big (id integer, s text)").close();
    final String text = "x".repeat(256 * 1024);
    for (int i = 0; i < 300; i += 50) {
      final int from = i;
      database.transaction(() -> {
        for (int j = from; j < from + 50; j++)
          database.command("postgresql", "INSERT INTO big VALUES ($1, $2)", j, text).close();
      });
    }
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try {
      for (final String sql : new String[] { "UPDATE big SET id = id + 1", "DELETE FROM big WHERE id >= 0",
          "DELETE FROM big USING t WHERE big.id = t.id", "UPDATE big SET s = big.s || 'x' FROM t WHERE big.id = t.id",
          "MERGE INTO big USING t ON big.id = t.id WHEN MATCHED THEN UPDATE SET id = big.id",
          "INSERT INTO big SELECT id, s FROM big", "INSERT INTO big SELECT id, s FROM big WHERE id < 100 RETURNING s || '1', s || '2'",
          // the records are under the limit, the rows of the answer are not
          "DELETE FROM big WHERE id < 100 RETURNING s || '1', s || '2'", "UPDATE big SET id = id WHERE id < 100 RETURNING s || '1', s || '2'",
          "UPDATE big SET id = big.id FROM t WHERE big.id = t.id AND t.id < 100 RETURNING s || '1', s || '2', s || '3'" })
        assertThatThrownBy(() -> database.transaction(() -> rows(sql)), sql)
            .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
      database.transaction(() -> assertThat(rows("DELETE FROM big WHERE id < 100")).containsExactly("100"));
      // rows that no clause writes are not kept
      database.transaction(() -> assertThat(rows("MERGE INTO big USING t ON big.id = t.id WHEN MATCHED AND big.s = '' THEN DELETE "
          + "WHEN MATCHED THEN DO NOTHING")).containsExactly("0"));
      // a returned value that is the inserted one is one value in memory
      assertThatThrownBy(() -> database.transaction(() -> {
        assertThat(rows("INSERT INTO big SELECT id, s FROM big WHERE id < 200 RETURNING s")).hasSize(100);
        throw new IllegalStateException("taken back");
      })).hasMessageContaining("taken back");
      // the rows of a new table go to a file
      database.command("postgresql", "CREATE TABLE copy AS SELECT * FROM big").close();
      assertThat(rows("SELECT count(*), sum(id) FROM copy")).isEqualTo(rows("SELECT count(*), sum(id) FROM big"));
      // one text for all the rows is one text in memory: 280 times 256 KB would be over the limit
      try (final ResultSet updated = database.command("postgresql", "UPDATE t SET s = $1 WHERE id < 280", text)) {
        assertThat((Object) updated.next().getProperty("count")).hasToString("280");
      }
    } finally {
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
    assertThat(rows("SELECT count(*), min(id) FROM big")).containsExactly("200|100");
  }

  /** An error in the middle of the rows leaves no table behind, whoever owns the transaction (fork issue #750). */
  @Test
  void aTableWhoseQueryFailsIsNotLeftBehind() {
    final String fails = "CREATE TABLE copy AS SELECT id, 10 / (id - 300) AS q FROM t";
    assertThatThrownBy(() -> rows(fails)).hasMessageContaining("division by zero");
    assertThat(database.getSchema().existsType("copy")).isFalse();

    assertThatThrownBy(() -> database.transaction(() -> rows(fails))).hasMessageContaining("division by zero");
    assertThat(database.getSchema().existsType("copy")).isFalse();

    // the caller goes on in its transaction: what it wrote before stays, the table does not
    database.begin();
    rows("DELETE FROM t WHERE id = 0");
    assertThatThrownBy(() -> rows(fails)).hasMessageContaining("division by zero");
    assertThat(database.getSchema().existsType("copy")).isFalse();
    rows("CREATE TABLE copy AS SELECT id, 10 / (id - 300) AS q FROM t WHERE id < 300");
    database.commit();
    assertThat(rows("SELECT count(*) FROM t")).containsExactly("499");
    assertThat(rows("SELECT count(*) FROM copy")).containsExactly("299");

    // a table that is there stops the statement before its query runs
    assertThatThrownBy(() -> rows(fails)).hasMessageContaining("already exists");
    rows(fails.replace("TABLE copy", "TABLE IF NOT EXISTS copy"));

    // a table of the name that the block has dropped comes back with the block
    rows("BEGIN");
    rows("DROP TABLE copy");
    assertThatThrownBy(() -> rows(fails)).hasMessageContaining("division by zero");
    rows("ROLLBACK");
    assertThat(rows("SELECT count(*) FROM copy")).containsExactly("299");
  }

  /** Another session makes a table of the name while the query of a CREATE TABLE AS runs (fork issue #750). */
  @Test
  void aTableMadeWhileTheQueryRunsIsSeen() {
    for (final String sql : new String[] { "CREATE TABLE copy (id integer)", "CREATE TABLE IF NOT EXISTS copy (id integer)" }) {
      final CreateTablePlan plan = new CreateTablePlan(database, RelationalCatalog.of(database),
          (CreateTableStatement) StatementParser.parse(sql));
      final Runnable query = () -> rows("CREATE TABLE copy (other integer)");
      if (sql.contains("IF NOT EXISTS"))
        plan.execute(query);
      else
        assertThatThrownBy(() -> plan.execute(query)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).isEqualTo("42P07"));
      assertThat(plan.created()).isNull();
      assertThat(rows("SELECT count(other) FROM copy")).containsExactly("0");
      rows("DROP TABLE copy");
    }
  }

  /** Where no file may be written, the rows of the query count while they are made (fork issue #750). */
  @Test
  void withoutTemporaryFilesTheQueryOfAWriteHasALimit() {
    database.command("postgresql", "CREATE TABLE sorted (id integer, s text)").close();
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0);
    try {
      for (final String sql : new String[] { "INSERT INTO sorted SELECT id, repeat('x', 100000) FROM t ORDER BY id",
          "CREATE TABLE copy AS SELECT id, repeat('x', 100000) AS s FROM t" })
        assertThatThrownBy(() -> rows(sql), sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).isEqualTo("53200"));
      assertThat(database.getSchema().existsType("copy")).isFalse();
      // over the limit of a sort that could write files, under the one of an answer
      rows("INSERT INTO sorted SELECT id, repeat('x', 100000) FROM t WHERE id < 50 ORDER BY id");
      rows("CREATE TABLE copy AS SELECT * FROM sorted ORDER BY id DESC");
    } finally {
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
    assertThat(rows("SELECT count(*) FROM copy")).containsExactly("50");
  }

  /** Another transaction changes a row that the statement has read and not yet written: its change is not lost. */
  @Test
  void aChangeCommittedBetweenTheReadAndTheWriteIsNotOverwritten() {
    // two rows or fewer on a page of 64 KB
    database.command("postgresql", "CREATE TABLE a (id integer, v integer, s text)").close();
    database.transaction(() -> rows("INSERT INTO a SELECT id, 0, repeat('x', 30000) FROM t WHERE id < 20"));
    for (final String sql : new String[] { "UPDATE a SET v = v + 1", "DELETE FROM a WHERE v = 0" }) {
      final AtomicBoolean once = new AtomicBoolean(true);
      final int[] other = new int[1];
      final Predicate<Record> first = record -> {
        if (once.getAndSet(false)) {
          // a row on another page than the first that is written
          other[0] = record.asDocument().getInteger("id") < 10 ? 19 : 0;
          final Thread writer = new Thread(() -> database.transaction(() -> rows("UPDATE a SET v = 1000 WHERE id = " + other[0])));
          writer.start();
          try {
            writer.join();
          } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
          }
        }
        return true;
      };
      final BeforeRecordUpdateListener update = first::test;
      final BeforeRecordDeleteListener delete = first::test;
      final RecordEvents events = database.getSchema().getType("a").getEvents();
      events.registerListener(update);
      events.registerListener(delete);
      try {
        assertThatThrownBy(() -> {
          database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
          try {
            rows(sql);
            database.commit();
          } finally {
            if (database.isTransactionActive())
              database.rollback();
          }
        }, sql).hasStackTraceContaining(ConcurrentModificationException.class.getSimpleName());
      } finally {
        events.unregisterListener(update);
        events.unregisterListener(delete);
      }
      assertThat(rows("SELECT v FROM a WHERE id = " + other[0])).as(sql).containsExactly("1000");
      database.transaction(() -> rows("UPDATE a SET v = 0"));
    }
  }
}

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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.engine.ComponentFile;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.event.BeforeRecordReadListener;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fork issue #1096: a property that openCypher or sql wrote without declaring it is a column. */
class PostgreSQLUndeclaredColumnTest extends TestHelper {
  private static final String KEY = "postgresql_undeclared";

  private List<String> query(final String language, final String statement) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.query(language, statement)) {
      while (result.hasNext()) {
        final Result row = result.next();
        final StringBuilder text = new StringBuilder();
        for (final String name : row.getPropertyNames())
          if (!"id".equals(name) && !name.startsWith("@"))
            text.append(text.isEmpty() ? "" : " ").append(name).append('=').append(row.<Object>getProperty(name));
        rows.add(text.toString());
      }
    }
    return rows;
  }

  private List<String> rows(final String statement) {
    return query("postgresql", statement);
  }

  private List<String> types(final String table) {
    return rows("SELECT column_name, data_type FROM information_schema.columns WHERE table_name = '" + table
        + "' AND column_name <> 'id' ORDER BY ordinal_position");
  }

  private List<String> columns(final String table) {
    return types(table).stream().map(row -> row.substring("column_name=".length(), row.indexOf(' '))).toList();
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void sql(final String statement) {
    database.transaction(() -> database.command("sql", statement).close());
  }

  private void cypher(final String statement) {
    database.transaction(() -> database.command("opencypher", statement).close());
  }

  private Object saved(final String type) {
    return database.getSchema().getType(type).getCustomValue(KEY);
  }

  /** The records that {@code work} reads. */
  private int recordsRead(final Runnable work) {
    final AtomicInteger read = new AtomicInteger();
    final AfterRecordReadListener count = record -> {
      read.incrementAndGet();
      return record;
    };
    database.getEvents().registerListener(count);
    try {
      work.run();
    } finally {
      database.getEvents().unregisterListener(count);
    }
    return read.get();
  }

  @Test
  void whatOpenCypherWroteIsSelectedFilteredInsertedAndUpdated() {
    cypher("CREATE (:person {name: 'Ada', age: 36}), (:person {name: 'Bob', city: 'Oslo'})");

    assertThat(types("person")).containsExactly("column_name=name data_type=text", "column_name=age data_type=integer",
        "column_name=city data_type=text");
    assertThat(rows("SELECT * FROM person ORDER BY name")).containsExactly("name=Ada age=36 city=null",
        "name=Bob age=null city=Oslo");
    assertThat(rows("SELECT name FROM person WHERE age > 30")).containsExactly("name=Ada");

    run("INSERT INTO person (name, age) VALUES ('Cy', 20)");
    run("UPDATE person SET city = 'Rome', age = age + 1 WHERE name = 'Ada'");
    run("DELETE FROM person WHERE name = 'Bob'");
    assertThatThrownBy(() -> run("UPDATE person SET nick = 'a'")).hasMessageContaining("does not exist");

    assertThat(query("sql", "SELECT name, age, city FROM person ORDER BY name"))
        .containsExactly("name=Ada age=37 city=Rome", "name=Cy age=20 city=null");
    assertThat(database.getSchema().getType("person").getPropertyNames()).isEmpty();
  }

  @Test
  void theListIsReadOnceAndAgainOnAnalyze() {
    cypher("CREATE (:t {a: 1}), (:u {x: 1})");
    assertThat(rows("SELECT * FROM t")).containsExactly("a=1");
    final Object list = saved("t");
    assertThat(list.toString()).contains("\"a\"");
    cypher("CREATE (:t {b: true}), (:u {y: 1})");
    assertThat(columns("t")).containsExactly("a");
    reopenDatabase();
    assertThat(recordsRead(() -> assertThat(columns("t")).containsExactly("a"))).isZero();
    assertThat(saved("t")).isEqualTo(list);

    run("ANALYZE t");
    assertThat(columns("t")).containsExactly("a", "b");
    assertThat(columns("u")).containsExactly("x");
    run("ANALYZE");
    assertThat(columns("u")).containsExactly("x", "y");
    cypher("CREATE (:t {c: 1})");
    run("VACUUM t");
    assertThat(columns("t")).containsExactly("a", "b");
    run("VACUUM ANALYZE t");
    assertThat(columns("t")).containsExactly("a", "b", "c");
    cypher("CREATE (:t {d: 1})");
    // the columns that a column list names are looked up after the records are read
    run("ANALYZE t (d)");
    assertThat(columns("t")).containsExactly("a", "b", "c", "d");
    // a name that no record has any more goes
    sql("DELETE FROM t WHERE d = 1");
    run("ANALYZE t");
    assertThat(columns("t")).containsExactly("a", "b", "c");
  }

  @Test
  void aValueOfAnotherKindThanTheColumnIsRefusedUntilAnalyze() {
    cypher("CREATE (:t {a: 1})");
    assertThat(types("t")).containsExactly("column_name=a data_type=integer");
    cypher("CREATE (:t {a: 'one'})");

    assertThatThrownBy(() -> rows("SELECT a FROM t")).hasMessageContaining("ANALYZE t");
    run("ANALYZE t");
    assertThat(types("t")).containsExactly("column_name=a data_type=jsonb");
    assertThat(rows("SELECT a FROM t ORDER BY a::text")).containsExactly("a=one", "a=1");
  }

  @Test
  void kindsThatDoNotAgreeAreJsonb() {
    database.command("sql", "CREATE DOCUMENT TYPE d").close();
    sql("INSERT INTO d SET v = 1");
    sql("INSERT INTO d SET v = 'one'");

    assertThat(types("d")).containsExactly("column_name=v data_type=jsonb");
    run("INSERT INTO d (v) VALUES ('{\"k\": [2]}')");
    run("INSERT INTO d (v) VALUES ('7')");
    assertThat(query("sql", "SELECT v FROM d")).containsExactly("v=1", "v=one", "v={k=[2]}", "v=7");
    assertThatThrownBy(() -> run("INSERT INTO d (v) VALUES ('null'::jsonb)")).hasMessageContaining("keeps no JSON null");
    run("UPDATE d SET v = NULL");
    assertThat(rows("SELECT count(*) AS n FROM d WHERE v IS NULL")).containsExactly("n=4");
  }

  @Test
  void listsDatesAndTimesOfOpenCypher() {
    cypher("CREATE (:t {l: [1, 2], at: localdatetime('2027-01-01T10:00:00'), d: date('2027-01-01'), z: "
        + "datetime('2027-01-01T10:00:00+02:00'), f: 1.5, dur: duration('P1D'), lt: localtime('10:11:12')})");

    assertThat(types("t")).containsExactlyInAnyOrder("column_name=l data_type=jsonb",
        "column_name=at data_type=timestamp without time zone", "column_name=d data_type=date",
        "column_name=z data_type=timestamp with time zone", "column_name=f data_type=double precision",
        "column_name=dur data_type=text", "column_name=lt data_type=time without time zone");
    assertThat(rows("SELECT l, at, d, f, lt FROM t WHERE d = '2027-01-01'")).containsExactly(
        "l=[1, 2] at=2027-01-01T10:00 d=2027-01-01 f=1.5 lt=10:11:12");
    run("UPDATE t SET z = '2027-02-01 00:00:00+00', at = '2027-02-01 01:02:03', d = '2027-02-02', lt = '01:02:03'");
    assertThat(query("opencypher", "MATCH (n:t) RETURN n.d.day AS d, n.z.month AS z, n.at.hour AS at, n.lt.hour AS lt"))
        .containsExactly("d=2 z=2 at=1 lt=1");
    assertThat(rows("SELECT * FROM t")).hasSize(1);
    assertThatThrownBy(() -> run("UPDATE t SET dur = 'P2D'")).hasMessageContaining("cannot be written");
  }

  @Test
  void linksAreTextAndNotWritten() {
    cypher("CREATE (:a {name: 'x'})");
    database.command("sql", "CREATE DOCUMENT TYPE d").close();
    sql("INSERT INTO d SET r = (SELECT FROM a)[0].@rid");

    assertThat(types("d")).containsExactly("column_name=r data_type=text");
    assertThat(rows("SELECT r FROM d").getFirst()).startsWith("r=#");
    assertThatThrownBy(() -> run("UPDATE d SET r = '#1:0'")).hasMessageContaining("cannot be written");
  }

  @Test
  void idSourceIdAndAPropertyWithTheNameOfASyntheticColumn() {
    cypher("CREATE (:p {id: 7, rid: 'r'})-[:knows {source_id: 'mine'}]->(:p {id: 8})");

    assertThat(rows("SELECT id, rid_ FROM p ORDER BY id")).containsExactly("rid_=r", "rid_=null");
    assertThat(rows("SELECT rid FROM p ORDER BY id")).allSatisfy(row -> assertThat(row).startsWith("rid=#"));
    assertThat(rows("SELECT source_id_ FROM knows")).containsExactly("source_id_=mine");
    run("UPDATE knows SET source_id_ = 'yours'");
    assertThat(query("sql", "SELECT source_id FROM knows")).containsExactly("source_id=yours");
  }

  @Test
  void aViewOverIdKeepsItsMeaning() {
    cypher("CREATE (:p {n: 1})");
    // a type with no record yet, which a view reads too
    database.command("sql", "CREATE DOCUMENT TYPE e").close();
    run("CREATE VIEW v AS SELECT id AS key FROM p");
    run("CREATE VIEW w AS SELECT id AS key FROM e");
    final String recordId = rows("SELECT key FROM v").getFirst();
    assertThat(recordId).startsWith("key=#");

    cypher("MATCH (n:p) SET n.id = 7");
    sql("INSERT INTO e SET id = 8");
    run("ANALYZE");
    assertThat(rows("SELECT key FROM v")).containsExactly(recordId);
    assertThat(rows("SELECT id_ FROM p")).containsExactly("id_=7");
    assertThat(rows("SELECT key FROM w").getFirst()).startsWith("key=#");
    assertThat(rows("SELECT id_ FROM e")).containsExactly("id_=8");
    // and after a restart
    reopenDatabase();
    run("ANALYZE");
    assertThat(rows("SELECT key FROM v")).containsExactly(recordId);
  }

  @Test
  void inheritedTypesShareTheirColumns() {
    database.command("sql", "CREATE DOCUMENT TYPE a").close();
    database.command("sql", "CREATE DOCUMENT TYPE b EXTENDS a").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS b").close();
    sql("INSERT INTO a SET x = 1");
    assertThat(columns("c")).containsExactly("x");
    sql("INSERT INTO c SET y = 1");
    // of one table, and so of every type whose columns it shows or inherits
    run("ANALYZE a");
    assertThat(columns("a")).containsExactly("x", "y");
    assertThat(columns("b")).containsExactly("x", "y");
  }

  @Test
  void aTableOfCreateTableHasOnlyItsDeclaredColumns() {
    run("CREATE TABLE c (name text)");
    run("INSERT INTO c VALUES ('a')");
    sql("UPDATE c SET extra = 1");
    run("ANALYZE c");

    assertThat(rows("SELECT * FROM c")).containsExactly("name=a");
    assertThat(saved("c")).isNull();
  }

  @Test
  void anEmptyTypeIsReadAgain() {
    database.command("sql", "CREATE DOCUMENT TYPE d").close();
    assertThat(columns("d")).isEmpty();
    assertThat(saved("d")).isNull();
    sql("INSERT INTO d SET a = 1");
    assertThat(columns("d")).containsExactly("a");
    sql("DELETE FROM d");
    run("ANALYZE d");
    assertThat(saved("d")).isNull();
    sql("INSERT INTO d SET b = 1");
    assertThat(columns("d")).containsExactly("b");
  }

  @Test
  void whatNeedsADeclaredPropertyIsRefused() {
    cypher("CREATE (:t {a: 1})");
    assertThat(columns("t")).containsExactly("a");
    for (final String statement : List.of("ALTER TABLE t DROP COLUMN a", "CREATE INDEX ON t (a)", "CREATE UNIQUE INDEX ON t (a)", "COMMENT ON COLUMN t.a IS 'x'",
        "CREATE TABLE r (a int REFERENCES t (a))", "ALTER TABLE t RENAME COLUMN a TO b"))
      assertThatThrownBy(() -> run(statement)).as(statement).isInstanceOf(RuntimeException.class);
    assertThat(database.getSchema().getType("t").getPropertyNames()).isEmpty();
  }

  @Test
  void addColumnDeclaresANameThatRecordsHold() {
    cypher("CREATE (:t {a: 1, extra: 'kept'})");
    assertThat(columns("t")).containsExactly("a", "extra");
    run("ALTER TABLE t ADD COLUMN extra text");
    assertThat(database.getSchema().getType("t").existsProperty("extra")).isTrue();
    assertThat(rows("SELECT * FROM t")).containsExactly("extra=kept a=1");
  }

  @Test
  void whatAnOpenTransactionDeletedOrWroteIsNotSaved() {
    cypher("CREATE (:t {a: 1}), (:t {b: 2})");
    database.begin();
    database.command("sql", "DELETE FROM t WHERE a = 1").close();
    assertThat(rows("SELECT * FROM t")).containsExactly("b=2");
    assertThat(saved("t")).isNull();
    database.rollback();
    assertThat(columns("t")).containsExactlyInAnyOrder("a", "b");
  }

  @Test
  void analyzeInATransactionThatChangedTheTypeDropsNoColumn() {
    cypher("CREATE (:t {a: 1}), (:t {b: 2})");
    assertThat(columns("t")).containsExactlyInAnyOrder("a", "b");
    database.begin();
    database.command("sql", "DELETE FROM t WHERE a = 1").close();
    database.command("opencypher", "CREATE (:t {c: 3})").close();
    run("ANALYZE t");
    assertThat(columns("t")).containsExactlyInAnyOrder("a", "b", "c");
    database.rollback();
    assertThat(columns("t")).containsExactlyInAnyOrder("a", "b", "c");
  }

  @Test
  void aReadOnlyDatabaseReadsTheRecordsOnceAndSavesNothing() {
    cypher("CREATE (:t {a: 1})");
    database.close();
    database = factory.open(ComponentFile.MODE.READ_ONLY);
    try {
      assertThat(rows("SELECT a FROM t")).containsExactly("a=1");
      assertThat(saved("t")).isNull();
      // one read of the row that the statement answers, none for the columns
      assertThat(recordsRead(() -> rows("SELECT a FROM t"))).isEqualTo(1);
      database.query("postgresql", "ANALYZE t").close();
      assertThat(rows("SELECT a FROM t")).containsExactly("a=1");
    } finally {
      database.close();
      database = factory.open();
    }
  }

  @Test
  void aReadOnlyTransactionSelects() {
    cypher("CREATE (:t {a: 1})");
    database.begin();
    PostgreSQLQueryEngine.markTransactionReadOnly(database);
    assertThat(rows("SELECT a FROM t")).containsExactly("a=1");
    database.commit();
  }

  @Test
  void aListThatCannotBeSavedIsUsed() {
    cypher("CREATE (:t {a: 1})");
    final LocalDatabase local = (LocalDatabase) database;
    final DatabaseInternal previous = local.getWrappedDatabaseInstance();
    local.setWrappedDatabaseInstance((DatabaseInternal) Proxy.newProxyInstance(DatabaseInternal.class.getClassLoader(),
        new Class<?>[] { DatabaseInternal.class }, (proxy, method, args) -> {
          if ("limitsSchemaDocumentSize".equals(method.getName()))
            return true;
          if ("refuseSchemaDocumentSize".equals(method.getName()))
            return (long) args[1] > 0 ? "no room" : null;
          try {
            return method.invoke(local, args);
          } catch (final InvocationTargetException e) {
            throw e.getCause();
          }
        }));
    try {
      assertThat(rows("SELECT a FROM t")).containsExactly("a=1");
      assertThat(saved("t")).isNull();
      cypher("CREATE (:t {b: 1})");
      run("ANALYZE t");
      assertThat(columns("t")).containsExactly("a", "b");
    } finally {
      local.setWrappedDatabaseInstance(previous);
    }
  }

  @Test
  void theFirstReadOfTheRecordsEndsWithTheTimeOfTheStatement() {
    cypher("UNWIND range(1, 300) AS i CREATE (:t {a: i})");
    UndeclaredColumns.testHookPerRecord = () -> LockSupport.parkNanos(2_000_000L);
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 100L);
    try {
      assertThatThrownBy(() -> rows("SELECT * FROM t LIMIT 0")).hasMessageContaining("statement timeout");
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 0L);
      UndeclaredColumns.testHookPerRecord = null;
    }
    assertThat(saved("t")).isNull();
    assertThat(columns("t")).containsExactly("a");
  }

  @Test
  void aCatalogWhoseReadFailedIsNotKept() {
    cypher("CREATE (:t {a: 1})");
    final AtomicBoolean fail = new AtomicBoolean(true);
    UndeclaredColumns.testHookPerRecord = () -> {
      if (fail.getAndSet(false))
        throw new IllegalStateException("not readable now");
    };
    try {
      rows("SELECT * FROM t");
      assertThat(rows("SELECT * FROM t")).containsExactly("a=1");
    } finally {
      UndeclaredColumns.testHookPerRecord = null;
    }
  }

  @Test
  void concurrentFirstStatementsAllSeeTheColumns() {
    cypher("UNWIND range(1, 500) AS i CREATE (:t {a: i}), (:u {b: i})");
    final List<CompletableFuture<List<String>>> first = new ArrayList<>();
    for (int i = 0; i < 8; i++)
      first.add(CompletableFuture.supplyAsync(() -> rows("SELECT a, b FROM t, u WHERE a = 1 AND b = 1")));
    for (final CompletableFuture<List<String>> each : first)
      assertThat(each.join()).containsExactly("a=1 b=1");
  }

  @Test
  void analyzeRefreshesNoListOfATableTheUserMayNotRead() {
    cypher("CREATE (:t {a: 1})");
    assertThat(columns("t")).containsExactly("a");
    final Object list = saved("t");
    cypher("CREATE (:t {b: 1})");
    asUser(Set.of("t"), false, () -> {
      try (final ResultSet result = database.command("postgresql", "ANALYZE t")) {
        assertThat(result.getExecutionPlan().orElseThrow().prettyPrint(0, 2)).contains("permission denied to analyze \"t\"");
      }
      // nor is the user told what the table has
      run("ANALYZE t (missing)");
      run("ANALYZE");
    });
    assertThat(saved("t")).isEqualTo(list);
    asUser(Set.of("t"), true, () -> run("ANALYZE t"));
    assertThat(columns("t")).containsExactly("a", "b");
  }

  @Test
  void aListThatCouldNotBePublishedIsAnError() {
    cypher("CREATE (:t {a: 1})");
    final LocalDatabase local = (LocalDatabase) database;
    final DatabaseInternal previous = local.getWrappedDatabaseInstance();
    local.setWrappedDatabaseInstance((DatabaseInternal) Proxy.newProxyInstance(DatabaseInternal.class.getClassLoader(),
        new Class<?>[] { DatabaseInternal.class }, (proxy, method, args) -> {
          try {
            final Object result = method.invoke(local, args);
            if ("recordFileChanges".equals(method.getName()))
              throw new IllegalStateException("not published");
            return result;
          } catch (final InvocationTargetException e) {
            throw e.getCause();
          }
        }));
    try {
      assertThatThrownBy(() -> rows("SELECT a FROM t")).hasMessageContaining("not published");
      cypher("CREATE (:t {b: 1})");
      assertThatThrownBy(() -> run("ANALYZE t")).hasMessageContaining("not published");
    } finally {
      local.setWrappedDatabaseInstance(previous);
    }
  }

  @Test
  void aColumnOfASubtypeIsNotShownToWhoMayNotReadIt() {
    database.command("sql", "CREATE DOCUMENT TYPE p").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS p").close();
    sql("INSERT INTO p SET x = 1");
    sql("INSERT INTO c SET hidden = 1, x = 2");
    asUser(Set.of("c"), false, () -> assertThat(columns("p")).containsExactly("x"));
    assertThat(columns("p")).containsExactly("x", "hidden");
    asUser(Set.of("p"), false, () -> assertThat(columns("c")).containsExactly("x", "hidden"));
  }

  @Test
  void aColumnOfASupertypeIsNotShownToWhoMayNotReadIt() {
    database.command("sql", "CREATE DOCUMENT TYPE p").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS p").close();
    sql("INSERT INTO p SET secret = 1, x = 2");
    sql("INSERT INTO c SET x = 3");
    asUser(Set.of("p"), false, () -> {
      assertThat(columns("c")).containsExactly("x");
      assertThat(rows("SELECT * FROM c")).containsExactly("x=3");
      assertThatThrownBy(() -> rows("SELECT secret FROM c")).hasMessageContaining("does not exist");
      assertThatThrownBy(() -> rows("SELECT nope FROM c")).message().doesNotContain("secret");
    });
    assertThat(columns("c")).containsExactlyInAnyOrder("secret", "x");
    assertThat(rows("SELECT * FROM c")).hasSize(1).first().asString().contains("secret=null");
  }

  @Test
  void whatMayBeReadChangesNeitherTheTargetOfAnInsertNorAView() {
    database.command("sql", "CREATE DOCUMENT TYPE p").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS p").close();
    sql("INSERT INTO p SET x = 1");
    sql("INSERT INTO c SET y = 2");
    run("CREATE VIEW v AS SELECT x FROM c");
    asUser(Set.of("p"), false, () -> {
      run("INSERT INTO c VALUES (7)");
      assertThat(rows("SELECT x FROM v")).hasSize(2);
    });
    assertThat(rows("SELECT x FROM c WHERE x = 7")).containsExactly("x=7");
  }

  @Test
  void aColumnThatAReadableSubtypeDeclaresStaysWhenItsSupertypeMayNotBeRead() {
    database.command("sql", "CREATE DOCUMENT TYPE a").close();
    database.command("sql", "CREATE DOCUMENT TYPE b EXTENDS a").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS b").close();
    database.command("sql", "CREATE PROPERTY c.x INTEGER").close();
    sql("INSERT INTO a SET x = 1");
    sql("INSERT INTO c SET x = 2");
    asUser(Set.of("a"), false, () -> assertThat(rows("SELECT x FROM b")).containsExactly("x=2"));
  }

  @Test
  void theRecordIdIsInStarWhenTheOnlyOtherColumnIsNotShown() {
    database.command("sql", "CREATE DOCUMENT TYPE p").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS p").close();
    sql("INSERT INTO p SET id = 1");
    sql("INSERT INTO c");
    asUser(Set.of("p"), false, () -> assertThat(rows("SELECT * FROM c")).singleElement().asString().startsWith("rid=#"));
  }

  @Test
  void readingTheColumnsFiresNoReadEvent() {
    database.command("sql", "CREATE DOCUMENT TYPE mine").close();
    database.command("sql", "CREATE DOCUMENT TYPE other").close();
    sql("INSERT INTO mine SET a = 1");
    sql("INSERT INTO other SET b = 1");
    final List<String> fired = new ArrayList<>();
    final BeforeRecordReadListener before = rid -> {
      fired.add("before " + rid);
      return false;
    };
    final AfterRecordReadListener after = record -> {
      fired.add("after " + record.getIdentity());
      return null;
    };
    database.getEvents().registerListener(before).registerListener(after);
    try {
      // a listener that hides every record from its reader hides no column from the others
      asUser(Set.of("other"), false, () -> assertThat(columns("mine")).containsExactly("a"));
      run("ANALYZE mine");
      assertThat(columns("other")).containsExactly("b");
      assertThat(fired).isEmpty();
    } finally {
      database.getEvents().unregisterListener(before).unregisterListener(after);
    }
  }

  @Test
  void aPropertyThatOnlyASubtypeDeclaresCountsForTheTypeOfTheColumn() {
    database.command("sql", "CREATE DOCUMENT TYPE p").close();
    database.command("sql", "CREATE DOCUMENT TYPE c EXTENDS p").close();
    database.command("sql", "CREATE PROPERTY c.x STRING").close();
    sql("INSERT INTO p SET x = 1");
    sql("INSERT INTO c SET x = 'one'");

    run("ANALYZE p");
    assertThat(types("p")).containsExactly("column_name=x data_type=jsonb");
    assertThat(rows("SELECT x FROM p ORDER BY x::text")).containsExactly("x=one", "x=1");
    assertThat(types("c")).containsExactly("column_name=x data_type=character varying");
  }

  @Test
  void addColumnDoesNotTakeTheNameOfTheColumnOfAnotherProperty() {
    cypher("CREATE (:t {rid: 'r'})");
    assertThat(columns("t")).contains("rid_");
    assertThatThrownBy(() -> run("ALTER TABLE t ADD COLUMN rid_ text")).hasMessageContaining("already exists");
    run("ALTER TABLE t ADD COLUMN IF NOT EXISTS rid_ text");
    assertThat(database.getSchema().getType("t").getPropertyNames()).isEmpty();
  }

  @Test
  void aColumnOfDatesAndIntegersIsWrittenBackToItself() {
    cypher("CREATE (:t {v: date('2027-01-01')}), (:t {v: 1})");
    assertThat(types("t")).containsExactly("column_name=v data_type=jsonb");
    final List<String> before = rows("SELECT v::text AS v FROM t ORDER BY 1");

    run("UPDATE t SET v = v");
    assertThat(rows("SELECT v::text AS v FROM t ORDER BY 1")).isEqualTo(before);
  }

  /** The classes and values that the records hold under a property, by the property {@code k}. */
  private Map<Object, String> stored(final String type, final String property) {
    final Map<Object, String> values = new TreeMap<>();
    database.transaction(() -> database.iterateType(type, false).forEachRemaining(record -> {
      final Document document = record.asDocument();
      final Object value = document.get(property);
      values.put(document.get("k"), value == null ? "null" : value.getClass().getSimpleName() + " " + value);
    }));
    return values;
  }

  private void mixedRecords() {
    database.command("sql", "CREATE DOCUMENT TYPE t").close();
    database.command("sql", "CREATE PROPERTY t.k INTEGER").close();
    database.command("sql", "CREATE INDEX ON t (k) UNIQUE").close();
    database.transaction(() -> {
      database.newDocument("t").set("k", 1).set("v", LocalDate.of(2027, 1, 1)).set("n", 1).set("w", 1).save();
      final RID link = database.newDocument("t").set("k", 2).set("v", 7).set("n", 1).set("w", 5_000_000_000L).save().getIdentity();
      database.newDocument("t").set("k", 3).set("v", link).set("n", 1).save();
      database.newDocument("t").set("k", 4).set("v", 1.5f).set("n", 1).save();
    });
    assertThat(types("t")).contains("column_name=v data_type=jsonb", "column_name=w data_type=bigint");
  }

  @Test
  void anUpdateThatShowsTheSameValueLeavesTheStoredPropertyAsItWas() {
    mixedRecords();
    final Map<Object, String> values = stored("t", "v");
    final Map<Object, String> widths = stored("t", "w");

    for (final String statement : List.of("UPDATE t SET v = v, w = w", "UPDATE t SET v = v, n = n + 1",
        "INSERT INTO t (k) VALUES (1), (2), (3), (4) ON CONFLICT (k) DO UPDATE SET v = t.v, w = t.w, n = t.n + 1",
        "MERGE INTO t USING (VALUES (1), (2), (3), (4)) AS s (k) ON t.k = s.k "
            + "WHEN MATCHED THEN UPDATE SET v = t.v, w = t.w")) {
      run(statement);
      assertThat(stored("t", "v")).as(statement).isEqualTo(values);
      assertThat(stored("t", "w")).as(statement).isEqualTo(widths);
    }
    assertThat(query("sql", "SELECT n FROM t WHERE k = 1")).containsExactly("n=3");

    run("UPDATE t SET v = '\"2027-01-02\"'::jsonb, w = w + 1 WHERE k = 1");
    assertThat(stored("t", "v").get(1)).isEqualTo("String 2027-01-02");
    assertThat(stored("t", "w").get(1)).isEqualTo("Long 2");
  }

  @Test
  void aMovedEdgeKeepsTheStoredPropertyThatItShowsAsBefore() {
    cypher("CREATE (:p {k: 1})-[:e {k: 1, v: date('2027-01-01')}]->(:p {k: 2}), (:p {k: 3})-[:e {k: 2, v: 7}]->(:p {k: 4})");
    assertThat(types("e")).contains("column_name=v data_type=jsonb");
    final Map<Object, String> values = stored("e", "v");

    run("UPDATE e SET source_id = target_id, v = v");
    assertThat(stored("e", "v")).isEqualTo(values);
  }

  @Test
  void aViewOverAPropertyIdThatIsGoneDoesNotAnswerTheRecordId() {
    cypher("CREATE (:p {id: 7, n: 1})");
    run("CREATE VIEW v AS SELECT id AS key FROM p");
    assertThat(rows("SELECT key FROM v")).containsExactly("key=7");

    sql("UPDATE p REMOVE id");
    run("ANALYZE");
    assertThat(rows("SELECT key FROM v")).containsExactly("key=null");
  }

  /** Runs {@code work} as a user who may do everything but read the records of some types, and maybe but change the schema. */
  private void asUser(final Set<String> unreadable, final boolean changesSchema, final Runnable work) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    context.setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "reader";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return changesSchema;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return access != ACCESS.READ_RECORD || !unreadable.contains(typeName);
      }

      @Override
      public long getResultSetLimit() {
        return -1L;
      }

      @Override
      public long getReadTimeout() {
        return -1L;
      }
    });
    try {
      work.run();
    } finally {
      context.setCurrentUser(null);
    }
  }
}

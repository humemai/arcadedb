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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.OperationType;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows of an {@code INSERT} come from any query, and a {@code WITH} may stand in front of a write (fork issue #719). The
 * answers are those of PostgreSQL 18.7: {@code n} is the count of the command tag, a list in brackets the rows of
 * {@code RETURNING} or of a query, and five characters are an SQLSTATE.
 */
class InsertSourceTest {
  private static final String PATH = "target/databases/InsertSourceTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();
    database = factory.create();
    run("CREATE TABLE t (a int)");
    run("CREATE TABLE u (a int)");
    run("CREATE TABLE d (id serial PRIMARY KEY, a int DEFAULT 7 CHECK (a > 0), b text NOT NULL DEFAULT 'dflt', c int)");
    run("CREATE TABLE ref (x int REFERENCES d (id))");
    run("CREATE TABLE secret (a int)");
    run("INSERT INTO secret VALUES (1)");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database != null && database.isOpen())
      database.drop();
    factory.close();
  }

  @Test
  void theSourceIsAnyQuery() {
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "INSERT INTO t SELECT 1 UNION ALL SELECT 2", "2");
    check(softly, "INSERT INTO t WITH w AS (SELECT 3 AS a) SELECT a FROM w", "1");
    check(softly, "INSERT INTO t (SELECT 4 EXCEPT SELECT 5)", "1");
    check(softly, "WITH w AS (SELECT 6 AS a) INSERT INTO t SELECT a FROM w", "1");
    check(softly, "INSERT INTO t (a) SELECT 7 INTERSECT SELECT 7 ORDER BY 1 LIMIT 1 RETURNING *", "[7]");
    check(softly, "INSERT INTO t (a) WITH w AS (SELECT 1) (SELECT 8) RETURNING a", "[8]");
    check(softly, "INSERT INTO t VALUES (9) UNION SELECT 10", "2");
    check(softly, "INSERT INTO t ((VALUES (11)) UNION SELECT 12)", "2");
    check(softly, "INSERT INTO t VALUES (13), (14) UNION VALUES (15)", "3");
    check(softly, "INSERT INTO t (VALUES (16), (17)) ORDER BY 1 LIMIT 1 RETURNING a", "[16]");
    check(softly, "SELECT count(*), sum(a) FROM t", "[15,131]");
    softly.assertAll();
  }

  @Test
  void anUntypedLiteralTakesTheColumnTypeInAPlainSelectAndInABareValuesList() {
    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("INSERT INTO t SELECT '1'", "INSERT INTO t SELECT NULL", "INSERT INTO t (SELECT '1')",
        "INSERT INTO t ((SELECT '1'))", "INSERT INTO t SELECT '1' LIMIT 1", "INSERT INTO t SELECT '1' HAVING true",
        "INSERT INTO t WITH w AS (SELECT 1) SELECT '1'", "WITH w AS (SELECT 1) INSERT INTO t SELECT '1'",
        "WITH w AS (SELECT 1) INSERT INTO t VALUES ('1')", "INSERT INTO t (VALUES ('1'))", "INSERT INTO t ((VALUES ('1')))",
        "INSERT INTO t SELECT '1' UNION SELECT 1", "WITH w AS (SELECT 1) INSERT INTO t VALUES (DEFAULT)",
        "INSERT INTO t (VALUES (DEFAULT))"))
      check(softly, statement, "1");
    check(softly, "INSERT INTO t SELECT NULL UNION SELECT 1", "2");
    check(softly, "SELECT '1' GROUP BY 1", "[1]");
    check(softly, "INSERT INTO t SELECT 'x' UNION SELECT 1", "22P02");
    check(softly, "INSERT INTO t (SELECT 'x')", "22P02");
    for (final String statement : List.of("INSERT INTO t SELECT '1' UNION SELECT '2'", "INSERT INTO t SELECT NULL UNION SELECT NULL",
        "INSERT INTO t (SELECT '1') ORDER BY 1", "INSERT INTO t SELECT '1' ORDER BY 1", "INSERT INTO t SELECT '1' GROUP BY 1",
        "INSERT INTO t SELECT DISTINCT '1'", "INSERT INTO t SELECT DISTINCT ON (1) '1'",
        "INSERT INTO t WITH w AS (SELECT '1' a) SELECT a FROM w", "WITH w AS (SELECT '1' a) INSERT INTO t SELECT a FROM w",
        "INSERT INTO t VALUES ('1') UNION VALUES ('2')", "INSERT INTO t VALUES ('1') ORDER BY 1",
        "INSERT INTO t VALUES ('1') LIMIT 1", "INSERT INTO t VALUES ('1') OFFSET 0", "INSERT INTO t WITH w AS (SELECT 1) VALUES ('1')",
        "WITH RECURSIVE r(n) AS (VALUES ('1') UNION ALL SELECT n FROM r WHERE false) INSERT INTO t SELECT n FROM r"))
      check(softly, statement, "42804");
    softly.assertAll();
  }

  @Test
  void whatIsNotAcceptedByPostgreSQL() {
    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("INSERT INTO t VALUES (DEFAULT) ORDER BY 1", "INSERT INTO t VALUES (DEFAULT) LIMIT 1",
        "INSERT INTO t VALUES (DEFAULT) UNION VALUES (1)", "INSERT INTO t WITH w AS (SELECT 1) VALUES (DEFAULT)",
        "INSERT INTO t VALUES (DEFAULT), (1) UNION SELECT 2", "INSERT INTO t SELECT 1, 2 UNION SELECT 3, 4",
        "INSERT INTO t VALUES (1, 2) UNION VALUES (1, 3)", "INSERT INTO t SELECT 1 UNION SELECT 3, 4",
        "INSERT INTO t (a) SELECT 1, 2 UNION SELECT 3, 4",
        "WITH w AS (SELECT 1) WITH v AS (SELECT 2) INSERT INTO t VALUES (1)"))
      check(softly, statement, "42601");
    check(softly, "WITH w AS (SELECT 1), w AS (SELECT 2) INSERT INTO t VALUES (1)", "42712");
    check(softly, "WITH w AS (SELECT 1) INSERT INTO t SELECT * FROM nosuch", "42P01");
    check(softly, "INSERT INTO t WITH w AS (DELETE FROM t RETURNING a) SELECT a FROM w", "0A000");
    // PostgreSQL answers 42601: the write is not a query, and FROM takes queries
    check(softly, "SELECT * FROM (WITH w AS (SELECT 1) INSERT INTO t SELECT 1) x", "0A000");
    // outside the subset
    check(softly, "INSERT INTO t OVERRIDING SYSTEM VALUE VALUES (1)", "0A000");
    check(softly, "INSERT INTO t TABLE u", "0A000");
    check(softly, "INSERT INTO t SELECT 1 UNION SELECT 2 FOR UPDATE", "0A000");
    check(softly, "WITH x AS (WITH y AS (SELECT 9 v) INSERT INTO u SELECT v FROM y RETURNING a) SELECT * FROM x", "0A000");
    check(softly, "SELECT count(*) FROM t", "[0]");
    softly.assertAll();
  }

  @Test
  void defaultsAndConstraintsAreThoseOfAnyInsert() {
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "INSERT INTO d (a) SELECT 1 UNION ALL SELECT 2", "2");
    check(softly, "INSERT INTO d (a, c) (VALUES (1, 2), (3, 4)) ORDER BY 1", "2");
    check(softly, "INSERT INTO d SELECT 100 UNION ALL SELECT 101", "2");
    check(softly, "INSERT INTO d (a) SELECT -1 UNION ALL SELECT 2", "23514");
    check(softly, "INSERT INTO d (b) SELECT NULL UNION ALL SELECT NULL", "23502");
    check(softly, "INSERT INTO d (b) SELECT 'x' UNION ALL SELECT NULL", "23502");
    check(softly, "INSERT INTO d (id) SELECT 1 UNION ALL SELECT 500", "23505");
    check(softly, "INSERT INTO d (id, c) SELECT 100, 1 UNION ALL SELECT 500, 2 ON CONFLICT (id) DO NOTHING RETURNING *",
        "[500,7,dflt,2]");
    check(softly, "INSERT INTO d (id, c) (SELECT 100, 9 EXCEPT SELECT 0, 0) ON CONFLICT (id) DO UPDATE SET c = excluded.c"
        + " RETURNING id, c", "[100,9]");
    check(softly, "INSERT INTO d (id, c) SELECT 100, 9 UNION ALL SELECT 100, 10 ON CONFLICT (id) DO UPDATE SET c = excluded.c",
        "21000");
    check(softly, "WITH w AS (SELECT 100 i) INSERT INTO d (id) SELECT i FROM w ON CONFLICT (id) DO UPDATE SET c = excluded.id"
        + " RETURNING id, c", "[100,100]");
    check(softly, "INSERT INTO ref SELECT 100 UNION ALL SELECT 999", "23503");
    check(softly, "WITH w AS (SELECT 999 x) INSERT INTO ref SELECT x FROM w", "23503");
    check(softly, "INSERT INTO ref SELECT '100'", "1");
    // the key that the write behind the WITH brings counts for the write in it
    check(softly, "WITH w AS (INSERT INTO ref VALUES (600) RETURNING x) INSERT INTO d (id) SELECT x FROM w RETURNING id", "[600]");
    check(softly, "SELECT count(*) FROM ref", "[2]");
    check(softly, "SELECT count(*) FROM d", "[8]");
    softly.assertAll();
  }

  @Test
  void theTableThatIsWrittenIsReadAsTheStatementBegan() {
    run("INSERT INTO t VALUES (1), (2)");
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "INSERT INTO t SELECT a FROM t UNION ALL SELECT a + 10 FROM t", "4");
    check(softly, "INSERT INTO t WITH w AS (SELECT a FROM t) SELECT a FROM w UNION ALL SELECT a FROM t", "12");
    check(softly, "WITH w AS (SELECT count(*)::int n FROM t) INSERT INTO t SELECT n FROM w UNION ALL SELECT n FROM w", "2");
    check(softly, "SELECT count(*), sum(a) FROM t", "[20,123]");
    softly.assertAll();
  }

  @Test
  void aWithInBothPlacesAndARecursiveOne() {
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH a AS (SELECT 1 x) INSERT INTO t WITH b AS (SELECT x + 1 y FROM a) SELECT y FROM b UNION ALL SELECT x FROM a"
        + " RETURNING *", "[2][1]");
    check(softly, "WITH w AS (SELECT 1 x) INSERT INTO t WITH w AS (SELECT 2 x) SELECT x FROM w RETURNING *", "[2]");
    check(softly, "INSERT INTO t WITH RECURSIVE r(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT n FROM r"
        + " RETURNING *", "[1][2][3]");
    check(softly, "WITH RECURSIVE r(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM r WHERE n < 3) INSERT INTO t SELECT n FROM r"
        + " RETURNING *", "[1][2][3]");
    // a name of the WITH hides the table from the source, not from the INSERT
    check(softly, "WITH t AS (SELECT 5 a) INSERT INTO t SELECT a + 1 FROM t RETURNING *", "[6]");
    check(softly, "WITH w AS (SELECT 1) INSERT INTO t DEFAULT VALUES", "1");
    softly.assertAll();
  }

  @Test
  void aWithInFrontOfAWriteMayWriteItself() {
    run("INSERT INTO t VALUES (1), (1), (1), (2)");
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH w AS (DELETE FROM t WHERE a = 1 RETURNING a) INSERT INTO u SELECT a + 100 FROM w RETURNING *",
        "[101][101][101]");
    check(softly, "WITH w(x) AS (INSERT INTO t VALUES (3) RETURNING a) INSERT INTO u SELECT x FROM w RETURNING a", "[3]");
    check(softly, "SELECT count(*), sum(a) FROM u", "[4,306]");
    // PostgreSQL reads the rows as they were before the statement, which is refused here rather than answered otherwise
    check(softly, "WITH w AS (INSERT INTO t VALUES (50) RETURNING a) INSERT INTO t SELECT a FROM t WHERE a = 50", "0A000");
    check(softly, "SELECT count(*), sum(a) FROM t", "[2,5]");
    softly.assertAll();
  }

  /** Nor does a query that only such a query reads, as in PostgreSQL: the division is not made. */
  @Test
  void aQueryOfTheWithThatNothingReadsDoesNotRun() {
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH a AS (SELECT 1/0 AS x), b AS (SELECT x FROM a) INSERT INTO t VALUES (1)", "1");
    check(softly, "WITH a AS (SELECT 1/0 AS x), b AS (SELECT x FROM a), c AS (INSERT INTO t VALUES (2) RETURNING a) SELECT * FROM c", "[2]");
    check(softly, "WITH a AS (SELECT 1/0 AS x), b AS (SELECT x FROM a) INSERT INTO t SELECT x FROM b", "22012");
    check(softly, "WITH a AS (SELECT 1/0 AS x), b AS (SELECT x FROM a), c AS (INSERT INTO t SELECT x FROM b RETURNING a) SELECT 1", "22012");
    check(softly, "SELECT a FROM t ORDER BY a", "[1][2]");
    softly.assertAll();
  }

  @Test
  void aWithInFrontOfUpdateDeleteAndMerge() {
    run("INSERT INTO t VALUES (1), (2)");
    run("INSERT INTO u VALUES (2), (3)");
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH w AS (SELECT 5 x) UPDATE t SET a = (SELECT x FROM w) WHERE a = 1 RETURNING a", "[5]");
    check(softly, "WITH w AS (SELECT 2 x) UPDATE t SET a = w.x + 5 FROM w WHERE t.a = w.x RETURNING t.a", "[7]");
    check(softly, "WITH w AS (SELECT 2 x) DELETE FROM u USING w WHERE u.a = w.x", "1");
    check(softly, "WITH w AS (SELECT 3 x) DELETE FROM u WHERE a IN (SELECT x FROM w)", "1");
    check(softly, "WITH w AS (SELECT 9 x) MERGE INTO t USING w ON t.a = w.x WHEN NOT MATCHED THEN INSERT VALUES (w.x)", "1");
    check(softly, "WITH w AS (INSERT INTO u VALUES (5) RETURNING a) UPDATE t SET a = a + (SELECT a FROM w)", "3");
    check(softly, "SELECT count(*), sum(a) FROM t", "[3,36]");
    softly.assertAll();
  }

  @Test
  void theOperationsOfAStatementAreThoseOfEveryWriteOfIt() {
    final SoftAssertions softly = new SoftAssertions();
    operations(softly, "INSERT INTO t VALUES (1)", OperationType.CREATE);
    operations(softly, "INSERT INTO d (id) VALUES (1) ON CONFLICT DO NOTHING", OperationType.CREATE);
    operations(softly, "INSERT INTO d (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET c = 1", OperationType.CREATE, OperationType.UPDATE);
    operations(softly, "WITH d AS (DELETE FROM t RETURNING *) INSERT INTO u SELECT * FROM d", OperationType.CREATE,
        OperationType.DELETE);
    operations(softly, "WITH d AS (DELETE FROM t RETURNING a), i AS (INSERT INTO u VALUES (1) RETURNING a) UPDATE t SET a = 1",
        OperationType.CREATE, OperationType.UPDATE, OperationType.DELETE);
    operations(softly, "WITH i AS (INSERT INTO u VALUES (1) RETURNING a), d AS (DELETE FROM t RETURNING a) SELECT * FROM i",
        OperationType.CREATE, OperationType.DELETE);
    operations(softly, "WITH q AS (SELECT 1) DELETE FROM t", OperationType.DELETE);
    operations(softly, "MERGE INTO t USING u ON t.a = u.a WHEN NOT MATCHED THEN INSERT VALUES (u.a)", OperationType.CREATE);
    operations(softly, "MERGE INTO t USING u ON t.a = u.a WHEN MATCHED THEN DELETE", OperationType.DELETE);
    operations(softly, "MERGE INTO t USING u ON t.a = u.a WHEN MATCHED AND u.a = 1 THEN DELETE WHEN MATCHED THEN UPDATE SET a = 2"
        + " WHEN NOT MATCHED THEN INSERT VALUES (u.a)", OperationType.CREATE, OperationType.UPDATE, OperationType.DELETE);
    // a MERGE that only does nothing is still not a read
    operations(softly, "MERGE INTO t USING u ON t.a = u.a WHEN MATCHED THEN DO NOTHING", OperationType.UPDATE);
    softly.assertAll();
  }

  @Test
  void theTargetOfAWriteIsATableWhateverTheWithNames() {
    run("INSERT INTO t VALUES (1), (2), (3)");
    run("INSERT INTO u VALUES (1), (2)");
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH t AS (SELECT 1 AS x) UPDATE t SET a = 20 FROM u WHERE t.a = u.a AND u.a = 1 RETURNING t.a", "[20]");
    check(softly, "WITH t AS (SELECT 1 AS x) DELETE FROM t USING u WHERE t.a = u.a RETURNING t.a", "[2]");
    check(softly, "WITH t AS (SELECT 3 AS x) MERGE INTO t USING u ON t.a = u.a WHEN NOT MATCHED THEN INSERT VALUES (u.a)", "2");
    check(softly, "SELECT a FROM t ORDER BY a", "[1][2][3][20]");
    // a column of the WITH query that has the name of the record id is not the record id of the target
    check(softly, "WITH t AS (SELECT 'no' AS rid, 1 AS a) UPDATE t SET a = t.a + 100 FROM u WHERE t.a = u.a AND u.a = 1"
        + " RETURNING t.a", "[101]");
    check(softly, "WITH t AS (SELECT 'no' AS rid, 2 AS a) DELETE FROM t USING u WHERE t.a = u.a RETURNING t.a", "[2]");
    check(softly, "WITH t AS (SELECT 7 AS a) UPDATE t SET a = a + 1 WHERE a = 3 RETURNING a", "[4]");
    // everywhere else the name is the WITH query
    check(softly, "WITH t AS (SELECT 7 AS a) UPDATE t SET a = (SELECT a FROM t) WHERE t.a = 4 RETURNING a", "[7]");
    check(softly, "WITH t AS (SELECT 7 AS a) INSERT INTO t SELECT a FROM t RETURNING a", "[7]");
    check(softly, "WITH t AS (SELECT 7 AS a) DELETE FROM t WHERE a IN (SELECT a FROM t) RETURNING a", "[7][7]");
    check(softly, "WITH t AS (SELECT 101 AS a) MERGE INTO t USING t AS s ON t.a = s.a WHEN MATCHED THEN UPDATE SET a = 41", "1");
    check(softly, "SELECT a FROM t ORDER BY a", "[20][41]");
    softly.assertAll();
  }

  @Test
  void aDeleteUsingBehindAnInsertInTheWithLeavesTheInsertedRows() {
    run("INSERT INTO t VALUES (1), (2)");
    run("INSERT INTO u VALUES (1), (5)");
    final SoftAssertions softly = new SoftAssertions();
    check(softly, "WITH w AS (INSERT INTO t VALUES (5) RETURNING a) DELETE FROM t USING u WHERE t.a = u.a RETURNING t.a", "[1]");
    check(softly, "SELECT a FROM t ORDER BY a", "[2][5]");
    check(softly, "WITH w AS (INSERT INTO t VALUES (2), (6) RETURNING a) DELETE FROM t USING w WHERE t.a = w.a RETURNING t.a", "[2]");
    check(softly, "SELECT a FROM t ORDER BY a", "[2][5][6]");
    // PostgreSQL matches the rows as they were: after an UPDATE or a DELETE of them that would be another answer, so it is refused
    for (final String write : List.of("UPDATE t SET a = 9 WHERE a = 2 RETURNING a", "DELETE FROM t WHERE a = 2 RETURNING a",
        "INSERT INTO t VALUES (8) RETURNING a), x AS (UPDATE t SET a = 9 WHERE a = 2 RETURNING a"))
      check(softly, "WITH w AS (" + write + ") DELETE FROM t USING u WHERE t.a = u.a", "0A000");
    check(softly, "SELECT a FROM t ORDER BY a", "[2][5][6]");
    // a second read of the table stays refused, as does a MERGE, which reads it
    check(softly, "WITH w AS (INSERT INTO t VALUES (7) RETURNING a) DELETE FROM t USING u WHERE t.a = u.a"
        + " AND EXISTS (SELECT 1 FROM t WHERE a = 7)", "0A000");
    check(softly, "WITH w AS (INSERT INTO t VALUES (7) RETURNING a) DELETE FROM t USING t AS s WHERE t.a = s.a", "0A000");
    check(softly, "WITH w AS (INSERT INTO t VALUES (7) RETURNING a) MERGE INTO t USING u ON t.a = u.a WHEN MATCHED THEN DELETE",
        "0A000");
    softly.assertAll();
  }

  @Test
  void parametersTakeTheTypesPostgreSQLGivesThem() {
    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("INSERT INTO t SELECT $1", "INSERT INTO t SELECT $1 UNION ALL SELECT 2",
        "INSERT INTO t SELECT 2 UNION ALL SELECT $1", "INSERT INTO t (VALUES ($1))",
        "WITH w AS (SELECT 1) INSERT INTO t SELECT $1 RETURNING *", "INSERT INTO t (SELECT $1 LIMIT 1)"))
      softly.assertThat(describe(statement)).as(statement).isEqualTo(List.of(PgType.INT4));
    for (final String statement : List.of("INSERT INTO t SELECT $1 UNION ALL SELECT $2", "INSERT INTO t VALUES ($1) ORDER BY 1",
        "INSERT INTO t SELECT $1 ORDER BY 1", "INSERT INTO t WITH w AS (SELECT $1 x) SELECT x FROM w",
        "WITH w AS (SELECT $1 x) INSERT INTO t SELECT x FROM w", "INSERT INTO t SELECT $1 UNION SELECT $2 RETURNING a"))
      softly.assertThat(state(() -> describe(statement))).as(statement).isEqualTo("42804");
    softly.assertThat(answer("INSERT INTO t SELECT $1 UNION ALL SELECT $2 + 1", 4, 5)).isEqualTo("2");
    softly.assertThat(answer("WITH w AS (SELECT $1::int x) INSERT INTO t SELECT x FROM w RETURNING a", 6)).isEqualTo("[6]");
    softly.assertAll();
  }

  @Test
  void describeGivesTheColumnsAndExplainTheSteps() {
    final PostgreSQLQueryEngine engine = engine();
    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("INSERT INTO t SELECT 1 UNION SELECT 2 RETURNING a AS x",
        "WITH w AS (SELECT 1 y) INSERT INTO t SELECT y FROM w RETURNING a AS x")) {
      softly.assertThat(engine.describe(statement)).as(statement).extracting(column -> column.name() + " " + column.typeName())
          .containsExactly("x int4");
      softly.assertThat(engine.analyze(statement).isIdempotent()).as(statement).isFalse();
      try (final ResultSet plan = database.command("postgresql", "EXPLAIN " + statement)) {
        softly.assertThat(plan.stream().map(row -> row.<String>getProperty("QUERY PLAN")).collect(Collectors.joining("\n")))
            .as(statement).contains("INSERT INTO t FROM", "RETURNING 1 column(s)");
      }
    }
    softly.assertAll();
    assertThat(database.countType("t", false)).isZero();
  }

  @Test
  void everyTableThatIsReadTakesThePermissionToReadIt() {
    bindAUserWhoMayNotReadSecret();
    final SoftAssertions softly = new SoftAssertions();
    for (final String statement : List.of("INSERT INTO t SELECT 1 UNION ALL SELECT a FROM secret",
        "INSERT INTO t (SELECT a FROM secret EXCEPT SELECT 1)", "INSERT INTO t WITH w AS (SELECT a FROM secret) SELECT a FROM w",
        "WITH w AS (SELECT a FROM secret) INSERT INTO t SELECT 1", "WITH w AS (SELECT a FROM secret) INSERT INTO t SELECT a FROM w",
        "WITH w AS (SELECT a FROM secret) UPDATE t SET a = 1", "WITH w AS (SELECT a FROM secret) DELETE FROM t"))
      softly.assertThat(answer(statement)).as(statement).startsWith("SecurityException");
    softly.assertAll();
  }

  private void check(final SoftAssertions softly, final String statement, final String expected) {
    softly.assertThat(answer(statement)).as(statement).isEqualTo(expected);
  }

  private void operations(final SoftAssertions softly, final String statement, final OperationType... expected) {
    softly.assertThat(engine().analyze(statement).getOperationTypes()).as(statement).containsExactlyInAnyOrder(expected);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** The count of a write, the rows of an answer, or the SQLSTATE of the error. */
  private String answer(final String statement, final Object... parameters) {
    try (final ResultSet result = database.command("postgresql", statement, parameters)) {
      final List<String> rows = new ArrayList<>();
      boolean count = false;
      while (result.hasNext()) {
        final Result row = result.next();
        count = row.getPropertyNames().size() == 1 && row.getPropertyNames().contains("count")
            && !statement.startsWith("SELECT");
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf(row.<Object>getProperty(name)))
            .collect(Collectors.joining(",")));
      }
      return count ? rows.get(0) : rows.stream().map(row -> "[" + row + "]").collect(Collectors.joining());
    } catch (final SecurityException e) {
      return "SecurityException: " + e.getMessage();
    } catch (final RuntimeException e) {
      final String state = PostgreSQLErrors.sqlState(e);
      return state != null ? state : e.toString();
    }
  }

  private static String state(final Runnable action) {
    try {
      action.run();
      return "no error";
    } catch (final RuntimeException e) {
      return PostgreSQLErrors.sqlState(e);
    }
  }

  private PostgreSQLQueryEngine engine() {
    return (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
  }

  private List<PgType> describe(final String statement) {
    return engine().describeStatement(statement).parameterTypes();
  }

  private void bindAUserWhoMayNotReadSecret() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return false;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return access != ACCESS.READ_RECORD || !typeName.toLowerCase(Locale.ROOT).startsWith("secret");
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
  }
}

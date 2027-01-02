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
import com.arcadedb.database.TransactionContext;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Stored generated columns (fork issue #972). The answers are those of PostgreSQL 18. */
class GeneratedColumnTest extends TestHelper {

  private void run(final String... statements) {
    for (final String statement : statements)
      try (final ResultSet result = database.command("postgresql", statement)) {
        while (result.hasNext())
          result.next();
      }
  }

  private String refused(final String statement) {
    try {
      run(statement);
      return "";
    } catch (final RuntimeException thrown) {
      for (Throwable cause = thrown; cause != null; cause = cause.getCause())
        try {
          return cause.getClass().getMethod("getSqlState").invoke(cause) + " " + cause.getMessage();
        } catch (final ReflectiveOperationException e) {
          // the next cause
        }
      return thrown.toString();
    }
  }

  private List<String> rows(final String query) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.command("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).toList().toString());
      }
    }
    return rows;
  }

  private void schema() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b text, g int GENERATED ALWAYS AS (a * 2) STORED,"
        + " l text GENERATED ALWAYS AS (lower(b)) STORED)");
  }

  @Test
  void theValueIsComputedByEveryWrite() {
    schema();
    assertThat(rows("INSERT INTO t (id, a, b) VALUES (1, 5, 'Ab') RETURNING g, l")).containsExactly("[10, ab]");
    assertThat(rows("INSERT INTO t VALUES (2, 6, NULL, DEFAULT, DEFAULT) RETURNING g, l")).containsExactly("[12, null]");
    assertThat(rows("UPDATE t SET a = 7 WHERE id = 1 RETURNING g")).containsExactly("[14]");
    assertThat(rows("UPDATE t SET g = DEFAULT, a = NULL WHERE id = 1 RETURNING g")).containsExactly("[null]");
    assertThat(rows("INSERT INTO t (id, a) VALUES (2, 20) ON CONFLICT (id) DO UPDATE SET a = excluded.g RETURNING a, g"))
        .containsExactly("[40, 80]");
    run("MERGE INTO t USING (VALUES (2, 1), (3, 2)) AS s (id, a) ON t.id = s.id"
        + " WHEN MATCHED THEN UPDATE SET a = s.a WHEN NOT MATCHED THEN INSERT (id, a) VALUES (s.id, s.a)");
    assertThat(rows("SELECT id, g FROM t WHERE id > 1 ORDER BY id")).containsExactly("[2, 2]", "[3, 4]");

    // another language writes: the column holds what the expression says
    database.transaction(() -> database.command("sql", "UPDATE t SET a = 30, g = 999 WHERE id = 3").close());
    database.transaction(() -> database.command("sql", "INSERT INTO t SET id = 4, a = 2, g = 999, b = 'X'").close());
    assertThat(rows("SELECT g, l FROM t WHERE id > 2 ORDER BY id")).containsExactly("[60, null]", "[4, x]");

    reopenDatabase();
    assertThat(rows("INSERT INTO t (id, a) VALUES (5, 8) RETURNING g")).containsExactly("[16]");
  }

  @Test
  void noStatementWritesIt() {
    schema();
    final String insert = "428C9 cannot insert a non-DEFAULT value into column \"g\"";
    assertThat(refused("INSERT INTO t (id, g) VALUES (1, 1)")).startsWith(insert);
    assertThat(refused("INSERT INTO t (id, g) VALUES (1, NULL)")).startsWith(insert);
    assertThat(refused("INSERT INTO t (id, g) OVERRIDING SYSTEM VALUE VALUES (1, 1)")).startsWith(insert);
    assertThat(refused("INSERT INTO t (id, g) OVERRIDING USER VALUE VALUES (1, 1)")).startsWith(insert);
    final String update = "428C9 column \"g\" can only be updated to DEFAULT";
    assertThat(refused("UPDATE t SET g = 1")).startsWith(update);
    assertThat(refused("INSERT INTO t (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET g = 1")).startsWith(update);
    assertThat(refused("ALTER TABLE t ALTER g SET DEFAULT 1")).startsWith("42601 column \"g\" of relation \"t\" is a generated");
  }

  @Test
  void theRulesOfTheTableSeeTheComputedValue() {
    run("CREATE TABLE r (id int PRIMARY KEY, a int, g int GENERATED ALWAYS AS (a * 2) STORED NOT NULL UNIQUE CHECK (g < 100))");
    assertThat(refused("INSERT INTO r (id) VALUES (1)")).startsWith("23502 null value in column \"g\"");
    assertThat(refused("INSERT INTO r (id, a) VALUES (1, 60)")).startsWith("23514 ");
    run("INSERT INTO r (id, a) VALUES (1, 1), (2, 2)");
    assertThat(refused("INSERT INTO r (id, a) VALUES (3, 1)")).startsWith("23505 ");
    run("BEGIN");
    assertThat(refused("UPDATE r SET a = 1 WHERE id = 2")).startsWith("23505 ");
    run("ROLLBACK", "INSERT INTO r (id, a) VALUES (3, 1) ON CONFLICT (g) DO NOTHING");
    assertThat(rows("SELECT count(*) FROM r")).containsExactly("[2]");
  }

  @Test
  void aGenerationExpressionCannotReadTheWholeRowButCanReadAColumnNamedAfterTheTable() {
    final String error = "42P17 cannot use whole-row variable in column generation expression";
    assertThat(refused("CREATE TABLE gtest_err_2c (a int PRIMARY KEY, b int GENERATED ALWAYS AS (num_nulls(gtest_err_2c)) STORED)"))
        .startsWith(error);
    assertThat(refused("CREATE TABLE g (a int, b int GENERATED ALWAYS AS (num_nulls(g.g)) STORED)")).startsWith("42703 ");
    run("CREATE TABLE t (id int)");
    assertThat(refused("ALTER TABLE t ADD COLUMN bad int GENERATED ALWAYS AS (num_nulls(t)) STORED")).startsWith(error);
    run("CREATE TABLE g (g int, b int GENERATED ALWAYS AS (g + 1) STORED)", "INSERT INTO g VALUES (3)");
    assertThat(rows("SELECT g, b FROM g")).containsExactly("[3, 4]");
  }

  @Test
  void otherBindingErrorsAreReportedBeforeTheWholeRowDependency() {
    final String head = "CREATE TABLE e (a int, b int GENERATED ALWAYS AS (";
    final String end = ") STORED)";
    assertThat(refused(head + "num_nulls(e) + nosuch" + end)).startsWith("42703 ");
    assertThat(refused("CREATE TABLE b (a int, b int GENERATED ALWAYS AS (nosuch + b) STORED)")).startsWith("42703 ");
    assertThat(refused(head + "pg_catalog.num_nonnulls(e)" + end)).startsWith("42P17 ");
    final String two = "CREATE TABLE e (a int, b int GENERATED ALWAYS AS (a) STORED, c int GENERATED ALWAYS AS (";
    assertThat(refused(two + "num_nulls(b + 1, e)" + end)).startsWith("42P17 cannot use generated column \"b\"");
    assertThat(refused(two + "num_nulls(e, b)" + end)).startsWith("42P17 cannot use whole-row variable");
    assertThat(refused(two + "num_nulls(b, e, nosuch)" + end)).startsWith("42703 ").contains("nosuch");
    assertThat(refused(two + "num_nulls(b, e.tableoid, e)" + end)).startsWith("42P17 cannot use generated column \"b\"");
    assertThat(refused(two + "num_nulls(e, e.tableoid)" + end)).startsWith("42P17 cannot use whole-row variable");
    assertThat(refused(two + "num_nulls(e, other.tableoid)" + end)).startsWith("42P01 ");
    assertThat(refused("CREATE TABLE e (a text, b text GENERATED ALWAYS AS (upper(a)) STORED, "
        + "c int GENERATED ALWAYS AS (num_nulls(md5(b), e)) STORED)")).startsWith("42P17 cannot use generated column \"b\"");
    assertThat(refused(head + "e IS NULL" + end)).startsWith("42P17 ");
    assertThat(refused(head + "num_nulls(e, xmin)" + end)).startsWith("42P10 ");
    assertThat(refused(head + "num_nulls(e, tableoid)" + end)).startsWith("42P17 ");
    assertThat(refused(head + "num_nulls(tableoid, e)" + end)).startsWith("42P17 ");
    assertThat(refused(head + "num_nulls(e, rid)" + end)).startsWith("0A000 ");
    assertThat(refused("CREATE TABLE e (a int, b int GENERATED ALWAYS AS (num_nulls(e, nosuch)) STORED)"))
        .startsWith("42703 ").contains("nosuch");
    assertThat(refused("CREATE TABLE e (a int, b int GENERATED ALWAYS AS (num_nulls(e, other.id)) STORED)"))
        .startsWith("42P01 ");
  }

  @Test
  void aDroppedPropertyIsNotReinterpretedAsAWholeRowWhenTheExpressionIsReloaded() {
    run("CREATE TABLE g (g int, x int, b int GENERATED ALWAYS AS (g + 1) STORED)");
    database.command("sql", "DROP PROPERTY g.g").close();
    assertThat(refused("INSERT INTO g (x) VALUES (1)")).startsWith("55000 ")
        .contains("column \"g\" of relation \"g\" does not exist");
  }

  @Test
  void theDeclarationIsHeldToTheRulesOfPostgreSql() {
    final String head = "CREATE TABLE e (a int, b int GENERATED ALWAYS AS (a) STORED, ";
    assertThat(refused(head + "c int GENERATED ALWAYS AS (b + 1) STORED)"))
        .startsWith("42P17 cannot use generated column \"b\" in column generation expression");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (c + 1) STORED)")).startsWith("42P17 cannot use generated column \"c\"");
    assertThat(refused(head + "c float GENERATED ALWAYS AS (random()) STORED)")).startsWith("42P17 generation expression is not");
    assertThat(refused(head + "c text GENERATED ALWAYS AS (concat(a, a)) STORED)")).startsWith("42P17 ");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (nothing) STORED)")).startsWith("42703 ");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (sum(a)) STORED)"))
        .startsWith("42803 aggregate functions are not allowed in column generation expressions");
    assertThat(refused(head + "c int GENERATED ALWAYS AS ((SELECT 1)) STORED)"))
        .startsWith("0A000 cannot use subquery in column generation expression");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (a::text) STORED)"))
        .startsWith("42804 column \"c\" is of type integer but default expression is of type text");
    assertThat(refused(head + "c int DEFAULT 1 GENERATED ALWAYS AS (a) STORED)")).startsWith("42601 both default and generation");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (a) STORED DEFAULT 1)")).startsWith("42601 both default and generation");
    assertThat(refused(head + "c serial GENERATED ALWAYS AS (a) STORED)")).startsWith("42601 both default and generation");
    assertThat(refused(head + "c int GENERATED BY DEFAULT AS (a) STORED)"))
        .startsWith("42601 for a generated column, GENERATED ALWAYS must be specified");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (a))")).startsWith("0A000 ");
    assertThat(refused(head + "c int GENERATED ALWAYS AS (a) VIRTUAL)")).startsWith("0A000 ");
    assertThat(refused(head + "FOREIGN KEY (b) REFERENCES e (a) ON DELETE SET NULL)")).isNotEmpty();
  }

  @Test
  void aNewTypeComputesTheValueAnew() {
    run("CREATE TABLE t (id int PRIMARY KEY, price numeric(8,2), total numeric(10,0) GENERATED ALWAYS AS (price * 3) STORED)",
        "INSERT INTO t (id, price) VALUES (1, 1.25)");
    assertThat(rows("SELECT total FROM t")).containsExactly("[4]");
    run("ALTER TABLE t ALTER COLUMN total TYPE numeric(10,2)");
    assertThat(rows("SELECT total FROM t")).containsExactly("[3.75]");
  }

  @Test
  void anEnumColumnIsReadInTheOrderOfItsLabels() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')",
        "CREATE TABLE t (id int PRIMARY KEY, m mood CHECK (m > 'sad'), better boolean GENERATED ALWAYS AS (m > 'ok') STORED,"
            + " same mood GENERATED ALWAYS AS (greatest(m, 'ok')) STORED)",
        "INSERT INTO t (id, m) VALUES (1, 'happy')");
    assertThat(rows("SELECT better, same = 'happy' FROM t")).containsExactly("[true, true]");
    assertThat(refused("INSERT INTO t (id, m) VALUES (2, 'sad')")).startsWith("23514 ");
  }

  @Test
  void aCastThatFollowsTheTimeZoneIsNotImmutable() {
    for (final String column : new String[] { "date GENERATED ALWAYS AS (z) STORED", "text GENERATED ALWAYS AS (z) STORED",
        "timestamptz GENERATED ALWAYS AS (s) STORED" })
      assertThat(refused("CREATE TABLE t (z timestamptz, s timestamp, g " + column + ")"))
          .startsWith("42P17 generation expression is not immutable");
    assertThat(refused("CREATE TABLE t (a int, g text GENERATED ALWAYS AS (rid) STORED)"))
        .contains("A generated column that reads the record id");
    assertThat(refused("CREATE TABLE t (a int, g text GENERATED ALWAYS AS (ctid) STORED)"))
        .startsWith("42P10 cannot use system column \"ctid\" in column generation expression");
  }

  @Test
  void theKeysOfAGeneratedColumn() {
    run("CREATE TABLE p (a int PRIMARY KEY, k int GENERATED ALWAYS AS (a) STORED UNIQUE)",
        "CREATE TABLE c (id int PRIMARY KEY, k int REFERENCES p (k))", "INSERT INTO p (a) VALUES (1)",
        "INSERT INTO c VALUES (1, 1)");
    assertThat(refused("UPDATE p SET a = 2")).startsWith("23503 ");
    // an edge cannot watch a generated key, so this join table is an ordinary table
    run("CREATE TABLE l (source_id int NOT NULL REFERENCES p (k) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES p (a) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    assertThat(database.getSchema().getType("l")).isInstanceOf(com.arcadedb.schema.VertexType.class);
  }

  @Test
  void theExpressionHoldsAsTheTableChanges() {
    run("CREATE TABLE t (id int, a int)");
    assertThat(refused("ALTER TABLE t DROP COLUMN a, ADD COLUMN g int GENERATED ALWAYS AS (a * 2) STORED")).startsWith("42703 ");
    run("CREATE TABLE s (ts timestamp, g timestamp GENERATED ALWAYS AS (ts) STORED)");
    assertThat(refused("ALTER TABLE s ALTER g TYPE timestamptz")).startsWith("42P17 ");
    run("INSERT INTO s (ts) VALUES ('2020-01-01')");

    // the name of the declaring table in an expression holds in a subtype too
    run("CREATE TABLE p (a int, g int GENERATED ALWAYS AS (p.a * 2) STORED)");
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS p").close();
    database.transaction(() -> database.command("sql", "INSERT INTO child SET a = 4").close());
    assertThat(rows("SELECT g FROM child")).containsExactly("[8]");

    // a value that is changed by hand lets no write through
    database.command("sql", "ALTER TYPE p CUSTOM arcadedb_generatedColumns = 'x'").close();
    assertThat(refused("INSERT INTO p (a) VALUES (1)")).contains("cannot be read");
  }

  @Test
  void anEnumLabelThatAnExpressionNamesKeepsItsName() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok')",
        "CREATE TABLE t (m mood, n int GENERATED ALWAYS AS (CASE WHEN m = 'sad' THEN 1 ELSE 0 END) STORED)");
    assertThat(refused("ALTER TYPE mood RENAME VALUE 'sad' TO 'blue'")).startsWith("0A000 ");
    run("ALTER TYPE mood RENAME VALUE 'ok' TO 'fine'", "INSERT INTO t (m) VALUES ('sad')");
    assertThat(rows("SELECT n FROM t")).containsExactly("[1]");
  }

  @Test
  void aCastToAnEnumThatNoColumnReads() {
    run("CREATE TYPE mood AS ENUM ('sad', 'happy')",
        "CREATE TABLE t (a int CHECK ('happy'::mood > 'sad'), m mood GENERATED ALWAYS AS (CASE WHEN a > 0 THEN 'happy'::mood"
            + " ELSE 'sad'::mood END) STORED)",
        "INSERT INTO t (a) VALUES (1), (-1)");
    assertThat(rows("SELECT m = 'happy' FROM t ORDER BY a")).containsExactly("[false]", "[true]");

    // the type and the label it names stay, also where no column of the type is read
    run("CREATE TYPE hue AS ENUM ('red', 'blue')", "CREATE TABLE u (a int CHECK ('blue'::hue > 'red'))");
    assertThat(refused("DROP TYPE hue")).startsWith("2BP01 ");
    assertThat(refused("ALTER TYPE hue RENAME VALUE 'blue' TO 'teal'")).startsWith("0A000 ");
    run("INSERT INTO u VALUES (1)", "DROP TABLE u", "DROP TYPE hue");
  }

  @Test
  void aCheckNotValidOverAGeneratedColumn() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, g int GENERATED ALWAYS AS (a * 2) STORED)",
        "INSERT INTO t (id, a) VALUES (1, 10)", "ALTER TABLE t ADD CONSTRAINT small CHECK (g < 10) NOT VALID");
    assertThat(refused("INSERT INTO t (id, a) VALUES (2, 20)")).startsWith("23514 ");
    assertThat(refused("ALTER TABLE t VALIDATE CONSTRAINT small")).startsWith("23514 ");
    // a change of the table writes the old row again without the check that it was never held to
    run("ALTER TABLE t ADD COLUMN h int GENERATED ALWAYS AS (a + 1) STORED", "ALTER TABLE t RENAME COLUMN a TO b");
    assertThat(rows("SELECT g, h FROM t")).containsExactly("[20, 11]");
    run("UPDATE t SET b = 1");
    run("ALTER TABLE t VALIDATE CONSTRAINT small");
  }

  @Test
  void lookupsAndTheLastRowsByAGeneratedKey() {
    run("CREATE TABLE t (id int PRIMARY KEY, raw text, day date, u uuid GENERATED ALWAYS AS (raw::uuid) STORED,"
        + " at timestamp GENERATED ALWAYS AS (day::timestamp) STORED)",
        "CREATE INDEX ON t (u)", "CREATE INDEX ON t (at)");
    for (int i = 1; i <= 5; i++)
      run("INSERT INTO t (id, raw, day) VALUES (" + i + ", '00000000-0000-0000-0000-00000000000" + i + "', '2020-01-0" + i + "')");
    assertThat(rows("SELECT id FROM t WHERE u = '00000000-0000-0000-0000-000000000003'")).containsExactly("[3]");
    assertThat(rows("SELECT id FROM t WHERE at = '2020-01-02'")).containsExactly("[2]");
    assertThat(rows("SELECT id FROM t ORDER BY at DESC LIMIT 2")).containsExactly("[5]", "[4]");
    assertThat(rows("SELECT id FROM t ORDER BY u LIMIT 2")).containsExactly("[1]", "[2]");
  }

  @Test
  void aDeferredKeyOnAGeneratedColumnAndARollbackToASavepoint() {
    run("CREATE TABLE p (id int PRIMARY KEY)",
        "CREATE TABLE c (id int PRIMARY KEY, a int, g int GENERATED ALWAYS AS (a * 2) STORED REFERENCES p DEFERRABLE INITIALLY DEFERRED)",
        "BEGIN", "INSERT INTO c (id, a) VALUES (1, 1)", "INSERT INTO p VALUES (2)", "COMMIT",
        "BEGIN", "INSERT INTO c (id, a) VALUES (2, 5)");
    assertThat(refused("COMMIT")).startsWith("23503 ");

    // the savepoints of the engine, which the language has no statement for yet
    database.begin();
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    transaction.setSavepoint("s");
    database.command("sql", "UPDATE c SET a = 9").close();
    assertThat(rows("SELECT a, g FROM c")).containsExactly("[9, 18]");
    transaction.rollbackToSavepoint("s");
    assertThat(rows("SELECT a, g FROM c")).containsExactly("[1, 2]");
    database.commit();
    assertThat(rows("SELECT a, g FROM c")).containsExactly("[1, 2]");
  }

  @Test
  void alterTable() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b text)", "INSERT INTO t VALUES (1, 5, 'Ab'), (2, NULL, 'C')");
    assertThat(refused("ALTER TABLE t ADD COLUMN n int GENERATED ALWAYS AS (a) STORED NOT NULL"))
        .startsWith("23502 column \"n\" of relation \"t\" contains null values");
    run("ALTER TABLE t ADD COLUMN g int GENERATED ALWAYS AS (a * 2) STORED",
        "ALTER TABLE t ADD COLUMN x int, ADD COLUMN y int GENERATED ALWAYS AS (x + id) STORED");
    assertThat(rows("SELECT g, y FROM t ORDER BY id")).containsExactly("[10, null]", "[null, null]");

    assertThat(rows("SELECT column_name, is_generated, generation_expression, column_default FROM information_schema.columns"
        + " WHERE table_name = 't' AND column_name IN ('a', 'g') ORDER BY column_name"))
        .containsExactly("[a, NEVER, null, null]", "[g, ALWAYS, (a * 2), null]");

    run("ALTER TABLE t RENAME COLUMN a TO aa", "UPDATE t SET aa = 8 WHERE id = 1");
    assertThat(rows("SELECT g FROM t WHERE id = 1")).containsExactly("[16]");
    run("ALTER TABLE t RENAME COLUMN g TO twice", "ALTER TABLE t RENAME TO u", "UPDATE u SET aa = 9 WHERE id = 1");
    assertThat(rows("SELECT twice FROM u WHERE id = 1")).containsExactly("[18]");

    assertThat(refused("ALTER TABLE u ALTER COLUMN aa TYPE bigint"))
        .startsWith("0A000 cannot alter type of a column used by a generated column");
    assertThat(refused("ALTER TABLE u ALTER COLUMN twice TYPE bigint USING 1")).startsWith("42611 ");
    run("ALTER TABLE u ALTER COLUMN twice TYPE bigint", "UPDATE u SET aa = 10 WHERE id = 1");
    assertThat(rows("SELECT twice FROM u WHERE id = 1")).containsExactly("[20]");

    assertThat(refused("ALTER TABLE u DROP COLUMN aa")).startsWith("2BP01 cannot drop column aa of table u")
        .contains("column twice of table u");
    assertThat(refused("ALTER TABLE u ALTER aa DROP EXPRESSION"))
        .startsWith("55000 column \"aa\" of relation \"u\" is not a generated column");
    run("ALTER TABLE u ALTER aa DROP EXPRESSION IF EXISTS", "ALTER TABLE u ALTER twice DROP EXPRESSION",
        "UPDATE u SET aa = 11 WHERE id = 1");
    assertThat(rows("SELECT twice FROM u WHERE id = 1")).containsExactly("[20]");
    run("UPDATE u SET twice = 1 WHERE id = 1", "ALTER TABLE u DROP COLUMN aa");

    run("ALTER TABLE u DROP COLUMN x CASCADE", "INSERT INTO u (id) VALUES (3)");
    assertThat(refused("SELECT y FROM u")).startsWith("42703 ");
  }
}

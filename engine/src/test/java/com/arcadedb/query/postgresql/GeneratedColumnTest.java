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
    assertThat(refused("CREATE TABLE l (source_id int NOT NULL REFERENCES p (k) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES p (a) ON DELETE CASCADE)"))
        .startsWith("0A000 A link table that refers to a generated column");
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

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
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * ALTER TABLE of a column that a super type declares (fork issues #863 and #883). Every SQLSTATE 42P16 and its message is the one
 * of a PostgreSQL 18 server, for a table that inherits the column, also when the table declares it itself.
 */
class AlterTableInheritedColumnTest extends TestHelper {

  @ParameterizedTest
  @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
      // v is declared by both tables
      "DROP COLUMN v; drop; v",
      "DROP COLUMN IF EXISTS v CASCADE; drop; v",
      "RENAME COLUMN v TO x; rename; v",
      "ALTER COLUMN v TYPE bigint; alter; v",
      "DROP COLUMN w, DROP COLUMN v; drop; v",
      // k is declared by the parent only
      "DROP COLUMN k; drop; k",
      "RENAME COLUMN k TO x; rename; k",
      "ALTER COLUMN k TYPE bigint; alter; k" })
  void anInheritedColumnIsNeitherDroppedNorRenamedNorRetyped(final String action, final String change, final String column) {
    run("CREATE TABLE p (k int, v int)");
    run("CREATE TABLE c (v int, w int)");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
    run("INSERT INTO c (k, v, w) VALUES (1, 2, 3)");

    final Throwable failure = failure("ALTER TABLE c " + action);
    assertThat(failure).hasMessageContaining("cannot " + change + " inherited column \"" + column + "\"");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    assertThat(rows("SELECT k, v, w FROM c")).containsExactly("1|2|3");
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "DROP COLUMN w; SELECT k, v FROM c; 1|2", "RENAME COLUMN w TO x; SELECT k, v, x FROM c; 1|2|3" })
  void aColumnOfTheTableAloneStillChanges(final String action, final String query, final String row) {
    run("CREATE TABLE p (k int, v int)");
    run("CREATE TABLE c (v int, w int)");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
    run("INSERT INTO c (k, v, w) VALUES (1, 2, 3)");

    run("ALTER TABLE c " + action);
    assertThat(rows(query)).containsExactly(row);
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // PostgreSQL changes the child alone, which the engine cannot: refused (fork issue #883)
      "k int DEFAULT 5; ALTER COLUMN k SET DEFAULT 9",
      "k int DEFAULT 5; ALTER COLUMN k DROP DEFAULT",
      "k serial; ALTER COLUMN k DROP DEFAULT",
      "k int; ALTER COLUMN k SET NOT NULL",
      // no change now, but it would have to stay when the parent drops its own (fork issue #894)
      "k int NOT NULL; ALTER COLUMN k SET NOT NULL",
      "k int; ADD PRIMARY KEY (k)",
      "k int; ADD COLUMN z int, ADD PRIMARY KEY (k)" })
  void aChangeThatWouldReachTheParentIsRefused(final String parentColumn, final String action) {
    link(parentColumn + ", x int", "w int");
    final String before = parent();

    assertThat(PostgreSQLErrors.sqlState(failure("ALTER TABLE c " + action))).isEqualTo("0A000");
    assertThat(parent()).isEqualTo(before);
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // the column of the parent only, whose constraint is named, and one that both declare, which has the name of the child's
      "w int; ALTER COLUMN k DROP NOT NULL; p_k_not_null",
      "w int, k int NOT NULL; ALTER COLUMN k DROP NOT NULL; c_k_not_null",
      "w int, k int NOT NULL; DROP CONSTRAINT c_k_not_null; c_k_not_null" })
  void aNotNullOfTheParentIsNotDropped(final String childColumns, final String action, final String constraint) {
    link("k int NOT NULL, x int", childColumns);

    final Throwable failure = failure("ALTER TABLE c " + action);
    assertThat(failure).hasMessageContaining("cannot drop inherited constraint \"" + constraint + "\" of relation \"c\"");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO p (k) VALUES (NULL)"))).isEqualTo("23502");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (k) VALUES (NULL)"))).isEqualTo("23502");
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // the parent has what these ask for, or nothing to drop
      "k int NOT NULL; ADD PRIMARY KEY (k)",
      "k int; ALTER COLUMN k DROP NOT NULL",
      "k int; ALTER COLUMN k DROP DEFAULT",
      // a key and a check of the child alone
      "k int; ADD UNIQUE (k)",
      "k int; ADD CHECK (k > 0)" })
  void aChangeThatLeavesTheParentAloneIsMade(final String parentColumn, final String action) {
    link(parentColumn + ", x int", "w int");
    final String before = parent();

    run("ALTER TABLE c " + action);
    assertThat(parent()).isEqualTo(before);
  }

  @Test
  void aNotNullThatSqlSetInPartOnTheParentIsNotEnough() {
    link("k int, x int", "w int");
    database.command("sql", "ALTER PROPERTY p.k NOTNULL true").close();
    // the row lacks k, which NOTNULL alone accepts; the language would write a null
    database.transaction(() -> database.command("sql", "INSERT INTO c SET w = 1").close());

    assertThat(PostgreSQLErrors.sqlState(failure("ALTER TABLE c ALTER COLUMN k SET NOT NULL"))).isEqualTo("0A000");
  }

  /** What the refusal of SET NOT NULL names holds for the child alone, also after the parent drops its own (fork issue #894). */
  @Test
  void aCheckOfTheChildKeepsNullOutWhenTheParentDropsNotNull() {
    link("k int NOT NULL, x int", "w int");

    assertThat(failure("ALTER TABLE c ALTER COLUMN k SET NOT NULL")).hasMessageContaining("SET NOT NULL of an inherited column");
    run("ALTER TABLE c ADD CHECK (k IS NOT NULL)");
    run("ALTER TABLE p ALTER COLUMN k DROP NOT NULL");

    run("INSERT INTO p (x) VALUES (1)");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (w) VALUES (1)"))).isEqualTo("23514");
  }

  /** The statement that the hint names has to read back as the column it is for. */
  @Test
  void theHintOfTheRefusalQuotesTheName() {
    link("\"Order Id\" int NOT NULL", "w int");

    assertThat(PostgreSQLErrors.hint(failure("ALTER TABLE c ALTER COLUMN \"Order Id\" SET NOT NULL")))
        .contains("ADD CHECK (\"Order Id\" IS NOT NULL)");
  }

  /** The NOT NULL that the key gave would be lost with the key and the NOT NULL of the parent (fork issue #925). */
  @Test
  void aKeyOverAnInheritedColumnIsDroppedOnlyWithACheckInItsPlace() {
    link("k int NOT NULL", "w int");
    run("ALTER TABLE c ADD PRIMARY KEY (k)");

    final Throwable failure = failure("ALTER TABLE c DROP CONSTRAINT c_pkey");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("0A000");
    assertThat(PostgreSQLErrors.hint(failure)).contains("ADD CHECK (k IS NOT NULL)");

    run("ALTER TABLE c ADD CHECK (k IS NOT NULL)");
    run("ALTER TABLE c DROP CONSTRAINT c_pkey");
    run("ALTER TABLE p ALTER COLUMN k DROP NOT NULL");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (w) VALUES (1)"))).isEqualTo("23514");
  }

  @Test
  void theNotNullOfAGrandparentKeepsItsName() {
    run("CREATE TABLE g (k int CONSTRAINT nn NOT NULL)");
    run("CREATE TABLE p (x int)");
    run("CREATE TABLE c (w int)");
    database.command("sql", "ALTER TYPE p SUPERTYPE +g").close();
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();

    assertThat(failure("ALTER TABLE c ALTER COLUMN k DROP NOT NULL"))
        .hasMessageContaining("cannot drop inherited constraint \"nn\" of relation \"c\"");
    assertThat(notNullsOf("c")).containsExactly("nn");
  }

  @Test
  void aColumnThatBothDeclareTakesADefaultOfTheChildAlone() {
    link("k int DEFAULT 5, x int", "w int, k int DEFAULT 5");
    final String before = parent();

    run("ALTER TABLE c ALTER COLUMN k SET DEFAULT 9, ALTER COLUMN k SET NOT NULL");
    run("INSERT INTO c (x) VALUES (1)");
    assertThat(rows("SELECT k FROM c")).containsExactly("9");
    assertThat(parent()).isEqualTo(before);
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "DROP CONSTRAINT p_k_not_null; cannot drop inherited constraint \"p_k_not_null\" of relation \"c\"",
      "DROP CONSTRAINT IF EXISTS p_k_not_null; cannot drop inherited constraint \"p_k_not_null\" of relation \"c\"",
      "RENAME CONSTRAINT p_k_not_null TO other; cannot rename inherited constraint \"p_k_not_null\"" })
  void anInheritedNotNullIsNeitherDroppedNorRenamedByItsName(final String action, final String message) {
    link("k int NOT NULL", "w int");

    final Throwable failure = failure("ALTER TABLE c " + action);
    assertThat(failure).hasMessageContaining(message);
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    assertThat(notNullsOf("c")).containsExactly("p_k_not_null");
  }

  /** The catalog shows the declaration of the table, which the engine enforces. */
  @Test
  void aColumnThatBothDeclareIsShownAsTheTableDeclaresIt() {
    link("k int, x int", "w int, k int");

    run("ALTER TABLE c ALTER COLUMN k SET NOT NULL, ALTER COLUMN k SET DEFAULT 9");

    assertThat(rows("SELECT table_name, column_name, is_nullable, column_default FROM information_schema.columns"
        + " WHERE column_name = 'k' ORDER BY 1")).containsExactly("c|k|NO|9", "p|k|YES|null");
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "p; ALTER COLUMN k DROP NOT NULL", "p; DROP CONSTRAINT p_k_not_null" })
  void aNotNullThatAKeyOfAChildNeedsIsNotDropped(final String table, final String action) {
    link("k int NOT NULL", "w int");
    run("ALTER TABLE c ADD PRIMARY KEY (k)");

    final Throwable failure = failure("ALTER TABLE " + table + " " + action);
    assertThat(failure).hasMessageContaining("column \"k\" is in a primary key");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (w) VALUES (1)"))).isEqualTo("23502");
  }

  /** The default that the parent has already, or none to drop, is no change. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "k int DEFAULT 5; ALTER COLUMN k SET DEFAULT 5",
      "k text DEFAULT 'a'; ALTER COLUMN k SET DEFAULT 'a'", "k int; ALTER COLUMN k SET DEFAULT NULL" })
  void aDefaultThatTheParentHasIsNoChange(final String parentColumn, final String action) {
    link(parentColumn + ", x int", "w int");
    final String before = parent();

    run("ALTER TABLE c " + action);
    assertThat(parent()).isEqualTo(before);
  }

  @Test
  void theOnlyOwnColumnOfATableThatInheritsIsDropped() {
    link("k int", "w int");
    run("INSERT INTO c (k, w) VALUES (1, 2)");

    run("ALTER TABLE c DROP COLUMN w");

    assertThat(rows("SELECT column_name FROM information_schema.columns WHERE table_name = 'c'")).containsExactly("k");
    assertThat(rows("SELECT * FROM c")).containsExactly("1");
  }

  @Test
  void aKeyWhoseIndexSqlDroppedHoldsNothing() {
    link("k int NOT NULL", "w int");
    run("ALTER TABLE c ADD PRIMARY KEY (k)");
    database.command("sql", "DROP INDEX `c[k]`").close();

    run("ALTER TABLE p ALTER COLUMN k DROP NOT NULL");
    run("INSERT INTO c (w) VALUES (1)");
  }

  @Test
  void aDefaultThatSqlChangedOnTheParentIsNotTakenForTheOldOne() {
    link("k int DEFAULT 5", "w int");
    database.command("sql", "ALTER PROPERTY p.k DEFAULT 9").close();

    assertThat(PostgreSQLErrors.sqlState(failure("ALTER TABLE c ALTER COLUMN k SET DEFAULT 5"))).isEqualTo("0A000");
  }

  @Test
  void theDefaultOfAnInheritedEnumColumnIsReadAsItsLabel() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    link("m mood DEFAULT 'sad'", "w int");

    run("ALTER TABLE c ALTER COLUMN m SET DEFAULT 'sad'");
    assertThat(PostgreSQLErrors.sqlState(failure("ALTER TABLE c ALTER COLUMN m SET DEFAULT 'ok'"))).isEqualTo("0A000");
  }

  @Test
  void anOwnCheckWithTheNameOfAnInheritedNotNullIsRenamed() {
    link("k int CONSTRAINT nn NOT NULL", "w int CONSTRAINT nn CHECK (w > 0)");

    run("ALTER TABLE c RENAME CONSTRAINT nn TO x");
    assertThat(notNullsOf("c")).containsExactlyInAnyOrder("nn", "x");
  }

  /** PostgreSQL inherits the check alone; the engine enforces the foreign key and the unique key of the parent too. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "id_pos", "r_fk", "k_u", "c_k_key" })
  void aConstraintThatTheTableHasFromItsParentIsNeitherDroppedNorRenamed(final String name) {
    linkConstraints();
    run("CREATE TABLE g (z int)");
    database.command("sql", "ALTER TYPE g SUPERTYPE +c").close();

    for (final String table : List.of("c", "g")) {
      // the catalog lists the unique key under the name of the table that asks, so c_k_key is a name of c alone
      if (table.equals("g") && name.equals("c_k_key"))
        continue;
      for (final String action : List.of("DROP CONSTRAINT " + name, "DROP CONSTRAINT IF EXISTS " + name)) {
        final Throwable failure = failure("ALTER TABLE " + table + " " + action);
        assertThat(failure).hasMessageContaining("cannot drop inherited constraint \"" + name + "\" of relation \"" + table + "\"");
        assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
      }
      final Throwable failure = failure("ALTER TABLE " + table + " RENAME CONSTRAINT " + name + " TO other");
      assertThat(failure).hasMessageContaining("cannot rename inherited constraint \"" + name + "\"");
      assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42P16");
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "n_nn; ADD CONSTRAINT n_nn CHECK (w > 0)",
      "n_nn; ADD CONSTRAINT n_nn UNIQUE (w)",
      "n_nn; ADD COLUMN q int CONSTRAINT n_nn NOT NULL",
      "id_pos; ADD CONSTRAINT id_pos CHECK (w > 0)",
      "id_pos; ADD CONSTRAINT id_pos UNIQUE (w)",
      "r_fk; ADD CONSTRAINT r_fk CHECK (w > 0)",
      "n_nn; RENAME CONSTRAINT x TO n_nn" })
  void theNameOfAnInheritedConstraintIsTaken(final String name, final String action) {
    linkConstraints();
    // the last case renames a constraint of the child to the name
    if (action.startsWith("RENAME"))
      run("ALTER TABLE c ADD CONSTRAINT x CHECK (w > 0)");

    final Throwable failure = failure("ALTER TABLE c " + action);
    assertThat(failure).hasMessageContaining("constraint \"" + name + "\" for relation \"c\" already exists");
    assertThat(PostgreSQLErrors.sqlState(failure)).isEqualTo("42710");
  }

  /** As PostgreSQL, which merges the two: the table has the check itself too, listed once, and still inherits it. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { "id > 0", "(ID>0)" })
  void aCheckWithTheNameAndExpressionOfAnInheritedOneIsMerged(final String expression) {
    linkConstraints();

    run("ALTER TABLE c ADD CONSTRAINT id_pos CHECK (" + expression + ")");

    assertThat(notNullsOf("c")).containsOnlyOnce("id_pos");
    assertThat(failure("ALTER TABLE c DROP CONSTRAINT id_pos")).hasMessageContaining("cannot drop inherited constraint");
  }

  /** What only the definition of the parent holds is read for the column of the child, by the catalog and by writes. */
  @Test
  void anInheritedColumnHasTheTypeAndTheDefaultThatItsTableDeclares() {
    run("CREATE TABLE p (id int, t text DEFAULT 'x', u uuid, j json, z timestamptz, i int GENERATED ALWAYS AS IDENTITY)");
    run("CREATE TABLE c (w int)");
    run("CREATE TABLE g (v int)");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
    database.command("sql", "ALTER TYPE g SUPERTYPE +c").close();

    for (final String table : List.of("c", "g"))
      assertThat(rows("SELECT column_name, data_type, column_default, is_identity FROM information_schema.columns"
          + " WHERE table_name = '" + table + "' AND column_name IN ('t', 'u', 'j', 'z', 'i') ORDER BY 1"))
          .containsExactly("i|integer|null|NO", "j|json|null|NO", "t|text|'x'::text|NO", "u|uuid|null|NO",
              "z|timestamp with time zone|null|NO");

    run("INSERT INTO g (id, u, z) VALUES (1, 'A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11', '2026-01-01 12:00:00+02')");
    assertThat(rows("SELECT pg_typeof(t), pg_typeof(u), pg_typeof(j), pg_typeof(z) FROM g"))
        .containsExactly("text|uuid|json|timestamp with time zone");
    // the parent reads what the child stored
    assertThat(rows("SELECT u, CAST(z AS text) FROM p")).containsExactly("a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11|2026-01-01 10:00:00+00");
    assertThat(rows("SELECT id FROM g WHERE z = '2026-01-01 05:00:00-05' AND u = '{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}'"))
        .containsExactly("1");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (j) VALUES ('{bad')"))).isEqualTo("22P02");
    run("UPDATE c SET z = '2026-06-01 00:00:00-05'");
    assertThat(rows("SELECT CAST(z AS text) FROM p")).containsExactly("2026-06-01 05:00:00+00");
    // a check of the child reads the column as declared too
    run("ALTER TABLE c ADD CONSTRAINT c_u CHECK (u <> 'B0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11')");
    assertThat(PostgreSQLErrors.sqlState(failure("INSERT INTO c (u) VALUES ('b0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11')")))
        .isEqualTo("23514");
  }

  private void linkConstraints() {
    run("CREATE TABLE r (id int PRIMARY KEY)");
    link("id int CONSTRAINT id_pos CHECK (id > 0), r int CONSTRAINT r_fk REFERENCES r, n int CONSTRAINT n_nn NOT NULL,"
        + " k int CONSTRAINT k_u UNIQUE", "w int");
  }

  private List<String> notNullsOf(final String table) {
    return rows("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = '" + table + "'");
  }

  private void link(final String parentColumns, final String childColumns) {
    run("CREATE TABLE p (" + parentColumns + ")");
    run("CREATE TABLE c (" + childColumns + ")");
    database.command("sql", "ALTER TYPE c SUPERTYPE +p").close();
  }

  /** How the parent declares its column. */
  private String parent() {
    final Property property = database.getSchema().getType("p").getPropertyIfExists("k");
    // the default as the catalog reads it: getDefaultValue() evaluates it, which takes a number of a serial column
    return property.isNotNull() + " " + property.isMandatory() + " " + property.getCustomKeys()
        + " " + rows("SELECT column_default, is_nullable FROM information_schema.columns WHERE table_name = 'p'"
        + " AND column_name = 'k'");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private Throwable failure(final String statement) {
    return catchThrowable(() -> run(statement));
  }

  private List<String> rows(final String query) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", query)) {
      while (rows.hasNext()) {
        final var row = rows.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(String.valueOf((Object) row.getProperty(name)));
        out.add(String.join("|", values));
      }
    }
    return out;
  }
}

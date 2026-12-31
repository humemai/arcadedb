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
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.Answers;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code COMMENT ON}, {@code obj_description}, and {@code col_description} (fork issue #852). */
class CommentTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE notes (id int PRIMARY KEY, body text)");
    run("CREATE INDEX notes_body_idx ON notes (body)");
    run("CREATE VIEW short AS SELECT id FROM notes");
  }

  @Test
  void aCommentIsKeptAndRead() {
    run("COMMENT ON TABLE notes IS 'it''s the memory'");
    run("COMMENT ON COLUMN public.notes.body IS 'the text'");
    run("COMMENT ON INDEX notes_body_idx IS 'for search'");
    run("COMMENT ON VIEW short IS 'ids'");
    assertThat(value("obj_description('notes'::regclass)")).isEqualTo("it's the memory");
    assertThat(value("obj_description('public.notes'::regclass, 'pg_class')")).isEqualTo("it's the memory");
    assertThat(value("obj_description('notes'::regclass, 'pg_proc')")).isEqualTo("null");
    assertThat(value("obj_description('short'::regclass)")).isEqualTo("ids");
    assertThat(value("col_description('notes'::regclass, 2)")).isEqualTo("the text");
    assertThat(value("col_description('notes'::regclass, 1)")).isEqualTo("null");
    assertThat(value("col_description('notes'::regclass, 9)")).isEqualTo("null");
    assertThat(value("obj_description('notes_body_idx'::regclass)")).isEqualTo("for search");
    reopenDatabase();
    assertThat(value("obj_description('notes'::regclass)")).isEqualTo("it's the memory");
    assertThat(value("col_description('notes'::regclass, 2)")).isEqualTo("the text");
  }

  @Test
  void nullAndAnEmptyTextRemoveIt() {
    run("COMMENT ON TABLE notes IS 'a'");
    run("COMMENT ON TABLE notes IS NULL");
    assertThat(value("obj_description('notes'::regclass)")).isEqualTo("null");
    run("COMMENT ON COLUMN notes.body IS 'a'");
    run("COMMENT ON COLUMN notes.body IS ''");
    assertThat(value("col_description('notes'::regclass, 2)")).isEqualTo("null");
  }

  @Test
  void itGoesWithARenameAndWithADrop() {
    run("COMMENT ON TABLE notes IS 'a'");
    run("COMMENT ON COLUMN notes.body IS 'b'");
    run("COMMENT ON INDEX notes_body_idx IS 'c'");
    run("DROP VIEW short");
    run("ALTER TABLE notes RENAME COLUMN body TO content");
    run("ALTER TABLE notes RENAME TO memos");
    assertThat(value("obj_description('memos'::regclass)")).isEqualTo("a");
    assertThat(value("col_description('memos'::regclass, 2)")).isEqualTo("b");
    run("DROP INDEX notes_body_idx");
    run("CREATE INDEX notes_body_idx ON memos (content)");
    assertThat(value("obj_description('notes_body_idx'::regclass)")).isEqualTo("null");
    run("DROP TABLE memos");
    run("CREATE TABLE memos (id int PRIMARY KEY)");
    assertThat(value("obj_description('memos'::regclass)")).isEqualTo("null");
  }

  @Test
  void aRollbackGivesTheOldOneBack() {
    run("COMMENT ON TABLE notes IS 'old'");
    run("BEGIN");
    run("COMMENT ON TABLE notes IS 'new'");
    run("COMMENT ON COLUMN notes.body IS 'new'");
    assertThat(value("obj_description('notes'::regclass)")).isEqualTo("new");
    run("ROLLBACK");
    assertThat(value("obj_description('notes'::regclass)")).isEqualTo("old");
    assertThat(value("col_description('notes'::regclass, 2)")).isEqualTo("null");
  }

  @Test
  void anotherTypeOfTheColumnKeepsIt() {
    run("CREATE TABLE n (id int PRIMARY KEY, \"order\" int)");
    run("COMMENT ON COLUMN n.order IS 'a'");
    run("ALTER TABLE n ALTER COLUMN \"order\" TYPE bigint");
    assertThat(value("col_description('n'::regclass, 2)")).isEqualTo("a");
  }

  @Test
  void aRollbackGivesItBackAfterOtherChangesOfTheObject() {
    run("DROP VIEW short");
    run("COMMENT ON COLUMN notes.body IS 'old'");
    run("BEGIN");
    run("COMMENT ON COLUMN notes.body IS 'new'");
    run("ALTER TABLE notes RENAME COLUMN body TO content");
    run("ROLLBACK");
    assertThat(value("col_description('notes'::regclass, 2)")).isEqualTo("old");
    run("CREATE VIEW short AS SELECT id FROM notes");
    run("COMMENT ON VIEW short IS 'ids'");
    run("BEGIN");
    run("DROP VIEW short");
    run("CREATE VIEW short AS SELECT body FROM notes");
    assertThat(value("obj_description('short'::regclass)")).isEqualTo("null");
    run("ROLLBACK");
    assertThat(value("obj_description('short'::regclass)")).isEqualTo("ids");
  }

  @Test
  void theErrorsOfPostgreSQL() {
    assertRefused("COMMENT ON TABLE nope IS 'a'", "42P01", "relation \"nope\" does not exist");
    assertRefused("COMMENT ON COLUMN notes.nope IS 'a'", "42703", "nope");
    assertRefused("COMMENT ON TABLE short IS 'a'", "42809", "\"short\" is not a table");
    assertRefused("COMMENT ON VIEW notes IS 'a'", "42809", "\"notes\" is not a view");
    assertRefused("COMMENT ON INDEX notes IS 'a'", "42809", "\"notes\" is not an index");
    // the names of an index, the index of a key, and a sequence are taken, by another kind of relation
    run("CREATE SEQUENCE counter");
    for (final String name : new String[] { "notes_body_idx", "notes_pkey", "counter" }) {
      assertRefused("COMMENT ON TABLE " + name + " IS 'a'", "42809", "\"" + name + "\" is not a table");
      assertRefused("COMMENT ON VIEW " + name + " IS 'a'", "42809", "\"" + name + "\" is not a view");
      assertRefused("COMMENT ON COLUMN " + name + ".body IS 'a'", "42809", "cannot set comment on relation \"" + name + "\"");
    }
    assertRefused("COMMENT ON INDEX counter IS 'a'", "42809", "\"counter\" is not an index");
    assertRefused("COMMENT ON INDEX short IS 'a'", "42809", "\"short\" is not an index");
    assertRefused("COMMENT ON COLUMN body IS 'a'", "42601", "column name must be qualified");
    assertRefused("COMMENT ON TABLE notes IS 5", "42601", "syntax error");
  }

  @Test
  void whatTheLanguageKeepsNoCommentOfIsRefused() {
    assertRefused("COMMENT ON EXTENSION vector IS 'a'", "0A000", "COMMENT");
    assertRefused("COMMENT ON COLUMN short.id IS 'a'", "0A000", "a column of a view");
    assertRefused("COMMENT ON INDEX notes_pkey IS 'a'", "0A000", "the index of a constraint");
  }

  @Test
  void aCommentOnASequence() {
    run("CREATE SEQUENCE s");
    run("CREATE TABLE things (id serial)");
    run("COMMENT ON SEQUENCE s IS 'own'");
    run("COMMENT ON SEQUENCE public.things_id_seq IS 'serial'");
    assertThat(value("obj_description('s'::regclass)")).isEqualTo("own");
    assertThat(value("obj_description('s'::regclass, 'pg_class')")).isEqualTo("own");
    assertThat(value("obj_description('things_id_seq'::regclass)")).isEqualTo("serial");
    reopenDatabase();
    run("ALTER SEQUENCE s RENAME TO t");
    assertThat(value("obj_description('t'::regclass)")).isEqualTo("own");
    run("BEGIN");
    run("COMMENT ON SEQUENCE t IS 'gone'");
    run("ROLLBACK");
    assertThat(value("obj_description('t'::regclass)")).isEqualTo("own");
    run("DROP SEQUENCE t");
    run("CREATE SEQUENCE t");
    assertThat(value("obj_description('t'::regclass)")).isEqualTo("null");
    assertRefused("COMMENT ON SEQUENCE nope IS 'a'", "42P01", "relation \"nope\" does not exist");
    for (final String name : new String[] { "notes", "short", "notes_body_idx", "notes_pkey" })
      assertRefused("COMMENT ON SEQUENCE " + name + " IS 'a'", "42809", "\"" + name + "\" is not a sequence");
  }

  @Test
  void theErrorsOfACommentOnAConstraint() {
    run("CREATE SEQUENCE s");
    run("CREATE TABLE things (a int CONSTRAINT uq UNIQUE, b int CONSTRAINT positive CHECK (b > 0), c int NOT NULL)");
    for (final String name : new String[] { "uq", "positive", "things_c_not_null", "UQ" })
      run("COMMENT ON CONSTRAINT " + name + " ON public.things IS 'a'");
    assertRefused("COMMENT ON CONSTRAINT \"UQ\" ON things IS 'a'", "42704", "constraint \"UQ\" for table \"things\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT nope ON things IS 'a'", "42704", "constraint \"nope\" for table \"things\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT uq ON nope IS 'a'", "42P01", "relation \"nope\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT uq ON nosuch.things IS 'a'", "3F000", "schema \"nosuch\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT uq ON short IS 'a'", "42704", "for table \"short\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT uq ON s IS 'a'", "42704", "for table \"s\" does not exist");
    assertRefused("COMMENT ON CONSTRAINT uq ON notes_body_idx IS 'a'", "42809", "cannot open relation \"notes_body_idx\"");
  }

  /** A type that {@code sql} made has keys in the catalog that no definition of this language stores. */
  @Test
  void aCommentOnAKeyOfATypeOfSql() {
    database.command("sql", "CREATE DOCUMENT TYPE person").close();
    database.command("sql", "CREATE PROPERTY person.id INTEGER (mandatory true, notnull true)").close();
    database.command("sql", "CREATE INDEX ON person (id) UNIQUE").close();
    final Table table = RelationalCatalog.of(database).table("person");
    final String key = table.primaryKey() != null ? table.primaryKey().name() : table.uniqueKeys().getFirst().name();
    run("COMMENT ON CONSTRAINT \"" + key + "\" ON person IS 'key'");
    assertThat(comment("person", key)).isEqualTo("key");
  }

  /** The comment goes with the constraint: with its new name, and away with it, so that a later one of the name has none. */
  @Test
  void theCommentOfAConstraintFollowsIt() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    run("CREATE TABLE things (a int CONSTRAINT uq UNIQUE, b int CONSTRAINT positive CHECK (b > 0), c int REFERENCES p, d int NOT NULL,"
        + " e int REFERENCES p)");
    for (final String name : new String[] { "uq", "positive", "things_c_fkey", "things_d_not_null", "things_e_fkey" })
      run("COMMENT ON CONSTRAINT " + name + " ON things IS '" + name + "'");

    run("ALTER TABLE things RENAME CONSTRAINT uq TO uq2");
    assertThat(comment("things", "uq2")).isEqualTo("uq");
    assertThat(comment("things", "uq")).isNull();
    run("ALTER TABLE things RENAME COLUMN d TO f");
    assertThat(comment("things", "things_d_not_null")).isEqualTo("things_d_not_null");

    run("BEGIN");
    run("ALTER TABLE things DROP CONSTRAINT positive");
    assertThat(comment("things", "positive")).isNull();
    run("ROLLBACK");
    assertThat(comment("things", "positive")).isEqualTo("positive");

    run("ALTER TABLE things DROP CONSTRAINT positive, ADD CONSTRAINT positive CHECK (b > 1)");
    assertThat(comment("things", "positive")).isNull();
    run("ALTER TABLE things DROP CONSTRAINT things_c_fkey");
    run("ALTER TABLE things ADD FOREIGN KEY (c) REFERENCES p");
    assertThat(comment("things", "things_c_fkey")).isNull();
    run("ALTER TABLE things DROP CONSTRAINT uq2");
    run("ALTER TABLE things ADD CONSTRAINT uq2 UNIQUE (a)");
    assertThat(comment("things", "uq2")).isNull();
    run("ALTER TABLE things ALTER COLUMN f DROP NOT NULL");
    run("ALTER TABLE things ALTER COLUMN f SET NOT NULL");
    assertThat(comment("things", "things_d_not_null")).isNull();
    run("COMMENT ON CONSTRAINT things_f_not_null ON things IS 'a'");
    run("ALTER TABLE things ALTER COLUMN f DROP NOT NULL, ALTER COLUMN f SET NOT NULL");
    assertThat(comment("things", "things_f_not_null")).isNull();
    run("COMMENT ON CONSTRAINT uq2 ON things IS 'a'");
    run("CREATE INDEX \"constraint:uq2\" ON things (b)");
    run("COMMENT ON INDEX \"constraint:uq2\" IS 'index'");
    assertThat(comment("things", "uq2")).isEqualTo("a");
    // the key of another table that goes with the table that it refers to
    run("DROP TABLE p CASCADE");
    assertThat(comment("things", "things_e_fkey")).isNull();
  }

  /** The comment of a sequence is taken out of the schema with it (fork issue #994), however it goes, and kept by a rollback. */
  @Test
  void theCommentOfADroppedSequenceGoesWithIt() {
    run("CREATE SEQUENCE s");
    run("CREATE TABLE things (id serial, n int GENERATED ALWAYS AS IDENTITY, k int)");
    run("CREATE TABLE others (id serial)");
    for (final String name : new String[] { "s", "things_id_seq", "things_n_seq", "others_id_seq" })
      run("COMMENT ON SEQUENCE " + name + " IS '" + name + "'");
    assertThat(sequenceComments()).isEqualTo(4);

    for (final String drop : new String[] { "DROP SEQUENCE s", "ALTER TABLE things DROP COLUMN id", "DROP TABLE others" }) {
      run("BEGIN");
      run(drop);
      run("ROLLBACK");
      assertThat(sequenceComments()).as(drop).isEqualTo(4);
    }
    assertThat(value("obj_description('s'::regclass)")).isEqualTo("s");
    assertThat(value("obj_description('things_id_seq'::regclass)")).isEqualTo("things_id_seq");

    run("DROP SEQUENCE s");
    assertThat(sequenceComments()).isEqualTo(3);
    run("ALTER TABLE things DROP COLUMN id");
    assertThat(sequenceComments()).isEqualTo(2);
    run("BEGIN");
    run("DROP TABLE others");
    run("COMMIT");
    assertThat(sequenceComments()).isEqualTo(1);
    run("DROP TABLE things");
    assertThat(sequenceComments()).isZero();
  }

  /** A child table keeps its own comment on a constraint that it has from its parent, which follows the constraint. */
  @Test
  void theCommentOnAnInheritedConstraintFollowsItFromTheParent() {
    run("CREATE TABLE parent (k int CONSTRAINT positive CHECK (k > 0))");
    run("CREATE TABLE child (w int)");
    run("CREATE TABLE grandchild (x int)");
    database.command("sql", "ALTER TYPE child SUPERTYPE +parent").close();
    database.command("sql", "ALTER TYPE grandchild SUPERTYPE +child").close();
    run("COMMENT ON CONSTRAINT positive ON child IS 'child'");
    run("COMMENT ON CONSTRAINT positive ON grandchild IS 'grandchild'");

    run("ALTER TABLE parent RENAME CONSTRAINT positive TO above");
    assertThat(comment("child", "above")).isEqualTo("child");
    assertThat(comment("grandchild", "above")).isEqualTo("grandchild");
    assertThat(comment("child", "positive")).isNull();

    run("BEGIN");
    run("ALTER TABLE parent DROP CONSTRAINT above");
    assertThat(comment("grandchild", "above")).isNull();
    run("ROLLBACK");
    assertThat(comment("grandchild", "above")).isEqualTo("grandchild");

    run("ALTER TABLE parent DROP CONSTRAINT above");
    run("ALTER TABLE parent ADD CONSTRAINT above CHECK (k > 1)");
    assertThat(comment("child", "above")).isNull();
    assertThat(comment("grandchild", "above")).isNull();

    run("ALTER TABLE parent ALTER COLUMN k SET NOT NULL");
    run("COMMENT ON CONSTRAINT parent_k_not_null ON grandchild IS 'old'");
    run("ALTER TABLE parent ALTER COLUMN k DROP NOT NULL, ALTER COLUMN k SET NOT NULL");
    assertThat(comment("grandchild", "parent_k_not_null")).isNull();
  }

  /** A table below keeps the comment of its own constraint, and loses that on a foreign key that goes with its table. */
  @Test
  void theCommentOfATableBelowStaysWithItsOwnConstraint() {
    run("CREATE TABLE referred (id int PRIMARY KEY)");
    run("CREATE TABLE parent (k int CONSTRAINT a CHECK (k > 0), j int CONSTRAINT nn NOT NULL, r int CONSTRAINT fk REFERENCES referred)");
    run("CREATE TABLE other (i int CONSTRAINT nn NOT NULL)");
    run("CREATE TABLE child (w int CONSTRAINT b CHECK (w > 0))");
    database.command("sql", "ALTER TYPE child SUPERTYPE +parent").close();
    database.command("sql", "ALTER TYPE child SUPERTYPE +other").close();
    run("COMMENT ON CONSTRAINT a ON child IS 'inherited'");
    run("COMMENT ON CONSTRAINT b ON child IS 'own'");
    run("COMMENT ON CONSTRAINT nn ON child IS 'both'");
    run("COMMENT ON CONSTRAINT fk ON child IS 'key'");

    run("ALTER TABLE parent RENAME CONSTRAINT a TO b");
    assertThat(comment("child", "b")).isEqualTo("own");
    assertThat(comment("child", "a")).isNull();
    run("ALTER TABLE parent ALTER COLUMN j DROP NOT NULL");
    assertThat(comment("child", "nn")).isEqualTo("both");
    run("DROP TABLE referred CASCADE");
    assertThat(comment("child", "fk")).isNull();
  }

  private long sequenceComments() {
    return database.getSchema().getType(Sequences.TYPE_NAME).getCustomKeys().stream().filter(key -> key.startsWith("postgresql_comment:")).count();
  }

  /** The text that the schema keeps: no catalog of this language lists the constraints. */
  private String comment(final String table, final String constraint) {
    return Comments.ofConstraint(database.getSchema().getType(table), constraint);
  }

  private String value(final String expression) {
    return Answers.rows(database, "SELECT " + expression).getFirst();
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private void assertRefused(final String sql, final String state, final String message) {
    Answers.assertRefused(database, sql, state, message);
  }
}

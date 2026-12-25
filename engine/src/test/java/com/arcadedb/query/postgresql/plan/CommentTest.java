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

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
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rollback of a change of a comment, a view, an enum type, or a sequence puts back only what is still as its statement made it:
 * what another session changed since stays (fork issue #899). The other session is another thread.
 */
class TakeBackBesideAnotherSessionTest extends TestHelper {

  @Test
  void anOptionOfASequenceThatAnotherSessionSetStays() {
    sql("CREATE SEQUENCE s MAXVALUE 300");
    database.begin();
    sql("ALTER SEQUENCE s MAXVALUE 100 CYCLE");
    elsewhere("ALTER SEQUENCE s INCREMENT BY 10");
    elsewhere("ALTER SEQUENCE s MAXVALUE 500");
    database.rollback();

    final Sequences.Named s = Sequences.named(database, "s");
    assertThat(s.increment()).isEqualTo(10);
    assertThat(s.maximum()).isEqualTo(500);
    assertThat(s.cycle()).isFalse();
  }

  @Test
  void anOwnerOfASequenceThatAnotherSessionSetStays() {
    sql("CREATE SEQUENCE s");
    for (final String table : List.of("a", "b", "c"))
      sql("CREATE TABLE " + table + " (id integer)");
    sql("ALTER SEQUENCE s OWNED BY a.id");
    database.begin();
    sql("ALTER SEQUENCE s OWNED BY b.id");
    elsewhere("ALTER SEQUENCE s OWNED BY c.id");
    database.rollback();

    assertThat(owned("a")).isNull();
    assertThat(owned("b")).isNull();
    assertThat(owned("c")).isEqualTo(Sequences.named(database, "s").key());
  }

  @Test
  void aCommentThatAnotherSessionWroteStays() {
    sql("CREATE TABLE t (id integer)");
    sql("CREATE INDEX t_i ON t (id)");
    sql("CREATE VIEW v AS SELECT id FROM t");
    for (final String object : List.of("TABLE t", "COLUMN t.id", "INDEX t_i", "VIEW v")) {
      sql("COMMENT ON " + object + " IS 'before'");
      database.begin();
      sql("COMMENT ON " + object + " IS 'mine'");
      elsewhere("COMMENT ON " + object + " IS 'theirs'");
      database.rollback();
    }

    assertThat(Comments.ofTable(database.getSchema().getType("t"))).isEqualTo("theirs");
    assertThat(database.getSchema().getType("t").getProperty("id").getCustomValue("postgresql_comment")).isEqualTo("theirs");
    assertThat(Comments.ofIndex(database.getSchema().getType("t"), "t_i")).isEqualTo("theirs");
    assertThat(Comments.ofView(database, "v")).isEqualTo("theirs");
  }

  @Test
  void aViewThatAnotherSessionDefinedStays() {
    sql("CREATE VIEW replaced AS SELECT 1 AS n");
    sql("CREATE VIEW dropped AS SELECT 1 AS n");
    database.begin();
    sql("CREATE OR REPLACE VIEW replaced AS SELECT 2 AS n");
    sql("CREATE VIEW made AS SELECT 2 AS n");
    sql("DROP VIEW dropped");
    for (final String view : List.of("replaced", "made"))
      elsewhere("CREATE OR REPLACE VIEW " + view + " AS SELECT 3 AS n");
    elsewhere("CREATE VIEW dropped AS SELECT 3 AS n");
    database.rollback();

    for (final String view : List.of("replaced", "made", "dropped"))
      assertThat(column("SELECT n FROM " + view, "n")).as(view).containsExactly("3");
  }

  @Test
  void aLabelAndATypeThatAnotherSessionAddedStay() {
    sql("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    sql("CREATE TYPE gone AS ENUM ('a')");
    database.begin();
    sql("ALTER TYPE mood ADD VALUE 'mine'");
    sql("ALTER TYPE mood RENAME VALUE 'sad' TO 'low'");
    sql("DROP TYPE gone");
    elsewhere("ALTER TYPE mood ADD VALUE 'theirs'");
    elsewhere("CREATE TYPE gone AS ENUM ('b')");
    database.rollback();

    assertThat(EnumTypes.find(database, "mood").labels()).containsExactly("sad", "ok", "theirs");
    assertThat(EnumTypes.find(database, "gone").labels()).containsExactly("b");
  }

  @Test
  void theRowsOfARolledBackRenameKeepALabelThatTheTypeHas() {
    sql("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    sql("CREATE TABLE t (m mood)");
    sql("INSERT INTO t VALUES ('sad')");
    database.begin();
    sql("ALTER TYPE mood RENAME VALUE 'sad' TO 'low'");
    elsewhere("ALTER TYPE mood RENAME VALUE 'low' TO 'down'");
    database.rollback();

    assertThat(column("SELECT m FROM t", "m")).containsExactly("sad");
    assertThat(EnumTypes.find(database, "mood").labels()).containsExactly("sad", "down", "ok");
    sql("UPDATE t SET m = 'sad'");
  }

  @Test
  void theBoundsOfASequenceStayTogetherWhenTheOldOnesNoLongerFit() {
    sql("CREATE SEQUENCE s MAXVALUE 100");
    database.begin();
    sql("ALTER SEQUENCE s MAXVALUE 1000");
    elsewhere("ALTER SEQUENCE s MINVALUE 500 START 500 RESTART");
    database.rollback();

    final Sequences.Named s = Sequences.named(database, "s");
    assertThat(s.minimum()).isEqualTo(500);
    assertThat(s.maximum()).isEqualTo(1000);
  }

  @Test
  void aSequenceThatAnotherSessionDroppedDoesNotHoldUpTheRestOfTheRollback() {
    sql("CREATE SEQUENCE kept");
    sql("CREATE SEQUENCE s");
    sql("CREATE TABLE a (id integer)");
    database.begin();
    sql("DROP SEQUENCE kept");
    sql("ALTER SEQUENCE s MAXVALUE 100");
    sql("ALTER SEQUENCE s OWNED BY a.id");
    elsewhere("DROP SEQUENCE s");
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("kept");
    assertThat(owned("a")).isNull();
  }

  @Test
  void withoutAnotherSessionEverythingIsAsBefore() {
    sql("CREATE TABLE t (id integer)");
    sql("CREATE VIEW v AS SELECT id FROM t");
    sql("COMMENT ON VIEW v IS 'before'");
    sql("CREATE TYPE mood AS ENUM ('sad')");
    sql("CREATE SEQUENCE s MAXVALUE 300");
    final Views before = Views.find(database, "v");
    database.begin();
    sql("COMMENT ON VIEW v IS 'mine'");
    sql("COMMENT ON VIEW v IS 'mine again'");
    sql("CREATE OR REPLACE VIEW v AS SELECT id, 1 AS n FROM t");
    sql("ALTER TABLE t RENAME TO u");
    sql("DROP VIEW v");
    sql("ALTER TYPE mood ADD VALUE 'ok'");
    sql("ALTER SEQUENCE s MAXVALUE 100");
    sql("ALTER SEQUENCE s MAXVALUE 200");
    database.rollback();

    assertThat(Views.find(database, "v")).isEqualTo(before);
    assertThat(Comments.ofView(database, "v")).isEqualTo("before");
    assertThat(EnumTypes.find(database, "mood").labels()).containsExactly("sad");
    assertThat(Sequences.named(database, "s").maximum()).isEqualTo(300);
  }

  private Object owned(final String table) {
    return database.getSchema().getType(table).getProperty("id").getCustomValue(Sequences.OWNED_KEY);
  }

  private void elsewhere(final String statement) {
    final Throwable[] failure = new Throwable[1];
    final Thread other = new Thread(() -> sql(statement));
    other.setUncaughtExceptionHandler((thread, thrown) -> failure[0] = thrown);
    other.start();
    try {
      other.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(failure[0]).as(statement).isNull();
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> column(final String query, final String name) {
    try (final ResultSet result = database.query("postgresql", query)) {
      return result.stream().map(row -> String.valueOf(row.<Object>getProperty(name))).collect(Collectors.toList());
    }
  }
}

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
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A datetime property that {@code sql} declares keeps fewer digits of a second than the microseconds of a {@code timestamp} (fork
 * issue #1107): the catalog says how many, and a value written by this language is cut to them, as the engine and the
 * {@code sql} language cut it, where PostgreSQL rounds.
 */
class DatetimePrecisionTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("sqlscript", """
        CREATE VERTEX TYPE t;
        CREATE PROPERTY t.id INTEGER;
        CREATE PROPERTY t.seconds DATETIME_SECOND;
        CREATE PROPERTY t.millis DATETIME;
        CREATE PROPERTY t.micros DATETIME_MICROS;
        CREATE PROPERTY t.nanos DATETIME_NANOS;""");
  }

  @Test
  void theCatalogSaysThePrecisionOfTheProperty() {
    assertThat(Answers.rows(database, "SELECT column_name || ' ' || datetime_precision AS v FROM information_schema.columns"
        + " WHERE table_name = 't' AND data_type = 'timestamp without time zone' ORDER BY column_name"))
        .isEqualTo(List.of("micros 6", "millis 3", "nanos 6", "seconds 0"));
  }

  @Test
  void extraDigitsOfAWrittenValueAreCut() {
    run("INSERT INTO t (id, seconds, millis, micros) VALUES (1, '2026-03-04 05:06:07.5', '2026-03-04 05:06:07.123956',"
        + " '2026-03-04 05:06:07.123956')");
    run("INSERT INTO t (id, millis) VALUES (3, '1969-12-31 23:59:59.9995')");

    assertRow(1, "2026-03-04 05:06:07|2026-03-04 05:06:07.123|2026-03-04 05:06:07.123956");
    assertRow(3, "|1969-12-31 23:59:59.999|");
  }

  @Test
  void anUpdateAndABoundValueAreCutToo() {
    run("INSERT INTO t (id) VALUES (1)");
    run("UPDATE t SET millis = timestamp '9999-12-31 23:59:59.9999'");
    assertRow(1, "|9999-12-31 23:59:59.999|");

    database.command("postgresql", "UPDATE t SET millis = $1 WHERE id = 1", LocalDateTime.of(2026, 3, 4, 5, 6, 7, 123_956_000))
        .close();
    assertRow(1, "|2026-03-04 05:06:07.123|");
  }

  @Test
  void returningAnswersTheValueThatIsKept() {
    assertThat(Answers.rows(database, "INSERT INTO t (id, millis) VALUES (1, '2026-03-04 05:06:07.123956')"
        + " RETURNING millis::text AS v")).isEqualTo(List.of("2026-03-04 05:06:07.123"));
    assertThat(Answers.rows(database, "UPDATE t SET seconds = '2026-03-04 05:06:07.9' RETURNING seconds::text AS v"))
        .isEqualTo(List.of("2026-03-04 05:06:07"));
  }

  @Test
  void aKeyIsFoundByTheTextThatWasWritten() {
    run("CREATE TABLE made (at_ timestamp(3) PRIMARY KEY, n int)");
    run("CREATE TABLE child (at_ timestamp(3) REFERENCES made (at_))");
    run("INSERT INTO made VALUES ('2026-03-04 05:06:07.123956', 1)");

    run("INSERT INTO child VALUES ('2026-03-04 05:06:07.123956')");
    Answers.assertRefused(database, "INSERT INTO made VALUES ('2026-03-04 05:06:07.123111', 2)", "23505", "duplicate key");
    run("INSERT INTO made VALUES ('2026-03-04 05:06:07.123956', 3) ON CONFLICT (at_) DO UPDATE SET n = excluded.n");

    assertThat(Answers.rows(database, "SELECT n AS v FROM made")).isEqualTo(List.of("3"));
  }

  @Test
  void createTableTakesTheTypeThatTheCatalogSays() {
    run("CREATE TABLE made (id int PRIMARY KEY, seconds timestamp(0) without time zone, millis timestamp(3),"
        + " micros timestamp(6) without time zone, instant timestamptz(3), whole timestamp(0) with time zone)");
    run("ALTER TABLE made ADD COLUMN later timestamp(3)");

    assertThat(database.getSchema().getType("made").getProperty("seconds").getType()).isEqualTo(Type.DATETIME_SECOND);
    assertThat(database.getSchema().getType("made").getProperty("millis").getType()).isEqualTo(Type.DATETIME);
    assertThat(database.getSchema().getType("made").getProperty("micros").getType()).isEqualTo(Type.DATETIME_MICROS);
    assertThat(database.getSchema().getType("made").getProperty("instant").getType()).isEqualTo(Type.DATETIME);
    assertThat(Answers.rows(database, "SELECT column_name || ' ' || data_type || ' ' || datetime_precision AS v"
        + " FROM information_schema.columns WHERE table_name = 'made' AND column_name <> 'id' ORDER BY column_name"))
        .isEqualTo(List.of("instant timestamp with time zone 3", "later timestamp without time zone 3",
            "micros timestamp without time zone 6", "millis timestamp without time zone 3",
            "seconds timestamp without time zone 0", "whole timestamp with time zone 0"));

    run("INSERT INTO made (id, seconds, millis, instant, later) VALUES (1, '2026-03-04 05:06:07.5',"
        + " '2026-03-04 05:06:07.123956', '2026-03-04 05:06:07.123956+02', '2026-03-04 05:06:07.0005')");
    assertThat(made("seconds::text || '|' || millis::text || '|' || instant::text || '|' || later::text", 1))
        .isEqualTo("2026-03-04 05:06:07|2026-03-04 05:06:07.123|2026-03-04 03:06:07.123+00|2026-03-04 05:06:07");
  }

  @Test
  void aDefaultOfAPreciseColumnIsCut() {
    run("CREATE TABLE made (id int, fixed timestamp(3) DEFAULT '2026-03-04 05:06:07.123956',"
        + " clock timestamp(0) DEFAULT CURRENT_TIMESTAMP, now_ timestamptz(3) DEFAULT now())");
    run("INSERT INTO made (id) VALUES (1)");
    run("ALTER TABLE made ADD COLUMN added timestamp(0) DEFAULT '2026-03-04 05:06:07.5'");
    run("ALTER TABLE made ADD COLUMN ticked timestamp(3) DEFAULT CURRENT_TIMESTAMP");
    database.transaction(() -> database.command("sql", "INSERT INTO made SET id = 2").close());

    assertThat(made("fixed::text || '|' || added::text", 1)).isEqualTo("2026-03-04 05:06:07.123|2026-03-04 05:06:07");
    assertThat(made("fixed::text", 2)).isEqualTo("2026-03-04 05:06:07.123");
    // a value that the precision of its column cut is the same when it is rounded to it
    assertThat(made("(clock = clock::timestamp(0))::text || (now_ = now_::timestamptz(3))::text"
        + " || (ticked = ticked::timestamp(3))::text", 1)).isEqualTo("truetruetrue");
    // set later, and a value before 1970
    run("ALTER TABLE made ALTER COLUMN fixed SET DEFAULT '1969-12-31 23:59:59.123'");
    run("INSERT INTO made (id) VALUES (9)");
    assertThat(made("fixed::text", 9)).isEqualTo("1969-12-31 23:59:59.123");
  }

  /** Fork issue #1114: the rows that exist take the clock of a default as a new row does. */
  @Test
  void anAddedClockDefaultFillsTheRowsThatExistInTheZoneOfANewRow() {
    final TimeZone before = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT-14"));
    try {
      run("CREATE TABLE made (id int)");
      run("INSERT INTO made VALUES (1)");
      // one transaction has one clock: the rows that exist and the new one take the very same values
      database.transaction(() -> {
        run("ALTER TABLE made ADD COLUMN a timestamp DEFAULT CURRENT_TIMESTAMP");
        run("ALTER TABLE made ADD COLUMN b timestamp(0) DEFAULT now()");
        run("ALTER TABLE made ADD COLUMN c timestamptz DEFAULT transaction_timestamp()");
        run("ALTER TABLE made ADD COLUMN d date DEFAULT CURRENT_DATE");
        run("ALTER TABLE made ADD COLUMN e timestamp DEFAULT LOCALTIMESTAMP");
        run("ALTER TABLE made ADD COLUMN f timestamptz DEFAULT LOCALTIMESTAMP");
        run("ALTER TABLE made ADD COLUMN g timestamptz DEFAULT CURRENT_DATE");
        run("INSERT INTO made (id) VALUES (2)");

        for (final String column : List.of("a", "b", "c", "d", "e", "f", "g"))
          assertThat(Answers.rows(database, "SELECT (old_." + column + " = new_." + column
              + ")::text AS v FROM made old_, made new_ WHERE old_.id = 1 AND new_.id = 2")).as(column).isEqualTo(List.of("true"));
        // and a default of type timestamptz holds what the cast of the expression gives (fork issue #270)
        assertThat(Answers.rows(database, "SELECT (f = LOCALTIMESTAMP::timestamptz AND g = CURRENT_DATE::timestamptz)::text AS v"
            + " FROM made WHERE id = 1")).isEqualTo(List.of("true"));
      });
    } finally {
      TimeZone.setDefault(before);
    }
  }

  @Test
  void aColumnThatGetsAnotherPrecisionIsCut() {
    run("CREATE TABLE made (id int, at_ timestamp)");
    run("INSERT INTO made VALUES (1, '2026-03-04 05:06:07.123956')");

    run("ALTER TABLE made ALTER COLUMN at_ TYPE timestamp(3)");
    assertThat(database.getSchema().getType("made").getProperty("at_").getType()).isEqualTo(Type.DATETIME);
    assertThat(made("at_::text", 1)).isEqualTo("2026-03-04 05:06:07.123");

    run("ALTER TABLE made ALTER COLUMN at_ TYPE timestamp(0)");
    assertThat(made("at_::text", 1)).isEqualTo("2026-03-04 05:06:07");

    run("ALTER TABLE made ALTER COLUMN at_ TYPE timestamp");
    assertThat(database.getSchema().getType("made").getProperty("at_").getType()).isEqualTo(Type.DATETIME_MICROS);
  }

  @Test
  void aValueThatAPreciseColumnCannotKeepIsRefused() {
    run("CREATE TABLE made (id int, millis timestamp(3), seconds timestamptz(0))");

    // the microseconds that make a value infinity would be cut, which would leave a date
    Answers.assertRefused(database, "INSERT INTO made (millis) VALUES ('infinity')", "0A000", "infinity in a column");
    Answers.assertRefused(database, "INSERT INTO made (seconds) VALUES ('-infinity')", "0A000", "infinity in a column");
    Answers.assertRefused(database, "ALTER TABLE made ADD COLUMN later timestamp(3) DEFAULT 'infinity'", "0A000",
        "infinity in a column");
    // a generated column takes its value from another one, and infinity does not fit either
    run("CREATE TABLE gen (a timestamp, b timestamp(3) GENERATED ALWAYS AS (a) STORED)");
    run("INSERT INTO gen (a) VALUES ('2026-03-04 05:06:07.123956')");
    assertThat(Answers.rows(database, "SELECT b::text AS v FROM gen")).isEqualTo(List.of("2026-03-04 05:06:07.123"));
    Answers.assertRefused(database, "INSERT INTO gen (a) VALUES ('infinity')", "0A000", "infinity in a column");
  }

  @Test
  void anEndOfAnEdgeTableHasThePrecisionOfItsKey() {
    database.command("sqlscript", """
        CREATE VERTEX TYPE v;
        CREATE PROPERTY v.at_ DATETIME (mandatory true, notnull true);
        CREATE INDEX ON v (at_) UNIQUE;""");
    // a bare timestamp takes the precision of the key, a written one has to be it
    for (final String other : List.of("timestamp(0)", "timestamp(6)"))
      Answers.assertRefused(database, "CREATE TABLE e (source_id " + other + " NOT NULL REFERENCES v (at_),"
          + " target_id timestamp NOT NULL REFERENCES v (at_), PRIMARY KEY (source_id, target_id))", "0A000", "another precision than its key");
    assertThatThrownBy(() -> run("CREATE TABLE e (source_id timestamp(0) NOT NULL REFERENCES v (at_),"
        + " target_id timestamp NOT NULL REFERENCES v (at_), PRIMARY KEY (source_id, target_id))")).isInstanceOfSatisfying(
        PostgreSQLFeatureNotSupportedException.class,
        e -> assertThat(e.getMessage() + e.getHint()).contains("Declare the column source_id timestamp(3)"));
    run("CREATE TABLE e (source_id timestamp NOT NULL REFERENCES v (at_), target_id timestamp(3) NOT NULL REFERENCES v (at_), PRIMARY KEY (source_id, target_id))");
    run("INSERT INTO v (at_) VALUES ('2026-03-04 05:06:07.123956')");

    run("INSERT INTO e VALUES ('2026-03-04 05:06:07.123956', '2026-03-04 05:06:07.123956')");

    assertThat(Answers.rows(database, "SELECT source_id::text AS v FROM e")).isEqualTo(List.of("2026-03-04 05:06:07.123"));
  }

  @Test
  void aForeignKeyHasThePrecisionOfItsKey() {
    run("CREATE TABLE millis (at_ timestamp(3) PRIMARY KEY)");
    run("CREATE TABLE micros (at_ timestamp PRIMARY KEY)");
    // fewer digits, more digits, and a bare timestamp, which is one of microseconds
    assertPrecisionRefused("CREATE TABLE child (at_ timestamp(0) REFERENCES millis (at_))", "at_ timestamp(3)");
    assertPrecisionRefused("CREATE TABLE child (at_ timestamp REFERENCES millis (at_) ON DELETE CASCADE)", "at_ timestamp(3)");
    assertPrecisionRefused("CREATE TABLE child (up timestamp(3) REFERENCES micros (at_) ON UPDATE CASCADE)", "up timestamp");
    run("CREATE TABLE made (at_ timestamptz(3) PRIMARY KEY)");
    assertPrecisionRefused("CREATE TABLE child (at_ timestamptz(0) REFERENCES made (at_))", "at_ timestamptz(3)");
    assertPrecisionRefused("CREATE TABLE own (at_ timestamp(3) PRIMARY KEY, up timestamp(0) REFERENCES own (at_))",
        "up timestamp(3)");
    run("CREATE TABLE later (at_ timestamp(0))");
    assertPrecisionRefused("ALTER TABLE later ADD FOREIGN KEY (at_) REFERENCES millis (at_) ON DELETE CASCADE",
        "at_ timestamp(3)");
    assertPrecisionRefused("ALTER TABLE later ADD COLUMN other timestamp REFERENCES millis (at_)", "other timestamp(3)");

    run("CREATE TABLE same (at_ timestamp(3) REFERENCES millis (at_) ON UPDATE CASCADE)");
    run("INSERT INTO millis VALUES ('2026-03-04 05:06:07.123')");
    run("INSERT INTO same VALUES ('2026-03-04 05:06:07.123')");
    run("UPDATE millis SET at_ = '2026-03-04 05:06:08.6'");
    assertThat(Answers.rows(database, "SELECT at_::text AS v FROM same")).isEqualTo(List.of("2026-03-04 05:06:08.6"));
  }

  @Test
  void aLiteralOfMoreThanSixDigitsIsRoundedToMicrosecondsFirst() {
    run("INSERT INTO t (id, millis) VALUES (1, '2026-03-04 05:06:07.9999996')");
    assertRow(1, "|2026-03-04 05:06:08|");
  }

  private void assertPrecisionRefused(final String statement, final String hint) {
    assertThatThrownBy(() -> run(statement)).isInstanceOfSatisfying(PostgreSQLFeatureNotSupportedException.class, e -> {
      assertThat(e.getMessage()).contains("another precision than its key");
      assertThat(e.getHint()).contains(hint);
    });
  }

  @Test
  void aPrecisionIsReadWhole() {
    // narrowed to an int, these would read as 0 and 3
    for (final String precision : List.of("4294967296", "4294967299"))
      Answers.assertRefused(database, "CREATE TABLE made (a timestamp(" + precision + "))", "0A000", "A precision under 6");
  }

  private String made(final String expression, final int id) {
    return String.valueOf(Answers.rows(database, "SELECT " + expression + " AS v FROM made WHERE id = " + id).get(0));
  }

  private void assertRow(final int id, final String expected) {
    assertThat(Answers.rows(database, "SELECT coalesce(seconds::text, '') || '|' || coalesce(millis::text, '') || '|'"
        + " || coalesce(micros::text, '') AS v FROM t WHERE id = " + id)).isEqualTo(List.of(expected));
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }
}

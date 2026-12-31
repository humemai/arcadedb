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
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.LocalTimeSeriesType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The time range, the tag equalities and the field ranges of a {@code WHERE} reach the time series engine (fork issue #36). The
 * engine may only leave out samples that no row of the answer comes from. Every condition is answered twice: as written, and as
 * {@code (condition) OR false}, a single term that is never pushed, which reads the whole series.
 */
class TimeSeriesPushdownTest extends TestHelper {
  private static final int ROWS = 60;

  @BeforeEach
  void series() throws Exception {
    database.command("sql", "CREATE TIMESERIES TYPE m TIMESTAMP ts TAGS (host STRING, zone INTEGER) "
        + "FIELDS (temp DOUBLE, n LONG, i INTEGER, f FLOAT, label STRING) SHARDS 3").close();
    // the first half is compacted into sealed files, the second half stays in the mutable buckets
    insert(0, ROWS / 2);
    ((LocalTimeSeriesType) database.getSchema().getType("m")).getEngine().compactAll();
    insert(ROWS / 2, ROWS);
  }

  private void insert(final int from, final int to) {
    for (int k = from; k < to; k++) {
      final int row = k;
      // one transaction per row, so that the rows are spread over the shards
      database.transaction(() -> database.command("sql", "INSERT INTO m SET ts = ?, host = ?, zone = ?, temp = ?, n = ?, i = ?, "
          + "f = ?, label = ?", row * 1000L, row % 7 == 0 ? null : "h" + row % 3, row % 2,
          row % 11 == 0 ? null : row % 13 == 0 ? Double.NaN : row % 5 == 0 ? -0.0 : row / 2.0, row % 9 == 0 ? null : (long) row - 30,
          row % 8 == 0 ? null : row % 10, row / 2.0f, "l" + row % 4).close());
    }
  }

  private static final List<String> CONDITIONS = List.of(
      // the time range
      "ts = '1970-01-01 00:00:10'", "ts > '1970-01-01 00:00:10'", "ts >= '1970-01-01 00:00:10'", "ts < '1970-01-01 00:00:40'",
      "ts <= '1970-01-01 00:00:40'", "ts BETWEEN '1970-01-01 00:00:10' AND '1970-01-01 00:00:40'",
      "'1970-01-01 00:00:10' < ts AND '1970-01-01 00:00:40' >= ts", "ts > '1970-01-01 00:00:09.999999'",
      "ts >= '1970-01-01 00:00:10.000001'", "ts < '1970-01-01 00:00:10.000001'", "ts <= '1970-01-01 00:00:09.999999'",
      "ts = '1970-01-01 00:00:10.000001'", "ts < '1969-12-31 23:59:59.999999'", "ts >= '1970-01-01'",
      "ts < DATE '1970-01-02'", "ts >= TIMESTAMP '1970-01-01 00:00:00' + INTERVAL '30 seconds'", "ts > 'infinity'",
      "ts < 'infinity'", "ts > '-infinity'", "ts <= '-infinity'", "ts > NULL", "ts BETWEEN '1970-01-01 00:00:40' AND '1970-01-01 00:00:10'",
      "ts > TIMESTAMPTZ '1970-01-01 00:00:30+00'", "ts > '1970-01-01 00:00:10' AND ts > '1970-01-01 00:00:20'",
      // the tags
      "host = 'h1'", "'h2' = host", "host = 'h1' AND host = 'h2'", "host = 'H1'", "host = 'h1 '", "host = ''", "host = 'nobody'",
      "host = NULL", "host IS NULL", "host <> 'h1'", "host = 'h1' OR host = 'h2'", "NOT host = 'h1'", "host = label",
      "host = 'h1'::varchar", "zone = 1", "zone = '1'", "label = 'l2'",
      // the fields
      "temp = 5", "temp = 0", "temp > 5", "temp >= 25.5", "temp < 7.5", "temp <= 7.5", "temp > 5 AND temp < 20",
      "temp BETWEEN 5 AND 20.5", "temp < '7.5'", "temp = 'NaN'", "temp > 'NaN'", "temp <= 'NaN'", "temp < 'Infinity'",
      "temp > '-Infinity'", "temp IS NULL", "n = 0", "n > -5", "n < 1", "n <= -30", "n >= 29", "n BETWEEN -3 AND 3", "n > '5'",
      "n > 2.5", "n = 2.0", "n > 9223372036854775807", "n < -9223372036854775808", "n <> 0", "i = 3", "i < 1", "i >= 0",
      "i > 3000000000", "f > 5", "f = 0.5", "NOT (n > 0)", "n > 0 OR i > 5", "n + 1 > 5", "n > i",
      // together
      "ts > '1970-01-01 00:00:05' AND host = 'h1' AND temp < 25 AND n > -20", "host = 'h0' AND i < 5 AND label = 'l1'");

  @Test
  void theRowsAreThoseOfAReadOfTheWholeSeries() {
    for (final String condition : CONDITIONS)
      assertThat(rows("SELECT * FROM m WHERE " + condition + " ORDER BY ts")).as(condition)
          .isEqualTo(rows("SELECT * FROM m WHERE (" + condition + ") OR false ORDER BY ts"));
  }

  @Test
  void theRowsOfEveryLayerAreThere() {
    // the sample at second 28 has no tag: a compacted one reads as the empty text, which is why that text is not pushed
    assertThat(rows("SELECT ts, host FROM m WHERE ts >= '1970-01-01 00:00:28' AND ts < '1970-01-01 00:00:32' ORDER BY ts"))
        .containsExactly("1970-01-01T00:00:28|", "1970-01-01T00:00:29|h2", "1970-01-01T00:00:30|h0",
            "1970-01-01T00:00:31|h1");
    assertThat(rows("SELECT n FROM m WHERE host = 'h1' AND n BETWEEN -6 AND 7 ORDER BY ts")).containsExactly("-5", "1", "4", "7");
  }

  @Test
  void aBoundThatFailsStillFails() {
    // the failing term comes first: behind a false one it is never asked, with or without the pushdown
    for (final String condition : List.of("n BETWEEN (1 / 0) AND 0", "n > (1 / 0) AND n < -100", "n > (1 / 0) AND ts < '1970-01-01'"))
      assertThatThrownBy(() -> rows("SELECT * FROM m WHERE " + condition)).as(condition).hasMessageContaining("division by zero");
  }

  @Test
  void aBoundBeyondTheMillisecondsOfASampleIsLeftToTheFilter() {
    for (final Object bound : new Object[] { LocalDateTime.MAX, LocalDateTime.MIN })
      for (final String condition : List.of("ts < $1", "ts > $1"))
        assertThat(rows("SELECT ts FROM m WHERE " + condition + " ORDER BY ts", bound)).as(condition + " " + bound)
            .isEqualTo(rows("SELECT ts FROM m WHERE (" + condition + ") OR false ORDER BY ts", bound));
  }

  @Test
  void aTagThatIsShownAsCharIsNotPushed() {
    // written before the property is a char(3), so it keeps its space
    database.transaction(() -> database.command("sql", "INSERT INTO m SET ts = 100000, host = 'hx ', n = 100").close());
    database.command("sql", "ALTER PROPERTY m.host CUSTOM arcadedb_typeModifier = 'char(3)'").close();
    assertThat(rows("SELECT n FROM m WHERE host = 'hx'::text")).containsExactly("100")
        .isEqualTo(rows("SELECT n FROM m WHERE (host = 'hx'::text) OR false"));
    assertThat(rows("SELECT n FROM m WHERE host = 'hx'")).containsExactly("100");
  }

  @Test
  void aTagThatIsShownAsUuidIsNotPushed() {
    // a series of its own: a missing tag reads as the empty string, which is no uuid
    database.command("sql", "CREATE TIMESERIES TYPE u TIMESTAMP ts TAGS (host STRING) FIELDS (n LONG) SHARDS 1").close();
    // another language writes the upper case, which the column shows in lower case
    database.transaction(() -> database.command("sql",
        "INSERT INTO u SET ts = 1000, host = 'A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11', n = 100").close());
    database.command("sql",
        "ALTER TYPE u CUSTOM postgresql_table = '{\"columns\":[\"ts\",\"host\"],\"text\":[],\"unique\":[],\"defaults\":{},\"foreignKeys\":{},\"uuid\":[\"host\"]}'").close();
    assertThat(rows("SELECT n FROM u WHERE host = 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'")).containsExactly("100");
  }

  @Test
  void aBoundOfBetweenDoesNotHideTheErrorOfTheOtherOne() {
    assertThatThrownBy(() -> rows("SELECT n FROM m WHERE n BETWEEN (1 / (n - n)) AND -100")).hasMessageContaining("division by zero");
  }

  @Test
  void theEngineReadsLess() {
    assertThat(samplesRead("SELECT * FROM m")).isEqualTo(ROWS);
    assertThat(samplesRead("SELECT * FROM m WHERE (ts < '1970-01-01 00:00:10') OR false")).isEqualTo(ROWS);
    assertThat(samplesRead("SELECT * FROM m WHERE ts < '1970-01-01 00:00:10'")).isBetween(10L, 11L);
    assertThat(samplesRead("SELECT * FROM m WHERE ts BETWEEN '1970-01-01 00:00:40' AND '1970-01-01 00:00:44'")).isEqualTo(5);
    assertThat(samplesRead("SELECT * FROM m WHERE ts BETWEEN '1970-01-01 00:00:44' AND '1970-01-01 00:00:40'")).isZero();
    assertThat(samplesRead("SELECT * FROM m WHERE host = 'h1'")).isLessThanOrEqualTo(ROWS / 3);
    assertThat(samplesRead("SELECT * FROM m WHERE n BETWEEN 0 AND 4")).isEqualTo(5);
    assertThat(samplesRead("SELECT * FROM m WHERE i = 3")).isLessThanOrEqualTo(6);
    assertThat(samplesRead("SELECT * FROM m WHERE temp < 3")).isLessThan(20);
    // only a range with an upper end leaves the NaN of a DOUBLE out, which is greater than any number here
    assertThat(samplesRead("SELECT * FROM m WHERE temp > 25")).isEqualTo(ROWS);
    assertThat(samplesRead("SELECT * FROM m WHERE temp > 25 AND temp < 27")).isLessThan(10);
  }

  @Test
  void theParametersOfAStatementArePushedToo() {
    final String text = "SELECT ts FROM m WHERE ts > $1 AND ts <= $2 AND host = $3 ORDER BY ts";
    final Object[] values = { LocalDateTime.of(1970, 1, 1, 0, 0, 9, 999_999_999), LocalDateTime.of(1970, 1, 1, 0, 0, 16), "h1" };
    assertThat(rows(text, values)).containsExactly("1970-01-01T00:00:10", "1970-01-01T00:00:13", "1970-01-01T00:00:16");
    assertThat(samplesRead(text, values)).isLessThanOrEqualTo(4);
    for (final Object bound : new Object[] { LocalDate.of(1970, 1, 2),
        OffsetDateTime.of(1970, 1, 1, 1, 0, 57, 0, ZoneOffset.ofHours(1)), null })
      assertThat(rows("SELECT ts FROM m WHERE ts > $1 ORDER BY ts", bound)).as(String.valueOf(bound))
          .isEqualTo(rows("SELECT ts FROM m WHERE (ts > $1) OR false ORDER BY ts", bound));
    for (final Object value : new Object[] { 3, 3L, (short) 3, 3.0, null })
      for (final String column : List.of("n", "i", "temp"))
        assertThat(rows("SELECT ts FROM m WHERE " + column + " <= $1 ORDER BY ts", value)).as(column + " " + value)
            .isEqualTo(rows("SELECT ts FROM m WHERE (" + column + " <= $1) OR false ORDER BY ts", value));
  }

  @Test
  void aJoinAndASubqueryReadTheSame() {
    database.command("sql", "CREATE DOCUMENT TYPE h").close();
    database.command("sql", "CREATE PROPERTY h.host STRING").close();
    database.transaction(() -> database.command("sql", "INSERT INTO h SET host = 'h1'").close());
    for (final String text : List.of(
        "SELECT m.ts FROM h JOIN m ON m.host = h.host AND m.n > 0 WHERE m.ts < '1970-01-01 00:00:45' ORDER BY 1",
        "SELECT h.host, m.ts FROM h LEFT JOIN m ON m.host = h.host AND m.ts > '1970-01-01 00:00:50' ORDER BY 2",
        "SELECT h.host, m.ts FROM h LEFT JOIN m ON m.host = h.host WHERE m.temp < 4 ORDER BY 2",
        "SELECT h.host, (SELECT count(*) FROM m WHERE m.host = h.host AND m.n < 0) FROM h",
        "SELECT count(*) FROM m WHERE host = 'h1' AND n > (SELECT 0)"))
      assertThat(rows(text)).as(text).isNotEmpty();
    assertThat(rows("SELECT m.ts FROM h JOIN m ON m.host = h.host WHERE m.ts < '1970-01-01 00:00:05' ORDER BY 1"))
        .containsExactly("1970-01-01T00:00:01", "1970-01-01T00:00:04");
    assertThat(rows("SELECT (SELECT count(*) FROM m WHERE m.host = h.host AND m.n < -20) FROM h")).containsExactly("2");
  }

  @Test
  void aBoundFromTheRowAroundIsReadForEachRow() {
    database.command("sql", "CREATE DOCUMENT TYPE w").close();
    database.command("sql", "CREATE PROPERTY w.host STRING").close();
    database.command("sql", "CREATE PROPERTY w.upto DATETIME").close();
    database.command("sql", "CREATE PROPERTY w.most LONG").close();
    database.transaction(() -> {
      for (int k = 0; k < 3; k++)
        database.command("sql", "INSERT INTO w SET host = ?, upto = ?, most = ?", "h" + k, LocalDateTime.of(1970, 1, 1, 0, 0, 20 * k + 10),
            (long) 10 * k - 20).close();
    });
    for (final String condition : List.of("m.host = w.host", "m.ts < w.upto", "m.n < w.most", "m.host = w.host AND m.ts <= w.upto"))
      for (final String text : List.of("SELECT w.host, (SELECT count(*) FROM m WHERE %s) FROM w ORDER BY 1",
          "SELECT w.host, l.c FROM w, LATERAL (SELECT count(*) AS c FROM m WHERE %s) l ORDER BY 1"))
        assertThat(rows(text.formatted(condition))).as(text.formatted(condition))
            .isEqualTo(rows(text.formatted("(" + condition + ") OR false")));
  }

  @Test
  void theSamplesOfTheOpenTransactionAreThere() {
    database.transaction(() -> {
      database.command("sql", "INSERT INTO m SET ts = 100000, host = 'new', n = 100, temp = 1.0").close();
      for (final String condition : List.of("host = 'new'", "ts > '1970-01-01 00:01:30'", "n = 100", "temp = 1"))
        assertThat(rows("SELECT ts FROM m WHERE " + condition + " ORDER BY ts")).as(condition)
            .isEqualTo(rows("SELECT ts FROM m WHERE (" + condition + ") OR false ORDER BY ts"));
    });
    assertThat(rows("SELECT n FROM m WHERE host = 'new'")).containsExactly("100");
  }

  private List<String> rows(final String statement, final Object... parameters) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = parameters == null || parameters.length == 0 ? database.query("postgresql", statement)
        : database.query("postgresql", statement, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(String.join("|", values));
      }
    }
    return rows;
  }

  private long samplesRead(final String text, final Object... parameters) {
    final Statement statement = StatementParser.parse(text);
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.of(parameters)).planQuery(statement);
    plan.execute(database);
    return ((TableSource) plan.source()).samplesRead();
  }
}

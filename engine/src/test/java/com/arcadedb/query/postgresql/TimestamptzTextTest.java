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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The text of a {@code timestamptz} (fork issue #558): with {@code DateStyle} ISO, the local time of the session's time zone, the
 * offset that the zone has at that instant (seconds included, as before standard time), the year as 4 digits, and {@code BC}
 * after it for a year before 1. The language does not write the {@code T} and the {@code Z} of Java's ISO form. Every expected
 * text is the answer of PostgreSQL 18.7 with {@code DateStyle = 'ISO, YMD'}, and the statements are the ones of the regression
 * files {@code timestamptz}, {@code horology}, and {@code date} that this cause covers.
 */
class TimestamptzTextTest extends TestHelper {
  @AfterEach
  void forgetTheZone() {
    SessionTimeZone.clear();
  }

  /** The text of the {@code timestamptz} that {@code expression} gives in the session zone {@code zone}. */
  private String text(final String zone, final String expression) {
    SessionTimeZone.set(zone);
    try (final ResultSet rows = database.query("postgresql", "SELECT CAST(" + expression + " AS text) AS t")) {
      final Result row = rows.next();
      return row.getProperty("t");
    }
  }

  /** The value of the answer as the language gives it to the wire, an instant at the offset of the session zone. */
  private List<String> answer(final String zone, final String expression) {
    SessionTimeZone.set(zone);
    try (final ResultSet rows = database.query("postgresql", "SELECT " + expression + " AS t")) {
      final List<String> values = new ArrayList<>();
      while (rows.hasNext())
        values.add(String.valueOf((Object) rows.next().getProperty("t")));
      return values;
    }
  }

  @Test
  void theOffsetIsTheOneOfTheZoneAtThatInstant() {
    // timestamptz:124, a zone that had an offset with seconds before it went to standard time
    assertThat(text("America/Montevideo", "'1912-01-01 00:00'::timestamptz")).isEqualTo("1912-01-01 00:00:00-03:44:51");
    // timestamptz:448 and horology:691, in the time zone that the regression files run in
    assertThat(text("PST8PDT", "make_timestamptz(1973, 07, 15, 08, 15, 55.33)")).isEqualTo("1973-07-15 08:15:55.33-07");
    assertThat(text("PST8PDT", "'2012-12-12 12:00'::timestamptz")).isEqualTo("2012-12-12 12:00:00-08");
    assertThat(text("PST8PDT", "'1912-01-01 00:00'::timestamptz")).isEqualTo("1912-01-01 00:00:00-08");
    // an instant is written in the zone of the session, not as it was given
    assertThat(text("Asia/Kolkata", "'2020-01-01 00:00:00+00'::timestamptz")).isEqualTo("2020-01-01 05:30:00+05:30");
    assertThat(text("Asia/Kolkata", "'2020-01-01 00:00:00.5+00'::timestamptz")).isEqualTo("2020-01-01 05:30:00.5+05:30");
    assertThat(text("Asia/Tokyo", "'1800-06-01 00:00:00+00'::timestamptz")).isEqualTo("1800-06-01 09:18:59+09:18:59");
    assertThat(text("UTC", "'2020-01-01 00:00:00+00'::timestamptz")).isEqualTo("2020-01-01 00:00:00+00");
    // a POSIX zone: the sign is west of Greenwich, so -03:30 is 3:30 ahead
    assertThat(text("-03:30", "'2020-01-01 00:00:00+00'::timestamptz")).isEqualTo("2020-01-01 03:30:00+03:30");
  }

  @Test
  void aYearBeforeOneEndsInBC() {
    // date:323, horology:580, and the years around it: there is no year 0, so 1 BC is the year 0 of the calendar
    assertThat(text("UTC", "date_trunc('decade', date '0004-12-25')")).isEqualTo("0001-01-01 00:00:00+00 BC");
    assertThat(text("PST8PDT", "date_trunc('decade', date '0004-12-25')")).isEqualTo("0001-01-01 00:00:00-08 BC");
    assertThat(text("UTC", "to_timestamp('-44-02-01 11:12:13', 'YYYY-MM-DD HH24:MI:SS')"))
        .isEqualTo("0044-02-01 11:12:13+00 BC");
    assertThat(text("PST8PDT", "to_timestamp('-44-02-01 11:12:13', 'YYYY-MM-DD HH24:MI:SS')"))
        .isEqualTo("0044-02-01 11:12:13-08 BC");
    assertThat(text("PST8PDT", "to_timestamp('0000-02-01', 'YYYY-MM-DD')")).isEqualTo("0001-02-01 00:00:00-08 BC");
    assertThat(text("PST8PDT", "to_timestamp('0001-02-01', 'YYYY-MM-DD')")).isEqualTo("0001-02-01 00:00:00-08");
    // local times of 1 BC and 44 BC in zones with offsets of before 1884, written with the seconds of the offset
    assertThat(text("Asia/Tokyo", "to_timestamp('0000-01-01', 'YYYY-MM-DD')")).isEqualTo("0001-01-01 00:00:00+09:18:59 BC");
    assertThat(text("America/Los_Angeles", "to_timestamp('0000-01-01', 'YYYY-MM-DD')"))
        .isEqualTo("0001-01-01 00:00:00-07:52:58 BC");
    assertThat(text("America/Los_Angeles", "to_timestamp('-0044-03-15 23:59:59.5', 'YYYY-MM-DD HH24:MI:SS.MS')"))
        .isEqualTo("0044-03-15 23:59:59.5-07:52:58 BC");
    assertThat(text("America/Los_Angeles", "date_trunc('decade', date '0004-12-25')")).isEqualTo("0001-01-01 00:00:00-07:52:58 BC");
  }

  @Test
  void toTimestampReadsTheSecondsOfTheDay() {
    // horology:655: SSSS and SSSSS are the seconds after midnight, 0 to 86399, in the local time of the session
    assertThat(text("PST8PDT", "to_timestamp('2015-02-11 86000', 'YYYY-MM-DD SSSS')")).isEqualTo("2015-02-11 23:53:20-08");
    assertThat(text("PST8PDT", "to_timestamp('2015-02-11 86399', 'YYYY-MM-DD SSSSS')")).isEqualTo("2015-02-11 23:59:59-08");
    assertThat(text("PST8PDT", "to_timestamp('2015-02-11 00:01 3600', 'YYYY-MM-DD HH24:MI SSSS')"))
        .isEqualTo("2015-02-11 01:01:00-08");
  }

  @Test
  void theAnswerHoldsTheInstantAtTheOffsetOfTheSession() {
    // what the wire writes is this value, so its offset is the one of the zone
    assertThat(answer("America/Montevideo", "'1912-01-01 00:00'::timestamptz")).containsExactly("1912-01-01T00:00-03:44:51");
    assertThat(answer("PST8PDT", "make_timestamptz(1973, 07, 15, 08, 15, 55.33)")).containsExactly("1973-07-15T08:15:55.330-07:00");
  }
}

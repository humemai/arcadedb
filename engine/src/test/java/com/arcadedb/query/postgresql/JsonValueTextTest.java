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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code json} or {@code jsonb} value reads back as the text PostgreSQL 18 writes (fork issue #567). Every statement is one of
 * PostgreSQL's {@code json} and {@code jsonb} regression files (tag REL_18_7), and the expected text is the one of its expected
 * output.
 */
class JsonValueTextTest extends TestHelper {
  @AfterEach
  void clearTimeZone() {
    SessionTimeZone.clear();
  }

  private Object value(final String sql) {
    try (final ResultSet rows = Answers.typed(database.query("postgresql", sql))) {
      return rows.next().getProperty("v");
    }
  }

  /** The text a client gets: for a {@code json} or {@code jsonb} value the one that PostgreSQL writes. */
  private String one(final String sql) {
    final Object value = value(sql);
    return value == null ? null : value.toString();
  }

  /** json.sql line 155 and 157, jsonb.sql line 118 and 120: the offset is always hours and minutes, whatever the session's zone. */
  @Test
  void aTimestamptzIsInTheZoneOfTheSessionWithHoursAndMinutes() {
    final String json = "select to_json(timestamptz '2014-05-28 12:22:35.614298-04') as v";
    final String jsonb = "select to_jsonb(timestamptz '2014-05-28 12:22:35.614298-04') as v";

    SessionTimeZone.set("10.5");
    assertThat(one(json)).isEqualTo("\"2014-05-29T02:52:35.614298+10:30\"");
    assertThat(one(jsonb)).isEqualTo("\"2014-05-29T02:52:35.614298+10:30\"");

    SessionTimeZone.set("-8");
    assertThat(one(json)).isEqualTo("\"2014-05-28T08:22:35.614298-08:00\"");
    assertThat(one(jsonb)).isEqualTo("\"2014-05-28T08:22:35.614298-08:00\"");

    SessionTimeZone.clear();
    assertThat(one(json)).isEqualTo("\"2014-05-28T16:22:35.614298+00:00\"");
  }

  /** jsonb.sql line 146: a NULL column of a whole row is a JSON null, and the rows come in the order asked for. */
  @Test
  void aggregateOfWholeRowsKeepsTheNullAndTheOrder() {
    database.command("postgresql", "CREATE TABLE rows (x int, y text)").close();
    database.command("postgresql", "INSERT INTO rows VALUES (1, 'txt1'), (2, 'txt2'), (3, 'txt3')").close();
    database.command("postgresql", "UPDATE rows SET x = NULL WHERE x = 1").close();
    final Object agg = value("SELECT jsonb_agg(q ORDER BY x NULLS FIRST, y) AS v FROM rows q");
    // the JSON null of a member is the Java null, which the harness reads as PostgreSQL's (a JSONObject.NULL printed the same)
    assertThat(((java.util.Map<?, ?>) ((java.util.List<?>) agg).get(0)).get("x")).isNull();
    // PostgreSQL: [{"x": null, "y": "txt1"}, {"x": 2, "y": "txt2"}, {"x": 3, "y": "txt3"}]
    assertThat(com.arcadedb.query.postgresql.eval.Jsonb.write(agg)).isEqualTo("[{\"x\": null, \"y\": \"txt1\"}, {\"x\": 2, \"y\": \"txt2\"}, {\"x\": 3, \"y\": \"txt3\"}]");
  }

  /** jsonb.sql lines 1330 to 1339: a text subscript of an array is the element at the integer that it spells. */
  @Test
  void aTextSubscriptOfAnArrayIsAnIndex() {
    assertThat(one("select ('[1, \"2\", null]'::jsonb)['1'] as v")).isEqualTo("\"2\"");
    assertThat(one("select ('[1, \"2\", null]'::jsonb)['0'] as v")).isEqualTo("1");
    assertThat(one("select ('[1, \"2\", null]'::jsonb)['-1'] as v")).isEqualTo("null");
    assertThat(one("select ('[1, \"2\", null]'::jsonb)['a'] as v")).isNull();
    assertThat(one("select ('[1, \"2\", null]'::jsonb)['5'] as v")).isNull();
    assertThat(one("select ('{\"a\": 1}'::jsonb)['a'] as v")).isEqualTo("1");
    assertThat(one("select ('{\"a\": 1}'::jsonb)['1'] as v")).isNull();
    assertThat(one("select ('123'::jsonb)['a'] as v")).isNull();
  }
}

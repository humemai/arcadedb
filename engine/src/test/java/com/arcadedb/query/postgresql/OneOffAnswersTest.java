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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Single statements of PostgreSQL's regression files that were answered differently (fork issue #550). Each expected value is the
 * answer of PostgreSQL 18.7, from the expected file named in the comment.
 */
class OneOffAnswersTest extends TestHelper {
  /** The first column of every row of the statement, as the language gives it. */
  private List<Object> column(final String sql) {
    final List<Object> values = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", sql)) {
      while (rows.hasNext()) {
        final var row = rows.next();
        values.add(row.getPropertyNames().isEmpty() ? null : row.getProperty(row.getPropertyNames().iterator().next()));
      }
    }
    return values;
  }

  private Object one(final String sql) {
    final List<Object> values = column(sql);
    assertThat(values).hasSize(1);
    return values.get(0);
  }

  // text.out: select concat(1,2,3,'hello',true, false, to_date('20100309','YYYYMMDD')); gives 123hellotf and the date
  @Test
  void concatWritesBooleansAsTAndF() {
    assertThat(one("select concat(1,2,3,'hello',true, false, to_date('20100309','YYYYMMDD'))::text"))
        .isEqualTo("123hellotf2010-03-09");
    assertThat(one("select concat_ws('#',1,2,3,'hello',true, false, to_date('20100309','YYYYMMDD'))"))
        .isEqualTo("1#2#3#hello#t#f#2010-03-09");
  }

  // numeric.out: width_bucket of float8 with bounds that overflow
  @Test
  void widthBucketOfFloat8KeepsARoundedQuotientInTheLastBucket() {
    assertThat(((Number) one("SELECT width_bucket(0, -1e100::float8, 1, 10)")).intValue()).isEqualTo(10);
    assertThat(((Number) one("SELECT width_bucket(1, 1e100::float8, 0, 10)")).intValue()).isEqualTo(10);
  }

  @Test
  void widthBucketOfFloat8MeasuresAnInfiniteWidthOnHalvedBounds() {
    assertThat(((Number) one("SELECT width_bucket(10.5::float8, -1.797e+308::float8, 1.797e+308::float8, 2)")).intValue())
        .isEqualTo(2);
    assertThat(((Number) one("SELECT width_bucket(10.5::float8, -1.797e+308::float8, 1.797e+308::float8, 3)")).intValue())
        .isEqualTo(2);
    assertThat(((Number) one("SELECT width_bucket(10.5::float8, 1.797e+308::float8, -1.797e+308::float8, 3)")).intValue())
        .isEqualTo(2);
  }

  // numeric.out: a product with more than 16383 digits after the point is rounded there
  @Test
  void numericProductIsRoundedAtTheLastScale() {
    assertThat(one("select trim_scale((0.1 - 2e-16383) * (0.1 - 3e-16383))::text")).isEqualTo("0.01");
  }

  // horology.out
  @Test
  void dateBeforeTheYearOneIsWrittenWithBC() {
    assertThat(one("SELECT to_date('-44-02-01','YYYY-MM-DD')::text")).isEqualTo("0044-02-01 BC");
    assertThat(one("SELECT to_date('0000-02-01','YYYY-MM-DD')::text")).isEqualTo("0001-02-01 BC");
  }

  // window.out and numeric.out: a float8 keeps 15 significant digits, the places of the pattern after them are not written
  @Test
  void toCharOfAFloatWritesNoPlaceBeyondItsDigits() {
    assertThat(one("SELECT to_char(1e20::float8, '999999999999999999999D9')")).isEqualTo(" 100000000000000000000");
    assertThat(one("SELECT to_char(1::float8, '999999999999999999999D9')")).isEqualTo(" ".repeat(21) + "1.0");
    assertThat(one("SELECT to_char('12345678901'::float8, 'FM9999999999D9999900000000000000000')")).isEqualTo("##########.####");
    assertThat(one("SELECT to_char(4.2e9::float4, 'MI9999999999.99')")).isEqualTo(" 4200000000");
  }

  // groupingsets.out: two output names of the same expression, one in GROUP BY and one in ROLLUP, are two keys
  @Test
  void aRollupKeyThatIsAnotherNameOfTheGroupedExpressionIsNulledAlone() {
    assertThat(one("SELECT string_agg(alias1 || ':' || coalesce(alias2::text, 'N'), ',' ORDER BY alias1, alias2) FROM ("
        + "select g as alias1, g as alias2 from generate_series(1,3) g group by alias1, rollup(alias2)) s"))
        .isEqualTo("1:1,1:N,2:2,2:N,3:3,3:N");
  }

  // expressions.out: current_schema is the first schema of the search_path that exists, in a query as well
  @Test
  void currentSchemaFollowsTheSearchPath() {
    try {
      assertThat(schemaWith("notme")).isNull();
      assertThat(schemaWith("pg_catalog")).isEqualTo("pg_catalog");
      assertThat(schemaWith("notme, information_schema, public")).isEqualTo("information_schema");
      assertThat(schemaWith("\"$user\", public")).isEqualTo("public");
      assertThat(one("SELECT upper(current_schema)")).isEqualTo("PUBLIC");
    } finally {
      SessionSettings.clear();
    }
  }

  private Object schemaWith(final String path) {
    SessionSettings.set(name -> "search_path".equals(name) ? path : null);
    return one("SELECT current_schema");
  }

  // timestamp.out: inside a transaction block the input word 'now' is the time of the transaction, as now() is
  @Test
  void theWordNowIsTheTimeOfTheTransaction() throws InterruptedException {
    database.command("postgresql", "CREATE TABLE timestamp_tbl (d1 timestamp without time zone)");
    database.begin();
    database.command("postgresql", "INSERT INTO timestamp_tbl VALUES ('now')");
    Thread.sleep(100);
    database.command("postgresql", "INSERT INTO timestamp_tbl VALUES ('now')");
    Thread.sleep(100);
    assertThat(((Number) one("SELECT count(*) FROM timestamp_tbl WHERE d1 = timestamp without time zone 'now'")).intValue())
        .isEqualTo(2);
    database.commit();
  }
}

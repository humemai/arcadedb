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
 * Dates, casts, and date fields that succeeded, or failed with another SQLSTATE, where PostgreSQL 18.7 answers differently.
 * Every code and value here is the one of a PostgreSQL 18.7 server, except {@code 0A000} where a comment says that PostgreSQL
 * answers the statement.
 */
class DateCastUnitSqlStateTest extends TestHelper {

  /** The values of the first column, or the SQLSTATE of the error. */
  private String answer(final String statement) {
    final List<String> out = new ArrayList<>();
    try {
      database.transaction(() -> {
        out.clear();
        try (final ResultSet rows = database.command("postgresql", statement)) {
          while (rows.hasNext()) {
            final var row = rows.next();
            out.add(String.valueOf((Object) row.getProperty(row.getPropertyNames().iterator().next())));
          }
        }
      });
    } catch (final RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause())
        if (cause instanceof PostgreSQLError)
          return sqlState(cause);
      throw e;
    }
    return String.join(",", out);
  }

  /** The SQLSTATE of an error of the language: its classes have no common type that returns it. */
  private static String sqlState(final Throwable error) {
    if (error instanceof PostgreSQLFeatureNotSupportedException)
      return "0A000";
    try {
      return (String) error.getClass().getMethod("getSqlState").invoke(error);
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError("No SQLSTATE on " + error, error);
    }
  }

  private void expect(final String code, final String... statements) {
    for (final String statement : statements)
      assertThat(answer(statement)).as(statement).isEqualTo(code);
  }

  /** Fork issue #193: a first field of one or two digits is the month, as with the DateStyle ISO, MDY. */
  @Test
  void aShortFirstFieldOfADateIsTheMonth() {
    expect("22008", "SELECT date '99-12-31'", "SELECT date '99-01-02'", "SELECT date '69-12-31'", "SELECT date '02-29-03'",
        "SELECT timestamp '99-12-31 10:00'", "SELECT timestamptz '99-12-31'", "SELECT CAST('13-01-01' AS date)");
    expect("2003-01-02", "SELECT CAST(date '01-02-03' AS text)");
    expect("2002-12-01", "SELECT CAST(date '12-01-02' AS text)");
    expect("2069-01-02", "SELECT CAST(date '01-02-69' AS text)");
    expect("1970-01-02", "SELECT CAST(date '01-02-70' AS text)");
    expect("0099-12-31", "SELECT CAST(date '099-12-31' AS text)");
    expect("2003-01-02 10:00:00", "SELECT CAST(timestamp '01-02-03 10:00' AS text)");
  }

  /** Fork issue #203: a cast that PostgreSQL has and the language lacks is not "cannot cast". */
  @Test
  void aCastThatOnlyPostgreSQLHasIsNotSupported() {
    // PostgreSQL answers these
    expect("0A000", "SELECT CAST(CAST('\\x0001' AS bytea) AS int4)", "SELECT CAST(1 AS bytea)",
        "SELECT '\\x112233445566778899'::bytea::int8");
    expect("42846", "SELECT CAST(CAST('[]' AS jsonb) AS date)", "SELECT CAST(1 AS date)", "SELECT CAST(true AS int8)");
    expect("22023", "SELECT '[]'::jsonb::bool", "SELECT '[1.0]'::jsonb::float", "SELECT '[1.0]'::jsonb::float4",
        "SELECT '{}'::jsonb::numeric");
  }

  /** Fork issue #206: a unit that PostgreSQL knows and the type lacks is 0A000, an unknown one 22023. */
  @Test
  void aUnitThatATypeLacksIsNotSupported() {
    expect("0A000", "SELECT EXTRACT(TIMEZONE FROM date '2020-08-11')", "SELECT EXTRACT(TIMEZONE_M FROM date '2020-08-11')",
        "SELECT EXTRACT(TIMEZONE_H FROM date '2020-08-11')", "SELECT EXTRACT(hours FROM date '2020-08-11')",
        "SELECT date_part('timezone', date '2020-08-11')", "SELECT EXTRACT(infinity FROM timestamp '2020-08-11 10:11:12')",
        // PostgreSQL answers this one
        "SELECT EXTRACT(julian FROM date '2020-08-11')");
    expect("22023", "SELECT EXTRACT(nosuch FROM date '2020-08-11')",
        "SELECT EXTRACT(timezone_second FROM timestamp '2020-08-11 10:11:12')");
    expect("2020", "SELECT EXTRACT(years FROM date '2020-08-11')");
    expect("8", "SELECT EXTRACT(mon FROM date '2020-08-11')");
    expect("11.0", "SELECT date_part('mins', timestamp '2020-08-11 10:11:12')");
  }
}

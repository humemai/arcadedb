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
import com.arcadedb.schema.LocalTimeSeriesType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A time series type read as a table (fork issue #36): the catalog lists it with its timestamp, tags and fields, a {@code SELECT}
 * reads its samples, and a write is refused with a way out. The type is made and filled through the {@code sql} language.
 */
class TimeSeriesTableTest extends TestHelper {
  private static final long HOUR = 3_600_000L;

  @BeforeEach
  void series() {
    database.command("sql", "CREATE TIMESERIES TYPE sensor TIMESTAMP ts TAGS (host STRING) FIELDS (temp DOUBLE)").close();
    database.transaction(() -> {
      database.command("sql", "INSERT INTO sensor SET ts = ?, host = 'a', temp = 20.5", 0L).close();
      database.command("sql", "INSERT INTO sensor SET ts = ?, host = 'b', temp = 21.5", HOUR).close();
      database.command("sql", "INSERT INTO sensor SET ts = ?, host = 'a', temp = 22.5", 2 * HOUR + 1000).close();
    });
  }

  @Test
  void theCatalogListsTheColumns() {
    assertThat(rows("SELECT column_name, data_type FROM information_schema.columns WHERE table_name = 'sensor' ORDER BY column_name"))
        .containsExactly("host|character varying", "temp|double precision", "ts|timestamp without time zone");
    assertThat(rows("SELECT table_name, table_type FROM information_schema.tables WHERE table_name = 'sensor'"))
        .containsExactly("sensor|BASE TABLE");
  }

  @Test
  void aSelectReadsTheSamples() {
    assertThat(rows("SELECT host, temp FROM sensor ORDER BY ts")).containsExactly("a|20.5", "b|21.5", "a|22.5");
    assertThat(rows("SELECT host, count(*), avg(temp) FROM sensor GROUP BY host ORDER BY host")).containsExactly("a|2|21.5",
        "b|1|21.5");
    assertThat(rows("SELECT temp FROM sensor WHERE ts >= '1970-01-01 01:00:00' ORDER BY ts")).containsExactly("21.5", "22.5");
    assertThat(rows("SELECT date_trunc('hour', ts), count(*) FROM sensor GROUP BY 1 ORDER BY 1")).hasSize(3);
  }

  /** Fork issue #1070: a sample written without a value reads as {@code NULL}, before and after compaction. */
  @Test
  void aSampleWithoutAValueIsNull() throws Exception {
    database.command("sql",
        "CREATE TIMESERIES TYPE m TIMESTAMP ts TAGS (host STRING) FIELDS (temp DOUBLE, f FLOAT, n LONG, ok BOOLEAN, note STRING)")
        .close();
    database.transaction(() -> {
      database.command("sql", "INSERT INTO m SET ts = 1000, host = 'h1', temp = 7.0, f = 1.5, n = 1, ok = true, note = 'x'").close();
      database.command("sql", "INSERT INTO m SET ts = 2000, n = 2").close();
    });

    assertNoValueIsNull();
    ((LocalTimeSeriesType) database.getSchema().getType("m")).getEngine().compactAll();
    assertNoValueIsNull();
  }

  private void assertNoValueIsNull() {
    assertThat(rows("SELECT host, temp, f, n, ok, note FROM m ORDER BY ts")).containsExactly("h1|7.0|1.5|1|true|x",
        "null|null|null|2|null|null");
    assertThat(rows("SELECT n FROM m WHERE temp > 5")).containsExactly("1");
    for (final String column : List.of("host", "temp", "f", "ok", "note"))
      assertThat(rows("SELECT n FROM m WHERE " + column + " IS NULL")).as(column).containsExactly("2");
    assertThat(rows("SELECT count(host), count(temp), max(temp) FROM m")).containsExactly("1|1|7.0");
  }

  /** Fork issue #1070: a NOTNULL text or floating point column can read as {@code NULL}, so the catalog calls it nullable. */
  @Test
  void aColumnThatCanReadAsNullIsNullableInTheCatalog() {
    database.command("sql", "CREATE TIMESERIES TYPE k TIMESTAMP ts TAGS (host STRING) FIELDS (note STRING, temp DOUBLE)").close();
    for (final String column : List.of("host", "note", "temp"))
      database.command("sql", "ALTER PROPERTY k." + column + " NOTNULL true").close();
    database.transaction(() -> database.command("sql", "INSERT INTO k SET ts = 1000, host = '', note = '', temp = 1.0").close());

    assertThat(rows("SELECT host, note, temp FROM k")).containsExactly("null|null|1.0");
    assertThat(rows("SELECT column_name, is_nullable FROM information_schema.columns WHERE table_name = 'k' ORDER BY column_name"))
        .containsExactly("host|YES", "note|YES", "temp|YES", "ts|YES");
  }

  @Test
  void aWriteIsRefusedWithAWayOut() {
    for (final String statement : List.of("INSERT INTO sensor (ts, host, temp) VALUES (now(), 'c', 1.0)",
        "UPDATE sensor SET temp = 0", "DELETE FROM sensor")) {
      final Throwable thrown = catchThrowable(() -> database.command("postgresql", statement).close());
      assertThat(thrown).as(statement).isNotNull();
      assertThat(PostgreSQLErrors.sqlState(thrown)).as(statement).isEqualTo("0A000");
      assertThat(thrown.getMessage()).contains("time series type is read only");
    }
  }

  private List<String> rows(final String statement) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", statement)) {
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
}

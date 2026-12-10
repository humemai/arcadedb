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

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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code to_char} of a date, a timestamp, a timestamptz, and a number, with the patterns that agents write in reports, against
 * PostgreSQL 18 (fork issue #242). A pattern that the language does not have is refused with a message that says what to write.
 */
class PostgreSQLToCharTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE f (id int PRIMARY KEY, at timestamp, atz timestamptz, d date, n numeric, i int, b bigint, x float8)",
      "INSERT INTO f VALUES (1, '2026-01-05 10:00:00', '2026-01-05 10:00:00+00', '2026-01-05', 1234567.891, 42, 9000000000, 3.14159),"
          + " (2, '2026-02-10 23:30:15.123456', '2026-12-31 00:05:09.5+00', '2026-12-31', -0.1, -485, -7, -2.5),"
          + " (3, NULL, NULL, NULL, NULL, NULL, NULL, NULL),"
          + " (4, '2024-02-29 12:00:00', '2025-07-04 13:45:00+00', '2024-02-29', 0, 0, 0, 0),"
          + " (5, '2021-01-03 00:00:01', '2021-01-03 06:07:08+00', '2021-01-03', 148.5, 12, 1485, 0.5)");

  private static final List<String> QUERIES = List.of(
      // the statements of the agent measure (#242, K051, K052, K125, W40)
      "SELECT to_char(at, 'YYYY-MM-DD HH24:MI') FROM f ORDER BY id",
      "SELECT to_char(atz, 'YYYY-MM-DD HH24:MI') AS at FROM f ORDER BY id",
      "SELECT to_char(atz, 'Mon DD, YYYY') AS day FROM f ORDER BY id",
      "SELECT to_char(1234567.891, 'FM9,999,999.00') AS money, to_char(42, 'FM00000') AS code",
      "SELECT to_char(at, 'YYYY-MM') AS month, count(*) FROM f GROUP BY month ORDER BY month",
      // dates and times
      "SELECT id, to_char(at, 'YYYY-MM-DD\"T\"HH24:MI:SS') AS a, to_char(at, 'HH12:MI:SS AM') AS b, to_char(at, 'hh:mi pm') AS c,"
          + " to_char(at, 'DD/MM/YY') AS e, to_char(at, 'MS US') AS g FROM f ORDER BY id",
      "SELECT id, to_char(d, 'Day, DD Month YYYY') AS a, to_char(d, 'FMDay, FMDD FMMonth YYYY') AS b, to_char(d, 'DY dy Dy MON mon') AS c,"
          + " to_char(d, 'MONTH month') AS e FROM f ORDER BY id",
      "SELECT id, to_char(d, 'D ID DDD W WW IW IYYY Q CC J') AS a, to_char(d, 'YYYY YYY YY Y') AS b, to_char(d, 'FMDDth FMMMth DDTH') AS c,"
          + " to_char(d, 'RM rm FMRM') AS e FROM f ORDER BY id",
      "SELECT id, to_char(atz, 'YYYY-MM-DD HH24:MI:SS OF') AS a, to_char(atz, 'HH24:MI:SS.MS') AS b, to_char(atz, 'SSSS') AS c,"
          + " to_char(atz, 'FMHH12:MI a.m.') AS e FROM f ORDER BY id",
      "SELECT to_char(timestamp '2026-03-07 08:09:10', 'FMMM/FMDD/YYYY FMHH24h') AS a, to_char(date '2026-03-07', 'YYYY-MM-DD HH24:MI:SS') AS b,"
          + " to_char(timestamp '2026-03-07 08:09:10', '\"week\" IW, \"day\" DDD') AS c",
      // numbers
      "SELECT id, to_char(n, '9,999,999.99') AS a, to_char(n, 'FM9,999,999.99') AS b, to_char(n, '999D99') AS c, to_char(n, 'FM990.00') AS e"
          + " FROM f ORDER BY id",
      "SELECT id, to_char(i, '999') AS a, to_char(i, 'FM999') AS b, to_char(i, '0000') AS c, to_char(i, 'S999') AS e, to_char(i, '999MI') AS g,"
          + " to_char(i, 'FM999MI') AS h, to_char(i, 'SG999') AS k, to_char(i, 'PL999') AS l FROM f ORDER BY id",
      "SELECT id, to_char(b, '9G999G999G999') AS a, to_char(b, 'FM9,999') AS c, to_char(x, '990.99') AS e, to_char(x, 'FM9.9') AS g"
          + " FROM f ORDER BY id",
      "SELECT to_char(-0.1, '99.99') AS a, to_char(-0.1, 'FM9.99') AS b, to_char(-0.1, 'FM90.99') AS c, to_char(0.1, '0.9') AS e,"
          + " to_char(12, '9990999.9') AS g, to_char(12, 'FM9990999.9') AS h, to_char(485, '9 9 9') AS k, to_char(148.5, 'FM999.990') AS l",
      "SELECT to_char(0, '999') AS a, to_char(0, '9.99') AS b, to_char(0.5, '9.99') AS c, to_char(12345, '999') AS e, to_char(-485, '999S') AS g,"
          + " to_char(485, '\"Total: \"999') AS h, to_char(3.5::real, '9.9') AS k, to_char(1234.5678, '9999.9') AS l",
      // FM drops the zeros after the last digit that is not zero, but not before a 0 of the pattern (fork issue #562)
      "SELECT to_char(-24926804.04504742::numeric, 'FM9999999999999999.099999999999999') AS a,"
          + " to_char(-24926804.04504742::numeric, 'FM9999999999990999.990999999999999') AS b,"
          + " to_char(-24926804.04504742::numeric, 'FM0999999999999999.999909999999999') AS c,"
          + " to_char(-24926804.04504742::numeric, 'FM9999999990999999.099999999999999') AS e,"
          + " to_char(1.5::numeric, 'FM9999.099999') AS g, to_char(100::numeric, 'FM9999.099999') AS h,"
          + " to_char(0.000025::numeric, 'FM9.99999999') AS k",
      "SELECT to_char(NULL::timestamp, 'YYYY') AS a, to_char(now(), NULL) AS b, to_char(1, NULL) AS c");

  @Test
  void toCharAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT to_char('2026-01-05', 'YYYY')", "42725");
        sameError(postgres, arcade, "SELECT to_char(true, 'YYYY')", "42883");
        // patterns that the language does not have, refused with what to write
        refused(arcade, "SELECT to_char(485, '999PR')", "Write");
        refused(arcade, "SELECT to_char(485, '9.99EEEE')", "Write");
        refused(arcade, "SELECT to_char(485, 'RN')", "Write");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}

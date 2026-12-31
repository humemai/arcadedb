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
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.query.postgresql.Answers;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The distances of pgvector as functions, and {@code avg} and {@code sum} of vectors (fork issue #852), with the answers of pgvector
 * on PostgreSQL 18.
 */
class VectorFunctionTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE v (id int PRIMARY KEY, g int, e vector(2))").close();
    database.command("postgresql", "INSERT INTO v VALUES (1, 1, '[1,2]'), (2, 1, '[2,4]'), (3, 2, NULL), (4, 2, '[3,2]'), (5, 2, '[3,2]')")
        .close();
  }

  @Test
  void aDistanceIsThatOfItsOperator() {
    assertThat(Answers.rows(database, "SELECT l2_distance(e, '[3,4]'), cosine_distance(e, '[3,4]'), inner_product(e, '[3,4]'),"
        + " l1_distance(e, '[3,4]') FROM v WHERE id = 1")).containsExactly("2.8284271247461903|0.01613008990009257|11.0|4.0");
    assertThat(Answers.rows(database, "SELECT id FROM v WHERE l2_distance(e, '[1,2]') < 2.5 ORDER BY l2_distance(e, '[1,2]'), id"))
        .containsExactly("1", "4", "5", "2");
    assertThat(Answers.rows(database, "SELECT cosine_distance('[0,0]'::vector, '[1,1]'), l2_distance(e, '[1,1]') FROM v WHERE id = 3"))
        .containsExactly("NaN|null");
  }

  @Test
  void whatPgvectorRefusesIsRefused() {
    Answers.assertRefused(database, "SELECT l2_distance('[1,2]'::vector, '[3]')", "22000", "different vector dimensions 2 and 1");
    Answers.assertRefused(database, "SELECT l2_distance('[1,2]', '[3,4]')", "42725", "function l2_distance(unknown, unknown) is not unique");
    Answers.assertRefused(database, "SELECT l2_distance(id, 1) FROM v", "42883", "function l2_distance(integer, integer) does not exist");
    Answers.assertRefused(database, "SELECT l2_distance(e) FROM v", "42883", "function l2_distance(vector) does not exist");
  }

  @Test
  void theAverageAndTheSumOfVectors() {
    assertThat(Answers.rows(database, "SELECT avg(e), sum(e), count(e) FROM v WHERE id < 4")).containsExactly("[1.5,3]|[3,6]|2");
    assertThat(Answers.rows(database, "SELECT g, avg(e), sum(e) FROM v GROUP BY g ORDER BY g")).containsExactly("1|[1.5,3]|[3,6]",
        "2|[3,2]|[6,4]");
    assertThat(Answers.rows(database, "SELECT avg(DISTINCT e) FROM v WHERE id IN (1, 4, 5)")).containsExactly("[2,2]");
    assertThat(Answers.rows(database, "SELECT avg(e), sum(e) FROM v WHERE false")).containsExactly("null|null");
    assertThat(Answers.rows(database, "SELECT id, sum(e) OVER (ORDER BY id) FROM v WHERE g = 1 ORDER BY id")).containsExactly("1|[1,2]",
        "2|[3,6]");
    assertThat(Answers.rows(database, "SELECT id FROM v WHERE g = 1 ORDER BY e <-> (SELECT avg(e) FROM v WHERE id = 2) LIMIT 1"))
        .containsExactly("2");
  }

  @Test
  void theAverageOfLargeNumbersDoesNotOverflowAndTheirSumDoes() {
    final String rows = " FROM (VALUES ('[3e38,2]'::vector), ('[3e38,1]'::vector)) AS q(v)";
    assertThat(Answers.rows(database, "SELECT avg(v)" + rows)).containsExactly("[3e+38,1.5]");
    Answers.assertRefused(database, "SELECT sum(v)" + rows, "22003", "value out of range: overflow");
  }

  /** 500 totals of 1,000 numbers are 4 MB: over a limit of 1 MiB, which 500 groups without them are not. */
  @Test
  void theTotalsOfManyGroupsCountAgainstTheMemoryLimit() {
    final String groups = "SELECT n FROM generate_series(1, 500) AS n GROUP BY n HAVING %s IS NULL";
    final String average = "avg(('[' || repeat('1,', 999) || '1]')::vector)";
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    final Object limit = database.getConfiguration().getValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try {
      assertThat(Answers.rows(database, groups.formatted(average))).isEmpty();
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      assertThat(Answers.rows(database, groups.formatted("count(n)"))).isEmpty();
      Answers.assertRefused(database, groups.formatted(average), "53200", "");
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, limit);
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
  }

  @Test
  void vectorsOfTwoLengthsHaveNoTotal() {
    final String rows = " FROM (VALUES ('[1,2]'::vector), ('[2]'::vector)) AS q(v)";
    Answers.assertRefused(database, "SELECT avg(v)" + rows, "22000", "expected 2 dimensions, not 1");
    Answers.assertRefused(database, "SELECT sum(v)" + rows, "22000", "different vector dimensions 2 and 1");
  }
}

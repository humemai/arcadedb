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
 * The functions of arrays that agents write: {@code string_to_array}, {@code array_to_string}, {@code array_length},
 * {@code cardinality}, {@code array_upper}, {@code array_lower}, {@code array_append}, {@code array_prepend}, {@code array_cat},
 * {@code array_remove}, and {@code array_position}, against PostgreSQL 18 (fork issue #242).
 */
class PostgreSQLArrayFunctionTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE f (id int PRIMARY KEY, tags text[], nums int[])",
      "INSERT INTO f VALUES (1, ARRAY['a', 'b'], ARRAY[1, 2, 3]), (2, ARRAY['x'], '{}'), (3, NULL, NULL),"
          + " (4, ARRAY['a', 'c', 'a'], ARRAY[2, 4, 2]), (5, '{}', '{5}')");

  private static final List<String> QUERIES = List.of(
      // the statements of the agent measure (F29, F31, F32, K117, G25, F108)
      "SELECT array_length(tags, 1), cardinality(tags) FROM f ORDER BY id",
      "SELECT array_to_string(tags, ',') FROM f ORDER BY id",
      "SELECT string_to_array('a,b', ',')",
      "SELECT string_to_array('a,b,c', ',') AS parts, array_to_string(ARRAY['a', 'b'], ', ') AS joined",
      "SELECT id FROM f WHERE array_position(tags, 'a') IS NOT NULL ORDER BY id",
      "UPDATE f SET tags = array_append(tags, 'new') WHERE id = 2 RETURNING tags",
      // the other forms
      "SELECT id, array_length(nums, 1) AS a, array_length(nums, 2) AS b, cardinality(nums) AS c, array_upper(nums, 1) AS u,"
          + " array_lower(nums, 1) AS l FROM f ORDER BY id",
      "SELECT id, array_to_string(nums, '-') AS a, array_to_string(tags, ', ', '*') AS b, array_to_string(tags, NULL) AS c FROM f ORDER BY id",
      "SELECT string_to_array('a,,b', ',') AS a, string_to_array('abc', NULL) AS b, string_to_array('abc', '') AS c,"
          + " string_to_array('', ',') AS e, string_to_array('a,*,b', ',', '*') AS g, string_to_array(NULL, ',') AS h",
      "SELECT id, array_append(nums, 9) AS a, array_prepend(0, nums) AS p, array_cat(nums, ARRAY[7, 8]) AS c, array_remove(nums, 2) AS r,"
          + " array_position(nums, 2) AS pos FROM f ORDER BY id",
      "SELECT id, array_remove(tags, 'a') AS a, array_remove(tags, NULL) AS b, array_position(tags, NULL) AS c, array_append(tags, NULL) AS e"
          + " FROM f ORDER BY id",
      "SELECT array_to_string(ARRAY[1.5, 2.25], ';') AS a, array_to_string(ARRAY[true, false], ',') AS b,"
          + " array_cat(NULL::int[], NULL::int[]) AS c, array_length(ARRAY[]::text[], 1) AS e",
      // a NULL element, in a literal: a stored array holds none yet
      "SELECT array_to_string(ARRAY['a', NULL, 'a'], ',') AS a, array_to_string(ARRAY['a', NULL, 'a'], ',', '*') AS b,"
          + " array_remove(ARRAY['a', NULL, 'a'], NULL) AS c, array_position(ARRAY['a', NULL, 'a'], NULL) AS e,"
          + " array_length(ARRAY[2, NULL, 2], 1) AS g, array_remove(ARRAY[2, NULL, 2], 2) AS h",
      // the cast of an array to text, of one and two dimensions, with the quoting of array_out (fork issue #417)
      "SELECT id, tags::text AS a, CAST(nums AS text) AS b FROM f ORDER BY id",
      "SELECT ARRAY[1, 2]::text AS a, CAST(ARRAY[ARRAY[1, 2], ARRAY[3, 4]] AS text) AS b, ARRAY[true, false]::text AS c,"
          + " ARRAY[1.5, 2.25]::text AS e",
      "SELECT ARRAY['a b', 'c,d', 'e\"f', 'g\\h', '{x}', '', NULL, 'NULL', 'null', E'tab\\there']::text AS a,"
          + " ARRAY[ARRAY['x y', NULL], ARRAY['', 'z']]::text AS b",
      "SELECT ARRAY[date '2026-01-05']::text AS a, ARRAY[timestamp '2026-01-05 10:00']::text AS b, ARRAY[]::int[]::text AS c,"
          + " NULL::int[]::text AS e");

  @Test
  void arrayFunctionsAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT array_to_string('{a,b}', ',')", "42804");
        sameError(postgres, arcade, "SELECT array_length(tags, 'x') FROM f", "22P02");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}

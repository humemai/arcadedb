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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Conditions on derived tables, views, and {@code WITH} queries of many forms (fork issue #990): the same random statements here and on
 * PostgreSQL 18. Some conditions fail for rows that a condition of the inner query leaves out.
 */
@Tag("slow")
class PostgreSQLInnerConditionsAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final int STATEMENTS = 6_000;

  /** Queries with the columns id, g, x, and s. The text is no number where g is 3, and x is 0 where g is 2. */
  private static final List<String> QUERIES = List.of("SELECT * FROM a", "SELECT * FROM a WHERE g <> 3", "SELECT id, g, x, s FROM a WHERE x <> 0",
      "SELECT x AS id, g, id AS x, s FROM a", "SELECT id + 1 AS id, g, x, s || '' AS s FROM a WHERE g NOT IN (2, 3)",
      "SELECT id, g, x, CASE WHEN g = 3 THEN NULL ELSE s END AS s FROM a", "SELECT * FROM a UNION ALL SELECT * FROM b",
      "SELECT * FROM a WHERE g <> 3 UNION ALL SELECT id + 100, g, 1, 'k' FROM b", "SELECT id, g, x, 'a' AS s FROM a UNION ALL SELECT id, g, x, 'b' FROM b",
      "SELECT * FROM a UNION SELECT * FROM b", "SELECT * FROM a INTERSECT SELECT * FROM b", "SELECT * FROM a EXCEPT SELECT * FROM b",
      "SELECT id, g, x::bigint AS x, s FROM a UNION ALL SELECT * FROM b", "SELECT * FROM a UNION ALL VALUES (1, 2, 3, '4'), (5, 6, 7, '8')",
      "(SELECT * FROM a ORDER BY id LIMIT 9) UNION ALL SELECT * FROM b", "SELECT * FROM a UNION ALL SELECT * FROM b ORDER BY id, s LIMIT 9",
      "SELECT DISTINCT g AS id, g, x, s FROM a", "SELECT DISTINCT ON (g) * FROM a ORDER BY g, id", "SELECT DISTINCT ON (g, x) x AS id, g, x, s FROM a ORDER BY g, x, a.id",
      "SELECT g AS id, g, count(*)::int AS x, min(s) AS s FROM a GROUP BY g", "SELECT id % 5 AS id, max(g) AS g, sum(x)::int AS x, 'k' AS s FROM a GROUP BY id % 5",
      "SELECT g + 1 AS id, g, 0 AS x, s FROM a WHERE g <> 3 GROUP BY g, s HAVING count(*) > 0", "SELECT id, g, x, s FROM a GROUP BY id",
      "SELECT g AS id, g, count(*)::int AS x, NULL::text AS s FROM a GROUP BY ROLLUP (g)", "SELECT 1 AS id, 1 AS g, count(*)::int AS x, 'k' AS s FROM a",
      "SELECT id, g, (row_number() OVER (PARTITION BY g ORDER BY id))::int AS x, s FROM a",
      "SELECT id, g, (row_number() OVER (PARTITION BY g, x ORDER BY id))::int AS x, max(s) OVER (PARTITION BY g) AS s FROM a",
      "SELECT id, g, (sum(x) OVER w)::int AS x, s FROM a WINDOW w AS (PARTITION BY g ORDER BY id)", "SELECT * FROM a ORDER BY id LIMIT 10",
      "SELECT * FROM a ORDER BY id DESC OFFSET 5", "SELECT a.id, b.g, a.x, b.s FROM a JOIN b ON b.id = a.id", "SELECT a.id, a.g, b.x, b.s FROM a LEFT JOIN b ON b.id = a.id",
      "SELECT id, a.g, b.x, a.s FROM a JOIN b USING (id)", "SELECT id, a.g, b.x, a.s FROM a FULL JOIN b USING (id)",
      "SELECT i.* FROM (SELECT * FROM a WHERE g <> 3) i WHERE i.x <> 0", "WITH i AS (SELECT * FROM a WHERE g <> 3) SELECT * FROM i",
      "SELECT id, g, x, (SELECT min(b.s) FROM b WHERE b.id = a.id) AS s FROM a", "SELECT * FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.id = a.id AND b.g <> 3)");

  private static String condition(final int kind, final String q, final Random random) {
    final int n = random.nextInt(8);
    return switch (kind) {
      case 0, 1, 2 -> q + ".id = " + random.nextInt(60);
      case 3 -> q + ".id IN (" + n + ", " + (n + 3) + ", 101)";
      case 4, 5, 6 -> q + ".g = " + n;
      case 7 -> q + ".s = '" + n + "'";
      case 8 -> q + ".s = '" + List.of("a", "b", "k", "no").get(n % 4) + "'";
      case 9, 10 -> q + ".s::int = " + n;
      case 11, 12 -> "10 / " + q + ".x >= " + n % 3;
      case 13 -> q + ".id BETWEEN " + n + " AND " + n * 4;
      case 14 -> q + ".s IS " + (n % 2 == 0 ? "NULL" : "NOT NULL");
      case 15 -> q + ".id = " + q + ".g";
      case 16 -> q + ".g + 1 = " + n;
      case 17 -> "coalesce(" + q + ".s, 'z') >= '" + n + "'";
      case 18 -> "(" + q + ".id > 50 OR " + q + ".g = " + n + ")";
      case 19 -> "CASE WHEN " + q + ".g = 3 THEN false ELSE " + q + ".s::int > " + n + " END";
      case 20 -> q + ".id = (SELECT min(id) + " + n + " FROM b)";
      case 21 -> q + ".g IN (SELECT g FROM b WHERE id < " + n + ")";
      case 22 -> "random() >= 0";
      case 24 -> "lower(" + q + ".s) = '" + (n < 4 ? "no" : n) + "'";
      case 25 -> "length(btrim(" + q + ".s, 'n')) = 1";
      case 26 -> "nullif(" + q + ".x, " + n + ") IS " + (n % 2 == 0 ? "NULL" : "NOT NULL");
      case 27 -> "(" + q + ".id::text || " + q + ".s) = '" + n + n + "'";
      case 28 -> "abs(" + q + ".x::numeric) > " + n % 5;
      case 29 -> "upper(coalesce(" + q + ".s, 'no')) <> 'NO'";
      default -> "NOT (" + q + ".g < " + n + ")";
    };
  }

  /**
   * @param used what the conditions of the statement compare already: PostgreSQL finds that two values for one column cannot be, and then tests
   *             nothing, where a condition of the statement can fail here
   */
  private static String conditions(final String q, final Random random, final Set<Integer> used) {
    final StringBuilder text = new StringBuilder();
    for (int i = random.nextInt(3); i >= 0 || text.isEmpty(); i--) {
      final int kind = random.nextInt(30);
      final int compared = switch (kind) {
        case 0, 1, 2, 3, 15, 20 -> 0;
        case 4, 5, 6, 21 -> 4;
        case 7, 8 -> 7;
        case 9, 10 -> 9;
        default -> kind;
      };
      if (used.add(compared) || used.size() > 12)
        text.append(text.isEmpty() ? "" : " AND ").append(condition(kind, q, random));
    }
    return text.toString();
  }

  /** @param closed whether an {@code OFFSET 0} keeps the conditions outside each inner query, in the same statements */
  private static List<String> steps(final boolean closed) {
    final Random random = new Random(990);
    final List<String> steps = new ArrayList<>();
    for (int i = 0; i < QUERIES.size(); i++)
      steps.add("DROP VIEW IF EXISTS v" + i);
    for (final String table : List.of("a", "b"))
      steps.addAll(List.of("DROP TABLE IF EXISTS " + table, "CREATE TABLE " + table + " (id int PRIMARY KEY, g int, x int, s text)",
          "INSERT INTO " + table + " SELECT i, i % 7, CASE WHEN i % 7 = 2 THEN 0 ELSE i % 5 + 1 END, CASE WHEN i % 7 = 3 THEN 'no' ELSE (i % 9)::text END"
              + " FROM generate_series(" + (table.equals("a") ? "0, 59" : "30, 79") + ") i",
          "CREATE INDEX " + table + "_g ON " + table + " (g, id)"));
    for (int i = 0; i < QUERIES.size(); i++)
      steps.add("CREATE VIEW v" + i + " AS " + QUERIES.get(i));
    for (int i = 0; i < STATEMENTS; i++) {
      final int number = random.nextInt(QUERIES.size());
      String query = QUERIES.get(number);
      final Set<Integer> used = new HashSet<>();
      if (random.nextInt(4) == 0)
        query = random.nextInt(3) == 0
            ? "SELECT id, g, x, s FROM (" + closed(query, closed) + ") p GROUP BY id, g, x, s HAVING " + conditions("p", random, used)
            : "SELECT * FROM (" + closed(query, closed) + ") p WHERE " + conditions("p", random, used);
      final boolean isView = random.nextInt(3) == 0;
      query = closed(isView ? "SELECT * FROM v" + number : query, closed);
      final String derived = isView && !closed ? "v" + number + " q" : "(" + query + ") q";
      final String where = " WHERE " + conditions("q", random, used);
      final String all = "SELECT q.id, q.g, q.x, q.s";
      final String sorted = " ORDER BY 1, 2, 3, 4";
      steps.add(switch (random.nextInt(16)) {
        case 0 -> "WITH q AS (" + query + ") " + all + " FROM q" + where + sorted;
        case 1 -> "WITH q AS MATERIALIZED (" + query + ") " + all + " FROM q" + where + sorted;
        case 2 -> "WITH p AS (" + query + "), q AS (" + closed("SELECT * FROM p WHERE " + conditions("p", random, used), closed) + ") " + all + " FROM q" + where + sorted;
        case 3 -> "WITH p AS NOT MATERIALIZED (" + query + ") " + all + " FROM p q, p o" + where + " AND o.id = q.id" + sorted;
        case 4 -> all + ", o.s FROM " + derived + " JOIN b o ON o.id = q.id" + where + sorted + ", 5";
        case 5 -> all + ", o.s FROM b o LEFT JOIN " + derived + " ON o.id = q.id AND " + conditions("q", random, used) + " WHERE o.g = 1" + sorted + ", 5";
        case 6 -> all + ", o.s FROM b o LEFT JOIN " + derived + " ON o.id = q.id" + where + sorted + ", 5";
        case 7 -> all + ", o.s FROM " + derived + " LEFT JOIN b o ON o.id = q.id" + where + sorted + ", 5";
        case 8 -> "SELECT count(*), sum(q.id) FROM " + derived + where;
        case 9, 10 -> all + ", count(*) FROM " + derived + (random.nextBoolean() ? where : "") + " GROUP BY 1, 2, 3, 4 HAVING " + conditions("q", random, used)
            + sorted;
        case 11 -> all + ", count(*) FROM " + derived + " JOIN b o ON o.id = q.id GROUP BY 1, 2, 3, 4 HAVING " + conditions("q", random, used) + sorted;
        case 12 -> all + ", o.s FROM b o JOIN " + derived + " ON o.id = q.id WHERE o.id = " + (30 + random.nextInt(30)) + sorted + ", 5";
        default -> all + " FROM " + derived + where + sorted;
      });
    }
    steps.addAll(List.of("DROP VIEW IF EXISTS dated", "DROP TABLE IF EXISTS d", "CREATE TABLE d (id int PRIMARY KEY, day date, t timestamp, z timestamptz)",
        "INSERT INTO d SELECT i, date '2024-02-26' + i, timestamp '2024-02-26' + i * interval '7 hours', "
            + "timestamptz '2024-02-26 00:00+00' + i * interval '7 hours'"
            + " FROM generate_series(0, 99) i",
        "INSERT INTO d VALUES (100, 'infinity', 'infinity', 'infinity'), (101, '-infinity', '-infinity', '-infinity'), (102, NULL, NULL, NULL)",
        "CREATE VIEW dated AS SELECT d.id, d.day, d.t, d.z, a.g FROM d LEFT JOIN a ON a.id = d.id"));
    for (int i = 0; i < 300; i++) {
      final String column = List.of("day", "t", "z").get(random.nextInt(3));
      final String condition = switch (random.nextInt(5)) {
        case 0 -> column + "::date = '2024-03-0" + (1 + random.nextInt(9)) + "'";
        case 1 -> "date_trunc('" + List.of("day", "week", "month", "year").get(random.nextInt(4)) + "', " + column + ") = '2024-03-01'";
        case 2 -> "date_part('" + List.of("year", "month", "hour", "epoch").get(random.nextInt(4)) + "', " + column + ") > " + random.nextInt(20);
        case 3 -> "extract(" + List.of("month", "day", "dow", "week").get(random.nextInt(4)) + " FROM " + column + ") = " + random.nextInt(7);
        default -> column + "::text LIKE '%-0" + random.nextInt(10) + "%'";
      };
      final String from = closed ? "(SELECT * FROM dated OFFSET 0) q" : "dated q";
      steps.add(random.nextInt(3) == 0
          ? "SELECT " + column + "::date, count(*) FROM " + from + " GROUP BY " + column + " HAVING " + condition + " ORDER BY 1, 2"
          : "SELECT id, g FROM " + from + " WHERE " + condition + " AND id > " + random.nextInt(50) + " ORDER BY id");
    }
    return steps;
  }

  private static String closed(final String query, final boolean closed) {
    return closed ? "SELECT * FROM (" + query + ") c OFFSET 0" : query;
  }

  /**
   * The rows are those of PostgreSQL. Which of two conditions of one query meets a bad value first is the choice of each planner, so an error may
   * differ, but moving a condition adds none: what fails here and not in PostgreSQL fails with every condition outside too.
   */
  @Test
  void everyStatementAnswersAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> {
      final List<String> expected;
      final List<String> actual;
      final List<String> outside;
      try (final Connection one = postgres.connect(true); final Connection two = arcade.connect(true)) {
        expected = answers(one, steps(false));
        actual = answers(two, steps(false));
        outside = answers(two, steps(true));
      }
      assertThat(actual).hasSameSizeAs(expected);
      assertThat(IntStream.range(0, expected.size()).filter(i -> !expected.get(i).equals(actual.get(i)) && !fails(expected.get(i))
          && !(fails(actual.get(i)) && fails(outside.get(i))))
          .mapToObj(i -> "PostgreSQL: " + expected.get(i) + "\nhere: " + actual.get(i) + "\noutside: " + outside.get(i)).toList()).isEmpty();
      assertThat(expected.stream().filter(answer -> answer.contains("-> rows [") && !answer.endsWith("[]")).count()).isGreaterThan(STATEMENTS / 3);
    });
  }

  private static boolean fails(final String answer) {
    return answer.substring(answer.lastIndexOf(" -> ")).startsWith(" -> error");
  }
}

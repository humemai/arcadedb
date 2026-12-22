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
 * {@code regexp_replace} with the flags {@code g}, {@code i}, and {@code c}, back references in the replacement, and the forms
 * with a start position and the number of the match, against PostgreSQL 18 (fork issue #242).
 */
class PostgreSQLRegexpReplaceTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE memories (id int PRIMARY KEY, user_id text, content text)",
      "INSERT INTO memories VALUES (1, 'u1', 'likes  green tea'), (2, 'u2', E'line one\\nline two'), (3, 'u1', NULL),"
          + " (4, 'u2', 'Tea and TEA')",
      "CREATE TABLE f (id int PRIMARY KEY, name text)",
      "INSERT INTO f VALUES (1, 'ann')");

  private static final List<String> QUERIES = List.of(
      // statement K112 of the agent measure, and the third row of the table of fork issue #242
      "SELECT regexp_replace(content, '\\s+', '_', 'g') FROM memories ORDER BY id",
      "SELECT split_part('a@b.com', '@', 2), regexp_replace('a1b2', '[0-9]', '', 'g'), starts_with(name, 'a'), left(md5(name), 6)"
          + " FROM f WHERE id = 1",
      // the flags: the first match only, g, i, and c, which the last of i and c decides
      "SELECT id, regexp_replace(content, 'tea', 'coffee') AS a, regexp_replace(content, 'tea', 'coffee', 'i') AS b,"
          + " regexp_replace(content, 'tea', 'coffee', 'gi') AS c, regexp_replace(content, 'tea', 'coffee', 'ig') AS d FROM memories"
          + " ORDER BY id",
      "SELECT regexp_replace('aAaA', 'a', 'x', 'gc') AS a, regexp_replace('aAaA', 'a', 'x', 'ic') AS b,"
          + " regexp_replace('aAaA', 'a', 'x', 'ci') AS c, regexp_replace('aAaA', 'a', 'x', '') AS d,"
          + " regexp_replace('aAaA', 'a', 'x', 'gst') AS e",
      // the replacement: \1 to \9, \&, \\, a $ that is a character, a lone backslash, a group that did not take part
      "SELECT regexp_replace('John Smith', '(\\w+) (\\w+)', '\\2, \\1') AS a, regexp_replace('abc', 'b', '[\\&]') AS b,"
          + " regexp_replace('abc', 'b', '\\\\') AS c, regexp_replace('abc', 'b', '$1 $0') AS d, regexp_replace('abc', 'b', 'x\\') AS e,"
          + " regexp_replace('abc', 'b', '\\q') AS f, regexp_replace('abc', '(b)', '\\5') AS g, regexp_replace('abc', '(x)?b', '<\\1>') AS h",
      // empty matches, anchors, and a dot over a newline
      "SELECT regexp_replace('abc', 'b*', '-', 'g') AS a, regexp_replace('abc', 'x*', '-', 'g') AS b, regexp_replace('', 'x*', '-') AS c,"
          + " regexp_replace('abc', '^', '>', 'g') AS d, regexp_replace('abc', '$', '<', 'g') AS e,"
          + " regexp_replace(E'a\\nb', '.', '_', 'g') AS f",
      // the start position and the number of the match
      "SELECT regexp_replace('abcabc', 'b', 'X', 2) AS a, regexp_replace('abcabc', 'b', 'X', 3, 2) AS b,"
          + " regexp_replace('abcabc', 'b', 'X', 1, 0) AS c, regexp_replace('abcabc', 'B', 'X', 1, 2, 'i') AS d,"
          + " regexp_replace('abcabc', 'b', 'X', 1, 1, 'g') AS e, regexp_replace('abcabc', 'b', 'X', 7) AS f,"
          + " regexp_replace('abcabc', 'b', 'X', 1, 3) AS g, regexp_replace('abcabc', 'c', 'X', 4) AS h",
      // NULL in any argument
      "SELECT regexp_replace(NULL, 'a', 'b') AS a, regexp_replace('a', NULL, 'b') AS b, regexp_replace('a', 'a', NULL) AS c,"
          + " regexp_replace('a', 'a', 'b', NULL) AS d, regexp_replace('a', 'a', 'b', NULL::int) AS e",
      "SELECT regexp_replace('a.b.c', '.', '', 'g') AS a, regexp_replace('a.b.c', '\\.', '', 'g') AS b,"
          + " regexp_replace('héllo wörld', '[^a-z ]', '?', 'g') AS c, regexp_replace('x1y22z333', '\\d+', '#', 'g') AS d,"
          + " regexp_replace('foo bar', '\\mbar', 'baz') AS e, regexp_replace('abc'::varchar, 'b', 'x') AS g",
      "UPDATE memories SET content = regexp_replace(content, '\\s+', ' ', 'g') WHERE id = 1 RETURNING content");

  @Test
  void regexpReplaceAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT regexp_replace(42, '2', 'x')", "42883");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', 'b', 'x', 'z')", "22023");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', 'b', 'x', 'gz')", "22023");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', 'b', 'x', 0)", "22023");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', 'b', 'x', 1, -1)", "22023");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', 'b', 'x', 1, 1, 'z')", "22023");
        sameError(postgres, arcade, "SELECT regexp_replace('abc', '(', 'x')", "2201B");
      }
      // the flags that change how the pattern reads are refused, with what to write instead
      try (final Connection arcade = arcade("")) {
        for (final String flag : List.of("x", "n", "q", "b", "e", "p", "w", "m"))
          refused(arcade, "SELECT regexp_replace('abc', 'b', 'x', '" + flag + "')", "flags g, i, and c");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}

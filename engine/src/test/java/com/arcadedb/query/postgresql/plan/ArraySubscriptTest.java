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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code array[i]} (fork issue #488): the element at a position counted from 1, {@code NULL} outside the array, for a {@code NULL}
 * array or for a {@code NULL} position. The expected rows are the ones PostgreSQL 18.7 gave on the same table.
 */
class ArraySubscriptTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : List.of("CREATE TABLE users (id bigserial PRIMARY KEY, name text NOT NULL, tags text[], scores int[])",
        "INSERT INTO users (name, tags, scores) VALUES ('ann', '{a,b}', '{10,20,30}'), ('bob', '{b}', '{5}'), ('cy', '{}', NULL),"
            + " ('di', NULL, '{1,2,3}')"))
      rows(sql);
  }

  private List<List<String>> rows(final String sql) {
    final List<List<String>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(cells);
      }
    }
    return rows;
  }

  private static List<String> row(final String... cells) {
    return List.of(cells);
  }

  @Test
  void anElementIsReadByItsPosition() {
    assertThat(rows("SELECT name, tags[1] FROM users ORDER BY id"))
        .containsExactly(row("ann", "a"), row("bob", "b"), row("cy", "null"), row("di", "null"));
    assertThat(rows("SELECT (tags)[2] FROM users ORDER BY id"))
        .containsExactly(row("b"), row("null"), row("null"), row("null"));
    assertThat(rows("SELECT name, scores[2] + 1 AS s FROM users ORDER BY id"))
        .containsExactly(row("ann", "21"), row("bob", "null"), row("cy", "null"), row("di", "3"));
    assertThat(rows("SELECT name FROM users WHERE tags[1] = 'b' ORDER BY id"))
        .containsExactly(row("bob"));
    assertThat(rows("SELECT name FROM users WHERE scores[1] > 4 ORDER BY id"))
        .containsExactly(row("ann"), row("bob"));
    assertThat(rows("SELECT scores[0], scores[4], scores[-1] FROM users WHERE name = 'ann'"))
        .containsExactly(row("null", "null", "null"));
    assertThat(rows("SELECT (ARRAY[10, 20, 30])[2], (ARRAY['x', 'y'])[3] IS NULL"))
        .containsExactly(row("20", "true"));
    assertThat(rows("SELECT (string_to_array('a,b,c', ','))[2]"))
        .containsExactly(row("b"));
    assertThat(rows("SELECT name, scores[id::int - 3] FROM users ORDER BY id"))
        .containsExactly(row("ann", "null"), row("bob", "null"), row("cy", "null"), row("di", "1"));
    assertThat(rows("SELECT tags[NULL] FROM users WHERE name = 'ann'"))
        .containsExactly(row("null"));
    assertThat(rows("SELECT coalesce(tags[1], 'none') FROM users ORDER BY id"))
        .containsExactly(row("a"), row("b"), row("none"), row("none"));
    assertThat(rows("SELECT scores[1] FROM users ORDER BY scores[3] NULLS LAST, id"))
        .containsExactly(row("1"), row("10"), row("5"), row("null"));
  }

  @Test
  void aSliceIsClippedToTheArray() {
    assertThat(rows("SELECT name, tags[1:2], tags[2:], tags[:1] FROM users ORDER BY id"))
        .containsExactly(row("ann", "[a, b]", "[b]", "[a]"), row("bob", "[b]", "[]", "[b]"), row("cy", "[]", "[]", "[]"),
            row("di", "null", "null", "null"));
    assertThat(rows("SELECT scores[2:5], scores[0:1], scores[3:2], scores[4:9], scores[:] FROM users WHERE name = 'ann'"))
        .containsExactly(row("[20, 30]", "[10]", "[]", "[]", "[10, 20, 30]"));
    assertThat(rows("SELECT scores[NULL:2], scores[1:NULL] FROM users WHERE name = 'ann'"))
        .containsExactly(row("null", "null"));
    assertThat(rows("SELECT (ARRAY[1, 2, 3, 4])[2:3]")).containsExactly(row("[2, 3]"));
  }

  @Test
  void theSizeFunctionsAnswerNullForAnEmptyArray() {
    assertThat(rows("SELECT name, array_ndims(tags), array_length(tags, 1), array_lower(tags, 1), array_upper(tags, 1),"
        + " cardinality(tags), array_dims(tags) FROM users ORDER BY id"))
        .containsExactly(row("ann", "1", "2", "1", "2", "2", "[1:2]"), row("bob", "1", "1", "1", "1", "1", "[1:1]"),
            row("cy", "null", "null", "null", "null", "0", "null"), row("di", "null", "null", "null", "null", "null", "null"));
    assertThat(rows("SELECT array_length(scores, 2), array_upper(scores, 0), array_length(scores, NULL) FROM users WHERE name = 'ann'"))
        .containsExactly(row("null", "null", "null"));
  }
}

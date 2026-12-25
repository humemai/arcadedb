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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The operators {@code ?}, {@code ?|} and {@code ?&} of {@code jsonb} through the API of the engine (fork issue #232). The
 * language reads a {@code ?} as PostgreSQL does: after a value it is an operator, and where a value begins it is an error whose
 * message says to write the parameters {@code $1}, {@code $2}. The {@code sql} language keeps {@code ?} as its parameter. What
 * PostgreSQL 18 answers is compared over the wire in {@code PostgreSQLJsonbKeyExistsTest}.
 */
class JsonbKeyExistsOperatorTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE f (id int PRIMARY KEY, meta jsonb)");
    database.command("postgresql",
        "INSERT INTO f VALUES (1, '{\"a\": 1, \"l\": [\"p\"]}'), (2, '{\"b\": 2}'), (3, '[\"a\"]'), (4, NULL)");
  }

  private List<Object> ids(final String query, final Object... parameters) {
    final List<Object> ids = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", query, parameters)) {
      rows.stream().forEach(row -> ids.add(row.getProperty("id")));
    }
    return ids;
  }

  @Test
  void aQuestionMarkAfterAValueIsTheOperator() {
    assertThat(ids("SELECT id FROM f WHERE meta ? 'a' ORDER BY id")).containsExactly(1, 3);
    assertThat(ids("SELECT id FROM f WHERE meta?'b' ORDER BY id")).containsExactly(2);
    assertThat(ids("SELECT id FROM f WHERE meta ?| ARRAY['b', 'l'] ORDER BY id")).containsExactly(1, 2);
    assertThat(ids("SELECT id FROM f WHERE meta ?& '{a,l}' ORDER BY id")).containsExactly(1);
    assertThat(ids("SELECT id FROM f WHERE meta->'l' ? 'p' ORDER BY id")).containsExactly(1);
    assertThat(ids("SELECT id FROM f WHERE meta ? $1 ORDER BY id", "b")).containsExactly(2);
    assertThat(ids("SELECT id FROM f WHERE meta ?& $1::text[] ORDER BY id", "{a,l}")).containsExactly(1);
  }

  @Test
  void aQuestionMarkWhereAValueBeginsNamesTheParametersOfTheLanguage() {
    for (final String statement : List.of("SELECT id FROM f WHERE id = ?", "SELECT id FROM f WHERE meta ? ?",
        "SELECT id FROM f WHERE meta ?| ?", "SELECT id FROM f WHERE meta->>? = '1'"))
      assertThatThrownBy(() -> ids(statement, 1)).as(statement).hasMessageContaining("write the parameters as $1");
    // an error after a ? that is an operator says what is wrong, not how to write a parameter
    assertThatThrownBy(() -> ids("SELECT id FROM f WHERE meta ? 1")).hasMessageContaining("operator does not exist: jsonb ? integer")
        .hasMessageNotContaining("$1");
  }

  @Test
  void theSqlLanguageKeepsTheQuestionMarkAsItsParameter() {
    try (final ResultSet rows = database.query("sql", "SELECT FROM f WHERE id = ?", 2)) {
      assertThat(rows.stream().map(row -> row.<Object>getProperty("id")).toList()).containsExactly(2);
    }
  }
}

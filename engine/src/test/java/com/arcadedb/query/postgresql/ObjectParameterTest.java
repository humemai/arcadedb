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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.ObjectText;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The parameters of the types regclass and regtype (fork issue #722). */
class ObjectParameterTest extends TestHelper {

  @Test
  void aParameterThatIsCastIsOfTheTypeOfTheCast() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String type : List.of("regclass", "regtype")) {
      final PostgreSQLQueryEngine.Description cast = engine.describeStatement("SELECT $1::" + type);
      assertThat(cast.parameterTypes()).containsExactly(PgType.TEXT);
      assertThat(cast.parameterTypeNames()).containsExactly(type);
      // the first context that converts the parameter decides
      assertThat(engine.describeStatement("SELECT $1 = 'a', $1::" + type).parameterTypeNames()).containsExactly("text");

      final ObjectText none = new ObjectText("-", type);
      assertThat(typeOf("SELECT $1 AS v", none)).isEqualTo(type);
      assertThat(typeOf("SELECT $1::" + type + " AS v", none)).isEqualTo(type);
      assertThat(typeOf("SELECT $1::text AS v", none)).isEqualTo("text");
    }
  }

  /** Fork issue #844: every reference to a parameter is described with the type that one of them gave it. */
  @Test
  void everyReferenceToAParameterIsOfItsType() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String type : List.of("regclass", "regtype"))
      for (final String query : List.of("SELECT $1::" + type + ", $1", "SELECT $1, $1::" + type))
        assertThat(engine.describeStatement(query).columns()).as(query).extracting(PostgreSQLResultSet.Column::typeName)
            .containsExactly(type, type);
  }

  private String typeOf(final String query, final Object value) {
    try (final var result = database.command("postgresql", query, value)) {
      return ((PostgreSQLResultSet) result).columns().get(0).typeName();
    }
  }
}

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

import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.sql.executor.InternalResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.query.sql.executor.ResultSet;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows of a {@code postgresql} answer for the JSON of the HTTP endpoints hold the word for an infinity (fork issue #671), also in
 * a list, an array and a map, and are the same objects when they hold none.
 */
class PostgreSQLJsonResultSetTest {
  private static ResultSet answer(final Result... rows) {
    final InternalResultSet set = new InternalResultSet();
    for (final Result row : rows)
      set.add(row);
    return set;
  }

  @Test
  void aValueThatIsInfiniteIsTheWord() {
    final ResultInternal row = new ResultInternal();
    row.setProperty("before", 1);
    row.setProperty("d", PgInfinity.DATE_POSITIVE);
    row.setProperty("dn", PgInfinity.DATE_NEGATIVE);
    row.setProperty("t", PgInfinity.TIMESTAMP_POSITIVE);
    row.setProperty("tn", PgInfinity.TIMESTAMP_NEGATIVE);
    row.setProperty("z", PgInfinity.INSTANT_POSITIVE);
    row.setProperty("zz", ZonedDateTime.of(PgInfinity.TIMESTAMP_NEGATIVE, ZoneOffset.UTC));
    row.setProperty("after", "x");

    final Result written = PostgreSQLJsonResultSet.forJson("postgresql", answer(row)).next();

    assertThat(written.<Object>getProperty("before")).isEqualTo(1);
    assertThat(written.<Object>getProperty("d")).isEqualTo("infinity");
    assertThat(written.<Object>getProperty("dn")).isEqualTo("-infinity");
    assertThat(written.<Object>getProperty("t")).isEqualTo("infinity");
    assertThat(written.<Object>getProperty("tn")).isEqualTo("-infinity");
    assertThat(written.<Object>getProperty("z")).isEqualTo("infinity");
    assertThat(written.<Object>getProperty("zz")).isEqualTo("-infinity");
    assertThat(written.<Object>getProperty("after")).isEqualTo("x");
  }

  @Test
  void anInfinityInsideAListAnArrayAndAMapIsTheWord() {
    final LocalDate finite = LocalDate.of(2020, 1, 2);
    final ResultInternal row = new ResultInternal();
    row.setProperty("list", List.of(PgInfinity.DATE_POSITIVE, finite));
    row.setProperty("array", new LocalDate[] { finite, PgInfinity.DATE_NEGATIVE });
    row.setProperty("map", Map.of("k", PgInfinity.TIMESTAMP_POSITIVE));
    row.setProperty("nested", List.of(List.of(PgInfinity.INSTANT_NEGATIVE)));

    final Result written = PostgreSQLJsonResultSet.forJson("postgresql", answer(row)).next();

    assertThat(written.<List<Object>>getProperty("list")).containsExactly("infinity", finite);
    assertThat(written.<Object>getProperty("array")).asInstanceOf(InstanceOfAssertFactories.ARRAY)
        .containsExactly(finite, "-infinity");
    assertThat(written.<Map<String, Object>>getProperty("map")).containsEntry("k", "infinity");
    assertThat(written.<List<Object>>getProperty("nested")).containsExactly(List.of("-infinity"));
  }

  @Test
  void aRowWithNoInfinityIsTheSameObject() {
    final ResultInternal row = new ResultInternal();
    row.setProperty("d", LocalDate.of(2020, 1, 2));
    row.setProperty("t", LocalDateTime.of(2020, 1, 2, 3, 4, 5));
    row.setProperty("list", List.of(1, 2));

    assertThat(PostgreSQLJsonResultSet.forJson("postgresql", answer(row)).next()).isSameAs(row);
  }

  @Test
  void anotherLanguageGetsItsAnswerUnchanged() {
    final ResultSet sql = answer(new ResultInternal().setProperty("d", PgInfinity.DATE_POSITIVE));

    assertThat((Object) PostgreSQLJsonResultSet.forJson("sql", sql)).isSameAs(sql);
    assertThat((Object) PostgreSQLJsonResultSet.forJson("opencypher", sql)).isSameAs(sql);
    assertThat(sql.next().<Object>getProperty("d")).isEqualTo(PgInfinity.DATE_POSITIVE);
  }
}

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
import com.arcadedb.database.ProtocolContext;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The values of an answer of the {@code postgresql} language are plain Java values for an application that embeds the database, as
 * for HTTP: not the classes the evaluator computes with. The PostgreSQL protocol, which writes each value by its type, gets them.
 */
class PostgreSQLPlainValuesTest extends TestHelper {
  private static final String SELECT = "SELECT c, m, iv, j, js, jn, jb, jz, jo FROM v";

  @Override
  protected void beginTest() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE v (c char(4), m mood, iv interval, j json, js jsonb, jn jsonb, jb jsonb, jz jsonb, jo jsonb)");
    command("INSERT INTO v VALUES ('ab', 'ok', '1 day 2 hours', '[1]', '\"q\"', '5', 'true', 'null', '{\"a\":1}')");
  }

  private void command(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<Result> rows(final String sql) {
    final List<Result> rows = new ArrayList<>();
    try (final ResultSet answer = database.command("postgresql", sql)) {
      answer.forEachRemaining(rows::add);
    }
    return rows;
  }

  private static void assertPlain(final Result row) {
    assertThat(row.<Object>getProperty("c")).isEqualTo("ab  ");
    assertThat(row.<Object>getProperty("m")).isEqualTo("ok");
    assertThat(row.<Object>getProperty("iv")).isEqualTo("1 day 02:00:00");
    assertThat(row.<Object>getProperty("j")).isEqualTo("[1]");
    assertThat(row.<Object>getProperty("js")).isEqualTo("q");
    assertThat(row.<Object>getProperty("jn")).isEqualTo(new BigDecimal("5"));
    assertThat(row.<Object>getProperty("jb")).isEqualTo(true);
    assertThat(row.<Object>getProperty("jz")).isNull();
    assertThat(row.<Object>getProperty("jo")).isInstanceOf(Map.class);
  }

  @Test
  void aSelectAndAViewOfItsRowsGivePlainValues() {
    assertPlain(rows(SELECT).getFirst());
    assertPlain(rows("WITH w AS (" + SELECT + ") SELECT * FROM w").getFirst());
    try (final ResultSet answer = database.query("postgresql", SELECT)) {
      assertPlain(answer.next());
    }
  }

  @Test
  void theRowsOfAWriteAndOfACursorArePlainToo() {
    assertPlain(rows("UPDATE v SET c = c RETURNING c, m, iv, j, js, jn, jb, jz, jo").getFirst());
    command("BEGIN");
    command("DECLARE k CURSOR FOR " + SELECT);
    assertPlain(rows("FETCH 1 FROM k").getFirst());
    command("COMMIT");
  }

  @Test
  void theValuesStillCompareByTheirTypesInsideTheStatement() {
    assertThat(rows("WITH d AS (UPDATE v SET c = c RETURNING c) SELECT c = 'ab' AS same FROM d").getFirst().<Boolean>getProperty("same"))
        .isTrue();
  }

  @Test
  void thePostgreSQLProtocolGetsTheTypedValues() {
    ProtocolContext.set("postgres");
    try {
      assertThat(rows(SELECT).getFirst().<Object>getProperty("c")).isInstanceOf(PaddedText.class);
    } finally {
      ProtocolContext.clear();
    }
  }
}

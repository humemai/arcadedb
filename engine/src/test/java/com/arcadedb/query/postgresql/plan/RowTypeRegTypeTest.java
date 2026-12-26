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
import com.arcadedb.query.postgresql.Answers;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code regtype} of the row type of a table or a view, and of the array types, in a statement that names no system catalog
 * (fork issue #985). The answers are those of PostgreSQL 18.
 */
class RowTypeRegTypeTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TYPE mood AS ENUM ('a')");
    run("CREATE TABLE t (i int)");
    run("CREATE TABLE _mood (i int)");
    run("CREATE TABLE \"Up\" (i int)");
    run("CREATE VIEW v AS SELECT 1 AS i");
  }

  @Test
  void theRowTypeOfARelationAndItsArrayType() {
    for (final String[] each : new String[][] { { "t", "t" }, { "T", "t" }, { "public.t", "t" }, { "t[]", "t[]" },
        { "public.t[]", "t[]" }, { "_t", "t[]" }, { "v", "v" }, { "v[]", "v[]" }, { "_v", "v[]" }, { "\"Up\"", "\"Up\"" },
        { "\"public\".\"Up\"", "\"Up\"" }, { "\"public\".t", "t" }, { "\"_Up\"", "\"Up\"[]" }, { "_Up", "\"Up\"[]" } })
      assertThat(value("'" + each[0] + "'::regtype")).as(each[0]).isEqualTo(each[1]);
    for (final String name : new String[] { "nope[]", "\"", "t\"", "pg_catalog.t", "nosuch.\"Up\"", "\"T\"" })
      Answers.assertRefused(database, "SELECT '" + name + "'::regtype", "42704", "does not exist");
  }

  /** The array type of the enum type takes one more underscore when a table has the name. */
  @Test
  void aTableNamedAsTheArrayTypeOfAnEnumType() {
    assertThat(value("'_mood'::regtype")).isEqualTo("_mood");
    assertThat(value("'_mood[]'::regtype")).isEqualTo("_mood[]");
    assertThat(value("'mood[]'::regtype")).isEqualTo("mood[]");
    assertThat(value("'__mood'::regtype")).isEqualTo("mood[]");
  }

  private String value(final String expression) {
    return Answers.rows(database, "SELECT " + expression).getFirst();
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }
}

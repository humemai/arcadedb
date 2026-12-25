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
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The reads that change something as they run, which a Describe of the wire protocol must not run (fork issue #721). */
class ChangingReadTest extends TestHelper {

  @Test
  void aViewThatCallsAChangingFunctionIsKnown() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    database.command("postgresql", "CREATE VIEW drawn AS SELECT random() AS r");
    database.command("postgresql", "CREATE VIEW of_drawn AS SELECT r FROM drawn");
    for (final String query : List.of("SELECT * FROM drawn", "SELECT * FROM public.of_drawn", "SELECT 1 WHERE EXISTS (SELECT r FROM of_drawn)"))
      assertThat(engine.isDescribedWithoutRunning(query, true)).as(query).isTrue();
    // the statement is the same and the view is another one
    database.command("postgresql", "CREATE OR REPLACE VIEW drawn AS SELECT 1.5::float8 AS r");
    assertThat(engine.isDescribedWithoutRunning("SELECT * FROM drawn", true)).isFalse();
  }

  @Test
  void aReadThatCallsAChangingFunctionIsKnown() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String query : List.of("SELECT nextval('s')", "SELECT pg_catalog.setval('s', 3)", "SELECT set_config('a', 'b', false)",
        "SELECT setseed(0.5)", "SELECT pg_advisory_lock(1)", "SELECT pg_try_advisory_xact_lock(1, 2)",
        "SELECT pg_advisory_unlock_all()", "SELECT 1 WHERE EXISTS (SELECT nextval('s'))",
        "WITH w AS (SELECT nextval('s') AS n) SELECT n FROM w", "SELECT \"NEXTVAL\"('s')", "SELECT random()",
        "SELECT 1 ORDER BY random()", "FETCH 1 FROM c", "MOVE 1 FROM c", "CLOSE c", "DECLARE c CURSOR FOR SELECT 1",
        "DISCARD SEQUENCES", "VACUUM"))
      assertThat(engine.isDescribedWithoutRunning(query, true)).as(query).isTrue();
    for (final String query : List.of("SELECT 1", "SELECT 'nextval(1)'", "SELECT currval('s')", "SELECT upper('a')",
        "SELECT gen_random_uuid()", "EXPLAIN SELECT nextval('s')"))
      assertThat(engine.isDescribedWithoutRunning(query, true)).as(query).isFalse();
  }
}

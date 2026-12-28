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
import static org.assertj.core.api.Assertions.catchThrowable;

/** What changes no answer in PostgreSQL is taken without effect (fork issue #966): the errors are those of PostgreSQL 18. */
class StorageOptionsTest extends TestHelper {

  @Test
  void optionsAreTakenWithoutEffect() {
    run("CREATE TABLE t (a int PRIMARY KEY, b int, c jsonb) WITH (fillfactor = 70, autovacuum_enabled, oids = false,"
        + " toast.autovacuum_enabled = off, vacuum_index_cleanup = auto)");
    run("INSERT INTO t (a, b) VALUES (1, 2)");
    run("CREATE INDEX t_b ON t (b) INCLUDE (a, c) WITH (fillfactor = 90, deduplicate_items = off)");
    run("CREATE INDEX t_c ON t USING gin (c) WITH (fastupdate = off, gin_pending_list_limit = 128)");
    run("ALTER TABLE ONLY t SET (autovacuum_vacuum_scale_factor = 0.05, fillfactor = '80')");
    run("ALTER TABLE t RESET (fillfactor, nosuch)");
    run("ALTER TABLE t ALTER COLUMN b SET STATISTICS 500, ALTER a SET STATISTICS DEFAULT");
    run("ALTER TABLE t ALTER b SET STATISTICS 100000");
    run("ALTER TABLE t ADD d int, ALTER d SET STATISTICS -1, SET (parallel_workers = 2)");
    assertThat(rows("SELECT a, b, d FROM t WHERE b = 2")).containsExactly("1,2,null");
  }

  @Test
  void whatPostgreSQLRefusesIsRefused() {
    run("CREATE TABLE t (a int, c jsonb)");
    refused("CREATE TABLE u (a int) WITH (nosuch = 1)", "22023", "unrecognized parameter \"nosuch\"");
    refused("CREATE TABLE u (a int) WITH (fillfactor = 1)", "22023", "value 1 out of bounds for option \"fillfactor\"");
    refused("CREATE TABLE u (a int) WITH (fillfactor)", "22023", "invalid value for integer option \"fillfactor\": true");
    refused("CREATE TABLE u (a int) WITH (fillfactor = 50, fillfactor = 60)", "22023",
        "parameter \"fillfactor\" specified more than once");
    refused("CREATE TABLE u (a int) WITH (foo.fillfactor = 50)", "22023", "unrecognized parameter namespace \"foo\"");
    refused("CREATE TABLE u (a int) WITH (toast.fillfactor = 50)", "22023", "unrecognized parameter \"fillfactor\"");
    refused("CREATE TABLE u (a int) WITH (oids = true)", "0A000", "tables declared WITH OIDS are not supported");
    refused("CREATE INDEX i ON t (a) WITH (fillfactor = -5)", "22023", "value -5 out of bounds for option \"fillfactor\"");
    refused("CREATE INDEX i ON t (a) WITH (deduplicate_items = 5)", "22023",
        "invalid value for boolean option \"deduplicate_items\": 5");
    refused("CREATE INDEX i ON t USING gin (c) WITH (fillfactor = 50)", "22023", "unrecognized parameter \"fillfactor\"");
    refused("CREATE INDEX i ON t (a) INCLUDE (nope)", "42703", "column \"nope\" does not exist");
    refused("CREATE INDEX i ON t USING gin (c) INCLUDE (a)", "0A000", "access method \"gin\" does not support included columns");
    refused("CREATE INDEX i ON t USING hnsw (a) WITH (m = 'x')", "22023", "invalid value for integer option \"m\": x");
    refused("CREATE TABLE u (a int) WITH (fillfactor = '1e-200000000')", "22023", "value 1e-200000000 out of bounds");
    refused("ALTER TABLE t SET (nosuch = 80)", "22023", "unrecognized parameter \"nosuch\"");
    refused("ALTER TABLE t RESET (fillfactor = 80)", "42601", "RESET must not include values for parameters");
    refused("ALTER TABLE t ALTER a SET STATISTICS -5", "22023", "statistics target -5 is too low");
    refused("ALTER TABLE t ALTER nope SET STATISTICS 1", "42703", "column \"nope\" of relation \"t\" does not exist");
    refused("ALTER TABLE nope SET (fillfactor = 80)", "42P01", "relation \"nope\" does not exist");
  }

  private void refused(final String statement, final String sqlState, final String message) {
    final Throwable failure = catchThrowable(() -> run(statement));
    assertThat(failure).as(statement).isNotNull();
    assertThat(PostgreSQLErrors.sqlState(failure)).as(statement + ": " + failure.getMessage()).isEqualTo(sqlState);
    assertThat(failure.getMessage()).as(statement).startsWith(message);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> rows(final String query) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final var row = result.next();
        rows.add(row.getProperty("a") + "," + row.getProperty("b") + "," + row.getProperty("d"));
      }
    }
    return rows;
  }
}

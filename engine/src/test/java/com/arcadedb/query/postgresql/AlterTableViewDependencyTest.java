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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A view depends on the columns it reads and, when it groups by a primary key, on that key (fork issue #555). Every SQLSTATE
 * below is the answer of PostgreSQL 18.7 to the same statements.
 */
class AlterTableViewDependencyTest extends TestHelper {
  @BeforeEach
  void objects() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b text, c int)");
    run("CREATE VIEW v_a AS SELECT a FROM t");
    run("CREATE VIEW v_where AS SELECT id FROM t WHERE b = 'x'");
    run("CREATE VIEW v_v AS SELECT a FROM v_a");
    run("CREATE VIEW v_grp AS SELECT id, a FROM t GROUP BY id");
    run("CREATE VIEW v_grp2 AS SELECT a, count(*) FROM t GROUP BY a");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private String refusal(final String statement) {
    try {
      run(statement);
      return "no error";
    } catch (final RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause()) {
        if (cause instanceof PostgreSQLEvaluationException error)
          return error.getSqlState();
        if (cause instanceof PostgreSQLFeatureNotSupportedException)
          return "0A000";
      }
      throw e;
    }
  }

  @Test
  void dropColumnThatAViewReads() {
    assertThat(refusal("ALTER TABLE t DROP COLUMN a")).isEqualTo("2BP01");
    assertThat(refusal("ALTER TABLE t DROP COLUMN b")).isEqualTo("2BP01");
    assertThat(refusal("ALTER TABLE t DROP COLUMN c")).isEqualTo("no error");
  }

  @Test
  void viewsThroughViews() {
    run("CREATE TABLE t2 (p int, q int)");
    run("CREATE VIEW w1 AS SELECT p FROM t2");
    run("CREATE VIEW w2 AS SELECT p FROM w1");
    assertThat(refusal("ALTER TABLE t2 DROP COLUMN p")).isEqualTo("2BP01");
    assertThat(refusal("ALTER TABLE t2 DROP COLUMN q")).isEqualTo("no error");
  }

  @Test
  void alterTypeOfAColumnThatAViewReads() {
    assertThat(refusal("ALTER TABLE t ALTER COLUMN a TYPE bigint")).isEqualTo("0A000");
    // PostgreSQL refuses the same type too
    assertThat(refusal("ALTER TABLE t ALTER COLUMN b TYPE text")).isEqualTo("0A000");
    assertThat(refusal("ALTER TABLE t ALTER COLUMN c TYPE bigint")).isEqualTo("no error");
  }

  @Test
  void dropPrimaryKeyThatAViewGroupsBy() {
    assertThat(refusal("ALTER TABLE t DROP CONSTRAINT t_pkey")).isEqualTo("2BP01");
    run("CREATE TABLE u (id int PRIMARY KEY, x int)");
    run("CREATE VIEW v_grp3 AS SELECT x, count(*) FROM u GROUP BY x");
    assertThat(refusal("ALTER TABLE u DROP CONSTRAINT u_pkey")).isEqualTo("no error");
  }

  @Test
  void afterTheViewsAreDropped() {
    for (final String view : new String[] { "v_v", "v_a", "v_where", "v_grp", "v_grp2" })
      run("DROP VIEW " + view);
    assertThat(refusal("ALTER TABLE t DROP COLUMN a")).isEqualTo("no error");
    assertThat(refusal("ALTER TABLE t DROP COLUMN b")).isEqualTo("no error");
    assertThat(refusal("ALTER TABLE t DROP CONSTRAINT t_pkey")).isEqualTo("no error");
  }
}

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code MERGE ... WHEN NOT MATCHED}: an unqualified column of its condition and of its {@code INSERT} values is a column of the
 * source, also when the target has one of that name (fork issue #621). Every answer and error is that of PostgreSQL 18 (the
 * {@code postgres:18} image) for the same statements.
 */
class MergeNotMatchedColumnsTest extends TestHelper {
  private void run(final String statement) {
    database.transaction(() -> database.command("postgresql", statement).close());
  }

  private String rows() {
    final StringBuilder out = new StringBuilder();
    try (final ResultSet rows = database.query("postgresql", "SELECT a, b, c FROM mtarget ORDER BY a")) {
      while (rows.hasNext()) {
        final var row = rows.next();
        out.append(row.<Object>getProperty("a")).append('|').append(row.<Object>getProperty("b")).append('|')
            .append(row.<Object>getProperty("c")).append(';');
      }
    }
    return out.toString();
  }

  private void tables() {
    run("CREATE TABLE mtarget (a int, b text, c int)");
    run("CREATE TABLE msource (a int, b text)");
    run("INSERT INTO msource VALUES (1, 'x'), (2, 'y'), (3, 'z')");
    run("INSERT INTO mtarget VALUES (1, 'old', 9)");
  }

  private String stateOf(final String statement) {
    try {
      run(statement);
      return "00000";
    } catch (final RuntimeException e) {
      return PostgreSQLErrors.sqlState(e);
    }
  }

  @Test
  void aBareColumnOfBothIsTheColumnOfTheSource() {
    tables();
    run("MERGE INTO mtarget t USING (SELECT a, b FROM msource) AS q ON t.a = q.a WHEN MATCHED THEN UPDATE SET b = q.b"
        + " WHEN NOT MATCHED AND a = 2 THEN INSERT (a, b, c) VALUES (a + 100, upper(b) || b, length(b))");
    assertThat(rows()).isEqualTo("1|x|9;102|Yy|1;");
    run("MERGE INTO mtarget t USING msource ON t.a = msource.a WHEN NOT MATCHED THEN INSERT (a, b)"
        + " VALUES (a, CASE WHEN a > 2 THEN b ELSE 'low' END)");
    assertThat(rows()).isEqualTo("1|x|9;2|low|null;3|z|null;102|Yy|1;");
  }

  @Test
  void theValuesWithoutAColumnListReadTheSourceToo() {
    run("CREATE TABLE mtarget (a int, b text)");
    run("CREATE TABLE msource (a int, b text)");
    run("INSERT INTO msource VALUES (1, 'x'), (2, 'y')");
    run("INSERT INTO mtarget VALUES (1, 'old')");
    run("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b"
        + " WHEN NOT MATCHED THEN INSERT VALUES (a, NULL)");
    try (final ResultSet rows = database.query("postgresql", "SELECT string_agg(a || ':' || coalesce(b, '-'), ',' ORDER BY a) AS v FROM mtarget")) {
      assertThat(rows.next().<String>getProperty("v")).isEqualTo("1:x,2:-");
    }
  }

  @Test
  void whereTheTargetIsReadTheAnswerIsPostgreSQLs() {
    tables();
    // MATCHED reads both tables: a bare name of both is ambiguous
    assertThat(stateOf("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED AND a > 0 THEN DELETE")).isEqualTo("42702");
    assertThat(stateOf("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = b")).isEqualTo("42702");
    // NOT MATCHED has no target row: its alias is not there, and a column that only the target has does not exist
    assertThat(stateOf("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN NOT MATCHED THEN INSERT (a, b) VALUES (s.a, t.b)"))
        .isEqualTo("42P01");
    assertThatThrownBy(() -> run("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN NOT MATCHED THEN INSERT (a, b, c)"
        + " VALUES (a, b, c)")).hasMessageContaining("column \"c\" does not exist");
    assertThat(stateOf("MERGE INTO mtarget t USING msource s ON t.a = s.a WHEN NOT MATCHED THEN INSERT (a, b, c) VALUES (a, b, c)"))
        .isEqualTo("42703");
    assertThat(rows()).isEqualTo("1|old|9;");
  }
}

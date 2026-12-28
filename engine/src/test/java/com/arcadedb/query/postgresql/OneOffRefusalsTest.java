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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Statements that PostgreSQL 18.7 refuses and the language once accepted (fork issue #559). The SQLSTATEs and messages are those of
 * the expected files of PostgreSQL's regression tests (horology, constraints, merge, join).
 */
class OneOffRefusalsTest extends TestHelper {
  @Test
  void toTimestampRefusesAFieldThatTwoPatternsSetToDifferentValues() {
    // horology.sql:637; the message names the pattern as it is written
    assertRefused("SELECT to_timestamp('1997-11-Jan-16', 'YYYY-MM-Mon-DD')", "22007",
        "conflicting values for \"Mon\" field in formatting string");
    assertRefused("SELECT to_timestamp('1997-11-JAN-16', 'YYYY-MM-MON-DD')", "22007",
        "conflicting values for \"MON\" field in formatting string");
    run("SELECT to_timestamp('1997-11-Nov-16', 'YYYY-MM-Mon-DD')");
    run("SELECT to_timestamp('1997-01-Jan-16', 'YYYY-MM-Mon-DD')");
  }

  @Test
  void aColumnWithTwoNamesOfItsNotNullConstraintIsRefused() {
    // constraints.sql:667
    assertRefused("create table nn_fail (a serial constraint foo not null constraint bar not null)", "XX000",
        "conflicting not-null constraint names \"foo\" and \"bar\"");
    run("create table nn_same (a int constraint foo not null constraint foo not null)");
    run("create table nn_one (a int constraint foo not null not null)");
  }

  @Test
  void aWhenClauseBehindAnUnconditionalOneOfTheSameKindIsRefused() {
    // merge.sql:462
    run("create table target (tid int, balance int)");
    run("create table source (sid int, delta int)");
    assertRefused("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN MATCHED THEN DELETE"
        + " WHEN MATCHED THEN UPDATE SET balance = t.balance - s.delta", "42601",
        "unreachable WHEN clause specified after unconditional WHEN clause");
    // a conditional clause first, and clauses of other kinds, are fine
    run("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN MATCHED AND s.delta > 0 THEN DELETE"
        + " WHEN MATCHED THEN UPDATE SET balance = t.balance - s.delta WHEN NOT MATCHED THEN INSERT VALUES (s.sid, s.delta)");
  }

  @Test
  void aNotMatchedClauseCannotReadTheTarget() {
    // merge.sql:432 and 440
    run("create table target (tid int, balance int)");
    run("create table source (sid int, delta int)");
    final String message = "invalid reference to FROM-clause entry for table \"t\"";
    assertRefused("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED THEN"
        + " INSERT (tid, balance) VALUES (t.tid, s.delta)", "42P01", message);
    assertRefused("MERGE INTO target t USING source AS s ON (SELECT true) WHEN NOT MATCHED THEN"
        + " INSERT (tid, balance) VALUES (t.tid, s.delta)", "42P01", message);
    assertRefused("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED AND t.balance > 0 THEN"
        + " INSERT (tid, balance) VALUES (s.sid, s.delta)", "42P01", message);
    run("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT (tid, balance) VALUES (s.sid, s.delta)");
    run("MERGE INTO target t USING source AS s ON t.tid = s.sid WHEN MATCHED THEN UPDATE SET balance = t.balance + s.delta");
  }

  @Test
  void aLateralItemOfUpdateFromAndDeleteUsingCannotReadTheTarget() {
    // join.sql:4078 and 4085
    run("create table int4_tbl (f1 int)");
    run("create table xx1 (x1 int, x2 int)");
    final String message = "invalid reference to FROM-clause entry for table \"xx1\"";
    assertRefused("update xx1 set x2 = f1 from lateral (select * from int4_tbl where f1 = x1) ss", "42P10", message);
    assertRefused("delete from xx1 using lateral (select * from int4_tbl where f1 = x1) ss", "42P10", message);
    // a lateral item still reads the items before it in the same list
    run("update xx1 set x2 = g from int4_tbl a, lateral (select a.f1 as g) ss where x1 = f1");
    run("delete from xx1 using int4_tbl a, lateral (select a.f1 as g) ss where x1 = g");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void assertRefused(final String statement, final String sqlState, final String message) {
    assertThatThrownBy(() -> run(statement)).as(statement).satisfies(e -> {
      assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState);
      assertThat(e.getMessage()).contains(message);
    });
  }
}

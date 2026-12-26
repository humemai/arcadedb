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
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Lookups through a unique index with a {@code WHERE}, and when a statement may use one (fork issue #978). */
class PartialLookupTest extends TestHelper {
  private static final String LOOKUP = "FETCH FROM INDEX account[email] (email = key) of the index WHERE";

  @Override
  protected void beginTest() {
    run("CREATE TABLE account (id int PRIMARY KEY, email text, deleted_at timestamp, kind text)");
    run("CREATE UNIQUE INDEX account_live_email ON account (email) WHERE deleted_at IS NULL");
    run("INSERT INTO account VALUES (1, 'a', NULL, 'x'), (2, 'a', '2026-01-01', 'x'), (3, 'b', NULL, 'y'), (4, NULL, NULL, 'x')");
  }

  @Test
  void aWhereThatRepeatsTheConditionReadsTheIndex() {
    for (final String where : new String[] { "email = 'a' AND deleted_at IS NULL", "deleted_at IS NULL AND id > 0 AND 'a' = email",
        "account.email = 'a' AND \"deleted_at\" IS NULL" }) {
      assertThat(plan("SELECT id FROM account WHERE " + where)).as(where).contains(LOOKUP);
      assertThat(values("SELECT id AS v FROM account WHERE " + where)).as(where).containsExactly("1");
    }
    assertThat(plan("UPDATE account SET kind = 'z' WHERE email = 'a' AND deleted_at IS NULL")).contains(LOOKUP);
    assertThat(plan("DELETE FROM account WHERE email = 'a' AND deleted_at IS NULL")).contains(LOOKUP);
    assertThat(values("SELECT id AS v FROM account WHERE email = $1 AND deleted_at IS NULL", "b")).containsExactly("3");
    assertThat(values("SELECT id AS v FROM account WHERE email = $1 AND deleted_at IS NULL", (Object) null)).isEmpty();
  }

  @Test
  void aWhereThatDoesNotWriteTheConditionScans() {
    for (final String where : new String[] { "email = 'a'", "email = 'a' AND deleted_at IS NOT NULL",
        "email = 'a' AND (deleted_at IS NULL OR id = 2)", "email IS NULL AND deleted_at IS NULL", "deleted_at IS NULL" })
      assertThat(plan("SELECT id FROM account WHERE " + where)).as(where).doesNotContain("FETCH FROM INDEX account[email]");
    assertThat(values("SELECT id AS v FROM account WHERE email = 'a' ORDER BY id")).containsExactly("1", "2");
    // the column of the condition is one of the row around the subquery, and proves nothing about the rows inside it
    assertThat(values("SELECT (SELECT count(*) FROM account i WHERE i.email = 'a' AND o.deleted_at IS NULL) AS v FROM account o"
        + " ORDER BY o.id")).containsExactly("2", "0", "2", "2");
  }

  @Test
  void aParameterInTheConditionIsNoProof() {
    run("CREATE TABLE job (code text, state text)");
    run("CREATE UNIQUE INDEX job_open ON job (code) WHERE state = 'open'");
    run("INSERT INTO job VALUES ('a', 'open'), ('a', 'done')");
    assertThat(plan("SELECT state FROM job WHERE code = 'a' AND state = 'open'")).contains("FETCH FROM INDEX job[code]");
    assertThat(plan("SELECT state FROM job WHERE code = 'a' AND state = $1", "open")).doesNotContain("FETCH FROM INDEX");
    assertThat(values("SELECT state AS v FROM job WHERE code = 'a' AND state = $1", "done")).containsExactly("done");
  }

  @Test
  void aKeyOverTwoColumnsNeedsBoth() {
    run("CREATE TABLE m (a int, b int, gone int)");
    run("CREATE UNIQUE INDEX m_live ON m (a, b) WHERE gone IS NULL");
    run("INSERT INTO m VALUES (1, 1, NULL), (1, 2, NULL), (1, NULL, NULL), (1, 1, 5)");
    assertThat(plan("SELECT b FROM m WHERE b = 2 AND gone IS NULL AND a = 1")).contains("FETCH FROM INDEX m[a, b]");
    assertThat(values("SELECT b AS v FROM m WHERE b = 2 AND gone IS NULL AND a = 1")).containsExactly("2");
    assertThat(plan("SELECT b FROM m WHERE a = 1 AND gone IS NULL")).doesNotContain("FETCH FROM INDEX");
  }

  @Test
  void theLookupSeesWhatItsTransactionWrote() {
    final String live = "SELECT id AS v FROM account WHERE email = 'a' AND deleted_at IS NULL";
    database.begin();
    run("UPDATE account SET deleted_at = '2026-02-02' WHERE email = 'a' AND deleted_at IS NULL");
    assertThat(values(live)).isEmpty();
    run("INSERT INTO account VALUES (5, 'a', NULL, 'x')");
    assertThat(values(live)).containsExactly("5");
    run("UPDATE account SET email = 'c' WHERE email = 'a' AND deleted_at IS NULL");
    assertThat(values(live)).isEmpty();
    database.rollback();
    assertThat(values(live)).containsExactly("1");
  }

  @Test
  void anIndexThatWentAfterThePlanLeavesAScan() {
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.NONE)
        .planQuery(StatementParser.parse("SELECT id FROM account WHERE email = 'a' AND deleted_at IS NULL"));
    final TableSource source = (TableSource) plan.source();
    assertThat(source.access()).isEqualTo(TableSource.Access.INDEX);
    database.transaction(() -> assertThat(rows(source)).hasSize(1));
    run("DROP INDEX account_live_email");
    // every row: the condition of the statement, which the plan keeps above the source, takes the others out
    database.transaction(() -> assertThat(rows(source)).hasSize(4));
  }

  private static List<Object[]> rows(final TableSource source) {
    final List<Object[]> rows = new ArrayList<>();
    for (final Iterator<Object[]> each = source.open(); each.hasNext(); )
      rows.add(each.next());
    return rows;
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private String plan(final String statement, final Object... parameters) {
    try (final ResultSet result = database.command("postgresql", "EXPLAIN " + statement, parameters)) {
      return String.join("\n", result.stream().map(row -> String.valueOf(row.<Object>getProperty("QUERY PLAN"))).toList());
    }
  }

  private List<String> values(final String query, final Object... parameters) {
    try (final ResultSet result = database.query("postgresql", query, parameters)) {
      return result.stream().map(row -> String.valueOf(row.<Object>getProperty("v"))).toList();
    }
  }
}

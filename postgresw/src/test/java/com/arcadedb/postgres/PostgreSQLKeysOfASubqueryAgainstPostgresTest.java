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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows that a subquery or a {@code WITH} query names are looked up in the index (fork issue #947), on a table that is large enough for
 * it: two sessions play the same statements here and on PostgreSQL 18, also those that wait for a row which the other one changes.
 */
@Tag("slow")
class PostgreSQLKeysOfASubqueryAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE job (id int PRIMARY KEY, big bigint, state text, n int)",
      "INSERT INTO job SELECT g, g, CASE WHEN g % 2 = 0 THEN 'new' ELSE 'done' END, 0 FROM generate_series(1, 3000) g",
      "CREATE INDEX job_state ON job (state, id)", "CREATE INDEX job_big ON job (big)",
      "CREATE TABLE few (v int, w bigint)", "INSERT INTO few VALUES (5, 5), (6, 6), (6, 6), (NULL, NULL), (9000, 9000)");

  private static final String NEW = "SELECT id FROM job WHERE state = 'new' ORDER BY id LIMIT ";

  /** The session (a or b) and its statement; {@code b~} waits for what {@code a} does next. */
  private static List<String> steps() {
    final List<String> steps = new ArrayList<>();
    for (final String where : List.of("id = (SELECT 5)", "id = (SELECT v FROM few WHERE v IS NULL)", "id = (SELECT v FROM few WHERE false)",
        "id = (SELECT v FROM few)", "id = (SELECT max(w) FROM few)", "big = (SELECT min(v) FROM few)", "id = ANY (ARRAY(SELECT v FROM few))",
        "id = ANY (ARRAY(SELECT w FROM few)::int[])", "id = ANY (ARRAY(SELECT v FROM few)::bigint[])", "big = ANY (ARRAY(SELECT v FROM few))",
        "id = ANY (ARRAY(SELECT v FROM few WHERE false))", "id = ANY (ARRAY(SELECT 5000000000)::int[])", "id IN (SELECT v FROM few)")) {
      steps.add("a:SELECT id, n FROM job WHERE " + where + " ORDER BY id");
      steps.addAll(List.of("a:BEGIN", "a:UPDATE job SET n = n + 1 WHERE " + where, "a:DELETE FROM job WHERE " + where, "a:ROLLBACK"));
    }
    for (final String next : List.of("SELECT v AS id FROM few LIMIT 5", "SELECT w AS id FROM few ORDER BY w LIMIT 2", "SELECT v AS id FROM few LIMIT 0")) {
      steps.add("a:WITH next AS (" + next + ") SELECT job.id, next.id FROM job, next WHERE job.id = next.id ORDER BY 1");
      steps.addAll(List.of("a:BEGIN", "a:WITH next AS (" + next + ") UPDATE job SET n = n + 1 FROM next WHERE job.id = next.id",
          "a:SELECT id, n FROM job WHERE n > 0 ORDER BY id", "a:WITH next AS (" + next + ") DELETE FROM job USING next WHERE job.id = next.id", "a:ROLLBACK"));
    }
    // each session takes the first jobs that the other one does not have
    for (final String take : List.of("UPDATE job SET state = 'taken' WHERE id = (" + NEW + "1 FOR UPDATE SKIP LOCKED) RETURNING id",
        "UPDATE job SET state = 'taken' WHERE id = ANY (ARRAY(" + NEW + "1 FOR UPDATE SKIP LOCKED)) RETURNING id",
        "WITH next AS (" + NEW + "1 FOR UPDATE SKIP LOCKED) UPDATE job SET state = 'taken' FROM next WHERE job.id = next.id RETURNING job.id",
        "DELETE FROM job WHERE id = (" + NEW + "1 FOR UPDATE SKIP LOCKED) RETURNING id"))
      steps.addAll(List.of("a:BEGIN", "a:" + take, "b:BEGIN", "b:" + take, "a:" + take, "b:COMMIT", "a:ROLLBACK", "a:" + take));
    // the row that the values name is changed, gets another key, or is deleted while the statement waits for it
    for (final String change : List.of("UPDATE job SET n = 10 WHERE id = 101", "UPDATE job SET id = 9101 WHERE id = 101", "DELETE FROM job WHERE id = 101"))
      for (final String write : List.of("UPDATE job SET n = n + 1 WHERE id = (SELECT 101) RETURNING id, n",
          "UPDATE job SET n = n + 1 WHERE id = ANY (ARRAY(SELECT 101)) RETURNING id, n",
          "WITH next AS (SELECT 101 AS id LIMIT 1) UPDATE job SET n = n + 1 FROM next WHERE job.id = next.id RETURNING job.id, n",
          "DELETE FROM job WHERE id = (SELECT 101) RETURNING id, n"))
        steps.addAll(List.of("a:BEGIN", "a:" + change, "b~" + write, "a:COMMIT", "a:SELECT id, n FROM job WHERE id IN (101, 9101) ORDER BY id",
            "a:DELETE FROM job WHERE id IN (101, 9101)", "a:INSERT INTO job VALUES (101, 101, 'done', 0)"));
    return steps;
  }

  @Test
  void everyStepAnswersAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> assertThat(play(arcade)).containsExactlyElementsOf(play(postgres)));
  }

  private static List<String> play(final Side side) throws Exception {
    final List<String> answers = new ArrayList<>();
    try (final Connection a = side.connect(false); final Connection b = side.connect(false)) {
      for (final String table : List.of("job", "few"))
        answer(a, "DROP TABLE IF EXISTS " + table);
      for (final String statement : SETUP)
        assertThat(answer(a, statement)).as(statement).doesNotStartWith("error");
      CompletableFuture<String> waits = null;
      for (final String step : steps()) {
        final String sql = step.substring(2);
        if (step.startsWith("b~")) {
          waits = CompletableFuture.supplyAsync(() -> answerOf(b, sql));
          // the statement comes to the locked row before the other session goes on
          Thread.sleep(300);
          assertThat(waits).as(sql).isNotDone();
          continue;
        }
        answers.add(step + " -> " + answer(step.startsWith("a:") ? a : b, sql));
        if (waits != null) {
          answers.add("waited -> " + waits.get());
          waits = null;
        }
      }
    }
    return answers;
  }

  private static String answerOf(final Connection session, final String sql) {
    try {
      return answer(session, sql);
    } catch (final Exception e) {
      throw new IllegalStateException(sql, e);
    }
  }
}

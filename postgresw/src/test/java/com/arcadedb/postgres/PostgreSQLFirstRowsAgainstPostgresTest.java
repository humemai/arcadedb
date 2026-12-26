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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The first rows of {@code WHERE state = 'new' ORDER BY id LIMIT n} come from the index in its order (fork issue #957): two sessions play
 * the same statements here and on PostgreSQL 18, with rows that a transaction changed itself, that the other one changed, and that it locks.
 */
@Tag("slow")
class PostgreSQLFirstRowsAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE job (id int PRIMARY KEY, state text, seq bigint NOT NULL, small smallint NOT NULL, opt int, title text NOT NULL, n int)",
      "INSERT INTO job SELECT 3001 - g, CASE WHEN g % 2 = 0 THEN 'new' ELSE 'done' END, g / 20, g % 7, CASE WHEN g % 3 > 0 THEN g END, "
          + "'t' || (g + 10000), g % 100 FROM generate_series(1, 3000) g",
      "CREATE INDEX job_id ON job (state, id)", "CREATE INDEX job_seq ON job (state, seq, id)", "CREATE INDEX job_opt ON job (state, opt)",
      "CREATE INDEX job_title ON job (state, title)", "CREATE INDEX job_small ON job (small, id)");

  private static final List<String> READS = List.of("state = 'new' ORDER BY id LIMIT 3", "state = 'new' ORDER BY id ASC NULLS FIRST LIMIT 3",
      "state = 'new' ORDER BY id LIMIT 3 OFFSET 4", "state = 'new' ORDER BY id LIMIT 3 OFFSET 1499", "state = 'new' ORDER BY id LIMIT 0",
      "state = 'new' ORDER BY id OFFSET 1498", "state = 'new' ORDER BY id LIMIT NULL OFFSET 1498",
      "state = 'new' ORDER BY state, id LIMIT 2", "state = 'none' ORDER BY id LIMIT 2", "state = NULL ORDER BY id LIMIT 2",
      "state = 'new' AND n = 98 ORDER BY id LIMIT 2", "state = 'new' AND n = 98 AND seq + 0 < 5 ORDER BY id LIMIT 3",
      "state = 'new' AND n = 99 ORDER BY id LIMIT 1", "state = 'new' AND id > 500 ORDER BY id LIMIT 2",
      "state = 'new' AND id >= 500 AND id < 505 ORDER BY id LIMIT 5", "state = 'new' ORDER BY seq, id LIMIT 15",
      "state = 'new' AND seq > 10 ORDER BY seq, id LIMIT 2 OFFSET 9", "small = 3 ORDER BY id LIMIT 3", "state = 'new' ORDER BY opt, id LIMIT 3",
      "state = 'new' ORDER BY opt NULLS FIRST, id LIMIT 3", "state = 'new' ORDER BY opt, id LIMIT 3 OFFSET 998", "state = 'new' ORDER BY id DESC LIMIT 2",
      "state = 'new' ORDER BY title LIMIT 2",
      "state = 'new' AND n > (SELECT 97) ORDER BY id LIMIT 2", "state = 'new' AND 10 / (id - 2990) < 0 ORDER BY id LIMIT 2");

  private static final String NEW = "SELECT id FROM job WHERE state = 'new' ORDER BY id LIMIT ";

  /** The session (a or b) and its statement. */
  private static List<String> steps() {
    final List<String> steps = new ArrayList<>();
    steps.add("a:" + NEW + "-1");
    reads(steps, "a:");
    // the rows that the transaction changed itself, and what another one sees of them
    steps.addAll(List.of("a:BEGIN",
        "a:INSERT INTO job VALUES (-5, 'new', 0, 3, NULL, 'a', 98), (5000, 'new', 0, 3, 0, 'z', 98), (-7, 'done', 0, 3, 0, 'b', 98)",
        "a:DELETE FROM job WHERE id = 3", "a:UPDATE job SET state = 'done' WHERE id = 5", "a:UPDATE job SET state = 'new' WHERE id = 6",
        "a:UPDATE job SET id = -6 WHERE id = 7", "a:UPDATE job SET seq = 0 WHERE id = 9", "a:UPDATE job SET opt = -1 WHERE id = 11"));
    reads(steps, "a:");
    steps.add("b:" + NEW + "5");
    steps.add("a:ROLLBACK");
    reads(steps, "a:");
    // the other session commits between two reads of one transaction
    for (final String begin : List.of("BEGIN", "BEGIN ISOLATION LEVEL REPEATABLE READ"))
      steps.addAll(List.of("a:" + begin, "a:" + NEW + "4", "b:UPDATE job SET id = -1 WHERE id = 5", "b:DELETE FROM job WHERE id = 3", "a:" + NEW + "4",
          "b:INSERT INTO job VALUES (3, 'done', 0, 0, 0, 'x', 0), (4000, 'new', 0, 0, 0, 'x', 0)", "a:" + NEW + "4", "a:COMMIT", "a:" + NEW + "4",
          "b:DELETE FROM job WHERE id IN (3, 4000)", "b:UPDATE job SET id = 5 WHERE id = -1", "b:INSERT INTO job VALUES (3, 'new', 0, 0, 0, 'x', 0)"));
    final String taken = "SELECT id FROM job WHERE state = 'taken' ORDER BY id";
    // each session takes the first jobs that the other one does not have
    for (final int count : new int[] { 1, 3 })
      for (final String take : List.of(NEW + count + " FOR UPDATE SKIP LOCKED", NEW + count + " OFFSET 1 FOR UPDATE SKIP LOCKED",
          "UPDATE job SET state = 'taken' WHERE id = ANY (ARRAY(" + NEW + count + " FOR UPDATE SKIP LOCKED))"))
        steps.addAll(List.of("a:BEGIN", "a:" + take, "b:BEGIN", "b:" + take, "a:" + take, "b:" + take, "a:" + taken, "b:" + taken, "b:COMMIT",
            "a:ROLLBACK", "a:" + NEW + count));
    return steps;
  }

  private static void reads(final List<String> steps, final String session) {
    for (final String read : READS)
      steps.add(session + "SELECT id, seq, opt, n FROM job WHERE " + read);
  }

  @Test
  void everyStepAnswersAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> assertThat(play(arcade)).containsExactlyElementsOf(play(postgres)));
  }

  private static List<String> play(final Side side) throws Exception {
    final List<String> answers = new ArrayList<>();
    try (final Connection a = side.connect(false); final Connection b = side.connect(false)) {
      answer(a, "DROP TABLE IF EXISTS job");
      for (final String statement : SETUP)
        assertThat(answer(a, statement)).as(statement).doesNotStartWith("error");
      for (final String step : steps())
        answers.add(step + " -> " + answer(step.startsWith("a:") ? a : b, step.substring(2)));
    }
    return answers;
  }
}

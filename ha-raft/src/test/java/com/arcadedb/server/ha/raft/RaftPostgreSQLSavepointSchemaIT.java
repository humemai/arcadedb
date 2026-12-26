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
package com.arcadedb.server.ha.raft;

import com.arcadedb.database.Database;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A block of the postgresql language that takes a schema change back to a savepoint and commits (fork issue #968): a follower has the
 * tables, columns, and rows that the block kept and none that it took back, also after a restart.
 */
class RaftPostgreSQLSavepointSchemaIT extends BaseRaftHATest {

  @Override
  protected boolean persistentRaftStorage() {
    return true;
  }

  @Test
  void aFollowerHasWhatTheBlockKept() {
    final int leaderIndex = findLeaderIndex();
    assertThat(leaderIndex).isGreaterThanOrEqualTo(0);
    final Database leader = getServerDatabase(leaderIndex, getDatabaseName());
    run(leader, "CREATE TABLE t (id int PRIMARY KEY)");
    run(leader, "INSERT INTO t VALUES (1)");
    run(leader, "CREATE TABLE u (id int PRIMARY KEY)");

    leader.begin();
    // a row written before the savepoint, in a table whose schema the block leaves as it is: the other case is refused
    run(leader, "INSERT INTO u VALUES (1)");
    run(leader, "SAVEPOINT a");
    run(leader, "ALTER TABLE t ADD COLUMN gone text");
    run(leader, "CREATE TABLE taken (id int PRIMARY KEY)");
    run(leader, "INSERT INTO t (id, gone) VALUES (3, 'x')");
    run(leader, "ROLLBACK TO a");
    run(leader, "ALTER TABLE t ADD COLUMN kept text");
    run(leader, "CREATE TABLE made (id int PRIMARY KEY)");
    run(leader, "INSERT INTO t (id, kept) VALUES (4, 'y')");
    run(leader, "INSERT INTO made VALUES (1)");
    leader.commit();
    assertKeptOnEveryNode();

    restartServer((leaderIndex + 1) % getServerCount());
    assertKeptOnEveryNode();
  }

  private void assertKeptOnEveryNode() {
    assertClusterConsistency();
    for (int i = 0; i < getServerCount(); i++) {
      final Database database = getServerDatabase(i, getDatabaseName());
      assertThat(database.getSchema().existsType("taken")).as("server %d", i).isFalse();
      assertThat(database.getSchema().existsType("made")).as("server %d", i).isTrue();
      assertThat(database.getSchema().getType("t").existsProperty("gone")).as("server %d", i).isFalse();
      assertThat(database.getSchema().getType("t").existsProperty("kept")).as("server %d", i).isTrue();
      assertThat(database.countType("made", false)).as("server %d", i).isEqualTo(1);
      final List<String> rows = new ArrayList<>();
      try (final ResultSet result = database.query("postgresql", "SELECT id, kept FROM t ORDER BY id")) {
        while (result.hasNext()) {
          final Result row = result.next();
          rows.add(row.<Object>getProperty("id") + " " + row.<Object>getProperty("kept"));
        }
      }
      assertThat(rows).as("server %d", i).containsExactly("1 null", "4 y");
      assertThat(database.countType("u", false)).as("server %d", i).isEqualTo(1);
    }
  }

  private static void run(final Database database, final String statement) {
    database.command("postgresql", statement).close();
  }
}

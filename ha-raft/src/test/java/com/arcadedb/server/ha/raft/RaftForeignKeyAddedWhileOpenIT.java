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
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.schema.ForeignKey;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A foreign key is added on the leader while a transaction that wrote to the referring table is open, on the leader or on a follower
 * (fork issue #1017). The transaction knows nothing of the key, so its commit is a conflict on either node.
 */
class RaftForeignKeyAddedWhileOpenIT extends BaseRaftHATest {

  @Test
  void theCommitIsAConflictOnEveryNode() throws Exception {
    final int leaderIndex = findLeaderIndex();
    assertThat(leaderIndex).isGreaterThanOrEqualTo(0);
    final Database leader = getServerDatabase(leaderIndex, getDatabaseName());
    for (final String each : List.of("CREATE TABLE p (id int PRIMARY KEY)", "CREATE TABLE c (id int PRIMARY KEY, p_id int)",
        "CREATE INDEX ON c (p_id)"))
      run(leader, each);
    assertClusterConsistency();

    for (final int index : new int[] { leaderIndex, (leaderIndex + 1) % getServerCount() }) {
      final Database node = getServerDatabase(index, getDatabaseName());
      final String name = "fk" + index;
      node.begin();
      node.newVertex("c").set("id", 1, "p_id", 7).save();
      CompletableFuture.runAsync(() -> run(leader, "ALTER TABLE c ADD CONSTRAINT " + name + " FOREIGN KEY (p_id) REFERENCES p"))
          .get(60, TimeUnit.SECONDS);
      await().atMost(60, TimeUnit.SECONDS).until(() -> keysOf(node).contains(name));
      assertThatThrownBy(node::commit).as("server %d", index).isInstanceOf(ConcurrentModificationException.class)
          .hasMessageContaining("was added or changed while this transaction");
      assertThat(node.isTransactionActive()).as("server %d", index).isFalse();
      run(leader, "ALTER TABLE c DROP CONSTRAINT " + name);
      // the transaction of the next round has to begin without a key, on its own node
      for (int i = 0; i < getServerCount(); i++) {
        final Database each = getServerDatabase(i, getDatabaseName());
        await().atMost(60, TimeUnit.SECONDS).until(() -> !keysOf(each).contains(name));
      }
    }
    assertClusterConsistency();
    for (int i = 0; i < getServerCount(); i++)
      assertThat(getServerDatabase(i, getDatabaseName()).countType("c", false)).as("server %d", i).isZero();
  }

  private static String keysOf(final Database database) {
    return String.valueOf(database.getSchema().getType("c").getCustomValue(ForeignKey.CUSTOM_KEY));
  }

  private static void run(final Database database, final String statement) {
    database.command("postgresql", statement).close();
  }
}

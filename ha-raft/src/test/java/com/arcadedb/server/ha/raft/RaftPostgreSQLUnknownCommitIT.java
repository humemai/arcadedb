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
import com.arcadedb.exception.TransactionOutcomeUnknownException;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A schema change of the postgresql language whose commit lost its reply, with the leader changing before it is settled (fork issue
 * #899): the column stays when the entry was sent after all, and goes when it was never sent.
 */
@Tag("slow")
class RaftPostgreSQLUnknownCommitIT extends BaseRaftHATest {

  @Override
  protected int getServerCount() {
    return 3;
  }

  @AfterEach
  void clearHooks() {
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = null;
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = null;
  }

  @Test
  void aCommitThatWasSentKeepsItsColumn() {
    final int origin = findLeaderIndex();
    final Database database = prepare(origin);
    // the first entry is the record that tells the outcome, the second one is the commit
    final AtomicInteger entries = new AtomicInteger();
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = entry -> entries.incrementAndGet() == 2;

    commitAndSettleAcrossLeaderChanges(origin, database);

    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();
    assertThat(database.countType("t", false)).isEqualTo(2);
  }

  @Test
  void aCommitThatWasNeverSentTakesItsColumnBack() {
    final int origin = findLeaderIndex();
    final Database database = prepare(origin);
    final AtomicInteger commits = new AtomicInteger();
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = name -> {
      if (commits.incrementAndGet() == 2)
        throw new ReplicationDispatchedTimeoutException("TEST: the entry is lost");
    };

    commitAndSettleAcrossLeaderChanges(origin, database);

    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
    assertThat(database.countType("t", false)).isEqualTo(1);
  }

  private Database prepare(final int origin) {
    final Database database = getServerDatabase(origin, getDatabaseName());
    sql(database, "CREATE TABLE t (id integer)");
    // one such commit ahead, so that the type of the records is there and the next one sends two entries
    database.begin();
    sql(database, "ALTER TABLE t ADD COLUMN first text");
    sql(database, "INSERT INTO t (id) VALUES (1)");
    database.commit();
    return database;
  }

  private void commitAndSettleAcrossLeaderChanges(final int origin, final Database database) {
    database.begin();
    sql(database, "ALTER TABLE t ADD COLUMN s text");
    sql(database, "INSERT INTO t (id, s) VALUES (2, 'x')");
    assertThatThrownBy(database::commit).isInstanceOf(TransactionOutcomeUnknownException.class);
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = null;
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = null;

    assertThat(getRaftPlugin(origin).getRaftHAServer().transferLeadership(15_000)).isTrue();
    // asked while another node leads
    sql(database, "SELECT 1");
    final int leader = findLeaderIndex();
    getRaftPlugin(leader).getRaftHAServer().transferLeadership(peerIdForIndex(origin), 15_000);

    Awaitility.await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
      sql(database, "SELECT 1");
      assertThat(database.countType("_postgresql_commits", false)).isZero();
    });
    waitForReplicationIsCompleted(origin);
  }

  private static void sql(final Database database, final String statement) {
    database.command("postgresql", statement).close();
  }
}

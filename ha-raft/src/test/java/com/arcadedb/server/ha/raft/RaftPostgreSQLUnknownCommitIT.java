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

import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.engine.Bucket;
import com.arcadedb.exception.TransactionOutcomeUnknownException;
import com.arcadedb.server.ArcadeDBServer;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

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

  @Override
  protected boolean persistentRaftStorage() {
    return true;
  }

  @Override
  protected void onServerConfiguration(final ContextConfiguration config) {
    super.onServerConfiguration(config);
    // the checks for idle databases are driven by the test
    config.setValue(GlobalConfiguration.SERVER_DATABASE_IDLE_CHECK_INTERVAL, TimeUnit.HOURS.toMillis(1));
    config.setValue(GlobalConfiguration.SERVER_QUERY_WARM_UP, false);
  }

  @AfterEach
  void clearHooks() {
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = null;
    RaftReplicatedDatabase.TEST_POST_REPLICATION_HOOK = null;
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = null;
  }

  @Test
  void aCommitThatWasSentKeepsItsColumn() {
    final int origin = findLeaderIndex();
    final Database database = prepare(origin);
    final AtomicBoolean lost = new AtomicBoolean();
    commitAndSettleAcrossLeaderChanges(origin, database, () -> loseTheReplyOfTheRows(database, lost));
    assertThat(lost).isTrue();

    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();
    // the table that the transaction dropped is gone, and not only hidden
    assertThat(database.getSchema().getTypes()).extracting(type -> type.getName())
        .noneMatch(name -> name.equals("gone") || name.startsWith("_postgresql_dropped_") && !name.endsWith("marks"));
    assertThat(database.countType("t", false)).isEqualTo(2);
  }

  @Test
  void aCommitThatWasNeverSentTakesItsSchemaBack() {
    final int origin = findLeaderIndex();
    final Database database = prepare(origin);
    final AtomicInteger commits = new AtomicInteger();
    commitAndSettleAcrossLeaderChanges(origin, database, () -> RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = name -> {
      if (commits.incrementAndGet() == 2)
        throw new ReplicationDispatchedTimeoutException("TEST: the entry is lost");
    });

    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
    assertThat(database.getSchema().existsType("gone")).isTrue();
    assertThat(database.countType("t", false)).isEqualTo(1);
  }

  @Test
  void aDatabaseWithACommitToSettleIsNotClosedForIdleness() throws Exception {
    final int origin = findLeaderIndex();
    final Database database = prepare(origin);
    final AtomicInteger commits = new AtomicInteger();
    database.begin();
    sql(database, "ALTER TABLE t ADD COLUMN s text");
    sql(database, "INSERT INTO t (id, s) VALUES (2, 'x')");
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = name -> {
      if (commits.incrementAndGet() == 2)
        throw new ReplicationDispatchedTimeoutException("TEST: the entry is lost");
    };
    assertThatThrownBy(database::commit).isInstanceOf(TransactionOutcomeUnknownException.class);
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = null;
    waitForReplicationIsCompleted(origin);

    assertThat(closeIdle(origin)).as("closed before the outcome is asked").isFalse();

    sql(database, "SELECT 1");
    waitForReplicationIsCompleted(origin);
    assertThat(closeIdle(origin)).as("closed once it is settled").isTrue();
  }

  /** Several checks a little apart: work of the background between two of them delays the close. */
  private boolean closeIdle(final int serverIndex) throws InterruptedException {
    final ArcadeDBServer server = getServer(serverIndex);
    server.getConfiguration().setValue(GlobalConfiguration.SERVER_DATABASE_IDLE_TIMEOUT, 1L);
    try {
      for (int attempt = 0; attempt < 40 && server.existsDatabase(getDatabaseName()); attempt++) {
        server.getDatabaseIdleCloser().check();
        Thread.sleep(50);
      }
    } finally {
      server.getConfiguration().setValue(GlobalConfiguration.SERVER_DATABASE_IDLE_TIMEOUT, 0L);
    }
    return !server.existsDatabase(getDatabaseName());
  }

  /**
   * Loses the reply of the commit that writes the rows of {@code t}, after the cluster has applied it. A COMMIT sends other entries as
   * well, such as a name that is new to the dictionary, so it is told by what it writes. Not by giving up on the entry while it is on
   * its way: the leader refuses such an entry when the schema has changed since the transaction began.
   */
  private static void loseTheReplyOfTheRows(final Database database, final AtomicBoolean lost) {
    final Set<Integer> rows = database.getSchema().getType("t").getBuckets(false).stream().map(Bucket::getFileId)
        .collect(Collectors.toSet());
    final AtomicBoolean sending = new AtomicBoolean();
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = entry -> {
      final RaftLogEntryCodec.DecodedEntry decoded = RaftLogEntryCodec.decode(ByteString.copyFrom(entry));
      if (decoded.type() == RaftLogEntryType.TX_ENTRY && !Collections.disjoint(decoded.bucketRecordDelta().keySet(), rows))
        sending.set(true);
      return false;
    };
    RaftReplicatedDatabase.TEST_POST_REPLICATION_HOOK = name -> {
      if (sending.compareAndSet(true, false)) {
        lost.set(true);
        // as the commit does itself when it gives up on an entry: the transaction of this thread ends, its locks with it
        ((DatabaseInternal) database).getTransaction().rollback();
        throw new ReplicationDispatchedTimeoutException("TEST: the reply is lost");
      }
    };
  }

  private Database prepare(final int origin) {
    final Database database = getServerDatabase(origin, getDatabaseName());
    sql(database, "CREATE TABLE t (id integer)");
    sql(database, "CREATE TABLE gone (id integer)");
    // one such commit ahead, so that the type of the records is there and the next one sends two entries
    database.begin();
    sql(database, "ALTER TABLE t ADD COLUMN first text");
    sql(database, "INSERT INTO t (id) VALUES (1)");
    // a first DROP TABLE in a commit adds names to the dictionary, each in an entry of its own
    sql(database, "CREATE TABLE early (id integer)");
    sql(database, "DROP TABLE early");
    database.commit();
    return database;
  }

  private void commitAndSettleAcrossLeaderChanges(final int origin, final Database database, final Runnable loseTheReply) {
    database.begin();
    sql(database, "ALTER TABLE t ADD COLUMN s text");
    sql(database, "INSERT INTO t (id, s) VALUES (2, 'x')");
    sql(database, "DROP TABLE gone");
    // only now: the statements above replicate entries of their own
    loseTheReply.run();
    assertThatThrownBy(database::commit).isInstanceOf(TransactionOutcomeUnknownException.class);
    RaftGroupCommitter.TEST_FORCE_DISPATCHED_TIMEOUT = null;
    RaftReplicatedDatabase.TEST_POST_REPLICATION_HOOK = null;
    RaftReplicatedDatabase.TEST_PRE_DISPATCH_HOOK = null;

    assertThat(getRaftPlugin(origin).getRaftHAServer().transferLeadership(15_000)).isTrue();
    // asked while another node leads
    sql(database, "SELECT 1");
    final int leader = findLeaderIndex();
    getRaftPlugin(leader).getRaftHAServer().transferLeadership(peerIdForIndex(origin), 15_000);

    Awaitility.await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
      sql(database, "SELECT 1");
      // the record is the last thing to go; there is none without the change, and then the schema is wrong below
      assertThat(database.getSchema().existsType("_postgresql_commits") ? database.countType("_postgresql_commits", false) : 0)
          .isZero();
    });
    waitForReplicationIsCompleted(origin);
  }

  private static void sql(final Database database, final String statement) {
    database.command("postgresql", statement).close();
  }
}

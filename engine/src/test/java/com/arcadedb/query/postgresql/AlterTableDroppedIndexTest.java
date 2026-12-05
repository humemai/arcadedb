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
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A statement that fails in a transaction after it dropped an index and before it changed a row (fork issue #397): the index is built
 * again at once, inside the transaction. Whether the transaction then rolls back or commits, the index holds an entry for every row and
 * still keeps the key unique.
 */
class AlterTableDroppedIndexTest extends TestHelper {

  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id int PRIMARY KEY, u text UNIQUE, v int)");
    for (int id = 1; id <= 5; id++)
      run("INSERT INTO t VALUES (" + id + ", 'u" + id + "', " + id + ")");
  }

  @Test
  void theIndexHoldsItsEntriesAfterTheTransactionRollsBack() {
    failAfterDroppingTheKey();
    database.rollback();
    assertTheIndexIsWhole();
  }

  @Test
  void theIndexHoldsItsEntriesAfterTheTransactionCommits() {
    failAfterDroppingTheKey();
    database.commit();
    assertTheIndexIsWhole();
  }

  @Test
  void theIndexHoldsItsEntriesAfterTheNextStatementInTheSameTransaction() {
    failAfterDroppingTheKey();
    // the failed statement left the transaction open: a later statement of it sees the key and the rows
    assertThat(count("SELECT count(*) AS n FROM t WHERE u = 'u3'")).isEqualTo(1);
    assertThatThrownBy(() -> run("INSERT INTO t VALUES (90, 'u3', 0)")).hasMessageContaining("t_u_key");
    database.rollback();
    assertTheIndexIsWhole();
  }

  /** The statement drops the key of u, then fails on a column that does not exist, in a transaction that goes on. */
  private void failAfterDroppingTheKey() {
    database.begin();
    assertThatThrownBy(() -> run("ALTER TABLE t DROP CONSTRAINT t_u_key, ALTER COLUMN nope SET NOT NULL")).isNotNull();
    assertThat(database.isTransactionActive()).isTrue();
  }

  private void assertTheIndexIsWhole() {
    final List<TypeIndex> onU = database.getSchema().getType("t").getAllIndexes(true).stream()
        .filter(index -> index.getPropertyNames().equals(List.of("u"))).toList();
    assertThat(onU).as("the unique index over u").hasSize(1);
    assertThat(onU.get(0).isUnique()).isTrue();
    assertThat(onU.get(0).countEntries()).as("one entry for each of the 5 rows").isEqualTo(5);
    for (int id = 1; id <= 5; id++)
      assertThat(onU.get(0).get(new Object[] { "u" + id }).hasNext()).as("the entry of u" + id).isTrue();
    assertThat(count("SELECT count(*) AS n FROM t")).isEqualTo(5);
    assertThat(count("SELECT id AS n FROM t WHERE u = 'u4'")).isEqualTo(4);
    // the key is still enforced: the same value twice is refused, and nothing was written
    assertThatThrownBy(() -> run("INSERT INTO t VALUES (99, 'u2', 0)")).hasMessageContaining("t_u_key");
    assertThat(count("SELECT count(*) AS n FROM t")).isEqualTo(5);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long count(final String query) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      return rows.next().<Number>getProperty("n").longValue();
    }
  }
}

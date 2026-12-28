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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pgjdbc prepares its COMMIT on the first {@code commit()} of a connection. When that one ends a failed block, which
 * PostgreSQL answers with ROLLBACK, the later ones run the same prepared statement and have to commit. The tests of the
 * protocol itself are in {@link PostgresAbortedTransactionIT}.
 */
class PostgreSQLCommitAfterFailedBlockTest extends PostgreSQLSideBySideTestBase {
  @ParameterizedTest
  @ValueSource(strings = { "", "?prepareThreshold=1" })
  void commitsAfterAFailedFirstBlockAreKept(final String parameters) throws Exception {
    try (final Connection writer = arcade(parameters); final Connection reader = arcade("")) {
      run(writer, "CREATE TABLE kept (id int PRIMARY KEY)");
      writer.setAutoCommit(false);
      assertThat(state(writer, "INSERT INTO kept VALUES (7), (7)")).isEqualTo("23505");
      writer.commit();
      for (int id = 1; id <= 6; id++) {
        run(writer, "INSERT INTO kept VALUES (" + id + ")");
        writer.commit();
        assertThat(answer(reader, "SELECT count(*) FROM kept", false)).as("rows after commit() number " + id).contains(" " + id + "|");
      }
      run(writer, "INSERT INTO kept VALUES (7)");
      writer.rollback();
      assertThat(answer(reader, "SELECT count(*) FROM kept", false)).contains(" 6|");
    }
  }
}

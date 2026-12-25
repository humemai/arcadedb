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
package com.arcadedb.e2e.pgparity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reads of the harness that open a sequence (fork issue #673): a sequence of another schema, which a second session is
 * dropping, is no concern of the sequences of a table or of {@code public}. The old reads went through {@code pg_sequences}, which
 * opens every sequence of the database; they waited for the lock of the dropping session and then failed with
 * {@code could not open relation with OID}.
 */
class RegressDatabaseIT {
  @Test
  void theCountersOfATableAndTheSequencesOfPublicDoNotOpenASequenceOfAnotherSchema() throws Exception {
    try (final RegressServer server = RegressServer.start(null, 0)) {
      final RegressDatabase database = server.freshDatabase();
      for (final String sql : List.of("CREATE SCHEMA other", "CREATE SEQUENCE other.busy_seq", "CREATE SEQUENCE shown_seq",
          "SELECT nextval('shown_seq')", "CREATE TABLE counted (id serial)", "INSERT INTO counted DEFAULT VALUES")) {
        assertThat(database.execute(sql, null, null).answer().failed()).as(sql).isFalse();
        database.changesAfter(sql);
      }
      final RegressDatabase.Table table = database.tables().get("counted");
      final RegressWire other = server.anotherSession();
      try {
        other.query("BEGIN", (Supplier<String>) null);
        // the lock of the drop is held until the end of this transaction
        assertThat(other.query("DROP SEQUENCE other.busy_seq", (Supplier<String>) null).failed()).isFalse();

        final CompletableFuture<List<String[]>> counters = CompletableFuture.supplyAsync(() -> database.counters(table));
        final List<String[]> counted = counters.get(20, TimeUnit.SECONDS);
        final List<String[]> shown = CompletableFuture.supplyAsync(database::sequenceValues).get(20, TimeUnit.SECONDS);

        assertThat(counted).hasSize(1);
        assertThat(counted.get(0)[0]).isEqualTo("id");
        assertThat(counted.get(0)[2]).isEqualTo("1");
        assertThat(shown.stream().map(row -> row[0] + "=" + row[1]).toList()).contains("shown_seq=1");
      } finally {
        other.query("ROLLBACK", (Supplier<String>) null);
        other.close();
      }
    }
  }
}

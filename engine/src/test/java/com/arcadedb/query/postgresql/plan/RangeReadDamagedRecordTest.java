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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.Binary;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.engine.MutablePage;
import com.arcadedb.engine.PageId;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static com.arcadedb.database.Binary.INT_SERIALIZED_SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A damaged record in a range fails the statement, as the lookup of it does: the bucket's iterator skips it, and an answer without its
 * row would be silently short (fork issue #696).
 */
class RangeReadDamagedRecordTest extends TestHelper {
  private static final int SLOT         = 8;
  /** Where the slot table of a bucket page starts, after the count of records ({@code LocalBucket.PAGE_RECORD_TABLE_OFFSET}). */
  private static final int TABLE_OFFSET = Binary.SHORT_SERIALIZED_SIZE;

  @Override
  protected boolean isCheckingDatabaseIntegrity() {
    // the test damages a page on purpose
    return false;
  }

  @Test
  void aDamagedRecordInTheRangeFailsTheStatement() {
    final LocalBucket bucket = createWithADamagedRecord(2_000);
    final Throwable ofLookup = errorOfTheLookup(bucket);
    for (final String limit : new String[] { "", " LIMIT 20" })
      assertFailsAsTheLookup("SELECT k, s FROM t WHERE k < 300" + limit, ofLookup);
    // a statement that stops before the damaged record does not meet it, as with lookups
    assertThat(read("SELECT k, s FROM t WHERE k < 300 LIMIT 3")).isEqualTo(3);
  }

  /** The workers leave the address to the thread of the statement (fork issue #791). */
  @Test
  void aDamagedRecordInARangeThatTheWorkersReadFailsTheStatement() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    final LocalBucket bucket = createWithADamagedRecord(20_000);
    final Throwable ofLookup = errorOfTheLookup(bucket);
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final String text : new String[] { "SELECT k, s FROM t WHERE k < 1000", "SELECT s, count(*) FROM t WHERE k < 1000 GROUP BY s" }) {
      final long before = engine.parallelScans();
      assertFailsAsTheLookup(text, ofLookup);
      assertThat(engine.parallelScans()).as(text).isGreaterThan(before);
    }
    assertThat(read("SELECT k, s FROM t WHERE k < 1000 LIMIT 3")).isEqualTo(3);
  }

  private void assertFailsAsTheLookup(final String text, final Throwable ofLookup) {
    final Throwable ofStatement = catchThrowable(() -> read(text));
    assertThat(ofStatement).as(text).isNotNull();
    assertThat(rootOf(ofStatement)).hasSameClassAs(rootOf(ofLookup));
  }

  private Throwable errorOfTheLookup(final LocalBucket bucket) {
    final Throwable ofLookup = catchThrowable(
        () -> database.transaction(() -> database.lookupByRID(new RID(bucket.getFileId(), SLOT), true)));
    assertThat(ofLookup).isNotNull();
    return ofLookup;
  }

  /** Table {@code t}, in one bucket, with {@code k} the slots of its first page: that of one record points nowhere. */
  private LocalBucket createWithADamagedRecord(final int rows) {
    database.transaction(() -> {
      database.command("sql", "CREATE DOCUMENT TYPE t BUCKETS 1");
      database.command("sql", "CREATE PROPERTY t.k INTEGER");
      database.command("sql", "CREATE PROPERTY t.s STRING");
      database.command("sql", "CREATE INDEX ON t (k) NOTUNIQUE");
    });
    database.transaction(() -> {
      for (int k = 0; k < rows; k++)
        database.newDocument("t").set("k", k).set("s", "v" + k).save();
    });
    final LocalBucket bucket = (LocalBucket) database.getSchema().getType("t").getBuckets(false).getFirst();
    database.transaction(() -> {
      try {
        final MutablePage page = ((DatabaseInternal) database).getTransaction()
            .getPageToModify(new PageId((DatabaseInternal) database, bucket.getFileId(), 0), bucket.getPageSize(), false);
        // the slot of one record points past the end of its page
        page.writeUnsignedInt(TABLE_OFFSET + SLOT * INT_SERIALIZED_SIZE, (long) bucket.getPageSize() * 1000);
      } catch (final Exception e) {
        throw new IllegalStateException(e);
      }
    });
    return bucket;
  }

  private int read(final String text) {
    int count = 0;
    try (final ResultSet rows = database.query("postgresql", text)) {
      while (rows.hasNext()) {
        rows.next();
        ++count;
      }
    }
    return count;
  }

  private static Throwable rootOf(final Throwable thrown) {
    Throwable root = thrown;
    while (root.getCause() != null)
      root = root.getCause();
    return root;
  }
}

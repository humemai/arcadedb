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

import com.arcadedb.TestHelper;
import com.arcadedb.database.Binary;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.engine.MutablePage;
import com.arcadedb.engine.PageId;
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
  void aDamagedRecordInTheRangeFailsTheStatement() throws Exception {
    database.transaction(() -> {
      database.command("sql", "CREATE DOCUMENT TYPE t BUCKETS 1");
      database.command("sql", "CREATE PROPERTY t.k INTEGER");
      database.command("sql", "CREATE PROPERTY t.s STRING");
      database.command("sql", "CREATE INDEX ON t (k) NOTUNIQUE");
    });
    database.transaction(() -> {
      for (int k = 0; k < 2_000; k++)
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

    final Throwable ofLookup = catchThrowable(
        () -> database.transaction(() -> database.lookupByRID(new RID(bucket.getFileId(), SLOT), true)));
    assertThat(ofLookup).isNotNull();
    for (final String limit : new String[] { "", " LIMIT 20" }) {
      final Throwable ofStatement = catchThrowable(() -> read("SELECT k, s FROM t WHERE k < 300" + limit));
      assertThat(ofStatement).as("statement" + limit).isNotNull();
      assertThat(rootOf(ofStatement)).hasSameClassAs(rootOf(ofLookup));
    }
    // a statement that stops before the damaged record does not meet it, as with lookups
    assertThat(read("SELECT k, s FROM t WHERE k < 300 LIMIT 3")).isEqualTo(3);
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

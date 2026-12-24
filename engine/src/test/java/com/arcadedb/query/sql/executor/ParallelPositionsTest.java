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
package com.arcadedb.query.sql.executor;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.query.sql.executor.ParallelRecordScan.Positions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** A {@link ParallelRecordScan} of the records at the positions that an index gave. */
class ParallelPositionsTest extends TestHelper {
  private static final int ROWS = 3_000;

  private final Map<Integer, List<Long>> byBucket = new TreeMap<>();

  @BeforeEach
  void createRecords() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE t BUCKETS 2"));
    database.transaction(() -> {
      for (int i = 0; i < ROWS; i++)
        database.newDocument("t").set("k", i).save();
    });
    // every third record
    database.iterateType("t", false).forEachRemaining(record -> {
      final RID rid = record.getIdentity();
      if (((Document) record).getInteger("k") % 3 == 0)
        byBucket.computeIfAbsent(rid.getBucketId(), id -> new ArrayList<>()).add(rid.getPosition());
    });
  }

  @Test
  void theRecordsComeInTheOrderOfThePositions() {
    final List<RID> expected = expected();
    assertThat(expected).hasSize(ROWS / 3);
    assertThat(read(plan(positions()))).isEqualTo(expected);
  }

  @Test
  void aPositionWithoutARecordIsReportedInItsPlace() {
    final List<RID> expected = expected();
    final List<RID> deleted = List.of(expected.get(0), expected.get(1), expected.get(200), expected.getLast());
    database.transaction(() -> deleted.forEach(rid -> database.lookupByRID(rid, true).delete()));
    final List<RID> missing = new ArrayList<>();
    final List<RID> all = new ArrayList<>();
    try (final ResultSet rows = plan(positions()).pull(context())) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        all.add(row.getProperty("rid"));
        if (row.<Boolean>getProperty("missing"))
          missing.add(row.getProperty("rid"));
      }
    }
    assertThat(all).isEqualTo(expected);
    assertThat(missing).isEqualTo(deleted);
  }

  @Test
  void aBucketDroppedSinceTheIndexWasReadHasNoRecords() {
    final List<Positions> positions = positions();
    positions.add(new Positions(9_999, new long[] { 1, 2, 3 }, 2));
    assertThat(read(plan(positions))).isEqualTo(expected());
  }

  @Test
  void aFewPositionsAreNoWorkForWorkers() {
    final Map.Entry<Integer, List<Long>> first = byBucket.entrySet().iterator().next();
    assertThat(plan(List.of(new Positions(first.getKey(), new long[] { first.getValue().getFirst() }, 1)))).isNull();
    assertThat(plan(List.of())).isNull();
    // also in two buckets
    assertThat(plan(List.of(new Positions(1, new long[] { 1 }, 1), new Positions(2, new long[] { 1 }, 1)))).isNull();
  }

  private List<Positions> positions() {
    final List<Positions> positions = new ArrayList<>();
    byBucket.forEach((bucket, of) -> {
      // more room than positions: only the first are read
      final long[] array = new long[of.size() + 5];
      for (int i = 0; i < of.size(); i++)
        array[i] = of.get(i);
      positions.add(new Positions(bucket, array, of.size()));
    });
    return positions;
  }

  private List<RID> expected() {
    final List<RID> expected = new ArrayList<>();
    byBucket.forEach((bucket, of) -> of.forEach(position -> expected.add(new RID(bucket, position))));
    return expected;
  }

  private CommandContext context() {
    final BasicCommandContext context = new BasicCommandContext();
    context.setDatabase((DatabaseInternal) database);
    return context;
  }

  private ParallelRecordScan plan(final List<Positions> positions) {
    return ParallelRecordScan.planPositions(context(), "t", positions, () -> new ParallelRecordScan.RowMapper() {
      @Override
      public Result map(final Record record, final CommandContext workerContext) {
        return row(record.getIdentity(), false);
      }

      @Override
      public Result missing(final int bucketId, final long position) {
        return row(new RID(bucketId, position), true);
      }
    });
  }

  private static Result row(final RID rid, final boolean missing) {
    return new ResultInternal(Map.of("rid", rid, "missing", missing));
  }

  private List<RID> read(final ParallelRecordScan scan) {
    final List<RID> read = new ArrayList<>();
    try (final ResultSet rows = scan.pull(context())) {
      while (rows.hasNext())
        read.add(rows.next().getProperty("rid"));
    }
    return read;
  }
}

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

import com.arcadedb.database.Record;
import com.arcadedb.engine.Bucket;
import com.arcadedb.engine.BucketIterator;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.utility.ScanPressureReporter;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

/**
 * Scans one bucket (or a range of its pages, or the records at some of its positions) and hands every record to a
 * {@link ParallelRecordScan.RowMapper}, which turns it into the row the caller wants or rejects it. The unit of work of a {@link ParallelRecordScan}: what
 * {@link ScanWithFilterStep} is for a SQL WHERE clause, for a caller whose filter and row shape are not SQL's
 * (issue #8725).
 *
 * @author Luca Garulli (l.garulli@arcadedata.com)
 */
final class MappedScanStep extends AbstractExecutionStep {
  private final int                                    bucketId;
  private final Supplier<ParallelRecordScan.RowMapper> mapperPerUnit;
  // This unit's own mapper, asked for when the scan starts: only the worker pulling this step calls it (#10818)
  private       ParallelRecordScan.RowMapper           mapper;
  // The page range [fromPage, toPage) a parallel scan assigned to this step, or -1/-1 for the whole bucket
  private       int                                    fromPage = -1;
  private       int                                    toPage   = -1;
  private       boolean                                warnedAboutSkippedRecords;
  // The records to read, positions[nextPosition, toPosition), or null for all of the pages
  private       long[]                                 positions;
  private       int                                    nextPosition;
  private       int                                    toPosition;
  // Read ahead of nextPosition
  private       Record                                 ahead;

  private Iterator<Record> iterator;

  MappedScanStep(final int bucketId, final Supplier<ParallelRecordScan.RowMapper> mapperPerUnit, final CommandContext context) {
    super(context);
    this.bucketId = bucketId;
    this.mapperPerUnit = mapperPerUnit;
  }

  /** Reads the records at {@code in.positions()[from, to)}. */
  MappedScanStep(final ParallelRecordScan.Positions in, final int from, final int to,
      final Supplier<ParallelRecordScan.RowMapper> mapperPerUnit, final CommandContext context) {
    this(in.bucketId(), mapperPerUnit, context);
    this.positions = in.positions();
    this.nextPosition = from;
    this.toPosition = to;
  }

  int getBucketId() {
    return bucketId;
  }

  void setPageRange(final int fromPage, final int toPage) {
    this.fromPage = fromPage;
    this.toPage = toPage;
  }

  @Override
  public ResultSet syncPull(final CommandContext context, final int nRecords) throws TimeoutException {
    // A filter that rejects every record scans the whole bucket inside one hasNext() (issue #6266)
    final WorkGuard guard = WorkGuard.forCommandDeadline(context);
    if (mapper == null) {
      if (positions != null) {
        // A bucket dropped since the index was read holds none of the records any more
        final Bucket bucket = context.getDatabase().getSchema().getBucketByIdIfExists(bucketId);
        if (bucket instanceof LocalBucket local)
          iterator = local.iterator(positions, nextPosition, toPosition);
        else
          nextPosition = toPosition;
      } else if (fromPage > -1)
        iterator = ((LocalBucket) context.getDatabase().getSchema().getBucketById(bucketId)).iterator(fromPage, toPage);
      else
        iterator = context.getDatabase().getSchema().getBucketById(bucketId).iterator();
      mapper = mapperPerUnit.get();
    }
    final ParallelRecordScan.RowMapper mapper = this.mapper;

    return new ResultSet() {
      int    nFetched = 0;
      Result nextItem = null;

      private void fetchNextItem() {
        nextItem = null;
        if (positions != null) {
          while (nextItem == null && nextPosition < toPosition) {
            guard.check();
            nextItem = atNextPosition(mapper, context);
          }
          return;
        }
        while (iterator.hasNext()) {
          guard.check();
          final Result row = mapper.map(iterator.next(), context);
          if (row != null) {
            nextItem = row;
            return;
          }
        }
        if (!warnedAboutSkippedRecords && iterator instanceof BucketIterator bucketIterator
            && bucketIterator.getSkippedRecordCount() > 0) {
          warnedAboutSkippedRecords = true;
          ParallelRecordScan.warnSkipped(bucketId, bucketIterator.getSkippedRecordCount());
        }
      }

      @Override
      public boolean hasNext() {
        if (nFetched >= nRecords)
          return false;
        if (nextItem == null)
          fetchNextItem();
        return nextItem != null;
      }

      @Override
      public Result next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Result result = nextItem;
        nextItem = null;
        nFetched++;
        return result;
      }
    };
  }

  private Result atNextPosition(final ParallelRecordScan.RowMapper mapper, final CommandContext context) {
    if (ahead == null && iterator != null)
      try {
        ahead = iterator.hasNext() ? iterator.next() : null;
      } catch (final ConcurrentModificationException e) {
        // FOR THE CALLER TO MEET AGAIN, AND ONLY IF IT ASKS FOR THIS RECORD
        ScanPressureReporter.release(iterator);
        iterator = null;
      }
    final long position = positions[nextPosition++];
    if (ahead == null || ahead.getIdentity().getPosition() != position)
      return mapper.missing(bucketId, position);
    final Record record = ahead;
    ahead = null;
    return mapper.map(record, context);
  }

  @Override
  public void close() {
    // A SCAN STOPPED BEFORE ITS END (A LIMIT, A FAILURE) GIVES ITS READ-AHEAD BACK TO THE POOL NOW, NOT WHEN IT IS COLLECTED
    ScanPressureReporter.release(iterator);
    super.close();
  }

  @Override
  public String prettyPrint(final int depth, final int indent) {
    return ExecutionStepInternal.getIndent(depth, indent) + "+ SCAN BUCKET " + bucketId;
  }

  @Override
  public ExecutionStep copy(final CommandContext context) {
    final MappedScanStep copy = new MappedScanStep(bucketId, mapperPerUnit, context);
    copy.positions = positions;
    copy.nextPosition = nextPosition;
    copy.toPosition = toPosition;
    return copy;
  }
}

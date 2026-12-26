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
package com.arcadedb.query.postgresql.catalog;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.engine.ComponentFile;
import com.arcadedb.engine.PaginatedComponent;
import com.arcadedb.index.IndexInternal;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.InternalBucketNaming;
import com.arcadedb.schema.LocalSchema;
import com.arcadedb.schema.Schema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * The bytes that a table, an index, and the database take on the disk, for {@code pg_total_relation_size} and its relatives (fork issue
 * #852). A table is the pages of its buckets, and of those that hold the links and the large values of its rows; what a transaction
 * has not committed is not counted.
 */
public final class RelationSizes {
  private static final String[] UNITS = { "kB", "MB", "GB", "TB", "PB" };

  private RelationSizes() {
  }

  /**
   * Whether the name is that of the part with the rows, the only one that has bytes here.
   *
   * @throws PostgreSQLEvaluationException ({@code 22023}) when PostgreSQL has no part of this name
   */
  public static boolean isMainFork(final String fork) {
    if (!List.of("main", "fsm", "vm", "init").contains(fork))
      throw new PostgreSQLEvaluationException("22023", "invalid fork name. Hint: Valid fork names are \"main\", \"fsm\", \"vm\", and"
          + " \"init\".");
    return "main".equals(fork);
  }

  /** What {@code function} answers for a table: {@code pg_relation_size} and {@code pg_table_size} are its rows, without its indexes. */
  public static long ofTable(final Database database, final String function, final DocumentType type) {
    long size = 0;
    if (!"pg_indexes_size".equals(function))
      size += ofRows(database, type);
    if ("pg_indexes_size".equals(function) || "pg_total_relation_size".equals(function))
      for (final TypeIndex index : type.getMaintainedIndexes(false))
        size += ofIndex(database, "pg_relation_size", index);
    return size;
  }

  /** What {@code function} answers for an index; an index has no indexes of its own. */
  public static long ofIndex(final Database database, final String function, final TypeIndex index) {
    long size = 0;
    if (index != null && !"pg_indexes_size".equals(function))
      for (final IndexInternal part : index.getIndexesOnBuckets())
        for (final int file : part.getFileIds())
          size += ofFile(database, file);
    return size;
  }

  private static long ofRows(final Database database, final DocumentType type) {
    final Schema schema = database.getSchema();
    final List<String> names = new ArrayList<>();
    for (final var bucket : type.getBuckets(false)) {
      final String name = bucket.getName();
      names.addAll(List.of(name, InternalBucketNaming.outEdgesBucketName(name), InternalBucketNaming.inEdgesBucketName(name),
          InternalBucketNaming.externalPropertyBucketName(name)));
    }
    for (int slot = 0; schema.existsBucket(InternalBucketNaming.superNodeStripeBucketName(type.getName(), slot)); slot++)
      names.add(InternalBucketNaming.superNodeStripeBucketName(type.getName(), slot));
    long size = 0;
    for (final String name : names)
      if (schema.existsBucket(name))
        size += ofFile(database, schema.getBucketByName(name).getFileId());
    return size;
  }

  private static long ofFile(final Database database, final int file) {
    final LocalSchema schema = ((DatabaseInternal) database).getSchema().getEmbedded();
    // the pages and not the length of the file, to which a commit is written a little later
    return schema.getFileByIdIfExists(file) instanceof PaginatedComponent component
        ? (long) component.getCommittedPageCount() * component.getPageSize() : 0;
  }

  /** {@code pg_database_size}: every file of the database. */
  public static long ofDatabase(final Database database) {
    long size = 0;
    try {
      for (final ComponentFile file : ((DatabaseInternal) database).getFileManager().getFiles())
        if (file != null)
          size += Math.max(file.getSize(), ofFile(database, file.getFileId()));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return size;
  }

  /** {@code pg_size_pretty}: in the largest unit that leaves at least 10 of it, rounded half away from zero, as PostgreSQL writes it. */
  public static String pretty(final BigDecimal bytes) {
    if (bytes.abs().compareTo(BigDecimal.valueOf(10 * 1024)) < 0)
      return bytes.toPlainString() + " bytes";
    // in halves of a unit, so that the last step can round
    BigInteger halves = bytes.toBigInteger().divide(BigInteger.valueOf(512));
    int unit = 0;
    while (unit < UNITS.length - 1 && halves.abs().compareTo(BigInteger.valueOf(20 * 1024 - 1)) >= 0) {
      halves = halves.divide(BigInteger.valueOf(1024));
      unit++;
    }
    return halves.add(BigInteger.valueOf(halves.signum() < 0 ? -1 : 1)).divide(BigInteger.TWO) + " " + UNITS[unit];
  }
}

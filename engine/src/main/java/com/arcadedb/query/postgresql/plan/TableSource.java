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
import com.arcadedb.database.Binary;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.Identifiable;
import com.arcadedb.database.ImmutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.database.RecordEvents;
import com.arcadedb.database.RecordEventsRegistry;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.engine.Bucket;
import com.arcadedb.engine.Dictionary;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.exception.CommandExecutionException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.LightEdge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.index.ConsistentKeyLookup;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.index.IndexException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.EndKey;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowCounter;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.sql.executor.BasicCommandContext;
import com.arcadedb.query.sql.executor.CommandContext;
import com.arcadedb.query.sql.executor.ParallelRecordScan;
import com.arcadedb.query.sql.executor.ParallelRecordScan.Positions;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.LocalDocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TimeSeriesType;
import com.arcadedb.schema.Type;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.engine.PageManager;
import com.arcadedb.engine.timeseries.TimeSeriesEngine;
import com.arcadedb.engine.timeseries.TimeSeriesGateway;
import com.arcadedb.engine.timeseries.TimeSeriesNaN;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.utility.DateUtils;
import com.arcadedb.utility.IntHashSet;
import com.arcadedb.utility.MultiIterator;
import com.arcadedb.utility.ScanPressureReporter;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The rows of one table. How it reads them is its access path, chosen by the planner from the {@code WHERE} clause:
 * <ul>
 * <li>{@link Access#SCAN}: every record of the type. {@code FROM t} reads the type and its subtypes (a polymorphic read),
 * {@code FROM ONLY t} reads the type alone. An edge table is read as the catalog says ({@link Table#edgeScan()}): the buckets
 * of the type, or, when a lightweight edge is possible and a bucket scan would miss it, a walk over the outgoing edges of the
 * vertices of {@link Table#walkFromTables()}. A scan with an {@link IndexRange} reads the records that the index has in the
 * range, when they are few, in the order of the scan.</li>
 * <li>{@link Access#INDEX}: the records an index returns for one key, for {@code WHERE col = $1} or a literal, on a property
 * with an index of its own on exactly that property, or for several keys, for {@code WHERE col IN (5, 6)}. The table must not have
 * subtypes unless it is read {@code ONLY}, because the index of a type covers its own buckets.</li>
 * <li>{@link Access#ID}: one record by its record id, for {@code WHERE id = '#12:3'}. The record is read only if it belongs to
 * the table.</li>
 * </ul>
 * An access path only narrows what is read: the planner keeps the whole {@code WHERE} clause as a filter on top, so the answer
 * never depends on the path.
 */
public final class TableSource implements RelationSource {
  public enum Access {
    SCAN, INDEX, ID
  }

  /** The value of a key that no record of the column can have. */
  private static final Object NO_MATCH = new Object();
  private static final Object[] NO_ROW  = new Object[0];
  private static final Object[][] NO_ROWS = new Object[0][];
  /**
   * A set of columns whose dictionary ids are all under this finds them in a table indexed by id; with a higher id the few wanted
   * ids are matched in a sorted array, so what a short query allocates does not grow with the names of the database (fork issue #697).
   */
  private static final int      DENSE_NAME_IDS    = 256;

  private final Database       database;
  private final Table          table;
  private final String         relation;
  private final boolean        only;
  private final List<Column>   catalogColumns;
  private final List<RelationSource.Field> columns;
  private final PgType[]       types;
  /**
   * Where a row keeps the record id of its record, for a walk that starts at it, or {@code -1}: only a table whose key an end of an
   * edge table refers to has the slot (fork issue #213).
   */
  private final int            ownRecordSlot;
  /**
   * By column, where a row of a walk keeps the record at an end that refers to a key, or {@code -1}: the join that reads that record
   * takes it from the row.
   */
  private final int[]          endRecordSlots;
  private final Access         access;
  private final Column         keyColumn;
  private final Evaluable      key;
  /**
   * The columns of an index that a lookup reads by their first properties, in index order; {@code key} then gives their values as an
   * array, or a list of such arrays, as the index holds them, for {@link #withKeys}. {@code null} for one column.
   */
  private final List<Column>   prefix;
  /**
   * The condition of the partial index that a lookup reads by its whole key, {@code null} for a lookup in an index of every row
   * (fork issue #978). The planner gives one only to a statement whose {@code WHERE} proves it.
   */
  private final String         condition;
  /** The part of an indexed column that a scan has to read, {@code null} for the whole table (fork issue #686). */
  private final IndexRange     range;
  /** What the time series engine is asked for, {@code null} for every sample or a table of records (fork issue #36). */
  private final SeriesScan     series;
  /** The columns a row holds, {@code null} for all of them; the others stay {@code null} (fork issue #85). */
  private final int[]          readColumns;
  /** The condition the scan applies before it reads the rest of a row, with the columns it needs, or {@code null}. */
  private final Evaluable      scanFilter;
  private final int[]          filterColumns;
  /** The columns of a row, of the condition of the scan and of the rest of a row that passes it, each read from a record at once. */
  private final ColumnSet      rowSet;
  private final ColumnSet      filterSet;
  private final ColumnSet      restSet;
  /** The column values read from records since this source was built, for the tests. Not thread safe. */
  private long                 columnsRead;
  /** For the tests too: the samples that the time series engine gave. */
  private long                 samplesRead;
  /** For the tests too: the records whose columns were found in one pass, and the rows of a range that were loaded page by page. */
  private long                 onePassReads;
  private long                 pageLoadedRecords;
  /** For the tests too: the length of the arrays that match the dictionary ids of the wanted properties. */
  private final AtomicLong     nameMatchLength = new AtomicLong();
  /** The records read into rows, by every table of the statement: see {@link SelectPlanner}. */
  private final RowCounter     rowsRead;
  /** Where a parallel scan of this table is closed with its statement, {@code null} for a source that always reads sequentially. */
  private final TableScans     scans;
  /** Gives a lookup that is known only when the table is read, {@code null} for none. */
  private final LaterLookup    later;
  /** Whether {@link #open()} already chose how to read: only its first read may start workers, not one for each outer row. */
  private boolean              openedBefore;
  /** The columns of each join whose keys the last read tested, for the tests. */
  private List<int[]>          testedKeys = List.of();

  public TableSource(final Database database, final Table table, final String relation, final boolean only) {
    this(database, table, relation, only, new RowCounter());
  }

  /** @param rowsRead counts the records that this source and those made from it read into rows */
  TableSource(final Database database, final Table table, final String relation, final boolean only, final RowCounter rowsRead) {
    this(database, table, relation, only, Access.SCAN, null, null, null, null, null, null, null, rowsRead, null, null, null, null);
  }

  private TableSource(final Database database, final Table table, final String relation, final boolean only, final Access access,
      final Column keyColumn, final Evaluable key, final int[] readColumns, final Evaluable scanFilter, final int[] filterColumns,
      final List<Column> prefix, final IndexRange range, final RowCounter rowsRead, final TableScans scans,
      final LaterLookup later, final String condition, final SeriesScan series) {
    this.series = series;
    this.condition = condition;
    this.rowsRead = rowsRead;
    this.scans = scans;
    this.later = later;
    this.prefix = prefix;
    this.range = range;
    this.database = database;
    this.table = table;
    this.relation = relation;
    this.only = only;
    if (table.broken() != null)
      throw new PostgreSQLEvaluationException("55000", table.broken());
    this.catalogColumns = table.columns();
    final int count = catalogColumns.size();
    int width = count;
    this.ownRecordSlot = table.isReferencedByKey() ? width++ : -1;
    this.endRecordSlots = new int[count];
    for (int i = 0; i < count; i++)
      endRecordSlots[i] = catalogColumns.get(i).endKey() != null ? width++ : -1;
    this.types = new PgType[width];
    final List<RelationSource.Field> described = new ArrayList<>(width);
    int listed = 0;
    for (int i = 0; i < count; i++) {
      final Column column = catalogColumns.get(i);
      types[i] = PgType.of(column.type());
      final String typeName = column.type().isArray() ? "_" + column.type().elementType().typeName() : column.typeName();
      final RelationSource.RecordIds recordIds = column.kind() == Column.Kind.IDENTITY ? RelationSource.RecordIds.OWN
          // an end that refers to a key holds the key's value, not a record id
          : (column.kind() == Column.Kind.SOURCE || column.kind() == Column.Kind.TARGET) && column.endKey() == null || column.isLink()
              ? RelationSource.RecordIds.REFERRED : RelationSource.RecordIds.NONE;
      if (column.isListed())
        ++listed;
      described.add(new RelationSource.Field(relation, column.name(), types[i], typeName, column.isHidden(), table.bindsAsListed(column),
          recordIds, table.name(), column.isListed() ? listed : 0, TypeModifiers.of(types[i], column.modifier())));
    }
    // the slots after the columns, which no statement can name: they hold records for the walks of the join planner
    for (int i = count; i < width; i++) {
      types[i] = PgType.UNKNOWN;
      described.add(new RelationSource.Field(relation, "\u0000" + i, PgType.UNKNOWN, "unknown", true, false,
          RelationSource.RecordIds.NONE));
    }
    this.columns = List.copyOf(described);
    this.access = access;
    this.keyColumn = keyColumn;
    this.key = key;
    this.readColumns = readColumns;
    this.scanFilter = scanFilter;
    this.filterColumns = filterColumns;
    this.rowSet = new ColumnSet(readColumns != null ? readColumns : IntStream.range(0, count).toArray());
    if (scanFilter == null) {
      this.filterSet = null;
      this.restSet = null;
    } else {
      final BitSet rest = new BitSet();
      for (final int column : readColumns)
        rest.set(column);
      for (final int column : filterColumns)
        rest.clear(column);
      this.filterSet = new ColumnSet(filterColumns);
      this.restSet = new ColumnSet(rest.stream().toArray());
    }
  }

  /**
   * The same scan, whose rows hold only these columns, the others {@code null}: for a statement whose expressions read no other
   * column (fork issue #85). Only a scan is changed; the planner calls it when it knows every position its expressions read.
   */
  public TableSource withReadColumns(final BitSet columns) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, columns.stream().toArray(), null, null,
        prefix, range, rowsRead, scans, later, condition, series);
  }

  /**
   * The same scan, which evaluates {@code condition} on a row that holds only {@code conditionColumns} and reads the rest of the
   * row, up to {@code columns}, only for a record that passes. The condition is true or the record is dropped, as in a {@code WHERE};
   * the caller leaves the condition out of the rows it takes from this source.
   */
  public TableSource withScanFilter(final Evaluable condition, final BitSet conditionColumns, final BitSet columns) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, columns.stream().toArray(), condition,
        conditionColumns.stream().toArray(), prefix, range, rowsRead, scans, later, this.condition, series);
  }

  /** {@link #withScanFilter(Evaluable, BitSet, BitSet)} for the columns that the rows of this source hold already. */
  public TableSource withScanFilter(final Evaluable condition, final BitSet conditionColumns) {
    final BitSet columns = (BitSet) conditionColumns.clone();
    for (final int column : rowSet.columns)
      columns.set(column);
    return withScanFilter(condition, conditionColumns, columns);
  }

  /**
   * The same source, whose rows hold only the columns that have one of these names (lower case), the others {@code null}: for a
   * table that a join reads, when the statement names no other column (fork issue #90, {@link ColumnNames}).
   */
  public TableSource withColumnNames(final Set<String> names) {
    final BitSet columns = new BitSet();
    for (int i = 0; i < catalogColumns.size(); i++)
      if (names.contains(catalogColumns.get(i).name().toLowerCase(Locale.ROOT)))
        columns.set(i);
    return new TableSource(database, table, relation, only, access, keyColumn, key, columns.stream().toArray(), null, null,
        prefix, range, rowsRead, scans, later, condition, series);
  }

  /** The same source, whose first scan may read in parallel: {@code statementScans} closes it when the statement ends. */
  TableSource withScans(final TableScans statementScans) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, readColumns, scanFilter, filterColumns, prefix, range,
        rowsRead, statementScans, later, condition, series);
  }

  /** The condition the scan applies, or {@code null} (for the tests). */
  Evaluable scanFilter() {
    return scanFilter;
  }

  /** The column values read from records since this source was built (for the tests). */
  public long columnsRead() {
    return columnsRead;
  }

  /** The samples that the time series engine gave since this source was built (for the tests). */
  long samplesRead() {
    return samplesRead;
  }

  /** The records whose columns were located in one pass over their header (for the tests). */
  long onePassReads() {
    return onePassReads;
  }

  /** The rows of a range that were loaded page by page (for the tests). */
  long pageLoadedRecords() {
    return pageLoadedRecords;
  }

  /** The length of the arrays allocated to match dictionary ids (for the tests). */
  long nameMatchLength() {
    return nameMatchLength.get();
  }

  public Table table() {
    return table;
  }

  /** The rows of a scan, with its condition, or of a lookup in an index: another one does not test either, but {@link SelectPlan} tests both. */
  @Override
  public RowsOfTable rowsOfTable() {
    return access == Access.ID || scanFilter != null && !scanFilter.isPure() ? null
        : new RowsOfTable(this, IntStream.range(0, catalogColumns.size()).toArray(),
            row -> scanFilter == null || Boolean.TRUE.equals(scanFilter.eval(row)) ? row : null);
  }

  public boolean only() {
    return only;
  }

  public Access access() {
    return access;
  }

  /** The name the statement uses for this table: its alias, or the table name when there is no alias. */
  public String relation() {
    return relation;
  }

  /**
   * The row of a record of this table, the values of its columns in the evaluator's value space. The traversal of the join
   * planner reads the edges of a vertex and turns each into the row a scan of the edge table gives.
   */
  public Object[] rowOf(final Document record) {
    return row(record, null);
  }

  /**
   * {@link #rowOf(Document)} of an edge that a walk from the vertex {@code near} reached: that end is read from it, and the row keeps
   * the records at the ends that refer to a key.
   */
  public Object[] rowOfWalk(final Document edge, final Vertex near) {
    return row(edge, near);
  }

  /** The position in a row of the record id of its record, {@code -1} when rows keep none. */
  public int ownRecordSlot() {
    return ownRecordSlot;
  }

  /** The position in a row of a walk of the record at this end, which refers to a key. */
  public int endRecordSlot(final Column end) {
    return endRecordSlots[catalogColumns.indexOf(end)];
  }

  /**
   * The rows that can match a join on the key of a record that a walk read: the row of that record when it is one of this table.
   * With no record, which the walk gives only for a link it did not read the end of, every row. The join compares the keys.
   */
  public Iterator<Object[]> openRecord(final Object record) {
    if (!(record instanceof Document document))
      return open();
    return belongs(document) ? Collections.singletonList(rowOf(document)).iterator() : Collections.emptyIterator();
  }

  /** The plan line of {@link #openRecord}. */
  public Supplier<String> recordLine() {
    final String name = table.name() + (relation.equals(table.name()) ? "" : " AS " + relation);
    return () -> "READ RECORD " + name + " (the record at the end of the edge)";
  }

  /** Whether a record is a row of this table: of the type, or of a subtype unless the read is {@code ONLY}. */
  public boolean holds(final Document record) {
    return belongs(record);
  }

  /** The edge types a read of this table covers: the type and, unless the read is {@code ONLY}, all its subtypes. */
  public String[] edgeTypeNames() {
    return typeNames().toArray(new String[0]);
  }

  /** The columns that an index lookup finds its rows by. */
  public List<Column> keyColumns() {
    return prefix != null ? prefix : List.of(keyColumn);
  }

  /** Whether this is a lookup of one key in an index that has it at most once. */
  boolean isUniqueLookup() {
    if (condition != null)
      return true;
    if (access != Access.INDEX || prefix != null)
      return false;
    final TypeIndex index = keyIndex(table.documentType(), keyColumn.property());
    return index != null && index.isUnique();
  }

  /** The same table read through the index on the property of {@code column}, for the rows where it equals {@code key}. */
  public TableSource withIndexLookup(final Column column, final Evaluable key) {
    return new TableSource(database, table, relation, only, Access.INDEX, column, key, readColumns, null, null, null, null, rowsRead, scans, null, null, series);
  }

  /**
   * The same table read through an index whose first properties are those of {@code columns} (the index may have more), for the
   * rows where they equal the values {@code key} gives as an array, in the order of the columns (fork issue #682).
   */
  public TableSource withIndexPrefixLookup(final List<Column> columns, final Evaluable key) {
    return new TableSource(database, table, relation, only, Access.INDEX, columns.get(0), key, readColumns, null, null, columns, null, rowsRead, scans, null, null, series);
  }

  /** This lookup by the first columns of an index, for the rows that have a value of {@code next} in its range: the column after them. */
  TableSource withKeyRange(final IndexRange next) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, readColumns, null, null, prefix, next, rowsRead, scans, null, condition, series);
  }

  /** Whether this lookup reads a range of the column after its keys. */
  boolean hasKeyRange() {
    return access == Access.INDEX && range != null;
  }

  /**
   * The values that this lookup by equalities has, one for each of {@link #keyColumns}, computed when they are asked for;
   * {@code null} when this is no lookup of one key in an index, or when it reads a range too: a lookup by the keys alone can find
   * far more rows than this source does.
   */
  public Evaluable keyValues() {
    // a join does not combine its key with those of a partial index, which finds one row at most as it is
    if (access != Access.INDEX || condition != null || range != null || key instanceof Evaluable.Constant constant && constant.value() instanceof List<?>)
      return null;
    return prefix != null ? key : new Evaluable.Node(key.type(), row -> new Object[] { key.eval(row) });
  }

  /**
   * The same table read through an index whose first properties are those of {@code columns}, for the rows where they equal one of
   * {@code keys}, which are different and hold values of {@link #indexKeys} in the order of the columns (fork issue #846).
   */
  TableSource withKeys(final List<Column> columns, final List<Object[]> keys) {
    return withIndexPrefixLookup(columns, new Evaluable.Constant(PgType.UNKNOWN, keys));
  }

  /** The values as an index on the property of the column holds them, each one once, without those that no record can have. */
  List<Object> indexKeys(final Column column, final List<Object> values) {
    final Type type = table.documentType().getProperty(column.property()).getType();
    final Set<Object> keys = new LinkedHashSet<>();
    for (final Object value : values)
      if (value != null)
        keys.add(toIndexKey(value, type));
    keys.remove(NO_MATCH);
    return List.copyOf(keys);
  }

  /**
   * The same scan, which reads only the records of the range when the index says they are few, and the whole table otherwise (fork
   * issue #686). It stays a scan for the planner: a join may still read the table by a key instead.
   */
  TableSource withRange(final IndexRange range) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, readColumns, scanFilter, filterColumns,
        prefix, range, rowsRead, scans, later, condition, series);
  }

  /** The same source, which is read by {@code later} instead when that has a lookup (fork issue #856). For the planner it stays what it is. */
  TableSource withLater(final LaterLookup later) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, readColumns, scanFilter, filterColumns, prefix, range,
        rowsRead, scans, later, condition, series);
  }

  /** The same scan of a time series type, which asks its engine for no more than {@code series} needs. */
  TableSource withSeries(final SeriesScan series) {
    return new TableSource(database, table, relation, only, access, keyColumn, key, readColumns, scanFilter, filterColumns, prefix, range,
        rowsRead, scans, later, condition, series);
  }

  /** Whether the values of a subquery may give a lookup of few rows when the table is read, see {@link #withLater}. */
  public boolean hasLaterLookup() {
    return later != null;
  }

  /** What is read: this source, or the lookup that the values of a subquery gave, for the same columns and with the same condition. */
  private TableSource decided() {
    final TableSource lookup = later == null ? null : later.get();
    return lookup == null ? this : new TableSource(database, table, relation, only, lookup.access, lookup.keyColumn, lookup.key, readColumns,
        scanFilter, filterColumns, lookup.prefix, lookup.range, rowsRead, scans, null, lookup.condition, series);
  }

  /** The whole range of a column that a scan can narrow, or {@code null}: the column has an index of its own and a type with ranges. */
  IndexRange rangeOf(final Column column) {
    if (access != Access.SCAN || column.kind() != Column.Kind.PROPERTY || column.property() == null
        || !only && !table.subTables().isEmpty() || table.documentType() instanceof TimeSeriesType)
      return null;
    return rangeIndex(column) != null ? allOf(column) : null;
  }

  /** All values of a column whose type has ranges, {@code null} for any other column. */
  IndexRange allOf(final Column column) {
    if (column.kind() != Column.Kind.PROPERTY || column.property() == null)
      return null;
    final Property property = table.documentType().getPropertyIfExists(column.property());
    return property != null && IndexRange.has(property.getType()) && hasKeys(property) ? IndexRange.all(column, property.getType()) : null;
  }

  private TypeIndex rangeIndex(final Column column) {
    final TypeIndex index = table.documentType().getIndexByProperties(column.property());
    return index != null && index.getType() == Schema.INDEX_TYPE.LSM_TREE ? index : null;
  }

  /**
   * How many rows {@link #open()} gives, from the number of records that the buckets keep, as {@code sql} answers a
   * {@code count(*)}: with the changes of the open transaction. -1 where the rows are not those records, where a read event could
   * run, which can hide a record, and in a transaction whose reads repeat: it keeps the pages that it read first, and the number of
   * records apart from them, so the two may be of different moments (fork issue #740).
   */
  long countWithoutReading() {
    final DocumentType type = table.documentType();
    if (access != Access.SCAN || scanFilter != null || type instanceof TimeSeriesType || table.kind() == Table.Kind.EDGE
        && (table.edgeScan() == Table.EdgeScan.VERTEX_WALK || EdgeType.holdsLightweightEdges(type)))
      return -1;
    final TransactionContext transaction = ((DatabaseInternal) database).getTransactionIfExists();
    if (transaction != null && transaction.isRepeatableRead())
      return -1;
    for (final Bucket bucket : type.getBuckets(!only))
      if (hasReadListeners(bucket))
        return -1;
    return rows();
  }

  /** The rows of the table, for the choice of a range. */
  long rows() {
    return database.countType(table.name(), !only);
  }

  /** The share of the table that this scan reads, as the index of its range has it. */
  double scannedShare() {
    return range == null ? 1 : share(range);
  }

  /** The share of the table that a range of {@link #rangeOf} reads, as its index has it. */
  double share(final IndexRange of) {
    final TypeIndex index = rangeIndex(of.column());
    return index == null ? 1 : of.share(index);
  }

  /**
   * The records of the range, {@code null} when they are too many or the index cannot be read, in storage order. A statement that
   * only reads them loads them a bucket at a time through the bucket's iterator, which reads each page once for all the records it
   * holds, as {@code sql} does (fork issue #696); what the iterator does not show is looked up (see {@link BucketRecords}). It
   * reads ahead a batch at a time, as a scan of the type does: <b>a row read ahead shows the record as it was when it was read, also
   * when another transaction changes or deletes it while the result is consumed.</b>
   * <p>
   * Each record is looked up on its own instead when a read listener is registered, so that the events run once for each record
   * that is asked for and for none ahead of a {@code LIMIT}; when the caller keeps the records, as a write does: a record from the
   * iterator is a view of its whole page, one looked up holds its own bytes only; and when the transaction has written to the bucket:
   * the iterator records a read of each slot it looks at in the transaction's own image of a page, also of a row only the committed
   * page has, which fails a commit that goes through after a lookup of that row. This is decided for each bucket: the index of a
   * type holds the records of the types under it too, which have listeners and buckets of their own. A bucket the transaction writes
   * while the result is consumed is looked up from there on.
   */
  private Iterator<Document> readByRange(final boolean kept) {
    final TypeIndex index = rangeIndex(range.column());
    final List<Positions> found = index == null ? null : range.records(index, (long) (rows() * IndexRange.MAX_SHARE * 2));
    return found == null ? null : recordsOf(found, kept);
  }

  private Iterator<Document> recordsOf(final List<Positions> found, final boolean kept) {
    final List<Integer> buckets = table.documentType().getBucketIds(!only);
    final Iterator<Positions> left = found.iterator();
    return new Iterator<>() {
      private Iterator<Record> records = Collections.emptyIterator();
      private Document         next;

      @Override
      public boolean hasNext() {
        while (next == null)
          if (records.hasNext()) {
            if (records.next() instanceof Document document && belongs(document))
              next = document;
          } else {
            if (!left.hasNext())
              return false;
            final Positions inBucket = left.next();
            // with ONLY the records of the types under this one are not read at all, and a bucket dropped since the index was read
            // holds none of the records any more
            final Bucket bucket = buckets.contains(inBucket.bucketId()) ? database.getSchema().getBucketByIdIfExists(inBucket.bucketId()) : null;
            if (bucket instanceof LocalBucket local) {
              final boolean oneByOne = kept || hasReadListeners(local) || hasWrittenTo(inBucket.bucketId());
              records = new BucketRecords(inBucket,
                  oneByOne ? Collections.emptyIterator() : local.iterator(inBucket.positions(), 0, inBucket.count()));
            }
          }
        return true;
      }

      @Override
      public Document next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Document result = next;
        next = null;
        return result;
      }
    };
  }

  /** Whether a read event can run for a record of the bucket. */
  private boolean hasReadListeners(final Bucket bucket) {
    final RecordEvents events = database.getEvents();
    if (!(events instanceof RecordEventsRegistry registry) || registry.hasBeforeReadListeners() || registry.hasAfterReadListeners())
      return true;
    return !(database.getSchema().getTypeByBucketId(bucket.getFileId()) instanceof LocalDocumentType type) || type.hasBeforeReadListeners()
        || type.hasAfterReadListeners();
  }

  /** Whether the transaction has written to the bucket. */
  private boolean hasWrittenTo(final int bucketId) {
    final TransactionContext tx = ((DatabaseInternal) database).getTransactionIfExists();
    if (tx == null || !tx.hasChanges())
      return false;
    final IntHashSet file = new IntHashSet();
    file.add(bucketId);
    return tx.hasChangesInFiles(file);
  }

  /**
   * The records at the positions of one bucket, in the order of the positions. {@code pages}, the bucket's iterator over them, gives
   * most; a position it went past without a record is looked up in its place, so the answer is that of {@code lookupByRID}: the row
   * another transaction committed on a page this one wrote, the error of a damaged record, a record whose content a commit moved
   * while a batch was held, and no row for one that is gone. With an empty iterator every position is looked up, and so is every
   * position left once the transaction has written to the bucket, or once the iterator met a record that another transaction was
   * changing: that error belongs to the statement only if it asks for that record.
   */
  final class BucketRecords implements Iterator<Record> {
    private final Positions in;
    private Iterator<Record>                 pages;
    /** The transaction and the pages it had written in any file when {@link #hasWrittenTo} was last asked. */
    private long                             transaction;
    private int                              pagesWritten;
    private int                              at;
    private Record                           fromPages;
    private Record                           next;

    BucketRecords(final Positions in, final Iterator<Record> pages) {
      this.in = in;
      this.pages = pages;
      hasNewWrites();
    }

    /** Whether the transaction may have started to write to the bucket: it has written other pages, or is another one. */
    private boolean hasNewWrites() {
      final TransactionContext tx = ((DatabaseInternal) database).getTransactionIfExists();
      final long current = tx == null ? -1 : tx.getBeginSequence();
      final int written = tx == null ? 0 : tx.getModifiedPages();
      if (current == transaction && written == pagesWritten)
        return false;
      transaction = current;
      pagesWritten = written;
      return true;
    }

    /** The record of the iterator that is next in line, {@code null} when it has none for the positions left. */
    private Record peekPages() {
      if (pages == null)
        return null;
      if (hasNewWrites() && hasWrittenTo(in.bucketId())) {
        lookUpTheRest();
        return null;
      }
      if (fromPages == null)
        try {
          if (pages.hasNext())
            fromPages = pages.next();
        } catch (final ConcurrentModificationException e) {
          lookUpTheRest();
        }
      return fromPages;
    }

    private void lookUpTheRest() {
      if (pages instanceof ScanPressureReporter scan)
        scan.releaseReadAhead();
      pages = null;
      fromPages = null;
    }

    @Override
    public boolean hasNext() {
      while (next == null && at < in.count()) {
        final long position = in.positions()[at++];
        final Record ahead = peekPages();
        if (ahead != null && ahead.getIdentity().getPosition() == position) {
          next = ahead;
          fromPages = null;
          ++pageLoadedRecords;
        } else
          try {
            next = database.lookupByRID(new RID(in.bucketId(), position), true);
          } catch (final RecordNotFoundException e) {
            // deleted since the index was read, or filtered by a read event: no row
          }
      }
      return next != null;
    }

    @Override
    public Record next() {
      if (!hasNext())
        throw new NoSuchElementException();
      final Record result = next;
      next = null;
      return result;
    }
  }

  /** The properties of an index in index order, and whether it is unique. */
  public record IndexedProperties(List<String> properties, boolean unique) {
  }

  /**
   * The property names of each index that a lookup can read the table through, in index order (a table with subtypes, read with
   * them, has none, as for {@link #hasIndexOn}). A lookup uses the first properties of one of them.
   */
  public List<IndexedProperties> indexedProperties() {
    if (!only && !table.subTables().isEmpty())
      return List.of();
    final List<IndexedProperties> out = new ArrayList<>();
    final DocumentType type = table.documentType();
    for (final TypeIndex index : type.getAllIndexes(false)) {
      if (index.getType() != Schema.INDEX_TYPE.LSM_TREE)
        continue;
      final List<String> names = index.getPropertyNames();
      boolean known = !names.isEmpty();
      for (final String name : names) {
        final Property property = type.getPropertyIfExists(name);
        known &= property != null && hasKeys(property);
      }
      if (known)
        out.add(new IndexedProperties(List.copyOf(names), index.isUnique()));
    }
    return out;
  }

  /** Whether an index of {@link #indexedProperties} has the column first, alone or with others. */
  public boolean hasIndexStartingWith(final Column column) {
    return column.kind() == Column.Kind.PROPERTY && column.property() != null
        && indexedProperties().stream().anyMatch(index -> index.properties().get(0).equals(column.property()));
  }

  /** A unique index with a condition: its key columns in index order, and the condition as the index keeps it. */
  record PartialKey(List<String> properties, String condition) {
  }

  /** The unique indexes with a condition that a lookup of this table could read, see {@link #withPartialLookup}. */
  List<PartialKey> partialKeys() {
    if (!only && !table.subTables().isEmpty())
      return List.of();
    final DocumentType type = table.documentType();
    final List<PartialKey> out = new ArrayList<>();
    for (final TypeIndex index : type.getMaintainedIndexes(false)) {
      // ready first: the other questions throw for an index that another session is making or dropping
      if (!index.isReadyForQueries())
        continue;
      try {
        final String where = index.getCondition();
        if (where != null && index.isUnique() && index.getType() == Schema.INDEX_TYPE.LSM_TREE && index.getPropertyNames().stream()
            .allMatch(name -> type.getPropertyIfExists(name) instanceof Property property && hasKeys(property)))
          out.add(new PartialKey(List.copyOf(index.getPropertyNames()), where));
      } catch (final IndexException dropped) {
        // dropped since it was asked: a scan answers
      }
    }
    return out;
  }

  /**
   * The same table read through a unique index with the condition {@code where}, by its whole key: {@code columns} are those of the
   * index, and {@code key} gives their values as {@link #withIndexPrefixLookup} takes them. The index holds only the rows that the
   * condition is true of, so the caller has proven that the statement asks for no other row.
   */
  TableSource withPartialLookup(final List<Column> columns, final Evaluable key, final String where) {
    return new TableSource(database, table, relation, only, Access.INDEX, columns.get(0), key, readColumns, null, null, columns, null,
        rowsRead, scans, null, where, series);
  }

  /** The plan line of a lookup of this table by several columns, built when it is read. */
  public Supplier<String> lookupLine(final List<Column> columns) {
    final Table named = table;
    final String properties = columns.stream().map(Column::property).collect(Collectors.joining(", "));
    final String terms = columns.stream().map(column -> column.name() + " = key").collect(Collectors.joining(", "));
    return () -> "FETCH FROM INDEX " + named.name() + "[" + properties + "] (" + terms + ")";
  }

  /**
   * The rows that the index lookup of this source returns, counted in the index: the keys are constants when the planner chose the
   * lookup, so the count is the true one and costs a short read (fork issue #683). At most {@code cap}; {@code -1} when this is no
   * index lookup or its index cannot be read now, and the caller then has its constants only.
   */
  public long lookupRows(final int cap) {
    if (access != Access.INDEX)
      return -1;
    final DocumentType type = table.documentType();
    final TypeIndex index = prefix != null ? prefixIndex(type) : keyIndex(type, keyColumn.property());
    if (index == null)
      return -1;
    final Object[] single = prefix != null ? null : singleKey(type);
    long rows = 0;
    final StatementGuard guard = StatementGuard.current();
    try {
      for (final Object[] indexKeys : prefix != null ? prefixKeys(type) : single == null ? List.<Object[]>of() : List.<Object[]>of(single)) {
        if (rows >= cap)
          break;
        guard.tick();
        // both reads stop at the cap: the first is streamed, the second takes it as its limit
        try (final IndexCursor cursor = prefix != null
            ? index.rangeForQuery(true, bound(indexKeys, true), true, bound(indexKeys, false), true) : index.get(indexKeys, cap)) {
          while (rows < cap && cursor.hasNext()) {
            if (cursor.next() != null)
              ++rows;
          }
        }
      }
      return rows;
    } catch (final IndexException e) {
      // the index is being built or dropped: the read of the rows has its own answer to that, and this is an estimate
      return -1;
    }
  }

  /**
   * The index of one property that holds its values as they are, {@code null} when there is none: a {@code FULL_TEXT} index holds the
   * words of a text, and gives no row for an empty text or one of punctuation only (fork issue #651).
   */
  private static TypeIndex keyIndex(final DocumentType type, final String property) {
    final TypeIndex index = type.getIndexByProperties(property);
    return index != null && (index.getType() == Schema.INDEX_TYPE.LSM_TREE
        || index.getType() == Schema.INDEX_TYPE.HASH) ? index : null;
  }

  /**
   * The narrowest index that starts with the columns of the lookup, {@code null} when there is none any more. Not one that {@code sql}
   * made over the items of a list after them: a row whose list is empty or {@code NULL} has no entry there.
   */
  private TypeIndex prefixIndex(final DocumentType type) {
    if (condition != null)
      return partialIndex(type);
    TypeIndex index = null;
    for (final TypeIndex candidate : type.getAllIndexes(false)) {
      if (candidate.getType() != Schema.INDEX_TYPE.LSM_TREE)
        continue;
      final List<String> names = candidate.getPropertyNames();
      boolean starts = names.size() >= prefix.size() + (range == null ? 0 : 1);
      for (int i = 0; starts && i < prefix.size(); i++)
        starts = names.get(i).equals(prefix.get(i).property());
      starts = starts && (range == null || names.get(prefix.size()).equals(range.column().property()));
      if (starts && candidate.prefixReachesEveryRecord(prefix.size()) && (index == null || names.size() < index.getPropertyNames().size()))
        index = candidate;
    }
    return index;
  }

  /**
   * An index with the key and the condition of this lookup, {@code null} when there is none any more, or none that has all its
   * entries yet: the table is then read.
   */
  private TypeIndex partialIndex(final DocumentType type) {
    final List<String> wanted = prefix.stream().map(Column::property).toList();
    for (final TypeIndex candidate : type.getMaintainedIndexes(false))
      // ready first, as in partialKeys
      try {
        if (candidate.isReadyForQueries() && condition.equals(candidate.getCondition()) && candidate.isUnique()
            && candidate.getType() == Schema.INDEX_TYPE.LSM_TREE && candidate.getPropertyNames().equals(wanted))
          return candidate;
      } catch (final IndexException dropped) {
        // dropped since it was asked
      }
    return null;
  }

  /** The keys of the lookup as the index holds them, none when no record can have one of the values. */
  @SuppressWarnings("unchecked")
  private List<Object[]> prefixKeys(final DocumentType type) {
    final Object value = key.eval(NO_ROW);
    if (value == null)
      return List.of();
    if (value instanceof List<?> keys)
      return (List<Object[]>) keys;
    final Object[] values = (Object[]) value;
    final Object[] indexKeys = new Object[prefix.size()];
    for (int i = 0; i < indexKeys.length; i++) {
      if (values[i] == null)
        return List.of();
      indexKeys[i] = toIndexKey(values[i], type.getProperty(prefix.get(i).property()).getType());
      if (indexKeys[i] == NO_MATCH)
        return List.of();
    }
    return List.<Object[]>of(indexKeys);
  }

  /** The order of columns that an index has, read from its start or, for {@code DESC} on all of them, from its end (fork issue #977). */
  record IndexOrder(List<Column> columns, boolean descending) {
  }

  /**
   * Whether an index holds the rows of this lookup of one key in the order of these columns (fork issue #957): {@code state = 'new' ORDER
   * BY id} with an index on {@code (state, id)}. Only for the types whose order is the same in the index and in SQL, integers, dates,
   * times, and {@code uuid}, and not for a column that can be {@code NULL}, which the index has first.
   */
  boolean holdsInOrder(final IndexOrder order) {
    final DocumentType type = table.documentType();
    return order.columns().stream().allMatch(column -> !column.nullable() && column.kind() == Column.Kind.PROPERTY && column.property() != null
        && type.getPropertyIfExists(column.property()) instanceof Property property && hasKeys(property)
        && (property.getType() != Type.STRING || column.type() == ColumnType.UUID))
        && !(key instanceof Evaluable.Constant constant && constant.value() instanceof List) && indexInOrder(order.columns()) != null;
  }

  private TypeIndex indexInOrder(final List<Column> order) {
    if (access != Access.INDEX || condition != null || later != null || range != null && !range.column().equals(order.get(0)))
      return null;
    final int keys = keyColumns().size();
    final List<String> wanted = Stream.concat(keyColumns().stream(), order.stream()).map(Column::property).toList();
    for (final TypeIndex index : table.documentType().getAllIndexes(false)) {
      final List<String> names = index.getPropertyNames();
      if (index.getType() == Schema.INDEX_TYPE.LSM_TREE && names.size() >= wanted.size() && names.subList(0, wanted.size()).equals(wanted)
          && index.prefixReachesEveryRecord(keys))
        return index;
    }
    return null;
  }

  /**
   * The first {@code wanted} rows that pass {@code where} in the order of these columns, see {@link #holdsInOrder}: a record is read when its
   * entry comes, and none after the last row. {@code null} when it is not certain that they are the first ones, and the caller then sorts
   * all rows: commits overlap the read, a record does not have the key of its entry any more, the rows are over the memory, or the
   * transaction is {@code REPEATABLE READ} and can hold pages of an earlier state.
   */
  List<Object[]> firstInOrder(final IndexOrder order, final Evaluable where, final long wanted, final BuildMemory memory) {
    final DocumentType type = table.documentType();
    final TypeIndex index = indexInOrder(order.columns());
    final Object[] single = prefix == null ? singleKey(type) : null;
    final List<Object[]> keys = prefix != null ? prefixKeys(type) : single == null ? List.of() : List.<Object[]>of(single);
    final TransactionContext tx = ((DatabaseInternal) database).getTransactionIfExists();
    if (index == null || keys.size() != 1 || range != null && range.isEmpty() || tx != null && tx.isRepeatableRead())
      return null;
    final PageManager pages = ((DatabaseInternal) database).getPageManager();
    for (int attempt = 0; attempt < ConsistentKeyLookup.MAX_ATTEMPTS; attempt++) {
      final long before = pages.awaitPublicationEnd(ConsistentKeyLookup.PUBLICATION_WAIT_NANOS);
      if ((before & 1) != 0)
        continue;
      final long[] state = index.getReadState();
      memory.releaseTo(0);
      final int[] read = new int[1];
      final List<Object[]> rows = firstEntries(index, keys.get(0), order, where, wanted, memory, read);
      // as ConsistentKeyLookup: few entries are read from one commit. For more it is enough that no key moved from behind the cursor to
      // before it, where its row would be missed
      if (rows == null || pages.getPublicationSequence() == before)
        return rows;
      // many entries are not read a second time
      if (read[0] > ConsistentKeyLookup.MAX_ENTRIES)
        return state != null && Arrays.equals(state, index.getReadState()) ? rows : null;
    }
    return null;
  }

  private List<Object[]> firstEntries(final TypeIndex index, final Object[] keys, final IndexOrder order, final Evaluable where,
      final long wanted, final BuildMemory memory, final int[] read) {
    final List<Object[]> rows = new ArrayList<>();
    final StatementGuard guard = StatementGuard.current();
    final boolean ascending = !order.descending();
    final List<Column> columns = order.columns();
    try (final IndexCursor cursor = index.rangeForQuery(ascending, bound(keys, ascending), true, bound(keys, !ascending), true)) {
      while (rows.size() < wanted && cursor.hasNext()) {
        guard.tick();
        final Identifiable entry = cursor.next();
        if (entry == null)
          continue;
        ++read[0];
        final Document record;
        try {
          record = (Document) entry.getRecord();
        } catch (final RecordNotFoundException e) {
          // deleted by a commit after the entry was read: no row any more
          continue;
        }
        for (int i = 0; i < columns.size(); i++) {
          final Object value = record.get(columns.get(i).property());
          final Object held = cursor.getKeys()[keys.length + i];
          final PgType valueType = PgType.of(columns.get(i).type());
          if (value == null || held == null || !Casts.fromEngine(value, valueType).equals(Casts.fromEngine(held, valueType)))
            return null;
        }
        final Object[] row = belongs(record) ? rowOf(record) : null;
        if (row == null || where != null && !Boolean.TRUE.equals(where.eval(row)))
          continue;
        if (!memory.tryCharge(row, 0))
          return null;
        rows.add(row);
      }
    }
    return rows;
  }

  /** The value of a lookup by one column as the index holds it, {@code null} when no record can have it. */
  private Object[] singleKey(final DocumentType type) {
    final Object value = key.eval(NO_ROW);
    if (value == null)
      return null;
    final Object indexKey = toIndexKey(value, type.getProperty(keyColumn.property()).getType());
    return indexKey == NO_MATCH ? null : new Object[] { indexKey };
  }

  private Iterator<Document> readByIndexPrefix(final boolean kept) {
    final DocumentType type = table.documentType();
    final TypeIndex index = prefixIndex(type);
    if (index == null)
      return scan(kept);
    final List<Object[]> keys = prefixKeys(type);
    if (keys.isEmpty())
      return Collections.emptyIterator();
    // the entries and their records are read from one commit, as in readByIndex
    if (range != null)
      return range.isEmpty() ? Collections.emptyIterator()
          : documents(ConsistentKeyLookup.betweenForQuery(database, index, bound(keys.get(0), true), bound(keys.get(0), false)));
    if (keys.size() == 1)
      return documents(ConsistentKeyLookup.prefixForQuery(database, index, keys.get(0)));
    // a whole key of a unique index is found at once, without a cursor over a range
    final boolean whole = index.isUnique() && index.getPropertyNames().size() == prefix.size();
    final IndexCursor held = keys.size() > ConsistentKeyLookup.MAX_ENTRIES ? null
        : whole ? ConsistentKeyLookup.lookupCursorForQuery(database, index, keys) : ConsistentKeyLookup.prefixesForQuery(database, index, keys);
    final List<Identifiable> found = held != null ? entries(held) : entriesOfMany(index, keys, whole);
    if (found == null)
      return scan(kept);
    // in the order a scan has: a page is read once for all its records
    found.sort(Comparator.comparing(Identifiable::getIdentity));
    // an index that ignores case has the same entry for two of the keys
    final List<Identifiable> once = new ArrayList<>(found.size());
    for (final Identifiable entry : found)
      if (once.isEmpty() || !once.get(once.size() - 1).getIdentity().equals(entry.getIdentity()))
        once.add(entry);
    return documents(once);
  }

  /** The first or the last key of the entries that start with {@code keys} and are in the range of the lookup, if it has one. */
  private Object[] bound(final Object[] keys, final boolean low) {
    if (range == null)
      return keys;
    final Object[] bound = Arrays.copyOf(keys, keys.length + 1);
    bound[keys.length] = range.bound(low);
    return bound;
  }

  /**
   * The entries of more keys than are read from one commit, {@code null} when the index changed meanwhile: a row whose key changes from
   * one of them to another would be missed. The table is then read, as another pass over many keys would likely meet a change again.
   */
  private List<Identifiable> entriesOfMany(final TypeIndex index, final List<Object[]> keys, final boolean whole) {
    final PageManager pages = ((DatabaseInternal) database).getPageManager();
    final long[] state = stateBetweenCommits(() -> pages.awaitPublicationEnd(ConsistentKeyLookup.PUBLICATION_WAIT_NANOS),
        pages::getPublicationSequence, index::getReadState);
    if (state == null)
      return null;
    final List<Identifiable> found = new ArrayList<>();
    for (final Object[] indexKeys : keys) {
      StatementGuard.current().tick();
      found.addAll(entries(whole ? index.getForQuery(indexKeys) : index.prefixForQuery(indexKeys)));
    }
    return Arrays.equals(state, index.getReadState()) ? found : null;
  }

  /**
   * The state of an index while no commit shows its pages, which it does one after the other. No key was read yet, so a commit that comes
   * in between costs another look and not a scan (fork issue #862). {@code null} when commits leave no such moment in
   * {@link ConsistentKeyLookup#MAX_ATTEMPTS} looks, or when the index has no state.
   *
   * @param awaitEnd waits for the end of a commit and answers the publication sequence, which is odd while there still is one
   */
  static long[] stateBetweenCommits(final LongSupplier awaitEnd, final LongSupplier sequence, final Supplier<long[]> readState) {
    for (int attempt = 0; attempt < ConsistentKeyLookup.MAX_ATTEMPTS; attempt++) {
      StatementGuard.current().tick();
      final long before = awaitEnd.getAsLong();
      if ((before & 1) != 0)
        continue;
      final long[] state = readState.get();
      if (state == null || sequence.getAsLong() == before)
        return state;
    }
    return null;
  }

  /** The entries of a cursor, which is read to its end and closed: the index counts an open cursor as a reader of its pages. */
  private static List<Identifiable> entries(final IndexCursor cursor) {
    final List<Identifiable> found = new ArrayList<>();
    final StatementGuard guard = StatementGuard.current();
    try (cursor) {
      while (cursor.hasNext()) {
        guard.tick();
        final Identifiable entry = cursor.next();
        if (entry != null)
          found.add(entry);
      }
    }
    return found;
  }

  /**
   * The records of the entries that are rows of this table. A lookup of few entries has its records loaded, from one commit
   * ({@link ConsistentKeyLookup}); of a larger one only the record ids are held, and each record is loaded when its row is asked for,
   * so a {@code LIMIT} loads no more than it returns.
   */
  private Iterator<Document> documents(final IndexCursor cursor) {
    // an iterator has no close, so the cursor is read to its end here
    return documents(entries(cursor));
  }

  private Iterator<Document> documents(final List<Identifiable> found) {
    final Iterator<Identifiable> entries = found.iterator();
    return new Iterator<>() {
      private Document next;

      @Override
      public boolean hasNext() {
        while (next == null && entries.hasNext())
          try {
            if (entries.next().getRecord() instanceof Document document && belongs(document))
              next = document;
          } catch (final RecordNotFoundException e) {
            // deleted by a commit after the entries were read: no row any more
          }
        return next != null;
      }

      @Override
      public Document next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Document result = next;
        next = null;
        return result;
      }
    };
  }

  /** The same table read as one record, the one whose id is {@code key}. */
  public TableSource withIdLookup(final Column column, final Evaluable key) {
    return new TableSource(database, table, relation, only, Access.ID, column, key, readColumns, null, null, null, null, rowsRead, scans, null, null, series);
  }

  /**
   * Whether a property can be read through an index on it: the type has an index of its own on exactly this property, the
   * table can be read through the index (see the class comment) and the property has a type whose key the lookup knows.
   */
  public boolean hasIndexOn(final Column column) {
    if (column.kind() != Column.Kind.PROPERTY || column.property() == null)
      return false;
    if (!only && !table.subTables().isEmpty())
      return false;
    final DocumentType type = table.documentType();
    final Property property = type.getPropertyIfExists(column.property());
    if (property == null || keyIndex(type, column.property()) == null)
      return false;
    return hasKeys(property);
  }

  /**
   * Whether a lookup knows how an index holds the values of a property. Not those of a {@code uuid} whose pattern another language took
   * away: the letters can be in upper case then. Not nanoseconds either, whose range has no infinity, and not times when {@code
   * arcadedb.dateTimeImplementation} is not the default: a {@code Date} drops the microseconds of a key, and a {@code ZonedDateTime} of
   * another zone is not found again when the same transaction updates its row. The class of a key is that of the global setting, whatever
   * the database has for its records ({@code BinaryTypes.getClassFromType}).
   */
  private boolean hasKeys(final Property property) {
    return switch (property.getType()) {
      case INTEGER, LONG, SHORT, DATE -> true;
      case DATETIME, DATETIME_SECOND, DATETIME_MICROS -> GlobalConfiguration.DATE_TIME_IMPLEMENTATION.getValue() == LocalDateTime.class;
      case STRING -> CreateTablePlan.UUID_PATTERN.equals(property.getRegexp()) || table.columns().stream()
          .noneMatch(column -> column.type() == ColumnType.UUID && property.getName().equals(column.property()));
      default -> false;
    };
  }

  @Override
  public List<RelationSource.Field> columns() {
    return columns;
  }

  @Override
  public String describe() {
    return planLines().get().get(0);
  }

  @Override
  public Supplier<List<String>> planLines() {
    final IndexRange narrowed = range;
    final String name = table.name();
    final String as = relation;
    final Supplier<String> line = prefix != null ? prefixLine()
        : narrowed != null ? () -> narrowed.line(name, as) : line(access, keyColumn);
    // in the same line, which a join replaces when it reads the table by its key
    final String other = later == null ? "" : later.line();
    return () -> List.of(line.get() + other);
  }

  /** The plan line of this lookup by several columns or for several keys. */
  private Supplier<String> prefixLine() {
    final Supplier<String> line = lookupLine(prefix);
    if (condition != null) {
      final String where = condition;
      return () -> line.get() + " of the index WHERE " + where;
    }
    if (range != null) {
      final String ranged = range.column().name();
      return () -> {
        final String of = line.get();
        return of.substring(0, of.length() - 1) + ", " + ranged + " in a range)";
      };
    }
    if (!(key instanceof Evaluable.Constant constant) || !(constant.value() instanceof List<?> keys))
      return line;
    final int count = keys.size();
    return () -> line.get() + " for " + count + (count == 1 ? " key" : " keys");
  }

  /** The plan line of a lookup of this table by {@code column}, built when it is read. */
  public Supplier<String> lookupLine(final Column column) {
    return line(column.kind() == Column.Kind.IDENTITY ? Access.ID : Access.INDEX, column);
  }

  /** A plan line built from the names alone: it keeps neither this source nor its keys. */
  private Supplier<String> line(final Access how, final Column column) {
    final Database in = database;
    final Table named = table;
    final String as = relation;
    final boolean exact = only;
    return () -> describe(in, named, as, exact, how, column);
  }

  private static String describe(final Database database, final Table table, final String relation, final boolean only,
      final Access access,
      final Column keyColumn) {
    final String name = table.name() + (relation.equals(table.name()) ? "" : " AS " + relation);
    switch (access) {
    case ID:
      return "READ RECORD BY ID " + name + " (" + keyColumn.name() + " = key)";
    case INDEX:
      return "FETCH FROM INDEX " + table.name() + "[" + keyColumn.property() + "] (" + keyColumn.name() + " = key)";
    default:
      if (table.kind() == Table.Kind.EDGE && table.edgeScan() == Table.EdgeScan.VERTEX_WALK)
        return "WALK EDGES " + name + " FROM " + table.walkFromTables().stream().map(from -> ReadPermission.shown(database, from))
            .collect(Collectors.joining(", ")) + (only ? " ONLY" : " (polymorphic)");
      return "SCAN TYPE " + name + (only ? " ONLY" : " (polymorphic)");
    }
  }

  @Override
  public Iterator<Object[]> open() {
    return open((Partners) null, RowSteps.NONE);
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted) {
    return open(wanted, RowSteps.NONE);
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted, final RowSteps steps) {
    if (wanted.isEmpty() || access != Access.SCAN)
      return open((Partners) null, steps);
    // the fewest keys first, as they are likely to drop the most
    final List<JoinKeys> tested = wanted.stream().filter(keys -> IntStream.of(keys.slots())
        .allMatch(slot -> slot < catalogColumns.size() && isPlainValue(slot))).sorted(Comparator.comparingInt(JoinKeys::size)).toList();
    return open(tested.isEmpty() ? null : new Partners(tested), steps);
  }

  /** The columns of each join whose keys the last read tested on its rows (for the tests). */
  public List<int[]> testedKeys() {
    return testedKeys;
  }

  /** @param partners drops rows that have no partner in a join, {@code null} for none */
  private Iterator<Object[]> open(final Partners partners, final RowSteps steps) {
    testedKeys = partners == null ? List.of() : partners.keys.stream().map(JoinKeys::slots).toList();
    if (scanFilter != null && scanFilter.isNeverTrue())
      return RowSteps.leftOf(steps);
    final TableSource decided = decided();
    if (decided != this) {
      // a join drops the rows without a partner itself
      testedKeys = List.of();
      return decided.open((Partners) null, steps);
    }
    Iterator<Document> records = null;
    RowSteps left = steps;
    if (mayScanInParallel()) {
      openedBefore = true;
      final long readTimeout = ((DatabaseInternal) database).getReadTimeout();
      final long started = System.currentTimeMillis();
      boolean grouped = false;
      final boolean wholeRows = mayTakeSteps();
      final List<Positions> found = range == null || !wholeRows ? null : recordsForWorkers();
      if (steps.parts != null && steps.isPure() && wholeRows) {
        if (groupInParallel(found, partners, steps, readTimeout > 0 ? started + readTimeout : 0))
          return null;
        grouped = true;
        left = steps.again();
      }
      // what the workers cannot make whole leaves this thread the most of the work: it reads a range sooner than they read the table
      if (range != null && !wholeRows)
        records = readByRange(false);
      if (records == null) {
        // the workers that gave up have used a part of the time
        final Iterator<Object[]> parallel = scanInParallel(found,
            grouped && readTimeout > 0 ? Math.max(1, started + readTimeout - System.currentTimeMillis()) : readTimeout, partners, left);
        if (parallel != null)
          return parallel;
        records = found == null ? typeRecords() : recordsOf(found, false);
      }
    }
    // readRecords() has the guard of the statement already
    final Iterator<Document> read = records == null ? readRecords() : StatementGuard.over(records);
    if (scanFilter != null || partners != null)
      return RowSteps.over(filtered(read, partners), left);
    return RowSteps.over(new Iterator<>() {
      @Override
      public boolean hasNext() {
        return read.hasNext();
      }

      @Override
      public Object[] next() {
        return rowOf(read.next());
      }
    }, left);
  }

  // ---- reading in parallel ----

  /** Whether this read is a first scan of the records of a type, by a statement that can close the workers. */
  private boolean mayScanInParallel() {
    return !openedBefore && access == Access.SCAN && canScanInParallel();
  }

  private boolean canScanInParallel() {
    return scans != null && !(table.documentType() instanceof TimeSeriesType)
        && !(table.kind() == Table.Kind.EDGE && table.edgeScan() == Table.EdgeScan.VERTEX_WALK);
  }

  /**
   * Whether this path is a scan of the whole table that, planned now, workers would read: a lookup of keys costs more against such a scan.
   * A range of the table, and a table with read listeners, may be read by one thread.
   */
  boolean readByWorkers() {
    return access == Access.SCAN && range == null && canScanInParallel() && !hasAnyReadListeners() && workers() > 1;
  }

  private boolean hasAnyReadListeners() {
    for (final Bucket bucket : table.documentType().getBuckets(!only))
      if (hasReadListeners(bucket))
        return true;
    return false;
  }

  /**
   * The rows of a scan of the type by the engine's parallel scan, which {@code sql} uses, in the order of the sequential scan
   * (fork issue #695), or {@code null} when it has to be sequential: by the rules of the engine (the setting, a transaction, the
   * thread, a small type), and when a read event could run, which is not to run on a worker nor for a row nobody asks for. The
   * workers load the records and deserialize their properties, and drop the records that a pure condition on plain values rejects.
   * Everything that depends on the statement or its session, and every error, stays on this thread. They take the {@code steps} of the
   * rows that they make too, when these may run there.
   *
   * @param found       the records to read, {@code null} for all
   * @param readTimeout in milliseconds, 0 for none
   */
  private Iterator<Object[]> scanInParallel(final List<Positions> found, final long readTimeout, final Partners partners, final RowSteps steps) {
    // with no column to read, handing the rows over costs more than reading them, but not grouping them on the workers (fork issue #820)
    if (scanFilter == null && rowSet.columns.length == 0)
      return null;
    final BasicCommandContext context = newContext();
    final LongAdder dropped = new LongAdder();
    final boolean stepsOnWorkers = !steps.isEmpty() && steps.isPure() && mayTakeSteps();
    final ParallelRecordScan scan = planParallelScan(found, context, readTimeout > 0 ? System.currentTimeMillis() + readTimeout : 0, partners,
        stepsOnWorkers ? steps : null, dropped);
    if (scan == null)
      return null;
    // the workers test the keys unless the condition of the scan, which comes first, is tested here
    final Partners left = scanFilter == null || filtersOnWorkers() ? null : partners;

    final TableScans.Scan rows = scans.add(scan.pull(context));
    // the read timeout of a sequential scan, checked the same way
    final MultiIterator<ScannedRow> timed = new MultiIterator<>();
    timed.setTimeout(readTimeout, true);
    timed.addIterator(new Iterator<ScannedRow>() {
      @Override
      public boolean hasNext() {
        if (rows.hasNext())
          return true;
        // the engine ends the rows early for an interrupted consumer, which is no answer
        if (Thread.currentThread().isInterrupted())
          throw new CommandExecutionException("Scan of type '" + table.name() + "' interrupted");
        rows.complete();
        return false;
      }

      @Override
      public ScannedRow next() {
        return (ScannedRow) rows.next();
      }
    });
    if (stepsOnWorkers)
      return afterSteps(timed, left, steps, dropped);
    return RowSteps.over(new Iterator<>() {
      private Object[] next;

      @Override
      public boolean hasNext() {
        while (next == null && timed.hasNext())
          next = finished(timed.next(), left);
        return next != null;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Object[] result = next;
        next = null;
        return result;
      }
    }, steps);
  }

  /** The rows after steps that the workers took, but for the rows that they could not make: those take the steps here. */
  private Iterator<Object[]> afterSteps(final Iterator<ScannedRow> scanned, final Partners partners, final RowSteps steps,
      final LongAdder dropped) {
    return new Iterator<>() {
      private Iterator<Object[]> made = Collections.emptyIterator();
      /** What the steps still have after the last row, {@code null} before it. */
      private Iterator<Object[]> last;

      @Override
      public boolean hasNext() {
        while (!made.hasNext()) {
          if (last == null && scanned.hasNext()) {
            final ScannedRow row = scanned.next();
            if (row.made == null) {
              final Object[] values = finished(row, partners);
              if (values == null)
                continue;
              made = RowSteps.of(values, steps);
            } else {
              countRead();
              made = Arrays.asList(row.made).iterator();
            }
          } else {
            if (last != null)
              return false;
            last = RowSteps.leftOf(steps);
            made = last;
            // the rows that no step let through
            final long none = dropped.sum();
            rowsRead.add(none);
            columnsRead += none * rowSet.columns.length;
          }
        }
        return true;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        return made.next();
      }
    };
  }

  /** The row that a worker made or began, {@code null} when it does not pass the condition of the scan or the keys of a join. */
  private Object[] finished(final ScannedRow row, final Partners partners) {
    final Document record = row.missing == null ? row.record : lookUp(row.missing);
    if (record == null) {
      if (row.missing != null)
        return null;
      countRead();
      return row.values;
    }
    rowsRead.add();
    final Object[] values = row.values != null ? row.values : new Object[types.length];
    if (scanFilter != null) {
      convert(values, row, record, filterSet);
      if (!Boolean.TRUE.equals(scanFilter.eval(values)))
        return null;
      if (partners != null && partners.isTested()) {
        convert(values, row, record, partners.first);
        if (!partners.pass(values))
          return null;
        convert(values, row, record, partners.rest);
      } else
        convert(values, row, record, restSet);
    } else
      convert(values, row, record, rowSet);
    keepRecordId(values, record);
    return values;
  }

  /** The record at an address where a worker found none, {@code null} when it was deleted since the index was read. */
  private Document lookUp(final RID rid) {
    try {
      return database.lookupByRID(rid, true) instanceof Document document && belongs(document) ? document : null;
    } catch (final RecordNotFoundException e) {
      return null;
    }
  }

  /** Counts a row that a worker made. */
  private void countRead() {
    rowsRead.add();
    columnsRead += scanFilter == null ? rowSet.columns.length : filterSet.columns.length + restSet.columns.length;
  }

  /** Whether the workers of a parallel scan can make whole rows, for the steps after the scan and for a grouping. */
  private boolean mayTakeSteps() {
    // the rows of the workers are counted when they are made: under a limit, only when it leaves room for all of them
    if (!givesWholeRows() || rowsRead.isLimited() && !rowsRead.leaves(rows()))
      return false;
    for (final Bucket bucket : table.documentType().getBuckets(!only))
      if (hasReadListeners(bucket))
        return false;
    return workers() > 1;
  }

  /** Whether a condition on these columns can be tested on a sample. */
  public boolean canSample(final BitSet columns) {
    return columns.stream().allMatch(this::isSampledValue);
  }

  /**
   * Whether a sample can read the column: the columns that the workers of a scan can, and {@code char}, as the sample is read on the
   * thread of the statement (fork issue #1095).
   */
  private boolean isSampledValue(final int i) {
    final Column column = catalogColumns.get(i);
    return isPlainValue(i) || types[i] == PgType.BPCHAR && column.kind() == Column.Kind.PROPERTY && column.endKey() == null
        && !column.isLink();
  }

  /** Whether a scan of the table has more than one thread. */
  public boolean hasWorkers() {
    return mayScanInParallel() && !hasAnyReadListeners() && workers() > 1;
  }

  /** The records of the sample of {@link #sampledShare}: a condition that keeps 1 in 100 is seen some 20 times. */
  static final int SAMPLED_PAGES   = 32;
  static final int SAMPLED_IN_PAGE = 64;
  /** The rows from which on a table is worth two samples to choose between two indexes: they read a fifth of it at most. */
  static final int CHOICE_SAMPLED_FROM = 10 * SAMPLED_PAGES * SAMPLED_IN_PAGE;

  /**
   * The share of the rows that the condition of the scan keeps, by a sample: the first records of some pages spread over the table.
   * Below 0 when that cannot be told here: the condition is no plain test of the row, it fails, or reading a record has side effects,
   * as in a transaction that keeps every page it reads.
   */
  public double sampledShare() {
    final TransactionContext transaction = ((DatabaseInternal) database).getTransactionIfExists();
    final boolean testable = scanFilter != null && scanFilter.isPure() && IntStream.of(filterColumns).allMatch(this::isSampledValue);
    if (!testable || table.documentType() instanceof TimeSeriesType || transaction != null && transaction.isRepeatableRead())
      return -1;
    // the edges without a record are in no bucket
    if (table.kind() == Table.Kind.EDGE && table.edgeScan() == Table.EdgeScan.VERTEX_WALK)
      return -1;
    final List<LocalBucket> buckets = new ArrayList<>();
    long pages = 0;
    for (final Bucket bucket : table.documentType().getBuckets(!only)) {
      if (!(bucket instanceof LocalBucket stored) || hasReadListeners(bucket) || hasWrittenTo(bucket.getFileId()))
        return -1;
      buckets.add(stored);
      pages += stored.getTotalPages();
    }
    final ColumnSet columns = new ColumnSet(filterColumns);
    final Object[] values = new Object[types.length];
    final int wanted = (int) Math.min(SAMPLED_PAGES, pages);
    long read = 0;
    long kept = 0;
    try {
      long before = 0;
      int bucket = 0;
      for (int i = 0; i < wanted; i++) {
        final long page = (2L * i + 1) * pages / (2L * wanted);
        while (page - before >= buckets.get(bucket).getTotalPages())
          before += buckets.get(bucket++).getTotalPages();
        final int first = (int) (page - before);
        final Iterator<Record> records = buckets.get(bucket).iterator(first, first + 1);
        for (int n = 0; n < SAMPLED_IN_PAGE && records.hasNext(); n++) {
          if (!deserialize((Document) records.next(), columns, values) || !convertPlain(filterColumns, values, values))
            return -1;
          final Boolean passes = passes(values);
          if (passes == null)
            return -1;
          ++read;
          if (passes)
            ++kept;
        }
      }
    } catch (final RuntimeException e) {
      // the scan of the statement meets the same, and says so: this is an estimate
      return -1;
    }
    // no row in the sample is not no row in the table
    return read == 0 ? -1 : (kept + 0.5) / (read + 1);
  }

  /** Whether the statement may write temporary files for this database. */
  public boolean canWriteTemporaryFiles() {
    return new TemporaryFiles(database).enabled();
  }

  /** The pages of the table when the page cache cannot hold them all, 0 when it can. */
  public long pagesOverPageCache() {
    long pages = 0;
    long bytes = 0;
    for (final Bucket bucket : table.documentType().getBuckets(!only))
      if (bucket instanceof LocalBucket stored) {
        pages += stored.getTotalPages();
        bytes += (long) stored.getTotalPages() * stored.getPageSize();
      }
    return bytes > GlobalConfiguration.MAX_PAGE_RAM.getValueAsLong() * 1024 * 1024 ? pages : 0;
  }

  /** The keys of the sample of {@link #sampledRowsPerKey}. */
  static final int SAMPLED_KEYS = 32;

  /**
   * How many rows of the table have one value of these columns, the first ones of an index: the keys of the first records of some
   * pages spread over the table, each counted in the index without reading the records that have it (fork issue #1095). A record is
   * more likely to have a key that many rows have, so the harmonic mean is taken, which gives the rows of the table over its
   * different keys. Below 0 when that cannot be told here, as for {@link #sampledShare}.
   */
  public double sampledRowsPerKey(final List<Column> columns) {
    final TransactionContext transaction = ((DatabaseInternal) database).getTransactionIfExists();
    if (table.documentType() instanceof TimeSeriesType || transaction != null && transaction.isRepeatableRead())
      return -1;
    final List<LocalBucket> buckets = new ArrayList<>();
    long pages = 0;
    for (final Bucket bucket : table.documentType().getBuckets(!only)) {
      if (!(bucket instanceof LocalBucket stored) || hasReadListeners(bucket) || hasWrittenTo(bucket.getFileId()))
        return -1;
      buckets.add(stored);
      pages += stored.getTotalPages();
    }
    final int wanted = (int) Math.min(SAMPLED_KEYS, pages);
    // a table of few pages gives several keys for each of them
    final int inPage = wanted == 0 ? 0 : (SAMPLED_KEYS + wanted - 1) / wanted;
    double inverses = 0;
    int keys = 0;
    final StatementGuard guard = StatementGuard.current();
    final Map<List<Object>, Long> counted = new HashMap<>();
    try {
      // in the try: an index that another transaction drops meanwhile fails here, also one that is not asked for
      TypeIndex index = null;
      for (final TypeIndex candidate : table.documentType().getAllIndexes(false)) {
        final List<String> names = candidate.getPropertyNames();
        boolean starts = candidate.getType() == Schema.INDEX_TYPE.LSM_TREE && names.size() >= columns.size();
        for (int i = 0; starts && i < columns.size(); i++)
          starts = names.get(i).equals(columns.get(i).property());
        if (starts && (index == null || names.size() < index.getPropertyNames().size()))
          index = candidate;
      }
      if (index == null)
        return -1;
      long before = 0;
      int bucket = 0;
      for (int i = 0; i < wanted; i++) {
        final long page = (2L * i + 1) * pages / (2L * wanted);
        while (page - before >= buckets.get(bucket).getTotalPages())
          before += buckets.get(bucket++).getTotalPages();
        // by position: an iterator over a page reads a batch of all its records at once
        final long first = (page - before) * buckets.get(bucket).getMaxRecordsInPage();
        final long[] positions = new long[inPage];
        for (int n = 0; n < inPage; n++)
          positions[n] = first + n;
        final Iterator<Record> records = buckets.get(bucket).iterator(positions, 0, inPage);
        while (records.hasNext()) {
          final Document record = (Document) records.next();
          final Object[] key = new Object[columns.size()];
          boolean complete = true;
          for (int k = 0; complete && k < key.length; k++)
            complete = (key[k] = record.get(columns.get(k).property())) != null;
          if (!complete)
            continue;
          guard.check();
          final TypeIndex counting = index;
          final long rows = counted.computeIfAbsent(Arrays.asList(key), same -> counting.estimateRange(key, true, key, true));
          if (rows < 0)
            return -1;
          if (rows > 0) {
            inverses += 1.0 / rows;
            ++keys;
          }
        }
      }
    } catch (final RuntimeException e) {
      // a canceled statement stops here, any other failure the statement meets itself: this is an estimate
      guard.check();
      return -1;
    }
    return keys == 0 ? -1 : keys / inverses;
  }

  /** How many workers a parallel scan of the table would have, 1 for none. */
  private int workers() {
    return ParallelRecordScan.plannedWorkers(newContext(), table.documentType().getBucketIds(!only));
  }

  /**
   * The records of the range when the workers read them sooner than the whole table, {@code null} otherwise. The entries are counted,
   * not estimated: the values of a column can be spread unevenly.
   */
  List<Positions> recordsForWorkers() {
    final TypeIndex index = rangeIndex(range.column());
    if (index == null)
      return null;
    final Set<Integer> buckets = new HashSet<>(table.documentType().getBucketIds(!only));
    final int workers = workers();
    final long rows = rows();
    final List<Positions> found = range.records(index, (long) (rows * IndexRange.maxShare(workers)), rows, workers,
        tasks -> ParallelRecordScan.runReads((DatabaseInternal) database, "The parallel read of an index range", tasks, workers));
    // with ONLY the records of the types under this one are not read at all
    return found == null ? null : found.stream().filter(positions -> buckets.contains(positions.bucketId())).toList();
  }

  private boolean filtersOnWorkers() {
    return scanFilter != null && scanFilter.isPure() && IntStream.of(filterColumns).allMatch(this::isPlainValue);
  }

  /** Whether the workers make the rows, all but those that fail there. */
  private boolean givesWholeRows() {
    final boolean filtersOnWorkers = filtersOnWorkers();
    return (filtersOnWorkers || scanFilter == null) && IntStream.of(filtersOnWorkers ? restSet.columns : rowSet.columns)
        .allMatch(this::isPlainValue);
  }

  private BasicCommandContext newContext() {
    final BasicCommandContext context = new BasicCommandContext();
    context.setDatabase((DatabaseInternal) database);
    StatementGuard.current().limit(context);
    return context;
  }

  /**
   * The scan of {@link #scanInParallel}: of {@link ScannedRow}s.
   *
   * @param found   the records to read, {@code null} for all
   * @param steps   what the workers do with each row that they make, {@code null} for nothing
   * @param dropped counts the rows of which the steps made none
   */
  private ParallelRecordScan planParallelScan(final List<Positions> found, final CommandContext context, final long deadline,
      final Partners partners, final RowSteps steps, final LongAdder dropped) {
    if (Thread.currentThread().isInterrupted())
      return null;
    for (final Bucket bucket : table.documentType().getBuckets(!only))
      if (bucket.getFileId() <= 0 || hasReadListeners(bucket))
        return null;

    final boolean filtersOnWorkers = filtersOnWorkers();
    // a worker reads what the filter needs first, and the rest of the row only for a record that it keeps
    final int[] first = properties(scanFilter == null ? rowSet : filterSet, filtersOnWorkers || scanFilter == null ? null : restSet);
    final int[] rest = filtersOnWorkers ? properties(restSet, null) : null;
    // rows of plain values are made whole by the workers: neither their conversion nor their record is left for this thread
    final int[] converted = filtersOnWorkers ? restSet.columns : rowSet.columns;
    final boolean whole = givesWholeRows();
    final Partners tested = filtersOnWorkers || scanFilter == null ? partners : null;
    final RowSize size = RowSize.of(types);
    final RowSize sizeAfter = steps == null ? null : steps.sizeAfter(size);
    final Supplier<ParallelRecordScan.RowMapper> mapper = () -> {
      // one for each unit of the scan: none of them is thread safe
      final ColumnSet firstSet = new ColumnSet(first);
      final ColumnSet otherSet = filtersOnWorkers ? new ColumnSet(rest) : null;
      final ColumnSet firstWithKeys = tested == null ? null : new ColumnSet(properties(tested.first, filtersOnWorkers ? filterSet : null));
      final ColumnSet otherThanKeys = tested == null ? null : new ColumnSet(properties(tested.rest, null));
      final Object[] tried = filtersOnWorkers || tested != null ? new Object[types.length] : null;
      final AfterSteps after = steps == null ? null : new AfterSteps(steps, dropped, sizeAfter);
      final ParallelRecordScan.RowMapper made = (read, workerContext) -> {
        final Document record = (Document) read;
        final Object[] values = new Object[types.length];
        final boolean testsKeys = tested != null && tested.isTested();
        if (!deserialize(record, testsKeys ? firstWithKeys : firstSet, values))
          return new ScannedRow(record, null);
        if (filtersOnWorkers || testsKeys) {
          // an interrupted worker hands every record on, so that the hand-off stops it; and past the read timeout too, so that the
          // consumer is reached, which checks it
          if (isStopped(deadline) || filtersOnWorkers && !convertPlain(filterColumns, values, tried))
            return new ScannedRow(record, null);
          final Boolean passes = filtersOnWorkers ? passes(tried) : Boolean.TRUE;
          if (Boolean.FALSE.equals(passes))
            return null;
          if (passes == null || testsKeys && !convertPlain(tested.first.columns, values, tried))
            return new ScannedRow(record, null);
          if (testsKeys && !tested.pass(tried))
            return null;
          if (!deserialize(record, testsKeys ? otherThanKeys : otherSet, values))
            return new ScannedRow(record, null);
          if (whole) {
            if (filtersOnWorkers)
              for (final int filtered : filterColumns)
                values[filtered] = tried[filtered];
            if (testsKeys)
              for (final int key : tested.first.columns)
                values[key] = tried[key];
          }
        }
        if (!whole)
          return new ScannedRow(record, values);
        if (!convertPlain(testsKeys ? tested.rest.columns : converted, values, values))
          return new ScannedRow(record, null);
        keepRecordId(values, record);
        if (steps == null)
          return new ScannedRow(null, values, size);
        // as above: steps can drop every row
        return isStopped(deadline) ? new ScannedRow(record, null) : after.rowOf(record, values);
      };
      return found == null ? made : new ParallelRecordScan.RowMapper() {
        @Override
        public Result map(final Record record, final CommandContext workerContext) {
          return made.map(record, workerContext);
        }

        @Override
        public Result missing(final int bucketId, final long position) {
          return new ScannedRow(new RID(bucketId, position));
        }
      };
    };
    return found == null ? ParallelRecordScan.plan(context, table.name(), !only, mapper)
        : ParallelRecordScan.planPositions(context, table.name(), found, mapper);
  }

  private static boolean isStopped(final long deadline) {
    return Thread.currentThread().isInterrupted() || deadline > 0 && System.currentTimeMillis() > deadline;
  }

  /** On a worker: takes the rows of a unit of the scan through the steps. */
  private static final class AfterSteps {
    /** When more comes of one row, it is made as it is asked for, on the thread of the statement: joins can make millions of it. */
    private static final int MOST = 1024;

    /** Ends the steps of a row of which too much comes. */
    private static final class TooMany extends RuntimeException {
      private TooMany() {
        super("too many rows of one", null, false, false);
      }
    }

    private final List<Object[]>     made = new ArrayList<>();
    private final Consumer<Object[]> steps;
    private final LongAdder          dropped;
    private final RowSize            size;

    private AfterSteps(final RowSteps steps, final LongAdder dropped, final RowSize size) {
      this.size = size;
      this.dropped = dropped;
      this.steps = steps.into(row -> {
        if (made.size() == MOST)
          throw new TooMany();
        made.add(row);
      });
    }

    /** What the steps make of a row, {@code null} for nothing. When one fails, the consumer takes them, and raises the error. */
    private ScannedRow rowOf(final Document record, final Object[] values) {
      made.clear();
      try {
        steps.accept(values);
      } catch (final RuntimeException e) {
        return new ScannedRow(record, null);
      }
      if (made.isEmpty()) {
        dropped.increment();
        return null;
      }
      return new ScannedRow(made.toArray(NO_ROWS), size);
    }
  }

  /**
   * Lets the workers of a parallel scan group the rows as they read them, and answers false when the rows are to be read one by one:
   * the scan is not parallel, a row can only be made on the thread of the statement, or the workers gave up.
   */
  private boolean groupInParallel(final List<Positions> found, final Partners partners, final RowSteps steps, final long deadline) {
    final BasicCommandContext context = newContext();
    final PartialGroups parts = steps.parts;
    final ParallelRecordScan scan = planParallelScan(found, context, deadline, partners, null, null);
    if (scan == null)
      return false;
    final StatementGuard guard = StatementGuard.current();
    final Runnable check = () -> {
      guard.check();
      if (deadline > 0 && System.currentTimeMillis() > deadline)
        throw new TimeoutException("Timeout on iteration");
      if (Thread.currentThread().isInterrupted())
        throw new CommandExecutionException("Scan of type '" + table.name() + "' interrupted");
    };
    parts.until(deadline);
    parts.answerWith(tasks -> ParallelRecordScan.runTasks((DatabaseInternal) database, "The parallel work on groups", tasks));
    final long rows;
    boolean done = false;
    try {
      scan.aggregate(context, workerContext -> parts.newWorker(steps), (worker, row, position, workerContext) -> {
        final ScannedRow scanned = (ScannedRow) row;
        if (scanned.record != null || scanned.missing != null)
          throw parts.giveUp();
        try {
          worker.take(scanned.values);
        } catch (final PartialGroups.GivenUp e) {
          throw e;
        } catch (final RuntimeException e) {
          // a step failed: the thread of the statement meets the same row again, and raises its error
          throw parts.giveUp();
        }
      }, check);
      final Iterator<Object[]> left = RowSteps.leftOf(steps);
      if (left.hasNext())
        parts.addLast(left);
      parts.finish(tasks -> scan.run(tasks, true));
      rows = parts.scanned();
      done = true;
    } catch (final PartialGroups.GivenUp e) {
      check.run();
      return false;
    } finally {
      // also after a timeout or a cancel, which other workers may not have seen yet
      if (!done)
        parts.discard();
    }
    rowsRead.add(rows);
    columnsRead += rows * (scanFilter == null ? rowSet.columns.length : filterSet.columns.length + restSet.columns.length);
    scans.addGrouped();
    return true;
  }

  /**
   * Whether a column is a property whose stored value is converted the same way on every thread, so that a worker may filter on it:
   * not one that is read in the time zone or by the clock of the session, parsed, or read through the schema.
   */
  private boolean isPlainValue(final int i) {
    final Column column = catalogColumns.get(i);
    if (column.kind() != Column.Kind.PROPERTY || column.endKey() != null || column.isLink() || column.enumType() != null)
      return false;
    return switch (types[i]) {
      case BOOL, INT2, INT4, INT8, FLOAT4, FLOAT8, NUMERIC, TEXT, VARCHAR, DATE, TIMESTAMP -> true;
      default -> false;
    };
  }

  /**
   * On a worker: converts stored values of plain columns as {@link #convert} does, and answers false when one cannot be converted, or
   * only on the thread of the statement. The consumer then reads the record, and raises the error if the statement gets there.
   */
  private boolean convertPlain(final int[] columns, final Object[] stored, final Object[] into) {
    try {
      for (final int i : columns) {
        // a text in a date or a timestamp may be a word like 'today', which the clock of the statement gives
        if (stored[i] instanceof String && (types[i] == PgType.DATE || types[i] == PgType.TIMESTAMP))
          return false;
        // pads a char; the record is only needed for jsonb, which is not tested here
        into[i] = Casts.fromColumn(catalogColumns.get(i).fromStored(null, stored[i]), catalogColumns.get(i).type(), types[i]);
      }
      return true;
    } catch (final RuntimeException e) {
      return false;
    }
  }

  /** On a worker: whether the condition of the scan, which is pure, lets a row pass; {@code null} when it fails. */
  private Boolean passes(final Object[] values) {
    try {
      return Boolean.TRUE.equals(scanFilter.eval(values));
    } catch (final RuntimeException e) {
      return null;
    }
  }

  /** The columns of both sets that are a property of the record: the workers read these, and the consumer all others. */
  private int[] properties(final ColumnSet set, final ColumnSet more) {
    return IntStream.concat(IntStream.of(set.columns), more == null ? IntStream.empty() : IntStream.of(more.columns))
        .filter(i -> catalogColumns.get(i).kind() == Column.Kind.PROPERTY && catalogColumns.get(i).endKey() == null).toArray();
  }

  /**
   * On a worker: puts what the record holds under the properties of {@code set} into {@code values}, each at the position of its
   * column in a row, and answers false when that fails. The consumer then reads the record as a sequential scan does, and raises
   * the error there, only for a row and a column that the statement reaches.
   */
  private boolean deserialize(final Document record, final ColumnSet set, final Object[] values) {
    try {
      final Binary located = record instanceof ImmutableDocument stored ? set.locate(stored) : null;
      for (int c = 0; c < set.columns.length; c++) {
        final int i = set.columns[c];
        final String property = catalogColumns.get(i).property();
        final int slot = located == null ? -1 : set.slots[c];
        if (slot < 0)
          values[i] = record.get(property);
        else {
          final int position = set.positions[slot];
          values[i] = position < 0 ? null : ((ImmutableDocument) record).getPropertyAt(located, property, position, null);
        }
      }
      return true;
    } catch (final RuntimeException e) {
      return false;
    }
  }

  /** {@link #fill} of a row from a worker: the properties it deserialized are converted, the other columns read from the record. */
  private void convert(final Object[] values, final ScannedRow row, final Document record, final ColumnSet set) {
    if (row.values == null) {
      fill(values, record, set, null);
      return;
    }
    for (final int i : set.columns) {
      final Column column = catalogColumns.get(i);
      if (column.kind() == Column.Kind.PROPERTY && column.endKey() == null)
        values[i] = Casts.fromColumn(column.fromStored(record, values[i]), column.type(), types[i]);
      else
        values[i] = read(values, record, i, null);
    }
    columnsRead += set.columns.length;
  }

  /**
   * A row on its way from a worker to the consumer. The engine counts its bytes against the read-ahead of the scan, and a record is
   * the whole page that it was read from, which holds the workers up long before the rows would.
   *
   * <p>With no record it is a row that is ready. With a record and values, they are what is stored, to be converted. With a record
   * alone, the consumer reads it as a sequential scan does. {@link #made} are the rows that the steps after the scan made of one.
   */
  private static final class ScannedRow extends ResultInternal {
    private final Document record;
    private final Object[] values;
    private final Object[][] made;
    /** How the memory of the rows is counted. */
    private final RowSize    size;
    /** Where the bucket had no record for the worker, and this thread is to look, {@code null} for a row with a record or values. */
    private final RID        missing;

    private ScannedRow(final Document record, final Object[] values) {
      this(record, values, RowSize.ANY);
    }

    private ScannedRow(final Document record, final Object[] values, final RowSize size) {
      super((Map<String, Object>) null);
      this.element = record;
      this.record = record;
      this.values = values;
      this.size = size;
      this.made = null;
      this.missing = null;
    }

    private ScannedRow(final Object[][] made, final RowSize size) {
      super((Map<String, Object>) null);
      this.record = null;
      this.values = null;
      this.size = size;
      this.made = made;
      this.missing = null;
    }

    private ScannedRow(final RID missing) {
      super((Map<String, Object>) null);
      this.record = null;
      this.values = null;
      this.size = RowSize.ANY;
      this.made = null;
      this.missing = missing;
    }

    @Override
    protected long bytesBesidesElement() {
      if (made == null)
        return values == null ? 0L : size.of(values);
      long bytes = 0;
      for (final Object[] row : made)
        bytes += size.of(row);
      return bytes;
    }
  }

  /**
   * The rows of the records that pass the scan filter and the keys of a join: the condition's columns first, then those of the keys, and
   * the rest of the row for a record that passes.
   */
  private Iterator<Object[]> filtered(final Iterator<Document> records, final Partners partners) {
    return new Iterator<>() {
      private Object[] next;

      @Override
      public boolean hasNext() {
        while (next == null && records.hasNext()) {
          final Document record = records.next();
          rowsRead.add();
          final Object[] values = new Object[types.length];
          if (scanFilter != null) {
            fill(values, record, filterSet, null);
            if (!Boolean.TRUE.equals(scanFilter.eval(values)))
              continue;
          }
          if (partners != null && partners.isTested()) {
            fill(values, record, partners.first, null);
            if (!partners.pass(values))
              continue;
            fill(values, record, partners.rest, null);
          } else
            fill(values, record, scanFilter == null ? rowSet : restSet, null);
          keepRecordId(values, record);
          next = values;
        }
        return next != null;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Object[] result = next;
        next = null;
        return result;
      }
    };
  }

  /**
   * The records of the rows, by the same access path as {@link #open()}: what {@code UPDATE} and {@code DELETE} need, because
   * they change the record behind a row. {@link #rowOf(Document)} gives the row of one of them.
   */
  public Iterator<Document> openRecords() {
    return records(true);
  }

  /** {@link #openRecords()} for a caller that is done with a record when it asks for the next: the rows of {@link #open()}. */
  Iterator<Document> readRecords() {
    return records(false);
  }

  private Iterator<Document> records(final boolean kept) {
    final TableSource decided = decided();
    if (decided != this)
      return decided.records(kept);
    return StatementGuard.over(switch (access) {
      case ID -> readById();
      case INDEX -> readByIndex(kept);
      default -> scan(kept);
    });
  }

  // ---- reading ----

  private Object[] row(final Document record, final Vertex near) {
    rowsRead.add();
    final Object[] values = new Object[types.length];
    fill(values, record, rowSet, near);
    keepRecordId(values, record);
    return values;
  }

  /**
   * Reads these columns of a record into a row. Two or more plain properties of a stored record that has not been changed are
   * located in one pass over its header, as {@code sql} does (fork issue #692); every other column is read on its own.
   */
  private void fill(final Object[] values, final Document record, final ColumnSet set, final Vertex near) {
    final Binary located = record instanceof ImmutableDocument stored ? set.locate(stored) : null;
    if (located == null)
      for (final int i : set.columns)
        values[i] = read(values, record, i, near);
    else {
      fillLocated(values, (ImmutableDocument) record, set, located, near);
      ++onePassReads;
    }
    columnsRead += set.columns.length;
  }

  /** {@link #fill} of a record whose plain properties are located in {@code located}. */
  private void fillLocated(final Object[] values, final ImmutableDocument record, final ColumnSet set, final Binary located,
      final Vertex near) {
    for (int c = 0; c < set.columns.length; c++) {
      final int i = set.columns[c];
      final int slot = set.slots[c];
      if (slot < 0)
        values[i] = read(values, record, i, near);
      else {
        final Column column = catalogColumns.get(i);
        final int position = set.positions[slot];
        final Object value = position < 0 ? null : record.getPropertyAt(located, column.property(), position, null);
        values[i] = Casts.fromColumn(column.fromStored(record, value), column.type(), types[i]);
      }
    }
  }

  /**
   * The keys of joins that a read of this table tests on each row after the condition of the scan. A row whose key cannot be read there
   * is not dropped: the join has the answer, or the error.
   */
  private final class Partners {
    private final List<JoinKeys> keys;
    /** The columns of the keys that the condition of the scan has not read, and the columns of the row after both. */
    private final ColumnSet      first;
    private final ColumnSet      rest;

    private Partners(final List<JoinKeys> keys) {
      this.keys = keys;
      final BitSet asked = new BitSet();
      for (final JoinKeys key : keys)
        IntStream.of(key.slots()).forEach(asked::set);
      final BitSet others = new BitSet();
      IntStream.of((scanFilter == null ? rowSet : restSet).columns).filter(column -> !asked.get(column)).forEach(others::set);
      if (scanFilter != null)
        IntStream.of(filterColumns).forEach(asked::clear);
      this.first = new ColumnSet(asked.stream().toArray());
      this.rest = new ColumnSet(others.stream().toArray());
    }

    /** Whether some keys still drop enough rows: without any, a row is read at once. */
    private boolean isTested() {
      for (final JoinKeys key : keys)
        if (!key.isOff())
          return true;
      return false;
    }

    private boolean pass(final Object[] row) {
      for (final JoinKeys key : keys)
        if (!key.passes(row))
          return false;
      return true;
    }
  }

  /**
   * Columns that are read from a record together, with what the one pass over a record header needs for the plain ones: the
   * dictionary ids of their properties, learned at the first stored record. Not thread safe, as its source is not.
   */
  private final class ColumnSet {
    private final int[] columns;
    /** By index in {@link #columns}, where {@link #positions} keeps the position of the column, or {@code -1}: read on its own. */
    private int[]       slots;
    /** The slot of each wanted property by its dictionary id, when the ids are low; otherwise {@link #nameIds} is set. */
    private int[]       slotByNameId;
    /** The wanted dictionary ids, ascending, the slot of each its place here. */
    private int[]       nameIds;
    private int[]       positions;

    private ColumnSet(final int[] columns) {
      this.columns = columns;
    }

    /** The content in which the positions of this record's properties were found, or {@code null}: read column by column. */
    private Binary locate(final ImmutableDocument record) {
      if (slots == null)
        prepare();
      // a lightweight edge has no record and no properties: each column is read on its own, as NULL
      if (positions == null || record instanceof LightEdge)
        return null;
      // A lazy record that an after-read event filters away fails here, as its first column would: reading that column would load
      // it again and run the event a second time (fork issue #697)
      if (!record.loadContent())
        throw new RecordNotFoundException("Cannot read a property of record " + record.getIdentity()
            + ": the record content is not available (deleted or filtered by an after-read event)", record.getIdentity());
      return slotByNameId != null ? record.locateProperties(slotByNameId, positions, positions.length)
          : record.locatePropertiesByNameId(nameIds, positions);
    }

    private void prepare() {
      slots = new int[columns.length];
      Arrays.fill(slots, -1);
      // one property is found by one walk anyway
      if (columns.length < 2)
        return;
      final Dictionary dictionary = database.getSchema().getDictionary();
      final int[] ids = new int[columns.length];
      final int[] found = new int[columns.length];
      int wanted = 0;
      for (int c = 0; c < columns.length; c++) {
        final Column column = catalogColumns.get(columns[c]);
        ids[c] = column.kind() == Column.Kind.PROPERTY ? dictionary.getIdByName(column.property(), false) : -1;
        // a name the dictionary does not know is in no record yet; the column is read by its name, as a later write can add it
        if (ids[c] >= 0)
          found[wanted++] = ids[c];
      }
      if (wanted < 2)
        return;
      Arrays.sort(found, 0, wanted);
      final int[] sorted = Arrays.copyOf(found, wanted);
      for (int c = 0; c < columns.length; c++)
        if (ids[c] >= 0)
          slots[c] = Arrays.binarySearch(sorted, ids[c]);
      positions = new int[wanted];
      final int maxId = sorted[wanted - 1];
      if (maxId < DENSE_NAME_IDS) {
        slotByNameId = new int[maxId + 1];
        Arrays.fill(slotByNameId, -1);
        for (int slot = 0; slot < wanted; slot++)
          slotByNameId[sorted[slot]] = slot;
        nameMatchLength.addAndGet(slotByNameId.length);
      } else {
        nameIds = sorted;
        nameMatchLength.addAndGet(nameIds.length);
      }
    }
  }

  /** The value of one column, and for an end that refers to a key, in a row of a walk, the record at that end in its slot. */
  private Object read(final Object[] values, final Document record, final int i, final Vertex near) {
    final Column column = catalogColumns.get(i);
    final EndKey key = column.endKey();
    final Object value;
    if (key == null)
      value = column.read(record);
    else {
      final Edge edge = record instanceof Edge found ? found : record.asEdge();
      final RID rid = column.kind() == Column.Kind.SOURCE ? edge.getOut() : edge.getIn();
      if (!isLocal(rid))
        throw new PostgreSQLEvaluationException("23503", "the link " + edge.getIdentity() + " of table \"" + edge.getTypeName()
            + "\" has no value for " + column.name() + ": the record " + rid + " is not a row of the local table \"" + key.table() + "\"");
      final Vertex end = key.endOf(edge, column, near);
      if (near != null)
        values[endRecordSlots[i]] = end;
      value = key.read(edge, column, end);
    }
    return Casts.fromColumn(value, column.type(), types[i]);
  }

  /** Puts the record id of a record in its slot, when rows have one. */
  void keepRecordId(final Object[] values, final Document record) {
    if (ownRecordSlot >= 0)
      values[ownRecordSlot] = record.getIdentity();
  }

  /** A linked record can have the same type name as a local row. Its identity, not its endpoints, says where it is stored. */
  public static boolean isLocal(final RID rid) {
    return rid == null || RID.linkOf(rid.getBucketId()) == 0;
  }

  /** Whether a record is a row of this table: of the type, or of a subtype unless the read is {@code ONLY}. */
  private boolean belongs(final Document record) {
    if (!isLocal(record.getIdentity()))
      return false;
    final String typeName = record.getTypeName();
    if (typeName == null || typeName.equals(table.name()))
      return true;
    return !only && database.getSchema().getType(typeName).instanceOf(table.name());
  }

  private Iterator<Document> scan(final boolean kept) {
    if (table.documentType() instanceof TimeSeriesType timeSeries)
      return samples(timeSeries);
    if (table.kind() == Table.Kind.EDGE && table.edgeScan() == Table.EdgeScan.VERTEX_WALK)
      return walk();
    if (range != null) {
      final Iterator<Document> narrowed = readByRange(kept);
      if (narrowed != null)
        return narrowed;
    }
    return typeRecords();
  }

  /** Every record of the type, one after the other. */
  private Iterator<Document> typeRecords() {
    final Iterator<Record> records = database.iterateType(table.name(), !only);
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return records.hasNext();
      }

      @Override
      public Document next() {
        return (Document) records.next();
      }
    };
  }

  /**
   * The samples of a time series type, each as a document that is not stored (fork issue #36). The engine hands over a row of the
   * timestamp and then the other columns in the order of the schema; {@link SeriesScan} leaves out what the {@code WHERE}
   * cannot keep, and the planner's filter on top keeps the answer right.
   */
  private Iterator<Document> samples(final TimeSeriesType type) {
    final TimeSeriesEngine engine = ((com.arcadedb.schema.LocalTimeSeriesType) type).getEngine(SecurityDatabaseUser.ACCESS.READ_RECORD);
    if (engine == null)
      throw new PostgreSQLEvaluationException("55000", "The time series engine of \"" + type.getName() + "\" is not available");
    final List<String> names = TimeSeriesGateway.columnNames(type.getTsColumns(), null);
    final Iterator<Object[]> rows;
    try {
      rows = series == null ? engine.iterateQuery(Long.MIN_VALUE, Long.MAX_VALUE, null, null) : series.read(engine, type.getTsColumns());
    } catch (final IOException e) {
      throw new PostgreSQLEvaluationException("XX000", "The samples of \"" + type.getName() + "\" cannot be read: " + e.getMessage());
    }
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return rows.hasNext();
      }

      @Override
      public Document next() {
        final Object[] row = rows.next();
        ++samplesRead;
        final MutableDocument sample = database.newDocument(type.getName());
        for (int i = 0; i < names.size() && i < row.length; i++)
          sample.set(names.get(i), valueOf(row[i]));
        return sample;
      }
    };
  }

  /**
   * A value of a sample, {@code null} where it has none (fork issue #1070): the engine holds no null for a floating point number, for
   * which {@code NaN} is the absent marker, nor for text, for which the empty text is what a sample without the value holds.
   */
  private static Object valueOf(final Object stored) {
    if (stored instanceof Double number && TimeSeriesNaN.isAbsent(number)
        || stored instanceof Float single && TimeSeriesNaN.isAbsent(single)
        || stored instanceof String text && text.isEmpty())
      return null;
    return stored;
  }

  /** The type of the table and, unless the read is {@code ONLY}, all its subtypes: the edge types a walk asks for. */
  private List<String> typeNames() {
    final List<String> names = new ArrayList<>();
    names.add(table.name());
    if (!only)
      collectSubTypes(table.documentType(), names);
    return names;
  }

  private static void collectSubTypes(final DocumentType type, final List<String> names) {
    for (final DocumentType subType : type.getSubTypes()) {
      names.add(subType.getName());
      collectSubTypes(subType, names);
    }
  }

  /** The outgoing edges of the vertices a lightweight edge can start at: nothing else sees a lightweight edge. */
  private Iterator<Document> walk() {
    final String[] edgeTypes = typeNames().toArray(new String[0]);
    final Iterator<String> fromTables = table.walkFromTables().iterator();
    return new Iterator<>() {
      private Iterator<Record> vertices;
      private Iterator<Edge>   edges = Collections.emptyIterator();
      private Document         next;

      private boolean advance() {
        try {
          return walkOn();
        } catch (final SecurityException e) {
          // the engine refuses a read of the vertices, whose table the statement need not mention: the refusal names the table of
          // the statement, as PostgreSQL does (fork issue #870). Without the engine's as its cause, whose text a surface would repeat
          throw new SecurityException("permission denied for table " + table.name());
        }
      }

      private boolean walkOn() {
        while (true) {
          if (edges.hasNext()) {
            final Edge edge = edges.next();
            if (belongs(edge)) {
              next = edge;
              return true;
            }
          } else if (vertices != null && vertices.hasNext()) {
            final Vertex vertex = (Vertex) vertices.next();
            edges = vertex.getEdges(Vertex.DIRECTION.OUT, edgeTypes).iterator();
          } else if (fromTables.hasNext())
            vertices = database.iterateType(fromTables.next(), true);
          else
            return false;
        }
      }

      @Override
      public boolean hasNext() {
        return next != null || advance();
      }

      @Override
      public Document next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Document result = next;
        next = null;
        return result;
      }
    };
  }

  private Iterator<Document> readById() {
    // a character(n) is compared with the text of an id without its spaces
    if (!(toIndexKey(key.eval(NO_ROW), Type.STRING) instanceof String text))
      return Collections.emptyIterator();
    final Record record;
    try {
      final RID rid = new RID(text);
      if (!isLocal(rid))
        return Collections.emptyIterator();
      record = database.lookupByRID(rid, true);
    } catch (final RuntimeException e) {
      // not a record id, or a record that does not exist: no row has this id
      return Collections.emptyIterator();
    }
    if (record instanceof Document document && belongs(document))
      return Collections.singletonList(document).iterator();
    return Collections.emptyIterator();
  }

  private Iterator<Document> readByIndex(final boolean kept) {
    if (prefix != null)
      return readByIndexPrefix(kept);
    final DocumentType type = table.documentType();
    final TypeIndex index = keyIndex(type, keyColumn.property());
    if (index == null)
      return scan(kept);
    final Object[] indexKeys = singleKey(type);
    if (indexKeys == null)
      return Collections.emptyIterator();
    // the entries and their records are read from one commit, as in LinkKeys and in ON CONFLICT (fork issue #371)
    return documents(ConsistentKeyLookup.get(database, index, indexKeys));
  }

  /** The key as the index of a property of this type holds it, or {@link #NO_MATCH} when no value of the type is equal. */
  private static Object toIndexKey(final Object value, final Type propertyType) {
    if (propertyType == Type.STRING)
      return value instanceof String ? value : value instanceof EnumValue label ? label.label()
          : value instanceof PaddedText padded ? padded.text() : NO_MATCH;
    if (propertyType == Type.DATE)
      return value instanceof LocalDate ? value : NO_MATCH;
    if (IndexRange.isTime(propertyType)) {
      // an instant is stored as its time in UTC
      final LocalDateTime time = value instanceof LocalDateTime local ? local : value instanceof OffsetDateTime instant
          ? instant.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime() : null;
      // the index has the precision of the property, a record from before the property had it can have more: the caller compares the record
      return time == null ? NO_MATCH : time.truncatedTo(DateUtils.getPrecisionFromType(propertyType));
    }
    final long number;
    if (value instanceof Number integral && !(value instanceof BigDecimal) && !(value instanceof Float)
        && !(value instanceof Double))
      number = integral.longValue();
    else
      return NO_MATCH;
    if (propertyType == Type.INTEGER)
      return number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE ? (Object) (int) number : NO_MATCH;
    if (propertyType == Type.SHORT)
      return number >= Short.MIN_VALUE && number <= Short.MAX_VALUE ? (Object) (short) number : NO_MATCH;
    return number;
  }
}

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

import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedColumnException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.schema.DocumentType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A type of the schema as a table of the relational view. A {@code Table} is an immutable snapshot, built by
 * {@link RelationalCatalog}.
 * <ul>
 * <li>A document or vertex type is a table of the record id ({@code id} or {@code rid}, see {@link RelationalCatalog}) and one
 * column per declared property.</li>
 * <li>An edge type is a table of the record id, {@code source_id}, {@code target_id} and one column per declared property, one row
 * per edge record whether or not the type is bidirectional. A lightweight edge has no record, so a table of lightweight edges has
 * no {@code rid}: see {@link EdgeStorage}.</li>
 * <li>The columns are the synthetic ones first, then the properties of the supertypes in the order of the supertypes, then the
 * properties of the type itself, each group sorted by name. The engine keeps declared properties in a hash map and records no
 * declaration order, so this is the only order that is the same for every database and every run.</li>
 * <li>A table made by {@code CREATE TABLE} has its columns in the declared order, which its {@link TableDefinition} keeps, then
 * the record id, which is hidden: {@link #insertColumns()} leaves it out, and {@link #listedColumns()} has it only when a foreign
 * key refers to it.</li>
 * <li>The table of a supertype has the rows of its subtypes, and only the columns declared on it. {@code FROM ONLY t} has the rows of
 * {@code t} itself: {@link #superTables()} and {@link #subTables()} say how the tables are related, and {@link #documentType()} is
 * what a scan asks for the buckets of the type with and without its subtypes.</li>
 * <li>A subtype table has the columns of its supertypes too, and its foreign keys with them.</li>
 * </ul>
 */
public final class Table {
  public enum Kind {
    DOCUMENT, VERTEX, EDGE
  }

  /**
   * How the edges of an edge table are stored, which decides whether the table has a {@code rid} and how a scan has to read it.
   * The rule is the engine's own ({@code EdgeType.holdsLightweightEdges}): a scan of the buckets of a type can miss edges that the
   * graph holds when the type or one of its subtypes stores them without a record.
   */
  public enum EdgeStorage {
    /** Every edge has a record: the table has {@code rid}, and a bucket scan reads all of it. */
    REGULAR,
    /** Every edge is lightweight: no {@code rid}, only {@code source_id} and {@code target_id}, and only a walk reads all of it. */
    LIGHTWEIGHT,
    /** Some edges have a record and some do not (a type with a lightweight subtype, or a regular type with lightweight subtypes):
     * {@code rid} is nullable and has no primary key, and only a walk reads all of it. */
    MIXED
  }

  /** How a scan has to read an edge table. */
  public enum EdgeScan {
    /** Scan the buckets of the edge type, polymorphic or not. */
    BUCKETS,
    /** Walk the outgoing edges of the vertices of {@link Table#walkFromTables()}: a bucket scan would miss lightweight edges. */
    VERTEX_WALK
  }

  /** A primary key or a unique key: a name, as PostgreSQL would name it, and the columns. */
  public record Key(String name, List<String> columns) {
  }

  /** What a foreign key does when the row it refers to is deleted, or when the key of that row is changed. */
  public enum Action {
    /** Refused while a row refers to it. For a key of the {@code postgresql} language, its writes check it. */
    NO_ACTION("NO ACTION"),
    /** As {@link #NO_ACTION} here; PostgreSQL gives the refusal of a delete a SQLSTATE of its own, {@code 23001}. */
    RESTRICT("RESTRICT"),
    /** The referring row goes with a delete, and shows the new key after a change of it. */
    CASCADE("CASCADE");

    private final String sql;

    Action(final String sql) {
      this.sql = sql;
    }

    /** The action as a statement and {@code information_schema} write it. */
    public String sql() {
      return sql;
    }

    /** The action that the text names, in any case; {@code null} when it names none of these. */
    static Action named(final String text) {
      for (final Action action : values())
        if (action.sql.equalsIgnoreCase(text))
          return action;
      return null;
    }
  }

  /**
   * A foreign key: the {@code columns} of this table refer to the {@code referencedColumns} of the {@code referencedTable}, which
   * are a key of that table. The ends of an edge and the {@code LINK} columns hold record ids, so they refer to the record id
   * column ({@link Table#identityColumn()}, {@code rid}), which is the primary key of a table that has no property {@code id} of
   * its own and a unique key of one that has; an end of an edge that declares it refers to another column that is alone a unique
   * key ({@code end}). A foreign key that the type declares ({@code declared}) refers to a key over properties.
   */
  public record ForeignKey(String name, List<String> columns, String referencedTable, List<String> referencedColumns, Origin origin,
      com.arcadedb.schema.ForeignKey declared, EndKey end, Set<String> onlyIn) {
    public enum Origin {
      /** A {@code LINK} property: a many-to-one reference to the type it links to. */
      LINK_PROPERTY,
      /** {@code source_id}, from the declared source table of the edge type. */
      EDGE_SOURCE,
      /** {@code target_id}, from the declared target table of the edge type. */
      EDGE_TARGET,
      /** {@code source_id} or {@code target_id} with nothing declared, from the records of the edges (fork issue #1098). */
      EDGE_INFERRED,
      /** A foreign key declared on the type, which the engine checks (fork issue #228). It refers to a key over properties. */
      DECLARED
    }

    ForeignKey(final String name, final List<String> columns, final String referencedTable, final List<String> referencedColumns,
        final Origin origin) {
      this(name, columns, referencedTable, referencedColumns, origin, null, null, null);
    }

    /**
     * Whether this is an end of an edge whose links go with the record they end at, {@code ON DELETE CASCADE}: every end that
     * holds record ids, and an end that refers to a key unless it declares another rule.
     */
    public boolean cascadesOnDelete() {
      return origin == Origin.EDGE_INFERRED
          || (origin == Origin.EDGE_SOURCE || origin == Origin.EDGE_TARGET) && (end == null || end.onDelete() == Action.CASCADE);
    }

    /** When the key is checked (fork issue #958): only a key that the type declares can be deferrable. */
    public com.arcadedb.schema.ForeignKey.Deferral deferral() {
      return declared == null ? com.arcadedb.schema.ForeignKey.Deferral.NOT_DEFERRABLE : declared.deferral();
    }

    /** The {@code delete_rule} of {@code information_schema.referential_constraints}. */
    public String deleteRule() {
      return declared != null ? rule(declared.onDelete()) : end != null ? end.onDelete().sql()
          : cascadesOnDelete() ? "CASCADE" : "NO ACTION";
    }

    /** The {@code update_rule} of {@code information_schema.referential_constraints}. */
    public String updateRule() {
      return declared != null ? rule(declared.onUpdate()) : end != null ? end.onUpdate().sql() : "NO ACTION";
    }

    private static String rule(final com.arcadedb.schema.ForeignKey.Action action) {
      return action.name().replace('_', ' ');
    }

    /**
     * Whether the engine holds the key. It holds the declared ends of an edge. It does not hold a {@code LINK} property: the record
     * a link points at can be deleted and the link stays, so the key is {@code NOT ENFORCED}. Nor does it hold a key read from
     * the records: a later edge may end at another type.
     */
    public boolean enforced() {
      return origin != Origin.LINK_PROPERTY && origin != Origin.EDGE_INFERRED;
    }
  }

  /**
   * What the ends of an edge table declare beyond the tables they refer to (fork issue #213).
   *
   * @param source the key {@code source_id} refers to, {@code null} for the record id
   * @param target the key {@code target_id} refers to, {@code null} for the record id
   * @param broken why a declared key cannot be followed, {@code null} when there is no such reason
   */
  public record Ends(EndKey source, EndKey target, String broken) {
    static final Ends NONE = new Ends(null, null, null);
  }

  private final Ends                ends;
  private final boolean             referencedByKey;
  private final boolean             ridListedByInference;
  private final String              name;
  private final Kind                kind;
  private final DocumentType        documentType;
  private final List<Column>        columns;
  private final Map<String, Column> columnsByName;
  private final Key                 primaryKey;
  private final List<Key>           uniqueKeys;
  private final List<Set<String>>   uniqueIndexes;
  private final List<ForeignKey>    foreignKeys;
  private final List<String>        superTables;
  private final List<String>        subTables;
  private final EdgeStorage         edgeStorage;
  private final String              sourceTable;
  private final String              targetTable;
  private final List<String>        walkFromTables;
  private final Column              identityColumn;

  Table(final String name, final Kind kind, final DocumentType documentType, final List<Column> columns, final Key primaryKey,
      final List<Key> uniqueKeys, final List<ForeignKey> foreignKeys, final List<String> superTables, final List<String> subTables,
      final EdgeStorage edgeStorage, final String sourceTable, final String targetTable, final List<String> walkFromTables,
      final Ends ends, final boolean referencedByKey, final boolean ridListedByInference) {
    this.ends = Objects.requireNonNull(ends);
    this.referencedByKey = referencedByKey;
    this.ridListedByInference = ridListedByInference;
    this.name = Objects.requireNonNull(name);
    this.kind = Objects.requireNonNull(kind);
    this.documentType = Objects.requireNonNull(documentType);
    this.columns = List.copyOf(columns);
    final Map<String, Column> byName = new LinkedHashMap<>();
    for (final Column column : columns)
      byName.put(column.name(), column);
    this.columnsByName = Map.copyOf(byName);
    this.primaryKey = primaryKey;
    this.uniqueKeys = List.copyOf(uniqueKeys);
    this.uniqueIndexes = uniqueIndexes(documentType, columns);
    this.foreignKeys = List.copyOf(foreignKeys);
    this.superTables = List.copyOf(superTables);
    this.subTables = List.copyOf(subTables);
    this.edgeStorage = edgeStorage;
    this.sourceTable = sourceTable;
    this.targetTable = targetTable;
    this.walkFromTables = List.copyOf(walkFromTables);
    Column identity = null;
    for (final Column column : columns)
      if (identity == null && column.kind() == Column.Kind.IDENTITY)
        identity = column;
    this.identityColumn = identity;
  }

  /** The columns of each unique index over the whole table, whether or not it is a constraint. */
  private static List<Set<String>> uniqueIndexes(final DocumentType type, final List<Column> columns) {
    final Set<String> properties = new HashSet<>();
    for (final Column column : columns)
      if (column.kind() == Column.Kind.PROPERTY)
        properties.add(column.name());
    final List<Set<String>> indexes = new ArrayList<>();
    for (final TypeIndex index : type.getAllIndexes(true))
      try {
        // a partial index is unique only among the rows of its condition
        if (index.isUniqueIfPresent() && index.getCondition() == null && properties.containsAll(index.getPropertyNames()))
          indexes.add(Set.copyOf(index.getPropertyNames()));
      } catch (final RuntimeException e) {
        // an index that a concurrent DDL is creating or dropping says nothing about this snapshot
      }
    return List.copyOf(indexes);
  }

  /**
   * Whether at most one row has any one value of these columns: they hold all the columns of the primary key, of a unique key, or of
   * a unique index. A unique index that {@code CREATE UNIQUE INDEX} made is no constraint and no {@link #uniqueKeys() key} of the
   * catalog, but it bounds the rows of a join as much as one.
   */
  public boolean isUniqueOver(final Set<String> names) {
    if (primaryKey != null && names.containsAll(primaryKey.columns()))
      return true;
    for (final Key key : uniqueKeys)
      if (names.containsAll(key.columns()))
        return true;
    for (final Set<String> index : uniqueIndexes)
      if (names.containsAll(index))
        return true;
    for (final String name : names)
      if (keyOn(List.of(name)) != null)
        return true;
    return false;
  }

  /** This table with only these of its foreign keys. */
  Table withForeignKeys(final List<ForeignKey> keys) {
    if (keys.equals(foreignKeys))
      return this;
    return new Table(name, kind, documentType, columns, primaryKey, uniqueKeys, keys, superTables, subTables, edgeStorage,
        sourceTable, targetTable, walkFromTables, ends, referencedByKey, ridListedByInference);
  }

  /**
   * This table with a hidden column that holds a fingerprint of the stored record ({@link Column#contentOf}): how a write that
   * joins its table with others finds out that a row changed since the join read it (fork issue #747).
   */
  public Table withContentColumn() {
    final List<Column> all = new ArrayList<>(columns);
    all.add(new Column(Column.CONTENT, ColumnType.INT8, true, Column.Kind.CONTENT, null, false).hide(false));
    return new Table(name, kind, documentType, all, primaryKey, uniqueKeys, foreignKeys, superTables, subTables, edgeStorage,
        sourceTable, targetTable, walkFromTables, ends, referencedByKey, ridListedByInference);
  }

  /** This table as a planner sees it without one column: the test of whether a view still plans (fork issue #555). */
  Table withoutColumn(final String column) {
    return new Table(name, kind, documentType, columns.stream().filter(each -> !each.name().equals(column)).toList(), primaryKey,
        uniqueKeys, foreignKeys, superTables, subTables, edgeStorage, sourceTable, targetTable, walkFromTables, ends, referencedByKey, ridListedByInference);
  }

  /** This table with no column left out of {@code *}. */
  Table withShownColumns() {
    return new Table(name, kind, documentType, columns.stream().map(Column::show).toList(), primaryKey, uniqueKeys, foreignKeys,
        superTables, subTables, edgeStorage, sourceTable, targetTable, walkFromTables, ends, referencedByKey, ridListedByInference);
  }

  /** This table without its primary key, which a grouping query may rely on to read the other columns (fork issue #555). */
  Table withoutPrimaryKey() {
    return new Table(name, kind, documentType, columns, null, uniqueKeys, foreignKeys, superTables, subTables, edgeStorage,
        sourceTable, targetTable, walkFromTables, ends, referencedByKey, ridListedByInference);
  }

  /** What the ends of an edge table declare about keys; no key and nothing broken for every other table. */
  public Ends ends() {
    return ends;
  }

  /** Whether an end of some edge table refers to a key of this table or of a supertype of it: its rows can be the end of such a link. */
  public boolean isReferencedByKey() {
    return referencedByKey;
  }

  /**
   * Why a statement cannot read or write this table, {@code null} when it can: a declaration of the key an end refers to that names
   * no unique column anymore (fork issue #213).
   */
  public String broken() {
    return ends.broken();
  }

  /** The name of the table: the name of its type, exactly. */
  public String name() {
    return name;
  }

  public Kind kind() {
    return kind;
  }

  /** The type behind the table, for the layer that reads its records: its buckets with and without its subtypes. */
  public DocumentType documentType() {
    return documentType;
  }

  /** The columns in order, see the class comment. */
  public List<Column> columns() {
    return columns;
  }

  /**
   * The column that holds the record id as text and that the catalog knows it by: {@code id}, or {@code rid}, see
   * {@link RelationalCatalog} (fork issues #240 and #1097). {@code null} when the table has none: a lightweight edge table (no
   * record), a time series table, and a table whose type takes the name with a property of its own.
   */
  public Column identityColumn() {
    return identityColumn;
  }

  /**
   * The primary key or the unique key over exactly these columns, in this order; {@code null} when there is none. A record id that
   * the catalog does not list ({@link Column#isListed()}) is unique too, although no view lists it as a key.
   */
  public Key keyOn(final List<String> keyColumns) {
    if (primaryKey != null && primaryKey.columns().equals(keyColumns))
      return primaryKey;
    for (final Key key : uniqueKeys)
      if (key.columns().equals(keyColumns))
        return key;
    if (keyColumns.size() == 1) {
      final Column column = columnsByName.get(keyColumns.get(0));
      if (column != null && column.kind() == Column.Kind.IDENTITY && !column.isListed())
        return new Key(name + "_" + column.name() + "_key", keyColumns);
    }
    return null;
  }

  /**
   * Whether a name reads the column before one of the same name that is not, and before a column of a query around: every column
   * that the catalog lists, and the {@code rid} beside {@code id}, which only the catalog and {@code *} leave out. A {@code rid}
   * that the catalog lists for an inferred foreign key alone binds as if it did not: the data changes no statement (fork issue
   * #1098).
   */
  public boolean bindsAsListed(final Column column) {
    return column.kind() == Column.Kind.IDENTITY && (column != identityColumn || column.isListed() && !ridListedByInference)
        || column.kind() != Column.Kind.IDENTITY && column.isListed();
  }

  /** The columns that the catalog views show ({@link Column#isListed()}). */
  public List<Column> listedColumns() {
    return columns.stream().allMatch(Column::isListed) ? columns : columns.stream().filter(Column::isListed).toList();
  }

  /** The columns that an {@code INSERT} without a column list fills, in order: every column but a hidden one. */
  public List<Column> insertColumns() {
    // a record id shown as id is in * and still takes no value (fork issue #1097)
    if (identityColumn == null)
      return columns;
    final boolean asId = !identityColumn.isHidden() && Column.ID.equals(identityColumn.name())
        && columns.stream().anyMatch(column -> column.kind() != Column.Kind.IDENTITY);
    return columns.stream().filter(column -> !column.isHidden() && !(asId && column == identityColumn)).toList();
  }

  /**
   * The column the identifier names, {@code null} when there is none.
   *
   * @throws PostgreSQLAmbiguousIdentifierException when an unquoted name matches several columns that differ only in case
   */
  public Column findColumn(final Identifier identifier) {
    return Identifiers.resolve(identifier, columnsByName, PostgreSQLAmbiguousIdentifierException::column);
  }

  /**
   * The column the identifier names.
   *
   * @throws PostgreSQLUndefinedColumnException      (SQLSTATE {@code 42703}, with a hint) when the table has no such column, which
   *                                                 includes a property that records carry and the schema does not declare
   * @throws PostgreSQLAmbiguousIdentifierException  (SQLSTATE {@code 42702}) see {@link #findColumn}
   */
  public Column column(final Identifier identifier) {
    final Column column = findColumn(identifier);
    if (column == null)
      throw new PostgreSQLUndefinedColumnException(identifier.text(), name,
          columns.stream().filter(each -> each.kind() != Column.Kind.CONTENT
              && (each.kind() != Column.Kind.IDENTITY || each == identityColumn)).map(Column::name).toList(),
          identityColumn != null && PostgreSQLCatalogException.isId(identifier.text(), identifier.quoted()));
    return column;
  }

  /** {@link #column(Identifier)} of an unquoted name. */
  public Column column(final String unquotedName) {
    return column(Identifier.unquoted(unquotedName));
  }

  /**
   * The primary key, {@code null} when the table has none. For a document, a vertex and an edge with records that
   * {@code CREATE TABLE} did not make: the property {@code id} when the type has one with a unique index on it alone, else the
   * identity column ({@code rid}, see {@link #identityColumn()}); {@code (source_id, target_id)} for a lightweight edge table of a
   * type declared {@code UNIQUE} that has no subtypes; none for any other lightweight edge table, for a {@link EdgeStorage#MIXED}
   * one and for a table that has no identity column. A table made by {@code CREATE TABLE} has the primary key it declared.
   */
  public Key primaryKey() {
    return primaryKey;
  }

  /**
   * The unique keys that are not the primary key: the unique indexes of the type on declared properties (key indexes only, not
   * full text, vector, geospatial or columnar ones), {@code (source_id, target_id)} for a regular edge type declared
   * {@code UNIQUE}, and the identity column when the primary key is the property {@code id}: the record id is unique too, and the
   * foreign keys of the edge tables and of the {@code LINK} properties refer to it.
   */
  public List<Key> uniqueKeys() {
    return uniqueKeys;
  }

  /**
   * The foreign keys, in the order {@code source_id}, {@code target_id}, then the {@code LINK} columns in column order.
   * The two keys of an edge table come only from the endpoint tables declared on the edge type ({@link EdgeEndpoints}), never from
   * the data: there is none for an endpoint that is not declared, or that names a type that is not a vertex type. A {@code LINK}
   * property gives one when the type it links to is declared and is a table with an identity column that is a key. Both refer to
   * the identity column {@code rid} of the other table.
   */
  public List<ForeignKey> foreignKeys() {
    return foreignKeys;
  }

  /** The names of the tables of the direct supertypes. */
  public List<String> superTables() {
    return superTables;
  }

  /** The names of the tables of the direct subtypes: the rows of these are in this table too, and not in {@code FROM ONLY}. */
  public List<String> subTables() {
    return subTables;
  }

  /** How the edges are stored, {@code null} for a table that is not an edge table. */
  public EdgeStorage edgeStorage() {
    return edgeStorage;
  }

  /**
   * How a scan has to read the table, {@code null} for a table that is not an edge table: the buckets for an edge table with
   * records only, a walk over vertices as soon as a lightweight edge is possible, because a bucket scan would miss them.
   * This is data for the scan layer, which implements both.
   */
  public EdgeScan edgeScan() {
    return edgeStorage == null ? null : edgeStorage == EdgeStorage.REGULAR ? EdgeScan.BUCKETS : EdgeScan.VERTEX_WALK;
  }

  /**
   * The vertex tables whose outgoing edges a {@link EdgeScan#VERTEX_WALK} has to walk: the declared source table when there is one,
   * else every vertex table that has no vertex supertype (a walk over a supertype table reads its subtypes too). Empty when the
   * scan is {@link EdgeScan#BUCKETS} and for a table that is not an edge table.
   */
  public List<String> walkFromTables() {
    return walkFromTables;
  }

  /** The declared source table of an edge table, {@code null} when it is not declared (or not a vertex table). */
  public String sourceTable() {
    return sourceTable;
  }

  /** The declared target table of an edge table, {@code null} when it is not declared (or not a vertex table). */
  public String targetTable() {
    return targetTable;
  }

  @Override
  public String toString() {
    return kind + " " + name + " " + columns;
  }
}

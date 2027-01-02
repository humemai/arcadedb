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

import com.arcadedb.schema.EdgeType;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.Schema;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The OIDs of the objects of a database, the one place that gives them (fork issue #1011): the {@code postgresql} language reads
 * them for {@code regclass}, {@code regtype} and {@code regnamespace}, and the catalog of the PostgreSQL wire protocol lists
 * them, so both say the same number for the same object. An OID is derived from the name, so it stays while the object keeps its
 * name.
 */
public final class CatalogOids {
  public static final int FIRST_USER_OID         = 16384;
  public static final int SPACE                  = 1_000_000;
  public static final int PG_CATALOG_NAMESPACE   = 11;
  public static final int PUBLIC_NAMESPACE       = 2200;
  public static final int INFORMATION_NAMESPACE  = 13293;

  private CatalogOids() {
  }

  /** The OIDs that PostgreSQL gives its built-in types, which the wire protocol announces; {@code vector} has one of our own. */
  public static final class Types {
    public static final int BOOL = 16;
    public static final int BOOL_ARRAY = 1000;
    public static final int INT2 = 21;
    public static final int INT2_ARRAY = 1005;
    public static final int INT4 = 23;
    public static final int INT4_ARRAY = 1007;
    public static final int INT8 = 20;
    public static final int INT8_ARRAY = 1016;
    public static final int NUMERIC = 1700;
    public static final int NUMERIC_ARRAY = 1231;
    public static final int FLOAT4 = 700;
    public static final int FLOAT4_ARRAY = 1021;
    public static final int FLOAT8 = 701;
    public static final int FLOAT8_ARRAY = 1022;
    public static final int TEXT = 25;
    public static final int TEXT_ARRAY = 1009;
    public static final int VARCHAR = 1043;
    public static final int VARCHAR_ARRAY = 1015;
    public static final int BPCHAR = 1042;
    public static final int BPCHAR_ARRAY = 1014;
    public static final int NAME = 19;
    public static final int NAME_ARRAY = 1003;
    public static final int DATE = 1082;
    public static final int DATE_ARRAY = 1182;
    public static final int TIME = 1083;
    public static final int TIME_ARRAY = 1183;
    public static final int TIMESTAMP = 1114;
    public static final int TIMESTAMP_ARRAY = 1115;
    public static final int TIMESTAMPTZ = 1184;
    public static final int TIMESTAMPTZ_ARRAY = 1185;
    public static final int INTERVAL = 1186;
    public static final int INTERVAL_ARRAY = 1187;
    public static final int JSON = 114;
    public static final int JSON_ARRAY = 199;
    public static final int JSONB = 3802;
    public static final int JSONB_ARRAY = 3807;
    public static final int JSONPATH = 4072;
    public static final int JSONPATH_ARRAY = 4073;
    public static final int BYTEA = 17;
    public static final int BYTEA_ARRAY = 1001;
    public static final int UUID = 2950;
    public static final int UUID_ARRAY = 2951;
    public static final int OID = 26;
    public static final int OID_ARRAY = 1028;
    public static final int REGCLASS = 2205;
    public static final int REGCLASS_ARRAY = 2210;
    public static final int REGTYPE = 2206;
    public static final int REGTYPE_ARRAY = 2211;
    public static final int REGNAMESPACE = 4089;
    public static final int REGNAMESPACE_ARRAY = 4090;
    public static final int VOID = 2278;
    public static final int VECTOR = 1_100_001;

    private Types() {
    }
  }

  /**
   * A built-in type.
   *
   * @param oid   its OID
   * @param array the OID of its array type, 0 for none
   */
  public record Type(int oid, int array) {
  }

  /** The built-in types that the language names, by their name in {@code pg_type}. */
  public static final Map<String, Type> BUILT_IN_TYPES = builtInTypes();

  private static Map<String, Type> builtInTypes() {
    final Map<String, Type> types = new LinkedHashMap<>();
    types.put("bool", new Type(Types.BOOL, Types.BOOL_ARRAY));
    types.put("int2", new Type(Types.INT2, Types.INT2_ARRAY));
    types.put("int4", new Type(Types.INT4, Types.INT4_ARRAY));
    types.put("int8", new Type(Types.INT8, Types.INT8_ARRAY));
    types.put("numeric", new Type(Types.NUMERIC, Types.NUMERIC_ARRAY));
    types.put("float4", new Type(Types.FLOAT4, Types.FLOAT4_ARRAY));
    types.put("float8", new Type(Types.FLOAT8, Types.FLOAT8_ARRAY));
    types.put("text", new Type(Types.TEXT, Types.TEXT_ARRAY));
    types.put("varchar", new Type(Types.VARCHAR, Types.VARCHAR_ARRAY));
    types.put("bpchar", new Type(Types.BPCHAR, Types.BPCHAR_ARRAY));
    types.put("name", new Type(Types.NAME, Types.NAME_ARRAY));
    types.put("date", new Type(Types.DATE, Types.DATE_ARRAY));
    types.put("time", new Type(Types.TIME, Types.TIME_ARRAY));
    types.put("timestamp", new Type(Types.TIMESTAMP, Types.TIMESTAMP_ARRAY));
    types.put("timestamptz", new Type(Types.TIMESTAMPTZ, Types.TIMESTAMPTZ_ARRAY));
    types.put("interval", new Type(Types.INTERVAL, Types.INTERVAL_ARRAY));
    types.put("json", new Type(Types.JSON, Types.JSON_ARRAY));
    types.put("jsonb", new Type(Types.JSONB, Types.JSONB_ARRAY));
    types.put("jsonpath", new Type(Types.JSONPATH, Types.JSONPATH_ARRAY));
    types.put("bytea", new Type(Types.BYTEA, Types.BYTEA_ARRAY));
    types.put("uuid", new Type(Types.UUID, Types.UUID_ARRAY));
    types.put("oid", new Type(Types.OID, Types.OID_ARRAY));
    types.put("regclass", new Type(Types.REGCLASS, Types.REGCLASS_ARRAY));
    types.put("regtype", new Type(Types.REGTYPE, Types.REGTYPE_ARRAY));
    types.put("regnamespace", new Type(Types.REGNAMESPACE, Types.REGNAMESPACE_ARRAY));
    types.put("void", new Type(Types.VOID, 0));
    types.put("vector", new Type(Types.VECTOR, 0));
    return Collections.unmodifiableMap(types);
  }

  private static int of(final String key) {
    return FIRST_USER_OID + Math.floorMod(key.hashCode(), SPACE);
  }

  /** A table or a view. */
  public static int relation(final String name) {
    return of(name);
  }

  public static int rowType(final String relation) {
    return of("pg_type:" + relation);
  }

  /** The default of a column, its {@code pg_attrdef.oid}. */
  public static int attributeDefault(final String relation, final String column) {
    return of("pg_attrdef:" + relation + ":" + column);
  }

  public static int rule(final String view) {
    return of("pg_rewrite:" + view);
  }

  public static int sequence(final String name) {
    return of("pg_sequence:" + name);
  }

  public static int enumType(final String name) {
    return of("pg_type:enum:" + name);
  }

  public static int enumLabel(final String type, final String label) {
    return of("pg_enum:" + type + ":" + label);
  }

  /** The array type of the row type or enum type with {@code elementOid}. */
  public static int arrayType(final int elementOid) {
    return of("pg_type:array:" + elementOid);
  }

  /**
   * The OID of an object that must not share one with those in {@code used}, to which it is added: the one of its key, or the next
   * free one. An index and a constraint are numbered this way, after the types.
   */
  public static int free(final String key, final Set<Integer> used) {
    int oid = of(key);
    while (!used.add(oid))
      oid = FIRST_USER_OID + (oid - FIRST_USER_OID + 1) % SPACE;
    return oid;
  }

  /**
   * An index of the relational view.
   *
   * @param type          the type of the table
   * @param key           the primary key or the unique key that it backs, {@code null} for another index
   * @param index         the index of the engine, {@code null} for a key over the record id and for a {@code gin} index of
   *                      {@code jsonb}, which have none
   * @param declared      what {@code CREATE INDEX} said of it, {@code null} for a key and for an index that no statement named
   * @param name          its name in the view
   * @param shown         its columns, as the view names them
   * @param constraintOid the OID of the constraint that it backs, 0 for none
   */
  public record Index(DocumentType type, Table.Key key, TypeIndex index, DeclaredIndexes.Index declared, String name,
                      List<String> shown, int oid, int constraintOid) {
  }

  /**
   * The indexes of the relational view in the order in which they are numbered: for each table, in the order of {@code types}, its
   * keys, then its other indexes by the name of the engine, then its partial unique indexes, then its {@code gin} indexes of
   * {@code jsonb}.
   *
   * @param types  the types with a table that the user can read, in name order
   * @param tables the table of each type, by the name of the type
   * @param used   the OIDs that are taken, at first those of the types
   */
  public static List<Index> indexes(final List<DocumentType> types, final Map<String, Table> tables, final Set<Integer> used) {
    final List<Index> result = new ArrayList<>();
    for (final DocumentType type : types) {
      final Table table = tables.get(type.getName());
      if (table != null)
        indexesOf(type, table, used, result);
    }
    return result;
  }

  private static void indexesOf(final DocumentType type, final Table table, final Set<Integer> used, final List<Index> result) {
    final Map<String, String> shownByProperty = new HashMap<>();
    for (final Column column : table.listedColumns()) {
      if (column.property() != null)
        shownByProperty.put(column.property(), column.name());
    }
    // the endpoints of a UNIQUE edge type are backed by an index over the two properties the view does not list as columns
    if (type instanceof EdgeType) {
      shownByProperty.put("@out", EdgeEndpoints.sourceColumn(type));
      shownByProperty.put("@in", EdgeEndpoints.targetColumn(type));
    }

    final List<TypeIndex> indexes = new ArrayList<>(type.getAllIndexes(false));
    // a DROP INDEX of a transaction block is yet to drop these
    indexes.removeIf(DroppedIndexes::hides);
    indexes.sort(Comparator.comparing(TypeIndex::getName));

    final List<Table.Key> keys = new ArrayList<>();
    if (table.primaryKey() != null)
      keys.add(table.primaryKey());
    keys.addAll(table.uniqueKeys());

    // the unique index behind each key, by the columns it covers
    final Map<List<String>, TypeIndex> backing = new HashMap<>();
    final Set<TypeIndex> backs = new HashSet<>();
    for (final TypeIndex index : indexes)
      try {
        if (!index.isUniqueIfPresent()
            || index.getType() != Schema.INDEX_TYPE.LSM_TREE && index.getType() != Schema.INDEX_TYPE.HASH)
          continue;
        final List<String> shown = new ArrayList<>();
        for (final String property : index.getPropertyNames()) {
          final String column = shownByProperty.get(property);
          if (column == null) {
            shown.clear();
            break;
          }
          shown.add(column);
        }
        if (!shown.isEmpty() && keys.stream().anyMatch(key -> key.columns().equals(shown)) && backing.putIfAbsent(shown, index) == null)
          backs.add(index);
      } catch (final RuntimeException e) {
        // an index that a concurrent statement is creating or dropping is not a key of this snapshot
      }

    for (final Table.Key key : keys) {
      final int oid = free("index:" + key.name(), used);
      result.add(new Index(type, key, backing.get(key.columns()), null, key.name(), key.columns(), oid,
          free("constraint:" + key.name(), used)));
    }

    final List<ForeignKey> foreign = declaredForeignKeys(type);
    final Map<String, DeclaredIndexes.Index> named = DeclaredIndexes.of(type);
    for (final TypeIndex index : indexes)
      if (!backs.contains(index) && !madeForForeignKey(index, foreign, named.values()))
        addIndex(type, index, named, shownByProperty, used, result);

    // a partial unique index is kept apart from the indexes of the type, so it is found by the name that made it (fork issue #978)
    for (final Map.Entry<String, DeclaredIndexes.Index> each : named.entrySet()) {
      final DeclaredIndexes.Index declared = each.getValue();
      if (!declared.partial())
        continue;
      final TypeIndex index = DeclaredIndexes.partialIndexOf(type, declared.columns(), declared.predicate());
      if (index != null && index.getTypeName().equals(type.getName()))
        addIndex(type, index, Map.of(each.getKey(), declared), shownByProperty, used, result);
    }

    // a gin index over jsonb columns is a name with no index of the engine behind it (fork issue #411)
    for (final Map.Entry<String, DeclaredIndexes.Index> each : named.entrySet())
      if (each.getValue().declaredOnly())
        result.add(new Index(type, null, null, each.getValue(), each.getKey(), each.getValue().columns(),
            free("index:" + each.getKey(), used), 0));
  }

  /** Adds an index that is no key of the view, unless it is being dropped. */
  private static void addIndex(final DocumentType type, final TypeIndex index, final Map<String, DeclaredIndexes.Index> named,
      final Map<String, String> shownByProperty, final Set<Integer> used, final List<Index> result) {
    final String engineName;
    final String condition;
    final boolean unique;
    final List<String> properties;
    try {
      engineName = index.getName();
      condition = index.getCondition();
      unique = index.isUniqueIfPresent();
      properties = index.getPropertyNames();
    } catch (final RuntimeException e) {
      // being dropped
      return;
    }
    // the first CREATE INDEX over these columns gives the name (fork issue #424) and says how the definition reads: DESC, an
    // operator class, a condition (#380). The name of the engine's index stays internal; one that no CREATE INDEX names keeps it
    final Map.Entry<String, DeclaredIndexes.Index> first = named.entrySet().stream()
        .filter(each -> each.getValue().engine() && each.getValue().columns().equals(properties)
            && (condition == null ? !each.getValue().partial() : condition.equals(each.getValue().predicate())))
        .findFirst().orElse(null);
    final String name = first == null ? engineName : first.getKey();
    final List<String> shown = new ArrayList<>(properties.size());
    boolean expression = false;
    for (final String property : properties) {
      // a property the view does not list is an expression, as in the other view of the catalog
      final String column = shownByProperty.get(property);
      shown.add(column != null ? column : property);
      expression |= column == null;
    }
    final int oid = free("index:" + name, used);
    // a partial index is no constraint, as in PostgreSQL, which has no unique constraint over some of the rows
    result.add(new Index(type, null, index, first == null ? null : first.getValue(), name, shown, oid,
        unique && !expression && condition == null ? free("constraint:" + name, used) : 0));
  }

  private static List<ForeignKey> declaredForeignKeys(final DocumentType type) {
    final Object value = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    if (value == null)
      return List.of();
    try {
      return ForeignKey.fromJson(value.toString());
    } catch (final RuntimeException e) {
      // someone changed the value by hand: the view of the tables ignores it too
      return List.of();
    }
  }

  /**
   * Whether the index is the one that the language made over the referring columns of a foreign key, and that no
   * {@code CREATE INDEX} of it names (fork issue #379). PostgreSQL has no index there, so the view lists none.
   */
  private static boolean madeForForeignKey(final TypeIndex index, final List<ForeignKey> foreign,
      final Collection<DeclaredIndexes.Index> named) {
    if (foreign.isEmpty())
      return false;
    try {
      if (index.isUniqueIfPresent() || index.getType() != Schema.INDEX_TYPE.LSM_TREE)
        return false;
      final List<String> properties = index.getPropertyNames();
      return foreign.stream().anyMatch(key -> Set.copyOf(key.columns()).equals(Set.copyOf(properties)))
          && named.stream().noneMatch(name -> name.engine() && !name.partial() && name.columns().equals(properties));
    } catch (final RuntimeException e) {
      // being created or dropped: described, or left out, as any other index
      return false;
    }
  }
}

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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.ForeignKeyRelationships;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.ValidationException;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedColumnException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.catalog.ClockDefault;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.CheckConstraint;
import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.LocalSchema;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.schema.VertexType;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.security.SecurityHelper;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@code CREATE TABLE} (fork issue #118). A table is a vertex type. A table that declares both ends of an edge, the columns
 * {@code source_id} and {@code target_id}, each {@code NOT NULL} with a {@code REFERENCES} to a vertex table, is an edge type. An
 * end refers to a column that is alone a unique key of that table, with its type (fork issue #213; {@code ON DELETE} NO ACTION,
 * RESTRICT or CASCADE, {@code ON UPDATE} NO ACTION or CASCADE), or to the record id, as
 * {@code text NOT NULL REFERENCES a_table (rid) ON DELETE CASCADE}. Every other {@code REFERENCES} is a foreign key between
 * columns, which the engine checks for every language (fork issue #228): it needs a primary key or a unique index over the
 * referenced columns, and the table gets an index over the referring ones. A {@code CHECK} is checked by the engine for every
 * language too (fork issue #227, {@link CheckExpression}).
 * <p>
 * What a write has to keep goes into the schema, so it holds for every language: the property types, mandatory and not-null for
 * {@code NOT NULL}, a unique index for each {@code UNIQUE} and {@code PRIMARY KEY} (a unique edge type for a key over the two
 * ends), the defaults, and the dimensions of a {@code vector(n)} as the minimum and maximum size of its property. A
 * {@code serial} column and an identity column (fork issue #221) are an integer property whose default takes the next value of a
 * counter of their own ({@link Sequences}). What only describes the table is its {@link TableDefinition}, the generation of an
 * identity column among it.
 * <p>
 * The whole statement is checked before the schema changes, and a change that fails takes the new type back. The checks follow
 * PostgreSQL's SQLSTATEs; what PostgreSQL accepts and the engine cannot keep is {@code 0A000} with its position.
 */
public final class CreateTablePlan {
  static final Set<String> SYSTEM_COLUMNS = Set.of("tableoid", "xmin", "cmin", "xmax", "cmax", "ctid");

  /** The types a key can be over. */
  private static final Set<ColumnType> KEY_TYPES = Set.of(ColumnType.BOOL, ColumnType.INT2, ColumnType.INT4, ColumnType.INT8,
      ColumnType.NUMERIC, ColumnType.FLOAT4, ColumnType.FLOAT8, ColumnType.TEXT, ColumnType.VARCHAR, ColumnType.DATE,
      ColumnType.TIMESTAMP, ColumnType.TIMESTAMPTZ, ColumnType.UUID, ColumnType.ENUM, ColumnType.TIME,
      ColumnType.BPCHAR);

  /** The types a column with a default can have, and every array type. */
  private static final Set<ColumnType> DEFAULT_TYPES = Set.of(ColumnType.BOOL, ColumnType.INT2, ColumnType.INT4, ColumnType.INT8,
      ColumnType.NUMERIC, ColumnType.FLOAT4, ColumnType.FLOAT8, ColumnType.TEXT, ColumnType.VARCHAR, ColumnType.JSONB,
      ColumnType.UUID, ColumnType.DATE, ColumnType.TIMESTAMP, ColumnType.TIMESTAMPTZ, ColumnType.TIME, ColumnType.INTERVAL,
      ColumnType.BPCHAR);

  /** The milliseconds of a day, which turn the day of a {@code date} default into what a {@code DATE} property reads. */
  private static final long MS_IN_A_DAY = 86_400_000L;

  /** What a {@code STRING} property of a {@code uuid} column holds, which the engine checks for every language. */
  static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

  /** What a {@code STRING} property of a {@code time} column holds: {@code HH:MM:SS}, and up to six digits of a second without a last 0. */
  private static final String TIME_PATTERN = "([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{0,5}[1-9])?";

  /**
   * What a {@code STRING} property of an {@code interval} column holds, as {@code interval_out} writes it: years, months and days
   * with a sign each, and then {@code [-]HH:MM:SS[.ffffff]}. At least one part, and no more digits than a value that reads back
   * (the fields of a {@code PgInterval} are an {@code int}, an {@code int}, and a {@code long} of microseconds).
   */
  private static final String INTERVAL_PATTERN = "(?=.)([+-]?[0-9]{1,8} years?(?: (?=[^ ])|$))?([+-]?[0-9]{1,2} mons?(?: (?=[^ ])|$))?"
      + "([+-]?[0-9]{1,9} days?(?: (?=[^ ])|$))?([+-]?[0-9]{1,9}:[0-5][0-9]:[0-5][0-9](\\.[0-9]{0,5}[1-9])?)?";

  /** The default of a property that takes a new uuid for each record: a function of the {@code sql} language. */
  private static final String UUID_DEFAULT = "uuid()";

  /** The most dimensions pgvector allows a {@code vector}. */
  private static final int MAX_DIMENSIONS = 16000;

  /** The types an identity column can have, each with the largest value it holds. */
  static final Map<ColumnType, Long> COUNTED_TYPES = Map.of(ColumnType.INT2, (long) Short.MAX_VALUE, ColumnType.INT4,
      (long) Integer.MAX_VALUE, ColumnType.INT8, Long.MAX_VALUE);

  /** The types of which a foreign key can refer from one to another, and those PostgreSQL compares besides (fork issue #228). */
  private static final Set<ColumnType> INTEGERS = Set.of(ColumnType.INT2, ColumnType.INT4, ColumnType.INT8);
  private static final Set<ColumnType> TEXTS    = Set.of(ColumnType.TEXT, ColumnType.VARCHAR);
  private static final Set<ColumnType> FLOATS   = Set.of(ColumnType.FLOAT4, ColumnType.FLOAT8);
  private static final Set<ColumnType> NUMBERS  = Set.of(ColumnType.NUMERIC, ColumnType.FLOAT4, ColumnType.FLOAT8);
  private static final Set<ColumnType> TIMES    = Set.of(ColumnType.DATE, ColumnType.TIMESTAMP, ColumnType.TIMESTAMPTZ);
  /** The types that have digits of a second. */
  private static final Set<ColumnType> DATETIMES = Set.of(ColumnType.TIMESTAMP, ColumnType.TIMESTAMPTZ);

  /**
   * The type of a column, in the engine and in the view; {@code dimensions} is 0 unless the column is a {@code vector(n)}, and
   * {@code modifier} is {@code null} unless it is a {@code varchar(n)}, a {@code char(n)}, or a {@code numeric(p,s)}.
   */
  record Mapped(ColumnType type, Type engine, String ofType, int dimensions, TypeModifier modifier, EnumTypes enumType) {
    Mapped(final ColumnType type, final Type engine, final String ofType, final int dimensions) {
      this(type, engine, ofType, dimensions, null, null);
    }

    Mapped(final ColumnType type, final Type engine, final String ofType, final int dimensions, final TypeModifier modifier) {
      this(type, engine, ofType, dimensions, modifier, null);
    }
  }

  /** How a column that the engine counts was declared. */
  enum Counted {
    SERIAL, ALWAYS, BY_DEFAULT
  }

  /** The {@code START} of an identity column, which has to fit its type. */
  static long startValue(final long start, final long maximum) {
    if (start > maximum)
      throw new PostgreSQLEvaluationException("22023",
          "START value (" + start + ") cannot be greater than MAXVALUE (" + maximum + ")");
    return start;
  }

  /** A column as it will be made. */
  static final class Spec {
    final String           name;
    final SourcePosition   position;
    final Mapped           mapped;
    boolean                notNull;
    boolean                nullable;
    /** the literal after {@code DEFAULT}, {@code null} when there is no default */
    Expression             literal;
    boolean                hasDefault;
    /** the default reads the clock */
    boolean                clock;
    /** the default is a new uuid */
    boolean                randomUuid;
    Object                 defaultValue;
    String                 defaultText;
    /** {@code serial} or identity, {@code null} for any other column */
    Counted                counted;
    /** the first value of the counter of an identity column */
    long                   start = 1;
    /** the name of the sequence of an identity column, set when the table is described */
    String                 identitySequence;
    /** the key of the sequence that {@code SET DEFAULT nextval(...)} names, {@code null} for any other default */
    String                 counter;
    /** the expression of a generated column as written (fork issue #972), {@code null} for any other column */
    CreateTableStatement.Constraint generated;
    /** the type was written with a modifier, which an end of a link table then has to share with its key */
    boolean                modified;

    Spec(final String name, final SourcePosition position, final Mapped mapped) {
      this.name = name;
      this.position = position;
      this.mapped = mapped;
    }
  }

  /** A {@code UNIQUE} or {@code PRIMARY KEY}, with the name the statement gave it, {@code null} when it gave none. */
  record Key(boolean primary, String name, List<String> columns, SourcePosition position) {
  }

  /** A foreign key as written: of one column, or of several for a table constraint. */
  record ForeignKey(List<String> columns, String name, CreateTableStatement.Reference reference) {
  }

  /** What one end of a link table refers to: the vertex table, the column of its key ({@code null} for the record id), the rules. */
  private record End(String table, String column, Table.Action onDelete, Table.Action onUpdate) {
  }

  private final Database             database;
  private final RelationalCatalog    catalog;
  private final CreateTableStatement statement;
  /** What the client is told about the relationships of the foreign keys. */
  final         List<String>         notices = new ArrayList<>();
  private       DocumentType         created;

  public CreateTablePlan(final Database database, final RelationalCatalog catalog, final CreateTableStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /** The type that {@link #execute} made, {@code null} before it and when the table was there ({@code IF NOT EXISTS}). */
  public DocumentType created() {
    return created;
  }

  /** Makes the table; the answer has no column and no row. */
  public PostgreSQLResultSet execute() {
    return execute(null);
  }

  /**
   * @param before runs when nothing refuses the table, and before it is there: when it fails, no table is made. It may take long, so
   *               everything is looked at again after it: another session can have made something of the name. {@code null} for nothing
   */
  PostgreSQLResultSet execute(final Runnable before) {
    try (final var indexes = new PostgreSQLQueryEngine.IndexGuard(database)) {
      return execute(before, indexes);
    }
  }

  private PostgreSQLResultSet execute(final Runnable before, final PostgreSQLQueryEngine.IndexGuard indexes) {
    // asked before anything is looked up, as by AlterTablePlan: the answers below say which tables, columns, and keys there
    // are, and IF NOT EXISTS would answer for a table that is there (fork issue #357)
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String table = tableName(statement.table(), statement.position());
    if (Sequences.TYPE_NAME.equals(table) || Views.TYPE_NAME.equals(table) || EnumTypes.TYPE_NAME.equals(table)
        || CommitWitnesses.TYPE_NAME.equals(table))
      throw unsupported("A table named " + table + ", in which the postgresql language keeps data of its own,",
          statement.position());
    if (com.arcadedb.query.postgresql.catalog.TablesSetAside.isSetAside(table))
      throw new PostgreSQLFeatureNotSupportedException("A table named " + table + ", a name that the tables set aside by a DROP TABLE"
          + " have, is not supported by the postgresql language (" + statement.position() + ")", "Give the table another name");
    // a table has a row type of its own name, so an enum type of that name is in the way, IF NOT EXISTS or not (fork issue #492)
    if (EnumTypes.find(database, table) != null)
      throw PostgreSQLEvaluationException.duplicateType(table);
    // an index and a sequence are relations too
    PostgreSQLQueryEngine.requireNameNotHeld(database, table);
    if (exists(statement.table().get(statement.table().size() - 1)) || AlterTablePlan.relationNamed(database, table)) {
      if (statement.ifNotExists())
        return answer("CREATE TABLE " + table + ": the table exists, nothing to do");
      throw PostgreSQLEvaluationException.duplicateRelation(AlterTablePlan.holderOf(database, table), table);
    }
    if (statement.columns().isEmpty())
      throw unsupported("A table with no column", statement.position());

    final Map<String, Spec> columns = new LinkedHashMap<>();
    final List<Key> keys = new ArrayList<>();
    final List<ForeignKey> foreignKeys = new ArrayList<>();
    final List<CreateTableStatement.Constraint> written = new ArrayList<>();
    for (final CreateTableStatement.Column column : statement.columns()) {
      readColumn(table, column, columns, keys, foreignKeys);
      column.constraints().stream().filter(each -> each.kind() == CreateTableStatement.Kind.CHECK).forEach(written::add);
    }
    for (final CreateTableStatement.Constraint constraint : statement.constraints())
      if (constraint.kind() == CreateTableStatement.Kind.CHECK)
        written.add(constraint);
      else
        readTableConstraint(constraint, columns, keys, foreignKeys);

    final Key primary = primaryKey(table, keys);
    if (primary != null)
      for (final String column : primary.columns()) {
        final Spec spec = columns.get(column);
        if (spec.nullable)
          throw conflictingNull(table, column);
        spec.notNull = true;
      }

    // a join table is a link table, a relationship in openCypher, whatever its columns are called (fork issue #1138)
    final List<String> joined = joinColumns(columns, primary, distinctKeys(keys, primary), foreignKeys);
    final String refusal = joined.isEmpty() ? null : linkRefusal(table, columns, joined, foreignKeys, written, indexes);
    // an end that refers to a record id is no ordinary foreign key, so that form stays a link table, and is refused
    final boolean linkTable = !joined.isEmpty() && joined.stream().noneMatch(CreateTablePlan::isRecordIdName)
        && (refusal == null || refersToRecordId(joined, foreignKeys));
    final List<String> ends = linkTable ? joined : List.of();
    final List<ForeignKey> endKeys = foreignKeys.stream()
        .filter(key -> key.columns().size() == 1 && ends.contains(key.columns().get(0))).toList();
    final Map<String, ForeignKey> endForeignKeys = new LinkedHashMap<>();
    // the source first
    for (final String end : ends)
      for (final ForeignKey key : endKeys)
        if (key.columns().get(0).equals(end))
          endForeignKeys.put(end, key);
    final Map<String, End> endTables = new LinkedHashMap<>();
    for (final String end : ends)
      endTables.put(end, referencedEnd(table, columns.get(end), endForeignKeys.get(end), indexes));

    final List<Key> unique = distinctKeys(keys, primary);
    boolean uniqueEnds = false;
    for (final Key key : unique) {
      // the two ends alone are a unique edge type; a key that holds an end and other columns is an index over the endpoints
      // and those properties (fork issue #228)
      if (linkTable && key.columns().equals(ends)) {
        uniqueEnds = true;
        continue;
      }
      for (final String column : key.columns())
        if (!ends.contains(column) && !KEY_TYPES.contains(columns.get(column).mapped.type()))
          throw unsupported("A key over a column of type " + columns.get(column).mapped.type(), key.position());
    }

    for (final Spec spec : columns.values())
      if (spec.literal != null)
        readDefault(spec);

    final List<GeneratedColumn> generated = generated(table, columns, endTables.keySet());

    final Set<String> keyNames = new LinkedHashSet<>();
    final List<com.arcadedb.schema.ForeignKey> checked = new ArrayList<>();
    for (final ForeignKey key : foreignKeys)
      if (!endKeys.contains(key))
        checked.add(checkedKey(table, columns, unique, key, keyName(table, key, keyNames), indexes));

    final List<CheckConstraint> checks = checks(table, columns, endTables.keySet(), written, keyNames);
    final Map<String, String> notNull = AlterTablePlan.notNullNames(table, statement.columns());
    refuseSharedNames(table, notNull.keySet(), unique, foreignKeys, checks);
    final TableDefinition definition = definition(table, columns, unique, endForeignKeys, keyNames);
    for (final CheckConstraint check : checks)
      if (definition.primaryKey() != null && definition.primaryKey().name().equals(check.name())
          || definition.uniqueKeys().stream().anyMatch(key -> key.name().equals(check.name())))
        throw unsupported("A CHECK with the name " + check.name() + " of a key", statement.position());
    if (before != null) {
      // The callback can itself run statements. The second pass acquires its own guards.
      indexes.close();
      before.run();
      return execute(null);
    }
    for (final com.arcadedb.schema.ForeignKey key : checked)
      requireNoGeneratedAction(key, generated);
    create(table, columns, unique, endTables, uniqueEnds, definition, checked, checks);
    if (!generated.isEmpty())
      database.getSchema().getType(table).setCustomValue(GeneratedColumn.CUSTOM_KEY, GeneratedColumn.toJson(generated));
    if (!notNull.isEmpty()) {
      final DocumentType type = database.getSchema().getType(table);
      type.setCustomValue(AlterTablePlan.NOT_NULL_NAMES_KEY, new JSONArray(List.copyOf(notNull.keySet())).toString());
      type.setCustomValue(AlterTablePlan.NOT_NULL_COLUMNS_KEY, new JSONObject(notNull).toString());
    }
    if (!joined.isEmpty() && !linkTable)
      notices.add("table \"" + table + "\" is an ordinary table, not a link table, so openCypher does not see it as a relationship: "
          + refusal);
    return answer("CREATE TABLE " + table).withNotices(notices);
  }

  /**
   * The two columns of a join table, the source first, else none (fork issue #1138): the table has two foreign keys, each of one
   * column, and the two columns together are its primary key, or are {@code UNIQUE} together beside a primary key of its own. The
   * source is the first column of that key or constraint.
   */
  private static List<String> joinColumns(final Map<String, Spec> columns, final Key primary, final List<Key> unique,
      final List<ForeignKey> foreignKeys) {
    if (primary == null || foreignKeys.size() != 2 || foreignKeys.stream().anyMatch(key -> key.columns().size() != 1))
      return List.of();
    final Set<String> ends = foreignKeys.stream().map(key -> key.columns().get(0)).collect(Collectors.toSet());
    if (ends.size() != 2 || !columns.keySet().containsAll(ends))
      return List.of();
    if (sameColumns(primary.columns(), List.copyOf(ends)))
      return primary.columns();
    return unique.stream().map(Key::columns).filter(key -> sameColumns(key, List.copyOf(ends))).findFirst().orElse(List.of());
  }

  private static boolean isRecordIdName(final String column) {
    return Column.ID.equalsIgnoreCase(column) || Column.RID.equals(column);
  }

  /** Why a join table is no link table, by the rules of the ends of one, or {@code null} when it is one. */
  private String linkRefusal(final String table, final Map<String, Spec> columns, final List<String> joined,
      final List<ForeignKey> foreignKeys, final List<CreateTableStatement.Constraint> written,
      final PostgreSQLQueryEngine.IndexGuard indexes) {
    final List<String> nullable = joined.stream().filter(end -> !columns.get(end).notNull).toList();
    if (!nullable.isEmpty())
      return String.join(" and ", nullable) + (nullable.size() == 1 ? " is" : " are") + " nullable, so declare "
          + (nullable.size() == 1 ? "it" : "them") + " NOT NULL";
    // the record id takes these names where no property has them
    if (joined.stream().anyMatch(CreateTablePlan::isRecordIdName))
      return "a column of an end of a link table cannot be named id or rid";
    if (foreignKeys.stream().anyMatch(key -> key.reference().table().getLast().value().equals(table)))
      return "a foreign key refers to the table itself";
    // what PostgreSQL refuses too is an error of the statement, and is not caught here
    try {
      for (final ForeignKey key : foreignKeys)
        referencedEnd(table, columns.get(key.columns().getFirst()), key, indexes);
      final Set<String> ends = Set.copyOf(joined);
      generated(table, columns, ends);
      checks(table, columns, ends, written, new LinkedHashSet<>());
      return null;
    } catch (final PostgreSQLFeatureNotSupportedException e) {
      return e.getMessage();
    }
  }

  // ------------------------------------------------------------------------------------------------ foreign keys

  /** The name of a foreign key: the one the statement gives, else the one PostgreSQL would give, with a number when it is taken. */
  private static String keyName(final String table, final ForeignKey key, final Set<String> taken) {
    if (key.name() != null) {
      if (!taken.add(key.name()))
        throw PostgreSQLEvaluationException.duplicateConstraint(key.name(), table);
      return key.name();
    }
    final String base = table + "_" + String.join("_", key.columns()) + "_fkey";
    String name = base;
    for (int next = 1; !taken.add(name); next++)
      name = base + next;
    return name;
  }

  /**
   * A foreign key between columns, which the engine checks (fork issue #228): it refers to the columns of a primary key or a unique
   * index, of the table itself or of another one, with types that compare as the referring ones do.
   */
  com.arcadedb.schema.ForeignKey checkedKey(final String table, final Map<String, Spec> columns, final List<Key> unique,
      final ForeignKey key, final String name, final PostgreSQLQueryEngine.IndexGuard indexes) {
    final CreateTableStatement.Reference reference = key.reference();
    final com.arcadedb.schema.ForeignKey.Action onDelete = action(reference.onDelete(), reference.position());
    final com.arcadedb.schema.ForeignKey.Action onUpdate = action(reference.onUpdate(), reference.position());
    String target = tableName(reference.table(), reference.position());
    final List<String> properties = new ArrayList<>();
    final List<ColumnType> types = new ArrayList<>();
    final List<Integer> digits = new ArrayList<>();
    // a table that refers to itself is read from the statement while it is not there yet, and as any other afterwards
    if (target.equals(table) && !database.getSchema().existsType(table)) {
      final List<String> written = new ArrayList<>(reference.columns().stream().map(Name::value).toList());
      if (written.isEmpty())
        written.addAll(unique.stream().filter(Key::primary).findFirst().orElseThrow(() -> noPrimaryKey(table)).columns());
      for (final String column : written) {
        if (!columns.containsKey(column))
          throw new PostgreSQLUndefinedColumnException(column, table, List.copyOf(columns.keySet()), false);
        properties.add(column);
        types.add(columns.get(column).mapped.type());
        digits.add(Column.fractionDigits(columns.get(column).mapped.engine()));
      }
      if (unique.stream().noneMatch(each -> sameColumns(each.columns(), written)))
        throw noUniqueKey(table);
    } else {
      final Table referenced = catalog.findTable(identifier(reference.table().get(reference.table().size() - 1)));
      if (referenced == null)
        throw new PostgreSQLUndefinedTableException(target);
      requireRead(referenced, reference);
      indexes.reference(referenced.name(), referenced.documentType());
      PostgreSQLQueryEngine.requireSettledIndexes(database, referenced.documentType());
      target = referenced.name();
      if (reference.columns().isEmpty() && referenced.primaryKey() == null)
        throw noPrimaryKey(target);
      final List<Identifier> named = reference.columns().isEmpty() ?
          referenced.primaryKey().columns().stream().map(column -> new Identifier(column, true)).toList() :
          reference.columns().stream().map(CreateTablePlan::identifier).toList();
      for (final Identifier each : named) {
        final Column column = referenced.column(each);
        // the ends of a link table are no properties, which a foreign key needs (fork issue #1138)
        if (column.kind() == Column.Kind.SOURCE || column.kind() == Column.Kind.TARGET)
          throw new PostgreSQLFeatureNotSupportedException("A foreign key to a key column of the link table " + target
              + " is not supported by the postgresql language (" + reference.position() + ")",
              target + " cannot become an ordinary table, because " + Objects.requireNonNullElse(
                  JoinTableToNodes.obstacle(database, (EdgeType) referenced.documentType()), "it cannot be renamed"));
        if (column.kind() != Column.Kind.PROPERTY)
          // the record id: only the two ends of a link table refer to it
          throw refusedReference(reference.position());
        properties.add(column.property());
        types.add(column.type());
        digits.add(column.fractionDigits());
      }
      keyOrder(referenced.documentType(), properties);
    }
    if (properties.size() != key.columns().size())
      throw new PostgreSQLEvaluationException("42830", "number of referencing and referenced columns for foreign key disagree");
    for (int i = 0; i < properties.size(); i++) {
      final ColumnType referring = columns.get(key.columns().get(i)).mapped.type();
      checkTypes(name, referring, types.get(i), reference.position());
      // a unique key over an enum column is allowed, a foreign key over one is not (fork issue #492)
      if (!KEY_TYPES.contains(referring) || referring == ColumnType.ENUM)
        throw unsupported("A key over a column of type " + referring, reference.position());
      // a value that one side cuts is another value on the other, so a referential action could reach the wrong row (fork issue
      // #1107). A date has no digits of a second to compare
      final int kept = Column.fractionDigits(columns.get(key.columns().get(i)).mapped.engine());
      if (DATETIMES.contains(referring) && DATETIMES.contains(types.get(i)) && kept != digits.get(i))
        throw new PostgreSQLFeatureNotSupportedException("A foreign key from a column of another precision than its key is not"
            + " supported by the postgresql language (" + reference.position() + ")",
            "Declare the column " + key.columns().get(i) + " " + (referring == ColumnType.TIMESTAMPTZ ? "timestamptz" : "timestamp")
                + (digits.get(i) == Column.MICROSECONDS ? "" : "(" + digits.get(i) + ")") + ", the precision of its key");
    }
    return new com.arcadedb.schema.ForeignKey(name, key.columns(), target, properties, onDelete, onUpdate, reference.deferral(),
        com.arcadedb.schema.ForeignKey.Relationship.NONE);
  }

  /**
   * Declaring a foreign key takes the permission to read the referenced table, where PostgreSQL asks for {@code REFERENCES} on it:
   * the key says whether the table holds a value. Asked before anything about the table is looked up (fork issue #359).
   */
  private void requireRead(final Table referenced, final CreateTableStatement.Reference reference) {
    SecurityHelper.requireReadOfTable((DatabaseInternal) database, referenced.documentType(), true,
        reference.table().get(reference.table().size() - 1).value());
  }

  /** Use an already committed key even if a pending index has the same columns in another order. */
  private List<String> keyOrder(final DocumentType target, final List<String> properties) {
    boolean pending = false;
    for (final var index : target.getAllIndexes(false)) {
      if (!index.isUnique() || !sameColumns(index.getPropertyNames(), properties))
        continue;
      if (!PostgreSQLQueryEngine.pendingKeyOwners(database, target, index.getPropertyNames()).contains(target))
        return index.getPropertyNames();
      pending = true;
    }
    if (pending)
      throw uncommittedKey();
    throw noUniqueKey(target.getName());
  }

  private static PostgreSQLEvaluationException uncommittedKey() {
    return new PostgreSQLEvaluationException("55P03",
        "cannot reference an uncommitted unique index on an existing table. Hint: Commit the index before adding the reference");
  }

  private static boolean sameColumns(final List<String> key, final List<String> columns) {
    return key.size() == columns.size() && Set.copyOf(columns).size() == columns.size() && key.containsAll(columns);
  }

  /** Refuses types that PostgreSQL cannot compare, and those it compares that an index of the engine cannot. */
  private static void checkTypes(final String name, final ColumnType referring, final ColumnType referenced,
      final SourcePosition position) {
    if (referring == referenced || INTEGERS.contains(referring) && INTEGERS.contains(referenced)
        || TEXTS.contains(referring) && TEXTS.contains(referenced))
      return;
    final boolean postgresCompares = INTEGERS.contains(referring) && NUMBERS.contains(referenced)
        || referring == ColumnType.NUMERIC && FLOATS.contains(referenced)
        || FLOATS.contains(referring) && FLOATS.contains(referenced) || TIMES.contains(referring) && TIMES.contains(referenced);
    final String types = PgType.of(referring).displayName() + " and " + PgType.of(referenced).displayName();
    if (postgresCompares)
      throw unsupported("A foreign key between columns of the types " + types, position);
    throw new PostgreSQLEvaluationException("42804",
        "foreign key constraint \"" + name + "\" cannot be implemented: the key columns are of incompatible types: " + types);
  }

  private static com.arcadedb.schema.ForeignKey.Action action(final CreateTableStatement.Action action,
      final SourcePosition position) {
    return switch (action) {
      case NO_ACTION -> com.arcadedb.schema.ForeignKey.Action.NO_ACTION;
      case RESTRICT -> com.arcadedb.schema.ForeignKey.Action.RESTRICT;
      case CASCADE -> com.arcadedb.schema.ForeignKey.Action.CASCADE;
      case SET_NULL -> com.arcadedb.schema.ForeignKey.Action.SET_NULL;
      case SET_DEFAULT -> throw unsupported("The referential action SET DEFAULT", position);
    };
  }

  private static PostgreSQLEvaluationException noPrimaryKey(final String table) {
    return new PostgreSQLEvaluationException("42704", "there is no primary key for referenced table \"" + table + "\"");
  }

  private static PostgreSQLEvaluationException noUniqueKey(final String table) {
    return new PostgreSQLEvaluationException("42830",
        "there is no unique constraint matching given keys for referenced table \"" + table + "\"");
  }

  /** Adds the index over the referring columns of each key, unless one is there, and declares the keys with those there are. */
  void createForeignKeys(final DocumentType type, final List<com.arcadedb.schema.ForeignKey> checked) {
    if (checked.isEmpty())
      return;
    for (final com.arcadedb.schema.ForeignKey key : checked) {
      final List<String> keyOrder = keyOrder(database.getSchema().getType(key.referencedType()), key.referencedColumns());
      final List<String> properties = key.columnsInKeyOrder(keyOrder);
      if (type.getAllIndexes(false).stream().noneMatch(index -> index.getPropertyNames().equals(properties)))
        CreateIndexPlan.treeIndex(database, type.getName(), false, properties.toArray(new String[0]));
    }
    final Object declared = type.getCustomValue(com.arcadedb.schema.ForeignKey.CUSTOM_KEY);
    final List<com.arcadedb.schema.ForeignKey> all = new ArrayList<>(
        declared == null ? List.of() : com.arcadedb.schema.ForeignKey.fromJson(declared.toString()));
    for (final com.arcadedb.schema.ForeignKey key : checked)
      all.add(declaredRelationship(database, type, key, notices));
    type.setCustomValue(com.arcadedb.schema.ForeignKey.CUSTOM_KEY, com.arcadedb.schema.ForeignKey.toJson(all));
  }

  /**
   * Only {@code CREATE TABLE} makes a link table (fork issue #1138): the rows of a table that is there are nodes, and stay nodes
   * when {@code ALTER TABLE} gives it the keys of a join table, which this says.
   */
  static void noteJoinTableThatStays(final String table, final DocumentType type, final List<String> notices) {
    final Object declared = type.getCustomValue(com.arcadedb.schema.ForeignKey.CUSTOM_KEY);
    if (!(type instanceof VertexType) || declared == null)
      return;
    final List<com.arcadedb.schema.ForeignKey> keys = com.arcadedb.schema.ForeignKey.fromJson(declared.toString());
    if (keys.size() != 2 || keys.stream().anyMatch(key -> key.columns().size() != 1 || key.referencedType().equals(type.getName())))
      return;
    final List<String> ends = keys.stream().map(key -> key.columns().getFirst()).distinct().toList();
    if (ends.size() == 2 && TableDefinition.of(type).primaryKey() != null && type.getAllIndexes(false).stream()
        .anyMatch(index -> index.isUnique() && sameColumns(index.getPropertyNames(), ends)))
      notices.add("table \"" + table + "\" stays an ordinary table, so openCypher does not see it as a relationship: declare its"
          + " primary key, unique key and both foreign keys in CREATE TABLE to make it one");
  }

  /**
   * The key with the relationship it gets (fork issue #1137): one of the edge type named after its column, from the referring row to
   * the referenced one, for a key of one column between two vertex types, unless the setting is off. What it does not get and why is
   * added to {@code notices}.
   */
  private static com.arcadedb.schema.ForeignKey declaredRelationship(final Database database, final DocumentType referring,
      final com.arcadedb.schema.ForeignKey key, final List<String> notices) {
    if (!((DatabaseInternal) database).getConfiguration()
        .getValueAsBoolean(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS))
      return key;
    final Schema schema = database.getSchema();
    if (referring instanceof VertexType && schema.getType(key.referencedType()) instanceof EdgeType)
      notices.add("openCypher gets no relationship for foreign key \"" + key.name() + "\" because " + key.referencedType()
          + " is a relationship itself");
    if (!(referring instanceof VertexType) || !(schema.getType(key.referencedType()) instanceof VertexType))
      return key;
    if (key.columns().size() > 1) {
      notices.add("foreign key \"" + key.name() + "\" has several columns, so openCypher gets no relationship for it");
      return key;
    }
    return namedRelationship(database, key, notices);
  }

  /** A key that wants a relationship, with it when an edge type can have the name of its column. */
  static com.arcadedb.schema.ForeignKey namedRelationship(final Database database, final com.arcadedb.schema.ForeignKey key,
      final List<String> notices) {
    final String column = key.columns().getFirst();
    final Schema schema = database.getSchema();
    String refusal = null;
    try {
      LocalSchema.checkValidTypeName(column);
    } catch (final IllegalArgumentException e) {
      refusal = "no relationship type can have that name: rename the column to get one";
    }
    if (refusal == null && schema.existsType(column) && !ForeignKeyRelationships.isManaged(schema.getType(column)))
      refusal = "a table or type has that name: name the column " + column + "_id to get one";
    if (refusal != null)
      notices.add("openCypher gets no relationship for column \"" + column + "\" because " + refusal);
    return new com.arcadedb.schema.ForeignKey(key.name(), key.columns(), key.referencedType(), key.referencedColumns(), key.onDelete(),
        key.onUpdate(), key.deferral(), refusal == null ? com.arcadedb.schema.ForeignKey.Relationship.EDGES
        : com.arcadedb.schema.ForeignKey.Relationship.NAME_REFUSED);
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }

  // ------------------------------------------------------------------------------------------------ generated columns

  /** A default or an identity of a column that has a generation expression already. */
  static void requireNotGenerated(final String table, final Spec spec, final String second) {
    if (spec.generated != null)
      throw new PostgreSQLEvaluationException("42601", "both " + second + " and generation expression specified for column \""
          + spec.name + "\" of table \"" + table + "\"");
  }

  /** A column takes its value from one of these at most: a default, an identity, or an expression. */
  static void requireOneValueSource(final String table, final String column, final Counted counted, final boolean defaultSeen,
      final boolean generatedSeen) {
    final boolean identity = counted == Counted.ALWAYS || counted == Counted.BY_DEFAULT;
    if (generatedSeen)
      throw new PostgreSQLEvaluationException("42601",
          "multiple generation clauses specified for column \"" + column + "\" of table \"" + table + "\"");
    if (identity)
      throw new PostgreSQLEvaluationException("42601",
          "both identity and generation expression specified for column \"" + column + "\" of table \"" + table + "\"");
    if (defaultSeen)
      throw new PostgreSQLEvaluationException("42601",
          "both default and generation expression specified for column \"" + column + "\" of table \"" + table + "\"");
  }

  /** The generated columns of the table, each compiled over its columns. */
  private List<GeneratedColumn> generated(final String table, final Map<String, Spec> columns, final Set<String> ends) {
    final Set<String> names = columns.values().stream().filter(spec -> spec.generated != null).map(spec -> spec.name)
        .collect(Collectors.toSet());
    final List<GeneratedColumn> generated = new ArrayList<>(names.size());
    if (names.isEmpty())
      return generated;
    for (final Spec spec : columns.values()) {
      if (spec.generated == null)
        continue;
      if (!ends.isEmpty())
        throw new PostgreSQLFeatureNotSupportedException("A generated column of a link table is not supported by the postgresql language ("
            + spec.generated.position() + "). Hint: Compute the value in the queries that read it");
      CheckExpression.generation(table, spec.generated.value(), column -> {
        final Spec read = columns.get(column);
        return read == null ? null : declared(column, read);
      }, declared(spec.name, spec), names, database.getSchema());
      generated.add(new GeneratedColumn(spec.name, CheckExpression.withWordsFixed(spec.generated.text(), column -> {
        final Spec read = columns.get(column);
        return read == null ? null : declared(column, read);
      }, database.getSchema())));
    }
    return generated;
  }

  static Column declared(final String name, final Spec spec) {
    final Column column = Column.declaration(name, spec.mapped.type()).withModifier(spec.mapped.modifier())
        .storedAs(spec.mapped.engine());
    return spec.mapped.enumType() == null ? column : column.withEnum(spec.mapped.enumType());
  }

  /** As PostgreSQL: no referential action may write a generated column. */
  static void requireNoGeneratedAction(final com.arcadedb.schema.ForeignKey key, final List<GeneratedColumn> generated) {
    if (generated.stream().noneMatch(column -> key.columns().contains(column.property())))
      return;
    if (key.onDelete() == com.arcadedb.schema.ForeignKey.Action.SET_NULL)
      throw new PostgreSQLEvaluationException("42601",
          "invalid ON DELETE action for foreign key constraint containing generated column");
    if (key.onUpdate() == com.arcadedb.schema.ForeignKey.Action.CASCADE
        || key.onUpdate() == com.arcadedb.schema.ForeignKey.Action.SET_NULL)
      throw new PostgreSQLEvaluationException("42601",
          "invalid ON UPDATE action for foreign key constraint containing generated column");
  }

  // ------------------------------------------------------------------------------------------------ check constraints

  /**
   * The check constraints (fork issue #227), each compiled over the columns of the table, in the order they are written. A name is
   * the one the statement gives, else the one PostgreSQL would give: {@code table_column_check} for an expression that reads one
   * column, else {@code table_check}, with a number when it is taken.
   */
  private List<CheckConstraint> checks(final String table, final Map<String, Spec> columns, final Set<String> ends,
      final List<CreateTableStatement.Constraint> written, final Set<String> foreignKeyNames) {
    final List<CreateTableStatement.Constraint> inOrder = new ArrayList<>(written);
    inOrder.sort(Comparator.<CreateTableStatement.Constraint>comparingInt(each -> each.position().line())
        .thenComparingInt(each -> each.position().column()));
    final Set<String> taken = new LinkedHashSet<>(foreignKeyNames);
    final List<CheckConstraint> checks = new ArrayList<>(inOrder.size());
    for (final CreateTableStatement.Constraint constraint : inOrder) {
      final CheckExpression compiled = CheckExpression.compile(table, constraint.value(), column -> {
        if (ends.contains(column))
          throw unsupported("A CHECK that reads an end of a link table", constraint.position());
        final Spec spec = columns.get(column);
        return spec == null ? null : declared(column, spec);
      }, database.getSchema());
      String name = constraint.name() == null ? null : constraint.name().value();
      if (name != null) {
        if (!taken.add(name))
          throw PostgreSQLEvaluationException.duplicateConstraint(name, table);
      } else {
        final String base =
            table + (compiled.columnNames().size() == 1 ? "_" + compiled.columnNames().get(0) : "") + "_check";
        name = base;
        for (int next = 1; !taken.add(name); next++)
          name = base + next;
      }
      checks.add(new CheckConstraint(name, CheckExpression.withWordsFixed(constraint.text(), column -> {
        final Spec spec = columns.get(column);
        return spec == null ? null : declared(column, spec);
      }, database.getSchema())));
    }
    return checks;
  }

  /**
   * One name for two constraints of the table (fork issue #195), as PostgreSQL refuses it. Two checks, two foreign keys, two
   * keys, and a {@code NOT NULL} on two columns are refused where each is read. Here are the others: a written name of a key or a
   * foreign key that another kind of constraint has is {@code 42710}, and a name of a {@code NOT NULL} and a check is
   * {@code 23505}. A name that PostgreSQL would choose is not one of these.
   */
  private static void refuseSharedNames(final String table, final Set<String> notNull, final List<Key> unique,
      final List<ForeignKey> foreignKeys, final List<CheckConstraint> checks) {
    final Set<String> referring = new LinkedHashSet<>();
    foreignKeys.stream().map(ForeignKey::name).filter(Objects::nonNull).forEach(referring::add);
    final Set<String> checked = new LinkedHashSet<>();
    checks.forEach(check -> checked.add(check.name()));
    final Set<String> taken = new LinkedHashSet<>(referring);
    for (final Key key : unique)
      if (key.name() != null) {
        if (referring.contains(key.name()) || checked.contains(key.name()))
          throw PostgreSQLEvaluationException.duplicateConstraint(key.name(), table);
        taken.add(key.name());
      }
    // the foreign key of an end, whose name the checks have not seen
    for (final String name : referring)
      if (checked.contains(name))
        throw PostgreSQLEvaluationException.duplicateConstraint(name, table);
    for (final String name : notNull) {
      if (taken.contains(name))
        throw PostgreSQLEvaluationException.duplicateConstraint(name, table);
      if (checked.contains(name))
        throw PostgreSQLEvaluationException.duplicateCheckAndNotNull(name, table);
    }
  }

  // ------------------------------------------------------------------------------------------------ names

  public static Identifier identifier(final Name name) {
    return new Identifier(name.value(), name.quoted());
  }

  String tableName(final List<Name> name, final SourcePosition position) {
    if (name.size() == 2) {
      final String schema = name.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw unsupported("A table in the schema " + schema, position);
      catalog.requireSchema(identifier(name.get(0)));
    }
    return name.get(name.size() - 1).value();
  }

  /** Whether the name stands for a table already, by the rules the language looks names up with, or for any type. */
  private boolean exists(final Name name) {
    try {
      return catalog.findTable(identifier(name)) != null || database.getSchema().existsType(name.value())
          || Views.find(database, name.value()) != null;
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return true;
    }
  }

  // ------------------------------------------------------------------------------------------------ columns and constraints

  private void readColumn(final String table, final CreateTableStatement.Column column, final Map<String, Spec> columns,
      final List<Key> keys, final List<ForeignKey> foreignKeys) {
    final String name = column.name().value();
    if (SYSTEM_COLUMNS.contains(name))
      throw new PostgreSQLEvaluationException("42701", "column name \"" + name + "\" conflicts with a system column name");
    if (name.startsWith("@"))
      throw unsupported("A column name that starts with @", column.position());
    final Mapped serial = serialType(column.type());
    final Spec spec = new Spec(name, column.position(), serial != null ? serial : type(database, column.type()));
    if (columns.put(name, spec) != null)
      throw new PostgreSQLEvaluationException("42701", "column \"" + name + "\" specified more than once");
    spec.modified = !column.type().modifiers().isEmpty();
    if (serial != null) {
      spec.counted = Counted.SERIAL;
      spec.notNull = true;
    }

    // serial is a default of its own
    boolean defaultSeen = serial != null;
    for (final CreateTableStatement.Constraint constraint : column.constraints()) {
      final String given = constraint.name() == null ? null : constraint.name().value();
      switch (constraint.kind()) {
      case NOT_NULL -> {
        if (spec.nullable)
          throw conflictingNull(table, name);
        spec.notNull = true;
      }
      case NULL -> {
        if (spec.notNull)
          throw conflictingNull(table, name);
        spec.nullable = true;
      }
      case IDENTITY_ALWAYS, IDENTITY_BY_DEFAULT -> {
        requireNotGenerated(table, spec, "identity");
        if (spec.counted == Counted.ALWAYS || spec.counted == Counted.BY_DEFAULT)
          throw new PostgreSQLEvaluationException("42601",
              "multiple identity specifications for column \"" + name + "\" of table \"" + table + "\"");
        if (defaultSeen)
          throw defaultAndIdentity(table, name);
        if (!COUNTED_TYPES.containsKey(spec.mapped.type()))
          throw new PostgreSQLEvaluationException("22023", "identity column type must be smallint, integer, or bigint");
        if (spec.nullable)
          throw conflictingNull(table, name);
        spec.notNull = true;
        spec.counted = constraint.kind() == CreateTableStatement.Kind.IDENTITY_ALWAYS ? Counted.ALWAYS : Counted.BY_DEFAULT;
        if (constraint.value() instanceof Expression.IntegerLiteral start)
          spec.start = startValue(start.value().longValueExact(), COUNTED_TYPES.get(spec.mapped.type()));
      }
      case DEFAULT -> {
        requireNotGenerated(table, spec, "default");
        if (spec.counted == Counted.ALWAYS || spec.counted == Counted.BY_DEFAULT)
          throw defaultAndIdentity(table, name);
        if (defaultSeen)
          throw new PostgreSQLEvaluationException("42601",
              "multiple default values specified for column \"" + name + "\" of table \"" + table + "\"");
        defaultSeen = true;
        spec.literal = constraint.value();
      }
      case UNIQUE -> keys.add(new Key(false, given, List.of(name), constraint.position()));
      case PRIMARY_KEY -> keys.add(new Key(true, given, List.of(name), constraint.position()));
      case FOREIGN_KEY -> foreignKeys.add(new ForeignKey(List.of(name), given, constraint.reference()));
      case CHECK -> {
        // read with the table's own checks, once every column is known
      }
      case GENERATED -> {
        requireOneValueSource(table, name, spec.counted, defaultSeen, spec.generated != null);
        spec.generated = constraint;
      }
      }
    }
  }

  private static void readTableConstraint(final CreateTableStatement.Constraint constraint, final Map<String, Spec> columns,
      final List<Key> keys, final List<ForeignKey> foreignKeys) {
    final String given = constraint.name() == null ? null : constraint.name().value();
    final List<String> names = new ArrayList<>();
    for (final Name column : constraint.columns()) {
      final String name = column.value();
      if (!columns.containsKey(name))
        throw new PostgreSQLEvaluationException("42703", "column \"" + name + "\" named in key does not exist");
      if (names.contains(name))
        throw new PostgreSQLEvaluationException(constraint.kind() == CreateTableStatement.Kind.FOREIGN_KEY ? "42830" : "42701",
            "column \"" + name + "\" appears twice in a constraint");
      names.add(name);
    }
    if (constraint.kind() == CreateTableStatement.Kind.FOREIGN_KEY)
      foreignKeys.add(new ForeignKey(names, given, constraint.reference()));
    else
      keys.add(new Key(constraint.kind() == CreateTableStatement.Kind.PRIMARY_KEY, given, names, constraint.position()));
  }

  private static Key primaryKey(final String table, final List<Key> keys) {
    Key primary = null;
    for (final Key key : keys)
      if (key.primary()) {
        if (primary != null)
          throw new PostgreSQLEvaluationException("42P16", "multiple primary keys for table \"" + table + "\" are not allowed");
        primary = key;
      }
    return primary;
  }

  /**
   * The keys that become an index, the primary key first: as PostgreSQL does, a constraint over the columns of one that is there
   * already adds nothing, but for the name it gives a constraint that has none.
   */
  private static List<Key> distinctKeys(final List<Key> keys, final Key primary) {
    final Map<List<String>, Key> distinct = new LinkedHashMap<>();
    if (primary != null)
      distinct.put(primary.columns(), primary);
    for (final Key key : keys) {
      final Key kept = distinct.putIfAbsent(key.columns(), key);
      if (kept != null && kept.name() == null && key.name() != null)
        distinct.put(key.columns(), new Key(kept.primary(), key.name(), kept.columns(), kept.position()));
    }
    return new ArrayList<>(distinct.values());
  }

  // ------------------------------------------------------------------------------------------------ the ends of an edge

  /**
   * What the foreign key of an end refers to (fork issue #213), checked in PostgreSQL's order and with its SQLSTATEs: the table
   * ({@code 42P01}), the columns ({@code 42703}, {@code 42704} when none is written and there is no primary key, {@code 42830}
   * for their number), a unique key ({@code 42830}) and the type ({@code 42804}). What PostgreSQL accepts and the engine cannot
   * keep is {@code 0A000}, with the column definition to write. A reference to the record id keeps the one form it had.
   */
  private End referencedEnd(final String table, final Spec spec, final ForeignKey key,
      final PostgreSQLQueryEngine.IndexGuard indexes) {
    final CreateTableStatement.Reference reference = key.reference();
    // an edge never stays without its ends, so there is nothing to check later
    if (reference.deferral() != com.arcadedb.schema.ForeignKey.Deferral.NOT_DEFERRABLE)
      throw new PostgreSQLFeatureNotSupportedException("A deferrable foreign key of an end of a link table is not supported by the"
          + " postgresql language (" + reference.position() + ")", "Leave DEFERRABLE out: an edge never stays without its ends");
    final String name = tableName(reference.table(), reference.position());
    if (name.equals(table))
      throw refusedReference(reference.position());
    final Table referenced = catalog.findTable(identifier(reference.table().get(reference.table().size() - 1)));
    if (referenced == null)
      throw new PostgreSQLUndefinedTableException(name);
    requireRead(referenced, reference);
    indexes.reference(referenced.name(), referenced.documentType());
    PostgreSQLQueryEngine.requireSettledIndexes(database, referenced.documentType());
    final Column column = referencedColumn(referenced, reference);
    // an edge ends at a vertex, so a document type and a link table are no ends (fork issue #1071)
    if (referenced.kind() != Table.Kind.VERTEX)
      throw new PostgreSQLFeatureNotSupportedException("A link table with an end that refers to the "
          + (referenced.kind() == Table.Kind.EDGE ? "link table " : "document type ") + referenced.name()
          + " is not supported by the postgresql language (" + reference.position() + ")",
          "An edge ends at a vertex: refer to a table of vertices, such as one that CREATE TABLE made");
    if (column.kind() == Column.Kind.IDENTITY) {
      if (spec.mapped.type() != ColumnType.TEXT || !spec.notNull || spec.literal != null || spec.counted != null
          || reference.onDelete() != CreateTableStatement.Action.CASCADE
          || reference.onUpdate() != CreateTableStatement.Action.NO_ACTION)
        throw refusedReference(reference.position());
      return new End(referenced.name(), null, Table.Action.CASCADE, Table.Action.NO_ACTION);
    }
    if (column.kind() != Column.Kind.PROPERTY || !RelationalCatalog.hasUniqueKey(referenced.documentType(), column.property()))
      throw noUniqueKey(referenced.name());
    final Set<DocumentType> pending = PostgreSQLQueryEngine.pendingKeyOwners(database, referenced.documentType(),
        List.of(column.property()));
    if (!pending.isEmpty() && !RelationalCatalog.hasUniqueKey(referenced.documentType(), column.property(), pending))
      throw uncommittedKey();
    // its value changes with the columns it reads, which the rules of the ends do not watch
    if (column.isGenerated())
      throw new PostgreSQLFeatureNotSupportedException("A link table that refers to a generated column is not supported by the"
          + " postgresql language (" + reference.position() + "). Hint: Refer to a plain column with a unique key");
    if (column.isLink() || !RelationalCatalog.KEY_TYPES.contains(column.type()))
      throw unsupported("A foreign key to a column of type " + column.type(), reference.position());
    final ColumnType own = spec.mapped.type();
    if (own != column.type() && !(TEXTS.contains(own) && TEXTS.contains(column.type()))) {
      if (!comparable(own, column.type()))
        throw new PostgreSQLEvaluationException("42804", "foreign key constraint \""
            + (key.name() != null ? key.name() : table + "_" + spec.name + "_fkey") + "\" cannot be implemented: key columns \""
            + spec.name + "\" and \"" + column.name() + "\" are of incompatible types: " + typeName(own) + " and "
            + typeName(column.type()));
      throw unsupportedEnd("An end of another type than its key", spec, referenced, column, reference);
    }
    // an end has the type of its key, its length or precision too: a text end takes any of them
    // a bare timestamp takes the precision of its key, a written one has to be that precision (fork issue #1107)
    if (own != ColumnType.TEXT && !Objects.equals(spec.mapped.modifier(), column.modifier())
        || spec.modified && TIMES.contains(own) && Column.fractionDigits(spec.mapped.engine()) != column.fractionDigits())
      throw unsupportedEnd("An end of another length or precision than its key", spec, referenced, column, reference);
    if (!spec.notNull)
      throw unsupportedEnd("A nullable end of a link table", spec, referenced, column, reference);
    if (spec.literal != null || spec.counted != null)
      throw unsupportedEnd("A DEFAULT on an end of a link table", spec, referenced, column, reference);
    final Table.Action onDelete = switch (reference.onDelete()) {
      case NO_ACTION -> Table.Action.NO_ACTION;
      case RESTRICT -> Table.Action.RESTRICT;
      case CASCADE -> Table.Action.CASCADE;
      case SET_NULL, SET_DEFAULT -> throw refusedAction("ON DELETE", reference.onDelete(),
          "leave ON DELETE out, or write ON DELETE CASCADE or ON DELETE RESTRICT", reference.position());
    };
    final Table.Action onUpdate = switch (reference.onUpdate()) {
      case NO_ACTION -> Table.Action.NO_ACTION;
      case CASCADE -> Table.Action.CASCADE;
      case RESTRICT, SET_NULL, SET_DEFAULT -> throw refusedAction("ON UPDATE", reference.onUpdate(),
          "leave ON UPDATE out, or write ON UPDATE CASCADE", reference.position());
    };
    return new End(referenced.name(), column.name(), onDelete, onUpdate);
  }

  /** Whether an end refers to the record id of its table. */
  private boolean refersToRecordId(final List<String> ends, final List<ForeignKey> foreignKeys) {
    for (final ForeignKey key : foreignKeys) {
      if (key.columns().size() != 1 || !ends.contains(key.columns().getFirst()))
        continue;
      final CreateTableStatement.Reference reference = key.reference();
      final Table referenced = catalog.findTable(identifier(reference.table().getLast()));
      if (referenced == null)
        continue;
      // before a column is looked up: the error for an ambiguous name lists the columns
      requireRead(referenced, reference);
      final List<Column> found = new ArrayList<>();
      if (reference.columns().isEmpty()) {
        if (referenced.primaryKey() != null)
          referenced.primaryKey().columns().forEach(name -> found.add(referenced.findColumn(Identifier.quoted(name))));
      } else
        reference.columns().forEach(name -> found.add(referenced.findColumn(identifier(name))));
      if (found.stream().anyMatch(column -> column != null && column.kind() == Column.Kind.IDENTITY))
        return true;
    }
    return false;
  }

  /** The one column that a foreign key refers to: the one written, else the primary key of the table. */
  private static Column referencedColumn(final Table referenced, final CreateTableStatement.Reference reference) {
    final List<Column> found = new ArrayList<>();
    if (reference.columns().isEmpty()) {
      final Table.Key primary = referenced.primaryKey();
      if (primary == null)
        throw noPrimaryKey(referenced.name());
      for (final String name : primary.columns())
        found.add(referenced.column(Identifier.quoted(name)));
    } else
      for (final Name name : reference.columns()) {
        final Column column = referenced.findColumn(identifier(name));
        if (column == null)
          throw new PostgreSQLEvaluationException("42703", "column \"" + name.value()
              + "\" referenced in foreign key constraint does not exist. Hint: refer to a column that is alone the primary key"
              + " or a unique key of the table, or to rid, the record id, with ON DELETE CASCADE");
        found.add(column);
      }
    if (found.size() != 1)
      throw new PostgreSQLEvaluationException("42830", "number of referencing and referenced columns for foreign key disagree");
    return found.get(0);
  }

  /** Whether PostgreSQL accepts a foreign key of a column of type {@code own} to a key of another type {@code key}. */
  private static boolean comparable(final ColumnType own, final ColumnType key) {
    return INTEGERS.contains(own) && (INTEGERS.contains(key) || NUMBERS.contains(key))
        || own == ColumnType.NUMERIC && FLOATS.contains(key) || FLOATS.contains(own) && FLOATS.contains(key)
        || TIMES.contains(own) && TIMES.contains(key);
  }

  /** A type as a statement writes it and PostgreSQL's errors name it. */
  private static String typeName(final ColumnType type) {
    return switch (type) {
      case BOOL -> "boolean";
      case INT2 -> "smallint";
      case INT4 -> "integer";
      case INT8 -> "bigint";
      case FLOAT4 -> "real";
      case FLOAT8 -> "double precision";
      default -> type.typeName().toLowerCase(Locale.ROOT);
    };
  }

  /** A refusal of an end that refers to a key, whose hint is the column definition the language keeps. */
  private static PostgreSQLFeatureNotSupportedException unsupportedEnd(final String what, final Spec spec, final Table referenced,
      final Column column, final CreateTableStatement.Reference reference) {
    final StringBuilder definition = new StringBuilder(Identifier.written(spec.name)).append(' ').append(typeName(column.type()))
        .append(column.modifier() == null ? "" : "(" + column.modifier().declaration() + ")")
        .append(column.fractionDigits() == Column.MICROSECONDS ? "" : "(" + column.fractionDigits() + ")")
        .append(" NOT NULL REFERENCES ").append(Identifier.written(referenced.name())).append(" (")
        .append(Identifier.written(column.name())).append(')');
    if (reference.onDelete() == CreateTableStatement.Action.CASCADE)
      definition.append(" ON DELETE CASCADE");
    else if (reference.onDelete() == CreateTableStatement.Action.RESTRICT)
      definition.append(" ON DELETE RESTRICT");
    if (reference.onUpdate() == CreateTableStatement.Action.CASCADE)
      definition.append(" ON UPDATE CASCADE");
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language ("
        + reference.position() + ")", "Write " + definition);
  }

  private static PostgreSQLFeatureNotSupportedException refusedAction(final String clause,
      final CreateTableStatement.Action action, final String instead, final SourcePosition position) {
    return new PostgreSQLFeatureNotSupportedException(clause + " " + action.name().replace('_', ' ')
        + " on an end of a link table is not supported by the postgresql language (" + position + ")",
        Character.toUpperCase(instead.charAt(0)) + instead.substring(1));
  }

  /**
   * Whether the modifier is {@code timestamp(6)} or {@code timestamptz(6)}, or more, which PostgreSQL reduces to 6: the precision that
   * every such column keeps, so there is nothing to keep beside the type.
   */
  private static boolean isMicrosecondPrecision(final String name, final TypeName type) {
    return ("timestamp".equals(name) || "timestamptz".equals(name)) && type.modifiers().size() == 1
        && type.modifiers().get(0) instanceof Expression.IntegerLiteral precision
        && precision.value().compareTo(BigInteger.valueOf(6)) >= 0 && precision.value().bitLength() < Integer.SIZE;
  }

  /**
   * The property type of a {@code timestamp(3)} or {@code timestamp(0)}, with or without a time zone, {@code null} for any other
   * type. The engine has no property type for the other precisions under 6.
   */
  private static Type coarserDatetime(final String name, final TypeName type) {
    if (!("timestamp".equals(name) || "timestamptz".equals(name)) || type.modifiers().size() != 1
        || !(type.modifiers().get(0) instanceof Expression.IntegerLiteral precision))
      return null;
    // compared whole: narrowed to an int, 4294967299 would read as 3
    if (precision.value().equals(BigInteger.valueOf(3)))
      return Type.DATETIME;
    return precision.value().signum() == 0 ? Type.DATETIME_SECOND : null;
  }

  private static PostgreSQLFeatureNotSupportedException refusedReference(final SourcePosition position) {
    return unsupported("A foreign key to a record id (rid) that is no end of a link table (one of the two keys of a join table,"
        + " text NOT NULL REFERENCES a table (rid) ON DELETE CASCADE)", position);
  }

  // ------------------------------------------------------------------------------------------------ types

  /**
   * The type of a column declared {@code serial}, {@code bigserial} or {@code smallserial}, {@code null} for any other type: as in
   * PostgreSQL, the word is no type but a short form of a column definition, which only an unqualified name without a modifier
   * and without {@code []} is.
   */
  static Mapped serialType(final TypeName type) {
    if (type.name().size() != 1 || !type.modifiers().isEmpty() || type.arrayDimensions() != 0)
      return null;
    return switch (type.name().get(0)) {
      case "smallserial", "serial2" -> scalarType("int2");
      case "serial", "serial4" -> scalarType("int4");
      case "bigserial", "serial8" -> scalarType("int8");
      default -> null;
    };
  }

  /**
   * The default of a {@code serial} column as PostgreSQL 18 shows it, with the sequence it would make: as there, its name takes a
   * number when a relation has it.
   *
   * @param added the columns that an {@code ALTER TABLE} adds to the table, whose names hold no sequence yet
   */
  static String serialDefault(final Database database, final String table, final String column, final Set<String> added) {
    return nextvalOf(sequenceName(database, table, column, added));
  }

  /** The name of a new sequence of a {@code serial} or identity column, as {@link #serialDefault} says. */
  static String sequenceName(final Database database, final String table, final String column, final Set<String> added) {
    final String base = table + "_" + column + "_seq";
    String sequence = base;
    for (int next = 1; AlterTablePlan.relationNamed(database, sequence, table, added); next++)
      sequence = base + next;
    return sequence;
  }

  /** The text of the default that takes its values from the sequence. */
  static String nextvalOf(String sequence) {
    if (!sequence.matches("[a-z_][a-z0-9_$]*"))
      sequence = "\"" + sequence.replace("\"", "\"\"") + "\"";
    return "nextval('" + sequence.replace("'", "''") + "'::regclass)";
  }

  static Mapped type(final Database database, final TypeName type) {
    final List<String> parts = type.name();
    final String name = parts.get(parts.size() - 1);
    if (parts.size() > 2 || parts.size() == 2 && !"pg_catalog".equals(parts.get(0)) && !RelationalCatalog.SCHEMA.equals(parts.get(0))
        || type.arrayDimensions() > 1)
      throw unsupportedType(type);
    final boolean array = type.arrayDimensions() == 1;
    if (type.intervalFields() != null)
      throw unsupported("A column of type interval with fields (" + type.intervalFields() + ")", type.position());
    if (array && "timestamptz".equals(name))
      throw new PostgreSQLFeatureNotSupportedException("A column of type timestamptz[] is not supported by the postgresql"
          + " language: write timestamp[] and keep its times in UTC (" + type.position() + ")");
    // fork issue #1107: milliseconds and seconds, which a property of their own keeps, so the catalog's type text is taken back
    final Type precise = array ? null : coarserDatetime(name, type);
    if (precise != null)
      return new Mapped(scalarType(name).type(), precise, null, 0);
    if (!type.modifiers().isEmpty() && !isMicrosecondPrecision(name, type)) {
      // fork issue #226: the length of a varchar and the precision and scale of a numeric, which every write keeps
      if (!array && ("varchar".equals(name) || "numeric".equals(name))) {
        final PgType base = "numeric".equals(name) ? PgType.NUMERIC : PgType.VARCHAR;
        final int[] values = ExpressionCompiler.typeModifiers(type, base);
        final TypeModifier modifier = base == PgType.VARCHAR ? TypeModifier.length(values[0])
            : TypeModifier.numeric(values[0], values.length > 1 ? values[1] : 0);
        final Mapped plain = scalarType(name);
        return new Mapped(plain.type(), plain.engine(), null, 0, modifier);
      }
      // fork issue #872: a char(n), whose modifier says that it is one
      if (!array && "bpchar".equals(name))
        return new Mapped(ColumnType.BPCHAR, Type.STRING, null, 0,
            TypeModifier.blankPadded(ExpressionCompiler.typeModifiers(type, PgType.BPCHAR)[0]));
      // a write rounds to no smaller precision than the column keeps (fork issue #1003)
      if (name.startsWith("timestamp"))
        throw unsupported("A precision under 6 on a column of type " + name + (array ? "[]" : ""), type.position());
      // the other modifier that writes keep: the dimensions of a vector
      if (array || !"vector".equals(name) || type.modifiers().size() != 1
          || !(type.modifiers().get(0) instanceof Expression.IntegerLiteral size))
        throw unsupported("A type modifier on a column of type " + name + (array ? "[]" : ""), type.position());
      if (size.value().signum() <= 0 || size.value().bitLength() > 31 || size.value().intValue() > MAX_DIMENSIONS)
        throw new PostgreSQLEvaluationException("22023", "the dimensions of a vector are between 1 and " + MAX_DIMENSIONS);
      return new Mapped(ColumnType.VECTOR, Type.ARRAY_OF_FLOATS, null, size.value().intValue());
    }
    final Mapped mapped = array ? arrayType(name) : scalarType(name);
    if (mapped == null) {
      // an enum type of the language (fork issue #492), held as the label in a STRING property
      final EnumTypes enumType = array || database == null ? null : EnumTypes.find(database, name);
      if (enumType != null)
        return new Mapped(ColumnType.ENUM, Type.STRING, null, 0, null, enumType);
      throw unsupportedType(type);
    }
    return mapped;
  }

  private static Mapped scalarType(final String name) {
    return switch (name) {
      case "bool" -> new Mapped(ColumnType.BOOL, Type.BOOLEAN, null, 0);
      case "int2" -> new Mapped(ColumnType.INT2, Type.SHORT, null, 0);
      case "int4" -> new Mapped(ColumnType.INT4, Type.INTEGER, null, 0);
      case "int8" -> new Mapped(ColumnType.INT8, Type.LONG, null, 0);
      case "float4" -> new Mapped(ColumnType.FLOAT4, Type.FLOAT, null, 0);
      case "float8" -> new Mapped(ColumnType.FLOAT8, Type.DOUBLE, null, 0);
      case "numeric" -> new Mapped(ColumnType.NUMERIC, Type.DECIMAL, null, 0);
      case "text" -> new Mapped(ColumnType.TEXT, Type.STRING, null, 0);
      case "varchar" -> new Mapped(ColumnType.VARCHAR, Type.STRING, null, 0);
      case "uuid" -> new Mapped(ColumnType.UUID, Type.STRING, null, 0);
      case "jsonpath" -> new Mapped(ColumnType.JSONPATH, Type.STRING, null, 0);
      // the text of the time, which a pattern checks for every language (fork issue #481)
      case "time" -> new Mapped(ColumnType.TIME, Type.STRING, null, 0);
      // the text of the interval, which a pattern checks for every language; its order is not the order of its text (fork issue #481)
      case "interval" -> new Mapped(ColumnType.INTERVAL, Type.STRING, null, 0);
      // the text as written, which a write checks as JSON; the definition of the table says that the column is one
      case "json" -> new Mapped(ColumnType.JSON, Type.STRING, null, 0);
      case "bytea" -> new Mapped(ColumnType.BYTEA, Type.BINARY, null, 0);
      case "date" -> new Mapped(ColumnType.DATE, Type.DATE, null, 0);
      case "timestamp" -> new Mapped(ColumnType.TIMESTAMP, Type.DATETIME_MICROS, null, 0);
      // the instant is held as its time in UTC, and the definition of the table says that the column is one
      case "timestamptz" -> new Mapped(ColumnType.TIMESTAMPTZ, Type.DATETIME_MICROS, null, 0);
      case "jsonb" -> new Mapped(ColumnType.JSONB, Type.JSON, null, 0);
      case "vector" -> new Mapped(ColumnType.VECTOR, Type.ARRAY_OF_FLOATS, null, 0);
      default -> null;
    };
  }

  private static Mapped arrayType(final String element) {
    return switch (element) {
      case "bool" -> new Mapped(ColumnType.BOOL_ARRAY, Type.LIST, "BOOLEAN", 0);
      case "int4" -> new Mapped(ColumnType.INT4_ARRAY, Type.ARRAY_OF_INTEGERS, null, 0);
      case "int8" -> new Mapped(ColumnType.INT8_ARRAY, Type.ARRAY_OF_LONGS, null, 0);
      case "float4" -> new Mapped(ColumnType.FLOAT4_ARRAY, Type.LIST, "FLOAT", 0);
      case "float8" -> new Mapped(ColumnType.FLOAT8_ARRAY, Type.ARRAY_OF_DOUBLES, null, 0);
      case "numeric" -> new Mapped(ColumnType.NUMERIC_ARRAY, Type.LIST, "DECIMAL", 0);
      case "bytea" -> new Mapped(ColumnType.BYTEA_ARRAY, Type.LIST, "BINARY", 0);
      case "text" -> new Mapped(ColumnType.TEXT_ARRAY, Type.LIST, "STRING", 0);
      case "date" -> new Mapped(ColumnType.DATE_ARRAY, Type.LIST, "DATE", 0);
      // the elements keep what a timestamp column keeps
      case "timestamp" -> new Mapped(ColumnType.TIMESTAMP_ARRAY, Type.LIST, "DATETIME_MICROS", 0);
      default -> null;
    };
  }

  private static PostgreSQLFeatureNotSupportedException unsupportedType(final TypeName type) {
    final String written = String.join(".", type.name()) + "[]".repeat(type.arrayDimensions());
    return type.arrayDimensions() > 0 ? unsupported("A column of type " + written, type.position())
        : new PostgreSQLFeatureNotSupportedException("A column of type " + written + " is not supported by the postgresql language ("
            + type.position() + ")", "Make the type first with CREATE TYPE " + written + " AS ENUM ('a', 'b') if it is a set of labels,"
            + " or declare the column text, jsonb or another type of the language");
  }

  // ------------------------------------------------------------------------------------------------ defaults

  /** Reads the constant after {@code DEFAULT} as the value of the column, and as PostgreSQL shows it in the catalog. */
  void readDefault(final Spec spec) {
    Expression literal = spec.literal;
    if (literal instanceof Expression.NullLiteral)
      return;
    final ClockDefault clock = clockDefault(literal);
    if (clock != null) {
      readClockDefault(spec, clock);
      return;
    }
    final ColumnType type = spec.mapped.type();
    if (isRandomUuid(literal)) {
      readUuidDefault(spec, "gen_random_uuid()", type == ColumnType.UUID || type == ColumnType.TEXT || type == ColumnType.VARCHAR,
          PgType.UUID);
      return;
    }
    // gen_random_uuid()::text, which a text column takes as its default
    if (literal instanceof Expression.Cast cast && isRandomUuid(cast.operand()) && cast.type().modifiers().isEmpty()
        && cast.type().arrayDimensions() == 0 && TEXTS.contains(type(database, cast.type()).type())) {
      final ColumnType written = type(database, cast.type()).type();
      readUuidDefault(spec, "(gen_random_uuid())::" + ContainerDefaults.typeName(written), TEXTS.contains(type), PgType.of(written));
      return;
    }
    // 'text'::the_type_of_the_column says what the bare string says
    if (literal instanceof Expression.Cast cast && cast.operand() instanceof Expression.StringLiteral operand
        && cast.type().modifiers().isEmpty() && type(database, cast.type()).type() == type)
      literal = operand;
    if (type == ColumnType.ENUM) {
      readEnumDefault(spec, literal);
      return;
    }
    if (ContainerDefaults.isEmptyArray(literal)) {
      readEmptyArrayDefault(spec, (Expression.Cast) literal);
      return;
    }
    if (!(literal instanceof Expression.StringLiteral || literal instanceof Expression.IntegerLiteral
        || literal instanceof Expression.DecimalLiteral || literal instanceof Expression.BooleanLiteral)) {
      // a constant of another type that the column cannot take is PostgreSQL's 42804
      if (literal instanceof Expression.Cast cast && cast.operand() instanceof Expression.StringLiteral) {
        final Evaluable other = constants().compile(cast);
        Assignments.check(other.type(), other.typeName(), Column.declaration(spec.name, type));
      }
      throw unsupported("A DEFAULT that is not a constant", literal.position());
    }
    if (!DEFAULT_TYPES.contains(type) && !type.isArray())
      throw unsupported("A DEFAULT on a column of type " + type, literal.position());

    final Column column = Column.declaration(spec.name, type);
    final Evaluable compiled = constants().compile(literal);
    Assignments.check(compiled.type(), compiled.typeName(), column);
    Object value;
    try {
      value = Assignments.convert(compiled.eval(new Object[0]), compiled.type(), column);
    } catch (final PostgreSQLEvaluationException e) {
      // PostgreSQL reads a bare string when it creates the table, and any other constant only when a row takes the default
      if (literal instanceof Expression.StringLiteral)
        throw e;
      throw unsupported("A DEFAULT that does not fit the column", literal.position());
    }
    if (type == ColumnType.JSONB || type.isArray()) {
      ContainerDefaults.requireStorable(type, value, literal.position());
      spec.hasDefault = true;
      spec.defaultValue = value;
      spec.defaultText = ContainerDefaults.text(type, value);
      return;
    }
    if (value instanceof Double number && !Double.isFinite(number) || value instanceof Float real && !Float.isFinite(real))
      throw unsupported("A DEFAULT that is not a finite number", literal.position());
    // a date or a time of a constant (fork issue #412): the years PostgreSQL writes without an era or a sign. A timestamptz is
    // held as its time in UTC, as the clock defaults hold it
    if (value instanceof OffsetDateTime instant)
      value = LocalDateTime.ofInstant(instant.toInstant(), ZoneOffset.UTC);
    if (type == ColumnType.DATE || type == ColumnType.TIMESTAMP || type == ColumnType.TIMESTAMPTZ) {
      final LocalDate day = value instanceof LocalDate date ? date : value instanceof LocalDateTime time ? time.toLocalDate() : null;
      if (day == null)
        throw unsupported("This value as a DEFAULT", literal.position());
      if (!PgInfinity.isInfinite(value) && (day.getYear() < 1 || day.getYear() > 9999))
        throw unsupported("A DEFAULT outside the years 1 to 9999", literal.position());
    }
    final Object stored = fitted(spec, value, literal.position());
    // the schema keeps a number as a double when it is read back
    if (stored instanceof BigDecimal decimal && BigDecimal.valueOf(decimal.doubleValue()).compareTo(decimal) != 0)
      throw unsupported("A numeric DEFAULT with more digits than a double keeps", literal.position());
    spec.hasDefault = true;
    spec.defaultValue = stored;
    // as PostgreSQL shows it: the constant as written, before the column rounds or cuts it
    spec.defaultText = defaultText(literal, type, value);
  }

  /** {@code DEFAULT 'sad'} or {@code DEFAULT 'sad'::mood} on a column of an enum type, which PostgreSQL shows as {@code 'sad'::mood}. */
  private static void readEnumDefault(final Spec spec, final Expression written) {
    final EnumTypes enumType = spec.mapped.enumType();
    Expression literal = written;
    if (literal instanceof Expression.Cast cast && cast.operand() instanceof Expression.StringLiteral operand
        && cast.type().modifiers().isEmpty() && cast.type().arrayDimensions() == 0
        && enumType.name().equals(cast.type().name().get(cast.type().name().size() - 1)))
      literal = operand;
    if (!(literal instanceof Expression.StringLiteral text))
      throw unsupported("A DEFAULT of an enum column that is not one of its labels as a string", written.position());
    if (enumType.indexOf(text.value()) < 0)
      throw PostgreSQLEvaluationException.invalidEnumLabel(text.value(), enumType.name());
    spec.hasDefault = true;
    spec.defaultValue = text.value();
    spec.defaultText = "'" + text.value().replace("'", "''") + "'::" + enumType.name();
  }

  /**
   * A constant default as a column with a length, or a precision and a scale, takes it. PostgreSQL makes the table with a
   * default that does not fit and refuses each row that takes it, which the language says at {@code CREATE TABLE} instead.
   */
  private static Object fitted(final Spec spec, final Object value, final SourcePosition position) {
    // a datetime of a lower precision is cut as a write of it is (fork issue #1107)
    if (value instanceof LocalDateTime)
      return Assignments.cut(value, Column.fractionDigits(spec.mapped.engine()));
    final TypeModifier modifier = spec.mapped.modifier();
    if (modifier == null || value == null)
      return value;
    try {
      return modifier.assign(value);
    } catch (final ValidationException e) {
      throw new PostgreSQLFeatureNotSupportedException("A DEFAULT that does not fit its column is not supported by the"
          + " postgresql language (" + position + "): " + e.getMessage(),
          "Write a DEFAULT that fits " + PgType.of(spec.mapped.type()).displayName() + "("
              + (modifier.isNumeric() ? modifier.declaration() : modifier.size()) + ")");
    }
  }

  /** A compiler of expressions that read no column. */
  private ExpressionCompiler constants() {
    return new ExpressionCompiler(new RelationScope(List.of(), catalog), Parameters.of(new Object[0]));
  }

  /** Whether the expression is {@code gen_random_uuid()}. */
  private static boolean isRandomUuid(final Expression expression) {
    return expression instanceof Expression.FunctionCall call && call.args().isEmpty() && !call.distinct() && !call.star()
        && call.over() == null && call.orderBy().isEmpty() && call.filter() == null
        && (call.name().size() == 1 || call.name().size() == 2 && "pg_catalog".equals(call.name().get(0).value()))
        && "gen_random_uuid".equals(call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT));
  }

  private static void readUuidDefault(final Spec spec, final String text, final boolean fits, final PgType from) {
    if (!fits)
      throw PostgreSQLEvaluationException.mismatch("column \"" + spec.name + "\" is of type "
          + PgType.of(spec.mapped.type()).displayName() + " but default expression is of type " + from.displayName());
    spec.hasDefault = true;
    spec.randomUuid = true;
    spec.defaultValue = UUID_DEFAULT;
    spec.defaultText = text;
  }

  /** {@code DEFAULT ARRAY[]::text[]}, whose type has to be the one of the column. */
  private static void readEmptyArrayDefault(final Spec spec, final Expression.Cast cast) {
    final ColumnType type = spec.mapped.type();
    final Mapped written = type(null, cast.type());
    if (written.type() != type) {
      if (!type.isArray())
        throw PostgreSQLEvaluationException.mismatch("column \"" + spec.name + "\" is of type " + ContainerDefaults.typeName(type)
            + " but default expression is of type " + ContainerDefaults.typeName(written.type()));
      throw unsupported("A DEFAULT of another array type than the column", cast.position());
    }
    spec.hasDefault = true;
    spec.defaultValue = List.of();
    spec.defaultText = "ARRAY[]::" + ContainerDefaults.typeName(type);
  }

  /** The default of the clock that {@code expression} is, {@code null} for any other expression (fork issue #222). */
  private static ClockDefault clockDefault(final Expression expression) {
    if (expression instanceof Expression.SpecialFunction special) {
      final ClockDefault clock = switch (special.kind()) {
        case CURRENT_DATE -> ClockDefault.CURRENT_DATE;
        case CURRENT_TIMESTAMP -> ClockDefault.CURRENT_TIMESTAMP;
        case LOCALTIMESTAMP -> ClockDefault.LOCALTIMESTAMP;
        default -> null;
      };
      if (clock != null && !special.args().isEmpty())
        throw new PostgreSQLFeatureNotSupportedException("A DEFAULT with a precision is not supported by the postgresql language:"
            + " write DEFAULT " + clock.text() + " (" + expression.position() + ")");
      return clock;
    }
    if (expression instanceof Expression.FunctionCall call && call.args().isEmpty() && !call.distinct() && !call.star()
        && call.over() == null && call.filter() == null
        && (call.name().size() == 1 || call.name().size() == 2 && "pg_catalog".equals(call.name().get(0).value()))) {
      final String name = call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT);
      if ("now".equals(name))
        return ClockDefault.NOW;
      if ("transaction_timestamp".equals(name))
        return ClockDefault.TRANSACTION_TIMESTAMP;
    }
    return null;
  }

  private static void readClockDefault(final Spec spec, final ClockDefault clock) {
    final ColumnType type = spec.mapped.type();
    if (type != ColumnType.DATE && type != ColumnType.TIMESTAMP && type != ColumnType.TIMESTAMPTZ) {
      if (type == ColumnType.TEXT || type == ColumnType.VARCHAR)
        throw new PostgreSQLFeatureNotSupportedException("A DEFAULT of " + clock.text() + " on a column of type " + type
            + " is not supported by the postgresql language: give the column the type timestamptz (" + spec.literal.position() + ")");
      final PgType from = clock == ClockDefault.CURRENT_DATE ? PgType.DATE
          : clock == ClockDefault.LOCALTIMESTAMP ? PgType.TIMESTAMP : PgType.TIMESTAMPTZ;
      throw PostgreSQLEvaluationException.mismatch("column \"" + spec.name + "\" is of type " + PgType.of(type).displayName()
          + " but default expression is of type " + from.displayName());
    }
    spec.hasDefault = true;
    spec.clock = true;
    spec.defaultValue = ClockDefault.SCHEMA_DEFAULT;
    spec.defaultText = clock.text();
  }

  /**
   * The text of a default as PostgreSQL 18 writes it: a bare string is a constant of the type of the column, a number or a boolean
   * a constant of its own type.
   */
  private static String defaultText(final Expression literal, final ColumnType type, final Object value) {
    if (literal instanceof Expression.BooleanLiteral bool)
      return Boolean.toString(bool.value());
    if (literal instanceof Expression.IntegerLiteral integer) {
      final int bits = integer.value().bitLength();
      return constant(integer.value().toString(), bits < 32 ? ColumnType.INT4 : bits < 64 ? ColumnType.INT8 : ColumnType.NUMERIC);
    }
    if (literal instanceof Expression.DecimalLiteral decimal)
      return constant(decimal.value().toPlainString(), ColumnType.NUMERIC);
    final String text;
    if (value instanceof LocalDate || value instanceof LocalDateTime)
      text = dateTimeText(value, type);
    else if (value instanceof BigDecimal decimal)
      text = decimal.toPlainString();
    else if (value instanceof Double || value instanceof Float)
      text = new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
    else
      text = String.valueOf(value);
    return constant(text, type);
  }

  /**
   * A date or a time as PostgreSQL writes it with {@code DateStyle} ISO: {@code 2026-01-01}, {@code 2026-01-01 12:34:56.789}, and
   * a {@code timestamptz}, which is held in UTC, with {@code +00} as a session in UTC shows it.
   */
  private static String dateTimeText(final Object value, final ColumnType type) {
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0)
      return PgInfinity.text(infinite);
    if (value instanceof LocalDate date)
      return date.toString();
    final LocalDateTime time = (LocalDateTime) value;
    final StringBuilder out = new StringBuilder().append(time.toLocalDate()).append(' ')
        .append(String.format(Locale.ROOT, "%02d:%02d:%02d", time.getHour(), time.getMinute(), time.getSecond()));
    final int micros = time.getNano() / 1000;
    if (micros != 0)
      out.append('.').append(String.format(Locale.ROOT, "%06d", micros).replaceFirst("0+$", ""));
    return type == ColumnType.TIMESTAMPTZ ? out.append("+00").toString() : out.toString();
  }

  private static String constant(final String text, final ColumnType type) {
    if (type == ColumnType.BOOL)
      return text;
    if (type == ColumnType.INT4 && !text.startsWith("-"))
      return text;
    if (type == ColumnType.NUMERIC && Character.isDigit(text.charAt(0)) && text.indexOf('.') >= 0)
      return text;
    return ContainerDefaults.quoted(text) + "::" + ContainerDefaults.typeName(type);
  }

  // ------------------------------------------------------------------------------------------------ the schema

  private TableDefinition definition(final String table, final Map<String, Spec> columns, final List<Key> keys,
      final Map<String, ForeignKey> ends, final Set<String> keyNames) {
    final Set<String> names = new LinkedHashSet<>(keyNames);
    final Set<String> text = new LinkedHashSet<>();
    final Set<String> instants = new LinkedHashSet<>();
    final Set<String> uuids = new LinkedHashSet<>();
    final Set<String> jsons = new LinkedHashSet<>();
    for (final Spec spec : columns.values())
      if (spec.mapped.type() == ColumnType.TEXT)
        text.add(spec.name);
      else if (spec.mapped.type() == ColumnType.UUID)
        uuids.add(spec.name);
      else if (spec.mapped.type() == ColumnType.JSON)
        jsons.add(spec.name);
      else if (spec.mapped.type() == ColumnType.TIMESTAMPTZ)
        instants.add(spec.name);
    Table.Key primary = null;
    final List<Table.Key> unique = new ArrayList<>();
    for (final Key key : keys) {
      final String base = key.primary() ? table + "_pkey" : table + "_" + String.join("_", key.columns()) + "_key";
      String name = key.name() != null ? key.name() : base;
      // a table that was renamed kept the names of its keys, so a default name may be taken: it gets a number
      for (int next = 1; key.name() == null && AlterTablePlan.relationNamed(database, name); next++)
        name = base + next;
      // a key is an index, and an index is a relation of its own in PostgreSQL
      final boolean typeName = key.name() != null
          && (name.equals(table) || AlterTablePlan.relationNamed(database, name));
      if (typeName || !names.add(name))
        throw PostgreSQLEvaluationException.duplicateRelation(
            typeName && (name.equals(table) || database.getSchema().existsType(name)) ? AlreadyExistsException.Kind.TYPE
                : AlreadyExistsException.Kind.INDEX, name);
      if (key.primary())
        primary = new Table.Key(name, key.columns());
      else
        unique.add(new Table.Key(name, key.columns()));
    }
    final Map<String, String> foreignKeys = new LinkedHashMap<>();
    for (final Map.Entry<String, ForeignKey> end : ends.entrySet()) {
      final String name = end.getValue().name() != null ? end.getValue().name() : table + "_" + end.getKey() + "_fkey";
      if (!names.add(name))
        throw PostgreSQLEvaluationException.duplicateConstraint(name, table);
      foreignKeys.put(end.getKey(), name);
    }
    final Map<String, String> defaults = new LinkedHashMap<>();
    final Map<String, String> identity = new LinkedHashMap<>();
    for (final Spec spec : columns.values())
      if (spec.hasDefault)
        defaults.put(spec.name, spec.defaultText);
      else if (spec.counted != null) {
        final String sequence = sequenceName(database, table, spec.name, Set.of());
        // the sequence is made first, so a key that the statement names like it is refused, as by PostgreSQL
        for (final Table.Key key : keysOf(primary, unique))
          if (key.name().equals(sequence))
            throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.INDEX, key.name());
        if (spec.counted == Counted.SERIAL)
          defaults.put(spec.name, nextvalOf(sequence));
        else {
          identity.put(spec.name, spec.counted == Counted.ALWAYS ? Column.ALWAYS : Column.BY_DEFAULT);
          spec.identitySequence = sequence;
        }
      }
    return new TableDefinition(List.copyOf(columns.keySet()), text, primary, unique, defaults, foreignKeys, instants, identity,
        uuids, jsons);
  }

  private static List<Table.Key> keysOf(final Table.Key primary, final List<Table.Key> unique) {
    final List<Table.Key> keys = new ArrayList<>(unique);
    if (primary != null)
      keys.add(primary);
    return keys;
  }

  private void create(final String table, final Map<String, Spec> columns, final List<Key> keys,
      final Map<String, End> endTables, final boolean uniqueEnds, final TableDefinition definition,
      final List<com.arcadedb.schema.ForeignKey> checked, final List<CheckConstraint> checks) {
    final Schema schema = database.getSchema();
    final boolean edge = !endTables.isEmpty();
    // in the order of source and target
    final List<String> ends = List.copyOf(endTables.keySet());
    final DocumentType type = edge ? schema.buildEdgeType().withName(table).withUnique(uniqueEnds).create()
        : schema.buildVertexType().withName(table).create();
    boolean made = false;
    final List<String> counters = new ArrayList<>();
    try {
      for (final Spec spec : columns.values())
        if (!endTables.containsKey(spec.name)) {
          final Property property = createProperty(type, spec);
          if (spec.counted != null) {
            final String counter = Sequences.create(database, table, spec.name, COUNTED_TYPES.get(spec.mapped.type()), spec.start);
            counters.add(counter);
            property.setDefaultValue(Sequences.defaultDefinition(counter));
          }
          if (spec.identitySequence != null)
            property.setCustomValue(Sequences.IDENTITY_NAME_KEY, spec.identitySequence);
        }
      for (final Key key : keys)
        if (key.columns().stream().noneMatch(endTables::containsKey))
          CreateIndexPlan.treeIndex(database, type.getName(), true, key.columns().toArray(new String[0]));
        else if (!key.columns().equals(ends))
          CreateIndexPlan.treeIndex(database, type.getName(), true, endpointProperties(type, ends, key.columns()));
      if (edge) {
        type.setCustomValue(EdgeEndpoints.END_COLUMNS_KEY, new JSONArray(ends).toString());
        declare(type, endTables.get(ends.get(0)), EdgeEndpoints.SOURCE_KEY, EdgeEndpoints.SOURCE_COLUMN_KEY,
            EdgeEndpoints.SOURCE_ON_DELETE_KEY, EdgeEndpoints.SOURCE_ON_UPDATE_KEY);
        declare(type, endTables.get(ends.get(1)), EdgeEndpoints.TARGET_KEY, EdgeEndpoints.TARGET_COLUMN_KEY,
            EdgeEndpoints.TARGET_ON_DELETE_KEY, EdgeEndpoints.TARGET_ON_UPDATE_KEY);
      }
      type.setCustomValue(TableDefinition.CUSTOM_KEY, definition.toJson());
      createForeignKeys(type, checked);
      if (!checks.isEmpty())
        type.setCustomValue(CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(checks));
      made = true;
      created = type;
    } finally {
      // the schema is not transactional: a table that could not be made whole is taken back
      if (!made)
        StatementGuard.unstopped(() -> {
          schema.dropType(table);
          Sequences.drop(database, counters);
        });
    }
  }

  /**
   * The properties of a key over the columns of an edge type, in their order: the source column is the endpoint {@code @out} and
   * the target column is {@code @in}, declared as links as a unique edge type declares them for its index. The endpoint of an
   * edge is one vertex, and a vertex has one key, so the index keeps what the key over the columns says.
   */
  private static String[] endpointProperties(final DocumentType type, final List<String> ends, final List<String> columns) {
    final String[] properties = new String[columns.size()];
    for (int i = 0; i < properties.length; i++) {
      final String column = columns.get(i);
      final int end = ends.indexOf(column);
      properties[i] = end < 0 ? column : end == 0 ? Property.OUT_PROPERTY : Property.IN_PROPERTY;
      if (end >= 0 && !type.existsProperty(properties[i]))
        type.createProperty(properties[i], Type.LINK);
    }
    return properties;
  }

  /**
   * Declares one end on the edge type ({@link EdgeEndpoints}): its table, and for an end that refers to a key, the column and the
   * rules that differ from what an absent entry says.
   */
  private static void declare(final DocumentType type, final End end, final String tableKey, final String columnKey,
      final String onDeleteKey, final String onUpdateKey) {
    type.setCustomValue(tableKey, end.table());
    if (end.column() == null)
      return;
    type.setCustomValue(columnKey, end.column());
    if (end.onDelete() != Table.Action.CASCADE)
      type.setCustomValue(onDeleteKey, end.onDelete().sql());
    if (end.onUpdate() != Table.Action.NO_ACTION)
      type.setCustomValue(onUpdateKey, end.onUpdate().sql());
  }

  Property createProperty(final DocumentType type, final Spec spec) {
    final Mapped mapped = spec.mapped;
    final Property property = mapped.ofType() == null ? type.createProperty(spec.name, mapped.engine())
        : type.createProperty(spec.name, mapped.engine(), mapped.ofType());
    if (spec.notNull) {
      property.setMandatory(true);
      property.setNotNull(true);
    }
    if (mapped.dimensions() > 0) {
      property.setMin(Integer.toString(mapped.dimensions()));
      property.setMax(Integer.toString(mapped.dimensions()));
    }
    if (mapped.type() == ColumnType.UUID)
      property.setRegexp(UUID_PATTERN);
    if (mapped.type() == ColumnType.JSONPATH)
      property.setCustomValue(Column.JSONPATH_KEY, Boolean.TRUE);
    if (mapped.type() == ColumnType.TIME) {
      property.setRegexp(TIME_PATTERN);
      property.setCustomValue(Column.TIME_KEY, Boolean.TRUE);
    }
    if (mapped.type() == ColumnType.INTERVAL) {
      property.setRegexp(INTERVAL_PATTERN);
      property.setCustomValue(Column.INTERVAL_KEY, Boolean.TRUE);
    }
    if (mapped.enumType() != null) {
      // the labels of the type, which the engine checks for every language, and the type, which the catalogs show (fork issue #492)
      property.setRegexp(mapped.enumType().pattern());
      property.setCustomValue(Column.ENUM_KEY, mapped.enumType().name());
    }
    if (mapped.modifier() != null)
      // fork issue #226: the engine applies it to the writes of every language
      property.setCustomValue(TypeModifier.CUSTOM_KEY, mapped.modifier().declaration());
    setDefault(property, spec);
    return property;
  }

  /** The default of the column that {@code spec} read, on its property; nothing for a column without one. */
  static void setDefault(final Property property, final Spec spec) {
    final Mapped mapped = spec.mapped;
    if (spec.counter != null)
      property.setDefaultValue(Sequences.defaultDefinition(spec.counter));
    else if (spec.clock)
      // an expression of the sql language, which reads the clock for each record that another language creates
      property.setDefaultValue(ClockDefault.SCHEMA_DEFAULT);
    else if (spec.randomUuid)
      property.setDefaultValue(UUID_DEFAULT);
    else if (spec.hasDefault && (mapped.type() == ColumnType.JSONB || mapped.type().isArray()))
      ContainerDefaults.set(property, mapped.type(), spec.defaultValue, spec.literal.position());
    else if (spec.hasDefault && spec.defaultValue instanceof LocalDate date)
      // an expression of the sql language (fork issue #412): the first millisecond of the day in UTC, which a DATE property
      // reads as that day whatever the time zone of the database
      property.setDefaultValue(Long.toString(date.toEpochDay() * MS_IN_A_DAY));
    else if (spec.hasDefault && spec.defaultValue instanceof LocalDateTime time
        && (mapped.engine() == Type.DATETIME || mapped.engine() == Type.DATETIME_SECOND))
      // such a property reads a text in the time zone of the database, and a number as the milliseconds of the UTC wall clock
      property.setDefaultValue(Long.toString(time.toInstant(ZoneOffset.UTC).toEpochMilli()));
    else if (spec.hasDefault && spec.defaultValue instanceof LocalDateTime time)
      // an expression of the sql language: the wall clock as a literal, which a DATETIME_MICROS property reads as written
      property.setDefaultValue(ContainerDefaults.sqlLiteral(time.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)));
    else if (spec.hasDefault) {
      // a default that is a string is an expression of the sql language: it is written as a literal of that language
      final Object value =
          spec.defaultValue instanceof String text ? ContainerDefaults.sqlLiteral(text) : spec.defaultValue;
      property.setDefaultValue(value);
      if (spec.defaultValue instanceof String text && !Objects.equals(text, property.getDefaultValue()))
        throw unsupported("This text as a DEFAULT", spec.literal.position());
    }
  }

  // ------------------------------------------------------------------------------------------------ errors

  static PostgreSQLEvaluationException defaultAndIdentity(final String table, final String column) {
    return new PostgreSQLEvaluationException("42601",
        "both default and identity specified for column \"" + column + "\" of table \"" + table + "\"");
  }

  static PostgreSQLEvaluationException conflictingNull(final String table, final String column) {
    return new PostgreSQLEvaluationException("42601",
        "conflicting NULL/NOT NULL declarations for column \"" + column + "\" of table \"" + table + "\"");
  }

  private static PostgreSQLFeatureNotSupportedException unsupported(final String what, final SourcePosition position) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language (" + position + ")");
  }
}

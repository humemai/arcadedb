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
import com.arcadedb.database.async.DatabaseAsyncExecutorImpl;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.catalog.DroppedIndexes;
import com.arcadedb.query.postgresql.catalog.NotValidConstraints;
import com.arcadedb.query.postgresql.catalog.ClockDefault;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.Format;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.query.postgresql.eval.TransactionClock;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.schema.CheckConstraint;
import com.arcadedb.schema.CheckConstraints;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TimeSeriesType;
import com.arcadedb.schema.Type;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.security.SecurityHelper;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.IdentityHashMap;
import java.util.Collections;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * {@code ALTER TABLE} (fork issue #230) on a table that {@code CREATE TABLE} made: {@code ADD COLUMN} with its {@code NOT NULL}
 * and {@code DEFAULT}, {@code SET} and {@code DROP DEFAULT}, {@code SET} and {@code DROP NOT NULL}, {@code ADD} and
 * {@code DROP CONSTRAINT}, and {@code DROP} and {@code RENAME COLUMN}. The rows that exist end up
 * as PostgreSQL leaves them: an added column with a default is written into each of them (one value of the clock for all, a new
 * uuid for each), and one without reads {@code NULL}. The result is in the schema of the engine, so every language sees it.
 * <p>
 * One statement is all or nothing. What the rows say is checked before the schema changes where it can be; the rows are then
 * written in one transaction, and a failure takes the schema changes back. In a transaction block the rows are written in the
 * transaction of the block. The schema of the engine is not transactional: its changes are there at once, for other sessions
 * too, and {@link #takeBack} undoes them when the transaction does not commit. A statement that fails after it dropped an index
 * and changed rows, inside a transaction that goes on, is taken back once that has ended, because an index is built over the
 * rows as they are then.
 */
public final class AlterTablePlan {
  /** A column as the statement sees it after the actions before. */
  private static final class State {
    final String             property;
    final CreateTablePlan.Mapped mapped;
    String                   identity;
    boolean                  notNull;

    State(final String property, final CreateTablePlan.Mapped mapped, final String identity, final boolean notNull) {
      this.property = property;
      this.mapped = mapped;
      this.identity = identity;
      this.notNull = notNull;
    }
  }

  /** The custom value of a type that keeps the names given to a {@code NOT NULL}, which the schema has no place for. */
  static final String NOT_NULL_NAMES_KEY = "postgresql_not_null_names";
  /** The column of each name of {@link #NOT_NULL_NAMES_KEY} that a statement gave to a {@code NOT NULL}. */
  static final String NOT_NULL_COLUMNS_KEY = "postgresql_not_null_columns";

  private final Database            database;
  private final RelationalCatalog   catalog;
  private final AlterTableStatement statement;
  private final Parameters          parameters;
  /** What the client is told about the relationships of the foreign keys. */
  private final List<String>        notices          = new ArrayList<>();
  private final CreateTablePlan     declarations;
  private final PostgreSQLQueryEngine.IndexGuard indexes;
  /** how to take back each change of the schema, the last one first */
  private final Deque<Runnable>     undo             = new ArrayDeque<>();
  /** the counters of serial columns whose default the statement replaced, dropped once the change is final */
  private final List<String>        replacedCounters = new ArrayList<>();
  /** the added columns under whose names records hold values already (fork issue #1135) */
  private final Set<String>         takenOver        = new HashSet<>();
  /** whether the statement has changed rows, and whether it has dropped an index that the take-back builds again */
  private boolean                   rowsWritten;
  private boolean                   indexDropped;
  private DocumentType              table;
  /** the constraints of the statement that are added NOT VALID, told apart by identity */
  private final Set<CreateTableStatement.Constraint> unchecked = Collections.newSetFromMap(new IdentityHashMap<>());

  /** @param parameters the parameters at the time of the statement, which a default of the clock reads */
  public AlterTablePlan(final Database database, final RelationalCatalog catalog, final AlterTableStatement statement,
      final Parameters parameters) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
    this.parameters = parameters;
    this.declarations = new CreateTablePlan(database, catalog, null);
    this.indexes = new PostgreSQLQueryEngine.IndexGuard(database);
  }

  /** Changes the table; the answer has no column and no row. */
  public PostgreSQLResultSet execute() {
    // asked before anything is looked up, as by DropPlan: a refusal names types and constraints (fork issue #355)
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = declarations.tableName(statement.table(), statement.position());
    if (statement.skipped())
      return answer("ALTER TABLE " + name + ": no such table, nothing to do");
    Views.requireNotView(database, name, "ALTER TABLE");
    final Table table = catalog.findTable(CreateTablePlan.identifier(statement.table().get(statement.table().size() - 1)));
    if (table == null) {
      if (statement.ifExists())
        return answer("ALTER TABLE " + name + ": no such table, nothing to do");
      throw new PostgreSQLUndefinedTableException(name);
    }
    // a user who may not read the table is not told what is wrong with the change (fork issue #361)
    return ReadPermission.withoutDescribing(database, table.name(),
        statement.table().get(statement.table().size() - 1).value(), "",
        () -> {
          try (indexes) {
            indexes.hold(table.name(), table.documentType());
            return guardedChange(table);
          }
        });
  }

  private PostgreSQLResultSet guardedChange(final Table table) {
    try {
      return change(table);
    } finally {
      // Keep other sessions out until rollback has restored the old indexes and declarations, even
      // if the statement failed and its undo has to wait for the end of the transaction.
      if (changedSchema())
        PostgreSQLQueryEngine.holdPendingAlter(database, table.documentType());
    }
  }

  private PostgreSQLResultSet change(final Table table) {
    PostgreSQLQueryEngine.requireSettledIndexes(database, table.documentType());
    // a type that CREATE TABLE did not make takes new columns (fork issue #1099) and no other change
    if (TableDefinition.of(table.documentType()) == null && (table.documentType() instanceof TimeSeriesType
        || !statement.actions().stream().allMatch(AlterTableStatement.AddColumn.class::isInstance)))
      throw madeAnotherWay(table);
    this.table = table.documentType();

    boolean done = false;
    try {
      if (statement.actions().stream().anyMatch(AlterTablePlan::needsOneTransaction))
        // rows change or are checked after the schema has changed, so the statement is one transaction, which a failure rolls
        // back. It is not run again, because it changes the schema
        database.transaction(() -> apply(table), true, 1);
      else
        apply(table);
      done = true;
    } catch (final RuntimeException e) {
      throw WriteErrors.translate(e, database);
    } finally {
      // inside a transaction that goes on, the rows are still as this statement left them, and an index that it dropped would be
      // built over them: the caller then takes the schema back once that transaction has ended
      if (!done && !(rowsWritten && indexDropped && database.isTransactionActive()))
        try {
          takeBack();
        } catch (final RuntimeException e) {
          // the caller sees why the statement failed, and tries again what is left: see takeBackPending()
          LogManager.instance().log(this, Level.WARNING, "Cannot take back a change of ALTER TABLE", e);
        }
    }
    return answer("ALTER TABLE " + table.name()).withNotices(notices);
  }

  /** A key that refers to what the statement drops, named only when the user may read its table. */
  private String dependency(final Referring referring) {
    return ReadPermission.granted(database, referring.declaring()) ?
        "constraint " + referring.key().name() + " on table " + referring.declaring() :
        "a constraint of " + ReadPermission.shown(database, referring.declaring());
  }

  private String shownList(final List<String> tables) {
    return String.join(", ", tables.stream().map(table -> ReadPermission.shown(database, table)).toList());
  }

  /** Whether the action drops or renames a column, or adds or drops a constraint. */
  private static boolean needsOneTransaction(final AlterTableStatement.Action action) {
    return switch (action) {
      case AlterTableStatement.DropColumn ignored -> true;
      // only the declaration changes
      case AlterTableStatement.DropExpression ignored -> false;
      case AlterTableStatement.DropConstraint ignored -> true;
      case AlterTableStatement.RenameColumn ignored -> true;
      case AlterTableStatement.SetType ignored -> true;
      // only the names change
      case AlterTableStatement.RenameConstraint ignored -> false;
      // only the declaration changes
      case AlterTableStatement.AlterConstraint ignored -> false;
      // the engine moves the files of the type, and no row changes
      case AlterTableStatement.RenameTable ignored -> false;
      case AlterTableStatement.AddConstraint ignored -> true;
      case AlterTableStatement.AddColumn add -> add.column().constraints().stream()
          .anyMatch(constraint -> constraint.kind() != CreateTableStatement.Kind.NOT_NULL
              && constraint.kind() != CreateTableStatement.Kind.NULL && constraint.kind() != CreateTableStatement.Kind.DEFAULT);
      case AlterTableStatement.SetDefault ignored -> false;
      case AlterTableStatement.SetNotNull ignored -> false;
      // its name is checked last, and a refusal then takes back the rows that another action of the statement wrote
      case AlterTableStatement.AddIdentity ignored -> true;
      case AlterTableStatement.NoEffect ignored -> false;
      // the rows are read before the constraint is marked as validated
      case AlterTableStatement.ValidateConstraint ignored -> true;
    };
  }

  private void apply(final Table found) {
    final String typeName = found.documentType().getName();
    // as PostgreSQL does, the columns and constraints are dropped first
    boolean reshaped = false;
    for (final AlterTableStatement.Action action : statement.actions())
      if (action instanceof AlterTableStatement.DropColumn drop) {
        dropColumn(typeName, drop);
        reshaped = true;
      } else if (action instanceof AlterTableStatement.DropConstraint drop) {
        dropConstraint(typeName, drop);
        reshaped = true;
      } else if (action instanceof AlterTableStatement.RenameColumn rename) {
        renameColumn(typeName, rename);
        reshaped = true;
      } else if (action instanceof AlterTableStatement.AlterConstraint alter) {
        alterConstraint(typeName, alter);
        reshaped = true;
      } else if (action instanceof AlterTableStatement.RenameConstraint rename) {
        renameConstraint(typeName, rename);
        renameCommentsBelow(typeName, rename.from().value(), rename.to().value());
        return;
      } else if (action instanceof AlterTableStatement.RenameTable rename) {
        renameTable(found, rename);
        return;
      }
    forgetConstraintComments(typeName);
    // then the types change, all at once, so that every USING reads the rows as they were
    final List<AlterTableStatement.SetType> types = statement.actions().stream()
        .filter(AlterTableStatement.SetType.class::isInstance).map(AlterTableStatement.SetType.class::cast).toList();
    if (!types.isEmpty()) {
      changeTypes(typeName, types);
      reshaped = true;
    }
    if (reshaped && statement.actions().stream().allMatch(action -> action instanceof AlterTableStatement.DropColumn
        || action instanceof AlterTableStatement.DropConstraint || action instanceof AlterTableStatement.RenameColumn
        || action instanceof AlterTableStatement.SetType || action instanceof AlterTableStatement.AlterConstraint))
      return;
    final Table table = reshaped ? current(typeName) : found;
    final DocumentType type = table.documentType();
    final boolean made = TableDefinition.of(type) != null;
    final TableDefinition declared = TableDefinition.declared(type);
    final TableDefinition definition = declared != null ? declared : TableDefinition.empty();

    // every other action is read, and what the rows say about it checked, before it changes anything
    final Map<String, CreateTablePlan.Spec> added = new LinkedHashMap<>();
    final Map<String, State> changed = new LinkedHashMap<>();
    final Map<String, CreateTablePlan.Spec> defaults = new LinkedHashMap<>();
    final Map<String, Boolean> notNull = new LinkedHashMap<>();
    final List<CreateTableStatement.Constraint> constraints = new ArrayList<>();
    final List<Name> validations = new ArrayList<>();
    // the defaults that SET DEFAULT gives to a column of this statement, once its rows have the one of the definition
    final Map<String, CreateTablePlan.Spec> later = new LinkedHashMap<>();
    // the columns that become identity columns, once the rest of the statement has made them what they are
    final Map<String, AlterTableStatement.AddIdentity> identities = new LinkedHashMap<>();
    // the generated columns that keep their values and lose their expression
    final Set<String> expressions = new LinkedHashSet<>();
    for (final AlterTableStatement.Action action : statement.actions())
      switch (action) {
      case AlterTableStatement.SetType ignored -> {
        // done above
      }
      case AlterTableStatement.NoEffect none -> {
        if (none.column() != null)
          column(table, none.column(), added, changed);
      }
      case AlterTableStatement.RenameTable ignored -> {
        // done above
      }
      case AlterTableStatement.DropColumn ignored -> {
        // done above
      }
      case AlterTableStatement.DropConstraint ignored -> {
        // done above
      }
      case AlterTableStatement.RenameColumn ignored -> {
        // done above
      }
      case AlterTableStatement.RenameConstraint ignored -> {
        // done above
      }
      case AlterTableStatement.AlterConstraint ignored -> {
        // done above
      }
      case AlterTableStatement.AddColumn add -> {
        final int before = added.size();
        readColumn(table, add, added, constraints);
        // IF NOT EXISTS of a column that is there adds nothing, and no name either
        if (added.size() > before)
          keepNotNullNames(table, add.column());
      }
      case AlterTableStatement.AddConstraint add -> {
        constraints.add(add.constraint());
        if (add.notValid())
          unchecked.add(add.constraint());
      }
      // once the constraints of this statement are there
      case AlterTableStatement.ValidateConstraint validate -> validations.add(validate.name());
      case AlterTableStatement.DropExpression drop -> {
        final State column = column(table, drop.column(), added, changed);
        final Column existing = table.findColumn(CreateTablePlan.identifier(drop.column()));
        if (existing != null && existing.isGenerated()) {
          if (ownGenerated(type).stream().noneMatch(each -> each.property().equals(column.property)))
            throw changesSuperType("ALTER COLUMN DROP EXPRESSION of");
          expressions.add(column.property);
        } else if (!drop.ifExists())
          throw new PostgreSQLEvaluationException("55000", "column \"" + drop.column().value() + "\" of relation \""
              + table.name() + "\" is not a generated column");
      }
      case AlterTableStatement.AddIdentity add -> {
        final State column = column(table, add.column(), added, changed);
        requireNotGenerated(table, add.column(), added);
        if (!CreateTablePlan.COUNTED_TYPES.containsKey(column.mapped.type()))
          throw new PostgreSQLEvaluationException("22023", "identity column type must be smallint, integer, or bigint");
        if (column.identity != null)
          throw new PostgreSQLEvaluationException("55000",
              "column \"" + add.column().value() + "\" of relation \"" + table.name() + "\" is already an identity column");
        final CreateTablePlan.Spec own = added.get(column.property);
        if (own == null && onlyInherited(type, column.property))
          throw changesSuperType("ALTER COLUMN ADD GENERATED of");
        final CreateTablePlan.Spec set = own == null ? defaults.get(column.property) : later.get(column.property);
        if (set != null ? set.hasDefault
            : own != null ? own.literal != null || own.counted != null
            : type.getPropertyIfExists(column.property).getDefaultValueDefinition() != null)
          throw new PostgreSQLEvaluationException("55000",
              "column \"" + add.column().value() + "\" of relation \"" + table.name() + "\" already has a default value");
        column.identity = add.always() ? Column.ALWAYS : Column.BY_DEFAULT;
        identities.put(column.property, add);
      }
      case AlterTableStatement.SetDefault set -> {
        final State column = column(table, set.column(), added, changed);
        if (column.identity != null)
          throw identityColumn(table, set.column());
        requireNotGenerated(table, set.column(), added);
        final boolean inherited = !added.containsKey(column.property) && onlyInherited(type, column.property);
        final CreateTablePlan.Spec spec = new CreateTablePlan.Spec(column.property, statement.position(), column.mapped);
        spec.literal = set.value() instanceof Expression.NullLiteral ? null : set.value();
        // before nextval is read, which would say what to do about a sequence that the column of this table does not own
        if (inherited && spec.literal != null && Sequences.keyOf(
            type.getPolymorphicPropertyIfExists(column.property).getDefaultValueDefinition()) != null)
          throw changesSuperType("ALTER COLUMN SET or DROP DEFAULT of");
        if (spec.literal != null && !readNextval(table, spec))
          declarations.readDefault(spec);
        if (inherited) {
          if (!inheritsAlready(database, type, spec))
            throw changesSuperType("ALTER COLUMN SET or DROP DEFAULT of");
          break;
        }
        // for a column of this statement PostgreSQL fills the rows with the default of the definition, not with this one
        (added.containsKey(column.property) ? later : defaults).put(column.property, spec);
      }
      case AlterTableStatement.SetNotNull set -> {
        final State column = column(table, set.column(), added, changed);
        if (!set.notNull()) {
          if (table.primaryKey() != null && table.primaryKey().columns().contains(set.column().value()))
            throw new PostgreSQLEvaluationException("42P16",
                "column \"" + set.column().value() + "\" is in a primary key");
          if (column.identity != null)
            throw identityColumn(table, set.column());
          if (!added.containsKey(column.property)) {
            requireNoInheritedNotNull(table, column.property);
            requireNoKeyBelow(type, column.property);
          }
        }
        if (!added.containsKey(column.property) && onlyInherited(type, column.property)) {
          // the engine keeps one declaration of an inherited column, so a NOT NULL of this table alone would be lost when the super
          // type drops its own, also where the column is NOT NULL now (fork issue #894). DROP has nothing to change here
          if (set.notNull())
            throw refused("ALTER COLUMN SET NOT NULL of an inherited column, a NOT NULL of this table alone,", statement.position(),
                "For this table alone, ADD CHECK (" + Format.quoteIdent(set.column().value()) + " IS NOT NULL) to it; for every table under it, set"
                    + " NOT NULL on the table that declares the column");
          break;
        }
        if (!set.notNull()) {
          // its comment goes now: a NOT NULL that the statement makes again has the name, and no comment
          if (column.notNull) {
            final String constraint = notNullName(type, table.name(), column.property);
            for (final String name : withTypesBelow(typeName))
              // a table below keeps the comment where it has a constraint of the name from somewhere else too
              if (name.equals(typeName) || !keepsWithout(database.getSchema().getType(name), constraint, typeName))
                setCustomValue(name, Comments.constraintKey(constraint), null);
          }
          forgetNotNullNames(typeName, column.property);
        }
        column.notNull = set.notNull();
        final CreateTablePlan.Spec own = added.get(column.property);
        if (own == null)
          notNull.put(column.property, set.notNull());
        else
          own.notNull = set.notNull();
      }
      }

    if (!made && !constraints.isEmpty())
      throw refused("A " + constraints.getFirst().kind().name().replace('_', ' ') + " constraint of a column added to a table that"
          + " CREATE TABLE did not make", constraints.getFirst().position(),
          "Add the column without it, and then, for a key, run CREATE UNIQUE INDEX");

    // as in PostgreSQL, a primary key of the same statement makes its columns NOT NULL first
    final Set<String> keyed = constraints.stream().filter(each -> each.kind() == CreateTableStatement.Kind.PRIMARY_KEY)
        .flatMap(each -> each.columns().stream()).map(Name::value).collect(Collectors.toSet());
    for (final AlterTableStatement.AddIdentity add : identities.values())
      if (!column(table, add.column(), added, changed).notNull && !keyed.contains(add.column().value()))
        throw new PostgreSQLEvaluationException("55000", "column \"" + add.column().value() + "\" of relation \"" + table.name()
            + "\" must be declared NOT NULL before identity can be added");

    final Set<String> required = new LinkedHashSet<>();
    notNull.forEach((property, value) -> {
      if (value)
        required.add(property);
    });
    // a subtype shows the columns of its supertypes before the added ones of its own, so a column added here would move those, and
    // change what an INSERT without a column list writes. A table of CREATE TABLE keeps the order of its declaration
    if (!added.isEmpty() && !type.getSubTypes().isEmpty() && (!made || hasAddedColumns(type, new HashSet<>())))
      throw refused("ADD COLUMN on a table with subtypes, which would move the columns of a subtype,", statement.position(),
          "Add the column to the subtypes that need it, or write CREATE PROPERTY in the sql language");
    for (final CreateTablePlan.Spec spec : added.values()) {
      checkChildColumns(type, spec, new HashSet<>());
      requireRecordIdsBelowKept(typeName, spec.name, spec.position);
    }
    compileGenerated(table, type, added);
    checkRows(table, type, added, required);
    // as PostgreSQL does: the keys first, so that a foreign key of the statement can refer to one of them
    constraints.sort(Comparator.comparingInt((CreateTableStatement.Constraint each) -> switch (each.kind()) {
      case PRIMARY_KEY -> 0;
      case UNIQUE -> 1;
      case CHECK -> 2;
      default -> 3;
    }));
    change(table, type, definition, added, defaults, notNull, required, constraints, later);
    if (!expressions.isEmpty())
      setGenerated(type.getName(), ownGenerated(database.getSchema().getType(type.getName())).stream()
          .filter(each -> !expressions.contains(each.property())).toList());
    identities.forEach((property, add) -> addIdentity(table.name(), type.getName(), column(table, add.column(), added, changed), add));
    validations.forEach(name -> validate(type.getName(), name));
  }

  // ------------------------------------------------------------------------------------------------ generated columns

  /** The generated columns that the type declares itself, without those of its super types. */
  private static List<GeneratedColumn> ownGenerated(final DocumentType type) {
    final Object value = type.getCustomValue(GeneratedColumn.CUSTOM_KEY);
    return value == null ? List.of() : GeneratedColumn.fromJson(value.toString());
  }

  private void setGenerated(final String typeName, final List<GeneratedColumn> columns) {
    setCustomValue(typeName, GeneratedColumn.CUSTOM_KEY, columns.isEmpty() ? null : GeneratedColumn.toJson(columns));
  }

  /** A default or an identity is refused for a column that the engine computes. */
  private void requireNotGenerated(final Table table, final Name name, final Map<String, CreateTablePlan.Spec> added) {
    final CreateTablePlan.Spec own = added.get(name.value());
    final Column column = own != null ? null : table.findColumn(CreateTablePlan.identifier(name));
    if (own != null && own.generated != null || column != null && column.isGenerated())
      throw new PostgreSQLEvaluationException("42601",
          "column \"" + name.value() + "\" of relation \"" + table.name() + "\" is a generated column");
  }

  /** The expression of each generated column that the statement adds, over the columns the table will have. */
  private void compileGenerated(final Table table, final DocumentType type, final Map<String, CreateTablePlan.Spec> added) {
    final Set<String> generated = new HashSet<>();
    GeneratedColumn.of(type).forEach(each -> generated.add(each.property()));
    added.values().stream().filter(spec -> spec.generated != null).forEach(spec -> generated.add(spec.name));
    final Function<String, Column> declared = CheckExpression.declared(type, type);
    for (final CreateTablePlan.Spec spec : added.values()) {
      if (spec.generated == null)
        continue;
      if (type instanceof EdgeType)
        throw refused("A generated column of a link table", spec.generated.position(), "Compute the value in the queries");
      CheckExpression.generation(table.name(), spec.generated.value(), column -> {
        final CreateTablePlan.Spec read = added.get(column);
        return read != null ? CreateTablePlan.declared(column, read) : declared.apply(column);
      }, CreateTablePlan.declared(spec.name, spec), generated, database.getSchema());
    }
  }

  /**
   * {@code ADD GENERATED ... AS IDENTITY} (fork issue #848): the column gets what {@code CREATE TABLE} gives an identity column, a
   * counter as its default, the stored name of its sequence, and its generation in the definition of the table.
   */
  private void addIdentity(final String table, final String typeName, final State column,
      final AlterTableStatement.AddIdentity add) {
    final String name = column.property;
    final String sequence;
    if (add.sequence().isEmpty())
      sequence = CreateTablePlan.sequenceName(database, table, name, Set.of());
    else {
      sequence = declarations.tableName(add.sequence(), statement.position());
      if (relationNamed(database, sequence))
        throw PostgreSQLEvaluationException.duplicateRelation(holderOf(database, sequence), sequence);
    }
    final Supplier<Property> made = () -> database.getSchema().getType(typeName).getPropertyIfExists(name);
    final String counter = Sequences.create(database, table, name, CreateTablePlan.COUNTED_TYPES.get(column.mapped.type()),
        add.start() == null ? 1 : CreateTablePlan.startValue(add.start(), CreateTablePlan.COUNTED_TYPES.get(column.mapped.type())));
    undo.push(() -> Sequences.drop(database, List.of(counter)));
    made.get().setDefaultValue(Sequences.defaultDefinition(counter));
    undo.push(() -> made.get().setDefaultValue(null));
    made.get().setCustomValue(Sequences.IDENTITY_NAME_KEY, sequence);
    undo.push(() -> made.get().setCustomValue(Sequences.IDENTITY_NAME_KEY, null));

    final TableDefinition definition = TableDefinition.of(database.getSchema().getType(typeName));
    final Map<String, String> identity = new LinkedHashMap<>(definition.identity());
    identity.put(name, column.identity);
    setCustomValue(typeName, TableDefinition.CUSTOM_KEY, new TableDefinition(definition.columns(), definition.textColumns(),
        definition.primaryKey(), definition.uniqueKeys(), definition.defaults(), definition.foreignKeys(),
        definition.timestamptzColumns(), identity, definition.uuidColumns(), definition.jsonColumns()).toJson());
  }

  // ------------------------------------------------------------------------------------------------ the name of the table

  /**
   * {@code RENAME TO}: as in PostgreSQL, constraints, indexes and sequences keep their names, and the foreign keys, checks and
   * link tables that name the table follow it.
   */
  private void renameTable(final Table table, final AlterTableStatement.RenameTable rename) {
    final DocumentType type = table.documentType();
    final String from = type.getName();
    final String to = rename.to().value();
    // permissions go by the name, so a rename asks for read access to the table, its subtypes included
    SecurityHelper.requireReadOfTable((DatabaseInternal) database, type, true,
        statement.table().get(statement.table().size() - 1).value());
    final Table other = catalog.findTable(CreateTablePlan.identifier(rename.to()));
    if (relationNamed(database, to) || other != null && !other.documentType().getName().equals(from))
      throw PostgreSQLEvaluationException.duplicateRelation(
          database.getSchema().existsType(to) || other != null ? AlreadyExistsException.Kind.TYPE : AlreadyExistsException.Kind.INDEX,
          to);
    if (Sequences.TYPE_NAME.equals(to) || CommitWitnesses.TYPE_NAME.equals(to) || to.startsWith("@"))
      throw refused("A table renamed to " + to, statement.position(), "Give the table another name");

    // a NOT NULL without a written name is called after the table, and keeps that name, which goes with its column
    final List<String> notNull = new ArrayList<>(keptNotNullNames(type));
    final JSONObject named = notNullColumns(type);
    final Set<Object> columnsNamed = new HashSet<>(named.toMap().values());
    for (final String property : type.getPropertyNames())
      if (type.getPropertyIfExists(property).isNotNull() && !columnsNamed.contains(property)) {
        final String base = table.name() + "_" + property + "_not_null";
        String name = base;
        for (int next = 1; notNull.contains(name); next++)
          name = base + next;
        notNull.add(name);
        named.put(name, property);
      }
    if (!notNull.isEmpty()) {
      setCustomValue(from, NOT_NULL_NAMES_KEY, new JSONArray(notNull).toString());
      setCustomValue(from, NOT_NULL_COLUMNS_KEY, named.toString());
    }

    // a view holds its query as text, which would name a table that is not there (fork issue #961)
    for (final Views view : Views.all(database))
      if (view.depends().contains(from))
        throw refused("A rename of the table " + table.name() + ", which the view " + view.name() + " reads,", statement.position(),
            "Drop the view, rename the table, and create the view again");

    // the engine renames no type that a foreign key refers to: the keys are taken off, and put back with the new name
    final Map<String, List<ForeignKey>> keys = new LinkedHashMap<>();
    for (final DocumentType each : database.getSchema().getTypes()) {
      final List<ForeignKey> declared = foreignKeys(each);
      if (declared.stream().anyMatch(key -> key.referencedType().equals(from)))
        keys.put(each.getName(), declared);
    }
    keys.keySet().forEach(declaring -> setCustomValue(declaring, ForeignKey.CUSTOM_KEY, null));
    // a check may write the name of the table before a column
    final List<CheckConstraint> checks = checks(type);
    final List<CheckConstraint> renamedChecks = checks.stream()
        .map(check -> new CheckConstraint(check.name(), CheckExpression.requalified(check.expression(), from, to))).toList();
    if (!checks.equals(renamedChecks))
      setCustomValue(from, CheckConstraint.CUSTOM_KEY, null);
    final List<GeneratedColumn> generated = ownGenerated(type);
    final List<GeneratedColumn> renamedGenerated = generated.stream()
        .map(each -> new GeneratedColumn(each.property(), CheckExpression.requalified(each.expression(), from, to))).toList();
    if (!generated.equals(renamedGenerated))
      setGenerated(from, List.of());

    final TableDefinition definition = TableDefinition.of(type);
    if (definition != null)
      definition.identity().keySet().forEach(property -> keepSequenceName(from, table.name(), property));

    type.rename(to);
    undo.push(() -> database.getSchema().getType(to).rename(from));

    if (!checks.equals(renamedChecks))
      setCustomValue(to, CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(renamedChecks));
    if (!generated.equals(renamedGenerated))
      setGenerated(to, renamedGenerated);
    keys.forEach((declaring, before) -> setCustomValue(declaring.equals(from) ? to : declaring, ForeignKey.CUSTOM_KEY,
        ForeignKey.toJson(before.stream().map(key -> key.referencedType().equals(from) ?
            new ForeignKey(key.name(), key.columns(), to, key.referencedColumns(), key.onDelete(), key.onUpdate(),
                key.deferral(), key.relationship()) :
            key).toList())));
    for (final DocumentType link : database.getSchema().getTypes()) {
      if (from.equals(link.getCustomValue(EdgeEndpoints.SOURCE_KEY)))
        setCustomValue(link.getName(), EdgeEndpoints.SOURCE_KEY, to);
      if (from.equals(link.getCustomValue(EdgeEndpoints.TARGET_KEY)))
        setCustomValue(link.getName(), EdgeEndpoints.TARGET_KEY, to);
    }
  }

  // ------------------------------------------------------------------------------------------------ the type of a column

  /** One column that gets another type. */
  private record Retyped(String property, CreateTablePlan.Spec spec, Evaluable value, PgType from, Column target,
      PropertySnapshot before) {
  }

  /**
   * {@code ALTER COLUMN TYPE}: the new values are computed from the rows as they are, then each column is made again with its new
   * type, and the indexes, keys and checks over it with it. Without {@code USING} the old type has to go into the new one as in an
   * assignment.
   */
  private void changeTypes(final String typeName, final List<AlterTableStatement.SetType> changes) {
    final Table table = current(typeName);
    final DocumentType type = table.documentType();
    final TableDefinition definition = TableDefinition.of(type);
    final RelationalCatalog now = RelationalCatalog.of(database);
    final TableSource source = new TableSource(database, table, table.name(), false);
    final ExpressionCompiler compiler = new ExpressionCompiler(new RelationScope(source.columns(), now), parameters);

    final Set<String> seen = new HashSet<>();
    final List<Retyped> retyped = new ArrayList<>();
    for (final AlterTableStatement.SetType change : changes) {
      final Column column = ownColumn(table, change.column(), "alter",
          "column \"" + change.column().value() + "\" of relation \"" + table.name() + "\" does not exist");
      final String property = column.property();
      if (!seen.add(property))
        throw new PostgreSQLEvaluationException("0A000", "cannot alter type of column \"" + column.name() + "\" twice");
      for (final GeneratedColumn each : GeneratedColumn.of(type))
        if (!each.property().equals(property) && CheckExpression.reads(each.expression(), property))
          throw new PostgreSQLEvaluationException("0A000", "cannot alter type of a column used by a generated column. Detail:"
              + " Column \"" + column.name() + "\" is used by generated column \"" + each.property() + "\".");
      if (column.isGenerated() && change.using() != null)
        throw new PostgreSQLEvaluationException("42611",
            "cannot specify USING when altering type of generated column. Detail: Column \"" + column.name()
                + "\" is a generated column.");
      refuseUsedByView(now, table, column);
      if (CreateTablePlan.serialType(change.type()) != null)
        throw new PostgreSQLEvaluationException("42704",
            "type \"" + change.type().name().get(change.type().name().size() - 1) + "\" does not exist");
      final CreateTablePlan.Spec spec = new CreateTablePlan.Spec(property, statement.position(),
          CreateTablePlan.type(database, change.type()));
      if ((spec.mapped.enumType() != null || column.type() == ColumnType.ENUM) && !(change.using() == null
          && spec.mapped.enumType() != null && spec.mapped.enumType().name().equals(column.typeName())))
        throw refused("ALTER COLUMN TYPE to or from an enum type,", statement.position(),
            "Add a column of the new type, copy the values with UPDATE (SET new_column = old_column::text::" + (spec.mapped.enumType() != null ? spec.mapped.enumType().name() : "the_type")
                + "), and drop the old column");
      final Column target = Column.declaration(property, spec.mapped.type()).withModifier(spec.mapped.modifier())
          .storedAs(spec.mapped.engine());
      // the expression has to hold for the new type, which no row may be there to tell
      for (final GeneratedColumn each : ownGenerated(type))
        if (each.property().equals(property))
          CheckExpression.ofColumn(type, type, each, CreateTablePlan.declared(property, spec));
      final PropertySnapshot before = PropertySnapshot.of(type.getPropertyIfExists(property));
      if (change.using() == null && spec.mapped.type() == column.type()
          && Objects.equals(spec.mapped.modifier(), column.modifier())
          && Column.fractionDigits(spec.mapped.engine()) == column.fractionDigits())
        continue;
      final boolean integer = spec.mapped.type() == ColumnType.INT2 || spec.mapped.type() == ColumnType.INT4
          || spec.mapped.type() == ColumnType.INT8;
      if (!integer && definition.identity().containsKey(property))
        throw new PostgreSQLEvaluationException("22023", "identity column type must be smallint, integer, or bigint");
      if (!integer && Sequences.keyOf(before.defaultDefinition()) != null)
        throw refused("ALTER COLUMN TYPE of a serial column to a type that is no integer", statement.position(),
            "Add a column of the new type, copy the values with UPDATE, and drop the serial column");
      if (column.isLink() || !links(typeName, property).isEmpty())
        throw refused("ALTER COLUMN TYPE of a link, or of a column that a link table refers to,", statement.position(),
            "Leave the type as it is");
      final Evaluable value = compiler.compile(change.using() != null ? change.using()
          : new Expression.ColumnRef(statement.position(), List.of(), change.column()));
      try {
        Assignments.check(value.type(), value.typeName(), target);
      } catch (final PostgreSQLEvaluationException e) {
        final String wanted = Assignments.typeOf(target).displayName();
        throw new PostgreSQLEvaluationException("42804", change.using() == null ?
            "column \"" + column.name() + "\" cannot be cast automatically to type " + wanted
                + ". Hint: You might need to specify \"USING " + column.name() + "::" + wanted + "\"." :
            "result of USING clause for column \"" + column.name() + "\" cannot be cast automatically to type " + wanted
                + ". Hint: You might need to add an explicit cast.", e);
      }
      retyped.add(new Retyped(property, spec, value, value.type(), target, before));
    }
    if (retyped.isEmpty())
      return;

    // the defaults first, which PostgreSQL refuses before it reads a row; one that the statement drops is gone already
    final Map<String, CreateTablePlan.Spec> specs = new LinkedHashMap<>();
    for (final Retyped each : retyped) {
      final boolean dropped = statement.actions().stream().anyMatch(action -> action instanceof AlterTableStatement.SetDefault set
          && set.value() == null && set.column().value().equals(each.property()));
      final String text = definition.defaults().get(each.property());
      final boolean counted = Sequences.keyOf(each.before().defaultDefinition()) != null;
      specs.put(each.property(), text == null || counted || dropped ? each.spec() : retypedDefault(now, each, text));
    }

    // every new value, from the rows as they are
    final Map<RID, Object[]> values = new LinkedHashMap<>();
    for (final Iterator<Document> records = source.openRecords(); records.hasNext(); ) {
      final Document record = records.next();
      final Object[] row = source.rowOf(record);
      final Object[] set = new Object[retyped.size()];
      for (int i = 0; i < set.length; i++) {
        final Retyped each = retyped.get(i);
        set[i] = stored(table, each.spec(), each.value().eval(row), each.from());
      }
      values.put(record.getIdentity(), set);
    }

    final Set<String> properties = new LinkedHashSet<>(retyped.stream().map(Retyped::property).toList());
    // the generated columns are not computed while the columns are made again
    final List<GeneratedColumn> generated = ownGenerated(type);
    setGenerated(typeName, List.of());
    // the keys over the columns are taken off while the rows change
    final Map<String, List<ForeignKey>> keys = new LinkedHashMap<>();
    for (final Retyped each : retyped) {
      final List<Referring> referring = new ArrayList<>(referring(typeName, each.property()));
      foreignKeys(type).stream().filter(key -> key.columns().contains(each.property()))
          .forEach(key -> referring.add(new Referring(typeName, key)));
      if (referring.isEmpty())
        continue;
      if (each.spec().mapped.engine() != each.before().type())
        throw refused("ALTER COLUMN TYPE that changes how a column of a foreign key is stored,", statement.position(),
            "Drop the foreign key with ALTER TABLE ... DROP CONSTRAINT " + referring.get(0).key().name()
                + ", change the columns on both sides, and add it again");
      referring.forEach(key -> keys.putIfAbsent(key.declaring(), foreignKeys(database.getSchema().getType(key.declaring()))));
    }
    keys.keySet().forEach(declaring -> setCustomValue(declaring, ForeignKey.CUSTOM_KEY, null));
    final List<CheckConstraint> checks = checks(type);
    final List<CheckConstraint> reading = checks.stream()
        .filter(check -> properties.stream().anyMatch(property -> reads(type, check, property))).toList();
    if (!reading.isEmpty())
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, null);
    final Map<String, IndexSnapshot> indexes = new LinkedHashMap<>();
    for (final String property : properties)
      for (final IndexSnapshot index : indexesOf(type, property))
        indexes.putIfAbsent(index.name(), index);
    for (final IndexSnapshot index : indexes.values()) {
      if (index.type() != Schema.INDEX_TYPE.LSM_TREE && index.type() != Schema.INDEX_TYPE.HASH)
        throw refused("ALTER COLUMN TYPE of a column with a vector or full-text index", statement.position(),
            "Drop the index first, and create it again after the change");
      requireWaitForIndexBuild("ALTER COLUMN TYPE of an indexed column");
      if (DroppedIndexes.hides((TypeIndex) database.getSchema().getIndexByName(index.name())))
        throw refused("ALTER COLUMN TYPE of a column of an index that this transaction block dropped", statement.position(),
            "COMMIT the DROP INDEX first");
      drop(typeName, index);
    }

    for (final Retyped each : retyped) {
      final String property = each.property();
      database.getSchema().getType(typeName).dropProperty(property);
      undo.push(each.before().restore(() -> database.getSchema().getType(typeName), property));
      final CreateTablePlan.Spec spec = specs.get(property);
      spec.notNull = false;
      final Property made = declarations.createProperty(database.getSchema().getType(typeName), spec);
      undo.push(() -> database.getSchema().getType(typeName).dropProperty(property));
      each.before().storeAlike(made);
      made.setCustomValue(Sequences.OWNED_KEY, each.before().custom().get(Sequences.OWNED_KEY));
      made.setCustomValue(Sequences.IDENTITY_NAME_KEY, each.before().custom().get(Sequences.IDENTITY_NAME_KEY));
      Comments.setColumn(made, Comments.ofProperty(each.before().custom()));
      final String counter = Sequences.keyOf(each.before().defaultDefinition());
      // Reusing the same expression on the new property does not make the user changing its type the author.
      if (counter != null || each.before().defaultDefinition() != null
          && Objects.equals(each.before().defaultDefinition(), made.getDefaultValueDefinition()))
        each.before().restoreDefault().accept(made);
      if (counter != null) {
        final long largest = spec.mapped.type() == ColumnType.INT2 ? Short.MAX_VALUE
            : spec.mapped.type() == ColumnType.INT4 ? Integer.MAX_VALUE : Long.MAX_VALUE;
        // as in PostgreSQL, the sequence of an identity column takes the type of the column, and that of a serial keeps its own
        final long previous = Sequences.limit(database, counter, largest, definition.identity().containsKey(property));
        undo.push(() -> Sequences.limit(database, counter, previous, true));
      }
    }

    final StatementGuard guard = StatementGuard.current();
    for (final Map.Entry<RID, Object[]> each : values.entrySet()) {
      guard.tick();
      final MutableDocument changed = database.lookupByRID(each.getKey(), true).asDocument(true).modify();
      for (int i = 0; i < retyped.size(); i++)
        if (each.getValue()[i] == null)
          changed.remove(retyped.get(i).property());
        else
          changed.set(retyped.get(i).property(), each.getValue()[i]);
      CheckConstraints.saveRewritten(changed);
      rowsWritten = true;
    }
    for (int i = 0; i < retyped.size(); i++) {
      final Retyped each = retyped.get(i);
      if (!each.before().notNull() && !each.before().mandatory() || statement.actions().stream().anyMatch(
          action -> action instanceof AlterTableStatement.SetNotNull set && !set.notNull()
              && set.column().value().equals(each.property())))
        continue;
      for (final Object[] row : values.values())
        if (row[i] == null)
          throw containsNull(table, each.property());
      final Property made = database.getSchema().getType(typeName).getPropertyIfExists(each.property());
      made.setMandatory(each.before().mandatory());
      made.setNotNull(each.before().notNull());
    }

    final Set<String> text = new LinkedHashSet<>(definition.textColumns());
    final Set<String> instants = new LinkedHashSet<>(definition.timestamptzColumns());
    final Set<String> uuids = new LinkedHashSet<>(definition.uuidColumns());
    final Set<String> jsons = new LinkedHashSet<>(definition.jsonColumns());
    final Map<String, String> defaults = new LinkedHashMap<>(definition.defaults());
    for (final Retyped each : retyped) {
      final CreateTablePlan.Spec spec = specs.get(each.property());
      text.remove(each.property());
      instants.remove(each.property());
      uuids.remove(each.property());
      jsons.remove(each.property());
      if (spec.mapped.type() == ColumnType.TEXT)
        text.add(each.property());
      else if (spec.mapped.type() == ColumnType.UUID)
        uuids.add(each.property());
      else if (spec.mapped.type() == ColumnType.JSON)
        jsons.add(each.property());
      else if (spec.mapped.type() == ColumnType.TIMESTAMPTZ)
        instants.add(each.property());
      if (spec.hasDefault)
        defaults.put(each.property(), spec.defaultText);
      else if (Sequences.keyOf(each.before().defaultDefinition()) == null)
        defaults.remove(each.property());
    }
    // DROP CONSTRAINT and DROP COLUMN ran before, so the definition read here is the one they left
    setCustomValue(typeName, TableDefinition.CUSTOM_KEY, new TableDefinition(definition.columns(), text, definition.primaryKey(),
        definition.uniqueKeys(), defaults, definition.foreignKeys(), instants, definition.identity(), uuids, jsons).toJson());
    setGenerated(typeName, generated);
    // as PostgreSQL, a generated column of a new type is computed anew: the value of the old type may have lost a part of it
    if (generated.stream().anyMatch(each -> properties.contains(each.property())))
      for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
        final MutableDocument record = records.next().asDocument(true).modify();
        database.getSchema().getEmbedded().getCheckConstraints().generate(record);
        CheckConstraints.saveRewritten(record);
        rowsWritten = true;
      }

    for (final IndexSnapshot index : indexes.values()) {
      undo.push(() -> index.dropFrom(database.getSchema(), typeName));
      try {
        index.create(database.getSchema(), typeName, StatementGuard.current().perRecord());
      } catch (final RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause())
          if (cause instanceof DuplicatedKeyException)
            throw notUnique(relationOf(definition, type, index), e);
        throw e;
      }
    }

    if (!reading.isEmpty()) {
      final DocumentType then = database.getSchema().getType(typeName);
      for (final CheckConstraint check : reading) {
        // one that was added NOT VALID stays so, and its rows unread, as in PostgreSQL. It is off the type here, so its name is
        // asked for directly
        if (NotValidConstraints.names(then).contains(check.name()))
          continue;
        final CheckExpression compiled = CheckExpression.of(then, then, check.expression());
        for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); )
          if (compiled.isViolatedBy(records.next().asDocument(true)))
            throw new PostgreSQLEvaluationException("23514",
                "check constraint \"" + check.name() + "\" of relation \"" + table.name() + "\" is violated by some row");
      }
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(checks));
    }
    keys.forEach((declaring, before) -> {
      setCustomValue(declaring, ForeignKey.CUSTOM_KEY, ForeignKey.toJson(before));
      before.stream().filter(key -> NotValidConstraints.holder(database.getSchema().getType(declaring), key.name()) == null)
          .forEach(key -> checkReferences(declaring, declaring, key));
    });
  }

  /** The name PostgreSQL knows the index by: that of the key or of the {@code CREATE INDEX} over its columns. */
  private static String relationOf(final TableDefinition definition, final DocumentType type, final IndexSnapshot index) {
    // a partial index is no key, and its name is the one of the same key and condition (fork issue #978)
    if (index.metadata() != null && index.metadata().where != null)
      return DeclaredIndexes.of(type).entrySet().stream().filter(each -> each.getValue().partial()
              && each.getValue().columns().equals(index.properties()) && index.metadata().where.equals(each.getValue().predicate()))
          .map(Map.Entry::getKey).findFirst().orElse(index.name());
    if (definition.primaryKey() != null && definition.primaryKey().columns().equals(index.properties()))
      return definition.primaryKey().name();
    for (final Table.Key key : definition.uniqueKeys())
      if (key.columns().equals(index.properties()))
        return key.name();
    return DeclaredIndexes.of(type).entrySet().stream()
        .filter(each -> !each.getValue().partial() && each.getValue().columns().equals(index.properties()))
        .map(Map.Entry::getKey).findFirst().orElse(index.name());
  }

  /** The default of a column that gets another type: it has to go into the new type as in an assignment. */
  private CreateTablePlan.Spec retypedDefault(final RelationalCatalog now, final Retyped change, final String text) {
    final Expression written = ((SelectItem.Projection) ((SelectStatement) StatementParser.parse("SELECT " + text)).items()
        .get(0)).expression();
    final Evaluable value = new ExpressionCompiler(new RelationScope(List.of(), now), parameters).compile(written);
    try {
      Assignments.check(value.type(), value.typeName(), change.target());
    } catch (final PostgreSQLEvaluationException e) {
      throw new PostgreSQLEvaluationException("42804", "default for column \"" + change.property()
          + "\" cannot be cast automatically to type " + Assignments.typeOf(change.target()).displayName(), e);
    }
    final CreateTablePlan.Spec spec = new CreateTablePlan.Spec(change.property(), statement.position(), change.spec().mapped);
    spec.literal = written;
    try {
      declarations.readDefault(spec);
      return spec;
    } catch (final PostgreSQLEvaluationException | PostgreSQLFeatureNotSupportedException e) {
      // a constant of the old type, such as 5 on a column that becomes text: written again as a constant of the new one
      final Object converted = Assignments.convert(value.eval(new Object[0]), value.type(), change.target());
      final CreateTablePlan.Spec again = new CreateTablePlan.Spec(change.property(), statement.position(), change.spec().mapped);
      if (converted == null)
        return again;
      again.literal = new Expression.StringLiteral(statement.position(),
          String.valueOf(Casts.cast(converted, Assignments.typeOf(change.target()), PgType.TEXT, null)));
      declarations.readDefault(again);
      return again;
    }
  }

  // ------------------------------------------------------------------------------------------------ reading

  private void readColumn(final Table table, final AlterTableStatement.AddColumn add,
      final Map<String, CreateTablePlan.Spec> added, final List<CreateTableStatement.Constraint> constraints) {
    final CreateTableStatement.Column column = add.column();
    final String name = column.name().value();
    if (CreateTablePlan.SYSTEM_COLUMNS.contains(name))
      throw new PostgreSQLEvaluationException("42701", "column name \"" + name + "\" conflicts with a system column name");
    if (name.startsWith("@") || Column.RID.equals(name))
      throw refused("A column named " + name + " added to a table", column.position(), "Give the column another name");
    final Column existing = table.findColumn(CreateTablePlan.identifier(column.name()));
    // the catalog would show a property "ID" in the place of the record id, which queries read as id
    if (!Column.ID.equals(name) && Column.ID.equalsIgnoreCase(name) && showsRecordIdAsId(table))
      throw refused("A column named " + name + ", which would take the place of the record id,", column.position(),
          "Give the column another name");
    // the record id of a type that CREATE TABLE did not make is the column id, which is there already (fork issue #1097)
    if (added.containsKey(name) || table.documentType().getPolymorphicPropertyIfExists(name) != null
        // a column of an undeclared property is declared here, once no record holds a value of it (checkExistingRows)
        || existing != null && (add.ifNotExists() || existing.undeclaredKinds() == 0 || !existing.property().equals(name))
        && (existing.kind() != Column.Kind.IDENTITY || !existing.isHidden())) {
      if (add.ifNotExists())
        return;
      throw PostgreSQLEvaluationException.duplicateColumn(name, table.name());
    }
    final CreateTablePlan.Mapped serial = CreateTablePlan.serialType(column.type());
    final CreateTablePlan.Spec spec = new CreateTablePlan.Spec(name, column.position(),
        serial != null ? serial : CreateTablePlan.type(database, column.type()));
    // as in CREATE TABLE: serial is a default of its own and says NOT NULL
    if (serial != null) {
      spec.counted = CreateTablePlan.Counted.SERIAL;
      spec.notNull = true;
    }
    boolean defaultSeen = serial != null;
    for (final CreateTableStatement.Constraint constraint : column.constraints())
      switch (constraint.kind()) {
      case NOT_NULL, NULL -> {
        final boolean required = constraint.kind() == CreateTableStatement.Kind.NOT_NULL;
        if (required ? spec.nullable : spec.notNull)
          throw new PostgreSQLEvaluationException("42601",
              "conflicting NULL/NOT NULL declarations for column \"" + name + "\" of table \"" + table.name() + "\"");
        spec.notNull |= required;
        spec.nullable |= !required;
      }
      case GENERATED -> {
        CreateTablePlan.requireOneValueSource(table.name(), name, spec.counted, defaultSeen, spec.generated != null);
        spec.generated = constraint;
      }
      case DEFAULT -> {
        CreateTablePlan.requireNotGenerated(table.name(), spec, "default");
        if (spec.counted == CreateTablePlan.Counted.ALWAYS || spec.counted == CreateTablePlan.Counted.BY_DEFAULT)
          throw CreateTablePlan.defaultAndIdentity(table.name(), name);
        if (defaultSeen)
          throw new PostgreSQLEvaluationException("42601",
              "multiple default values specified for column \"" + name + "\" of table \"" + table.name() + "\"");
        defaultSeen = true;
        spec.literal = constraint.value() instanceof Expression.NullLiteral ? null : constraint.value();
      }
      // a constraint of the column is added as the constraint of the table that says the same
      case UNIQUE, PRIMARY_KEY, CHECK, FOREIGN_KEY -> constraints.add(new CreateTableStatement.Constraint(
          constraint.position(), constraint.kind(), constraint.name(),
          constraint.kind() == CreateTableStatement.Kind.CHECK ? List.of() : List.of(column.name()), constraint.value(),
          constraint.reference(), constraint.text()));
      case IDENTITY_ALWAYS, IDENTITY_BY_DEFAULT -> {
        CreateTablePlan.requireNotGenerated(table.name(), spec, "identity");
        if (spec.counted == CreateTablePlan.Counted.ALWAYS || spec.counted == CreateTablePlan.Counted.BY_DEFAULT)
          throw new PostgreSQLEvaluationException("42601",
              "multiple identity specifications for column \"" + name + "\" of table \"" + table.name() + "\"");
        if (defaultSeen)
          throw CreateTablePlan.defaultAndIdentity(table.name(), name);
        if (!CreateTablePlan.COUNTED_TYPES.containsKey(spec.mapped.type()))
          throw new PostgreSQLEvaluationException("22023", "identity column type must be smallint, integer, or bigint");
        if (spec.nullable)
          throw CreateTablePlan.conflictingNull(table.name(), name);
        spec.notNull = true;
        spec.counted = constraint.kind() == CreateTableStatement.Kind.IDENTITY_ALWAYS ? CreateTablePlan.Counted.ALWAYS
            : CreateTablePlan.Counted.BY_DEFAULT;
        if (constraint.value() instanceof Expression.IntegerLiteral start)
          spec.start = CreateTablePlan.startValue(start.value().longValueExact(), CreateTablePlan.COUNTED_TYPES.get(spec.mapped.type()));
      }
      }
    if (spec.literal != null)
      declarations.readDefault(spec);
    added.put(name, spec);
  }

  /**
   * {@code nextval('s')} as a default (fork issue #828), which only the column that owns the sequence takes: the sequence becomes
   * the counter of the column, as that of a {@code serial} one, so it has to count as that one does.
   *
   * @return whether the default is of this form
   */
  private boolean readNextval(final Table table, final CreateTablePlan.Spec spec) {
    if (!(spec.literal instanceof Expression.FunctionCall call) || !"nextval".equals(call.name().getLast().value())
        || call.name().size() > 1 && !"pg_catalog".equals(call.name().getFirst().value()) || call.args().size() != 1)
      return false;
    Expression argument = call.args().getFirst();
    if (argument instanceof Expression.Cast cast && "regclass".equals(cast.type().name().getLast()) && cast.type().arrayDimensions() == 0)
      argument = cast.operand();
    if (!(argument instanceof Expression.StringLiteral written))
      return false;
    final RegClass.Sequence sequence = RegClass.sequence(catalog, written.value());
    final Property property = table.documentType().getPropertyIfExists(spec.name);
    if (property == null || !Sequences.keysOf(property).contains(sequence.key())) {
      final String owned = " OWNED BY " + RegClass.printed(table.name()) + "." + RegClass.printed(spec.name);
      throw refused("A DEFAULT that reads the sequence " + sequence.name() + ", which the column " + spec.name + " does not own,",
          statement.position(), property != null && !Sequences.keysOf(property).isEmpty()
              ? "The column has a sequence already: drop its default first, and then that sequence if it is still there"
              : sequence.table() != null ? "Another column uses it. Make a sequence with CREATE SEQUENCE, and give it to this column"
                  + " first, with ALTER SEQUENCE ..." + owned
              : (property == null ? "Add the column in a statement of its own, and then run this: " : "Run this first: ")
                  + "ALTER SEQUENCE " + RegClass.printed(sequence.name()) + owned);
    }
    if (!CreateTablePlan.COUNTED_TYPES.containsKey(spec.mapped.type()))
      throw refused("A DEFAULT that reads a sequence on a column that is not smallint, integer, or bigint", statement.position(),
          "Change the type of the column first");
    final Sequences.Named named = Sequences.owned(database, property);
    if (named != null && (named.start() != 1 || named.increment() != 1 || named.minimum() != 1 || named.cycle()))
      throw refused("A DEFAULT that reads a sequence with another START, INCREMENT, or MINVALUE than 1, or with CYCLE,",
          statement.position(), "Change the sequence first: ALTER SEQUENCE " + RegClass.printed(sequence.name())
              + " START 1 INCREMENT 1 MINVALUE 1 NO CYCLE, and choose the next value with setval");
    spec.counter = sequence.key();
    spec.hasDefault = true;
    spec.defaultText = CreateTablePlan.nextvalOf(sequence.name());
    return true;
  }

  /** The column that an action names: one that the statement adds, else one of the table. */
  private State column(final Table table, final Name name, final Map<String, CreateTablePlan.Spec> added,
      final Map<String, State> changed) {
    final CreateTablePlan.Spec own = added.get(name.value());
    if (own != null)
      return changed.computeIfAbsent(own.name, property -> new State(property, own.mapped,
          own.counted == CreateTablePlan.Counted.ALWAYS ? Column.ALWAYS
              : own.counted == CreateTablePlan.Counted.BY_DEFAULT ? Column.BY_DEFAULT : null,
          own.notNull));
    final Column column = table.findColumn(CreateTablePlan.identifier(name));
    if (column == null)
      throw new PostgreSQLEvaluationException("42703",
          "column \"" + name.value() + "\" of relation \"" + table.name() + "\" does not exist");
    if (column.kind() != Column.Kind.PROPERTY)
      throw refused("A change of the column " + column.name() + ", which the engine fills,", statement.position(),
          "Leave the statement out");
    final Property property = table.documentType().getPolymorphicPropertyIfExists(column.property());
    return changed.computeIfAbsent(column.property(), key -> new State(key,
        new CreateTablePlan.Mapped(column.type(), property.getType(), property.getOfType(), 0, column.modifier(), column.enumType()),
        column.identityGeneration(), !column.nullable()));
  }

  // ------------------------------------------------------------------------------------------------ the rows

  /**
   * A column that ADD COLUMN gives a table is inherited by its child tables, and one that a child has already, from its own
   * declaration or from another parent, is merged with it only when both have the same type modifier: as in PostgreSQL, none
   * differs from any. The engine refuses only two different modifiers (fork issue #642).
   */
  private static void checkChildColumns(final DocumentType type, final CreateTablePlan.Spec spec, final Set<DocumentType> visited) {
    for (final DocumentType child : type.getSubTypes()) {
      // a diamond reaches a child through every path
      if (!visited.add(child))
        continue;
      for (final Property property : child.getPolymorphicProperties())
        if (property.getName().equals(spec.name) && !Objects.equals(TypeModifier.of(property), spec.mapped.modifier()))
          throw new PostgreSQLEvaluationException("42804",
              "child table \"" + child.getName() + "\" has different type for column \"" + spec.name + "\"");
      checkChildColumns(child, spec, visited);
    }
  }

  private static boolean showsRecordIdAsId(final Table table) {
    final Column recordId = table.identityColumn();
    return recordId != null && Column.ID.equals(recordId.name()) && !recordId.isHidden();
  }

  /** Refuses a column {@code id}, in any letter case, that a subtype would show in the place of its record id. */
  private void requireRecordIdsBelowKept(final String typeName, final String name, final SourcePosition position) {
    if (!Column.ID.equalsIgnoreCase(name))
      return;
    final RelationalCatalog catalog = RelationalCatalog.of(database);
    for (final String below : withTypesBelow(typeName)) {
      final Table table = below.equals(typeName) ? null : catalog.findTable(Identifier.quoted(below));
      if (table != null && showsRecordIdAsId(table))
        throw refused("A column named " + name + ", which would take the place of the record id of the table " + table.name() + ",",
            position, "Give the column another name");
    }
  }

  /** Whether ADD COLUMN gave a column to a subtype of the type, at any depth. */
  private static boolean hasAddedColumns(final DocumentType type, final Set<DocumentType> visited) {
    for (final DocumentType child : type.getSubTypes())
      // a diamond reaches a child through every path
      if (visited.add(child) && (child.getCustomValue(TableDefinition.ADDED_KEY) != null || hasAddedColumns(child, visited)))
        return true;
    return false;
  }

  /** What the rows say about the statement, before the schema changes. */
  private void checkRows(final Table table, final DocumentType type, final Map<String, CreateTablePlan.Spec> added,
      final Set<String> required) {
    if (added.isEmpty() && required.isEmpty())
      return;
    // a column that openCypher or sql made may get another type here, which a view that reads it does not survive
    for (final CreateTablePlan.Spec spec : added.values()) {
      final Column shown = table.findColumn(Identifier.quoted(spec.name));
      if (shown != null && (shown.type() != spec.mapped.type() || !Objects.equals(shown.modifier(), declared(spec).modifier())))
        refuseUsedByView(RelationalCatalog.of(database), table, shown);
    }
    database.transaction(() -> {
      for (final Iterator<Record> records = StatementGuard.over(database.iterateType(type.getName(), true)); records.hasNext(); ) {
        final Document record = records.next().asDocument(true);
        for (final CreateTablePlan.Spec spec : added.values()) {
          // a property that the table did not declare, which the column takes over (fork issue #1135)
          final Object held = record.get(spec.name);
          if (held != null) {
            if (spec.counted != null || spec.generated != null)
              // the engine would give every row a value, over the one it holds
              throw refused("ADD COLUMN " + spec.name + " with " + (spec.generated != null ? "a generated value" : "a sequence")
                  + ", where a record already holds a property of that name,", spec.position,
                  "Remove the property first, in the sql language: {sql}UPDATE `" + type.getName() + "` REMOVE `" + spec.name
                      + "`");
            takenOver(table, spec, held);
            takenOver.add(spec.name);
          } else if (spec.notNull && spec.literal == null && spec.counted == null && spec.generated == null)
            throw containsNull(table, spec.name);
        }
        for (final String property : required)
          if (!added.containsKey(property) && record.get(property) == null)
            throw containsNull(table, property);
      }
    });
  }

  /** Whether the statement changed the schema, so that something has to be taken back or finished. */
  public boolean changedSchema() {
    return !undo.isEmpty() || !replacedCounters.isEmpty();
  }

  /** Whether the statement changed rows, which are committed with the transaction it runs in. */
  public boolean rowsWritten() {
    return rowsWritten;
  }

  /** The table that the statement changed, {@code null} for none. */
  public DocumentType table() {
    return table;
  }

  /** Whether there are changes of the schema left to take back, as a failed statement may leave them to its caller. */
  public boolean takeBackPending() {
    return !undo.isEmpty();
  }

  /**
   * Takes back what the statement changed in the schema, the last change first: after a failure of the statement itself, or when
   * its transaction did not commit, which is also when another statement may have changed the same since. A change that cannot be
   * taken back is kept for another call, with the ones before it, which it may build on.
   */
  public void takeBack() {
    StatementGuard.unstopped(this::undoAll);
  }

  private void undoAll() {
    while (!undo.isEmpty()) {
      undo.peek().run();
      undo.remove();
    }
    // A fully undone statement no longer owns any serial counters to retire at commit.
    replacedCounters.clear();
  }

  /** Once the change is final, because it was made outside a transaction or its transaction committed. */
  public void finish() {
    undo.clear();
    // a sequence of a dropped column that OWNED BY gave to another one in the same transaction stays
    for (final DocumentType type : database.getSchema().getTypes())
      replacedCounters.removeAll(Sequences.keysOf(type));
    StatementGuard.unstopped(() -> Sequences.drop(database, replacedCounters));
    replacedCounters.clear();
  }

  private void change(final Table table, final DocumentType type, final TableDefinition definition,
      final Map<String, CreateTablePlan.Spec> added, final Map<String, CreateTablePlan.Spec> defaults,
      final Map<String, Boolean> notNull, final Set<String> required,
      final List<CreateTableStatement.Constraint> constraints, final Map<String, CreateTablePlan.Spec> later) {
    // an undo may run after the transaction has ended: it looks the type and the property up again by name
    final String typeName = type.getName();
    final Supplier<DocumentType> now = () -> database.getSchema().getType(typeName);
    final Map<CreateTablePlan.Spec, Property> created = new LinkedHashMap<>();
    final Map<String, String> counters = new LinkedHashMap<>();
    for (final CreateTablePlan.Spec spec : added.values()) {
      // NOT NULL is set once every row has its value
      final boolean mandatory = spec.notNull;
      spec.notNull = false;
      final Property property = declarations.createProperty(type, spec);
      spec.notNull = mandatory;
      created.put(spec, property);
      undo.push(() -> now.get().dropProperty(spec.name));
      if (spec.counted != null) {
        // the counter of a serial or identity column, which the rows that exist take their values from
        final String counter = Sequences.create(database, table.name(), spec.name,
            CreateTablePlan.COUNTED_TYPES.get(spec.mapped.type()), spec.start);
        counters.put(spec.name, counter);
        undo.push(() -> Sequences.drop(database, List.of(counter)));
        property.setDefaultValue(Sequences.defaultDefinition(counter));
        if (spec.counted != CreateTablePlan.Counted.SERIAL)
          property.setCustomValue(Sequences.IDENTITY_NAME_KEY,
              CreateTablePlan.sequenceName(database, table.name(), spec.name, added.keySet()));
      }
    }
    for (final CreateTablePlan.Spec spec : defaults.values()) {
      final Property property = type.getPolymorphicPropertyIfExists(spec.name);
      final Object before = property.getDefaultValueDefinition();
      final String counter = Sequences.keyOf(before);
      if (spec.counter != null) {
        // the default that the column has already
        if (spec.counter.equals(counter))
          continue;
        final Sequences.Named was = Sequences.toCounter(database, spec.counter, table.name(), spec.name,
            CreateTablePlan.COUNTED_TYPES.get(spec.mapped.type()));
        undo.push(() -> Sequences.toNamed(database, was));
        property.setCustomValue(Sequences.OWNED_KEY, null);
        undo.push(() -> now.get().getPropertyIfExists(spec.name).setCustomValue(Sequences.OWNED_KEY, was.key()));
      }
      final var restoreDefault = PropertySnapshot.captureDefault(property);
      property.setDefaultValue(null);
      undo.push(() -> restoreDefault.accept(now.get().getPolymorphicPropertyIfExists(spec.name)));
      CreateTablePlan.setDefault(property, spec);
      final Sequences.Named own = counter == null ? null
          : Sequences.converted(database, counter, RegClass.sequenceOf(definition.defaults().getOrDefault(spec.name, "")));
      if (own != null) {
        // as in PostgreSQL, a sequence that the user made stays without the default, and still goes with the column
        final long maximum = Sequences.toNamed(database, own);
        undo.push(() -> Sequences.toCounter(database, counter, table.name(), spec.name, maximum));
        property.setCustomValue(Sequences.OWNED_KEY, counter);
        undo.push(() -> now.get().getPropertyIfExists(spec.name).setCustomValue(Sequences.OWNED_KEY, null));
      } else if (counter != null)
        replacedCounters.add(counter);
    }

    final String definitionKey = TableDefinition.keyOf(type);
    // a type without a definition says by the presence of one that it got a column, so a skipped ADD COLUMN writes none
    if (TableDefinition.of(type) != null || !added.isEmpty())
      setCustomValue(typeName, definitionKey, changed(table.name(), definition, added, defaults).toJson());

    for (final Map.Entry<String, Boolean> each : notNull.entrySet())
      setNotNull(typeName, each.getKey(), each.getValue());

    write(table, type, added, required, counters);
    if (!later.isEmpty()) {
      // the undo of these columns drops them, so their defaults need none of their own
      for (final CreateTablePlan.Spec spec : later.values()) {
        final Property property = type.getPolymorphicPropertyIfExists(spec.name);
        property.setDefaultValue(null);
        CreateTablePlan.setDefault(property, spec);
        // a serial column of this statement that gets another default no longer needs its counter
        if (counters.containsKey(spec.name))
          replacedCounters.add(counters.get(spec.name));
      }
      setCustomValue(typeName, definitionKey,
          changed(table.name(), TableDefinition.declared(now.get()), Map.of(), later).toJson());
    }
    created.forEach((spec, property) -> {
      if (spec.notNull) {
        property.setMandatory(true);
        property.setNotNull(true);
      }
    });
    for (final CreateTableStatement.Constraint constraint : constraints)
      add(typeName, constraint);
  }

  /** Sets or removes {@code NOT NULL} on a property, and keeps how to take that back. */
  private void setNotNull(final String typeName, final String name, final boolean required) {
    final Property property = database.getSchema().getType(typeName).getPolymorphicPropertyIfExists(name);
    final boolean wasMandatory = property.isMandatory();
    final boolean wasNotNull = property.isNotNull();
    property.setMandatory(required);
    property.setNotNull(required);
    undo.push(() -> {
      final Property then = database.getSchema().getType(typeName).getPolymorphicPropertyIfExists(name);
      then.setMandatory(wasMandatory);
      then.setNotNull(wasNotNull);
    });
  }

  private void refuseUsedByView(final RelationalCatalog now, final Table table, final Column column) {
    if (!ViewDependencies.readingColumn(database, now, table.name(), column.name()).isEmpty())
      throw new PostgreSQLEvaluationException("0A000", "cannot alter type of a column used by a view or rule. Hint: Drop the view"
          + " first, change the type, and make the view again");
  }

  private Table current(final String typeName) {
    return RelationalCatalog.of(database).findTable(Identifier.quoted(typeName));
  }

  // ------------------------------------------------------------------------------------------------ columns that go or change

  /** What depends on a column from outside its table's own definition: keys that refer to it, by the type that declares them. */
  private record Referring(String declaring, ForeignKey key) {
  }

  /** {@code view v depends on column c of table t; view w depends on ...} */
  private static String viewsDepend(final List<String> views, final String on) {
    return views.stream().map(view -> "view " + view + " depends on " + on).collect(Collectors.joining("; "));
  }

  /** The column that a drop, a rename or a type change names, which has to be a column that the type alone declares. */
  private Column ownColumn(final Table table, final Name name, final String change, final String missing) {
    final Column column = table.findColumn(CreateTablePlan.identifier(name));
    if (column == null)
      throw new PostgreSQLEvaluationException("42703", missing);
    // also when the type declares it too: its values are the ones of the super type's column, which stays (fork issue #863)
    if (column.kind() == Column.Kind.PROPERTY && inherited(table.documentType(), column.property()))
      throw new PostgreSQLEvaluationException("42P16", "cannot " + change + " inherited column \"" + column.name() + "\"");
    if (column.kind() != Column.Kind.PROPERTY || table.documentType().getPropertyIfExists(column.property()) == null
        || !table.documentType().getSubTypes().isEmpty())
      throw refused("DROP or RENAME of the column " + column.name() + ", which the engine fills or another type shares,",
          statement.position(), "Leave the column in place");
    return column;
  }

  /** Whether a super type of {@code type} declares the property, whether {@code type} declares it too or not. */
  private static boolean inherited(final DocumentType type, final String property) {
    return type.getSuperTypes().stream().anyMatch(parent -> parent.getPolymorphicPropertyIfExists(property) != null);
  }

  /** Whether a change of the column would be written to the declaration of a super type, for the type has none of its own. */
  private static boolean onlyInherited(final DocumentType type, final String property) {
    return type.getPropertyIfExists(property) == null && inherited(type, property);
  }

  /** Whether every row needs a value, as {@code NOT NULL} of this language asks; {@code sql} may set one half of it alone. */
  private static boolean requiresValue(final Property property) {
    return property.isMandatory() && property.isNotNull();
  }

  /** Whether the inherited declaration has the default that the statement asks for, so that there is nothing to change. */
  private static boolean inheritsAlready(final Database database, final DocumentType type, final CreateTablePlan.Spec spec) {
    final Property inherited = type.getPolymorphicPropertyIfExists(spec.name);
    if (spec.literal == null)
      return !inherited.hasDefaultFillingInAValue();
    final TableDefinition definition = TableDefinition.ofColumn(type, spec.name);
    if (!inherited.hasDefaultFillingInAValue() || definition == null || spec.defaultText == null
        || !spec.defaultText.equals(definition.defaults().get(spec.name)))
      return false;
    // sql changes the default and not the definition, so the value is compared too: a string, a number or a boolean, which
    // CreateTablePlan.setDefault writes as compared here. Any other default is taken for another one
    final Class<?> stored = inherited.getType().getDefaultJavaType();
    return switch (spec.defaultValue) {
      case String text -> ContainerDefaults.sqlLiteral(text).equals(inherited.getDefaultValueDefinition());
      case Number number -> Type.convert(database, number, stored)
          .equals(Type.convert(database, inherited.getDefaultValueDefinition(), stored));
      case Boolean flag -> flag.equals(inherited.getDefaultValueDefinition());
      case null, default -> false;
    };
  }

  /** Whether {@code name} is the {@code NOT NULL} of a column that the table only inherits, as the catalog lists it. */
  private static boolean isInheritedNotNull(final Table table, final String name) {
    return NotNullConstraints.of(table).stream().anyMatch(each -> !each.local() && each.name().equals(name));
  }

  /**
   * As PostgreSQL: {@code NOT NULL} is not dropped while the primary key of a table under it is over the column, which the engine
   * keeps {@code NOT NULL} by the declaration that goes.
   */
  private void requireNoKeyBelow(final DocumentType type, final String property) {
    for (final DocumentType subType : type.getSubTypes()) {
      if (subType.getPropertyIfExists(property) != null)
        continue;
      // the key as the catalog has it: none once sql dropped its index
      final Table below = current(subType.getName());
      if (below != null && below.primaryKey() != null && below.primaryKey().columns().contains(property))
        throw new PostgreSQLEvaluationException("42P16", "column \"" + property + "\" is in a primary key");
      requireNoKeyBelow(subType, property);
    }
  }

  /** PostgreSQL changes the child table alone there, which the engine cannot (fork issue #883). */
  private PostgreSQLFeatureNotSupportedException changesSuperType(final String change) {
    return refused(change + " an inherited column, which would change the table it is inherited from,", statement.position(),
        "Change the table that declares the column, which changes every table under it");
  }

  /**
   * As PostgreSQL: a {@code NOT NULL} that a super type declares is not dropped in a table under it (fork issue #883). The error
   * names the constraint of the table when the table declares one too, else the one of the super type.
   */
  private void requireNoInheritedNotNull(final Table table, final String property) {
    final DocumentType type = table.documentType();
    for (final DocumentType parent : type.getSuperTypes()) {
      final Property inherited = parent.getPolymorphicPropertyIfExists(property);
      if (inherited == null || !inherited.isNotNull())
        continue;
      final Property own = type.getPropertyIfExists(property);
      final boolean declaredHere = own != null && own.isNotNull();
      final DocumentType declaring = TableDefinition.declaringType(parent, property);
      // a user who may not read the super type is not told its name, which the name of its constraint holds
      final String constraint = !declaredHere && !ReadPermission.granted(database, declaring.getName()) ? "" :
          " \"" + notNullName(declaredHere ? type : declaring, declaredHere ? table.name() : declaring.getName(), property) + "\"";
      throw new PostgreSQLEvaluationException("42P16",
          "cannot drop inherited constraint" + constraint + " of relation \"" + table.name() + "\"");
    }
  }

  /** The name of the {@code NOT NULL} of a column: the one that is kept, or the one PostgreSQL gives it. */
  private static String notNullName(final DocumentType type, final String table, final String property) {
    return notNullColumns(type).toMap().entrySet().stream().filter(each -> property.equals(each.getValue())).map(Map.Entry::getKey)
        .findFirst().orElse(table + "_" + property + "_not_null");
  }

  /**
   * {@code DROP COLUMN}: as PostgreSQL does, the keys, checks and indexes that involve the column go with it, and what refers to it
   * from elsewhere needs {@code CASCADE}. The value goes out of every record.
   */
  private void dropColumn(final String typeName, final AlterTableStatement.DropColumn drop) {
    final Table table = current(typeName);
    if (drop.ifExists() && table.findColumn(CreateTablePlan.identifier(drop.column())) == null)
      return;
    final Column column = ownColumn(table, drop.column(), "drop",
        "column \"" + drop.column().value() + "\" of relation \"" + table.name() + "\" does not exist");
    final String property = column.property();
    final DocumentType type = table.documentType();
    final TableDefinition definition = TableDefinition.of(type);
    // a statement that adds a column too (DROP COLUMN a, ADD COLUMN b) leaves the table one, as in PostgreSQL: the columns are
    // dropped first, and the new one is there before the statement ends
    // the inherited columns stay with the table (fork issue #884)
    if (!(type instanceof EdgeType) && type.getPolymorphicPropertyNames().size() <= 1
        && statement.actions().stream().noneMatch(AlterTableStatement.AddColumn.class::isInstance))
      throw refused("DROP COLUMN of the only column of a table", statement.position(), "Write DROP TABLE " + table.name());

    final List<String> computed = GeneratedColumn.of(type).stream()
        .filter(each -> !each.property().equals(property) && CheckExpression.reads(each.expression(), property))
        .map(GeneratedColumn::property).toList();
    if (!computed.isEmpty()) {
      if (!drop.cascade())
        throw new PostgreSQLEvaluationException("2BP01", "cannot drop column " + column.name() + " of table " + table.name()
            + " because other objects depend on it: " + computed.stream()
            .map(each -> "column " + each + " of table " + table.name()).collect(Collectors.joining("; "))
            + ". Hint: Use DROP ... CASCADE to drop the dependent objects too.");
      for (final String each : computed)
        dropColumn(typeName, new AlterTableStatement.DropColumn(new Name(drop.column().position(), each, true), false, true));
      dropColumn(typeName, drop);
      return;
    }
    final List<Referring> referring = referring(typeName, property);
    final List<String> links = links(typeName, property);
    if (!links.isEmpty() || !referring.isEmpty() && !drop.cascade()) {
      final List<String> found = new ArrayList<>();
      referring.forEach(each -> found.add(dependency(each)));
      links.forEach(link -> found.add("link table " + ReadPermission.shown(database, link)));
      if (drop.cascade())
        throw refused("DROP COLUMN CASCADE of a column that a link table refers to, whose rows cannot stay without their ends,",
            statement.position(), "Drop the link table first: DROP TABLE " + shownList(links));
      throw new PostgreSQLEvaluationException("2BP01", "cannot drop column " + column.name() + " of table " + table.name()
          + " because other objects depend on it: " + String.join("; ", found) + ". Hint: "
          + (links.isEmpty() ? "Use DROP ... CASCADE to drop the dependent objects too."
          : "Drop the link table first: DROP TABLE " + shownList(links)));
    }
    final List<String> reading = ViewDependencies.readingColumn(database, RelationalCatalog.of(database), table.name(), column.name());
    if (!reading.isEmpty()) {
      if (drop.cascade())
        throw refused("DROP COLUMN CASCADE of a column that a view reads,", statement.position(),
            "Drop the view first: DROP VIEW " + String.join(", ", reading));
      throw new PostgreSQLEvaluationException("2BP01", "cannot drop column " + column.name() + " of table " + table.name()
          + " because other objects depend on it: " + viewsDepend(reading, "column " + column.name() + " of table " + table.name())
          + ". Hint: Drop the view first: DROP VIEW " + String.join(", ", reading));
    }
    referring.forEach(each -> removeKey(each.declaring(), each.key().name()));
    for (final ForeignKey key : foreignKeys(type))
      if (key.columns().contains(property))
        removeKey(typeName, key.name());
    final List<CheckConstraint> checks = checks(type);
    final List<CheckConstraint> kept = checks.stream().filter(check -> !reads(type, check, property)).toList();
    if (kept.size() != checks.size())
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, kept.isEmpty() ? null : CheckConstraint.toJson(kept));

    setGenerated(typeName, ownGenerated(type).stream().filter(each -> !each.property().equals(property)).toList());

    final Map<String, DeclaredIndexes.Index> declared = DeclaredIndexes.of(type);
    for (final IndexSnapshot index : indexesOf(type, property)) {
      requireWaitForIndexBuild("DROP COLUMN of an indexed column");
      drop(typeName, index);
    }
    // as in PostgreSQL, a partial index whose condition reads the column goes with it (fork issue #380)
    if (declared.entrySet().removeIf(entry -> {
      final DeclaredIndexes.Index index = entry.getValue();
      if (!index.columns().contains(property)
          && (index.predicate() == null || !CheckExpression.reads(index.predicate(), property)))
        return false;
      // The released name can now be an alias of a different, committed key.
      undo.push(PostgreSQLQueryEngine.trackIndexRename(database, type, entry.getKey(), null));
      return true;
    }))
      declare(typeName, declared);

    final Map<String, String> defaults = new LinkedHashMap<>(definition.defaults());
    defaults.remove(property);
    final Map<String, String> identity = new LinkedHashMap<>(definition.identity());
    identity.remove(property);
    final Table.Key primary = definition.primaryKey() != null && definition.primaryKey().columns().contains(property) ? null
        : definition.primaryKey();
    setCustomValue(typeName, TableDefinition.CUSTOM_KEY, new TableDefinition(without(definition.columns(), property),
        new LinkedHashSet<>(without(definition.textColumns(), property)), primary,
        definition.uniqueKeys().stream().filter(key -> !key.columns().contains(property)).toList(), defaults,
        definition.foreignKeys(), new LinkedHashSet<>(without(definition.timestamptzColumns(), property)), identity,
        new LinkedHashSet<>(without(definition.uuidColumns(), property)),
        new LinkedHashSet<>(without(definition.jsonColumns(), property))).toJson());
    forgetNotNullNames(typeName, property);

    final PropertySnapshot snapshot = PropertySnapshot.of(type.getPropertyIfExists(property));
    replacedCounters.addAll(Sequences.keysOf(type.getPropertyIfExists(property)));
    type.dropProperty(property);
    undo.push(snapshot.restore(() -> database.getSchema().getType(typeName), property));

    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
      final Document record = records.next().asDocument(true);
      if (record.has(property)) {
        final MutableDocument changed = record.modify();
        changed.remove(property);
        CheckConstraints.saveRewritten(changed);
        rowsWritten = true;
      }
    }
  }

  /**
   * {@code RENAME COLUMN}: the engine renames no property, so a new one takes the values, record by record, and the indexes, keys,
   * checks and links that name the column follow it under their own names.
   */
  private void renameColumn(final String typeName, final AlterTableStatement.RenameColumn rename) {
    final Table table = current(typeName);
    final Column column = ownColumn(table, rename.from(), "rename", "column \"" + rename.from().value() + "\" does not exist");
    final String from = column.property();
    final String to = rename.to().value();
    final DocumentType type = table.documentType();
    if (CreateTablePlan.SYSTEM_COLUMNS.contains(to))
      throw new PostgreSQLEvaluationException("42701", "column name \"" + to + "\" conflicts with a system column name");
    if (to.startsWith("@") || Column.RID.equals(to))
      throw refused("A column renamed to " + to, statement.position(), "Give the column another name");
    if (type.getPolymorphicPropertyIfExists(to) != null || table.findColumn(CreateTablePlan.identifier(rename.to())) != null
        && !table.findColumn(CreateTablePlan.identifier(rename.to())).property().equals(from))
      throw PostgreSQLEvaluationException.duplicateColumn(to, table.name());
    if (to.equals(from))
      throw PostgreSQLEvaluationException.duplicateColumn(to, table.name());
    // the index is built again over the rows as they were committed, which have no column of the new name, so a condition
    // such as IS NULL would hold for every one of them (fork issue #978)
    for (final TypeIndex index : type.getMaintainedIndexes(false))
      if (index.getCondition() != null && CheckExpression.reads(index.getCondition(), from))
        throw refused("RENAME COLUMN of a column that the condition of a unique index reads", statement.position(),
            "Drop the index, rename the column, and create the index again");
    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); )
      if (records.next().asDocument(true).has(to))
        throw refused("RENAME COLUMN to " + to + ", where a record already holds a property of that name that the table does"
            + " not declare,", statement.position(),
            "Remove the property first, in the sql language: {sql}UPDATE `" + typeName + "` REMOVE `" + to + "`");

    // the index would be made again, and the commit of the block drops the one that was there
    if (DroppedIndexes.isPending(type, index -> index.getPropertyNames().contains(from)))
      throw refused("RENAME COLUMN of a column of an index that this transaction block dropped", statement.position(),
          "COMMIT the DROP INDEX first");

    final TableDefinition definition = TableDefinition.of(type);
    // the checks and keys that name the column are taken off while the rows change, and put back under the new name
    final List<CheckConstraint> checks = checks(type);
    final List<CheckConstraint> renamedChecks = checks.stream().map(check -> reads(type, check, from) ?
        new CheckConstraint(check.name(), CheckExpression.renamed(check.expression(), from, to)) : check).toList();
    if (!checks.isEmpty())
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, null);
    final Map<String, List<ForeignKey>> keys = new LinkedHashMap<>();
    for (final Referring each : referring(typeName, from))
      keys.putIfAbsent(each.declaring(), foreignKeys(database.getSchema().getType(each.declaring())));
    if (foreignKeys(type).stream().anyMatch(key -> key.columns().contains(from)))
      keys.putIfAbsent(typeName, foreignKeys(type));
    keys.keySet().forEach(declaring -> setCustomValue(declaring, ForeignKey.CUSTOM_KEY, null));
    // and so are the generated columns, which would compute NULL from a column that is half moved
    final List<GeneratedColumn> generated = ownGenerated(type);
    final List<GeneratedColumn> renamedGenerated = generated.stream()
        .map(each -> new GeneratedColumn(each.property().equals(from) ? to : each.property(),
            CheckExpression.reads(each.expression(), from) ? CheckExpression.renamed(each.expression(), from, to)
                : each.expression())).toList();
    setGenerated(typeName, List.of());
    final Map<String, DeclaredIndexes.Index> declared = DeclaredIndexes.of(type);
    final List<IndexSnapshot> indexes = indexesOf(type, from);
    for (final IndexSnapshot index : indexes) {
      requireWaitForIndexBuild("RENAME COLUMN of an indexed column");
      drop(typeName, index);
    }

    if (definition.identity().containsKey(from))
      keepSequenceName(typeName, table.name(), from);
    final PropertySnapshot snapshot = PropertySnapshot.of(type.getPropertyIfExists(from));
    snapshot.withoutNotNull().create(type, to);
    undo.push(() -> database.getSchema().getType(typeName).dropProperty(to));
    setNotNull(typeName, from, false);
    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
      final Document record = records.next().asDocument(true);
      if (record.has(from)) {
        final MutableDocument changed = record.modify();
        changed.set(to, record.get(from));
        changed.remove(from);
        CheckConstraints.saveRewritten(changed);
        rowsWritten = true;
      }
    }
    database.getSchema().getType(typeName).dropProperty(from);
    undo.push(snapshot.withoutNotNull().restore(() -> database.getSchema().getType(typeName), from));
    if (snapshot.mandatory() || snapshot.notNull()) {
      final Property made = database.getSchema().getType(typeName).getPropertyIfExists(to);
      made.setMandatory(snapshot.mandatory());
      made.setNotNull(snapshot.notNull());
    }

    final Map<String, String> defaults = new LinkedHashMap<>();
    definition.defaults().forEach((name, text) -> defaults.put(name.equals(from) ? to : name, text));
    final Map<String, String> identity = new LinkedHashMap<>();
    definition.identity().forEach((name, generation) -> identity.put(name.equals(from) ? to : name, generation));
    final Table.Key primary = definition.primaryKey() == null ? null : renamed(definition.primaryKey(), from, to);
    setCustomValue(typeName, TableDefinition.CUSTOM_KEY, new TableDefinition(renamed(definition.columns(), from, to),
        new LinkedHashSet<>(renamed(definition.textColumns(), from, to)), primary,
        definition.uniqueKeys().stream().map(key -> renamed(key, from, to)).toList(), defaults, definition.foreignKeys(),
        new LinkedHashSet<>(renamed(definition.timestamptzColumns(), from, to)), identity,
        new LinkedHashSet<>(renamed(definition.uuidColumns(), from, to)),
        new LinkedHashSet<>(renamed(definition.jsonColumns(), from, to))).toJson());

    for (final IndexSnapshot index : indexes) {
      final IndexSnapshot next = index.renamed(from, to);
      undo.push(() -> next.dropFrom(database.getSchema(), typeName));
      next.create(database.getSchema(), typeName, StatementGuard.current().perRecord());
    }
    if (!declared.isEmpty()) {
      // the condition of a partial index follows the new name too (fork issue #380)
      declared.replaceAll((name, index) -> index.with(renamed(index.columns(), from, to),
          index.predicate() == null ? null : CheckExpression.renamed(index.predicate(), from, to)));
      declare(typeName, declared);
    }
    // fork issue #1137: the keys of the column that want a relationship, which keep that wish under the new name
    final Set<String> wanting = keys.getOrDefault(typeName, List.of()).stream()
        .filter(key -> key.columns().contains(from) && key.relationship() != ForeignKey.Relationship.NONE).map(ForeignKey::name)
        .collect(Collectors.toSet());
    keys.forEach((declaring, before) -> setCustomValue(declaring, ForeignKey.CUSTOM_KEY, ForeignKey.toJson(before.stream()
        .map(key -> new ForeignKey(key.name(),
            declaring.equals(typeName) ? renamed(key.columns(), from, to) : key.columns(), key.referencedType(),
            key.referencedType().equals(typeName) ? renamed(key.referencedColumns(), from, to) : key.referencedColumns(),
            key.onDelete(), key.onUpdate(), key.deferral(),
            // the edge type is named after the column: the old relationships go now, the new ones come once the column is renamed
            declaring.equals(typeName) && key.columns().contains(from) ? ForeignKey.Relationship.NONE : key.relationship()))
        .toList())));
    if (!checks.isEmpty())
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(renamedChecks));
    setGenerated(typeName, renamedGenerated);
    for (final DocumentType link : database.getSchema().getTypes()) {
      if (typeName.equals(link.getCustomValue(EdgeEndpoints.SOURCE_KEY))
          && from.equals(link.getCustomValue(EdgeEndpoints.SOURCE_COLUMN_KEY)))
        setCustomValue(link.getName(), EdgeEndpoints.SOURCE_COLUMN_KEY, to);
      if (typeName.equals(link.getCustomValue(EdgeEndpoints.TARGET_KEY))
          && from.equals(link.getCustomValue(EdgeEndpoints.TARGET_COLUMN_KEY)))
        setCustomValue(link.getName(), EdgeEndpoints.TARGET_COLUMN_KEY, to);
    }
    moveNotNullNames(typeName, from, to);
    relateRenamed(typeName, wanting);
  }

  /** The foreign keys, of the type itself too, that refer to the property of the type. */
  private List<Referring> referring(final String typeName, final String property) {
    final List<Referring> found = new ArrayList<>();
    for (final DocumentType each : database.getSchema().getTypes())
      for (final ForeignKey key : foreignKeys(each))
        if (key.referencedType().equals(typeName) && key.referencedColumns().contains(property))
          found.add(new Referring(each.getName(), key));
    return found;
  }

  /** The link tables with an end that refers to the property of the type. */
  private List<String> links(final String typeName, final String property) {
    final List<String> found = new ArrayList<>();
    for (final DocumentType each : database.getSchema().getTypes())
      if (typeName.equals(each.getCustomValue(EdgeEndpoints.SOURCE_KEY))
          && property.equals(each.getCustomValue(EdgeEndpoints.SOURCE_COLUMN_KEY))
          || typeName.equals(each.getCustomValue(EdgeEndpoints.TARGET_KEY))
          && property.equals(each.getCustomValue(EdgeEndpoints.TARGET_COLUMN_KEY)))
        found.add(each.getName());
    return found;
  }

  /** Gives the keys of a renamed column the relationships of its new name (fork issue #1137). */
  private void relateRenamed(final String typeName, final Set<String> wanting) {
    final List<ForeignKey> keys = foreignKeys(database.getSchema().getType(typeName));
    final List<ForeignKey> related = keys.stream()
        .map(key -> wanting.contains(key.name()) ? CreateTablePlan.namedRelationship(database, key, notices) : key).toList();
    if (!related.equals(keys))
      setCustomValue(typeName, ForeignKey.CUSTOM_KEY, ForeignKey.toJson(related));
  }

  static List<ForeignKey> foreignKeys(final DocumentType type) {
    final Object value = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    return value == null ? List.of() : ForeignKey.fromJson(value.toString());
  }

  private static List<CheckConstraint> checks(final DocumentType type) {
    final Object value = type.getCustomValue(CheckConstraint.CUSTOM_KEY);
    return value == null ? List.of() : CheckConstraint.fromJson(value.toString());
  }

  private static boolean reads(final DocumentType type, final CheckConstraint check, final String property) {
    return CheckExpression.of(type, type, check.expression()).columnNames().contains(property);
  }

  /** Takes away the comments on constraints that the table no longer has, so that a later one of the name starts without one. */
  // also below: a child table keeps its own comment on a constraint that it has from this one (fork issue #994)
  private void forgetConstraintComments(final String typeName) {
    RelationalCatalog catalog = null;
    for (final String name : withTypesBelow(typeName)) {
      final List<String> commented = Comments.commentedConstraints(database.getSchema().getType(name));
      if (commented.isEmpty())
        continue;
      // one for the walk: to build it reads the whole schema, and a comment that goes changes none of its names
      if (catalog == null)
        catalog = RelationalCatalog.of(database);
      final Set<String> there = constraintNamesIn(catalog, name);
      for (final String constraint : commented)
        if (!there.contains(constraint))
          setCustomValue(name, Comments.constraintKey(constraint), null);
    }
  }

  /** The comment of a child table on a constraint that it has from the renamed one takes the new name with it. */
  private void renameCommentsBelow(final String typeName, final String from, final String to) {
    RelationalCatalog catalog = null;
    for (final String name : withTypesBelow(typeName)) {
      final String comment = Comments.ofConstraint(database.getSchema().getType(name), from);
      if (comment == null)
        continue;
      if (catalog == null)
        catalog = RelationalCatalog.of(database);
      final Set<String> there = constraintNamesIn(catalog, name);
      // a table that declares a constraint of the old name itself keeps its comment
      if (there.contains(from) || !there.contains(to))
        continue;
      setCustomValue(name, Comments.constraintKey(from), null);
      // and one that declares a constraint of the new name itself keeps that one's
      if (!ownConstraintNames(database.getSchema().getType(name), Set.of()).contains(to))
        setCustomValue(name, Comments.constraintKey(to), comment);
    }
  }

  private Set<String> constraintNamesIn(final RelationalCatalog catalog, final String typeName) {
    final Table table = catalog.findTable(Identifier.quoted(typeName));
    return table != null ? constraintNames(table) : constraintNames(database.getSchema().getType(typeName));
  }

  /** Whether the type has a constraint of the name other than through the type {@code altered}. */
  private static boolean keepsWithout(final DocumentType type, final String constraint, final String altered) {
    if (type.getName().equals(altered))
      return false;
    return ownConstraintNames(type, Set.of()).contains(constraint)
        || type.getSuperTypes().stream().anyMatch(parent -> keepsWithout(parent, constraint, altered));
  }

  /** The type and every type below it, each once. */
  private Set<String> withTypesBelow(final String typeName) {
    final Set<String> names = new LinkedHashSet<>();
    final Deque<DocumentType> left = new ArrayDeque<>();
    left.add(database.getSchema().getType(typeName));
    while (!left.isEmpty()) {
      final DocumentType type = left.pop();
      // a diamond reaches a child through every path
      if (names.add(type.getName()))
        left.addAll(type.getSubTypes());
    }
    return names;
  }

  private void removeKey(final String declaring, final String name) {
    setCustomValue(declaring, Comments.constraintKey(name), null);
    final List<ForeignKey> left = foreignKeys(database.getSchema().getType(declaring)).stream()
        .filter(key -> !key.name().equals(name)).toList();
    setCustomValue(declaring, ForeignKey.CUSTOM_KEY, left.isEmpty() ? null : ForeignKey.toJson(left));
    for (final String below : withTypesBelow(declaring))
      if (!constraintNames(database.getSchema().getType(below)).contains(name))
        setCustomValue(below, Comments.constraintKey(name), null);
  }

  private static List<IndexSnapshot> indexesOf(final DocumentType type, final String property) {
    // the partial ones too, those whose condition reads the column included
    return type.getMaintainedIndexes(false).stream().filter(index -> index.getPropertyNames().contains(property)
        || index.getCondition() != null && CheckExpression.reads(index.getCondition(), property))
        .map(IndexSnapshot::of).toList();
  }

  private void drop(final String typeName, final IndexSnapshot index) {
    takeOverDropped(typeName, (TypeIndex) database.getSchema().getIndexByName(index.name()));
    database.getSchema().dropIndex(index.name());
    indexDropped = true;
    undo.push(() -> index.create(database.getSchema(), typeName));
  }

  /**
   * For an index that a {@code DROP INDEX} of the block is yet to drop, ahead of dropping it: the commit leaves it to
   * this statement. Noted before the other take-backs of it, so that it marks the index again after they have built it.
   */
  private void takeOverDropped(final String typeName, final TypeIndex index) {
    final DroppedIndexes.Mark mark = DroppedIndexes.takeOver(database, index);
    if (mark != null)
      undo.push(() -> mark.putBack(database.getSchema().getType(typeName)));
  }

  /**
   * Refuses, while the index is still there, a change that drops one on a worker of the asynchronous executor (fork issue
   * #953). A take-back builds that index again, a build waits for every worker, and a worker cannot wait for itself: the index
   * would be missing for the writes queued behind, and a {@code UNIQUE} one would let duplicates in.
   */
  private void requireWaitForIndexBuild(final String change) {
    if (Thread.currentThread() instanceof DatabaseAsyncExecutorImpl.AsyncThread)
      throw refused(change + " in an asynchronous transaction", statement.position(),
          "Run the statement outside the asynchronous transaction, for example with the command call of the database");
  }

  private void declare(final String typeName, final Map<String, DeclaredIndexes.Index> indexes) {
    final DocumentType type = database.getSchema().getType(typeName);
    final Object before = type.getCustomValue(DeclaredIndexes.CUSTOM_KEY);
    DeclaredIndexes.write(type, indexes);
    undo.push(() -> database.getSchema().getType(typeName).setCustomValue(DeclaredIndexes.CUSTOM_KEY, before));
  }

  private static List<String> without(final Collection<String> names, final String name) {
    return names.stream().filter(each -> !each.equals(name)).toList();
  }

  private static List<String> renamed(final Collection<String> names, final String from, final String to) {
    return names.stream().map(each -> each.equals(from) ? to : each).toList();
  }

  private static Table.Key renamed(final Table.Key key, final String from, final String to) {
    return new Table.Key(key.name(), renamed(key.columns(), from, to));
  }

  // ------------------------------------------------------------------------------------------------ constraints that go

  /**
   * The names that a statement gave to a {@code NOT NULL} of these columns, each with its column. A column can say one name twice;
   * two columns with one name are {@code 42710} (fork issue #195).
   */
  static Map<String, String> notNullNames(final String table, final Collection<CreateTableStatement.Column> columns) {
    final Map<String, String> names = new LinkedHashMap<>();
    for (final CreateTableStatement.Column column : columns)
      for (final CreateTableStatement.Constraint constraint : column.constraints())
        if (constraint.kind() == CreateTableStatement.Kind.NOT_NULL && constraint.name() != null) {
          final String other = names.putIfAbsent(constraint.name().value(), column.name().value());
          if (other != null && !other.equals(column.name().value()))
            throw PostgreSQLEvaluationException.duplicateConstraint(constraint.name().value(), table);
        }
    return names;
  }

  /** Keeps the names of the {@code NOT NULL} of a column that the statement adds: names that no constraint of the table has. */
  private void keepNotNullNames(final Table table, final CreateTableStatement.Column column) {
    final Map<String, String> given = notNullNames(table.name(), List.of(column));
    if (given.isEmpty())
      return;
    final String typeName = table.documentType().getName();
    final DocumentType type = database.getSchema().getType(typeName);
    // a column whose NOT NULL the statement drops gives its default name back, whichever action comes first
    final Set<String> released = new HashSet<>();
    final Set<String> dropped = new HashSet<>();
    for (final AlterTableStatement.Action action : statement.actions())
      if (action instanceof AlterTableStatement.SetNotNull set && !set.notNull())
        released.add(set.column().value());
      else if (action instanceof AlterTableStatement.DropConstraint drop)
        dropped.add(drop.name().value());
    final Set<String> taken = constraintNames(type, released);
    // the keys that the catalog shows, such as the one of the record id, which no type declares
    final Set<String> keys = new HashSet<>();
    if (table.primaryKey() != null)
      keys.add(table.primaryKey().name());
    table.uniqueKeys().forEach(key -> keys.add(key.name()));
    table.foreignKeys().forEach(key -> keys.add(key.name()));
    keys.removeAll(dropped);
    taken.addAll(keys);
    // the record id, and the ends of an edge, have a NOT NULL that no type declares
    for (final NotNullConstraints.NotNull shown : NotNullConstraints.of(table))
      if (!released.contains(shown.column()))
        taken.add(shown.name());
    final List<String> names = new ArrayList<>(keptNotNullNames(type));
    final JSONObject columns = notNullColumns(type);
    given.forEach((name, of) -> {
      if (taken.contains(name))
        throw PostgreSQLEvaluationException.duplicateConstraint(name, table.name());
      names.add(name);
      columns.put(name, of);
    });
    setCustomValue(typeName, NOT_NULL_NAMES_KEY, new JSONArray(names).toString());
    setCustomValue(typeName, NOT_NULL_COLUMNS_KEY, columns.toString());
  }

  /** The names of a {@code NOT NULL} that goes, alone or with its column, go with it. */
  private void forgetNotNullNames(final String typeName, final String property) {
    final DocumentType type = database.getSchema().getType(typeName);
    final JSONObject columns = notNullColumns(type);
    final List<String> gone = columns.keySet().stream().filter(name -> property.equals(columns.getString(name))).toList();
    if (gone.isEmpty())
      return;
    for (final String name : gone)
      columns.remove(name);
    final List<String> names = new ArrayList<>(keptNotNullNames(type));
    names.removeAll(gone);
    setCustomValue(typeName, NOT_NULL_NAMES_KEY, names.isEmpty() ? null : new JSONArray(names).toString());
    setCustomValue(typeName, NOT_NULL_COLUMNS_KEY, columns.isEmpty() ? null : columns.toString());
  }

  /** The names of the {@code NOT NULL} of a renamed column follow it. */
  private void moveNotNullNames(final String typeName, final String from, final String to) {
    final DocumentType type = database.getSchema().getType(typeName);
    final JSONObject columns = notNullColumns(type);
    final List<String> moved = columns.keySet().stream().filter(name -> from.equals(columns.getString(name))).toList();
    if (moved.isEmpty()) {
      // a NOT NULL that no statement named keeps the name that its column had (<table>_<from>_not_null), whatever the column is called
      final Property property = type.getPropertyIfExists(to);
      if (property == null || !property.isNotNull())
        return;
      final List<String> names = new ArrayList<>(keptNotNullNames(type));
      final String base = typeName + "_" + from + "_not_null";
      String name = base;
      for (int next = 1; names.contains(name); next++)
        name = base + next;
      names.add(name);
      columns.put(name, to);
      setCustomValue(typeName, NOT_NULL_NAMES_KEY, new JSONArray(names).toString());
      setCustomValue(typeName, NOT_NULL_COLUMNS_KEY, columns.toString());
      return;
    }
    for (final String name : moved)
      columns.put(name, to);
    setCustomValue(typeName, NOT_NULL_COLUMNS_KEY, columns.toString());
  }

  /** The column of each kept name of a {@code NOT NULL}; a name that was kept without its column is not in it. */
  private static JSONObject notNullColumns(final DocumentType type) {
    final Object value = type.getCustomValue(NOT_NULL_COLUMNS_KEY);
    return value == null ? new JSONObject() : new JSONObject(value.toString());
  }

  private static List<String> keptNotNullNames(final DocumentType type) {
    final Object value = type.getCustomValue(NOT_NULL_NAMES_KEY);
    return value == null ? List.of() : new JSONArray(value.toString()).toList().stream().map(Object::toString).toList();
  }

  /**
   * {@code DROP CONSTRAINT} of a primary key, a unique constraint, a check or a foreign key. As in PostgreSQL, the columns of a
   * primary key keep their {@code NOT NULL}, and a key that a foreign key refers to needs {@code CASCADE}.
   */
  private void dropConstraint(final String typeName, final AlterTableStatement.DropConstraint drop) {
    final Table table = current(typeName);
    final DocumentType type = table.documentType();
    final TableDefinition definition = TableDefinition.of(type);
    final String name = drop.name().value();
    if (isInheritedConstraint(table, name))
      throw new PostgreSQLEvaluationException("42P16",
          "cannot drop inherited constraint \"" + name + "\" of relation \"" + table.name() + "\"");
    if (definition.foreignKeys().containsValue(name))
      throw refused("DROP CONSTRAINT of a foreign key of a link table, whose rows cannot stay without their ends,",
          statement.position(), "Drop the link table: DROP TABLE " + table.name());
    final List<CheckConstraint> checks = checks(type);
    if (checks.stream().anyMatch(check -> check.name().equals(name))) {
      final List<CheckConstraint> kept = checks.stream().filter(check -> !check.name().equals(name)).toList();
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, kept.isEmpty() ? null : CheckConstraint.toJson(kept));
      return;
    }
    if (foreignKeys(type).stream().anyMatch(key -> key.name().equals(name))) {
      removeKey(typeName, name);
      return;
    }
    final Table.Key key = definition.primaryKey() != null && definition.primaryKey().name().equals(name) ?
        definition.primaryKey() :
        definition.uniqueKeys().stream().filter(each -> each.name().equals(name)).findFirst().orElse(null);
    if (key != null) {
      final TypeIndex index = CreateIndexPlan.treeIndexOf(type, key.columns().toArray(new String[0]));
      if (index != null && index.isUnique()) {
        dropKey(table, drop, key, index);
        return;
      }
      if (type instanceof EdgeType)
        throw refused("DROP CONSTRAINT of the key " + name + " of a link table, which no index of its columns holds,",
            statement.position(), "Leave the constraint in place");
      // sql dropped the index of the key: it is no key any more
    }
    // a NOT NULL has a name in PostgreSQL, the one written or table_column_not_null, which stays through a rename
    final String notNullColumn = notNullColumnOf(table, type, name);
    if (notNullColumn != null) {
      if (table.primaryKey() != null && table.primaryKey().columns().contains(notNullColumn))
        throw new PostgreSQLEvaluationException("42P16", "column \"" + notNullColumn + "\" is in a primary key");
      final Column column = table.findColumn(Identifier.quoted(notNullColumn));
      if (column != null && column.identityGeneration() != null)
        throw new PostgreSQLEvaluationException("42601",
            "column \"" + notNullColumn + "\" of relation \"" + table.name() + "\" is an identity column");
      requireNoInheritedNotNull(table, notNullColumn);
      requireNoKeyBelow(type, notNullColumn);
      forgetNotNullNames(typeName, notNullColumn);
      setNotNull(typeName, notNullColumn, false);
      return;
    }
    if (isInheritedNotNull(table, name))
      throw new PostgreSQLEvaluationException("42P16",
          "cannot drop inherited constraint \"" + name + "\" of relation \"" + table.name() + "\"");
    if (keptNotNullNames(type).contains(name))
      throw refused("DROP CONSTRAINT of " + name + ", the name of a NOT NULL that no column is recorded for,",
          statement.position(), "Name the column instead: ALTER TABLE " + table.name() + " ALTER COLUMN ... DROP NOT NULL");
    if (!drop.ifExists())
      throw new PostgreSQLEvaluationException("42704",
          "constraint \"" + name + "\" of relation \"" + table.name() + "\" does not exist");
  }

  /** {@code ALTER CONSTRAINT} of when a foreign key is checked (fork issue #958). */
  private void alterConstraint(final String typeName, final AlterTableStatement.AlterConstraint alter) {
    final Table table = current(typeName);
    final DocumentType type = table.documentType();
    final String name = alter.name().value();
    final List<ForeignKey> keys = foreignKeys(type);
    if (keys.stream().noneMatch(key -> key.name().equals(name))) {
      if (TableDefinition.of(type).foreignKeys().containsValue(name)) {
        // the end of a link table is never deferrable
        if (alter.deferral() == ForeignKey.Deferral.NOT_DEFERRABLE)
          return;
        throw refused("A deferrable foreign key of an end of a link table", statement.position(), "Leave the constraint as it is");
      }
      if (constraintNames(type).contains(name))
        throw new PostgreSQLEvaluationException("42809",
            "constraint \"" + name + "\" of relation \"" + table.name() + "\" is not a foreign key constraint");
      throw new PostgreSQLEvaluationException("42704",
          "constraint \"" + name + "\" of relation \"" + table.name() + "\" does not exist");
    }
    setCustomValue(typeName, ForeignKey.CUSTOM_KEY, ForeignKey.toJson(keys.stream()
        .map(key -> key.name().equals(name) ? new ForeignKey(name, key.columns(), key.referencedType(), key.referencedColumns(),
            key.onDelete(), key.onUpdate(), alter.deferral(), key.relationship()) : key).toList()));
  }

  /**
   * {@code RENAME CONSTRAINT}: a primary key, a unique constraint, a foreign key, a check, or the name of a {@code NOT NULL}. As in
   * PostgreSQL, the name of a key is the one of its index too, so that no relation may have it; any other name has to be free among
   * the constraints of the table.
   */
  private void renameConstraint(final String typeName, final AlterTableStatement.RenameConstraint rename) {
    final Table table = current(typeName);
    final DocumentType type = table.documentType();
    final TableDefinition definition = TableDefinition.of(type);
    final String from = rename.from().value();
    final String to = rename.to().value();
    if (isInheritedConstraint(table, from))
      throw new PostgreSQLEvaluationException("42P16", "cannot rename inherited constraint \"" + from + "\"");

    final Table.Key primary = definition.primaryKey() != null && definition.primaryKey().name().equals(from)
        ? definition.primaryKey() : null;
    final boolean unique = definition.uniqueKeys().stream().anyMatch(key -> key.name().equals(from));
    final boolean link = definition.foreignKeys().containsValue(from);
    final boolean foreign = foreignKeys(type).stream().anyMatch(key -> key.name().equals(from));
    final boolean check = checks(type).stream().anyMatch(each -> each.name().equals(from));
    final String notNullColumn = primary != null || unique || link || foreign || check ? null : notNullColumnOf(table, type, from);
    if (primary == null && !unique && !link && !foreign && !check && notNullColumn == null && isInheritedNotNull(table, from))
      throw new PostgreSQLEvaluationException("42P16", "cannot rename inherited constraint \"" + from + "\"");
    if (primary == null && !unique && !link && !foreign && !check && notNullColumn == null && !keptNotNullNames(type).contains(from))
      throw new PostgreSQLEvaluationException("42704",
          "constraint \"" + from + "\" for table \"" + table.name() + "\" does not exist");
    if (primary != null || unique) {
      // the index of the key has the name, and so no table, index or key of the schema may
      if (relationNamed(database, to))
        throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.INDEX, to);
    }
    if (constraintNames(type).contains(to))
      throw PostgreSQLEvaluationException.duplicateConstraint(to, table.name());

    // whether it is validated goes with the name
    final boolean notValid = NotValidConstraints.names(type).contains(from);
    markValidity(typeName, to, notValid);
    markValidity(typeName, from, false);
    final String comment = Comments.ofConstraint(type, from);
    setCustomValue(typeName, Comments.constraintKey(from), null);
    setCustomValue(typeName, Comments.constraintKey(to), comment);

    if (primary != null || unique || link) {
      final Table.Key renamedPrimary = primary != null ? new Table.Key(to, primary.columns()) : definition.primaryKey();
      final List<Table.Key> uniqueKeys = definition.uniqueKeys().stream()
          .map(key -> key.name().equals(from) ? new Table.Key(to, key.columns()) : key).toList();
      final Map<String, String> links = new LinkedHashMap<>();
      definition.foreignKeys().forEach((end, name) -> links.put(end, name.equals(from) ? to : name));
      setCustomValue(typeName, TableDefinition.CUSTOM_KEY,
          new TableDefinition(definition.columns(), definition.textColumns(), renamedPrimary, uniqueKeys, definition.defaults(),
              links, definition.timestamptzColumns(), definition.identity(), definition.uuidColumns(), definition.jsonColumns())
              .toJson());
    } else if (foreign) {
      setCustomValue(typeName, ForeignKey.CUSTOM_KEY, ForeignKey.toJson(foreignKeys(type).stream()
          .map(key -> key.name().equals(from) ? new ForeignKey(to, key.columns(), key.referencedType(), key.referencedColumns(),
              key.onDelete(), key.onUpdate(), key.deferral(), key.relationship()) : key).toList()));
      ((DatabaseInternal) database).getTransaction().renameConstraintMode(from, to);
    } else if (check) {
      setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(checks(type).stream()
          .map(each -> each.name().equals(from) ? new CheckConstraint(to, each.expression()) : each).toList()));
    } else {
      // a NOT NULL keeps the name it has, and so the default name is written down first
      final List<String> names = new ArrayList<>(keptNotNullNames(type));
      final JSONObject columns = notNullColumns(type);
      if (!names.contains(from))
        names.add(from);
      if (notNullColumn != null)
        columns.put(from, notNullColumn);
      names.replaceAll(each -> each.equals(from) ? to : each);
      if (columns.has(from)) {
        columns.put(to, columns.getString(from));
        columns.remove(from);
      }
      setCustomValue(typeName, NOT_NULL_NAMES_KEY, new JSONArray(names).toString());
      setCustomValue(typeName, NOT_NULL_COLUMNS_KEY, columns.toString());
    }
  }

  /**
   * The column whose {@code NOT NULL} has the name, or {@code null} when none has: the name that a statement gave it, else
   * {@code table_column_not_null} with the number that makes it unique.
   */
  private static String notNullColumnOf(final Table table, final DocumentType type, final String name) {
    final JSONObject columns = notNullColumns(type);
    final String kept = columns.has(name) ? columns.getString(name) : null;
    if (kept != null)
      return type.getPropertyIfExists(kept) != null && type.getPropertyIfExists(kept).isNotNull() ? kept : null;
    final Set<Object> named = new HashSet<>(notNullColumns(type).toMap().values());
    for (final String property : type.getPropertyNames()) {
      if (!type.getPropertyIfExists(property).isNotNull() || named.contains(property))
        continue;
      final String base = table.name() + "_" + property + "_not_null";
      if (name.equals(base) || name.startsWith(base) && name.substring(base.length()).matches("[0-9]+"))
        return property;
    }
    return null;
  }

  /**
   * Drops a primary key or a unique constraint with its index. The index stays when another key or a unique index of
   * {@code CREATE INDEX} is over the same columns, and a plain one takes its place when {@code CREATE INDEX} or a foreign key of
   * the table needs an index there.
   */
  private void dropKey(final Table table, final AlterTableStatement.DropConstraint drop, final Table.Key key,
      final TypeIndex index) {
    final DocumentType type = table.documentType();
    final String typeName = type.getName();
    final TableDefinition definition = TableDefinition.of(type);
    final boolean primary = key.equals(definition.primaryKey());
    if (primary) {
      final List<String> grouping = ViewDependencies.relyingOnPrimaryKey(database, RelationalCatalog.of(database), table.name());
      if (!grouping.isEmpty()) {
        if (drop.cascade())
          throw refused("DROP CONSTRAINT CASCADE of a primary key that a view groups by,", statement.position(),
              "Drop the view first: DROP VIEW " + String.join(", ", grouping));
        throw new PostgreSQLEvaluationException("2BP01", "cannot drop constraint " + key.name() + " on table " + table.name()
            + " because other objects depend on it: " + viewsDepend(grouping, "constraint " + key.name() + " on table " + table.name())
            + ". Hint: Drop the view first: DROP VIEW " + String.join(", ", grouping));
      }
    }
    final List<Table.Key> unique = definition.uniqueKeys().stream().filter(each -> !each.name().equals(key.name())).toList();
    final List<Table.Key> others = new ArrayList<>(unique);
    if (!primary && definition.primaryKey() != null)
      others.add(definition.primaryKey());
    final Map<String, DeclaredIndexes.Index> declared = DeclaredIndexes.of(type);
    final Set<String> columns = Set.copyOf(key.columns());
    final List<List<String>> remaining = new ArrayList<>(others.stream().map(Table.Key::columns).toList());
    declared.values().stream().filter(each -> each.engine() && each.unique() && !each.partial()).forEach(each -> remaining.add(each.columns()));

    final List<Referring> referring = new ArrayList<>();
    for (final DocumentType each : database.getSchema().getTypes())
      for (final ForeignKey foreign : foreignKeys(each))
        if (foreign.referencedType().equals(typeName) && Set.copyOf(foreign.referencedColumns()).equals(columns))
          referring.add(new Referring(each.getName(), foreign));
    final List<String> links = key.columns().size() == 1 ? links(typeName, key.columns().get(0)) : List.of();
    if (!referring.isEmpty() || !links.isEmpty()) {
      final List<String> found = new ArrayList<>();
      referring.forEach(each -> found.add(dependency(each)));
      links.forEach(link -> found.add("link table " + ReadPermission.shown(database, link)));
      final String first = links.isEmpty() ? null : "Drop the link table first: DROP TABLE " + shownList(links);
      // PostgreSQL ties a foreign key to one of the unique indexes over its columns, which the engine does not record
      if (remaining.stream().anyMatch(each -> Set.copyOf(each).equals(columns)))
        throw refused("DROP CONSTRAINT of one of two unique keys over columns that are referred to by "
                + String.join(" and ", found) + ",", statement.position(),
            first != null ? first : "Drop the foreign key first: ALTER TABLE ... DROP CONSTRAINT");
      if (!links.isEmpty() && drop.cascade())
        throw refused("DROP CONSTRAINT CASCADE of a key that a link table refers to, whose rows cannot stay without their ends,",
            statement.position(), first);
      if (!links.isEmpty() || !drop.cascade())
        throw new PostgreSQLEvaluationException("2BP01", "cannot drop constraint " + key.name() + " on table " + table.name()
            + " because other objects depend on it: " + String.join("; ", found) + ". Hint: "
            + (first != null ? first : "Use DROP ... CASCADE to drop the dependent objects too."));
      referring.forEach(each -> removeKey(each.declaring(), each.key().name()));
    }

    setCustomValue(typeName, TableDefinition.CUSTOM_KEY,
        new TableDefinition(definition.columns(), definition.textColumns(), primary ? null : definition.primaryKey(), unique,
            definition.defaults(), definition.foreignKeys(), definition.timestamptzColumns(), definition.identity(),
            definition.uuidColumns(), definition.jsonColumns()).toJson());
    // an index that a supertype passes down stays with it
    if (remaining.contains(key.columns()) || !index.getTypeName().equals(typeName))
      return;
    final String[] properties = index.getPropertyNames().toArray(new String[0]);
    requireWaitForIndexBuild("DROP CONSTRAINT of a key that drops its index");
    drop(typeName, IndexSnapshot.of(index));
    if (declared.values().stream().anyMatch(each -> each.engine() && !each.partial() && each.columns().equals(key.columns()))
        || foreignKeys(database.getSchema().getType(typeName)).stream()
        .anyMatch(foreign -> Set.copyOf(foreign.columns()).equals(columns))) {
      // pushed before the index is made: a build that is stopped can leave a part of it
      undo.push(() -> {
        final TypeIndex made = CreateIndexPlan.treeIndexOf(database.getSchema().getType(typeName), properties);
        if (made != null)
          database.getSchema().dropIndex(made.getName());
      });
      CreateIndexPlan.treeIndex(database, typeName, false, properties);
    }
  }

  // ------------------------------------------------------------------------------------------------ constraints

  /**
   * Adds one constraint: it is registered first, so that no write of another session slips past it, and the rows are then read
   * against it. The catalog is built again for each, with the columns and keys that the statement has added by then.
   */
  private void add(final String typeName, final CreateTableStatement.Constraint constraint) {
    final RelationalCatalog current = RelationalCatalog.of(database);
    final Table table = current.findTable(Identifier.quoted(typeName));
    switch (constraint.kind()) {
    case PRIMARY_KEY, UNIQUE -> {
      addKey(table, constraint);
      CreateTablePlan.noteJoinTableThatStays(table.name(), table.documentType(), notices);
    }
    case CHECK -> addCheck(table, constraint);
    case FOREIGN_KEY -> addForeignKey(current, table, constraint);
    default -> throw new IllegalStateException("Not a constraint of a table: " + constraint.kind());
    }
  }

  /**
   * {@code VALIDATE CONSTRAINT} (fork issue #971): the rows are read against a constraint that was added {@code NOT VALID}; one that
   * is validated already is left as it is.
   */
  private void validate(final String typeName, final Name written) {
    final Table table = current(typeName);
    final DocumentType type = table.documentType();
    final String name = written.value();
    final DocumentType holder = NotValidConstraints.holder(type, name);
    if (holder == null) {
      final TableDefinition definition = TableDefinition.of(type);
      if (definition.primaryKey() != null && definition.primaryKey().name().equals(name)
          || definition.uniqueKeys().stream().anyMatch(key -> key.name().equals(name)))
        throw new PostgreSQLEvaluationException("42809",
            "cannot validate constraint \"" + name + "\" of relation \"" + table.name() + "\"");
      if (!constraintNames(type).contains(name))
        throw new PostgreSQLEvaluationException("42704",
            "constraint \"" + name + "\" of relation \"" + table.name() + "\" does not exist");
      return;
    }
    for (final ForeignKey key : foreignKeys(holder))
      if (key.name().equals(name))
        checkReferences(table.name(), holder.getName(), key);
    for (final CheckConstraint check : checks(holder))
      if (check.name().equals(name))
        checkRows(table.name(), holder.getName(), name, CheckExpression.of(holder, holder, check.expression()));
    markValidity(holder.getName(), name, false);
  }

  private void markValidity(final String typeName, final String name, final boolean notValid) {
    final DocumentType type = database.getSchema().getType(typeName);
    final boolean before = NotValidConstraints.names(type).contains(name);
    if (before == notValid)
      return;
    undo.push(() -> setCustomValue(typeName, NotValidConstraints.CUSTOM_KEY,
        NotValidConstraints.with(database.getSchema().getType(typeName), name, before)));
    setCustomValue(typeName, NotValidConstraints.CUSTOM_KEY, NotValidConstraints.with(type, name, notValid));
  }

  private void checkRows(final String tableName, final String typeName, final String name, final CheckExpression check) {
    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); )
      if (check.isViolatedBy(records.next().asDocument(true)))
        throw new PostgreSQLEvaluationException("23514",
            "check constraint \"" + name + "\" of relation \"" + tableName + "\" is violated by some row");
  }

  /** The columns of a key, as the properties of the type: each a column of the table, written once. */
  private List<Column> keyColumns(final Table table, final CreateTableStatement.Constraint constraint, final String missing) {
    final List<Column> columns = new ArrayList<>();
    for (final Name name : constraint.columns()) {
      final Column column = table.findColumn(CreateTablePlan.identifier(name));
      if (column == null)
        throw new PostgreSQLEvaluationException("42703", "column \"" + name.value() + "\" " + missing);
      if (column.kind() != Column.Kind.PROPERTY)
        throw refused("A constraint over the column " + column.name() + ", which the engine fills,", constraint.position(),
            "Declare the constraint in CREATE TABLE");
      if (columns.contains(column))
        throw new PostgreSQLEvaluationException(constraint.kind() == CreateTableStatement.Kind.FOREIGN_KEY ? "42830" : "42701",
            "column \"" + name.value() + "\" appears twice in a constraint");
      columns.add(column);
    }
    return columns;
  }

  private void addKey(final Table table, final CreateTableStatement.Constraint constraint) {
    final boolean primary = constraint.kind() == CreateTableStatement.Kind.PRIMARY_KEY;
    final DocumentType type = table.documentType();
    final TableDefinition definition = TableDefinition.of(type);
    final List<Column> columns = keyColumns(table, constraint, "named in key does not exist");
    for (final Column column : columns)
      if (!RelationalCatalog.KEY_TYPES.contains(column.type()) && column.type() != ColumnType.ENUM)
        throw refused("A key over a column of type " + column.type(), constraint.position(),
            "Keep the values unique over columns of other types");
    if (primary && definition.primaryKey() != null)
      throw new PostgreSQLEvaluationException("42P16",
          "multiple primary keys for table \"" + table.name() + "\" are not allowed");
    final List<String> properties = columns.stream().map(Column::property).toList();
    final String name = keyName(table, constraint,
        primary ? table.name() + "_pkey" : table.name() + "_" + String.join("_", properties) + "_key");
    final String typeName = type.getName();

    if (primary) {
      for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
        final Document record = records.next().asDocument(true);
        for (final String property : properties)
          if (record.get(property) == null)
            throw containsNull(table, property);
      }
    }
    if (primary)
      for (final String property : properties) {
        final Property declared = type.getPolymorphicPropertyIfExists(property);
        if (onlyInherited(type, property) && !requiresValue(declared))
          throw changesSuperType("A primary key over");
      }
    uniqueIndex(type, name, properties);
    // the index refuses a committed key that is there twice, and this one that the transaction wrote
    final Set<List<Object>> seen = new HashSet<>();
    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
      final Document record = records.next().asDocument(true);
      final List<Object> key = new ArrayList<>(properties.size());
      for (final String property : properties) {
        final Object value = record.get(property);
        if (value == null)
          break;
        key.add(value instanceof BigDecimal decimal ? decimal.stripTrailingZeros() : value);
      }
      if (key.size() == properties.size() && !seen.add(key))
        throw notUnique(name, null);
    }
    if (primary)
      for (final String property : properties) {
        // NOT NULL already, checked above: the declaration of the super type is not written
        if (onlyInherited(type, property))
          continue;
        final Property declared = type.getPolymorphicPropertyIfExists(property);
        final boolean wasMandatory = declared.isMandatory();
        final boolean wasNotNull = declared.isNotNull();
        undo.push(() -> {
          final Property then = database.getSchema().getType(typeName).getPolymorphicPropertyIfExists(property);
          then.setMandatory(wasMandatory);
          then.setNotNull(wasNotNull);
        });
        declared.setMandatory(true);
        declared.setNotNull(true);
      }

    final Table.Key key = new Table.Key(name, properties);
    final List<Table.Key> unique = new ArrayList<>(definition.uniqueKeys());
    if (!primary)
      unique.add(key);
    setCustomValue(typeName, TableDefinition.CUSTOM_KEY,
        new TableDefinition(definition.columns(), definition.textColumns(), primary ? key : definition.primaryKey(), unique,
            definition.defaults(), definition.foreignKeys(), definition.timestamptzColumns(), definition.identity(),
            definition.uuidColumns(), definition.jsonColumns()).toJson());
  }

  /** The unique index of a key: one that is there, else a new one, in place of an index over the same columns that is not. */
  private void uniqueIndex(final DocumentType type, final String name, final List<String> properties) {
    final String typeName = type.getName();
    final String[] columns = properties.toArray(new String[0]);
    final TypeIndex existing = CreateIndexPlan.treeIndexOf(type, columns);
    if (existing != null) {
      // a key that takes the place of an index that the block dropped makes its own
      if (existing.getTypeName().equals(typeName))
        takeOverDropped(typeName, existing);
      if (existing.isUnique())
        return;
      if (!existing.getTypeName().equals(typeName))
        throw refused("A key over columns whose index the type " + existing.getTypeName() + " passes down,", statement.position(),
            "Add the key to " + existing.getTypeName());
      if (existing.getType() != Schema.INDEX_TYPE.LSM_TREE)
        throw refused("A key over columns that have an index of another kind", statement.position(),
            "Drop the index first: {sql}DROP INDEX `" + existing.getName() + "`");
      requireWaitForIndexBuild("A UNIQUE or PRIMARY KEY constraint that replaces an index");
      undo.push(() -> database.getSchema().getType(typeName).createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, columns));
      database.getSchema().dropIndex(existing.getName());
    }
    // pushed before the index is made: a build that fails can leave a part of it
    undo.push(() -> {
      final TypeIndex made = CreateIndexPlan.treeIndexOf(database.getSchema().getType(typeName), columns);
      if (made != null && made.isUnique())
        database.getSchema().dropIndex(made.getName());
    });
    try {
      CreateIndexPlan.treeIndex(database, typeName, true, columns);
    } catch (final RuntimeException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause())
        if (cause instanceof DuplicatedKeyException)
          throw notUnique(name, e);
      throw e;
    }
  }

  private void addCheck(final Table table, final CreateTableStatement.Constraint constraint) {
    final DocumentType type = table.documentType();
    final String typeName = type.getName();
    final Function<String, Column> declared = CheckExpression.declared(type, type);
    final CheckExpression compiled = CheckExpression.compile(table.name(), constraint.value(), column -> {
      if (EdgeEndpoints.endPropertyOf(type, column) != null)
        throw refused("A CHECK that reads an end of a link table", constraint.position(), "Check a column of the table");
      return declared.apply(column);
    }, database.getSchema());
    final Object value = type.getCustomValue(CheckConstraint.CUSTOM_KEY);
    final List<CheckConstraint> checks = new ArrayList<>(value == null ? List.of() : CheckConstraint.fromJson(value.toString()));
    // 'today' is the day of this statement, as PostgreSQL has it, and not of each write
    final String text = CheckExpression.withWordsFixed(constraint.text(), declared, database.getSchema());
    // as PostgreSQL, a check with the name and the expression of an inherited one is merged with it: the table gets its own copy
    final String written = constraint.name() == null ? null : constraint.name().value();
    // one that an earlier build stored keeps its words, and is the same as the statement that writes them again
    final String inherited = written == null ? null : inheritedConstraints(type).get(written);
    final boolean merged = written != null && (CheckClause.same(type, text, inherited) || CheckClause.same(type, constraint.text(), inherited))
        && !ownConstraintNames(type, Set.of()).contains(written);
    final String name = merged ? written : constraintName(table, constraint, table.name()
        + (compiled.columnNames().size() == 1 ? "_" + compiled.columnNames().get(0) : "") + "_check");
    checks.add(new CheckConstraint(name, text));
    setCustomValue(typeName, CheckConstraint.CUSTOM_KEY, CheckConstraint.toJson(checks));
    markValidity(typeName, name, unchecked.contains(constraint));
    if (!unchecked.contains(constraint))
      checkRows(table.name(), typeName, name, compiled);
  }

  private void addForeignKey(final RelationalCatalog current, final Table table,
      final CreateTableStatement.Constraint constraint) {
    final DocumentType type = table.documentType();
    final String typeName = type.getName();
    final List<Column> columns = keyColumns(table, constraint, "referenced in foreign key constraint does not exist");
    final Map<String, CreateTablePlan.Spec> referring = new LinkedHashMap<>();
    for (final Column column : columns) {
      final Property property = type.getPolymorphicPropertyIfExists(column.property());
      referring.put(column.property(), new CreateTablePlan.Spec(column.property(), constraint.position(),
          new CreateTablePlan.Mapped(column.type(), property.getType(), property.getOfType(), 0, column.modifier())));
    }
    final List<String> properties = List.copyOf(referring.keySet());
    final String name = constraintName(table, constraint, table.name() + "_" + String.join("_", properties) + "_fkey");
    final CreateTablePlan keys = new CreateTablePlan(database, current, null);
    final ForeignKey key = keys.checkedKey(table.name(), referring, List.of(),
        new CreateTablePlan.ForeignKey(properties, name, constraint.reference()), name, this.indexes);
    CreateTablePlan.requireNoGeneratedAction(key, GeneratedColumn.of(type));

    final Object before = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    final Set<String> indexes = new HashSet<>();
    type.getAllIndexes(false).forEach(index -> indexes.add(index.getName()));
    undo.push(() -> {
      final DocumentType then = database.getSchema().getType(typeName);
      then.setCustomValue(ForeignKey.CUSTOM_KEY, before);
      for (final TypeIndex index : new ArrayList<>(then.getAllIndexes(false)))
        if (!indexes.contains(index.getName()))
          database.getSchema().dropIndex(index.getName());
    });
    keys.createForeignKeys(type, List.of(key));
    notices.addAll(keys.notices);
    CreateTablePlan.noteJoinTableThatStays(table.name(), type, notices);
    markValidity(typeName, key.name(), unchecked.contains(constraint));
    if (!unchecked.contains(constraint))
      checkReferences(table.name(), typeName, key);
  }

  /** The rows that are there: one with a value in every referring column of the key has to refer to a row. */
  private void checkReferences(final String tableName, final String typeName, final ForeignKey key) {
    final DocumentType referenced = database.getSchema().getType(key.referencedType());
    final TypeIndex unique = referenced.getAllIndexes(false).stream()
        .filter(index -> index.isUnique() && index.getPropertyNames().size() == key.referencedColumns().size()
            && index.getPropertyNames().containsAll(key.referencedColumns()))
        .findFirst().orElseThrow();
    final String[] order = unique.getPropertyNames().toArray(new String[0]);
    for (final Iterator<Record> records = StatementGuard.over(database.iterateType(typeName, true)); records.hasNext(); ) {
      final Document record = records.next().asDocument(true);
      final Object[] values = new Object[order.length];
      boolean complete = true;
      for (int i = 0; i < order.length; i++) {
        values[i] = record.get(key.columns().get(key.referencedColumns().indexOf(order[i])));
        complete &= values[i] != null;
      }
      if (complete && !database.lookupByKey(referenced.getName(), order, values).hasNext())
        throw new PostgreSQLEvaluationException("23503", "insert or update on table \"" + tableName
            + "\" violates foreign key constraint \"" + key.name() + "\"");
    }
  }

  /** The name of a key, which an index and so a relation has: the one written, else the default with a number when it is taken. */
  private String keyName(final Table table, final CreateTableStatement.Constraint constraint, final String otherwise) {
    if (constraint.name() != null) {
      final String name = constraint.name().value();
      if (relationNamed(database, name))
        throw PostgreSQLEvaluationException.duplicateRelation(
            database.getSchema().existsType(name) ? AlreadyExistsException.Kind.TYPE : AlreadyExistsException.Kind.INDEX, name);
      if (constraintNames(table.documentType()).contains(name))
        throw PostgreSQLEvaluationException.duplicateConstraint(name, table.name());
      return name;
    }
    final Set<String> taken = constraintNames(table.documentType());
    String name = otherwise;
    for (int next = 1; taken.contains(name) || relationNamed(database, name); next++)
      name = otherwise + next;
    return name;
  }

  /** The name of a check or a foreign key: one that no other constraint of the table has. */
  private static String constraintName(final Table table, final CreateTableStatement.Constraint constraint,
      final String otherwise) {
    final Set<String> taken = constraintNames(table.documentType());
    if (constraint.name() != null) {
      if (taken.contains(constraint.name().value()))
        throw PostgreSQLEvaluationException.duplicateConstraint(constraint.name().value(), table.name());
      return constraint.name().value();
    }
    String name = otherwise;
    for (int next = 1; taken.contains(name); next++)
      name = otherwise + next;
    return name;
  }

  static Set<String> constraintNames(final DocumentType type) {
    return constraintNames(type, Set.of());
  }

  /**
   * The names of {@link #constraintNames(DocumentType)} with those of the keys that the catalog gives the table without a stored
   * definition, as on a type that {@code sql} made or for the record id that a foreign key refers to.
   */
  static Set<String> constraintNames(final Table table) {
    final Set<String> names = constraintNames(table.documentType());
    if (table.primaryKey() != null)
      names.add(table.primaryKey().name());
    table.uniqueKeys().forEach(key -> names.add(key.name()));
    table.foreignKeys().forEach(key -> names.add(key.name()));
    return names;
  }

  /** The names of the constraints of the table, its own and the inherited ones, which are in one namespace. */
  private static Set<String> constraintNames(final DocumentType type, final Set<String> released) {
    final Set<String> names = ownConstraintNames(type, released);
    names.addAll(inheritedConstraints(type).keySet());
    names.addAll(inheritedNotNulls(type));
    return names;
  }

  /** The check constraints and foreign keys of the types above the type, by name: the expression of a check, null of a key. */
  private static Map<String, String> inheritedConstraints(final DocumentType type) {
    final Map<String, String> found = new HashMap<>();
    for (final DocumentType parent : type.getSuperTypes()) {
      // the nearest type that declares a name is asked for it
      checks(parent).forEach(check -> found.putIfAbsent(check.name(), check.expression()));
      foreignKeys(parent).forEach(key -> found.putIfAbsent(key.name(), null));
      inheritedConstraints(parent).forEach(found::putIfAbsent);
    }
    return found;
  }

  /** The names of the {@code NOT NULL} constraints of the types above the type. */
  private static Set<String> inheritedNotNulls(final DocumentType type) {
    final Set<String> found = new HashSet<>();
    for (final DocumentType parent : type.getSuperTypes()) {
      found.addAll(NotNullConstraints.declaredNames(parent));
      found.addAll(inheritedNotNulls(parent));
    }
    return found;
  }

  /**
   * Whether {@code name} is a check, a foreign key or a key that the table has from a table above it, which is not dropped or
   * renamed here. A foreign key and a key are not inherited in PostgreSQL, but the engine enforces them here.
   * A constraint that the table declares itself under the name is its own, unless it is a check merged with the inherited one.
   */
  private static boolean isInheritedConstraint(final Table table, final String name) {
    final DocumentType type = table.documentType();
    if (type.getSuperTypes().isEmpty())
      return false;
    final Map<String, String> above = inheritedConstraints(type);
    if (above.containsKey(name))
      return !ownConstraintNames(type, Set.of()).contains(name)
          || checks(type).stream().anyMatch(own -> own.name().equals(name) && CheckClause.same(type, own.expression(), above.get(name)));
    return !ownConstraintNames(type, Set.of()).contains(name) && isInheritedKey(table, type, name);
  }

  /**
   * Whether {@code name} is a key whose index a super type passes down: by the name the catalog lists it under in this table, or
   * the one of the table that declares it, which the error of a duplicate holds.
   */
  private static boolean isInheritedKey(final Table table, final DocumentType type, final String name) {
    final List<Table.Key> keys = new ArrayList<>(table.uniqueKeys());
    final List<DocumentType> above = new ArrayList<>(type.getSuperTypes());
    for (int i = 0; i < above.size(); i++) {
      final TableDefinition definition = TableDefinition.of(above.get(i));
      if (definition != null) {
        keys.addAll(definition.uniqueKeys());
        if (definition.primaryKey() != null)
          keys.add(definition.primaryKey());
      }
      above.addAll(above.get(i).getSuperTypes());
    }
    return keys.stream().filter(key -> key.name().equals(name)).anyMatch(key -> {
      final TypeIndex index = CreateIndexPlan.treeIndexOf(type, key.columns().toArray(new String[0]));
      return index != null && index.isUnique() && !index.getTypeName().equals(type.getName());
    });
  }

  /** The names of the constraints of the table, without the default names of the {@code NOT NULL} of {@code released} columns. */
  private static Set<String> ownConstraintNames(final DocumentType type, final Set<String> released) {
    final Set<String> names = new HashSet<>();
    final TableDefinition definition = TableDefinition.of(type);
    if (definition != null) {
      if (definition.primaryKey() != null)
        names.add(definition.primaryKey().name());
      definition.uniqueKeys().forEach(key -> names.add(key.name()));
      names.addAll(definition.foreignKeys().values());
    }
    names.addAll(keptNotNullNames(type));
    // a NOT NULL that no statement named has the name <table>_<column>_not_null, which is in the namespace too (fork issue #620)
    final Set<Object> named = new HashSet<>(notNullColumns(type).toMap().values());
    for (final String property : type.getPropertyNames())
      if (type.getPropertyIfExists(property).isNotNull() && !named.contains(property) && !released.contains(property))
        names.add(type.getName() + "_" + property + "_not_null");
    final Object checks = type.getCustomValue(CheckConstraint.CUSTOM_KEY);
    if (checks != null)
      CheckConstraint.fromJson(checks.toString()).forEach(check -> names.add(check.name()));
    final Object keys = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    if (keys != null)
      ForeignKey.fromJson(keys.toString()).forEach(key -> names.add(key.name()));
    return names;
  }

  /** Whether a table, a view, a sequence, an index that {@code CREATE INDEX} named, or a key has the name. */
  static boolean relationNamed(final Database database, final String name) {
    return relationNamed(database, name, null, Set.of());
  }

  /** As {@link #relationNamed(Database, String)}, without the sequences of the columns of the table that are being added. */
  static boolean relationNamed(final Database database, final String name, final String table, final Set<String> added) {
    return PostgreSQLQueryEngine.isNameHeld(database, name) || relationThere(database, name, table, added);
  }

  /**
   * As {@link #relationNamed(Database, String)}, without a name that is only kept taken because a transaction that has not ended
   * dropped its relation: for an answer about what the name is, which for such a name is that of an absent one (fork issue #937).
   */
  static boolean relationThere(final Database database, final String name) {
    return relationThere(database, name, null, Set.of());
  }

  static boolean relationThere(final Database database, final String name, final String table, final Set<String> added) {
    if (database.getSchema().existsType(name) || Views.find(database, name) != null || Sequences.named(database, name) != null)
      return true;
    for (final DocumentType type : database.getSchema().getTypes()) {
      // a table that a DROP TABLE set aside until its message ends holds no name (fork issue #339)
      if (TablesSetAside.isSetAside(type.getName()))
        continue;
      if (DeclaredIndexes.of(type).containsKey(name))
        return true;
      final TableDefinition definition = TableDefinition.of(type);
      if (definition != null && (definition.primaryKey() != null && definition.primaryKey().name().equals(name)
          || definition.uniqueKeys().stream().anyMatch(key -> key.name().equals(name))))
        return true;
    }
    return columnSequenceNamed(database, name, table, added);
  }

  /** Whether the sequence of a {@code serial} or an identity column has the name. */
  private static boolean columnSequenceNamed(final Database database, final String name, final String table,
      final Set<String> added) {
    final String nextval = CreateTablePlan.nextvalOf(name);
    for (final DocumentType type : database.getSchema().getTypes()) {
      final TableDefinition definition = TableDefinition.of(type);
      if (definition == null || TablesSetAside.isSetAside(type.getName()))
        continue;
      // what a column that another language dropped left behind holds no name, also when a column of its name is being added
      final Predicate<String> holds = column -> type.getPropertyIfExists(column) != null
          && !(type.getName().equals(table) && added.contains(column));
      if (definition.defaults().entrySet().stream().anyMatch(e -> e.getValue().equals(nextval) && holds.test(e.getKey()))
          || definition.identity().keySet().stream()
          .anyMatch(column -> holds.test(column)
              && name.equals(Sequences.identityName(type.getPropertyIfExists(column), type.getName(), column))))
        return true;
    }
    return false;
  }

  /** The kind of object that holds a name that is taken: an index or a key, else a relation that PostgreSQL gives a type. */
  static AlreadyExistsException.Kind holderOf(final Database database, final String name) {
    return database.getSchema().existsType(name) || Views.find(database, name) != null || Sequences.named(database, name) != null
        || columnSequenceNamed(database, name, null, Set.of()) || !relationNamed(database, name) ? AlreadyExistsException.Kind.TYPE : AlreadyExistsException.Kind.INDEX;
  }

  /**
   * Stores the name of the sequence of an identity column that was made before it was stored, ahead of a rename of the table or the
   * column: it keeps the name, as in PostgreSQL, and cannot come to the name that another sequence has (fork issue #822).
   */
  private void keepSequenceName(final String typeName, final String table, final String column) {
    final Property property = database.getSchema().getType(typeName).getPropertyIfExists(column);
    if (property == null || property.getCustomValue(Sequences.IDENTITY_NAME_KEY) != null)
      return;
    property.setCustomValue(Sequences.IDENTITY_NAME_KEY, Sequences.identityName(property, table, column));
    // runs after the rename is taken back, so the table has its old name again
    undo.push(() -> database.getSchema().getType(typeName).getPropertyIfExists(column)
        .setCustomValue(Sequences.IDENTITY_NAME_KEY, null));
  }

  /** Changes a custom value of the type, and keeps how to take that back. */
  private void setCustomValue(final String typeName, final String key, final Object value) {
    final DocumentType type = database.getSchema().getType(typeName);
    final Object before = type.getCustomValue(key);
    // what stays as it is leaves nothing to take back
    if (Objects.equals(before, value))
      return;
    type.setCustomValue(key, value);
    undo.push(() -> database.getSchema().getType(typeName).setCustomValue(key, before));
  }

  /** Writes the default of each added column into the rows that exist, and looks again for the rows without a required value. */
  private void write(final Table table, final DocumentType type, final Map<String, CreateTablePlan.Spec> added,
      final Set<String> required, final Map<String, String> counters) {
    final List<CreateTablePlan.Spec> filled = added.values().stream()
        .filter(spec -> spec.literal != null || counters.containsKey(spec.name)).toList();
    final List<CreateTablePlan.Spec> computed = added.values().stream().filter(spec -> spec.generated != null).toList();
    if (!computed.isEmpty()) {
      final List<GeneratedColumn> columns = new ArrayList<>(ownGenerated(type));
      // what a column of this name that another language dropped left behind goes
      columns.removeIf(each -> added.containsKey(each.property()));
      final Function<String, Column> declared = CheckExpression.declared(type, type);
      computed.forEach(spec -> columns.add(new GeneratedColumn(spec.name,
          CheckExpression.withWordsFixed(spec.generated.text(), declared, database.getSchema()))));
      setGenerated(type.getName(), columns);
    }
    final List<CreateTablePlan.Spec> kept = added.values().stream().filter(spec -> takenOver.contains(spec.name)).toList();
    if (kept.isEmpty() && filled.isEmpty() && computed.isEmpty() && required.isEmpty())
      return;
    final ExpressionCompiler compiler = new ExpressionCompiler(new RelationScope(List.of(), catalog), parameters);
    final List<Evaluable> values = filled.stream().map(spec -> spec.literal == null ? null : compiler.compile(spec.literal))
        .toList();
    try {
      database.transaction(() -> {
        for (final Iterator<Record> records = StatementGuard.over(database.iterateType(type.getName(), true)); records.hasNext(); ) {
          final Document record = records.next().asDocument(true);
          for (final String property : required)
            if (!added.containsKey(property) && record.get(property) == null)
              throw containsNull(table, property);
          MutableDocument changed = null;
          for (final CreateTablePlan.Spec spec : kept) {
            final Object held = record.get(spec.name);
            // a stored JSON null stays as it is: a write of it could leave SQL NULL
            if (held == null || held == JSONObject.NULL)
              continue;
            final Object value = asHeld(table, declared(spec), takenOver(table, spec, held));
            if (!Objects.deepEquals(value, held)) {
              if (changed == null)
                changed = record.modify();
              changed.set(spec.name, value);
            }
          }
          // a row that holds a value of every column with a default is not written for the defaults
          if (changed == null && computed.isEmpty() && filled.stream().allMatch(spec -> record.get(spec.name) != null))
            continue;
          if (changed == null)
            changed = record.modify();
          for (int i = 0; i < filled.size(); i++) {
            final CreateTablePlan.Spec spec = filled.get(i);
            // a default is for the rows that had no value
            if (record.get(spec.name) != null)
              continue;
            if (values.get(i) == null)
              // PostgreSQL fills the rows of a table in the order it reads them, each with the next value
              changed.set(spec.name, Sequences.next(database, counters.get(spec.name)));
            else if (spec.clock)
              // what a write gives a new row: the clock of the session, not the UTC of the instant (fork issue #1114)
              changed.set(spec.name, Assignments.cut(TransactionClock.defaultValue(parameters.time(),
                  ClockDefault.of(spec.defaultText), spec.mapped.type()), CreateTablePlan.declared(spec.name, spec).fractionDigits()));
            else
              changed.set(spec.name, stored(table, spec, values.get(i).eval(new Object[0]), values.get(i).type()));
          }
          if (!computed.isEmpty()) {
            database.getSchema().getEmbedded().getCheckConstraints().generate(changed);
            for (final CreateTablePlan.Spec spec : computed)
              if (spec.notNull && changed.get(spec.name) == null)
                throw containsNull(table, spec.name);
          }
          CheckConstraints.saveRewritten(changed);
          rowsWritten = true;
        }
      });
    } catch (final RuntimeException e) {
      throw WriteErrors.translate(e, database);
    }
  }

  /**
   * The value of a column that ADD COLUMN gives a table, for what a record holds under its name already (fork issue #1135):
   * {@link TakenOverValues} says which it takes over, and any other is refused.
   */
  private Object takenOver(final Table table, final CreateTablePlan.Spec spec, final Object held) {
    final Column column = declared(spec);
    final Object value = TakenOverValues.of(held, column);
    if (value != TakenOverValues.REFUSED)
      return value;
    final String relation = Format.quoteIdent(table.name());
    final String name = Format.quoteIdent(spec.name);
    final String type = PgType.of(column.type()).displayName();
    final ColumnType kind = UndeclaredColumns.typeOfValue(held);
    final String hint;
    if (kind == null)
      hint = "Give the column another name";
    else if (TableDefinition.of(table.documentType()) == null)
      // such a table takes no ALTER COLUMN TYPE (fork issue #1099), and shows the property as a column already
      hint = "Add a column of another name, and copy the values: UPDATE " + relation + " SET new_column = " + name + "::" + type;
    else
      hint = "Add the column with the type of the values, ALTER TABLE " + relation + " ADD COLUMN " + name + " "
          + PgType.of(kind).displayName() + ", then convert it: ALTER TABLE " + relation + " ALTER COLUMN " + name + " TYPE " + type
          + " USING " + name + "::" + type;
    throw new PostgreSQLEvaluationException("42804", "column \"" + spec.name + "\" of type " + type + " cannot take over the value \""
        + held + "\" that a record holds as it is. Hint: " + hint);
  }

  private static Column declared(final CreateTablePlan.Spec spec) {
    final Column column = Column.declaration(spec.name, spec.mapped.type()).withModifier(spec.mapped.modifier())
        .storedAs(spec.mapped.engine());
    return spec.mapped.enumType() == null ? column : column.withEnum(spec.mapped.enumType());
  }

  /** One value of a default or of a column that gets another type, as a record holds it. */
  private Object stored(final Table table, final CreateTablePlan.Spec spec, final Object value, final PgType from) {
    final Column column = declared(spec);
    return asHeld(table, column, Assignments.convert(value, from, column));
  }

  private Object asHeld(final Table table, final Column column, final Object converted) {
    if (converted instanceof OffsetDateTime instant)
      return instant.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    return StoredValues.applies(column) ? StoredValues.of(database, table, column, converted) : converted;
  }

  // ------------------------------------------------------------------------------------------------ the definition

  private TableDefinition changed(final String table, final TableDefinition definition,
      final Map<String, CreateTablePlan.Spec> added,
      final Map<String, CreateTablePlan.Spec> defaults) {
    final Set<String> columns = new LinkedHashSet<>(definition.columns());
    final Set<String> text = new LinkedHashSet<>(definition.textColumns());
    final Set<String> instants = new LinkedHashSet<>(definition.timestamptzColumns());
    final Set<String> uuids = new LinkedHashSet<>(definition.uuidColumns());
    final Set<String> jsons = new LinkedHashSet<>(definition.jsonColumns());
    final Map<String, String> texts = new LinkedHashMap<>(definition.defaults());
    final Map<String, String> identity = new LinkedHashMap<>(definition.identity());
    for (final CreateTablePlan.Spec spec : added.values()) {
      // what a column of this name that another language dropped left behind says nothing about the new one
      columns.remove(spec.name);
      text.remove(spec.name);
      instants.remove(spec.name);
      uuids.remove(spec.name);
      jsons.remove(spec.name);
      texts.remove(spec.name);
      identity.remove(spec.name);
      columns.add(spec.name);
      if (spec.mapped.type() == ColumnType.TEXT)
        text.add(spec.name);
      else if (spec.mapped.type() == ColumnType.UUID)
        uuids.add(spec.name);
      else if (spec.mapped.type() == ColumnType.JSON)
        jsons.add(spec.name);
      else if (spec.mapped.type() == ColumnType.TIMESTAMPTZ)
        instants.add(spec.name);
      if (spec.hasDefault)
        texts.put(spec.name, spec.defaultText);
      else if (spec.counted == CreateTablePlan.Counted.SERIAL)
        texts.put(spec.name, CreateTablePlan.serialDefault(database, table, spec.name, added.keySet()));
      else if (spec.counted != null)
        identity.put(spec.name, spec.counted == CreateTablePlan.Counted.ALWAYS ? Column.ALWAYS : Column.BY_DEFAULT);
    }
    defaults.forEach((name, spec) -> {
      if (spec.hasDefault)
        texts.put(name, spec.defaultText);
      else
        texts.remove(name);
    });
    return new TableDefinition(List.copyOf(columns), text, definition.primaryKey(), definition.uniqueKeys(), texts,
        definition.foreignKeys(), instants, identity, uuids, jsons);
  }

  // ------------------------------------------------------------------------------------------------ errors

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }

  private static PostgreSQLEvaluationException notUnique(final String name, final Throwable cause) {
    return new PostgreSQLEvaluationException("23505", "could not create unique index \"" + name + "\"", cause);
  }

  private static PostgreSQLEvaluationException containsNull(final Table table, final String column) {
    return new PostgreSQLEvaluationException("23502",
        "column \"" + column + "\" of relation \"" + table.name() + "\" contains null values");
  }

  private static PostgreSQLEvaluationException identityColumn(final Table table, final Name column) {
    return new PostgreSQLEvaluationException("42601",
        "column \"" + column.value() + "\" of relation \"" + table.name() + "\" is an identity column");
  }

  private static PostgreSQLFeatureNotSupportedException refused(final String what, final SourcePosition position,
      final String hint) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language (" + position + ")",
        hint);
  }

  /** A type that another language made has no definition to change: the statement of {@code sql} that does the same. */
  private PostgreSQLFeatureNotSupportedException madeAnotherWay(final Table table) {
    String hint = "Change the type in the sql language, with CREATE PROPERTY or ALTER PROPERTY";
    if (statement.actions().get(0) instanceof AlterTableStatement.DropColumn drop) {
      final Column column = table.findColumn(CreateTablePlan.identifier(drop.column()));
      hint = "Drop the column in the sql language, where FORCE also drops its indexes: {sql}DROP PROPERTY `"
          + table.documentType().getName() + "`.`" + (column == null ? drop.column().value() : column.name()) + "` FORCE";
    } else if (statement.actions().get(0) instanceof AlterTableStatement.AddColumn add) {
      final CreateTablePlan.Mapped mapped = CreateTablePlan.type(database, add.column().type());
      hint = "Add the column in the sql language: {sql}CREATE PROPERTY `" + table.documentType().getName() + "`.`"
          + add.column().name().value() + "` " + mapped.engine().name() + (mapped.ofType() == null ? "" : " OF " + mapped.ofType());
    }
    return refused("ALTER TABLE on a type that CREATE TABLE of this language did not make", statement.position(), hint);
  }
}

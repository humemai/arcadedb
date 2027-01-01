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

import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.CheckConstraint;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.AlterTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateTypeStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.security.SecurityDatabaseUser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code CREATE TYPE name AS ENUM}, {@code ALTER TYPE name ADD VALUE} and {@code ALTER TYPE name RENAME VALUE} (fork issue #492).
 * A type is a definition in the schema ({@link EnumTypes}) and nothing else, so the statements change the schema only, and a
 * transaction block that rolls back puts {@link #before()} back (or removes the type when there was none).
 */
public final class EnumTypePlan {
  private final Database          database;
  private final RelationalCatalog catalog;
  /** the definition before the statement, {@code null} when the statement made the type */
  private       EnumTypes         before;
  /** the definition after the statement, {@code null} when the statement changed nothing */
  private       EnumTypes         after;
  private       String            renamedFrom;
  private       String            renamedTo;

  public EnumTypePlan(final Database database, final RelationalCatalog catalog) {
    this.database = database;
    this.catalog = catalog;
  }

  /** The definition that the statement replaced, {@code null} when it made the type. */
  public EnumTypes before() {
    return before;
  }

  /** The definition that the statement made, {@code null} before it ran or when it changed nothing. */
  public EnumTypes after() {
    return after;
  }

  public PostgreSQLResultSet create(final CreateTypeStatement statement) {
    final String name = typeName(statement.name(), statement.position());
    PostgreSQLQueryEngine.requireNameNotHeld(database, name);
    if (taken(statement.name().get(statement.name().size() - 1)))
      throw PostgreSQLEvaluationException.duplicateType(name);
    final Set<String> seen = new HashSet<>();
    for (final String label : statement.labels()) {
      requireLabel(label);
      if (!seen.add(label))
        throw new PostgreSQLEvaluationException("23505", "duplicate key value violates unique constraint \"pg_enum_typid_label_index\""
            + ": Key (enumtypid, enumlabel)=(" + name + ", " + label + ") already exists");
    }
    after = new EnumTypes(name, statement.labels());
    EnumTypes.put(database, after);
    return answer("CREATE TYPE " + name);
  }

  public PostgreSQLResultSet alter(final AlterTypeStatement statement) {
    final String name = typeName(statement.name(), statement.position());
    final EnumTypes type = EnumTypes.find(database, name);
    if (type == null) {
      if (taken(statement.name().get(statement.name().size() - 1)))
        throw new PostgreSQLEvaluationException("42809", name + " is not an enum");
      throw new PostgreSQLEvaluationException("42704", "type \"" + name + "\" does not exist");
    }
    final List<String> labels = new ArrayList<>(type.labels());
    requireLabel(statement.label());
    if (statement.kind() == AlterTypeStatement.Kind.RENAME_VALUE) {
      final int at = labels.indexOf(statement.label());
      if (at < 0)
        throw notALabel(statement.label());
      requireLabel(statement.renamedTo());
      if (labels.contains(statement.renamedTo()))
        throw PostgreSQLEvaluationException.duplicateEnumLabel(statement.renamedTo());
      labels.set(at, statement.renamedTo());
    } else {
      if (labels.contains(statement.label())) {
        if (statement.ifNotExists())
          return answer("ALTER TYPE " + name + ": label already exists, nothing to do");
        throw PostgreSQLEvaluationException.duplicateEnumLabel(statement.label());
      }
      int at = labels.size();
      if (statement.neighbor() != null) {
        final int neighbor = labels.indexOf(statement.neighbor());
        if (neighbor < 0)
          throw notALabel(statement.neighbor());
        at = statement.before() ? neighbor : neighbor + 1;
      }
      labels.add(at, statement.label());
    }
    if (statement.kind() == AlterTypeStatement.Kind.RENAME_VALUE)
      requireNoExpressionNames(name, statement.label(), statement.position());
    before = type;
    after = new EnumTypes(name, labels);
    if (statement.kind() == AlterTypeStatement.Kind.RENAME_VALUE) {
      renamedFrom = statement.label();
      renamedTo = statement.renamedTo();
    }
    try {
      EnumTypes.put(database, after);
      // the columns of the type: their defaults and the check of the engine say the new labels, and a renamed label is rewritten
      // in the rows that hold it
      apply(after, renamedFrom, renamedTo);
      if (renamedFrom != null)
        renameRows(name, renamedFrom, renamedTo);
    } catch (final RuntimeException e) {
      StatementGuard.unstopped(this::takeBack);
      throw e;
    }
    return answer("ALTER TYPE " + name);
  }

  /** A check or a generated column keeps its expression as written, so the label it names cannot take another name. */
  private void requireNoExpressionNames(final String type, final String label, final SourcePosition position) {
    final String written = "'" + label.replace("'", "''") + "'";
    final Set<String> columns = new HashSet<>();
    EnumTypes.columnsOf(database, type).forEach(use -> columns.add(use.table() + " " + use.property().getName()));
    for (final DocumentType table : database.getSchema().getTypes())
      for (final String expression : expressionsOf(table))
        if (expression.contains(written) && (CheckExpression.castsTo(expression, type)
            || table.getPolymorphicPropertyNames().stream()
            .anyMatch(column -> columns.contains(table.getName() + " " + column) && CheckExpression.reads(expression, column))))
          throw new PostgreSQLFeatureNotSupportedException("ALTER TYPE RENAME VALUE of a label that a check constraint or a"
              + " generated column names is not supported by the postgresql language (" + position + "). Hint: Drop the constraint or"
              + " the expression of " + table.getName() + " first, rename the label, and add it again");
  }

  /** The expressions that the type keeps as written: of its check constraints and of its generated columns. */
  static List<String> expressionsOf(final DocumentType table) {
    final List<String> expressions = new ArrayList<>();
    final Object checks = table.getCustomValue(CheckConstraint.CUSTOM_KEY);
    if (checks != null)
      CheckConstraint.fromJson(checks.toString()).forEach(check -> expressions.add(check.expression()));
    GeneratedColumn.of(table).forEach(column -> expressions.add(column.expression()));
    return expressions;
  }

  /**
   * Takes the statement back from the type as it is now: the labels that another session added or renamed since stay, and so does a
   * type that it changed after this statement made it (fork issue #899).
   */
  public void takeBack() {
    if (after == null)
      return;
    final EnumTypes now = EnumTypes.find(database, after.name());
    if (now == null)
      return;
    if (before == null) {
      if (now.equals(after))
        EnumTypes.remove(database, after.name());
      return;
    }
    final List<String> labels = new ArrayList<>(now.labels());
    boolean renameBack = false;
    if (renamedTo == null)
      labels.removeIf(label -> after.labels().contains(label) && !before.labels().contains(label));
    else if (labels.contains(renamedFrom))
      return;
    else if (labels.contains(renamedTo)) {
      renameBack = true;
      labels.set(labels.indexOf(renamedTo), renamedFrom);
    } else
      // renamed once more since: the rows roll back to the old label all the same, so the type has to have it
      labels.add(Math.min(before.labels().indexOf(renamedFrom), labels.size()), renamedFrom);
    final EnumTypes restored = new EnumTypes(now.name(), labels);
    EnumTypes.put(database, restored);
    apply(restored, renameBack ? renamedTo : null, renamedFrom);
  }

  /** Makes the columns of the type hold to {@code type}, a default that names the label {@code from} naming {@code to}. */
  private void apply(final EnumTypes type, final String from, final String to) {
    for (final EnumTypes.Use use : EnumTypes.columnsOf(database, type.name())) {
      final Property property = use.property();
      if (from != null && from.equals(property.getDefaultValue())) {
        // the engine checks a default against the pattern, and neither label is in both
        property.setRegexp(null);
        property.setDefaultValue(ContainerDefaults.sqlLiteral(to));
        renameInDefaultText(use, from, to);
      }
      property.setRegexp(type.pattern());
    }
  }

  /** The default as {@code information_schema} and {@code pg_get_expr} show it, which the table definition keeps as written. */
  private void renameInDefaultText(final EnumTypes.Use use, final String from, final String to) {
    final DocumentType table = database.getSchema().getType(use.table());
    final TableDefinition definition = TableDefinition.declared(table);
    final String column = use.property().getName();
    final String text = definition == null ? null : definition.defaults().get(column);
    if (text == null)
      return;
    final Map<String, String> defaults = new LinkedHashMap<>(definition.defaults());
    defaults.put(column, text.replace("'" + from.replace("'", "''") + "'", "'" + to.replace("'", "''") + "'"));
    table.setCustomValue(TableDefinition.keyOf(table), new TableDefinition(definition.columns(), definition.textColumns(),
        definition.primaryKey(), definition.uniqueKeys(), defaults, definition.foreignKeys(), definition.timestamptzColumns(),
        definition.identity(), definition.uuidColumns(), definition.jsonColumns()).toJson());
  }

  /**
   * The rows that hold the old label hold the new one: the engine keeps the label, not a number. A row is saved once, with every
   * column of the type renamed, as the engine checks all of them at each save.
   */
  private void renameRows(final String name, final String from, final String to) {
    final Set<String> tables = new LinkedHashSet<>();
    final Set<String> columns = new LinkedHashSet<>();
    for (final EnumTypes.Use use : EnumTypes.columnsOf(database, name)) {
      tables.add(use.table());
      columns.add(use.property().getName());
    }
    final Map<RID, MutableDocument> rows = new LinkedHashMap<>();
    for (final String table : tables) {
      final Iterator<Record> all = StatementGuard.over(database.iterateType(table, true));
      while (all.hasNext()) {
        if (!(all.next() instanceof Document document) || rows.containsKey(document.getIdentity()))
          continue;
        MutableDocument row = null;
        for (final String column : columns) {
          final Property property = document.getType().getPolymorphicPropertyIfExists(column);
          if (property != null && name.equals(property.getCustomValue(Column.ENUM_KEY)) && from.equals(document.getString(column))) {
            if (row == null)
              row = document.modify();
            row.set(column, to);
          }
        }
        if (row != null)
          rows.put(document.getIdentity(), row);
      }
    }
    // a transaction of its own, which joins the one of a transaction block
    database.transaction(() -> StatementGuard.over(rows.values().iterator()).forEachRemaining(MutableDocument::save));
  }

  private String typeName(final List<Name> written, final SourcePosition position) {
    // asked before anything is looked up, as by CreateTablePlan
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    if (written.size() == 2) {
      final String schema = written.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw new PostgreSQLFeatureNotSupportedException("A type in the schema " + schema + " is not supported by the postgresql"
            + " language (" + position + ")", "Write the name without a schema");
      catalog.requireSchema(CreateTablePlan.identifier(written.get(0)));
    } else if (written.size() > 2)
      throw new PostgreSQLFeatureNotSupportedException("A name of three parts is not supported by the postgresql language ("
          + position + ")", "Write the name without a schema");
    final String name = written.get(written.size() - 1).value();
    if (Sequences.TYPE_NAME.equals(name) || Views.TYPE_NAME.equals(name) || EnumTypes.TYPE_NAME.equals(name)
        || CommitWitnesses.TYPE_NAME.equals(name))
      throw new PostgreSQLFeatureNotSupportedException("A type named " + name + ", which the language keeps its own data in, is not"
          + " supported by the postgresql language (" + position + ")", "Give the type another name");
    return name;
  }

  /** Whether a type, a table, or a view has the name already: they share one name space in PostgreSQL. */
  private boolean taken(final Name written) {
    final String name = written.value();
    if (EnumTypes.find(database, name) != null || Views.find(database, name) != null)
      return true;
    try {
      return catalog.findTable(CreateTablePlan.identifier(written)) != null || database.getSchema().existsType(name);
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return true;
    }
  }

  private static void requireLabel(final String label) {
    if (label.getBytes(StandardCharsets.UTF_8).length > EnumTypes.MAX_LABEL_BYTES)
      throw new PostgreSQLEvaluationException("42602", "invalid enum label \"" + label + "\". Detail: Labels must be "
          + EnumTypes.MAX_LABEL_BYTES + " bytes or less.");
  }

  private static PostgreSQLEvaluationException notALabel(final String label) {
    return new PostgreSQLEvaluationException("22023", "\"" + label + "\" is not an existing enum label");
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}

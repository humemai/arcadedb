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
import com.arcadedb.database.Record;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.graph.Vertex;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.DroppedIndexes;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.LocalEdgeType;
import com.arcadedb.schema.LocalSchema;
import com.arcadedb.schema.TypeNameDependant;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.Collection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code DROP TABLE} and {@code DROP INDEX} (fork issue #230), with PostgreSQL's SQLSTATEs. Every name of a statement is
 * resolved and every dependency looked up before anything changes, so a statement that is refused leaves all as it was.
 * <p>
 * {@code DROP TABLE} drops a table that {@code CREATE TABLE} made. Its rows are deleted first, in a transaction of their own, so
 * that no edge is left at a vertex that is gone; then the type is dropped with its indexes and the counters of its serial and
 * identity columns. A table that a foreign key or a link table refers to is {@code 2BP01}; {@code CASCADE} removes the foreign
 * keys of other tables, as PostgreSQL does, and is refused for a link table, whose rows cannot stay without their ends.
 * <p>
 * {@code DROP INDEX} drops an index by the name {@code CREATE INDEX} gave it, or by the name {@code pg_indexes} lists it by. The
 * index of a primary key or a unique constraint is {@code 2BP01}, as is a unique index that a foreign key needs. An index of the
 * engine that serves another name, or the referring columns of a foreign key, stays; only the name goes.
 * <p>
 * The schema of the engine is not transactional and a rollback could not bring rows back, so in a transaction block, a message of
 * several statements, or the messages before one {@code Sync}, nothing is dropped at once (fork issues #339 and #1056). A table is
 * renamed to a hidden name, and an index loses its name and stays as it is; the caller drops them when the transaction commits, or
 * gives the names back when it does not.
 */
public final class DropPlan {
  /** One foreign key between columns that stands in the way of a drop: the type that declares it, and the key. */
  private record Dependency(DocumentType declaring, ForeignKey key) {
  }

  /** What is left of a drop for the commit, which holds the indexes of the table until it is done. */
  public record Finish(DocumentType table, Runnable work) implements Runnable {
    @Override
    public void run() {
      work.run();
    }
  }

  /** One name that {@code DROP INDEX} drops: the type of the index, and whether {@code CREATE INDEX} gave the name. */
  private record Found(DocumentType type, String name, DeclaredIndexes.Index declared) {
  }

  private final Database          database;
  private final RelationalCatalog catalog;
  private final DropStatement     statement;
  private final boolean           followed;
  private final boolean           aside;
  /** the tables set aside: hidden name to name */
  private final Map<String, String> setAside = new LinkedHashMap<>();

  /**
   * @param followed whether more statements follow in a transaction that a server opened (fork issue #335): a statement that
   *                 would drop something is then refused, after every check, and before anything changes
   * @param aside    whether the statement runs in a transaction that goes on (fork issues #339 and #1056): tables are then set
   *                 aside, see {@link #setAside()}, and a table that a key or a link involves is refused; indexes are dropped at
   *                 the commit, see {@link #finish()}
   */
  public DropPlan(final Database database, final RelationalCatalog catalog, final DropStatement statement, final boolean followed,
      final boolean aside) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
    this.followed = followed;
    this.aside = aside;
  }

  /** The views that the statement is to drop with a table of it (CASCADE), found by {@link #dependencies}. */
  private final List<Views> cascadedViews = new ArrayList<>();
  /** The views that the statement dropped, for a transaction block that is rolled back to make them again. */
  private final List<Views> droppedViews = new ArrayList<>();

  /** What takes back a {@code DROP INDEX} that is set aside, and what is left of it for the commit. */
  private final List<Runnable> takeBack = new ArrayList<>();
  private final List<Finish>   finish   = new ArrayList<>();
  private       DocumentType   indexedTable;

  public List<Runnable> takeBack() {
    return takeBack;
  }

  public List<Finish> finish() {
    return finish;
  }

  /** The table of the indexes that are set aside, {@code null} when there are none or they are of several tables. */
  public DocumentType indexedTable() {
    return indexedTable;
  }

  /**
   * The tables that the statement set aside, hidden name to name, in the order it named them; after a failure of the statement the
   * ones that are still hidden, for the caller to put back.
   */
  public Map<String, String> setAside() {
    return setAside;
  }

  /** The enum types that the statement dropped, for a transaction block that is rolled back to make them again. */
  private final List<EnumTypes> droppedTypes = new ArrayList<>();

  /** The definitions of the enum types that the statement dropped (fork issue #492), in the order it dropped them. */
  public List<EnumTypes> droppedTypes() {
    return droppedTypes;
  }

  /** The definitions of the views that the statement dropped, in the order it dropped them. */
  public List<Views> droppedViews() {
    return droppedViews;
  }

  /** Drops what the statement names; the answer has no column and no row. */
  public PostgreSQLResultSet execute() {
    // asked before anything is looked up: a refusal names types and constraints
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    return switch (statement.kind()) {
      case TABLE -> dropTables();
      case VIEW -> dropViews();
      case SEQUENCE -> throw new IllegalStateException("DROP SEQUENCE is run by SequencePlan");
      case TYPE -> dropTypes();
      case INDEX -> dropIndexes();
    };
  }

  // ------------------------------------------------------------------------------------------------ DROP TABLE

  private PostgreSQLResultSet dropTables() {
    final Map<String, DocumentType> dropped = new LinkedHashMap<>();
    for (final List<Name> written : statement.names()) {
      requireSchema(written);
      final Name last = written.get(written.size() - 1);
      final Table table = catalog.findTable(CreateTablePlan.identifier(last));
      if (table == null) {
        if (Views.find(database, last.value()) != null)
          throw wrongKind(last.value(), "a table", "Use DROP VIEW to remove a view.");
        if (findIndex(last.value()) != null || tableWithKey(last.value()) != null)
          throw wrongKind(last.value(), "a table", "Use DROP INDEX to remove an index.");
        if (statement.ifExists())
          continue;
        throw missing("42P01", "table", last.value());
      }
      final DocumentType type = table.documentType();
      if (TableDefinition.of(type) == null && !ReadPermission.granted(database, type.getName()))
        // the refusal below writes the stored name (fork issue #361)
        throw new SecurityException("permission denied for table " + last.value());
      if (TableDefinition.of(type) == null)
        throw refused("DROP TABLE on a type that CREATE TABLE of this language did not make",
            "Delete its rows with DELETE FROM " + table.name() + ", then drop it in the sql language: {sql}DROP TYPE `"
                + type.getName() + "`");
      dropped.put(type.getName(), type);
    }
    if (dropped.isEmpty())
      return answer("DROP TABLE: no such table, nothing to do");

    return PostgreSQLQueryEngine.withIndexGuard(database, dropped, () -> dropTables(dropped));
  }

  private PostgreSQLResultSet dropTables(final Map<String, DocumentType> dropped) {
    for (final DocumentType type : dropped.values())
      PostgreSQLQueryEngine.requireSettledIndexes(database, type);
    final List<Dependency> keys = dependencies(dropped);
    if (aside)
      return setAside(dropped, keys);
    requireNothingFollows();

    final Deque<Runnable> undo = new ArrayDeque<>();
    final List<String> counters = new ArrayList<>();
    boolean done = false;
    try {
      // the foreign keys go first, so that no row takes another with it, and none is refused for being referred to
      removeKeys(keys, undo);
      for (final DocumentType type : dropped.values()) {
        counters.addAll(Sequences.keysOf(type));
        setCustomValue(type, ForeignKey.CUSTOM_KEY, null, undo);
      }
      // committed before the types are dropped: the rows of other tables that change with these (the edge lists of the
      // vertices at the ends of a link table) must not be rolled back once the files of these are gone
      database.transaction(() -> deleteRows(dropped.values()), false);
      // a link table before the vertex tables of its ends
      for (final DocumentType type : dropped.values().stream()
          .sorted(Comparator.comparing(each -> each instanceof EdgeType ? 0 : 1)).toList())
        database.getSchema().dropType(type.getName());
      // the views that read them go with them (CASCADE, fork issue #491)
      for (final Views view : cascadedViews) {
        Views.remove(database, view.name());
        droppedViews.add(view);
      }
      done = true;
    } catch (final RuntimeException e) {
      throw WriteErrors.translate(e, database);
    } finally {
      if (!done)
        StatementGuard.unstopped(() -> {
          while (!undo.isEmpty())
            undo.pop().run();
        });
    }
    // the tables are gone, so nothing may stop what is left
    StatementGuard.unstopped(() -> Sequences.drop(database, counters));
    return answer("DROP TABLE " + String.join(", ", dropped.keySet()));
  }

  /**
   * Renames each table to a hidden name, which the caller drops when the message succeeds (fork issue #339). A link table and a
   * table that a foreign key involves are refused, as before: the names that keys and links keep would not follow.
   */
  private PostgreSQLResultSet setAside(final Map<String, DocumentType> dropped, final List<Dependency> keys) {
    for (final DocumentType type : dropped.values())
      if (type instanceof EdgeType || !keys.isEmpty() || !declaredKeys(type).isEmpty() || !cascadedViews.isEmpty())
        throw refused("DROP TABLE of a link table or of a table with a foreign key, in a transaction block or followed by other statements of"
                + " the same message, batch, or pipeline",
            "A rollback or a failure of a later statement would not bring back what it drops: send the DROP on its own, in autocommit");
    try {
      // the name is read before the rename, which changes it
      for (final Map.Entry<String, DocumentType> each : dropped.entrySet())
        setAside.put(TablesSetAside.setAside(database, each.getValue()), each.getKey());
    } catch (final RuntimeException e) {
      // what cannot get its name back now is left to the caller, see setAside()
      StatementGuard.unstopped(() -> setAside.entrySet().removeIf(each -> {
        try {
          TablesSetAside.putBack(database, each.getKey(), each.getValue());
          return true;
        } catch (final RuntimeException failure) {
          e.addSuppressed(failure);
          return false;
        }
      }));
      throw WriteErrors.translate(e, database);
    }
    return answer("DROP TABLE " + String.join(", ", dropped.keySet()));
  }

  /**
   * The foreign keys of other tables that refer to a table of the statement, which {@code CASCADE} removes. Everything else that
   * depends on one is refused here: without {@code CASCADE} all of it, and with it what cannot be removed.
   */
  private List<Dependency> dependencies(final Map<String, DocumentType> dropped) {
    final List<Dependency> keys = new ArrayList<>();
    final List<String> found = new ArrayList<>();
    final Set<String> linkTables = new LinkedHashSet<>();
    for (final DocumentType type : database.getSchema().getTypes()) {
      if (dropped.containsKey(type.getName()))
        continue;
      for (final String end : List.of(EdgeEndpoints.SOURCE_KEY, EdgeEndpoints.TARGET_KEY)) {
        final Object referenced = type.getCustomValue(end);
        if (referenced != null && dropped.containsKey(referenced.toString())) {
          linkTables.add(type.getName());
          found.add("link table " + ReadPermission.shown(database, type.getName()) + " depends on table "
              + ReadPermission.shown(database, referenced.toString()));
        }
      }
      for (final ForeignKey key : declaredKeys(type))
        if (dropped.containsKey(key.referencedType())) {
          keys.add(new Dependency(type, key));
          found.add((ReadPermission.granted(database, type.getName()) ? "constraint " + key.name() + " on table " + type.getName()
              : "a constraint of " + ReadPermission.shown(database, type.getName())) + " depends on table "
              + ReadPermission.shown(database, key.referencedType()));
        }
      for (final DocumentType parent : type.getSuperTypes())
        if (dropped.containsKey(parent.getName()))
          throw dependent(parent.getName(), "type " + ReadPermission.shown(database, type.getName()) + " depends on table " + parent.getName(),
              "Drop that type first, in the sql language: {sql}DROP TYPE `" + ReadPermission.shown(database, type.getName()) + "`");
    }
    final LocalSchema schema = database.getSchema().getEmbedded();
    for (final String name : dropped.keySet())
      try {
        // views, continuous aggregates and the other objects of the sql language that keep the name of a type
        for (final TypeNameDependant dependant : schema.getTypeNameDependants())
          dependant.checkTypeDrop(schema, name, name);
      } catch (final SchemaException e) {
        throw dependent(name, e.getMessage(), "Drop what depends on the table first, in the sql language");
      }

    // the views that read a table of the statement, which depend on it as a foreign key does (fork issue #491)
    final List<Views> readers = new ArrayList<>();
    for (final Views view : Views.all(database))
      for (final String name : dropped.keySet())
        if (view.depends().contains(name)) {
          readers.add(view);
          found.add("view " + view.name() + " depends on table " + ReadPermission.shown(database, name));
          break;
        }

    if (found.isEmpty())
      return keys;
    final String first = dropped.keySet().iterator().next();
    if (!statement.cascade())
      throw dependent(dropped.size() == 1 ? ReadPermission.shown(database, first) : null, String.join("; ", found),
          linkTables.isEmpty() ? "Use DROP ... CASCADE to drop the dependent objects too."
              : "Drop the link table in the same statement: DROP TABLE " + shownList(linkTables) + ", "
                  + shownList(dropped.keySet()));
    if (!linkTables.isEmpty())
      throw refused("DROP TABLE CASCADE of a table that a link table refers to, whose rows cannot stay without their ends,",
          "Drop the link table in the same statement: DROP TABLE " + shownList(linkTables) + ", "
              + shownList(dropped.keySet()));
    cascadedViews.addAll(readers);
    return keys;
  }

  /** The rows of the tables: every edge, and every vertex that an edge still holds; the others go with their type. */
  private void deleteRows(final Iterable<DocumentType> types) {
    for (final DocumentType type : types)
      if (type instanceof EdgeType)
        for (final Iterator<Record> records = StatementGuard.over(database.iterateType(type.getName(), false)); records.hasNext(); )
          database.deleteRecord(records.next().asDocument(true));
    for (final DocumentType type : types)
      if (!(type instanceof EdgeType))
        for (final Iterator<Record> records = StatementGuard.over(database.iterateType(type.getName(), false)); records.hasNext(); ) {
          final Record record = records.next();
          if (record.asDocument(true) instanceof Vertex vertex
              && vertex.getEdges(Vertex.DIRECTION.BOTH).iterator().hasNext())
            database.deleteRecord(record.asDocument(true));
        }
  }

  // ------------------------------------------------------------------------------------------------ DROP VIEW

  /**
   * {@code DROP VIEW} (fork issue #491): the definitions only, so nothing but the schema changes. A view that another view reads
   * is {@code 2BP01} without {@code CASCADE}, which drops the readers too, as PostgreSQL does.
   */
  private PostgreSQLResultSet dropViews() {
    final Map<String, Views> dropped = new LinkedHashMap<>();
    for (final List<Name> written : statement.names()) {
      requireSchema(written);
      final Name last = written.get(written.size() - 1);
      final Views view = Views.find(database, last.value());
      if (view == null) {
        if (catalog.findTable(CreateTablePlan.identifier(last)) != null)
          throw wrongKind(last.value(), "a view", "Use DROP TABLE to remove a table.");
        if (statement.ifExists())
          continue;
        throw missing("42P01", "view", last.value());
      }
      dropped.put(view.name(), view);
    }
    if (dropped.isEmpty())
      return answer("DROP VIEW: no such view, nothing to do");
    final Map<String, Views> readers = new LinkedHashMap<>();
    final List<String> found = new ArrayList<>();
    for (final Views other : Views.all(database))
      if (!dropped.containsKey(other.name()))
        for (final String name : dropped.keySet())
          if (other.depends().contains(name)) {
            readers.put(other.name(), other);
            found.add("view " + other.name() + " depends on view " + name);
            break;
          }
    if (!found.isEmpty() && !statement.cascade())
      throw new PostgreSQLEvaluationException("2BP01", (dropped.size() == 1 ? "cannot drop view " + dropped.keySet().iterator().next()
          : "cannot drop desired object(s)") + " because other objects depend on it: " + String.join("; ", found)
          + ". Hint: Use DROP ... CASCADE to drop the dependent objects too.");
    dropped.putAll(readers);
    for (final Views view : dropped.values()) {
      // ahead of the drop, so that the name is never free in between
      PostgreSQLQueryEngine.holdName(database, view.name());
      Views.remove(database, view.name());
      droppedViews.add(view);
    }
    return answer("DROP VIEW " + String.join(", ", dropped.keySet()));
  }

  // ------------------------------------------------------------------------------------------------ DROP TYPE

  /** {@code DROP TYPE} of an enum type (fork issue #492): the definition only, so nothing but the schema changes. */
  private PostgreSQLResultSet dropTypes() {
    final Map<String, EnumTypes> dropped = new LinkedHashMap<>();
    for (final List<Name> written : statement.names()) {
      requireSchema(written);
      final Name last = written.get(written.size() - 1);
      final EnumTypes type = EnumTypes.find(database, last.value());
      if (type == null) {
        if (catalog.findTable(CreateTablePlan.identifier(last)) != null || Views.find(database, last.value()) != null)
          throw new PostgreSQLEvaluationException("2BP01", "cannot drop type " + last.value() + " because "
              + (Views.find(database, last.value()) != null ? "view " : "table ") + last.value() + " requires it. Hint: You can drop "
              + (Views.find(database, last.value()) != null ? "view " : "table ") + last.value() + " instead.");
        if (statement.ifExists())
          continue;
        throw missing("42704", "type", last.value());
      }
      dropped.put(type.name(), type);
    }
    if (dropped.isEmpty())
      return answer("DROP TYPE: no such type, nothing to do");
    for (final EnumTypes type : dropped.values()) {
      // an expression can cast to the type without any column of it
      for (final DocumentType table : database.getSchema().getTypes())
        if (EnumTypePlan.expressionsOf(table).stream().anyMatch(expression -> CheckExpression.castsTo(expression, type.name())))
          throw new PostgreSQLEvaluationException("2BP01", "cannot drop type " + type.name() + " because other objects depend on it."
              + " Detail: an expression of table " + table.getName() + " depends on type " + type.name()
              + ". Hint: Drop the constraint or the column that casts to it first.");
      final List<EnumTypes.Use> using = EnumTypes.columnsOf(database, type.name());
      if (!using.isEmpty()) {
        if (statement.cascade())
          throw refused("DROP TYPE ... CASCADE, which drops the columns of the type", "Drop the table or the column that uses "
              + type.name() + " first, then DROP TYPE " + type.name());
        final StringBuilder detail = new StringBuilder();
        for (final EnumTypes.Use use : using)
          detail.append(detail.length() == 0 ? "" : "\n").append("column ").append(use.property().getName()).append(" of table ")
              .append(use.table()).append(" depends on type ").append(type.name());
        throw new PostgreSQLEvaluationException("2BP01", "cannot drop type " + type.name() + " because other objects depend on it."
            + " Detail: " + detail + ". Hint: Use DROP ... CASCADE to drop the dependent objects too.");
      }
    }
    for (final EnumTypes type : dropped.values()) {
      PostgreSQLQueryEngine.holdTypeName(database, type.name());
      EnumTypes.remove(database, type.name());
      droppedTypes.add(type);
    }
    return answer("DROP TYPE " + String.join(", ", dropped.keySet()));
  }

  // ------------------------------------------------------------------------------------------------ DROP INDEX

  private PostgreSQLResultSet dropIndexes() {
    final List<Found> found = new ArrayList<>();
    // as in PostgreSQL, every name is looked up before anything is said about what depends on one
    PostgreSQLEvaluationException dependedOn = null;
    for (final List<Name> written : statement.names()) {
      requireSchema(written);
      final Name last = written.get(written.size() - 1);
      final String name = last.value();
      final Found index = findIndex(name);
      final Table keyed = index == null || index.declared() == null ? tableWithKey(name) : null;
      if (keyed != null) {
        if (dependedOn == null)
          dependedOn = keyIndex(name, keyed.name(), keyed.documentType());
        continue;
      }
      if (index == null) {
        if (catalog.findTable(CreateTablePlan.identifier(last)) != null)
          throw wrongKind(name, "an index", "Use DROP TABLE to remove a table.");
        if (statement.ifExists())
          continue;
        throw missing("42704", "index", name);
      }
      found.add(index);
    }
    if (dependedOn != null)
      throw dependedOn;
    if (found.isEmpty())
      return answer("DROP INDEX: no such index, nothing to do");

    final Map<String, DocumentType> tables = new LinkedHashMap<>();
    for (final Found each : found)
      tables.put(each.type().getName(), each.type());
    return PostgreSQLQueryEngine.withIndexGuard(database, tables, () -> dropIndexes(found));
  }

  private PostgreSQLResultSet dropIndexes(final List<Found> found) {
    for (final Found each : found) {
      PostgreSQLQueryEngine.requireSettledIndexes(database, each.type());
      final Found now = findIndex(each.name());
      if (!each.equals(now) || each.type() != now.type())
        throw new PostgreSQLEvaluationException("55P03", "the index changed during schema lookup");
    }

    // by type: the names of CREATE INDEX that go, and the indexes of the engine that go with them
    final Map<DocumentType, Set<String>> names = new LinkedHashMap<>();
    for (final Found each : found)
      names.computeIfAbsent(each.type(), type -> new LinkedHashSet<>()).add(each.name());
    final List<String> engine = new ArrayList<>();
    final List<Dependency> keys = new ArrayList<>();
    for (final Found each : found) {
      final DocumentType type = each.type();
      final TypeIndex index;
      if (each.declared() == null)
        index = type.getAllIndexes(false).stream().filter(one -> one.getName().equals(each.name())).findFirst().orElse(null);
      else
        index = backingIndex(type, each.declared());
      // an index that a supertype passes down stays with it: only the name goes
      if (index == null || !index.getTypeName().equals(type.getName()) || engine.contains(index.getName()))
        continue;
      final List<String> properties = index.getPropertyNames();
      final TableDefinition definition = TableDefinition.of(type);
      // a partial index is no constraint, and no foreign key reads it
      final boolean partial = index.getCondition() != null;
      final boolean ofKey = !partial && definition != null && (definition.primaryKey() != null
          && definition.primaryKey().columns().equals(properties)
          || definition.uniqueKeys().stream().anyMatch(key -> key.columns().equals(properties)));
      // the engine refuses to drop the index of a UNIQUE edge type, which a drop at the commit would learn too late
      if (type instanceof EdgeType edge && edge.isUnique() && index.getName().equals(LocalEdgeType.uniqueIndexName(type.getName()))) {
        if (each.declared() == null)
          throw keyIndex(each.name(), type.getName(), type);
        continue;
      }
      if (each.declared() == null) {
        if (definition == null)
          throw refused("DROP INDEX of an index of a type that CREATE TABLE of this language did not make",
              "Drop it in the sql language: {sql}DROP INDEX `" + index.getName() + "`");
        if (ofKey)
          throw keyIndex(each.name(), type.getName(), type);
      } else if (ofKey || DeclaredIndexes.of(type).entrySet().stream()
          .anyMatch(other -> !names.get(type).contains(other.getKey()) && other.getValue().engine()
              && other.getValue().columns().equals(each.declared().columns()) && other.getValue().partial() == partial
              && (!partial || other.getValue().predicate().equals(each.declared().predicate()))))
        // a constraint or another name still stands for the index
        continue;
      final ForeignKey holder = partial ? null : holder(type, properties);
      if (holder != null) {
        if (each.declared() == null)
          throw refused("DROP INDEX of the index that the foreign key " + holder.name() + " reads", "Leave the index in place");
        continue;
      }
      if (index.isUnique() && !partial)
        for (final Dependency dependency : referring(database, type, index, engine)) {
          if (!statement.cascade())
            throw new PostgreSQLEvaluationException("2BP01", "cannot drop index " + each.name()
                + " because other objects depend on it: constraint " + dependency.key().name() + " on table "
                + dependency.declaring().getName() + " depends on index " + each.name()
                + ". Hint: Use DROP ... CASCADE to drop the dependent objects too.");
          keys.add(dependency);
        }
      engine.add(index.getName());
    }
    if (aside)
      return setIndexesAside(found, names, engine, keys);
    requireNothingFollows();

    final Deque<Runnable> undo = new ArrayDeque<>();
    boolean done = false;
    try {
      removeKeys(keys, undo);
      for (final Map.Entry<DocumentType, Set<String>> each : names.entrySet()) {
        final Object before = each.getKey().getCustomValue(DeclaredIndexes.CUSTOM_KEY);
        if (before == null)
          continue;
        DeclaredIndexes.remove(each.getKey(), each.getValue());
        undo.push(() -> each.getKey().setCustomValue(DeclaredIndexes.CUSTOM_KEY, before));
      }
      for (final String index : engine)
        database.getSchema().dropIndex(index);
      done = true;
    } finally {
      if (!done)
        StatementGuard.unstopped(() -> {
          while (!undo.isEmpty())
            undo.pop().run();
        });
    }
    return answer("DROP INDEX " + String.join(", ", found.stream().map(Found::name).toList()));
  }

  /**
   * {@code DROP INDEX} in a transaction block (fork issue #1056): the names go now, and the indexes of the engine when the block
   * commits. A rollback has nothing to build, and a unique index holds its keys until the drop is committed.
   */
  private PostgreSQLResultSet setIndexesAside(final List<Found> found, final Map<DocumentType, Set<String>> names,
      final List<String> engine, final List<Dependency> keys) {
    if (!keys.isEmpty())
      throw refused("DROP INDEX CASCADE that takes a foreign key, in a transaction block",
          "Send the DROP on its own, in autocommit");
    // a leader change can reload the schema, which replaces the types that the commit and the rollback look at
    if (database.getSchema().getEmbedded().isReplicatedNode())
      throw refused("DROP INDEX in a transaction block on a high availability cluster",
          "Send the DROP on its own, in autocommit, on the leader");

    boolean done = false;
    try {
      final Database committed = database;
      for (final Map.Entry<DocumentType, Set<String>> each : names.entrySet()) {
        final DocumentType type = each.getKey();
        final Map<String, DeclaredIndexes.Index> declared = DeclaredIndexes.of(type);
        for (final String name : each.getValue()) {
          // others find the name free, and may not take it before this block has ended
          PostgreSQLQueryEngine.holdName(database, name);
          PostgreSQLQueryEngine.holdPendingIndex(database, type, name);
          if (!declared.containsKey(name))
            continue;
          final DroppedIndexes.Mark mark = DroppedIndexes.name(database);
          takeBack.add(mark);
          DeclaredIndexes.hide(type, name, mark.token());
          finish.add(new Finish(type, () -> dropName(committed, type, mark)));
        }
      }
      for (final String name : engine) {
        final TypeIndex index = (TypeIndex) database.getSchema().getIndexByName(name);
        final DroppedIndexes.Mark mark = DroppedIndexes.index(database, index);
        takeBack.add(mark);
        finish.add(new Finish(index.getDocumentType(), () -> dropPending(committed, mark)));
      }
      if (names.size() == 1)
        indexedTable = names.keySet().iterator().next();
      done = true;
    } finally {
      if (!done)
        StatementGuard.unstopped(() -> takeBack.reversed().forEach(Runnable::run));
    }
    return answer("DROP INDEX " + String.join(", ", found.stream().map(Found::name).toList()));
  }

  /** After the commit: takes the name off its type, unless the type has gone. */
  private static void dropName(final Database database, final DocumentType type, final DroppedIndexes.Mark mark) {
    ((DatabaseInternal) database).executeInWriteLock(() -> {
      if (database.getSchema().existsType(type.getName()) && database.getSchema().getType(type.getName()) == type)
        DeclaredIndexes.purge(type, mark.token());
      mark.run();
      return null;
    });
  }

  /** After the commit: drops the very index that was marked, if it is still there and nothing that was made since needs it. */
  private static void dropPending(final Database database, final DroppedIndexes.Mark mark) {
    ((DatabaseInternal) database).executeInWriteLock(() -> {
      final TypeIndex index = mark.index();
      if (index != null) {
        final DocumentType type = index.getDocumentType();
        // the table may have gone, with its indexes, and another caller may have dropped the index and made one like it
        if (database.getSchema().existsType(type.getName()) && database.getSchema().getType(type.getName()) == type
            && type.getMaintainedIndexes(false).stream().anyMatch(each -> each == index) && !isNeeded(database, type, index))
          database.getSchema().dropIndex(index.getName());
      }
      mark.run();
      return null;
    });
  }

  private static boolean isNeeded(final Database database, final DocumentType type, final TypeIndex index) {
    final List<String> properties = index.getPropertyNames();
    final String condition = index.getCondition();
    if (DeclaredIndexes.of(type).values().stream().anyMatch(declared -> declared.engine() && declared.columns().equals(properties)
        && (condition == null ? !declared.partial() : condition.equals(declared.predicate()))))
      return true;
    if (condition != null)
      return false;
    final TableDefinition definition = TableDefinition.of(type);
    return definition != null && (definition.primaryKey() != null && definition.primaryKey().columns().equals(properties)
        || definition.uniqueKeys().stream().anyMatch(key -> key.columns().equals(properties)))
        || declaredKeys(type).stream().anyMatch(key -> Set.copyOf(key.columns()).equals(Set.copyOf(properties)))
        || index.isUnique() && !referring(database, type, index, List.of()).isEmpty();
  }

  private static TypeIndex backingIndex(final DocumentType type, final DeclaredIndexes.Index declared) {
    if (!declared.engine())
      return null;
    return declared.partial() ? DeclaredIndexes.partialIndexOf(type, declared.columns(), declared.predicate())
        : CreateIndexPlan.treeIndexOf(type, declared.columns().toArray(new String[0]));
  }

  /** The index of the name: one that {@code CREATE INDEX} named, else one of the engine on a table; {@code null} for neither. */
  private Found findIndex(final String name) {
    for (final DocumentType type : database.getSchema().getTypes()) {
      if (TablesSetAside.isSetAside(type.getName()))
        continue;
      final DeclaredIndexes.Index declared = DeclaredIndexes.of(type).get(name);
      if (declared != null)
        return new Found(type, name, declared);
    }
    for (final Table table : catalog.tables())
      for (final TypeIndex index : table.documentType().getAllIndexes(false))
        if (index.getName().equals(name) && !DroppedIndexes.hides(index))
          return new Found(table.documentType(), name, null);
    return null;
  }

  /** The table with a primary key or a unique constraint of the name, whose index has it too; {@code null} when none has. */
  private Table tableWithKey(final String name) {
    for (final Table table : catalog.tables())
      if (table.primaryKey() != null && table.primaryKey().name().equals(name)
          || table.uniqueKeys().stream().anyMatch(key -> key.name().equals(name)))
        return table;
    return null;
  }

  /** The foreign key of the type that reads the index over {@code properties}, {@code null} when none does. */
  private ForeignKey holder(final DocumentType type, final List<String> properties) {
    for (final ForeignKey key : declaredKeys(type))
      if (key.columns().size() == properties.size() && Set.copyOf(key.columns()).equals(Set.copyOf(properties)))
        return key;
    return null;
  }

  /**
   * The foreign keys that need the unique index, when no other index serves them. One that is dropped too, by this statement
   * ({@code leaving}) or an earlier one of the block, serves none.
   */
  private static List<Dependency> referring(final Database database, final DocumentType type, final TypeIndex dropped,
      final Collection<String> leaving) {
    final Set<String> columns = Set.copyOf(dropped.getPropertyNames());
    if (type.getAllIndexes(false).stream().anyMatch(
        index -> index != dropped && index.isUnique() && Set.copyOf(index.getPropertyNames()).equals(columns)
            && !DroppedIndexes.hides(index) && !leaving.contains(index.getName())))
      return List.of();
    final List<Dependency> found = new ArrayList<>();
    for (final DocumentType each : database.getSchema().getTypes())
      for (final ForeignKey key : declaredKeys(each))
        if (key.referencedType().equals(type.getName()) && Set.copyOf(key.referencedColumns()).equals(columns))
          found.add(new Dependency(each, key));
    return found;
  }

  // ------------------------------------------------------------------------------------------------ the schema

  /** What a statement dropped is gone at once, so none is dropped while a later statement can still fail the transaction. */
  private void requireNothingFollows() {
    if (followed)
      throw refused("DROP " + statement.kind() + " followed by other statements of the same batch or pipeline",
          "A rollback or a failure of a later statement would not bring back what it drops: send the DROP on its own, in autocommit");
  }

  static List<ForeignKey> declaredKeys(final DocumentType type) {
    final Object value = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    return value == null ? List.of() : ForeignKey.fromJson(value.toString());
  }

  /** Takes the keys out of the types that declare them. */
  private static void removeKeys(final List<Dependency> keys, final Deque<Runnable> undo) {
    final Map<DocumentType, Set<String>> byType = new LinkedHashMap<>();
    for (final Dependency each : keys)
      byType.computeIfAbsent(each.declaring(), type -> new LinkedHashSet<>()).add(each.key().name());
    byType.forEach((type, names) -> {
      final List<ForeignKey> left = declaredKeys(type).stream().filter(key -> !names.contains(key.name())).toList();
      setCustomValue(type, ForeignKey.CUSTOM_KEY, left.isEmpty() ? null : ForeignKey.toJson(left), undo);
      names.forEach(name -> {
        setCustomValue(type, Comments.constraintKey(name), null, undo);
        forgetBelow(type, name, undo);
      });
    });
  }

  // a table below keeps its own comment on a constraint that it had from the type (fork issue #994)
  private static void forgetBelow(final DocumentType type, final String constraint, final Deque<Runnable> undo) {
    for (final DocumentType below : type.getSubTypes()) {
      if (!AlterTablePlan.constraintNames(below).contains(constraint))
        setCustomValue(below, Comments.constraintKey(constraint), null, undo);
      forgetBelow(below, constraint, undo);
    }
  }

  private static void setCustomValue(final DocumentType type, final String key, final Object value, final Deque<Runnable> undo) {
    final Object before = type.getCustomValue(key);
    if (before == null && value == null)
      return;
    type.setCustomValue(key, value);
    undo.push(() -> {
      if (type.getSchema().existsType(type.getName()))
        type.setCustomValue(key, before);
    });
  }

  // ------------------------------------------------------------------------------------------------ names and errors

  private void requireSchema(final List<Name> name) {
    if (name.size() == 2) {
      final String schema = name.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw refused("DROP of an object of the schema " + schema, "Leave the statement out");
      catalog.requireSchema(CreateTablePlan.identifier(name.get(0)));
    } else if (name.size() > 2)
      throw refused("A name of three parts", "Write the name without a schema");
  }

  private String shownList(final Collection<String> tables) {
    return String.join(", ", tables.stream().map(table -> ReadPermission.shown(database, table)).toList());
  }

  private PostgreSQLEvaluationException keyIndex(final String name, final String table, final DocumentType type) {
    if (!ReadPermission.granted(database, type.getName()))
      throw new SecurityException("permission denied for index " + name);
    return new PostgreSQLEvaluationException("2BP01", "cannot drop index " + name + " because constraint " + name + " on table "
        + table + " requires it. Hint: drop the constraint, which removes its index: ALTER TABLE " + type.getName()
        + " DROP CONSTRAINT with the name that information_schema.table_constraints lists");
  }

  private static PostgreSQLEvaluationException missing(final String state, final String kind, final String name) {
    return new PostgreSQLEvaluationException(state, kind + " \"" + name + "\" does not exist");
  }

  private static PostgreSQLEvaluationException wrongKind(final String name, final String kind, final String hint) {
    return new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not " + kind + ". Hint: " + hint);
  }

  private static PostgreSQLEvaluationException dependent(final String table, final String detail, final String hint) {
    return new PostgreSQLEvaluationException("2BP01", (table == null ? "cannot drop desired object(s)" : "cannot drop table "
        + table) + " because other objects depend on it: " + detail + ". Hint: " + hint);
  }

  private PostgreSQLFeatureNotSupportedException refused(final String what, final String hint) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language ("
        + statement.position() + ")", hint);
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}

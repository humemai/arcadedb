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
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Record;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.graph.Vertex;
import com.arcadedb.index.IndexInternal;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.schema.VertexType;
import com.arcadedb.serializer.json.JSONArray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

/**
 * A join table is a relationship as long as no table refers to it (fork issue #1138). The foreign key that first refers to an
 * empty one, which a schema script declares right after its {@code CREATE TABLE}, turns it into an ordinary table of nodes: the
 * link table is set aside and a vertex type is made under its name, with its columns, indexes, and the custom values that hold
 * its constraints and comments. The set aside one is dropped when the statement or the block succeeds, and gets its name back
 * otherwise, see {@link TablesSetAside}. A table with rows is left as it is.
 */
public final class JoinTableToNodes {
  /** The link table set aside, and the name it had. */
  public record Converted(String hidden, String name) {
  }

  /** Runs between the check that a link table is empty and its rename. */
  static volatile Runnable beforeRenameForTesting;

  private JoinTableToNodes() {
  }

  /** Turns into tables of nodes the empty join tables that the foreign keys of a {@code CREATE} or {@code ALTER TABLE} refer to. */
  public static List<Converted> convert(final Database database, final Statement statement, final List<String> notices) {
    final List<CreateTableStatement.Constraint> constraints = new ArrayList<>();
    if (statement instanceof CreateTableStatement create) {
      // IF NOT EXISTS of a table that is there declares nothing
      if (RelationalCatalog.of(database).findTable(CreateTablePlan.identifier(create.table().getLast())) != null)
        return List.of();
      create.columns().forEach(column -> constraints.addAll(column.constraints()));
      constraints.addAll(create.constraints());
    } else if (statement instanceof AlterTableStatement alter) {
      if (alter.skipped() || RelationalCatalog.of(database).findTable(CreateTablePlan.identifier(alter.table().getLast())) == null)
        return List.of();
      for (final AlterTableStatement.Action action : alter.actions())
        if (action instanceof AlterTableStatement.AddConstraint add)
          constraints.add(add.constraint());
        else if (action instanceof AlterTableStatement.AddColumn add
            // a column that is there is not added, nor is its foreign key
            && !(add.ifNotExists() && stays(database, alter, CreateTablePlan.identifier(add.column().name()))))
          constraints.addAll(add.column().constraints());
    }
    final List<Converted> converted = new ArrayList<>();
    try {
      for (final CreateTableStatement.Constraint constraint : constraints) {
        if (constraint.reference() == null)
          continue;
        final List<Name> referenced = constraint.reference().table();
        final Table table = RelationalCatalog.of(database).findTable(CreateTablePlan.identifier(referenced.getLast()));
        if (table == null || !(table.documentType() instanceof EdgeType type) || obstacle(database, type) != null)
          continue;
        final Converted made = convert(database, type, notices);
        if (made == null)
          continue;
        converted.add(made);
        notices.add("table \"" + made.name() + "\" is an ordinary table now, not a link table, because a foreign key refers to it:"
            + " openCypher sees its rows as nodes");
      }
    } catch (final RuntimeException e) {
      takeBack(database, converted);
      throw e;
    }
    return converted;
  }

  /** Whether the altered table has the column when its columns are added, which is after those it drops are gone. */
  private static boolean stays(final Database database, final AlterTableStatement alter, final Identifier column) {
    return RelationalCatalog.of(database).findTable(CreateTablePlan.identifier(alter.table().getLast())).findColumn(column) != null
        && alter.actions().stream().noneMatch(action -> action instanceof AlterTableStatement.DropColumn drop
        && CreateTablePlan.identifier(drop.column()).equals(column));
  }

  /** Gives the link tables their names back, the last one first. */
  public static void takeBack(final Database database, final List<Converted> converted) {
    StatementGuard.unstopped(() -> converted.reversed().forEach(each -> takeBack(database, each)));
  }

  public static void takeBack(final Database database, final Converted converted) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(converted.hidden()))
      return;
    // no commit comes between the look and the drop: a table that another session has written by now stays
    final boolean written = ((DatabaseInternal) database).executeInWriteLock(() -> {
      // only the table made here: one that another session gave the name stays, and putting the link table back fails
      if (schema.existsType(converted.name())
          && converted.hidden().equals(schema.getType(converted.name()).getCustomValue(TablesSetAside.MADE_FROM_KEY))) {
        if (database.countType(converted.name(), true) > 0)
          return true;
        schema.dropType(converted.name());
      }
      TablesSetAside.putBack(database, converted.hidden(), converted.name());
      return false;
    });
    if (written) {
      LogManager.instance().log(JoinTableToNodes.class, Level.WARNING,
          "The table %s stays an ordinary table, because it has rows of another session", null, converted.name());
      TablesSetAside.drop(database, converted.hidden());
    }
  }

  /** Why the link table cannot become a table of nodes, {@code null} when it can. */
  static String obstacle(final Database database, final EdgeType type) {
    if (type.getCustomValue(EdgeEndpoints.END_COLUMNS_KEY) == null || TableDefinition.of(type) == null
        || !type.getSuperTypes().isEmpty() || !type.getSubTypes().isEmpty())
      return "CREATE TABLE did not make it as it is";
    final String rows = rows(database, type);
    if (rows != null)
      return rows;
    final Schema schema = database.getSchema();
    if (schema.getTriggersForType(type.getName()).length > 0 || Arrays.stream(schema.getMaterializedViews())
        .anyMatch(view -> view.getSourceTypeNames().contains(type.getName())))
      return "a trigger or a materialized view is on it: drop that and create it again afterwards";
    if (EdgeEndpoints.declaredColumn(type, true) == null || EdgeEndpoints.declaredColumn(type, false) == null)
      return "a key column of it refers to a record id, which only a link table can hold";
    for (final DocumentType each : database.getSchema().getTypes())
      if (AlterTablePlan.foreignKeys(each).stream().anyMatch(key -> key.referencedType().equals(type.getName())))
        return "another table refers to it already";
    for (final TypeIndex index : type.getAllIndexes(false))
      if (index.getType() != Schema.INDEX_TYPE.LSM_TREE && index.getType() != Schema.INDEX_TYPE.HASH
          || ((IndexInternal) index.getIndexesOnBuckets()[0]).getCondition() != null
          || !index.getName().equals(type.getName() + "[" + String.join(",", index.getPropertyNames()) + "]"))
        return "it has the index " + index.getName() + ", which cannot be moved: drop it and create it again afterwards";
    return null;
  }

  /** Why the link table is not known to be empty, {@code null} when it is. */
  private static String rows(final Database database, final EdgeType type) {
    if (database.countType(type.getName(), false) > 0)
      return "it has rows: delete them, declare the foreign key, and insert them again";
    // a lightweight edge of the Java API is no record that the count sees, and starts at a vertex of any table
    for (final DocumentType each : database.getSchema().getTypes())
      if (each instanceof VertexType)
        try {
          for (final Iterator<Record> ends = database.iterateType(each.getName(), false); ends.hasNext(); )
            if (ends.next().asVertex().countEdges(Vertex.DIRECTION.OUT, type.getName()) > 0)
              return "it has rows: delete them, declare the foreign key, and insert them again";
        } catch (final SecurityException e) {
          // a role that may refer to the link table but not read every table of nodes
          return "that it is empty cannot be checked without read access to " + each.getName();
        }
    return null;
  }

  /**
   * What is committed to the link table, as {@link #rows} says it. A transaction that reads the same twice does not see what
   * another session committed since it first read, so a new one looks too.
   */
  private static String rowsByNow(final Database database, final EdgeType type) {
    final String own = rows(database, type);
    if (own != null || !database.isTransactionActive())
      return own;
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    try {
      return rows(database, type);
    } finally {
      database.rollback();
    }
  }

  /**
   * Waits for the commits under way, and refuses the later commit of every transaction that has begun by now and writes
   * records: it may have written the table whose name another one takes. The transactions of this thread go on, but for an outer
   * one that has writes, which the check of the emptiness did not see.
   */
  private static void refuseEarlierWriters(final Database database) {
    final DatabaseInternal internal = (DatabaseInternal) database;
    internal.executeInWriteLock(() -> {
      final long replacement = internal.getTransactionManager().countTypeReplacement();
      final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
      if (context != null)
        for (final TransactionContext transaction : context.transactions)
          if (transaction == context.getLastTransaction() || !transaction.writesBuckets())
            transaction.acceptTypeReplacement(replacement);
      return null;
    });
  }

  private static Converted convert(final Database database, final EdgeType type, final List<String> notices) {
    final String name = type.getName();
    final TableDefinition definition = TableDefinition.of(type);
    final String source = EdgeEndpoints.sourceColumn(type);
    final String target = EdgeEndpoints.targetColumn(type);
    final List<ForeignKey> keys = new ArrayList<>();
    keys.add(key(type, definition, source, true));
    keys.add(key(type, definition, target, false));

    // the keys that ALTER TABLE gave its other columns
    if (type.getCustomValue(ForeignKey.CUSTOM_KEY) instanceof Object declared)
      keys.addAll(ForeignKey.fromJson(declared.toString()));

    final Map<String, PropertySnapshot> properties = new LinkedHashMap<>();
    for (final Property property : type.getProperties())
      if (!Property.OUT_PROPERTY.equals(property.getName()) && !Property.IN_PROPERTY.equals(property.getName()))
        properties.put(property.getName(), PropertySnapshot.of(property));
    properties.put(source, endProperty(database, keys.get(0), definition));
    properties.put(target, endProperty(database, keys.get(1), definition));

    record Indexed(Schema.INDEX_TYPE kind, boolean unique, String[] columns) {
    }
    final List<Indexed> indexes = new ArrayList<>();
    for (final TypeIndex index : type.getAllIndexes(false))
      indexes.add(new Indexed(index.getType(), index.isUnique(), index.getPropertyNames().stream()
          .map(each -> Property.OUT_PROPERTY.equals(each) ? source : Property.IN_PROPERTY.equals(each) ? target : each)
          .toArray(String[]::new)));

    final Map<String, Object> custom = new LinkedHashMap<>();
    for (final String key : type.getCustomKeys())
      if (!EdgeEndpoints.isDeclaration(key) && !ForeignKey.CUSTOM_KEY.equals(key)) {
        Object value = type.getCustomValue(key);
        // the names that CREATE INDEX gave list the endpoints under the names of the engine
        if (DeclaredIndexes.CUSTOM_KEY.equals(key) && value instanceof String text)
          value = text.replace(quoted(Property.OUT_PROPERTY), quoted(source)).replace(quoted(Property.IN_PROPERTY), quoted(target));
        custom.put(key, value);
      }
    custom.put(TableDefinition.CUSTOM_KEY, new TableDefinition(definition.columns(), definition.textColumns(),
        definition.primaryKey(), definition.uniqueKeys(), definition.defaults(), Map.of(), definition.timestamptzColumns(),
        definition.identity(), definition.uuidColumns(), definition.jsonColumns()).toJson());

    final Runnable beforeRename = beforeRenameForTesting;
    if (beforeRename != null)
      beforeRename.run();

    final String hidden;
    try {
      hidden = TablesSetAside.setAsideToConvert(database, type);
    } catch (final RuntimeException e) {
      if (!database.getSchema().existsType(name))
        throw e;
      // per-type grants that would change with the name: it stays a link table
      notices.add("table \"" + name + "\" stays a link table, because it cannot be renamed: " + e.getMessage());
      return null;
    }
    final Converted converted = new Converted(hidden, name);
    boolean made = false;
    try {
      // The emptiness check and the rename are not one step against writes (fork issue #1149): from here on no transaction that
      // could have written the link table under its name commits, so a second look sees all that it will ever have
      refuseEarlierWriters(database);
      if (rowsByNow(database, type) != null) {
        TablesSetAside.putBack(database, hidden, name);
        made = true;
        return null;
      }
      final DocumentType vertex = database.getSchema().buildVertexType().withName(name).create();
      // first: a server that stops from here on finds which link table this one was made from
      vertex.setCustomValue(TablesSetAside.MADE_FROM_KEY, hidden);
      properties.forEach((column, property) -> property.create(vertex, column));
      custom.forEach(vertex::setCustomValue);
      // a key over the columns first, so that the index of a foreign key does not take its place
      indexes.sort((a, b) -> Boolean.compare(b.unique(), a.unique()));
      for (final Indexed index : indexes)
        if (index.kind() == Schema.INDEX_TYPE.LSM_TREE)
          CreateIndexPlan.treeIndex(database, name, index.unique(), index.columns());
        else
          database.getSchema().buildTypeIndex(name, index.columns()).withType(index.kind()).withUnique(index.unique()).create();
      final CreateTablePlan plan = new CreateTablePlan(database, RelationalCatalog.of(database), null);
      plan.createForeignKeys(vertex, keys);
      notices.addAll(plan.notices);
      made = true;
    } finally {
      if (!made)
        StatementGuard.unstopped(() -> takeBack(database, converted));
    }
    return converted;
  }

  /** The name as a JSON text. */
  private static String quoted(final String name) {
    final String list = new JSONArray().put(name).toString();
    return list.substring(1, list.length() - 1);
  }

  private static ForeignKey key(final EdgeType type, final TableDefinition definition, final String column, final boolean source) {
    final String onDelete = type.getCustomValue(source ? EdgeEndpoints.SOURCE_ON_DELETE_KEY : EdgeEndpoints.TARGET_ON_DELETE_KEY)
        instanceof Object rule ? rule.toString() : "CASCADE";
    final String onUpdate = type.getCustomValue(source ? EdgeEndpoints.SOURCE_ON_UPDATE_KEY : EdgeEndpoints.TARGET_ON_UPDATE_KEY)
        instanceof Object rule ? rule.toString() : "NO ACTION";
    return new ForeignKey(definition.foreignKeys().get(column), List.of(column),
        source ? EdgeEndpoints.sourceTable(type) : EdgeEndpoints.targetTable(type),
        List.of(EdgeEndpoints.declaredColumn(type, source)), action(onDelete), action(onUpdate),
        ForeignKey.Deferral.NOT_DEFERRABLE, ForeignKey.Relationship.NONE);
  }

  private static ForeignKey.Action action(final String rule) {
    return ForeignKey.Action.valueOf(rule.replace(' ', '_'));
  }

  /** The property of a column that was an end: what the key it refers to has, without that key's default and comment. */
  private static PropertySnapshot endProperty(final Database database, final ForeignKey key, final TableDefinition definition) {
    final PropertySnapshot referenced = PropertySnapshot.of(database.getSchema().getType(key.referencedType())
        .getPolymorphicProperty(key.referencedColumns().getFirst()));
    final Map<String, Object> custom = new LinkedHashMap<>(referenced.custom());
    custom.remove(Comments.KEY);
    custom.remove(Sequences.IDENTITY_NAME_KEY);
    // nor the sequence it owns, which a drop of this table would take with it
    custom.remove(Sequences.OWNED_KEY);
    // a text column takes any length of a varchar key
    final boolean text = definition.textColumns().contains(key.columns().getFirst());
    if (text)
      custom.remove(TypeModifier.CUSTOM_KEY);
    return new PropertySnapshot(referenced.type(), referenced.ofType(), true, true, false, false, false, referenced.compression(),
        null, property -> {
    }, referenced.min(), text ? null : referenced.max(), referenced.regexp(), custom);
  }
}

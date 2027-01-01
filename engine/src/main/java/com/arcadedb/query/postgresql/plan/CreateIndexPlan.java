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
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.CreateIndexStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.DroppedIndexes;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TypeLSMVectorIndexBuilder;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.function.Consumer;

/**
 * {@code CREATE INDEX} (fork issue #125). The default method and {@code btree} make the tree index of the engine, {@code hnsw} the
 * {@code LSM_VECTOR} index with the similarity of its operator class, {@code gin} over {@code jsonb} columns a name with no index
 * of the engine behind it (fork issue #411), and every other method is refused.
 * <ul>
 * <li>A vector index takes its dimensions from the column, which has to be declared {@code vector(n)}.</li>
 * <li>Of the parameters of pgvector, {@code ef_construction} is the beam width of the engine. {@code m} counts the neighbours of a
 * node on an upper layer, and twice as many on the base layer, while the degree of the engine is one number for every layer: the
 * engine's own rule for the same graph is {@code 2 * m}.</li>
 * <li>The engine reaches the edges of a vertex without an index, so an index on an end of an edge, or on a record id, only records
 * its name. An index over columns that have one records its name too: one index of the engine serves both.</li>
 * <li>{@code CONCURRENTLY}, {@code ASC} and {@code DESC}, a pattern operator class, and the condition of an index that is not
 * unique build the same tree index (fork issue #380): the engine keeps one order and indexes every row, which answers the same.
 * The condition is checked as PostgreSQL checks it, and kept with the name, for the catalog to show it.</li>
 * <li>A unique index with a condition is a partial index of the engine, whose key holds over the rows the condition is true of
 * (fork issue #978).</li>
 * </ul>
 * The checks follow PostgreSQL's SQLSTATEs; what PostgreSQL accepts and the engine cannot do is {@code 0A000} with its position.
 */
public final class CreateIndexPlan {
  /** The types a column of a tree index can be of. */
  private static final List<ColumnType> TREE_TYPES = List.of(ColumnType.BOOL, ColumnType.INT2, ColumnType.INT4, ColumnType.INT8,
      ColumnType.NUMERIC, ColumnType.FLOAT4, ColumnType.FLOAT8, ColumnType.TEXT, ColumnType.VARCHAR, ColumnType.DATE,
      ColumnType.TIMESTAMP, ColumnType.TIMESTAMPTZ, ColumnType.UUID, ColumnType.ENUM, ColumnType.TIME,
      ColumnType.BPCHAR);

  /** The operator classes of {@code gin} over {@code jsonb}; the first is the default one, which PostgreSQL does not write back. */
  private static final List<String> JSONB_OPERATOR_CLASSES = List.of("jsonb_ops", "jsonb_path_ops");

  /** The operator classes of {@code gin} that PostgreSQL has for other types than {@code jsonb}. */
  private static final List<String> OTHER_GIN_OPERATOR_CLASSES = List.of("array_ops", "tsvector_ops");

  /** The similarity of the engine behind each operator class of pgvector. */
  private static final Map<String, String> SIMILARITIES = Map.of("vector_l2_ops", "EUCLIDEAN", "vector_cosine_ops", "COSINE",
      "vector_ip_ops", "DOT_PRODUCT");

  /** The operator classes of a tree index over text that change only which queries it can serve, not its answers. */
  private static final List<String> PATTERN_OPERATOR_CLASSES = List.of("text_pattern_ops", "varchar_pattern_ops");

  /** pgvector's own defaults of {@code m} and {@code ef_construction}, which its check of the two uses. */
  private static final long DEFAULT_M               = 16;
  private static final long DEFAULT_EF_CONSTRUCTION = 64;

  private final Database             database;
  private final RelationalCatalog    catalog;
  private final CreateIndexStatement statement;

  /** What {@link #takeBack} undoes: the table, the name recorded on it, and the properties of the index of the engine built. */
  private DocumentType changed;
  private String       recorded;
  /** The comment of a dropped index of the same name, which comes back with that index. */
  private String       commentBefore;
  private String[]     built;
  private boolean      constraintBefore;
  private boolean      referenceBefore;
  /** The name in the engine of the partial index built, and its condition. */
  private String       builtPartial;
  private String       builtCondition;
  private List<String>  builtColumns;

  public CreateIndexPlan(final Database database, final RelationalCatalog catalog, final CreateIndexStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /** The table the statement changed; {@code null} before {@link #execute}, and when it changed nothing. */
  public DocumentType changed() {
    return changed;
  }

  /** A name for an existing index or a catalog-only index requires no physical cleanup. */
  public boolean builtIndex() {
    return built != null || builtPartial != null;
  }

  /** The old name can immediately be used again for another index, even on this same table. */
  public boolean rename(final String from, final String to) {
    if (!java.util.Objects.equals(recorded, from))
      return false;
    recorded = to;
    return true;
  }

  /** A second name for an existing key and a partial index do not supply a new referenced key. */
  public boolean builtUniqueKey(final List<String> order) {
    if (recorded == null || built == null || !statement.unique() || built.length != order.size())
      return false;
    // RENAME COLUMN rewrites the declaration. DROP COLUMN removes it.
    final DeclaredIndexes.Index index = DeclaredIndexes.of(changed).get(recorded);
    return index != null && index.columns().equals(order);
  }

  /**
   * Takes back what the statement made, when the transaction that ran it does not commit (fork issue #293): the name it recorded,
   * and the index it built. An index that holds a name which another statement recorded meanwhile stays, and a table that is not
   * there any more is left alone.
   */
  public void takeBack() {
    if (recorded == null)
      return;
    final String table = changed.getName();
    // no other schema change comes between the look and the drop
    database.executeInWriteLock(() -> {
      final Schema schema = database.getSchema();
      if (!schema.existsType(table) || schema.getType(table) != changed)
        return null;
      // A child table can survive rollback when another session has written to it. Its foreign key must
      // retain the supporting unique index and a visible declaration for as long as it remains in use.
      if (built != null && statement.unique() && !referenceBefore && neededByReference(schema, changed, built))
        return null;
      DeclaredIndexes.remove(changed, List.of(recorded));
      Comments.setIndex(changed, recorded, commentBefore);
      // a partial index stays while another name stands for its key and condition
      if (builtPartial != null && schema.existsIndex(builtPartial) && DeclaredIndexes.of(changed).values().stream()
          .noneMatch(index -> index.partial() && builtCondition.equals(index.predicate()) && index.columns().equals(builtColumns)))
        schema.dropIndex(builtPartial);
      if (built != null && DeclaredIndexes.of(changed).values().stream()
          .noneMatch(index -> index.engine() && !index.partial() && index.columns().equals(List.of(built)))) {
        final TypeIndex index = treeIndexOf(changed, built);
        if (!constraintBefore && backsConstraint(changed, built))
          return null;
        if (index != null)
          schema.dropIndex(index.getName());
      }
      return null;
    });
  }

  private static boolean backsConstraint(final DocumentType type, final String[] properties) {
    final TableDefinition definition = TableDefinition.of(type);
    return definition != null && (definition.primaryKey() != null && definition.primaryKey().columns().equals(List.of(properties))
        || definition.uniqueKeys().stream().anyMatch(key -> key.columns().equals(List.of(properties))));
  }

  /** A failed child cleanup may still need this unique index. An unrelated table can be retried independently. */
  public boolean maySupportReferenceFrom(final DocumentType child) {
    if (built == null || !statement.unique() || referenceBefore)
      return false;
    final String parent = changed.getName();
    return child instanceof EdgeType edge && (parent.equals(EdgeEndpoints.sourceTable(edge))
        || parent.equals(EdgeEndpoints.targetTable(edge)))
        || DropPlan.declaredKeys(child).stream().anyMatch(key -> parent.equals(key.referencedType()));
  }

  private static boolean neededByReference(final Schema schema, final DocumentType changed, final String[] built) {
    final String table = changed.getName();
    final Set<String> columns = Set.copyOf(List.of(built));
    final List<TypeIndex> alternatives = changed.getAllIndexes(false).stream()
        .filter(index -> (index.getType() == Schema.INDEX_TYPE.LSM_TREE || index.getType() == Schema.INDEX_TYPE.HASH)
            && index.isUnique() && !index.getPropertyNames().equals(List.of(built)) && Set.copyOf(index.getPropertyNames()).equals(columns))
        .toList();
    for (final DocumentType type : schema.getTypes()) {
      if (type instanceof EdgeType edge && built.length == 1
          && (table.equals(EdgeEndpoints.sourceTable(edge)) && built[0].equals(edge.getCustomValue(EdgeEndpoints.SOURCE_COLUMN_KEY))
          || table.equals(EdgeEndpoints.targetTable(edge)) && built[0].equals(edge.getCustomValue(EdgeEndpoints.TARGET_COLUMN_KEY))))
        return true;
      for (final var key : DropPlan.declaredKeys(type))
        if (key.referencedType().equals(table) && Set.copyOf(key.referencedColumns()).equals(columns)) {
          // An alternative must have a matching index on the referring side, just as in ForeignKeys.resolve.
          if (alternatives.stream().noneMatch(candidate -> type.getAllIndexes(false).stream()
              .anyMatch(index -> (index.getType() == Schema.INDEX_TYPE.LSM_TREE || index.getType() == Schema.INDEX_TYPE.HASH)
                  && index.getPropertyNames().equals(key.columnsInKeyOrder(candidate.getPropertyNames())))))
            return true;
        }
    }
    return false;
  }

  /**
   * Makes the index; the answer has no column and no row.
   *
   * @param scope checks the transaction before changing even just an index name.
   * @param permitted checks the table before a physical build. A second name for an existing index skips it.
   */
  public PostgreSQLResultSet execute(final Consumer<DocumentType> scope, final Consumer<DocumentType> permitted) {
    // asked before anything is looked up, as by AlterTablePlan: the answers below say which tables, columns, and indexes there
    // are, and IF NOT EXISTS would answer for a name that is taken (fork issue #357)
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final Table table = table();
    // a user who may not read the table is not told what is wrong with the index (fork issue #361)
    return ReadPermission.withoutDescribing(database, table.name(),
        statement.table().get(statement.table().size() - 1).value(), "",
        () -> create(table, scope, permitted));
  }

  private PostgreSQLResultSet create(final Table table, final Consumer<DocumentType> scope,
      final Consumer<DocumentType> permitted) {
    final String given = statement.name() == null ? null : statement.name().value();
    // A settled name needs no build, even while another index on the table is being built.
    if (database.getSchema().getTypeOrNull(table.name()) != table.documentType())
      throw new PostgreSQLEvaluationException("55P03", "the table changed during schema lookup");
    if (statement.ifNotExists() && skipExisting(given))
      return answer("CREATE INDEX " + given + ": the relation exists, nothing to do");
    return PostgreSQLQueryEngine.withIndexGuard(database, Map.of(table.name(), table.documentType()),
        () -> build(table, scope, permitted, given));
  }

  private boolean skipExisting(final String given) {
    // a dropped type does not hold the name of an index: PostgreSQL gives no row type to an index
    if (given != null && PostgreSQLQueryEngine.isRelationNameHeld(database, given))
      throw PostgreSQLEvaluationException.heldName(given);
    if (given != null && AlterTablePlan.relationThere(database, given)) {
      if (statement.ifNotExists()) {
        // The name may belong to another table. A pending declaration cannot satisfy this migration.
        for (final DocumentType owner : database.getSchema().getTypes())
          if (!TablesSetAside.isSetAside(owner.getName()) && DeclaredIndexes.of(owner).containsKey(given))
            PostgreSQLQueryEngine.requireSettledIndex(database, owner, given);
        return true;
      }
      throw PostgreSQLEvaluationException.duplicateRelation(
          AlterTablePlan.holderOf(database, given), given);
    }
    return false;
  }

  private PostgreSQLResultSet build(final Table table, final Consumer<DocumentType> scope,
      final Consumer<DocumentType> permitted, final String given) {
    PostgreSQLQueryEngine.requireSettledIndexes(database, table.documentType());
    // The name can have been taken since the lookup before the guard.
    if (skipExisting(given))
      return answer("CREATE INDEX " + given + ": the relation exists, nothing to do");
    final String method = statement.method() == null ? "btree" : statement.method().value();
    final boolean vector = "hnsw".equals(method);
    final boolean gin = DeclaredIndexes.Index.GIN.equals(method);
    if (!vector && !gin && !"btree".equals(method))
      throw unsupported("The index method " + method, statement.method().position());
    if (gin && statement.unique())
      throw new PostgreSQLEvaluationException("0A000", "access method \"gin\" does not support unique indexes");

    final List<Column> columns = new ArrayList<>();
    final List<String> names = new ArrayList<>();
    for (final CreateIndexStatement.Element element : statement.elements()) {
      final Column column = table.findColumn(identifier(element.column()));
      if (column == null)
        throw new PostgreSQLEvaluationException("42703", "column \"" + element.column().value() + "\" does not exist");
      UndeclaredColumns.requireDeclared(table, column);
      if (names.contains(column.name()))
        throw unsupported("An index that names a column twice", element.position());
      if (element.collation() != null && column.type() != ColumnType.TEXT && column.type() != ColumnType.VARCHAR
          && column.type() != ColumnType.BPCHAR && column.type() != ColumnType.TEXT_ARRAY)
        throw new PostgreSQLEvaluationException("42804",
            "collations are not supported by type " + PgType.of(column.type()).displayName());
      columns.add(column);
      names.add(column.name());
    }
    // the columns of INCLUDE only let PostgreSQL answer from the index, so they have to be there and are not kept
    if ((vector || gin) && !statement.included().isEmpty())
      throw new PostgreSQLEvaluationException("0A000", "access method \"" + method + "\" does not support included columns");
    for (final Name column : statement.included())
      if (table.findColumn(identifier(column)) == null)
        throw new PostgreSQLEvaluationException("42703", "column \"" + column.value() + "\" does not exist");
    if (vector || gin)
      for (final CreateIndexStatement.Element element : statement.elements())
        if (element.order() != CreateIndexStatement.Order.DEFAULT)
          throw new PostgreSQLEvaluationException("0A000", "access method \"" + method + "\" does not support ASC/DESC options");
    if (statement.predicate() != null) {
      if (vector)
        throw unsupported("A WHERE clause of an hnsw index", statement.predicate().position());
      CheckExpression.checkIndexCondition(table.name(), statement.predicate(),
          column -> table.findColumn(new Identifier(column, true)), database.getSchema());
    }

    final DocumentType type = table.documentType();
    scope.accept(type);
    // it would take up the index that the commit of this block is to drop
    final List<String> indexed = gin ? List.of() : columns.stream().map(Column::property).toList();
    if (DroppedIndexes.isPending(type, index -> index.getPropertyNames().equals(indexed)))
      throw new PostgreSQLFeatureNotSupportedException("CREATE INDEX over the columns of an index that this transaction block dropped"
          + " is not supported by the postgresql language (" + statement.position() + ")", "COMMIT the DROP INDEX first");
    final boolean engine = vector ? vectorIndex(table, columns.get(0), permitted)
        : gin ? ginIndex(columns) : treeIndex(table, columns, permitted);
    final String name = given != null ? given : freeName(table.name(), names);
    PostgreSQLQueryEngine.holdPendingIndex(database, type, name);
    commentBefore = Comments.ofIndex(type, name);
    Comments.setIndex(type, name, null);
    DeclaredIndexes.add(type, name,
        new DeclaredIndexes.Index(engine ? columns.stream().map(Column::property).toList() : names, statement.unique(), engine,
            vector ? null : options(), statement.predicateText() == null ? null
                : CheckExpression.withWordsFixed(statement.predicateText(), column -> table.findColumn(new Identifier(column, true)),
                database.getSchema()),
            gin ? DeclaredIndexes.Index.GIN : null));
    changed = type;
    recorded = name;
    return answer("CREATE INDEX " + name + " ON " + table.name());
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }

  // ------------------------------------------------------------------------------------------------ the table and the names

  private static Identifier identifier(final Name name) {
    return new Identifier(name.value(), name.quoted());
  }

  private Table table() {
    final List<Name> name = statement.table();
    if (name.size() == 2) {
      final String schema = name.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw unsupported("An index on a table of the schema " + schema, statement.position());
      catalog.requireSchema(identifier(name.get(0)));
    }
    Views.requireNotView(database, name.get(name.size() - 1).value(), "CREATE INDEX");
    return catalog.table(identifier(name.get(name.size() - 1)));
  }

  /** The name PostgreSQL gives an index that has none: the table, the columns and {@code idx}, with a number when it is taken. */
  private String freeName(final String table, final List<String> columns) {
    final String base = table + "_" + String.join("_", columns) + "_idx";
    String name = base;
    for (int next = 1; AlterTablePlan.relationNamed(database, name); next++)
      name = base + next;
    return name;
  }

  /** What follows each column of a tree index, as PostgreSQL writes it back: the operator class, then {@code DESC}. */
  private List<String> options() {
    final List<String> options = new ArrayList<>();
    for (final CreateIndexStatement.Element element : statement.elements()) {
      final List<String> words = new ArrayList<>(2);
      // the default operator class of gin over jsonb is not written back, as in PostgreSQL
      if (element.operatorClass() != null && !JSONB_OPERATOR_CLASSES.get(0).equals(element.operatorClass().value()))
        words.add(element.operatorClass().value());
      if (element.order() == CreateIndexStatement.Order.DESC)
        words.add("DESC");
      options.add(String.join(" ", words));
    }
    return options;
  }

  // ------------------------------------------------------------------------------------------------ the gin index

  /**
   * A {@code gin} index over {@code jsonb} columns (fork issue #411): the engine builds nothing, so every query answers the same and
   * one on the column scans. Over a column of another type PostgreSQL's errors; over an array, which PostgreSQL indexes with
   * {@code array_ops}, {@code 0A000}.
   *
   * @return false: no index of the engine stands behind the name
   */
  private boolean ginIndex(final List<Column> columns) {
    for (int i = 0; i < columns.size(); i++) {
      final CreateIndexStatement.Element element = statement.elements().get(i);
      final ColumnType type = columns.get(i).type();
      final Name operatorClass = element.operatorClass();
      if (operatorClass != null && !JSONB_OPERATOR_CLASSES.contains(operatorClass.value())
          && !OTHER_GIN_OPERATOR_CLASSES.contains(operatorClass.value()))
        throw new PostgreSQLEvaluationException("42704",
            "operator class \"" + operatorClass.value() + "\" does not exist for access method \"gin\"");
      if (type == ColumnType.JSONB && (operatorClass == null || JSONB_OPERATOR_CLASSES.contains(operatorClass.value())))
        continue;
      if (operatorClass != null)
        throw new PostgreSQLEvaluationException("42804",
            "operator class \"" + operatorClass.value() + "\" does not accept data type " + PgType.of(type).displayName());
      if (type.isArray())
        throw unsupported("A gin index over a column of type " + type, element.position());
      throw new PostgreSQLEvaluationException("42704",
          "data type " + PgType.of(type).displayName() + " has no default operator class for access method \"gin\"");
    }
    return false;
  }

  // ------------------------------------------------------------------------------------------------ the tree index

  /** @return whether an index of the engine stands behind the statement */
  private boolean treeIndex(final Table table, final List<Column> columns, final Consumer<DocumentType> permitted) {
    // the name of a partial index of the engine, which holds the rows of the condition only (fork issue #978)
    final boolean partial = statement.unique() && statement.predicate() != null;
    for (int i = 0; i < columns.size(); i++) {
      final Name operatorClass = statement.elements().get(i).operatorClass();
      if (operatorClass == null)
        continue;
      if (!PATTERN_OPERATOR_CLASSES.contains(operatorClass.value()))
        throw unsupported("An operator class of a tree index other than text_pattern_ops and varchar_pattern_ops",
            operatorClass.position());
      final ColumnType type = columns.get(i).type();
      if (type != ColumnType.TEXT && type != ColumnType.VARCHAR)
        throw new PostgreSQLEvaluationException("42804", "operator class \"" + operatorClass.value()
            + "\" does not accept data type " + PgType.of(type).displayName());
    }

    final DocumentType type = table.documentType();
    if (columns.stream().anyMatch(Column::isSynthetic)) {
      // a record id is unique by itself, and the two ends of a unique edge type are unique together
      final boolean uniqueAlready = columns.size() == 1 && columns.get(0).kind() == Column.Kind.IDENTITY
          || columns.size() == 2 && columns.get(0).kind() == Column.Kind.SOURCE && columns.get(1).kind() == Column.Kind.TARGET
          && type instanceof EdgeType edge && edge.isUnique();
      if (partial)
        throw new PostgreSQLFeatureNotSupportedException("A unique index with a WHERE clause over an end of an edge or a record id is not"
            + " supported by the postgresql language (" + statement.position() + ")", "Index columns of the table");
      if (statement.unique() && !uniqueAlready)
        throw unsupported("A unique index over an end of an edge or a record id that is not unique already", statement.position());
      return false;
    }

    for (int i = 0; i < columns.size(); i++)
      // json has no operator class of btree in PostgreSQL either (fork issue #388)
      if (columns.get(i).type() == ColumnType.JSON)
        throw new PostgreSQLEvaluationException("42704", "data type json has no default operator class for access method \"btree\"");
    for (int i = 0; i < columns.size(); i++)
      if (!TREE_TYPES.contains(columns.get(i).type()))
        throw unsupported("An index over a column of type " + columns.get(i).type(), statement.elements().get(i).position());
    final String[] properties = columns.stream().map(Column::property).toArray(String[]::new);

    if (partial)
      return partialIndex(type, table, properties, permitted);

    final TypeIndex existing = treeIndexOf(type, properties);
    if (existing != null) {
      if (statement.unique() && !existing.isUnique())
        throw unsupported("A unique index over columns that have an index that is not unique", statement.position());
      return true;
    }
    permitted.accept(type);
    if (database.isTransactionActive()) {
      // A raw SQL DROP INDEX can leave a key without its physical index. Rolling back a repair
      // must restore that exact state so the same migration can be retried.
      constraintBefore = backsConstraint(type, properties);
      referenceBefore = statement.unique() && neededByReference(database.getSchema(), type, properties);
    }
    try {
      treeIndex(database, type.getName(), statement.unique(), properties);
    } catch (final RuntimeException e) {
      // an index that could not be built over the rows is not left behind
      final TypeIndex left = treeIndexOf(type, properties);
      if (left != null)
        StatementGuard.unstopped(() -> database.getSchema().dropIndex(left.getName()));
      throw duplicatedOr(table, e);
    }
    built = properties;
    return true;
  }

  /** The unique index that holds the key among the rows of the condition only; one with the same key and condition serves. */
  private boolean partialIndex(final DocumentType type, final Table table, final String[] properties,
      final Consumer<DocumentType> permitted) {
    final String written = statement.predicateText();
    // every language asks the condition of a record, so it can read nothing but the columns of the record
    try {
      CheckExpression.of(type, type, written);
    } catch (final RuntimeException e) {
      throw new PostgreSQLFeatureNotSupportedException("A unique index with a WHERE clause that needs more than the columns of a row is"
          + " not supported by the postgresql language (" + statement.predicate().position() + ")",
          "Write the condition over the columns of the table alone");
    }
    if (CheckExpression.readsATextAsATime(written, CheckExpression.declared(type, type), database.getSchema()))
      throw new PostgreSQLEvaluationException("42P17", "functions in index predicate must be marked IMMUTABLE");
    // 'today' is the day of this statement, as PostgreSQL has it, and not of each write
    final String condition = CheckExpression.withWordsFixed(written, CheckExpression.declared(type, type), database.getSchema());
    if (DeclaredIndexes.partialIndexOf(type, List.of(properties), condition) != null)
      return true;
    permitted.accept(type);
    // the condition is kept with the index as it is written, and would not follow a rename of the table
    if (CheckExpression.qualifies(condition))
      throw new PostgreSQLFeatureNotSupportedException("A table written before a column in the WHERE clause of a unique index is"
          + " not supported by the postgresql language (" + statement.predicate().position() + ")", "Write the column alone");
    ((DatabaseInternal) database).getWrappedDatabaseInstance().checkPartialIndexCanBePublished();
    // a name of the engine is one for the whole database, and stays when ALTER INDEX renames the one that is shown
    final String given = statement.name() != null ? statement.name().value() : type.getName() + "_partial";
    String engineName = given;
    for (int next = 1;;) {
      while (database.getSchema().existsIndex(engineName))
        engineName = given + "_" + next++;
      try {
        database.getSchema().buildTypeIndex(type.getName(), properties)
            .withNullsDistinct(properties.length > 1 && ((DatabaseInternal) database).getWrappedDatabaseInstance().canPublishIndexRules())
            .withCondition(condition).withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(true).withIndexName(engineName)
            .withCallback(StatementGuard.current().perRecord()).create();
        break;
      } catch (final RuntimeException e) {
        // another statement took the name between the look and the build: that index is its own, and may serve this one too
        if (nameTaken(e, engineName)) {
          if (DeclaredIndexes.partialIndexOf(type, List.of(properties), condition) != null)
            return true;
          continue;
        }
        // an index that could not be built over the rows is not left behind
        final String left = engineName;
        if (database.getSchema().existsIndex(left))
          StatementGuard.unstopped(() -> database.getSchema().dropIndex(left));
        throw duplicatedOr(table, e);
      }
    }
    builtPartial = engineName;
    builtColumns = List.of(properties);
    builtCondition = condition;
    return true;
  }

  /** Whether the build was refused because an index of the name is there. */
  private static boolean nameTaken(final RuntimeException failure, final String name) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause())
      if (cause instanceof AlreadyExistsException && cause.getMessage().contains("'" + name + "' because it already exists"))
        return true;
    return false;
  }

  /** The error of a build: {@code 23505} when the rows hold a key twice. */
  private static RuntimeException duplicatedOr(final Table table, final RuntimeException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause())
      if (cause instanceof DuplicatedKeyException)
        return new PostgreSQLEvaluationException("23505",
            "could not create unique index: the table " + table.name() + " holds a key more than once", failure);
    return failure;
  }

  /** Makes the index, which stops with the statement: whoever calls it drops what is left of one that fails. */
  static void treeIndex(final Database database, final String typeName, final boolean unique, final String[] properties) {
    // two NULLs are never equal, as in PostgreSQL (fork issue #982); a key of one column holds that in any index
    database.getSchema().buildTypeIndex(typeName, properties)
        .withNullsDistinct(unique && properties.length > 1
            && ((DatabaseInternal) database).getWrappedDatabaseInstance().canPublishIndexRules())
        .withType(Schema.INDEX_TYPE.LSM_TREE).withUnique(unique).withCallback(StatementGuard.current().perRecord()).create();
  }

  /** The index over the values of the properties, or {@code null}: a {@code FULL_TEXT} one holds words, and the two stand side by side. */
  static TypeIndex treeIndexOf(final DocumentType type, final String[] properties) {
    final TypeIndex own = type.getIndexByProperties(List.of(properties));
    if (own != null && own.getType() != Schema.INDEX_TYPE.FULL_TEXT)
      return own;
    // a FULL_TEXT index of a subtype does not hide the index over the values that the subtype inherits
    for (final DocumentType parent : type.getSuperTypes()) {
      final TypeIndex inherited = treeIndexOf(parent, properties);
      if (inherited != null)
        return inherited;
    }
    return null;
  }

  // ------------------------------------------------------------------------------------------------ the vector index

  private boolean vectorIndex(final Table table, final Column column, final Consumer<DocumentType> permitted) {
    final CreateIndexStatement.Element element = statement.elements().get(0);
    if (statement.unique())
      throw unsupported("A unique hnsw index", statement.position());
    if (statement.elements().size() != 1)
      throw unsupported("An hnsw index over several columns", statement.position());
    if (column.type() != ColumnType.VECTOR)
      throw unsupported("An hnsw index over a column that is not a vector", element.position());
    if (element.operatorClass() == null)
      throw new PostgreSQLEvaluationException("42704", "data type vector has no default operator class for access method"
          + " \"hnsw\". Hint: write vector_l2_ops, vector_cosine_ops or vector_ip_ops after the column");
    final String similarity = SIMILARITIES.get(element.operatorClass().value());
    if (similarity == null)
      throw unsupported("The operator class " + element.operatorClass().value(), element.operatorClass().position());

    final Map<String, Long> parameters = parameters();
    final DocumentType type = table.documentType();
    final Property property = type.getPolymorphicPropertyIfExists(column.property());
    if (property == null || property.getMin() == null || !property.getMin().equals(property.getMax()))
      throw unsupported("An hnsw index over a column without a number of dimensions (declare it vector(n) in CREATE TABLE)",
          element.position());
    final int dimensions = Integer.parseInt(property.getMin());

    if (type.getPolymorphicIndexByProperties(column.property()) != null)
      // the engine keeps one index over a property, and nothing here could say that it is the one this statement asks for
      throw unsupported("A second index over the column " + column.name(), element.position());

    permitted.accept(type);
    database.transaction(() -> {
      final TypeLSMVectorIndexBuilder builder = database.getSchema()
          .buildTypeIndex(type.getName(), new String[] { column.property() }).withLSMVectorType().withDimensions(dimensions)
          .withSimilarity(similarity);
      if (parameters.containsKey("m"))
        builder.withMaxConnections((int) (2 * parameters.get("m")));
      if (parameters.containsKey("ef_construction"))
        builder.withBeamWidth(parameters.get("ef_construction").intValue());
      builder.withCallback(StatementGuard.current().perRecord());
      builder.create();
    });
    built = new String[] { column.property() };
    return true;
  }

  /** The parameters of an hnsw index that mean something to the engine, with pgvector's ranges. */
  private Map<String, Long> parameters() {
    final Map<String, Long> parameters = new LinkedHashMap<>();
    for (final CreateIndexStatement.Parameter parameter : statement.parameters()) {
      final String name = parameter.name().value();
      final long least;
      final long most;
      switch (name) {
      case "m" -> {
        least = 2;
        most = 100;
      }
      case "ef_construction" -> {
        least = 4;
        most = 1000;
      }
      default -> throw unsupported("The index parameter " + name, parameter.position());
      }
      if (parameters.put(name, parameter.value()) != null)
        throw new PostgreSQLEvaluationException("22023", "parameter \"" + name + "\" specified more than once");
      if (parameter.value() < least || parameter.value() > most)
        throw new PostgreSQLEvaluationException("22023",
            "value " + parameter.value() + " out of bounds for option \"" + name + "\"");
    }
    if (parameters.getOrDefault("ef_construction", DEFAULT_EF_CONSTRUCTION) < 2 * parameters.getOrDefault("m", DEFAULT_M))
      throw new PostgreSQLEvaluationException("22023", "ef_construction must be greater than or equal to 2 * m");
    return parameters;
  }

  private static PostgreSQLFeatureNotSupportedException unsupported(final String what, final SourcePosition position) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language (" + position + ")");
  }
}

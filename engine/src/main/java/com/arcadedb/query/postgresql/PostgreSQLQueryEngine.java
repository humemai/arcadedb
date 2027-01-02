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
package com.arcadedb.query.postgresql;

import com.arcadedb.index.Index;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.database.ProtocolContext;
import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.ForeignKeyRelationships;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.database.async.DatabaseAsyncExecutorImpl;
import com.arcadedb.exception.CauseChain;
import com.arcadedb.exception.CommandParsingException;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.exception.LockTimeoutException;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.exception.TransactionCommittedRemotelyException;
import com.arcadedb.exception.TransactionException;
import com.arcadedb.exception.TransactionOutcomeUnknownException;
import com.arcadedb.exception.WALVersionGapException;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.OperationType;
import com.arcadedb.query.QueryEngine;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.CreateExtensionStatement;
import com.arcadedb.query.postgresql.ast.CreateIndexStatement;
import com.arcadedb.query.postgresql.ast.AlterTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateTableAsStatement;
import com.arcadedb.query.postgresql.ast.AlterOwnerStatement;
import com.arcadedb.query.postgresql.ast.AlterRenameStatement;
import com.arcadedb.query.postgresql.ast.AlterSequenceStatement;
import com.arcadedb.query.postgresql.ast.CreateSequenceStatement;
import com.arcadedb.query.postgresql.ast.CreateViewStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.DeleteStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.LockingSelectStatement;
import com.arcadedb.query.postgresql.ast.MaintenanceStatement;
import com.arcadedb.query.postgresql.ast.CloseStatement;
import com.arcadedb.query.postgresql.ast.CommentStatement;
import com.arcadedb.query.postgresql.ast.DiscardSequencesStatement;
import com.arcadedb.query.postgresql.ast.DeclareStatement;
import com.arcadedb.query.postgresql.ast.FetchStatement;
import com.arcadedb.query.postgresql.ast.TruncateStatement;
import com.arcadedb.query.postgresql.ast.EmptyStatement;
import com.arcadedb.query.postgresql.ast.ExplainStatement;
import com.arcadedb.query.postgresql.ast.ExplainWriteStatement;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.MergeStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TransactionStatement;
import com.arcadedb.query.postgresql.plan.JoinTableToNodes;
import com.arcadedb.query.postgresql.plan.SetConstraintsPlan;
import com.arcadedb.query.postgresql.ast.SetConstraintsStatement;
import com.arcadedb.query.postgresql.ast.UpdateStatement;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.WithWriteStatement;
import com.arcadedb.query.postgresql.ast.WriteStatement;
import com.arcadedb.query.postgresql.catalog.DroppedIndexes;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.query.postgresql.eval.ReadTwice;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TransactionClock;
import com.arcadedb.query.postgresql.parser.StatementHints;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.ConstraintNames;
import com.arcadedb.query.postgresql.plan.CommentPlan;
import com.arcadedb.query.postgresql.plan.CreateIndexPlan;
import com.arcadedb.query.postgresql.plan.CreateViewPlan;
import com.arcadedb.query.postgresql.plan.SequencePlan;
import com.arcadedb.query.postgresql.plan.EnumTypePlan;
import com.arcadedb.query.postgresql.plan.AlterOwnerPlan;
import com.arcadedb.query.postgresql.plan.AlterRenamePlan;
import com.arcadedb.query.postgresql.plan.AlterTablePlan;
import com.arcadedb.query.postgresql.plan.CreateTableAsPlan;
import com.arcadedb.query.postgresql.plan.CreateTablePlan;
import com.arcadedb.query.postgresql.plan.DropPlan;
import com.arcadedb.query.postgresql.plan.MaintenancePlan;
import com.arcadedb.query.postgresql.plan.TruncatePlan;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.postgresql.plan.QueryPlan;
import com.arcadedb.query.postgresql.plan.ReadPermission;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.postgresql.plan.TableScans;
import com.arcadedb.query.postgresql.plan.WriteErrors;
import com.arcadedb.query.postgresql.plan.WritePlanner;
import com.arcadedb.query.postgresql.plan.join.JoinWarnings;
import com.arcadedb.query.sql.executor.DDLExecutionPlan;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.utility.CollectionUtils;
import com.arcadedb.utility.RWLockContext;
import com.arcadedb.utility.IntHashSet;

import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

/**
 * The {@code postgresql} query language: PostgreSQL-style SQL over a relational view of the schema, next to {@code sql} and
 * {@code opencypher} and with no effect on either. It reads, and its parser reads the writes ({@code INSERT}, {@code UPDATE},
 * {@code DELETE}) and the transaction statements too. {@code INSERT}, {@code UPDATE} and {@code DELETE} run on document, vertex and
 * edge tables ({@link WritePlanner}, fork issue #29), {@code BEGIN}, {@code COMMIT} and {@code ROLLBACK} are the transaction of
 * the database, {@code CREATE TABLE} makes a vertex or an edge type ({@link CreateTablePlan}, fork issue #118), and
 * {@code CREATE INDEX} a tree or a vector index ({@link CreateIndexPlan}, fork issue #125). A statement goes through three steps:
 * <ol>
 * <li>the parser ({@link StatementParser}): text that is not PostgreSQL syntax is refused with SQLSTATE {@code 42601},
 * PostgreSQL syntax outside the subset ({@code WITH RECURSIVE}, a {@code NATURAL} join, other DDL) with {@code 0A000};</li>
 * <li>the planner ({@link SelectPlanner}): names are bound through the {@link com.arcadedb.query.postgresql.catalog.RelationalCatalog}
 * ({@code 42703}, {@code 42P01}, {@code 42702}), every expression is typed by the evaluator with PostgreSQL's rules
 * ({@code 42883}, {@code 42804}, {@code 22P02}) and the access path of the table is chosen;</li>
 * <li>the execution of the plan ({@link QueryPlan#execute}): the answer is a {@link PostgreSQLResultSet}, whose columns carry
 * the PostgreSQL names and type names, and whose execution plan says how the table was read.</li>
 * </ol>
 * Parameters are {@code $1}, {@code $2} and so on: {@code db.query("postgresql", sql, a, b)} binds {@code $1} to {@code a}; a map
 * binds the keys {@code "1"} or {@code "$1"}. {@code EXPLAIN SELECT ...} answers the plan as rows of one column
 * {@code QUERY PLAN} and reads nothing.
 */
public class PostgreSQLQueryEngine implements QueryEngine {
  public static final String ENGINE_NAME = "postgresql";

  /** The name PostgreSQL gives the column of a select list item that has no name, as in {@code SELECT 1}. */
  static final String UNNAMED_COLUMN = "?column?";

  /** The column of an {@code EXPLAIN}, as PostgreSQL names it. */
  static final String PLAN_COLUMN = "QUERY PLAN";

  /** The analysis of a {@code SELECT} and of an {@code EXPLAIN}: a read, never schema, never a write. */
  private static final AnalyzedQuery READ = new Analysis(true, false, CollectionUtils.singletonSet(OperationType.READ));

  /** {@code TRUNCATE}. */
  private static final AnalyzedQuery DELETE = new Analysis(false, false, CollectionUtils.singletonSet(OperationType.DELETE));

  private static final Set<OperationType> UPDATE_ONLY = CollectionUtils.singletonSet(OperationType.UPDATE);

  /** {@code BEGIN}, {@code COMMIT} and {@code ROLLBACK} read and write nothing themselves: a request about the transaction. */
  private static final AnalyzedQuery TRANSACTION = new Analysis(false, true, CollectionUtils.singletonSet(OperationType.READ));

  /**
   * {@code CREATE TABLE} and {@code CREATE INDEX} change the schema: the servers run them on the leader and ask for the permission
   * to change it.
   */
  private static final AnalyzedQuery SCHEMA_CHANGE = new Analysis(false, false, CollectionUtils.singletonSet(OperationType.SCHEMA));

  private record Analysis(boolean idempotent, boolean transactionControl, Set<OperationType> operations) implements AnalyzedQuery {
    @Override
    public boolean isIdempotent() {
      return idempotent;
    }

    @Override
    public boolean isDDL() {
      return operations.contains(OperationType.SCHEMA);
    }

    @Override
    public boolean isTransactionControl() {
      return transactionControl;
    }

    @Override
    public Set<OperationType> getOperationTypes() {
      return operations;
    }
  }

  public static class PostgreSQLQueryEngineFactory implements QueryEngineFactory {
    @Override
    public String getLanguage() {
      return ENGINE_NAME;
    }

    @Override
    public QueryEngine getInstance(final DatabaseInternal database) {
      return new PostgreSQLQueryEngine(database);
    }
  }

  private final DatabaseInternal database;
  private final StatementCache   statements;
  private final AtomicLong       parallelScans = new AtomicLong();
  private final AtomicLong       groupedScans = new AtomicLong();

  protected PostgreSQLQueryEngine(final DatabaseInternal database) {
    this.database = database;
    this.statements = new StatementCache(database.getConfiguration().getValueAsInteger(GlobalConfiguration.POSTGRESQL_STATEMENT_CACHE));
    // what a server that stopped left behind (fork issue #899), before the first statement, as what a transaction owes
    final long openedAt = System.currentTimeMillis();
    if (database.getSchema().existsType(CommitWitnesses.TYPE_NAME))
      ended.add(new Steps(new ArrayDeque<>(List.of(
          new Step(null, () -> CommitWitnesses.deleteLeftovers(database.getWrappedDatabaseInstance(), openedAt))))));
  }

  private record CatalogSnapshot(long schemaChanges, long typeChanges, RelationalCatalog catalog) {
  }

  private volatile CatalogSnapshot catalogSnapshot;

  /**
   * The catalog holds references to the schema's types (fork issue #88). A follower invalidates the plan cache when it
   * receives a new schema file, before it publishes the replacement types. A query in between can cache the old objects
   * under the new plan epoch. Check the type serial as well, since it advances after publication. Read both counters
   * before building so a change during the build invalidates the result on the next call.
   */
  RelationalCatalog catalog() {
    final long schemaChanges = database.getExecutionPlanCache().getInvalidationEpoch();
    final long typeChanges = database.getSchema().getEmbedded().getTypesChangeSerial();
    final CatalogSnapshot kept = catalogSnapshot;
    // the read of the records is bound by the time of the statement, also where one is only described
    final StatementGuard outer = StatementGuard.begin(database);
    try {
      if (kept != null && kept.schemaChanges() == schemaChanges && kept.typeChanges() == typeChanges && kept.catalog().isCurrent())
        return kept.catalog();
      final RelationalCatalog built = RelationalCatalog.of(database);
      catalogSnapshot = new CatalogSnapshot(schemaChanges, typeChanges, built);
      return built;
    } catch (final RuntimeException e) {
      throw StatementGuard.current().translate(e);
    } finally {
      StatementGuard.end(outer);
    }
  }

  /**
   * What a statement that only reads is bound against. A write and a schema change are bound against every column: what a value
   * without a column list is written to, and what a view depends on, are not for the read grants of the user to decide.
   */
  private RelationalCatalog readCatalog() {
    return catalog().withoutUnreadableColumns(database);
  }

  /** The parsed statements this engine keeps (fork issue #76), for the tests. */
  StatementCache statements() {
    return statements;
  }

  /** The parallel scans of tables that statements have started (fork issue #695), for the tests. */
  public long parallelScans() {
    return parallelScans.get();
  }

  /** Those of {@link #parallelScans()} whose workers grouped the rows, for the tests. */
  public long groupedScans() {
    return groupedScans.get();
  }

  @Override
  public String getLanguage() {
    return ENGINE_NAME;
  }

  /**
   * Whether a caller that only wants the columns of the statement has to take them from {@link #describeStatement}, which runs
   * nothing, instead of running it: the statement is a write, on a follower too, or it changes something although
   * {@link #analyze} calls it a read, as it declares, moves, reads, or closes a cursor, is a maintenance command, locks rows, or
   * calls a function that changes something ({@code nextval}, {@code random}, an advisory lock).
   */
  public boolean isDescribedWithoutRunning(final String query) {
    final Statement statement = parse(query);
    return !analyze(statement).isIdempotent() || changes(query, statement, new HashSet<>());
  }

  /**
   * Whether the statement is answered with a command tag and no row: a write with no {@code RETURNING}, or a command. A replica
   * asks it of what the leader ran for it, whose answer does not say so (fork issue #868).
   */
  public boolean isAnsweredWithoutRows(final String query) {
    final Statement statement = parse(query);
    return statement instanceof WriteStatement write ? write.returning().isEmpty() : isCommand(statement);
  }

  /** Whether a query of the statement locks its rows: {@link #analyze} can call it a read, and a read-only transaction refuses it. */
  public boolean locksRows(final String query) {
    return locksRows(parse(query));
  }

  /** {@code ALTER INDEX} of a table, or of the index of a constraint, is run as the {@code ALTER TABLE} that does the same. */
  private Statement renamedAsAlterTable(final Statement statement) {
    if (!(statement instanceof AlterRenameStatement rename))
      return statement;
    final AlterTableStatement table = new AlterRenamePlan(database, catalog(), rename).asAlterTable();
    return table == null ? statement : table;
  }

  private static boolean locksRows(final Statement statement) {
    // an EXPLAIN only plans its statement
    return !(statement instanceof ExplainStatement || statement instanceof ExplainWriteStatement)
        && LockingSelectStatement.placesIn(statement).stream().anyMatch(LockingSelectStatement.class::isInstance);
  }

  /** Whether the statement is a {@code FETCH}, whose columns are those of the cursor that is open when it runs. */
  public boolean isFetch(final String query) {
    return parse(query) instanceof FetchStatement;
  }

  /**
   * Whether the statement, or the query of a view that it reads, changes something. A view is looked up on every call, as it can be
   * replaced while the statement that reads it stays.
   */
  private boolean changes(final String query, final Statement statement, final Set<String> viewsSeen) {
    final StatementCache.Effects effects = statements.effects(query, statement, PostgreSQLQueryEngine::effectsOf);
    if (effects.changes())
      return true;
    for (final String table : effects.tables()) {
      final Views view = viewsSeen.add(table) ? Views.find(database, table) : null;
      if (view != null && changes(view.query(), parse(view.query()), viewsSeen))
        return true;
    }
    return false;
  }

  private static StatementCache.Effects effectsOf(final Statement statement) {
    // an EXPLAIN only plans its statement, whatever that one calls
    if (statement instanceof ExplainStatement || statement instanceof ExplainWriteStatement)
      return new StatementCache.Effects(false, Set.of());
    final Set<String> tables = new HashSet<>();
    final boolean changes = callsChangingFunction(statement, tables) || statement instanceof DeclareStatement
        || statement instanceof FetchStatement || statement instanceof CloseStatement || locksRows(statement)
        || statement instanceof DiscardSequencesStatement || statement instanceof MaintenanceStatement
        || statement instanceof SetConstraintsStatement;
    return new StatementCache.Effects(changes, tables);
  }

  /** Whether the tree calls a function that changes something; the names of the tables it reads are added on the way. */
  private static boolean callsChangingFunction(final Object tree, final Set<String> tables) {
    return Node.any(tree, node -> {
      if (node instanceof TableReference.Table table)
        tables.add(table.name().get(table.name().size() - 1).value());
      return node instanceof Expression.FunctionCall call
          && ReadTwice.changesSomething(call.name().get(call.name().size() - 1).value());
    });
  }

  /**
   * Whether the statement casts something to {@code regclass} or {@code regtype}, so a parameter of it can be of one of them;
   * {@code null} when it is refused as the session is now, which another {@code search_path} can change.
   */
  public Boolean castsToObjectType(final String query) {
    final Statement statement;
    try {
      statement = parse(query);
    } catch (final RuntimeException refused) {
      // the statement says why it is refused when it is described or run
      return null;
    }
    return Node.any(statement, node -> {
      if (!(node instanceof Expression.Cast cast))
        return false;
      final String type = cast.type().name().getLast();
      return "regclass".equalsIgnoreCase(type) || "regtype".equalsIgnoreCase(type) || "regnamespace".equalsIgnoreCase(type);
    });
  }

  /**
   * A {@code SELECT} and an {@code EXPLAIN} are reads, {@code INSERT}, {@code UPDATE} and {@code DELETE} the writes of their
   * name, {@code BEGIN}, {@code COMMIT} and {@code ROLLBACK} transaction control. Everything else is refused: text that is not
   * PostgreSQL syntax with SQLSTATE {@code 42601}, and a statement outside the subset, which includes the empty statement, with
   * SQLSTATE {@code 0A000} and its position.
   */
  @Override
  public AnalyzedQuery analyze(final String query) {
    return analyze(parse(query));
  }

  private static AnalyzedQuery analyze(final Statement statement) {
    return switch (statement) {
      case WriteStatement write -> analyzeWrite(write);
      case TruncateStatement ignored -> DELETE;
      case TransactionStatement ignored -> TRANSACTION;
      case CreateTableStatement ignored -> SCHEMA_CHANGE;
      case CommentStatement ignored -> SCHEMA_CHANGE;
      case CreateIndexStatement ignored -> SCHEMA_CHANGE;
      case CreateViewStatement ignored -> SCHEMA_CHANGE;
      case CreateTableAsStatement ignored -> SCHEMA_CHANGE;
      case CreateSequenceStatement ignored -> SCHEMA_CHANGE;
      case AlterSequenceStatement ignored -> SCHEMA_CHANGE;
      case AlterOwnerStatement ignored -> SCHEMA_CHANGE;
      case AlterRenameStatement ignored -> SCHEMA_CHANGE;
      case CreateTypeStatement ignored -> SCHEMA_CHANGE;
      case AlterTypeStatement ignored -> SCHEMA_CHANGE;
      case AlterTableStatement ignored -> SCHEMA_CHANGE;
      case DropStatement ignored -> SCHEMA_CHANGE;
      // a WITH with a write is a write, which a server runs through command and sends to the leader (fork issue #381)
      case WithStatement with when with.modifiesData() -> analyzeWrite(with);
      default -> READ;
    };
  }

  /**
   * The analysis of a statement that writes: the operations of every write of it, the ones in its {@code WITH} included (fork
   * issues #381 and #719). A caller that permits some operations and not others asks for each of them.
   */
  private static AnalyzedQuery analyzeWrite(final Statement statement) {
    final Set<OperationType> operations = EnumSet.noneOf(OperationType.class);
    addOperations(statement, operations);
    return new Analysis(false, false, Collections.unmodifiableSet(operations));
  }

  private static void addOperations(final Statement statement, final Set<OperationType> operations) {
    switch (statement) {
    case InsertStatement insert -> {
      operations.add(OperationType.CREATE);
      if (insert.onConflict() != null && !insert.onConflict().doNothing())
        operations.add(OperationType.UPDATE);
    }
    case UpdateStatement ignored -> operations.add(OperationType.UPDATE);
    case DeleteStatement ignored -> operations.add(OperationType.DELETE);
    case MergeStatement merge -> {
      final Set<OperationType> clauses = EnumSet.noneOf(OperationType.class);
      for (final MergeStatement.When when : merge.whens())
        switch (when.action()) {
        case MergeStatement.Insert ignored -> clauses.add(OperationType.CREATE);
        case MergeStatement.Update ignored -> clauses.add(OperationType.UPDATE);
        case MergeStatement.Delete ignored -> clauses.add(OperationType.DELETE);
        case MergeStatement.DoNothing ignored -> {
        }
        }
      // a merge that only does nothing is a write all the same: it is not run as a read
      operations.addAll(clauses.isEmpty() ? UPDATE_ONLY : clauses);
    }
    case WithWriteStatement with -> {
      addWritesOfWith(with.ctes(), operations);
      addOperations(with.write(), operations);
    }
    case WithStatement with -> addWritesOfWith(with.ctes(), operations);
    default -> {
    }
    }
  }

  private static void addWritesOfWith(final List<WithStatement.Cte> ctes, final Set<OperationType> operations) {
    for (final WithStatement.Cte cte : ctes)
      if (cte.query() instanceof WriteStatement write)
        addOperations(write, operations);
  }

  /**
   * Whether the statement is a query: a {@code SELECT}, a set operation, or a {@code WITH} that writes nothing. It changes no row,
   * so a server needs no transaction to roll it back (fork issue #695). {@link #analyze} calls more than these a read.
   *
   * @throws PostgreSQLSyntaxException or another error of the parser, as {@link #analyze}
   */
  public boolean isQuery(final String query) {
    return switch (parse(query)) {
      case SelectStatement ignored -> true;
      case LockingSelectStatement ignored -> true;
      case SetOperationStatement ignored -> true;
      case WithStatement with -> !with.modifiesData();
      default -> false;
    };
  }

  /**
   * A schema change that a replica would send to the leader out of a transaction block is refused (fork issue #316): there it
   * runs and commits at once, so a {@code ROLLBACK} would take nothing back, and a {@code DROP} would take the rows with it.
   */
  @Override
  public void checkSchemaChangeOutsideClientTransaction(final String query) {
    final Statement statement = parse(query);
    throw new PostgreSQLFeatureNotSupportedException(statementName(statement) + " inside a transaction block is not supported by"
        + " the postgresql language on a replica of a high availability cluster, because it would run on the leader at once,"
        + " outside the block (" + statement.position() + ")");
  }

  /** The key under which a server says that more statements share the transaction of the one it runs next. */
  private static final String FOLLOWED = "postgresql:followed";

  /**
   * For a server that runs several statements in a transaction that it opened, as the PostgreSQL protocol does for the messages
   * before one {@code Sync} (fork issue #335): says, before a schema change runs, whether more statements follow it in the
   * current transaction. The failure of one of them rolls the transaction back, which would not bring back what a {@code DROP}
   * dropped, so a {@code DROP} that more statements follow is refused before it drops anything.
   */
  public static void statementsFollow(final Database database, final boolean follow) {
    ((DatabaseInternal) database).getTransaction().setAttachmentOutsideStatements(FOLLOWED, follow);
  }

  /** The key under which a server says that the transaction is that of a message of several statements, which it ends. */
  private static final String MESSAGE = "postgresql:message";

  /**
   * For a server that runs the statements of one message in a transaction that it opened and ends with the message, as the
   * PostgreSQL protocol does for a simple query with several statements (fork issue #339): says, before a statement runs, whether
   * the current transaction is such a one. A {@code DROP TABLE} there sets the table aside until the message ends.
   */
  public static void statementOfMessage(final Database database, final boolean message) {
    ((DatabaseInternal) database).getTransaction().setAttachmentOutsideStatements(MESSAGE, message);
  }

  /**
   * A schema change that more statements follow is refused on a replica (fork issue #335): the leader would run it as a
   * transaction of its own, which the failure of a later statement would not roll back.
   */
  public void checkSchemaChangeThatStatementsFollowOnReplica(final String query) {
    final Statement statement = parse(query);
    throw new PostgreSQLFeatureNotSupportedException(statementName(statement) + " followed by other statements of the same batch"
        + " or pipeline is not supported by the postgresql language on a replica of a high availability cluster, because it would"
        + " run on the leader at once (" + statement.position() + ")",
        "A failure of a later statement would not take it back: send the statement on its own, in autocommit, or connect to the"
            + " leader");
  }

  /**
   * A schema change that follows writes of its run is refused on a replica (fork issue #338): the writes wait there for the end
   * of the run, and the leader would commit the schema change before them.
   */
  public void checkSchemaChangeAfterWritesOnReplica(final String query) {
    final Statement statement = parse(query);
    throw new PostgreSQLFeatureNotSupportedException(statementName(statement) + " after other writes of the same batch or"
        + " pipeline is not supported by the postgresql language on a replica of a high availability cluster, because it would run"
        + " on the leader at once, before those writes commit (" + statement.position() + ")",
        "Send the statement on its own, in autocommit, or connect to the leader");
  }

  @Override
  public ResultSet query(final String query, final ContextConfiguration configuration, final Map<String, Object> parameters) {
    return forCaller(execute(query, Parameters.of(parameters), true));
  }

  @Override
  public ResultSet query(final String query, final ContextConfiguration configuration, final Object... parameters) {
    return forCaller(execute(query, Parameters.of(parameters), true));
  }

  /**
   * A command runs every statement of the language. A write and a transaction statement are not idempotent, so
   * {@code Database.query} refuses them as it does for {@code sql}: they run through {@code command}.
   */
  @Override
  public ResultSet command(final String query, final ContextConfiguration configuration, final Map<String, Object> parameters) {
    return forCaller(execute(query, Parameters.of(parameters), false));
  }

  @Override
  public ResultSet command(final String query, final ContextConfiguration configuration, final Object... parameters) {
    return forCaller(execute(query, Parameters.of(parameters), false));
  }

  private static ResultSet forCaller(final ResultSet answer) {
    return answer instanceof PostgreSQLResultSet rows ? rows.forCaller() : answer;
  }

  /**
   * The transaction block of one session ({@link SessionState}) of this database. {@code BEGIN} opens it, and an error inside it
   * fails it: every statement after that is {@code 25P02} until {@code ROLLBACK} or {@code COMMIT}, and {@code COMMIT} of a failed
   * block is a rollback, as in PostgreSQL. A block exists only when this language opened the transaction: a transaction that the caller opened with
   * {@code Database.begin()} is the caller's, and a failed statement in it is taken back by the database and leaves it usable. So is a
   * transaction nested in a block: a failed statement in it does not fail the block. The rollback of a nested one that changed the
   * schema does.
   */
  static final class Block {
    private boolean open;
    private boolean failed;
    /** how many transactions of this session changed the schema in a way that their rollback has to take back */
    private int     schemaChanges;
    /** the cursors of {@code DECLARE ... WITH HOLD}, which outlive the transaction that made them (fork issue #392) */
    private final Map<String, Cursor> held = new HashMap<>();
    /** the session has ended: a transaction that goes on without it leaves no cursor behind */
    private boolean ended;
  }

  /**
   * Every cursor of every session: each may own a file (fork issue #698), which is gone at the latest when the database closes. Weak,
   * as nobody tells the end of a session that is a thread of an application: its cursors go with it.
   */
  private final Set<Cursor> cursors = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  private void end(final Cursor cursor) {
    cursors.remove(cursor);
    cursor.close();
  }

  private void endHeld(final Block state) {
    state.held.values().forEach(this::end);
    state.held.clear();
  }

  /**
   * The session of {@code state} has ended. A transaction that is still open, as that of an asynchronous batch, ends its own cursors.
   *
   * @param all whether no transaction of the session is open either
   */
  void sessionEnded(final Block state, final boolean all) {
    state.ended = true;
    endHeld(state);
    if (all)
      for (final Cursor cursor : openCursors())
        if (cursor.session() == state)
          end(cursor);
  }

  private List<Cursor> openCursors() {
    synchronized (cursors) {
      return new ArrayList<>(cursors);
    }
  }

  @Override
  public void close() {
    openCursors().forEach(this::end);
  }

  private Block block() {
    return SessionState.current().blockOf(this);
  }

  /**
   * Something that is left to do for the schema.
   *
   * @param table the only table that it is about, {@code null} when it may be about more
   */
  private record Step(DocumentType table, Runnable work) {
    /** Whether {@code other}, which failed, has to be done first. */
    boolean waitsFor(final Step other) {
      return table == null || other.table == null || table == other.table
          || work instanceof UndoIndex undo && undo.plan().maySupportReferenceFrom(other.table)
          || work instanceof AlterRenamePlan.UndoIndexRename rename && rename.mayRecoverNameAfter(other.table);
    }
  }

  private record UndoFailedAlter(AlterTablePlan plan) implements Runnable {
    @Override
    public void run() {
      plan.takeBack();
    }
  }

  private record UndoIndex(CreateIndexPlan plan) implements Runnable {
    @Override
    public void run() {
      plan.takeBack();
    }
  }

  /** A take-back for a rollback to a savepoint only: a rollback of the transaction has no use for it. */
  private record ToSavepoint(Runnable back) implements Runnable {
    @Override
    public void run() {
      back.run();
    }
  }

  private static boolean writesTo(final TransactionContext transaction, final DocumentType table) {
    final IntHashSet buckets = new IntHashSet();
    table.getBucketIds(true).forEach(buckets::add);
    return transaction.hasChangesInFiles(buckets);
  }

  /**
   * One change of the schema that a transaction made: how to take it back, and what is left to do once it is final, {@code null} for
   * nothing.
   *
   * @param table    the only table that the change is about, {@code null} when it may be about more
   * @param alters   whether a nested commit of rows should keep the table or index change
   * @param withRows whether rows changed with it, so that the schema has to stay beside them once they are committed
   */
  private record Change(Runnable back, Runnable finish, DocumentType table, boolean alters, boolean withRows) {
    private boolean declarationOnly() {
      final Runnable undo = back instanceof ToSavepoint savepoint ? savepoint.back() : back;
      return undo instanceof UndoIndex index && !index.plan().builtIndex();
    }

    static Change takenBackBy(final DocumentType table, final Runnable back) {
      return new Change(back, null, table, false, false);
    }

    /** A step that is the same however the transaction ends. */
    static Change anyway(final DocumentType table, final Runnable step) {
      return new Change(step, step, table, false, false);
    }

    /** Asked while {@code transaction} is open: rows that it wrote to the table count too, as they may need what was changed. */
    Change withRowsOf(final TransactionContext transaction) {
      return withRows || !alters ? this : new Change(back, finish, table, true, hasRowsOf(transaction));
    }

    /** Whether the open transaction wrote rows that may need this schema change. */
    boolean hasRowsOf(final TransactionContext transaction) {
      return alters && writesTo(transaction, table);
    }

    /** The change of a nested level that has committed. Its rows are committed for good, whatever the outer transaction does. */
    Change ofCommittedLevel() {
      return withRows ? staying() : this;
    }

    /** The change once it is final, however the transaction ends. */
    Change staying() {
      return new Change(finish, finish, table, alters, true);
    }
  }

  /**
   * What a transaction owes the schema (fork issues #229 and #230). The schema of the engine is not transactional: what a
   * statement changed is there at once, so it is taken back when the transaction does not commit, and finished when it does. A
   * nested level leaves its changes to the one around it, however it ends, so that the outermost transaction decides (fork issues
   * #864 and #865).
   */
  private final class Owed implements TransactionContext.RunsWhereConcluded {
    private final TransactionContext transaction;
    /** what the transaction around this one owes, {@code null} for the outermost one */
    private final Owed               outer;
    private final Block              block   = block();
    /** in the order the changes were made */
    private final List<Change>       changes = new ArrayList<>();
    /** the tables that {@code CREATE TABLE} made in the transaction, each with that change */
    private final Map<DocumentType, Change> created = new IdentityHashMap<>();
    /** the first of {@link #changes} that a rollback to a savepoint has yet to take back, -1 for none */
    private       int                rollbackFrom = -1;
    private       boolean            committed;
    /** whether the transaction has told that it committed or rolled back */
    private       boolean            ended;
    /** whether a {@code commit()} or {@code rollback()} of the database is ending it */
    private       boolean            driven;
    /** whether that is a {@code commit()} of high availability, which tells only by what it throws whether it is known to have failed */
    private       boolean            replicated;
    private       boolean            concluded;
    /** what is left to do, {@code null} for nothing */
    private       Steps              steps;
    /** what tells whether a commit of high availability happened, {@code null} when nothing hangs on it */
    private       RID                witness;

    private Owed(final TransactionContext transaction, final Owed outer) {
      this.transaction = transaction;
      this.outer = outer;
      // a rollback to a savepoint drops the after-commit callbacks registered since it: registered again when the commit starts
      transaction.addAfterCommitCallback(() -> committed = true);
      transaction.addBeforeCommitCallbackIfAbsent(OWED + ":committed",
          () -> transaction.addAfterCommitCallback(() -> committed = true));
      transaction.addAfterCompletionCallbackIfAbsent(OWED, this);
    }

    @Override
    public void run() {
      ended = true;
      // queued while the database is still locked, so that no statement of another session comes before it
      if (committed || !replicated)
        conclude();
    }

    @Override
    public void abandoned() {
      // The sweep leaves schema changes in place. No take-back will need these names.
      for (final Change change : changes)
        if (change.back() instanceof Release release)
          release.run();
        // nothing was written for these, so they are taken back here
        else if (change.back() instanceof DroppedIndexes.Mark mark)
          mark.run();
    }

    private void add(final Change change) {
      // each savepoint notes, at the first change after it, where its rollback starts; a release hands that to the one below
      transaction.addSavepointUndo(this, () -> {
        final int from = changes.size();
        return () -> rollbackFrom = from;
      });
      if (transaction.hasSavepoints())
        transaction.reportOwnSchemaChange();
      changes.add(change);
    }

    /**
     * Takes back the changes since the savepoint that the transaction was just rolled back to, the last one first. A table that
     * is altered or indexed has to be free of pending rows then, as the take-back reads and writes its rows, unless the table
     * goes too.
     */
    private void takeBackToSavepoint() {
      if (rollbackFrom < 0)
        return;
      final int from = rollbackFrom;
      rollbackFrom = -1;
      // a copy, as a take-back may note a change of its own
      final List<Change> since = new ArrayList<>(changes.subList(from, changes.size()));
      for (final Change change : since)
        // A nested commit may already have made the change permanent. There is then no undo that could touch rows.
        if (change.back() != null && change.alters() && !since.contains(created.get(change.table())) && !change.declarationOnly()
            && change.hasRowsOf(transaction))
          throw new TransactionException("the table " + change.table().getName() + " was changed after it, and holds rows that"
              + " the transaction wrote before");
      for (int i = since.size() - 1; i >= 0; i--) {
        // null for what stays beside rows that a nested level committed
        if (since.get(i).back() != null)
          StatementGuard.unstopped(since.get(i).back());
        created.remove(since.get(i).table(), since.get(i));
        changes.remove(from + i);
      }
    }

    /**
     * After the {@code commit()} or {@code rollback()} of the database that ended the transaction.
     *
     * @param failure what it threw, {@code null} for nothing
     */
    private void end(final Throwable failure, final BooleanSupplier now) {
      driven = false;
      replicated = false;
      if (!concluded) {
        if (transaction.isActive() && !(failure instanceof TransactionCommittedRemotelyException))
          // a commit that failed and left the transaction open: its rollback comes
          return;
        decide(failure);
      }
      if (steps == null || !now.getAsBoolean())
        return;
      // the commits of the take-back are no work of the caller: a retry loop that counted them would not run its block again
      final long commits = transaction.getCommitCount();
      finishOwn(steps);
      if (!committed)
        transaction.disownCommitsSince(commits);
    }

    /** What to do after a commit that has not told that it committed. */
    private void decide(final Throwable failure) {
      // the cluster committed it and this node failed to apply it, which drops the callbacks
      if (!ended && failure instanceof TransactionCommittedRemotelyException)
        committed = true;
      if (!committed && failure != null && isUnknownOutcome(failure)) {
        if (outer != null) {
          // the outermost transaction decides what becomes of the changes, as after a commit of the level (fork issue #941): what
          // rows may need stays, and the enclosing ones are not refused their commit, as the level is not known to be rolled back
          committed = true;
          conclude();
          return;
        }
        if (witness != null) {
          concluded = true;
          database.getWrappers().put(UNSETTLED, (BooleanSupplier) () -> PostgreSQLQueryEngine.this.unsettled.get() > 0);
          PostgreSQLQueryEngine.this.ended.add(new Steps(new ArrayDeque<>(List.of(new Step(null, new Unsettled(this))))).unsettled(true));
          return;
        }
        // no take-back will run that could need the names that this level dropped
        for (final Change change : changes)
          if (change.back() instanceof Release release)
            release.run();
        // the rows may still arrive in a table that CREATE TABLE made, and the drop of a table may be committed
        if (!changes.isEmpty())
          LogManager.instance().log(PostgreSQLQueryEngine.this, Level.SEVERE, "It is not known whether a transaction that changed the"
              + " schema was committed: the schema stays as the transaction left it, and a table that it dropped is kept under a hidden"
              + " name", failure);
        return;
      }
      // neither: the commit is in the log of a database that has to be opened again
      if (committed || ended)
        conclude();
    }

    /** What is to do for the changes, now that it is known whether the outermost transaction committed. */
    private Deque<Step> owedSteps() {
      final Deque<Step> left = new ArrayDeque<>();
      Set<DocumentType> restoring = null;
      if (committed)
        for (final Change change : changes)
          if (change.finish() instanceof UndoFailedAlter || change.finish() instanceof DropPlan.Finish) {
            if (restoring == null)
              restoring = Collections.newSetFromMap(new IdentityHashMap<>());
            restoring.add(change.table());
          }
      // a deferred DROP INDEX runs after the undo of a failed ALTER TABLE, which may build its index again
      final Deque<Step> drops = new ArrayDeque<>();
      Deque<Step> afterRestore = null;
      for (final Change change : changes) {
        final Runnable work = committed ? change.finish() : change.back() instanceof ToSavepoint ? null : change.back();
        if (committed && work instanceof Release release && release.name() instanceof PendingIndex pending) {
          // A committed index needs no take-back. Only a failed ALTER can still restore this table's declarations on
          // commit, and a DROP INDEX has yet to drop. Release its holds after the last such step, including on a retry.
          if (restoring != null && restoring.contains(pending.table())) {
            if (afterRestore == null)
              afterRestore = new ArrayDeque<>();
            afterRestore.addLast(new Step(pending.table(), release));
          } else
            release.run();
          continue;
        }
        if (work instanceof DropPlan.Finish)
          drops.addLast(new Step(change.table(), work));
        else if (work != null)
          if (committed)
            left.addLast(new Step(change.table(), work));
          else
            // The last change first. Keep a pending index's release with its own table, even when
            // putting an unrelated table back under its old name must be retried.
            left.addFirst(new Step(work instanceof Release release && release.name() instanceof PendingIndex pending
                ? pending.table() : change.table(), work));
      }
      left.addAll(drops);
      if (afterRestore != null)
        left.addAll(afterRestore);
      if (witness != null) {
        final RID told = witness;
        left.addLast(new Step(null, () -> CommitWitnesses.delete(database.getWrappedDatabaseInstance(), told)));
      }
      return left;
    }

    /**
     * Before a commit of high availability that writes, and whose outcome decides what happens to the schema (fork issue #899). When
     * the record cannot be committed, the commit fails before anything of it is sent.
     */
    private void witnessCommit() {
      final boolean decides = changes.stream().anyMatch(change -> change.back() != change.finish());
      // the marker of a table set aside is written only when the commit starts
      if (!decides || !transaction.hasChanges()
          && changes.stream().noneMatch(change -> change.table() != null && TablesSetAside.isSetAside(change.table().getName())))
        return;
      final long commits = transaction.getCommitCount();
      try {
        final Database wrapped = database.getWrappedDatabaseInstance();
        // one for the transaction, also where an earlier commit of it failed and left it open
        final RID made = witness != null ? witness : CommitWitnesses.pending(wrapped);
        witness = made;
        transaction.addBeforeCommitCallbackIfAbsent(CommitWitnesses.TYPE_NAME, () -> CommitWitnesses.markCommitted(wrapped, made));
      } catch (final RuntimeException e) {
        // an unknown outcome of the record must not pass for one of the commit
        final RuntimeException failure = e instanceof NeedRetryException ? e : new TransactionException(
            "Nothing of the transaction was sent, because the record that would tell its outcome cannot be committed: "
                + e.getMessage());
        transaction.addBeforeCommitCallbackIfAbsent(CommitWitnesses.TYPE_NAME, () -> {
          throw failure;
        });
      } finally {
        // no work of the caller: a retry loop that counted it would not run its block again
        transaction.disownCommitsSince(commits);
      }
    }

    /** Leaves the changes to the transaction around this one, or queues what is to do for them. */
    private void conclude() {
      concluded = true;
      if (outer != null) {
        // rolled back for whatever reason, nothing may be committed on top of its changes, which are only taken back when the
        // outermost transaction has ended. So the enclosing ones are refused their commit, and a BEGIN block fails (fork issues #751,
        // #836)
        if (!committed && !changes.isEmpty()) {
          if (block.open)
            block.failed = true;
          for (Owed level = outer; level != null; level = level.outer) {
            refuseCommit(level.transaction);
            // the refusal stays, so no rollback to a savepoint may look as if it had lifted it
            level.transaction.reportSchemaChange();
          }
        }
        changes.forEach(change -> outer.add(committed ? change.ofCommittedLevel() : change));
        if (committed)
          outer.created.putAll(created);
        return;
      }
      final Deque<Step> left = owedSteps();
      // nothing to do, such as after a commit of CREATE TABLE: no reason to wait for what others do
      if (!left.isEmpty()) {
        steps = new Steps(left);
        PostgreSQLQueryEngine.this.ended.add(steps);
      }
    }
  }

  /**
   * What is left of a transaction whose commit has an unknown outcome: ask the record that tells it. What that outcome asks for is
   * then owed as after a commit or a rollback that told.
   */
  private final class Unsettled implements Runnable {
    private final Owed owed;

    private Unsettled(final Owed owed) {
      this.owed = owed;
    }

    @Override
    public void run() {
      owed.committed = CommitWitnesses.hasCommitted(database.getWrappedDatabaseInstance(), owed.witness);
      PostgreSQLQueryEngine.this.ended.add(new Steps(owed.owedSteps()).unsettled(false));
    }

    /** When it is given up: no take-back is left that could need the names. */
    private void releaseNames() {
      for (final Change change : owed.changes)
        if (change.back() instanceof Release release)
          release.run();
    }
  }

  /** How often a step is tried: the pauses double from a second on, so this is more than an hour. */
  private static final int TRIES = 14;

  /**
   * What a transaction that ended has left to do. A step that fails, for example because the node refuses writes for a moment, is
   * tried again before a later statement (fork issue #864): before the next one first, and then after pauses that double, since a
   * step can take long to fail. The steps after it wait for it, since each takes back what was there before the one ahead of it, but
   * for those of another table.
   */
  private final class Steps {
    private final Deque<Step> left;
    private       int         failures;
    private       long        pausedAt;
    /** whether it is, or comes from, a commit of unknown outcome, which keeps the database open until it is done */
    private       boolean     counted;
    /** whether it asks for an outcome, which only the start of a statement does */
    private       boolean     asks;

    private Steps(final Deque<Step> steps) {
      this.left = steps;
    }

    private Steps unsettled(final boolean asks) {
      this.counted = true;
      this.asks = asks;
      PostgreSQLQueryEngine.this.unsettled.incrementAndGet();
      return this;
    }

    private boolean isDue() {
      return failures < 2 || System.nanoTime() - pausedAt >= TimeUnit.SECONDS.toNanos(1L << failures - 2);
    }

    /** Answers whether there is something left to try again. */
    private boolean run() {
      final boolean again = runSteps();
      if (!again && counted)
        PostgreSQLQueryEngine.this.unsettled.decrementAndGet();
      return again;
    }

    private boolean runSteps() {
      final boolean due = isDue();
      final List<Step> failed = new ArrayList<>();
      RuntimeException failure = null;
      for (final Iterator<Step> steps = left.iterator(); steps.hasNext(); ) {
        final Step step = steps.next();
        try {
          if (failed.stream().anyMatch(step::waitsFor)) {
            // Keep the index's changes and releases in order. A waiting view or comment
            // must not turn a failure on one table into a barrier for every other table.
            if (step.work() instanceof UndoIndex || step.work() instanceof AlterRenamePlan.UndoIndexRename)
              failed.add(step);
            continue;
          }
          StatementGuard.unstopped(step.work());
          steps.remove();
          // the next one has all its tries
          failures = 0;
        } catch (final RuntimeException e) {
          failed.add(step);
          failure = e;
        }
      }
      // one that is run early, for a statement that changes the schema, has no try less for it
      if (failure == null || !due)
        return failure != null;
      if (failures == 0)
        LogManager.instance().log(PostgreSQLQueryEngine.this, Level.WARNING,
            "Cannot complete a schema change of a transaction that ended: it is tried again before a later statement", failure);
      else if (failures == TRIES - 1)
        LogManager.instance().log(PostgreSQLQueryEngine.this, Level.SEVERE,
            "Cannot complete a schema change of a transaction that ended: given up after %d tries, %d steps are left", failure, TRIES,
            left.size());
      // no take-back is left that could need a name
      if (failures == TRIES - 1)
        for (final Step step : left)
          if (step.work() instanceof Release release)
            release.run();
          else if (step.work() instanceof Unsettled unsettled)
            unsettled.releaseNames();
      pausedAt = System.nanoTime();
      return ++failures < TRIES;
    }
  }

  /** How long a worker of the asynchronous executor waits for another thread to finish what is owed. */
  private static final int WORKER_WAIT_SECONDS = 5;

  /** The keys under which a transaction holds its BEGIN block, and the callback that refuses its commit (fork issue #836). */
  private static final String BLOCK  = "postgresql:block";
  /** Set on a transaction that {@code BEGIN READ ONLY} asked to refuse writes. */
  private static final String READ_ONLY = "postgresql:readOnly";
  private static final String REFUSE = "postgresql:refuse-commit";

  /** The key under which a transaction holds what it owes. */
  private static final String OWED = "postgresql:schema";

  /** What is owed by transactions that have ended, until the next statement outside a transaction. */
  private final ConcurrentLinkedDeque<Steps> ended = new ConcurrentLinkedDeque<>();

  /**
   * The names of the sequences, views, and enum types that open transactions have dropped, each with what those outermost
   * transactions owe: a rollback brings it back, so no other session may take the name before (fork issues #918 and #936). A
   * name may have more than one holder. A pending index is held under its table and name instead of a bare name.
   */
  private final Map<Object, Set<Owed>> heldNames = new ConcurrentHashMap<>();
  private final Map<DocumentType, Thread> building = new IdentityHashMap<>();
  // Guarded by building. Independent foreign keys can read the same parent concurrently.
  private final Map<DocumentType, Integer> referencing = new IdentityHashMap<>();

  /** Gives up the hold of an outermost transaction on a name. */
  private record Release(Map<Object, Set<Owed>> heldNames, Object name, Owed holder) implements Runnable {
    @Override
    public void run() {
      heldNames.computeIfPresent(name, (key, holders) -> {
        holders.remove(holder);
        return holders.isEmpty() ? null : holders;
      });
    }
  }

  /** How many commits of unknown outcome are not settled yet. */
  private final AtomicInteger unsettled = new AtomicInteger();

  /** The key under which the database holds what tells whether its engine has {@link #unsettled} commits. */
  private static final String UNSETTLED = "postgresql:unsettled";

  /**
   * Whether a commit of unknown outcome waits to be settled. What it owes the schema is held in memory only, so the database is not to
   * be closed for idleness before (fork issue #899).
   */
  public static boolean holdsUnsettled(final DatabaseInternal database) {
    return database.getWrappers().get(UNSETTLED) instanceof BooleanSupplier holds && holds.getAsBoolean();
  }

  /** Held while {@link #ended} is worked off, so that no session goes on while another still does what it owed (fork issue #751). */
  private final ReentrantLock settling = new ReentrantLock();

  /** The engine keeps what ended transactions owe, so one instance serves the database. */
  @Override
  public boolean isReusable() {
    return true;
  }

  /**
   * @param readOnly true for {@code query}, the read-only entry of the database as it is for {@code sql}: a write or a transaction
   *                 statement is refused there with SQLSTATE {@code 25006} (read_only_sql_transaction) and runs through
   *                 {@code command}, which is what {@link #analyze} says by reporting it as not idempotent
   */
  private ResultSet execute(final String query, final Parameters parameters, final boolean readOnly) {
    // what current_user and current_database() answer for the statements of this thread from now on (fork issue #242)
    SessionIdentity.set(database.getName(), database.getCurrentUserName());
    // a transaction that the caller ended itself left its schema changes to this statement (fork issues #229 and #230)
    // the one place that asks for the outcome of a commit: not the call in which it failed, whose cluster may not answer
    settle(false, true);
    final Block state = block();
    if (state.open && (!database.isTransactionActive() || DatabaseContext.INSTANCE.getContext(database.getDatabasePath())
        .getTransactionAt(0).getAttachment(BLOCK) != state)) {
      // the transaction ended in another way: the caller committed it, or the database closed it
      state.open = false;
      state.failed = false;
    }
    // the depth the statement starts at: a COMMIT that fails has ended its level by the time it is caught
    final int levels = database.isTransactionActive() ? database.getNestedTransactions() : 0;
    // after settle(): what an ended transaction left to do is none of the statement, and is done whatever its time is
    final StatementGuard outer = StatementGuard.begin(database);
    // every answer is complete when this method returns, so nothing reads a temporary file of the statement after it, but for the one
    // that holds the rows of the answer and is its own from then on (fork issue #698), nor a parallel scan of it: what it stopped reading
    // early, by a LIMIT or an error, has its workers ended here (fork issue #695)
    try (final TemporaryFiles files = new TemporaryFiles(database); final TableScans scans = new TableScans(parallelScans, groupedScans)) {
      final Statement parsed = parse(query);
      if (changesSchema(parsed))
        // what is still owed goes first, paused or not: later it would put an older definition over the one made here
        settle(true);
      if (state.failed) {
        if (parsed instanceof TransactionStatement transaction) {
          if (transaction.kind() == TransactionStatement.Kind.COMMIT || transaction.kind() == TransactionStatement.Kind.ROLLBACK)
            return transaction(TransactionStatement.Kind.ROLLBACK, state);
          // the one statement that brings a failed block back
          if (transaction.kind() == TransactionStatement.Kind.ROLLBACK_TO)
            return savepoint(transaction, state);
        }
        throw new PostgreSQLEvaluationException("25P02",
            "current transaction is aborted, commands ignored until end of transaction block");
      }
      // reads the catalog, so only once the block takes statements
      final Statement statement = renamedAsAlterTable(parsed);
      if (database.isTransactionActive())
        refuseWhileChecksWait(statement);
      if (readOnly && (statement instanceof TransactionStatement || writes(statement)))
        throw new PostgreSQLEvaluationException("25006", "cannot execute " + statementName(parsed)
            + " in a read-only query: run it with command (" + statement.position() + ")");
      if ((writes(statement) || locksRows(statement)) && isReadOnlyTransaction(database))
        throw new PostgreSQLEvaluationException("25006", "cannot execute " + statementName(parsed)
            + " in a read-only transaction (" + statement.position() + ")");
      if (statement instanceof TransactionStatement transaction)
        return switch (transaction.kind()) {
          case BEGIN -> begin(transaction, state);
          case COMMIT, ROLLBACK -> transaction(transaction.kind(), state);
          case SAVEPOINT, RELEASE, ROLLBACK_TO -> savepoint(transaction, state);
        };
      // what the extension would add is built in: nothing is read or changed, in a transaction block too (fork issue #231)
      if (statement instanceof CreateExtensionStatement extension)
        return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("CREATE EXTENSION "
            + extension.name().value() + ": built in, nothing to do"))).rowless().withAffectedRows(0);
      if (statement instanceof CreateTableStatement create) {
        // the time that 'now' in its definition reads and keeps (fork issue #1016), not that of an earlier statement
        TransactionClock.now(database);
        final List<String> told = new ArrayList<>();
        final List<JoinTableToNodes.Converted> converted = joinTablesToNodes(create, told);
        final CreateTablePlan plan = new CreateTablePlan(database, catalog(), create);
        final PostgreSQLResultSet made;
        try {
          made = plan.execute();
        } catch (final RuntimeException e) {
          JoinTableToNodes.takeBack(database, converted);
          throw e;
        }
        if (plan.created() != null && database.isTransactionActive())
          dropIfRolledBack(plan.created());
        if (!database.isTransactionActive())
          converted.forEach(each -> TablesSetAside.drop(database, each.hidden()));
        return told.isEmpty() ? made : made.withNotices(joined(told, made.notices()));
      }
      if (statement instanceof CreateTableAsStatement create) {
        final CreateTableAsPlan plan = new CreateTableAsPlan(database, catalog(), parameters.at(TransactionClock.now(database), files),
            create);
        try {
          return plan.execute();
        } catch (final RuntimeException e) {
          // the rows could not be written, and the table was made before them (fork issue #750)
          if (plan.created() != null && !database.isTransactionActive())
            complete(dropIfEmpty(plan.created()));
          throw e;
        } finally {
          if (plan.created() != null && database.isTransactionActive())
            dropIfRolledBack(plan.created());
        }
      }
      if (statement instanceof CreateViewStatement create) {
        final CreateViewPlan plan = new CreateViewPlan(database, catalog(), create);
        final PostgreSQLResultSet made = plan.execute();
        // a view is a definition of the schema, which a rollback takes back: the one that was replaced comes back (fork issue #491)
        if (database.isTransactionActive())
          takenBackBy(plan::takeBack);
        return made;
      }
      if (statement instanceof CreateSequenceStatement || statement instanceof AlterSequenceStatement
          || statement instanceof DropStatement dropped && dropped.kind() == DropStatement.Kind.SEQUENCE) {
        // a definition of the schema, which a rollback takes back (fork issue #477)
        final SequencePlan plan = new SequencePlan(database, catalog());
        try {
          return statement instanceof CreateSequenceStatement create ? plan.create(create)
              : statement instanceof AlterSequenceStatement alter ? plan.alter(alter) : plan.drop((DropStatement) statement);
        } finally {
          // also what a statement that failed partway did; one by one, so that one that is done is not done again with the next
          if (database.isTransactionActive())
            plan.takeBack().forEach(this::takenBackBy);
        }
      }
      if (statement instanceof AlterOwnerStatement alter)
        return new AlterOwnerPlan(database, catalog(), alter).execute();
      if (statement instanceof AlterRenameStatement rename) {
        final AlterRenamePlan plan = new AlterRenamePlan(database, catalog(), rename);
        final PostgreSQLResultSet renamed = plan.execute();
        if (database.isTransactionActive() && plan.takeBack() != null)
          owed().add(Change.takenBackBy(plan.takeBack() instanceof AlterRenamePlan.UndoIndexRename index ? index.table() : null,
              plan.takeBack()));
        return renamed;
      }
      if (statement instanceof CreateTypeStatement || statement instanceof AlterTypeStatement) {
        // a definition of the schema, which a rollback takes back (fork issue #492)
        final EnumTypePlan plan = new EnumTypePlan(database, catalog());
        final PostgreSQLResultSet made = statement instanceof CreateTypeStatement create ? plan.create(create)
            : plan.alter((AlterTypeStatement) statement);
        if (database.isTransactionActive() && plan.after() != null)
          takenBackBy(plan::takeBack);
        return made;
      }
      if (statement instanceof CreateIndexStatement create) {
        if (create.concurrently())
          requireOutsideBlock(state);
        TransactionClock.now(database);
        final CreateIndexPlan plan = new CreateIndexPlan(database, catalog(), create);
        final PostgreSQLResultSet made = plan.execute(table -> checkIndexScope(state, table, create),
            table -> checkIndexBuild(table, create));
        // On a pre-existing table, both an explicit block and a server request must undo just the index
        // (fork issues #1007 and #293). A new table takes its indexes with it on rollback.
        if (plan.changed() != null && database.isTransactionActive()) {
          if (!createdByTransaction(plan.changed()))
            // Like ALTER TABLE, a nested commit of rows can make this change permanent (fork issue #899).
            owed().add(new Change(new UndoIndex(plan), null, plan.changed(), true, false));
          else if (owed().outer != null || hasIndexSavepoint())
            // A nested rollback must refuse the outer commit even when the name was held already.
            // A rollback to a savepoint may keep the table without the index.
            owed().add(new Change(new ToSavepoint(new UndoIndex(plan)), null, plan.changed(), true, false));
        }
        return made;
      }
      if (statement instanceof AlterTableStatement alter) {
        final List<String> told = new ArrayList<>();
        final List<JoinTableToNodes.Converted> converted = joinTablesToNodes(alter, told);
        final AlterTablePlan plan = new AlterTablePlan(database, catalog(), alter, parameters.at(TransactionClock.now(database), files));
        final PostgreSQLResultSet changed;
        try {
          changed = plan.execute();
        } catch (final RuntimeException e) {
          // the plan leaves its take-back to the end of a transaction that goes on when it would build an index over rows that the
          // failed statement changed: it then happens after a rollback, and after a commit of the caller too
          if (plan.takeBackPending() && database.isTransactionActive())
            // as the change itself, not over rows that the transaction still has pending
            owed().add(new Change(plan::takeBack, new UndoFailedAlter(plan), plan.table(), true, false));
          else if (plan.takeBackPending())
            complete(plan::takeBack);
          // the failed statement leaves no key that refers to them
          if (!plan.takeBackPending())
            JoinTableToNodes.takeBack(database, converted);
          throw e;
        }
        if (database.isTransactionActive() && plan.changedSchema())
          // the rows are of the transaction; the schema is taken back by a rollback, and finished by a commit (fork issue #230)
          owed().add(new Change(plan::takeBack, plan::finish, plan.table(), true, plan.rowsWritten()));
        else if (!database.isTransactionActive())
          plan.finish();
        if (!database.isTransactionActive())
          converted.forEach(each -> TablesSetAside.drop(database, each.hidden()));
        return told.isEmpty() ? changed : changed.withNotices(joined(told, changed.notices()));
      }
      if (statement instanceof DropStatement drop && drop.kind() == DropStatement.Kind.VIEW) {
        // only definitions go, so a rollback can bring them back: DROP VIEW runs in a transaction block (fork issue #491)
        final DropPlan plan = new DropPlan(database, catalog(), drop, false, false);
        try {
          return plan.execute();
        } finally {
          if (database.isTransactionActive() && !plan.droppedViews().isEmpty())
            takenBackBy(() -> plan.droppedViews().forEach(view -> {
              // not over one of that name that another session made since (fork issue #899)
              if (Views.find(database, view.name()) == null)
                Views.put(database, view);
            }));
        }
      }
      if (statement instanceof DropStatement drop && drop.kind() == DropStatement.Kind.TYPE) {
        // only definitions go, so a rollback can bring them back (fork issue #492)
        final DropPlan plan = new DropPlan(database, catalog(), drop, false, false);
        try {
          return plan.execute();
        } finally {
          if (database.isTransactionActive() && !plan.droppedTypes().isEmpty())
            takenBackBy(() -> plan.droppedTypes().forEach(type -> {
              if (EnumTypes.find(database, type.name()) == null)
                EnumTypes.put(database, type);
            }));
        }
      }
      if (statement instanceof DropStatement drop) {
        final boolean active = database.isTransactionActive();
        final TransactionContext transaction = active ? database.getTransaction() : null;
        // a message of several statements, or the messages before one Sync, is one transaction that the server ends: there a
        // table is set aside until the end, dropped when every statement succeeded and given its name back when one failed
        // (fork issue #339)
        final boolean message = active && !state.open && Boolean.TRUE.equals(transaction.getAttachment(MESSAGE));
        final boolean followed = active && Boolean.TRUE.equals(transaction.getAttachment(FOLLOWED));
        // a table dropped in a transaction block that the caller opened is set aside the same way: COMMIT drops it, ROLLBACK
        // gives it back with its rows, as in PostgreSQL (fork issue: DROP TABLE in a block). An index of one is dropped at the
        // commit (fork issue #1056)
        final boolean block = active && (state.open || !transaction.isImplicit());
        final boolean aside = active && (block
            || (transaction.isImplicit() || message) && (message || followed || transaction.hasChanges()));
        final DropPlan plan = new DropPlan(database, catalog(), drop, followed, aside);
        final PostgreSQLResultSet dropped;
        try {
          dropped = plan.execute();
        } catch (final RuntimeException e) {
          // the statement failed, and could not give these their names back
          plan.setAside().forEach((hidden, name) ->
              owed().add(Change.anyway(database.getSchema().getType(hidden),
                  () -> TablesSetAside.putBack(database, hidden, name))));
          throw e;
        }
        plan.takeBack().forEach(back -> owed().add(Change.takenBackBy(plan.indexedTable(), back)));
        plan.finish().forEach(finish -> owed().add(new Change(null, finish, finish.table(), false, false)));
        plan.setAside().forEach((hidden, name) -> {
          final Owed owed = owed();
          owed.add(new Change(() -> TablesSetAside.putBack(database, hidden, name),
              () -> TablesSetAside.drop(database, hidden), database.getSchema().getType(hidden), false, false));
          Owed outermost = owed;
          while (outermost.outer != null)
            outermost = outermost.outer;
          TablesSetAside.markAtCommit(database, outermost.transaction, hidden);
        });
        return dropped;
      }
      if (statement instanceof CommentStatement comment) {
        // a value of the schema, which a rollback takes back (fork issue #852)
        final CommentPlan plan = new CommentPlan(database, catalog(), comment);
        final PostgreSQLResultSet kept = plan.execute();
        if (database.isTransactionActive())
          owed().add(Change.takenBackBy(plan.indexedTable(), plan::takeBack));
        return kept;
      }
      if (statement instanceof TruncateStatement truncate) {
        final TruncatePlan plan = new TruncatePlan(database, catalog(), truncate);
        try {
          return plan.execute();
        } finally {
          // the counters are of no transaction: one that does not commit gives them their values back (fork issue #386)
          // back, unless the rows are gone for good with a nested level (fork issue #864)
          if (database.isTransactionActive())
            plan.restoreCounters().forEach(back -> owed().add(new Change(back, null, null, false, true)));
        }
      }
      if (statement instanceof MaintenanceStatement maintenance) {
        // as in PostgreSQL, which does not run VACUUM in a block, nor in a run of statements that changed something
        if (maintenance.kind() == MaintenanceStatement.Kind.VACUUM && database.isTransactionActive() && (state.open
            || !database.getTransaction().isImplicit() || database.getTransaction().hasChanges()))
          throw new PostgreSQLEvaluationException("25001", "VACUUM cannot run inside a transaction block");
        if (maintenance.analyze()) {
          UndeclaredColumns.analyze(database, new MaintenancePlan(catalog(), maintenance).tables());
          // a list that could not be saved changed no schema
          catalogSnapshot = null;
        }
        return new MaintenancePlan(catalog(), maintenance).execute(database);
      }
      // the time of the transaction, which every clock function and default of the statement answers (fork issue #222)
      final Parameters timed = parameters.at(TransactionClock.now(database), files);
      if (statement instanceof DeclareStatement declare)
        return declare(declare, state, timed);
      if (statement instanceof FetchStatement fetch)
        return fetch(fetch, state, files);
      if (statement instanceof CloseStatement close)
        return close(close, state);
      if (statement instanceof DiscardSequencesStatement) {
        SessionSequences.clear();
        return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("DISCARD SEQUENCES"))).rowless()
            .withAffectedRows(0);
      }
      if (statement instanceof ExplainWriteStatement explain)
        return explain(new WritePlanner(database, catalog(), timed).plan(explain.statement()).steps());
      if (statement instanceof SetConstraintsStatement constraints) {
        SetConstraintsPlan.run(database, constraints);
        return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("SET CONSTRAINTS"))).rowless()
            .withAffectedRows(0);
      }
      if (statement instanceof WriteStatement write)
        return inSessionZone(new WritePlanner(database, catalog(), timed).plan(write).execute(database));
      final SelectPlanner planner = new SelectPlanner(database, readCatalog(), timed).scanningInParallel(scans);
      if (statement instanceof ExplainStatement explain) {
        final QueryPlan explained = planner.planQuery(explain.select());
        return explain(explained.steps(), explained.warnings());
      }
      final QueryPlan plan = planner.planQuery(statement);
      // a join that no edge, link or index supports: one warning in the log for each distinct statement (fork issue #9)
      if (!plan.warnings().isEmpty() && database.getConfiguration().getValueAsBoolean(GlobalConfiguration.POSTGRESQL_JOIN_WARNING))
        JoinWarnings.shared().warn(database.getName(), AstPrinter.fingerprint(statement), plan.warnings());
      final PostgreSQLResultSet answer = inSessionZone(plan.execute(database));
      // the end of a query that was too short to be asked before, but one that writes has committed
      if (!(statement instanceof WithStatement with && with.modifiesData()))
        StatementGuard.current().check();
      return answer.outliveStatement();
    } catch (final RuntimeException | StackOverflowError thrown) {
      final RuntimeException e = WriteErrors.asException(thrown);
      // not for a statement of a nested transaction, which is rolled back by itself, as to a savepoint (fork issue #751). The block
      // is the outermost transaction: BEGIN opens none inside another. A nested one that changed the schema fails the block when
      // it is rolled back, see owed()
      if (state.open && !state.failed && database.isTransactionActive() && levels <= 1)
        state.failed = true;
      throw ReadPermission.answer(database, StatementGuard.current().translate(e));
    } finally {
      StatementGuard.end(outer);
    }
  }

  /**
   * As in PostgreSQL, a table is not changed, emptied or dropped while a deferred check of a foreign key still waits for it
   * (fork issue #958).
   */
  private void refuseWhileChecksWait(final Statement statement) {
    final String command;
    final List<List<Name>> tables;
    switch (statement) {
    case AlterTableStatement alter -> {
      command = "ALTER TABLE";
      tables = List.of(alter.table());
    }
    case TruncateStatement truncate -> {
      command = "TRUNCATE";
      tables = truncate.tables().stream().map(TableReference.Table::name).toList();
    }
    case DropStatement drop when drop.kind() == DropStatement.Kind.TABLE -> {
      command = "DROP TABLE";
      tables = drop.names();
    }
    default -> {
      return;
    }
    }
    for (final List<Name> written : tables) {
      // resolved as the statement resolves it; a name that finds nothing goes on to its own error
      final Table table = catalog().findTable(CreateTablePlan.identifier(written.getLast()));
      if (table != null && database instanceof DatabaseInternal internal
          && internal.getTransaction().hasDeferredChecks(table.documentType().getName()))
        throw new PostgreSQLEvaluationException("55006",
            "cannot " + command + " \"" + table.name() + "\" because it has pending trigger events");
    }
  }

  /**
   * The answer of a statement with every {@code timestamptz} at the offset of the session's time zone, which is how a server
   * writes it (fork issue #270). The rows are changed when they are taken, so that inside a statement an instant has one form, but
   * the zone is the one of now: a later {@code SET} does not change the answer.
   */
  private static PostgreSQLResultSet inSessionZone(final PostgreSQLResultSet answer) {
    final ZoneId zone = SessionTimeZone.ofInstants();
    return answer.shown("timestamptz", value -> SessionTimeZone.shownValue(value, zone));
  }

  /**
   * What the current transaction owes the schema, made at its first change. The transaction tells how it ended while the database
   * is locked for that, where no schema change can be made, so what is owed is only noted there and done by {@link #settle}. A
   * conclusion that is neither a commit nor a rollback, and a transaction of a thread that died, leave the changes in place.
   */
  private Owed owed() {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    Owed owed = null;
    // every level has one, so that each hands on what the levels inside it leave
    for (int level = 0; level < context.getTransactionDepth(); level++) {
      final TransactionContext transaction = context.getTransactionAt(level);
      if (!transaction.isActive())
        // one that has ended and runs its callbacks, in which the ones above it began
        continue;
      if (transaction.getAttachment(OWED) instanceof Owed there) {
        owed = there;
        continue;
      }
      owed = new Owed(transaction, owed);
      if (transaction.hasSavepoints())
        // no rollback to a savepoint takes it away: it takes back changes in it
        transaction.setAttachmentOutsideStatements(OWED, owed);
      else
        transaction.setAttachment(OWED, owed);
      owed.block.schemaChanges++;
    }
    return owed;
  }

  /**
   * For {@link Savepoints}, after the transaction was rolled back to a savepoint: takes back the schema changes made since.
   *
   * @throws RuntimeException when one cannot be taken back: the transaction can then only be rolled back
   */
  static void takeBackToSavepoint(final Database database) {
    if (((DatabaseInternal) database).getTransaction().getAttachment(OWED) instanceof Owed owed)
      owed.takeBackToSavepoint();
  }

  /**
   * For {@code DROP SEQUENCE}, {@code DROP VIEW}, and {@code DROP TYPE} (fork issues #918 and #936), ahead of the drop: in a
   * transaction, the name stays taken for every other one until it has ended and what it owes the schema is done.
   */
  public static void holdName(final Database database, final String name) {
    hold(database, name);
  }

  private static void hold(final Database database, final Object name) {
    if (database.isTransactionActive() && database instanceof DatabaseInternal internal
        && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine) {
      final Owed owed = engine.owed();
      Owed outermost = owed;
      while (outermost.outer != null)
        outermost = outermost.outer;
      final Owed holder = outermost;
      final boolean[] added = new boolean[1];
      engine.heldNames.compute(name, (key, holders) -> {
        final Set<Owed> kept = holders != null ? holders : ConcurrentHashMap.newKeySet();
        added[0] = kept.add(holder);
        return kept;
      });
      // noted before the take-back of the drop, so that it runs after it
      if (added[0])
        owed.add(Change.anyway(null, new Release(engine.heldNames, name, holder)));
    }
  }

  /** What the name of a dropped type is held under: it is no name of a relation (fork issue #951). No name starts with NUL. */
  private static final String TYPE_HELD = "\u0000";

  // DROP TABLE can set the table aside and free its index names. The type's own hash depends on
  // its mutable name, so identify it by instance through renames and release of the hold.
  private record PendingIndex(DocumentType table, String name) {
    @Override
    public boolean equals(final Object other) {
      return other instanceof PendingIndex index && table == index.table && name.equals(index.name);
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(table) + name.hashCode();
    }
  }

  public static void holdPendingIndex(final Database database, final DocumentType table, final String name) {
    hold(database, new PendingIndex(table, name));
  }

  /** ALTER TABLE can restore the entire index declaration on rollback. No SQL name contains NUL. */
  public static void holdPendingAlter(final Database database, final DocumentType table) {
    holdPendingIndex(database, table, TYPE_HELD);
  }

  private static boolean sharesIndexes(final DocumentType a, final DocumentType b) {
    return a == b || inheritsFrom(a, b) || inheritsFrom(b, a);
  }

  // isSubTypeOf(String) also matches aliases and names that differ only by case.
  private static boolean inheritsFrom(final DocumentType child, final DocumentType parent) {
    if (child.getSuperTypes().isEmpty())
      return false;
    final Set<DocumentType> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    final Deque<DocumentType> todo = new ArrayDeque<>(child.getSuperTypes());
    while (!todo.isEmpty()) {
      final DocumentType next = todo.removeFirst();
      if (next == parent)
        return true;
      if (seen.add(next))
        todo.addAll(next.getSuperTypes());
    }
    return false;
  }

  // Register before looking up an index. A foreign key must protect its parent from the first lookup
  // until the declaration is installed, even while the child builds its own index or scans its rows.
  public static final class IndexGuard implements AutoCloseable {
    private final Database database;
    private final Set<DocumentType> held = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<DocumentType> reading = Collections.newSetFromMap(new IdentityHashMap<>());
    private PostgreSQLQueryEngine engine;

    public IndexGuard(final Database database) {
      this.database = database;
    }

    public void hold(final String name, final DocumentType table) {
      acquire(name, table, false);
    }

    public void reference(final String name, final DocumentType table) {
      acquire(name, table, true);
    }

    private void acquire(final String name, final DocumentType table, final boolean shared) {
      if (engine == null)
        engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine(ENGINE_NAME);
      synchronized (engine.building) {
        for (final DocumentType busy : engine.building.keySet())
          if (!held.contains(busy) && sharesIndexes(busy, table))
            throw new PostgreSQLEvaluationException("55P03", "an index is being changed on the table");
        if (shared) {
          if (!held.contains(table) && reading.add(table))
            engine.referencing.merge(table, 1, Integer::sum);
        } else {
          for (final DocumentType busy : engine.referencing.keySet())
            if (sharesIndexes(busy, table))
              throw new PostgreSQLEvaluationException("55P03", "a foreign key is being declared on the index");
          held.add(table);
          engine.building.put(table, Thread.currentThread());
        }
      }
      // A catalog snapshot can predate a DROP followed by CREATE under the same name.
      if (database.getSchema().getTypeOrNull(name) != table)
        throw new PostgreSQLEvaluationException("55P03", "the table changed during schema lookup");
    }

    @Override
    public void close() {
      if (engine != null)
        synchronized (engine.building) {
          for (final DocumentType table : reading)
            engine.referencing.compute(table, (key, count) -> count == 1 ? null : count - 1);
          reading.clear();
          held.forEach(engine.building::remove);
          held.clear();
        }
    }
  }

  public static PostgreSQLResultSet withIndexGuard(final Database database, final Map<String, DocumentType> tables,
      final Supplier<PostgreSQLResultSet> build) {
    try (final IndexGuard indexes = new IndexGuard(database)) {
      tables.forEach(indexes::hold);
      return build.get();
    }
  }

  /** A constraint, column change, or second index name can also reuse or replace the same physical index. */
  public static void requireSettledIndexes(final Database database, final DocumentType table) {
    if (database instanceof DatabaseInternal internal
        && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine) {
      synchronized (engine.building) {
        for (final var entry : engine.building.entrySet())
          if (entry.getValue() != Thread.currentThread() && sharesIndexes(entry.getKey(), table))
            throw new PostgreSQLEvaluationException("55P03", "an index is being built on the table");
      }
      // Even the session that issued a failed ALTER must wait when its undo was deferred.
      // It will restore the old index declarations at either commit or rollback.
      if (database.isTransactionActive()) {
        final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
        for (int level = context.getTransactionDepth() - 1; level >= 0; level--) {
          final TransactionContext transaction = context.getTransactionAt(level);
          if (transaction.isActive() && transaction.getAttachment(OWED) instanceof Owed owed)
            for (final Change change : owed.changes)
              if (change.finish() instanceof UndoFailedAlter && sharesIndexes(change.table(), table))
                throw new PostgreSQLEvaluationException("55P03", "the table awaits rollback of a failed ALTER TABLE");
        }
      }
      for (final Object key : engine.heldNames.keySet())
        if (key instanceof PendingIndex pending && sharesIndexes(pending.table(), table))
          requireSettledIndex(database, pending.table(), pending.name());
    }
  }

  /** Track an index rename or a declaration removed by DROP COLUMN (null), and restore it on rollback. */
  public static Runnable trackIndexRename(final Database database, final DocumentType table, final String from, final String to) {
    for (final CreateIndexPlan plan : pendingIndexes(database, table, true))
      if (plan.rename(from, to))
        return () -> plan.rename(to, from);
    return () -> { };
  }

  /**
   * A new table can survive rollback when another session writes to it. Its foreign keys and link
   * endpoints must not depend on a unique index that the same rollback would remove (fork issue #1007).
   * A new table owns its indexes, so only a physical build on an existing table counts here.
   */
  public static Set<DocumentType> pendingKeyOwners(final Database database, final DocumentType table, final List<String> order) {
    final Set<DocumentType> owners = new HashSet<>();
    for (final CreateIndexPlan plan : pendingIndexes(database, table, false))
      if (plan.builtUniqueKey(order))
        owners.add(plan.changed());
    return owners;
  }

  private static List<CreateIndexPlan> pendingIndexes(final Database database, final DocumentType table, final boolean rename) {
    if (!database.isTransactionActive())
      return List.of();
    final List<CreateIndexPlan> plans = new ArrayList<>();
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    for (int level = context.getTransactionDepth() - 1; level >= 0; level--) {
      final TransactionContext transaction = context.getTransactionAt(level);
      if (transaction.isActive() && transaction.getAttachment(OWED) instanceof Owed owed)
        for (final Change change : owed.changes.reversed()) {
          final Runnable back = rename && change.back() instanceof ToSavepoint savepoint ? savepoint.back() : change.back();
          if (back instanceof UndoIndex undo && (change.table() == table || !rename && inheritsFrom(table, change.table())))
            plans.add(undo.plan());
        }
    }
    return plans;
  }

  public static void requireSettledIndex(final Database database, final DocumentType table, final String name) {
    if (heldByAnother(database, new PendingIndex(table, name)))
      // A caller who supplied a physical name need not have permission to read the declaration.
      throw new PostgreSQLEvaluationException("55P03", "index is being changed by another transaction");
  }

  /** As {@link #holdName}, for the name of a type, which an index may take. */
  public static void holdTypeName(final Database database, final String name) {
    holdName(database, TYPE_HELD + name);
  }

  /** Whether another transaction than the current one dropped a relation or a type of this name and has not ended. */
  public static boolean isNameHeld(final Database database, final String name) {
    return isRelationNameHeld(database, name) || isRelationNameHeld(database, TYPE_HELD + name);
  }

  /** As {@link #isNameHeld}, without the types: for the name of an index. */
  public static boolean isRelationNameHeld(final Database database, final String name) {
    return heldByAnother(database, name);
  }

  private static boolean heldByAnother(final Database database, final Object name) {
    if (!(database instanceof DatabaseInternal internal
        && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine))
      return false;
    final Set<Owed> holders = engine.heldNames.get(name);
    if (holders == null)
      return false;
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
    // Match owed(): an after-completion callback can start a transaction above one that has ended.
    if (context != null)
      for (int level = 0; level < context.getTransactionDepth(); level++) {
        final TransactionContext transaction = context.getTransactionAt(level);
        if (transaction.isActive()) {
          final Object own = transaction.getAttachment(OWED);
          return holders.stream().anyMatch(holder -> holder != own);
        }
      }
    return !holders.isEmpty();
  }

  /**
   * Refuses a name that {@link #isNameHeld is held}. For the statements that create something, ahead of their
   * {@code IF NOT EXISTS}: the drop may commit, and then there is nothing of the name.
   */
  public static void requireNameNotHeld(final Database database, final String name) {
    if (isNameHeld(database, name))
      throw PostgreSQLEvaluationException.heldName(name);
  }

  /** Notes how to take back a change of the current transaction. */
  /**
   * The empty join tables that the foreign keys of the statement refer to, turned into tables of nodes (fork issue #1138): a
   * block that rolls back takes that back, and its commit drops the link tables.
   */
  private List<JoinTableToNodes.Converted> joinTablesToNodes(final Statement statement, final List<String> told) {
    final List<JoinTableToNodes.Converted> converted = JoinTableToNodes.convert(database, statement, told);
    if (database.isTransactionActive())
      for (final JoinTableToNodes.Converted each : converted) {
        final Owed owed = owed();
        owed.add(new Change(() -> JoinTableToNodes.takeBack(database, each), () -> TablesSetAside.drop(database, each.hidden()),
            database.getSchema().getType(each.hidden()), false, false));
        Owed outermost = owed;
        while (outermost.outer != null)
          outermost = outermost.outer;
        TablesSetAside.markAtCommit(database, outermost.transaction, each.hidden());
      }
    return converted;
  }

  private static List<String> joined(final List<String> first, final List<String> then) {
    final List<String> all = new ArrayList<>(first);
    all.addAll(then);
    return all;
  }

  private void takenBackBy(final Runnable back) {
    owed().add(Change.takenBackBy(null, back));
  }

  private void refuseCommit(final TransactionContext transaction) {
    if (transaction.isActive())
      transaction.addBeforeCommitCallbackIfAbsent(REFUSE, () -> {
        // a commit drops its callbacks before it runs them: a second try is refused as the first was
        refuseCommit(transaction);
        throw new PostgreSQLEvaluationException("25P02", "current transaction is aborted: a nested transaction that changed the"
            + " schema was rolled back, so this one cannot commit");
      });
  }

  /**
   * A count that grows with every transaction of this session that changes the schema. A block nested in another transaction is
   * not run again when it grew: its changes are only taken back when the enclosing transaction has ended (fork issue #751).
   */
  public static int schemaChangesOfSession(final Database database) {
    return database instanceof DatabaseInternal internal
        && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine ? engine.block().schemaChanges : 0;
  }

  /**
   * For {@code commit()} and {@code rollback()} of the database (fork issues #831 and #839): a transaction ended from Java may have
   * no statement after it to finish its schema changes, or to take them back. Asked before the transaction ends; what it returns is
   * told after that, once the database lock is released, what the call threw, or {@code null}.
   *
   * @param replicated whether a {@code commit()} of high availability ends it
   * @param commits whether a {@code commit()} ends it, and not a {@code rollback()}
   * @param now asked then, whether the caller can do what is owed, which is left to a later statement otherwise
   *
   * @return {@code null} when nothing is to be told: {@code transaction} and those around it changed no schema, or a call around this
   * one ends it
   */
  public static Consumer<Throwable> endOf(final TransactionContext transaction, final boolean replicated,
      final boolean commits, final BooleanSupplier now) {
    final Consumer<Throwable> rows = commits ? keepBesideRows(transaction) : null;
    if (!(transaction.getAttachment(OWED) instanceof Owed owed) || owed.driven)
      return rows;
    owed.driven = true;
    owed.replicated = replicated;
    if (owed.outer != null) {
      owed.changes.replaceAll(change -> change.withRowsOf(transaction));
      // A table with independently committed rows survives an outer rollback. Later builds need their own undo.
      owed.created.keySet().removeIf(table -> writesTo(transaction, table));
    } else if (replicated) {
      boolean witnessed = false;
      try {
        owed.witnessCommit();
        witnessed = true;
      } finally {
        // an Error: the commit does not run, so nothing will tell how it ended, and the rollback has to do
        if (!witnessed) {
          owed.driven = false;
          owed.replicated = false;
        }
      }
    }
    final Consumer<Throwable> end = failure -> owed.end(failure, now);
    return rows == null ? end : rows.andThen(end);
  }

  /**
   * The rows that a nested level commits are there for good, whatever the transaction around it does. So what an enclosing level
   * changed of their table has to stay beside them (fork issue #899), as what the level changed itself does. It stays unless the
   * level is known not to have committed.
   *
   * @return what to tell how the commit of {@code transaction} ended, {@code null} when no enclosing level has anything to keep
   */
  private static Consumer<Throwable> keepBesideRows(final TransactionContext transaction) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(
        transaction.getDatabase().getDatabasePath());
    if (context == null)
      return null;
    // a batch that makes relationships writes the referring rows, which the take-back of the foreign key changes back: of it, only
    // the rows that triggers and listeners wrote are there to stay beside (fork issue #1137)
    final Set<Integer> ofCallers = ForeignKeyRelationships.callerRowsOfBatch();
    final Predicate<DocumentType> written = table -> ofCallers == null ? writesTo(transaction, table) :
        table.getBucketIds(true).stream().anyMatch(ofCallers::contains);
    // what the level wrote can only be asked while it is open
    final Map<Owed, Map<Change, Change>> kept = new IdentityHashMap<>();
    final Map<Owed, List<DocumentType>> filled = new IdentityHashMap<>();
    for (int level = context.getTransactionDepth() - 2; level >= 0; level--)
      if (context.getTransactionAt(level).getAttachment(OWED) instanceof Owed enclosing) {
        for (final Change change : enclosing.changes)
          if (change.alters() && written.test(change.table()))
            kept.computeIfAbsent(enclosing, owed -> new IdentityHashMap<>()).put(change, change.staying());
        for (final DocumentType table : enclosing.created.keySet())
          if (written.test(table))
            filled.computeIfAbsent(enclosing, owed -> new ArrayList<>()).add(table);
      }
    if (kept.isEmpty() && filled.isEmpty())
      return null;
    // a callback of another that fails after the commit makes the commit throw as well
    final boolean[] committed = new boolean[1];
    transaction.addAfterCommitCallback(() -> committed[0] = true);
    return failure -> {
      if (committed[0] || failure == null || failure instanceof TransactionCommittedRemotelyException || isUnknownOutcome(failure)) {
        kept.forEach((enclosing, changes) -> enclosing.changes.replaceAll(change -> changes.getOrDefault(change, change)));
        filled.forEach((enclosing, tables) -> tables.forEach(enclosing.created::remove));
      }
    };
  }

  private static boolean isUnknownOutcome(final Throwable failure) {
    return failure instanceof Error || CauseChain.contains(failure, TransactionOutcomeUnknownException.class);
  }

  /**
   * Runs {@code entry}, unless another thread has, and nothing that other transactions owe. That thread holds {@link #settling}
   * until it has run it, so either way it is done on return. The caller holds no database lock.
   */
  private void finishOwn(final Steps entry) {
    // as for the save of the schema at the end of a transaction: a commit cancelled late leaves the thread interrupted
    final boolean interrupted = Thread.interrupted();
    settling.lock();
    try {
      if (ended.remove(entry))
        runOrKeep(entry, ended::add);
    } finally {
      settling.unlock();
      if (interrupted)
        Thread.currentThread().interrupt();
    }
  }

  /**
   * A table that {@code CREATE TABLE} made in a transaction is there, and other sessions see it, as soon as it has run. When that
   * transaction does not commit, the table is dropped if it holds no record (fork issue #229).
   */
  private void dropIfRolledBack(final DocumentType table) {
    final Owed owed = owed();
    final Change change = Change.takenBackBy(table, dropIfEmpty(table));
    owed.created.put(table, change);
    owed.add(change);
  }

  /**
   * For a server that rolls a transaction back itself, as the PostgreSQL protocol does for {@code ROLLBACK}, for an error and for
   * a connection that ends: takes back the schema changes of the transaction. Nothing is thrown.
   */
  public static void afterRollback(final Database database) {
    afterEnd(database);
  }

  /**
   * For a server that commits a transaction itself, as the PostgreSQL protocol does at a {@code Sync} and at the end of a message:
   * finishes the schema changes of the transaction, such as the drop of a table that a message set aside (fork issue #339).
   * Nothing is thrown.
   */
  public static void afterCommit(final Database database) {
    afterEnd(database);
  }

  /** {@code DISCARD ALL} closes every cursor of the session, those that hold too (fork issue #392). */
  public static void discardCursors(final Database database) {
    if (database instanceof DatabaseInternal internal && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine)
      engine.endHeld(engine.block());
  }

  /**
   * The columns of the cursor that {@code name} names for this session, or null when there is none. A cursor is a portal in
   * PostgreSQL, and a client that declared one describes it by name (psycopg's named cursor does).
   */
  public static List<PostgreSQLResultSet.Column> cursorColumns(final Database database, final String name) {
    if (database instanceof DatabaseInternal internal && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine) {
      final Cursor found = engine.cursorNamed(name, engine.block());
      return found == null ? null : found.columns();
    }
    return null;
  }

  private static void afterEnd(final Database database) {
    try {
      if (database instanceof DatabaseInternal internal
          && internal.getQueryEngine(ENGINE_NAME) instanceof PostgreSQLQueryEngine engine)
        engine.settle(false);
    } catch (final RuntimeException e) {
      LogManager.instance().log(PostgreSQLQueryEngine.class, Level.WARNING,
          "Cannot take back or finish the schema changes of a transaction that ended", e);
    }
  }

  /** Does what ended transactions owe the schema, that of the transaction that ended last first. */
  private void settle(final boolean early) {
    settle(early, false);
  }

  /** @param asks whether to ask for the outcome of commits that did not tell it */
  private void settle(final boolean early, final boolean asks) {
    // empty is read first: a thread that took the last entry holds the lock until it has run it
    if (database.isTransactionActive() || ended.isEmpty() && !settling.isLocked())
      return;
    // What is owed changes the schema, which waits for the database lock: a thread that holds that lock must not wait here for one
    // that waits for it. With the shared lock alone it could not change the schema either, so a later statement does it
    final RWLockContext lock = database.getEmbedded() instanceof RWLockContext context ? context : null;
    if (lock != null && lock.isLockedByCurrentThread()) {
      if (!lock.isWriteLockedByCurrentThread() || !settling.tryLock())
        return;
    } else if (!(Thread.currentThread() instanceof DatabaseAsyncExecutorImpl.AsyncThread))
      settling.lock();
    else if (!lockForWorker())
      // the thread that holds it does what is owed
      return;
    try {
      final List<Steps> later = new ArrayList<>();
      try {
        Steps next;
        while ((next = ended.pollLast()) != null)
          if ((asks || !next.asks) && (early || next.isDue()))
            runOrKeep(next, later::add);
          else
            later.add(next);
      } finally {
        later.forEach(ended::addFirst);
      }
    } finally {
      settling.unlock();
    }
  }

  /**
   * {@link #settling} for a worker of the asynchronous executor, which must not wait for ever: the thread that holds it may be
   * building an index, which waits for the workers (fork issue #824).
   */
  private boolean lockForWorker() {
    try {
      return settling.tryLock(WORKER_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Runs {@code steps}, which go to {@code keep} when something is left of them, after an {@link Error} too. */
  private static void runOrKeep(final Steps steps, final Consumer<Steps> keep) {
    boolean left = true;
    try {
      left = steps.run();
    } finally {
      if (left)
        keep.accept(steps);
    }
  }

  private static boolean changesSchema(final Statement statement) {
    return statement instanceof CreateTableStatement || statement instanceof CreateTableAsStatement
        || statement instanceof CreateViewStatement || statement instanceof CreateSequenceStatement
        || statement instanceof AlterSequenceStatement || statement instanceof CreateTypeStatement
        || statement instanceof AlterTypeStatement || statement instanceof CreateIndexStatement
        || statement instanceof AlterTableStatement || statement instanceof AlterOwnerStatement
        || statement instanceof AlterRenameStatement
        || statement instanceof DropStatement || statement instanceof TruncateStatement || statement instanceof CommentStatement;
  }

  private Runnable dropIfEmpty(final DocumentType table) {
    // kept for a second try, which finds no table any more to ask
    final List<String> counters = new ArrayList<>();
    return () -> {
      // no commit comes between the look and the drop: a table that another session has written by now stays
      database.executeInWriteLock(() -> {
        final Schema schema = database.getSchema();
        final String name = table.getName();
        if (schema.existsType(name) && schema.getType(name) == table && database.countType(name, false) == 0) {
          final List<String> keys = Sequences.keysOf(table);
          schema.dropType(name);
          counters.addAll(keys);
        }
        return null;
      });
      Sequences.drop(database, counters);
    };
  }

  /** Does {@code step}, for which no transaction is open, now or before a later statement. */
  private void complete(final Runnable step) {
    final Steps steps = new Steps(new ArrayDeque<>(List.of(new Step(null, step))));
    if (steps.run())
      ended.add(steps);
  }

  /**
   * {@code CREATE INDEX CONCURRENTLY} builds the index as {@code CREATE INDEX} does, and is refused as PostgreSQL refuses it, with
   * SQLSTATE {@code 25001} before anything is looked up (fork issue #380): in a block of {@code BEGIN} or of the caller, in a
   * simple query message with several statements, after writes of a run of messages before one {@code Sync}, and when statements
   * follow it in such a run. PostgreSQL runs one that comes first in a run and keeps its index when a later statement fails; the
   * language refuses it, because that failure would take the index back. One that follows only reads of
   * its run runs, where PostgreSQL refuses it: nothing is attached to the transaction to say that a read ran, because that would
   * keep the database from taking back a failed statement of the caller's transaction.
   */
  private void requireOutsideBlock(final Block state) {
    if (!database.isTransactionActive())
      return;
    final TransactionContext transaction = database.getTransaction();
    if (state.open || !transaction.isImplicit() || transaction.hasChanges()
        || Boolean.TRUE.equals(transaction.getAttachment(FOLLOWED)))
      throw new PostgreSQLEvaluationException("25001", "CREATE INDEX CONCURRENTLY cannot run inside a transaction block");
  }

  private void checkIndexScope(final Block state, final DocumentType table, final CreateIndexStatement create) {
    // A leader change can reload the schema, replacing the type that owns the pending index.
    // Keep the old restriction on clusters until the undo can follow that change safely.
    if (database.isTransactionActive() && (state.open || !database.getTransaction().isImplicit())
        && database.getSchema().getEmbedded().isReplicatedNode() && !createdByTransaction(table))
      throw new PostgreSQLFeatureNotSupportedException("CREATE INDEX on an existing table inside a transaction block is not"
          + " supported by the postgresql language on a high availability cluster (" + create.position() + ")",
          "Create the index outside the transaction on the leader");
  }

  // Unique builds inspect committed rows before applying the caller's changes. On a populated table that can
  // both reject a key that the migration just removed and miss a conflict until commit.
  private void checkIndexBuild(final DocumentType table, final CreateIndexStatement create) {
    // Only the target database's own workers would wait for themselves. Do not start a pool to check.
    final DatabaseAsyncExecutorImpl executor = database.getEmbedded() instanceof LocalDatabase local ? local.getAsyncIfExists() : null;
    if (executor != null && executor.isCurrentThreadOneOfMyWorkers())
      throw new PostgreSQLFeatureNotSupportedException("CREATE INDEX in an asynchronous transaction is not supported by the"
          + " postgresql language (" + create.position() + ")", "Build the index synchronously outside the asynchronous transaction");
    if (!database.isTransactionActive())
      return;
    final IntHashSet buckets = new IntHashSet();
    table.getBucketIds(true).forEach(buckets::add);
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final boolean newTable = createdByTransaction(table);
    for (int level = 0; level < context.getTransactionDepth(); level++) {
      final TransactionContext transaction = context.getTransactionAt(level);
      if (!transaction.isActive())
        continue;
      // A nested build cannot see an enclosing level's pending rows. A later write there can also
      // make the same commit fail on every retry when the engine reconciles the newly registered index.
      if (level < context.getTransactionDepth() - 1 && transaction.hasChangesInFiles(buckets))
        throw new PostgreSQLFeatureNotSupportedException("CREATE INDEX after changing rows of the table in an enclosing"
            + " transaction is not supported by the postgresql language (" + create.position() + ")",
            "Build the index in the transaction that changed the rows or commit the changes first");
      if (newTable)
        continue;
      if (create.unique() && transaction.hasChangesInFiles(buckets))
        throw new PostgreSQLFeatureNotSupportedException("CREATE UNIQUE INDEX after changing rows of an existing table in the"
            + " same transaction is not supported by the postgresql language (" + create.position() + ")",
            "Commit the row changes before creating the unique index");
      // Removing files after a failed build invalidates the statement journal if any index entries are queued.
      if (transaction.hasSavepoints() && (!transaction.getIndexChanges().isEmpty() || transaction.hasChangesInFiles(buckets)))
        throw new PostgreSQLFeatureNotSupportedException("CREATE INDEX with pending writes that can affect a savepoint"
            + " is not supported by the postgresql language (" + create.position() + ")",
            "Commit the row changes before building the index");
    }
  }

  /** The current level may be building an index on a table made in an enclosing level. */
  private boolean createdByTransaction(final DocumentType table) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    for (int level = context.getTransactionDepth() - 1; level >= 0; level--) {
      final TransactionContext transaction = context.getTransactionAt(level);
      if (transaction.isActive() && transaction.getAttachment(OWED) instanceof Owed owed && owed.created.containsKey(table))
        return true;
    }
    return false;
  }

  private boolean hasIndexSavepoint() {
    for (Owed level = owed(); level != null; level = level.outer)
      if (level.transaction.hasSavepoints())
        return true;
    return false;
  }

  private static boolean writes(final Statement statement) {
    return statement instanceof WriteStatement || statement instanceof WithStatement with && with.modifiesData()
        || statement instanceof CreateTableStatement || statement instanceof CreateIndexStatement
        || statement instanceof CreateViewStatement || statement instanceof CreateTypeStatement
        || statement instanceof AlterTypeStatement || statement instanceof CreateTableAsStatement
        || statement instanceof CreateSequenceStatement || statement instanceof AlterSequenceStatement
        || statement instanceof AlterOwnerStatement || statement instanceof AlterTableStatement || statement instanceof DropStatement
        || statement instanceof AlterRenameStatement
        || statement instanceof TruncateStatement || statement instanceof CommentStatement;
  }

  private TransactionContext outermostTransaction() {
    return outermostTransaction(database);
  }

  private static TransactionContext outermostTransaction(final Database database) {
    return DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).getTransactionAt(0);
  }

  /** The wire protocol handles BEGIN itself. Keep its mode on the same transaction as an embedded BEGIN. */
  public static void markTransactionReadOnly(final Database database) {
    final TransactionContext transaction = outermostTransaction(database);
    // Repeating BEGIN READ ONLY must not narrow a mode already set in an enclosing block.
    if (transaction.getAttachment(READ_ONLY) == null)
      transaction.setAttachmentOutsideStatements(READ_ONLY, transaction.getSavepointDepth());
  }

  /** A SELECT can also write, for example when it evaluates nextval(). */
  public static boolean isReadOnlyTransaction(final Database database) {
    return database.isTransactionActive() && outermostTransaction(database).getAttachment(READ_ONLY) != null;
  }

  /** The wire block has ended, but a transaction another language nested inside it can outlive it. */
  public static void endReadOnlyWireBlock(final Database database) {
    if (isReadOnlyTransaction(database))
      outermostTransaction(database).setAttachmentOutsideStatements(READ_ONLY, null);
  }

  /** Mode to restore when rebuilding the transaction without its savepoints. */
  public static boolean isOuterBlockReadOnly(final Database database) {
    return database.isTransactionActive() && Integer.valueOf(0).equals(outermostTransaction(database).getAttachment(READ_ONLY));
  }

  /** Both RELEASE and ROLLBACK TO end the target subtransaction. Only the latter starts it again. */
  static void restoreTransactionMode(final TransactionContext transaction, final boolean rollback) {
    if (transaction.getAttachment(READ_ONLY) instanceof Integer depth
        && depth > transaction.getSavepointDepth() - (rollback ? 1 : 0))
      transaction.setAttachmentOutsideStatements(READ_ONLY, null);
  }

  /**
   * {@code BEGIN}: opens a transaction when the caller has none, else goes on in the caller's. Refused where what it opens or
   * marks would not be the caller's to end (fork issue #934): in an HTTP request without a session and in a transaction a server
   * opened around one request, both gone with the request, and on a thread of the asynchronous executor, whose transaction takes
   * the statements of other callers too. The PostgreSQL protocol runs its transaction statements itself.
   */
  private ResultSet begin(final TransactionStatement statement, final Block state) {
    final Database.TRANSACTION_ISOLATION_LEVEL level = statement.isolation();
    final boolean active = database.isTransactionActive();
    final String protocol = ProtocolContext.get();
    if (!"postgres".equals(protocol) && (Thread.currentThread() instanceof DatabaseAsyncExecutorImpl.AsyncThread
        || "http".equals(protocol) && !SessionState.current().ofServer() || active && outermostTransaction().isImplicit()))
      throw new PostgreSQLFeatureNotSupportedException("BEGIN cannot open a transaction here: the transaction of this request ends"
          + " with it, or is not its own (" + statement.position() + ")", "Open one with the transaction call of your client (over"
          + " HTTP, POST /api/v1/begin/{database} and the arcadedb-session-id header it answers), and send the statement in it");
    if (!active) {
      final DatabaseInternal transactions = database.getWrappedDatabaseInstance();
      if (level == null)
        transactions.begin();
      else
        transactions.begin(level);
      state.open = true;
      // tells the transaction of the block from a later one of the caller (fork issue #836)
      database.getTransaction().setAttachment(BLOCK, state);
      // the clock of the transaction is read now
      TransactionClock.now(database);
    } else {
      final TransactionContext transaction = outermostTransaction();
      if (level != null && level != transaction.getIsolationLevel())
        throw new PostgreSQLEvaluationException("25001", "the isolation level of a transaction that is open cannot change ("
            + statement.position() + ")" + PostgreSQLError.HINT
            + "Give the level as isolationLevel to /api/v1/begin, or to database.begin()");
    }
    if (Boolean.TRUE.equals(statement.readOnly()))
      markTransactionReadOnly(database);
    else if (Boolean.FALSE.equals(statement.readOnly()) && isReadOnlyTransaction(database))
      // PostgreSQL lifts it only before the first query, which is not tracked here
      throw new PostgreSQLEvaluationException("25001", "a read-only transaction cannot be made read-write (" + statement.position()
          + ")" + PostgreSQLError.HINT + "End it, and begin another one");
    state.failed = false;
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("BEGIN"))).rowless().withAffectedRows(0);
  }

  /**
   * {@code BEGIN} ({@link #begin}) opens the transaction of the database, {@code COMMIT} commits it and {@code ROLLBACK} rolls it back; the
   * answer has no column and no row. As in PostgreSQL, a {@code BEGIN} inside a transaction, and a {@code COMMIT} or a
   * {@code ROLLBACK} with none, change nothing and are no error. A commit that the engine refuses because another transaction
   * changed a record first is SQLSTATE {@code 40001} (serialization_failure), which a client answers by running the block
   * again; the transaction is rolled back and the block is over.
   */
  private ResultSet transaction(final TransactionStatement.Kind kind, final Block state) {
    // the wrapper of the database ends the transaction, so a high availability server replicates what a COMMIT wrote
    final DatabaseInternal transactions = database.getWrappedDatabaseInstance();
    switch (kind) {
    case BEGIN, SAVEPOINT, RELEASE, ROLLBACK_TO -> throw new IllegalStateException(kind + " is run elsewhere");
    case COMMIT -> {
      // in a nested level the statement ends that level only: the block goes on
      if (database.getNestedTransactions() <= 1) {
        state.open = false;
        state.failed = false;
      }
      if (database.isTransactionActive()) {
        final int levels = database.getNestedTransactions();
        try {
          transactions.commit();
        } catch (final RuntimeException e) {
          // not the level around the one that failed, which the commit may have ended already
          if (database.isTransactionActive() && database.getNestedTransactions() == levels) {
            try {
              transactions.rollback();
            } catch (final RuntimeException suppressed) {
              e.addSuppressed(suppressed);
            }
          }
          settle(false);
          throw WriteErrors.translate(e, database);
        }
        settle(false);
      }
    }
    case ROLLBACK -> {
      if (database.getNestedTransactions() <= 1) {
        state.open = false;
        state.failed = false;
      }
      if (database.isTransactionActive())
        transactions.rollback();
      settle(false);
    }
    }
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(kind.name()))).withAffectedRows(0);
  }

  /**
   * {@code SAVEPOINT}, {@code RELEASE} and {@code ROLLBACK TO}, in a block that {@code BEGIN} or the caller opened. The PostgreSQL
   * protocol runs its own.
   */
  private ResultSet savepoint(final TransactionStatement statement, final Block state) {
    final String keywords = statement.kind().keywords();
    if (!database.isTransactionActive() || !state.open && database.getTransaction().isImplicit())
      throw new PostgreSQLEvaluationException("25P01", keywords + " can only be used in transaction blocks");
    database.getTransaction().runSavepointStatement(() -> {
      switch (statement.kind()) {
      case SAVEPOINT -> Savepoints.set(database, statement.savepoint());
      case RELEASE -> Savepoints.release(database, statement.savepoint());
      case ROLLBACK_TO -> Savepoints.rollbackTo(database, statement.savepoint());
      default -> throw new IllegalStateException("Not a savepoint statement: " + statement.kind());
      }
    });
    if (statement.kind() == TransactionStatement.Kind.ROLLBACK_TO)
      state.failed = false;
    final String tag = statement.kind() == TransactionStatement.Kind.ROLLBACK_TO ? "ROLLBACK" : statement.kind().name();
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(tag))).rowless().withAffectedRows(0);
  }

  // ------------------------------------------------------------------------------------------------ cursors (fork issue #392)

  /** The key under which a transaction keeps its cursors: they end with it, as in PostgreSQL. */
  private static final String CURSORS = "postgresql:cursors";

  @SuppressWarnings("unchecked")
  private Map<String, Cursor> cursorsOfTransaction(final boolean create) {
    if (!database.isTransactionActive())
      return null;
    final TransactionContext transaction = database.getTransaction();
    if (transaction.getAttachment(CURSORS) instanceof Map<?, ?> kept)
      return (Map<String, Cursor>) kept;
    if (!create)
      return null;
    final Map<String, Cursor> made = new LinkedHashMap<>();
    // the map is not what a failed statement or a savepoint takes back: a cursor declared after a savepoint has its own undo
    transaction.setAttachmentOutsideStatements(CURSORS, made);
    // after what a commit runs, so a cursor that holds is among the held ones by then
    transaction.addAfterCompletionCallbackIfAbsent(CURSORS, (TransactionContext.RunsWhereConcluded) () -> {
      for (final Cursor cursor : made.values())
        if (cursor.session().held.get(cursor.name()) != cursor)
          end(cursor);
    });
    return made;
  }

  private Cursor cursorNamed(final String name, final Block state) {
    final Map<String, Cursor> own = cursorsOfTransaction(false);
    final Cursor found = own == null ? null : own.get(name);
    return found != null ? found : state.held.get(name);
  }

  /**
   * {@code DECLARE}: the query runs now and its rows are kept, which is the snapshot that PostgreSQL gives a cursor. A cursor lives
   * in a transaction block, and ends with it, unless it is {@code WITH HOLD}.
   */
  private ResultSet declare(final DeclareStatement declare, final Block state, final Parameters timed) {
    final String name = declare.name().value();
    if (declare.binary())
      throw new PostgreSQLFeatureNotSupportedException("A BINARY cursor is not supported by the postgresql language ("
          + declare.position() + ")", "Declare it without BINARY: a driver asks for the binary format of each column itself");
    final boolean block = database.isTransactionActive() && (state.open || !database.getTransaction().isImplicit());
    if (!declare.hold() && !block)
      throw new PostgreSQLEvaluationException("25P01", "DECLARE CURSOR can only be used in transaction blocks");
    if (cursorNamed(name, state) != null)
      throw new PostgreSQLEvaluationException("42P03", "cursor \"" + name + "\" already exists");
    final QueryPlan plan = new SelectPlanner(database, readCatalog(), timed).planQuery(declare.query());
    final Cursor cursor = new Cursor(state, name, inSessionZone(plan.execute(database)).outliveStatement(),
        Boolean.FALSE.equals(declare.scroll()));
    cursors.add(cursor);
    if (block) {
      final Map<String, Cursor> own = cursorsOfTransaction(true);
      own.put(name, cursor);
      database.getTransaction().addSavepointUndo(() -> {
        if (own.remove(name, cursor))
          end(cursor);
      });
      if (declare.hold())
        // a cursor that holds is kept past the commit unless it was closed, and is gone with a transaction that does not commit
        database.getTransaction().addAfterCommitCallback(() -> {
          if (own.get(name) == cursor && !state.ended)
            state.held.put(name, cursor);
        });
    } else
      state.held.put(name, cursor);
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("DECLARE " + name))).rowless().withAffectedRows(0);
  }

  /** {@code FETCH} answers the rows that the cursor passes; {@code MOVE} passes them and answers none. */
  private ResultSet fetch(final FetchStatement fetch, final Block state, final TemporaryFiles files) {
    final String name = fetch.name().value();
    final Cursor cursor = cursorNamed(name, state);
    if (cursor == null)
      throw new PostgreSQLEvaluationException("34000", "cursor \"" + name + "\" does not exist");
    final PostgreSQLResultSet.Plan plan = new PostgreSQLResultSet.Plan(List.of((fetch.move() ? "MOVE " : "FETCH ") + name));
    // the rows are copied, as PostgreSQL does: they can be read after the cursor moved on or was closed
    final long before = cursor.position();
    final PostgreSQLResultSet answer;
    try {
      if (fetch.move())
        return new PostgreSQLResultSet(List.of(), plan).rowless().withAffectedRows(cursor.move(fetch, null));
      answer = PostgreSQLResultSet.stored(cursor.columns(), plan, rows -> cursor.move(fetch, rows), database, files);
    } catch (final RuntimeException e) {
      // the move is refused, or the copy could not be written: no row was answered
      cursor.moveBackTo(before);
      throw e;
    }
    // the cursor has moved past these rows, so none may be cut off at a default row limit, whether FETCH counted them or said ALL
    return answer.withStatementLimit(answer.countEntries()).withAffectedRows(answer.countEntries()).outliveStatement();
  }

  private ResultSet close(final CloseStatement close, final Block state) {
    final Map<String, Cursor> own = cursorsOfTransaction(false);
    if (close.name() == null) {
      if (own != null) {
        own.values().forEach(this::end);
        own.clear();
      }
      endHeld(state);
    } else {
      final String name = close.name().value();
      final Cursor closed = cursorNamed(name, state);
      if (own != null)
        own.remove(name);
      state.held.remove(name);
      if (closed != null)
        end(closed);
      else
        throw new PostgreSQLEvaluationException("34000", "cursor \"" + name + "\" does not exist");
    }
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("CLOSE"))).rowless().withAffectedRows(0);
  }

  private static String statementName(final Statement statement) {
    return switch (statement) {
      case InsertStatement ignored -> "INSERT";
      case UpdateStatement ignored -> "UPDATE";
      case DeleteStatement ignored -> "DELETE";
      case MergeStatement ignored -> "MERGE";
      case WithWriteStatement with -> statementName(with.write());
      case ExplainWriteStatement ignored -> "EXPLAIN of a write";
      case WithStatement with when with.modifiesData() -> "a WITH with " + statementName(with.firstWrite());
      case CreateTableStatement ignored -> "CREATE TABLE";
      case CreateIndexStatement ignored -> "CREATE INDEX";
      case CreateViewStatement ignored -> "CREATE VIEW";
      case CreateTableAsStatement ignored -> "CREATE TABLE AS";
      case CreateSequenceStatement ignored -> "CREATE SEQUENCE";
      case AlterSequenceStatement ignored -> "ALTER SEQUENCE";
      case AlterOwnerStatement alter -> "ALTER " + alter.kind();
      case AlterRenameStatement rename -> rename.index() ? "ALTER INDEX" : "ALTER VIEW";
      case CreateTypeStatement ignored -> "CREATE TYPE";
      case AlterTypeStatement ignored -> "ALTER TYPE";
      case AlterTableStatement ignored -> "ALTER TABLE";
      case DropStatement drop -> "DROP " + drop.kind();
      case TruncateStatement ignored -> "TRUNCATE TABLE";
      case CommentStatement ignored -> "COMMENT";
      case TransactionStatement transaction -> transaction.kind().keywords();
      case LockingSelectStatement locking -> "SELECT " + locking.clauses().get(0).mode().clause();
      // a locking clause below the top level, as in a WITH or a subquery, is named as PostgreSQL names it
      case Statement nested when locksRows(nested) -> statementName(LockingSelectStatement.placesIn(nested).stream()
          .filter(LockingSelectStatement.class::isInstance).map(LockingSelectStatement.class::cast).findFirst().orElseThrow());
      default -> throw new IllegalStateException("Not a write: " + statement);
    };
  }

  private PostgreSQLResultSet explain(final List<String> steps) {
    return explain(steps, List.of());
  }

  /** {@code EXPLAIN}: the plan, one line per row, and nothing is read or written. */
  private PostgreSQLResultSet explain(final List<String> steps, final List<String> warnings) {
    final List<PostgreSQLResultSet.Column> columns = List.of(new PostgreSQLResultSet.Column(PLAN_COLUMN, "text"));
    final PostgreSQLResultSet result = new PostgreSQLResultSet(columns, new PostgreSQLResultSet.Plan(steps), warnings);
    for (final String line : steps) {
      final ResultInternal row = new ResultInternal(database);
      row.setProperty(PLAN_COLUMN, line);
      result.add(row);
    }
    return result;
  }

  /**
   * What a Describe of a statement answers.
   *
   * @param columns        the columns in order, empty for a statement that returns no rows: {@code BEGIN}, {@code COMMIT} and
   *                       {@code ROLLBACK}, and a write without {@code RETURNING}
   * @param parameterTypes the type of {@code $1}, {@code $2} and so on, {@link PgType#UNKNOWN} for one that nothing types
   * @param parameterTypeNames the names of those types; an array that goes into a column or a cast is named with its element
   *                           type ({@code _text})
   */
  public record Description(List<PostgreSQLResultSet.Column> columns, List<PgType> parameterTypes,
      List<String> parameterTypeNames) {
  }

  /**
   * For a server that runs a write as a transaction of its own and may run it again (fork issue #239): the exception of the
   * engine that says another transaction got there first, so that a new transaction can succeed where {@code query} failed.
   * That is a concurrent modification, or a lock that the commit did not get in time. For an {@code INSERT ... ON CONFLICT} it
   * is also a duplicate of a key that the clause answers for: another transaction wrote the row after this one looked for it,
   * and the new transaction finds it and does what the clause says, where PostgreSQL waits for that row. Every other duplicate
   * is the answer of the statement, as in PostgreSQL.
   *
   * @param query the text of an {@code INSERT}, an {@code UPDATE}, or a {@code DELETE} that failed
   * @param error what it failed with, the commit included
   *
   * @return the exception in the cause chain of {@code error}, or {@code null} when running the statement again is no answer
   */
  public RuntimeException conflictOf(final String query, final Throwable error) {
    final ConcurrentModificationException changed = CauseChain.find(error, ConcurrentModificationException.class);
    if (changed != null)
      // a gap in the write-ahead log is a database that diverged, not another writer: running again does not mend it
      return changed instanceof WALVersionGapException ? null : changed;
    final LockTimeoutException locked = CauseChain.find(error, LockTimeoutException.class);
    if (locked != null)
      return locked;
    final DuplicatedKeyException duplicate = CauseChain.find(error, DuplicatedKeyException.class);
    if (duplicate != null)
      for (final InsertStatement insert : insertsOf(parse(query)))
        if (insert.onConflict() != null && answersFor(insert, duplicate))
          return duplicate;
    return null;
  }

  /** Every {@code INSERT} that a statement runs: itself, the write behind its {@code WITH}, and the ones in it. */
  private static List<InsertStatement> insertsOf(final Statement statement) {
    final List<InsertStatement> inserts = new ArrayList<>();
    final List<WithStatement.Cte> ctes = statement instanceof WithWriteStatement with ? with.ctes()
        : statement instanceof WithStatement query ? query.ctes() : List.of();
    for (final WithStatement.Cte cte : ctes)
      if (cte.query() instanceof InsertStatement insert)
        inserts.add(insert);
    if ((statement instanceof WithWriteStatement with ? with.write() : statement) instanceof InsertStatement insert)
      inserts.add(insert);
    return inserts;
  }

  /** Whether the unique index that holds the duplicate is one that the {@code ON CONFLICT} clause answers for. */
  private boolean answersFor(final InsertStatement insert, final DuplicatedKeyException duplicate) {
    final InsertStatement.OnConflict clause = insert.onConflict();
    // with no target the clause answers for every unique index
    if (clause.target().isEmpty() && clause.constraint() == null)
      return true;
    final Schema schema = database.getSchema();
    if (!schema.existsIndex(duplicate.getIndexName()))
      return false;
    final Set<String> key = new HashSet<>();
    // the endpoints of an index of a link table are its columns source_id and target_id (fork issue #429)
    final Index index = schema.getIndexByName(duplicate.getIndexName());
    final DocumentType indexed = schema.getType(index.getTypeName());
    for (final String property : index.getPropertyNames()) {
      final String end = EdgeEndpoints.endColumnOf(indexed, property);
      key.add((end != null ? end : property).toLowerCase(Locale.ROOT));
    }
    if (clause.constraint() != null)
      // ON CONSTRAINT answers for the unique index that PostgreSQL shows under that name (fork issue #246)
      return clause.constraint().value().equals(ConstraintNames.of(database, duplicate.getIndexName()));
    final Set<String> target = new HashSet<>();
    for (final Name name : clause.target())
      target.add(name.value().toLowerCase(Locale.ROOT));
    return key.equals(target);
  }

  /** The columns of {@link #describeStatement}, for a caller that does not need the types of the parameters. */
  public List<PostgreSQLResultSet.Column> describe(final String query, final PgType... parameterTypes) {
    return describeStatement(query, parameterTypes).columns();
  }

  /**
   * The columns of the answer of {@code query} and the types of its parameters, found by planning it: nothing is read and nothing
   * is written. It is what a client asks with a Describe message before it binds values, a JDBC
   * {@code PreparedStatement.getMetaData()} for one. Every name is bound and every expression typed, so a statement with an unknown
   * table or column, or a type error, is refused here with the SQLSTATE that it would be refused with when it runs.
   *
   * @param parameterTypes the types of {@code $1}, {@code $2} and so on that the caller declares; a parameter with no type here, or
   *                       {@link PgType#UNKNOWN}, takes its type from the first expression that converts it, as it does in
   *                       PostgreSQL: the column it is compared with or written to, a cast, {@code bigint} for {@code LIMIT},
   *                       {@code text} when it is a whole output column and nothing else types it
   */
  public Description describeStatement(final String query, final PgType... parameterTypes) {
    return describeStatement(query, parameterTypes, List.of());
  }

  /**
   * {@link #describeStatement(String, PgType...)} for a caller that declares array parameters: {@code arrayNames} has for each
   * {@code $n}, at {@code n - 1}, the name of the array type that it declares ({@code _int4}), {@code null} for no array.
   */
  public Description describeStatement(final String query, final PgType[] parameterTypes, final List<String> arrayNames) {
    final Statement statement = parse(query);
    final Parameters parameters = Parameters.describing(parameterTypes, arrayNames);
    List<PostgreSQLResultSet.Column> columns = plannedColumns(statement, parameters);
    final List<PgType> types = parameters.describedTypes();
    if (!types.equals(parameterTypes == null ? List.of() : Arrays.asList(parameterTypes)))
      // an expression can use a parameter before the one that types it: with every type known from the start the columns are
      // those of a run with values of these types
      columns = plannedColumns(statement, Parameters.describing(types.toArray(new PgType[0]), parameters.typeNamesToKeep()));
    if (statement instanceof ExplainStatement || statement instanceof ExplainWriteStatement)
      columns = List.of(new PostgreSQLResultSet.Column(PLAN_COLUMN, "text"));
    // the names come from the first plan: in the second one every type is declared, so nothing infers it again
    return new Description(columns, types, parameters.describedTypeNames());
  }

  /** The columns of a statement planned with described parameters; for {@code EXPLAIN} those of the statement it explains. */
  private List<PostgreSQLResultSet.Column> plannedColumns(final Statement statement, final Parameters parameters) {
    try {
      return columnsOf(statement, parameters);
    } catch (final RuntimeException e) {
      throw ReadPermission.answer(database, e);
    }
  }

  /** Whether the statement is one that has no columns whatever it does. */
  private static boolean isCommand(final Statement statement) {
    return statement instanceof TransactionStatement || statement instanceof CreateTableStatement
        || statement instanceof CreateTableAsStatement || statement instanceof CreateIndexStatement || statement instanceof CreateExtensionStatement
        || statement instanceof CreateViewStatement || statement instanceof CreateTypeStatement
        || statement instanceof AlterTypeStatement || statement instanceof AlterTableStatement || statement instanceof DropStatement
        || statement instanceof CreateSequenceStatement || statement instanceof AlterSequenceStatement
        || statement instanceof AlterOwnerStatement || statement instanceof AlterRenameStatement || statement instanceof TruncateStatement || statement instanceof CommentStatement
        || statement instanceof MaintenanceStatement
        || statement instanceof DeclareStatement || statement instanceof CloseStatement
        || statement instanceof DiscardSequencesStatement || statement instanceof SetConstraintsStatement;
  }

  private List<PostgreSQLResultSet.Column> columnsOf(final Statement statement, final Parameters parameters) {
    if (isCommand(statement))
      return List.of();
    // as PostgreSQL describes it: the columns of a cursor that exists, nothing for one that does not (yet)
    if (statement instanceof FetchStatement fetch) {
      final Cursor cursor = fetch.move() ? null : cursorNamed(fetch.name().value(), block());
      return cursor == null ? List.of() : cursor.columns();
    }
    if (statement instanceof ExplainWriteStatement explain)
      return new WritePlanner(database, catalog(), parameters).plan(explain.statement()).columns();
    if (statement instanceof WriteStatement write)
      return new WritePlanner(database, catalog(), parameters).plan(write).columns();
    final SelectPlanner planner = new SelectPlanner(database, readCatalog(), parameters);
    if (statement instanceof ExplainStatement explain)
      return planner.planQuery(explain.select()).columns();
    return planner.planQuery(statement).columns();
  }

  /**
   * @return the syntax tree of a statement of the language, the one kept from an earlier call with the same text when there is one
   *
   * @throws PostgreSQLSyntaxException               when the text is not PostgreSQL syntax
   * @throws PostgreSQLFeatureNotSupportedException when the text is outside the subset, or is the empty statement
   */
  private Statement parse(final String query) {
    return inSearchPath(parsed(query));
  }

  /** The statement of the text, kept for every session. */
  private Statement parsed(final String query) {
    Statement statement = statements.get(query);
    if (statement == null) {
      try {
        statement = parseText(query);
      } catch (final CommandParsingException e) {
        // the refusal of the text the caller sent, which a server in production mode answers in full (fork issue #913). Not that of
        // the planner: it reads the catalog, and what it says can name more than the statement does
        e.setCompiledStatement(query);
        throw e;
      }
      statements.put(query, statement);
    }
    return statement;
  }

  /** What the statement is under the {@code search_path} of the session, see {@link UnqualifiedNames}. */
  private Statement inSearchPath(final Statement statement) {
    return searchPathLeavesOut() ? UnqualifiedNames.resolve(statement, this::isRelation, this::isEnumType) : statement;
  }

  private boolean searchPathLeavesOut() {
    return SessionSettings.searchPathLeavesOut(RelationalCatalog.SCHEMA, database.getName());
  }

  private boolean isRelation(final String name) {
    return RegClass.isRelation(catalog(), Identifier.quoted(name));
  }

  private boolean isEnumType(final String name) {
    return EnumTypes.find(database, name) != null;
  }

  /**
   * The leader runs a statement under the {@code search_path} of this session, so it resolves its names as this server does (fork
   * issue #868). One of which {@code IF EXISTS} left nothing to do is answered here, with nothing to send.
   */
  @Override
  public boolean forwardsToLeader(final String query) {
    return !UnqualifiedNames.doesNothing(inSearchPath(parsed(query)));
  }

  private Statement parseText(final String query) {
    final Statement statement;
    try {
      statement = StatementParser.parse(query);
    } catch (final StackOverflowError tooDeep) {
      // the tree is built by recursion: a very long expression on a thread with a small stack (fork issue #998). Here and not
      // in the parser, which also reads the stored expressions of a table, where an error is not to be kept as its state
      throw new PostgreSQLEvaluationException("54001", "stack depth limit exceeded", tooDeep);
    } catch (final PostgreSQLFeatureNotSupportedException e) {
      if (e.getStatement().isEmpty())
        throw e;
      // a statement of sql that the hint suggests names tables and columns as they are stored, where case counts
      throw new PostgreSQLFeatureNotSupportedException(e.getMessage().substring(0,
          e.getMessage().length() - PostgreSQLError.HINT.length() - e.getHint().length()),
          StatementHints.of(e.getStatement(), storedNames()), e.getStatement());
    }
    if (statement instanceof EmptyStatement)
      throw new PostgreSQLFeatureNotSupportedException(
          "An empty statement is not supported by the postgresql language (" + statement.position() + ")");
    return statement;
  }

  private StatementHints.Names storedNames() {
    return new StatementHints.Names() {
      @Override
      public String table(final String name) {
        final Table table = storedTable(name);
        return table == null ? name : table.name();
      }

      @Override
      public String column(final String tableName, final String name) {
        final Table table = storedTable(tableName);
        if (table != null)
          for (final Column column : table.columns())
            if (column.name().equalsIgnoreCase(name))
              return column.name();
        return name;
      }
    };
  }

  /** The table that the name stands for, {@code null} when none or several do. */
  private Table storedTable(final String name) {
    try {
      // a hint writes the stored name of a table, which only a user who may read the table is told
      return catalog().readableBy(database).findTable(Identifier.unquoted(name));
    } catch (final PostgreSQLCatalogException ambiguous) {
      return null;
    }
  }
}

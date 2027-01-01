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
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.SessionSettings;
import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.postgresql.PostgreSQLError;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLReferenceException;
import com.arcadedb.query.postgresql.PostgreSQLSyntaxException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.DeleteStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.LockingSelectStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.UpdateStatement;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.WithWriteStatement;
import com.arcadedb.query.postgresql.ast.WriteStatement;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Comparison;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.NeverFails;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.Subquery;
import com.arcadedb.query.postgresql.eval.SubqueryPlanner;
import com.arcadedb.query.postgresql.eval.TableFunction;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.eval.VectorDistance;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.ReadTwice;
import com.arcadedb.query.postgresql.plan.infoschema.InformationSchema;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.JoinPlanner;
import com.arcadedb.query.postgresql.plan.join.JoinWarnings;
import com.arcadedb.query.postgresql.plan.join.Pushdown;
import com.arcadedb.query.postgresql.plan.join.RowCounter;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.sql.executor.ParallelRecordScan;
import com.arcadedb.schema.TimeSeriesType;
import com.arcadedb.security.SecurityHelper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Turns a {@code SELECT} of the subset into a {@link SelectPlan}: binds the names, types every expression with the evaluator,
 * and picks how the table is read.
 *
 * <p>Access paths for one table, chosen from the top level {@code AND} terms of the {@code WHERE} clause (the whole clause stays
 * as a filter, so the path never changes the answer): {@code id = <constant>} reads one record by its record id;
 * {@code column = <constant>} on a property that has an index of its own reads through the index; anything else scans the type,
 * with its subtypes unless the statement says {@code ONLY}.
 *
 * <p><b>Joins (S5).</b> A {@code FROM} clause with a join or with several items is planned by the
 * {@link JoinPlanner}, which gets the {@code WHERE} clause as well because it moves the terms of it below the joins: it hands
 * back one {@link RelationSource} and the terms that stay above. Everything after that works on the columns of that source.
 *
 * <p><b>Queries inside queries.</b> A derived table (a subquery in {@code FROM}) and a common table expression ({@code WITH}) are
 * planned by this class too, and read as a {@link MaterializedSource}: the answer of the inner query, computed once and kept in
 * memory under the same cap as a join. A set operation ({@code UNION}, {@code INTERSECT}, {@code EXCEPT}) is a
 * {@link SetOperationPlan} over two such plans. {@link #planQuery} is the entry for every shape of query.
 */
public class SelectPlanner {
  private final Database           database;
  private final RelationalCatalog  catalog;
  private final Parameters         parameters;
  private final long               joinMemoryCap;
  /** The common table expressions that are visible here, by name; a query that has a {@code WITH} gets a planner of its own. */
  private final Map<String, Cte>   ctes;
  /** The scope of the query around this one when this is a correlated subquery run for one row of it; {@code null} otherwise. */
  private final ExpressionCompiler.Scope outerScope;
  private       int                unnamedSubqueries;
  /**
   * The subqueries that this planner has planned and that read no row of this query: a condition of a join is compiled for the join,
   * to learn what it reads, and where it is tested, and shares one plan (fork issue #830).
   */
  private final Map<Statement, Planned<Subquery>> planned = new IdentityHashMap<>();
  /** The same for {@code EXISTS}, as what gives the test for the rows that a compiler compiles for. */
  private final Map<Statement, Planned<Function<ExpressionCompiler, Evaluable>>> plannedExists = new IdentityHashMap<>();
  /** The two for a plan that may be made again with conditions in it ({@link Reads#outline}). */
  private final Map<Statement, Planned<Subquery>> outlined = new IdentityHashMap<>();
  private final Map<Statement, Planned<Function<ExpressionCompiler, Evaluable>>> outlinedExists = new IdentityHashMap<>();
  /**
   * Closes the parallel scans of the statement; {@code null} for scans that are all sequential, as those of a correlated subquery,
   * which is planned and run again for each row of the query around it (fork issue #695). So a planner that has it plans a query that
   * runs once.
   */
  private       TableScans         scans;
  /** {@link #scans} for the one query that computes a correlated subquery for all keys, see {@link CorrelatedGroups}. */
  private       TableScans         groupScans;
  /** Whether the {@code SELECT} that is planned now may stop before its last input row, because of a {@code LIMIT}. */
  private       boolean            stopsEarly;
  /** What the planning reads, for the order of the parts of a data-modifying {@code WITH} (fork issue #381); shared by copies. */
  private final Reads              reads;

  /** The names of a {@code WITH} and the tables that the planning of one part resolved, a table once for each time it is read. */
  static final class Reads {
    /** How many plans are being made to see whether they can be: such a plan has to fail at once, not at its end. */
    private int trials;
    final Set<String>  ctes   = new HashSet<>();
    /** The columns of each {@code *} that a view writes into its text, {@code null} unless one is being made. */
    Map<SelectItem.Star, List<Expression.ColumnRef>> stars;
    /**
     * The name of the first output column of each planned {@code SELECT} whose list starts with a {@code *}: only its plan knows it,
     * and an unaliased scalar subquery of it is named after that column (fork issue #1091). By the identity of the {@code *}: two
     * statements that are written alike can read different relations of one name, and a statement that a replan rewrites keeps its
     * list, so the map does not grow with the replans.
     */
    final Map<SelectItem, String> starred = new IdentityHashMap<>();
    /** The references that name the target of a write, by identity. */
    final Set<TableReference.Table> targets = Collections.newSetFromMap(new IdentityHashMap<>());
    final List<String> tables = new ArrayList<>();
    /** The views that were read (fork issue #491), a view once for each time it is read. */
    final List<String> views  = new ArrayList<>();
    /**
     * The kept rows that change from one round of a recursive query to the next (fork issue #613): the rows of the round that its
     * recursive term reads, and each common table expression inside that term that reads them, directly or through another one.
     */
    final Set<MaterializedSource.Materialization>  rounds     = Collections.newSetFromMap(new IdentityHashMap<>());
    /** The kept rows of {@link #rounds} that the recursive term being planned made, which a round must read again. */
    List<MaterializedSource.Materialization>       dependents = new ArrayList<>();
    /** How many times a name of {@link #rounds} was read: a common table expression that raised it reads a round. */
    int                                            roundReads;
    /** What these reads read, in their order, so that a plan that is used again counts its reads again (fork issue #849). */
    final List<MaterializedSource.Materialization> readOfRounds = new ArrayList<>();
    /** How many queries have been planned (for the tests). */
    private int                                    queries;
    /** For the working rows of each recursive query being planned and its dependents: the count of reads that its own terms made. */
    final Map<MaterializedSource.Materialization, int[]> owners = new IdentityHashMap<>();
    /** The count of the recursive query being planned, {@code null} outside one. */
    int[]                                                scope;
    /** The kept rows of the derived tables, views, and {@code WITH} queries, which can be in files. */
    final List<MaterializedSource.Materialization>       sources    = new ArrayList<>();
    /** The groups of the correlated aggregates that were planned, which can be in files. */
    final List<CorrelatedGroups>                         groups     = new ArrayList<>();
    /** The records that the tables of this statement have made rows of: what the runs of a correlated subquery have cost. */
    final RowCounter                                     rowsRead   = new RowCounter();
    /** What the planner found in samples of large tables: a correlated subquery is planned again for each row around it. */
    final Map<JoinPlanner.Sampled, Double>               shares     = new HashMap<>();
    /** The shares of a table that its index lookups find, all from samples: {@link #shares} has guesses too. */
    final Map<JoinPlanner.Sampled, Double>               lookupShares = new HashMap<>();
    /** The rows per key of the index lookups of joins, from samples (fork issue #1095). */
    final Map<List<Object>, Double>                      rowsPerKey = new HashMap<>();
    /** What planning a subquery told, which is so wherever it is compiled again (fork issues #796 and #830). */
    private final Map<Statement, Planned<Learned>>       learned    = new IdentityHashMap<>();
    /** The keys of {@link #learned} in the order in which they were learned, for {@link SelectPlanner#thrownAway}. */
    private final List<Statement>                        learnedInOrder = new ArrayList<>();
    /** Whether the query being planned counts the pairs of rows of its joins in {@link #rowsRead}, under a limit. */
    boolean                                              bounded;
    /** The rows of the subqueries with a locking clause (fork issue #854): one run for the statement, wherever it is planned from. */
    final Map<Statement, MaterializedSource.Materialization> locking = new IdentityHashMap<>();
    /**
     * Whether the query that is planned now is planned for its columns first (fork issue #990): conditions then stay outside the derived tables
     * in it, and are counted in {@link #leftOut}. Only one plan of a query puts its conditions in, so nested queries are not planned
     * twice at each level.
     */
    boolean                                              outline;
    int                                                  leftOut;
    /** Whether the statement writes: a subquery of it then never keeps an answer for keys that nothing asked for yet. */
    boolean                                              writes;

    void clear() {
      ctes.clear();
      tables.clear();
      views.clear();
    }

    /** Counts a read of a name of {@link #rounds}. */
    void readOfRound(final MaterializedSource.Materialization rows) {
      roundReads++;
      final int[] owner = owners.get(rows);
      if (owner != null)
        owner[0]++;
      readOfRounds.add(rows);
    }
  }

  /** Where the planning of a part that may be used again began, see {@link Planned}. */
  private record Mark(int read, int made) {
  }

  /**
   * A part of the statement that was planned, and what that told the recursive queries around it: the kept rows of
   * {@link Reads#rounds} that it read, and those that it made of them.
   */
  record Planned<T>(T what, List<MaterializedSource.Materialization> read, List<MaterializedSource.Materialization> made) {
  }

  private Mark mark() {
    return new Mark(reads.readOfRounds.size(), reads.dependents.size());
  }

  private <T> Planned<T> planned(final T what, final Mark since) {
    // each once, and without those of a recursive query inside the part, which are no rounds any more
    final Set<MaterializedSource.Materialization> read = new LinkedHashSet<>(
        reads.readOfRounds.subList(since.read(), reads.readOfRounds.size()));
    read.retainAll(reads.rounds);
    return new Planned<>(what, List.copyOf(read), List.copyOf(reads.dependents.subList(since.made(), reads.dependents.size())));
  }

  /**
   * Uses a part again, and counts its reads of a round as planning it would. {@code false} when it can not be used, because it was
   * planned for rows of a round that are not those of now.
   */
  private boolean useAgain(final Planned<?> part) {
    if (!reads.rounds.containsAll(part.read()) || !reads.rounds.containsAll(part.made()))
      return false;
    part.read().forEach(reads::readOfRound);
    return true;
  }

  /** The columns that a subquery reads of the query around it, none for an uncorrelated one, and its plan without their values. */
  private record Learned(OuterBindings outer, QueryPlan probe) {
  }

  /**
   * A common table expression of a {@code WITH}: its kept rows, and the names and types its readers see.
   *
   * @param timed whether it matters when it runs, see {@link #dependsOnItsTime}
   */
  private record Cte(Name name, QueryPlan plan, MaterializedSource.Materialization rows, List<String> names, List<PgType> types,
                     List<String> typeNames, boolean timed, MaterializedSource.Inner inner) {
    /** The same for a name whose one reader has the query for itself, as in PostgreSQL ({@code inline_cte}). */
    Cte inlined(final MaterializedSource.Inner alone) {
      return new Cte(name, plan, rows, names, types, typeNames, timed, alone);
    }
  }

  public SelectPlanner(final Database database, final Parameters parameters) {
    this(database, parameters, BuildMemory.configuredCapBytes());
  }

  /**
   * @param joinMemoryCap the bytes of rows that one operator that keeps rows (a join, the groups of a {@code GROUP BY}, a derived
   *     table) may keep in memory before it stops with SQLSTATE {@code 53200}
   */
  public SelectPlanner(final Database database, final Parameters parameters, final long joinMemoryCap) {
    this(database, RelationalCatalog.of(database), parameters, joinMemoryCap, Map.of());
  }

  /** A planner over a catalog that the caller keeps while the schema does not change (fork issue #88). */
  public SelectPlanner(final Database database, final RelationalCatalog catalog, final Parameters parameters) {
    this(database, catalog, parameters, BuildMemory.configuredCapBytes(), Map.of());
  }

  private SelectPlanner(final Database database, final RelationalCatalog catalog, final Parameters parameters,
      final long joinMemoryCap, final Map<String, Cte> ctes) {
    this(database, catalog, parameters, joinMemoryCap, ctes, null, new Reads());
  }

  private SelectPlanner(final Database database, final RelationalCatalog catalog, final Parameters parameters,
      final long joinMemoryCap, final Map<String, Cte> ctes, final ExpressionCompiler.Scope outerScope, final Reads reads) {
    this.database = database;
    this.catalog = catalog;
    this.parameters = parameters;
    this.joinMemoryCap = joinMemoryCap;
    this.ctes = ctes;
    this.outerScope = outerScope;
    this.reads = reads;
  }

  /** The kept rows of a name in {@code FROM}, which go to a temporary file when they are over the cap. */
  private MaterializedSource.Materialization keptSource(final QueryPlan plan, final String holder) {
    final MaterializedSource.Materialization kept = materialization(plan, holder);
    reads.sources.add(kept);
    return kept;
  }

  private MaterializedSource.Materialization materialization(final QueryPlan plan, final String holder) {
    return new MaterializedSource.Materialization(plan, joinMemoryCap, holder, parameters.temporaryFiles());
  }

  /** Lets the tables of this query be scanned in parallel, by scans that {@code statementScans} closes. */
  public SelectPlanner scanningInParallel(final TableScans statementScans) {
    this.scans = statementScans;
    return this;
  }

  /** How many queries have been planned for the statement, a subquery once for each time (for the tests). */
  int queriesPlanned() {
    return reads.queries;
  }

  /** The records that the tables of the statement have made rows of (for the tests). */
  public RowCounter rowsRead() {
    return reads.rowsRead;
  }

  /** Says that this reference names the table that a write changes: joined to its sources, it is still that table. */
  void markTarget(final TableReference.Table reference) {
    reads.targets.add(reference);
  }

  /** Says that the statement of this planner writes, so its rows can change between two reads of a subquery of it. */
  void markWrite() {
    reads.writes = true;
  }

  private JoinPlanner joinPlanner() {
    return new JoinPlanner(database, catalog, parameters, joinTables(), joinMemoryCap)
        .counting(reads.bounded ? reads.rowsRead : null);
  }

  /** A planner for a query inside this one that reads columns of the query around it through {@code outer}. */
  private SelectPlanner inside(final ExpressionCompiler.Scope outer) {
    return new SelectPlanner(database, catalog, parameters, joinMemoryCap, ctes, outer, reads);
  }

  /** {@link #inside} for a query that runs once however many rows the query around it has: scanned in parallel as that one is. */
  private SelectPlanner insideOnce(final ExpressionCompiler.Scope outer, final TableScans onceScans) {
    return inside(outer).scanningInParallel(onceScans);
  }

  public RelationalCatalog catalog() {
    return catalog;
  }

  // ---- FROM ----

  /** The source of a {@code FROM} clause that has no join: no item ({@code SELECT 1}) or one table. */
  protected RelationSource planFrom(final List<TableReference> from) {
    if (from.isEmpty())
      return RelationSource.singleRow();
    if (from.size() == 1 && from.get(0) instanceof TableReference.Table table)
      return planRelation(table);
    if (from.size() == 1 && from.get(0) instanceof TableReference.Subquery subquery)
      return planDerived(subquery);
    if (from.size() == 1 && from.get(0) instanceof TableReference.Function function)
      // the only item of FROM: its arguments read no table of this query, only the queries around it
      return FunctionSource.of(function,
          new ExpressionCompiler(new RelationScope(List.of(), catalog, subqueryPlanner(), null, outerScope), parameters));
    throw new IllegalArgumentException("A FROM clause with a join is planned by the JoinPlanner");
  }

  /** The name of a derived table: its alias, or the name PostgreSQL 16 and later give one without. */
  private String derivedName(final TableReference.Subquery reference) {
    if (reference.alias() != null)
      return reference.alias().value();
    return unnamedSubqueries++ == 0 ? "unnamed_subquery" : "unnamed_subquery_" + (unnamedSubqueries - 1);
  }

  /**
   * A {@code LATERAL} subquery that reads columns of the tables before it (fork issue #243): it is run as a correlated subquery
   * for each row of them. {@code null} when it reads none.
   */
  private RelationSource planLateral(final TableReference.Subquery reference, final ExpressionCompiler before) {
    final SubqueryPlanner.CorrelatedRows rows = planCorrelated(reference.query(), reference.query(), before, false);
    if (rows == null)
      return null;
    final String relation = derivedName(reference);
    final List<String> names = columnNames(rows.names(), reference.columns(), "table \"" + relation + "\"");
    final List<RelationSource.Field> fields = new ArrayList<>();
    for (int i = 0; i < names.size(); i++)
      fields.add(new RelationSource.Field(relation, names.get(i), rows.types().get(i), rows.typeNames().get(i), false, true,
          rows.holdsRecordIds(i) ? RelationSource.RecordIds.PASSED_ON : RelationSource.RecordIds.NONE, null, 0,
          TypeModifiers.UNKNOWN));
    return new LateralSubquerySource(rows, fields, "LATERAL SUBQUERY " + relation);
  }

  private static boolean hasJoin(final List<TableReference> from) {
    return from.size() > 1 || (from.size() == 1 && from.get(0) instanceof TableReference.Join);
  }

  /** What an expression of a write asks for a subquery ({@code WHERE}, {@code SET}, {@code VALUES}): the planner of a {@code SELECT}. */
  public SubqueryPlanner subqueries() {
    return subqueryPlanner();
  }

  /** What the join planner needs from this planner: the source of one table, and the access path for the terms pushed to it. */
  private JoinPlanner.Tables joinTables() {
    return new JoinPlanner.Tables() {
      @Override
      public RelationSource table(final TableReference.Table reference) {
        return planRelation(reference);
      }

      @Override
      public SubqueryPlanner subqueries() {
        return subqueryPlanner();
      }

      @Override
      public RelationSource derived(final TableReference.Subquery reference) {
        return planDerived(reference);
      }

      @Override
      public RelationSource lateral(final TableReference.Subquery reference, final ExpressionCompiler before) {
        return planLateral(reference, before);
      }

      @Override
      public RelationSource function(final TableReference.Function reference, final ExpressionCompiler before) {
        return FunctionSource.of(reference, before);
      }

      @Override
      public ExpressionCompiler.Scope outer() {
        return outerScope;
      }

      @Override
      public Map<JoinPlanner.Sampled, Double> shares() {
        return reads.shares;
      }

      @Override
      public Map<List<Object>, Double> rowsPerKey() {
        return reads.rowsPerKey;
      }

      @Override
      public boolean stopsEarly() {
        return stopsEarly;
      }

      @Override
      public Consumer<List<Runnable>> workers() {
        final DatabaseInternal db = (DatabaseInternal) database;
        return scans == null || !ParallelRecordScan.isAllowed(db) ? null
            : tasks -> ParallelRecordScan.runTasks(db, "The parallel work of a hash join", tasks);
      }

      @Override
      public TableSource narrow(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler) {
        return chooseAccessPath(table, terms, compiler, true);
      }

      @Override
      public RelationSource within(final RelationSource source, final List<Expression> terms, final RelationScope scope) {
        return withConditions(source, terms, scope, null);
      }
    };
  }

  /**
   * The source of one name of the {@code FROM} clause: a view of {@code information_schema}, which is answered before the tables
   * of the catalog, or else a table ({@link #planTable}). Every leaf of a join goes through here, so that the views can be joined
   * to tables and to each other.
   */
  protected RelationSource planRelation(final TableReference.Table reference) {
    // a name that a WITH defines hides a table of that name, never from the write whose target it is (fork issue #719)
    if (reference.name().size() == 1 && !reads.targets.contains(reference)) {
      final Cte cte = ctes.get(reference.name().get(0).value());
      if (cte != null) {
        if (cte.plan() instanceof DataModifyingWith.Write write && write.columns().isEmpty())
          throw new PostgreSQLFeatureNotSupportedException("WITH query \"" + cte.name().value() + "\" does not have a RETURNING clause",
              "Add RETURNING to the write, as in RETURNING id, to read the rows it changed");
        reads.ctes.add(cte.name().value());
        if (reads.rounds.contains(cte.rows()))
          reads.readOfRound(cte.rows());
        return cteSource(cte, reference.alias() != null ? reference.alias().value() : cte.name().value(), reads.scope != null);
      }
    }
    final RelationSource view = InformationSchema.resolve(reference, catalog, database);
    if (view != null)
      return view;
    final Views own = viewOf(reference);
    return own != null ? planView(reference, own) : planTable(reference);
  }

  /** The view that the name of a {@code FROM} item names, {@code null} when it names none (a table, then). */
  private Views viewOf(final TableReference.Table reference) {
    final List<Name> name = reference.name();
    if (name.size() == 2 && !catalog.isSchema(identifier(name.get(0))))
      return null;
    return Views.find(database, name.get(name.size() - 1).value());
  }

  /**
   * A view (fork issue #491): its query is planned as a derived table, read once when the statement runs. It is planned by a
   * planner that sees no {@code WITH} name of the statement that reads it, and its columns are named as they were when the view was
   * made. A table that gained columns since, under a {@code SELECT *}, adds columns at the end, which the view does not show, as
   * in PostgreSQL; a column that is gone is an error that says so.
   */
  private RelationSource planView(final TableReference.Table reference, final Views view) {
    final String restricted = SessionSettings.valueInSession("restrict_nonsystem_relation_kind");
    if (restricted != null && restricted.toLowerCase(Locale.ENGLISH).contains("view"))
      throw new PostgreSQLEvaluationException("55000", "access to non-system view \"" + view.name() + "\" is restricted");
    final SelectPlanner inner = new SelectPlanner(database, catalog.asMade(), parameters, joinMemoryCap, Map.of(), null, reads);
    inner.scans = scans;
    final Statement query = StatementParser.parse(view.query());
    final int leftOut = reads.leftOut;
    final QueryPlan plan = unrecorded(() -> inner.outlineOf(query));
    if (plan.columns().size() < view.columns().size())
      throw new PostgreSQLEvaluationException("55000", "the view \"" + view.name() + "\" reads a column that no longer exists."
          + " Hint: drop the view and create it again: DROP VIEW " + view.name());
    reads.views.add(view.name());
    final String relation = reference.alias() != null ? reference.alias().value() : view.name();
    final List<RelationSource.Field> fields = new ArrayList<>();
    for (int i = 0; i < view.columns().size(); i++)
      fields.add(passedOn(relation, view.columns().get(i), plan.outputTypes().get(i), plan.columns().get(i).typeName(), plan, i));
    return new MaterializedSource(keptSource(plan, VIEW), fields,
        "SCAN VIEW " + view.name() + (relation.equals(view.name()) ? "" : " AS " + relation), reads.scope == null,
        inner.replanned(query, VIEW, 0, reads.leftOut > leftOut));
  }

  private static final String VIEW = "a view";

  /** Plans the query of a view: a {@code *} there belongs to its text, not to the text that is being written. */
  private <T> T unrecorded(final Supplier<T> planning) {
    final Map<SelectItem.Star, List<Expression.ColumnRef>> stars = reads.stars;
    reads.stars = null;
    try {
      return planning.get();
    } finally {
      reads.stars = stars;
    }
  }

  /**
   * Makes the planning collect the columns of each {@code *} over a table whose columns may move, for a view to write them into
   * its text (fork issue #1080).
   */
  Map<SelectItem.Star, List<Expression.ColumnRef>> recordStars() {
    return reads.stars = new IdentityHashMap<>();
  }

  /**
   * Whether a new column of the table can come before an old one: the columns that {@code CREATE TABLE} did not declare, of a type
   * that it did not make or added in the {@code sql} language since, are ordered by name.
   */
  private boolean columnsMayMove(final String table) {
    final Table found = catalog.findTable(new Identifier(table, true));
    if (found == null)
      return false;
    final TableDefinition definition = TableDefinition.of(found.documentType());
    final List<Column> properties = found.columns().stream().filter(column -> column.kind() == Column.Kind.PROPERTY).toList();
    // a column that is shown under another name than its property has may take another name, and the text would then read
    // another property: such a * stays as written
    return (definition == null || properties.stream().anyMatch(column -> !definition.columns().contains(column.property())))
        && properties.stream().allMatch(column -> column.name().equals(column.property()));
  }

  /** What the planning has read so far: every table and every view, in the order they were read, each once. */
  public List<String> relationsRead() {
    final Set<String> names = new LinkedHashSet<>(reads.tables);
    names.addAll(reads.views);
    return List.copyOf(names);
  }

  /** The rows of one table of the {@code FROM} clause, read by a scan until the {@code WHERE} clause picks an index. */
  protected TableSource planTable(final TableReference.Table reference) {
    final List<Name> name = reference.name();
    final Table named = name.size() == 1 ? catalog.table(identifier(name.get(0)))
        : catalog.table(identifier(name.get(0)), identifier(name.get(1)));
    final Table table = reads.targets.contains(reference) ? named.withContentColumn() : named;
    // before any of its columns is looked up, and any of its rows: an index finds no row without reading one (fork issue #361)
    SecurityHelper.requireReadOfTable((DatabaseInternal) database, table.documentType(), !reference.only(),
        name.get(name.size() - 1).value());
    reads.tables.add(table.name());
    final String relation = reference.alias() != null ? reference.alias().value() : table.name();
    final TableSource source = new TableSource(database, table, relation, reference.only(), reads.rowsRead);
    final TableSource narrow = namedColumns == null ? source : source.withColumnNames(namedColumns);
    return scans == null ? narrow : narrow.withScans(scans);
  }

  /** The column names of the query being planned, {@code null} when its tables read every column (fork issue #90). */
  private Set<String> namedColumns;

  private static Identifier identifier(final Name name) {
    return new Identifier(name.value(), name.quoted());
  }

  // ---- the plan ----

  /**
   * The plan of a query of any shape: a {@code SELECT}, a set operation, or either with a {@code WITH}.
   *
   * @param statement a {@link SelectStatement}, a {@link SetOperationStatement} or a {@link WithStatement}
   */
  public QueryPlan planQuery(final Statement statement) {
    return planQuery(statement, false);
  }

  /**
   * @param operand true for an operand of a set operation: a column that is only a string literal or {@code NULL} then keeps the
   *                type {@code unknown}, which the set operation resolves together with the other operand
   */
  private QueryPlan planQuery(final Statement statement, final boolean operand) {
    reads.queries++;
    return switch (statement) {
      case SelectStatement select -> plan(select, operand);
      case LockingSelectStatement locking -> planLocking(locking);
      case SetOperationStatement set -> planSetOperation(set);
      case WithStatement with -> planWith(with, operand);
      default -> throw new IllegalArgumentException("Not a query: " + statement);
    };
  }

  /**
   * A {@code SELECT} with locking clauses (fork issue #854): the query gives the record id and the fingerprint of the row of each table
   * that they lock too, which {@link LockRowsPlan} locks and compares.
   */
  private QueryPlan planLocking(final LockingSelectStatement locking) {
    final SelectStatement select = locking.query();
    final String refused = select.distinct() || !select.distinctOn().isEmpty() ? "DISTINCT clause"
        : !select.groupBy().isEmpty() ? "GROUP BY clause"
        : select.having() != null ? "HAVING clause"
        : hasAggregate(select) ? "aggregate functions"
        : select.items().stream().anyMatch(item -> item instanceof SelectItem.Projection projection && hasWindow(projection.expression()))
            || select.orderBy().stream().anyMatch(item -> hasWindow(item.expression())) ? "window functions"
        : SelectListUnnest.rewrite(select) != select ? "set-returning functions in the target list" : null;
    if (refused != null)
      throw new PostgreSQLFeatureNotSupportedException(locking.clauses().get(0).mode().clause() + " is not allowed with " + refused + " ("
          + select.position() + ")", "Lock the rows with a SELECT of its own, and read the rest in another statement of the transaction");
    final List<Lockable> from = new ArrayList<>();
    for (final TableReference item : select.from())
      addLockables(item, false, from);
    final Map<Lockable, LockRowsPlan.Target> locked = new LinkedHashMap<>();
    for (final LockingSelectStatement.Clause clause : locking.clauses())
      for (final Lockable item : lockedBy(clause, from)) {
        final LockRowsPlan.Target before = locked.get(item);
        // the strongest of the clauses that name a table, as in PostgreSQL
        locked.put(item, before == null ? new LockRowsPlan.Target(lockable(item, clause), clause.mode(), clause.held())
            : new LockRowsPlan.Target(before.table(), before.mode().compareTo(clause.mode()) > 0 ? before.mode() : clause.mode(),
                before.held().compareTo(clause.held()) > 0 ? before.held() : clause.held()));
      }
    final SourcePosition at = select.position();
    final List<SelectItem> items = new ArrayList<>(select.items());
    for (final LockRowsPlan.Target target : locked.values()) {
      final Name relation = new Name(at, target.table().columns().get(0).relation(), true);
      for (final String column : List.of(target.table().table().identityColumn().name(), Column.CONTENT))
        items.add(new SelectItem.Projection(at, new Expression.ColumnRef(at, List.of(relation), new Name(at, column, true)),
            new Name(at, "__lock" + items.size(), true)));
    }
    return new LockRowsPlan(plan(new SelectStatement(at, false, List.of(), items, select.from(), select.where(), List.of(), null,
        select.orderBy(), select.limit(), select.offset()), false), locking.text(), List.copyOf(locked.values()), from.size() > 1, (DatabaseInternal) database,
        parameters.temporaryFiles(), joinMemoryCap);
  }

  /**
   * An item of {@code FROM} that a locking clause can name.
   *
   * @param name     its alias, or its name without one, {@code null} for an item that has none
   * @param nullable whether an outer join gives rows without it
   */
  private record Lockable(TableReference item, String name, boolean nullable) {
  }

  private static void addLockables(final TableReference item, final boolean nullable, final List<Lockable> to) {
    switch (item) {
      case TableReference.Join join -> {
        addLockables(join.left(), nullable || join.type() == TableReference.JoinType.RIGHT || join.type() == TableReference.JoinType.FULL, to);
        addLockables(join.right(), nullable || join.type() == TableReference.JoinType.LEFT || join.type() == TableReference.JoinType.FULL, to);
      }
      case TableReference.Table table ->
          to.add(new Lockable(table, (table.alias() != null ? table.alias() : table.name().get(table.name().size() - 1)).value(), nullable));
      case TableReference.Subquery subquery -> to.add(new Lockable(subquery, subquery.alias() == null ? null : subquery.alias().value(), nullable));
      case TableReference.Function function -> to.add(new Lockable(function,
          (function.alias() != null ? function.alias() : function.call().name().get(function.call().name().size() - 1)).value(), nullable));
    }
  }

  /** The items of {@code FROM} that a clause locks: those that it names, or all without the functions, whose rows are nobody's. */
  private static List<Lockable> lockedBy(final LockingSelectStatement.Clause clause, final List<Lockable> from) {
    if (clause.tables().isEmpty())
      return from.stream().filter(item -> !(item.item() instanceof TableReference.Function)).toList();
    final List<Lockable> named = new ArrayList<>();
    for (final Name name : clause.tables())
      named.add(from.stream().filter(item -> name.value().equals(item.name())).findFirst().orElseThrow(
          () -> new PostgreSQLEvaluationException("42P01", "relation \"" + name.value() + "\" in " + clause.mode().clause()
              + " clause not found in FROM clause (" + name.position() + ")")));
    return named;
  }

  private TableSource lockable(final Lockable item, final LockingSelectStatement.Clause clause) {
    if (item.item() instanceof TableReference.Function)
      throw new PostgreSQLFeatureNotSupportedException(clause.mode().clause() + " cannot be applied to a function (" + item.item().position() + ")",
          "Name only tables after OF");
    if (item.nullable())
      throw new PostgreSQLFeatureNotSupportedException(clause.mode().clause() + " cannot be applied to the nullable side of an outer join ("
          + item.item().position() + ")", "Name the other tables after OF, as in FOR UPDATE OF t");
    if (item.item() instanceof TableReference.Table table) {
      reads.targets.add(table);
      if (planRelation(table) instanceof TableSource source && source.table().identityColumn() != null)
        return source;
    }
    throw new PostgreSQLFeatureNotSupportedException("A locking clause of a view, a system catalog, or a subquery is not supported by the"
        + " postgresql language (" + item.item().position() + ")");
  }

  public SelectPlan plan(final SelectStatement select) {
    return plan(select, false);
  }

  /**
   * The plan of the query of an {@code INSERT}. In a plain {@code SELECT}, also inside parentheses or behind a {@code WITH}, an
   * output that is only a string literal or {@code NULL} keeps the type {@code unknown}, and the column that takes it decides what
   * it is, as PostgreSQL resolves it (a {@code NULL} is a {@code bigint} for a {@code bigint} column, {@code '5'} is a number for
   * a number column). The operands of a set operation agree on a type before the column is looked at.
   *
   * @param untypedLiterals false for a query whose literals are typed here ({@code VALUES} with a clause of its own)
   */
  public QueryPlan planForInsert(final Statement query, final boolean untypedLiterals) {
    return planQuery(query, untypedLiterals);
  }

  private SelectPlan plan(final SelectStatement written, final boolean keepUnknown) {
    final SelectStatement select = SelectListUnnest.rewrite(written);
    // the tables of this query read only the columns that it names anywhere (fork issue #90); a nested query sets its own
    final Set<String> outerNames = namedColumns;
    namedColumns = ColumnNames.of(select);
    final boolean outerStopsEarly = stopsEarly;
    stopsEarly = select.limit() != null && select.orderBy().isEmpty() && select.groupBy().isEmpty() && !hasAggregate(select);
    try {
      final SelectPlan plan = planSelect(written, select, keepUnknown);
      // EXISTS can have a list without an item
      if (!written.items().isEmpty() && written.items().get(0) instanceof SelectItem.Star && !plan.columns().isEmpty())
        reads.starred.put(written.items().get(0), plan.columns().get(0).name());
      return plan;
    } finally {
      namedColumns = outerNames;
      stopsEarly = outerStopsEarly;
    }
  }

  /**
   * The names of the columns that {@link SelectListUnnest} gave a {@link SelectListUnnest#PLANNED_NAME} to, as their names were not
   * known before the subqueries in them were planned.
   */
  private void nameAsWritten(final SelectStatement written, final List<PostgreSQLResultSet.Column> columns) {
    for (int i = 0; i < columns.size(); i++) {
      final PostgreSQLResultSet.Column column = columns.get(i);
      if (column.name().startsWith(SelectListUnnest.PLANNED_NAME) && written.items().get(i) instanceof SelectItem.Projection projection)
        columns.set(i, new PostgreSQLResultSet.Column(columnName(projection.expression()), column.typeName(), column.table(),
            column.ordinal(), column.modified()));
    }
  }

  /** The line of a plan whose condition is constantly not true, the {@code One-Time Filter: false} of PostgreSQL (fork issue #738). */
  static final String NEVER_TRUE = "READ NOTHING, the condition is never true";

  /** The line of a plan with a {@link OneTimeFilter}. */
  static final String ONE_TIME = "ONE-TIME FILTER, tested before a row is read";

  /**
   * The lines of a plan: those of the source, then one for each step applied to its rows, then the warnings. They are built when
   * they are read, from these values alone.
   *
   * @param exactReason why a nearest neighbour search is an exact scan, {@code null} for none
   * @param groupKeys   the number of group keys, -1 for a statement that does not group
   * @param windows     the number of window functions, 0 for none
   */
  private record PlanSteps(Supplier<List<String>> source, String exactReason, boolean gated, Evaluable where,
      int groupKeys, int aggregates, Evaluable having, int windows,
      int outputs, boolean distinct, int sortKeys, boolean inIndexOrder, int distinctOnKeys, boolean offset, boolean limit,
      List<String> warnings) implements Supplier<List<String>> {
    @Override
    public List<String> get() {
      final List<String> steps = new ArrayList<>(source.get());
      if (exactReason != null)
        steps.add("SCAN + SORT exact distance (" + exactReason + ")");
      if (gated)
        steps.add(ONE_TIME);
      if (where != null)
        steps.add("FILTER WHERE");
      if (where != null && where.isNeverTrue() || having != null && having.isNeverTrue())
        steps.add(NEVER_TRUE);
      if (groupKeys >= 0)
        steps.add("AGGREGATE " + groupKeys + " group key(s), " + aggregates + " aggregate(s)");
      if (having != null)
        steps.add("FILTER HAVING");
      if (windows > 0)
        steps.add("WINDOW " + windows + " function(s)");
      steps.add("PROJECT " + outputs + " column(s)");
      if (distinct)
        steps.add("DISTINCT");
      if (sortKeys > 0)
        steps.add("SORT " + sortKeys + " key(s)" + (inIndexOrder ? ", OF THE FIRST ROWS IN THE ORDER OF AN INDEX" : ""));
      if (distinctOnKeys > 0)
        steps.add("DISTINCT ON " + distinctOnKeys + " key(s)");
      if (offset)
        steps.add("OFFSET");
      if (limit)
        steps.add("LIMIT");
      for (final String warning : warnings)
        steps.add("WARNING: " + warning);
      return steps;
    }
  }

  private SelectPlan planSelect(final SelectStatement asWritten, final SelectStatement select, final boolean keepUnknown) {
    // PostgreSQL takes the terms that every branch of an OR has in common out of it before it plans
    // (prepqual.c); a statement that is only described stays as written, as the first place of a parameter in the text gives its type
    final Expression written = parameters.isDescribing() ? select.where() : OrFactoring.factor(select.where());
    final boolean grouping = !select.groupBy().isEmpty() || select.having() != null || hasAggregate(select);

    RelationSource source;
    JoinPlanner.Result joined = null;
    if (hasJoin(select.from())) {
      joined = joinPlanner().plan(select.from(), written, joins -> testedBeforeGrouping(select, joins), true);
      source = joined.source();
    } else
      source = planFrom(select.from());
    final RelationScope scope = new RelationScope(source.columns(), catalog, subqueryPlanner(), source.outputs(), outerScope);
    final Expression whereClause = ExpressionCompiler.and(written, testedBeforeGrouping(select, scope));
    final ExpressionCompiler compiler = new ExpressionCompiler(scope, parameters);
    final SameExpressions same = new SameExpressions(
        new RelationScope(source.columns(), catalog, subqueryPlanner(), source.outputs(), outerScope));

    Evaluable where = null;
    TermsOfOneTable whereTerms = null;
    // the compiled terms that are tested once; each is compiled one time, as a subquery in it is planned with each compilation
    final List<Evaluable> once = new ArrayList<>(joined == null ? List.of() : joined.once());
    final List<Evaluable> folded = new ArrayList<>(joined == null ? List.of() : joined.constants());
    if (whereClause != null) {
      if (joined != null)
        where = compiler.compileFilter(whereClause, "WHERE");
      else {
        whereTerms = termsOfOneTable(whereClause, compiler, scope, select.from().isEmpty());
        where = whereTerms.filter();
        once.addAll(whereTerms.once());
        folded.addAll(whereTerms.constants());
      }
      if (joined != null && !where.isNeverTrue()) {
        // the join planner applied the terms it could place below the joins; the others are the filter on top
        final List<Evaluable> above = new ArrayList<>();
        for (final Expression term : joined.remaining())
          above.add(compiler.compileFilter(term, "WHERE"));
        where = above.isEmpty() ? null : JoinPlanner.allOf(above);
      } else if (source instanceof TableSource tableSource)
        source = chooseAccessPath(tableSource, whereClause, compiler);
    }
    // the columns the WHERE clause reads, now that nothing else is compiled (fork issue #85)
    final BitSet whereColumns = scope.usedColumns();
    final boolean whereAskedForSubquery = scope.askedForSubquery();

    // grouping: the select list, HAVING and ORDER BY are then typed over the group rows
    SelectPlan.GroupStage group = null;
    GroupingScope groupingScope = null;
    GroupBy groupBy = null;
    ExpressionCompiler outputCompiler = compiler;
    if (grouping) {
      final GroupBy built = groupBy(select, compiler, same);
      groupBy = built;
      final List<Expression> groupAsts = built.keys();
      final List<Evaluable> groupEvaluables = new ArrayList<>();
      for (final Expression expression : groupAsts) {
        // grouped by, an unknown literal is text, as in PostgreSQL, also in the query of an INSERT
        Evaluable key = compiler.resolveOutput(compiler.compile(expression));
        Comparison.requireEquality(key.type());
        // grouped by a column with COLLATE, the bare column is not grouped by, as in PostgreSQL: the key is not the slot of a column
        if (expression instanceof Expression.UnaryOp unary && unary.operator().isCollation() && key instanceof Evaluable.Slot column)
          key = new Evaluable.Node(column.type(), column::eval, column);
        groupEvaluables.add(key);
      }
      final List<RelationSource.Field> fields = source.columns();
      // the same columns in this query alone, to tell a column of FROM from one of a query around it
      final ExpressionCompiler local = new ExpressionCompiler(
          new RelationScope(fields, catalog, subqueryPlanner(), source.outputs()), parameters);
      groupingScope = new GroupingScope(groupAsts, groupEvaluables, compiler, local,
          () -> built.sets() != null ? new BitSet() : determinedByPrimaryKey(select.from(), fields, groupEvaluables),
          subqueryPlanner(), built.sets(), same, reads);
      outputCompiler = new ExpressionCompiler(groupingScope, parameters);
    }

    // window functions: the select list and ORDER BY compile one to a slot after the input row, which the window stage fills;
    // WHERE, GROUP BY and HAVING refuse it (42P20). In a grouping query the input row of the windows is the group row (keys, then
    // aggregates), whose width is known when the statement is compiled, and the windows may read the keys and the aggregates.
    final WindowScope windowScope = grouping ? new WindowScope(groupingScope, outputCompiler, -1, scope, parameters)
        : new WindowScope(scope, compiler, source.columns().size(), scope, parameters);
    windowScope.same = same;
    final ExpressionCompiler listCompiler = new ExpressionCompiler(windowScope, parameters);

    // the select list
    final List<Evaluable> outputs = new ArrayList<>();
    final List<String> names = new ArrayList<>();
    final List<Expression> asts = new ArrayList<>();
    final List<TypeModifiers> modified = new ArrayList<>();
    for (final SelectItem item : select.items()) {
      if (item instanceof SelectItem.Star star) {
        final List<Expression.ColumnRef> expanded = scope.expand(star);
        if (reads.stars != null && !scope.starMergesColumns(star)
            && scope.tablesStarred(star).stream().anyMatch(this::columnsMayMove))
          // columns that share a name cannot be written one by one
          if (expanded.stream().noneMatch(scope::sharesItsName))
            reads.stars.put(star, expanded);
        modified.addAll(scope.modifiedTypes(star, expanded));
        for (final Expression.ColumnRef reference : expanded) {
          outputs.add(listCompiler.compile(reference));
          names.add(reference.column().value());
          asts.add(reference);
          if (scope.sharesItsName(reference))
            same.keepApart(reference);
        }
      } else if (item instanceof SelectItem.Projection projection) {
        if (groupingScope != null)
          groupingScope.preferred = keyNamed(groupBy, projection.alias() != null ? projection.alias().value() : outputName(projection.expression()));
        final Evaluable compiled = listCompiler.compile(projection.expression());
        if (groupingScope != null)
          groupingScope.preferred = -1;
        final Evaluable output = keepUnknown ? compiled : listCompiler.resolveOutput(compiled);
        outputs.add(output);
        names.add(projection.alias() != null ? projection.alias().value() : columnName(projection.expression()));
        asts.add(projection.expression());
        modified.add(TypeModifiers.of(projection.expression(), scope));
      }
    }
    if (keepUnknown)
      typeComparedOutputs(select, names, asts, same, outputs, listCompiler);
    if (select.distinct())
      for (final Evaluable output : outputs)
        Comparison.requireEquality(output.type());

    Evaluable having = null;
    if (select.having() != null) {
      final List<Expression> terms = new ArrayList<>();
      havingTerms(select.having(), groupBy.keys(), same, terms);
      // PostgreSQL copies a term that is tested once into WHERE (subquery_planner), but not one with a subquery that it runs as a
      // SubPlan (IN, ANY, ALL), and none beside GROUPING SETS, where the empty set has a row without any input
      final boolean copied = !parameters.isDescribing() && groupBy.sets() == null;
      final List<Evaluable> conditions = new ArrayList<>(terms.size());
      for (final Expression term : terms) {
        final int before = groupingScope.columnsRead;
        final Evaluable condition = outputCompiler.compileFilter(term, terms.size() < 2 ? "HAVING" : "AND");
        conditions.add(condition);
        // one that reads the group row, as a term that repeats a key of GROUP BY does, has to stay
        final boolean read = groupingScope.columnsRead > before;
        if (!copied || read || ExpressionCompiler.containsAggregate(term) || hasSubPlan(term))
          continue;
        if (condition.isConstant() && condition.isPure() || JoinPlanner.fixed(term))
          folded.add(condition);
        else if (isTestedOnce(term, read))
          once.add(condition);
      }
      having = Evaluable.All.of(conditions);
    }
    // ORDER BY: a key is an output column (by position or name) or an expression over the input row
    final List<SelectPlan.SortKey> sortKeys = new ArrayList<>();
    final List<Evaluable> extras = new ArrayList<>();
    final KeyTargets targets = new KeyTargets(outputs, extras, new ArrayList<>(asts), same, listCompiler);
    final boolean distinctOn = !select.distinctOn().isEmpty();
    for (final SortItem item : select.orderBy()) {
      int position = outputIndex(item.expression(), names, asts, same, "ORDER BY");
      if (position < 0) {
        refuseConstantKey(item.expression(), "ORDER BY");
        if (select.distinct()) {
          position = same.indexOf(asts, item.expression());
          if (position < 0)
            throw PostgreSQLReferenceException.invalidReference("for SELECT DISTINCT, ORDER BY expressions must appear in select list");
        } else
          // with DISTINCT ON an expression that is already a column of the row is that column, so that the two clauses meet on it
          position = targets.add(item.expression(), distinctOn);
      }
      final Boolean nullsFirst = item.nulls() == SortItem.Nulls.FIRST ? Boolean.TRUE
          : item.nulls() == SortItem.Nulls.LAST ? Boolean.FALSE : null;
      sortKeys.add(sortKey(position, targets.value(position), item.direction() == SortItem.Direction.DESC, nullsFirst));
    }
    final int[] distinctKeys = distinctOn ? distinctOnKeys(select.distinctOn(), names, targets, sortKeys) : new int[0];

    for (final Expression.Window window : select.windows())
      windowScope.check(window);

    // HAVING, or grouping sets, without a key and without an aggregate: PostgreSQL answers from no row at all, and neither reads the
    // input nor tests WHERE (is_degenerate_grouping of planner.c), nor what a join, a view or a derived table of FROM does inside
    if (groupingScope != null && (select.having() != null || groupBy.sets() != null) && groupBy.keys().isEmpty()
        && groupingScope.specs.isEmpty()) {
      // PostgreSQL has resolved every column and computed the constant terms by then, so those errors stay, in that order
      groupingScope.refuseNotGrouped();
      if (!parameters.isDescribing())
        for (final Evaluable term : folded)
          term.eval(new Object[0]);
      where = new Evaluable.Constant(PgType.BOOL, false);
      whereTerms = null;
      once.clear();
    }
    // a WHERE or HAVING that is constantly false is all that PostgreSQL keeps of the conditions
    final boolean never = where != null && where.isNeverTrue() || having != null && having.isNeverTrue();
    final OneTimeFilter gate = never ? null : OneTimeFilter.of(folded, once);

    // LIMIT and OFFSET: constants, typed bigint
    final ExpressionCompiler constants = new ExpressionCompiler(reference -> {
      throw PostgreSQLReferenceException.invalidReference("argument of LIMIT or OFFSET must not contain variables");
    }, parameters);
    final Evaluable limit = countOf(select.limit(), "LIMIT", constants);
    final Evaluable offset = countOf(select.offset(), "OFFSET", constants);

    if (joined == null)
      source = withConditions(source, where == null || never ? List.of() : conjuncts(whereClause), scope,
          limit == null || grouping || select.distinct() || distinctOn || !windowScope.isEmpty() ? null : firstRows(select, sortKeys, targets, scope));

    // ORDER BY <distance> LIMIT k: an index search when an LSM_VECTOR index of the metric exists, else the exact scan and sort
    String exactReason = null;
    final VectorDistance nearest = nearestNeighbourKey(select, grouping, sortKeys, outputs, extras);
    if (nearest != null) {
      if (where != null)
        exactReason = "a WHERE clause is an exact scan";
      else if (source instanceof TableSource tableSource) {
        final VectorSearchSource.Choice choice = VectorSearchSource.choose(database, tableSource, nearest, limit, offset);
        if (choice.source() != null)
          source = choice.source();
        else
          exactReason = choice.reason();
      } else
        exactReason = "the statement does not read one table";
    }

    if (groupingScope != null)
      group = groupingScope.stage(joinMemoryCap);

    final List<PostgreSQLResultSet.Column> columns = new ArrayList<>();
    final BitSet recordIds = new BitSet();
    for (int i = 0; i < outputs.size(); i++) {
      final RelationSource.Field origin = scope.tableColumnOf(asts.get(i));
      columns.add(new PostgreSQLResultSet.Column(names.get(i), outputs.get(i).typeName(), origin == null ? null : origin.table(),
          origin == null ? 0 : origin.ordinal(), modified.get(i)));
      recordIds.set(i, compiler.recordIdColumn(asts.get(i)) != null);
    }
    if (select != asWritten)
      nameAsWritten(asWritten, columns);

    // a join that no edge, link or index supports: the plan says so, and the engine writes the log line once per statement
    final List<String> warnings = JoinWarnings.of(source);
    final WindowStage windows = windowScope.isEmpty() ? null : windowScope.stage(group == null ? -1 : group.rowWidth(),
        groupBy == null ? List.of() : groupBy.keys());
    // a volatile call or a subquery in WHERE must not run again when the rows have to be sorted after all
    final TableSource.IndexOrder indexOrder = limit == null || grouping || select.distinct() || distinctOn || windows != null || gate != null
        || where != null && !where.isPure() || !(source instanceof TableSource ordered) ? null : indexOrder(select.orderBy(), sortKeys, targets, ordered);
    // the plan lines are built when they are read (EXPLAIN, the plan of a result set): a statement is planned on every call
    final PlanSteps steps = new PlanSteps(source.planLines(), exactReason, gate != null, where, group == null ? -1 : group.keyCount(),
        group == null ? 0 : group.aggregateCount(), having, windows == null ? 0 : windows.count(), outputs.size(),
        select.distinct(), sortKeys.size(), indexOrder != null, distinctKeys.length, offset != null, limit != null, warnings);

    // A scan of one table reads only the columns that the compiled expressions read, and applies the WHERE clause to a row that holds
    // only its own columns, reading the rest for the records that pass (fork issue #85). The plan lines above are those of the
    // statement, whatever the scan does. Not for a join, a subquery (either way), a window function or a source that is not a scan.
    // For the three others that read one table by a scan, the rows hold the columns that the statement names, and the scan tests the
    // terms before the first one that has to stay on this thread (fork issue #814).
    Evaluable filter = where;
    if (joined == null && !readsAQueryAround() && windows == null && !scope.askedForSubquery() && source instanceof TableSource scan
        && scan.access() == TableSource.Access.SCAN) {
      if (where != null && !whereAskedForSubquery) {
        source = scan.withScanFilter(where, whereColumns, scope.usedColumns());
        filter = null;
      } else
        source = scan.withReadColumns(scope.usedColumns());
    } else if (whereTerms != null && where != null && !where.isNeverTrue() && source instanceof TableSource scan
        && scan.access() == TableSource.Access.SCAN) {
      final RelationScope asked = scope.unused();
      final ExpressionCompiler apart = new ExpressionCompiler(asked, parameters);
      final List<Expression> terms = whereTerms.terms();
      final ScanTerms split = ScanTerms.of(whereTerms.conditions(), i -> apart.compileFilter(terms.get(i), "WHERE"));
      if (split.scanned() != null && !split.scanned().isConstant()) {
        source = scan.withScanFilter(split.scanned(), asked.usedColumns());
        filter = split.rest();
      }
    }

    final GroupBy groups = groupBy;
    return new SelectPlan(source, gate, filter, group, having, outputs.toArray(new Evaluable[0]), extras.toArray(new Evaluable[0]),
        columns,
        select.distinct(), sortKeys, distinctKeys, indexOrder, limit, offset, steps, warnings, windows, recordIds, parameters.temporaryFiles(),
        scans, joinMemoryCap, () -> takesConditions(select, asts, groups, windowScope, distinctKeys, targets,
            new ExpressionCompiler(scope.unused(), parameters)));
  }

  // ---- conditions from outside ----

  /**
   * By output column, the expression that a condition of the query around can test in the {@code WHERE} of this one, {@code null} for none
   * (fork issue #990). A row that a {@code LIMIT} counts, that an aggregate or a window function reads, or that {@code DISTINCT ON}
   * prefers must not be dropped, so only a value that is the same for all rows of its group, partition, or {@code DISTINCT ON} key gives one. A
   * volatile value is computed once for each row, in the select list.
   */
  private static List<Expression> takesConditions(final SelectStatement select, final List<Expression> asts, final GroupBy groupBy,
      final WindowScope windows, final int[] distinctKeys, final KeyTargets targets, final ExpressionCompiler input) {
    final List<Expression> out = new ArrayList<>(Collections.nCopies(asts.size(), null));
    // a query that groups without a key has a row from no row, and one with grouping sets has rows without their keys
    if (select.limit() != null || select.offset() != null || groupBy != null && (groupBy.keys().isEmpty() || groupBy.sets() != null))
      return out;
    for (int i = 0; i < asts.size(); i++) {
      final Expression value = asts.get(i);
      // a condition is planned anew by name, which does not tell two columns of one name apart
      if (!targets.same().isApart(value) && !ReadTwice.callsVolatile(value) && !ReadTwice.mayChange(value)
          && !ExpressionCompiler.containsAggregate(value) && !hasWindow(value)
          // these have no type of their own
          && !(value instanceof Expression.ParameterRef) && !(value instanceof Expression.NullLiteral)
          && NeverFails.test(value, input::compile) && windows.arePartitionedBy(value) && (distinctKeys.length == 0 || isKey(i, distinctKeys, targets)))
        out.set(i, value);
    }
    return out;
  }

  private static boolean isKey(final int output, final int[] distinctKeys, final KeyTargets targets) {
    return Arrays.stream(distinctKeys).anyMatch(
        key -> key == output || targets.same().same(targets.asts().get(key), targets.asts().get(output)));
  }

  /** The plan of a query in {@code FROM} before it is known which conditions of the query around go into it. */
  private QueryPlan outlineOf(final Statement query) {
    final boolean before = reads.outline;
    // the recursive term of a query keeps its conditions where they are written, as each round reads its sources again
    reads.outline |= reads.scope == null;
    try {
      return planQuery(query, false);
    } finally {
      reads.outline = before;
    }
  }

  /**
   * How to plan the query of a source again, {@code null} for one in a recursive term.
   *
   * @param unnamed the count of subqueries without a name when it was planned first, as its columns can carry such a name
   */
  private MaterializedSource.Inner replanned(final Statement query, final String holder, final int unnamed, final boolean unfinished) {
    return reads.scope != null ? null : new MaterializedSource.Inner(query, (other, subqueries) -> {
      // the subqueries of a condition keep the plan of where they are written, and run once
      planned.putAll(subqueries);
      final int before = unnamedSubqueries;
      unnamedSubqueries = unnamed;
      try {
        // a view is planned again when conditions go into it
        return keptSource(VIEW.equals(holder) ? unrecorded(() -> planQuery(other, false)) : planQuery(other, false), holder);
      } finally {
        unnamedSubqueries = before;
      }
    }, unfinished);
  }

  /** The source with those of the terms in its query that it can take there; the caller still tests all of them. */
  private RelationSource withConditions(final RelationSource source, final List<Expression> terms, final RelationScope scope,
      final InnerConditions.FirstRows first) {
    if (!(source instanceof MaterializedSource kept) || kept.inner() == null || parameters.isDescribing())
      return source;
    final MaterializedSource.Inner inner = kept.inner();
    final ExpressionCompiler compiler = new ExpressionCompiler(scope.unused(), parameters);
    final List<InnerConditions.Condition> conditions = terms.stream().map(term -> InnerConditions.Condition.of(term, scope,
        subquery -> planned().containsKey(subquery) && !dependsOnItsTime(subquery), compiler::compile)).filter(Objects::nonNull).toList();
    final Statement query = InnerConditions.into(inner.query(), kept.plan(), conditions, conditions.size() == terms.size() ? first : null);
    if (query == inner.query() && !inner.unfinished())
      return source;
    if (reads.outline) {
      ++reads.leftOut;
      return source;
    }
    final Map<Statement, Planned<Subquery>> subqueries = new IdentityHashMap<>();
    for (final InnerConditions.Condition condition : conditions)
      for (final Statement subquery : condition.subqueries())
        subqueries.put(subquery, planned.get(subquery));
    return kept.of(query, subqueries);
  }

  /**
   * The rows that {@code ORDER BY} and {@code LIMIT} keep, {@code null} when a key is no column of the source. A count that is computed could be
   * another one the second time, so only one that is written, or a parameter, goes in.
   */
  private static InnerConditions.FirstRows firstRows(final SelectStatement select, final List<SelectPlan.SortKey> keys, final KeyTargets targets,
      final RelationScope scope) {
    final Expression most = select.offset() == null ? select.limit() instanceof Expression.IntegerLiteral
        || select.limit() instanceof Expression.ParameterRef ? select.limit() : null
        : select.limit() instanceof Expression.IntegerLiteral limit && select.offset() instanceof Expression.IntegerLiteral offset
            ? new Expression.IntegerLiteral(limit.position(), limit.value().add(offset.value())) : null;
    if (most == null || most instanceof Expression.IntegerLiteral count && count.value().bitLength() > 63 || keys.isEmpty())
      return null;
    final List<Integer> columns = new ArrayList<>(keys.size());
    for (final SelectPlan.SortKey key : keys) {
      final int column = targets.asts().get(key.position()) instanceof Expression.ColumnRef reference ? scope.positionOf(reference) : -1;
      if (column < 0)
        return null;
      columns.add(column);
    }
    return new InnerConditions.FirstRows(columns, select.orderBy(), most);
  }

  // ---- the keys of ORDER BY and DISTINCT ON ----

  /**
   * The columns of {@code ORDER BY} without those that the lookup of the table gives one value, when an index has its rows in their order
   * (fork issue #957), {@code null} otherwise. All of them have the same direction then.
   */
  private static TableSource.IndexOrder indexOrder(final List<SortItem> items, final List<SelectPlan.SortKey> keys, final KeyTargets targets,
      final TableSource table) {
    if (table.access() != TableSource.Access.INDEX)
      return null;
    final List<Column> columns = new ArrayList<>();
    boolean descending = false;
    for (int i = 0; i < keys.size(); i++) {
      if (!(targets.value(keys.get(i).position()) instanceof Evaluable.Slot slot)
          || slot.index() >= table.table().columns().size())
        return null;
      final Column column = table.table().columns().get(slot.index());
      if (table.keyColumns().contains(column) || columns.contains(column))
        continue;
      final boolean down = items.get(i).direction() == SortItem.Direction.DESC;
      if (!columns.isEmpty() && down != descending)
        return null;
      descending = down;
      columns.add(column);
    }
    final TableSource.IndexOrder order = new TableSource.IndexOrder(columns, descending);
    return !columns.isEmpty() && table.holdsInOrder(order) ? order : null;
  }

  /**
   * The values that the keys of {@code ORDER BY} and {@code DISTINCT ON} read in a row: the output values, then the extra keys.
   *
   * @param asts the expression of each of those values, in the same order
   */
  private record KeyTargets(List<Evaluable> outputs, List<Evaluable> extras, List<Expression> asts, SameExpressions same,
      ExpressionCompiler compiler) {
    Evaluable value(final int position) {
      return position < outputs.size() ? outputs.get(position) : extras.get(position - outputs.size());
    }

    /**
     * Where the value of a key that names no output column is. With {@code reuse} the first value that is the same expression
     * answers, as in {@code findTargetlistEntrySQL99} of PostgreSQL ({@link SameExpressions}).
     * Otherwise, and when there is none, the key is a new extra value.
     */
    int add(final Expression expression, final boolean reuse) {
      final Evaluable key = compiler.resolveOutput(compiler.compile(expression));
      final int known = reuse ? same.indexOf(asts, expression) : -1;
      if (known >= 0)
        return known;
      asts.add(expression);
      extras.add(key);
      return asts.size() - 1;
    }
  }

  /** A constant that is not an integer is no key of a query's {@code ORDER BY} or {@code DISTINCT ON}: SQLSTATE {@code 42601}. */
  private static void refuseConstantKey(final Expression expression, final String clause) {
    if (expression instanceof Expression.StringLiteral || expression instanceof Expression.DecimalLiteral
        || expression instanceof Expression.BooleanLiteral || expression instanceof Expression.NullLiteral)
      throw new PostgreSQLSyntaxException("non-integer constant in " + clause);
  }

  private static SelectPlan.SortKey sortKey(final int position, final Evaluable key, final boolean descending,
      final Boolean nullsFirst) {
    Comparison.refuseJsonOrder(key.type());
    if (!Comparison.isComparable(key.type()))
      throw new PostgreSQLFeatureNotSupportedException("ORDER BY a value of type " + key.type().displayName() + " is not supported");
    return new SelectPlan.SortKey(position, Comparison.ordering(key.type(), descending, nullsFirst));
  }

  /**
   * The positions of the keys of {@code DISTINCT ON}, and the sort that puts the rows of one value of them together
   * ({@code transformDistinctOnClause} of PostgreSQL): {@code ORDER BY} starts with keys of {@code DISTINCT ON}, in any order,
   * and the keys that it lacks are added to the sort, ascending, which they can be only when it has no other key before.
   *
   * @throws PostgreSQLReferenceException with SQLSTATE {@code 42P10} when {@code ORDER BY} does not start so
   */
  private static int[] distinctOnKeys(final List<Expression> keys, final List<String> names, final KeyTargets targets,
      final List<SelectPlan.SortKey> sortKeys) {
    final Set<Integer> wanted = new LinkedHashSet<>();
    for (final Expression expression : keys) {
      int position = outputIndex(expression, names, targets.asts(), targets.same(), "DISTINCT ON");
      if (position < 0) {
        refuseConstantKey(expression, "DISTINCT ON");
        position = targets.add(expression, true);
      }
      wanted.add(position);
    }

    boolean otherKeys = false;
    final Set<Integer> sorted = new HashSet<>();
    for (final SelectPlan.SortKey key : sortKeys) {
      // a value that is sorted by already decides nothing more, so PostgreSQL drops a repeated key
      if (!sorted.add(key.position()))
        continue;
      if (!wanted.contains(key.position()))
        otherKeys = true;
      else if (otherKeys)
        throw distinctOnOrder();
    }
    for (final int position : wanted)
      if (!sorted.contains(position)) {
        if (otherKeys)
          throw distinctOnOrder();
        final Evaluable key = targets.value(position);
        Comparison.requireEquality(key.type());
        sortKeys.add(sortKey(position, key, false, null));
      }
    return wanted.stream().mapToInt(Integer::intValue).toArray();
  }

  private static PostgreSQLReferenceException distinctOnOrder() {
    return PostgreSQLReferenceException.invalidReference("SELECT DISTINCT ON expressions must match initial ORDER BY expressions");
  }

  /** Whether an expression of this planner's query can read a column of a query around it. */
  private boolean readsAQueryAround() {
    return outerScope != null && !(outerScope instanceof UnreadableScope unreadable && unreadable.readsNothing());
  }

  // ---- queries inside queries ----

  /**
   * What the expressions of this {@code SELECT} ask for a subquery: it is planned with the common table expressions that are visible
   * here, run once when the first row needs it, and its rows are kept under the memory cap of the joins (SQLSTATE {@code 53200}).
   */
  private SubqueryPlanner subqueryPlanner() {
    return new SubqueryPlanner() {
      @Override
      public Subquery plan(final Statement query) {
        return planSubquery(query);
      }

      @Override
      public Evaluable exists(final Statement query, final ExpressionCompiler outer) {
        return planExists(query, outer);
      }

      @Override
      public CorrelatedRows correlated(final Statement query, final ExpressionCompiler outer) {
        return planCorrelated(query, query, outer, true);
      }
    };
  }

  /**
   * A subquery that reads columns of the query around it: planned once with placeholders to learn which columns it reads (none:
   * it is no correlated subquery, {@code null}), then planned again for each different row of values of those columns, run, and
   * remembered under the values. Each plan is the plan of a query whose outer columns are constants, so a key equality on an
   * indexed column is an index lookup. The answers kept are bounded in number; a subquery that reads many different rows of the
   * outer query costs one plan and one run for each, until {@link CorrelatedGroups} takes over (fork issue #717).
   *
   * @param key      what {@link #learn} keeps the answer of the first planning under
   * @param grouping whether the rows are those of a value of an expression, which {@link CorrelatedGroups} may compute for all
   *                 keys at once: not for a {@code LATERAL} subquery or an {@code EXISTS}
   */
  private SubqueryPlanner.CorrelatedRows planCorrelated(final Statement key, final Statement query, final ExpressionCompiler outer,
      final boolean grouping) {
    // to learn it once more at each level of subqueries inside each other would double the work with each level
    final Planned<Learned> known = reads.learned.get(key);
    if (known != null && known.what().outer().isEmpty())
      return null;
    // planned again while the statement runs: with the WITH queries that are visible here, not those that are defined after it
    final SelectPlanner later = new SelectPlanner(database, catalog, parameters, joinMemoryCap, Map.copyOf(ctes), outerScope, reads);
    later.groupScans = scans;
    later.stopsEarly = stopsEarly;
    return later.correlatedRows(key, query, outer, grouping);
  }

  private SubqueryPlanner.CorrelatedRows correlatedRows(final Statement key, final Statement query, final ExpressionCompiler outer,
      final boolean grouping) {
    final int roundReads = reads.roundReads;
    final Learned learned = learn(key, query, outer);
    final OuterBindings discovery = learned.outer();
    final QueryPlan probe = learned.probe();
    if (discovery.isEmpty())
      return null;
    if (query instanceof LockingSelectStatement)
      throw new PostgreSQLFeatureNotSupportedException("A locking clause of a subquery that reads a column of the query around it is not"
          + " supported by the postgresql language (" + query.position() + ")");
    final List<Evaluable> readers = discovery.readers();
    final List<PgType> types = probe.outputTypes();
    final List<String> typeNames = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : probe.columns())
      typeNames.add(column.typeName());
    final Map<List<Object>, List<Object[]>> answers = new java.util.LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(final Map.Entry<List<Object>, List<Object[]>> eldest) {
        return size() > MAX_REMEMBERED_ANSWERS;
      }
    };
    // inside the recursive term of a recursive query, an answer kept from an earlier round is not the answer of this one: the
    // recursive term drops them with the rows that it resets (the holder runs nothing itself)
    final MaterializedSource.Materialization holder = materialization(probe, "a correlated subquery");
    holder.onReset(answers::clear);
    markIfReadingARound(holder, roundReads);
    final CorrelatedGroups groups = grouping && query instanceof SelectStatement select
        ? new CorrelatedGroups(select, outer, discovery) : null;
    if (groups != null) {
      holder.onReset(groups::forget);
      reads.groups.add(groups);
    }
    // under a LIMIT the rows that come may never be asked for
    final boolean looksAhead = groups != null && !stopsEarly && oneRowOfAggregates((SelectStatement) query);
    return new SubqueryPlanner.CorrelatedRows() {
      @Override
      public boolean looksAhead() {
        return looksAhead;
      }

      @Override
      public synchronized Iterator<Object[]> aheadOf(final Object[] outerRow, final Iterator<Object[]> rest) {
        return looksAhead ? groups.aheadOf(outerRow, rest) : rest;
      }

      @Override
      public List<PgType> types() {
        return types;
      }

      @Override
      public List<String> typeNames() {
        return typeNames;
      }

      @Override
      public List<String> names() {
        return probe.columns().stream().map(PostgreSQLResultSet.Column::name).toList();
      }

      @Override
      public boolean holdsRecordIds(final int column) {
        return probe.holdsRecordIds(column);
      }

      @Override
      public synchronized List<Object[]> rows(final Object[] outerRow) {
        final List<Object> key = new ArrayList<>(readers.size());
        for (final Evaluable reader : readers)
          key.add(SelectPlan.normalize(reader.eval(outerRow)));
        List<Object[]> rows = answers.get(key);
        if (rows == null && groups != null)
          rows = groups.rows(outerRow);
        if (rows == null) {
          final long read = reads.rowsRead.rows();
          rows = thrownAway(() -> materialization(inside(discovery.bind(outerRow)).planQuery(query, false),
              "a correlated subquery").rows());
          if (groups != null)
            groups.ran(reads.rowsRead.rows() - read);
          answers.put(key, rows);
        }
        return rows;
      }
    };
  }

  /**
   * What a subquery reads of the query around it, which {@code outer} compiles for: planned the first time, and looked up again later
   * under {@code key}, which is the query itself unless the caller makes a new one each time.
   */
  private Learned learn(final Statement key, final Statement query, final ExpressionCompiler outer) {
    final Planned<Learned> known = reads.learned.get(key);
    final OuterBindings again = known == null ? null : known.what().outer().over(outer);
    // an uncorrelated subquery is planned once more to be run, and its reads of a round are counted there
    if (again != null && (again.isEmpty() || useAgain(known)))
      return new Learned(again, known.what().probe());
    final Mark mark = mark();
    final OuterBindings discovery = OuterBindings.discovering(outer);
    final Learned learned = new Learned(discovery, inside(discovery).planQuery(query, false));
    if (!discovery.isEmpty())
      refuseAggregatesOfTheOuterQuery(query, discovery);
    if (reads.learned.put(key, planned(learned, mark)) == null)
      reads.learnedInOrder.add(key);
    return learned;
  }

  /**
   * Runs a query that is planned, run, and then thrown away. What its plans keep goes with them, since nothing reads it again and
   * the files must not add up over the outer rows: the rows of derived tables, and the groups of correlated aggregates
   * (fork issue #731). So does what was learned of its subqueries: a view in it is parsed again for each outer row.
   */
  private <T> T thrownAway(final Supplier<T> work) {
    final int sources = reads.sources.size();
    final int groups = reads.groups.size();
    final int learned = reads.learnedInOrder.size();
    try {
      return work.get();
    } finally {
      final List<Statement> forgotten = reads.learnedInOrder.subList(learned, reads.learnedInOrder.size());
      forgotten.forEach(reads.learned::remove);
      forgotten.clear();
      final List<MaterializedSource.Materialization> made = reads.sources.subList(sources, reads.sources.size());
      made.forEach(MaterializedSource.Materialization::release);
      made.clear();
      final List<CorrelatedGroups> grouped = reads.groups.subList(groups, reads.groups.size());
      grouped.forEach(CorrelatedGroups::drop);
      grouped.clear();
    }
  }

  /**
   * How the refusal of an aggregate that belongs to the query around its subquery starts, which {@link WindowStage} knows it by. The
   * refusal spells it out, as the census of the refusals reads the text there; {@code WindowArgumentTypesTest} fails when they differ.
   */
  static final String OUTER_AGGREGATE = "An aggregate over columns of the outer query only";

  /**
   * An aggregate whose arguments read only columns of the outer query ({@code (SELECT max(p.pid))}) is computed by the outer query in
   * PostgreSQL, over the rows of its group. Here the subquery would compute it over its own rows, which is another answer, so the
   * statement is refused. This holds for the body of a {@code WITH} too, and, in a query with no {@code FROM} clause, for the
   * columns that a query inside an argument reads (fork issue #194).
   */
  private void refuseAggregatesOfTheOuterQuery(final Statement query, final OuterBindings outer) {
    if (query instanceof WithStatement with) {
      // the queries inside the body can read the names of the WITH
      inside(outer).withNames(with).refuseAggregatesOfTheOuterQuery(with.body(), outer);
      return;
    }
    if (query instanceof SetOperationStatement set) {
      // an operand of a set operation is a query of this level: an aggregate over outer columns only, in either operand, is the
      // outer query's too (fork issue #372). Each operand is told apart from the other by what it reads itself: a table of the
      // same alias in one operand is no read of the outer query by the other (fork issue #450)
      refuseAggregatesOfAnOperand(set.left(), outer);
      refuseAggregatesOfAnOperand(set.right(), outer);
      return;
    }
    if (!(query instanceof SelectStatement select))
      return;
    // a derived table is a query of its own, which reads of the outer query what it names there and nothing of its siblings
    // (fork issue #450)
    for (final TableReference reference : select.from())
      refuseAggregatesOfDerivedTables(reference, outer);
    final List<Expression> expressions = new ArrayList<>();
    for (final SelectItem item : select.items())
      if (item instanceof SelectItem.Projection projection)
        expressions.add(projection.expression());
    if (select.having() != null)
      expressions.add(select.having());
    for (final SortItem item : select.orderBy())
      expressions.add(item.expression());
    expressions.addAll(select.distinctOn());
    for (final Expression expression : expressions)
      if (aggregateOfTheOuterQuery(expression, outer, select))
        throw new PostgreSQLFeatureNotSupportedException(
            "An aggregate over columns of the outer query only, inside a subquery, is not supported");
  }

  /** One operand or derived table, checked against what it reads of the outer query itself. */
  private void refuseAggregatesOfAnOperand(final Statement operand, final OuterBindings outer) {
    final OuterBindings own = outer.fresh();
    inside(own).planQuery(operand, false);
    if (!own.isEmpty())
      refuseAggregatesOfTheOuterQuery(operand, own);
  }

  private void refuseAggregatesOfDerivedTables(final TableReference reference, final OuterBindings outer) {
    if (reference instanceof TableReference.Subquery derived && !derived.lateral())
      refuseAggregatesOfAnOperand(derived.query(), outer);
    else if (reference instanceof TableReference.Join join) {
      refuseAggregatesOfDerivedTables(join.left(), outer);
      refuseAggregatesOfDerivedTables(join.right(), outer);
    }
  }

  private boolean aggregateOfTheOuterQuery(final Expression expression, final OuterBindings outer, final SelectStatement select) {
    final boolean noFrom = select.from().isEmpty();
    if (expression instanceof Expression.FunctionCall call && ExpressionCompiler.isAggregate(call)) {
      final List<Expression> arguments = ExpressionCompiler.children(call);
      final List<Expression.ColumnRef> references = new ArrayList<>();
      for (final Expression argument : arguments) {
        // with no FROM clause, what a query inside the argument reads from outside itself is a column of a query further out
        if (noFrom && queryReadsOutside(argument, outer))
          return true;
        referencesIn(argument, references);
      }
      // with a FROM clause, a query inside the arguments reads that clause or a query further out: two plans tell (fork issue #372)
      if (!noFrom && hasQuery(arguments) && argumentsReadOnlyTheOuterQuery(arguments, select, outer))
        return true;
      if (references.isEmpty())
        return false;
      for (final Expression.ColumnRef reference : references)
        if (!outer.reads(reference))
          return false;
      return true;
    }
    for (final Expression child : ExpressionCompiler.children(expression))
      if (aggregateOfTheOuterQuery(child, outer, select))
        return true;
    return false;
  }

  /** Whether a query is written anywhere inside the expressions. */
  private static boolean hasQuery(final List<Expression> expressions) {
    for (final Expression expression : expressions) {
      if (expression instanceof Expression.ScalarSubquery || expression instanceof Expression.InSubquery
          || expression instanceof Expression.Exists)
        return true;
      if (hasQuery(ExpressionCompiler.children(expression)))
        return true;
    }
    return false;
  }

  /**
   * Whether the arguments of an aggregate of a query with a {@code FROM} clause read columns of the outer query and none of that
   * clause, with what the queries inside them read from outside themselves (fork issue #372). The arguments are planned as a
   * select list twice, over the {@code FROM} clause and over none. A column of the clause has no plan without it, or is then
   * read from the outer query under the same name, which the plan over the clause did not read from there.
   */
  private boolean argumentsReadOnlyTheOuterQuery(final List<Expression> arguments, final SelectStatement select,
      final OuterBindings outer) {
    final List<SelectItem> items = new ArrayList<>();
    for (final Expression argument : arguments)
      items.add(new SelectItem.Projection(select.position(), argument, null));
    final Set<String> alone = outerReads(select, items, List.of(), outer);
    if (alone == null || alone.isEmpty())
      return false;
    final Set<String> overFrom = outerReads(select, items, select.from(), outer);
    return overFrom != null && overFrom.containsAll(alone);
  }

  /** The columns of the outer query that a select list over a {@code FROM} clause reads, or {@code null} when it has no plan. */
  private Set<String> outerReads(final SelectStatement select, final List<SelectItem> items, final List<TableReference> from,
      final OuterBindings outer) {
    // a copy: what is read here is no read of the subquery itself
    final OuterBindings read = OuterBindings.discovering(new ExpressionCompiler(outer.copy(), parameters));
    reads.trials++;
    try {
      inside(read).planQuery(
          new SelectStatement(select.position(), false, List.of(), items, from, null, List.of(), null, List.of(), null, null), false);
    } catch (final RuntimeException e) {
      // a column of the FROM clause, planned without the clause, among others: the arguments are then not taken for outer ones
      return null;
    } finally {
      reads.trials--;
    }
    return read.names();
  }

  /** Whether a query inside the expression, planned against {@code outer}, reads a column that it does not have itself. */
  private boolean queryReadsOutside(final Expression expression, final OuterBindings outer) {
    final Statement query = switch (expression) {
      case Expression.ScalarSubquery scalar -> scalar.query();
      case Expression.InSubquery in -> in.query();
      case Expression.Exists exists -> exists.query();
      default -> null;
    };
    if (query != null) {
      final OuterBindings read = OuterBindings.discovering(new ExpressionCompiler(outer, parameters));
      inside(read).planQuery(query, false);
      if (!read.isEmpty())
        return true;
    }
    // the children of EXISTS are the references inside its query, which the planning above has told apart
    if (!(expression instanceof Expression.Exists))
      for (final Expression child : ExpressionCompiler.children(expression))
        if (queryReadsOutside(child, outer))
          return true;
    return false;
  }

  /** Up to so many rows of two lookups are counted to take the smaller one. */
  private static final int MOST_COMPARED_ROWS = 1000;

  /**
   * What the lookup of a key of a list counts, against a record of a scan: it finds its place in every file of the index and reads its
   * record there, and a scan reads the records page by page. The second number holds when the scan would be read by several workers,
   * which the lookups are not. Both are one number for all types of key and sizes of record, although the break-even measured against
   * the parallel scan on 4 cores goes from 8 rows of the table for each key (keys that no row has) to over 90 (text keys). 50 was the
   * factor with the smallest largest loss there; one thread gave no reason to change 10 (fork issue #862).
   */
  private static final int LOOKED_UP_KEY             = 10;
  private static final int LOOKED_UP_KEY_IN_PARALLEL = 50;

  /** How many answers of a correlated subquery are kept, by the values of the outer columns it reads. */
  private static final int MAX_REMEMBERED_ANSWERS = 10_000;

  /**
   * Runs the subqueries that lock their rows, before the statement reads anything: a lock can be waited for, and a scan that waits
   * holds what the other transaction may need. PostgreSQL runs them too when the table has no row to compare with.
   */
  void lockSubqueries() {
    reads.locking.values().forEach(MaterializedSource.Materialization::rows);
  }

  private Map<Statement, Planned<Subquery>> planned() {
    return reads.outline ? outlined : planned;
  }

  private Subquery planSubquery(final Statement query) {
    final Planned<Subquery> known = planned().get(query);
    if (known != null && useAgain(known))
      return known.what();
    final Mark mark = mark();
    final int roundReads = reads.roundReads;
    final QueryPlan plan = planQuery(query, false);
    final MaterializedSource.Materialization kept = query instanceof LockingSelectStatement
        ? reads.locking.computeIfAbsent(query, locking -> materialization(plan, "a subquery")) : materialization(plan, "a subquery");
    markIfReadingARound(kept, roundReads);
    final List<PgType> types = plan.outputTypes();
    final List<String> typeNames = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : plan.columns())
      typeNames.add(column.typeName());
    final Subquery subquery = new Subquery() {
      @Override
      public List<PgType> types() {
        return types;
      }

      @Override
      public List<String> typeNames() {
        return typeNames;
      }

      @Override
      public List<Object[]> rows() {
        return kept.rows();
      }

      @Override
      public void onReset(final Runnable reset) {
        kept.onReset(reset);
      }
    };
    planned().put(query, planned(subquery, mark));
    return subquery;
  }

  // ---- EXISTS ----

  /** Which query a column reference belongs to, for the references of a term of the {@code WHERE} clause of a subquery. */
  private enum Side {
    NONE, INNER, OUTER, MIXED;

    /** The side of what reads this side and {@code other}. */
    Side and(final Side other) {
      return other == NONE || other == this ? this : this == NONE ? other : MIXED;
    }
  }

  /**
   * {@code EXISTS (query)}. A subquery that reads no column of the query around it is run once, with {@code LIMIT 1}, and the answer
   * is whether it had a row. A correlated one is a hash semi join: its {@code WHERE} terms that read the outer query must be
   * equalities between an expression of the subquery and an expression of the outer query; those are taken out, the subquery runs
   * once for the expressions of its side of them, and the rows are kept in a hash set (under the memory cap). An outer row is then a
   * probe: its keys are in the set or not, and a {@code NULL} key never is, because no equality with {@code NULL} is true.
   * {@code NOT EXISTS} is the negation, an anti join, and keeps the rows with a {@code NULL} key.
   *
   * @throws PostgreSQLFeatureNotSupportedException for any other correlation
   */
  private Evaluable planExists(final Statement written, final ExpressionCompiler outer) {
    final Map<Statement, Planned<Function<ExpressionCompiler, Evaluable>>> known = reads.outline ? outlinedExists : plannedExists;
    Planned<Function<ExpressionCompiler, Evaluable>> exists = known.get(written);
    if (exists == null || !useAgain(exists)) {
      final Mark mark = mark();
      exists = planned(existsFor(written, outer), mark);
      known.put(written, exists);
    }
    return exists.what().apply(outer);
  }

  private Function<ExpressionCompiler, Evaluable> existsFor(final Statement written, final ExpressionCompiler outer) {
    // an unnest in the select list decides whether there is a row, so the paths below have to see it in FROM
    final Statement rewritten = written instanceof SelectStatement select ? SelectListUnnest.rewrite(select) : written;
    // the subquery is planned apart from the query around it; the terms taken out as keys are compiled by that query's compiler
    final SelectPlanner apart = insideOnce(new UnreadableScope(outer, outerScope), scans);
    apart.stopsEarly = stopsEarly;
    // an aggregate makes a row whether or not one matches, so it is no semi join: such a subquery runs for the outer rows as it is
    // written (fork issue #1086)
    final boolean asWritten = rewritten instanceof SelectStatement select && hasAggregate(select);
    final Statement query = !asWritten && rewritten instanceof SelectStatement select && !select.windows().isEmpty()
        ? select.withWindows(apart.windowsOfExists(select, outer)) : rewritten;
    if (!asWritten && query instanceof SelectStatement select && !select.from().isEmpty() && select.where() != null
        && !readsInFrom(select.from())) {
      final Function<ExpressionCompiler, Evaluable> correlated = apart.correlatedExists(select, outer);
      if (correlated != null) {
        // the semi join reads neither the items nor ORDER BY: they are planned here without the terms, for their errors and for the
        // types of their parameters. Only when they read nothing but FROM, else they stay unchecked. Not when they are constants, as
        // in SELECT 1: that would plan FROM once more for nothing
        final SelectStatement whole = (SelectStatement) rewritten;
        final List<SelectItem> items = whole.items();
        if (whole.orderBy().isEmpty() && whole.windows().isEmpty() && items.stream().allMatch(SelectPlanner::isConstant)
            || Node.any(List.of(items, whole.orderBy(), whole.windows()),
            node -> readsMoreThanFrom(node, whole.from(), outer)))
          return correlated;
        final SelectStatement unread = new SelectStatement(whole.position(), whole.distinct(), whole.distinctOn(), items, whole.from(),
            null, List.of(), null, whole.orderBy(), null, null, whole.windows());
        return around -> {
          final Evaluable semiJoin = correlated.apply(around);
          // after the terms, which give their parameters a type first. Kept under the statement as it is written, so that subqueries
          // inside each other are planned once each
          learn(written, unread, around);
          return semiJoin;
        };
      }
    }
    final Statement asked = query instanceof SelectStatement select && select.limit() == null && select.offset() == null
        ? new SelectStatement(select.position(), select.distinct(), select.distinctOn(), existsItems(select, outer), select.from(),
        select.where(), select.groupBy(), select.having(), select.orderBy(),
        new Expression.IntegerLiteral(select.position(), java.math.BigInteger.ONE), null, select.windows())
        : query;
    // also for a function or a LATERAL subquery that reads the query around, as in EXISTS (SELECT 1 FROM unnest(t.tags) u ...)
    final boolean correlates = asWritten || query instanceof SelectStatement select && readsInFrom(select.from());
    return around -> {
      final SubqueryPlanner.CorrelatedRows rows = correlates ? planCorrelated(written, asked, around, false) : null;
      if (rows != null)
        return new Evaluable.Node(PgType.BOOL, row -> !rows.rows(row).isEmpty());
      final Subquery subquery = apart.planSubquery(asked);
      return new Evaluable.Node(PgType.BOOL, row -> !subquery.rows().isEmpty());
    };
  }

  /** Whether an item of {@code FROM} reads columns: a function that names one, or a {@code LATERAL} subquery. */
  private static boolean readsInFrom(final List<TableReference> from) {
    for (final TableReference reference : from)
      if (reference instanceof TableReference.Function function
          && function.call().args().stream().anyMatch(ExpressionCompiler::readsColumns)
          || reference instanceof TableReference.Subquery subquery && subquery.lateral()
          || reference instanceof TableReference.Join join && readsInFrom(List.of(join.left(), join.right())))
        return true;
    return false;
  }

  /**
   * The select list of an {@code EXISTS} subquery, whose values nobody reads: a bare column name that the query around shows becomes a
   * constant. PostgreSQL accepts such a name whichever query it takes it from, and {@link UnreadableScope} would refuse it where a
   * table of the subquery hides a column of that name. Not for a grouping or {@code DISTINCT} query, where the name can matter.
   */
  private static List<SelectItem> existsItems(final SelectStatement select, final ExpressionCompiler outer) {
    if (select.distinct() || !select.distinctOn().isEmpty() || !select.groupBy().isEmpty() || select.having() != null
        || hasAggregate(select))
      return select.items();
    final List<SelectItem> items = new ArrayList<>(select.items().size());
    for (final SelectItem item : select.items())
      if (item instanceof SelectItem.Projection projection && projection.expression() instanceof Expression.ColumnRef reference
          && reference.qualifier().isEmpty() && outer.showsHere(reference.column()))
        items.add(new SelectItem.Projection(projection.position(),
            new Expression.IntegerLiteral(projection.position(), java.math.BigInteger.ONE), projection.alias()));
      else
        items.add(item);
    return items;
  }

  /** {@code null} when the subquery reads nothing of the query around it. */
  private Function<ExpressionCompiler, Evaluable> correlatedExists(final SelectStatement select, final ExpressionCompiler outer) {
    // the columns that the subquery's own FROM clause offers decide which references are its own and which are the outer query's
    final RelationSource innerSource = hasJoin(select.from())
        ? joinPlanner().plan(select.from(), null, false).source()
        : planFrom(select.from());
    final RelationScope innerScope = new RelationScope(innerSource.columns(), catalog, subqueryPlanner(), innerSource.outputs());
    final Sides sides = new Sides(innerScope, outer);

    final List<Expression> local = new ArrayList<>();
    final List<Expression> innerKeys = new ArrayList<>();
    final List<Expression> outerKeys = new ArrayList<>();
    final List<Expression> residual = new ArrayList<>();
    for (final Expression term : conjuncts(select.where())) {
      if (hasExists(term)) {
        local.add(term);
        continue;
      }
      final Side whole = sides.of(term);
      if (whole == Side.NONE || whole == Side.INNER) {
        local.add(term);
        continue;
      }
      if (term instanceof Expression.BinaryOp equality && equality.operator() == Expression.BinaryOperator.EQUAL) {
        final Side left = sides.of(equality.left());
        final Side right = sides.of(equality.right());
        if (left == Side.INNER && right == Side.OUTER) {
          innerKeys.add(equality.left());
          outerKeys.add(equality.right());
          continue;
        }
        if (left == Side.OUTER && right == Side.INNER) {
          innerKeys.add(equality.right());
          outerKeys.add(equality.left());
          continue;
        }
      }
      // any other term that reads the outer query (a comparison, an OR, a term of the outer query alone) is tested on the rows that
      // the equalities select
      residual.add(term);
    }
    if (outerKeys.isEmpty() && residual.isEmpty())
      return null;

    // a LIMIT of one or more leaves the answer as it is, since EXISTS asks for a first row only, and Django writes LIMIT 1 in every
    // EXISTS (fork issue #1078)
    // The items and ORDER BY are left out below without being planned, so only plain ones are taken with a LIMIT: a function there
    // could return no row. A number that is no bigint is refused by the planning of the LIMIT, and is not left out either
    final boolean limited = select.limit() != null && !(select.limit() instanceof Expression.IntegerLiteral literal
        && literal.value().signum() > 0 && literal.value().bitLength() < Long.SIZE
        && select.items().stream().allMatch(item -> !(item instanceof SelectItem.Projection projection) || isPlain(projection.expression()))
        && select.orderBy().stream().allMatch(item -> isPlain(item.expression())));
    if (!select.groupBy().isEmpty() || select.having() != null || limited || select.offset() != null)
      throw new PostgreSQLFeatureNotSupportedException("A correlated EXISTS with GROUP BY, HAVING, LIMIT or OFFSET is not supported");
    if (!select.distinctOn().isEmpty())
      throw new PostgreSQLFeatureNotSupportedException("A correlated EXISTS with DISTINCT ON is not supported");
    // the items are left out below, and a function that returns no row in them would leave the subquery without a row
    if (select.items().stream()
        .anyMatch(item -> item instanceof SelectItem.Projection projection && callsSetReturning(projection.expression())))
      throw new PostgreSQLFeatureNotSupportedException("A correlated EXISTS with a set-returning function in its select list is not"
          + " supported", "Write SELECT 1 in the EXISTS, and a function that returns rows in its FROM");

    // the residual terms, with each maximal expression of the subquery's side and of the outer side taken out as a column of a
    // combined row: the outer ones first, then the subquery's
    final List<Expression> innerLeaves = new ArrayList<>();
    final List<Expression> outerLeaves = new ArrayList<>();
    final List<Expression> tests = new ArrayList<>();
    for (final Expression term : residual)
      tests.add(splitResidual(term, sides, innerLeaves, outerLeaves));

    // the subquery that gives the keys and the columns that the residual terms read: its own terms
    final List<SelectItem> items = new ArrayList<>();
    for (int i = 0; i < innerKeys.size(); i++)
      items.add(new SelectItem.Projection(select.position(), innerKeys.get(i), new Name(select.position(), "k" + i, true)));
    for (int i = 0; i < innerLeaves.size(); i++)
      items.add(new SelectItem.Projection(select.position(), innerLeaves.get(i), new Name(select.position(), "l" + i, true)));
    if (items.isEmpty())
      items.add(new SelectItem.Projection(select.position(), new Expression.IntegerLiteral(select.position(), java.math.BigInteger.ONE),
          new Name(select.position(), "one", true)));
    Expression rest = null;
    for (final Expression term : local)
      rest = rest == null ? term : new Expression.BinaryOp(select.position(), Expression.BinaryOperator.AND, rest, term);
    final int roundReads = reads.roundReads;
    final SelectStatement keyed = new SelectStatement(select.position(), false, List.of(), items, select.from(), rest, List.of(), null,
        List.of(), null, null, select.windows());
    final QueryPlan plan = planQuery(keyed, false);
    final MaterializedSource.Materialization kept = materialization(plan, "an EXISTS subquery");
    markIfReadingARound(kept, roundReads);
    return around -> semiJoin(select, around, keyed, kept, innerScope, innerKeys, outerKeys, innerLeaves, outerLeaves, tests);
  }

  /**
   * The windows of an {@code EXISTS} that read nothing of the query around, which the subquery checks when it is planned alone. Of the
   * others the names are looked up here in both queries.
   */
  private List<Expression.Window> windowsOfExists(final SelectStatement select, final ExpressionCompiler outer) {
    final RelationSource source = hasJoin(select.from()) ? joinPlanner().plan(select.from(), null, false).source()
        : planFrom(select.from());
    final Sides sides = new Sides(new RelationScope(source.columns(), catalog, subqueryPlanner(), source.outputs()), outer);
    final List<Expression.Window> own = new ArrayList<>();
    for (final Expression.Window window : select.windows()) {
      Side side = Side.NONE;
      for (final Expression key : keysOf(window))
        side = side.and(sides.of(key));
      if (side == Side.NONE || side == Side.INNER)
        own.add(window);
    }
    return own;
  }

  private static List<Expression> keysOf(final Expression.Window window) {
    return Stream.concat(window.partitionBy().stream(), window.orderBy().stream().map(SortItem::expression)).toList();
  }

  /** The test of a correlated {@code EXISTS}, whose own side is planned, for the rows that {@code outer} compiles for. */
  private Evaluable semiJoin(final SelectStatement select, final ExpressionCompiler outer, final SelectStatement keyed,
      final MaterializedSource.Materialization kept, final RelationScope innerScope, final List<Expression> innerKeys,
      final List<Expression> outerKeys, final List<Expression> innerLeaves, final List<Expression> outerLeaves,
      final List<Expression> tests) {
    final QueryPlan plan = kept.plan();
    final int count = outerKeys.size();
    final KeyPairs pairs = keyPairs(outer, outerKeys, plan, "EXISTS");

    // the terms that are not equalities, compiled over the combined row [outer leaves..., subquery leaves...]
    Evaluable test = null;
    final Evaluable[] outerLeafValues = new Evaluable[outerLeaves.size()];
    if (!tests.isEmpty()) {
      final List<RelationSource.Field> fields = new ArrayList<>();
      for (int i = 0; i < outerLeaves.size(); i++) {
        outerLeafValues[i] = outer.resolveOutput(outer.compile(outerLeaves.get(i)));
        fields.add(new RelationSource.Field("__exists", "__o" + i, outerLeafValues[i].type(), outerLeafValues[i].typeName()));
      }
      for (int i = 0; i < innerLeaves.size(); i++)
        fields.add(new RelationSource.Field("__exists", "__i" + i, plan.outputTypes().get(count + i),
            plan.columns().get(count + i).typeName()));
      Expression whole = null;
      for (final Expression term : tests)
        whole = whole == null ? term : new Expression.BinaryOp(select.position(), Expression.BinaryOperator.AND, whole, term);
      test = new ExpressionCompiler(new RelationScope(fields, catalog), parameters).compileFilter(whole, "WHERE");
    }
    // over the cap an outer row is written and its keys and terms are read later, the keys twice: not of a value that may change
    final boolean mayWrite = Stream.concat(outerKeys.stream(), outerLeaves.stream())
        .noneMatch(value -> ReadTwice.callsVolatile(value) || ReadTwice.mayChange(value));
    final ExistsSemiJoin.Subquery answers = new ExistsSemiJoin.Subquery(kept, pairs.outer(), pairs.outerToCommon(), pairs.innerToCommon(),
        test, outerLeafValues, plan.outputTypes().subList(count, count + innerLeaves.size()),
        tests.stream().noneMatch(ReadTwice::callsVolatile), joinMemoryCap, mayWrite ? parameters.temporaryFiles() : null);
    if (count > 0) {
      answers.narrowedBy(narrowing(keyed, select.where(), innerScope, innerKeys, outer, outerKeys));
      return new ExistsSemiJoin(answers, false);
    }
    // with no key equality it stays an expression: every row of the subquery is a candidate for every row
    final ExistsSemiJoin expression = new ExistsSemiJoin(answers, false);
    return new Evaluable.Node(PgType.BOOL, expression::eval);
  }

  /**
   * How the subquery of an {@code EXISTS} reads only the keys of the rows that come (fork issue #768), {@code null} when it can not: it
   * reads anything but tables, a second run of it could give other rows, or no key is a column that can be looked up among many. Not under a
   * {@code LIMIT}, where the rows that come may never be asked for, and not in a statement that writes.
   *
   * @param keyed the subquery without the terms that read the query around it
   * @param where all terms of the subquery
   */
  private ExistsSemiJoin.Narrowing narrowing(final SelectStatement keyed, final Expression where, final RelationScope inner,
      final List<Expression> innerKeys, final ExpressionCompiler outer, final List<Expression> outerKeys) {
    final List<TableReference.Table> tables = new ArrayList<>();
    if (stopsEarly || reads.writes || !repeatable(where) || !tablesOf(keyed.from(), tables))
      return null;
    // only a column: an expression would be computed for rows that the other terms drop too, and can fail for such a row
    final int[] asking = IntStream.range(0, outerKeys.size()).filter(i -> innerKeys.get(i) instanceof Expression.ColumnRef
        && canAsk(inner, innerKeys.get(i), outer, outerKeys.get(i))).toArray();
    if (asking.length == 0)
      return null;
    final List<Expression> ours = Arrays.stream(asking).mapToObj(innerKeys::get).toList();
    final List<Expression> theirs = Arrays.stream(asking).mapToObj(outerKeys::get).toList();
    // it is planned while the statement runs: with the WITH queries that are visible here, not those that are defined after it
    final Map<String, Cte> visible = Map.copyOf(ctes);
    return new ExistsSemiJoin.Narrowing() {
      @Override
      public long rows() {
        return tables.stream().mapToLong(table -> planTable(table).rows()).sum();
      }

      @Override
      public QueryPlan plan(final List<Object[]> rows) {
        final Asked asked = asked(keyed.where(), inner, ours, outer, theirs, rows);
        return new SelectPlanner(database, catalog, asked.parameters(), joinMemoryCap, visible, outerScope, reads)
            .scanningInParallel(scans)
            .planQuery(new SelectStatement(keyed.position(), false, List.of(), keyed.items(), keyed.from(), asked.where(), List.of(),
                null, List.of(), null, null), false);
      }
    };
  }

  /**
   * The two sides of the key equalities {@code inner = outer} of a correlated subquery: how the outer side is read from a row of
   * the outer query, and how a value of either side is turned into the key of one common type.
   */
  private record KeyPairs(Evaluable[] outer, List<Function<Object, Object>> innerToCommon,
      List<Function<Object, Object>> outerToCommon) {
  }

  /**
   * The keys of the equalities, whose inner sides are the first columns of {@code plan} and whose outer sides are
   * {@code outerKeys}. An equality that PostgreSQL has no operator for is SQLSTATE {@code 42883}.
   */
  private static KeyPairs keyPairs(final ExpressionCompiler outer, final List<Expression> outerKeys, final QueryPlan plan,
      final String context) {
    final Evaluable[] values = new Evaluable[outerKeys.size()];
    final List<Function<Object, Object>> innerToCommon = new ArrayList<>();
    final List<Function<Object, Object>> outerToCommon = new ArrayList<>();
    for (int i = 0; i < values.length; i++) {
      final Evaluable key = outer.resolveOutput(outer.compile(outerKeys.get(i)));
      final PgType innerType = plan.outputTypes().get(i);
      final PgType outerType = key.type();
      // "inner = outer" is typed as PostgreSQL types it
      outer.comparison(Expression.BinaryOperator.EQUAL, new Evaluable.Slot(innerType, plan.columns().get(i).typeName(), 0),
          new Evaluable.Slot(outerType, key.typeName(), 1));
      // two object types that are held as names meet in their OIDs, as "=" compares them
      final Evaluable innerSide = new Evaluable.Slot(innerType, plan.columns().get(i).typeName(), 0);
      if (!ExpressionCompiler.sameHashDomain(innerSide, key)) {
        final Function<Object, Object> inner = outer.oidKey(innerSide);
        final Function<Object, Object> other = outer.oidKey(key);
        values[i] = key;
        innerToCommon.add(inner != null ? inner : toCommon(innerType, PgType.INT8));
        outerToCommon.add(other != null ? other : toCommon(outerType, PgType.INT8));
        continue;
      }
      // numbers meet where "=" compares them: an integer or a numeric with a real is double precision, not real
      final PgType common = innerType.isNumber() && outerType.isNumber() ? Numbers.common(innerType, outerType)
          : SetTypes.resolve(innerType, outerType, context);
      values[i] = key;
      innerToCommon.add(toCommon(innerType, common));
      outerToCommon.add(toCommon(outerType, common));
    }
    return new KeyPairs(values, innerToCommon, outerToCommon);
  }

  /** How a value of a type becomes a key of the common type. */
  private static Function<Object, Object> toCommon(final PgType type, final PgType common) {
    if (GroupKeys.hasForms(common))
      return value -> SelectPlan.normalize(SetTypes.convert(value, type, common));
    return type == common ? Function.identity() : value -> SetTypes.convert(value, type, common);
  }

  // ---- a correlated aggregate for all keys at once ----

  /**
   * What a run of a correlated subquery costs besides the rows it reads, counted as rows of a scan: it is planned again for its
   * key and looks the key up. Measured on 1,000,000 rows with 10 of them for each key of an index: 13 microseconds for a run,
   * about what 50 rows of a pass with {@code GROUP BY} take (0.25 microseconds each).
   */
  private static final int RUN_OVERHEAD_ROWS = 40;

  /**
   * The most that computing the groups may cost, in passes over the tables: records made rows, and pairs of rows that the joins
   * try. The key terms that are taken out can be what connects the tables, and a join on a term with few values pairs most rows, so
   * that the groups cost the product of the tables. TPC-H at scale factor 1 needs 1.2 passes for Q2 (four tables joined along
   * their keys), and 1.0 for Q17 and Q20.
   */
  private static final int GROUP_BUDGET_PASSES = 4;

  /**
   * A correlated subquery that gives one row of aggregates and reads the outer query only in {@code inner = outer} terms of its
   * {@code WHERE} clause, computed once for all keys: {@code GROUP BY} the inner sides, kept in a {@link GroupStore}: in memory,
   * or in a temporary file when they do not fit (fork issues #717 and #731).
   *
   * <p>It starts as one run for each key, which an index on the key makes cheap. When those runs have read as many records as the
   * tables of the subquery hold, the groups are computed, so that the work is never much more than twice that of the better of the
   * two ways, and no estimate of the number of keys is needed. When the rows of the outer query that are still to come fit in memory,
   * only the groups of their keys are computed (fork issue #762). Whatever stops the groups from being computed (an error in a group
   * that no row asks for, more bytes than the cap where no file can be written, more than {@link #GROUP_BUDGET_PASSES} passes of
   * work) leaves the runs for each key, which raise what PostgreSQL raises. A statement that is stopped or out of time is not run
   * any further.
   *
   * <p>Only a {@code FROM} clause of tables is taken: what a view, a {@code WITH} query or a derived table calls is not looked at
   * here. Not in a statement that writes, whose rows change while it runs.
   */
  private final class CorrelatedGroups {
    private final SelectStatement    select;
    private final ExpressionCompiler outer;
    private final OuterBindings      discovery;
    private long                     spent;
    private int                      runs;
    /** The size of one pass over the tables of the subquery, -1 before the first run. */
    private long                     pass = -1;
    /** Whether the groups were given up: the subquery has another shape, or they could not be computed. */
    private boolean                  never;
    private KeyPairs                 keys;
    private GroupStore               groups;
    private SelectStatement          noInput;
    private List<Object[]>           emptyAnswer;
    /** Whether the rows that come were looked at, which is done once. */
    private boolean                  looked;
    /** All rows that are still to come, for {@link #build}; {@code null} when they are not known. */
    private List<Object[]>           ahead;
    /** The keys that {@link #groups} was computed for, {@code null} for all keys. */
    private Set<List<Object>>        covered;

    CorrelatedGroups(final SelectStatement select, final ExpressionCompiler outer, final OuterBindings discovery) {
      this.select = select;
      this.outer = outer;
      this.discovery = discovery;
    }

    void forget() {
      drop();
      emptyAnswer = null;
      looked = false;
      ahead = null;
      never = false;
      pass = -1;
      spent = 0;
      runs = 0;
    }

    /** A run for one key read this many records. */
    void ran(final long read) {
      spent += read + RUN_OVERHEAD_ROWS;
      ++runs;
    }

    /** Whether the runs for each key have cost a pass over the tables. */
    private boolean due() {
      if (runs == 0)
        return false;
      if (pass < 0)
        pass = passRows();
      return !never && spent >= pass;
    }

    /** Whether the subquery reads one table, and all of it (or a range that does not depend on the key) for each key. */
    private boolean scansForEachKey(final Object[] outerRow) {
      if (select.from().size() != 1 || !(select.from().get(0) instanceof TableReference.Table))
        return false;
      pass = passRows();
      return !never && inside(discovery.bind(outerRow)).planQuery(select, false) instanceof SelectPlan one
          && one.source() instanceof TableSource table && table.access() == TableSource.Access.SCAN;
    }

    /**
     * When the groups are about to be computed, reads the rows that come into memory, so that only the groups that these ask for are
     * computed (fork issue #762). That is before the first run for a key, when each run would be a scan. Not more rows than a pass over
     * the tables of the subquery reads, and when there are more, or they do not fit, it goes on without this. So a reader that stops
     * after a few rows, such as an {@code EXISTS}, pays about one such pass at most, and under a {@code LIMIT} this is not called.
     */
    Iterator<Object[]> aheadOf(final Object[] outerRow, final Iterator<Object[]> rest) {
      if (looked || never || reads.writes || groups != null)
        return rest;
      try {
        if (!(runs == 0 && pass < 0 ? scansForEachKey(outerRow) : due()))
          return rest;
      } catch (final RuntimeException e) {
        RowsAhead.rethrowWhenStopped(e);
        // the run for this key raises it, if PostgreSQL raises it
        never = true;
        return rest;
      }
      looked = true;
      final RowsAhead read = RowsAhead.read(outerRow, rest, pass, groupMemory(), RowSize.ANY);
      ahead = read.all();
      return read.rest();
    }

    /** The answer for this row of the outer query from the groups, {@code null} when it has to be run for its key. */
    List<Object[]> rows(final Object[] outerRow) {
      if (never || reads.writes)
        return null;
      try {
        if (groups == null) {
          if (ahead == null && !due())
            return null;
          bounded(() -> thrownAway(() -> {
            final TemporaryFiles files = parameters.temporaryFiles();
            if (files == null)
              build();
            else
              files.optional(this::build);
            return null;
          }));
          if (groups == null)
            return null;
        }
        final List<Object> key = keyOf(outerRow);
        if (key == null)
          return emptyAnswer();
        if (covered != null && !covered.contains(key)) {
          // a row that was not among those that were to come: the groups of all keys are computed for the next one
          drop();
          return null;
        }
        final List<Object[]> found = groups.get(key);
        return found != null ? found : emptyAnswer();
      } catch (final RuntimeException e) {
        RowsAhead.rethrowWhenStopped(e);
        // the run for this key raises it, if PostgreSQL raises it
        never = true;
        drop();
        return null;
      }
    }

    /** Lets go of the groups and of the file they are in. */
    private void drop() {
      covered = null;
      if (groups != null) {
        groups.close();
        groups = null;
      }
    }

    /** The records of the tables of the {@code FROM} clause; {@link #never} when it holds anything else. */
    private long passRows() {
      final List<TableReference.Table> tables = new ArrayList<>();
      if (!oneRowOfAggregates(select) || !tablesOf(select.from(), tables)) {
        never = true;
        return 0;
      }
      long rows = 0;
      for (final TableReference.Table table : tables) {
        final TableSource source = planTable(table);
        // a walk over the edges of vertices reads vertices and lightweight edges, which the count of the table does not hold
        if (source.table().kind() == Table.Kind.EDGE && source.table().edgeScan() == Table.EdgeScan.VERTEX_WALK) {
          never = true;
          return 0;
        }
        rows += source.rows();
      }
      return rows;
    }

    private void build() {
      final List<Object[]> asking = ahead;
      ahead = null;
      final SelectPlanner apart = inside(new UnreadableScope(outer, outerScope));
      final RelationSource source = hasJoin(select.from())
          ? apart.joinPlanner().plan(select.from(), null, false).source()
          : apart.planFrom(select.from());
      final RelationScope own = new RelationScope(source.columns(), catalog, apart.subqueryPlanner(), source.outputs());
      final Sides sides = new Sides(own, outer);

      final List<Expression> innerKeys = new ArrayList<>();
      final List<Expression> outerKeys = new ArrayList<>();
      Expression rest = null;
      for (final Expression term : conjuncts(select.where())) {
        final Side whole = sides.of(term);
        if (whole == Side.NONE || whole == Side.INNER) {
          rest = rest == null ? term : new Expression.BinaryOp(select.position(), Expression.BinaryOperator.AND, rest, term);
          continue;
        }
        // any other correlation than a column of the outer query equal to an expression of the subquery
        if (!(term instanceof Expression.BinaryOp equality) || equality.operator() != Expression.BinaryOperator.EQUAL) {
          never = true;
          return;
        }
        final Side left = sides.of(equality.left());
        final Side right = sides.of(equality.right());
        final boolean innerFirst = left == Side.INNER && right == Side.OUTER;
        final Expression ours = innerFirst ? equality.left() : equality.right();
        final Expression theirs = innerFirst ? equality.right() : equality.left();
        if (!(innerFirst || left == Side.OUTER && right == Side.INNER) || !(theirs instanceof Expression.ColumnRef)) {
          never = true;
          return;
        }
        innerKeys.add(ours);
        outerKeys.add(theirs);
      }
      for (final SelectItem item : select.items()) {
        final Side side = sides.of(((SelectItem.Projection) item).expression());
        if (side != Side.NONE && side != Side.INNER) {
          never = true;
          return;
        }
      }
      if (outerKeys.isEmpty()) {
        never = true;
        return;
      }

      // the rows that come are known: only the keys that they have
      final Asked asked = asking == null ? new Asked(rest, parameters)
          : asked(rest, own, innerKeys, outer, outerKeys, asking);
      final boolean narrowed = asked.parameters() != parameters;

      final int count = innerKeys.size();
      final List<SelectItem> items = new ArrayList<>();
      for (int i = 0; i < count; i++)
        items.add(new SelectItem.Projection(select.position(), innerKeys.get(i), new Name(select.position(), "__k" + i, true)));
      items.addAll(select.items());
      // whatever still reads the outer query (a join condition) is found by planning with the bindings
      final OuterBindings left = discovery.fresh();
      final SelectPlanner once = new SelectPlanner(database, catalog, asked.parameters(), joinMemoryCap, ctes, left, reads);
      final QueryPlan plan = once.scanningInParallel(groupScans).planQuery(new SelectStatement(select.position(), false, List.of(), items, select.from(),
          asked.where(), innerKeys, null, List.of(), null, null), false);
      if (!left.isEmpty()) {
        never = true;
        return;
      }
      keys = keyPairs(outer, outerKeys, plan, "a correlated subquery");
      for (int i = 0; i < count; i++)
        if (!comparesByValue(plan.outputTypes().get(i)) || !comparesByValue(keys.outer()[i].type())) {
          never = true;
          return;
        }

      final GroupStore loaded = new GroupStore(parameters.temporaryFiles(), groupMemory(), count);
      try {
        plan.forEachRow(groupMemory(), row -> {
          final List<Object> key = new ArrayList<>(count);
          for (int i = 0; i < count; i++) {
            // the group of the NULL key: no row is equal to it
            if (row[i] == null)
              return;
            key.add(keys.innerToCommon().get(i).apply(row[i]));
          }
          loaded.add(key, row);
        });
        // two groups that the common type makes one (bigint keys compared as double precision) have no aggregate here
        if (loaded.finish()) {
          noInput = new SelectStatement(select.position(), false, List.of(), select.items(), select.from(),
              new Expression.BooleanLiteral(select.position(), false), List.of(), null, List.of(), null, null);
          groups = loaded;
          covered = narrowed ? keysOf(asking) : null;
        } else
          never = true;
      } finally {
        if (groups != loaded)
          loaded.close();
      }
    }

    /** The keys of these rows of the outer query, without those that have a {@code NULL}. */
    private Set<List<Object>> keysOf(final List<Object[]> rows) {
      final Set<List<Object>> found = new HashSet<>();
      for (final Object[] row : rows) {
        final List<Object> key = keyOf(row);
        if (key != null)
          found.add(key);
      }
      return found;
    }

    /** The key of a row of the outer query, {@code null} when a value of it is {@code NULL}: no row is equal to that. */
    private List<Object> keyOf(final Object[] outerRow) {
      final List<Object> key = new ArrayList<>(keys.outer().length);
      for (int i = 0; i < keys.outer().length; i++) {
        final Object value = keys.outer()[i].eval(outerRow);
        if (value == null)
          return null;
        key.add(keys.outerToCommon().get(i).apply(value));
      }
      return key;
    }

    /** Runs {@code work} under the budget of the groups: over it, {@link RowCounter.OverLimit}. */
    private <T> T bounded(final Supplier<T> work) {
      reads.rowsRead.limit(GROUP_BUDGET_PASSES * pass);
      reads.bounded = true;
      try {
        return work.get();
      } finally {
        reads.bounded = false;
        reads.rowsRead.unlimited();
      }
    }

    private BuildMemory groupMemory() {
      return new BuildMemory(joinMemoryCap, "a correlated subquery", "the answers of all keys are kept in memory, or in temporary "
          + "files when arcadedb.postgresql.temporaryFileLimit is not 0 and the data is not encrypted");
    }

    /** The answer for a key with no rows: that of the select list over no rows, computed once. */
    private List<Object[]> emptyAnswer() {
      if (emptyAnswer == null)
        // under the budget as everything the groups run, although a WHERE false opens no table
        emptyAnswer = bounded(() -> thrownAway(
            () -> materialization(inside(discovery.fresh()).planQuery(noInput, false), "a correlated subquery").rows()));
      return emptyAnswer;
    }
  }

  /** Whether the items are tables of the catalog, or joins of them on repeatable conditions. */
  private boolean tablesOf(final List<TableReference> from, final List<TableReference.Table> out) {
    for (final TableReference reference : from)
      if (reference instanceof TableReference.Table table) {
        if (table.name().size() == 1 && ctes.containsKey(table.name().get(0).value())
            || InformationSchema.resolve(table, catalog, database) != null || viewOf(table) != null)
          return false;
        out.add(table);
      } else if (!(reference instanceof TableReference.Join join) || join.condition() != null && !repeatable(join.condition())
          || !tablesOf(List.of(join.left(), join.right()), out))
        return false;
    return true;
  }

  /** The {@code WHERE} clause of a subquery that reads only the keys of some rows, and the parameters with these keys. */
  private record Asked(Expression where, Parameters parameters) {
  }

  /**
   * Adds to the terms of a subquery that its keys are among those of these rows of the query around it. The other terms come first, as
   * they may guard the key. The parameters stay the same object when there is nothing to add.
   */
  private Asked asked(final Expression where, final RelationScope inner, final List<Expression> innerKeys, final ExpressionCompiler outer,
      final List<Expression> outerKeys, final List<Object[]> rows) {
    Expression all = where;
    Parameters bound = parameters;
    for (int i = 0; i < outerKeys.size(); i++) {
      final Expression theirs = outerKeys.get(i);
      final Expression ours = innerKeys.get(i);
      if (!canAsk(inner, ours, outer, theirs))
        continue;
      final Evaluable key = outer.resolveOutput(outer.compile(theirs));
      final Set<Object> values = new HashSet<>();
      for (final Object[] row : rows)
        values.add(key.eval(row));
      values.remove(null);
      if (values.isEmpty())
        continue;
      bound = bound.and(List.copyOf(values));
      final Expression among = new Expression.Quantified(ours.position(), Expression.BinaryOperator.EQUAL, ours,
          new Expression.ParameterRef(ours.position(), bound.size()), false);
      all = all == null ? among : new Expression.BinaryOp(ours.position(), Expression.BinaryOperator.AND, all, among);
    }
    return new Asked(all, bound);
  }

  /**
   * Whether a subquery can test that its key is among many values of a column of the query around it, by one lookup. Reading the column
   * raises nothing, so it can be read early.
   */
  private boolean canAsk(final RelationScope inner, final Expression ours, final ExpressionCompiler outer, final Expression theirs) {
    if (!(theirs instanceof Expression.ColumnRef) || outer.recordIdColumn(theirs) != null)
      return false;
    final PgType type = outer.resolveOutput(outer.compile(theirs)).type();
    return (type.isInteger() || type.isString() || type == PgType.DATE)
        && ExpressionCompiler.looksUp(new ExpressionCompiler(inner, parameters).compile(ours).type(), type);
  }

  /** Whether two equal values of this type have the same key once normalized. */
  private static boolean comparesByValue(final PgType type) {
    return type.isNumber() || type.isString() || type.isDateTime() || type == PgType.BOOL || type == PgType.UUID;
  }

  /**
   * Whether a query is one row of aggregates, with nothing that looks at more than the rows of one key, and nothing volatile. Only such a
   * correlated subquery can be computed for many keys at once.
   */
  public static boolean oneRowOfAggregates(final SelectStatement select) {
    if (select.distinct() || !select.distinctOn().isEmpty() || !select.groupBy().isEmpty() || select.having() != null
        || !select.orderBy().isEmpty() || select.limit() != null || select.offset() != null || select.where() == null
        || select.from().isEmpty() || !select.windows().isEmpty() || SelectListUnnest.rewrite(select) != select || !hasAggregate(select))
      return false;
    for (final SelectItem item : select.items())
      if (!(item instanceof SelectItem.Projection projection) || !repeatable(projection.expression()))
        return false;
    return repeatable(select.where());
  }

  /** No subquery, window, volatile function or value of the session that the statement can change. */
  private static boolean repeatable(final Expression expression) {
    return !ReadTwice.callsVolatile(expression) && !ReadTwice.mayChange(expression) && !hasWindow(expression);
  }

  private static boolean hasWindow(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && call.over() != null)
      return true;
    for (final Expression child : ExpressionCompiler.children(expression))
      if (hasWindow(child))
        return true;
    return false;
  }

  /**
   * A term of the {@code WHERE} clause of an {@code EXISTS} subquery that reads the outer query and is no key equality, rewritten
   * so that it reads columns of a combined row: each maximal expression that reads only the subquery's columns becomes {@code __i<k>}
   * (collected in {@code innerLeaves}), each that reads only the outer query's becomes {@code __o<j>} ({@code outerLeaves}), and the
   * operators between them stay: comparisons, {@code AND}, {@code OR}, {@code NOT}, {@code IS NULL}. A scalar or {@code IN}
   * subquery is part of one such expression, with every column that it reads ({@link Sides}).
   *
   * @throws PostgreSQLFeatureNotSupportedException for a term that mixes both sides inside any other expression
   */
  private Expression splitResidual(final Expression term, final Sides sides, final List<Expression> innerLeaves,
      final List<Expression> outerLeaves) {
    final Side side = sides.of(term);
    final var position = term.position();
    if (side == Side.NONE)
      return term;
    if (side == Side.INNER || side == Side.OUTER) {
      final List<Expression> leaves = side == Side.INNER ? innerLeaves : outerLeaves;
      leaves.add(term);
      return new Expression.ColumnRef(position, List.of(), new Name(position, (side == Side.INNER ? "__i" : "__o")
          + (leaves.size() - 1), true));
    }
    if (term instanceof Expression.BinaryOp binary)
      return new Expression.BinaryOp(position, binary.operator(), splitResidual(binary.left(), sides, innerLeaves, outerLeaves),
          splitResidual(binary.right(), sides, innerLeaves, outerLeaves));
    if (term instanceof Expression.UnaryOp unary)
      return new Expression.UnaryOp(position, unary.operator(), splitResidual(unary.operand(), sides, innerLeaves, outerLeaves));
    if (term instanceof Expression.BooleanTest test)
      return new Expression.BooleanTest(position, splitResidual(test.operand(), sides, innerLeaves, outerLeaves), test.truth(),
          test.negated());
    if (term instanceof Expression.IsNull isNull)
      return new Expression.IsNull(position, splitResidual(isNull.operand(), sides, innerLeaves, outerLeaves), isNull.negated());
    throw new PostgreSQLFeatureNotSupportedException("A correlated subquery is supported in EXISTS and NOT EXISTS when a term of its "
        + "WHERE clause that reads a column of the outer query is a comparison, AND, OR or NOT of expressions that each read the "
        + "subquery or the outer query, not both");
  }

  private static boolean hasExists(final Expression expression) {
    if (expression instanceof Expression.Exists)
      return true;
    for (final Expression child : ExpressionCompiler.children(expression))
      if (hasExists(child))
        return true;
    return false;
  }

  private static void referencesIn(final Expression expression, final List<Expression.ColumnRef> out) {
    if (expression instanceof Expression.ColumnRef reference)
      out.add(reference);
    else
      for (final Expression child : ExpressionCompiler.children(expression))
        referencesIn(child, out);
  }

  /**
   * Says which query the columns that an expression of an {@code EXISTS} subquery reads belong to: the subquery, the query
   * around it, both, or neither. The columns that a scalar or {@code IN} subquery of the expression reads of either query count
   * too (fork issue #164): such a subquery is planned with placeholders, and each name that neither it nor a query inside it has
   * is resolved for the two queries, so it is never looked up in the query around alone.
   */
  private final class Sides {
    private final RelationScope        inner;
    private final ExpressionCompiler   outer;
    /** What each subquery reads, found once: a term is asked about again for each of its parts. */
    private final Map<Statement, Side> subqueries = new IdentityHashMap<>();

    Sides(final RelationScope inner, final ExpressionCompiler outer) {
      this.inner = inner;
      this.outer = outer;
    }

    Side of(final Expression expression) {
      final SideScope scope = new SideScope(inner, outer);
      read(expression, scope);
      return scope.side;
    }

    private void read(final Expression expression, final SideScope scope) {
      if (expression instanceof Expression.ColumnRef reference) {
        scope.column(reference);
        return;
      }
      final Statement subquery = switch (expression) {
        case Expression.ScalarSubquery scalar -> scalar.query();
        case Expression.InSubquery in -> in.query();
        default -> null;
      };
      if (subquery != null)
        scope.side = scope.side.and(subqueries.computeIfAbsent(subquery, this::ofSubquery));
      // of an IN subquery this is its operand
      for (final Expression child : ExpressionCompiler.children(expression))
        read(child, scope);
    }

    private Side ofSubquery(final Statement subquery) {
      final SideScope scope = new SideScope(inner, outer);
      learn(subquery, subquery, new ExpressionCompiler(scope, parameters));
      return scope.side;
    }
  }

  /** The two queries as one scope, which remembers in {@link #side} whose columns it was asked for. */
  private static final class SideScope implements ExpressionCompiler.Scope {
    private final RelationScope      inner;
    private final ExpressionCompiler outer;
    private       Side               side = Side.NONE;

    SideScope(final RelationScope inner, final ExpressionCompiler outer) {
      this.inner = inner;
      this.outer = outer;
    }

    @Override
    public EnumTypes enumType(final String name) {
      return inner.enumType(name);
    }

    @Override
    public boolean shows(final Name column) {
      return inner.shows(column) || outer.shows(column);
    }

    @Override
    public boolean showsRelation(final Name relation) {
      return inner.showsRelation(relation) || outer.showsRelation(relation);
    }

    @Override
    public RelationalCatalog catalog() {
      return inner.catalog();
    }

    @Override
    public Object columnIdentity(final Expression.ColumnRef reference) {
      final Object own = inner.givesWay(reference, outer) ? null : inner.columnIdentity(reference);
      return own != null ? own : outer.columnIdentity(reference);
    }

    @Override
    public String recordIdColumn(final Expression expression) {
      final String own = inner.recordIdColumn(expression);
      return own != null ? own : outer.recordIdColumn(expression);
    }

    @Override
    public Evaluable column(final Expression.ColumnRef reference) {
      // a column that the subquery only hides gives way to one that the query around shows (fork issue #157)
      if (inner.givesWay(reference, outer))
        return around(reference);
      try {
        final Evaluable own = inner.column(reference);
        side = side.and(Side.INNER);
        return own;
      } catch (final PostgreSQLReferenceException notTheSubquerys) {
        try {
          return around(reference);
        } catch (final PostgreSQLReferenceException neither) {
          // the name of a relation of the query around says more than that the subquery has no such column
          throw neither.isWholeRow() && !notTheSubquerys.isWholeRow() ? neither : notTheSubquerys;
        }
      }
    }

    private Evaluable around(final Expression.ColumnRef reference) {
      final Evaluable column = outer.compile(reference);
      side = side.and(Side.OUTER);
      return column;
    }
  }

  /** The constants of {@code LIMIT} and {@code OFFSET}: no column is in scope. */
  private ExpressionCompiler constants() {
    return new ExpressionCompiler(reference -> {
      throw PostgreSQLReferenceException.invalidReference("argument of LIMIT or OFFSET must not contain variables");
    }, parameters);
  }

  /** {@code WITH}: each name is planned in order, and the ones after it can read it; the body reads all of them. */
  private QueryPlan planWith(final WithStatement with, final boolean operand) {
    if (with.modifiesData() || with.ctes().stream().anyMatch(cte -> cte.query() instanceof LockingSelectStatement))
      return planDataModifyingWith(with.ctes(), with.recursive(), with.body(), null);
    return withNames(with).planQuery(with.body(), operand);
  }

  /** A write with a {@code WITH} in front of it (fork issue #719). */
  DataModifyingWith planWithWrite(final WithWriteStatement with) {
    return planDataModifyingWith(with.ctes(), with.recursive(), null, with.write());
  }

  /**
   * A {@code WITH} with an INSERT, UPDATE or DELETE in it (fork issue #381) or behind it (fork issue #719): each part is planned
   * with the names before it, a write by the write planner, and {@link DataModifyingWith} runs them in an order in which none
   * reads a change that PostgreSQL would not show it. The parser allows one only at the top level of the statement, as PostgreSQL
   * does.
   *
   * @param query the query that the names are for, or {@code null} when a write is behind the {@code WITH}
   * @param write that write, or {@code null}
   */
  private DataModifyingWith planDataModifyingWith(final List<WithStatement.Cte> definitions, final boolean recursive,
      final Statement query, final WriteStatement write) {
    final Map<String, Cte> scope = new HashMap<>(ctes);
    final Reads recorded = new Reads();
    final SelectPlanner scoped = new SelectPlanner(database, catalog, parameters, joinMemoryCap, scope, outerScope, recorded);
    // only several writes of one statement have to know of each other: the write behind a WITH of queries alone is a plain one
    final boolean writes = definitions.stream().anyMatch(definition -> definition.query() instanceof WriteStatement);
    final StatementChanges changes = writes ? new StatementChanges() : null;
    final List<DataModifyingWith.Part> parts = new ArrayList<>();
    final Set<String> defined = new HashSet<>();
    if (recursive)
      RecursiveWithCheck.noMutualRecursion(definitions);
    for (final WithStatement.Cte definition : definitions) {
      final String name = definition.name().value();
      if (!defined.add(name))
        throw PostgreSQLReferenceException.duplicateAlias(name);
      recorded.clear();
      DataModifyingWith.Write part = null;
      final Cte cte;
      if (definition.query() instanceof WriteStatement statement) {
        // the rules for an item that reads its own name apply to an item that writes too (fork issue #613)
        if (recursive)
          RecursiveWithCheck.check(definition);
        part = scoped.writePart(name, statement, changes, recorded, false);
        cte = scoped.cte(definition, part);
      } else
        cte = scoped.queryCte(definition, scope, recursive);
      scope.put(name, cte);
      parts.add(new DataModifyingWith.Part(name, part, cte.rows(), Set.copyOf(recorded.ctes), List.copyOf(recorded.tables)));
    }
    recorded.clear();
    // the rows that the statement inserted are skipped by their record ids, rows that it changed or removed cannot be matched as
    // they were before it
    final boolean onlyInserts = definitions.stream().allMatch(definition -> !(definition.query() instanceof WriteStatement earlier)
        || earlier instanceof InsertStatement insert && (insert.onConflict() == null || insert.onConflict().doNothing()));
    final QueryPlan body = write == null ? scoped.planQuery(query, false)
        : scoped.writePart("the statement", write, changes, recorded, onlyInserts);
    return new DataModifyingWith(parts, body, Set.copyOf(recorded.ctes), List.copyOf(recorded.tables));
  }

  /** A write of a statement with a {@code WITH}, planned by this planner, which knows the names before it. */
  private DataModifyingWith.Write writePart(final String name, final WriteStatement statement, final StatementChanges changes,
      final Reads recorded, final boolean deleteSkipsInserted) {
    final WritePlan plan = new WritePlanner(database, this, parameters, changes).plan(statement);
    final List<Name> target = statement.table().name();
    final Table table = target.size() == 1 ? catalog.table(identifier(target.get(0)))
        : catalog.table(identifier(target.get(0)), identifier(target.get(1)));
    // UPDATE ... FROM, and a DELETE ... USING behind a WITH that only inserts, read their target as the first item of a join: that
    // read is the write's own, not a read of the table
    if (statement instanceof UpdateStatement update && !update.from().isEmpty()
        || deleteSkipsInserted && statement instanceof DeleteStatement delete && !delete.using().isEmpty())
      recorded.tables.remove(table.name());
    return new DataModifyingWith.Write(name, plan, table.name());
  }

  /** The common table expression over a plan: its kept rows, and the names and types its readers see. */
  private Cte cte(final WithStatement.Cte definition, final QueryPlan plan) {
    final List<String> names = columnNames(plan, definition.columns(), "WITH query \"" + definition.name().value() + "\"");
    final List<String> typeNames = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : plan.columns())
      typeNames.add(column.typeName());
    return new Cte(definition.name(), plan, keptSource(plan, "a common table expression"), names, plan.outputTypes(), typeNames,
        dependsOnItsTime(definition.query()), null);
  }

  /** A common table expression that is a query, planned by this planner with the names of {@code scope}, the ones before it. */
  private Cte queryCte(final WithStatement.Cte definition, final Map<String, Cte> scope, final boolean recursive) {
    // PostgreSQL's rules for an item that reads its own name (fork issue #613): a refused shape answers 42P19
    final boolean selfReading = recursive && RecursiveWithCheck.check(definition);
    if (selfReading && definition.query() instanceof SetOperationStatement set
        && set.kind() == SetOperationStatement.Kind.UNION) {
      final Cte fixpoint = recursiveCte(definition, set, scope);
      if (fixpoint != null)
        return fixpoint;
    }
    final int roundReads = reads.roundReads;
    final Cte cte = cte(definition, planQuery(definition.query(), false));
    markIfReadingARound(cte.rows(), roundReads);
    return cte;
  }

  /** The planner of the body of a {@code WITH}: this one with the names that it defines. */
  private SelectPlanner withNames(final WithStatement with) {
    final Map<String, Cte> scope = new HashMap<>(ctes);
    final SelectPlanner scoped = new SelectPlanner(database, catalog, parameters, joinMemoryCap, scope, outerScope, reads);
    scoped.scans = scans;
    final Set<String> defined = new HashSet<>();
    if (with.recursive())
      RecursiveWithCheck.noMutualRecursion(with.ctes());
    for (final WithStatement.Cte definition : with.ctes()) {
      final String name = definition.name().value();
      if (!defined.add(name))
        throw PostgreSQLReferenceException.duplicateAlias(name);
      final int unnamed = scoped.unnamedSubqueries;
      // the names after this one are not for its query
      final Map<String, Cte> before = Map.copyOf(scope);
      final Cte cte = scoped.queryCte(definition, scope, with.recursive());
      scope.put(name, isInlined(definition, cte, with) ? cte.inlined(new SelectPlanner(database, catalog, parameters, joinMemoryCap, before,
          outerScope, reads).scanningInParallel(scans).replanned(definition.query(), "a common table expression", unnamed, false)) : cte);
    }
    return scoped;
  }

  /**
   * Whether the reader of a name has its query for itself: it is no recursive one, runs the same at any time, and is read once, or is
   * {@code NOT MATERIALIZED}. A name that a query inside takes for something else counts as read.
   */
  private static boolean isInlined(final WithStatement.Cte definition, final Cte cte, final WithStatement with) {
    if (Boolean.TRUE.equals(definition.materialized()) || cte.timed() || cte.plan() instanceof RecursiveCtePlan)
      return false;
    if (Boolean.FALSE.equals(definition.materialized()))
      return true;
    final int[] read = new int[1];
    final Predicate<Record> isRead = node -> node instanceof TableReference.Table table && table.name().size() == 1
        && identifier(table.name().get(0)).equals(identifier(definition.name())) && ++read[0] > 1;
    return !Node.any(with.body(), isRead) && with.ctes().stream().noneMatch(other -> Node.any(other.query(), isRead));
  }

  /** A common table expression that read a round of a recursive query since {@code roundReads} must read it again each round. */
  private void markIfReadingARound(final MaterializedSource.Materialization kept, final int roundReads) {
    if (reads.roundReads > roundReads) {
      reads.rounds.add(kept);
      reads.dependents.add(kept);
      if (reads.scope != null)
        reads.owners.put(kept, reads.scope);
    }
  }

  /**
   * {@code name AS (non_recursive_term UNION [ALL] recursive_term)} of a {@code WITH RECURSIVE} (fork issue #498): the term on the
   * left is planned without the name, the term on the right with the name standing for the rows of the last round. {@code null}
   * when the right term does not read the name, which makes the query an ordinary one.
   */
  private Cte recursiveCte(final WithStatement.Cte definition, final SetOperationStatement set, final Map<String, Cte> scope) {
    final String name = definition.name().value();
    final int roundReads = reads.roundReads;
    final QueryPlan anchor = planQuery(set.left(), false);
    final List<String> names = columnNames(anchor, definition.columns(), "WITH query \"" + name + "\"");
    final List<String> typeNames = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : anchor.columns())
      typeNames.add(column.typeName());
    final MaterializedSource.Materialization working = materialization(anchor, "a recursive query");
    working.set(List.of());
    scope.put(name, new Cte(definition.name(), anchor, working, names, anchor.outputTypes(), typeNames, false, null));
    final boolean read = reads.ctes.remove(name);
    final QueryPlan recursive;
    final List<MaterializedSource.Materialization> outerDependents = reads.dependents;
    final List<MaterializedSource.Materialization> dependents = new ArrayList<>();
    final int[] outerScope = reads.scope;
    final int[] own = new int[1];
    reads.dependents = dependents;
    reads.scope = own;
    reads.owners.put(working, own);
    reads.rounds.add(working);
    try {
      recursive = planQuery(set.right(), true);
    } finally {
      scope.remove(name);
      reads.dependents = outerDependents;
      reads.scope = outerScope;
      // the reads of its own rows, wherever they were made, say nothing of an enclosing recursive query: only a read of an outer
      // round counts for that one
      reads.roundReads -= own[0];
      reads.owners.remove(working);
      reads.owners.keySet().removeAll(dependents);
      reads.rounds.remove(working);
      reads.rounds.removeAll(dependents);
    }
    final boolean readHere = reads.ctes.remove(name);
    if (read)
      reads.ctes.add(name);
    if (!readHere)
      return null;
    if (recursive.columns().size() != anchor.columns().size())
      throw new PostgreSQLEvaluationException("42601", "each UNION query must have the same number of columns");
    final List<UnaryOperator<Object>> conversions = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      final PgType type = anchor.outputTypes().get(i);
      final String typeName = typeNames.get(i);
      final boolean untyped = recursive.outputTypes().get(i) == PgType.UNKNOWN;
      final TypeModifiers modified = anchor.columns().get(i).modified();
      final boolean known = modified != null && modified != TypeModifiers.UNKNOWN;
      // the two terms are the operands of a UNION, and PostgreSQL refuses the query when their common type is not that of the first
      final CommonType common = untyped ? new CommonType(type, typeName) : commonType(anchor, recursive, i, "UNION");
      final boolean other = common.type() != type || type == PgType.ARRAY && !common.name().equals(typeName);
      // name[] and text[] have the same representation. Their different result labels need no conversion of the rows.
      final String producedName = recursive.columns().get(i).typeName();
      final boolean sameStrings = "_name".equals(typeName) && "_text".equals(producedName)
          || "_text".equals(typeName) && "_name".equals(producedName);
      final boolean converted = !untyped && !other && (recursive.outputTypes().get(i) != type
          || type == PgType.ARRAY && !sameStrings && !producedName.equals(typeName));
      // a column keeps its modifier only when both terms have it
      if (other || known && (converted || TypeModifiers.common(modified, recursive.columns().get(i).modified()) == null))
        throw new PostgreSQLEvaluationException("42804", "recursive query \"" + name + "\" column " + (i + 1) + " has type "
            + (known ? modified.toString() : shownType(type, typeName)) + " in non-recursive term but type "
            + (other ? shownType(common.type(), common.name()) : modified.without()) + " overall. Hint: Cast the output of the"
            + " non-recursive term to the correct type.");
      if (converted && !TypeModifiers.isNone(modified, type))
        throw new PostgreSQLEvaluationException("42804", "recursive query \"" + name + "\" column " + (i + 1) + " has type "
            + shownType(type, typeName) + " with a modifier that is not known here in non-recursive term but type "
            + shownType(type, typeName) + " overall. Hint: Cast the output of the non-recursive term to the correct type.");
      if (type.isText())
        RecursiveCollations.check(name, set, i);
      // a literal, a NULL or a parameter of the recursive term is read in the type of the column, as in PostgreSQL
      if (untyped && TypeModifiers.isNone(modified, type)) {
        final String literal = recursive.literal(i);
        final PgType element = type == PgType.ARRAY ? ValueInput.elementType(typeNames.get(i)) : null;
        recursive.inferParameter(i, type, typeNames.get(i));
        recursive.typeLiteral(i, type, literal == null ? null : element != null && ValueInput.isEnumArray(typeName)
            ? ExpressionCompiler.enumLabels(literal, EnumTypes.find(database, ValueInput.enumElement(typeName)))
            : element != null ? ValueInput.parseArray(literal, element)
            : SetOperationPlan.read(literal, type, type == PgType.ENUM ? EnumTypes.find(database, typeNames.get(i)) : null));
      }
      final PgType produced = recursive.outputTypes().get(i);
      if (produced == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42804", "recursive query \"" + name + "\" column " + (i + 1) + " has type "
            + type.displayName() + " in non-recursive term but type text overall. Hint: Cast the output of the"
            + " non-recursive term to the correct type.");
      final EnumTypes arrayEnum = converted && type == PgType.ARRAY && ValueInput.isEnumArray(typeName)
          ? EnumTypes.find(database, ValueInput.enumElement(typeName)) : null;
      conversions.add(converted ? value -> SetOperationPlan.convert(value, produced, producedName, type, typeName, arrayEnum) : null);
    }
    final RecursiveCtePlan plan = new RecursiveCtePlan(name, set.all(), anchor, recursive, conversions, working, dependents, joinMemoryCap);
    final MaterializedSource.Materialization kept = materialization(plan, "a common table expression");
    // inside the recursive term of another recursive query, the rows of this one change with the round of that one
    markIfReadingARound(kept, roundReads);
    return new Cte(definition.name(), plan, kept, names, anchor.outputTypes(), typeNames, dependsOnItsTime(definition.query()), null);
  }

  /** The names a reader sees: the ones of the select list, the first ones replaced by a list of names when there is one. */
  private static List<String> columnNames(final QueryPlan plan, final List<Name> given, final String what) {
    return columnNames(plan.columns().stream().map(PostgreSQLResultSet.Column::name).toList(), given, what);
  }

  private static List<String> columnNames(final List<String> selected, final List<Name> given, final String what) {
    final int available = selected.size();
    if (given.size() > available)
      throw new PostgreSQLEvaluationException("42P10",
          what + " has " + available + " columns available but " + given.size() + " columns specified");
    final List<String> names = new ArrayList<>(available);
    for (int i = 0; i < available; i++)
      names.add(i < given.size() ? given.get(i).value() : selected.get(i));
    return names;
  }

  /** A column of a derived table or of a {@code WITH} query, which holds record ids when the column it reads does. */
  private static RelationSource.Field passedOn(final String relation, final String name, final PgType type, final String typeName,
      final QueryPlan plan, final int index) {
    // a column that the query inside reads from a table is that column of the table to a driver, as in PostgreSQL (fork issue #425)
    final PostgreSQLResultSet.Column inner = plan.columns().get(index);
    return new RelationSource.Field(relation, name, type, typeName, false, true,
        plan.holdsRecordIds(index) ? RelationSource.RecordIds.PASSED_ON : RelationSource.RecordIds.NONE, inner.table(),
        inner.ordinal(), inner.modified());
  }

  private static MaterializedSource cteSource(final Cte cte, final String relation, final boolean inRecursion) {
    final List<RelationSource.Field> fields = new ArrayList<>();
    for (int i = 0; i < cte.names().size(); i++)
      fields.add(passedOn(relation, cte.names().get(i), cte.types().get(i), cte.typeNames().get(i), cte.plan(), i));
    final String name = cte.name().value();
    return new MaterializedSource(cte.rows(), fields, "SCAN CTE " + name + (relation.equals(name) ? "" : " AS " + relation), false,
        inRecursion ? null : cte.inner());
  }

  /** A subquery in {@code FROM}: its answer is read once, and its columns carry the alias as their relation. */
  private RelationSource planDerived(final TableReference.Subquery reference) {
    final int roundReads = reads.roundReads;
    final int unnamed = unnamedSubqueries;
    final int leftOut = reads.leftOut;
    final QueryPlan plan = outlineOf(reference.query());
    final String relation = derivedName(reference);
    final List<String> names = columnNames(plan, reference.columns(), "table \"" + relation + "\"");
    final List<RelationSource.Field> fields = new ArrayList<>();
    for (int i = 0; i < names.size(); i++)
      fields.add(passedOn(relation, names.get(i), plan.outputTypes().get(i), plan.columns().get(i).typeName(), plan, i));
    final MaterializedSource.Materialization kept = keptSource(plan, "a derived table");
    // inside the recursive term of a recursive query, a derived table that reads the rows of the round is read again each round
    markIfReadingARound(kept, roundReads);
    return new MaterializedSource(kept, fields, "SCAN SUBQUERY " + relation, reads.scope == null,
        replanned(reference.query(), "a derived table", unnamed, reads.leftOut > leftOut));
  }

  /** The type that two operands of a set operation have together in one column, with the name that tells arrays and enums apart. */
  private record CommonType(PgType type, String name) {
  }

  /** A type as PostgreSQL prints it, an array with that of its elements. */
  private static String shownType(final PgType type, final String typeName) {
    final PgType element = type == PgType.ARRAY ? ValueInput.elementType(typeName) : null;
    return element != null ? element.displayName() + "[]" : type == PgType.ENUM ? typeName : type.displayName();
  }

  private static CommonType commonType(final QueryPlan left, final QueryPlan right, final int i, final String operation) {
    final PgType leftType = left.outputTypes().get(i);
    final PgType rightType = right.outputTypes().get(i);
    final PgType type = SetTypes.resolve(leftType, rightType, operation);
    final String leftName = left.columns().get(i).typeName();
    final String rightName = right.columns().get(i).typeName();
    // a parameter known to be an enum and not of which one has the bare name, and takes the type of the other side
    final boolean leftUnnamed = leftType == PgType.ENUM && leftName.equals(PgType.ENUM.typeName());
    final boolean rightUnnamed = rightType == PgType.ENUM && rightName.equals(PgType.ENUM.typeName());
    if (leftType == PgType.ENUM && rightType == PgType.ENUM && !leftUnnamed && !rightUnnamed && !leftName.equals(rightName))
      throw new PostgreSQLEvaluationException("42846", operation + " could not convert type " + rightName + " to " + leftName);
    final PgType widerElement = leftType == PgType.ARRAY && rightType == PgType.ARRAY ? arrayElement(leftName, rightName, operation)
        : null;
    return new CommonType(type, widerElement != null ? "_" + widerElement.typeName()
        : leftType == type && !leftUnnamed ? leftName : rightType == type ? rightName : type.typeName());
  }

  /**
   * {@code UNION}, {@code INTERSECT} and {@code EXCEPT}: both operands are planned first, then each result column gets the type
   * PostgreSQL resolves for its two inputs ({@link SetTypes}). {@code ORDER BY} of the whole names an output column, by name or
   * by position: an expression is refused, as PostgreSQL does.
   */
  private QueryPlan planSetOperation(final SetOperationStatement set) {
    final QueryPlan left = planQuery(set.left(), true);
    final QueryPlan right = planQuery(set.right(), true);
    final String operation = set.kind().name();
    if (left.columns().size() != right.columns().size())
      throw new PostgreSQLSyntaxException("each " + operation + " query must have the same number of columns");

    final List<PgType> types = new ArrayList<>();
    final List<String> names = new ArrayList<>();
    final List<PostgreSQLResultSet.Column> columns = new ArrayList<>();
    final List<EnumTypes> enums = new ArrayList<>();
    for (int i = 0; i < left.columns().size(); i++) {
      final PgType leftType = left.outputTypes().get(i);
      final PgType rightType = right.outputTypes().get(i);
      final CommonType common = commonType(left, right, i, operation);
      final PgType type = common.type();
      // every set operation but UNION ALL looks for equal rows
      if (set.kind() != SetOperationStatement.Kind.UNION || !set.all())
        Comparison.requireEquality(type);
      final String typeName = common.name();
      left.inferParameter(i, type, typeName);
      right.inferParameter(i, type, typeName);
      enums.add(type == PgType.ENUM ? EnumTypes.find(database, typeName)
          : type == PgType.ARRAY && ValueInput.isEnumArray(typeName) ? EnumTypes.find(database, ValueInput.enumElement(typeName)) : null);
      types.add(type);
      names.add(left.columns().get(i).name());
      columns.add(new PostgreSQLResultSet.Column(left.columns().get(i).name(), typeName, null, 0,
          leftType == rightType ? TypeModifiers.common(left.columns().get(i).modified(), right.columns().get(i).modified()) : null));
    }

    final List<SelectPlan.SortKey> sortKeys = new ArrayList<>();
    for (final SortItem item : set.orderBy()) {
      final int position = outputIndex(item.expression(), names, null, null, "ORDER BY");
      if (position < 0) {
        if (item.expression() instanceof Expression.ColumnRef reference)
          throw PostgreSQLReferenceException.undefinedColumn(reference.column().value(),
              PostgreSQLCatalogException.unknownColumnHint(reference.column().value(), Map.of("", names),
                  PostgreSQLCatalogException.columnList("the " + operation + " result", names)));
        throw new PostgreSQLFeatureNotSupportedException("invalid " + operation + " ORDER BY clause: only result column names "
            + "and positions can be used, not expressions or functions");
      }
      Comparison.refuseJsonOrder(types.get(position));
      if (!Comparison.isComparable(types.get(position)))
        throw new PostgreSQLFeatureNotSupportedException(
            "ORDER BY a value of type " + types.get(position).displayName() + " is not supported");
      final Boolean nullsFirst = item.nulls() == SortItem.Nulls.FIRST ? Boolean.TRUE
          : item.nulls() == SortItem.Nulls.LAST ? Boolean.FALSE : null;
      sortKeys.add(new SelectPlan.SortKey(position,
          Comparison.ordering(types.get(position), item.direction() == SortItem.Direction.DESC, nullsFirst)));
    }

    final ExpressionCompiler constants = constants();
    return new SetOperationPlan(set.kind(), set.all(), left, right, types, enums, columns, sortKeys,
        countOf(set.limit(), "LIMIT", constants), countOf(set.offset(), "OFFSET", constants), joinMemoryCap,
        parameters.temporaryFiles());
  }

  /**
   * The element type of a column of a set operation that holds arrays on both sides: the wider of two that differ, {@code null} when
   * the left array type stands. Arrays of elements that do not go together are {@code 42846}, as in PostgreSQL.
   */
  private static PgType arrayElement(final String leftName, final String rightName, final String operation) {
    if (leftName.equals(rightName) || !leftName.startsWith("_") || !rightName.startsWith("_"))
      return null;
    final PgType left = ValueInput.elementType(leftName);
    final PgType right = ValueInput.elementType(rightName);
    // an array of an enum type goes with its own kind only, which the names have told
    if (left != null && right != null && !ValueInput.isEnumArray(leftName) && !ValueInput.isEnumArray(rightName)) {
      if (left == right || left.isString() && right.isString())
        return null;
      if (left.isNumber() && right.isNumber() || left.isDateTime() && right.isDateTime())
        return SetTypes.resolve(left, right, operation);
    }
    throw new PostgreSQLEvaluationException("42846",
        operation + " could not convert type " + shownElement(rightName) + "[] to " + shownElement(leftName) + "[]");
  }

  /** The element type in the name of an array type, as an error message writes it. */
  private static String shownElement(final String arrayName) {
    return ValueInput.isEnumArray(arrayName) ? ValueInput.enumElement(arrayName) : arrayName.substring(1);
  }

  /**
   * The distance of a statement that orders by exactly one pgvector distance, ascending, {@code null} for any other statement.
   * Only the shape is tested here; {@link VectorSearchSource#choose} decides whether an index can answer it.
   */
  private static VectorDistance nearestNeighbourKey(final SelectStatement select, final boolean grouping,
      final List<SelectPlan.SortKey> sortKeys, final List<Evaluable> outputs, final List<Evaluable> extras) {
    // DISTINCT ON drops rows before the LIMIT, so the nearest k rows are not the answer
    if (sortKeys.size() != 1 || select.orderBy().size() != 1 || grouping || select.distinct() || !select.distinctOn().isEmpty())
      return null;
    final SortItem item = select.orderBy().get(0);
    if (item.direction() == SortItem.Direction.DESC || item.nulls() == SortItem.Nulls.FIRST)
      return null;
    final int position = sortKeys.get(0).position();
    final Evaluable key = position < outputs.size() ? outputs.get(position) : extras.get(position - outputs.size());
    return key instanceof VectorDistance distance ? distance : null;
  }

  // ---- access path ----

  private static List<Expression> conjuncts(final Expression expression) {
    final List<Expression> out = new ArrayList<>();
    if (expression instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.AND) {
      out.addAll(conjuncts(op.left()));
      out.addAll(conjuncts(op.right()));
    } else
      out.add(expression);
    return out;
  }

  /**
   * The terms of a {@code WHERE} in the order in which they are tested, as written and compiled.
   *
   * @param constants those of them that are constants
   * @param once      the terms that are not among them as they are tested once ({@link OneTimeFilter})
   */
  private record TermsOfOneTable(List<Expression> terms, List<Evaluable> conditions, List<Evaluable> constants,
      List<Evaluable> once) {
    /** {@code null} when every term is tested once. */
    Evaluable filter() {
      return conditions.isEmpty() ? null : conditions.size() == 1 ? conditions.get(0) : Evaluable.All.of(conditions);
    }
  }

  /** The {@code WHERE} of an {@code UPDATE} or {@code DELETE} of one table, {@code null} for none of either part. */
  record Filters(Evaluable where, OneTimeFilter once) {
  }

  Filters filtersOfOneTable(final Expression where, final ExpressionCompiler compiler, final RelationScope scope) {
    if (where == null)
      return new Filters(null, null);
    final TermsOfOneTable terms = termsOfOneTable(where, compiler, scope, false);
    final Evaluable filter = terms.filter();
    return new Filters(filter,
        filter != null && filter.isNeverTrue() ? null : OneTimeFilter.of(terms.constants(), terms.once()));
  }

  /**
   * The terms of the {@code WHERE} of a query on one table, in the order of {@link Pushdown#inOrderOfCost} (fork issue #781). They
   * are compiled as they are written, so of two mistakes the first is reported.
   */
  private TermsOfOneTable termsOfOneTable(final Expression where, final ExpressionCompiler compiler, final RelationScope scope,
      final boolean withoutFrom) {
    final List<Expression> terms = conjuncts(where);
    if (parameters.isDescribing())
      return new TermsOfOneTable(List.of(where), List.of(compiler.compileFilter(where, "WHERE")), List.of(), List.of());
    final Map<Expression, Evaluable> conditions = new IdentityHashMap<>();
    // constants come before what PostgreSQL computes for each row
    final List<Expression> ordered = new ArrayList<>();
    final List<Expression> once = new ArrayList<>();
    final List<Expression> others = new ArrayList<>();
    for (final Expression term : terms) {
      // the type of a parameter is that of its first place in the text, so every term is compiled here, in the order of the text
      final boolean read = scope.readsColumn(
          () -> conditions.put(term, compiler.compileFilter(term, terms.size() < 2 ? "WHERE" : "AND")));
      final Evaluable condition = conditions.get(term);
      if (condition.isConstant() && condition.isPure() || JoinPlanner.fixed(term))
        ordered.add(term);
      else if (isTestedOnce(term, read))
        once.add(term);
      else
        others.add(term);
    }
    final List<Evaluable> constants = ordered.stream().map(conditions::get).toList();
    ordered.addAll(Pushdown.inOrderOfCost(others, Function.identity(), compiler::readsRow));
    // PostgreSQL tests them as they are written over a table, and sorts them by cost without FROM
    final List<Expression> tested = withoutFrom ? Pushdown.inOrderOfCostOnce(once, Function.identity()) : once;
    return new TermsOfOneTable(ordered, ordered.stream().map(conditions::get).toList(), constants,
        tested.stream().map(conditions::get).toList());
  }

  /**
   * Whether PostgreSQL tests a term of a condition once: it reads no column of this query and calls nothing volatile. A term whose
   * compilation read a column never is, as it is evaluated without a row then.
   *
   * @param read whether the compilation of the term read a column: one of this query in a subquery too, none of a query around,
   *             which is one value for a run of this one
   */
  private boolean isTestedOnce(final Expression term, final boolean read) {
    // a column that is written here is one of this query, unless there is a query around
    return !read && ReadTwice.mayBeTestedOnce(term)
        && (!ExpressionCompiler.readsColumns(term) || ReadTwice.hasSubquery(term) || readsAQueryAround());
  }

  /** Whether a term has a subquery that PostgreSQL runs as a SubPlan, here or in a part of it. */
  private static boolean hasSubPlan(final Expression expression) {
    return expression instanceof Expression.InSubquery
        || ExpressionCompiler.children(expression).stream().anyMatch(SelectPlanner::hasSubPlan);
  }

  /**
   * The terms of {@code HAVING} that are tested in {@code WHERE} too, as PostgreSQL does (fork issue #997): they read keys of {@code GROUP BY}, so
   * all rows of a group meet them or none does. A term that reads a column that is no key is refused later, where {@code HAVING} is compiled.
   */
  private List<Expression> testedBeforeGrouping(final SelectStatement select, final RelationScope scope) {
    if (select.having() == null || select.groupBy().isEmpty() || parameters.isDescribing()
        || select.groupBy().stream().anyMatch(SelectPlanner::isGroupingMarker))
      return List.of();
    final ExpressionCompiler compiler = new ExpressionCompiler(scope.unused(), parameters);
    return conjuncts(select.having()).stream().filter(term -> {
      if (ReadTwice.hasSubquery(term) || ExpressionCompiler.containsAggregate(term) || hasWindow(term))
        return false;
      try {
        return InnerConditions.Condition.of(term, scope, subquery -> false, compiler::compile) != null && compiler.compile(term).type() == PgType.BOOL;
      } catch (final RuntimeException e) {
        // the same error comes in its place, after those of the select list
        if (e instanceof PostgreSQLError)
          return false;
        throw e;
      }
    }).toList();
  }

  /** The {@code AND} terms of a {@code HAVING}; one that is a key of {@code GROUP BY} stays whole, to be found as that key. */
  private static void havingTerms(final Expression expression, final List<Expression> keys, final SameExpressions same,
      final List<Expression> out) {
    if (expression instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.AND && same.indexOf(keys, expression) < 0) {
      havingTerms(op.left(), keys, same, out);
      havingTerms(op.right(), keys, same, out);
    } else
      out.add(expression);
  }

  /** The access path of the table for a {@code WHERE} clause; the write planner uses it for {@code UPDATE} and {@code DELETE}. */
  TableSource chooseAccessPath(final TableSource table, final Expression where, final ExpressionCompiler compiler) {
    return chooseAccessPath(table, conjuncts(where), compiler, false);
  }

  /**
   * The access path for a list of {@code AND} terms.
   *
   * @param joined whether the join planner calls it, with the terms it pushed to one table
   */
  private TableSource chooseAccessPath(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler,
      final boolean joined) {
    // a time series type has no index: its engine reads less by the comparisons themselves (fork issue #36)
    if (table.table().documentType() instanceof TimeSeriesType)
      return seriesPath(table, terms, compiler);
    final TableSource chosen = pathOfConstants(table, terms, compiler, joined, true);
    final List<LaterKeys> asked = chosen.access() == TableSource.Access.ID ? List.of() : lookedUpLater(table, terms, compiler);
    if (asked.isEmpty() || !readsMany(chosen))
      return chosen;
    // the lookup runs when the table is read, and then the planner may be at another plan
    final Map<Statement, Planned<Subquery>> subqueries = planned();
    final LaterLookup later = new LaterLookup(() -> lookupBySubqueries(table, chosen, terms, asked, subqueries, compiler),
        ", OR FETCH FROM INDEX " + table.table().name() + " (" + asked.stream()
            .map(in -> AstPrinter.print(in.operand()) + (in.one() ? " = subquery" : " IN subquery"))
            .collect(Collectors.joining(", ")) + ") when the subquery gives few values");
    for (final LaterKeys in : asked)
      subqueries.get(in.query()).what().onReset(later::forget);
    return chosen.withLater(later);
  }

  /** The scan of a time series type with the comparisons of a column with a constant that its engine can read by. */
  private static TableSource seriesPath(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler) {
    final List<SeriesScan.Comparison> comparisons = new ArrayList<>();
    for (final Expression term : terms)
      if (term instanceof Expression.BinaryOp op) {
        final Expression.BinaryOperator flipped = switch (op.operator()) {
          case EQUAL -> Expression.BinaryOperator.EQUAL;
          case LESS -> Expression.BinaryOperator.GREATER;
          case LESS_OR_EQUAL -> Expression.BinaryOperator.GREATER_OR_EQUAL;
          case GREATER -> Expression.BinaryOperator.LESS;
          case GREATER_OR_EQUAL -> Expression.BinaryOperator.LESS_OR_EQUAL;
          default -> null;
        };
        if (flipped == null)
          continue;
        compare(table, op.left(), op.operator(), op.right(), compiler, comparisons);
        compare(table, op.right(), flipped, op.left(), compiler, comparisons);
      } else if (term instanceof Expression.Between between && !between.negated()
          // one bound alone would drop rows for which the other one, read from the row, fails
          && isSameForAllRows(between.low(), compiler) && isSameForAllRows(between.high(), compiler)) {
        compare(table, between.operand(), Expression.BinaryOperator.GREATER_OR_EQUAL, between.low(), compiler, comparisons);
        compare(table, between.operand(), Expression.BinaryOperator.LESS_OR_EQUAL, between.high(), compiler, comparisons);
      }
    return comparisons.isEmpty() ? table : table.withSeries(new SeriesScan(List.copyOf(comparisons)));
  }

  private static boolean isSameForAllRows(final Expression side, final ExpressionCompiler compiler) {
    if (ReadTwice.hasSubquery(side))
      return false;
    final Evaluable value = compiler.compile(side);
    return value.isConstant() && value.isPure();
  }

  /** Keeps {@code column operator value} when the value is a constant that the column compares with as it is. */
  private static void compare(final TableSource table, final Expression columnSide, final Expression.BinaryOperator operator,
      final Expression valueSide, final ExpressionCompiler compiler, final List<SeriesScan.Comparison> comparisons) {
    if (!(columnSide instanceof Expression.ColumnRef) || ReadTwice.hasSubquery(valueSide) || !(compiler.compile(columnSide) instanceof Evaluable.Slot slot)
        || slot.index() >= table.table().columns().size())
      return;
    final Column column = table.table().columns().get(slot.index());
    if (column.kind() != Column.Kind.PROPERTY || column.property() == null)
      return;
    // the engine compares what it stores, so only a type that is shown as stored: a char(n) is shown without its last spaces,
    // and a uuid in lower case
    switch (column.type()) {
    case TEXT, VARCHAR, TIMESTAMP, FLOAT8, INT8, INT4, INT2 -> {
    }
    default -> {
      return;
    }
    }
    Evaluable value = compiler.compile(valueSide);
    // a volatile value must not be computed once more
    if (!value.isConstant() || !value.isPure())
      return;
    if (fitsKey(slot.type(), value))
      value = asKey(slot.type(), value);
    else
      value = ExpressionCompiler.untypedAs(value, slot.type());
    if (value != null)
      comparisons.add(new SeriesScan.Comparison(column.property(), operator, value));
  }

  /**
   * A term that compares a column with the values of a subquery: {@code column IN (SELECT ...)}, {@code column = (SELECT ...)}, or
   * {@code column = ANY (ARRAY(SELECT ...))}.
   *
   * @param array the array of the values, with its casts, {@code null} for the other two
   * @param one   whether the subquery has one value, and more rows are an error
   */
  private record LaterKeys(Expression term, Expression operand, Statement query, Expression array, boolean one) {
  }

  /** The term as {@link LaterKeys}, {@code null} when it is none. */
  private static LaterKeys laterKeys(final Expression term) {
    return switch (term) {
      case Expression.InSubquery in when !in.negated() && in.comparison() == null -> new LaterKeys(in, in.operand(), in.query(), null, false);
      case Expression.BinaryOp op when op.operator() == Expression.BinaryOperator.EQUAL ->
          op.right() instanceof Expression.ScalarSubquery value && !value.array() ? new LaterKeys(op, op.left(), value.query(), null, true)
              : op.left() instanceof Expression.ScalarSubquery value && !value.array() ? new LaterKeys(op, op.right(), value.query(), null, true)
              : null;
      case Expression.Quantified any when !any.all() && any.operator() == Expression.BinaryOperator.EQUAL -> {
        final Expression array = any.array() instanceof Expression.Cast cast ? cast.operand() : any.array();
        yield array instanceof Expression.ScalarSubquery values && values.array()
            ? new LaterKeys(any, any.operand(), values.query(), any.array(), false) : null;
      }
      default -> null;
    };
  }

  /** Whether an array compares as the values of its subquery do: it has their type, or a cast to a wider type of integers, which never fails. */
  private static boolean holds(final Evaluable array, final PgType values) {
    final PgType element = ValueInput.elementType(array.typeName());
    // a cast to character varying(n) cuts a text
    return element != null && (element.isInteger() && values.isInteger() ? values.compareTo(element) <= 0
        : element == values && (element == PgType.TEXT || element.hasOwnKeys()));
  }

  /**
   * The terms whose values an index can look up once the subquery has run (fork issues #856 and #947). It reads nothing of the query
   * around it, and it does not matter whether it runs before a row asks for it.
   */
  private List<LaterKeys> lookedUpLater(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler) {
    if (parameters.isDescribing() || terms.stream().noneMatch(ReadTwice::hasSubquery))
      return List.of();
    final List<TableSource.IndexedProperties> indexes = table.indexedProperties();
    final Set<String> indexed = new HashSet<>();
    for (final TableSource.IndexedProperties index : indexes)
      indexed.addAll(index.properties());
    final List<LaterKeys> asked = new ArrayList<>();
    // the columns that a term leaves some values to: an index is read by its first ones
    final Set<String> compared = new HashSet<>();
    final Map<Expression, String> propertyOf = new IdentityHashMap<>();
    for (final Expression term : terms) {
      final LaterKeys later = laterKeys(term);
      final List<Expression> sides = later != null ? List.of(later.operand()) : switch (term) {
        case Expression.BinaryOp op when op.operator() == Expression.BinaryOperator.EQUAL -> List.of(op.left(), op.right());
        case Expression.InList in when !in.negated() -> List.of(in.operand());
        case Expression.Quantified in when !in.all() && in.operator() == Expression.BinaryOperator.EQUAL -> List.of(in.operand());
        default -> List.of();
      };
      for (final Expression side : sides) {
        final Evaluable.Slot slot = indexedColumn(table, side, compiler, indexed);
        if (slot == null)
          continue;
        final String property = table.table().columns().get(slot.index()).property();
        if (later != null) {
          final Planned<Subquery> known = planned().get(later.query());
          // not one that a recursive query runs again in each round
          final Subquery subquery = known == null || !known.read().isEmpty() ? null : known.what();
          if (subquery == null || !hasKeysOf(slot.type(), subquery.types().get(0)) || dependsOnItsTime(later.query())
              || later.array() != null && !holds(compiler.compile(later.array()), subquery.types().get(0)))
            continue;
          asked.add(later);
          propertyOf.put(term, property);
        }
        compared.add(property);
      }
    }
    asked.removeIf(in -> indexes.stream().noneMatch(index -> {
      final int at = index.properties().indexOf(propertyOf.get(in.term()));
      return at >= 0 && compared.containsAll(index.properties().subList(0, at));
    }));
    return asked;
  }

  /** {@link ReadTwice#dependsOnItsTime} of a query or of what it reads by a name: a query of a {@code WITH} around it, or a view. */
  private boolean dependsOnItsTime(final Statement query) {
    return ReadTwice.dependsOnItsTime(query) || Node.any(query, node -> {
      if (!(node instanceof TableReference.Table table))
        return false;
      final Cte cte = table.name().size() == 1 ? ctes.get(table.name().get(0).value()) : null;
      if (cte != null)
        return cte.timed();
      final Views view = viewOf(table);
      return view != null && new SelectPlanner(database, catalog.asMade(), parameters, joinMemoryCap, Map.of(), null, reads)
          .dependsOnItsTime(StatementParser.parse(view.query()));
    });
  }

  /** Whether the values of a subquery of this type can be looked up in an index on a column of the other one, see {@link #fitsKey}. */
  private static boolean hasKeysOf(final PgType column, final PgType subquery) {
    return (subquery.isInteger() || subquery.isText() || subquery.hasOwnKeys()) && fitsKey(column, new Evaluable.Constant(subquery, null));
  }

  /** Whether a read is large enough that it may cost more than a subquery that no row would have asked for (fork issue #856). */
  private static boolean readsMany(final TableSource source) {
    final long found = source.access() == TableSource.Access.SCAN ? -1 : source.lookupRows((int) IndexRange.MIN_ROWS);
    return (found >= 0 ? found : source.scannedShare() * source.rows()) >= IndexRange.MIN_ROWS;
  }

  /**
   * The lookup by the values of these subqueries, {@code null} when there is none that reads less than {@code chosen}. The values take the
   * place of the subquery, as an array, and the path is chosen again: so the rules are those of a list that the statement writes.
   */
  private TableSource lookupBySubqueries(final TableSource table, final TableSource chosen, final List<Expression> terms,
      final List<LaterKeys> asked, final Map<Statement, Planned<Subquery>> subqueries, final ExpressionCompiler compiler) {
    final List<Expression> known = new ArrayList<>(terms);
    Parameters bound = parameters;
    TableSource best = chosen;
    for (final LaterKeys in : asked) {
      // the next subquery may cost more than the rows that are left
      if (!readsMany(best))
        break;
      final List<Object> values = fewValues(best, in, subqueries.get(in.query()).what(), compiler);
      if (values == null)
        continue;
      bound = bound.and(values);
      final SourcePosition at = in.term().position();
      final Expression among = new Expression.Quantified(at, Expression.BinaryOperator.EQUAL, in.operand(), new Expression.ParameterRef(at, bound.size()),
          false);
      known.replaceAll(term -> term == in.term() ? among : term);
      best = pathOfConstants(table, known, compiler.with(bound), false, false);
    }
    return best == chosen || best.access() == TableSource.Access.SCAN ? null : best;
  }

  /** The different values of a subquery but {@code NULL}, which is run here, {@code null} when they are too many to look them up or an error. */
  private List<Object> fewValues(final TableSource instead, final LaterKeys in, final Subquery subquery, final ExpressionCompiler compiler) {
    final List<Object[]> rows = subquery.rows();
    final long scanned = instead.rows();
    // to look through more rows than the table has costs more than its scan
    if (rows.size() > scanned || in.one() && rows.size() > 1)
      return null;
    final long most = tooManyKeys(instead, scanned);
    final Set<Object> values = new HashSet<>();
    final BuildMemory memory = memoryOfKeys();
    final StatementGuard guard = StatementGuard.current();
    for (final Object[] row : rows) {
      guard.tick();
      if (row[0] != null && values.add(row[0]) && (values.size() >= most || !memory.tryCharge(row, 0)))
        return null;
    }
    final PgType column = compiler.compile(in.operand()).type();
    final PgType type = subquery.types().get(0);
    return values.stream().map(value -> {
      final Object key = asKey(column, new Evaluable.Constant(type, value)).eval(new Object[0]);
      // there is no array of character(n), and as text it equals the same values of the column
      return key instanceof PaddedText padded ? padded.text() : column == PgType.UUID ? UUID.fromString((String) key) : key;
    }).toList();
  }

  /** From how many lookups on they cost more than to read {@code scanned} records of the table by the path {@code instead}. */
  private static long tooManyKeys(final TableSource instead, final long scanned) {
    return Math.ceilDiv(scanned, instead.readByWorkers() ? LOOKED_UP_KEY_IN_PARALLEL : LOOKED_UP_KEY);
  }

  /** What the keys of one lookup may take. The share of a hash table entry in the size of a row stands for the record id a key finds. */
  private BuildMemory memoryOfKeys() {
    return new BuildMemory(joinMemoryCap, "a lookup of many keys", "the table is read instead");
  }

  /** Each key with each value after it, {@code null} when they are over the memory cap. */
  private static List<Object[]> longerKeys(final List<Object[]> keys, final List<Object> values, final BuildMemory memory) {
    final List<Object[]> longer = new ArrayList<>();
    for (final Object[] key : keys)
      for (final Object value : values) {
        final Object[] with = Arrays.copyOf(key, key.length + 1);
        with[key.length] = value;
        if (!memory.tryCharge(with, 0))
          return null;
        longer.add(with);
      }
    return longer;
  }

  /**
   * The access path by what is known before the query runs: the terms with a subquery say nothing here.
   *
   * @param oneIsEqual whether a list of one value is an equality, whose lookup takes the place of a scan without a comparison of the two
   */
  private TableSource pathOfConstants(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler,
      final boolean joined, final boolean oneIsEqual) {
    final List<TableSource> byOneColumn = new ArrayList<>();
    final Map<String, Column> columnOf = new HashMap<>();
    final Map<String, Evaluable> valueOf = new HashMap<>();
    // the equality on each property, for a sample
    final Map<String, Expression> termOf = new HashMap<>();
    final Map<String, Listed> listOf = new HashMap<>();
    for (final Expression conjunct : terms) {
      // the value of a subquery is not known before the query runs, and to compile it here would plan it once more
      if (ReadTwice.hasSubquery(conjunct))
        continue;
      final Evaluable left;
      final Evaluable right;
      if (conjunct instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.EQUAL) {
        left = compiler.compile(op.left());
        right = compiler.compile(op.right());
      } else {
        final Listed list = keyList(table, conjunct, compiler);
        if (list == null)
          continue;
        if (list.keys().size() != 1 || !oneIsEqual) {
          // of two lists for one column the shorter one
          listOf.merge(list.column().property(), list, (one, two) -> two.keys().size() < one.keys().size() ? two : one);
          continue;
        }
        // a list of one value is an equality
        left = list.slot();
        right = new Evaluable.Constant(list.slot().type(), list.keys().get(0));
      }
      TableSource candidate = accessFor(table, left, right);
      if (candidate == null)
        candidate = accessFor(table, right, left);
      if (candidate != null && candidate.access() == TableSource.Access.ID)
        return candidate;
      if (candidate != null) {
        termOf.putIfAbsent(candidate.keyColumns().get(0).property(), conjunct);
        byOneColumn.add(candidate);
      }
      final Column kept = keepKey(table, left, right, columnOf, valueOf);
      final Column keyed = kept != null ? kept : keepKey(table, right, left, columnOf, valueOf);
      if (keyed != null)
        termOf.putIfAbsent(keyed.property(), conjunct);
    }
    TableSource best = uniqueLookup(table, byOneColumn, columnOf, valueOf);
    if (best == null)
      best = partialLookup(table, terms, columnOf, valueOf, compiler);
    if (best == null) {
      best = table;
      for (final TableSource candidate : byOneColumn)
        if (best.access() == TableSource.Access.SCAN || findsFewer(candidate, best, termOf, compiler))
          best = candidate;
      best = bestLookup(table, best, columnOf, valueOf, termOf, compiler);
    }
    final TableSource lookup = ranged(table, best, terms, columnOf, valueOf, termOf, compiler);
    final TableSource chosen = lookup.access() == TableSource.Access.SCAN ? narrowed(table, terms, compiler) : lookup;
    if (listOf.isEmpty())
      return chosen;
    try {
      return bestListLookup(table, chosen, columnOf, valueOf, listOf, termOf, compiler, joined);
    } catch (final PostgreSQLEvaluationException e) {
      // the value of an equality is an error, which the statement raises only when it comes to it
      return chosen;
    }
  }

  /** The values that a term leaves to an indexed column, as the index holds them, each one once. */
  private record Listed(Evaluable.Slot slot, Column column, List<Object> keys, Expression term) {
  }

  /**
   * The values that a term leaves to an indexed column (fork issue #846): {@code a IN (5, 6)}, {@code a = ANY (ARRAY[5, 6])}, and
   * {@code a = 5 OR a = 6}. {@code null} when the term is none of them, or a value cannot be looked up or is not known yet.
   */
  private Listed keyList(final TableSource table, final Expression term, final ExpressionCompiler compiler) {
    final boolean lists = switch (term) {
      case Expression.BinaryOp op -> op.operator() == Expression.BinaryOperator.OR;
      case Expression.InList in -> !in.negated();
      case Expression.Quantified quantified -> !quantified.all() && quantified.operator() == Expression.BinaryOperator.EQUAL;
      default -> false;
    };
    // the values are computed once here, and a statement that is only described has none for its parameters
    if (!lists || parameters.isDescribing() || ReadTwice.mayChange(term) || ReadTwice.callsVolatile(term))
      return null;
    final Set<String> indexed = new HashSet<>();
    for (final TableSource.IndexedProperties index : table.indexedProperties())
      indexed.addAll(index.properties());
    try {
      final List<Object> values = new ArrayList<>();
      final Evaluable.Slot slot = listed(table, term, compiler, indexed, values);
      if (slot == null)
        return null;
      final Column column = table.table().columns().get(slot.index());
      return new Listed(slot, column, table.indexKeys(column, values), term);
    } catch (final PostgreSQLEvaluationException e) {
      // a value that is an error, such as 1 / 0: the filter raises it when PostgreSQL does
      return null;
    }
  }

  /** Adds the values that the term compares an indexed column with, and answers the column, {@code null} when it is no such term. */
  private static Evaluable.Slot listed(final TableSource table, final Expression term, final ExpressionCompiler compiler,
      final Set<String> indexed, final List<Object> values) {
    final Evaluable.Slot slot;
    final List<Evaluable> items;
    switch (term) {
    case Expression.BinaryOp op when op.operator() == Expression.BinaryOperator.OR -> {
      final Evaluable.Slot left = listed(table, op.left(), compiler, indexed, values);
      return left != null && left.equals(listed(table, op.right(), compiler, indexed, values)) ? left : null;
    }
    case Expression.BinaryOp op when op.operator() == Expression.BinaryOperator.EQUAL -> {
      final Evaluable.Slot left = indexedColumn(table, op.left(), compiler, indexed);
      slot = left != null ? left : indexedColumn(table, op.right(), compiler, indexed);
      items = slot == null ? null : List.of(compiler.compile(left != null ? op.right() : op.left()));
    }
    case Expression.InList in when !in.negated() -> {
      slot = indexedColumn(table, in.operand(), compiler, indexed);
      items = slot == null ? null : in.values().stream().map(compiler::compile).toList();
    }
    case Expression.Quantified in when !in.all() && in.operator() == Expression.BinaryOperator.EQUAL -> {
      slot = indexedColumn(table, in.operand(), compiler, indexed);
      items = slot == null ? null : compiler.constantElements(in.array(), slot.type());
    }
    default -> {
      return null;
    }
    }
    if (items == null)
      return null;
    for (final Evaluable item : items) {
      final Object value = item.isConstant() ? item.eval(new Object[0]) : null;
      // a NULL equals no value
      if (!item.isConstant() || value != null && !fitsKey(slot.type(), item))
        return null;
      values.add(value == null ? null : asKey(slot.type(), item).eval(new Object[0]));
    }
    return slot;
  }

  private static Evaluable.Slot indexedColumn(final TableSource table, final Expression expression, final ExpressionCompiler compiler,
      final Set<String> indexed) {
    // a collation that is taken changes nothing of the values (fork issue #924)
    final Expression named = expression instanceof Expression.UnaryOp unary && unary.operator().isCollation() ? unary.operand() : expression;
    if (!(named instanceof Expression.ColumnRef) || !(compiler.compile(named) instanceof Evaluable.Slot slot)
        || slot.index() >= table.table().columns().size())
      return null;
    final Column column = table.table().columns().get(slot.index());
    return column.kind() == Column.Kind.PROPERTY && column.property() != null
        && (indexed.contains(column.property()) || table.hasIndexOn(column)) ? slot : null;
  }

  /**
   * The lookup of several keys in an index that starts with columns of the lists and of the equalities (fork issue #846), when it reads
   * less than {@code other} does, and not more of the table than a range may ({@link IndexRange#MAX_SHARE}). Each key has its price, so a list of many keys
   * is left to the scan. In a join it has to
   * find few rows: the join planner reads a table through its join key only when the table is not read by a lookup.
   */
  private TableSource bestListLookup(final TableSource table, final TableSource other, final Map<String, Column> columnOf,
      final Map<String, Evaluable> valueOf, final Map<String, Listed> listOf, final Map<String, Expression> termOf,
      final ExpressionCompiler compiler, final boolean joined) {
    if (other.isUniqueLookup())
      return other;
    listOf.forEach((property, list) -> termOf.putIfAbsent(property, list.term()));
    final long rows = table.rows();
    final long most = (long) (rows * IndexRange.MAX_SHARE);
    TableSource best = other;
    long least = joined ? Math.min(most, MOST_COMPARED_ROWS) + 1 : most + 1;
    final boolean scans = other.access() == TableSource.Access.SCAN;
    final long scanned = scans ? (long) Math.ceil(other.scannedShare() * rows) : rows;
    least = Math.min(least, scans ? scanned : rowsFound(other, least, termOf, compiler));
    final long tooMany = tooManyKeys(other, scanned);
    for (final TableSource.IndexedProperties index : table.indexedProperties()) {
      final List<Column> columns = new ArrayList<>();
      List<Object[]> keys = List.<Object[]>of(new Object[0]);
      final BuildMemory memory = memoryOfKeys();
      boolean listed = false;
      for (final String property : index.properties()) {
        final Listed list = columnOf.containsKey(property) ? null : listOf.get(property);
        if (list == null && !columnOf.containsKey(property))
          break;
        final Column column = list != null ? list.column() : columnOf.get(property);
        final List<Object> values = list != null ? list.keys()
            : table.indexKeys(column, Collections.singletonList(valueOf.get(property).eval(new Object[0])));
        // too many lookups: those by the columns before this one may be few
        final long lookups = (long) keys.size() * values.size();
        if (lookups >= least || lookups >= tooMany)
          break;
        final List<Object[]> longer = longerKeys(keys, values, memory);
        if (longer == null)
          break;
        columns.add(column);
        listed |= list != null;
        keys = longer;
      }
      if (!listed)
        continue;
      final TableSource candidate = table.withKeys(columns, keys);
      // a key of a unique index has one row at most, so nothing is counted
      final long found = index.unique() && columns.size() == index.properties().size() ? keys.size()
          : Math.max(keys.size(), rowsFound(candidate, least, termOf, compiler));
      if (found < least) {
        best = candidate;
        least = found;
      }
    }
    return best;
  }

  /**
   * The rows that a lookup finds: counted in the index, and estimated by a sample of the table when they are many. {@code enough} or more
   * when there are as many as that, or when nothing tells.
   */
  private long rowsFound(final TableSource lookup, final long enough, final Map<String, Expression> termOf,
      final ExpressionCompiler compiler) {
    // a sample reads all records of its pages, so to count some thousand entries costs less
    // the sample is of the keys alone, so the entries of a lookup with a range are all counted in the index
    final int counted = (int) Math.min(enough, lookup.hasKeyRange() ? Integer.MAX_VALUE : TableSource.CHOICE_SAMPLED_FROM);
    final long found = lookup.lookupRows(counted);
    if (found >= 0 && (found < counted || counted == enough))
      return found;
    final double share = found < 0 ? -1 : sampledShare(lookup, termOf, compiler);
    return share < 0 ? enough : Math.max(found, (long) (share * lookup.rows()));
  }

  /**
   * The scan that reads the part of the table that the comparisons of one indexed column leave, when that part is small (fork issue
   * #686): {@code d >= DATE '1995-09-01' AND d < DATE '1995-10-01'}, also written as {@code BETWEEN}. Of several columns the one that
   * leaves the least is read. The table itself when no column helps.
   */
  private static TableSource narrowed(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler) {
    final Map<String, IndexRange> rangeOf = ranges(table, terms, compiler, table::rangeOf);
    if (rangeOf.isEmpty() || table.rows() < IndexRange.MIN_ROWS)
      return table;
    IndexRange best = null;
    double least = IndexRange.MAX_SHARE;
    for (final IndexRange range : rangeOf.values()) {
      final double share = table.share(range);
      if (share <= least) {
        best = range;
        least = share;
      }
    }
    return best == null ? table : table.withRange(best);
  }

  /**
   * The lookup {@code chosen}, or one that reads a part of its rows: an index that starts with its columns, and others that have an
   * equality, has a column next that the terms leave a range of values, {@code a = 1 AND b >= 5 AND b < 9} on an index on
   * {@code (a, b, c)}. The entries of that range are some of those of the equalities, so it is never more to read. Of several the one
   * that finds the fewest rows is taken.
   */
  private TableSource ranged(final TableSource table, final TableSource chosen, final List<Expression> terms,
      final Map<String, Column> columnOf, final Map<String, Evaluable> valueOf, final Map<String, Expression> termOf,
      final ExpressionCompiler compiler) {
    if (chosen.access() != TableSource.Access.INDEX || chosen.isUniqueLookup())
      return chosen;
    final Map<String, IndexRange> rangeOf = ranges(table, terms, compiler, table::allOf);
    if (rangeOf.isEmpty())
      return chosen;
    final Set<String> keyed = chosen.keyColumns().stream().map(Column::property).collect(Collectors.toSet());
    TableSource best = chosen;
    // of two indexes that start with the same columns only one lookup is counted
    final Set<List<String>> starts = new HashSet<>();
    for (final TableSource.IndexedProperties index : table.indexedProperties()) {
      final List<String> properties = index.properties();
      int leading = 0;
      while (leading < properties.size() && columnOf.containsKey(properties.get(leading)))
        leading++;
      if (leading == 0 || leading == properties.size() || !properties.subList(0, leading).containsAll(keyed))
        continue;
      final String next = properties.get(leading);
      final IndexRange range = rangeOf.values().stream().filter(of -> of.column().property().equals(next)).findFirst().orElse(null);
      if (range == null || !starts.add(properties.subList(0, leading + 1)))
        continue;
      final TableSource candidate = lookupBy(table, properties.subList(0, leading), columnOf, valueOf).withKeyRange(range);
      if (best == chosen || findsFewer(candidate, best, termOf, compiler))
        best = candidate;
    }
    return best;
  }

  /** The ranges that the comparisons leave to the columns that {@code whole} gives the range of all values for. */
  private static Map<String, IndexRange> ranges(final TableSource table, final List<Expression> terms, final ExpressionCompiler compiler,
      final Function<Column, IndexRange> whole) {
    final Map<String, IndexRange> rangeOf = new LinkedHashMap<>();
    for (final Expression term : terms)
      if (term instanceof Expression.BinaryOp op) {
        final Expression.BinaryOperator flipped = switch (op.operator()) {
          case LESS -> Expression.BinaryOperator.GREATER;
          case LESS_OR_EQUAL -> Expression.BinaryOperator.GREATER_OR_EQUAL;
          case GREATER -> Expression.BinaryOperator.LESS;
          case GREATER_OR_EQUAL -> Expression.BinaryOperator.LESS_OR_EQUAL;
          default -> null;
        };
        if (flipped == null)
          continue;
        bound(table, op.left(), op.operator(), op.right(), compiler, rangeOf, whole);
        bound(table, op.right(), flipped, op.left(), compiler, rangeOf, whole);
      } else if (term instanceof Expression.Between between && !between.negated()) {
        bound(table, between.operand(), Expression.BinaryOperator.GREATER_OR_EQUAL, between.low(), compiler, rangeOf, whole);
        bound(table, between.operand(), Expression.BinaryOperator.LESS_OR_EQUAL, between.high(), compiler, rangeOf, whole);
      }
    rangeOf.values().removeIf(IndexRange::isAll);
    return rangeOf;
  }

  /**
   * Narrows the range of the column by {@code column operator value}, when the column has one and the value is a constant. The value is
   * compiled only for such a column, and not when it has a subquery, whose value is not known yet.
   */
  private static void bound(final TableSource table, final Expression columnSide, final Expression.BinaryOperator operator,
      final Expression valueSide, final ExpressionCompiler compiler, final Map<String, IndexRange> rangeOf,
      final Function<Column, IndexRange> whole) {
    if (!(columnSide instanceof Expression.ColumnRef) || ReadTwice.hasSubquery(valueSide) || !(compiler.compile(columnSide) instanceof Evaluable.Slot slot)
        || slot.index() >= table.table().columns().size())
      return;
    final Column column = table.table().columns().get(slot.index());
    final IndexRange before = rangeOf.containsKey(column.name()) ? rangeOf.get(column.name()) : whole.apply(column);
    if (before == null)
      return;
    final Evaluable value = compiler.compile(valueSide);
    if (value.isConstant())
      rangeOf.put(column.name(), before.narrow(operator, fitsKey(slot.type(), value) ? asKey(slot.type(), value)
          : ExpressionCompiler.untypedAs(value, slot.type())));
  }

  /**
   * Keeps the value of {@code column = value} under the property of the column, the first one of each, when an index can hold it.
   *
   * @return the column, {@code null} when this is no such equality
   */
  private static Column keepKey(final TableSource table, final Evaluable columnSide, final Evaluable keySide,
      final Map<String, Column> columnOf, final Map<String, Evaluable> valueOf) {
    if (!(columnSide instanceof Evaluable.Slot slot) || !keySide.isConstant() || !fitsKey(slot.type(), keySide))
      return null;
    final Column column = table.table().columns().get(slot.index());
    if (column.kind() != Column.Kind.PROPERTY || column.property() == null)
      return null;
    if (columnOf.putIfAbsent(column.property(), column) == null)
      valueOf.put(column.property(), asKey(slot.type(), keySide));
    return column;
  }

  /**
   * The lookup by all columns of a unique index, {@code null} when the equalities give none. It finds one row at most, so it is taken
   * before the entries of any other index are counted (fork issue #976).
   */
  private static TableSource uniqueLookup(final TableSource table, final List<TableSource> byOneColumn, final Map<String, Column> columnOf,
      final Map<String, Evaluable> valueOf) {
    for (final TableSource candidate : byOneColumn)
      if (candidate.isUniqueLookup())
        return candidate;
    if (!columnOf.isEmpty())
      for (final TableSource.IndexedProperties index : table.indexedProperties())
        if (index.unique() && columnOf.keySet().containsAll(index.properties()))
          return lookupBy(table, index.properties(), columnOf, valueOf);
    return null;
  }

  /**
   * The lookup by all columns of a unique index with a condition (fork issue #978), {@code null} when there is none. The
   * {@code WHERE} has to prove the condition: each term of the condition's {@code AND} is written in it too, over columns of this
   * table. A parameter proves nothing, and nothing else is derived, which PostgreSQL does for more.
   */
  private static TableSource partialLookup(final TableSource table, final List<Expression> terms, final Map<String, Column> columnOf,
      final Map<String, Evaluable> valueOf, final ExpressionCompiler compiler) {
    if (columnOf.isEmpty())
      return null;
    Set<String> written = null;
    for (final TableSource.PartialKey key : table.partialKeys()) {
      if (!columnOf.keySet().containsAll(key.properties()))
        continue;
      if (written == null)
        written = terms.stream().filter(term -> !ReadTwice.hasSubquery(term) && readsOnly(table, term, compiler))
            .map(AstPrinter::bare).collect(Collectors.toSet());
      if (written.containsAll(WritePlanner.conditionConjuncts(key.condition())))
        return table.withPartialLookup(key.properties().stream().map(columnOf::get).toList(),
            keyOf(key.properties(), valueOf), key.condition());
    }
    return null;
  }

  /** Whether every column that the term names is one of this table, and not of a query around it. */
  private static boolean readsOnly(final TableSource table, final Expression term, final ExpressionCompiler compiler) {
    return !Node.any(term, node -> node instanceof Expression.ColumnRef reference
        && !(compiler.compile(reference) instanceof Evaluable.Slot slot && slot.index() < table.table().columns().size()));
  }

  /**
   * The best lookup by an index that starts with columns of the equalities (fork issue #683): {@code a = 1 AND b = 2} reads an index on
   * {@code (a, b)} by both, and {@code a = 1} reads it by the first when no index on {@code a} alone is there. {@code best} is the
   * lookup by one column, or the scan. A lookup by more columns is taken unless the other one finds fewer rows, and a lookup by as many
   * or less when it finds fewer (fork issue #782). Of a unique index some columns are missing here, see {@link #uniqueLookup}.
   */
  private TableSource bestLookup(final TableSource table, final TableSource best, final Map<String, Column> columnOf,
      final Map<String, Evaluable> valueOf, final Map<String, Expression> termOf, final ExpressionCompiler compiler) {
    if (columnOf.isEmpty())
      return best;
    // the lists of columns that a lookup can use, each one the start of an index
    final Set<List<String>> starts = new HashSet<>();
    for (final TableSource.IndexedProperties index : table.indexedProperties()) {
      int leading = 0;
      while (leading < index.properties().size() && columnOf.containsKey(index.properties().get(leading)))
        leading++;
      if (leading > 0)
        starts.add(index.properties().subList(0, leading));
    }
    TableSource chosen = best;
    Set<String> chosenBy = best.access() == TableSource.Access.INDEX ? Set.of(best.keyColumns().get(0).property()) : Set.of();
    final List<List<String>> lists = new ArrayList<>(starts);
    lists.sort(Comparator.comparingInt((List<String> list) -> -list.size()).thenComparing(Object::toString));
    for (final List<String> columns : lists) {
      final Set<String> by = Set.copyOf(columns);
      if (chosenBy.containsAll(by))
        continue;
      final TableSource candidate = lookupBy(table, columns, columnOf, valueOf);
      if (by.containsAll(chosenBy) || (by.size() > chosenBy.size() ? !findsFewer(chosen, candidate, termOf, compiler)
          : findsFewer(candidate, chosen, termOf, compiler))) {
        chosen = candidate;
        chosenBy = by;
      }
    }
    return chosen;
  }

  /** The lookup by these properties, which have a value each. */
  private static TableSource lookupBy(final TableSource table, final List<String> properties, final Map<String, Column> columnOf,
      final Map<String, Evaluable> valueOf) {
    return table.withIndexPrefixLookup(properties.stream().map(columnOf::get).toList(), keyOf(properties, valueOf));
  }

  /** The values of these properties as an array, which is the key of a lookup by several columns. */
  private static Evaluable keyOf(final List<String> properties, final Map<String, Evaluable> valueOf) {
    final Evaluable[] values = properties.stream().map(valueOf::get).toArray(Evaluable[]::new);
    return new Evaluable.Node(values[0].type(), row -> {
      final Object[] keys = new Object[values.length];
      for (int i = 0; i < keys.length; i++)
        keys[i] = values[i].eval(row);
      return keys;
    }, values);
  }

  /**
   * Whether the first of two lookups of one table finds fewer rows: they are counted in the indexes, up to a limit, and when both
   * reach it a sample of the table decides, unless the table is small.
   *
   * @param termOf the equality on each property
   */
  private boolean findsFewer(final TableSource lookup, final TableSource other, final Map<String, Expression> termOf,
      final ExpressionCompiler compiler) {
    if (lookup.isUniqueLookup() || other.isUniqueLookup())
      return !other.isUniqueLookup();
    // a few entries of both first: mostly one of them has no more
    for (int limit = 10; limit <= MOST_COMPARED_ROWS; limit *= 10) {
      final long rows = lookup.lookupRows(limit);
      final long others = other.lookupRows(limit);
      if (rows < limit || others < limit)
        return rows >= 0 && rows < others;
    }
    if (lookup.rows() < TableSource.CHOICE_SAMPLED_FROM)
      return false;
    final double share = sampledShare(lookup, termOf, compiler);
    return share >= 0 && share < sampledShare(other, termOf, compiler);
  }

  /** The share of the table that a lookup finds, by a sample that is taken once in a statement. Below 0 when it cannot be told. */
  private double sampledShare(final TableSource lookup, final Map<String, Expression> termOf, final ExpressionCompiler compiler) {
    final List<Expression> terms = lookup.keyColumns().stream().map(column -> termOf.get(column.property())).toList();
    final JoinPlanner.Sampled key = new JoinPlanner.Sampled(lookup.table().name(), lookup.only(), Set.copyOf(terms));
    final Double known = reads.lookupShares.get(key);
    if (known != null)
      return known;
    final BitSet columns = new BitSet();
    for (final Column column : lookup.keyColumns())
      columns.set(lookup.table().columns().indexOf(column));
    final double share = lookup.withScanFilter(
        Evaluable.All.of(terms.stream().map(term -> compiler.compileFilter(term, "WHERE")).toList()), columns).sampledShare();
    if (share >= 0)
      reads.lookupShares.put(key, share);
    return share;
  }

  /** The table read through {@code column = key}, or {@code null} when that is not an access path. */
  private static TableSource accessFor(final TableSource table, final Evaluable columnSide, final Evaluable keySide) {
    if (!(columnSide instanceof Evaluable.Slot slot) || !keySide.isConstant())
      return null;
    final Column column = table.table().columns().get(slot.index());
    final PgType columnType = slot.type();
    if (!fitsKey(columnType, keySide))
      return null;
    if (column.kind() == Column.Kind.IDENTITY && columnType.isString())
      return table.withIdLookup(column, keySide);
    if (table.hasIndexOn(column))
      return table.withIndexLookup(column, asKey(columnType, keySide));
    return null;
  }

  /** Whether a constant can be looked up in an index on a column of this type: the two compare as the index compares its keys. */
  private static boolean fitsKey(final PgType columnType, final Evaluable keySide) {
    final PgType keyType = keySide.type();
    final boolean unknownText = keyType == PgType.UNKNOWN && keySide.eval(new Object[0]) instanceof String;
    return (columnType.isInteger() && (keyType.isInteger() || unknownText)) || (columnType.isString() && (keyType.isString() || unknownText))
        || columnType == PgType.ENUM && (keyType == PgType.ENUM || unknownText)
        || columnType.hasOwnKeys() && (keyType == columnType || unknownText || isWidened(keyType, columnType))
        || columnType == PgType.BPCHAR && (keyType.isText() || unknownText) || keyType == PgType.BPCHAR && PgType.sameTextKeys(columnType, keyType);
  }

  /** Whether a comparison of the two takes a value of the first type as one of the second: midnight of a day, a time of the session. */
  private static boolean isWidened(final PgType type, final PgType column) {
    return type == PgType.DATE && column.isDateTime() || type == PgType.TIMESTAMP && column == PgType.TIMESTAMPTZ;
  }

  /**
   * The constant as the index holds the values of the column: beside a {@code character(n)} a constant is one too, without the
   * spaces at its end, unless it is a {@code text}, which is compared as it is (fork issue #872). A number in quotes is a number.
   */
  private static Evaluable asKey(final PgType columnType, final Evaluable constant) {
    return columnType == PgType.BPCHAR && constant.type() != PgType.TEXT || columnType.hasOwnKeys()
        || columnType.isInteger() && constant.type() == PgType.UNKNOWN
        ? ExpressionCompiler.constantAs(constant, columnType) : constant;
  }

  // ---- grouping ----

  /** Whether the expression is a column, a constant, or a parameter, which Django binds for its 1 with server-side binding. */
  private static boolean isPlain(final Expression expression) {
    return switch (expression) {
      case Expression.ColumnRef column -> true;
      case Expression.IntegerLiteral literal -> true;
      case Expression.DecimalLiteral literal -> true;
      case Expression.StringLiteral literal -> true;
      case Expression.BooleanLiteral literal -> true;
      case Expression.NullLiteral literal -> true;
      case Expression.ParameterRef parameter -> true;
      default -> false;
    };
  }

  /**
   * Whether a node of the select list or ORDER BY of a semi join reads, or may read, more than the {@code FROM} of its subquery: a
   * subquery, a name qualified with no item of that {@code FROM}, or an unqualified name that is a column or a relation of a query
   * around, or names a whole row.
   */
  private static boolean readsMoreThanFrom(final Record node, final List<TableReference> from, final ExpressionCompiler outer) {
    return switch (node) {
      case Statement statement -> true;
      case SelectItem.Star star -> !star.qualifier().isEmpty() && !names(from, star.qualifier().get(star.qualifier().size() - 1));
      case Expression.ColumnRef reference -> reference.qualifier().isEmpty()
          ? names(from, reference.column()) || outer.shows(reference.column()) || outer.showsRelation(reference.column())
          : !names(from, reference.qualifier().get(reference.qualifier().size() - 1));
      default -> false;
    };
  }

  /** Whether an item of {@code FROM} has this name. */
  private static boolean names(final List<TableReference> from, final Name relation) {
    for (final TableReference reference : from) {
      final Name name = switch (reference) {
        case TableReference.Table table -> table.alias() != null ? table.alias() : table.name().get(table.name().size() - 1);
        case TableReference.Subquery subquery -> subquery.alias();
        case TableReference.Function function -> function.alias() != null ? function.alias() : function.call().name().get(
            function.call().name().size() - 1);
        case TableReference.Join join -> null;
      };
      if (name != null && name.value().equalsIgnoreCase(relation.value())
          || reference instanceof TableReference.Join join && names(List.of(join.left(), join.right()), relation))
        return true;
    }
    return false;
  }

  /** Whether an item of a select list is a constant that is written there. */
  private static boolean isConstant(final SelectItem item) {
    return item instanceof SelectItem.Projection projection && isPlain(projection.expression())
        && !(projection.expression() instanceof Expression.ColumnRef) && !(projection.expression() instanceof Expression.ParameterRef);
  }

  private static boolean callsSetReturning(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && TableFunction.isSetReturning(call))
      return true;
    return ExpressionCompiler.children(expression).stream().anyMatch(SelectPlanner::callsSetReturning);
  }

  private static boolean hasAggregate(final SelectStatement select) {
    for (final SelectItem item : select.items())
      if (item instanceof SelectItem.Projection projection && ExpressionCompiler.containsAggregate(projection.expression()))
        return true;
    for (final SortItem item : select.orderBy())
      if (ExpressionCompiler.containsAggregate(item.expression()))
        return true;
    // also in a window that no call uses
    return Stream.concat(select.distinctOn().stream(), select.windows().stream().flatMap(window -> keysOf(window).stream()))
        .anyMatch(ExpressionCompiler::containsAggregate);
  }

  /**
   * The {@code GROUP BY} expressions. A position stands for the select list item it names, and so does a name that no column of
   * {@code FROM} has and an output column has ({@code findTargetlistEntrySQL92} of PostgreSQL: here a column of {@code FROM} wins).
   */
  private static List<Expression> groupExpressions(final SelectStatement select, final ExpressionCompiler input,
      final SameExpressions same) {
    final List<Expression> out = new ArrayList<>();
    for (final Expression expression : select.groupBy())
      out.add(groupKey(select, input, same, expression));
    return out;
  }

  private static Expression groupKey(final SelectStatement select, final ExpressionCompiler input, final SameExpressions same,
      final Expression expression) {
    if (expression instanceof Expression.IntegerLiteral position) {
      final int index = position.value().bitLength() > 31 ? 0 : position.value().intValue();
      // a position counts output columns, and a * is as many as it stands for: one at or after a * is not guessed
      for (int i = 0; i < select.items().size() && i < index; i++)
        if (select.items().get(i) instanceof SelectItem.Star)
          throw new PostgreSQLFeatureNotSupportedException("GROUP BY a position at or after a * item is not supported");
      if (index < 1 || index > select.items().size())
        throw PostgreSQLReferenceException.invalidReference("GROUP BY position " + position.value() + " is not in select list");
      return ((SelectItem.Projection) select.items().get(index - 1)).expression();
    }
    if (expression instanceof Expression.ColumnRef reference && reference.qualifier().isEmpty() && !input.showsHere(reference.column()))
      return outputNamed(select, same, reference);
    return expression;
  }

  /** The keys of a {@code GROUP BY}, and for {@code ROLLUP}, {@code CUBE} and {@code GROUPING SETS} the keys of each set. */
  private record GroupBy(List<Expression> keys, int[][] sets) {
    /** The output name that the {@code GROUP BY} gave the key, or {@code null}. */
    String originOf(final int key) {
      return keys instanceof KeyList list ? list.origins.get(key) : null;
    }
  }

  /**
   * The keys of the grouping sets of a query, each with the output name that the {@code GROUP BY} gave it, or {@code null} for a key
   * that was written out. Two names of output columns that hold the same expression are two keys, as in PostgreSQL, where a
   * {@code GROUP BY} item that names an output column is that column: {@code GROUP BY a1, ROLLUP (a2)} of {@code g AS a1, g AS a2}
   * has {@code a2} null in the rows of the rollup that leave it out, and {@code a1} not.
   */
  private static final class KeyList extends ArrayList<Expression> {
    private static final long serialVersionUID = 1L;
    private final List<String> origins = new ArrayList<>();
  }

  /** The key that the {@code GROUP BY} gave the output name, else -1. */
  private static int keyNamed(final GroupBy groupBy, final String name) {
    for (int key = 0; key < groupBy.keys().size(); key++)
      if (name.equals(groupBy.originOf(key)))
        return key;
    return -1;
  }

  /** The most grouping sets one query has (PostgreSQL: {@code MAX_GROUPING_SETS}). */
  private static final int MAX_GROUPING_SETS = 4096;

  private static boolean isGroupingMarker(final Expression expression) {
    if (!(expression instanceof Expression.FunctionCall call) || call.name().size() != 1)
      return false;
    return switch (call.name().get(0).value()) {
      case "$rollup", "$cube", "$sets" -> true;
      default -> false;
    };
  }

  /**
   * The {@code GROUP BY} list with the grouping sets expanded as {@code expandGroupingSets} of PostgreSQL does: the sets of the items
   * are multiplied, a set keeps the order of its keys, and a set that is written twice is two sets (it gives its rows twice).
   */
  private static GroupBy groupBy(final SelectStatement select, final ExpressionCompiler input, final SameExpressions same) {
    if (select.groupBy().stream().noneMatch(SelectPlanner::isGroupingMarker))
      return new GroupBy(groupExpressions(select, input, same), null);
    final KeyList keys = new KeyList();
    List<List<Integer>> product = List.of(List.of());
    for (final Expression item : select.groupBy()) {
      final List<List<Integer>> sets = setsOf(item, select, input, same, keys);
      final List<List<Integer>> next = new ArrayList<>();
      for (final List<Integer> left : product)
        for (final List<Integer> right : sets) {
          final List<Integer> merged = new ArrayList<>(left);
          for (final Integer key : right)
            if (!merged.contains(key))
              merged.add(key);
          next.add(merged);
          if (next.size() > MAX_GROUPING_SETS)
            throw new PostgreSQLEvaluationException("54001", "too many grouping sets present (maximum " + MAX_GROUPING_SETS + ")");
        }
      product = next;
    }
    final int[][] sets = new int[product.size()][];
    for (int s = 0; s < sets.length; s++)
      sets[s] = product.get(s).stream().mapToInt(Integer::intValue).toArray();
    return new GroupBy(keys, sets);
  }

  private static List<List<Integer>> setsOf(final Expression item, final SelectStatement select, final ExpressionCompiler input,
      final SameExpressions same, final KeyList keys) {
    if (item instanceof Expression.FunctionCall call && call.name().size() == 1) {
      final String name = call.name().get(0).value();
      switch (name) {
      case "$rollup" -> {
        final List<List<Integer>> elements = elementsOf(call.args(), select, input, same, keys);
        final List<List<Integer>> out = new ArrayList<>();
        for (int n = elements.size(); n >= 0; n--)
          out.add(concat(elements.subList(0, n)));
        return out;
      }
      case "$cube" -> {
        final List<List<Integer>> elements = elementsOf(call.args(), select, input, same, keys);
        if (elements.size() > 12)
          throw new PostgreSQLEvaluationException("54011", "CUBE is limited to 12 elements");
        final List<List<Integer>> out = new ArrayList<>();
        for (int mask = (1 << elements.size()) - 1; mask >= 0; mask--) {
          final List<List<Integer>> chosen = new ArrayList<>();
          for (int i = 0; i < elements.size(); i++)
            if ((mask & (1 << (elements.size() - 1 - i))) != 0)
              chosen.add(elements.get(i));
          out.add(concat(chosen));
        }
        return out;
      }
      case "$sets" -> {
        final List<List<Integer>> out = new ArrayList<>();
        for (final Expression each : call.args())
          out.addAll(setsOf(each, select, input, same, keys));
        return out;
      }
      case "$row" -> {
        return List.of(concat(elementsOf(call.args(), select, input, same, keys)));
      }
      default -> {
      }
      }
    }
    return List.of(List.of(keyIndex(select, input, same, keys, item)));
  }

  /** The keys of each element of a {@code ROLLUP} or {@code CUBE}: a composite {@code (a, b)} is one element of two keys. */
  private static List<List<Integer>> elementsOf(final List<Expression> args, final SelectStatement select,
      final ExpressionCompiler input, final SameExpressions same, final KeyList keys) {
    final List<List<Integer>> out = new ArrayList<>();
    for (final Expression arg : args) {
      if (arg instanceof Expression.FunctionCall call && call.name().size() == 1 && "$row".equals(call.name().get(0).value()))
        out.add(concat(elementsOf(call.args(), select, input, same, keys)));
      else
        out.add(List.of(keyIndex(select, input, same, keys, arg)));
    }
    return out;
  }

  private static List<Integer> concat(final List<List<Integer>> lists) {
    final List<Integer> out = new ArrayList<>();
    for (final List<Integer> list : lists)
      for (final Integer key : list)
        if (!out.contains(key))
          out.add(key);
    return out;
  }

  private static int keyIndex(final SelectStatement select, final ExpressionCompiler input, final SameExpressions same,
      final KeyList keys, final Expression expression) {
    final Expression key = groupKey(select, input, same, expression);
    final String origin = expression instanceof Expression.ColumnRef reference && reference.qualifier().isEmpty()
        && !input.showsHere(reference.column()) && !key.equals(reference) ? reference.column().value() : null;
    for (int known = 0; known < keys.size(); known++)
      if (same.same(keys.get(known), key) && Objects.equals(keys.origins.get(known), origin))
        return known;
    keys.add(key);
    keys.origins.add(origin);
    return keys.size() - 1;
  }

  /** The expression of the output column that a name of {@code GROUP BY} is, the name itself when there is none. */
  private static Expression outputNamed(final SelectStatement select, final SameExpressions same,
      final Expression.ColumnRef reference) {
    final String name = reference.column().value();
    Expression found = null;
    for (final SelectItem item : select.items())
      if (item instanceof SelectItem.Projection projection && name.equals(
          projection.alias() != null ? projection.alias().value() : outputName(projection.expression()))) {
        if (found != null && !same.same(found, projection.expression()))
          throw new PostgreSQLEvaluationException("42702", "GROUP BY \"" + name + "\" is ambiguous");
        found = projection.expression();
      }
    return found == null ? reference : found;
  }

  /**
   * The columns of the input row that the {@code GROUP BY} keys determine: every column of a table whose primary key is among
   * them ({@code check_functional_grouping} of PostgreSQL). Only a table has a primary key, not a view of
   * {@code information_schema}, a derived table, or a {@code WITH} query, and a unique key does not count.
   */
  private BitSet determinedByPrimaryKey(final List<TableReference> from, final List<RelationSource.Field> fields,
      final List<Evaluable> keys) {
    final BitSet grouped = new BitSet();
    for (final Evaluable key : keys)
      if (key instanceof Evaluable.Slot slot)
        grouped.set(slot.index());

    final BitSet determined = new BitSet();
    final Deque<TableReference> pending = new ArrayDeque<>(from);
    while (!pending.isEmpty()) {
      final TableReference next = pending.pop();
      if (next instanceof TableReference.Join join) {
        pending.push(join.left());
        pending.push(join.right());
      }
      if (!(next instanceof TableReference.Table reference)
          || reference.name().size() == 1 && ctes.containsKey(reference.name().get(0).value())
          || InformationSchema.resolve(reference, catalog, database) != null)
        continue;
      final Table table = planTable(reference).table();
      if (table.primaryKey() == null)
        continue;
      final String relation = reference.alias() != null ? reference.alias().value() : table.name();
      final BitSet columns = new BitSet();
      int keyColumns = 0;
      for (int i = 0; i < fields.size(); i++)
        if (fields.get(i).relation().equals(relation)) {
          columns.set(i);
          if (grouped.get(i) && table.primaryKey().columns().contains(fields.get(i).name()))
            keyColumns++;
          // the record id under its other name, rid beside id (fork issue #1097), is the primary key as well
          else if (grouped.get(i) && isRecordIdKey(table, fields.get(i).name()))
            keyColumns = table.primaryKey().columns().size();
        }
      if (keyColumns >= table.primaryKey().columns().size())
        determined.or(columns);
    }
    return determined;
  }

  /** Whether the column is another name of the record id that is the primary key of the table. */
  private static boolean isRecordIdKey(final Table table, final String column) {
    final Column identity = table.identityColumn();
    final Column other = table.findColumn(new Identifier(column, true));
    return identity != null && other != null && other.kind() == Column.Kind.IDENTITY
        && table.primaryKey().columns().equals(List.of(identity.name()));
  }

  /**
   * The scope of the expressions of a grouping query. An expression equal to a {@code GROUP BY} expression reads that key from
   * the group row, so does another name of a column that is a key, an aggregate call is computed per group and read from the
   * group row, a column of a table whose primary key is grouped is read from the group row too, and any other column reference is
   * the error PostgreSQL gives: {@code 42803}.
   */
  private static final class GroupingScope implements ExpressionCompiler.Scope {
    private final List<Expression>                groupAsts;
    private final SameExpressions                 same;
    private final Reads                           reads;
    /** The first column that is not grouped: PostgreSQL reports it when every name of the query is resolved. */
    private       PostgreSQLEvaluationException   notGrouped;
    /** An argument of GROUPING that is no key, reported then too, and before a column. */
    private       PostgreSQLEvaluationException   notGroupingArgument;
    private final List<Evaluable>                 groupEvaluables;
    private final ExpressionCompiler              inputCompiler;
    private final ExpressionCompiler              localCompiler;
    private final Supplier<BitSet>                determinedColumns;
    private final SubqueryPlanner                 subqueries;
    private final List<SelectPlan.AggregateSpec>  specs = new ArrayList<>();
    private final List<Expression.FunctionCall>   calls = new ArrayList<>();
    /** The determined columns that the statement reads, in the order a group row holds them after the aggregates. */
    private final List<Evaluable.Slot>            determined = new ArrayList<>();
    private       BitSet                          determinable;
    /** The keys of each grouping set, or {@code null} for a plain {@code GROUP BY}. */
    private final int[][]                         sets;
    /** How often a column or a key was read, to tell a term of {@code HAVING} that reads none. */
    int columnsRead;

    /** The key that an output column named by the {@code GROUP BY} reads, while that column is compiled; else -1. */
    private       int                             preferred = -1;

    GroupingScope(final List<Expression> groupAsts, final List<Evaluable> groupEvaluables, final ExpressionCompiler inputCompiler,
        final ExpressionCompiler localCompiler, final Supplier<BitSet> determinedColumns, final SubqueryPlanner subqueries,
        final int[][] sets, final SameExpressions same, final Reads reads) {
      this.reads = reads;
      this.same = same;
      this.sets = sets;
      this.groupAsts = groupAsts;
      this.groupEvaluables = groupEvaluables;
      this.inputCompiler = inputCompiler;
      this.localCompiler = localCompiler;
      this.determinedColumns = determinedColumns;
      this.subqueries = subqueries;
    }

    @Override
    public SubqueryPlanner subqueries() {
      return subqueries;
    }

    void refuseNotGrouped() {
      if (notGroupingArgument != null)
        throw notGroupingArgument;
      if (notGrouped != null)
        throw notGrouped;
    }

    SelectPlan.GroupStage stage(final long capBytes) {
      refuseNotGrouped();
      // a row that goes to a file is read for its keys and arguments later, and more than once for its keys
      final boolean mayWrite = groupAsts.stream().noneMatch(key -> ReadTwice.mayChange(key) || ReadTwice.callsVolatile(key))
          && calls.stream().noneMatch(ReadTwice::mayChange);
      return new SelectPlan.GroupStage(groupEvaluables.toArray(new Evaluable[0]), specs, determined.toArray(new Evaluable[0]),
          capBytes, sets, mayWrite);
    }

    @Override
    public EnumTypes enumType(final String name) {
      return inputCompiler.enumType(name);
    }

    @Override
    public boolean shows(final Name column) {
      return inputCompiler.shows(column);
    }

    @Override
    public boolean showsHere(final Name column) {
      return inputCompiler.showsHere(column);
    }

    @Override
    public boolean showsRelation(final Name relation) {
      return inputCompiler.showsRelation(relation);
    }

    @Override
    public Object columnIdentity(final Expression.ColumnRef reference) {
      return inputCompiler.columnIdentity(reference);
    }

    @Override
    public RelationalCatalog catalog() {
      return inputCompiler.catalog();
    }

    @Override
    public String recordIdColumn(final Expression expression) {
      return inputCompiler.recordIdColumn(expression);
    }

    @Override
    public Evaluable column(final Expression.ColumnRef reference) {
      // a column of the query around a correlated subquery is a constant for it, grouped or not
      // a name that the input does not have, or has twice, is the error of the input, grouped or not, as in PostgreSQL
      final Evaluable value;
      try {
        value = inputCompiler.compile(reference);
      } catch (final PostgreSQLReferenceException notAColumn) {
        // a whole row is there, and is not grouped
        if (notAColumn.isWholeRow())
          throw ungrouped(reference);
        throw notAColumn;
      }
      if (value instanceof Evaluable.Constant outer)
        return outer;
      columnsRead++;
      try {
        if (value instanceof Evaluable.Slot input && localCompiler.compile(reference) instanceof Evaluable.Slot local
            && local.index() == input.index()) {
          for (int i = 0; i < groupEvaluables.size(); i++)
            if (groupEvaluables.get(i) instanceof Evaluable.Slot key && key.index() == input.index())
              return new Evaluable.Slot(key.type(), key.typeName(), i);
          if (determinable == null)
            determinable = determinedColumns.get();
          if (determinable.get(input.index()))
            return determined(input);
        }
      } catch (final PostgreSQLReferenceException ofAQueryAround) {
        // the input has it from a query around this one, so it is no key here and no column of a table with a grouped key
      }
      if (reads.trials > 0)
        throw ungrouped(reference);
      // the statement fails in stage(): until then the column stands as it is read from the input, for the errors that come first
      if (notGrouped == null)
        notGrouped = ungrouped(reference);
      return value;
    }

    private static PostgreSQLEvaluationException ungrouped(final Expression.ColumnRef reference) {
      return new PostgreSQLEvaluationException("42803", "column \"" + reference.column().value()
          + "\" must appear in the GROUP BY clause or be used in an aggregate function");
    }

    private Evaluable determined(final Evaluable.Slot input) {
      int known = determined.indexOf(input);
      if (known < 0) {
        determined.add(input);
        known = determined.size() - 1;
      }
      final int position = known;
      // after the keys and the aggregates, whose number is known only when the whole statement is compiled
      return new Evaluable.Node(input.type(), input.typeName(), row -> row[groupAsts.size() + specs.size() + position]);
    }

    @Override
    public Evaluable intercept(final Expression expression, final ExpressionCompiler compiler) {
      if (expression instanceof Expression.FunctionCall window && window.over() != null)
        throw new PostgreSQLEvaluationException("42P20", "window functions are not allowed in HAVING");
      if (preferred >= 0 && same.same(groupAsts.get(preferred), expression)) {
        final Evaluable key = groupEvaluables.get(preferred);
        return new Evaluable.Slot(key.type(), key.typeName(), preferred);
      }
      for (int i = 0; i < groupAsts.size(); i++)
        if (same.same(groupAsts.get(i), expression)) {
          columnsRead++;
          final Evaluable key = groupEvaluables.get(i);
          return new Evaluable.Slot(key.type(), key.typeName(), i);
        }
      if (expression instanceof Expression.FunctionCall call && call.over() == null && call.name().size() == 1
          && "grouping".equals(call.name().get(0).value()))
        return grouping(call);
      if (expression instanceof Expression.FunctionCall call && ExpressionCompiler.isAggregate(call))
        return aggregate(call);
      return null;
    }

    /**
     * {@code GROUPING(a, b)}: a bit mask with a bit for each argument, the first one the highest, set when the group row is of a set
     * that does not group by it. A plain {@code GROUP BY} gives 0. The set ordinal is the last value of a group row.
     */
    private Evaluable grouping(final Expression.FunctionCall call) {
      if (call.args().isEmpty() || call.star() || call.distinct())
        throw PostgreSQLEvaluationException.noFunction("grouping");
      if (call.args().size() > 31)
        throw new PostgreSQLEvaluationException("54023", "GROUPING must have fewer than 32 arguments");
      final int[] keyOf = new int[call.args().size()];
      boolean ungrouped = false;
      for (int a = 0; a < keyOf.length; a++) {
        keyOf[a] = same.indexOf(groupAsts, call.args().get(a));
        if (keyOf[a] < 0) {
          // a name in it that is no column is that error first, as in PostgreSQL
          try {
            inputCompiler.compile(call.args().get(a));
          } catch (final PostgreSQLReferenceException notAColumn) {
            if (!notAColumn.isWholeRow())
              throw notAColumn;
          }
          ungrouped = true;
        }
      }
      if (ungrouped) {
        final PostgreSQLEvaluationException refusal = new PostgreSQLEvaluationException("42803",
            "arguments to GROUPING must be grouping expressions of the associated query level");
        if (reads.trials > 0)
          throw refusal;
        // as a column that is not grouped: the statement fails in stage(), after the names that are unknown
        if (notGroupingArgument == null)
          notGroupingArgument = refusal;
        return new Evaluable.Constant(PgType.INT4, 0);
      }
      if (sets == null)
        return new Evaluable.Constant(PgType.INT4, 0);
      final int[] masks = new int[sets.length];
      for (int s = 0; s < sets.length; s++) {
        int mask = 0;
        for (int a = 0; a < keyOf.length; a++) {
          boolean in = false;
          for (final int key : sets[s])
            in |= key == keyOf[a];
          mask = (mask << 1) | (in ? 0 : 1);
        }
        masks[s] = mask;
      }
      return new Evaluable.Node(PgType.INT4, row -> masks[(Integer) row[groupAsts.size() + specs.size() + determined.size()]]);
    }

    private Evaluable aggregate(final Expression.FunctionCall call) {
      int known = calls.indexOf(call);
      final SelectPlan.AggregateSpec spec;
      if (known >= 0)
        spec = specs.get(known);
      else {
        spec = specOf(call);
        calls.add(call);
        specs.add(spec);
        known = specs.size() - 1;
      }
      return new Evaluable.Slot(spec.resultType(), spec.resultTypeName(), groupAsts.size() + known);
    }

    private SelectPlan.AggregateSpec specOf(final Expression.FunctionCall call) {
      return aggregateSpec(call, inputCompiler);
    }
  }

  /** Types an aggregate call (a grouping query's, or a window aggregate's) against the compiler of its input row. */
  static SelectPlan.AggregateSpec aggregateSpec(final Expression.FunctionCall call, final ExpressionCompiler inputCompiler) {
    final String written = call.name().get(call.name().size() - 1).value();
    final String name = written.endsWith(" within group") ? written.substring(0, written.length() - " within group".length()) : written;
    final SelectPlan.AggregateSpec spec = switch (name) {
      case "bool_and", "bool_or", "every", "bit_and", "bit_or", "bit_xor", "variance", "var_samp", "var_pop", "stddev",
          "stddev_samp", "stddev_pop", "any_value" -> oneArgumentStatistic(name, call, inputCompiler);
      case "corr", "covar_pop", "covar_samp", "regr_slope", "regr_intercept", "regr_r2", "regr_count", "regr_avgx", "regr_avgy",
          "regr_sxx", "regr_syy", "regr_sxy" -> twoArgumentStatistic(name, call, inputCompiler);
      case "percentile_cont", "percentile_disc", "mode" -> orderedSetSpec(name, call, inputCompiler);
      case "string_agg" -> stringAggSpec(call, inputCompiler);
      case "array_agg", "jsonb_agg", "json_agg" -> listAggSpec(name, call, inputCompiler);
      case "json_object_agg", "jsonb_object_agg" -> objectAggSpec(name, call, inputCompiler);
      default -> scalarAggSpec(name, call, inputCompiler);
    };
    if (call.distinct())
      Comparison.requireEquality(spec.argumentType());
    if (call.distinct() && call.orderBy().isEmpty() && spec.collects() && !Comparison.isComparable(spec.argumentType()))
      throw new PostgreSQLFeatureNotSupportedException(
          name + "(DISTINCT ...) of a value of type " + spec.argumentType().displayName() + " is not supported",
          "Make the values distinct in a subquery in FROM, and aggregate its rows");
    final Evaluable filter = call.filter() == null ? null : inputCompiler.compileCondition(call.filter(), "FILTER");
    final Evaluable[] keys = new Evaluable[call.orderBy().size()];
    final List<Comparator<Object>> orderings = new ArrayList<>(keys.length);
    for (int i = 0; i < keys.length; i++) {
      final SortItem item = call.orderBy().get(i);
      // an integer here is a constant, not the position of an argument, as in PostgreSQL
      keys[i] = inputCompiler.resolveOutput(inputCompiler.compile(item.expression()));
      if (call.distinct() && !isArgument(item.expression(), keys[i], call, inputCompiler))
        throw PostgreSQLReferenceException.invalidReference(
            "in an aggregate with DISTINCT, ORDER BY expressions must appear in argument list");
      Comparison.refuseJsonOrder(keys[i].type());
      if (!Comparison.isComparable(keys[i].type()))
        throw new PostgreSQLFeatureNotSupportedException(
            "ORDER BY a value of type " + keys[i].type().displayName() + " is not supported");
      final Boolean nullsFirst = item.nulls() == SortItem.Nulls.FIRST ? Boolean.TRUE
          : item.nulls() == SortItem.Nulls.LAST ? Boolean.FALSE : null;
      orderings.add(Comparison.ordering(keys[i].type(), item.direction() == SortItem.Direction.DESC, nullsFirst));
    }
    return filter == null && keys.length == 0 ? spec : spec.with(filter, keys, orderings);
  }

  /** {@code bool_and}, {@code bit_and}, {@code variance}, {@code stddev}, {@code any_value} and the like: one argument. */
  private static SelectPlan.AggregateSpec oneArgumentStatistic(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    if (call.star() || call.args().size() != 1)
      throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
    final Evaluable argument = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(0)));
    final PgType type = argument.type();
    final PgType result;
    switch (name) {
    case "bool_and", "bool_or", "every":
      if (type != PgType.BOOL)
        throw PostgreSQLEvaluationException.noFunction(name, type);
      result = PgType.BOOL;
      break;
    case "bit_and", "bit_or", "bit_xor":
      if (!type.isInteger())
        throw PostgreSQLEvaluationException.noFunction(name, type);
      result = type;
      break;
    case "any_value":
      if (type == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42725", "function any_value(unknown) is not unique. Hint: Could not choose a best"
            + " candidate function. You might need to add explicit type casts.");
      result = type;
      break;
    default:
      if (type.isInteger() || type == PgType.NUMERIC)
        result = PgType.NUMERIC;
      else if (type.isFloat())
        result = PgType.FLOAT8;
      else
        throw PostgreSQLEvaluationException.noFunction(name, type);
    }
    return new SelectPlan.AggregateSpec(name, type, result, name.equals("any_value") ? argument.typeName() : result.typeName(), argument,
        call.distinct(), null, null, new Evaluable[0], List.of());
  }

  /** {@code corr(Y, X)}, {@code covar_*}, and {@code regr_*}: two numbers per row; the second is the delimiter of the spec. */
  private static SelectPlan.AggregateSpec twoArgumentStatistic(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    if (call.star() || call.args().size() != 2)
      throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
    final Evaluable y = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(0)));
    final Evaluable x = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(1)));
    if (!y.type().isNumber() || !x.type().isNumber())
      throw PostgreSQLEvaluationException.noFunction(name, y.type(), x.type());
    if (call.distinct())
      throw new PostgreSQLFeatureNotSupportedException(name + "(DISTINCT ...) is not supported",
          "Make the rows distinct in a subquery in FROM, and aggregate its rows");
    return new SelectPlan.AggregateSpec(name, y.type(), name.equals("regr_count") ? PgType.INT8 : PgType.FLOAT8, y, false, x);
  }

  /**
   * {@code percentile_cont(p) WITHIN GROUP (ORDER BY v)}: {@code double precision} of numbers, {@code interval} of intervals;
   * {@code percentile_disc(p)}: the type of {@code v}; {@code mode()}: the type of {@code v}. The value is the argument of the
   * specification, the fraction its second argument, and the sort key of the group its {@code ORDER BY}.
   */
  private static SelectPlan.AggregateSpec orderedSetSpec(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    final boolean mode = name.equals("mode");
    if (call.star() || call.args().size() != (mode ? 0 : 1) || call.orderBy().size() != 1)
      throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
    final Evaluable value = inputCompiler.resolveOutput(inputCompiler.compile(call.orderBy().get(0).expression()));
    final PgType type = value.type();
    Evaluable fraction = null;
    if (!mode) {
      fraction = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(0)));
      if (fraction.type() == PgType.ARRAY)
        throw new PostgreSQLFeatureNotSupportedException(name + " with an array of fractions is not supported",
            "Call it once for each fraction");
      if (!fraction.type().isNumber() && fraction.type() != PgType.UNKNOWN)
        throw PostgreSQLEvaluationException.noFunction(name, fraction.type());
      if (fraction.type() == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42725", "function " + name + "(unknown) is not unique. Hint: Could not choose a"
            + " best candidate function. You might need to add explicit type casts.");
    }
    final PgType result;
    if (name.equals("percentile_cont")) {
      if (type.isNumber())
        result = PgType.FLOAT8;
      else if (type == PgType.INTERVAL)
        result = PgType.INTERVAL;
      else
        throw PostgreSQLEvaluationException.noFunction(name, PgType.FLOAT8, type);
    } else {
      if (!Comparison.isComparable(type))
        throw PostgreSQLEvaluationException.noFunction(name, type);
      result = type;
    }
    return new SelectPlan.AggregateSpec(name, type, result, result == PgType.FLOAT8 || result == PgType.INTERVAL ? result.typeName()
        : value.typeName(), value, false, fraction, null, new Evaluable[0], List.of());
  }

  /** Whether a sort key of an aggregate is one of its arguments: the same expression, or the same column written another way. */
  private static boolean isArgument(final Expression key, final Evaluable compiled, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    for (final Expression argument : call.args())
      if (argument.equals(key) || compiled instanceof Evaluable.Slot slot && argument instanceof Expression.ColumnRef
          && inputCompiler.compile(argument) instanceof Evaluable.Slot other && other.index() == slot.index())
        return true;
    return false;
  }

  /**
   * {@code array_agg(value)} and {@code jsonb_agg(value)}: the values of the rows as one array, or one JSON array. An argument of
   * no type is the error PostgreSQL gives for each.
   */
  private static SelectPlan.AggregateSpec listAggSpec(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    if (call.star() || call.args().size() != 1)
      throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
    final boolean array = name.equals("array_agg");
    // jsonb_agg and json_agg take a whole row too (fork issue #387)
    final Evaluable argument = array ? inputCompiler.compile(call.args().get(0)) : inputCompiler.rowOrValue(call.args().get(0), name.equals("jsonb_agg"));
    final PgType type = argument.type();
    if (type == PgType.UNKNOWN)
      throw array ? new PostgreSQLEvaluationException("42725", "function array_agg(unknown) is not unique. Hint: Could not choose a"
          + " best candidate function. You might need to add explicit type casts.")
          : new PostgreSQLEvaluationException("42804", "could not determine polymorphic type because input has type unknown");
    if (array) {
      // an array of arrays: two dimensions, from arrays of one dimension (fork issue #389)
      if (type == PgType.ARRAY && ValueInput.isElementType(ValueInput.elementType(argument.typeName())))
        return new SelectPlan.AggregateSpec(name, type, PgType.ARRAY, argument.typeName(), argument, call.distinct(), null, null,
            new Evaluable[0], List.of());
      if (type != PgType.ENUM && !ValueInput.isElementType(type))
        throw new PostgreSQLFeatureNotSupportedException(
            "array_agg of a value of type " + type.displayName() + " is not supported: an array has one dimension of booleans,"
                + " numbers, text, uuids, bytea, dates or timestamps",
            "Use jsonb_agg, which collects any value");
      final String arrayType = type == PgType.ENUM ? ValueInput.enumArrayType(argument.typeName()) : "_" + type.typeName();
      return new SelectPlan.AggregateSpec(name, type, PgType.ARRAY, arrayType, argument, call.distinct(), null, null,
          new Evaluable[0], List.of());
    }
    if (type == PgType.VECTOR || type == PgType.INTERVAL)
      throw new PostgreSQLFeatureNotSupportedException(
          "The function " + name + " is not supported for a value of type " + type.displayName());
    return new SelectPlan.AggregateSpec(name, type, name.equals("json_agg") ? PgType.JSON : PgType.JSONB, argument,
        call.distinct(), null);
  }

  /**
   * {@code json_object_agg(name, value)} and {@code jsonb_object_agg(name, value)}: one object of the rows. The name is the
   * argument of the specification, the value its second argument.
   */
  private static SelectPlan.AggregateSpec objectAggSpec(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    if (call.star() || call.args().size() != 2)
      throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
    final Evaluable key = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(0)));
    final Evaluable value = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(1)));
    if (Json.isNoKey(key.type()))
      throw new PostgreSQLEvaluationException("22023", "key value must be scalar, not array, composite, or json");
    if (value.type() == PgType.VECTOR || value.type() == PgType.INTERVAL || key.type() == PgType.INTERVAL)
      throw new PostgreSQLFeatureNotSupportedException(
          "The function " + name + " is not supported for a value of type "
              + (key.type() == PgType.INTERVAL ? key : value).type().displayName());
    if (call.distinct())
      throw new PostgreSQLFeatureNotSupportedException(name + "(DISTINCT ...) is not supported",
          "Make the rows distinct in a subquery in FROM, and aggregate its rows");
    return new SelectPlan.AggregateSpec(name, key.type(), name.startsWith("jsonb") ? PgType.JSONB : PgType.JSON, key, false, value);
  }

  /** {@code count}, {@code sum}, {@code avg}, {@code min} and {@code max}. */
  private static SelectPlan.AggregateSpec scalarAggSpec(final String name, final Expression.FunctionCall call,
      final ExpressionCompiler inputCompiler) {
    {
      Evaluable argument = null;
      PgType argumentType = PgType.UNKNOWN;
      if (call.star()) {
        if (!name.equals("count"))
          throw PostgreSQLEvaluationException.noFunction(name);
      } else {
        if (call.args().size() != 1)
          throw PostgreSQLEvaluationException.noFunction(name, inputCompiler.argumentTypes(call));
        argument = inputCompiler.resolveOutput(inputCompiler.compile(call.args().get(0)));
        argumentType = argument.type();
      }
      final PgType result;
      switch (name) {
      case "count":
        result = PgType.INT8;
        break;
      case "sum":
        if (argumentType == PgType.INT2 || argumentType == PgType.INT4)
          result = PgType.INT8;
        else if (argumentType == PgType.INT8 || argumentType == PgType.NUMERIC)
          result = PgType.NUMERIC;
        else if (argumentType.isFloat() || argumentType == PgType.VECTOR)
          result = argumentType;
        else
          throw PostgreSQLEvaluationException.noFunction(name, argumentType);
        break;
      case "avg":
        if (argumentType.isInteger() || argumentType == PgType.NUMERIC)
          result = PgType.NUMERIC;
        else if (argumentType.isFloat())
          result = PgType.FLOAT8;
        else if (argumentType == PgType.VECTOR)
          result = PgType.VECTOR;
        else
          throw PostgreSQLEvaluationException.noFunction(name, argumentType);
        break;
      default:
        // PostgreSQL 18 has no max or min of a uuid
        if (!Comparison.isComparable(argumentType) || argumentType == PgType.UUID)
          throw PostgreSQLEvaluationException.noFunction(name, argumentType);
        // a record id is a text, so its largest and smallest are those of a text, in the code point order of every text of this
        // language (a record id is not the newest row, which max of a key means to many agents: that is the id they declared)
        result = argumentType.isString() ? PgType.TEXT : argumentType;
        break;
      }
      if (argumentType == PgType.ENUM)
        // min and max of an enum column are of its type, which later operators ask for by name (fork issue #492)
        return new SelectPlan.AggregateSpec(name, argumentType, result, argument.typeName(), argument, call.distinct(), null, null,
            new Evaluable[0], List.of());
      return new SelectPlan.AggregateSpec(name, argumentType, result, argument, call.distinct(), null);
    }
  }

  /**
   * {@code string_agg(value, delimiter)}: {@code text}. PostgreSQL has the two overloads {@code (text, text)} and
   * {@code (bytea, bytea)}; an {@code unknown} literal resolves to the string category, so {@code string_agg(name, ', ')} is the
   * text one. There is no implicit cast from a number to text: {@code string_agg(pid, ',')} is {@code 42883}, as in PostgreSQL.
   */
  private static SelectPlan.AggregateSpec stringAggSpec(final Expression.FunctionCall call, final ExpressionCompiler inputCompiler) {
    if (call.star() || call.args().size() != 2)
      throw PostgreSQLEvaluationException.noFunction("string_agg", inputCompiler.argumentTypes(call));
    final Evaluable value = inputCompiler.compile(call.args().get(0));
    final Evaluable delimiter = inputCompiler.compile(call.args().get(1));
    if (value.type() == PgType.BYTEA || delimiter.type() == PgType.BYTEA)
      throw PostgreSQLEvaluationException.unsupported("string_agg over bytea is not supported");
    final Evaluable text = inputCompiler.coerce(value, PgType.TEXT);
    final Evaluable separator = inputCompiler.coerce(delimiter, PgType.TEXT);
    if (text == null || separator == null)
      throw PostgreSQLEvaluationException.noFunction("string_agg", value.type(), delimiter.type());
    return new SelectPlan.AggregateSpec("string_agg", PgType.TEXT, PgType.TEXT, text, call.distinct(), separator);
  }

  /**
   * The scope of the select list and {@code ORDER BY} of a query without grouping: a call with {@code OVER} is typed here and
   * becomes a slot after the columns of the input row, which {@link WindowStage} fills; everything else is the scope of the input.
   */
  private static final class WindowScope implements ExpressionCompiler.Scope {
    private final ExpressionCompiler.Scope     base;
    private final ExpressionCompiler           input;
    /** The columns of the input row; {@code -1} while the width of a group row is not known (the statement is being compiled). */
    private       int                          width;
    /** The columns of the {@code FROM} clause, which a frame offset may not read. */
    private final RelationScope                rows;
    private final Parameters                   parameters;
    private final List<Expression.FunctionCall> seen  = new ArrayList<>();
    private final List<WindowStage.Call>       calls = new ArrayList<>();
    /** The keys of windows that are no column, one for all that are the same expression. */
    private final List<Expression>             keys  = new ArrayList<>();
    private       SameExpressions              same;

    WindowScope(final ExpressionCompiler.Scope base, final ExpressionCompiler input, final int width, final RelationScope rows,
        final Parameters parameters) {
      this.rows = rows;
      this.parameters = parameters;
      this.base = base;
      this.input = input;
      this.width = width;
    }

    @Override
    public Object columnIdentity(final Expression.ColumnRef reference) {
      return base.columnIdentity(reference);
    }

    boolean isEmpty() {
      return calls.isEmpty();
    }

    /** Whether the expression is a key of {@code PARTITION BY} of every window function. */
    boolean arePartitionedBy(final Expression expression) {
      return calls.stream().allMatch(call -> same.indexOf(call.over().partitionBy(), expression) >= 0);
    }

    /**
     * Types a window of the {@code WINDOW} clause that no call uses, for the errors that PostgreSQL has for it. What only the
     * language refuses does not matter there, as the window is never computed.
     */
    void check(final Expression.Window window) {
      if (calls.stream().anyMatch(call -> Objects.equals(call.over().identity(), window.identity())))
        return;
      if (type(window))
        return;
      // the rest of it is looked at without the key that only the language refuses
      for (final Expression key : window.partitionBy())
        type(new Expression.Window(window.position(), List.of(key), List.of()));
      for (final SortItem key : window.orderBy())
        type(new Expression.Window(window.position(), List.of(), List.of(key)));
    }

    /** {@code false} when only the language refuses the window. */
    private boolean type(final Expression.Window window) {
      try {
        WindowStage.call(new Expression.FunctionCall(window.position(), List.of(new Name(window.position(), "row_number", false)),
            List.of(), false, false, window, List.of(), null), input, rows, parameters);
        return true;
      } catch (final RuntimeException error) {
        if (!"0A000".equals(PostgreSQLErrors.sqlState(error)))
          throw error;
        return false;
      }
    }

    /**
     * The stage; {@code groupWidth} is the width of a group row when the input is grouped, otherwise ignored, and {@code groupBy}
     * are its keys.
     */
    WindowStage stage(final int groupWidth, final List<Expression> groupBy) {
      if (width < 0)
        width = groupWidth;
      return new WindowStage(width, calls, groupBy, this::keyOf);
    }

    /** What two sort keys that PostgreSQL takes for one have in common: a column is the same as {@code a} and as {@code t.a}. */
    private Object keyOf(final Expression expression) {
      if (expression instanceof Expression.ColumnRef reference)
        try {
          if (rows.column(reference) instanceof Evaluable.Slot slot)
            return slot.index();
        } catch (final PostgreSQLEvaluationException | PostgreSQLCatalogException notAColumn) {
          // only in a window that no call uses, which is not compiled
        }
      final int known = same.indexOf(keys, expression);
      if (known >= 0)
        return keys.get(known);
      keys.add(expression);
      return expression;
    }

    @Override
    public Evaluable column(final Expression.ColumnRef reference) {
      return base.column(reference);
    }

    /** The whole row of {@code to_jsonb(m)} and {@code row_to_json(m)} in a select list without grouping (fork issue #387). */
    @Override
    public boolean showsRelation(final Name relation) {
      return base.showsRelation(relation);
    }

    @Override
    public List<Name> rowColumns(final Name relation) {
      return base.rowColumns(relation);
    }

    @Override
    public EnumTypes enumType(final String name) {
      return base.enumType(name);
    }

    @Override
    public boolean shows(final Name column) {
      return base.shows(column);
    }

    @Override
    public boolean showsHere(final Name column) {
      return base.showsHere(column);
    }

    /** The catalog of the input, which {@code to_regclass} in the select list reads (fork issue #247). */
    @Override
    public RelationalCatalog catalog() {
      return base.catalog();
    }

    @Override
    public String recordIdColumn(final Expression expression) {
      return base.recordIdColumn(expression);
    }

    @Override
    public SubqueryPlanner subqueries() {
      return base.subqueries();
    }

    @Override
    public Evaluable intercept(final Expression expression, final ExpressionCompiler compiler) {
      if (expression instanceof Expression.FunctionCall call && call.over() != null) {
        int known = seen.indexOf(call);
        if (known < 0) {
          calls.add(WindowStage.call(call, input, rows, parameters));
          seen.add(call);
          known = calls.size() - 1;
        }
        final WindowStage.Call typed = calls.get(known);
        if (width >= 0)
          return new Evaluable.Slot(typed.resultType(), typed.resultTypeName(), width + known);
        // a grouped input: the group row is as wide as the whole statement needs, known only after it is compiled
        final int slot = known;
        return new Evaluable.Node(typed.resultType(), typed.resultTypeName(), row -> row[width + slot]);
      }
      return base.intercept(expression, compiler);
    }
  }

  // ---- ORDER BY, LIMIT and names ----

  /**
   * An output that is sorted by or compared for {@code DISTINCT} needs a type before the column of an {@code INSERT}
   * is looked at: an {@code unknown} one is {@code text} then, as in PostgreSQL.
   */
  private static void typeComparedOutputs(final SelectStatement select, final List<String> names, final List<Expression> asts,
      final SameExpressions same, final List<Evaluable> outputs, final ExpressionCompiler compiler) {
    final Set<Integer> compared = new HashSet<>();
    if (select.distinct())
      for (int i = 0; i < outputs.size(); i++)
        compared.add(i);
    for (final SortItem item : select.orderBy())
      compared.add(outputIndex(item.expression(), names, asts, same, "ORDER BY"));
    for (final Expression key : select.distinctOn())
      compared.add(outputIndex(key, names, asts, same, "DISTINCT ON"));
    for (final int position : compared)
      if (position >= 0)
        outputs.set(position, compiler.resolveOutput(outputs.get(position)));
  }

  /** The output column a key of {@code clause} names by position or by output name, {@code -1} for neither. */
  private static int outputIndex(final Expression expression, final List<String> names, final List<Expression> asts,
      final SameExpressions same, final String clause) {
    if (expression instanceof Expression.IntegerLiteral position) {
      final int index = position.value().bitLength() > 31 ? 0 : position.value().intValue();
      if (index < 1 || index > names.size())
        throw PostgreSQLReferenceException.invalidReference(clause + " position " + position.value() + " is not in select list");
      return index - 1;
    }
    if (expression instanceof Expression.ColumnRef reference && reference.qualifier().isEmpty()) {
      int found = -1;
      for (int i = 0; i < names.size(); i++)
        if (names.get(i).equals(reference.column().value())) {
          if (found >= 0) {
            // two columns of one name that hold the same are one key
            if (asts != null && same.same(asts.get(found), asts.get(i)))
              continue;
            throw PostgreSQLAmbiguousIdentifierException.column(reference.column().value(),
                List.of(names.get(found), names.get(i)));
          }
          found = i;
        }
      return found;
    }
    return -1;
  }

  private Evaluable countOf(final Expression expression, final String clause, final ExpressionCompiler constants) {
    if (expression == null)
      return null;
    final Evaluable count = constants.compile(expression);
    final Evaluable coerced = constants.coerce(count, PgType.INT8);
    if (coerced != null)
      return coerced;
    if (count.type().isNumber()) {
      final PgType from = count.type();
      return new Evaluable.Node(PgType.INT8, row -> Casts.cast(count.eval(row), from, PgType.INT8, null), count);
    }
    throw PostgreSQLEvaluationException.mismatch(
        "argument of " + clause + " must be type bigint, not type " + count.type().displayName());
  }

  /** The name of the first column of a query: PostgreSQL names the column of a scalar subquery after it. */
  private static String firstColumnName(final Statement query, final Function<SelectStatement, String> starred) {
    return switch (query) {
      case SelectStatement select -> !select.items().isEmpty() && select.items().get(0) instanceof SelectItem.Projection projection
          ? (projection.alias() != null ? projection.alias().value() : outputName(projection.expression(), starred))
          : starred.apply(select);
      case SetOperationStatement set -> firstColumnName(set.left(), starred);
      case WithStatement with -> firstColumnName(with.body(), starred);
      default -> "?column?";
    };
  }

  /** {@link #outputName} of an expression that was compiled, so that the subqueries in it have been planned. */
  private String columnName(final Expression expression) {
    return outputName(expression,
        query -> query.items().isEmpty() ? "?column?" : reads.starred.getOrDefault(query.items().get(0), "?column?"));
  }

  /** The name PostgreSQL gives an output column that has no alias ({@code FigureColname} of {@code parse_target.c}). */
  static String outputName(final Expression expression) {
    return outputName(expression, query -> "?column?");
  }

  /** Whether {@link #outputName} of the expression is the name of a column of a {@code *}, which only a plan knows. */
  static boolean isNamedByItsPlan(final Expression expression) {
    return !outputName(expression, query -> "a").equals(outputName(expression, query -> "b"));
  }

  private static String outputName(final Expression expression, final Function<SelectStatement, String> starred) {
    if (expression instanceof Expression.ColumnRef reference)
      return reference.column().value();
    if (expression instanceof Expression.UnaryOp unary && unary.operator().isCollation())
      return outputName(unary.operand(), starred);
    // a subscript keeps the name of what it subscripts
    if (expression instanceof Expression.Subscript subscript)
      return outputName(subscript.base(), starred);
    if (expression instanceof Expression.FunctionCall call) {
      // the column of percentile_cont(0.5) WITHIN GROUP (...) is named percentile_cont
      final String function = call.name().get(call.name().size() - 1).value();
      // an operator the parser builds as a call of a *_opr function (@? and @@) keeps PostgreSQL's operator column name
      if (function.endsWith("_opr"))
        return "?column?";
      return function.endsWith(" within group") ? function.substring(0, function.length() - " within group".length()) : function;
    }
    if (expression instanceof Expression.SpecialFunction special)
      return special.kind().name().toLowerCase(Locale.ROOT);
    if (expression instanceof Expression.Case when)
      return keepsItsName(when.otherwise()) ? outputName(when.otherwise(), starred) : "case";
    if (expression instanceof Expression.ArrayConstructor)
      return "array";
    if (expression instanceof Expression.Exists)
      return "exists";
    if (expression instanceof Expression.ScalarSubquery subquery)
      return subquery.array() ? "array" : firstColumnName(subquery.query(), starred);
    if (expression instanceof Expression.Cast cast)
      return keepsItsName(cast.operand()) ? outputName(cast.operand(), starred) : cast.type().name().get(cast.type().name().size() - 1);
    return "?column?";
  }

  /**
   * Whether a cast around {@code expression}, or a {@code CASE} that has it as its {@code ELSE}, takes its name. A name that comes
   * from a cast or from a {@code CASE} itself gives way to the one around it; the name of a column, a function or a subquery, also
   * one below such a cast or {@code CASE}, stays.
   */
  private static boolean keepsItsName(final Expression expression) {
    if (expression instanceof Expression.Cast cast)
      return keepsItsName(cast.operand());
    if (expression instanceof Expression.Case when)
      return keepsItsName(when.otherwise());
    if (expression instanceof Expression.Subscript subscript)
      return keepsItsName(subscript.base());
    return expression instanceof Expression.ScalarSubquery || expression != null && !"?column?".equals(outputName(expression));
  }
}

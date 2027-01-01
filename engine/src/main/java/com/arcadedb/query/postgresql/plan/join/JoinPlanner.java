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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.PostgreSQLReferenceException;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.EndKey;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.SubqueryPlanner;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.ReadTwice;
import com.arcadedb.query.postgresql.plan.OrFactoring;
import com.arcadedb.query.postgresql.plan.ReadPermission;
import com.arcadedb.query.postgresql.plan.RelationScope;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.ScanTerms;
import com.arcadedb.query.postgresql.plan.SetTypes;
import com.arcadedb.query.postgresql.plan.TableSource;
import com.arcadedb.query.postgresql.plan.TypeModifiers;
import com.arcadedb.query.postgresql.plan.join.Pushdown.Conjunct;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Schema;
import com.arcadedb.security.SecurityHelper;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Plans the {@code FROM} clause of a statement that joins: {@code a [INNER] JOIN b ON ...}, {@code a LEFT [OUTER] JOIN b ON ...},
 * chains of them, and a comma list ({@code FROM a, b, c}, a chain of {@code INNER} joins whose conditions are the terms of the
 * {@code WHERE} clause). Joins are planned left deep. A run of {@code INNER} joins (comma list, {@code INNER JOIN}, {@code CROSS JOIN}) is put in the order of {@link JoinOrder} first; an outer join, {@code LATERAL}, a function in {@code FROM} and a join with {@code USING} or {@code NATURAL} stay where the statement writes them.
 *
 * <p><b>Steps.</b> (1) The {@code FROM} items become a tree: a leaf per table (a {@link TableSource}) and a node per join, with
 * its {@code ON} terms. A relation name used twice is {@code 42712}; an {@code ON} term sees only the relations of its own join
 * ({@code 42P01} for another one), and has to be boolean. (2) The terms of the {@code WHERE} clause are placed by {@link Pushdown}:
 * single table terms go below the joins, the terms that mention both sides of an {@code INNER} join become its match condition,
 * and what PostgreSQL's rules keep above a {@code LEFT} join stays above (it is handed back as {@link Result#remaining()}). A
 * table that receives a term reads through the best access path of the single-table plan, so {@code WHERE o.oid = 102} on the
 * joined table is still an index lookup. (3) Each join picks its strategy.
 *
 * <p><b>Strategy.</b> The match condition is split into equalities between an expression over the left input and one over the
 * right input (the join keys, typed by the rule of the {@code =} operator, so {@code 42883} for {@code text = int4}) and the
 * residual (everything else, evaluated on the combined row). Then:
 * <ul>
 * <li>No key: {@code NESTED LOOP}, the right input in memory under the cap.</li>
 * <li>{@code INDEX NESTED LOOP}: the right input is a plain table scan (no access path of its own), a key of the condition is a
 * column of it that is the first property of an index (or is {@code id}; the index that covers the most join keys is used, a composite one by all its first properties that are keys), the types of the key fit the lookup (two
 * integers or two strings), and the left input is not larger than the right table, by the row counts of the schema API. The right
 * table is read for each left row through the {@code FETCH FROM INDEX} or {@code READ RECORD BY ID} path of the single-table plan.
 * A table with subtypes that is read with its subtypes ({@code FROM t} without {@code ONLY}) has no index lookup in the
 * single-table plan either, because the index of a type covers its own buckets only, so such a join takes the hash join.</li>
 * <li>{@code HASH JOIN} otherwise. The build side is the right input of a {@code LEFT} join (the left side is kept in full and
 * has to be probed) unless that one is large and the left one is smaller, and for an {@code INNER} join the input with the smaller
 * estimated row count. The build side is kept in memory under the cap of {@link BuildMemory}; over it an {@code INNER} join keeps the other input when that one
 * fits, and else both inputs go to temporary files and are joined in parts ({@link JoinSource}).</li>
 * </ul>
 * The row estimates start from the type counts of the schema API. A pushed condition divides the estimate by four and an index lookup
 * by ten, constants and not statistics; for a table of {@value #SAMPLED_FROM} rows or more, plain conditions are tested on a sample of
 * the table instead ({@link TableSource#sampledShare}), and so they are for a smaller one that is joined with such a table. A join on
 * a key of one side leaves the share of the other side that the rows of the key's table are of that table.
 *
 * <p><b>Traversal (fork issue #8, bound start fork issue #52).</b> One hop through an edge table reads as
 * {@code v1 JOIN e ON e.source_id = v1.id JOIN v2 ON e.target_id = v2.id}, or the same with the two ends the other way round
 * ({@code e.target_id = v1.id} first), {@code INNER} or {@code LEFT}. Planned as two value joins it throws away what the vertex
 * holds, its edges. When the setting {@code arcadedb.postgresql.traversalRule} is on (the default) and the start is bound (see
 * below) the join planner plans each of the two joins as the step it is: the join of an edge table to a vertex id on the left is
 * a {@link JoinSource.Strategy#TRAVERSE} (for each left vertex, read it by its id and walk its stored edges of that type), and
 * the join of an edge endpoint on the left to the id of a vertex table on the right is a read of that vertex by its record id
 * for each edge row, whatever the sizes of the two inputs. The rule applies only where it gives the rows of the equality join:
 * the edge table has declared endpoint tables
 * ({@code EdgeEndpoints}) that the vertex table on the walked side matches (it is the declared table, a subtype of it, or a
 * supertype of it), an incoming walk needs the edge type and its subtypes to store the incoming side (a unidirectional type does
 * not), and an edge table that can hold lightweight edges is walked only from its declared source table, as its scan is. Anything
 * else keeps the hash join or the index nested loop of S5. The plan line names the step and the equivalent pattern.
 *
 * <p><b>The start has to be bound (fork issue #52).</b> A walk reads each start vertex by its record id and then its edges, so it
 * costs for each start vertex what the hash join costs once for all of them, and a join from every vertex of a table is slower
 * as a walk (the timed run of fork issue #13 measured 256 ms against 106 ms for one hop from all vertices). So the rule applies
 * only where the start is a small set that the statement names. The <i>start</i> of a join is its left input. It is <i>bound</i>
 * when:
 * <ul>
 * <li>the left input is a table that a term of the {@code WHERE} clause (or of an {@code ON} clause that the planner moves below
 * the join, see {@link Pushdown}) restricts to the rows of a key: {@code key = constant} or {@code key IN (constant, ...)}, where
 * the key is a column that is a primary key or a unique key of the table alone (the {@code id} of a table, a property with a
 * unique index on it alone), and a constant is a literal, a parameter, in a subquery a column of the outer row (fork issue #726),
 * or an expression of them. {@code NOT IN}, {@code OR}, ranges, an equality on a column that is not a key (an index that allows
 * duplicates may return half of the table) and a term that reads another table do not bind. The start is then at most as many
 * vertices as there are constants;</li>
 * <li>or the left input is a join that is itself a walk from a bound start (a traversal, or the read of the far end of its
 * edges), possibly with terms applied on top: the second hop of a chain starts from the vertices the first hop reached, and a
 * chain of hops from one vertex stays a chain of walks.</li>
 * </ul>
 * Anything else is not bound, and the join is planned exactly as with the setting off: a table of all vertices, a start that is
 * only bound by a term on the far end ({@code WHERE c.cid = 10} on the table of the second join, when it stays there: a run of inner
 * joins is ordered to start at a bound table that edges can be walked from, wherever it is written, see {@link JoinOrder}),
 * a start that is bound by a join with another table ({@code orders o JOIN person p ON o.buyer = p.id JOIN works_at w ON
 * w.source_id = p.id WHERE o.oid = 102}: the left input is a join of two tables, not a walk), a start with a term on a column
 * that is not a key. The plan line of a join that the rule would have changed says why it did not, {@code [hash join: no bound
 * start]}, and the line of a walk says {@code [traversal: start bound by p.pid = 1]}. With the setting off the plan lines are
 * those of the plain joins, with no reason added.
 *
 * <p><b>Seams.</b> {@link #support} is the decision "an index, a link or an edge pattern supports this join, or nothing does",
 * with its reason; it is shown in the plan line of the join and is the place fork issue #9 raises its warning. The nodes of the
 * tree know the table behind every column ({@link Located}).
 */
public final class JoinPlanner {

  /** What the single-table planner offers to the join planner: the source of one table, and its access path for some terms. */
  public interface Tables {
    /** The source of one table of the {@code FROM} clause, read by a scan. */
    RelationSource table(TableReference.Table reference);

    /** Plans the subqueries of the expressions of the join conditions and of the terms placed below the joins. */
    SubqueryPlanner subqueries();

    /** The scope of the query around this one when it is a correlated subquery: names that the join does not have are read there. */
    default ExpressionCompiler.Scope outer() {
      return null;
    }

    /** The source of a subquery in the {@code FROM} clause: its rows, computed once. */
    RelationSource derived(TableReference.Subquery reference);

    /**
     * The source of a {@code LATERAL} subquery that reads columns of the tables before it, which is {@link LateralRows} too;
     * {@code null} when it reads none, and {@link #derived} serves it.
     */
    RelationSource lateral(TableReference.Subquery reference, ExpressionCompiler before);

    /** The source of a function in the {@code FROM} clause, which is {@link LateralRows} too. */
    RelationSource function(TableReference.Function reference, ExpressionCompiler before);

    /** The shares that samples gave, kept for all queries of the statement. */
    default Map<Sampled, Double> shares() {
      return new HashMap<>();
    }

    /** The rows per key that samples gave, by table and key columns, kept for all queries of the statement. */
    default Map<List<Object>, Double> rowsPerKey() {
      return new HashMap<>();
    }

    /** Whether the query may stop before it has read all rows, because of a {@code LIMIT}. */
    default boolean stopsEarly() {
      return false;
    }

    /**
     * Runs tasks that read nothing of the database on several threads, and returns when all are done; {@code null} for a query that has only
     * one thread.
     */
    default Consumer<List<Runnable>> workers() {
      return null;
    }

    /** The table read through the best access path that the terms (single table conditions) offer, as the single-table plan. */
    TableSource narrow(TableSource table, List<Expression> terms, ExpressionCompiler compiler);

    /** What is no table, with those of the terms on it that its query can take in it ({@code InnerConditions}). */
    default RelationSource within(final RelationSource source, final List<Expression> terms, final RelationScope scope) {
      return source;
    }
  }

  /** Some conditions on a table: what a sample is taken for. */
  public record Sampled(String table, boolean only, Set<Expression> terms) {
  }

  /**
   * The planned {@code FROM} clause.
   *
   * @param source    the rows of the joined tables, with the terms that could be placed below the joins already applied
   * @param remaining the {@code WHERE} terms that PostgreSQL's rules keep above the joins, and each {@code EXISTS} that is better tested
   *                  there: the caller applies them to the rows of {@code source}
   * @param once      the terms of {@code WHERE} and of the {@code ON} of inner joins that read no relation: the caller tests them
   *                  once, before it reads a row
   *                  Each is compiled where the statement writes it: a column of a query around can have the name of a later table
   * @param constants the constants among those clauses, which stay where they are and are tested before {@code once}
   */
  public record Result(RelationSource source, List<Expression> remaining, List<Evaluable> once, List<Evaluable> constants) {
  }

  private record Narrowed(List<Expression> terms, TableSource source) {
  }

  private record Built(RelationSource source, List<Conjunct> remaining) {
  }

  /** The table and the column behind one column of the rows of a node. */
  record Located(TableSource table, Column column) {
  }

  /** The two sides of one join key before they are cast to the common type, for the support decision and the index lookup. */
  private record Candidate(JoinSource.Key key, Evaluable rawLeft, Evaluable rawRight) {
  }

  private abstract static class Node {
    private List<RelationSource.Output> outputs;
    // the scope of the columns of this node, built at the first expression compiled against it
    private RelationScope               scope;

    abstract List<RelationSource.Field> fields();

    /** The columns that an unqualified name reads: every field in order for a table, the merged columns first after a USING. */
    /** The columns an unqualified name reads, worked out once: every scope of this node reads the same list. */
    final List<RelationSource.Output> outputs() {
      if (outputs == null)
        outputs = List.copyOf(computeOutputs());
      return outputs;
    }

    List<RelationSource.Output> computeOutputs() {
      final List<RelationSource.Field> fields = fields();
      final List<RelationSource.Output> out = new ArrayList<>(fields.size());
      for (int i = 0; i < fields.size(); i++) {
        final RelationSource.Field field = fields.get(i);
        out.add(new RelationSource.Output(field.name(), i, field.type(), field.typeName(), field.modified()));
      }
      return out;
    }

    abstract Set<String> relations();

    /** The names of the tables behind the relations, for the warning. */
    abstract Set<String> tables();

    abstract Located locate(int slot);
  }

  /** The most entries of an index that the planner counts for an estimate: a lookup that finds more is no small start of a join. */
  private static final int MAX_COUNTED_ROWS = 256;

  /** The most keys of a list from which edges are always walked. How many edges a longer one has is compared with a scan of them. */
  private static final int SHORT_LIST = 100;

  /** The rows from which on a table is worth a sample, which reads about 2,000 of them. */
  static final long SAMPLED_FROM = 50_000;

  /**
   * The rows that a lookup may return before a join reads too many records, from which on no sample is taken: with so few left rows
   * the lookups are cheaper than the sample and the plan it could change (fork issue #1095).
   */
  static final long UNSAMPLED_ROWS_PER_KEY = 1024;

  /**
   * A key with more rows than this is looked up too: a hash join keeps all rows of one key in memory at once, which can be more than
   * it may hold, and a lookup keeps none.
   */
  static final long MOST_BUILT_ROWS_PER_KEY = 100_000;

  /** A key with no more rows than this is looked up as a unique one is: its few rows are often beside each other. */
  static final long FEW_ROWS_PER_KEY = 8;

  /** The share of the rows that a condition is taken to keep when nothing tells. */
  private static final double GUESSED_SHARE = 0.25;

  private static final class Leaf extends Node {
    /** The rows of the leaf: a table, or a view of {@code information_schema}, which has no {@link #table}. */
    private final RelationSource source;
    /** The table behind the leaf, {@code null} for a view. */
    private final TableSource    table;
    private final String         relation;
    /** The rows of the leaf for a row of the tables before it, {@code null} for a leaf that reads none of them. */
    private final LateralRows    lateral;
    /** A function in {@code FROM}: the join order leaves a run that holds one as written. */
    private final boolean        function;

    Leaf(final RelationSource source, final String relation) {
      this(source, relation, null, false);
    }

    Leaf(final RelationSource source, final String relation, final LateralRows lateral, final boolean function) {
      this.function = function;
      this.source = source;
      this.table = source instanceof TableSource tableSource ? tableSource : null;
      this.relation = relation;
      this.lateral = lateral;
    }

    @Override
    List<RelationSource.Field> fields() {
      return source.columns();
    }

    @Override
    Set<String> relations() {
      return Set.of(relation);
    }

    @Override
    Set<String> tables() {
      // a view of information_schema has no table behind it
      return table == null ? Set.of() : Set.of(table.table().name());
    }

    @Override
    Located locate(final int slot) {
      // a view has no keys, links or edges: the join of a view is never supported by one
      return table == null ? null : new Located(table, table.table().columns().get(slot));
    }
  }

  /** One column of a {@code USING} list: where it is among the outputs of each input, and the type and modifier of the merged column. */
  private record Using(String name, int leftOutput, int rightOutput, PgType type, String typeName, TypeModifiers modified) {
  }

  private static final class JoinNode extends Node {
    private final TableReference.JoinType            type;
    private final Node                               left;
    private final Node                               right;
    private final List<Conjunct>                     on;
    private final List<RelationSource.Field>         fields;
    private final Set<String>                        relations;
    /** The columns of {@code USING}: the position in the outputs of the left and of the right input, and the merged column. */
    private final List<Using>                        using;
    /** The outputs in the order the statement wrote the inputs of a reordered run, {@code null} for a join that is as written. */
    private final List<RelationSource.Output>        written;

    JoinNode(final TableReference.JoinType type, final Node left, final Node right, final List<Conjunct> on) {
      this(type, left, right, on, List.of());
    }

    JoinNode(final TableReference.JoinType type, final Node left, final Node right, final List<Conjunct> on, final List<Using> using) {
      this(type, left, right, on, using, null);
    }

    JoinNode(final TableReference.JoinType type, final Node left, final Node right, final List<Conjunct> on, final List<Using> using,
        final List<RelationSource.Output> written) {
      this.written = written;
      this.type = type;
      this.left = left;
      this.right = right;
      this.on = on;
      this.using = using;
      final List<RelationSource.Field> all = new ArrayList<>(left.fields());
      all.addAll(right.fields());
      // the merged column of a FULL join with USING is coalesce(left, right): a value that neither input holds, so the join
      // appends it to its rows, after the columns of the two inputs, in a field that no relation name reaches
      if (type == TableReference.JoinType.FULL)
        for (final Using column : using)
          all.add(new RelationSource.Field("", column.name(), column.type(), column.typeName(), false, true,
              RelationSource.RecordIds.NONE, null, 0, column.modified()));
      this.fields = List.copyOf(all);
      final Set<String> names = new LinkedHashSet<>(left.relations());
      names.addAll(right.relations());
      this.relations = names;
    }

    @Override
    List<RelationSource.Field> fields() {
      return fields;
    }

    @Override
    Set<String> relations() {
      return relations;
    }

    @Override
    Set<String> tables() {
      final Set<String> names = new LinkedHashSet<>(left.tables());
      names.addAll(right.tables());
      return names;
    }

    /**
     * Without {@code USING} the columns of the left input then those of the right input. With it the merged columns first, in the
     * order of the list, then the columns of the left and the right input that are not in the list. A merged column reads the left
     * value, which is the value of both when the join keeps the row, and is the one that a {@code LEFT} join keeps without a
     * partner.
     */
    @Override
    List<RelationSource.Output> computeOutputs() {
      if (written != null)
        return written;
      final List<RelationSource.Output> leftOutputs = left.outputs();
      final List<RelationSource.Output> rightOutputs = right.outputs();
      final int leftColumns = left.fields().size();
      final Set<Integer> usedLeft = new java.util.HashSet<>();
      final Set<Integer> usedRight = new java.util.HashSet<>();
      final List<RelationSource.Output> out = new ArrayList<>();
      int appended = leftColumns + right.fields().size();
      for (final Using column : using) {
        usedLeft.add(column.leftOutput);
        usedRight.add(column.rightOutput);
        // the left value for INNER and LEFT, the right value for RIGHT (the preserved side), coalesce(left, right) for FULL
        final int slot = type == TableReference.JoinType.FULL ? appended++
            : type == TableReference.JoinType.RIGHT ? rightOutputs.get(column.rightOutput).index() + leftColumns
            : leftOutputs.get(column.leftOutput).index();
        out.add(new RelationSource.Output(column.name, slot, column.type, column.typeName, column.modified));
      }
      for (int i = 0; i < leftOutputs.size(); i++)
        if (!usedLeft.contains(i))
          out.add(leftOutputs.get(i));
      for (int i = 0; i < rightOutputs.size(); i++)
        if (!usedRight.contains(i)) {
          final RelationSource.Output o = rightOutputs.get(i);
          out.add(new RelationSource.Output(o.name(), o.index() + leftColumns, o.type(), o.typeName(), o.modified()));
        }
      return out;
    }

    @Override
    Located locate(final int slot) {
      final int leftColumns = left.fields().size();
      if (slot >= leftColumns + right.fields().size())
        return null; // the merged column of a FULL join with USING has no table behind it
      return slot < leftColumns ? left.locate(slot) : right.locate(slot - leftColumns);
    }
  }

  private final Database          database;
  private final RelationalCatalog catalog;
  private final Parameters        parameters;
  private final Tables            tables;
  private final long              capBytes;
  private final boolean           traversalRule;
  /** What the joins count the pairs of rows that they try in, {@code null} for no count. */
  private RowCounter              tried;
  /** The sources whose rows come from a bound start (fork issue #52), with the term that binds it. */
  private final Map<RelationSource, Expression> boundStarts = new IdentityHashMap<>();
  /** The access paths that the choice of an order asked for, so that they are not chosen again for the same conditions. */
  private final Map<Leaf, Narrowed> narrowed = new IdentityHashMap<>();

  /**
   * @param capBytes the memory cap of every join, see {@link BuildMemory}
   */
  public JoinPlanner(final Database database, final RelationalCatalog catalog, final Parameters parameters, final Tables tables,
      final long capBytes) {
    this.database = database;
    this.catalog = catalog;
    this.parameters = parameters;
    this.tables = tables;
    this.capBytes = capBytes;
    this.traversalRule = database.getConfiguration().getValueAsBoolean(GlobalConfiguration.POSTGRESQL_TRAVERSAL_RULE);
  }

  /** The joins of this planner count the pairs of rows that they try, when {@code counter} is not {@code null}. */
  public JoinPlanner counting(final RowCounter counter) {
    this.tried = counter;
    return this;
  }

  /**
   * Plans the {@code FROM} items and places the terms of the {@code WHERE} clause.
   *
   * @param from  the {@code FROM} items: one join, or several items that are a comma list
   * @param where the {@code WHERE} clause, {@code null} for none
   * @param gates whether the caller takes the terms that are tested once; else they stay where the statement writes them
   */
  public Result plan(final List<TableReference> from, final Expression where, final boolean gates) {
    return plan(from, where, scope -> List.of(), gates);
  }

  /**
   * {@link #plan(List, Expression, boolean)} with more terms.
   *
   * @param more gives them for the scope of the joins, of which they read columns; they are not tested once
   */
  public Result plan(final List<TableReference> from, final Expression written, final Function<RelationScope, List<Expression>> more,
      final boolean gates) {
    TableReference root = from.get(0);
    for (int i = 1; i < from.size(); i++)
      root = new TableReference.Join(from.get(i).position(), root, TableReference.JoinType.INNER, from.get(i),
          new Expression.BooleanLiteral(from.get(i).position(), true));
    final Node tree = analyze(root, null);
    final Expression where = ExpressionCompiler.and(written, more.apply(scope(tree)));
    // the type of a parameter is that of its first place in the text, and the terms are compiled where they are tested
    if (where != null && parameters.isDescribing())
      compiler(tree).compileFilter(where, "WHERE");
    final List<Conjunct> incoming = new ArrayList<>(where == null ? List.of() : Pushdown.terms(where, scope(tree), parameters));
    final List<Evaluable> once = new ArrayList<>();
    final List<Evaluable> constants = new ArrayList<>();
    if (gates && !parameters.isDescribing()) {
      // in PostgreSQL's order: ON from the innermost join out, then WHERE
      takeTestedOnce(tree, once, constants);
      takeTestedOnce(tree, incoming, "WHERE", once, constants);
    }
    final List<Conjunct> early = new ArrayList<>();
    final List<Conjunct> late = new ArrayList<>();
    for (final Conjunct term : incoming)
      (isTestedAfterTheJoins(tree, term, incoming) ? late : early).add(term);
    early.addAll(Pushdown.partsOfOrs(early, filterable(tree), scope(tree), parameters));
    final Built built = build(reorder(tree, early), early);
    final List<Expression> remaining = new ArrayList<>();
    final List<Conjunct> above = new ArrayList<>(built.remaining());
    above.addAll(late);
    for (final Conjunct term : Pushdown.inOrderOfCost(above, scope(tree), parameters))
      remaining.add(term.expression());
    return new Result(built.source(), remaining, once, constants);
  }

  /** Moves the terms that are tested once; constants are placed as they always were, and only listed. */
  private void takeTestedOnce(final Node node, final List<Conjunct> terms, final String clause, final List<Evaluable> once,
      final List<Evaluable> constants) {
    final ExpressionCompiler compiler = compiler(node);
    final String argumentOf = terms.size() < 2 ? clause : "AND";
    terms.removeIf(term -> {
      if (term.mentionsAny() || !fixed(term.expression()) && !ReadTwice.mayBeTestedOnce(term.expression()))
        return false;
      final Evaluable condition = compiler.compileFilter(term.expression(), argumentOf);
      // as in the WHERE of one table: a constant is also an IS NULL, an IN, or a BETWEEN over constants
      if (condition.isConstant() && condition.isPure() || fixed(term.expression())) {
        constants.add(condition);
        return false;
      }
      once.add(condition);
      return true;
    });
  }

  /** The same for the {@code ON} terms of the inner joins that no outer join is above. */
  private void takeTestedOnce(final Node node, final List<Evaluable> once, final List<Evaluable> constants) {
    if (node instanceof JoinNode join && join.type == TableReference.JoinType.INNER) {
      takeTestedOnce(join.left, once, constants);
      takeTestedOnce(join.right, once, constants);
      takeTestedOnce(join, join.on, "JOIN/ON", once, constants);
    }
  }

  /**
   * Whether an {@code EXISTS} on one table is tested on the rows of the joins and not on those of the table (fork issue #767): the joins
   * are likely to drop rows of the table, as another table has a condition, and they never make two rows of one, as each other table is
   * joined by a key of it. The other conditions are cheap, so they stay with their table. Not when one of them has a subquery that is no
   * {@code EXISTS}, which would then run for more rows, nor when no file can be written, as the join can need more memory.
   */
  private boolean isTestedAfterTheJoins(final Node tree, final Conjunct term, final List<Conjunct> incoming) {
    if (term.relations().size() != 1 || !Pushdown.isExists(term.expression()) || !(tree instanceof JoinNode top) || !isRun(top)
        || parameters.temporaryFiles() == null || !parameters.temporaryFiles().enabled())
      return false;
    final List<Node> others = new ArrayList<>();
    final List<Conjunct> terms = new ArrayList<>();
    flatten(top, others, terms);
    final RelationScope scope = scope(top);
    if (!bindAsWritten(terms, scope))
      return false;
    for (final Conjunct other : incoming)
      if (other.mentionsAny())
        terms.add(other);
    if (terms.stream().anyMatch(other -> !Pushdown.isExists(other.expression()) && ReadTwice.hasSubquery(other.expression())))
      return false;
    final Set<String> joined = new LinkedHashSet<>(term.relations());
    if (!others.removeIf(input -> input.relations().equals(joined)))
      return false;
    // another EXISTS says nothing: it may be tested after the joins too
    if (others.stream().allMatch(input -> ownTerms(input, terms).stream().allMatch(Pushdown::isExists)))
      return false;
    while (!others.isEmpty()) {
      final Node next = others.stream().filter(input -> input instanceof Leaf leaf && leaf.table != null
          && coversKey(leaf.table.table(), keyColumns(top, scope, leaf, joined, terms))).findFirst().orElse(null);
      if (next == null)
        return false;
      others.remove(next);
      joined.addAll(next.relations());
    }
    return true;
  }

  /** The conjunction of conditions as one, for a filter: it is {@code true} when every condition is. */
  public static Evaluable allOf(final List<Evaluable> conditions) {
    return Evaluable.All.of(conditions);
  }

  // ---- the tree ----

  /**
   * The scope of a node, one for each node: a statement compiles many expressions against the same node, and what the scope records
   * (the columns it was asked for) is read only from the scope of the {@code SELECT}, never from a scope of the join planner.
   */
  private RelationScope scope(final Node node) {
    if (node.scope == null)
      node.scope = new RelationScope(node.fields(), catalog, tables.subqueries(), node.outputs(), tables.outer());
    return node.scope;
  }

  private ExpressionCompiler compiler(final Node node) {
    return new ExpressionCompiler(scope(node), parameters);
  }

  /**
   * @param before the tables that an item that reads its left neighbours can read: the left input of its join, {@code null} for
   *               an item with none
   */
  private Node analyze(final TableReference reference, final Node before) {
    if (reference instanceof TableReference.Subquery subquery) {
      if (subquery.lateral() && before != null) {
        final RelationSource source = tables.lateral(subquery, compiler(before));
        if (source != null)
          return new Leaf(source, source.columns().get(0).relation(), (LateralRows) source, false);
      }
      final RelationSource source = tables.derived(subquery);
      return new Leaf(source, source.columns().get(0).relation());
    }
    if (reference instanceof TableReference.Function function) {
      // a function reads the tables before it with or without LATERAL; one that names no column is a table of its own
      final boolean reads = before != null && function.call().args().stream().anyMatch(ExpressionCompiler::readsColumns);
      final RelationSource source = tables.function(function, reads ? compiler(before)
          : new ExpressionCompiler(new RelationScope(List.of(), catalog, tables.subqueries(), null, tables.outer()), parameters));
      return new Leaf(source, source.columns().get(0).relation(), reads ? (LateralRows) source : null, true);
    }
    if (reference instanceof TableReference.Table table) {
      final RelationSource source = tables.table(table);
      final String name = source instanceof TableSource tableSource ? tableSource.table().name() : source.columns().get(0).relation();
      return new Leaf(source, table.alias() != null ? table.alias().value() : name);
    }
    final TableReference.Join written = (TableReference.Join) reference;
    final Node left = analyze(written.left(), null);
    final Node right = analyze(written.right(), left);
    final TableReference.Join join = written.natural() ? naturalAsUsing(written, left, right) : written;
    for (final String name : right.relations())
      if (left.relations().contains(name))
        throw PostgreSQLReferenceException.duplicateAlias(name);
    if (right instanceof Leaf leaf && leaf.lateral != null
        && (join.type() == TableReference.JoinType.RIGHT || join.type() == TableReference.JoinType.FULL))
      throw new PostgreSQLEvaluationException("42P10", "invalid reference to FROM-clause entry for table \""
          + left.relations().iterator().next() + "\". Hint: The combining JOIN type must be INNER or LEFT for a LATERAL"
          + " reference.");
    final JoinNode partial = new JoinNode(join.type(), left, right, List.of());
    final RelationScope scope = scope(partial);
    final List<Using> using = new ArrayList<>();
    final Expression condition = join.using().isEmpty() ? join.condition() : usingCondition(join, left, right, using);
    new ExpressionCompiler(scope, parameters).compileCondition(condition, join.using().isEmpty() ? "JOIN/ON" : "JOIN/USING");
    final List<Conjunct> on = new ArrayList<>();
    for (final Conjunct term : Pushdown.terms(OrFactoring.factor(condition), scope, parameters))
      if (!(term.expression() instanceof Expression.BooleanLiteral literal && literal.value()))
        on.add(term);
    // a term of ON filters the tables of an input that is not kept whole
    final Set<String> filterable = new LinkedHashSet<>();
    if (join.type() == TableReference.JoinType.INNER || join.type() == TableReference.JoinType.RIGHT)
      filterable.addAll(filterable(left));
    if (join.type() == TableReference.JoinType.INNER || join.type() == TableReference.JoinType.LEFT)
      filterable.addAll(filterable(right));
    on.addAll(Pushdown.partsOfOrs(on, filterable, scope, parameters));
    return new JoinNode(join.type(), left, right, on, using);
  }

  /** The relations of a node that a {@code WHERE} term above it can filter: those that no outer join below it fills with {@code NULL}. */
  private static Set<String> filterable(final Node node) {
    if (node instanceof Leaf leaf)
      return leaf.lateral == null ? leaf.relations() : Set.of();
    final JoinNode join = (JoinNode) node;
    final Set<String> out = new LinkedHashSet<>();
    if (join.type == TableReference.JoinType.INNER || join.type == TableReference.JoinType.LEFT)
      out.addAll(filterable(join.left));
    if (join.type == TableReference.JoinType.INNER || join.type == TableReference.JoinType.RIGHT)
      out.addAll(filterable(join.right));
    return out;
  }

  private static boolean listed(final Node node, final RelationSource.Output output) {
    final RelationSource.Field field = node.fields().get(output.index());
    return field.listed() && !field.hidden();
  }

  /**
   * {@code a NATURAL JOIN b} is {@code a JOIN b USING (c, ...)} over every column name that both sides have, in the order of the
   * left side, and a join on {@code true} when they have none (fork issue #498).
   */
  private static TableReference.Join naturalAsUsing(final TableReference.Join join, final Node left, final Node right) {
    final java.util.Set<String> onRight = new java.util.HashSet<>();
    // only the columns that `SELECT *` lists: the record id of a table is no column that PostgreSQL has
    for (final RelationSource.Output output : right.outputs())
      if (listed(right, output))
        onRight.add(output.name());
    final List<Name> common = new ArrayList<>();
    final java.util.Set<String> seen = new java.util.HashSet<>();
    for (final RelationSource.Output output : left.outputs())
      if (listed(left, output) && onRight.contains(output.name()) && seen.add(output.name()))
        common.add(new Name(join.position(), output.name(), true));
    return common.isEmpty() ? new TableReference.Join(join.position(), join.left(), join.type(), join.right(), join.condition())
        : new TableReference.Join(join.position(), join.left(), join.type(), join.right(), null, common);
  }

  /**
   * {@code JOIN ... USING (a, b)}: the columns must be in both inputs (SQLSTATE {@code 42703}), once in each ({@code 42702}), and
   * their types must have a common type ({@code 42804}). The condition is the equality of each pair, written with the relation of
   * each column so that it reads the same whatever else is in scope; the merged column of each pair goes to {@code using}.
   */
  private Expression usingCondition(final TableReference.Join join, final Node left, final Node right, final List<Using> using) {
    Expression condition = null;
    for (final Name name : join.using()) {
      final int leftOutput = usingOutput(name, left, "left");
      final int rightOutput = usingOutput(name, right, "right");
      final RelationSource.Output leftColumn = left.outputs().get(leftOutput);
      final RelationSource.Output rightColumn = right.outputs().get(rightOutput);
      final PgType type = SetTypes.resolve(leftColumn.type(), rightColumn.type(), "JOIN/USING");
      final String typeName = leftColumn.type() == type ? leftColumn.typeName()
          : rightColumn.type() == type ? rightColumn.typeName() : type.typeName();
      using.add(new Using(name.value(), leftOutput, rightOutput, type, typeName,
          leftColumn.type() == rightColumn.type() ? TypeModifiers.common(leftColumn.modified(), rightColumn.modified()) : null));
      final Expression equal = new Expression.BinaryOp(name.position(), Expression.BinaryOperator.EQUAL,
          columnOf(left, leftColumn, name), columnOf(right, rightColumn, name));
      condition = condition == null ? equal
          : new Expression.BinaryOp(name.position(), Expression.BinaryOperator.AND, condition, equal);
    }
    return condition;
  }

  private static Expression.ColumnRef columnOf(final Node node, final RelationSource.Output output, final Name name) {
    final RelationSource.Field field = node.fields().get(output.index());
    return new Expression.ColumnRef(name.position(), List.of(new Name(name.position(), field.relation(), true)),
        new Name(name.position(), field.name(), true));
  }

  /** The position of the column among the outputs of one side of a {@code USING} join. */
  private static int usingOutput(final Name name, final Node side, final String which) {
    for (int pass = 0; pass < 2; pass++) {
      final List<Integer> matches = new ArrayList<>();
      final List<RelationSource.Output> outputs = side.outputs();
      for (int i = 0; i < outputs.size(); i++)
        if (pass == 0 ? outputs.get(i).name().equals(name.value())
            : !name.quoted() && outputs.get(i).name().equalsIgnoreCase(name.value()))
          matches.add(i);
      if (matches.size() == 1)
        return matches.get(0);
      if (matches.size() > 1)
        throw new PostgreSQLEvaluationException("42702",
            "common column name \"" + name.value() + "\" appears more than once in " + which + " table");
      if (name.quoted())
        break;
    }
    throw new PostgreSQLEvaluationException("42703",
        "column \"" + name.value() + "\" specified in USING clause does not exist in " + which + " table");
  }

  // ---- the order of a run of INNER joins (fork issue #682) ----

  /** Whether a join is part of a run: an {@code INNER} join without {@code USING} whose right input reads no table before it. */
  private static boolean isRun(final JoinNode join) {
    return join.type == TableReference.JoinType.INNER && join.using.isEmpty()
        && !(join.right instanceof Leaf leaf && leaf.lateral != null);
  }

  /**
   * The tree with the inputs of every maximal run of {@code INNER} joins in the order of {@link JoinOrder}. An outer join, a join
   * with {@code USING} or {@code NATURAL}, and a {@code LATERAL} item stay where they are written, and so does everything that a
   * lateral item reads (the slots it reads are those of the left input as written).
   *
   * @param incoming the {@code WHERE} terms that can reach this node, for the estimates and the links
   */
  private Node reorder(final Node node, final List<Conjunct> incoming) {
    if (!(node instanceof JoinNode join))
      return node;
    if (isRun(join))
      return reorderRun(join, incoming);
    if (join.right instanceof Leaf leaf && leaf.lateral != null)
      return join;
    final TableReference.JoinType type = join.type;
    final boolean toLeft = type == TableReference.JoinType.INNER || type == TableReference.JoinType.LEFT;
    final boolean toRight = type == TableReference.JoinType.INNER || type == TableReference.JoinType.RIGHT;
    final Node left = reorder(join.left, toLeft ? incoming : List.of());
    final Node right = reorder(join.right, toRight ? incoming : List.of());
    return left == join.left && right == join.right ? join : new JoinNode(type, left, right, join.on, join.using);
  }

  private static void flatten(final Node node, final List<Node> inputs, final List<Conjunct> on) {
    if (node instanceof JoinNode join && isRun(join)) {
      flatten(join.left, inputs, on);
      flatten(join.right, inputs, on);
      on.addAll(join.on);
    } else
      inputs.add(node);
  }

  private Node reorderRun(final JoinNode top, final List<Conjunct> incoming) {
    final List<Node> inputs = new ArrayList<>();
    final List<Conjunct> on = new ArrayList<>();
    flatten(top, inputs, on);
    final List<Node> changed = new ArrayList<>(inputs.size());
    boolean same = true;
    for (final Node input : inputs) {
      final Node moved = reorder(input, incoming);
      same &= moved == input;
      changed.add(moved);
    }
    final Set<String> relations = top.relations();
    final List<Conjunct> terms = new ArrayList<>(on);
    for (final Conjunct term : incoming)
      if (term.mentionsAny() && term.within(relations))
        terms.add(term);
    int[] order = null;
    // a walk goes on from the left input only, so ( ) around later tables would end it, although the order is the one written
    boolean leftDeep = true;
    // a join of two tables chooses the table to build by itself, but it walks from its left input only
    final boolean edges = traversalRule && inputs.stream()
        .anyMatch(input -> input instanceof Leaf leaf && leaf.table != null && leaf.table.table().kind() == Table.Kind.EDGE);
    if ((inputs.size() >= 3 || edges) && movable(inputs, on) && bindAsWritten(on, scope(top))) {
      final List<Reach> reaches = inputs.stream().map(input -> reach(input, ownTerms(input, terms))).toList();
      final BitSet starts = edges ? walkStarts(top, inputs, reaches, terms) : new BitSet();
      if (inputs.size() >= 3 || !starts.isEmpty())
        order = chooseOrder(top, inputs, reaches, terms, starts);
      leftDeep = starts.isEmpty() || isLeftDeep(top);
    }
    if (order == null && inputs.size() == 2 && namesFewRows(top, inputs, terms) && movable(inputs, on) && bindAsWritten(on, scope(top)))
      order = new int[] { 1, 0 };
    if (order == null || leftDeep && JoinOrder.identity(order)) {
      if (same)
        return top;
      final Iterator<Node> next = changed.iterator();
      return replaceInputs(top, next);
    }
    return leftDeep(changed, order, on);
  }

  /**
   * Whether the second of two inputs has few rows by its {@code LIMIT}, and each of them can look up its rows of the first one, a table
   * that would be read to its end (fork issue #947): {@code UPDATE job ... FROM next WHERE job.id = next.id}. An index lookup reads the
   * right input, so {@code next} goes to the left.
   */
  private boolean namesFewRows(final JoinNode top, final List<Node> inputs, final List<Conjunct> terms) {
    if (!(inputs.get(0) instanceof Leaf large) || large.table == null || !(inputs.get(1) instanceof Leaf few))
      return false;
    final long most = few.source.mostRows();
    if (most < 0 || most > tableRows(large.table) / 8 || reach(large, ownTerms(large, terms)).lookup())
      return false;
    final Set<String> tied = keyColumns(top, scope(top), large, few.relations(), terms);
    return large.table.indexedProperties().stream()
        .anyMatch(index -> large.table.table().columns().stream().anyMatch(column -> index.properties().get(0).equals(column.property())
            && tied.contains(column.name())));
  }

  private static boolean isLeftDeep(final Node node) {
    return !(node instanceof JoinNode join && isRun(join))
        || !(join.right instanceof JoinNode right && isRun(right)) && isLeftDeep(join.left);
  }

  private static Node replaceInputs(final Node node, final Iterator<Node> inputs) {
    if (node instanceof JoinNode join && isRun(join)) {
      final Node left = replaceInputs(join.left, inputs);
      final Node right = replaceInputs(join.right, inputs);
      return new JoinNode(join.type, left, right, join.on, join.using);
    }
    return inputs.next();
  }

  /**
   * Whether the order of the run may change. Not with a function in {@code FROM}, nor a condition that mentions no relation (a
   * constant or a volatile call would be evaluated at another join).
   */
  private static boolean movable(final List<Node> inputs, final List<Conjunct> on) {
    for (final Conjunct term : on)
      if (!term.mentionsAny())
        return false;
    for (final Node input : inputs)
      if (input instanceof Leaf leaf && leaf.function)
        return false;
    return true;
  }

  /**
   * How the own conditions of an input reach its rows, found once for a run.
   *
   * @param lookup whether they are a lookup of its table by an index or by the record id: the access path that {@link #leafSource} takes
   * @param found  the rows of that lookup, {@code -1} when there is none or it finds {@link #MAX_COUNTED_ROWS} rows or more
   * @param named  the most rows that a key names (see {@link #boundKey}), 0 when none does. A list of them is no lookup
   */
  private record Reach(boolean lookup, long found, long named) {
  }

  /**
   * In a correlated subquery the columns of the outer row are constants, so a table that the outer row ties to a few rows has a lookup
   * here too (fork issue #683). No subquery in a condition is planned for this.
   */
  private Reach reach(final Node input, final List<Expression> own) {
    if (own.isEmpty() || !(input instanceof Leaf leaf) || leaf.table == null)
      return new Reach(false, -1L, 0L);
    final TableSource source = tables.narrow(leaf.table, own, compiler(leaf));
    narrowed.put(leaf, new Narrowed(own, source));
    final long rows = source.access() == TableSource.Access.ID ? 1L : source.lookupRows(MAX_COUNTED_ROWS);
    final Expression key = boundKey(leaf, own);
    return new Reach(source.access() != TableSource.Access.SCAN, rows < MAX_COUNTED_ROWS ? rows : -1L,
        key == null ? 0L : key instanceof Expression.InList list ? list.values().size() : 1L);
  }

  /** The inputs from which a walk can start: tables whose rows a key names, with an input that is the next step from there. */
  private BitSet walkStarts(final JoinNode top, final List<Node> inputs, final List<Reach> reaches, final List<Conjunct> terms) {
    final BitSet starts = new BitSet();
    final RelationScope scope = scope(top);
    for (int i = 0; i < inputs.size(); i++) {
      final Node input = inputs.get(i);
      // from an edge whose ends refer to keys the vertices are joined by value
      if (reaches.get(i).named() > 0 && ((Leaf) input).table.table().columns().stream().allMatch(column -> column.endKey() == null)
          && IntStream.range(0, inputs.size()).anyMatch(next -> walks(top, scope, inputs.get(next), reaches.get(next), input.relations(), terms)))
        starts.set(i);
    }
    return starts;
  }

  /**
   * Whether a condition makes the input the next step of a walk from a bound start that has come to {@code joined}: an edge table by
   * an end that is a vertex there, or the vertex table at the end of an edge there. {@link #joinSource} plans these joins as steps.
   */
  private boolean walks(final JoinNode top, final RelationScope scope, final Node input, final Reach reach, final Set<String> joined,
      final List<Conjunct> terms) {
    if (!(input instanceof Leaf leaf) || leaf.table == null)
      return false;
    for (final Conjunct term : terms)
      if (term.expression() instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.EQUAL) {
        final Located left = located(top, scope, op.left());
        final Located right = located(top, scope, op.right());
        if (left == null || right == null)
          continue;
        final Located own = left.table() == leaf.table ? left : right;
        final Located other = own == left ? right : left;
        if (own.table() == leaf.table && joined.contains(other.table().relation()) && (isWalkedFrom(leaf.table, own.column(), other)
            // a table with a lookup of its own is read by that and not by the edge, which ends the walk
            || !reach.lookup() && isEnd(other) && isFarEnd(other.column(), own.column(), leaf.table.table())))
          return true;
      }
    return false;
  }

  private static Located located(final JoinNode top, final RelationScope scope, final Expression expression) {
    return expression instanceof Expression.ColumnRef reference && scope.column(reference) instanceof Evaluable.Slot slot
        ? top.locate(slot.index()) : null;
  }

  /**
   * Whether every {@code ON} term names the same columns in the scope of the whole run as in the scope of its own join. A name without
   * a table that a later table has too is ambiguous there, and one that its join took from the query around it would be the later
   * table's: such a run is left as written.
   */
  private boolean bindAsWritten(final List<Conjunct> on, final RelationScope scope) {
    for (final Conjunct term : on)
      try {
        if (!Pushdown.relations(term.expression(), scope, parameters).equals(term.relations()))
          return false;
      } catch (final PostgreSQLCatalogException ambiguous) {
        return false;
      }
    return true;
  }

  /** The conditions that mention only the relations of the input. */
  private static List<Expression> ownTerms(final Node input, final List<Conjunct> terms) {
    final List<Expression> own = new ArrayList<>();
    for (final Conjunct term : terms)
      if (term.mentionsAny() && term.within(input.relations()))
        own.add(term.expression());
    return own;
  }

  private int[] chooseOrder(final JoinNode top, final List<Node> inputs, final List<Reach> reaches,
      final List<Conjunct> terms, final BitSet starts) {
    final JoinOrder.Input[] sized = new JoinOrder.Input[inputs.size()];
    // whether a large table is read without a small start: then a sample of a small one, too, costs little beside the statement
    boolean readsLarge = false;
    boolean startsSmall = false;
    for (int i = 0; i < sized.length; i++) {
      final Node input = inputs.get(i);
      final long full = rowsOf(input);
      final Leaf leaf = input instanceof Leaf table && table.table != null ? table : null;
      final Reach reach = reaches.get(i);
      if (ownTerms(input, terms).isEmpty())
        sized[i] = new JoinOrder.Input(input.relations(), full, full);
      else if (reach.found() >= 0 || reach.named() > 0) {
        final boolean counted = reach.found() >= 0;
        // the rows are no more than the keys named, whichever condition the lookup is of
        final long most = reach.named() > 0 ? Math.min(reach.named(), full) : full;
        sized[i] = new JoinOrder.Input(input.relations(), Math.max(1L, counted ? Math.min(reach.found(), most) : most), full, counted,
            counted ? Math.max(1L, reach.found()) : full);
        startsSmall = true;
      }
      readsLarge |= leaf != null && full >= SAMPLED_FROM;
    }
    for (int i = 0; i < sized.length; i++)
      if (sized[i] == null) {
        final Node input = inputs.get(i);
        final long full = rowsOf(input);
        final long rows = input instanceof Leaf leaf && leaf.table != null
            ? kept(full, share(leaf, ownTerms(input, terms), readsLarge && !startsSmall)) : Math.max(1L, full / 4);
        // a lookup that finds too many rows to count them
        final long read = reaches.get(i).lookup() ? Math.min(full, Math.max(MAX_COUNTED_ROWS, rows)) : full;
        sized[i] = new JoinOrder.Input(input.relations(), rows, full, false, read);
      }
    final List<JoinOrder.Input> sizes = List.of(sized);
    final List<Set<String>> links = new ArrayList<>();
    for (final Conjunct term : terms)
      if (term.relations().size() > 1)
        links.add(term.relations());
    final RelationScope scope = scope(top);
    return JoinOrder.order(sizes, links, new JoinOrder.Keys() {
      @Override
      public boolean unique(final int input, final Set<String> joined) {
        return tiesKey(inputs.get(input), joined);
      }

      @Override
      public int referred(final int input, final Set<String> joined) {
        for (int i = 0; i < inputs.size(); i++)
          if (joined.containsAll(inputs.get(i).relations()) && tiesKey(inputs.get(i), inputs.get(input).relations()))
            return i;
        return -1;
      }

      @Override
      public boolean startsWalk(final int input) {
        return starts.get(input);
      }

      @Override
      public boolean mayScanInstead(final int input, final int first) {
        // a scan of lightweight edges is itself a walk, from all vertices, so the edges of the first step have to be records; edges of
        // further steps are walked or scanned as the order says (fork issue #878)
        return starts.get(input) && reaches.get(input).named() > SHORT_LIST && !(inputs.get(first) instanceof Leaf leaf
            && leaf.table != null && leaf.table.table().edgeScan() == Table.EdgeScan.VERTEX_WALK);
      }

      @Override
      public boolean scanMustReadFewer() {
        // with lightweight edges further on, a walked edge that counts for ten chooses the scan where it reads more records
        return inputs.stream().anyMatch(other -> other instanceof Leaf leaf && leaf.table != null
            && leaf.table.table().edgeScan() == Table.EdgeScan.VERTEX_WALK);
      }

      @Override
      public boolean walks(final int input, final Set<String> joined) {
        return JoinPlanner.this.walks(top, scope, inputs.get(input), reaches.get(input), joined, terms);
      }

      private boolean tiesKey(final Node node, final Set<String> others) {
        return node instanceof Leaf leaf && leaf.table != null
            && leaf.table.table().isUniqueOver(keyColumns(top, scope, leaf, others, terms));
      }
    });
  }

  private static long kept(final long rows, final double share) {
    return Math.max(1L, (long) (rows * share));
  }

  /**
   * The share of the rows of a table that its own conditions keep: from a sample of a large table, or of any when {@code small}, else a
   * guess.
   */
  private double share(final Leaf leaf, final List<Expression> own, final boolean small) {
    // a statement that is only described has no values for its parameters, and does not run
    if (parameters.isDescribing())
      return GUESSED_SHARE;
    final Sampled key = new Sampled(leaf.table.table().name(), leaf.table.only(), new HashSet<>(own));
    Double share = tables.shares().get(key);
    if (share == null) {
      if (!small && tableRows(leaf.table) < SAMPLED_FROM)
        return GUESSED_SHARE;
      share = sampledShare(leaf, own);
      tables.shares().put(key, share);
    }
    return share;
  }

  private double sampledShare(final Leaf leaf, final List<Expression> own) {
    final List<Evaluable> plain = new ArrayList<>();
    final BitSet columns = new BitSet();
    for (final Expression term : own)
      if (!ReadTwice.hasSubquery(term))
        try {
          // without the query around it, whose row is not there yet: a condition that reads it does not compile
          final RelationScope asked = new RelationScope(leaf.fields(), catalog, tables.subqueries(), leaf.outputs(), null);
          final Evaluable condition = new ExpressionCompiler(asked, parameters).compileFilter(term, "WHERE");
          if (condition.isPure() && leaf.table.canSample(asked.usedColumns())) {
            plain.add(condition);
            columns.or(asked.usedColumns());
          }
        } catch (final RuntimeException e) {
          // it is compiled again for the plan, which raises what is an error
        }
    final double sampled = plain.isEmpty() ? -1 : leaf.table.withScanFilter(allOf(plain), columns).sampledShare();
    if (sampled < 0)
      return GUESSED_SHARE;
    return plain.size() == own.size() ? sampled : sampled * GUESSED_SHARE;
  }

  /** The estimated rows of an input before its conditions: the type count of a table, a constant for anything else. */
  private long rowsOf(final Node input) {
    if (input instanceof Leaf leaf)
      return leaf.table != null ? Math.max(1L, tableRows(leaf.table)) : guessed(leaf.source);
    final JoinNode join = (JoinNode) input;
    return Math.max(rowsOf(join.left), rowsOf(join.right));
  }

  /** The columns of the table that an equality ties to an expression over the relations {@code joined} alone. */
  private Set<String> keyColumns(final JoinNode top, final RelationScope scope, final Leaf leaf, final Set<String> joined,
      final List<Conjunct> terms) {
    final Set<String> columns = new java.util.HashSet<>();
    for (final Conjunct term : terms) {
      // a term with a volatile function is tested for each pair of rows, and one row can pass it with several others
      if (!(term.expression() instanceof Expression.BinaryOp op) || op.operator() != Expression.BinaryOperator.EQUAL
          || ReadTwice.callsVolatile(op))
        continue;
      keyColumn(top, scope, leaf, joined, op.left(), op.right(), columns);
      keyColumn(top, scope, leaf, joined, op.right(), op.left(), columns);
    }
    return columns;
  }

  private void keyColumn(final JoinNode top, final RelationScope scope, final Leaf leaf, final Set<String> joined,
      final Expression column, final Expression other, final Set<String> columns) {
    if (!(column instanceof Expression.ColumnRef reference) || !(scope.column(reference) instanceof Evaluable.Slot slot))
      return;
    final Located located = top.locate(slot.index());
    if (located == null || located.table() != leaf.table)
      return;
    final Set<String> tied = Pushdown.relationsOfOperand(other, scope, parameters);
    if (!tied.isEmpty() && joined.containsAll(tied))
      columns.add(located.column().name());
  }

  /**
   * Whether the columns hold all the columns of the primary key, of a unique key, or the record id. This is for what has to hold for
   * certain, such as testing an {@code EXISTS} after a join: an estimate asks {@link Table#isUniqueOver}, which also counts an index.
   */
  private static boolean coversKey(final Table table, final Set<String> columns) {
    if (table.primaryKey() != null && columns.containsAll(table.primaryKey().columns()))
      return true;
    for (final Table.Key key : table.uniqueKeys())
      if (columns.containsAll(key.columns()))
        return true;
    for (final String name : columns)
      if (table.keyOn(List.of(name)) != null)
        return true;
    return false;
  }

  /**
   * The inputs as a left deep chain of {@code INNER} joins in {@code order}. Each condition of the run is the match condition of the
   * first join that has all the relations it mentions. The columns of {@code SELECT *} stay in the order the inputs were written.
   */
  private static Node leftDeep(final List<Node> inputs, final int[] order, final List<Conjunct> on) {
    final int[] offsets = new int[inputs.size()];
    int next = 0;
    for (final int position : order) {
      offsets[position] = next;
      next += inputs.get(position).fields().size();
    }
    final List<RelationSource.Output> written = new ArrayList<>();
    for (int position = 0; position < inputs.size(); position++)
      for (final RelationSource.Output output : inputs.get(position).outputs())
        written.add(new RelationSource.Output(output.name(), offsets[position] + output.index(), output.type(), output.typeName(),
            output.modified()));
    final List<Conjunct> rest = new ArrayList<>(on);
    final Set<String> joined = new LinkedHashSet<>(inputs.get(order[0]).relations());
    Node current = inputs.get(order[0]);
    for (int step = 1; step < order.length; step++) {
      final Node right = inputs.get(order[step]);
      joined.addAll(right.relations());
      final List<Conjunct> matching = new ArrayList<>();
      for (final Iterator<Conjunct> it = rest.iterator(); it.hasNext(); ) {
        final Conjunct term = it.next();
        if (joined.containsAll(term.relations())) {
          matching.add(term);
          it.remove();
        }
      }
      current = new JoinNode(TableReference.JoinType.INNER, current, right, matching, List.of(),
          step == order.length - 1 ? List.copyOf(written) : null);
    }
    return current;
  }

  private Built build(final Node node, final List<Conjunct> incoming) {
    if (node instanceof Leaf leaf)
      return new Built(leafSource(leaf, incoming), List.of());
    final JoinNode join = (JoinNode) node;
    final Pushdown.Placement placement = Pushdown.place(join.type, join.left.relations(), join.right.relations(), incoming,
        join.on);
    final RelationSource left = withRemaining(join.left, build(join.left, placement.toLeft()));
    if (join.right instanceof Leaf leaf && leaf.lateral != null)
      // the terms of the right input are tested on the rows of each left row (fork issue #243)
      return new Built(new LateralSource(left, leaf.source, leaf.lateral, conditionOf(leaf, placement.toRight(), "WHERE"),
          conditionOf(join, placement.matching(), "JOIN/ON"), join.type == TableReference.JoinType.LEFT, join.fields(),
          join.outputs()), placement.above());
    final RelationSource right = withRemaining(join.right, build(join.right, placement.toRight()));
    if (join.type != TableReference.JoinType.INNER)
      return new Built(joinSource(join, left, right, placement.matching()), placement.above());
    // An EXISTS is applied above an inner join, where it is a step that can write files (fork issue #716): one over both sides
    // from the start, and one of the right side when the join would test it row by row, as an expression. Both are applied
    // here, so a term of ON is never lost and never moves above an outer join. So is a comparison with a correlated subquery.
    final List<Conjunct> matching = new ArrayList<>();
    final List<Conjunct> lifted = new ArrayList<>();
    for (final Conjunct term : placement.matching())
      (Pushdown.isExists(term.expression()) || Pushdown.comparesWithSubquery(term.expression(), scope(join), parameters)
          ? lifted : matching).add(term);
    RelationSource joined = joinSource(join, left, right, matching);
    if (joined instanceof JoinSource source && source.readsRightByRow()) {
      final List<Conjunct> pushed = new ArrayList<>();
      final List<Conjunct> taken = new ArrayList<>();
      for (final Conjunct term : placement.toRight())
        (Pushdown.isExists(term.expression()) ? taken : pushed).add(term);
      if (!taken.isEmpty()) {
        joined = joinSource(join, left, withRemaining(join.right, build(join.right, pushed)), matching);
        lifted.addAll(taken);
      }
    }
    return new Built(lifted.isEmpty() ? joined : filtered(join, joined, lifted), placement.above());
  }

  /** The terms compiled over the rows of a node, as one condition, {@code null} for no term. */
  private Evaluable conditionOf(final Node node, final List<Conjunct> terms, final String clause) {
    if (terms.isEmpty())
      return null;
    final ExpressionCompiler compiler = compiler(node);
    final List<Evaluable> conditions = new ArrayList<>(terms.size());
    for (final Conjunct term : Pushdown.inOrderOfCost(terms, scope(node), parameters))
      conditions.add(compiler.compileFilter(term.expression(), clause));
    return allOf(conditions);
  }

  /** The rows of a child, with the terms its own subtree could not take applied to its output. */
  private RelationSource withRemaining(final Node node, final Built built) {
    return built.remaining().isEmpty() ? built.source() : filtered(node, built.source(), built.remaining());
  }

  private RelationSource leafSource(final Leaf leaf, final List<Conjunct> pushed) {
    if (leaf.table == null) {
      // not a part of an OR, which may raise an error that the rest of the OR guards it from
      final RelationSource source = tables.within(leaf.source,
          pushed.stream().filter(term -> !term.derived()).map(Conjunct::expression).toList(), scope(leaf));
      return pushed.isEmpty() ? source : filtered(leaf, source, pushed);
    }
    if (pushed.isEmpty())
      return leaf.source;
    final List<Expression> terms = new ArrayList<>();
    for (final Conjunct term : pushed)
      terms.add(term.expression());
    final Narrowed known = narrowed.get(leaf);
    final RelationSource source = filtered(leaf, known != null && known.terms().equals(terms) ? known.source()
        : tables.narrow(leaf.table, terms, compiler(leaf)), pushed);
    if (traversalRule) {
      final Expression key = boundKey(leaf, terms);
      if (key != null)
        boundStarts.put(source, key);
    }
    return source;
  }

  // ---- the bound start (fork issue #52) ----

  /**
   * The term that binds the rows of a table to the rows of a key, the one with the fewest keys, or {@code null} when no term of
   * {@code terms} does:
   * {@code key = constant} (either side) or {@code key IN (constant, ...)}, where the key is a column that is alone a primary key
   * or a unique key of the table, and a constant is a literal, a parameter, a column of the outer row of a subquery (fork
   * issue #726), or an expression of them.
   */
  private Expression boundKey(final Leaf leaf, final List<Expression> terms) {
    final ExpressionCompiler compiler = compiler(leaf);
    Expression fewest = null;
    int keys = Integer.MAX_VALUE;
    for (final Expression term : terms) {
      boolean bound = false;
      if (term instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.EQUAL)
        bound = (isKey(leaf, op.left(), compiler) && isConstant(op.right(), compiler))
            || (isKey(leaf, op.right(), compiler) && isConstant(op.left(), compiler));
      else if (term instanceof Expression.InList in && !in.negated() && isKey(leaf, in.operand(), compiler)) {
        bound = true;
        for (final Expression value : in.values())
          bound &= isConstant(value, compiler);
      }
      final int named = term instanceof Expression.InList in ? in.values().size() : 1;
      // the one that names the fewest keys: the others only drop rows of it (fork issue #878)
      if (bound && named < keys) {
        fewest = term;
        keys = named;
      }
    }
    return fewest;
  }

  /** The text of the term that binds a start, for the plan line: without its outer parentheses, and cut at 80 characters. */
  private static String startText(final Expression term) {
    final String text = AstPrinter.print(term);
    final String bare = text.startsWith("(") && text.endsWith(")") ? text.substring(1, text.length() - 1) : text;
    return bare.length() > 80 ? bare.substring(0, 77) + "..." : bare;
  }

  /** Whether the expression is a column of the table that is a primary key or a unique key of the table alone. */
  private static boolean isKey(final Leaf leaf, final Expression expression, final ExpressionCompiler compiler) {
    if (!(expression instanceof Expression.ColumnRef) || !(compiler.compile(expression) instanceof Evaluable.Slot slot))
      return false;
    final Table table = leaf.table.table();
    return table.keyOn(List.of(table.columns().get(slot.index()).name())) != null;
  }

  /**
   * Whether the expression is a constant of the statement: made of literals, parameters, columns, operators and casts only (a
   * subquery or a function call is never taken for one, so the check plans nothing twice) and constant once compiled. A column
   * compiles to a constant when it is one of the outer row: a subquery is planned again for each outer row, with the values of that row.
   */
  private static boolean isConstant(final Expression expression, final ExpressionCompiler compiler) {
    return fixed(expression, true) && compiler.compile(expression).isConstant();
  }

  /** Whether an expression is made of literals, parameters, operators, and casts only. */
  public static boolean fixed(final Expression expression) {
    return fixed(expression, false);
  }

  private static boolean fixed(final Expression expression, final boolean withColumns) {
    return switch (expression) {
      case Expression.ColumnRef e -> withColumns;
      case Expression.IntegerLiteral e -> true;
      case Expression.DecimalLiteral e -> true;
      case Expression.StringLiteral e -> true;
      case Expression.BooleanLiteral e -> true;
      case Expression.NullLiteral e -> true;
      case Expression.ParameterRef e -> true;
      case Expression.UnaryOp e -> fixed(e.operand(), withColumns);
      case Expression.BinaryOp e -> fixed(e.left(), withColumns) && fixed(e.right(), withColumns);
      case Expression.Cast e -> fixed(e.operand(), withColumns);
      default -> false;
    };
  }

  /**
   * The term that binds the start of a join whose left input is {@code left}, {@code null} when the start is not
   * bound: the left input is a table restricted to the rows of a key, or a walk that began there, under any filters.
   */
  private Expression boundStart(final RelationSource left) {
    RelationSource current = left;
    while (true) {
      final Expression key = boundStarts.get(current);
      if (key != null)
        return key;
      if (current instanceof FilteredSource filteredSource)
        current = filteredSource.inner();
      else
        return null;
    }
  }

  private RelationSource filtered(final Node node, final RelationSource source, final List<Conjunct> asPlaced) {
    final List<Conjunct> terms = Pushdown.inOrderOfCost(asPlaced, scope(node), parameters);
    final ExpressionCompiler compiler = compiler(node);
    final List<Evaluable> conditions = new ArrayList<>();
    final List<Expression> expressions = new ArrayList<>();
    final Set<String> relations = new LinkedHashSet<>();
    for (final Conjunct term : terms) {
      conditions.add(filterOf(term, compiler));
      expressions.add(term.expression());
      relations.addAll(term.relations());
    }
    final Collection<String> named = relations.isEmpty() ? node.relations() : relations;
    // a lookup reads fewer rows than a sample, and its estimate is as good
    final long rows = node instanceof Leaf leaf && source instanceof TableSource read && read.access() == TableSource.Access.SCAN
        ? kept(tableRows(leaf.table), share(leaf, expressions, false)) : Math.max(1L, estimate(source) / 4);
    if (node instanceof Leaf && source instanceof TableSource table && table.access() == TableSource.Access.SCAN) {
      final RelationScope asked = scope(node).unused();
      final ExpressionCompiler apart = new ExpressionCompiler(asked, parameters);
      final ScanTerms split = ScanTerms.of(conditions, i -> filterOf(terms.get(i), apart));
      if (split.scanned() != null)
        return new FilteredSource(source, allOf(conditions), named, expressions, rows,
            table.withScanFilter(split.scanned(), asked.usedColumns()), split.rest());
    }
    return new FilteredSource(source, allOf(conditions), named, expressions, rows);
  }

  private static Evaluable filterOf(final Conjunct term, final ExpressionCompiler compiler) {
    final Evaluable condition = compiler.compileFilter(term.expression(), "WHERE");
    return term.derived() ? new DerivedFilter(condition) : condition;
  }

  // ---- one join ----

  private RelationSource joinSource(final JoinNode join, final RelationSource left, final RelationSource right,
      final List<Conjunct> matching) {
    final RelationScope nodeScope = scope(join);
    final ExpressionCompiler leftCompiler = compiler(join.left);
    final ExpressionCompiler rightCompiler = compiler(join.right);
    final ExpressionCompiler nodeCompiler = new ExpressionCompiler(nodeScope, parameters);

    final List<Candidate> candidates = new ArrayList<>();
    final List<Conjunct> others = new ArrayList<>();
    // a join that writes files computes a key again for each time a row is read back, so the key must stay what it was
    boolean keyMayChange = false;
    for (final Conjunct term : matching) {
      final Candidate candidate = asKey(term, join, nodeScope, leftCompiler, rightCompiler, nodeCompiler);
      if (candidate != null) {
        candidates.add(candidate);
        keyMayChange |= ReadTwice.mayChange(term.expression());
      } else
        others.add(term);
    }
    final List<Evaluable> residuals = new ArrayList<>();
    for (final Conjunct term : Pushdown.inOrderOfCost(others, nodeScope, parameters))
      residuals.add(nodeCompiler.compileFilter(term.expression(), "JOIN/ON"));
    final List<JoinSource.Key> keys = new ArrayList<>();
    for (final Candidate candidate : candidates)
      keys.add(candidate.key());
    final Evaluable residual = residuals.isEmpty() ? null : allOf(residuals);
    // PostgreSQL refuses a FULL join whose condition has no equality to hash or merge on; a condition that is only true has none to
    // refuse, and the join is the nested loop with flags
    if (join.type == TableReference.JoinType.FULL && keys.isEmpty() && !matching.isEmpty())
      throw new com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException(
          "FULL JOIN is only supported with merge-joinable or hash-joinable join conditions");

    final long leftRows = estimate(left);
    final long rightRows = estimate(right);
    final JoinSupport found = support(join, candidates);
    final boolean inner = join.type == TableReference.JoinType.INNER;
    // an index nested loop and a walk read the right input for each left row: only a join that keeps no unmatched right row
    final boolean probesRight = join.type == TableReference.JoinType.INNER || join.type == TableReference.JoinType.LEFT;

    // fork issue #52: the rule applies only where the start of the join is a small set that the statement names
    final Expression start = traversalRule ? boundStart(left) : null;
    JoinSource.Strategy strategy = strategyOf(keys);
    JoinSource.IndexProbe probe = null;
    JoinSource.Traversal traversal = null;
    boolean buildLeft = false;
    // the shape of a walk is there (the first hop, or the read of the far end of an edge) and only the start decides
    boolean walkShape = false;
    if (strategy == JoinSource.Strategy.HASH && traversalRule && probesRight) {
      traversal = traversal(join, right, candidates);
      if (traversal != null) {
        walkShape = true;
        if (start != null)
          strategy = JoinSource.Strategy.TRAVERSE;
        else
          traversal = null;
      }
    }
    if (strategy == JoinSource.Strategy.HASH) {
      probe = probesRight ? indexProbe(join, left, right, candidates, leftRows, start != null, !keyMayChange) : null;
      if (probe != null)
        strategy = JoinSource.Strategy.INDEX_NESTED_LOOP;
      else
        // LEFT builds the right input and probes with the preserved left one, and RIGHT is its mirror. When the side to build is large
        // and the preserved one is a smaller table, they build that one, as INNER and FULL do. The rows of a table are counted; those of
        // a subquery or of a join are a guess, and if they were many, they would be kept in memory instead of streamed
        buildLeft = switch (join.type) {
        case LEFT -> isTable(left) && rightRows >= SAMPLED_FROM && leftRows < rightRows;
        case RIGHT -> !isTable(right) || leftRows < SAMPLED_FROM || leftRows <= rightRows;
        default -> leftRows < rightRows;
        };
      walkShape |= traversalRule && probesRight && readsFarEnd(join, right, candidates);
    }
    // support() knows an index of one column; a lookup by the first columns of an index is one too
    final JoinSupport support = probe != null && !found.supported() ? new JoinSupport(JoinSupport.Kind.INDEX,
        "the index of " + probe.table().table().name() + " that the join reads it by") : found;
    final Located followed = strategy == JoinSource.Strategy.INDEX_NESTED_LOOP ? edgeEnd(join, candidates.get(probe.key())) : null;
    // an end that refers to a key is followed only when the join reads the record the walk kept: a join on its value is a join
    final boolean farEnd = followed != null && start != null
        && (probe.recordSlot() >= 0 || followed.column().endKey() == null);

    // the plan text is built when it is read (EXPLAIN, the plan of a result set, a warning), never to run the statement; what the
    // suppliers below keep is names, parsed terms and catalog objects
    final Supplier<String> condition = () -> conditionText(matching);
    final TableReference.JoinType type = join.type;
    final Supplier<List<String>> rightRead = right instanceof FilteredSource filtered && (probe != null || traversal != null)
        ? filtered.planLinesByRow() : right.planLines();
    final Supplier<String> header;
    final Supplier<List<String>> rightLines;
    switch (strategy) {
    case TRAVERSE: {
      final boolean out = traversal.direction() == Vertex.DIRECTION.OUT;
      final Aliased edges = Aliased.of(traversal.edges());
      final Aliased from = Aliased.of(traversal.from());
      header = () -> "TRAVERSE " + type + " ON " + condition.get() + " (" + (out ? "out " : "in ") + edges.table() + " AS "
          + edges.relation() + " FROM " + from.relation() + ") = " + firstHopPattern(out, from, edges);
      rightLines = withFirstLine(rightRead,
          () -> "WALK " + (out ? "out" : "in") + " EDGES " + edges.table() + " AS " + edges.relation() + " of each left row");
      break;
    }
    case INDEX_NESTED_LOOP: {
      final Set<String> probed = join.right.relations();
      final Column column = probe.column();
      final String by = probe.columns() == null ? column.name()
          : probe.columns().stream().map(Column::name).collect(java.util.stream.Collectors.joining(", "));
      if (farEnd) {
        final Supplier<String> pattern = secondHopPattern(left, edgeEnd(join, candidates.get(probe.key())), probe.table());
        header = () -> "TRAVERSE TO " + String.join(", ", probed) + " " + type + " ON " + condition.get() + " (read "
            + String.join(", ", probed) + " by " + column.name() + " from the edge) = " + pattern.get();
      } else
        header = () -> "INDEX NESTED LOOP " + type + " ON " + condition.get() + " (probe " + String.join(", ", probed) + " by "
            + by + ")";
      final Supplier<String> lookup = probe.recordSlot() >= 0 ? probe.table().recordLine()
          : probe.columns() != null ? probe.table().lookupLine(probe.columns()) : probe.table().lookupLine(column);
      final Supplier<String> each = () -> lookup.get() + " for each left row";
      // the lines of a derived table say how it is read when it is read whole
      rightLines = probe.row() == null ? withFirstLine(rightRead, each) : () -> List.of(each.get());
      break;
    }
    case HASH: {
      final Set<String> built = (buildLeft ? join.left : join.right).relations();
      header = () -> "HASH JOIN " + type + " ON " + condition.get() + " (build " + String.join(", ", built) + ")";
      rightLines = rightRead;
      break;
    }
    default:
      header = () -> "NESTED LOOP " + type + " ON " + condition.get();
      rightLines = rightRead;
      break;
    }

    final long estimated;
    if (keys.isEmpty())
      estimated = leftRows > Long.MAX_VALUE / Math.max(1L, rightRows) ? Long.MAX_VALUE : leftRows * Math.max(1L, rightRows);
    else
      estimated = inner ? rowsOfInner(join, candidates, leftRows, rightRows) : join.type == TableReference.JoinType.RIGHT ? rightRows
          : join.type == TableReference.JoinType.FULL ? Math.max(leftRows, rightRows) : leftRows;
    final Supplier<String> reason;
    if (strategy == JoinSource.Strategy.TRAVERSE || farEnd)
      reason = () -> " [traversal: start bound by " + startText(start) + "]";
    else if (walkShape) {
      final String chosen = strategy == JoinSource.Strategy.HASH ? "hash join" : "index nested loop";
      reason = () -> " [" + chosen + ": no bound start]";
    } else
      reason = () -> "";
    // the merged column of FULL ... USING (a, b): coalesce(left, right) in the common type of each pair, read from the join keys
    List<JoinSource.Merge> merges = List.of();
    if (join.type == TableReference.JoinType.FULL && !join.using.isEmpty()) {
      if (keys.size() != join.using.size())
        throw new com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException(
            "FULL JOIN with USING on columns of these types is not supported by the postgresql language");
      final List<JoinSource.Merge> list = new ArrayList<>();
      for (final JoinSource.Key key : keys)
        list.add(new JoinSource.Merge(key.left(), key.right()));
      merges = list;
    }
    final List<RelationSource.Field> hidden = join.fields().subList(join.left.fields().size() + join.right.fields().size(),
        join.fields().size());
    final JoinSource source = new JoinSource(strategy, join.type, left, right, keys, residual, buildLeft, probe, traversal, capBytes,
        () -> header.get() + " [" + describe(support) + "]" + reason.get(), rightLines, support,
        warns(join, support) ? warningOf(join, condition.get(), strategy) : null, estimated, hidden, merges,
        keyMayChange ? null : parameters.temporaryFiles(), tried, tables.workers()).withOutputs(join.outputs())
        .withVolatile(matching.stream().anyMatch(term -> ReadTwice.callsVolatile(term.expression()))
            // a lookup or a walk tests the condition on the right side for each left row
            || (probe != null || traversal != null) && right instanceof FilteredSource filtered && filtered.isVolatile());
    if (strategy == JoinSource.Strategy.TRAVERSE || farEnd)
      boundStarts.put(source, start);
    return source;
  }

  /** The strategy a join without any key cannot avoid, and the one an equality join starts from. */
  private static JoinSource.Strategy strategyOf(final List<JoinSource.Key> keys) {
    return keys.isEmpty() ? JoinSource.Strategy.NESTED_LOOP : JoinSource.Strategy.HASH;
  }

  private static String names(final Node node) {
    return String.join(", ", node.relations());
  }

  private static String describe(final JoinSupport support) {
    return support.supported() ? "supported by " + support : "not supported: " + support.reason();
  }

  /** The match condition of a join as SQL text. */
  private static String conditionText(final List<Conjunct> terms) {
    if (terms.isEmpty())
      return "true";
    final StringJoiner text = new StringJoiner(" AND ");
    for (final Conjunct term : terms)
      text.add(AstPrinter.print(term.expression()));
    return text.toString();
  }

  /** The lines of the right input with another first line: what the join does with it in place of reading it once. */
  private static Supplier<List<String>> withFirstLine(final Supplier<List<String>> lines, final Supplier<String> first) {
    return () -> {
      final List<String> changed = new ArrayList<>(lines.get());
      changed.set(0, first.get());
      return changed;
    };
  }

  /** A table of the statement by its two names, for a plan line. */
  private record Aliased(String relation, String table) {
    static Aliased of(final TableSource source) {
      return new Aliased(source.relation(), source.table().name());
    }
  }

  /**
   * One term of the match condition as a join key, or {@code null} when it is not one: an equality between an expression that
   * mentions only the left input and one that mentions only the right input (in either order), whose types the {@code =} operator
   * accepts and have a common type the hash key can be built in. A term with a volatile function is none, as in PostgreSQL: it is
   * evaluated for each pair of rows.
   */
  private Candidate asKey(final Conjunct term, final JoinNode join, final RelationScope nodeScope,
      final ExpressionCompiler leftCompiler, final ExpressionCompiler rightCompiler, final ExpressionCompiler nodeCompiler) {
    if (!(term.expression() instanceof Expression.BinaryOp op) || op.operator() != Expression.BinaryOperator.EQUAL
        || ReadTwice.callsVolatile(op))
      return null;
    final Set<String> a = Pushdown.relationsOfOperand(op.left(), nodeScope, parameters);
    final Set<String> b = Pushdown.relationsOfOperand(op.right(), nodeScope, parameters);
    if (a.isEmpty() || b.isEmpty())
      return null;
    final Expression leftExpression;
    final Expression rightExpression;
    if (join.left.relations().containsAll(a) && join.right.relations().containsAll(b)) {
      leftExpression = op.left();
      rightExpression = op.right();
    } else if (join.right.relations().containsAll(a) && join.left.relations().containsAll(b)) {
      leftExpression = op.right();
      rightExpression = op.left();
    } else
      return null;
    final Evaluable x = leftCompiler.compile(leftExpression);
    final Evaluable y = rightCompiler.compile(rightExpression);
    nodeCompiler.comparison(Expression.BinaryOperator.EQUAL, leftExpression, x, rightExpression, y);
    final PgType common = commonType(x.type(), y.type());
    if (common == null || !ExpressionCompiler.sameHashDomain(x, y))
      return null;
    final Evaluable castLeft = leftCompiler.coerce(x, common);
    final Evaluable castRight = rightCompiler.coerce(y, common);
    if (castLeft == null || castRight == null)
      return null;
    return new Candidate(new JoinSource.Key(castLeft, castRight, common, plainSlot(x, castLeft, common), plainSlot(y, castRight, common)), x, y);
  }

  /** The position of a column whose stored values and those of its cast to the common type make the same hash key, {@code -1} for no such one. */
  private static int plainSlot(final Evaluable raw, final Evaluable cast, final PgType common) {
    // a character(n) is stored without its spaces, so what is stored is not the value
    return raw instanceof Evaluable.Slot slot && common != PgType.BPCHAR && (cast == raw || slot.type().isInteger() && common.isInteger()) ? slot.index() : -1;
  }

  /** The type the two sides of an equality are compared in, {@code null} for a pair this step does not hash. */
  private static PgType commonType(final PgType a, final PgType b) {
    if (a == PgType.UNKNOWN || b == PgType.UNKNOWN)
      return null;
    if (a.isNumber() && b.isNumber())
      return Numbers.common(a, b);
    if (a == PgType.BPCHAR && b == PgType.BPCHAR)
      return PgType.BPCHAR;
    if (a.isText() && b.isText())
      return PgType.commonText(a, b);
    if (a.isDateTime() && b.isDateTime())
      return a == b ? a : PgType.commonDateTime(a, b);
    if (a == PgType.BOOL && b == PgType.BOOL)
      return PgType.BOOL;
    if (a == PgType.UUID && b == PgType.UUID)
      return PgType.UUID;
    if (a == PgType.JSONB && b == PgType.JSONB)
      return PgType.JSONB;
    return null;
  }

  // ---- the index probe ----

  /**
   * The rows of an inner join with keys. When they fix a key of a table on one side, a pair of rows has the same key once in as many
   * pairs as that table has rows, without its conditions. This holds also when joins below have repeated the rows of the table.
   */
  private long rowsOfInner(final JoinNode join, final List<Candidate> candidates, final long leftRows, final long rightRows) {
    final long keys = Math.max(keyedRows(join.left, candidates, true), keyedRows(join.right, candidates, false));
    return keys == 0 ? Math.max(leftRows, rightRows) : JoinOrder.matches(leftRows, rightRows, keys);
  }

  /** The rows of the largest table of the side that the join fixes a key of, 0 when there is none. */
  private long keyedRows(final Node side, final List<Candidate> candidates, final boolean leftSide) {
    final Map<TableSource, Set<String>> columns = new IdentityHashMap<>();
    for (final Candidate candidate : candidates)
      if ((leftSide ? candidate.rawLeft() : candidate.rawRight()) instanceof Evaluable.Slot slot) {
        final Located located = side.locate(slot.index());
        if (located != null)
          columns.computeIfAbsent(located.table(), table -> new HashSet<>()).add(located.column().name());
      }
    long rows = 0;
    for (final Map.Entry<TableSource, Set<String>> table : columns.entrySet())
      if (table.getKey().table().isUniqueOver(table.getValue()))
        rows = Math.max(rows, Math.max(1L, tableRows(table.getKey())));
    return rows;
  }

  /**
   * The lookup an index nested loop uses, or {@code null} when the join cannot use one: the right input is a table scan (with or
   * without a pushed condition, which is then checked on every row the lookup returns), a key is a column of it that the
   * single-table plan can look up (a property with an index of its own, or {@code id}), the types of the key are two integers or
   * two strings, and the left input is not larger than the right table, or than an eighth of it for an inner join when
   * several threads would scan a large one to its end. A right input that its own terms already look up in an index is read for
   * each left row too, when an index has the columns of that lookup and a join key ({@code s_w_id = 1 AND s_i_id = ol_i_id} on an
   * index on {@code (s_w_id, s_i_id)}), and the left input is at most an eighth of the rows that the lookup finds. With no such index
   * a unique index on the join keys alone is read in the place of that lookup (fork issue #997): it finds one row for a left row.
   */
  private JoinSource.IndexProbe indexProbe(final JoinNode join, final RelationSource left, final RelationSource right,
      final List<Candidate> candidates, final long leftRows, final boolean startBound,
      final boolean hashSpills) {
    RelationSource base = right;
    Evaluable filter = null;
    if (right instanceof FilteredSource filteredRight) {
      base = filteredRight.inner();
      filter = filteredRight.condition();
    }
    final RelationSource.RowsOfTable derived = base instanceof TableSource ? null : base.rowsOfTable();
    if (derived == null && !(base instanceof TableSource))
      return null;
    final TableSource table = derived == null ? (TableSource) base : derived.table();
    // the lookup that the terms of the right input alone give it: each probe has its columns, so it reads a part of what that reads
    // the terms are tested on the rows of a probe too: in the filter, or where the derived table makes a row
    final boolean looksUp = table.access() == TableSource.Access.INDEX && (filter != null || derived != null);
    final Evaluable fixed = looksUp ? table.keyValues() : null;
    if (table.access() != TableSource.Access.SCAN && !looksUp)
      return null;
    // A lookup reads one record at a random place: the threads that scan a large table read many in that time. A LIMIT may need only a
    // few lookups, and no table to be read to its end before the first row. An outer join would keep the large table in memory
    final long tableRows = Math.max(1L, tableRows(table));
    final boolean scansFast = join.type == TableReference.JoinType.INNER && tableRows >= SAMPLED_FROM && !tables.stopsEarly()
        && table.hasWorkers();
    final long rightRows = looksUp ? estimate(table) : tableRows;
    final boolean smaller = looksUp ? leftRows <= rightRows / 8 : leftRows <= (scansFast ? tableRows / 8 : tableRows);
    final Map<String, Integer> keyOf = new java.util.LinkedHashMap<>();
    final Map<String, Column> columnOf = new java.util.HashMap<>();
    for (int i = 0; i < candidates.size(); i++) {
      final Candidate candidate = candidates.get(i);
      if (!(candidate.rawRight() instanceof Evaluable.Slot slot))
        continue;
      final int number = derived == null ? slot.index() : derived.columns()[slot.index()];
      if (number < 0)
        continue;
      final Column column = table.table().columns().get(number);
      final Located end = derived == null ? edgeEnd(join, candidate) : null;
      // an end that refers to a key (fork issue #213): the walk that produced the edge rows kept the record at that end
      if (!looksUp && traversalRule && startBound && end != null && refersTo(end.column(), column, table.table())
          && walkOf(left, end.table().relation()) != null) {
        final int endSlot = ((Evaluable.Slot) candidate.rawLeft()).index();
        final int recordSlot = endSlot - end.table().table().columns().indexOf(end.column()) + end.table().endRecordSlot(end.column());
        return new JoinSource.IndexProbe(table, column, i, filter, recordSlot);
      }
      // the end vertex of an edge row is read by its record id whatever the sizes (the traversal rule): the edge says where it is.
      // Only where the start is bound (fork issue #52): the edge rows of a table of all vertices are joined by the sizes
      final boolean followsAnEdge = traversalRule && startBound && table.table().kind() == Table.Kind.VERTEX
          && column.kind() == Column.Kind.IDENTITY && end != null;
      if (!smaller && !followsAnEdge)
        continue;
      final PgType columnType = slot.type();
      final PgType keyType = candidate.rawLeft().type();
      final boolean fits = (columnType.isInteger() && keyType.isInteger())
          || (columnType.isText() && keyType.isText() && PgType.sameTextKeys(columnType, keyType))
          || columnType == keyType && columnType.hasOwnKeys();
      if (!fits)
        continue;
      if (column.kind() == Column.Kind.IDENTITY && columnType.isString() && !looksUp)
        return of(new JoinSource.IndexProbe(table, column, i, filter, -1), derived);
      if (column.kind() == Column.Kind.PROPERTY && column.property() != null && !keyOf.containsKey(column.property())) {
        keyOf.put(column.property(), i);
        columnOf.put(column.property(), column);
      }
    }
    if (!looksUp) {
      final JoinSource.IndexProbe probe = widest(table, filter, keyOf, columnOf, leftRows <= tableRows / 8);
      return probe == null || hashSpills && readsTooMany(probe, left, leftRows, scansFast ? tableRows / 8 : tableRows) ? null
          : of(probe, derived);
    }
    final JoinSource.IndexProbe narrower = fixed == null ? null
        : withLookedUp(table, filter, new HashMap<>(keyOf), columnOf, leftRows <= rightRows / 8, fixed);
    return of(narrower != null ? narrower : widest(table, filter, keyOf, columnOf, false, true, null, List.of()), derived);
  }

  /**
   * Whether the lookups of all left rows return more than {@code most} records, because one key of the index has many rows (fork issue
   * #1095). A key that is unique has one. The others are counted in a sample; where there is none to take, the lookup stays. Under a
   * {@code LIMIT} it stays too, as only some of the left rows are looked up. In a table that the page cache cannot hold (fork issue
   * #1132) the records of a key that is not unique are too many from as many as the table has pages, however few one key has.
   */
  private boolean readsTooMany(final JoinSource.IndexProbe probe, final RelationSource left, final long leftRows, final long most) {
    final TableSource table = probe.table();
    // without temporary files a hash join can fail where the lookups, which keep one key at a time, do not
    if (tables.stopsEarly() || parameters.isDescribing() || !table.canWriteTemporaryFiles())
      return false;
    // in a table that the page cache cannot hold, a lookup reads its page from the disk again: more records at random places than
    // the table has pages read more than one scan does (fork issue #1132)
    // only where the left rows are estimated from tables: a subquery may turn out to give few, which no estimate here knows
    final long pages = isSizedByTables(left) ? table.pagesOverPageCache() : 0;
    final long each = (pages > 0 ? Math.min(most, pages) : most) / Math.max(1L, leftRows);
    if (each >= UNSAMPLED_ROWS_PER_KEY)
      return false;
    final List<Column> columns = probe.columns() == null ? List.of(probe.column()) : probe.columns();
    final Set<String> names = new HashSet<>();
    for (final Column column : columns)
      names.add(column.name());
    if (table.table().isUniqueOver(names))
      return false;
    final double rows = tables.rowsPerKey()
        .computeIfAbsent(List.of(table.table().name(), table.only(), names), key -> table.sampledRowsPerKey(columns));
    return rows > 0 && rows <= MOST_BUILT_ROWS_PER_KEY
        && (rows > Math.max(most / Math.max(1L, leftRows), FEW_ROWS_PER_KEY) || pages > 0 && leftRows * rows > pages);
  }

  /**
   * Whether the rows are those of tables and their joins only, none of which is read by the values of a subquery when they are few
   * (fork issue #856). A derived table is not: such a lookup can be inside it.
   */
  private static boolean isSizedByTables(final RelationSource source) {
    if (source instanceof FilteredSource filtered)
      return isSizedByTables(filtered.inner());
    if (source instanceof JoinSource join)
      return isSizedByTables(join.left()) && isSizedByTables(join.right());
    return source instanceof TableSource table && !table.hasLaterLookup();
  }

  /** {@link #widest} for a key of the join after the columns that the table is looked up by already. */
  private static JoinSource.IndexProbe withLookedUp(final TableSource table, final Evaluable filter, final Map<String, Integer> keyOf,
      final Map<String, Column> columnOf, final boolean prefixes, final Evaluable fixed) {
    final List<Column> looked = table.keyColumns();
    for (int i = 0; i < looked.size(); i++)
      // a join key on the same column would take the place of the value, and the probe would no longer read a part of the lookup
      if (keyOf.put(looked.get(i).property(), -1 - i) != null)
        return null;
      else
        columnOf.put(looked.get(i).property(), looked.get(i));
    return widest(table, filter, keyOf, columnOf, prefixes, false, fixed, looked);
  }

  private static JoinSource.IndexProbe of(final JoinSource.IndexProbe probe, final RelationSource.RowsOfTable derived) {
    return probe == null || derived == null ? probe : probe.of(derived);
  }

  /**
   * The lookup through the index that covers the most join keys (fork issue #682): the first properties of an index that are all
   * keys of the join, so a composite index on two join columns is read by both and one on a key and another column by the key
   * (a prefix). The terms the index does not cover stay a residual that every row it returns is tested against. On a tie a
   * unique index wins (its keys fan out less), then the index with fewer properties, then the key that comes first. A prefix of an index reads every entry that starts with the keys, more rows for each probe than a whole key, so it is a choice only when the left input is at most an eighth of the table, a constant like the other estimates; with no index left to choose the join hashes.
   */
  private static JoinSource.IndexProbe widest(final TableSource table, final Evaluable filter, final Map<String, Integer> keyOf,
      final Map<String, Column> columnOf, final boolean prefixes) {
    return widest(table, filter, keyOf, columnOf, prefixes, false, null, List.of());
  }

  /**
   * {@link #widest} where {@code fixed} gives the values of the columns {@code looked}, which have a negative position in
   * {@code keyOf}: the index has all of them, and at least one column of a join key.
   *
   * @param unique whether only a unique index will do
   */
  private static JoinSource.IndexProbe widest(final TableSource table, final Evaluable filter, final Map<String, Integer> keyOf,
      final Map<String, Column> columnOf, final boolean prefixes, final boolean unique, final Evaluable fixed, final List<Column> looked) {
    List<String> best = null;
    boolean bestUnique = false;
    int bestCovered = 0;
    for (final TableSource.IndexedProperties index : table.indexedProperties()) {
      final List<String> properties = index.properties();
      int covered = 0;
      while (covered < properties.size() && keyOf.containsKey(properties.get(covered)))
        covered++;
      if (covered == 0 || (covered < properties.size() && !prefixes) || unique && !index.unique())
        continue;
      if (fixed != null) {
        final List<String> read = properties.subList(0, covered);
        if (!looked.stream().allMatch(column -> read.contains(column.property()))
            || read.stream().allMatch(property -> keyOf.get(property) < 0))
          continue;
      }
      final boolean better = best == null || covered > bestCovered || (covered == bestCovered && (index.unique() != bestUnique
          ? index.unique() : properties.size() < best.size()
              || (properties.size() == best.size() && keyOf.get(properties.get(0)) < keyOf.get(best.get(0)))));
      if (better) {
        best = properties;
        bestUnique = index.unique();
        bestCovered = covered;
      }
    }
    if (best == null)
      return null;
    final List<Column> columns = new ArrayList<>(bestCovered);
    final int[] keys = new int[bestCovered];
    for (int i = 0; i < bestCovered; i++) {
      columns.add(columnOf.get(best.get(i)));
      keys[i] = keyOf.get(best.get(i));
    }
    if (bestCovered == 1 && best.size() == 1)
      return new JoinSource.IndexProbe(table, columns.get(0), keys[0], filter, -1);
    // the first column that a join key gives the value of names the probe: in the plan, and for the walk rules
    int named = 0;
    while (keys[named] < 0)
      named++;
    return new JoinSource.IndexProbe(table, columns.get(named), keys[named], filter, -1, List.copyOf(columns), keys, fixed, null);
  }

  /**
   * Whether the join has the shape of the read of the far end of an edge: the right input is a plain scan of a vertex table, and a
   * key joins its {@code id} to an endpoint of an edge table on the left. The rule reads the vertex by its record id for each edge
   * row when the start is bound; the plan line of a join that has the shape and not the start says so.
   */
  private boolean readsFarEnd(final JoinNode join, final RelationSource right, final List<Candidate> candidates) {
    final RelationSource base = right instanceof FilteredSource filteredRight ? filteredRight.inner() : right;
    if (!(base instanceof TableSource table) || table.access() != TableSource.Access.SCAN || table.table().kind() != Table.Kind.VERTEX)
      return false;
    for (final Candidate candidate : candidates) {
      if (!(candidate.rawRight() instanceof Evaluable.Slot slot))
        continue;
      final Column column = table.table().columns().get(slot.index());
      final Located end = edgeEnd(join, candidate);
      if (end != null && isFarEnd(end.column(), column, table.table()))
        return true;
    }
    return false;
  }

  /** Whether the column of the table names the vertex at this end of an edge. */
  private boolean isFarEnd(final Column end, final Column column, final Table table) {
    return table.kind() == Table.Kind.VERTEX
        && (end.endKey() == null ? column.kind() == Column.Kind.IDENTITY : refersTo(end, column, table));
  }

  /**
   * Whether a column of a vertex table is the key that an end of an edge table refers to (fork issue #213): the key itself, in the
   * declared table or a subtype of it. The key is unique there, so its value names the record at the end. In a supertype another
   * record can have the same value, and the join stays a join on the value.
   */
  private boolean refersTo(final Column end, final Column column, final Table table) {
    final EndKey key = end.endKey();
    return key != null && table.kind() == Table.Kind.VERTEX && column.kind() == Column.Kind.PROPERTY
        && key.property().equals(column.property()) && instanceOf(table.name(), key.table());
  }

  // ---- traversal (fork issue #8) ----

  /**
   * The walk that gives the rows of this join, or {@code null} when the rule does not apply: the right input is an edge table
   * (with or without a pushed condition, which then filters the edges of each vertex) with declared endpoint tables, one key
   * of the condition joins its {@code source_id} or {@code target_id} to the {@code id} of a vertex table on the left, and the
   * walk gives the same rows as the equality join (see the class comment).
   */
  private JoinSource.Traversal traversal(final JoinNode join, final RelationSource right, final List<Candidate> candidates) {
    RelationSource base = right;
    Evaluable filter = null;
    if (right instanceof FilteredSource filteredRight) {
      base = filteredRight.inner();
      filter = filteredRight.condition();
    }
    if (!(base instanceof TableSource edges) || edges.table().kind() != Table.Kind.EDGE)
      return null;
    final Table edgeTable = edges.table();
    for (int i = 0; i < candidates.size(); i++) {
      final Candidate candidate = candidates.get(i);
      if (!(candidate.rawRight() instanceof Evaluable.Slot endpoint) || !(candidate.rawLeft() instanceof Evaluable.Slot start))
        continue;
      final Column end = edgeTable.columns().get(endpoint.index());
      final Located vertex = join.left.locate(start.index());
      // a view of information_schema has no vertex behind its columns
      if (vertex == null || !isWalkedFrom(edges, end, vertex))
        continue;
      final boolean outgoing = end.kind() == Column.Kind.SOURCE;
      // where the left row has the record id of the start vertex, for an end that refers to a key
      final int startSlot = end.endKey() == null ? -1
          : start.index() - vertex.table().table().columns().indexOf(vertex.column()) + vertex.table().ownRecordSlot();
      // a scan of an edge table that can hold lightweight edges walks the declared source table, so a walk may not see more
      final String guard = !outgoing && edgeTable.edgeStorage() != Table.EdgeStorage.REGULAR ? edgeTable.sourceTable() : null;
      return new JoinSource.Traversal(database, edges, outgoing ? Vertex.DIRECTION.OUT : Vertex.DIRECTION.IN, i, filter, guard,
          vertex.table(), startSlot);
    }
    return null;
  }

  /** Whether the edges can be walked from the vertices whose column is joined to this end of them, with the rows of the equality. */
  private boolean isWalkedFrom(final TableSource edges, final Column end, final Located vertex) {
    final Table edgeTable = edges.table();
    final Table vertexTable = vertex.table().table();
    if (edgeTable.kind() != Table.Kind.EDGE || edgeTable.sourceTable() == null || edgeTable.targetTable() == null || !isEndpoint(end)
        || vertexTable.kind() != Table.Kind.VERTEX)
      return false;
    final boolean outgoing = end.kind() == Column.Kind.SOURCE;
    final String declared = outgoing ? edgeTable.sourceTable() : edgeTable.targetTable();
    if (end.endKey() == null ? vertex.column().kind() != Column.Kind.IDENTITY || !related(vertexTable.name(), declared)
        : !refersTo(end, vertex.column(), vertexTable))
      return false;
    // as the scan of an edge table that can hold lightweight edges walks the declared source table, a walk may not start above it
    return outgoing ? edgeTable.edgeStorage() == Table.EdgeStorage.REGULAR || instanceOf(vertexTable.name(), declared)
        : storesIncomingSide(edges.edgeTypeNames());
  }

  private boolean instanceOf(final String type, final String superType) {
    return database.getSchema().getType(type).instanceOf(superType);
  }

  /** Whether one of the two types is the other or a subtype of it: the vertices of the one are vertices of the other too. */
  private boolean related(final String a, final String b) {
    return a.equals(b) || instanceOf(a, b) || instanceOf(b, a);
  }

  /**
   * Whether every one of these edge types keeps the incoming side on the vertex: a unidirectional type writes the outgoing
   * pointer only, so an incoming walk of it would answer nothing (the vertex API keeps that contract).
   */
  private boolean storesIncomingSide(final String[] edgeTypes) {
    final Schema schema = database.getSchema();
    for (final String name : edgeTypes) {
      final DocumentType type = schema.getType(name);
      if (!(type instanceof EdgeType edgeType) || !edgeType.isBidirectional())
        return false;
    }
    return true;
  }

  /** The edge endpoint column that a key of the left input reads, {@code null} when the key is not one. */
  private static Located edgeEnd(final JoinNode join, final Candidate candidate) {
    if (!(candidate.rawLeft() instanceof Evaluable.Slot slot))
      return null;
    final Located located = join.left.locate(slot.index());
    return located != null && isEnd(located) ? located : null;
  }

  private static boolean isEnd(final Located located) {
    return located.table().table().kind() == Table.Kind.EDGE && isEndpoint(located.column());
  }

  /** The pattern of the walk, as openCypher would write it: {@code MATCH (p:person)-[w:works_at]->()}. */
  private static String firstHopPattern(final boolean out, final Aliased from, final Aliased edges) {
    final String vertex = "(" + from.relation() + ":" + from.table() + ")";
    final String edge = "[" + edges.relation() + ":" + edges.table() + "]";
    return "MATCH " + (out ? vertex + "-" + edge + "->()" : vertex + "<-" + edge + "-()");
  }

  /**
   * The pattern of the read of the far end of an edge: joined to the walk that produced the edge rows it is the whole hop,
   * {@code MATCH (p:person)-[w:works_at]->(c:company)}; otherwise it is the edge and its far end.
   */
  private static Supplier<String> secondHopPattern(final RelationSource left, final Located edgeEnd, final TableSource far) {
    final Aliased vertex = Aliased.of(far);
    final Aliased edges = Aliased.of(edgeEnd.table());
    final boolean toFar = edgeEnd.column().kind() == Column.Kind.TARGET;
    final JoinSource.Traversal walk = walkOf(left, edges.relation());
    final Aliased start = walk != null && (walk.direction() == Vertex.DIRECTION.OUT) == toFar ? Aliased.of(walk.from()) : null;
    return () -> {
      final String read = "(" + vertex.relation() + ":" + vertex.table() + ")";
      final String edge = "[" + edges.relation() + ":" + edges.table() + "]";
      final String near = start == null ? "()" : "(" + start.relation() + ":" + start.table() + ")";
      return "MATCH " + (toFar ? near + "-" + edge + "->" + read : read + "-" + edge + "->" + near);
    };
  }

  /** The traversal below this source that produced the rows of the edge relation, {@code null} when there is none. */
  private static JoinSource.Traversal walkOf(final RelationSource source, final String edgeRelation) {
    RelationSource current = source;
    while (true) {
      if (current instanceof FilteredSource filtered)
        current = filtered.inner();
      else if (current instanceof JoinSource join) {
        final JoinSource.Traversal walk = join.traversal();
        if (walk != null && walk.edges().relation().equals(edgeRelation))
          return walk;
        current = join.left();
      } else
        return null;
    }
  }

  // ---- support (fork issue #9) ----

  /**
   * Whether an index, a link or an edge pattern supports the join, and why. Question 22 of the prototype decisions: the edge
   * pattern is an equality between {@code source_id} or {@code target_id} of an edge table and an {@code id}; a link is an
   * equality between a {@code LINK} property and an {@code id}; an index is an equality where one side is {@code id} or a
   * property with an index usable on that key. The first of these in that order that any key of the join matches is the answer;
   * when none matches the answer is {@link JoinSupport.Kind#NOTHING} and the reason says what was missing.
   */
  JoinSupport support(final JoinNode join, final List<Candidate> candidates) {
    if (candidates.isEmpty())
      return new JoinSupport(JoinSupport.Kind.NOTHING, "the condition has no equality between a column of " + names(join.left)
          + " and a column of " + names(join.right) + ", so every pair of rows is compared");
    JoinSupport best = null;
    for (final Candidate candidate : candidates) {
      if (!(candidate.rawLeft() instanceof Evaluable.Slot left) || !(candidate.rawRight() instanceof Evaluable.Slot right))
        continue;
      final Located leftColumn = join.left.locate(left.index());
      final Located rightColumn = join.right.locate(right.index());
      if (leftColumn == null || rightColumn == null)
        continue;
      final JoinSupport found = classify(leftColumn, rightColumn);
      if (found != null && (best == null || found.kind().ordinal() < best.kind().ordinal()))
        best = found;
    }
    if (best != null)
      return best;
    return new JoinSupport(JoinSupport.Kind.NOTHING,
        "no index, link or edge pattern on the equality of " + names(join.left) + " and " + names(join.right));
  }

  private JoinSupport classify(final Located left, final Located right) {
    final Table leftTable = left.table().table();
    final Table rightTable = right.table().table();
    final Column leftColumn = left.column();
    final Column rightColumn = right.column();
    final String pair = leftTable.name() + "." + leftColumn.name() + " = " + rightTable.name() + "." + rightColumn.name();
    if ((isEndpoint(leftColumn) && leftColumn.endKey() == null && leftTable.kind() == Table.Kind.EDGE
        && rightColumn.kind() == Column.Kind.IDENTITY)
        || (isEndpoint(rightColumn) && rightColumn.endKey() == null && rightTable.kind() == Table.Kind.EDGE
        && leftColumn.kind() == Column.Kind.IDENTITY))
      return new JoinSupport(JoinSupport.Kind.EDGE, pair + " joins an edge endpoint to an id");
    if ((leftTable.kind() == Table.Kind.EDGE && refersTo(leftColumn, rightColumn, rightTable))
        || (rightTable.kind() == Table.Kind.EDGE && refersTo(rightColumn, leftColumn, leftTable)))
      return new JoinSupport(JoinSupport.Kind.EDGE, pair + " joins an edge endpoint to the key it refers to");
    if ((leftColumn.isLink() && rightColumn.kind() == Column.Kind.IDENTITY)
        || (rightColumn.isLink() && leftColumn.kind() == Column.Kind.IDENTITY))
      return new JoinSupport(JoinSupport.Kind.LINK, pair + " follows a link to its record");
    if (leftColumn.kind() == Column.Kind.IDENTITY || rightColumn.kind() == Column.Kind.IDENTITY)
      return new JoinSupport(JoinSupport.Kind.INDEX, pair + " reads a record by its id");
    if (left.table().hasIndexOn(leftColumn))
      return new JoinSupport(JoinSupport.Kind.INDEX, pair + ", the index on " + leftTable.name() + "." + leftColumn.name());
    if (right.table().hasIndexOn(rightColumn))
      return new JoinSupport(JoinSupport.Kind.INDEX, pair + ", the index on " + rightTable.name() + "." + rightColumn.name());
    // an index on more columns supports the join by its first one, also where hashing is cheaper (fork issue #939)
    if (left.table().hasIndexStartingWith(leftColumn))
      return new JoinSupport(JoinSupport.Kind.INDEX, pair + ", an index that starts with " + leftTable.name() + "." + leftColumn.name());
    if (right.table().hasIndexStartingWith(rightColumn))
      return new JoinSupport(JoinSupport.Kind.INDEX,
          pair + ", an index that starts with " + rightTable.name() + "." + rightColumn.name());
    return null;
  }

  private static boolean isEndpoint(final Column column) {
    return column.kind() == Column.Kind.SOURCE || column.kind() == Column.Kind.TARGET;
  }

  // ---- the warning (fork issue #9) ----

  /**
   * Whether the join gets the warning: nothing supports it, and both sides read tables. A view of {@code information_schema} is
   * not a part of the model that a relationship could be missing from, so a join with one never warns.
   */
  private static boolean warns(final JoinNode join, final JoinSupport support) {
    return !support.supported() && !join.left.tables().isEmpty() && !join.right.tables().isEmpty();
  }

  /**
   * The sentence for a join that nothing supports: the two sides, the condition, and what may be missing. The plan lists it and
   * the engine writes it to the log once per statement. When edge types with declared endpoints connect the two sides the
   * sentence names them, otherwise it says that none does and that a relationship may be missing.
   */
  private String warningOf(final JoinNode join, final String condition, final JoinSource.Strategy strategy) {
    final Set<String> leftTables = join.left.tables();
    final Set<String> rightTables = join.right.tables();
    final String left = String.join(", ", leftTables);
    final String right = String.join(", ", rightTables);
    final StringBuilder text = new StringBuilder("The join of ").append(left).append(" and ").append(right).append(" on ")
        .append(condition).append(" has no edge, LINK or index behind it, so ")
        // only a join without an equality has nothing to find the matching rows by
        .append(strategy == JoinSource.Strategy.NESTED_LOOP ? "every pair of rows is compared."
            : "it reads the rows of both sides and matches them by a hash of the key.");
    final List<String> edges = connectingEdgeTypes(leftTables, rightTables);
    if (edges.isEmpty())
      text.append(" No edge type connects ").append(left).append(" and ").append(right)
          .append(", so a relationship may be missing from the model.");
    else
      text.append(edges.size() == 1 ? " The edge type " : " The edge types ").append(String.join(", ", edges))
          .append(edges.size() == 1 ? " connects them: join through it" : " connect them: join through one of them")
          .append(", or add an index on the join key.");
    return text.toString();
  }

  /** The edge types with declared endpoint tables that connect a table of one side to a table of the other, as {@code name (a to b)}. */
  private List<String> connectingEdgeTypes(final Set<String> leftTables, final Set<String> rightTables) {
    // the sentence reaches the client: only what the user may read is named
    final Collection<? extends DocumentType> types = SecurityHelper.readableTypes(database);
    final Set<String> readable = new HashSet<>();
    for (final DocumentType type : types)
      readable.add(type.getName());
    final List<String> found = new ArrayList<>();
    for (final DocumentType type : types) {
      if (!(type instanceof EdgeType edgeType))
        continue;
      final String source = EdgeEndpoints.sourceTable(edgeType);
      final String target = EdgeEndpoints.targetTable(edgeType);
      if (source == null || target == null || !readable.contains(source) || !readable.contains(target))
        continue;
      if (connects(leftTables, rightTables, source, target) || connects(rightTables, leftTables, source, target))
        found.add(edgeType.getName() + " (" + source + " to " + target + ")");
    }
    Collections.sort(found);
    return found;
  }

  /** Whether a table of {@code from} is related to the source table of an edge type and one of {@code to} to its target table. */
  private boolean connects(final Set<String> from, final Set<String> to, final String source, final String target) {
    boolean fromSide = false;
    for (final String name : from)
      fromSide |= related(name, source);
    boolean toSide = false;
    for (final String name : to)
      toSide |= related(name, target);
    return fromSide && toSide;
  }

  // ---- estimates ----

  /**
   * The records of the table. Lightweight edges have none and are counted nowhere, so an edge table that can hold them has at least
   * as many rows here as there are vertices to walk from: a scan reads all of these to find the edges (fork issue #833).
   */
  private long tableRows(final TableSource table) {
    final long records = database.countType(table.table().name(), !table.only());
    if (table.table().edgeScan() != Table.EdgeScan.VERTEX_WALK)
      return records;
    long vertices = 0;
    for (final String name : table.table().walkFromTables())
      // the statement may not read the vertices itself, and is not refused for the count of a table that it does not name
      if (ReadPermission.granted(database, name))
        vertices += database.countType(name, true);
    return Math.max(records, vertices);
  }

  private static boolean isTable(final RelationSource source) {
    return source instanceof TableSource || source instanceof FilteredSource filtered && filtered.inner() instanceof TableSource;
  }

  /** The estimated number of rows of a source: type counts of the schema API, and constant guesses for a condition and a lookup. */
  private long estimate(final RelationSource source) {
    if (source instanceof FilteredSource filteredSource)
      return filteredSource.estimatedRows();
    if (source instanceof JoinSource joinSource)
      return joinSource.estimatedRows();
    if (source instanceof TableSource table) {
      final long count = Math.max(1L, tableRows(table));
      return switch (table.access()) {
        case ID -> 1L;
        case INDEX -> {
          final long found = table.lookupRows(MAX_COUNTED_ROWS);
          yield found >= 0 && found < MAX_COUNTED_ROWS ? Math.max(1L, found) : Math.max(1L, count / 10);
        }
        default -> count;
      };
    }
    return guessed(source);
  }

  /** The rows of what is no table: a constant, or fewer when a {@code LIMIT} says so. */
  private static long guessed(final RelationSource source) {
    final long most = source.mostRows();
    return most < 0 ? 1000L : Math.clamp(most, 1L, 1000L);
  }
}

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

import com.arcadedb.schema.ForeignKey;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.Identifiable;
import com.arcadedb.database.ImmutableDocument;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.MutableEdge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.index.ConsistentKeyLookup;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLReferenceException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.DeleteStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.MergeStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.ast.UpdateStatement;
import com.arcadedb.query.postgresql.ast.WithWriteStatement;
import com.arcadedb.query.postgresql.ast.WriteStatement;
import com.arcadedb.query.postgresql.ast.WriteValue;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.TransactionClock;
import com.arcadedb.query.postgresql.catalog.ClockDefault;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.infoschema.InformationSchema;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Property;
import com.arcadedb.security.SecurityHelper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.Set;

/**
 * Turns an {@code INSERT}, an {@code UPDATE} or a {@code DELETE} on a document or a vertex table into a {@link WritePlan}
 * (fork issue #29). The rows are the records of the type: nothing is copied or converted, and the table view is written through
 * the same records that {@code sql} and Cypher read.
 *
 * <ul>
 * <li><b>INSERT</b> creates one record per row of {@code VALUES} or of the {@code SELECT}. A column that is not given, or given as
 * {@code DEFAULT}, takes the default of its property, else it is absent, which reads as {@code NULL}; an explicit {@code NULL} is
 * not replaced by the default. The record id column {@code rid} is never settable ({@code 428C9}; a property of the user is an
 * ordinary column and is set like any other, one named {@code id} included), a column that the table does not have is
 * {@code 42703}, a property that is {@code NOTNULL} or {@code MANDATORY} and has no value is {@code 23502}, a unique index that
 * already holds the key is {@code 23505}, and a {@code LINK} that does not name an existing record of its type is {@code 23503}.</li>
 * <li><b>UPDATE</b> and <b>DELETE</b> find their rows with the access path of the read side ({@link SelectPlanner}: the record id
 * for {@code id = ...}, an index for {@code column = ...}, else a scan of the type, with its subtypes unless {@code ONLY}), and
 * keep the whole {@code WHERE} clause as a filter, so the path never changes the answer. The rows are found first and changed
 * after, so a statement sees the table as it was when it started. A vertex that is deleted takes its edges with it, as in
 * ArcadeDB, which is what {@code ON DELETE CASCADE} does.</li>
 * <li><b>ON CONFLICT</b> on an {@code INSERT} (document, vertex, and regular edge tables) is the upsert: a row that would break a
 * unique index is skipped ({@code DO NOTHING}) or changes the row that is there ({@code DO UPDATE}, which reads that row by the table name or its
 * alias and the proposed one as {@code EXCLUDED}); see {@link Upsert}.</li>
 * <li>An edge table is written through its two endpoint columns. {@code INSERT} creates one edge between the vertices named by
 * {@code source_id} and {@code target_id}, both required (else {@code 23502}), both an existing vertex (else {@code 23503}), and
 * for a type with declared endpoint tables a vertex of that table; an end that refers to a key (fork issue #213) names the vertex
 * by the key, and the rules of the reference hold for the writes of the referenced table ({@link LinkKeys}); the edge properties are
 * given as for any record. A
 * lightweight edge type is written the same way and keeps no record, so it has no property to give. {@code UPDATE} changes edge
 * properties only: {@code source_id} and {@code target_id} are {@code 0A000} with the hint to delete the edge and insert it
 * again, and the record id column is {@code 428C9}. {@code DELETE} deletes the edges.</li>
 * </ul>
 * The answer is the number of rows in the column {@code count}, or the rows of {@code RETURNING}; see
 * {@link PostgreSQLResultSet#affectedRows()}.
 */
public final class WritePlanner {
  /** The value of a {@code DEFAULT} between the slots of a row. */
  private static final Object DEFAULT = new Object();

  private static final List<PostgreSQLResultSet.Column> COUNT_COLUMN = List.of(new PostgreSQLResultSet.Column("count", "int8"));

  /** One value of a row of {@code VALUES}: an expression of no row, or {@code null} for {@code DEFAULT}, and the type it counts as. */
  private record Slot(Evaluable value, PgType type) {
  }

  /** The columns and the expressions of a {@code RETURNING} list. */
  private record Returning(List<PostgreSQLResultSet.Column> columns, List<Evaluable> outputs, int xmaxSlot) {
    Returning(final List<PostgreSQLResultSet.Column> columns, final List<Evaluable> outputs) {
      this(columns, outputs, -1);
    }

    boolean present() {
      return !outputs.isEmpty();
    }

    List<PgType> types() {
      return outputs.stream().map(Evaluable::type).toList();
    }
  }

  /** A row of an {@code UPDATE} or a {@code DELETE} that the {@code WHERE} clause let through, with what it will be set to. */
  private record Match(Document record, Object[] values) {
  }

  /**
   * The memory of the rows that an {@code INSERT}, an {@code UPDATE}, a {@code DELETE}, or a {@code MERGE} keeps until it has found
   * the last of them and begins to write (fork issues #715 and #750). The records themselves are kept, not their ids: a record
   * knows when it was read, so a value that was computed from it is not written over what another transaction committed since.
   */
  private static final class MatchedRows {
    /** An estimate of a record without its content, and of the entry that holds it. */
    private static final long RECORD_BYTES = 200;

    private static final Object[] NO_VALUES = new Object[0];

    private final BuildMemory memory = BuildMemory.ofAnswer(BuildMemory.configuredCapBytes(), "an INSERT, an UPDATE, a DELETE, or a MERGE",
        "every row that it writes is kept in memory until the last one is found; write the rows in parts, with a condition on a "
            + "key, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)");

    private Object[] last;

    /** Counts a record that is kept, which gives up the page it was read from, and the values that go with it, if any. */
    void keep(final Document record, final Object[] values) {
      final int content = record instanceof ImmutableDocument stored ? stored.ownContent() : 0;
      memory.chargeBytes(RECORD_BYTES + content);
      if (values != null)
        keep(values);
    }

    /** Counts values that are kept without their record: what a row is set to, or a row of {@code RETURNING}. */
    Object[] keep(final Object[] values) {
      return keep(values, NO_VALUES);
    }

    /** Counts a row of {@code RETURNING}, without the values of the row that was written, which is counted already. */
    Object[] keep(final Object[] values, final Object[] written) {
      long bytes = BuildMemory.sizeOf(values);
      for (int i = 0; i < values.length; i++)
        // one object that every row holds: a DEFAULT, a constant, a parameter
        if (values[i] == DEFAULT || last != null && i < last.length && values[i] == last[i] || holds(written, values[i]))
          bytes -= BuildMemory.sizeOf(values[i]);
      last = values;
      memory.chargeBytes(bytes);
      return values;
    }

    /** Whether the row holds this very object. */
    private static boolean holds(final Object[] row, final Object value) {
      for (final Object held : row)
        if (held == value)
          return true;
      return false;
    }
  }

  /** A row of an {@code INSERT} on an edge table: the values of its two ends and the properties of its edge. */
  private record NewEdge(Object source, Object target, Map<String, Object> properties) {
  }

  private final Database           database;
  private final Parameters         parameters;
  private final SelectPlanner      selectPlanner;
  private final RelationalCatalog  catalog;
  /** The rules of the ends of link tables that refer to a key (fork issue #213). */
  private final LinkKeys           linkKeys;
  /** The rows that the other writes of the same {@code WITH} wrote, {@code null} for a statement of its own (fork issue #381). */
  private final StatementChanges   changes;

  public WritePlanner(final Database database, final Parameters parameters) {
    this(database, RelationalCatalog.of(database), parameters);
  }

  /** A planner over a catalog that the caller keeps while the schema does not change (fork issue #88). */
  public WritePlanner(final Database database, final RelationalCatalog catalog, final Parameters parameters) {
    this.database = database;
    this.parameters = parameters;
    this.selectPlanner = new SelectPlanner(database, catalog, parameters);
    this.selectPlanner.markWrite();
    this.catalog = selectPlanner.catalog();
    this.linkKeys = new LinkKeys(this.catalog);
    this.changes = null;
  }

  /**
   * A planner of a write inside a {@code WITH} (fork issue #381): its queries read the names of the {@code WITH} that the planner
   * of the select side knows, and it skips and refuses rows by what the other writes of the statement wrote.
   */
  WritePlanner(final Database database, final SelectPlanner selectPlanner, final Parameters parameters,
      final StatementChanges changes) {
    this.database = database;
    this.parameters = parameters;
    this.selectPlanner = selectPlanner;
    selectPlanner.markWrite();
    this.catalog = selectPlanner.catalog();
    this.linkKeys = new LinkKeys(this.catalog);
    this.changes = changes;
  }

  public WritePlan plan(final WriteStatement statement) {
    // a write behind a WITH marks its target when it is planned itself
    if (!(statement instanceof WithWriteStatement))
      selectPlanner.markTarget(statement.table());
    if (statement instanceof InsertStatement insert) {
      final Table table = resolveTable(insert.table(), "INSERT");
      final String written = insert.table().name().get(insert.table().name().size() - 1).value();
      // RETURNING and ON CONFLICT read the table
      if (insert.onConflict() == null && insert.returning().isEmpty())
        return ReadPermission.withoutDescribing(database, table.name(), written, "42", () -> insert(insert));
      SecurityHelper.requireReadOfTable((DatabaseInternal) database, table.documentType(), true, written);
      return insert(insert);
    }
    if (statement instanceof WithWriteStatement with) {
      // PostgreSQL rejects the keyword before resolving any CTE or the target, even without a self-reference.
      if (with.recursive() && with.write() instanceof MergeStatement)
        throw new PostgreSQLEvaluationException("42601", "WITH RECURSIVE is not supported for MERGE statement");
      final DataModifyingWith plan = selectPlanner.planWithWrite(with);
      return new WritePlan(plan.steps(), plan.columns(), plan.outputTypes(), plan::execute);
    }
    if (statement instanceof UpdateStatement update)
      return update(update);
    if (statement instanceof MergeStatement merge) {
      // the join reads the table
      final Table table = resolveTable(merge.table(), "MERGE");
      SecurityHelper.requireReadOfTable((DatabaseInternal) database, table.documentType(), true,
          merge.table().name().get(merge.table().name().size() - 1).value());
      return merge(merge);
    }
    return delete((DeleteStatement) statement);
  }

  // ------------------------------------------------------------------------------------------------ the table

  private static Identifier identifier(final Name name) {
    return new Identifier(name.value(), name.quoted());
  }

  private Table resolveTable(final TableReference.Table reference, final String verb) {
    final List<Name> name = reference.name();
    if (InformationSchema.resolve(reference, catalog, database) != null)
      throw new PostgreSQLEvaluationException("55000", "cannot change view \"" + name.get(name.size() - 1).value() + "\"");
    final String written = name.get(name.size() - 1).value();
    if ((name.size() == 1 || catalog.isSchema(identifier(name.get(0)))) && Views.find(database, written) != null)
      throw new PostgreSQLEvaluationException("55000", (switch (verb) {
        case "INSERT" -> "cannot insert into view \"" + written + "\"";
        case "UPDATE" -> "cannot update view \"" + written + "\"";
        case "DELETE" -> "cannot delete from view \"" + written + "\"";
        default -> "cannot change view \"" + written + "\"";
      }) + ". Hint: A view is read only: write to the table that the view reads");
    final Table table = name.size() == 1 ? catalog.table(identifier(name.get(0)))
        : catalog.table(identifier(name.get(0)), identifier(name.get(1)));
    // the samples of a time series type are written by the engine's own paths (fork issue #36)
    if (table.documentType() instanceof com.arcadedb.schema.TimeSeriesType)
      throw PostgreSQLEvaluationException.unsupported("A time series type is read only in the postgresql language: " + verb
          + " of \"" + table.name() + "\" is not supported");
    // an UPDATE and a DELETE read the rows they change (fork issue #361)
    if (!"INSERT".equals(verb))
      SecurityHelper.requireReadOfTable((DatabaseInternal) database, table.documentType(), !reference.only(),
          name.get(name.size() - 1).value());
    return table;
  }

  private static String relationOf(final TableReference.Table reference, final Table table) {
    return reference.alias() != null ? reference.alias().value() : table.name();
  }

  // ------------------------------------------------------------------------------------------------ INSERT

  /** The write of the rows of a query, whose columns have these types, into a table that {@code CREATE TABLE AS} has just made. */
  WritePlan planFill(final TableReference.Table reference, final PgType[] types, final RowStore rows) {
    final Table table = resolveTable(reference, "INSERT");
    final List<Column> targets = table.insertColumns();
    final Returning nothing = returning(List.of(), new TableSource(database, table, table.name(), false));
    return new WritePlan(List.of("INSERT INTO " + table.name()), List.of(), List.of(), db -> {
      long written = 0;
      for (final Iterator<Object[]> each = StatementGuard.over(rows.read()); each.hasNext(); written++)
        newRecord(db, table, targets, converted(each.next(), types, targets, new boolean[types.length])).save();
      return answer(db, nothing, List.of(), written, List.of());
    });
  }

  /** The rows of the query of a write, one at a time, so that the write counts each one before the next is made. */
  static void forEachRow(final QueryPlan plan, final Parameters parameters, final Consumer<Object[]> sink) {
    // a sort or a DISTINCT that gives its rows one at a time writes files over its cap; where it may not, it has the cap of an answer
    if (parameters.temporaryFiles() != null && parameters.temporaryFiles().enabled())
      plan.forEachRow(null, sink);
    else
      plan.rows(BuildMemory.ofAnswer(BuildMemory.configuredCapBytes(), "the query of a write",
          "its rows are kept in memory, because arcadedb.postgresql.temporaryFileLimit is 0 or the data is encrypted; write the rows in "
              + "parts, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)")).forEach(sink);
  }

  private WritePlan insert(final InsertStatement insert) {
    final Table table = resolveTable(insert.table(), "INSERT");
    final TableSource shape = new TableSource(database, table, relationOf(insert.table(), table), false);
    final ExpressionCompiler constants = new ExpressionCompiler(new RelationScope(List.of(), catalog, selectPlanner.subqueries()), parameters);

    final List<Column> targets = new ArrayList<>();
    for (final Name name : insert.columns()) {
      final Column column = table.column(identifier(name));
      if (targets.contains(column))
        throw new PostgreSQLEvaluationException("42701", "column \"" + column.name() + "\" specified more than once");
      targets.add(column);
    }
    final boolean explicitColumns = !targets.isEmpty();

    final List<String> steps = new ArrayList<>();
    List<Slot[]> valueRows = null;
    QueryPlan selectPlan = null;
    PgType[] selectTypes = null;
    final int width;

    if (insert.source() instanceof InsertStatement.DefaultValues) {
      width = 0;
      valueRows = new ArrayList<>();
      valueRows.add(new Slot[0]);
      steps.add("INSERT INTO " + table.name() + " DEFAULT VALUES");
    } else if (insert.source() instanceof InsertStatement.Values values) {
      width = values.rows().get(0).size();
      valueRows = new ArrayList<>();
      for (final List<WriteValue> row : values.rows()) {
        final Slot[] slots = new Slot[row.size()];
        for (int i = 0; i < slots.length; i++) {
          final WriteValue item = row.get(i);
          if (item.isDefault())
            slots[i] = new Slot(null, PgType.UNKNOWN);
          else {
            final Evaluable value = constants.compile(item.expression());
            slots[i] = new Slot(value, effectiveType(item.expression(), value));
          }
        }
        valueRows.add(slots);
      }
      steps.add("INSERT INTO " + table.name() + ": " + valueRows.size() + " row(s) of VALUES"
          + (table.kind() == Table.Kind.EDGE ? ", one edge each between source_id and target_id" : ""));
    } else {
      final InsertStatement.Query query = (InsertStatement.Query) insert.source();
      selectPlan = selectPlanner.planForInsert(query.query(), query.untypedLiterals());
      width = selectPlan.columns().size();
      // the types of the plan and not the names of them: the name of an enum type is no type of the language (fork issue #1015). An
      // unknown output (a string literal or NULL) takes the type of the column it goes into
      selectTypes = selectPlan.outputTypes().toArray(PgType[]::new);
      for (int i = 0; i < width; i++)
        if (isDescribedEnum(selectTypes[i], selectPlan.columns().get(i).typeName()))
          selectTypes[i] = PgType.UNKNOWN;
      steps.add("INSERT INTO " + table.name() + " FROM");
      for (final String line : selectPlan.steps())
        steps.add("  " + line);
    }

    // no column list: the first columns of the table, as many as the rows have
    if (!explicitColumns && !(insert.source() instanceof InsertStatement.DefaultValues)) {
      final List<Column> all = table.insertColumns();
      if (width > all.size())
        throw new PostgreSQLEvaluationException("42601", "INSERT has more expressions than target columns");
      targets.addAll(all.subList(0, width));
    }
    if (!(insert.source() instanceof InsertStatement.DefaultValues) && explicitColumns) {
      if (width > targets.size())
        throw new PostgreSQLEvaluationException("42601", "INSERT has more expressions than target columns");
      if (width < targets.size())
        throw new PostgreSQLEvaluationException("42601", "INSERT has more target columns than expressions");
    }

    // OVERRIDING USER VALUE: an identity column takes its next value, whatever is written for it
    final boolean[] ignored = new boolean[targets.size()];
    if (insert.overriding() == InsertStatement.Overriding.USER_VALUE)
      for (int i = 0; i < ignored.length; i++)
        ignored[i] = targets.get(i).identityGeneration() != null;

    // what can go into each column, checked before a row is read
    if (valueRows != null)
      for (int r = 0; r < valueRows.size(); r++) {
        final Slot[] row = valueRows.get(r);
        for (int i = 0; i < row.length; i++) {
          checkSlot(targets.get(i), row[i].value(), row[i].type(), insert.overriding());
          if (ignored[i] && row[i].value() != null) {
            // as PostgreSQL, the type of what is not used is checked, and it is not evaluated
            checkLiteral(((InsertStatement.Values) insert.source()).rows().get(r).get(i).expression(), targets.get(i));
            row[i] = new Slot(null, PgType.UNKNOWN);
          }
        }
      }
    if (selectTypes != null)
      for (int i = 0; i < width; i++) {
        final Column target = targets.get(i);
        selectPlan.inferParameter(i, Assignments.typeOf(target),
            target.type().isArray() ? Assignments.arrayName(target) : target.typeName());
        checkSlot(targets.get(i), new Evaluable.Slot(selectTypes[i], selectPlan.columns().get(i).typeName(), i), selectTypes[i],
            insert.overriding());
      }

    final Upsert upsert = insert.onConflict() == null ? null : new Upsert(insert.onConflict(), table, shape);
    if (upsert != null)
      steps.add(upsert.describe());

    final Returning returning = returning(insert.returning(), shape, true);
    if (returning.present())
      steps.add("RETURNING " + returning.columns().size() + " column(s)");

    final List<Slot[]> plannedRows = valueRows;
    final QueryPlan plannedSelect = selectPlan;
    final PgType[] plannedTypes = selectTypes;
    return new WritePlan(steps, returning.columns(), returning.types(), db -> {
      final StatementGuard guard = StatementGuard.current();
      // the rows are all found before the first is written, so INSERT INTO t SELECT ... FROM t sees the table as it was
      final List<Object[]> rows = new ArrayList<>();
      final MatchedRows kept = new MatchedRows();
      if (plannedRows != null) {
        for (final Slot[] slots : plannedRows) {
          final Object[] values = new Object[slots.length];
          for (int i = 0; i < slots.length; i++)
            values[i] = slots[i].value() == null ? DEFAULT
                : Assignments.convert(slots[i].value().eval(new Object[0]), slots[i].type(), targets.get(i));
          rows.add(values);
        }
      } else {
        forEachRow(plannedSelect, parameters, row -> rows.add(kept.keep(converted(row, plannedTypes, targets, ignored))));
      }

      final List<Object[]> returned = new ArrayList<>();
      long written = 0;
      if (table.kind() == Table.Kind.EDGE) {
        // as PostgreSQL does it: the values of every row are checked, then the rows its ends name, before an edge is made
        final List<NewEdge> edges = new ArrayList<>(rows.size());
        for (final Object[] values : rows)
          edges.add(readEdge(db, table, targets, values));
        // their ids alone: the vertices, with all they hold, are not kept
        final List<RID[]> ends = new ArrayList<>(edges.size());
        for (final NewEdge edge : edges) {
          guard.tick();
          ends.add(new RID[] { endpoint(db, table, Column.Kind.SOURCE, edge.source()).getIdentity(),
              endpoint(db, table, Column.Kind.TARGET, edge.target()).getIdentity() });
        }
        long made = 0;
        for (int i = 0; i < edges.size(); i++) {
          guard.tick();
          final Vertex from = asRead(db, ends.get(i)[0], null).asVertex();
          final Vertex to = asRead(db, ends.get(i)[1], null).asVertex();
          if (upsert != null) {
            // the link that holds the key of the proposed one (fork issue #429): found by its ends and the other columns
            final MutableEdge proposal = upsert.proposal(db, table, from, to, edges.get(i));
            final Document conflicting = upsert.findAndLock(db, table, proposal);
            if (conflicting != null) {
              if (changes != null && !upsert.doNothing())
                changes.change(conflicting);
              final MutableDocument updated = upsert.doNothing() ? null : upsert.update(db, table, conflicting, proposal);
              if (updated != null) {
                made++;
                if (returning.present())
                  returned.add(kept.keep(project(returning, shape.rowOf(updated), UPDATED)));
              }
              continue;
            }
          }
          checkEdgeKeys(db, table, from, to, edges.get(i));
          final Edge edge;
          try {
            edge = createEdge(db, table, from, to, edges.get(i));
          } catch (final DuplicatedKeyException e) {
            throw WriteErrors.translate(e, db);
          }
          if (changes != null)
            changes.inserted(edge);
          if (upsert != null)
            upsert.inserted(table, db, edge);
          made++;
          if (returning.present())
            returned.add(kept.keep(project(returning, shape.rowOf(edge), INSERTED),
                plannedRows == null ? rows.get(i) : MatchedRows.NO_VALUES));
        }
        return answer(db, returning, returned, made, steps);
      }
      for (final Object[] values : rows) {
        guard.tick();
        final MutableDocument record = newRecord(db, table, targets, values);
        if (upsert != null) {
          final Document conflicting = upsert.findAndLock(db, table, record);
          if (conflicting != null) {
            if (changes != null && !upsert.doNothing())
              changes.change(conflicting);
            final MutableDocument updated = upsert.doNothing() ? null : upsert.update(db, table, conflicting, record);
            if (updated != null) {
              written++;
              if (returning.present())
                returned.add(kept.keep(project(returning, shape.rowOf(updated), UPDATED)));
            }
            continue;
          }
        }
        checkUnique(db, record, null);
        record.save();
        if (changes != null)
          changes.inserted(record);
        if (upsert != null)
          upsert.inserted(table, db, record);
        written++;
        if (returning.present())
          returned.add(kept.keep(project(returning, shape.rowOf(record), INSERTED), plannedRows == null ? values : MatchedRows.NO_VALUES));
      }
      return answer(db, returning, returned, written, steps);
    });
  }

  /** A row of the query of an {@code INSERT} as the columns that it goes into hold it. */
  private static Object[] converted(final Object[] row, final PgType[] types, final List<Column> targets, final boolean[] ignored) {
    final Object[] values = new Object[row.length];
    for (int i = 0; i < values.length; i++)
      values[i] = ignored[i] ? DEFAULT : Assignments.convert(row[i], types[i], targets.get(i));
    return values;
  }

  /** The record that a row of values makes, checked but not saved. */
  private MutableDocument newRecord(final Database db, final Table table, final List<Column> targets, final Object[] values) {
    final MutableDocument record = table.kind() == Table.Kind.VERTEX ? db.newVertex(table.name()) : db.newDocument(table.name());
    final Set<String> given = new HashSet<>();
    for (int i = 0; i < values.length; i++) {
      final Column column = targets.get(i);
      if (values[i] == DEFAULT)
        continue;
      given.add(column.property());
      if (values[i] != null)
        record.set(column.property(), toEngine(db, table, column, values[i]));
      else
        setNull(table, record, column);
    }
    applyDefaults(table, record, given);
    requireValues(table, record);
    record.validate();
    return record;
  }

  /**
   * The {@code ON CONFLICT} clause of an {@code INSERT}, planned. A row is in conflict when a unique index already holds its key: the
   * one index that the target names, or, with no target (which {@code DO NOTHING} allows), any unique index of the type. A key with
   * a {@code NULL} in it conflicts with nothing, as in PostgreSQL. {@code DO NOTHING} skips the row. {@code DO UPDATE} changes the
   * row that is there: its {@code SET} items and {@code WHERE} read it by the table name (or the alias) and the proposed row as
   * {@code excluded}, so a bare column name that both have is {@code 42702}, as in PostgreSQL, and a column written with
   * {@code excluded} before it, where the table or its alias has that name, is {@code 42P09}. A row whose {@code WHERE} is not true is
   * left as it is and not counted. A row that would change what the same statement inserted or changed is {@code 21000}.
   *
   * <p>The rows that the statement itself inserted are kept by key, so a conflict inside one statement is found whether or not the
   * index shows a row of the open transaction.
   */
  private final class Upsert {
    private final List<Column>     target;
    /** The {@code WHERE} of the target, which lets a partial index be inferred; {@code null} when there is none. */
    private final Expression       predicate;
    /** How {@code DO UPDATE} locks its row, {@code null} before the first. */
    private RowMode                mode;
    private final TableSource      existing;
    private final TableSource      proposed;
    private final SetList          set;
    private final Evaluable        where;
    private final String           text;
    /** the rows this statement inserted, by index name and key: a second row with the key is a conflict with them */
    private final Map<String, Map<List<Object>, Document>> own     = new HashMap<>();
    /** the rows this statement inserted or changed under {@code DO UPDATE} */
    private final Set<RID>                                 touched = new HashSet<>();

    Upsert(final InsertStatement.OnConflict clause, final Table table, final TableSource shape) {
      // a lightweight edge has no record, so no index holds its key (fork issue #429)
      if (table.kind() == Table.Kind.EDGE && ((EdgeType) database.getSchema().getType(table.name())).isLightweight())
        throw new PostgreSQLFeatureNotSupportedException("ON CONFLICT on the lightweight edge table " + table.name()
            + " is not supported: its edges have no record, so no index holds their key (" + clause.position() + ")");
      target = new ArrayList<>();
      predicate = clause.predicate();
      if (clause.constraint() != null) {
        // ON CONSTRAINT names a primary key or a unique key, which stands for its columns (fork issue #246)
        final Table.Key key = ConstraintNames.key(table, identifier(clause.constraint()).text());
        if (key == null)
          throw new PostgreSQLEvaluationException("42704",
              "constraint \"" + clause.constraint().value() + "\" for table \"" + table.name() + "\" does not exist");
        for (final String name : key.columns())
          target.add(table.column(Identifier.quoted(name)));
      }
      for (final Name name : clause.target()) {
        final Column column = table.column(identifier(name));
        if (!target.contains(column))
          target.add(column);
      }
      if (predicate != null) {
        try {
          CheckExpression.checkIndexCondition(table.name(), predicate,
              column -> table.findColumn(new Identifier(column, true)), database.getSchema());
        } catch (final PostgreSQLEvaluationException e) {
          // A target may repeat a stored predicate that read enum array elements as text. Never relax extra terms.
          if (target.isEmpty() || matching(table).stream().noneMatch(index -> index.getCondition() != null
              && conditionConjuncts(index.getCondition()).equals(conjuncts(predicate))))
            throw e;
          CheckExpression.checkLegacyIndexCondition(table.name(), predicate,
              column -> table.findColumn(new Identifier(column, true)), database.getSchema());
        }
      }
      // a target has to name a unique index, as PostgreSQL's inference does, also for DO NOTHING and also for an empty table
      if (!target.isEmpty() && matching(table).isEmpty())
        throw new PostgreSQLEvaluationException("42P10",
            "there is no unique or exclusion constraint matching the ON CONFLICT specification");
      existing = shape;
      if (clause.doNothing()) {
        proposed = null;
        set = null;
        where = null;
      } else {
        proposed = new TableSource(database, table, "excluded", false);
        final List<RelationSource.Field> fields = new ArrayList<>(shape.columns());
        fields.addAll(proposed.columns());
        RelationScope scope = new RelationScope(fields, catalog, selectPlanner.subqueries());
        // a table, or an alias, called excluded: the name stands for it and for the proposed row (fork issue #207)
        if (shape.columns().stream().anyMatch(field -> "excluded".equals(field.relation())))
          scope = scope.ambiguous("excluded");
        final ExpressionCompiler compiler = new ExpressionCompiler(scope, parameters);
        set = setList(clause.assignments(), table, compiler, false);
        where = clause.where() == null ? null : compiler.compileFilter(clause.where(), "WHERE");
      }
      text = "ON CONFLICT" + (target.isEmpty() ? "" : " (" + String.join(", ", target.stream().map(Column::name).toList()) + ")")
          + (clause.doNothing() ? " DO NOTHING" : " DO UPDATE SET " + set.columns().size() + " column(s)"
          + (where == null ? "" : " WHERE"));
    }

    String describe() {
      return text;
    }

    boolean doNothing() {
      return set == null;
    }

    /**
     * Whether the condition of a partial index follows from the {@code WHERE} of the target: each term of its {@code AND} is
     * written in that too. PostgreSQL proves more implications (fork issue #978).
     */
    private boolean implied(final String condition) {
      return condition == null || predicate != null && conjuncts(predicate).containsAll(conditionConjuncts(condition));
    }

    /** The unique indexes whose key is the target, or every unique index when the clause has no target. */
    private List<TypeIndex> matching(final Table table) {
      final List<TypeIndex> found = new ArrayList<>();
      final Set<String> wanted = new HashSet<>();
      // the ends of a link table are the endpoints @out and @in of the index (fork issue #429)
      for (final Column column : target)
        wanted.add(column.kind() == Column.Kind.PROPERTY ? column.property()
            : column.kind() == Column.Kind.SOURCE ? Property.OUT_PROPERTY
            : column.kind() == Column.Kind.TARGET ? Property.IN_PROPERTY : "#" + column.name());
      for (final TypeIndex index : database.getSchema().getType(table.name()).getMaintainedIndexes(true))
        if (index.isUnique() && (target.isEmpty() || new HashSet<>(index.getPropertyNames()).equals(wanted)
            && implied(index.getCondition())))
          found.add(index);
      return found;
    }

    /**
     * The proposed row of a link table, as an edge that is not saved: its endpoints are the two vertices, so the keys over
     * {@code @out} and {@code @in} read them, and it is the row that {@code EXCLUDED} reads.
     */
    MutableEdge proposal(final Database db, final Table table, final Vertex from, final Vertex to, final NewEdge edge) {
      final MutableEdge proposed = new MutableEdge(db, (EdgeType) db.getSchema().getType(table.name()), from.getIdentity(),
          to.getIdentity());
      for (final Map.Entry<String, Object> property : edge.properties().entrySet())
        proposed.set(property.getKey(), property.getValue());
      return proposed;
    }

    /**
     * {@link #find}, and locks the row for {@code DO UPDATE}, also when the {@code WHERE} leaves it as it is, as in PostgreSQL. When
     * another transaction changed it before that, the key is looked up again: the row may be gone, or have another key.
     */
    Document findAndLock(final Database db, final Table table, final MutableDocument record) {
      final RowLocks locks = doNothing() ? null : RowLocks.ofWrite((DatabaseInternal) db);
      if (locks != null && mode == null)
        mode = updateMode(table.documentType(), set.columns());
      while (true) {
        final Document found = find(db, table, record);
        if (found == null || locks == null || locks.lock(read(found, mode)))
          return found;
      }
    }

    /** The row that holds the key of the proposed one, {@code null} when there is none. */
    Document find(final Database db, final Table table, final MutableDocument record) {
      for (final TypeIndex index : matching(table)) {
        // a row outside the condition of a partial index conflicts with none in it
        if (!held(db, index, record))
          continue;
        final List<String> properties = index.getPropertyNames();
        final Object[] keys = new Object[properties.size()];
        boolean complete = true;
        for (int i = 0; i < keys.length; i++) {
          keys[i] = record.get(properties.get(i));
          complete &= keys[i] != null;
        }
        if (!complete)
          continue;
        final Document previous = own.getOrDefault(index.getName(), Map.of()).get(Arrays.asList(keys));
        final Document found;
        if (previous != null)
          found = previous;
        else {
          // the entry and its record are read from one commit: a commit makes its pages visible one at a time (fork issue #371)
          final IndexCursor cursor = ConsistentKeyLookup.get(db, index, keys);
          if (!cursor.hasNext())
            continue;
          found = cursor.next().asDocument();
        }
        if (!doNothing() && touched.contains(found.getIdentity()))
          throw new PostgreSQLEvaluationException("21000", "ON CONFLICT DO UPDATE command cannot affect row a second time");
        return found;
      }
      return null;
    }

    /** Remembers a row that the statement inserted, under the key of every unique index it can conflict on. */
    void inserted(final Table table, final Database db, final Document record) {
      for (final TypeIndex index : matching(table)) {
        if (!held(db, index, record))
          continue;
        final List<String> properties = index.getPropertyNames();
        final List<Object> keys = new ArrayList<>();
        for (final String property : properties)
          keys.add(record.get(property));
        if (keys.contains(null))
          continue;
        own.computeIfAbsent(index.getName(), name -> new HashMap<>()).put(keys, record);
      }
      if (!doNothing())
        touched.add(record.getIdentity());
    }

    /** {@code DO UPDATE}: the changed row, or {@code null} when the {@code WHERE} is not true and the row is left as it is. */
    MutableDocument update(final Database db, final Table table, final Document found, final MutableDocument record) {
      final Object[] there = existing.rowOf(found);
      final Object[] proposal = proposed.rowOf(record);
      final Object[] both = Arrays.copyOf(there, there.length + proposal.length);
      System.arraycopy(proposal, 0, both, there.length, proposal.length);
      if (where != null && !Boolean.TRUE.equals(where.eval(both)))
        return null;
      final Object[] values = new Object[set.columns().size()];
      for (int i = 0; i < values.length; i++)
        values[i] = set.values().get(i) == null ? DEFAULT
            : Assignments.convert(set.values().get(i).eval(both), set.types().get(i), set.columns().get(i));
      if (!linkKeys.isEmpty()) {
        final List<LinkKeys.Change> changes = new ArrayList<>();
        addKeyChanges(changes, db, table, found, set.columns(), values);
        linkKeys.beforeUpdate(db, changes);
      }
      final MutableDocument changed = found.modify();
      final Set<String> properties = applySet(db, table, changed, set.columns(), values);
      requireValues(table, changed);
      changed.validate();
      checkUnique(db, changed, properties);
      changed.save();
      touched.add(changed.getIdentity());
      return changed;
    }
  }

  /** The {@code SET} list of an {@code UPDATE} or of a {@code DO UPDATE}: the columns, what they are set to and the type of each. */
  private record SetList(List<Column> columns, List<Evaluable> values, List<PgType> types) {
  }

  private SetList setList(final List<UpdateStatement.Assignment> assignments, final Table table, final ExpressionCompiler compiler,
      final boolean movesEnds) {
    final List<Column> columns = new ArrayList<>();
    final List<Evaluable> values = new ArrayList<>();
    final List<PgType> types = new ArrayList<>();
    for (final UpdateStatement.Assignment assignment : assignments) {
      final Column column = table.column(identifier(assignment.column()));
      if (columns.contains(column))
        throw new PostgreSQLEvaluationException("42601", "multiple assignments to the same column \"" + column.name() + "\"");
      final boolean end = column.kind() == Column.Kind.SOURCE || column.kind() == Column.Kind.TARGET;
      if (end && !movesEnds)
        throw new PostgreSQLFeatureNotSupportedException("UPDATE of the column " + column.name() + " of the edge table " + table.name()
            + " is not supported in ON CONFLICT DO UPDATE: use a plain UPDATE (" + assignment.position() + ")");
      if (!end && (column.isSynthetic() || column.isGeneratedAlways() || column.isGenerated()) && !assignment.value().isDefault())
        throw new PostgreSQLEvaluationException("428C9", "column \"" + column.name() + "\" can only be updated to DEFAULT. Detail: Column \""
            + column.name() + "\" " + whyNotWritten(column));
      Evaluable value = null;
      PgType type = PgType.UNKNOWN;
      if (!assignment.value().isDefault()) {
        value = compiler.compile(assignment.value().expression());
        type = effectiveType(assignment.value().expression(), value);
        Assignments.inferParameter(value, column);
        if (!(value instanceof Evaluable.Constant constant && constant.value() == null))
          Assignments.check(type, value.typeName(), column);
        checkLiteral(assignment.value().expression(), column);
      }
      columns.add(column);
      values.add(value);
      types.add(type);
    }
    return new SetList(columns, values, types);
  }

  /** Sets the columns of a record to the values computed for them; the result is the properties that were set. */
  private Set<String> applySet(final Database db, final Table table, final MutableDocument record, final List<Column> columns,
      final Object[] values) {
    final Set<String> changed = new HashSet<>();
    for (int i = 0; i < columns.size(); i++) {
      final Column column = columns.get(i);
      if (column.isSynthetic())
        continue;
      Object value = values[i];
      if (showsAlready(record, column, value)) {
        // still one of the columns that were set, for the keys that are checked again
        changed.add(column.property());
      } else if (value == DEFAULT) {
        value = defaultOf(table, column);
        changed.add(column.property());
        if (value == null)
          setNull(table, record, column);
        else
          record.set(column.property(), value);
      } else {
        changed.add(column.property());
        if (value == null)
          setNull(table, record, column);
        else
          record.set(column.property(), toEngine(db, table, column, value));
      }
    }
    return changed;
  }

  /**
   * Whether a record holds, under a property that its type does not declare, what the row already shows as {@code value}. Such a
   * property holds a value of any class, such as a date or a link in a {@code jsonb} column, and writing back what the row shows
   * would store another class, so the property stays as it is.
   */
  private static boolean showsAlready(final Document record, final Column column, final Object value) {
    // a text column is refused, or stores the text that it shows
    if (value == DEFAULT || column.undeclaredKinds() == 0 || column.type() == ColumnType.TEXT || !record.has(column.property())
        || record.getType().getPolymorphicPropertyIfExists(column.property()) != null)
      return false;
    final Object shown = Casts.fromColumn(column.read(record), column.type(), PgType.of(column.type()));
    if (shown == null || value == null)
      return shown == value;
    // by the text for jsonb: 1 and 1.0 are equal numbers that show differently
    return column.type() == ColumnType.JSONB ? Jsonb.write(shown).equals(Jsonb.write(value)) : Objects.deepEquals(shown, value);
  }

  /**
   * Adds the values that a {@code SET} list is about to give the properties that ends of link tables refer to. A {@code DEFAULT}
   * of such a property is read here and put in its place among the values, once: a serial column takes its next number.
   */
  private void addKeyChanges(final List<LinkKeys.Change> changes, final Database db, final Table table, final Document record,
      final List<Column> columns, final Object[] values) {
    for (int i = 0; i < columns.size(); i++) {
      final Column column = columns.get(i);
      if (column.isSynthetic() || !linkKeys.isKey(column.property()))
        continue;
      if (values[i] == DEFAULT)
        values[i] = defaultOf(table, column);
      changes.add(new LinkKeys.Change(record, column.property(),
          values[i] == null ? null : toEngine(db, table, column, values[i])));
    }
  }

  /** The type a slot counts as: a text parameter is {@code unknown} as it is in PostgreSQL, which gives it the type of its column. */
  private static PgType effectiveType(final Expression expression, final Evaluable value) {
    // the array of an enum type says what it is (fork issue #999)
    if (expression instanceof Expression.ParameterRef && takesColumnType(value.type()) && !ValueInput.isEnumArray(value.typeName()))
      return PgType.UNKNOWN;
    return value.type();
  }

  /** A {@code NULL} or a string literal on its own, which has no type until the column it is written to gives it one. */
  private static boolean untypedLiteral(final Expression expression) {
    return expression instanceof Expression.NullLiteral || expression instanceof Expression.StringLiteral;
  }

  /**
   * Reads a string literal as a value of its column when the statement is planned, as PostgreSQL does: a text that the type does
   * not take is an error also when the statement writes no row.
   */
  private static void checkLiteral(final Expression expression, final Column column) {
    if (expression instanceof Expression.StringLiteral literal)
      Assignments.convert(literal.value(), PgType.UNKNOWN, column);
  }

  /** The types of a bound value that the column decides: text, and the Java values of the types that have no Java class of their own. */
  private static boolean takesColumnType(final PgType type) {
    return type.isText() || type.isOpaque() || type == PgType.VECTOR;
  }

  /** A parameter of a described statement that took the type of an enum column: it knows that it is an enum, and not which one. */
  private boolean isDescribedEnum(final PgType type, final String typeName) {
    return parameters.isDescribing() && type == PgType.ENUM && PgType.ENUM.typeName().equals(typeName);
  }

  /** The checks of one value against its column that need no row: {@code id}, the types the language does not write yet, the cast. */
  private static void checkSlot(final Column column, final Evaluable value, final PgType type,
      final InsertStatement.Overriding overriding) {
    if (value == null)
      return;
    // the record id is the engine's: no value of a statement can be stored there, so OVERRIDING SYSTEM VALUE does not open it
    final boolean overridden = overriding == InsertStatement.Overriding.USER_VALUE
        || overriding == InsertStatement.Overriding.SYSTEM_VALUE && column.kind() == Column.Kind.PROPERTY;
    if (column.isGenerated())
      throw new PostgreSQLEvaluationException("428C9", "cannot insert a non-DEFAULT value into column \"" + column.name()
          + "\". Detail: Column \"" + column.name() + "\" " + whyNotWritten(column));
    if (column.isGeneratedAlways() && !overridden)
      throw new PostgreSQLEvaluationException("428C9", "cannot insert a non-DEFAULT value into column \"" + column.name()
          + "\". Detail: Column \"" + column.name() + "\" is an identity column defined as GENERATED ALWAYS. Hint: leave the column"
          + " out of the column list or write DEFAULT: " + (column.kind() == Column.Kind.IDENTITY
          ? "the engine gives the record id of the new row"
          : "the next number is given. To write values of your own, add OVERRIDING SYSTEM VALUE"));
    Assignments.inferParameter(value, column);
    if (value instanceof Evaluable.Constant constant && constant.value() == null)
      return;
    Assignments.check(type, value.typeName(), column);
  }

  /**
   * One edge of an {@code INSERT} on an edge table: between the vertices {@code source_id} and {@code target_id} name, with the
   * properties given. A lightweight edge type keeps no record, a regular one gets its record from the engine. This reads and
   * checks one row; {@link #createEdge} makes its edge.
   */
  private NewEdge readEdge(final Database db, final Table table, final List<Column> targets, final Object[] values) {
    Object source = null;
    Object target = null;
    final Map<String, Object> properties = new LinkedHashMap<>();
    final Set<String> given = new HashSet<>();
    for (int i = 0; i < values.length; i++) {
      final Column column = targets.get(i);
      if (values[i] == DEFAULT)
        continue;
      switch (column.kind()) {
      case SOURCE -> source = values[i];
      case TARGET -> target = values[i];
      case PROPERTY -> {
        given.add(column.property());
        if (values[i] != null)
          properties.put(column.property(), toEngine(db, table, column, values[i]));
      }
      default -> {
      }
      }
    }
    if (source == null)
      throw notNull(table, nameOf(table, Column.Kind.SOURCE));
    if (target == null)
      throw notNull(table, nameOf(table, Column.Kind.TARGET));

    for (final Column column : table.columns()) {
      if (column.kind() != Column.Kind.PROPERTY || given.contains(column.property()))
        continue;
      final Object value = defaultOf(table, column);
      if (value != null)
        properties.put(column.property(), value);
    }
    requireValues(table, properties::get);
    return new NewEdge(source, target, properties);
  }

  /**
   * The unique indexes of an edge type, checked before the edge is made as {@link #checkUnique} checks a vertex before it is saved
   * (once the edge is saved, a unique index reads the key as the new edge's within the transaction): a key over the endpoints and
   * other columns (fork issue #228) takes the two vertices for {@code @out} and {@code @in}. A key with a column that the row
   * leaves to its default is left to the commit.
   */
  private static void checkEdgeKeys(final Database db, final Table table, final Vertex from, final Vertex to, final NewEdge edge) {
    final DocumentType type = db.getSchema().getType(table.name());
    for (final TypeIndex index : type.getMaintainedIndexes(true)) {
      if (!index.isUnique())
        continue;
      if (index.getCondition() != null && !held(db, index,
          new MutableEdge(db, (EdgeType) type, from.getIdentity(), to.getIdentity()).set(edge.properties())))
        continue;
      final List<String> properties = index.getPropertyNames();
      final Object[] keys = new Object[properties.size()];
      boolean complete = true;
      for (int i = 0; i < keys.length; i++) {
        final String property = properties.get(i);
        keys[i] = Property.OUT_PROPERTY.equals(property) ? from.getIdentity()
            : Property.IN_PROPERTY.equals(property) ? to.getIdentity() : edge.properties().get(property);
        complete &= keys[i] != null;
      }
      if (!complete)
        continue;
      final IndexCursor cursor = index.get(keys);
      if (cursor.hasNext())
        throw new PostgreSQLEvaluationException("23505", "duplicate key value violates unique constraint \"" + ConstraintNames.of(db, index.getName())
            + "\": the key already exists in " + type.getName(),
            new DuplicatedKeyException(index.getName(), Arrays.toString(keys), cursor.next().getIdentity()));
    }
  }

  /** The edge of one new row: between the two vertices its ends name, with the properties of the row. */
  private Edge createEdge(final Database db, final Table table, final Vertex from, final Vertex to, final NewEdge edge) {
    final Map<String, Object> properties = edge.properties();
    final EdgeType type = (EdgeType) db.getSchema().getType(table.name());
    if (type.isLightweight()) {
      if (!properties.isEmpty())
        throw new PostgreSQLFeatureNotSupportedException("The edge type " + table.name() + " is lightweight: its edges have no record, "
            + "so no property can be given");
      return from.newLightEdge(table.name(), to);
    }
    final Object[] flat = new Object[properties.size() * 2];
    int next = 0;
    for (final Map.Entry<String, Object> property : properties.entrySet()) {
      flat[next++] = property.getKey();
      flat[next++] = property.getValue();
    }
    return from.newEdge(table.name(), to, flat);
  }

  /**
   * The name the catalog gives the synthetic column of this kind in this table. The executors never spell {@code rid},
   * {@code source_id} or {@code target_id}: they find the record id, the source and the target by their kind, so a rule of the
   * catalog about which column carries which name (fork issue #240) changes no executor.
   */
  private static String nameOf(final Table table, final Column.Kind kind) {
    for (final Column column : table.columns())
      if (column.kind() == kind)
        return column.name();
    throw new IllegalStateException("The table " + table.name() + " has no column of the kind " + kind);
  }

  private static PostgreSQLEvaluationException notNull(final Table table, final String column) {
    return new PostgreSQLEvaluationException("23502",
        "null value in column \"" + column + "\" of relation \"" + table.name() + "\" violates not-null constraint");
  }

  /**
   * The vertex at one end of a new edge: for an end that refers to a key, the row of the referenced table that has the key (fork
   * issue #213), else the vertex whose record id the value is.
   */
  private Vertex endpoint(final Database db, final Table table, final Column.Kind kind, final Object value) {
    for (final Column column : table.columns())
      if (column.kind() == kind && column.endKey() != null)
        return linkKeys.row(db, table, column, value, toEngine(db, table, column, value));
    return endpoint(db, table, kind, (String) value,
        kind == Column.Kind.SOURCE ? table.sourceTable() : table.targetTable());
  }

  /** The vertex that an endpoint column names: it has to exist, and to be of the declared endpoint table when there is one. */
  private static Vertex endpoint(final Database db, final Table table, final Column.Kind kind, final String text, final String declared) {
    final String column = nameOf(table, kind);
    if (declared != null)
      requireRead(db, declared);
    Record found = null;
    try {
      // An edge belongs to its source. Only an untyped target may be in a linked database.
      final RID rid = new RID(text);
      if (TableSource.isLocal(rid) || kind == Column.Kind.TARGET && declared == null)
        found = db.lookupByRID(rid, true);
    } catch (final RuntimeException notFound) {
      // reported below with the one SQLSTATE of a reference that has no target
    }
    if (!(found instanceof Vertex vertex) || (declared != null && !vertex.getTypeName().equals(declared)
        && !db.getSchema().getType(vertex.getTypeName()).instanceOf(declared)))
      throw new PostgreSQLEvaluationException("23503", "insert or update on table \"" + table.name() + "\" violates foreign key "
          + "constraint on column \"" + column + "\": the value \"" + text + "\" is not a vertex"
          + (declared == null ? "" : " of the table " + declared));
    return vertex;
  }

  // ------------------------------------------------------------------------------------------------ UPDATE

  /**
   * {@code UPDATE t SET ... FROM items WHERE ...}: the join of the target with the {@code FROM} items is a {@code SELECT} of the
   * record id of the target and of each {@code SET} value, planned by the select planner (so joins, derived tables and subqueries
   * are those of a query). A target row that no joined row reaches is not changed. A row reached by several is changed once, by the
   * first, as PostgreSQL does (it says that which one is used is not predictable). The values are all found before the first row is
   * written, so no row sees another's change. {@code RETURNING}, an edge table and a table without a record id column are refused.
   */
  private WritePlan updateFrom(final UpdateStatement update, final Table table) {
    if (table.kind() == Table.Kind.EDGE)
      throw new PostgreSQLFeatureNotSupportedException("UPDATE ... FROM on the edge table " + table.name() + " is not supported");
    final Column identity = table.identityColumn();
    if (identity == null)
      throw new PostgreSQLFeatureNotSupportedException("UPDATE ... FROM needs the record id column, which " + table.name()
          + " does not have");

    final var position = update.position();
    final String relation = relationOf(update.table(), table);
    // RETURNING reads the columns of the target, as each record is after its change (fork issue #381)
    final TableSource shape = new TableSource(database, table, relation, false);
    final Returning returning = returningOfTarget(update.returning(), shape, "UPDATE ... FROM", update.table(), update.from());
    final List<SelectItem> items = new ArrayList<>();
    items.add(new SelectItem.Projection(position, new Expression.ColumnRef(position, List.of(new Name(position, relation, true)),
        new Name(position, identity.name(), true)), new Name(position, "__rid", true)));
    final List<Column> columns = new ArrayList<>();
    final List<Boolean> defaults = new ArrayList<>();
    final Set<Integer> parameterColumns = new HashSet<>();
    for (final UpdateStatement.Assignment assignment : update.assignments()) {
      final Column column = table.column(identifier(assignment.column()));
      if (columns.contains(column))
        throw new PostgreSQLEvaluationException("42601", "multiple assignments to the same column \"" + column.name() + "\"");
      if ((column.isSynthetic() || column.isGeneratedAlways() || column.isGenerated()) && !assignment.value().isDefault())
        throw new PostgreSQLEvaluationException("428C9", "column \"" + column.name() + "\" can only be updated to DEFAULT. Detail: Column \""
            + column.name() + "\" " + whyNotWritten(column));
      columns.add(column);
      defaults.add(assignment.value().isDefault());
      if (!assignment.value().isDefault()) {
        // the value is planned as an output of a query: a bare parameter takes the type of its column before that
        if (assignment.value().expression() instanceof Expression.ParameterRef reference) {
          if (column.type().isArray())
            parameters.inferDescribedArray(reference.index(), Assignments.arrayName(column));
          else
            parameters.inferDescribed(reference.index(), Assignments.typeOf(column));
          parameterColumns.add(columns.size() - 1);
        }
        if (untypedLiteral(assignment.value().expression()))
          parameterColumns.add(columns.size() - 1);
        checkLiteral(assignment.value().expression(), column);
        items.add(new SelectItem.Projection(position, assignment.value().expression(),
            new Name(position, "__set" + (items.size() - 1), true)));
      }
    }
    items.add(contentItem(position, relation));
    final List<TableReference> from = new ArrayList<>();
    from.add(update.table());
    from.addAll(update.from());
    final SelectPlan selectPlan = selectPlanner.plan(new SelectStatement(position, false, List.of(), items, from, update.where(),
        List.of(), null, List.of(), null, null));
    rejectTargetInFrom(update.from(), relation, position);

    final PgType[] types = new PgType[columns.size()];
    final List<PgType> given = selectPlan.outputTypes();
    int next = 1;
    for (int i = 0; i < types.length; i++) {
      if (defaults.get(i))
        continue;
      final String typeName = selectPlan.columns().get(next).typeName();
      types[i] = given.get(next++);
      // a bare parameter, NULL or string literal takes the type of its column, as in the SET list of a plain UPDATE
      if (parameterColumns.contains(i) && (takesColumnType(types[i]) || isDescribedEnum(types[i], typeName)))
        types[i] = PgType.UNKNOWN;
      Assignments.check(types[i], typeName, columns.get(i));
    }
    final List<String> steps = new ArrayList<>();
    steps.add("UPDATE " + table.name() + " SET " + columns.size() + " column(s) FROM");
    for (final String line : selectPlan.steps())
      steps.add("  " + line);
    if (returning.present())
      steps.add("RETURNING " + returning.columns().size() + " column(s)");

    return new WritePlan(steps, returning.columns(), returning.types(), db -> {
      final Map<RID, Object[]> chosen = new LinkedHashMap<>();
      final Map<RID, Long> contents = new HashMap<>();
      final RowMode mode = updateMode(table.documentType(), columns);
      final MatchedRows kept = findAndLock(rows -> {
        chosen.clear();
        contents.clear();
        forEachRow(selectPlan, parameters, row -> {
          if (row[0] == null)
            return;
          final RID rid = new RID(row[0].toString());
          if (chosen.containsKey(rid) || changes != null && changes.insertedBefore(rid))
            return;
          if (changes != null)
            changes.change(rid);
          final Object[] set = new Object[columns.size()];
          int slot = 1;
          for (int i = 0; i < set.length; i++)
            set[i] = defaults.get(i) ? DEFAULT : Assignments.convert(row[slot++], types[i], columns.get(i));
          chosen.put(rid, rows.keep(set));
          contents.put(rid, (Long) row[slot]);
        });
        return chosen.keySet().stream().map(rid -> new RowLocks.Read(rid, contents.get(rid), mode));
      });
      final List<Object[]> returned = new ArrayList<>();
      final List<Match> matches = new ArrayList<>(chosen.size());
      for (final Map.Entry<RID, Object[]> row : chosen.entrySet()) {
        final Document record = asRead(db, row.getKey(), contents.get(row.getKey()));
        kept.keep(record, null);
        matches.add(new Match(record, row.getValue()));
      }
      if (!linkKeys.isEmpty()) {
        final List<LinkKeys.Change> changes = new ArrayList<>();
        for (final Match match : matches)
          addKeyChanges(changes, db, table, match.record(), columns, match.values());
        linkKeys.beforeUpdate(db, changes);
      }
      final StatementGuard guard = StatementGuard.current();
      for (final Match match : matches) {
        guard.tick();
        final MutableDocument record = match.record().modify();
        final Set<String> changed = applySet(db, table, record, columns, match.values());
        requireValues(table, record);
        record.validate();
        checkUnique(db, record, changed);
        record.save();
        if (returning.present())
          returned.add(kept.keep(project(returning, shape.rowOf(record))));
      }
      return answer(db, returning, returned, matches.size(), steps);
    });
  }

  private WritePlan update(final UpdateStatement update) {
    final Table table = resolveTable(update.table(), "UPDATE");
    if (!update.from().isEmpty())
      return updateFrom(update, table);
    TableSource source = new TableSource(database, table, relationOf(update.table(), table), update.table().only());
    final RelationScope scope = new RelationScope(source.columns(), catalog, selectPlanner.subqueries());
    final ExpressionCompiler compiler = new ExpressionCompiler(scope, parameters);

    final Expression whereClause = parameters.isDescribing() ? update.where() : OrFactoring.factor(update.where());
    final SelectPlanner.Filters filters = selectPlanner.filtersOfOneTable(whereClause, compiler, scope);
    final Evaluable where = filters.where();
    if (whereClause != null)
      source = selectPlanner.chooseAccessPath(source, whereClause, compiler);

    final SetList assigned = setList(update.assignments(), table, compiler, true);
    final List<Column> columns = assigned.columns();
    final List<Evaluable> values = assigned.values();
    final List<PgType> types = assigned.types();

    final TableSource found = source;
    final Returning returning = returning(update.returning(), found);
    final List<String> steps = new ArrayList<>();
    steps.add("UPDATE " + table.name() + " SET " + columns.size() + " column(s)");
    steps.addAll(found.describeTree().stream().map(line -> "  " + line).toList());
    if (filters.once() != null)
      steps.add("  " + SelectPlanner.ONE_TIME);
    if (where != null)
      steps.add("  FILTER WHERE");
    if (where != null && where.isNeverTrue())
      steps.add("  " + SelectPlanner.NEVER_TRUE);
    if (returning.present())
      steps.add("RETURNING " + returning.columns().size() + " column(s)");

    return new WritePlan(steps, returning.columns(), returning.types(), db -> {
      // find the rows first and compute what each is set to from the row as it is now, so no row sees another's change
      final List<Match> matches = new ArrayList<>();
      final RowMode mode = updateMode(table.documentType(), columns);
      lockSubqueries(where);
      final MatchedRows kept = findAndLock(rows -> {
        matches.clear();
        final Iterator<Document> records = where != null && where.isNeverTrue() || filters.once() != null && !filters.once().passes()
            ? Collections.emptyIterator() : found.openRecords();
        while (records.hasNext()) {
          final Document record = records.next();
          // a row that another write of the same WITH inserted is not in the rows as they were (fork issue #381)
          if (changes != null && changes.insertedBefore(record))
            continue;
          final Object[] row = found.rowOf(record);
          if (where != null && !Boolean.TRUE.equals(where.eval(row)))
            continue;
          if (changes != null)
            changes.change(record);
          final Object[] set = new Object[columns.size()];
          for (int i = 0; i < set.length; i++)
            set[i] = values.get(i) == null ? DEFAULT : Assignments.convert(values.get(i).eval(row), types.get(i), columns.get(i));
          rows.keep(record, set);
          matches.add(new Match(record, set));
        }
        return matches.stream().map(match -> read(match.record(), mode));
      });
      if (!linkKeys.isEmpty()) {
        // a key that links point at cannot change: checked for all the rows before the first is written
        final List<LinkKeys.Change> changes = new ArrayList<>();
        for (final Match match : matches)
          addKeyChanges(changes, db, table, match.record(), columns, match.values());
        linkKeys.beforeUpdate(db, changes);
      }

      // the vertices that an edge moves to are found before the first edge is written, so a row that is not there is reported
      // before anything changes
      final boolean movesEnds = columns.stream()
          .anyMatch(column -> column.kind() == Column.Kind.SOURCE || column.kind() == Column.Kind.TARGET);
      final List<Vertex[]> moved = new ArrayList<>(matches.size());
      if (movesEnds)
        for (final Match match : matches)
          moved.add(endsAfter(db, table, (Edge) match.record(), columns, match.values()));

      final List<Object[]> returned = new ArrayList<>();
      final StatementGuard guard = StatementGuard.current();
      for (int i = 0; i < matches.size(); i++) {
        guard.tick();
        final Match match = matches.get(i);
        if (movesEnds && moved.get(i) != null) {
          final Edge edge = replaceEdge(db, table, (Edge) match.record(), moved.get(i), columns, match.values());
          if (changes != null)
            changes.inserted(edge);
          if (returning.present())
            returned.add(kept.keep(project(returning, found.rowOf(edge))));
          continue;
        }
        final MutableDocument record = match.record().modify();
        final Set<String> changed = applySet(db, table, record, columns, match.values());
        requireValues(table, record);
        record.validate();
        checkUnique(db, record, changed);
        record.save();
        if (returning.present())
          returned.add(kept.keep(project(returning, found.rowOf(record))));
      }
      return answer(db, returning, returned, matches.size(), steps);
    });
  }

  /**
   * The two vertices that an edge joins after an {@code UPDATE} sets one of its ends, found as an {@code INSERT} finds the ends of
   * a new edge. {@code null} when both are the ones it joins now: the row is then changed where it is and keeps its record id.
   * An end that is set to {@code NULL} or to {@code DEFAULT} (an end has no default) is {@code 23502}.
   */
  private Vertex[] endsAfter(final Database db, final Table table, final Edge edge, final List<Column> columns, final Object[] values) {
    final Vertex[] ends = { edge.getOutVertex(), edge.getInVertex() };
    for (int i = 0; i < columns.size(); i++) {
      final Column.Kind kind = columns.get(i).kind();
      if (kind != Column.Kind.SOURCE && kind != Column.Kind.TARGET)
        continue;
      if (values[i] == DEFAULT || values[i] == null)
        throw notNull(table, columns.get(i).name());
      ends[kind == Column.Kind.SOURCE ? 0 : 1] = endpoint(db, table, kind, values[i]);
    }
    final boolean same = ends[0].getIdentity().equals(edge.getOut()) && ends[1].getIdentity().equals(edge.getIn());
    return same ? null : ends;
  }

  /**
   * An edge cannot change the vertices it joins, so an {@code UPDATE} of an end deletes the edge and makes another between the new
   * ends in the same transaction, with the properties of the old one and the other values of the {@code SET} list applied. The new
   * edge has another record id.
   */
  private Edge replaceEdge(final Database db, final Table table, final Edge old, final Vertex[] ends, final List<Column> columns,
      final Object[] values) {
    final Map<String, Object> properties = new LinkedHashMap<>();
    for (final String name : old.getPropertyNames())
      properties.put(name, old.get(name));
    for (int i = 0; i < columns.size(); i++) {
      final Column column = columns.get(i);
      if (column.kind() != Column.Kind.PROPERTY || showsAlready(old, column, values[i]))
        continue;
      Object value = values[i];
      if (value == DEFAULT)
        value = defaultOf(table, column);
      else if (value != null)
        value = toEngine(db, table, column, value);
      if (value == null)
        properties.remove(column.property());
      else
        properties.put(column.property(), value);
    }
    requireValues(table, properties::get);
    requireKeysStay(db, table, old, properties);
    final NewEdge proposal = new NewEdge(null, null, properties);
    old.delete();
    checkEdgeKeys(db, table, ends[0], ends[1], proposal);
    try {
      return createEdge(db, table, ends[0], ends[1], proposal);
    } catch (final DuplicatedKeyException e) {
      throw WriteErrors.translate(e, db);
    }
  }

  /**
   * A moved link is deleted and inserted again. With its key unchanged, a foreign key finds the new one; with another key it would
   * see a delete and run {@code ON DELETE} where {@code ON UPDATE} is meant (fork issue #1138).
   */
  private static void requireKeysStay(final Database db, final Table table, final Edge old, final Map<String, Object> properties) {
    for (final DocumentType type : db.getSchema().getTypes()) {
      final Object declared = type.getCustomValue(ForeignKey.CUSTOM_KEY);
      if (declared == null)
        continue;
      for (final ForeignKey key : ForeignKey.fromJson(declared.toString()))
        if (old.getType().instanceOf(key.referencedType()) && key.referencedColumns().stream()
            .anyMatch(column -> !Objects.equals(old.get(column), properties.get(column))))
          throw new PostgreSQLFeatureNotSupportedException("UPDATE of a key column of an end and of a referenced key of the link"
              + " table " + table.name() + " in one statement is not supported by the postgresql language. Hint: Write two statements");
    }
  }

  /**
   * How an {@code UPDATE} locks its rows: one that sets no column of a key lets others read the row with {@code FOR KEY SHARE}, which
   * asks only that the row and its key stay. PostgreSQL compares the values, so there an {@code UPDATE} that sets a key to what it
   * is locks as one that does not name it.
   */
  private static RowMode updateMode(final DocumentType type, final List<Column> columns) {
    for (final Column column : columns)
      if (column.kind() != Column.Kind.PROPERTY)
        return RowMode.UPDATE;
    for (final TypeIndex index : type.getAllIndexes(true))
      if (index.isUnique() && columns.stream().anyMatch(column -> index.getPropertyNames().contains(column.property())))
        return RowMode.UPDATE;
    // and so does a key of a generated column that reads one of them
    for (final GeneratedColumn generated : GeneratedColumn.of(type))
      if (columns.stream().anyMatch(column -> CheckExpression.reads(generated.expression(), column.property()))
          && type.getAllIndexes(true).stream()
          .anyMatch(index -> index.isUnique() && index.getPropertyNames().contains(generated.property())))
        return RowMode.UPDATE;
    for (final DocumentType child : type.getSubTypes())
      if (updateMode(child, columns) == RowMode.UPDATE)
        return RowMode.UPDATE;
    return RowMode.NO_KEY_UPDATE;
  }

  /**
   * Finds the rows of a write and locks them, before the first is written (fork issue #854). When one of them changed between its
   * read and its lock, the rows are found again, with the locks kept, as the change can decide whether a row is one of them.
   *
   * @param find finds the rows from the start, keeps them in the object it is given, and answers what to lock
   *
   * @return the rows of the last run
   */
  private MatchedRows findAndLock(final Function<MatchedRows, Stream<RowLocks.Read>> find) {
    final RowLocks locks = RowLocks.ofWrite((DatabaseInternal) database);
    if (locks == null) {
      final MatchedRows rows = new MatchedRows();
      find.apply(rows);
      return rows;
    }
    return locks.untilLocked(() -> {
      final MatchedRows rows = new MatchedRows();
      boolean asRead = true;
      for (final Iterator<RowLocks.Read> reads = find.apply(rows).iterator(); reads.hasNext(); )
        asRead &= locks.lock(reads.next());
      // the writes of a WITH see the rows as they were before the first of them, which is not what a second run would find
      if (!asRead && changes != null)
        throw new ConcurrentModificationException("A row was changed by another transaction while the statement ran. Please retry the"
            + " operation");
      return asRead ? rows : null;
    });
  }

  /**
   * Not when the {@code WHERE} is a constant false: PostgreSQL then runs no part of it. The other terms that are tested once are not asked
   * here, as one can take an advisory lock and would take it twice. The rows stay when the write looks again.
   */
  private void lockSubqueries(final Evaluable where) {
    if (where == null || !where.isNeverTrue())
      selectPlanner.lockSubqueries();
  }

  private static RowLocks.Read read(final Document record, final RowMode mode) {
    return new RowLocks.Read(record.getIdentity(), Column.contentOf(record), mode);
  }

  // ------------------------------------------------------------------------------------------------ DELETE

  private WritePlan delete(final DeleteStatement delete) {
    final Table table = resolveTable(delete.table(), "DELETE");
    if (!delete.using().isEmpty())
      return deleteUsing(delete, table);
    TableSource source = new TableSource(database, table, relationOf(delete.table(), table), delete.table().only());
    final RelationScope scope = new RelationScope(source.columns(), catalog, selectPlanner.subqueries());
    final ExpressionCompiler compiler = new ExpressionCompiler(scope, parameters);

    final Expression whereClause = parameters.isDescribing() ? delete.where() : OrFactoring.factor(delete.where());
    final SelectPlanner.Filters filters = selectPlanner.filtersOfOneTable(whereClause, compiler, scope);
    final Evaluable where = filters.where();
    if (whereClause != null)
      source = selectPlanner.chooseAccessPath(source, whereClause, compiler);

    final TableSource found = source;
    final Returning returning = returning(delete.returning(), found);
    final List<String> steps = new ArrayList<>();
    steps.add("DELETE FROM " + table.name() + (table.kind() == Table.Kind.VERTEX ? " (the edges of a deleted vertex go with it)" : ""));
    steps.addAll(found.describeTree().stream().map(line -> "  " + line).toList());
    if (filters.once() != null)
      steps.add("  " + SelectPlanner.ONE_TIME);
    if (where != null)
      steps.add("  FILTER WHERE");
    if (where != null && where.isNeverTrue())
      steps.add("  " + SelectPlanner.NEVER_TRUE);
    if (returning.present())
      steps.add("RETURNING " + returning.columns().size() + " column(s)");

    return new WritePlan(steps, returning.columns(), returning.types(), db -> {
      final List<Document> matched = new ArrayList<>();
      final List<Object[]> returned = new ArrayList<>();
      lockSubqueries(where);
      findAndLock(rows -> {
        matched.clear();
        returned.clear();
        final Iterator<Document> records = where != null && where.isNeverTrue() || filters.once() != null && !filters.once().passes()
            ? Collections.emptyIterator() : found.openRecords();
        while (records.hasNext()) {
          final Document record = records.next();
          if (changes != null && changes.insertedBefore(record))
            continue;
          final Object[] row = found.rowOf(record);
          if (where != null && !Boolean.TRUE.equals(where.eval(row)))
            continue;
          if (changes != null)
            changes.change(record);
          rows.keep(record, null);
          matched.add(record);
          if (returning.present())
            returned.add(rows.keep(project(returning, row)));
        }
        return matched.stream().map(record -> read(record, RowMode.UPDATE));
      });
      if (!linkKeys.isEmpty()) {
        // the rules of the ends that refer to a key, checked for all the rows before the first is deleted
        final Map<RID, Vertex> vertices = new LinkedHashMap<>();
        for (final Document record : matched)
          if (record instanceof Vertex vertex)
            vertices.put(vertex.getIdentity(), vertex);
        for (final Edge link : linkKeys.beforeDelete(db, vertices))
          link.delete();
      }
      final StatementGuard guard = StatementGuard.current();
      for (final Document record : matched) {
        guard.tick();
        if (record instanceof Edge edge)
          edge.delete();
        else
          db.deleteRecord(record);
      }
      return answer(db, returning, returned, matched.size(), steps);
    });
  }

  /**
   * {@code DELETE FROM t USING items WHERE ...}: the join of the target with the {@code USING} items is a {@code SELECT} of the
   * record id of the target, planned by the select planner (so joins, derived tables and subqueries are those of a query). A target
   * row that several joined rows reach is deleted once. {@code RETURNING} reads the columns of the target as each row was; a column
   * of a {@code USING} item there, and a table without a record id column, are refused.
   */
  private WritePlan deleteUsing(final DeleteStatement delete, final Table table) {
    final Column identity = table.identityColumn();
    if (identity == null)
      throw new PostgreSQLFeatureNotSupportedException("DELETE ... USING needs the record id column, which " + table.name()
          + " does not have");
    final var position = delete.position();
    final String relation = relationOf(delete.table(), table);
    final TableSource shape = new TableSource(database, table, relation, false);
    final Returning returning = returningOfTarget(delete.returning(), shape, "DELETE ... USING", delete.table(), delete.using());
    final List<SelectItem> items = List.of(new SelectItem.Projection(position, new Expression.ColumnRef(position,
        List.of(new Name(position, relation, true)), new Name(position, identity.name(), true)), new Name(position, "__rid", true)),
        contentItem(position, relation));
    final List<TableReference> from = new ArrayList<>();
    from.add(delete.table());
    from.addAll(delete.using());
    final SelectPlan selectPlan = selectPlanner.plan(new SelectStatement(position, false, List.of(), items, from, delete.where(),
        List.of(), null, List.of(), null, null));
    rejectTargetInFrom(delete.using(), relation, position);
    final List<String> steps = new ArrayList<>();
    steps.add("DELETE FROM " + table.name() + " USING" + (table.kind() == Table.Kind.VERTEX ? " (the edges of a deleted vertex go with it)" : ""));
    for (final String line : selectPlan.steps())
      steps.add("  " + line);
    if (returning.present())
      steps.add("RETURNING " + returning.columns().size() + " column(s)");

    return new WritePlan(steps, returning.columns(), returning.types(), db -> {
      final Map<RID, Long> chosen = new LinkedHashMap<>();
      final MatchedRows kept = findAndLock(rows -> {
        chosen.clear();
        forEachRow(selectPlan, parameters, row -> {
          if (row[0] == null)
            return;
          final RID rid = new RID(row[0].toString());
          if (chosen.containsKey(rid) || changes != null && changes.insertedBefore(rid))
            return;
          if (changes != null)
            changes.change(rid);
          rows.keep(row);
          chosen.put(rid, (Long) row[1]);
        });
        return chosen.entrySet().stream().map(row -> new RowLocks.Read(row.getKey(), row.getValue(), RowMode.UPDATE));
      });
      final List<Document> matched = new ArrayList<>(chosen.size());
      final List<Object[]> returned = new ArrayList<>();
      for (final Map.Entry<RID, Long> row : chosen.entrySet()) {
        final Document record = asRead(db, row.getKey(), row.getValue());
        kept.keep(record, null);
        matched.add(record);
        if (returning.present())
          returned.add(kept.keep(project(returning, shape.rowOf(record))));
      }
      if (!linkKeys.isEmpty()) {
        final Map<RID, Vertex> vertices = new LinkedHashMap<>();
        for (final Document record : matched)
          if (record instanceof Vertex vertex)
            vertices.put(vertex.getIdentity(), vertex);
        for (final Edge link : linkKeys.beforeDelete(db, vertices))
          link.delete();
      }
      final StatementGuard guard = StatementGuard.current();
      for (final Document record : matched) {
        guard.tick();
        if (record instanceof Edge edge)
          edge.delete();
        else
          db.deleteRecord(record);
      }
      return answer(db, returning, returned, matched.size(), steps);
    });
  }

  /** The output that holds the fingerprint of the row of the target, see {@link #asRead}. */
  private static SelectItem contentItem(final SourcePosition position, final String relation) {
    return new SelectItem.Projection(position, new Expression.ColumnRef(position, List.of(new Name(position, relation, true)),
        new Name(position, Column.CONTENT, true)), new Name(position, "__content", true));
  }

  /**
   * The record of a row that a join gives, for the write that follows. The join read it earlier, and other transactions may have
   * committed since: what the statement computes from the row must not be written over their change (fork issue #747). A record
   * that changed since, or is gone, is a conflict ({@code 40001}), as it is for an {@code UPDATE} of one table. The record knows
   * when it was read, so a change after this is noticed when it is written.
   *
   * @param content the fingerprint of the record that the join read, {@code null} for a record that this transaction has made and not stored
   */
  private static Document asRead(final Database db, final RID rid, final Object content) {
    final Document record;
    try {
      record = db.lookupByRID(rid, true).asDocument();
    } catch (final RecordNotFoundException e) {
      throw new ConcurrentModificationException("The row " + rid + " was deleted by another transaction while the statement ran");
    }
    if (content != null) {
      final Long now = Column.contentOf(record);
      if (now != null && now.longValue() != ((Number) content).longValue())
        throw new ConcurrentModificationException("The row " + rid + " was changed by another transaction while the statement ran");
    }
    return record;
  }

  // ------------------------------------------------------------------------------------------------ MERGE

  /**
   * One {@code WHEN} clause of a {@code MERGE}, planned: its condition and its values are outputs of the query that reads the rows,
   * by position in the row it gives.
   */
  private static final class Branch {
    final MergeStatement.When when;
    int         condition = -1;
    List<Column> columns  = List.of();
    int[]       slots     = new int[0];
    PgType[]    types     = new PgType[0];
    final Set<Integer> parameterColumns = new HashSet<>();
    /** How the clause locks a row that it changes or deletes. */
    RowMode     lock      = RowMode.UPDATE;

    Branch(final MergeStatement.When when) {
      this.when = when;
    }
  }

  /**
   * The items of the FROM list of an UPDATE and the USING list of a DELETE cannot read the target, not even a LATERAL one. The
   * statement is planned with the target in front of them before this, which raises every other error, so an item that cannot be
   * planned without the target reads it, and PostgreSQL refuses that with 42P10.
   */
  private void rejectTargetInFrom(final List<TableReference> items, final String relation,
      final SourcePosition position) {
    boolean reads = false;
    final ArrayDeque<TableReference> pending = new ArrayDeque<>(items);
    while (!pending.isEmpty()) {
      final TableReference item = pending.poll();
      if (item instanceof TableReference.Join join) {
        pending.add(join.left());
        pending.add(join.right());
      } else if (item instanceof TableReference.Function || item instanceof TableReference.Subquery subquery && subquery.lateral())
        reads = true;
    }
    if (!reads)
      return;
    try {
      selectPlanner.plan(new SelectStatement(position, false, List.of(), List.of(new SelectItem.Projection(position,
          new Expression.IntegerLiteral(position, java.math.BigInteger.ONE), null)), items, null, List.of(), null, List.of(), null,
          null));
    } catch (final RuntimeException e) {
      final String state = PostgreSQLErrors.sqlState(e);
      if (state.equals("42703") || state.equals("42P01"))
        throw new PostgreSQLEvaluationException("42P10", "invalid reference to FROM-clause entry for table \"" + relation
            + "\". Hint: There is an entry for table \"" + relation + "\", but it cannot be referenced from this part of the query.");
    }
  }

  /** The names of the columns of a source, from planning {@code SELECT * FROM source}. */
  private Set<String> columnsOf(final TableReference source, final SourcePosition position) {
    final SelectPlan plan = selectPlanner.plan(new SelectStatement(position, false, List.of(),
        List.of(new SelectItem.Star(position, List.of())), List.of(source), null, List.of(), null, List.of(), null, null));
    final Set<String> names = new HashSet<>();
    for (final PostgreSQLResultSet.Column column : plan.columns())
      names.add(column.name());
    // the record id of a table is left out of * and is still a column that a bare name reads (fork issue #1077)
    if (source instanceof TableReference.Table named) {
      final Table table = catalog.findTable(identifier(named.name().get(named.name().size() - 1)));
      if (table != null)
        table.columns().stream().filter(column -> column.kind() == Column.Kind.IDENTITY).forEach(column -> names.add(column.name()));
    }
    return names;
  }

  /** The clause with the unqualified columns of its condition and its {@code INSERT} values read from the source. */
  private static MergeStatement.When qualifiedBySource(final MergeStatement.When when, final Name source, final Set<String> columns,
      final Table table, final String relation) {
    final Expression condition = when.condition() == null ? null : MergeSourceNames.qualify(when.condition(), source, columns);
    MergeStatement.Action action = when.action();
    if (action instanceof MergeStatement.Insert insert && !insert.defaultValues()) {
      final List<WriteValue> values = new ArrayList<>();
      for (final WriteValue value : insert.values())
        values.add(value.isDefault() ? value
            : new WriteValue(value.position(), MergeSourceNames.qualify(value.expression(), source, columns)));
      action = new MergeStatement.Insert(insert.columns(), values, insert.defaultValues());
    }
    final MergeStatement.When qualified = new MergeStatement.When(when.position(), when.match(), condition, action);
    // a column that only the target has is no column here: PostgreSQL answers 42703 and does not read the target
    final Consumer<Expression> onlyTarget = node -> {
      if (node instanceof Expression.ColumnRef reference && reference.qualifier().isEmpty()
          && table.findColumn(identifier(reference.column())) != null)
        throw PostgreSQLReferenceException.undefinedColumn(reference.column().value(),
            "There is a column named \"" + reference.column().value() + "\" in table \"" + relation
                + "\", but it cannot be referenced from this part of the query.");
    };
    if (condition != null)
      CheckExpression.walk(condition, onlyTarget);
    if (action instanceof MergeStatement.Insert insert)
      for (final WriteValue value : insert.values())
        if (!value.isDefault())
          CheckExpression.walk(value.expression(), onlyTarget);
    return qualified;
  }

  private static void rejectTargetReference(final Expression expression, final String relation) {
    CheckExpression.walk(expression, node -> {
      if (node instanceof Expression.ColumnRef reference && !reference.qualifier().isEmpty()
          && reference.qualifier().get(reference.qualifier().size() - 1).value().equals(relation))
        throw new PostgreSQLEvaluationException("42P01", "invalid reference to FROM-clause entry for table \"" + relation
            + "\". Detail: There is an entry for table \"" + relation + "\", but it cannot be referenced from this part of the query.");
    });
  }

  /**
   * {@code MERGE}: the rows of the source are joined with the table by the {@code ON} condition, and for each row the first
   * {@code WHEN} clause whose match kind and {@code AND} condition fit decides what happens. Every condition and value is an output
   * of the query that reads the rows, so all are read as the statement began, and the changes follow. For each row the query tests the
   * conditions up to the first that fits and computes the values of that clause only ({@link #onlyTheClauseTaken}). A row of the table that two
   * rows of the source reach is changed or deleted once only: a second change is {@code 21000}, as in PostgreSQL. A
   * {@code NOT MATCHED BY SOURCE} clause reads the rows of the table that no row of the source matches with a second query.
   */
  private WritePlan merge(final MergeStatement merge) {
    final Table table = resolveTable(merge.table(), "MERGE");
    if (table.kind() == Table.Kind.EDGE)
      throw new PostgreSQLFeatureNotSupportedException("MERGE into the edge table " + table.name() + " is not supported",
          "Write INSERT ... ON CONFLICT, UPDATE and DELETE on the link table");
    final Column identity = table.identityColumn();
    if (identity == null)
      throw new PostgreSQLFeatureNotSupportedException("MERGE needs the record id column, which " + table.name() + " does not have",
          "Write INSERT ... ON CONFLICT, UPDATE and DELETE instead");
    final var position = merge.position();
    final String relation = relationOf(merge.table(), table);
    final TableSource shape = new TableSource(database, table, relation, false);
    final Returning noReturning = returning(List.of(), shape);

    final Expression rid = new Expression.ColumnRef(position, List.of(new Name(position, relation, true)),
        new Name(position, identity.name(), true));
    final List<SelectItem> joinedItems = new ArrayList<>();
    final List<SelectItem> orphanItems = new ArrayList<>();
    for (final List<SelectItem> items : List.of(joinedItems, orphanItems)) {
      items.add(new SelectItem.Projection(position, rid, new Name(position, "__rid", true)));
      items.add(contentItem(position, relation));
    }

    final List<Branch> branches = new ArrayList<>();
    boolean joined = false;
    boolean orphans = false;
    boolean unmatched = false;
    final Name sourceName = MergeSourceNames.relationOf(merge.source());
    Set<String> sourceColumns = null;
    for (final MergeStatement.When whenWritten : merge.whens()) {
      MergeStatement.When when = whenWritten;
      if (when.match() == MergeStatement.Match.NOT_MATCHED_BY_TARGET && sourceName != null) {
        // no row of the target is there: a bare column name is a column of the source, as in PostgreSQL (fork issue #621)
        if (sourceColumns == null)
          sourceColumns = columnsOf(merge.source(), position);
        when = qualifiedBySource(when, sourceName, sourceColumns, table, relation);
      }
      final Branch branch = new Branch(when);
      branches.add(branch);
      final boolean orphan = when.match() == MergeStatement.Match.NOT_MATCHED_BY_SOURCE;
      final List<SelectItem> items = orphan ? orphanItems : joinedItems;
      if (orphan)
        orphans = true;
      else
        joined = true;
      if (when.match() == MergeStatement.Match.NOT_MATCHED_BY_TARGET) {
        unmatched = true;
        // there is no row of the target in a NOT MATCHED BY TARGET clause: its alias is in the query, but not in this part of it
        if (when.condition() != null)
          rejectTargetReference(when.condition(), relation);
        if (when.action() instanceof MergeStatement.Insert insert)
          for (final WriteValue value : insert.values())
            if (!value.isDefault())
              rejectTargetReference(value.expression(), relation);
      }
      if (when.condition() != null) {
        branch.condition = items.size();
        // alone, a literal or a parameter is a boolean here, and not the text that the select list makes of it
        Expression condition = when.condition();
        if (untypedLiteral(condition) || condition instanceof Expression.ParameterRef) {
          // a parameter of another type is refused as in WHERE, before the cast could make a boolean of it
          new ExpressionCompiler(reference -> {
            throw new IllegalStateException("a literal and a parameter read no column");
          }, parameters).compileFilter(condition, "WHEN");
          condition = new Expression.Cast(position, condition, new TypeName(position, List.of("bool"), List.of(), null, 0));
        }
        items.add(new SelectItem.Projection(position, condition, new Name(position, "__when" + branch.condition, true)));
      }
      if (when.action() instanceof MergeStatement.Update update) {
        final List<Column> columns = new ArrayList<>();
        final List<Integer> slots = new ArrayList<>();
        for (final UpdateStatement.Assignment assignment : update.assignments()) {
          final Column column = table.column(identifier(assignment.column()));
          if (columns.contains(column))
            throw new PostgreSQLEvaluationException("42601", "multiple assignments to the same column \"" + column.name() + "\"");
          if ((column.isSynthetic() || column.isGeneratedAlways() || column.isGenerated()) && !assignment.value().isDefault())
            throw new PostgreSQLEvaluationException("428C9", "column \"" + column.name() + "\" can only be updated to DEFAULT. Detail: Column \""
                + column.name() + "\" " + whyNotWritten(column));
          columns.add(column);
          slots.add(mergeValue(items, position, assignment.value(), column, branch, columns.size() - 1));
        }
        branch.columns = columns;
        branch.slots = slots.stream().mapToInt(Integer::intValue).toArray();
      } else if (when.action() instanceof MergeStatement.Insert insert && !insert.defaultValues()) {
        final List<Column> columns = new ArrayList<>();
        for (final Name name : insert.columns()) {
          final Column column = table.column(identifier(name));
          if (columns.contains(column))
            throw new PostgreSQLEvaluationException("42701", "column \"" + column.name() + "\" specified more than once");
          columns.add(column);
        }
        if (columns.isEmpty()) {
          final List<Column> all = table.insertColumns();
          if (insert.values().size() > all.size())
            throw new PostgreSQLEvaluationException("42601", "INSERT has more expressions than target columns");
          columns.addAll(all.subList(0, insert.values().size()));
        }
        final List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++)
          slots.add(mergeValue(items, position, insert.values().get(i), columns.get(i), branch, i));
        branch.columns = columns;
        branch.slots = slots.stream().mapToInt(Integer::intValue).toArray();
      }
    }

    // the rows of the source, each with the row of the table it matches, if any
    final SelectPlan joinedPlan = !joined ? null : selectPlanner.plan(new SelectStatement(position, false, List.of(), joinedItems,
        List.of(new TableReference.Join(position, merge.source(), unmatched ? TableReference.JoinType.LEFT : TableReference.JoinType.INNER,
            merge.table(), merge.on(), List.of())), null, List.of(), null, List.of(), null, null));
    // the rows of the table that no row of the source matches
    SelectPlan orphanPlan = null;
    if (orphans) {
      final Expression none = new Expression.UnaryOp(position, Expression.UnaryOperator.NOT, new Expression.Exists(position,
          new SelectStatement(position, false, List.of(), List.of(new SelectItem.Projection(position,
              new Expression.IntegerLiteral(position, java.math.BigInteger.ONE), null)), List.of(merge.source()), merge.on(),
              List.of(), null, List.of(), null, null)));
      orphanPlan = selectPlanner.plan(new SelectStatement(position, false, List.of(), orphanItems, List.of(merge.table()), none,
          List.of(), null, List.of(), null, null));
    }

    for (final Branch branch : branches) {
      final SelectPlan plan = branch.when.match() == MergeStatement.Match.NOT_MATCHED_BY_SOURCE ? orphanPlan : joinedPlan;
      branch.types = new PgType[branch.columns.size()];
      final List<PgType> given = plan == null ? List.of() : plan.outputTypes();
      for (int i = 0; i < branch.types.length; i++) {
        if (branch.slots[i] < 0)
          continue;
        final String typeName = plan.columns().get(branch.slots[i]).typeName();
        branch.types[i] = given.get(branch.slots[i]);
        // a bare parameter, NULL or string literal takes the type of its column, as in the SET list of a plain UPDATE
        if (branch.parameterColumns.contains(i) && (takesColumnType(branch.types[i]) || isDescribedEnum(branch.types[i], typeName)))
          branch.types[i] = PgType.UNKNOWN;
        Assignments.check(branch.types[i], typeName, branch.columns.get(i));
      }
    }

    if (joinedPlan != null)
      joinedPlan.replaceOutputs(outputs -> onlyTheClauseTaken(outputs, branches, false));
    if (orphanPlan != null)
      orphanPlan.replaceOutputs(outputs -> onlyTheClauseTaken(outputs, branches, true));

    final List<String> steps = new ArrayList<>();
    steps.add("MERGE INTO " + table.name() + ": " + branches.size() + " WHEN clause(s)");
    for (final SelectPlan plan : new SelectPlan[] { joinedPlan, orphanPlan })
      if (plan != null)
        for (final String line : plan.steps())
          steps.add("  " + line);
    final SelectPlan readJoined = joinedPlan;
    final SelectPlan readOrphans = orphanPlan;

    return new WritePlan(steps, List.of(), List.of(), db -> {
      // every row is read before the first change, so the clauses see the table and the source as the statement found them
      final List<Object[]> joinedRows = new ArrayList<>();
      final List<Object[]> orphanRows = new ArrayList<>();
      final MatchedRows kept = findAndLock(rows -> {
        for (final Branch branch : branches)
          if (branch.when.action() instanceof MergeStatement.Update)
            branch.lock = updateMode(table.documentType(), branch.columns);
        readRows(readJoined, branches, false, rows, joinedRows);
        readRows(readOrphans, branches, true, rows, orphanRows);
        return Stream.concat(joinedRows.stream().filter(row -> row[0] != null).map(row -> read(row, clauseOf(branches, row, false))),
            orphanRows.stream().filter(row -> row[0] != null).map(row -> read(row, clauseOf(branches, row, true))));
      });
      for (final List<Object[]> rows : List.of(joinedRows, orphanRows))
        for (final Object[] row : rows)
          if (row[0] != null) {
            final Document record = asRead(db, new RID(row[0].toString()), row[1]);
            kept.keep(record, null);
            row[1] = record;
          }
      final Set<RID> affected = new HashSet<>();
      long count = 0;
      final StatementGuard guard = StatementGuard.current();
      for (final Object[] row : joinedRows) {
        guard.tick();
        count += mergeRow(db, table, clauseOf(branches, row, false), row, affected);
      }
      for (final Object[] row : orphanRows) {
        guard.tick();
        count += mergeRow(db, table, clauseOf(branches, row, true), row, affected);
      }
      return answer(db, noReturning, List.of(), count, steps);
    });
  }

  /**
   * The outputs of a query of {@code MERGE} such that a row computes what PostgreSQL does (fork issue #728): the first output, the
   * record id, also finds the clause that the row takes, testing the conditions in the order of the clauses. The condition of that
   * clause is then true and its values are computed; the outputs of the other clauses are {@code NULL}.
   */
  private static Evaluable[] onlyTheClauseTaken(final Evaluable[] outputs, final List<Branch> branches, final boolean orphans) {
    final Evaluable[] result = outputs.clone();
    final Branch[] taken = new Branch[1];
    final Map<Branch, Evaluable> conditions = new HashMap<>();
    for (final Branch branch : branches) {
      if (orphans != (branch.when.match() == MergeStatement.Match.NOT_MATCHED_BY_SOURCE))
        continue;
      if (branch.condition >= 0) {
        conditions.put(branch, ExpressionCompiler.filter(outputs[branch.condition], "WHEN"));
        result[branch.condition] = new Evaluable.Node(PgType.BOOL, row -> taken[0] == branch);
      }
      for (final int slot : branch.slots)
        if (slot >= 0) {
          final Evaluable value = outputs[slot];
          result[slot] = new Evaluable.Node(value.type(), value.typeName(), row -> taken[0] == branch ? value.eval(row) : null);
        }
    }
    final Evaluable rid = outputs[0];
    result[0] = new Evaluable.Node(rid.type(), rid.typeName(), row -> {
      final Object id = rid.eval(row);
      final MergeStatement.Match match = orphans ? MergeStatement.Match.NOT_MATCHED_BY_SOURCE
          : id != null ? MergeStatement.Match.MATCHED : MergeStatement.Match.NOT_MATCHED_BY_TARGET;
      taken[0] = null;
      for (final Branch branch : branches)
        if (branch.when.match() == match && (branch.condition < 0 || Boolean.TRUE.equals(conditions.get(branch).eval(row)))) {
          taken[0] = branch;
          break;
        }
      return id;
    });
    return result;
  }

  /** The output at {@code items.size()} that gives a value, or {@code -1} for {@code DEFAULT}. */
  private int mergeValue(final List<SelectItem> items, final SourcePosition position,
      final WriteValue value, final Column column, final Branch branch, final int index) {
    if (value.isDefault())
      return -1;
    // a bare parameter takes the type of its column before the query is planned
    if (value.expression() instanceof Expression.ParameterRef reference) {
      if (column.type().isArray())
        parameters.inferDescribedArray(reference.index(), Assignments.arrayName(column));
      else
        parameters.inferDescribed(reference.index(), Assignments.typeOf(column));
      branch.parameterColumns.add(index);
    }
    if (untypedLiteral(value.expression()))
      branch.parameterColumns.add(index);
    checkLiteral(value.expression(), column);
    final int slot = items.size();
    items.add(new SelectItem.Projection(position, value.expression(), new Name(position, "__v" + slot, true)));
    return slot;
  }

  /** The first clause that fits a row, {@code null} when none does. */
  private static Branch clauseOf(final List<Branch> branches, final Object[] row, final boolean orphan) {
    final MergeStatement.Match match = orphan ? MergeStatement.Match.NOT_MATCHED_BY_SOURCE
        : row[0] != null ? MergeStatement.Match.MATCHED : MergeStatement.Match.NOT_MATCHED_BY_TARGET;
    for (final Branch branch : branches)
      if (branch.when.match() == match && (branch.condition < 0 || Boolean.TRUE.equals(row[branch.condition])))
        return branch;
    return null;
  }

  /** The rows of a query of {@code MERGE} that a clause writes. The second value of a row of the table is its fingerprint. */
  private void readRows(final SelectPlan plan, final List<Branch> branches, final boolean orphans, final MatchedRows kept,
      final List<Object[]> rows) {
    rows.clear();
    if (plan == null)
      return;
    forEachRow(plan, parameters, row -> {
      final Branch taken = clauseOf(branches, row, orphans);
      if (taken == null || taken.when.action() instanceof MergeStatement.DoNothing)
        return;
      rows.add(kept.keep(row));
    });
  }

  /** What to lock for a row that a clause changes or deletes. */
  private static RowLocks.Read read(final Object[] row, final Branch taken) {
    return new RowLocks.Read(new RID(row[0].toString()), (Long) row[1], taken.lock);
  }

  /** What the clause that a row takes does to it; the number of records it inserted, changed, or deleted. */
  private long mergeRow(final Database db, final Table table, final Branch branch, final Object[] row, final Set<RID> affected) {
    final MergeStatement.Action action = branch.when.action();
    if (action instanceof MergeStatement.Insert) {
      final Object[] values = mergeValues(branch, row);
      final MutableDocument record = newRecord(db, table, branch.columns, values);
      checkUnique(db, record, null);
      record.save();
      return 1;
    }
    final RID rid = new RID(row[0].toString());
    if (!affected.add(rid))
      throw new PostgreSQLEvaluationException("21000", "MERGE command cannot affect row a second time. Hint: Ensure that not more "
          + "than one source row matches any one target row.");
    final Document found = (Document) row[1];
    if (action instanceof MergeStatement.Delete) {
      if (!linkKeys.isEmpty() && found instanceof Vertex vertex)
        for (final Edge link : linkKeys.beforeDelete(db, Map.of(vertex.getIdentity(), vertex)))
          link.delete();
      if (found instanceof Edge edge)
        edge.delete();
      else
        db.deleteRecord(found);
      return 1;
    }
    final Object[] set = mergeValues(branch, row);
    if (!linkKeys.isEmpty()) {
      final List<LinkKeys.Change> keyChanges = new ArrayList<>();
      addKeyChanges(keyChanges, db, table, found, branch.columns, set);
      linkKeys.beforeUpdate(db, keyChanges);
    }
    final MutableDocument record = found.modify();
    final Set<String> changed = applySet(db, table, record, branch.columns, set);
    requireValues(table, record);
    record.validate();
    checkUnique(db, record, changed);
    record.save();
    return 1;
  }

  private static Object[] mergeValues(final Branch branch, final Object[] row) {
    final Object[] values = new Object[branch.columns.size()];
    for (int i = 0; i < values.length; i++)
      values[i] = branch.slots[i] < 0 ? DEFAULT : Assignments.convert(row[branch.slots[i]], branch.types[i], branch.columns.get(i));
    return values;
  }

  // ------------------------------------------------------------------------------------------------ values and checks

  /**
   * The value as the record holds it: a {@code LINK} is the record id, after the record has been found to exist; the values of
   * {@code jsonb}, arrays and {@code vector} as {@link StoredValues} has them.
   */
  private Object toEngine(final Database db, final Table table, final Column column, final Object value) {
    // an instant of a timestamptz column is held as its time in UTC
    if (value instanceof OffsetDateTime instant && column.undeclaredKinds() == 0)
      return instant.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    if (StoredValues.applies(column))
      return StoredValues.of(db, table, column, value);
    if (!column.isLink())
      return value;
    final String text = (String) value;
    final Property property = table.documentType().getPolymorphicPropertyIfExists(column.property());
    final String linked = property == null ? null : property.getOfType();
    if (linked != null)
      requireRead(db, linked);
    Record target = null;
    RID rid = null;
    try {
      rid = new RID(text);
      if (linked == null || TableSource.isLocal(rid))
        target = db.lookupByRID(rid, true);
    } catch (final RuntimeException notFound) {
      // reported below with the one SQLSTATE of a reference that has no target
    }
    if (!(target instanceof Document document) || (linked != null && !document.getTypeName().equals(linked)
        && !db.getSchema().getType(document.getTypeName()).instanceOf(linked)))
      throw new PostgreSQLEvaluationException("23503", "insert or update on table \"" + table.name() + "\" violates foreign key "
          + "constraint on column \"" + column.name() + "\": the value \"" + text + "\" is not a record"
          + (linked == null ? "" : " of the type " + linked));
    return rid;
  }

  /**
   * A reference to a table is checked only for a user who may read it: the answer says whether the table holds what the reference
   * names (fork issue #359).
   */
  private static void requireRead(final Database db, final String table) {
    if (db.getSchema().existsType(table))
      SecurityHelper.requireReadOfTable((DatabaseInternal) db, db.getSchema().getType(table), true, table);
  }

  /**
   * {@code NULL} in a column: the property is absent, which reads as {@code NULL}. A property that has a default is given an
   * explicit null instead, because the engine fills an absent property with its default when it saves the record, and an explicit
   * {@code NULL} is not replaced by the default.
   */
  private static void setNull(final Table table, final MutableDocument record, final Column column) {
    final Property property = table.documentType().getPolymorphicPropertyIfExists(column.property());
    // asked without reading the default, which would take the next value of a serial or identity column
    if (property != null && property.hasDefaultFillingInAValue())
      record.set(column.property(), null);
    else
      record.remove(column.property());
  }

  /** A column that is not given, or given as {@code DEFAULT}, takes the default of its property. */
  private void applyDefaults(final Table table, final MutableDocument record, final Set<String> given) {
    for (final Column column : table.columns()) {
      if (column.kind() != Column.Kind.PROPERTY || given.contains(column.property()))
        continue;
      final Object value = defaultOf(table, column);
      if (value != null)
        record.set(column.property(), value);
    }
  }

  /**
   * The value of the default of a column: that of its property, and for a default that reads the clock the time of the
   * transaction of this write (fork issue #222). A default that a later statement of {@code sql} changed is that one.
   */
  private Object defaultOf(final Table table, final Column column) {
    final Property property = table.documentType().getPolymorphicPropertyIfExists(column.property());
    if (property == null)
      return null;
    final ClockDefault clock = ClockDefault.of(column.defaultText());
    if (clock != null && ClockDefault.SCHEMA_DEFAULT.equals(property.getDefaultValueDefinition()))
      // cut here too, so that ON CONFLICT looks for what the record will hold (fork issue #1107)
      return Assignments.cut(TransactionClock.defaultValue(parameters.time(), clock, column.type()), column.fractionDigits());
    final Object value = property.getDefaultValue();
    // the default of a DATE property is a java.util.Date at the start of its day in UTC (fork issue #412)
    if (column.type() == com.arcadedb.query.postgresql.catalog.ColumnType.DATE && value instanceof java.util.Date date)
      return java.time.LocalDate.ofEpochDay(Math.floorDiv(date.getTime(), 86_400_000L));
    return value;
  }

  private static String whyNotWritten(final Column column) {
    return column.isGenerated() ? "is a generated column." : "is an identity column defined as GENERATED ALWAYS.";
  }

  /** A {@code NOTNULL} or {@code MANDATORY} property with no value: {@code 23502}, as a {@code NOT NULL} column has it. */
  private static void requireValues(final Table table, final MutableDocument record) {
    // as PostgreSQL, the generated columns get their values before the row is held to its NOT NULL (fork issue #972)
    record.getDatabase().getSchema().getEmbedded().getCheckConstraints().generate(record);
    requireValues(table, record::get);
  }

  private static void requireValues(final Table table, final Function<String, Object> valueOf) {
    for (final Column column : table.columns()) {
      if (column.kind() != Column.Kind.PROPERTY || valueOf.apply(column.property()) != null)
        continue;
      final Property property = table.documentType().getPolymorphicPropertyIfExists(column.property());
      if (!column.nullable() || (property != null && property.isMandatory()))
        throw new PostgreSQLEvaluationException("23502",
            "null value in column \"" + column.name() + "\" of relation \"" + table.name() + "\" violates not-null constraint");
    }
  }

  /** Whether the record has an entry in the index: any record, unless the index is partial and its condition not true. */
  private static boolean held(final Database db, final TypeIndex index, final Document record) {
    final String condition = index.getCondition();
    return condition == null || db.getSchema().getEmbedded().getCheckConstraints().indexCondition(record.getType(), condition)
        .isTrueFor(record);
  }

  /** {@link #conjuncts} of the condition of a partial index, as the index keeps it. */
  static Set<String> conditionConjuncts(final String condition) {
    return conjuncts(((SelectItem.Projection) ((SelectStatement) StatementParser.parse("SELECT " + condition)).items().get(0)).expression());
  }

  /** The terms of an {@code AND}, each as text that does not say how it wrote its names, see {@link AstPrinter#bare}. */
  private static Set<String> conjuncts(final Expression expression) {
    final Set<String> found = new HashSet<>();
    final Deque<Expression> left = new ArrayDeque<>();
    left.push(expression);
    while (!left.isEmpty()) {
      final Expression each = left.pop();
      if (each instanceof Expression.BinaryOp operation && operation.operator() == Expression.BinaryOperator.AND) {
        left.push(operation.left());
        left.push(operation.right());
      } else
        found.add(AstPrinter.bare(each));
    }
    return found;
  }

  /**
   * A unique index that already holds the key of the record: {@code 23505} now, so that a statement inside a transaction fails
   * where PostgreSQL fails it and not at the commit. The engine checks again at the commit, which finds what two statements wrote
   * at once, and {@link WriteErrors} gives that the same SQLSTATE.
   *
   * @param changed the properties an {@code UPDATE} set, {@code null} for an {@code INSERT}: only an index on one of them is looked at
   */
  private static void checkUnique(final Database db, final MutableDocument record, final Set<String> changed) {
    final DocumentType type = db.getSchema().getType(record.getTypeName());
    for (final TypeIndex index : type.getMaintainedIndexes(true)) {
      if (!index.isUnique() || !held(db, index, record))
        continue;
      final List<String> properties = index.getPropertyNames();
      // a generated column changes with the columns it reads, and a partial index is looked at after any change, which can bring the
      // row into it
      if (changed != null && index.getCondition() == null && properties.stream().noneMatch(changed::contains)
          && Collections.disjoint(properties,
          db.getSchema().getEmbedded().getCheckConstraints().generatedColumns(type.getName())))
        continue;
      final Object[] keys = new Object[properties.size()];
      boolean complete = true;
      for (int i = 0; i < keys.length; i++) {
        keys[i] = record.get(properties.get(i));
        complete &= keys[i] != null;
      }
      if (!complete)
        continue;
      final IndexCursor cursor = index.get(keys);
      while (cursor.hasNext()) {
        final Identifiable found = cursor.next();
        if (record.getIdentity() == null || !found.getIdentity().equals(record.getIdentity()))
          throw new PostgreSQLEvaluationException("23505", "duplicate key value violates unique constraint \"" + ConstraintNames.of(db, index.getName())
              + "\": the key already exists in " + type.getName(),
              new DuplicatedKeyException(index.getName(), Arrays.toString(keys), found.getIdentity()));
      }
    }
  }

  // ------------------------------------------------------------------------------------------------ RETURNING and the answer

  private Returning returning(final List<SelectItem> items, final TableSource shape) {
    return returning(items, shape, false);
  }

  /** The value of {@code xmax} in the row that an {@code INSERT} inserted: PostgreSQL has no transaction that deleted or locked it. */
  private static final long INSERTED = 0;
  /** In a row that {@code ON CONFLICT DO UPDATE} changed: any other value, as PostgreSQL gives the transaction that updated it. */
  private static final long UPDATED  = 1;

  /**
   * @param xmax whether the system column {@code xmax} can be read, as {@code RETURNING (xmax = 0) AS inserted} tells an inserted row
   *             from one that {@code ON CONFLICT DO UPDATE} changed. A column of the table that is called {@code xmax} comes first
   */
  private Returning returning(final List<SelectItem> items, final TableSource shape, final boolean xmax) {
    final List<RelationSource.Field> fields = new ArrayList<>(shape.columns());
    final int xmaxSlot = xmax ? fields.size() : -1;
    if (xmax)
      fields.add(new RelationSource.Field(shape.columns().isEmpty() ? "" : shape.columns().get(0).relation(), "xmax", PgType.INT8,
          "int8", true, false, RelationSource.RecordIds.NONE));
    final RelationScope scope = new RelationScope(fields, catalog);
    final ExpressionCompiler compiler = new ExpressionCompiler(scope, parameters);
    final List<Evaluable> outputs = new ArrayList<>();
    final List<String> names = new ArrayList<>();
    final List<Expression> asts = new ArrayList<>();
    for (final SelectItem item : items) {
      if (item instanceof SelectItem.Star star) {
        for (final Expression.ColumnRef reference : scope.expand(star)) {
          outputs.add(compiler.compile(reference));
          names.add(reference.column().value());
          asts.add(reference);
        }
      } else if (item instanceof SelectItem.Projection projection) {
        outputs.add(compiler.resolveOutput(compiler.compile(projection.expression())));
        names.add(projection.alias() != null ? projection.alias().value() : SelectPlanner.outputName(projection.expression()));
        asts.add(projection.expression());
      }
    }
    final List<PostgreSQLResultSet.Column> columns = new ArrayList<>();
    for (int i = 0; i < outputs.size(); i++) {
      final RelationSource.Field origin = scope.tableColumnOf(asts.get(i));
      columns.add(new PostgreSQLResultSet.Column(names.get(i), outputs.get(i).typeName(), origin == null ? null : origin.table(),
          origin == null ? 0 : origin.ordinal(), TypeModifiers.of(asts.get(i), scope)));
    }
    return new Returning(columns, outputs, xmaxSlot);
  }

  /** RETURNING of {@code UPDATE ... FROM} or {@code DELETE ... USING}: the columns of the target only, the rows of the items are gone by then. */
  private Returning returningOfTarget(final List<SelectItem> items, final TableSource shape, final String form,
      final TableReference target, final List<TableReference> others) {
    try {
      return returning(items, shape);
    } catch (final PostgreSQLReferenceException e) {
      // a name that no relation of the statement has is that error, as in PostgreSQL, and no refusal
      final List<TableReference> from = new ArrayList<>();
      from.add(target);
      from.addAll(others);
      final var position = items.get(0).position();
      selectPlanner.plan(new SelectStatement(position, false, List.of(), items, from, null, List.of(), null, List.of(), null, null));
      throw new PostgreSQLFeatureNotSupportedException("RETURNING a column of a " + (form.startsWith("UPDATE") ? "FROM" : "USING")
          + " item of " + form + " is not supported by the postgresql language (" + e.getMessage() + ")",
          "Return the columns of the changed table, and join the other table in the query that reads them");
    }
  }

  private static Object[] project(final Returning returning, final Object[] row, final long xmax) {
    if (returning.xmaxSlot() < 0)
      return project(returning, row);
    final Object[] read = Arrays.copyOf(row, returning.xmaxSlot() + 1);
    read[returning.xmaxSlot()] = xmax;
    return project(returning, read);
  }

  private static Object[] project(final Returning returning, final Object[] row) {
    final Object[] out = new Object[returning.outputs().size()];
    for (int i = 0; i < out.length; i++)
      out[i] = returning.outputs().get(i).eval(row);
    return out;
  }

  private static PostgreSQLResultSet answer(final Database db, final Returning returning, final List<Object[]> returned,
      final long count, final List<String> steps) {
    final PostgreSQLResultSet result;
    if (returning.present()) {
      result = new PostgreSQLResultSet(returning.columns(), new PostgreSQLResultSet.Plan(steps));
      final List<String> keys = PostgreSQLResultSet.uniqueKeys(returning.columns());
      for (final Object[] values : returned) {
        final ResultInternal row = new ResultInternal(db);
        for (int i = 0; i < keys.size(); i++)
          row.setProperty(keys.get(i), values[i]);
        result.add(row);
      }
    } else {
      result = new PostgreSQLResultSet(COUNT_COLUMN, new PostgreSQLResultSet.Plan(steps)).rowless();
      final ResultInternal row = new ResultInternal(db);
      row.setProperty("count", count);
      result.add(row);
    }
    return result.withAffectedRows(count);
  }
}

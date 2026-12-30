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
package com.arcadedb.query.postgresql.parser;

import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowWait;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLInvalidEscapeException;
import com.arcadedb.query.postgresql.PostgreSQLSyntaxException;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.CreateExtensionStatement;
import com.arcadedb.query.postgresql.ast.CreateIndexStatement;
import com.arcadedb.query.postgresql.ast.CreateTableAsStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.DeleteStatement;
import com.arcadedb.query.postgresql.ast.AlterTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateTypeStatement;
import com.arcadedb.query.postgresql.ast.CreateSequenceStatement;
import com.arcadedb.query.postgresql.ast.AlterOwnerStatement;
import com.arcadedb.query.postgresql.ast.AlterRenameStatement;
import com.arcadedb.query.postgresql.ast.AlterSequenceStatement;
import com.arcadedb.query.postgresql.ast.SequenceOptions;
import com.arcadedb.query.postgresql.ast.CreateViewStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.EmptyStatement;
import com.arcadedb.query.postgresql.ast.ExplainStatement;
import com.arcadedb.query.postgresql.ast.ExplainWriteStatement;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Expression.BinaryOperator;
import com.arcadedb.query.postgresql.ast.Expression.SpecialFunctionKind;
import com.arcadedb.query.postgresql.ast.Expression.UnaryOperator;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.LockingSelectStatement;
import com.arcadedb.query.postgresql.ast.MaintenanceStatement;
import com.arcadedb.query.postgresql.ast.MergeStatement;
import com.arcadedb.query.postgresql.ast.CloseStatement;
import com.arcadedb.query.postgresql.ast.CommentStatement;
import com.arcadedb.query.postgresql.ast.DiscardSequencesStatement;
import com.arcadedb.query.postgresql.ast.DeclareStatement;
import com.arcadedb.query.postgresql.ast.FetchStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SetConstraintsStatement;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TransactionStatement;
import com.arcadedb.query.postgresql.ast.TruncateStatement;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.ast.UpdateStatement;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.WithWriteStatement;
import com.arcadedb.query.postgresql.ast.WriteStatement;
import com.arcadedb.query.postgresql.ast.WriteValue;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TableFunction;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser.CollateColumnConstraintContext;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser.CollateExprContext;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser.*;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser.DropExpressionActionContext;
import com.arcadedb.query.postgresql.grammar.PostgreSQLParser.GeneratedColumnConstraintContext;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the syntax tree from the parse tree. It runs only on a parse tree that has no construct outside the subset (the
 * caller has refused those), so it reads the alternatives of the grammar that the subset has, and a few refusals that only a
 * value can show: a name with three parts, an operator the language does not know, an empty quoted identifier.
 *
 * <p>It does what the actions of PostgreSQL's grammar do: it folds a minus sign into a literal that follows it, rewrites the
 * keyword functions into calls of {@code pg_catalog} functions, and normalises the type names.
 */
final class AstBuilder {
  /** The name after {@code INTO} of the query that was read, {@code null} when it has none. */
  private List<Name> into;

  /** The queries with a locking clause that were built. */
  private final List<LockingSelectStatement> locking = new ArrayList<>();

  Statement build(final RootContext root) {
    final Statement statement = statement(root);
    if (!locking.isEmpty()) {
      // anywhere else a query can run for each row, or not at all: the clause is refused there, never dropped
      final List<Statement> places = LockingSelectStatement.placesIn(statement);
      for (final LockingSelectStatement query : locking)
        if (places.stream().noneMatch(place -> place == query))
          throw lockingClauseHere(query.position());
    }
    return statement;
  }

  private static PostgreSQLFeatureNotSupportedException lockingClauseHere(final SourcePosition position) {
    return new PostgreSQLFeatureNotSupportedException("A locking clause in this place is not supported by the postgresql language ("
        + position + ")");
  }

  private Statement statement(final RootContext root) {
    final StmtContext stmt = root.stmt();
    if (stmt instanceof SelectCommandContext command) {
      final Statement query = query(command.selectStmt());
      // SELECT ... INTO name ... is CREATE TABLE name AS SELECT ... (fork issue #486)
      return into == null ? query : new CreateTableAsStatement(into.get(0).position(), into, false, List.of(), query, true);
    }
    if (stmt instanceof InsertCommandContext command)
      return withWrite(command.insertStmt().withClause(), insert(command.insertStmt()));
    if (stmt instanceof UpdateCommandContext command)
      return withWrite(command.updateStmt().withClause(), update(command.updateStmt()));
    if (stmt instanceof DeleteCommandContext command)
      return withWrite(command.deleteStmt().withClause(), delete(command.deleteStmt()));
    if (stmt instanceof MergeCommandContext command)
      return withWrite(command.mergeStmt().withClause(), merge(command.mergeStmt()));
    if (stmt instanceof TransactionCommandContext command)
      return transaction(command.transactionStmt());
    if (stmt instanceof ExplainCommandContext command) {
      final ExplainStmtContext explain = command.explainStmt();
      if (explain.explainOptions() != null)
        checkExplainOptions(explain.explainOptions());
      if (explain.writeStmt() != null)
        return new ExplainWriteStatement(position(command.getStart()), write(explain.writeStmt()));
      if (explain.mergeStmt() != null)
        return new ExplainWriteStatement(position(command.getStart()),
            withWrite(explain.mergeStmt().withClause(), merge(explain.mergeStmt())));
      return new ExplainStatement(position(command.getStart()), query(explain.selectStmt()));
    }
    if (stmt instanceof CreateTableCommandContext command)
      return createTable(command.createTableStmt());
    if (stmt instanceof CreateIndexCommandContext command)
      return createIndex(command.createIndexStmt());
    if (stmt instanceof CreateExtensionCommandContext command)
      return createExtension(command.createExtensionStmt());
    if (stmt instanceof CreateViewCommandContext command)
      return createView(command.createViewStmt());
    if (stmt instanceof CreateTypeCommandContext command)
      return createType(command.createTypeStmt());
    if (stmt instanceof CreateSequenceCommandContext command)
      return createSequence(command.createSequenceStmt());
    if (stmt instanceof AlterOwnerCommandContext command)
      return alterOwner(command.alterOwnerStmt());
    if (stmt instanceof AlterRenameCommandContext command)
      return alterRename(command.alterRenameStmt());
    if (stmt instanceof AlterSequenceCommandContext command)
      return alterSequence(command.alterSequenceStmt());
    if (stmt instanceof AlterTypeCommandContext command)
      return alterType(command.alterTypeStmt());
    if (stmt instanceof AlterTableCommandContext command)
      return alterTable(command.alterTableStmt());
    if (stmt instanceof DropCommandContext command)
      return drop(command.dropStmt());
    if (stmt instanceof CommentCommandContext command)
      return comment(command.commentStmt());
    if (stmt instanceof TruncateCommandContext command)
      return truncateStatement(command.truncateStmt());
    if (stmt instanceof VacuumCommandContext command)
      return vacuumStatement(command.vacuumStmt());
    if (stmt instanceof AnalyzeCommandContext command)
      return analyzeStatement(command.analyzeStmt());
    if (stmt instanceof DeclareCommandContext command)
      return declare(command.declareStmt());
    if (stmt instanceof FetchCommandContext command)
      return fetch(command.fetchStmt());
    if (stmt instanceof CloseCommandContext command)
      return new CloseStatement(position(command.getStart()), command.closeStmt().name == null ? null : name(command.closeStmt().name));
    if (stmt instanceof DiscardSequencesCommandContext)
      return new DiscardSequencesStatement(position(stmt.getStart()));
    if (stmt instanceof SetConstraintsCommandContext set)
      return new SetConstraintsStatement(position(stmt.getStart()),
          set.names.stream().map(name -> qualifiedName(name, name.getStart())).toList(), set.timing.getType() == PostgreSQLParser.DEFERRED);
    if (stmt instanceof EmptyCommandContext)
      return new EmptyStatement(position(stmt.getStart()));
    throw new IllegalStateException("A statement the parser did not refuse has no tree: " + stmt.getText());
  }

  // ------------------------------------------------------------------------------------------------ TRUNCATE, VACUUM, ANALYZE

  private CommentStatement comment(final CommentStmtContext context) {
    // a column has a part more than a relation, so the plan counts them
    final List<Name> names = new ArrayList<>();
    names.add(name(context.object.first));
    for (final AttrNameContext part : context.object.rest)
      names.add(name(part));
    // the name of a constraint comes last, as that of a column does
    if (context.constraint != null)
      names.add(name(context.constraint));
    return new CommentStatement(position(context.getStart()), CommentStatement.Kind.valueOf(context.kind.getText().toUpperCase(Locale.ROOT)),
        names, context.sconst() == null ? null : string(context.sconst()));
  }

  private TruncateStatement truncateStatement(final TruncateStmtContext context) {
    final List<TableReference.Table> tables = new ArrayList<>();
    for (final RelationExprContext relation : context.tables)
      tables.add(relationTable(relation));
    return new TruncateStatement(position(context.getStart()), tables,
        context.identity != null && context.identity.getType() == PostgreSQLParser.RESTART,
        context.behavior != null && context.behavior.getType() == PostgreSQLParser.CASCADE);
  }

  /** {@code DECLARE} of a cursor (fork issue #392). */
  private DeclareStatement declare(final DeclareStmtContext context) {
    boolean binary = false;
    Boolean scroll = null;
    for (final CursorOptionContext option : context.options) {
      if (option.BINARY() != null)
        binary = true;
      else if (option.SCROLL() != null)
        scroll = option.NO() == null;
    }
    return new DeclareStatement(position(context.getStart()), name(context.name), query(context.selectStmt()), binary, scroll,
        context.hold != null && context.hold.HOLD() != null && context.hold.WITHOUT() == null);
  }

  /** {@code FETCH} and {@code MOVE} of a cursor (fork issue #392): {@code FETCH n} is {@code FORWARD n}, a negative one is {@code BACKWARD}. */
  private FetchStatement fetch(final FetchStmtContext context) {
    final boolean move = context.verb.getType() == PostgreSQLParser.MOVE;
    final Name cursor = name(context.name);
    final SourcePosition position = position(context.getStart());
    final FetchDirectionContext direction = context.direction;
    if (direction == null)
      return new FetchStatement(position, move, FetchStatement.Direction.NEXT, 1, cursor);
    if (direction instanceof DirectionNextContext)
      return new FetchStatement(position, move, FetchStatement.Direction.NEXT, 1, cursor);
    if (direction instanceof DirectionPriorContext)
      return new FetchStatement(position, move, FetchStatement.Direction.PRIOR, 1, cursor);
    if (direction instanceof DirectionFirstContext)
      return new FetchStatement(position, move, FetchStatement.Direction.FIRST, 1, cursor);
    if (direction instanceof DirectionLastContext)
      return new FetchStatement(position, move, FetchStatement.Direction.LAST, 1, cursor);
    if (direction instanceof DirectionAbsoluteContext absolute)
      return new FetchStatement(position, move, FetchStatement.Direction.ABSOLUTE, signedCount(absolute.count), cursor);
    if (direction instanceof DirectionRelativeContext relative)
      return new FetchStatement(position, move, FetchStatement.Direction.RELATIVE, signedCount(relative.count), cursor);
    if (direction instanceof DirectionCountContext counted)
      return forwardOrBackward(position, move, signedCount(counted.count), cursor);
    if (direction instanceof DirectionAllContext)
      return new FetchStatement(position, move, FetchStatement.Direction.FORWARD, FetchStatement.ALL, cursor);
    if (direction instanceof DirectionForwardContext)
      return new FetchStatement(position, move, FetchStatement.Direction.FORWARD, 1, cursor);
    if (direction instanceof DirectionForwardCountContext counted)
      return new FetchStatement(position, move, FetchStatement.Direction.FORWARD, signedCount(counted.count), cursor);
    if (direction instanceof DirectionForwardAllContext)
      return new FetchStatement(position, move, FetchStatement.Direction.FORWARD, FetchStatement.ALL, cursor);
    if (direction instanceof DirectionBackwardContext)
      return new FetchStatement(position, move, FetchStatement.Direction.BACKWARD, 1, cursor);
    if (direction instanceof DirectionBackwardCountContext counted)
      return new FetchStatement(position, move, FetchStatement.Direction.BACKWARD, signedCount(counted.count), cursor);
    return new FetchStatement(position, move, FetchStatement.Direction.BACKWARD, FetchStatement.ALL, cursor);
  }

  private static FetchStatement forwardOrBackward(final SourcePosition position, final boolean move, final long count,
      final Name cursor) {
    return count < 0 ? new FetchStatement(position, move, FetchStatement.Direction.BACKWARD, count == Long.MIN_VALUE ? FetchStatement.ALL
        : -count, cursor) : new FetchStatement(position, move, FetchStatement.Direction.FORWARD, count, cursor);
  }

  private static long signedCount(final SignedCountContext context) {
    final long value = longValue(context.ICONST().getSymbol().getText());
    return context.MINUS() != null ? -value : value;
  }

  /** A table of {@code relation_expr} of {@code gram.y}, with no alias. */
  private TableReference.Table relationTable(final RelationExprContext relation) {
    return new TableReference.Table(position(relation.getStart()), qualifiedName(relation.qualifiedName(), relation.getStart()),
        has(relation, PostgreSQLParser.ONLY), null);
  }

  /** The options of {@code EXPLAIN} in PostgreSQL 18. */
  private static final Set<String> EXPLAIN_OPTIONS = Set.of("analyze", "verbose", "costs", "settings", "generic_plan", "buffers",
      "serialize", "wal", "timing", "summary", "memory", "format");
  /** The options of {@code VACUUM} in PostgreSQL 18 ({@code ExecVacuum} of {@code vacuum.c}); {@code ANALYZE} has three of them. */
  private static final Set<String> VACUUM_OPTIONS = Set.of("verbose", "skip_locked", "analyze", "freeze", "full",
      "disable_page_skipping", "index_cleanup", "process_main", "process_toast", "truncate", "parallel", "skip_database_stats",
      "only_database_stats", "buffer_usage_limit");
  private static final Set<String> ANALYZE_OPTIONS = Set.of("verbose", "skip_locked", "buffer_usage_limit");

  /**
   * The checks of {@code ExecVacuum} of {@code vacuum.c} that need no table: a name it does not know, a value of
   * {@code BUFFER_USAGE_LIMIT} out of range ({@code 22023}), options that exclude each other, and columns without {@code ANALYZE}
   * (all {@code 0A000}).
   */
  private MaintenanceStatement vacuumStatement(final VacuumStmtContext context) {
    boolean analyze = context.analyze != null;
    boolean full = context.FULL() != null;
    boolean processToast = true;
    boolean onlyDatabaseStats = false;
    boolean parallel = false;
    boolean bufferUsageLimit = false;
    for (final UtilityOptionContext option : context.options) {
      switch (utilityOption(option, VACUUM_OPTIONS, "VACUUM")) {
        case "analyze" -> analyze |= !isOff(option);
        case "full" -> full |= !isOff(option);
        case "process_toast" -> processToast = !isOff(option);
        case "only_database_stats" -> onlyDatabaseStats |= !isOff(option);
        case "parallel" -> parallel |= optionValue(option) != null && !"0".equals(optionValue(option));
        case "buffer_usage_limit" -> {
          checkBufferUsageLimit(option);
          bufferUsageLimit = true;
        }
        default -> {
        }
      }
    }
    final List<MaintenanceStatement.Target> targets = maintenanceTargets(context.targets);
    if (!analyze && targets.stream().anyMatch(target -> !target.columns().isEmpty()))
      throw new PostgreSQLFeatureNotSupportedException("ANALYZE option must be specified when a column list is provided");
    if (full && !processToast)
      throw new PostgreSQLFeatureNotSupportedException("PROCESS_TOAST required with VACUUM FULL");
    if (full && parallel)
      throw new PostgreSQLFeatureNotSupportedException("VACUUM FULL cannot be performed in parallel");
    if (full && bufferUsageLimit)
      throw new PostgreSQLFeatureNotSupportedException("BUFFER_USAGE_LIMIT cannot be specified for VACUUM FULL");
    if (onlyDatabaseStats && !targets.isEmpty())
      throw new PostgreSQLFeatureNotSupportedException("ONLY_DATABASE_STATS cannot be specified with a list of tables");
    return new MaintenanceStatement(position(context.getStart()), MaintenanceStatement.Kind.VACUUM, targets);
  }

  private MaintenanceStatement analyzeStatement(final AnalyzeStmtContext context) {
    for (final UtilityOptionContext option : context.options)
      if ("buffer_usage_limit".equals(utilityOption(option, ANALYZE_OPTIONS, "ANALYZE")))
        checkBufferUsageLimit(option);
    return new MaintenanceStatement(position(context.getStart()), MaintenanceStatement.Kind.ANALYZE,
        maintenanceTargets(context.targets));
  }

  /**
   * The options of {@code EXPLAIN} (fork issue #964). The plan of this language has no costs, no times and no counts, and it is the
   * same text whatever is asked, so an option is taken when PostgreSQL's answer would differ only by what it adds to a plan, and
   * {@code 0A000} when it asks for what only running or measuring gives, or for another format.
   */
  private void checkExplainOptions(final ExplainOptionsContext context) {
    for (final UtilityOptionContext option : context.options) {
      final String name = utilityOption(option, EXPLAIN_OPTIONS, "EXPLAIN");
      if ("format".equals(name) || "serialize".equals(name)) {
        final String value = optionValue(option) == null ? null : optionValue(option).toLowerCase(Locale.ROOT);
        if ("serialize".equals(name)) {
          if (!"none".equals(value) && !"off".equals(value))
            throw explainRefused(option, name);
        } else if (value == null)
          throw new PostgreSQLSyntaxException("format requires a parameter (" + position(option.getStart()) + ")");
        else if (!"text".equals(value)) {
          if (!Set.of("json", "xml", "yaml").contains(value))
            throw new PostgreSQLEvaluationException("22023", "unrecognized value for EXPLAIN option \"format\": \"" + value + "\"");
          throw explainRefused(option, "FORMAT " + value.toUpperCase(Locale.ROOT));
        }
        continue;
      }
      final boolean on = isOn(option, name);
      // what these add is a line or two of a plan that has its own shape here
      if (on && !"costs".equals(name) && !"verbose".equals(name) && !"settings".equals(name))
        throw explainRefused(option, name.toUpperCase(Locale.ROOT));
    }
  }

  private PostgreSQLFeatureNotSupportedException explainRefused(final UtilityOptionContext option, final String what) {
    return new PostgreSQLFeatureNotSupportedException("EXPLAIN with " + what + " is not supported by the postgresql language ("
        + position(option.getStart()) + ")", "Leave the option out: EXPLAIN plans the statement, as text, and runs nothing");
  }

  /** A boolean option, as {@code defGetBoolean} reads it: on when no value is written. */
  private boolean isOn(final UtilityOptionContext option, final String name) {
    final String value = optionValue(option);
    if (value == null)
      return true;
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "true", "on", "1" -> true;
      case "false", "off", "0" -> false;
      default -> throw new PostgreSQLSyntaxException(name + " requires a Boolean value (" + position(option.getStart()) + ")");
    };
  }

  /** The value written after the name of the option, without quotes, or {@code null} when there is none. */
  private static String optionValue(final UtilityOptionContext option) {
    String value = option.getText().substring(option.name.getText().length()).trim();
    if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'"))
      value = value.substring(1, value.length() - 1).trim();
    return value.isEmpty() ? null : value;
  }

  private static final Pattern SIZE = Pattern.compile("([+-]?\\d+)\\s*(B|kB|MB|GB|TB)?");

  /** {@code BUFFER_USAGE_LIMIT} is 0, or a size between 128 kB and 16 GB; a number without a unit is in kB. */
  private void checkBufferUsageLimit(final UtilityOptionContext option) {
    final String value = optionValue(option);
    final String message = "BUFFER_USAGE_LIMIT option must be 0 or between 128 kB and 16777216 kB";
    if (value == null)
      throw new PostgreSQLEvaluationException("22023", "BUFFER_USAGE_LIMIT requires a numeric value");
    final Matcher matcher = SIZE.matcher(value);
    if (!matcher.matches())
      throw new PostgreSQLEvaluationException("22023", message);
    final BigInteger number = new BigInteger(matcher.group(1).replace("+", ""));
    final String unit = matcher.group(2) == null ? "kB" : matcher.group(2);
    final BigInteger kilobytes = switch (unit) {
      case "B" -> number.divide(BigInteger.valueOf(1024));
      case "kB" -> number;
      case "MB" -> number.multiply(BigInteger.valueOf(1024));
      case "GB" -> number.multiply(BigInteger.valueOf(1024L * 1024));
      default -> number.multiply(BigInteger.valueOf(1024L * 1024 * 1024));
    };
    if (kilobytes.signum() != 0 && (kilobytes.compareTo(BigInteger.valueOf(128)) < 0
        || kilobytes.compareTo(BigInteger.valueOf(16777216)) > 0))
      throw new PostgreSQLEvaluationException("22023", message);
  }

  /** The name of the option, as PostgreSQL folds it; {@code 42601} for one the statement does not know. */
  private String utilityOption(final UtilityOptionContext option, final Set<String> known, final String statement) {
    final UtilityOptionNameContext written = option.name;
    final String name = written.ANALYZE() != null || written.ANALYSE() != null ? "analyze"
        : written.colId() != null ? name(written.colId()).value() : written.getText().toLowerCase(java.util.Locale.ROOT);
    if (!known.contains(name))
      throw new PostgreSQLSyntaxException("unrecognized " + statement + " option \"" + name + "\" (" + position(written.getStart())
          + ")");
    return name;
  }

  /** Whether the value of the option is false, as {@code defGetBoolean} reads it. */
  private static boolean isOff(final UtilityOptionContext option) {
    final String value = option.getText().substring(option.name.getText().length()).toLowerCase(java.util.Locale.ROOT);
    return Set.of("false", "off", "0", "'false'", "'off'", "'0'").contains(value);
  }

  private List<MaintenanceStatement.Target> maintenanceTargets(final List<VacuumTargetContext> contexts) {
    final List<MaintenanceStatement.Target> targets = new ArrayList<>();
    for (final VacuumTargetContext target : contexts) {
      final List<Name> columns = new ArrayList<>();
      for (final ColIdContext column : target.columns)
        columns.add(name(column));
      targets.add(new MaintenanceStatement.Target(relationTable(target.relationExpr()), columns));
    }
    return targets;
  }

  // ------------------------------------------------------------------------------------------------ CREATE EXTENSION

  /** The type names of a column that has a collation, see {@link #columnConstraints}. */
  private static final Set<String> COLLATABLE_TYPES = Set.of("text", "varchar", "bpchar");

  /** The extensions of which the language has what a schema script asks for: the vector type and operators, and uuids. */
  private static final Set<String> BUILT_IN_EXTENSIONS = Set.of("vector", "pgcrypto");

  /**
   * {@code CREATE EXTENSION IF NOT EXISTS vector} or {@code pgcrypto}, in the schema {@code public} when one is written. Without
   * {@code IF NOT EXISTS} PostgreSQL fails for an extension that is there, and what is built in is there, so that form is refused.
   */
  private CreateExtensionStatement createExtension(final CreateExtensionStmtContext context) {
    final Name extension = name(context.name);
    final SourcePosition position = position(context.getStart());
    if (!BUILT_IN_EXTENSIONS.contains(extension.value()))
      throw new PostgreSQLFeatureNotSupportedException("CREATE EXTENSION " + extension.value()
          + " is not supported by the postgresql language (" + position + ")",
          "Leave the statement out: there are no extensions, only what is built in");
    if (context.EXISTS() == null)
      throw new PostgreSQLFeatureNotSupportedException("CREATE EXTENSION without IF NOT EXISTS is not supported by the"
          + " postgresql language (" + position + ")",
          "Write CREATE EXTENSION IF NOT EXISTS " + extension.value() + ": what it names is built in");
    if (context.schema != null && !"public".equals(name(context.schema).value()))
      throw new PostgreSQLFeatureNotSupportedException("CREATE EXTENSION in a schema other than public is not supported by the"
          + " postgresql language (" + position + ")", "Leave SCHEMA out: there is one schema, public");
    return new CreateExtensionStatement(position, extension);
  }

  // ------------------------------------------------------------------------------------------------ ALTER TABLE

  private AlterTableStatement alterTable(final AlterTableStmtContext context) {
    final List<AlterTableStatement.Action> actions = new ArrayList<>();
    if (context.newName != null)
      actions.add(new AlterTableStatement.RenameTable(name(context.newName)));
    else if (context.RENAME() != null && context.CONSTRAINT() != null)
      actions.add(new AlterTableStatement.RenameConstraint(name(context.from), name(context.to)));
    else if (context.RENAME() != null)
      actions.add(new AlterTableStatement.RenameColumn(name(context.from), name(context.to)));
    for (final AlterTableActionContext action : context.actions) {
      if (action instanceof AlterConstraintActionContext alter)
        actions.add(new AlterTableStatement.AlterConstraint(name(alter.constraint), deferral(alter.constraintAttribute())));
      else if (action instanceof PostgreSQLParser.SetColumnTypeActionContext set) {
        if (set.collation != null)
          throw new PostgreSQLFeatureNotSupportedException("COLLATE in ALTER COLUMN TYPE is not supported by the postgresql"
              + " language (" + position(set.getStart()) + ")", "Leave COLLATE out");
        actions.add(new AlterTableStatement.SetType(name(set.column), typeName(set.typename()),
            set.using == null ? null : expression(set.using)));
      } else if (action instanceof DropColumnActionContext drop)
        actions.add(new AlterTableStatement.DropColumn(name(drop.column), drop.EXISTS() != null,
            drop.behavior != null && drop.behavior.getType() == PostgreSQLParser.CASCADE));
      else if (action instanceof DropConstraintActionContext drop)
        actions.add(new AlterTableStatement.DropConstraint(name(drop.constraint), drop.EXISTS() != null,
            drop.behavior != null && drop.behavior.getType() == PostgreSQLParser.CASCADE));
      else if (action instanceof AddColumnActionContext add) {
        final TypeName type = typeName(add.typename());
        actions.add(new AlterTableStatement.AddColumn(add.EXISTS() != null, new CreateTableStatement.Column(position(add.column.getStart()),
            name(add.column), type, columnConstraints(add.constraints, type))));
      } else if (action instanceof AddConstraintActionContext add)
        actions.add(new AlterTableStatement.AddConstraint(tableConstraint(add.tableConstraint()), add.tableConstraint().notValid != null));
      else if (action instanceof SetColumnDefaultActionContext set)
        actions.add(new AlterTableStatement.SetDefault(name(set.column), bExpression(set.bExpr())));
      else if (action instanceof DropExpressionActionContext drop)
        actions.add(new AlterTableStatement.DropExpression(name(drop.column), drop.EXISTS() != null));
      else if (action instanceof DropColumnDefaultActionContext drop)
        actions.add(new AlterTableStatement.SetDefault(name(drop.column), null));
      else if (action instanceof SetColumnNotNullActionContext set)
        actions.add(new AlterTableStatement.SetNotNull(name(set.column), true));
      else if (action instanceof AddIdentityActionContext add)
        actions.add(addIdentity(add));
      else if (action instanceof SetStorageActionContext set)
        actions.add(storage(set.reloptions(), false));
      else if (action instanceof ResetStorageActionContext reset)
        actions.add(storage(reset.reloptions(), true));
      else if (action instanceof ValidateConstraintActionContext validate)
        actions.add(new AlterTableStatement.ValidateConstraint(name(validate.constraint)));
      else if (action instanceof SetStatisticsActionContext set)
        actions.add(statistics(set));
      else
        actions.add(new AlterTableStatement.SetNotNull(name(((DropColumnNotNullActionContext) action).column), false));
    }
    return new AlterTableStatement(position(context.getStart()), qualifiedName(context.table, context.table.getStart()),
        context.EXISTS() != null, actions);
  }

  /** {@code SET} and {@code RESET} of storage options, which have no effect (fork issue #966). */
  private AlterTableStatement.NoEffect storage(final ReloptionsContext context, final boolean reset) {
    check(StorageOptions.ofTable(), context, reset);
    return new AlterTableStatement.NoEffect(null);
  }

  /** {@code SET STATISTICS}, which has no effect; a target above PostgreSQL's maximum is lowered there, with a warning. */
  private AlterTableStatement.NoEffect statistics(final SetStatisticsActionContext context) {
    if (context.MINUS() != null) {
      final long target = -longValue(context.ICONST().getSymbol().getText());
      if (target < -1)
        throw new PostgreSQLEvaluationException("22023", "statistics target " + target + " is too low");
    }
    return new AlterTableStatement.NoEffect(name(context.column));
  }

  private AlterTableStatement.AddIdentity addIdentity(final AddIdentityActionContext context) {
    List<Name> sequence = List.of();
    for (final IdentityOptionContext option : context.identityOptions)
      if (option instanceof IdentitySequenceNameContext named) {
        if (!sequence.isEmpty())
          throw new PostgreSQLEvaluationException("42601", "conflicting or redundant options");
        sequence = qualifiedName(named.sequenceName, named.sequenceName.getStart());
      }
    final Long start = identityStart(context.identityOptions);
    return new AlterTableStatement.AddIdentity(name(context.column), context.generatedWhen() instanceof GeneratedAlwaysContext,
        sequence, start);
  }

  // ------------------------------------------------------------------------------------------------ CREATE VIEW

  /**
   * PostgreSQL reads {@code SELECT ... INTO} at the top of the query of a view and then refuses the view with {@code 0A000}; an
   * {@code INTO} anywhere else is the syntax error that {@link #simpleSelect} raises.
   */
  private static void refuseIntoOfView(final ParseTree node) {
    if (node instanceof SimpleSelectContext select && select.intoClause() != null)
      throw new PostgreSQLFeatureNotSupportedException("views must not contain SELECT INTO",
          "Write the query of the view without INTO, or make a table with CREATE TABLE name AS SELECT ...");
    // the first operand of each node on the way down is the only place where PostgreSQL takes an INTO; not one in an expression
    if (node instanceof SimpleSelectContext || node instanceof ValuesQueryContext)
      return;
    for (int i = 0; i < node.getChildCount(); i++)
      if (node.getChild(i) instanceof ParserRuleContext child && !(child instanceof WithClauseContext)) {
        refuseIntoOfView(child);
        return;
      }
  }

  private CreateViewStatement createView(final CreateViewStmtContext context) {
    final List<Name> columns = new ArrayList<>();
    if (context.columns != null)
      for (final ColIdContext column : context.columns.names)
        columns.add(name(column));
    final SelectStmtContext body = context.body;
    refuseIntoOfView(body);
    final String text = body.getStart().getInputStream()
        .getText(Interval.of(body.getStart().getStartIndex(), body.getStop().getStopIndex()));
    return new CreateViewStatement(position(context.getStart()), context.OR() != null,
        qualifiedName(context.name, context.name.getStart()), columns, query(body), text);
  }

  // ------------------------------------------------------------------------------------------------ CREATE SEQUENCE, ALTER SEQUENCE

  private CreateSequenceStatement createSequence(final CreateSequenceStmtContext context) {
    return new CreateSequenceStatement(position(context.getStart()), context.NOT() != null,
        qualifiedName(context.name, context.name.getStart()), sequenceOptions(context.options));
  }

  private AlterRenameStatement alterRename(final AlterRenameStmtContext context) {
    return new AlterRenameStatement(position(context.getStart()), context.kind.getType() == PostgreSQLParser.INDEX,
        qualifiedName(context.name, context.name.getStart()), has(context, PostgreSQLParser.IF), name(context.newName), false);
  }

  private AlterSequenceStatement alterSequence(final AlterSequenceStmtContext context) {
    return new AlterSequenceStatement(position(context.getStart()), context.EXISTS() != null,
        qualifiedName(context.name, context.name.getStart()), context.newName == null ? null : name(context.newName),
        context.owner == null ? null : dottedNames(context.owner), sequenceOptions(context.options));
  }

  private AlterOwnerStatement alterOwner(final AlterOwnerStmtContext context) {
    return new AlterOwnerStatement(position(context.getStart()), DropStatement.Kind.valueOf(context.kind.getText().toUpperCase(Locale.ROOT)),
        context.EXISTS() != null, qualifiedName(context.name, context.name.getStart()), name(context.owner), false);
  }

  private static long integer(final SignedIntegerContext context) {
    try {
      return Long.parseLong(context.getText().startsWith("+") ? context.getText().substring(1) : context.getText());
    } catch (final NumberFormatException tooBig) {
      throw new PostgreSQLEvaluationException("22003", "\"" + context.ICONST().getText() + "\" is out of range for type bigint");
    }
  }

  private static SequenceOptions sequenceOptions(final List<SequenceOptionContext> written) {
    String type = null;
    Long start = null;
    Long increment = null;
    Long minimum = null;
    Long maximum = null;
    Long cache = null;
    Boolean cycle = null;
    boolean noMinimum = false;
    boolean noMaximum = false;
    boolean restart = false;
    Long restartValue = null;
    final java.util.Set<String> seen = new java.util.HashSet<>();
    for (final SequenceOptionContext option : written) {
      final String kind = option.getClass().getSimpleName();
      final String group = option instanceof SeqNoOptionContext no ? (no.CYCLE() != null ? "cycle" : no.MINVALUE() != null ? "min" : "max")
          : option instanceof SeqCycleOptionContext ? "cycle" : option instanceof SeqMinOptionContext ? "min"
          : option instanceof SeqMaxOptionContext ? "max" : kind;
      if (!seen.add(group))
        throw new PostgreSQLEvaluationException("42601", "conflicting or redundant options");
      if (option instanceof SeqAsOptionContext as) {
        final String typed = as.seqType.getText().toLowerCase(java.util.Locale.ROOT);
        // a type that does not exist is 42704, one that does but is no integer type 22023, as PostgreSQL has it (fork issue #643)
        if (typed.matches("[a-z_][a-z0-9_$]*") && com.arcadedb.query.postgresql.eval.PgType.byName(java.util.List.of(typed)) == null
            && !typed.matches("int2|int4|int8|serial|bigserial|smallserial|float|float4|float8|real|double|dec|decimal|numeric|"
                + "char|character|varchar|bit|varbit|time|timestamp|timestamptz|timetz|interval|bool|boolean"))
          throw new PostgreSQLEvaluationException("42704", "type \"" + as.seqType.getText() + "\" does not exist");
        type = switch (typed) {
          case "smallint", "int2" -> "smallint";
          case "integer", "int", "int4" -> "integer";
          case "bigint", "int8" -> "bigint";
          default -> throw new PostgreSQLEvaluationException("22023", "sequence type must be smallint, integer, or bigint");
        };
      } else if (option instanceof SeqStartOptionContext o)
        start = integer(o.signedInteger());
      else if (option instanceof SeqIncrementOptionContext o)
        increment = integer(o.signedInteger());
      else if (option instanceof SeqMinOptionContext o)
        minimum = integer(o.signedInteger());
      else if (option instanceof SeqMaxOptionContext o)
        maximum = integer(o.signedInteger());
      else if (option instanceof SeqCacheOptionContext o)
        cache = integer(o.signedInteger());
      else if (option instanceof SeqCycleOptionContext)
        cycle = Boolean.TRUE;
      else if (option instanceof SeqRestartOptionContext o) {
        restart = true;
        restartValue = o.signedInteger() == null ? null : integer(o.signedInteger());
      } else if (option instanceof SeqNoOptionContext no) {
        if (no.CYCLE() != null)
          cycle = Boolean.FALSE;
        else if (no.MINVALUE() != null)
          noMinimum = true;
        else
          noMaximum = true;
      } else
        throw new IllegalStateException("An option the parser did not refuse has no tree: " + option.getText());
    }
    return new SequenceOptions(type, start, increment, minimum, noMinimum, maximum, noMaximum, cache, cycle, restart, restartValue);
  }

  // ------------------------------------------------------------------------------------------------ CREATE TYPE, ALTER TYPE

  private CreateTypeStatement createType(final CreateTypeStmtContext context) {
    final List<String> labels = new ArrayList<>();
    for (final SconstContext label : context.labels)
      labels.add(string(label));
    return new CreateTypeStatement(position(context.getStart()), qualifiedName(context.name, context.name.getStart()), labels);
  }

  private AlterTypeStatement alterType(final AlterTypeStmtContext context) {
    final List<Name> name = qualifiedName(context.name, context.name.getStart());
    if (context.RENAME() != null)
      return new AlterTypeStatement(position(context.getStart()), name, AlterTypeStatement.Kind.RENAME_VALUE, string(context.from),
          false, null, false, string(context.to));
    return new AlterTypeStatement(position(context.getStart()), name, AlterTypeStatement.Kind.ADD_VALUE, string(context.label),
        context.EXISTS() != null, context.neighbor == null ? null : string(context.neighbor), context.BEFORE() != null, null);
  }

  // ------------------------------------------------------------------------------------------------ DROP

  private DropStatement drop(final DropStmtContext context) {
    final List<List<Name>> names = new ArrayList<>(context.names.size());
    for (final QualifiedNameContext each : context.names)
      names.add(qualifiedName(each, each.getStart()));
    return new DropStatement(position(context.getStart()),
        context.kind.getType() == PostgreSQLParser.TABLE ? DropStatement.Kind.TABLE
            : context.kind.getType() == PostgreSQLParser.VIEW ? DropStatement.Kind.VIEW
            : context.kind.getType() == PostgreSQLParser.TYPE ? DropStatement.Kind.TYPE
            : context.kind.getType() == PostgreSQLParser.SEQUENCE ? DropStatement.Kind.SEQUENCE : DropStatement.Kind.INDEX,
        context.EXISTS() != null, names, context.behavior != null && context.behavior.getType() == PostgreSQLParser.CASCADE);
  }

  // ------------------------------------------------------------------------------------------------ CREATE TABLE

  private Statement createTable(final CreateTableStmtContext context) {
    if (context.createTableBody() instanceof CreateTableAsContext as) {
      final List<Name> columns = new ArrayList<>();
      for (final ColIdContext column : as.names)
        columns.add(name(column));
      // WITH NO DATA: the second NO of the rule is the one after WITH
      final boolean noData = as.NO() != null;
      return new CreateTableAsStatement(position(context.getStart()), qualifiedName(context.table, context.table.getStart()),
          context.EXISTS() != null, columns, query(as.body), !noData);
    }
    final CreateTableElementsContext body = (CreateTableElementsContext) context.createTableBody();
    if (body.reloptions() != null)
      checkTableOptions(body.reloptions());
    final List<CreateTableStatement.Column> columns = new ArrayList<>();
    final List<CreateTableStatement.Constraint> constraints = new ArrayList<>();
    for (final TableElementContext element : body.items) {
      if (element instanceof ColumnElementContext column) {
        final List<CreateTableStatement.Constraint> own = columnConstraints(column.constraints, typeName(column.typename()));
        // AdjustNotNullInheritance: the not-null constraints of one column are one constraint, which has one name
        String notNullName = null;
        for (final CreateTableStatement.Constraint constraint : own) {
          if (constraint.kind() != CreateTableStatement.Kind.NOT_NULL || constraint.name() == null)
            continue;
          if (notNullName != null && !notNullName.equals(constraint.name().value()))
            throw new PostgreSQLEvaluationException("XX000", "conflicting not-null constraint names \"" + notNullName + "\" and \""
                + constraint.name().value() + "\"");
          notNullName = constraint.name().value();
        }
        columns.add(new CreateTableStatement.Column(position(column.getStart()), name(column.column), typeName(column.typename()),
            own));
      } else
        constraints.add(tableConstraint(((ConstraintElementContext) element).tableConstraint()));
    }
    return new CreateTableStatement(position(context.getStart()), qualifiedName(context.table, context.table.getStart()),
        context.EXISTS() != null, columns, constraints);
  }

  /** {@code WITH} of {@code CREATE TABLE}, which has no effect (fork issue #966). {@code oids} is no option any more. */
  private void checkTableOptions(final ReloptionsContext context) {
    final StorageOptions options = StorageOptions.ofTable();
    for (final ReloptionContext option : context.options) {
      final String value = reloptionValue(option);
      if (option.option == null && "oids".equals(name(option.name).value())) {
        if (value == null || !(value.equalsIgnoreCase("false") || value.equalsIgnoreCase("off") || "0".equals(value)))
          throw new PostgreSQLFeatureNotSupportedException("tables declared WITH OIDS are not supported");
      } else
        options.check(option.option == null ? null : name(option.name).value(),
            name(option.option == null ? option.name : option.option).value(), value, false);
    }
  }

  /**
   * The constraints of a column. A {@code COLLATE} clause is one of them in the grammar and leaves nothing: the collations that are
   * taken order as a column without one does (fork issue 924). It takes a column of text, as in PostgreSQL.
   */
  private List<CreateTableStatement.Constraint> columnConstraints(final List<ColumnOptionContext> options, final TypeName type) {
    final List<CreateTableStatement.Constraint> constraints = new ArrayList<>();
    boolean collated = false;
    // the attributes written after a constraint are its own
    final List<ConstraintAttributeContext> attributes = new ArrayList<>();
    for (final ColumnOptionContext option : options) {
      if (option.columnConstraintElem() instanceof AttributeColumnConstraintContext attribute) {
        final ConstraintAttributeContext written = attribute.constraintAttribute();
        if (option.constraintName != null)
          throw Diagnostics.syntaxError(written.getStart());
        final CreateTableStatement.Kind last = constraints.isEmpty() ? null : constraints.getLast().kind();
        if (last != CreateTableStatement.Kind.FOREIGN_KEY && last != CreateTableStatement.Kind.UNIQUE
            && last != CreateTableStatement.Kind.PRIMARY_KEY)
          throw Diagnostics.syntaxError("misplaced " + words(written) + " clause", written.getStart());
        attributes.add(written);
        continue;
      }
      applyAttributes(constraints, attributes);
      if (!(option.columnConstraintElem() instanceof CollateColumnConstraintContext collate)) {
        constraints.add(columnConstraint(option));
        continue;
      }
      // only a constraint has a name, and PostgreSQL reads the name and then no COLLATE
      if (option.constraintName != null)
        throw Diagnostics.syntaxError(collate.COLLATE().getSymbol());
      collation(collate.qualifiedName());
      if (collated)
        throw Diagnostics.syntaxError("multiple COLLATE clauses not allowed", option.getStart());
      collated = true;
      final String name = type.name().get(type.name().size() - 1);
      if (!COLLATABLE_TYPES.contains(name))
        throw new PostgreSQLEvaluationException("42804", "collations are not supported by type " + name);
    }
    applyAttributes(constraints, attributes);
    return constraints;
  }

  private Expression.UnaryOperator collation(final QualifiedNameContext written) {
    final List<Name> parts = new ArrayList<>();
    parts.add(name(written.first));
    for (final AttrNameContext part : written.rest)
      parts.add(name(part));
    final Expression.UnaryOperator collation = Expression.UnaryOperator.collation(parts);
    if (collation == null)
      throw new PostgreSQLFeatureNotSupportedException(
          "COLLATE with another collation than \"C\", \"POSIX\", ucs_basic or \"default\" is not supported by the postgresql language ("
              + position(written.getStart()) + ")", "Leave COLLATE out: text compares as in the C collation");
    return collation;
  }

  private CreateTableStatement.Constraint columnConstraint(final ColumnOptionContext option) {
    final Name name = option.constraintName == null ? null : name(option.constraintName);
    final ColumnConstraintElemContext element = option.columnConstraintElem();
    final SourcePosition position = position(option.getStart());
    if (element instanceof ReferencesColumnConstraintContext references)
      return new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.FOREIGN_KEY, name, List.of(), null,
          reference(references.references()));
    if (element instanceof DefaultConstraintContext value)
      return new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.DEFAULT, name, List.of(),
          bExpression(value.bExpr()), null);
    if (element instanceof GeneratedColumnConstraintContext generated) {
      if (!"ALWAYS".equalsIgnoreCase(generated.generatedWhen().getChild(0).getText()))
        throw new PostgreSQLSyntaxException("for a generated column, GENERATED ALWAYS must be specified ("
            + position(generated.generatedWhen().getStart()) + ")");
      if (generated.generatedKind == null || generated.generatedKind.getType() != PostgreSQLParser.STORED)
        throw new PostgreSQLFeatureNotSupportedException("A virtual generated column is not supported by the postgresql language ("
            + position + ")", "Write STORED after the expression: the value is then kept in the row");
      final AExprContext expression = generated.aExpr();
      return new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.GENERATED, name, List.of(),
          expression(expression), null, expression.getStart().getInputStream()
          .getText(Interval.of(expression.getStart().getStartIndex(), expression.getStop().getStopIndex())));
    }
    if (element instanceof IdentityColumnConstraintContext identity) {
      for (final IdentityOptionContext written : identity.identityOptions)
        if (written instanceof IdentitySequenceNameContext)
          throw new PostgreSQLFeatureNotSupportedException("SEQUENCE NAME in a column definition is not supported by the"
              + " postgresql language (" + position(written.getStart()) + ")",
              "Leave it out, or add the identity with ALTER TABLE ... ALTER COLUMN ... ADD GENERATED, which takes it");
      final Long start = identityStart(identity.identityOptions);
      return new CreateTableStatement.Constraint(position,
          identity.generatedWhen() instanceof GeneratedAlwaysContext ? CreateTableStatement.Kind.IDENTITY_ALWAYS
              : CreateTableStatement.Kind.IDENTITY_BY_DEFAULT, name, List.of(),
          start == null ? null : new Expression.IntegerLiteral(position, BigInteger.valueOf(start)), null);
    }
    if (element instanceof CheckColumnConstraintContext check)
      return check(position, name, check.aExpr());
    final CreateTableStatement.Kind kind;
    if (element instanceof NotNullConstraintContext)
      kind = CreateTableStatement.Kind.NOT_NULL;
    else if (element instanceof NullConstraintContext)
      kind = CreateTableStatement.Kind.NULL;
    else if (element instanceof UniqueColumnConstraintContext)
      kind = CreateTableStatement.Kind.UNIQUE;
    else if (element instanceof PrimaryKeyColumnConstraintContext)
      kind = CreateTableStatement.Kind.PRIMARY_KEY;
    else
      throw new IllegalStateException("A constraint the parser did not refuse has no tree: " + element.getText());
    return new CreateTableStatement.Constraint(position, kind, name, List.of(), null, null);
  }

  /**
   * An identity column counts in steps of 1 and does not start over (fork issue #221). Its {@code START} is read (fork issue #954); another
   * option of its sequence is taken when it says what the column does anyway, and refused otherwise. {@code SEQUENCE NAME} is read by the
   * caller.
   */
  private static Long identityStart(final List<IdentityOptionContext> written) {
    final List<SequenceOptionContext> options = new ArrayList<>();
    for (final IdentityOptionContext each : written) {
      if (!(each instanceof IdentitySequenceOptionContext identity))
        continue;
      final SequenceOptionContext option = identity.sequenceOption();
      // the options of CREATE SEQUENCE are the same, but for what it refuses on its own
      final SequenceOptions o = option instanceof SeqOtherOptionContext ? null : sequenceOptions(List.of(option));
      if (o == null || o.type() != null || o.increment() != null && o.increment() != 1
          || o.minimum() != null && o.minimum() != 1 || o.maximum() != null || o.cache() != null && o.cache() != 1
          || Boolean.TRUE.equals(o.cycle()) || o.restart())
        throw new PostgreSQLFeatureNotSupportedException("An identity option other than the defaults is not supported by the"
            + " postgresql language (" + position(option.getStart()) + ")",
            "Leave the option out: the values increase by 1 from START WITH, which is 1 unless written");
      options.add(option);
    }
    // an option written twice
    final Long start = sequenceOptions(options).start();
    // the minimum of an identity column is 1
    if (start != null && start < 1)
      throw new PostgreSQLEvaluationException("22023", "START value (" + start + ") cannot be less than MINVALUE (1)");
    return start;
  }

  private CreateTableStatement.Constraint tableConstraint(final TableConstraintContext context) {
    // as PostgreSQL: CREATE TABLE takes NOT VALID of a CHECK and a foreign key and ignores it, and no key takes it
    if (context.notValid != null && (context.tableConstraintElem() instanceof UniqueTableConstraintContext
        || context.tableConstraintElem() instanceof PrimaryKeyTableConstraintContext))
      throw new PostgreSQLFeatureNotSupportedException((context.tableConstraintElem() instanceof PrimaryKeyTableConstraintContext
          ? "PRIMARY KEY" : "UNIQUE") + " constraints cannot be marked NOT VALID");
    final Name name = context.constraintName == null ? null : name(context.constraintName);
    final TableConstraintElemContext element = context.tableConstraintElem();
    final SourcePosition position = position(context.getStart());
    if (element instanceof UniqueTableConstraintContext unique)
      return attributed(new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.UNIQUE, name, names(unique.columns),
          null, null), context.constraintAttribute());
    if (element instanceof PrimaryKeyTableConstraintContext primary)
      return attributed(new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.PRIMARY_KEY, name,
          names(primary.columns), null, null), context.constraintAttribute());
    if (element instanceof CheckTableConstraintContext check)
      return attributed(check(position, name, check.aExpr()), context.constraintAttribute());
    final ForeignKeyTableConstraintContext foreign = (ForeignKeyTableConstraintContext) element;
    return attributed(new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.FOREIGN_KEY, name,
        names(foreign.columns), null, reference(foreign.references())), context.constraintAttribute());
  }

  private void applyAttributes(final List<CreateTableStatement.Constraint> constraints,
      final List<ConstraintAttributeContext> attributes) {
    if (attributes.isEmpty())
      return;
    constraints.set(constraints.size() - 1, attributed(constraints.getLast(), attributes));
    attributes.clear();
  }

  /**
   * The constraint as its attributes make it (fork issue #958). Only a foreign key can be deferrable here: PostgreSQL takes it of a
   * unique key and a primary key too, and of no check.
   */
  private CreateTableStatement.Constraint attributed(final CreateTableStatement.Constraint constraint,
      final List<ConstraintAttributeContext> attributes) {
    if (attributes.isEmpty())
      return constraint;
    final ForeignKey.Deferral deferral = deferral(attributes);
    if (deferral == ForeignKey.Deferral.NOT_DEFERRABLE)
      return constraint;
    if (constraint.kind() == CreateTableStatement.Kind.CHECK)
      throw new PostgreSQLEvaluationException("0A000", "CHECK constraints cannot be marked DEFERRABLE");
    if (constraint.kind() != CreateTableStatement.Kind.FOREIGN_KEY)
      throw new PostgreSQLFeatureNotSupportedException("A deferrable unique constraint or primary key is not supported by the"
          + " postgresql language (" + position(attributes.getFirst().getStart()) + ")",
          "Leave DEFERRABLE out: a unique key is checked when each row is written. A foreign key can be deferrable");
    final CreateTableStatement.Reference reference = constraint.reference();
    return new CreateTableStatement.Constraint(constraint.position(), constraint.kind(), constraint.name(), constraint.columns(),
        null, new CreateTableStatement.Reference(reference.position(), reference.table(), reference.columns(), reference.onDelete(),
        reference.onUpdate(), deferral));
  }

  /** ConstraintAttributeSpec of gram.y, with the errors of PostgreSQL for clauses that contradict each other. */
  private ForeignKey.Deferral deferral(final List<ConstraintAttributeContext> attributes) {
    Boolean deferrable = null;
    Boolean deferred = null;
    for (final ConstraintAttributeContext attribute : attributes) {
      if (attribute.INITIALLY() != null) {
        if (deferred != null)
          throw Diagnostics.syntaxError("multiple INITIALLY IMMEDIATE/DEFERRED clauses not allowed", attribute.getStart());
        deferred = attribute.DEFERRED() != null;
      } else {
        if (deferrable != null)
          throw Diagnostics.syntaxError("multiple DEFERRABLE/NOT DEFERRABLE clauses not allowed", attribute.getStart());
        deferrable = attribute.NOT() == null;
      }
      if (Boolean.TRUE.equals(deferred) && Boolean.FALSE.equals(deferrable))
        throw Diagnostics.syntaxError("constraint declared INITIALLY DEFERRED must be DEFERRABLE", attribute.getStart());
    }
    if (Boolean.TRUE.equals(deferred))
      return ForeignKey.Deferral.INITIALLY_DEFERRED;
    return Boolean.TRUE.equals(deferrable) ? ForeignKey.Deferral.INITIALLY_IMMEDIATE : ForeignKey.Deferral.NOT_DEFERRABLE;
  }

  private static String words(final ConstraintAttributeContext attribute) {
    final StringBuilder words = new StringBuilder();
    for (int i = 0; i < attribute.getChildCount(); i++)
      words.append(i == 0 ? "" : " ").append(attribute.getChild(i).getText().toUpperCase(Locale.ROOT));
    return words.toString();
  }

  /** A {@code CHECK}, with the text of its expression, which the schema keeps. */
  private CreateTableStatement.Constraint check(final SourcePosition position, final Name name, final AExprContext context) {
    final String text = context.getStart().getInputStream()
        .getText(Interval.of(context.getStart().getStartIndex(), context.getStop().getStopIndex()));
    return new CreateTableStatement.Constraint(position, CreateTableStatement.Kind.CHECK, name, List.of(), expression(context),
        null, text);
  }

  private List<Name> names(final List<ColIdContext> contexts) {
    final List<Name> names = new ArrayList<>(contexts.size());
    for (final ColIdContext context : contexts)
      names.add(name(context));
    return names;
  }

  private CreateTableStatement.Reference reference(final ReferencesContext context) {
    CreateTableStatement.Action onDelete = null;
    CreateTableStatement.Action onUpdate = null;
    for (final ReferenceOptionContext option : context.actions) {
      if (option instanceof OnDeleteOptionContext delete) {
        if (onDelete != null)
          throw Diagnostics.syntaxError(option.getStart());
        onDelete = action(delete.referenceAction());
      } else {
        if (onUpdate != null)
          throw Diagnostics.syntaxError(option.getStart());
        onUpdate = action(((OnUpdateOptionContext) option).referenceAction());
      }
    }
    return new CreateTableStatement.Reference(position(context.getStart()),
        qualifiedName(context.table, context.table.getStart()), names(context.columns),
        onDelete == null ? CreateTableStatement.Action.NO_ACTION : onDelete,
        onUpdate == null ? CreateTableStatement.Action.NO_ACTION : onUpdate,
        ForeignKey.Deferral.NOT_DEFERRABLE);
  }

  private static CreateTableStatement.Action action(final ReferenceActionContext context) {
    if (context instanceof NoActionContext)
      return CreateTableStatement.Action.NO_ACTION;
    if (context instanceof RestrictActionContext)
      return CreateTableStatement.Action.RESTRICT;
    if (context instanceof CascadeActionContext)
      return CreateTableStatement.Action.CASCADE;
    if (context instanceof SetNullActionContext setNull && !setNull.colId().isEmpty())
      throw new PostgreSQLFeatureNotSupportedException(
          "A column list after SET NULL is not supported by the postgresql language (" + position(setNull.getStart()) + ")");
    return context instanceof SetNullActionContext ? CreateTableStatement.Action.SET_NULL
        : CreateTableStatement.Action.SET_DEFAULT;
  }

  // ------------------------------------------------------------------------------------------------ CREATE INDEX

  private CreateIndexStatement createIndex(final CreateIndexStmtContext context) {
    final RelationExprContext relation = context.relationExpr();
    final List<CreateIndexStatement.Element> elements = new ArrayList<>();
    for (final IndexElementContext item : context.elements) {
      final ColumnIndexElementContext element = (ColumnIndexElementContext) item;
      final CreateIndexStatement.Order order = element.order == null ? CreateIndexStatement.Order.DEFAULT
          : element.order.getType() == PostgreSQLParser.DESC ? CreateIndexStatement.Order.DESC : CreateIndexStatement.Order.ASC;
      elements.add(new CreateIndexStatement.Element(position(element.getStart()), name(element.column),
          element.collation == null ? null : collation(element.collation), element.operatorClass == null ? null : name(element.operatorClass), order));
    }
    final List<CreateIndexStatement.Parameter> parameters = indexParameters(context);
    final List<Name> included = new ArrayList<>();
    for (final ColIdContext column : context.included)
      included.add(name(column));
    final AExprContext predicate = context.predicate;
    // the condition as it was written, which the catalog shows when it cannot write it as PostgreSQL does (fork issue #380)
    final String predicateText = predicate == null ? null : predicate.getStart().getInputStream()
        .getText(Interval.of(predicate.getStart().getStartIndex(), predicate.getStop().getStopIndex()));
    return new CreateIndexStatement(position(context.getStart()), context.UNIQUE() != null, context.CONCURRENTLY() != null,
        context.EXISTS() != null, context.name == null ? null : name(context.name),
        qualifiedName(relation.qualifiedName(), relation.getStart()), context.method == null ? null : name(context.method),
        elements, included, parameters, predicate == null ? null : expression(predicate), predicateText);
  }

  /**
   * {@code WITH} of {@code CREATE INDEX}: the options of an {@code hnsw} index, which mean something to the engine. Those of a
   * {@code btree} and a {@code gin} index are checked and dropped (fork issue #966).
   */
  private List<CreateIndexStatement.Parameter> indexParameters(final CreateIndexStmtContext context) {
    final List<CreateIndexStatement.Parameter> parameters = new ArrayList<>();
    if (context.reloptions() == null)
      return parameters;
    final String method = context.method == null ? "btree" : name(context.method).value();
    if (!"hnsw".equals(method)) {
      final StorageOptions options = StorageOptions.ofIndex(method);
      // another method is refused by the plan, whatever its options are
      if (options != null)
        check(options, context.reloptions(), false);
      return parameters;
    }
    for (final ReloptionContext option : context.reloptions().options) {
      if (option.option != null)
        throw new PostgreSQLEvaluationException("22023",
            "unrecognized parameter namespace \"" + name(option.name).value() + "\"");
      final Name name = name(option.name);
      final String value = reloptionValue(option);
      if (value == null || !value.matches("-?[0-9_]+"))
        throw new PostgreSQLEvaluationException("22023",
            "invalid value for integer option \"" + name.value() + "\": " + (value == null ? "true" : value));
      parameters.add(new CreateIndexStatement.Parameter(position(option.getStart()), name, longValue(value)));
    }
    return parameters;
  }

  private void check(final StorageOptions options, final ReloptionsContext context, final boolean reset) {
    for (final ReloptionContext option : context.options)
      options.check(option.option == null ? null : name(option.name).value(),
          name(option.option == null ? option.name : option.option).value(), reloptionValue(option), reset);
  }

  /** The value written after the name of the option, without quotes, or {@code null} when there is none. */
  private String reloptionValue(final ReloptionContext option) {
    final ReloptionValueContext value = option.reloptionValue();
    if (value == null)
      return null;
    if (value instanceof StringOptionContext string)
      return string(string.sconst());
    return value instanceof WordOptionContext word ? name(word.colLabel()).value() : value.getText();
  }

  /** The value of an integer parameter; one that no long holds is out of every range, and reads as the largest long. */
  private static long longValue(final String text) {
    try {
      return Long.parseLong(text.replace("_", ""));
    } catch (final NumberFormatException e) {
      return text.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
  }

  // ------------------------------------------------------------------------------------------------------ writes

  private WriteStatement write(final WriteStmtContext context) {
    if (context.insertStmt() != null)
      return withWrite(context.insertStmt().withClause(), insert(context.insertStmt()));
    if (context.updateStmt() != null)
      return withWrite(context.updateStmt().withClause(), update(context.updateStmt()));
    return withWrite(context.deleteStmt().withClause(), delete(context.deleteStmt()));
  }

  /** The write with the {@code WITH} in front of it, when it has one (fork issue #719). */
  private WriteStatement withWrite(final WithClauseContext with, final WriteStatement write) {
    if (with == null)
      return write;
    return new WithWriteStatement(position(with.getStart()), commonTableExpressions(with, true), with.RECURSIVE() != null, write);
  }

  private List<WithStatement.Cte> commonTableExpressions(final WithClauseContext with, final boolean topLevel) {
    final List<WithStatement.Cte> ctes = new ArrayList<>();
    for (final CommonTableExprContext cte : with.items) {
      final List<Name> columns = new ArrayList<>();
      if (cte.columns != null)
        for (final ColIdContext column : cte.columns.names)
          columns.add(name(column));
      if (cte.write != null && !topLevel)
        // as PostgreSQL: the statement runs once, so it cannot be in a query that may run for each row of another
        throw new PostgreSQLFeatureNotSupportedException("WITH clause containing a data-modifying statement must be at the top"
            + " level (" + Diagnostics.position(cte.getStart()) + ")", "Move the write to the WITH clause of the statement itself");
      final Statement query;
      if (cte.write == null)
        query = query(cte.body);
      else {
        final WriteStatement write = write(cte.write);
        if (write instanceof WithWriteStatement)
          throw Diagnostics.notSupported("A WITH clause on a write inside a WITH query", cte.write.getStart());
        query = write;
      }
      final Boolean materialized = cte.cteMaterialized() == null ? null : cte.cteMaterialized().NOT() == null;
      ctes.add(new WithStatement.Cte(name(cte.name), columns, query, materialized));
    }
    return ctes;
  }

  private InsertStatement insert(final InsertStmtContext context) {
    final InsertTargetContext target = context.target;
    final Name alias = target.alias == null ? null : name(target.alias);
    final TableReference.Table table = new TableReference.Table(position(target.getStart()),
        qualifiedName(target.qualifiedName(), target.getStart()), false, alias);

    final List<Name> columns = new ArrayList<>();
    final InsertStatement.Source source;
    InsertStatement.Overriding overriding = InsertStatement.Overriding.NONE;
    if (context.rest instanceof InsertDefaultValuesContext defaults) {
      source = new InsertStatement.DefaultValues(position(defaults.getStart()));
    } else {
      final InsertColumnsAndSourceContext rest = (InsertColumnsAndSourceContext) context.rest;
      if (rest.columns != null)
        for (final InsertColumnContext column : rest.columns.items)
          columns.add(name(column.colId()));
      source = insertSource(((InsertFromQueryContext) rest.source).selectStmt());
      if (rest.overriding != null)
        overriding = rest.overriding.getType() == PostgreSQLParser.SYSTEM ? InsertStatement.Overriding.SYSTEM_VALUE
            : InsertStatement.Overriding.USER_VALUE;
    }
    return new InsertStatement(position(context.getStart()), table, columns, overriding, source,
        onConflict(context.onConflictClause(), nameOf(table)), returning(context.returningClause()));
  }

  /**
   * The rows of an {@code INSERT} that names no {@code DEFAULT VALUES}. A {@code VALUES} list with nothing but parentheses around
   * it is the list of the {@code INSERT} itself: {@code DEFAULT} is one of its values, and a literal takes the type of its column.
   * With an {@code ORDER BY}, a {@code LIMIT}, an {@code OFFSET} or a {@code WITH} it is a query like any other, as in PostgreSQL.
   */
  private InsertStatement.Source insertSource(final SelectStmtContext context) {
    SelectStmtContext select = context;
    boolean bare = true;
    while (true) {
      bare &= select.withClause() == null && select.sortClause() == null && select.selectLimit() == null
          && select.lockingClause().isEmpty();
      if (!(select.queryExpr() instanceof PrimaryQueryContext primary))
        break;
      if (primary.queryPrimary() instanceof ParenQueryContext paren)
        select = paren.selectStmt();
      else if (primary.queryPrimary() instanceof ValuesQueryPrimaryContext values) {
        if (bare)
          return valuesSource(values.valuesQuery());
        return new InsertStatement.Query(position(context.getStart()), query(context), false);
      } else
        break;
    }
    return new InsertStatement.Query(position(context.getStart()), query(context), true);
  }

  private InsertStatement.Values valuesSource(final ValuesQueryContext context) {
    final List<List<WriteValue>> rows = new ArrayList<>();
    for (final ValuesQueryRowContext row : context.rows) {
      final List<WriteValue> items = new ArrayList<>();
      for (final WriteValueContext item : row.items)
        items.add(writeValue(item));
      // PostgreSQL checks the rows against the first one while it reads the VALUES list
      if (!rows.isEmpty() && items.size() != rows.get(0).size())
        throw Diagnostics.syntaxError("VALUES lists must all be the same length", row.getStart());
      rows.add(items);
    }
    return new InsertStatement.Values(position(context.getStart()), rows);
  }

  private InsertStatement.OnConflict onConflict(final OnConflictClauseContext context, final Name table) {
    if (context == null)
      return null;
    final List<Name> target = new ArrayList<>();
    Expression predicate = null;
    Name constraint = null;
    if (context.target instanceof ConflictConstraintContext named)
      constraint = name(named.name);
    if (context.target instanceof ConflictColumnsContext columns) {
      if (columns.predicate != null)
        predicate = expression(columns.predicate);
      for (final AExprContext item : columns.items) {
        // PostgreSQL reads an index expression here: only a plain column name is in the subset
        final Expression expression = expression(item);
        if (!(expression instanceof Expression.ColumnRef reference) || !reference.qualifier().isEmpty())
          throw Diagnostics.notSupported("An expression in the target of ON CONFLICT", item.getStart());
        target.add(reference.column());
      }
    }
    final List<UpdateStatement.Assignment> assignments = new ArrayList<>();
    Expression where = null;
    if (context.action instanceof ConflictUpdateContext update) {
      assignments.addAll(assignments(update.items, table));
      if (update.condition != null)
        where = expression(update.condition);
      if (target.isEmpty() && constraint == null)
        throw Diagnostics.syntaxError("ON CONFLICT DO UPDATE requires inference specification or constraint name", context.getStart());
    }
    return new InsertStatement.OnConflict(position(context.getStart()), target, predicate, constraint, assignments, where);
  }

  /**
   * The assignments of a SET list: {@code a = v} is one, and {@code (a, b) = (x, y)} or {@code (a, b) = ROW(x, y)} is one for each
   * column, in order (fork issue #487). Every value is read from the row as it was, as with separate assignments. A list of values
   * of another length is {@code 42601}, as in PostgreSQL; a single column needs {@code ROW}. The subquery form is refused.
   *
   * @param target the name of the table to change in the statement: its alias, or its own name
   */
  private List<UpdateStatement.Assignment> assignments(final List<SetClauseContext> items, final Name target) {
    final List<UpdateStatement.Assignment> out = new ArrayList<>();
    for (final SetClauseContext item : items) {
      if (item instanceof SetSingleContext single && !single.subscripts.isEmpty())
        assignSubscript(out, single, target);
      else if (item instanceof SetSingleContext single)
        out.add(new UpdateStatement.Assignment(position(single.getStart()), name(single.column), writeValue(single.value)));
      else if (item instanceof SetRowContext row) {
        if (row.values.size() == 1 && row.ROW() == null)
          throw new PostgreSQLFeatureNotSupportedException(
              "source for a multiple-column UPDATE item must be a sub-SELECT or ROW() expression (" + position(row.getStart()) + ")",
              "Write one value for each column, as in SET (a, b) = (1, 2), or ROW(1) for a single column");
        if (row.columns.size() != row.values.size())
          throw Diagnostics.syntaxError(row.columns.size() > row.values.size()
              ? "source for a multiple-column UPDATE item has too few columns"
              : "source for a multiple-column UPDATE item has too many columns", row.getStart());
        for (int i = 0; i < row.columns.size(); i++)
          out.add(new UpdateStatement.Assignment(position(row.getStart()), name(row.columns.get(i)), writeValue(row.values.get(i))));
      } else
        throw Diagnostics.notSupported("A multiple-column assignment", item.getStart());
    }
    return out;
  }

  /**
   * {@code j['a'][0] = v} is {@code j = "set subscript"(t.j, v, 'a', 0)}, a function that no statement can name (fork issue #852).
   * Several of them on one column make one assignment, each on the value of the one before it, as in PostgreSQL.
   */
  private void assignSubscript(final List<UpdateStatement.Assignment> out, final SetSingleContext single, final Name target) {
    final SourcePosition at = position(single.getStart());
    if (single.unsupportedIndirection() != null)
      throw Diagnostics.notSupported("A field selection or a subscript", single.unsupportedIndirection().getStart());
    final WriteValue value = writeValue(single.value);
    if (value.isDefault())
      throw Diagnostics.notSupported("DEFAULT for a member of a column", single.value.getStart());
    final Name column = name(single.column);
    Expression before = new Expression.ColumnRef(at, List.of(target), column);
    int replaced = -1;
    for (int i = 0; i < out.size(); i++)
      if (out.get(i).column().value().equals(column.value()) && !out.get(i).value().isDefault()
          && out.get(i).value().expression() instanceof Expression.FunctionCall call
          && call.name().getFirst().value().equals(ExpressionCompiler.SET_SUBSCRIPT)) {
        before = call;
        replaced = i;
      }
    final List<Expression> arguments = new ArrayList<>(List.of(before, value.expression()));
    for (final SubscriptContext subscript : single.subscripts) {
      if (subscript.COLON() != null)
        throw Diagnostics.notSupported("A slice in an assignment", subscript.getStart());
      arguments.add(expression(subscript.index));
    }
    final UpdateStatement.Assignment assignment = new UpdateStatement.Assignment(at, column, new WriteValue(value.position(),
        new Expression.FunctionCall(at, List.of(new Name(at, ExpressionCompiler.SET_SUBSCRIPT, true)), arguments, false, false)));
    if (replaced < 0)
      out.add(assignment);
    else
      out.set(replaced, assignment);
  }

  /** The name that a statement uses for the table it changes. */
  private static Name nameOf(final TableReference.Table table) {
    return table.alias() != null ? table.alias() : table.name().getLast();
  }

  private UpdateStatement update(final UpdateStmtContext context) {
    final List<UpdateStatement.Assignment> assignments = new ArrayList<>();
    assignments.addAll(assignments(context.items, nameOf(writeTarget(context.target))));
    final List<TableReference> from = new ArrayList<>();
    for (final TableRefContext table : context.fromItems)
      from.add(tableReference(table));
    final Expression where = context.writeWhereClause() == null ? null : expression(context.writeWhereClause().aExpr());
    return new UpdateStatement(position(context.getStart()), writeTarget(context.target), assignments, from, where,
        returning(context.returningClause()));
  }

  private DeleteStatement delete(final DeleteStmtContext context) {
    final Expression where = context.writeWhereClause() == null ? null : expression(context.writeWhereClause().aExpr());
    final List<TableReference> using = new ArrayList<>();
    for (final TableRefContext table : context.usingItems)
      using.add(tableReference(table));
    return new DeleteStatement(position(context.getStart()), writeTarget(context.target), using, where,
        returning(context.returningClause()));
  }

  private MergeStatement merge(final MergeStmtContext context) {
    // PostgreSQL rejects the keyword even when no CTE refers to itself. Check it before RETURNING and name resolution.
    if (context.withClause() != null && context.withClause().RECURSIVE() != null)
      throw new PostgreSQLEvaluationException("42601", "WITH RECURSIVE is not supported for MERGE statement");
    if (context.returningClause() != null)
      throw Diagnostics.notSupported("RETURNING of MERGE", context.returningClause().getStart());
    final List<MergeStatement.When> whens = new ArrayList<>();
    final Set<MergeStatement.Match> unconditional = EnumSet.noneOf(MergeStatement.Match.class);
    for (final MergeWhenContext when : context.whens) {
      final MergeStatement.Match match;
      final ParserRuleContext action;
      final AExprContext condition;
      if (when instanceof WhenMatchedContext matched) {
        match = MergeStatement.Match.MATCHED;
        action = matched.action;
        condition = matched.condition;
      } else if (when instanceof WhenNotMatchedBySourceContext bySource) {
        match = MergeStatement.Match.NOT_MATCHED_BY_SOURCE;
        action = bySource.action;
        condition = bySource.condition;
      } else {
        final WhenNotMatchedByTargetContext byTarget = (WhenNotMatchedByTargetContext) when;
        match = MergeStatement.Match.NOT_MATCHED_BY_TARGET;
        action = byTarget.action;
        condition = byTarget.condition;
      }
      // transformMergeStmt: a WHEN clause behind an unconditional one of the same kind can never run
      if (unconditional.contains(match))
        throw Diagnostics.syntaxError("unreachable WHEN clause specified after unconditional WHEN clause", when.getStart());
      if (condition == null)
        unconditional.add(match);
      final MergeStatement.Action built;
      if (action instanceof MergeUpdateContext update) {
        final List<UpdateStatement.Assignment> assignments = new ArrayList<>();
        assignments.addAll(assignments(update.items, nameOf(writeTarget(context.target))));
        built = new MergeStatement.Update(assignments);
      } else if (action instanceof MergeDeleteContext) {
        built = new MergeStatement.Delete();
      } else if (action instanceof MergeInsertValuesContext insert) {
        final List<Name> columns = new ArrayList<>();
        if (insert.columns != null)
          for (final InsertColumnContext column : insert.columns.items) {
            if (column.unsupportedIndirection() != null)
              throw Diagnostics.notSupported("A subfield or an array element in the column list of an INSERT", column.getStart());
            columns.add(name(column.colId()));
          }
        final List<WriteValue> values = new ArrayList<>();
        for (final WriteValueContext value : insert.row.items)
          values.add(writeValue(value));
        if (!columns.isEmpty() && columns.size() != values.size())
          throw Diagnostics.syntaxError(columns.size() > values.size() ? "INSERT has more target columns than expressions"
              : "INSERT has more expressions than target columns", insert.getStart());
        built = new MergeStatement.Insert(columns, values, false);
      } else if (action instanceof MergeInsertDefaultContext) {
        built = new MergeStatement.Insert(List.of(), List.of(), true);
      } else {
        built = new MergeStatement.DoNothing();
      }
      whens.add(new MergeStatement.When(position(when.getStart()), match, condition == null ? null : expression(condition), built));
    }
    return new MergeStatement(position(context.getStart()), writeTarget(context.target), tableReference(context.source),
        expression(context.condition), whens);
  }

  /** The table of an {@code UPDATE} or a {@code DELETE}: {@code relation_expr_opt_alias} of {@code gram.y}. */
  private TableReference.Table writeTarget(final UpdateTargetContext target) {
    final RelationExprContext relation = target.relationExpr();
    final Name alias = target.alias == null ? null : name(target.alias);
    return new TableReference.Table(position(target.getStart()), qualifiedName(relation.qualifiedName(), relation.getStart()),
        has(relation, PostgreSQLParser.ONLY), alias);
  }

  private WriteValue writeValue(final WriteValueContext context) {
    if (context instanceof ExpressionValueContext value)
      return new WriteValue(position(context.getStart()), expression(value.aExpr()));
    return new WriteValue(position(context.getStart()), null);
  }

  private List<SelectItem> returning(final ReturningClauseContext context) {
    final List<SelectItem> items = new ArrayList<>();
    if (context != null)
      for (final TargetElContext item : context.targetList().items)
        items.add(selectItem(item));
    return items;
  }

  private TransactionStatement transaction(final TransactionStmtContext context) {
    if (context instanceof PostgreSQLParser.SetSavepointContext set)
      return savepoint(context, TransactionStatement.Kind.SAVEPOINT, set.savepoint);
    if (context instanceof PostgreSQLParser.ReleaseSavepointContext release)
      return savepoint(context, TransactionStatement.Kind.RELEASE, release.savepoint);
    if (context instanceof PostgreSQLParser.RollbackToSavepointContext rollback)
      return savepoint(context, TransactionStatement.Kind.ROLLBACK_TO, rollback.savepoint);
    final TransactionStatement.Kind kind;
    PostgreSQLParser.TransactionModesContext modes = null;
    if (context instanceof BeginTransactionContext begin) {
      kind = TransactionStatement.Kind.BEGIN;
      modes = begin.transactionModes();
    } else if (context instanceof StartTransactionContext start) {
      kind = TransactionStatement.Kind.BEGIN;
      modes = start.transactionModes();
    } else if (context instanceof CommitTransactionContext)
      kind = TransactionStatement.Kind.COMMIT;
    else
      kind = TransactionStatement.Kind.ROLLBACK;

    // of two modes of one kind the last one stands, as over the PostgreSQL protocol
    Database.TRANSACTION_ISOLATION_LEVEL isolation = null;
    Boolean readOnly = null;
    if (modes != null)
      for (final PostgreSQLParser.TransactionModeContext mode : modes.transactionMode()) {
        if (mode instanceof PostgreSQLParser.IsolationModeContext level)
          // READ UNCOMMITTED runs as READ COMMITTED, as in PostgreSQL
          isolation = level.REPEATABLE() != null ?
              Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ :
              Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED;
        else if (mode instanceof PostgreSQLParser.AccessModeContext access)
          readOnly = access.ONLY() != null;
      }
    return new TransactionStatement(position(context.getStart()), kind, isolation, readOnly, null);
  }

  private TransactionStatement savepoint(final TransactionStmtContext context, final TransactionStatement.Kind kind,
      final PostgreSQLParser.ColIdContext name) {
    return new TransactionStatement(position(context.getStart()), kind, null, null, name(name).value());
  }

  /** {@code qualified_name} of a table: one part or schema and name; a name with three parts is a cross-database reference. */
  private List<Name> qualifiedName(final QualifiedNameContext context, final Token start) {
    final List<Name> parts = dottedNames(context);
    if (parts.size() == 3)
      throw Diagnostics.notSupported("A cross-database table name", start);
    if (parts.size() > 3)
      throw Diagnostics.syntaxError("improper qualified name (too many dotted names)", start);
    return parts;
  }

  private List<Name> dottedNames(final QualifiedNameContext context) {
    final List<Name> parts = new ArrayList<>();
    parts.add(name(context.first));
    for (final AttrNameContext part : context.rest)
      parts.add(name(part));
    return parts;
  }

  // ------------------------------------------------------------------------------------------------------ SELECT

  /**
   * A query: {@code select_no_parens} of {@code gram.y}. The {@code ORDER BY}, {@code OFFSET} and {@code LIMIT} that follow the
   * select clause belong to the whole of it: to a single {@code SELECT} (a node of its own), or to a set operation. A parenthesised
   * query that already has its own order or limit cannot get a second one, as in PostgreSQL.
   */
  private Statement query(final SelectStmtContext context) {
    // a window of the query around has no name here
    final Map<String, Expression.Window> outer = windows;
    windows = new LinkedHashMap<>();
    try {
      return queryWithItsOwnWindows(context);
    } finally {
      windows = outer;
    }
  }

  private Statement queryWithItsOwnWindows(final SelectStmtContext context) {
    if (context == null)
      throw new IllegalStateException("EXPLAIN without a SELECT should have been refused");

    // the ORDER BY of a SELECT may name a window of its WINDOW clause, which the select list below builds again for itself
    final List<SortItem> orderBy = new ArrayList<>();
    final Map<String, Expression.Window> outerWindows = windows;
    if (context.queryExpr() instanceof PrimaryQueryContext primary && primary.queryPrimary() instanceof SimpleQueryContext simple
        && simple.simpleSelect().windowClause() != null)
      windows = windowMap(simple.simpleSelect().windowClause());
    try {
      if (context.sortClause() != null)
        for (final SortByContext item : context.sortClause().items)
          orderBy.add(sortItem((SortKeyContext) item));
    } finally {
      windows = outerWindows;
    }

    Expression limit = null;
    Expression offset = null;
    final SelectLimitContext selectLimit = context.selectLimit();
    if (selectLimit != null) {
      final LimitClauseContext limitClause = selectLimit.limitClause();
      if (limitClause != null) {
        if (limitClause.FETCH() != null)
          // FETCH FIRST n ROWS ONLY is LIMIT n, and one row when no count is written
          limit = limitClause.fetchFirstValue() == null
              ? new Expression.IntegerLiteral(position(limitClause.getStart()), BigInteger.ONE)
              : fetchFirstValue(limitClause.fetchFirstValue());
        else if (limitClause.aExpr() != null)
          limit = expression(limitClause.aExpr());
      }
      final OffsetClauseContext offsetClause = selectLimit.offsetClause();
      if (offsetClause != null) {
        if (offsetClause.aExpr() != null)
          offset = expression(offsetClause.aExpr());
        else
          offset = fetchFirstValue(offsetClause.fetchFirstValue());
      }
    }

    final Statement body = withOrderAndLimit(queryExpression(context.queryExpr()), orderBy, limit, offset, context.getStart());
    final WithClauseContext with = context.withClause();
    if (!context.lockingClause().isEmpty()) {
      final SourcePosition start = position(context.lockingClause(0).getStart());
      if (with != null || !(body instanceof SelectStatement select))
        throw lockingClauseHere(start);
      final List<LockingSelectStatement.Clause> clauses = new ArrayList<>();
      for (final LockingClauseContext clause : context.lockingClause()) {
        final LockStrengthContext strength = clause.lockStrength();
        final RowMode mode = strength.UPDATE() != null ? strength.NO() != null ? RowMode.NO_KEY_UPDATE : RowMode.UPDATE
            : strength.KEY() != null ? RowMode.KEY_SHARE : RowMode.SHARE;
        final RowWait held = clause.NOWAIT() != null ? RowWait.NOWAIT : clause.LOCKED() != null ? RowWait.SKIP_LOCKED : RowWait.WAIT;
        final List<Name> tables = new ArrayList<>();
        for (final QualifiedNameContext table : clause.tables) {
          final List<Name> name = dottedNames(table);
          if (name.size() > 1)
            throw Diagnostics.syntaxError(mode.clause() + " must specify unqualified relation names", table.getStart());
          tables.add(name.get(0));
        }
        clauses.add(new LockingSelectStatement.Clause(mode, held, tables));
      }
      locking.add(new LockingSelectStatement(start, select, clauses));
      return locking.getLast();
    }
    if (with == null)
      return body;
    return new WithStatement(position(with.getStart()), commonTableExpressions(with, atTheTopLevel(context)), body,
        with.RECURSIVE() != null);
  }

  /** A query that is the statement itself, or the query of its {@code EXPLAIN}: not a subquery, nor a part of a {@code WITH}. */
  private static boolean atTheTopLevel(final SelectStmtContext context) {
    return context.getParent() instanceof SelectCommandContext || context.getParent() instanceof ExplainStmtContext;
  }

  private Statement queryExpression(final QueryExprContext context) {
    if (context instanceof PrimaryQueryContext primary)
      return queryPrimary(primary.queryPrimary());
    if (context instanceof IntersectQueryContext intersect)
      return new SetOperationStatement(position(intersect.getStart()), SetOperationStatement.Kind.INTERSECT,
          intersect.setQuantifier() != null && has(intersect.setQuantifier(), PostgreSQLParser.ALL), queryExpression(intersect.l),
          queryExpression(intersect.r), List.of(), null, null);
    final UnionQueryContext union = (UnionQueryContext) context;
    return new SetOperationStatement(position(union.getStart()),
        union.op.getType() == PostgreSQLParser.UNION ? SetOperationStatement.Kind.UNION : SetOperationStatement.Kind.EXCEPT,
        union.setQuantifier() != null && has(union.setQuantifier(), PostgreSQLParser.ALL), queryExpression(union.l),
        queryExpression(union.r), List.of(), null, null);
  }

  private Statement queryPrimary(final QueryPrimaryContext context) {
    if (context instanceof SimpleQueryContext simple)
      return simpleSelect(simple.simpleSelect());
    if (context instanceof ParenQueryContext paren)
      return query(paren.selectStmt());
    if (context instanceof ValuesQueryPrimaryContext values)
      return valuesQuery(values.valuesQuery());
    throw new IllegalStateException("A query the parser did not refuse has no tree: " + context.getText());
  }

  /** The most rows of a {@code VALUES} query: each row is a branch of the {@code UNION ALL} that stands for the list. */
  private static final int MAX_VALUES_ROWS = 500;

  /**
   * {@code VALUES (a, b), (c, d)} is the query {@code SELECT a AS column1, b AS column2 UNION ALL SELECT c, d}: PostgreSQL types
   * each column of a {@code VALUES} list with the rules of {@code UNION} (an unknown literal is text unless the rows unify), and
   * names the columns {@code column1}, {@code column2}. The planner needs no node of its own for it.
   */
  private Statement valuesQuery(final ValuesQueryContext context) {
    if (context.rows.size() > MAX_VALUES_ROWS)
      throw Diagnostics.notSupported("A VALUES list of more than " + MAX_VALUES_ROWS + " rows", context.getStart());
    Statement result = null;
    int width = -1;
    for (final ValuesQueryRowContext row : context.rows) {
      if (width >= 0 && row.items.size() != width)
        throw Diagnostics.syntaxError("VALUES lists must all be the same length", row.getStart());
      final List<SelectItem> items = new ArrayList<>();
      for (final WriteValueContext item : row.items) {
        final WriteValue value = writeValue(item);
        if (value.isDefault())
          throw Diagnostics.syntaxError("DEFAULT is not allowed in this context", item.getStart());
        // PostgreSQL refuses a function that returns rows in a VALUES list (0A000); the select list this stands for would read it
        if (returnsRows(value.expression()))
          throw Diagnostics.notSupported("A function that returns a set of rows in VALUES, as PostgreSQL's 0A000 \"set-returning"
              + " functions are not allowed in VALUES\" (write it in FROM)", item.getStart());
        final SourcePosition position = position(item.getStart());
        items.add(new SelectItem.Projection(position, value.expression(),
            width < 0 ? new Name(position, "column" + (items.size() + 1), true) : null));
      }
      width = items.size();
      final SelectStatement select = new SelectStatement(position(row.getStart()), false, List.of(), items, List.of(), null,
          List.of(), null, List.of(), null, null);
      result = result == null ? select
          : new SetOperationStatement(position(row.getStart()), SetOperationStatement.Kind.UNION, true, result, select, List.of(), null,
              null);
    }
    return result;
  }

  /** Whether a function that returns a set of rows is called anywhere in the expression. */
  private static boolean returnsRows(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && TableFunction.isSetReturning(call))
      return true;
    return ExpressionCompiler.children(expression).stream().anyMatch(AstBuilder::returnsRows);
  }

  /** The order, the offset and the limit of a select clause, which must not have its own. */
  private static Statement withOrderAndLimit(final Statement body, final List<SortItem> orderBy, final Expression limit,
      final Expression offset, final Token start) {
    if (orderBy.isEmpty() && limit == null && offset == null)
      return body;
    return switch (body) {
      case SelectStatement select -> {
        checkNotYetGiven(!select.orderBy().isEmpty() && !orderBy.isEmpty(), select.limit() != null && limit != null,
            select.offset() != null && offset != null, start);
        yield new SelectStatement(select.position(), select.distinct(), select.distinctOn(), select.items(), select.from(),
            select.where(), select.groupBy(), select.having(), orderBy.isEmpty() ? select.orderBy() : orderBy,
            limit == null ? select.limit() : limit, offset == null ? select.offset() : offset, select.windows());
      }
      case SetOperationStatement set -> {
        checkNotYetGiven(!set.orderBy().isEmpty() && !orderBy.isEmpty(), set.limit() != null && limit != null,
            set.offset() != null && offset != null, start);
        yield new SetOperationStatement(set.position(), set.kind(), set.all(), set.left(), set.right(),
            orderBy.isEmpty() ? set.orderBy() : orderBy, limit == null ? set.limit() : limit,
            offset == null ? set.offset() : offset);
      }
      case WithStatement with -> new WithStatement(with.position(), with.ctes(),
          withOrderAndLimit(with.body(), orderBy, limit, offset, start), with.recursive());
      case LockingSelectStatement query -> throw lockingClauseHere(query.position());
      default -> throw new IllegalStateException("Not a query: " + body);
    };
  }

  private static void checkNotYetGiven(final boolean order, final boolean limit, final boolean offset, final Token start) {
    if (order)
      throw Diagnostics.syntaxError("multiple ORDER BY clauses not allowed", start);
    if (limit)
      throw Diagnostics.syntaxError("multiple LIMIT clauses not allowed", start);
    if (offset)
      throw Diagnostics.syntaxError("multiple OFFSET clauses not allowed", start);
  }

  /**
   * The windows of the {@code WINDOW} clause of the query being built, by lower case name, in the order they are written.
   * {@code null} in the clauses where no window function may be, which PostgreSQL says before it looks for the name.
   */
  private Map<String, Expression.Window> windows = new LinkedHashMap<>();

  /**
   * {@code window_specification}: a window that starts from a named one takes its {@code PARTITION BY}, its {@code ORDER BY}
   * when it has none of its own, and its frame when it has none, as {@code transformWindowDefinitions} of PostgreSQL does.
   */
  private Map<String, Expression.Window> windowMap(final WindowClauseContext clause) {
    final Map<String, Expression.Window> out = new LinkedHashMap<>();
    if (clause == null)
      return out;
    final Map<String, Expression.Window> outer = windows;
    windows = out;
    try {
      for (final WindowDefinitionContext definition : clause.defs) {
        final String name = definition.name.getText().toLowerCase(Locale.ROOT);
        if (out.containsKey(name))
          throw new PostgreSQLEvaluationException("42P20", "window \"" + name + "\" is already defined");
        final Expression.Window window = windowSpec(definition.windowSpec());
        final String identity = window.identity();
        // PostgreSQL keeps each name a window of its own, equal to another or not: an OVER (...) joins the first one
        final boolean repeated = out.values().stream().anyMatch(other -> other.identity().equals(identity));
        out.put(name, repeated ? new Expression.Window(window.position(), window.partitionBy(), window.orderBy(), window.frame(),
            "#" + name + " " + identity) : window);
      }
    } finally {
      windows = outer;
    }
    return out;
  }

  private Expression.Window windowSpec(final WindowSpecContext context) {
    final SourcePosition at = position(context.getStart());
    List<Expression> partition = new ArrayList<>();
    for (final AExprContext item : context.partition)
      partition.add(expression(item));
    List<SortItem> order = new ArrayList<>();
    if (context.sortClause() != null)
      for (final SortByContext item : context.sortClause().items)
        order.add(sortItem((SortKeyContext) item));
    Expression.Frame frame = context.frameClause() == null ? null : frame(context.frameClause());
    // as PostgreSQL, which compares windows as they are written: the name copied, the clauses, and BETWEEN
    final String copied = context.existing == null ? "" : context.existing.getText().toLowerCase(Locale.ROOT);
    final String identity = copied + "|" + AstPrinter.printWindow(new Expression.Window(at, partition, order, frame))
        + (context.frameClause() != null && context.frameClause().endBound != null ? "|BETWEEN" : "");
    if (context.existing != null && windows != null) {
      final String name = copied;
      final Expression.Window base = windows.get(name);
      if (base == null)
        throw new PostgreSQLEvaluationException("42704", "window \"" + name + "\" does not exist");
      if (!partition.isEmpty())
        throw new PostgreSQLEvaluationException("42P20", "cannot override PARTITION BY clause of window \"" + name + "\"");
      if (!order.isEmpty() && !base.orderBy().isEmpty())
        throw new PostgreSQLEvaluationException("42P20", "cannot override ORDER BY clause of window \"" + name + "\"");
      if (base.frame() != null)
        throw new PostgreSQLEvaluationException("42P20", "cannot copy window \"" + name + "\" because it has a frame clause");
      partition = base.partitionBy();
      if (order.isEmpty())
        order = base.orderBy();
    }
    return new Expression.Window(at, partition, order, frame, identity);
  }

  private Expression.Frame frame(final FrameClauseContext context) {
    final Expression.Mode mode = switch (context.frameKind.getType()) {
      case PostgreSQLParser.ROWS -> Expression.Mode.ROWS;
      case PostgreSQLParser.RANGE -> Expression.Mode.RANGE;
      default -> Expression.Mode.GROUPS;
    };
    final Expression.Bound start = bound(context.startBound);
    final Expression.Bound end = context.endBound == null ? new Expression.Bound(Expression.BoundKind.CURRENT_ROW, null)
        : bound(context.endBound);
    Expression.Exclusion exclusion = Expression.Exclusion.NO_OTHERS;
    if (context.EXCLUDE() != null)
      exclusion = has(context, PostgreSQLParser.CURRENT) ? Expression.Exclusion.CURRENT_ROW
          : has(context, PostgreSQLParser.GROUP) ? Expression.Exclusion.GROUP
          : has(context, PostgreSQLParser.TIES) ? Expression.Exclusion.TIES : Expression.Exclusion.NO_OTHERS;
    return new Expression.Frame(mode, start, end, exclusion);
  }

  private Expression.Bound bound(final FrameBoundContext context) {
    if (context.UNBOUNDED() != null)
      return new Expression.Bound(context.PRECEDING() != null ? Expression.BoundKind.UNBOUNDED_PRECEDING
          : Expression.BoundKind.UNBOUNDED_FOLLOWING, null);
    if (context.aExpr() == null)
      return new Expression.Bound(Expression.BoundKind.CURRENT_ROW, null);
    return new Expression.Bound(context.PRECEDING() != null ? Expression.BoundKind.PRECEDING : Expression.BoundKind.FOLLOWING,
        expression(context.aExpr()));
  }

  /** One {@code SELECT} without its {@code ORDER BY}, {@code OFFSET} and {@code LIMIT}: {@code simple_select} of {@code gram.y}. */
  private SelectStatement simpleSelect(final SimpleSelectContext context) {
    final Token start = context.getStart();
    if (context.intoClause() != null) {
      if (!atTopOfStatement(context))
        throw Diagnostics.syntaxError("SELECT ... INTO is only allowed at the top of a statement", context.intoClause().getStart());
      into = qualifiedName(context.intoClause().into, context.intoClause().into.getStart());
    }
    final SelectQuantifierContext quantifier = context.selectQuantifier();
    final boolean quantified = quantifier != null && has(quantifier, PostgreSQLParser.DISTINCT);

    // an empty select list is read where nobody reads a value: in the query of an EXISTS, as in EXISTS (SELECT FROM t)
    if (context.targetList() == null && (quantified || !directlyInExists(context)))
      throw Diagnostics.notSupported("A select list with no item", start);

    // the windows of the WINDOW clause, which the select list, DISTINCT ON, and ORDER BY of this query may name (a query inside has its own)
    final Map<String, Expression.Window> outerWindows = windows;
    windows = windowMap(context.windowClause());
    final List<Expression.Window> clause = List.copyOf(windows.values());
    final List<SelectItem> items = new ArrayList<>();
    final List<Expression> distinctOn = new ArrayList<>();
    try {
      if (quantifier != null)
        for (final AExprContext key : quantifier.distinctOn)
          distinctOn.add(expression(key));
      if (context.targetList() != null)
        for (final TargetElContext item : context.targetList().items)
          items.add(selectItem(item));
    } finally {
      windows = outerWindows;
    }
    // SELECT DISTINCT ON (...) is not SELECT DISTINCT: it compares only its keys
    final boolean distinct = quantified && distinctOn.isEmpty();

    final List<TableReference> from = new ArrayList<>();
    final Expression where;
    final List<Expression> groupBy = new ArrayList<>();
    final Expression having;
    windows = null;
    try {
      if (context.fromClause() != null)
        for (final TableRefContext table : context.fromClause().items)
          from.add(tableReference(table));

      where = context.whereClause() == null ? null : expression(context.whereClause().aExpr());

      if (context.groupClause() != null)
        for (final GroupByItemContext item : context.groupClause().items)
          groupBy.add(groupItem(item, false));

      having = context.havingClause() == null ? null : expression(context.havingClause().aExpr());
    } finally {
      windows = outerWindows;
    }

    return new SelectStatement(position(start), distinct, distinctOn, items, from, where, groupBy, having, List.of(), null, null, clause);
  }

  /** Whether the {@code SELECT} is the first of the query of the statement itself: no subquery, no CTE, no write around it. */
  private static boolean atTopOfStatement(final SimpleSelectContext context) {
    ParseTree node = context.getParent();
    while (node != null && !(node instanceof SelectCommandContext)) {
      if (!(node instanceof SimpleQueryContext || node instanceof PrimaryQueryContext || node instanceof UnionQueryContext
          || node instanceof IntersectQueryContext || node instanceof SelectStmtContext))
        return false;
      node = node.getParent();
    }
    return node != null;
  }

  /** Whether a {@code SELECT} is the query of an {@code EXISTS} itself, whatever its {@code WITH}, order and limit. */
  private static boolean directlyInExists(final SimpleSelectContext context) {
    return context.getParent() instanceof SimpleQueryContext query && query.getParent() instanceof PrimaryQueryContext primary
        && primary.getParent() instanceof SelectStmtContext statement && statement.getParent() instanceof ExistsExprContext;
  }

  private SelectItem selectItem(final TargetElContext context) {
    if (context instanceof TargetStarContext)
      return new SelectItem.Star(position(context.getStart()), List.of());
    if (context instanceof TargetQualifiedStarContext star) {
      final QualifiedStarContext qualified = star.qualifiedStar();
      final List<Name> qualifier = new ArrayList<>();
      qualifier.add(name(qualified.first));
      for (final ColLabelContext part : qualified.rest)
        qualifier.add(name(part));
      if (qualifier.size() > 2)
        throw Diagnostics.notSupported("A cross-database reference", qualified.getStart());
      return new SelectItem.Star(position(context.getStart()), qualifier);
    }
    final TargetExpressionContext expression = (TargetExpressionContext) context;
    Name alias = null;
    if (expression.colLabel() != null)
      alias = name(expression.colLabel());
    else if (expression.bareColLabel() != null)
      alias = name(expression.bareColLabel());
    return new SelectItem.Projection(position(context.getStart()), expression(expression.aExpr()), alias);
  }

  private SortItem sortItem(final SortKeyContext context) {
    final SortItem.Direction direction = context.dir == null ? SortItem.Direction.DEFAULT
        : context.dir.getType() == PostgreSQLParser.ASC ? SortItem.Direction.ASC : SortItem.Direction.DESC;
    SortItem.Nulls nulls = SortItem.Nulls.DEFAULT;
    if (context.nullsOrder() != null)
      nulls = has(context.nullsOrder(), PostgreSQLParser.FIRST) ? SortItem.Nulls.FIRST : SortItem.Nulls.LAST;
    return new SortItem(position(context.getStart()), expression(context.aExpr()), direction, nulls);
  }

  /** The offset of {@code OFFSET n ROWS}: a {@code c_expr} or a signed number. */
  private Expression fetchFirstValue(final FetchFirstValueContext context) {
    if (context.cExpr() != null)
      return primary(context.cExpr());
    final Token sign = context.getStart();
    final Token number = context.getStop();
    final boolean negative = sign.getType() == PostgreSQLParser.MINUS;
    return number.getType() == PostgreSQLParser.ICONST ? integer(number, negative) : decimal(number, negative);
  }

  // ------------------------------------------------------------------------------------------------------ FROM

  private TableReference tableReference(final TableRefContext context) {
    if (context instanceof TableNameRefContext table) {
      final RelationExprContext relation = table.relationExpr();
      final List<Name> parts = qualifiedName(relation.qualifiedName(), relation.getStart());
      final Name alias = table.aliasClause() == null ? null : name(table.aliasClause().alias);
      return new TableReference.Table(position(context.getStart()), parts, has(relation, PostgreSQLParser.ONLY), alias);
    }
    if (context instanceof CrossJoinRefContext cross) {
      // a CROSS JOIN is an INNER join whose condition is true, as PostgreSQL plans it and as a comma list is planned here
      final TableReference left = tableReference(cross.tableRef(0));
      final TableReference right = tableReference(cross.tableRef(1));
      return new TableReference.Join(position(context.getStart()), left, TableReference.JoinType.INNER, right,
          new Expression.BooleanLiteral(position(cross.CROSS().getSymbol()), true));
    }
    if (context instanceof JoinRefContext join) {
      final TableReference left = tableReference(join.tableRef(0));
      final TableReference right = tableReference(join.tableRef(1));
      final TableReference.JoinType type = join.joinKind() == null ? TableReference.JoinType.INNER
          : has(join.joinKind(), PostgreSQLParser.LEFT) ? TableReference.JoinType.LEFT
          : has(join.joinKind(), PostgreSQLParser.RIGHT) ? TableReference.JoinType.RIGHT
          : has(join.joinKind(), PostgreSQLParser.FULL) ? TableReference.JoinType.FULL : TableReference.JoinType.INNER;
      final JoinQualContext qualification = join.joinQual();
      if (qualification.aExpr() != null)
        return new TableReference.Join(position(context.getStart()), left, type, right, expression(qualification.aExpr()));
      final List<Name> using = new ArrayList<>();
      for (final ColIdContext column : qualification.names)
        using.add(name(column));
      return new TableReference.Join(position(context.getStart()), left, type, right, null, using);
    }
    if (context instanceof NaturalJoinRefContext natural) {
      final TableReference left = tableReference(natural.tableRef(0));
      final TableReference right = tableReference(natural.tableRef(1));
      final NaturalJoinKindContext kind = natural.naturalJoinKind();
      final TableReference.JoinType type = has(kind, PostgreSQLParser.LEFT) ? TableReference.JoinType.LEFT
          : has(kind, PostgreSQLParser.RIGHT) ? TableReference.JoinType.RIGHT
          : has(kind, PostgreSQLParser.FULL) ? TableReference.JoinType.FULL : TableReference.JoinType.INNER;
      // the columns that the two sides have in common are known when the tables are, in the planner (fork issue #498)
      return new TableReference.Join(position(context.getStart()), left, type, right,
          new Expression.BooleanLiteral(position(context.getStart()), true), List.of(), true);
    }
    if (context instanceof DerivedRefContext derived) {
      final DerivedAliasContext alias = derived.derivedAlias();
      final List<Name> columns = new ArrayList<>();
      if (alias != null && alias.columns != null)
        for (final ColIdContext column : alias.columns.names)
          columns.add(name(column));
      return new TableReference.Subquery(position(context.getStart()), query(derived.selectStmt()),
          alias == null ? null : name(alias.alias), columns, derived.LATERAL() != null);
    }
    if (context instanceof FunctionRefContext function) {
      final DerivedAliasContext alias = function.functionAlias() == null ? null : function.functionAlias().derivedAlias();
      final List<Name> columns = new ArrayList<>();
      if (alias != null && alias.columns != null)
        for (final ColIdContext column : alias.columns.names)
          columns.add(name(column));
      return new TableReference.Function(position(context.getStart()),
          (Expression.FunctionCall) functionCall(function.funcApplication(), null),
          alias == null ? null : name(alias.alias), columns, function.ORDINALITY() != null);
    }
    if (context instanceof ParenRefContext paren) {
      final TableReference inner = tableReference(paren.tableRef());
      // PostgreSQL has parentheses around a join only, not around a table
      if (!(inner instanceof TableReference.Join))
        throw Diagnostics.syntaxError(paren.getStop());
      return inner;
    }
    throw new IllegalStateException("A table reference the parser did not refuse has no tree: " + context.getText());
  }

  // ------------------------------------------------------------------------------------------------------ expressions

  private Expression expression(final AExprContext context) {
    if (context instanceof PrimaryExprContext e)
      return primary(e.cExpr());
    if (context instanceof TypecastExprContext e)
      return new Expression.Cast(position(e.getStart()), expression(e.aExpr()), typeName(e.typename()));
    if (context instanceof UnaryExprContext e)
      return unary(e.op, expression(e.aExpr()));
    if (context instanceof BitNotExprContext e)
      return new Expression.UnaryOp(position(e.getStart()), Expression.UnaryOperator.BIT_NOT, expression(e.aExpr()));
    if (context instanceof CollateExprContext e) {
      final Expression operand = expression(e.aExpr());
      return new Expression.UnaryOp(position(e.COLLATE().getSymbol()), collation(e.qualifiedName()), operand);
    }
    if (context instanceof PowerExprContext e)
      return binary(BinaryOperator.POWER, e.CARET().getSymbol(), expression(e.l), expression(e.r));
    if (context instanceof MultiplicativeExprContext e)
      return binary(arithmetic(e.op), e.op, expression(e.l), expression(e.r));
    if (context instanceof AdditiveExprContext e)
      return binary(arithmetic(e.op), e.op, expression(e.l), expression(e.r));
    if (context instanceof OperatorExprContext e) {
      final QualifiedOperatorContext qualified = e.opr.qualifiedOperator();
      if (qualified == null)
        return operatorCall(position(e.getStart()), e.opr.getStart(), expression(e.l), expression(e.r));
      requireCatalogOperator(e.opr.colId());
      final Token token = qualified.getStart();
      if (isComparison(token))
        return comparisonExpression(token, e.l, e.r);
      if (token.getType() == PostgreSQLParser.CARET)
        return binary(BinaryOperator.POWER, token, expression(e.l), expression(e.r));
      return isArithmetic(token) ? binary(arithmetic(token), token, expression(e.l), expression(e.r))
          : operatorCall(position(e.getStart()), token, expression(e.l), expression(e.r));
    }
    if (context instanceof OperatorQuantifiedExprContext e)
      return likeQuantified(e);
    if (context instanceof SchemaQuantifiedArrayExprContext e) {
      requireCatalogOperator(e.colId());
      return new Expression.Quantified(position(e.op), comparison(e.op), expression(e.l), expression(e.r),
          e.quantifier.getType() == PostgreSQLParser.ALL);
    }
    if (context instanceof SchemaQuantifiedSubqueryExprContext e) {
      requireCatalogOperator(e.colId());
      return quantifiedSubquery(position(e.getStart()), expression(e.l), comparison(e.op),
          e.quantifier.getType() == PostgreSQLParser.ALL, e.selectStmt());
    }
    if (context instanceof InListExprContext e) {
      final ImplicitRowExprContext row = row(e.aExpr());
      if (row != null) {
        if (e.exprList().items.size() > MAX_VALUES_ROWS)
          throw Diagnostics.notSupported("A list of more than " + MAX_VALUES_ROWS + " rows after IN", e.getStart());
        final List<List<Expression>> rows = new ArrayList<>();
        for (final AExprContext value : e.exprList().items) {
          final ImplicitRowExprContext other = row(value);
          if (other == null)
            throw Diagnostics.notSupported("A row constructor", row.getStart());
          rows.add(expressions(other.items));
        }
        return RowComparisons.in(position(e.getStart()), expressions(row.items), rows, has(e, PostgreSQLParser.NOT), e.getStart());
      }
      final List<Expression> values = new ArrayList<>();
      for (final AExprContext value : e.exprList().items)
        values.add(expression(value));
      return new Expression.InList(position(e.getStart()), expression(e.aExpr()), values, has(e, PostgreSQLParser.NOT));
    }
    if (context instanceof InSubqueryExprContext e) {
      if (row(e.aExpr()) != null)
        throw new PostgreSQLFeatureNotSupportedException("A row on the left of IN (SELECT ...) is not supported by the postgresql"
            + " language (" + Diagnostics.position(e.getStart()) + ")",
            "Write EXISTS (SELECT 1 FROM (SELECT ...) AS s WHERE s.a = x AND s.b = y) with the columns of the row, or join the"
                + " subquery on them (a NOT IN needs NOT EXISTS, and a NULL in a column then counts as no match)");
      return new Expression.InSubquery(position(e.getStart()), expression(e.aExpr()), query(e.selectStmt()),
          has(e, PostgreSQLParser.NOT));
    }
    if (context instanceof BetweenExprContext e)
      return new Expression.Between(position(e.getStart()), expression(e.aExpr(0)), bExpression(e.low), expression(e.high),
          has(e, PostgreSQLParser.NOT));
    if (context instanceof LikeQuantifiedExprContext e)
      return new Expression.Like(position(e.getStart()), expression(e.aExpr(0)), expression(e.pattern), null,
          has(e, PostgreSQLParser.NOT), e.op.getType() == PostgreSQLParser.ILIKE, true, e.quant.getType() == PostgreSQLParser.ALL);
    if (context instanceof LikeEscapeExprContext e)
      return new Expression.Like(position(e.getStart()), expression(e.aExpr(0)), bExpression(e.pattern), expression(e.escape),
          has(e, PostgreSQLParser.NOT), e.op.getType() == PostgreSQLParser.ILIKE);
    if (context instanceof LikeExprContext e)
      return new Expression.Like(position(e.getStart()), expression(e.aExpr(0)), expression(e.pattern), null,
          has(e, PostgreSQLParser.NOT), e.op.getType() == PostgreSQLParser.ILIKE);
    if (context instanceof SimilarEscapeExprContext e)
      return similar(e, e.SIMILAR().getSymbol(), expression(e.aExpr(0)), List.of(bExpression(e.pattern), expression(e.escape)));
    if (context instanceof SimilarExprContext e)
      return similar(e, e.SIMILAR().getSymbol(), expression(e.aExpr(0)), List.of(expression(e.pattern)));
    if (context instanceof QuantifiedArrayExprContext e)
      return new Expression.Quantified(position(e.op), comparison(e.op), expression(e.l), expression(e.r),
          e.quantifier.getType() == PostgreSQLParser.ALL);
    if (context instanceof QuantifiedSubqueryExprContext e)
      return quantifiedSubquery(position(e.getStart()), expression(e.l), comparison(e.op),
          e.quantifier.getType() == PostgreSQLParser.ALL, e.selectStmt());
    if (context instanceof ComparisonExprContext e) {
      // the comparison operators do not associate: a < b < c is a syntax error in PostgreSQL
      if (e.l instanceof ComparisonExprContext)
        throw Diagnostics.syntaxError(e.op);
      return comparisonExpression(e.op, e.l, e.r);
    }
    if (context instanceof AtTimeZoneExprContext e) {
      // x AT TIME ZONE z is the call timezone(z, x), as PostgreSQL's grammar makes it (fork issue #480)
      final SourcePosition at = position(e.getStart());
      return new Expression.FunctionCall(at, List.of(new Name(at, "timezone", false)), List.of(expression(e.r), expression(e.l)),
          false, false);
    }
    if (context instanceof OverlapsExprContext e) {
      // (a, b) OVERLAPS (c, d) is the call overlaps(a, b, c, d), as PostgreSQL's grammar makes it (fork issue #499)
      final ImplicitRowExprContext left = row(e.l);
      final ImplicitRowExprContext right = row(e.r);
      if (left == null || left.items.size() != 2)
        throw Diagnostics.syntaxError("wrong number of parameters on left side of OVERLAPS expression", e.OVERLAPS().getSymbol());
      if (right == null || right.items.size() != 2)
        throw Diagnostics.syntaxError("wrong number of parameters on right side of OVERLAPS expression", e.OVERLAPS().getSymbol());
      final SourcePosition at = position(e.OVERLAPS().getSymbol());
      final List<Expression> arguments = new ArrayList<>(expressions(left.items));
      arguments.addAll(expressions(right.items));
      return new Expression.FunctionCall(at, List.of(new Name(at, "overlaps", false)), arguments, false, false);
    }
    if (context instanceof IsDistinctExprContext e)
      return new Expression.BinaryOp(position(e.getStart()),
          has(e, PostgreSQLParser.NOT) ? Expression.BinaryOperator.IS_NOT_DISTINCT_FROM : Expression.BinaryOperator.IS_DISTINCT_FROM,
          expression(e.l), expression(e.r));
    if (context instanceof IsNullExprContext e)
      return new Expression.IsNull(position(e.getStart()), expression(e.aExpr()), has(e, PostgreSQLParser.NOT));
    if (context instanceof BooleanTestExprContext e)
      return new Expression.BooleanTest(position(e.getStart()), expression(e.aExpr()),
          e.truth.getType() == PostgreSQLParser.UNKNOWN ? null : e.truth.getType() == PostgreSQLParser.TRUE,
          has(e, PostgreSQLParser.NOT));
    if (context instanceof IsNullPostfixExprContext e)
      return new Expression.IsNull(position(e.getStart()), expression(e.aExpr()), e.op.getType() == PostgreSQLParser.NOTNULL);
    if (context instanceof NotExprContext e)
      return new Expression.UnaryOp(position(e.NOT().getSymbol()), UnaryOperator.NOT, expression(e.aExpr()));
    if (context instanceof AndExprContext e)
      return binary(BinaryOperator.AND, e.AND().getSymbol(), expression(e.l), expression(e.r));
    if (context instanceof OrExprContext e)
      return binary(BinaryOperator.OR, e.OR().getSymbol(), expression(e.l), expression(e.r));
    throw new IllegalStateException("An expression the parser did not refuse has no tree: " + context.getText());
  }

  /**
   * An item of {@code GROUP BY}: an expression, or {@code ROLLUP}, {@code CUBE}, {@code GROUPING SETS} and {@code ()} as a call of
   * the function of that name, which no query can write (the planner reads them; a composite element {@code (a, b)} is the call
   * {@code $row(a, b)}). Fork issue #485.
   */
  private Expression groupItem(final GroupByItemContext item, final boolean inSets) {
    final SourcePosition at = position(item.getStart());
    if (item instanceof RollupGroupItemContext rollup)
      return groupingCall(at, "$rollup", groupElements(rollup.elements));
    if (item instanceof CubeGroupItemContext cube)
      return groupingCall(at, "$cube", groupElements(cube.elements));
    if (item instanceof GroupingSetsGroupItemContext sets) {
      final List<Expression> each = new ArrayList<>();
      for (final GroupByItemContext set : sets.sets)
        each.add(groupItem(set, true));
      return groupingCall(at, "$sets", each);
    }
    if (item instanceof EmptyGroupItemContext)
      return inSets ? groupingCall(at, "$row", List.of()) : groupingCall(at, "$sets", List.of(groupingCall(at, "$row", List.of())));
    final AExprContext plain = ((PlainGroupItemContext) item).aExpr();
    return inSets ? groupElement(plain) : expression(plain);
  }

  private List<Expression> groupElements(final List<AExprContext> contexts) {
    final List<Expression> out = new ArrayList<>();
    for (final AExprContext context : contexts)
      out.add(groupElement(context));
    return out;
  }

  /** One element of {@code ROLLUP}, {@code CUBE} or {@code GROUPING SETS}: an expression, or a composite {@code (a, b)}. */
  private Expression groupElement(final AExprContext context) {
    final ImplicitRowExprContext row = row(context);
    return row == null ? expression(context) : groupingCall(position(row.getStart()), "$row", expressions(row.items));
  }

  private static Expression groupingCall(final SourcePosition at, final String name, final List<Expression> args) {
    return new Expression.FunctionCall(at, List.of(new Name(at, name, false)), args, false, false);
  }

  /** The row {@code (a, b)} that an operand is, in parentheses of its own or not, or {@code null}. */
  private static ImplicitRowExprContext row(final AExprContext context) {
    if (!(context instanceof PrimaryExprContext primary))
      return null;
    CExprContext inner = primary.cExpr();
    while (inner instanceof ParenExprContext paren && paren.aExpr() instanceof PrimaryExprContext next)
      inner = next.cExpr();
    return inner instanceof ImplicitRowExprContext row ? row : null;
  }

  private List<Expression> expressions(final List<AExprContext> contexts) {
    final List<Expression> out = new ArrayList<>(contexts.size());
    for (final AExprContext context : contexts)
      out.add(expression(context));
    return out;
  }

  /** {@code b_expr}: the operands of BETWEEN and POSITION. */
  private Expression bExpression(final BExprContext context) {
    if (context instanceof BPrimaryExprContext e)
      return primary(e.cExpr());
    if (context instanceof BTypecastExprContext e)
      return new Expression.Cast(position(e.getStart()), bExpression(e.bExpr()), typeName(e.typename()));
    if (context instanceof BUnaryExprContext e)
      return unary(e.op, bExpression(e.bExpr()));
    if (context instanceof BBitNotExprContext e)
      return new Expression.UnaryOp(position(e.getStart()), Expression.UnaryOperator.BIT_NOT, bExpression(e.bExpr()));
    if (context instanceof BPowerExprContext e)
      return binary(BinaryOperator.POWER, e.CARET().getSymbol(), bExpression(e.l), bExpression(e.r));
    if (context instanceof BMultiplicativeExprContext e)
      return binary(arithmetic(e.op), e.op, bExpression(e.l), bExpression(e.r));
    if (context instanceof BAdditiveExprContext e)
      return binary(arithmetic(e.op), e.op, bExpression(e.l), bExpression(e.r));
    if (context instanceof BOperatorExprContext e) {
      final QualifiedOperatorContext qualified = e.opr.qualifiedOperator();
      if (qualified == null)
        return operatorCall(position(e.getStart()), e.opr.getStart(), bExpression(e.l), bExpression(e.r));
      requireCatalogOperator(e.opr.colId());
      final Token token = qualified.getStart();
      if (isComparison(token))
        return binary(comparison(token), token, bExpression(e.l), bExpression(e.r));
      if (token.getType() == PostgreSQLParser.CARET)
        return binary(BinaryOperator.POWER, token, bExpression(e.l), bExpression(e.r));
      return isArithmetic(token) ? binary(arithmetic(token), token, bExpression(e.l), bExpression(e.r))
          : operatorCall(position(e.getStart()), token, bExpression(e.l), bExpression(e.r));
    }
    if (context instanceof BComparisonExprContext e) {
      if (e.l instanceof BComparisonExprContext)
        throw Diagnostics.syntaxError(e.op);
      return binary(comparison(e.op), e.op, bExpression(e.l), bExpression(e.r));
    }
    throw new IllegalStateException("An expression the parser did not refuse has no tree: " + context.getText());
  }

  private Expression binary(final BinaryOperator operator, final Token token, final Expression left, final Expression right) {
    return new Expression.BinaryOp(position(token), operator, left, right);
  }

  /** Unary minus in front of a number is the negative number, as {@code doNegate} makes it in {@code gram.y}. */
  private Expression unary(final Token operator, final Expression operand) {
    if (operator.getType() == PostgreSQLParser.MINUS) {
      if (operand instanceof Expression.IntegerLiteral literal)
        return new Expression.IntegerLiteral(position(operator), literal.value().negate());
      if (operand instanceof Expression.DecimalLiteral literal)
        return new Expression.DecimalLiteral(position(operator), literal.value().negate());
      return new Expression.UnaryOp(position(operator), UnaryOperator.MINUS, operand);
    }
    return new Expression.UnaryOp(position(operator), UnaryOperator.PLUS, operand);
  }

  private static BinaryOperator arithmetic(final Token token) {
    return switch (token.getType()) {
      case PostgreSQLParser.PLUS -> BinaryOperator.ADD;
      case PostgreSQLParser.MINUS -> BinaryOperator.SUBTRACT;
      case PostgreSQLParser.STAR -> BinaryOperator.MULTIPLY;
      case PostgreSQLParser.SLASH -> BinaryOperator.DIVIDE;
      case PostgreSQLParser.PERCENT -> BinaryOperator.MODULO;
      default -> throw new IllegalStateException("Not an arithmetic operator: " + token.getText());
    };
  }

  private static BinaryOperator comparison(final Token token) {
    return switch (token.getType()) {
      case PostgreSQLParser.EQ -> BinaryOperator.EQUAL;
      case PostgreSQLParser.NE -> BinaryOperator.NOT_EQUAL;
      case PostgreSQLParser.LT -> BinaryOperator.LESS;
      case PostgreSQLParser.LE -> BinaryOperator.LESS_OR_EQUAL;
      case PostgreSQLParser.GT -> BinaryOperator.GREATER;
      case PostgreSQLParser.GE -> BinaryOperator.GREATER_OR_EQUAL;
      default -> throw new IllegalStateException("Not a comparison operator: " + token.getText());
    };
  }

  /** The function that PostgreSQL defines {@code @?} and {@code @@} of {@code jsonb} by (fork issue #390), {@code null} for another. */
  private static String pathOperator(final Token token) {
    return switch (token.getText()) {
      case "@?" -> "jsonb_path_exists_opr";
      case "@@" -> "jsonb_path_match_opr";
      default -> null;
    };
  }

  private Expression pathCall(final Token token, final Expression left, final Expression right) {
    final SourcePosition position = position(token);
    return new Expression.FunctionCall(position, List.of(new Name(position, pathOperator(token), false)), List.of(left, right), false,
        false);
  }

  /** {@code x = ANY (query)} is {@code x IN (query)}, and {@code x <> ALL (query)} is {@code x NOT IN (query)}; the rest are quantified. */
  private Expression quantifiedSubquery(final SourcePosition start, final Expression left, final BinaryOperator operator,
      final boolean all, final SelectStmtContext subquery) {
    if (operator != (all ? BinaryOperator.NOT_EQUAL : BinaryOperator.EQUAL))
      return new Expression.InSubquery(start, left, query(subquery), false, operator, all);
    return new Expression.InSubquery(start, left, query(subquery), all);
  }

  /** A comparison of two values or of two rows, its operator written plainly or as {@code OPERATOR(pg_catalog.op)}. */
  private Expression comparisonExpression(final Token op, final AExprContext l, final AExprContext r) {
    final ImplicitRowExprContext left = row(l);
    final ImplicitRowExprContext right = row(r);
    if (left != null && right != null)
      return RowComparisons.compare(position(op), comparison(op), expressions(left.items), expressions(right.items), op);
    return binary(comparison(op), op, expression(l), expression(r));
  }

  private static boolean isArithmetic(final Token token) {
    return switch (token.getType()) {
      case PostgreSQLParser.PLUS, PostgreSQLParser.MINUS, PostgreSQLParser.STAR, PostgreSQLParser.SLASH,
          PostgreSQLParser.PERCENT -> true;
      default -> false;
    };
  }

  /** The operators behind {@code LIKE} and {@code ILIKE}. */
  private static final Set<String> LIKE_OPERATORS = Set.of("~~", "!~~", "~~*", "!~~*");

  private static boolean isComparison(final Token token) {
    return switch (token.getType()) {
      case PostgreSQLParser.EQ, PostgreSQLParser.NE, PostgreSQLParser.LT, PostgreSQLParser.GT, PostgreSQLParser.LE,
          PostgreSQLParser.GE -> true;
      default -> false;
    };
  }

  /** {@code OPERATOR(schema.op)}: the operators that the language has are those of {@code pg_catalog}. */
  private void requireCatalogOperator(final ColIdContext schema) {
    if (schema != null && !"pg_catalog".equals(name(schema).value()))
      throw Diagnostics.notSupported("An operator of a schema other than pg_catalog", schema.getStart());
  }

  /** {@code ~~ ANY (array)} and its kin, the spellings of {@code LIKE ANY}; no other operator of these takes a quantifier. */
  private Expression likeQuantified(final OperatorQuantifiedExprContext e) {
    final QualifiedOperatorContext qualified = e.opr.qualifiedOperator();
    if (qualified != null)
      requireCatalogOperator(e.opr.colId());
    final Token token = qualified == null ? e.opr.getStart() : qualified.getStart();
    final String text = token.getText();
    if (!LIKE_OPERATORS.contains(text))
      throw new PostgreSQLFeatureNotSupportedException("ANY, SOME or ALL with an operator that is not a comparison is not supported"
          + " by the postgresql language (" + Diagnostics.position(token) + ")", "Write ANY or ALL after a comparison: =, <>, <, <=, > or >=");
    return new Expression.Like(position(e.getStart()), expression(e.l), expression(e.r), null, text.startsWith("!"),
        text.endsWith("*"), true, e.quantifier.getType() == PostgreSQLParser.ALL);
  }

  /** An operator that is no comparison and no arithmetic; {@code ~~} and its kin are the operators behind {@code LIKE}. */
  private Expression operatorCall(final SourcePosition start, final Token token, final Expression left, final Expression right) {
    if (pathOperator(token) != null)
      return pathCall(token, left, right);
    return switch (token.getText()) {
      case "~~", "!~~", "~~*", "!~~*" -> new Expression.Like(start, left, right, null, token.getText().startsWith("!"),
          token.getText().endsWith("*"));
      default -> binary(operator(token), token, left, right);
    };
  }

  /** The text of a generic operator ({@code Op}) is mapped here, so a new operator needs no change of the grammar. */
  private static BinaryOperator operator(final Token token) {
    return switch (token.getText()) {
      case "||" -> BinaryOperator.CONCAT;
      case "<->" -> BinaryOperator.L2_DISTANCE;
      case "<=>" -> BinaryOperator.COSINE_DISTANCE;
      case "<#>" -> BinaryOperator.NEGATIVE_INNER_PRODUCT;
      case "@>" -> BinaryOperator.CONTAINS;
      case "<@" -> BinaryOperator.CONTAINED_BY;
      case "&&" -> BinaryOperator.OVERLAPS;
      case "->" -> BinaryOperator.JSON_FIELD;
      case "->>" -> BinaryOperator.JSON_FIELD_TEXT;
      case "#>" -> BinaryOperator.JSON_PATH;
      case "#>>" -> BinaryOperator.JSON_PATH_TEXT;
      case "#-" -> BinaryOperator.JSON_DELETE_PATH;
      case "~" -> BinaryOperator.REGEX_MATCH;
      case "&" -> BinaryOperator.BIT_AND;
      case "|" -> BinaryOperator.BIT_OR;
      case "#" -> BinaryOperator.BIT_XOR;
      case "<<" -> BinaryOperator.SHIFT_LEFT;
      case ">>" -> BinaryOperator.SHIFT_RIGHT;
      case "~*" -> BinaryOperator.REGEX_IMATCH;
      case "!~" -> BinaryOperator.NOT_REGEX_MATCH;
      case "!~*" -> BinaryOperator.NOT_REGEX_IMATCH;
      // PostgreSQL reads ? as an operator wherever it stands; its parameters are $1, $2 (fork issue #232)
      case "?" -> BinaryOperator.JSON_EXISTS;
      case "?|" -> BinaryOperator.JSON_EXISTS_ANY;
      case "?&" -> BinaryOperator.JSON_EXISTS_ALL;
      default -> throw Diagnostics.notSupported("The operator " + token.getText(), token);
    };
  }

  /** {@code x SIMILAR TO p ESCAPE e} is {@code x ~ similar_to_escape(p, e)}, as PostgreSQL's grammar makes it (fork issue #852). */
  private static Expression similar(final AExprContext context, final Token operator, final Expression operand,
      final List<Expression> pattern) {
    final SourcePosition at = position(operator);
    return new Expression.BinaryOp(position(context.getStart()),
        has(context, PostgreSQLParser.NOT) ? BinaryOperator.NOT_REGEX_MATCH : BinaryOperator.REGEX_MATCH, operand,
        new Expression.FunctionCall(at, List.of(new Name(at, "similar_to_escape", false)), pattern, false, false));
  }

  /** {@code base[i]} or the slice {@code base[lower:upper]}. */
  private Expression subscript(final Expression base, final SubscriptContext subscript) {
    if (subscript.COLON() == null)
      return new Expression.Subscript(position(subscript.getStart()), base, expression(subscript.index));
    return new Expression.Subscript(position(subscript.getStart()), base,
        subscript.lower == null ? null : expression(subscript.lower), true,
        subscript.upper == null ? null : expression(subscript.upper));
  }

  private Expression primary(final CExprContext context) {
    // a row is read only where two rows are compared; anywhere else it would be a value of a record type
    if (context instanceof ImplicitRowExprContext)
      throw Diagnostics.notSupported("A row constructor", context.getStart());
    if (context instanceof ColumnRefExprContext e) {
      final ColumnRefContext reference = e.columnRef();
      final List<Name> parts = new ArrayList<>();
      parts.add(name(reference.first));
      for (final AttrNameContext part : reference.rest)
        parts.add(name(part));
      if (parts.size() > 3)
        throw Diagnostics.notSupported("A cross-database column reference", reference.getStart());
      Expression base = new Expression.ColumnRef(position(e.getStart()), parts.subList(0, parts.size() - 1),
          parts.get(parts.size() - 1));
      for (final SubscriptContext subscript : reference.subscripts)
        base = subscript(base, subscript);
      return base;
    }
    if (context instanceof ParenSubscriptExprContext e) {
      Expression base = expression(e.aExpr());
      for (final SubscriptContext subscript : e.subscripts)
        base = subscript(base, subscript);
      return base;
    }
    if (context instanceof ConstExprContext e)
      return constant(e.aexprConst());
    if (context instanceof ParamExprContext e) {
      final Token token = e.PARAM().getSymbol();
      try {
        return new Expression.ParameterRef(position(token), Integer.parseInt(token.getText().substring(1)));
      } catch (final NumberFormatException exception) {
        throw Diagnostics.syntaxError("parameter number too large", token);
      }
    }
    if (context instanceof ArrayExprContext e)
      return new Expression.ArrayConstructor(position(e.getStart()), e.exprList() == null ? List.of() : expressions(e.exprList()));
    if (context instanceof ExistsExprContext e)
      return new Expression.Exists(position(e.getStart()), query(e.selectStmt()));
    if (context instanceof ScalarSubqueryExprContext e)
      return new Expression.ScalarSubquery(position(e.getStart()), query(e.selectStmt()));
    if (context instanceof ArraySubqueryExprContext e)
      return new Expression.ScalarSubquery(position(e.getStart()), query(e.selectStmt()), true);
    if (context instanceof ParenExprContext e)
      return expression(e.aExpr());
    if (context instanceof GroupingCallExprContext e)
      return groupingCall(position(e.getStart()), "grouping", expressions(e.exprList().items));
    if (context instanceof CaseExprAltContext e)
      return caseExpression(e.caseExpr());
    if (context instanceof CastExprContext e)
      return new Expression.Cast(position(e.getStart()), expression(e.aExpr()), typeName(e.typename()));
    if (context instanceof FunctionCallExprContext e)
      return functionCall(e.funcApplication(), e.filterClause());
    if (context instanceof WindowCallExprContext e) {
      final Expression.FunctionCall call = (Expression.FunctionCall) functionCall(e.funcApplication(), e.filterClause());
      final OverClauseContext over = e.overClause();
      final Expression.Window window;
      if (over.windowSpec() != null)
        window = windowSpec(over.windowSpec());
      else {
        final String name = over.named.getText().toLowerCase(Locale.ROOT);
        window = windows == null ? new Expression.Window(position(over.getStart()), List.of(), List.of()) : windows.get(name);
        if (window == null)
          throw new PostgreSQLEvaluationException("42704", "window \"" + name + "\" does not exist");
      }
      return new Expression.FunctionCall(call.position(), call.name(), call.args(), call.distinct(), call.star(),
          windows == null || windows.isEmpty() ? window : new Expression.Window(window.position(), window.partitionBy(), window.orderBy(), window.frame(),
              window.identity(), List.copyOf(windows.values())), call.orderBy(), call.filter());
    }
    if (context instanceof WithinGroupCallExprContext e) {
      // f(args) WITHIN GROUP (ORDER BY keys): the aggregate of the name "f within group", which has the keys as its ORDER BY
      final Expression.FunctionCall call = (Expression.FunctionCall) functionCall(e.funcApplication(), e.filterClause());
      final String function = call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT);
      if (!List.of("percentile_cont", "percentile_disc", "mode").contains(function) || !call.orderBy().isEmpty() || call.distinct())
        throw Diagnostics.refusal("unsupportedWithinGroup", e.withinGroupClause());
      final List<SortItem> keys = new ArrayList<>();
      for (final SortByContext item : e.withinGroupClause().sortClause().items)
        keys.add(sortItem((SortKeyContext) item));
      final Name last = call.name().get(call.name().size() - 1);
      return new Expression.FunctionCall(call.position(), List.of(new Name(last.position(), function + " within group", false)),
          call.args(), false, false, null, keys, call.filter());
    }
    if (context instanceof VariadicSpecialExprContext e) {
      final SpecialFunctionKind kind = switch (e.fn.getType()) {
        case PostgreSQLParser.COALESCE -> SpecialFunctionKind.COALESCE;
        case PostgreSQLParser.GREATEST -> SpecialFunctionKind.GREATEST;
        default -> SpecialFunctionKind.LEAST;
      };
      return new Expression.SpecialFunction(position(e.getStart()), kind, expressions(e.exprList()));
    }
    if (context instanceof NullIfExprContext e)
      return new Expression.SpecialFunction(position(e.getStart()), SpecialFunctionKind.NULLIF,
          List.of(expression(e.l), expression(e.r)));
    if (context instanceof CurrentDateExprContext e)
      return new Expression.SpecialFunction(position(e.getStart()), SpecialFunctionKind.CURRENT_DATE, List.of());
    if (context instanceof CurrentSchemaExprContext e)
      // the keyword is the function of the same name, as in gram.y, and its column has that name
      return catalogFunction(e.getStart(), "current_schema", List.of());
    if (context instanceof SessionFunctionExprContext e)
      // the keywords of the session, as functions of their names (fork issue #242)
      return catalogFunction(e.getStart(), e.fn.getText().toLowerCase(Locale.ROOT), List.of());
    if (context instanceof TimeFunctionExprContext e) {
      final SpecialFunctionKind kind = switch (e.fn.getType()) {
        case PostgreSQLParser.CURRENT_TIME -> SpecialFunctionKind.CURRENT_TIME;
        case PostgreSQLParser.CURRENT_TIMESTAMP -> SpecialFunctionKind.CURRENT_TIMESTAMP;
        case PostgreSQLParser.LOCALTIME -> SpecialFunctionKind.LOCALTIME;
        default -> SpecialFunctionKind.LOCALTIMESTAMP;
      };
      final TerminalNode precision = e.getToken(PostgreSQLParser.ICONST, 0);
      return new Expression.SpecialFunction(position(e.getStart()), kind,
          precision == null ? List.of() : List.of(integer(precision.getSymbol(), false)));
    }
    if (context instanceof ExtractExprContext e)
      return catalogFunction(e.getStart(), "extract", List.of(extractField(e.extractArg()), expression(e.aExpr())));
    if (context instanceof PositionExprContext e)
      // position(substring IN string) is position(string, substring), as in gram.y
      return catalogFunction(e.getStart(), "position", List.of(bExpression(e.r), bExpression(e.l)));
    if (context instanceof OverlayExprContext e) {
      // overlay(s PLACING r FROM n FOR m) is pg_catalog.overlay(s, r, n, m)
      final List<Expression> arguments = new ArrayList<>(List.of(expression(e.s), expression(e.r), expression(e.n)));
      if (e.m != null)
        arguments.add(expression(e.m));
      return catalogFunction(e.getStart(), "overlay", arguments);
    }
    if (context instanceof SubstringFromExprContext e)
      return catalogFunction(e.getStart(), "substring", substringArguments(e.substrList()));
    if (context instanceof SubstringCallExprContext e) {
      final List<Expression> arguments = new ArrayList<>();
      if (e.funcArgList() != null)
        for (final FuncArgExprContext argument : e.funcArgList().items) {
          if (argument.namedArg() != null)
            throw Diagnostics.refusal("unsupportedNamedArg", argument.namedArg());
          arguments.add(expression(argument.aExpr()));
        }
      return catalogFunction(e.getStart(), "substring", arguments);
    }
    if (context instanceof TrimExprContext e) {
      final String function = e.kind == null || e.kind.getType() == PostgreSQLParser.BOTH ? "btrim"
          : e.kind.getType() == PostgreSQLParser.LEADING ? "ltrim" : "rtrim";
      // trim(chars FROM string) is btrim(string, chars): the string list first, then the characters
      final List<Expression> arguments = new ArrayList<>(expressions(e.trimList().src));
      if (e.trimList().chars != null)
        arguments.add(expression(e.trimList().chars));
      return catalogFunction(e.getStart(), function, arguments);
    }
    throw new IllegalStateException("An expression the parser did not refuse has no tree: " + context.getText());
  }

  private Expression caseExpression(final CaseExprContext context) {
    final List<Expression.WhenClause> whens = new ArrayList<>();
    for (final WhenClauseContext when : context.whens)
      whens.add(new Expression.WhenClause(position(when.getStart()), expression(when.cond), expression(when.res)));
    return new Expression.Case(position(context.getStart()), context.operand == null ? null : expression(context.operand), whens,
        context.otherwise == null ? null : expression(context.otherwise));
  }

  private Expression functionCall(final FuncApplicationContext context, final FilterClauseContext filterClause) {
    final SourcePosition position = position(context.getStart());
    final List<Name> name;
    final List<Expression> arguments = new ArrayList<>();
    final List<SortItem> order = new ArrayList<>();
    boolean distinct = false;
    boolean allRows = false;
    if (context instanceof FuncNoArgsContext noArguments)
      name = functionName(noArguments.name);
    else if (context instanceof FuncStarContext star) {
      name = functionName(star.name);
      allRows = true;
    } else {
      final FuncWithArgsContext withArguments = (FuncWithArgsContext) context;
      name = functionName(withArguments.name);
      final List<String> names = new ArrayList<>();
      for (final FuncArgExprContext argument : withArguments.args.items) {
        if (argument.namedArg() != null) {
          names.add(name(argument.namedArg().paramName().typeFunctionName()).value());
          arguments.add(expression(argument.namedArg().aExpr()));
        } else {
          if (names.size() > 0)
            throw Diagnostics.syntaxError("positional argument cannot follow named argument",
                argument.aExpr().getStart());
          arguments.add(expression(argument.aExpr()));
        }
      }
      if (!names.isEmpty()) {
        // only make_interval has parameters that a call can name; any other function refuses a named argument
        final String function = name.get(name.size() - 1).value().toLowerCase(Locale.ROOT);
        final FuncArgExprContext first = withArguments.args.items.stream().filter(x -> x.namedArg() != null).findFirst().get();
        if (!"make_interval".equals(function) || name.size() > 1 && !"pg_catalog".equals(name.get(0).value()))
          throw Diagnostics.refusal("unsupportedNamedArg", first.namedArg());
        arguments.clear();
        arguments.addAll(makeIntervalArguments(position, withArguments.args.items, names));
      }
      distinct = withArguments.q != null && withArguments.q.getType() == PostgreSQLParser.DISTINCT;
      if (withArguments.order != null)
        for (final SortByContext item : withArguments.order.items)
          order.add(sortItem((SortKeyContext) item));
    }
    return new Expression.FunctionCall(position, name, arguments, distinct, allRows, null, order,
        filterClause == null ? null : expression(filterClause.aExpr()));
  }

  private static final List<String> MAKE_INTERVAL_PARAMETERS = List.of("years", "months", "weeks", "days", "hours", "mins", "secs");

  /** The seven arguments of {@code make_interval}, in order, from the positional and the named ones; 0 for each one left out. */
  private List<Expression> makeIntervalArguments(final SourcePosition at, final List<FuncArgExprContext> items,
      final List<String> names) {
    final Expression[] slots = new Expression[MAKE_INTERVAL_PARAMETERS.size()];
    int next = 0;
    for (final FuncArgExprContext item : items) {
      final int index;
      final Expression value;
      if (item.namedArg() == null) {
        index = next++;
        value = expression(item.aExpr());
      } else {
        final String parameter = name(item.namedArg().paramName().typeFunctionName()).value();
        index = MAKE_INTERVAL_PARAMETERS.indexOf(parameter);
        if (index < 0)
          throw com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException.noNamedParameter("make_interval", parameter);
        if (slots[index] != null)
          throw new PostgreSQLSyntaxException("argument name \"" + parameter + "\" used more than once ("
              + position(item.namedArg().getStart()) + ")");
        value = expression(item.namedArg().aExpr());
      }
      if (slots[index] != null)
        throw new PostgreSQLSyntaxException("function make_interval has an argument given twice (" + at + ")");
      slots[index] = value;
    }
    final List<Expression> out = new ArrayList<>();
    for (final Expression slot : slots)
      out.add(slot != null ? slot : new Expression.IntegerLiteral(at, java.math.BigInteger.ZERO));
    return out;
  }

  private List<Name> functionName(final FuncNameContext context) {
    final List<Name> parts = new ArrayList<>();
    if (context instanceof SimpleFuncNameContext simple) {
      parts.add(name(simple.typeFunctionName()));
    } else {
      final QualifiedFuncNameContext qualified = (QualifiedFuncNameContext) context;
      parts.add(name(qualified.head));
      for (final ColLabelContext part : qualified.tail)
        parts.add(name(part));
    }
    return parts;
  }

  /** A call of the {@code pg_catalog} function that PostgreSQL's grammar rewrites a keyword function into. */
  private Expression catalogFunction(final Token start, final String function, final List<Expression> arguments) {
    final SourcePosition position = position(start);
    return new Expression.FunctionCall(position,
        List.of(new Name(position, "pg_catalog", false), new Name(position, function, false)), arguments, false, false);
  }

  private Expression extractField(final ExtractArgContext context) {
    final Token token = context.getStart();
    if (context.sconst() != null)
      return new Expression.StringLiteral(position(token), string(context.sconst()));
    return new Expression.StringLiteral(position(token), name(context).value());
  }

  private List<Expression> substringArguments(final SubstrListContext context) {
    if (context instanceof SubstrFromForContext e)
      return List.of(expression(e.a), expression(e.b), expression(e.c));
    if (context instanceof SubstrForFromContext e)
      return List.of(expression(e.a), expression(e.b), expression(e.c));
    if (context instanceof SubstrFromContext e)
      return List.of(expression(e.a), expression(e.b));
    if (context instanceof SubstrForContext e) {
      // substring(a FOR c) is substring(a, 1, c::int4), as in gram.y
      final SourcePosition position = position(e.getStart());
      return List.of(expression(e.a), new Expression.IntegerLiteral(position, BigInteger.ONE),
          new Expression.Cast(position, expression(e.c), new TypeName(position, List.of("int4"), List.of(), null, 0)));
    }
    throw new IllegalStateException("A substring the parser did not refuse has no tree: " + context.getText());
  }

  private List<Expression> expressions(final ExprListContext context) {
    final List<Expression> expressions = new ArrayList<>();
    for (final AExprContext item : context.items)
      expressions.add(expression(item));
    return expressions;
  }

  // ------------------------------------------------------------------------------------------------------ constants

  private Expression constant(final AexprConstContext context) {
    final Token start = context.getStart();
    if (context instanceof IntegerConstContext)
      return integer(start, false);
    if (context instanceof DecimalConstContext)
      return decimal(start, false);
    if (context instanceof StringConstContext e)
      return new Expression.StringLiteral(position(start), string(e.sconst()));
    if (context instanceof TrueConstContext)
      return new Expression.BooleanLiteral(position(start), true);
    if (context instanceof FalseConstContext)
      return new Expression.BooleanLiteral(position(start), false);
    if (context instanceof NullConstContext)
      return new Expression.NullLiteral(position(start));
    if (context instanceof GenericTypedConstContext e) {
      final List<String> type = new ArrayList<>();
      for (final Name part : functionName(e.funcName()))
        type.add(part.value());
      return new Expression.Cast(position(start), new Expression.StringLiteral(position(e.sconst().getStart()), string(e.sconst())),
          new TypeName(position(start), type, List.of(), null, 0));
    }
    if (context instanceof TypedConstContext e) {
      final ConstTypenameContext typename = e.constTypename();
      final TypeName type = typename.numericType() != null ? numericType(typename.numericType())
          : typename.characterType() != null ? characterType(typename.characterType())
          : typename.jsonType() != null ? jsonType(start) : datetimeType(typename.datetimeType());
      return new Expression.Cast(position(start), new Expression.StringLiteral(position(e.sconst().getStart()), string(e.sconst())),
          type);
    }
    if (context instanceof IntervalConstContext e) {
      final String fields = e.intervalFields() == null ? null : intervalFields(e.intervalFields());
      return new Expression.Cast(position(start), new Expression.StringLiteral(position(e.sconst().getStart()), string(e.sconst())),
          new TypeName(position(start), List.of("interval"), List.of(), fields, 0));
    }
    if (context instanceof IntervalPrecisionConstContext e) {
      final TerminalNode precision = e.getToken(PostgreSQLParser.ICONST, 0);
      return new Expression.Cast(position(start), new Expression.StringLiteral(position(e.sconst().getStart()), string(e.sconst())),
          new TypeName(position(start), List.of("interval"), List.of(integer(precision.getSymbol(), false)), null, 0));
    }
    throw new IllegalStateException("A constant the parser did not refuse has no tree: " + context.getText());
  }

  private Expression integer(final Token token, final boolean negative) {
    final String text = token.getText().replace("_", "").toLowerCase(Locale.ROOT);
    BigInteger value;
    if (text.startsWith("0x"))
      value = new BigInteger(text.substring(2), 16);
    else if (text.startsWith("0o"))
      value = new BigInteger(text.substring(2), 8);
    else if (text.startsWith("0b"))
      value = new BigInteger(text.substring(2), 2);
    else
      value = new BigInteger(text);
    return new Expression.IntegerLiteral(position(token), negative ? value.negate() : value);
  }

  private Expression decimal(final Token token, final boolean negative) {
    final BigDecimal value = Numbers.numeric(token.getText().replace("_", ""));
    return new Expression.DecimalLiteral(position(token), negative ? value.negate() : value);
  }

  /** The value of a string constant: standard, with backslash escapes ({@code E'...'}), or dollar quoted. */
  private String string(final SconstContext context) {
    final Token token = context.getStart();
    final String raw = token.getText();
    return switch (token.getType()) {
      case PostgreSQLParser.SCONST -> decodeQuoted(raw, 0, false, token);
      case PostgreSQLParser.ESTRING -> decodeQuoted(raw, 1, true, token);
      case PostgreSQLParser.DOLLAR_STRING -> {
        final int tagLength = raw.indexOf('$', 1) + 1;
        yield raw.substring(tagLength, raw.length() - tagLength);
      }
      default -> unicodeString(raw, context.unicodeString());
    };
  }

  /**
   * {@code U&'d\0061t\+000061'}: the escape character (a backslash, or the character of {@code UESCAPE}) followed by four hex digits or by
   * {@code +} and six, is that code point; twice it is itself; two escapes that are the halves of a surrogate pair are one code
   * point. The text was checked by {@link StatementChecks}.
   */
  private static String unicodeString(final String raw, final UnicodeStringContext context) {
    int escape = '\\';
    if (context.SCONST() != null) {
      final String written = context.SCONST().getText();
      escape = written.codePointAt(1);
    }
    final String content = raw.substring(3, raw.length() - 1).replace("''", "'");
    final StringBuilder value = new StringBuilder();
    int position = 0;
    int high = -1;
    while (position < content.length()) {
      final int c = content.codePointAt(position);
      if (c != escape) {
        value.appendCodePoint(c);
        position += Character.charCount(c);
        continue;
      }
      final int after = position + Character.charCount(c);
      if (after < content.length() && content.codePointAt(after) == escape) {
        value.appendCodePoint(escape);
        position = after + Character.charCount(escape);
        continue;
      }
      final boolean longForm = content.charAt(after) == '+';
      final int digits = longForm ? 6 : 4;
      final int start = longForm ? after + 1 : after;
      final int code = Integer.parseInt(content.substring(start, start + digits), 16);
      position = start + digits;
      if (code >= 0xD800 && code <= 0xDBFF)
        high = code;
      else if (high >= 0) {
        value.appendCodePoint(Character.toCodePoint((char) high, (char) code));
        high = -1;
      } else
        value.appendCodePoint(code);
    }
    return value.toString();
  }

  /**
   * Reads one or more quoted pieces: {@code ''} is a quote, a backslash starts an escape in an {@code E} string, and pieces
   * separated by whitespace with a newline are joined. A Unicode escape that is the first half of a surrogate pair has to be
   * followed at once by the second half, as in the scanner of PostgreSQL.
   */
  private static String decodeQuoted(final String raw, final int from, final boolean escapes, final Token token) {
    final StringBuilder value = new StringBuilder();
    final int[] high = { -1 };
    int i = from;
    final int n = raw.length();
    while (i < n) {
      // raw.charAt(i) is the opening quote of a piece
      i++;
      while (i < n) {
        final char c = raw.charAt(i);
        final boolean unicodeAhead = escapes && c == '\\' && i + 1 < n && (raw.charAt(i + 1) == 'u' || raw.charAt(i + 1) == 'U');
        if (high[0] >= 0 && !unicodeAhead)
          throw Diagnostics.syntaxError("invalid Unicode surrogate pair", token);
        if (c == '\'') {
          if (i + 1 < n && raw.charAt(i + 1) == '\'') {
            value.append('\'');
            i += 2;
          } else {
            i++;
            break;
          }
        } else if (escapes && c == '\\' && i + 1 < n) {
          i = escape(raw, i + 1, value, high, token);
        } else {
          value.append(c);
          i++;
        }
      }
      // between two pieces: whitespace and line comments, up to the next quote
      while (i < n && raw.charAt(i) != '\'') {
        if (raw.startsWith("--", i)) {
          while (i < n && raw.charAt(i) != '\n' && raw.charAt(i) != '\r')
            i++;
        } else {
          i++;
        }
      }
    }
    if (high[0] >= 0)
      throw Diagnostics.syntaxError("invalid Unicode surrogate pair", token);
    return value.toString();
  }

  /** The escape after a backslash in an {@code E} string; returns the index after it. */
  private static int escape(final String raw, final int at, final StringBuilder value, final int[] high, final Token token) {
    final char c = raw.charAt(at);
    switch (c) {
    case 'b':
      value.append('\b');
      return at + 1;
    case 'f':
      value.append('\f');
      return at + 1;
    case 'n':
      value.append('\n');
      return at + 1;
    case 'r':
      value.append('\r');
      return at + 1;
    case 't':
      value.append('\t');
      return at + 1;
    case 'x': {
      // up to two hex digits; without one the escape is the letter itself
      int end = at + 1;
      while (end < raw.length() && end - (at + 1) < 2 && Character.digit(raw.charAt(end), 16) >= 0)
        end++;
      if (end == at + 1) {
        value.append('x');
        return end;
      }
      value.appendCodePoint(Integer.parseInt(raw.substring(at + 1, end), 16));
      return end;
    }
    case 'u':
      return unicode(raw, at + 1, 4, value, high, token);
    case 'U':
      return unicode(raw, at + 1, 8, value, high, token);
    default:
      if (c >= '0' && c <= '7') {
        // up to three octal digits
        int end = at;
        int octal = 0;
        while (end < raw.length() && end - at < 3 && raw.charAt(end) >= '0' && raw.charAt(end) <= '7')
          octal = octal * 8 + (raw.charAt(end++) - '0');
        value.appendCodePoint(octal);
        return end;
      }
      value.append(c);
      return at + 1;
    }
  }

  /** {@code \\uXXXX} and {@code \\UXXXXXXXX}: too few digits is an invalid escape sequence, an unpaired surrogate a syntax error. */
  private static int unicode(final String raw, final int from, final int digits, final StringBuilder value, final int[] high,
      final Token token) {
    final int end = from + digits;
    boolean hex = end <= raw.length();
    for (int i = from; hex && i < end; i++)
      hex = Character.digit(raw.charAt(i), 16) >= 0;
    if (!hex)
      throw new PostgreSQLInvalidEscapeException(
          "invalid Unicode escape: Unicode escapes must be \\uXXXX or \\UXXXXXXXX (" + Diagnostics.position(token) + ")");

    final long code = Long.parseLong(raw.substring(from, end), 16);
    if (high[0] >= 0) {
      if (code < 0xDC00 || code > 0xDFFF)
        throw Diagnostics.syntaxError("invalid Unicode surrogate pair", token);
      value.appendCodePoint(Character.toCodePoint((char) high[0], (char) code));
      high[0] = -1;
    } else if (code >= 0xD800 && code <= 0xDBFF) {
      high[0] = (int) code;
    } else if (code >= 0xDC00 && code <= 0xDFFF) {
      throw Diagnostics.syntaxError("invalid Unicode surrogate pair", token);
    } else if (code == 0 || code > 0x10FFFF) {
      throw Diagnostics.syntaxError("invalid Unicode escape value", token);
    } else {
      value.appendCodePoint((int) code);
    }
    return end;
  }

  // ------------------------------------------------------------------------------------------------------ types

  TypeName typeName(final TypenameContext context) {
    final TypeName type = simpleType(context.simpleTypename());
    if (context.arrayBounds() == null)
      return type;
    final ArrayBoundsContext bounds = context.arrayBounds();
    final int dimensions = has(bounds, PostgreSQLParser.ARRAY) ? 1 : bounds.getTokens(PostgreSQLParser.LBRACKET).size();
    return new TypeName(type.position(), type.name(), type.modifiers(), type.intervalFields(), dimensions);
  }

  private TypeName simpleType(final SimpleTypenameContext context) {
    if (context instanceof GenericTypeNameContext e) {
      final GenericTypeContext generic = e.genericType();
      final List<String> parts = new ArrayList<>();
      parts.add(name(generic.first).value());
      for (final AttrNameContext part : generic.rest)
        parts.add(name(part).value());
      return new TypeName(position(context.getStart()), parts, modifiers(generic.typeModifiers()), null, 0);
    }
    if (context instanceof NumericTypeNameContext e)
      return numericType(e.numericType());
    if (context instanceof CharacterTypeNameContext e)
      return characterType(e.characterType());
    if (context instanceof DatetimeTypeNameContext e)
      return datetimeType(e.datetimeType());
    if (context instanceof JsonTypeNameContext)
      return jsonType(context.getStart());
    // only StatementParser.parseTypeName comes here with one: a statement that has one is refused
    if (context instanceof BitTypeNameContext e) {
      final boolean varying = has(e.unsupportedBitType(), PostgreSQLParser.VARYING);
      final String name = has(e.unsupportedBitType(), PostgreSQLParser.BIT) ? varying ? "varbit" : "bit" : varying ? "varchar" : "bpchar";
      return new TypeName(position(context.getStart()), List.of(name), List.of(), null, 0);
    }
    if (context instanceof IntervalTypeNameContext e) {
      final IntervalTypeContext interval = e.intervalType();
      final String fields = interval.intervalFields() == null ? null : intervalFields(interval.intervalFields());
      final TerminalNode precision = interval.getToken(PostgreSQLParser.ICONST, 0);
      return new TypeName(position(context.getStart()), List.of("interval"),
          precision == null ? List.of() : List.of(integer(precision.getSymbol(), false)), fields, 0);
    }
    throw new IllegalStateException("A type the parser did not refuse has no tree: " + context.getText());
  }

  /** The type {@code json}, which the language does not have: the binding refuses it by this name. */
  private TypeName jsonType(final Token start) {
    return new TypeName(position(start), List.of("json"), List.of(), null, 0);
  }

  private List<Expression> modifiers(final TypeModifiersContext context) {
    return context == null ? List.of() : expressions(context.exprList());
  }

  private TypeName numericType(final NumericTypeContext context) {
    final SourcePosition position = position(context.getStart());
    String name;
    List<Expression> modifiers = List.of();
    switch (context.getStart().getType()) {
    case PostgreSQLParser.INT, PostgreSQLParser.INTEGER -> name = "int4";
    case PostgreSQLParser.SMALLINT -> name = "int2";
    case PostgreSQLParser.BIGINT -> name = "int8";
    case PostgreSQLParser.REAL -> name = "float4";
    case PostgreSQLParser.BOOLEAN -> name = "bool";
    case PostgreSQLParser.DOUBLE -> name = "float8";
    case PostgreSQLParser.FLOAT -> {
      final TerminalNode precision = context.getToken(PostgreSQLParser.ICONST, 0);
      if (precision == null) {
        name = "float8";
      } else {
        // PostgreSQL's scanner reads no larger number as the integer this has to be
        final BigInteger written = ((Expression.IntegerLiteral) integer(precision.getSymbol(), false)).value();
        if (written.bitLength() > 31)
          throw Diagnostics.syntaxError(precision.getSymbol());
        final int bits = written.intValue();
        if (bits < 1)
          throw Diagnostics.syntaxError("precision for type float must be at least 1 bit", precision.getSymbol());
        if (bits > 53)
          throw Diagnostics.syntaxError("precision for type float must be less than 54 bits", precision.getSymbol());
        name = bits <= 24 ? "float4" : "float8";
      }
    }
    default -> {
      name = "numeric";
      modifiers = modifiers(context.typeModifiers());
    }
    }
    return new TypeName(position, List.of(name), modifiers, null, 0);
  }

  private TypeName characterType(final CharacterTypeContext context) {
    final SourcePosition position = position(context.getStart());
    final TerminalNode length = context.getToken(PostgreSQLParser.ICONST, 0);
    final List<Expression> modifiers = length == null ? List.of() : List.of(integer(length.getSymbol(), false));
    if (context.getStart().getType() == PostgreSQLParser.VARCHAR || has(context, PostgreSQLParser.VARYING))
      return new TypeName(position, List.of("varchar"), modifiers, null, 0);
    // character without a length is character(1), as in gram.y
    return new TypeName(position, List.of("bpchar"),
        length == null ? List.of(new Expression.IntegerLiteral(position, BigInteger.ONE)) : modifiers, null, 0);
  }

  private TypeName datetimeType(final DatetimeTypeContext context) {
    final SourcePosition position = position(context.getStart());
    final boolean timestamp = context.getStart().getType() == PostgreSQLParser.TIMESTAMP;
    final boolean withTimeZone = has(context, PostgreSQLParser.WITH);
    final TerminalNode precision = context.getToken(PostgreSQLParser.ICONST, 0);
    return new TypeName(position, List.of((timestamp ? "timestamp" : "time") + (withTimeZone ? "tz" : "")),
        precision == null ? List.of() : List.of(integer(precision.getSymbol(), false)), null, 0);
  }

  /** {@code year to month}, {@code second(3)}: the words in lower case, parentheses without spaces. */
  private static String intervalFields(final IntervalFieldsContext context) {
    final List<Token> tokens = new ArrayList<>();
    tokens(context, tokens);
    final StringBuilder fields = new StringBuilder();
    for (final Token token : tokens) {
      final String text = token.getText().toLowerCase(Locale.ROOT);
      if (fields.length() > 0 && !"(".equals(text) && !")".equals(text) && fields.charAt(fields.length() - 1) != '(')
        fields.append(' ');
      fields.append(text);
    }
    return fields.toString();
  }

  private static void tokens(final ParseTree tree, final List<Token> tokens) {
    if (tree instanceof TerminalNode terminal) {
      tokens.add(terminal.getSymbol());
      return;
    }
    for (int i = 0; i < tree.getChildCount(); i++)
      tokens(tree.getChild(i), tokens);
  }

  // ------------------------------------------------------------------------------------------------------ names

  /** The identifier that a rule of the keyword classes matched: a single token. */
  private Name name(final ParserRuleContext context) {
    final Token token = context.getStart();
    final SourcePosition position = position(token);
    final String text = token.getText();
    switch (token.getType()) {
    case PostgreSQLParser.QUOTED_IDENT:
      if (text.length() == 2)
        throw Diagnostics.syntaxError("zero-length delimited identifier", token);
      return new Name(position, text.substring(1, text.length() - 1).replace("\"\"", "\""), true);
    case PostgreSQLParser.UIDENT:
      throw Diagnostics.notSupported("A Unicode escape identifier", token);
    default:
      return new Name(position, foldToLowerCase(text), false);
    }
  }

  /** PostgreSQL folds the ASCII letters of an unquoted identifier to lower case and leaves every other character as it is. */
  private static String foldToLowerCase(final String text) {
    final StringBuilder folded = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      final char c = text.charAt(i);
      folded.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
    }
    return folded.toString();
  }

  // ------------------------------------------------------------------------------------------------------ helpers

  private static boolean has(final ParserRuleContext context, final int tokenType) {
    return context.getToken(tokenType, 0) != null;
  }

  private static SourcePosition position(final Token token) {
    return Diagnostics.position(token);
  }
}

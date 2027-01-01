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
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.PostgreSQLError;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.SessionIdentity;
import com.arcadedb.query.postgresql.SessionRandom;
import com.arcadedb.query.postgresql.SessionSettings;
import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.PostgreSQLReferenceException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedDatabaseException;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.catalog.Identifiers;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.RelationSizes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.serializer.json.JSONObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Types a syntax tree the way PostgreSQL's parser does and turns it into an {@link Evaluable}. This is the evaluator of the
 * language: it knows nothing of the database, a {@link Scope} says what a column reference is.
 *
 * <p>The typing rules are those of chapter 10 of the manual:
 * <ul>
 * <li>An integer constant is {@code int4} if it fits, else {@code int8}, else {@code numeric}; a decimal constant is
 * {@code numeric}; a string constant and a bare {@code NULL} are {@code unknown} until the other operand gives them a type, and
 * a string constant that meets a type is read by the input function of that type at once, so {@code age = 'x'} is
 * {@code 22P02} before any row is read. An {@code unknown} that nothing resolves is {@code text}.</li>
 * <li>An operator needs both operands in one type: two numbers go to the type of {@link Numbers#common}, two strings to
 * {@code text}, a date and a timestamp to {@code timestamp}. Anything else is no operator, see below.</li>
 * <li>{@code AND}, {@code OR}, {@code NOT} and the {@code WHERE} condition need {@code boolean}: {@code 42804} otherwise.</li>
 * <li>{@code CASE}, {@code COALESCE}, {@code GREATEST} and {@code LEAST} give their branches one type: the widest numeric type,
 * {@code text} for strings, {@code timestamp} for dates and timestamps ({@code 42804} when they cannot be matched).</li>
 * </ul>
 * A type, a function or an operator outside the subset is {@code 0A000}, and one that PostgreSQL does not have either is
 * {@code 42883} ({@link PostgreSQLBuiltins}), never a silent different answer.
 */
public final class ExpressionCompiler {
  /** The name of the type of a whole row, which only the functions that build JSON of it take (fork issue #387). */
  public static final String RECORD = "record";

  /** What the compiler asks its caller: what a column is, and an optional hook that replaces the typing of some nodes. */
  public interface Scope {
    /**
     * The expression that reads a column.
     *
     * @throws RuntimeException the exception of an unknown or ambiguous column, which has its own SQLSTATE
     */
    Evaluable column(Expression.ColumnRef reference);

    /**
     * The column that a reference reads, in this query or in one around it, as a value that is equal for two references to one
     * column, without reading it (fork issue #905); {@code null} when it is no column or the scope cannot tell.
     */
    default Object columnIdentity(final Expression.ColumnRef reference) {
      return null;
    }

    /**
     * The columns of a relation of this query, or of one around it, in their order: what a whole row of it holds (fork issue
     * #387). {@code null} when the name is no such relation, or the scope cannot read its whole rows.
     */
    default List<Name> rowColumns(final Name relation) {
      return null;
    }

    /**
     * How many columns {@code relation.*} has for a relation of this query, or of one around it, whether or not its columns can be
     * read here (fork issue #1086); {@code -1} when there is no such relation.
     */
    default int starWidth(final List<Name> qualifier) {
      return -1;
    }

    /**
     * Whether this query, or one around it, has a column of this unqualified name that the catalog lists: a column that the catalog
     * does not list, a hidden record id, gives way to such a column inside a subquery (fork issue #157).
     */
    default boolean shows(final Name column) {
      return false;
    }

    /** {@link #shows} of the columns of this query alone. */
    default boolean showsHere(final Name column) {
      return false;
    }

    /**
     * Called before every node is typed: a non-null answer replaces the node. A grouping query uses it to read a grouped
     * expression and an aggregate from the group row.
     */
    default Evaluable intercept(final Expression expression, final ExpressionCompiler compiler) {
      return null;
    }

    /** The enum type of this name (fork issue #492), {@code null} when there is none or this scope has no catalog to ask. */
    default EnumTypes enumType(final String name) {
      return null;
    }

    /** Re-reading a stored check that only compiled when enum subscripts returned text. */
    default boolean legacyEnumSubscripts() {
      return false;
    }

    /** Plans a subquery of an expression; {@code null} where the clause has no subqueries. */
    default SubqueryPlanner subqueries() {
      return null;
    }

    /**
     * The hint of a comparison of {@code ids} with the number {@code number}: what to compare instead when {@code ids} is a
     * column that holds record ids, {@code null} for any other expression.
     */
    default String recordIdHint(final Expression ids, final Expression number) {
      return null;
    }

    /**
     * The name, with its relation, of the column of record ids that the expression reads (fork issue #240), {@code null} for any
     * other expression.
     */
    default String recordIdColumn(final Expression expression) {
      return null;
    }

    /** The catalog that names the relations of the statement, which {@code to_regclass} reads (fork issue #247), or null. */
    default RelationalCatalog catalog() {
      return null;
    }
  }

  private record Unified(PgType type, Evaluable left, Evaluable right) {
  }

  private static final Object[] NO_ROW = new Object[0];

  private final Scope      scope;
  private final Parameters parameters;
  /** The correlated subqueries compiled so far that can look at the rows that come: a comparison takes those of its operands. */
  private final List<SubqueryPlanner.CorrelatedRows> lookingAhead = new ArrayList<>();
  /** The OIDs that the statement has read, {@code null} until it reads one. */
  private ObjectNumbers objectNumbers;
  /** The subqueries compiled so far that read a row around them. */
  private final Set<Expression>                      correlatedSubqueries = Collections.newSetFromMap(new IdentityHashMap<>());
  /** The root of the last chain of more than 6 subscripts, whose number has been checked. */
  private Expression longSubscriptRoot;

  public ExpressionCompiler(final Scope scope, final Parameters parameters) {
    this.scope = scope;
    this.parameters = parameters;
  }

  /** A compiler for the same rows with these parameters. */
  public ExpressionCompiler with(final Parameters others) {
    return new ExpressionCompiler(scope, others);
  }

  // ---- entry points ----

  /** Whether this subquery, which this compiler has compiled, reads the row around it, so that it runs for more than one row. */
  public boolean readsRow(final Expression.ScalarSubquery subquery) {
    return correlatedSubqueries.contains(subquery);
  }

  /** {@link Scope#shows} of the scope of this compiler. */
  public boolean shows(final Name column) {
    return scope.shows(column);
  }

  /** {@link Scope#starWidth} of the scope of this compiler. */
  public int starWidth(final List<Name> qualifier) {
    return scope.starWidth(qualifier);
  }

  /** {@link Scope#columnIdentity} of the scope of this compiler. */
  public Object columnIdentity(final Expression.ColumnRef reference) {
    return scope.columnIdentity(reference);
  }

  /** {@link Scope#showsHere} of the scope of this compiler. */
  public boolean showsHere(final Name column) {
    return scope.showsHere(column);
  }

  /** {@link Scope#catalog} of the scope of this compiler. */
  public RelationalCatalog catalog() {
    return scope.catalog();
  }

  public Evaluable compile(final Expression expression) {
    final Evaluable replaced = scope.intercept(expression, this);
    if (replaced != null)
      return replaced;
    return switch (expression) {
      case Expression.IntegerLiteral e -> integerLiteral(e);
      case Expression.DecimalLiteral e -> new Evaluable.Constant(PgType.NUMERIC, Numbers.normalizeScale(e.value()));
      case Expression.StringLiteral e -> new Evaluable.Constant(PgType.UNKNOWN, e.value());
      case Expression.BooleanLiteral e -> new Evaluable.Constant(PgType.BOOL, e.value());
      case Expression.NullLiteral e -> new Evaluable.Constant(PgType.UNKNOWN, null);
      case Expression.ParameterRef e -> parameter(e);
      case Expression.ColumnRef e -> scope.column(e);
      case Expression.UnaryOp e -> unary(e);
      case Expression.BinaryOp e -> binary(e);
      case Expression.Subscript e -> subscript(e);
      case Expression.IsNull e -> isNull(e);
      case Expression.BooleanTest e -> booleanTest(e);
      case Expression.InList e -> inList(e);
      case Expression.InSubquery e -> inSubquery(e);
      case Expression.Quantified e -> quantified(e);
      case Expression.ScalarSubquery e -> scalarSubquery(e);
      case Expression.Exists e -> exists(e);
      case Expression.Between e -> between(e);
      case Expression.Like e -> like(e);
      case Expression.Case e -> caseExpression(e);
      case Expression.Cast e -> cast(e);
      case Expression.FunctionCall e -> pureFunction(e, function(e));
      case Expression.ArrayConstructor e -> arrayConstructor(e);
      case Expression.SpecialFunction e -> special(e);
    };
  }

  /**
   * A condition of {@code WHERE}, {@code HAVING} or {@code ON}: it has to be {@code boolean}.
   *
   * @param clause the clause for the message
   */
  public Evaluable compileCondition(final Expression expression, final String clause) {
    return condition(compile(expression), clause);
  }

  private static Evaluable condition(final Evaluable compiled, final String clause) {
    final Evaluable condition = implicit(compiled, PgType.BOOL);
    if (condition == null)
      throw PostgreSQLEvaluationException.mismatch(
          "argument of " + clause + " must be type boolean, not type " + compiled.type().displayName());
    return condition;
  }

  /**
   * As {@link #compileCondition}, for a condition that keeps a row only when it is true: the {@code AND} terms at its top are tested
   * from the left, and the first that is false or {@code NULL} ends the test, as PostgreSQL does (fork issue #725). For
   * {@code WHERE}, {@code HAVING} and {@code ON}, whose answer nobody tells {@code NULL} from false in; not for {@code CHECK}, which
   * a {@code NULL} passes, nor for {@code FILTER} and {@code CASE}, where PostgreSQL evaluates the term after a {@code NULL} too.
   */
  public Evaluable compileFilter(final Expression expression, final String clause) {
    return filter(compile(expression), clause);
  }

  /** The filter that {@link #compileFilter} makes, of a condition that is compiled already. */
  public static Evaluable filter(final Evaluable compiled, final String clause) {
    final List<Evaluable> terms = new ArrayList<>();
    addTerms(condition(compiled, clause), terms);
    return Evaluable.All.of(terms);
  }

  private static void addTerms(final Evaluable condition, final List<Evaluable> out) {
    if (condition instanceof Evaluable.And and) {
      addTerms(and.left(), out);
      addTerms(and.right(), out);
    } else
      out.add(folded(condition));
  }

  /**
   * The value of a term over constants only, such as {@code 1 = 0}, so that a filter knows whether it can ever be true. A term
   * that calls anything whose value can change is not {@link Evaluable#isPure()} and stays, and so does one that fails: the
   * constants of a correlated subquery are the values of an outer row, and it may have no row to test (fork issue #738).
   */
  private static Evaluable folded(final Evaluable term) {
    if (term instanceof Evaluable.Constant || !term.isConstant() || !term.isPure())
      return term;
    try {
      return new Evaluable.Constant(PgType.BOOL, term.eval(new Object[0]));
    } catch (final PostgreSQLEvaluationException e) {
      return term;
    }
  }

  /** The expression in the given type if an implicit cast leads there, else {@code null}. */
  public Evaluable coerce(final Evaluable expression, final PgType target) {
    return implicit(expression, target);
  }

  /**
   * The type that PostgreSQL resolves two {@code anycompatible} arguments to, as the value and the default of {@code lag} and
   * {@code lead}: the common type of the branches of a {@code CASE}, except that the first of two string types stays. {@code null}
   * when they have none, and no function takes them.
   */
  public PgType compatibleType(final Evaluable first, final Evaluable second) {
    final PgType a = first.type();
    final PgType b = second.type();
    if (a == PgType.ENUM || b == PgType.ENUM) {
      final boolean same = a == b ? first.typeName().equals(second.typeName()) || isUnnamedEnum(first) || isUnnamedEnum(second)
          : a == PgType.UNKNOWN || b == PgType.UNKNOWN;
      return same ? PgType.ENUM : null;
    }
    if (a.isText() && b.isText())
      return a;
    if (a == PgType.ARRAY && b == PgType.ARRAY) {
      final PgType x = declaredElement(first);
      final PgType y = declaredElement(second);
      if (x != null && y != null && x != y && !(x.isString() && y.isString()))
        return widerElement(x, y) != null ? PgType.ARRAY : null;
    }
    try {
      return commonType(List.of(first, second), "window function");
    } catch (final PostgreSQLEvaluationException noCommonType) {
      return null;
    }
  }

  /** The type of the elements of two arrays, of two numbers or two dates and times that differ; {@code null} when they have none. */
  private static PgType widerElement(final PgType a, final PgType b) {
    if (a.isNumber() && b.isNumber())
      return rank(a) > rank(b) ? a : b;
    return a.isDateTime() && b.isDateTime() ? PgType.commonDateTime(a, b) : null;
  }

  /** A parameter of a described statement that is known to be an enum, and not of which type. */
  private static boolean isUnnamedEnum(final Evaluable argument) {
    return argument instanceof Evaluable.Constant constant && constant.type() == PgType.ENUM && constant.value() == null
        && constant.typeName().equals(PgType.ENUM.typeName());
  }

  /** {@code argument} as a value of the {@link #compatibleType} of it and {@code other}; a literal that is no such value fails. */
  public Evaluable asCompatible(final Evaluable argument, final PgType type, final Evaluable other) {
    if (type == PgType.ARRAY && argument.type() == PgType.ARRAY && other.type() == PgType.ARRAY) {
      final PgType own = declaredElement(argument);
      final PgType others = declaredElement(other);
      final PgType wider = own != null && others != null && own != others ? widerElement(own, others) : null;
      if (wider != null)
        return wider == own ? argument
            : new Evaluable.Node(PgType.ARRAY, "_" + wider.typeName(), row -> ValueInput.toArray(argument.eval(row), wider), argument);
    }
    // the other argument is not read here: PostgreSQL reads the literals in the order of the arguments
    if (type != PgType.ENUM)
      return coerceAll(type == PgType.ARRAY ? List.of(argument, other) : List.of(argument), type, "window function").get(0);
    if (argument.type() == PgType.ENUM)
      return isUnnamedEnum(argument) ? new Evaluable.Constant(PgType.ENUM, null, null, other.typeName()) : argument;
    inferParameter(argument, PgType.ENUM);
    final EnumTypes enumType = scope.enumType(other.typeName());
    final Evaluable converted = enumType == null ? null : enumOf(argument, enumType);
    if (converted == null)
      throw PostgreSQLEvaluationException.unsupported("This value of the enum type " + other.typeName()
          + " is not supported. Hint: Write it as a literal of the type, as in 'label'::" + other.typeName() + ".");
    return converted;
  }

  /** What an output column of type {@code unknown} becomes: {@code text}, as PostgreSQL resolves it. */
  public Evaluable resolveOutput(final Evaluable expression) {
    if (expression.type() != PgType.UNKNOWN)
      return expression;
    // a described parameter is text here only if no other place of the statement gives it a type
    if (expression instanceof Evaluable.Constant constant && constant.parameter() != null) {
      constant.parameter().inferFromOutput(PgType.TEXT);
      return new Evaluable.Constant(PgType.TEXT, null);
    }
    return implicit(expression, PgType.TEXT);
  }

  /**
   * When {@code expression} is a parameter of a described statement that has no type yet, its context converts it to
   * {@code type}, which is what a Describe then reports for it. Any other expression is left alone.
   */
  public static void inferParameter(final Evaluable expression, final PgType type) {
    if (expression instanceof Evaluable.Constant constant && constant.parameter() != null)
      constant.parameter().infer(type);
  }

  /** {@link #inferParameter} for a context that converts to the array type {@code typeName} ({@code _text}). */
  public static void inferArrayParameter(final Evaluable expression, final String typeName) {
    if (expression instanceof Evaluable.Constant constant && constant.parameter() != null)
      constant.parameter().inferArray(typeName);
  }

  public static boolean isAggregate(final Expression.FunctionCall call) {
    // an aggregate with OVER is a window function: the window stage computes it
    if (call.over() != null)
      return false;
    if (call.name().size() > 2 || (call.name().size() == 2 && !"pg_catalog".equals(call.name().get(0).value())))
      return false;
    return switch (call.name().get(call.name().size() - 1).value()) {
      case "count", "sum", "avg", "min", "max", "string_agg", "array_agg", "jsonb_agg", "json_agg", "jsonb_object_agg",
          "json_object_agg", "bool_and", "bool_or", "every", "bit_and", "bit_or", "bit_xor", "variance", "var_samp", "var_pop",
          "stddev", "stddev_samp", "stddev_pop", "corr", "covar_pop", "covar_samp", "regr_slope", "regr_intercept", "regr_r2",
          "regr_count", "regr_avgx", "regr_avgy", "regr_sxx", "regr_syy", "regr_sxy", "any_value", "percentile_cont within group",
          "percentile_disc within group", "mode within group", "grouping" -> true;
      default -> false;
    };
  }

  /** The longest {@code varchar(n)} PostgreSQL declares. */
  private static final int MAX_VARCHAR_LENGTH = 10_485_760;

  /** The functions that read letters by their kind, beside those whose name starts with {@code regexp_}. */
  private static final Set<String> READ_BY_LETTERS = Set.of("upper", "lower", "initcap", "casefold", "substring",
      "similar_to_escape");

  /** Aggregates of PostgreSQL that the language does not have: refused with {@code 0A000}, not reported as unknown functions. */
  private static final java.util.Set<String> UNSUPPORTED_AGGREGATES = java.util.Set.of("mode", "percentile_cont",
      "percentile_disc");

  /** Whether the expression has an aggregate function call anywhere in it. */
  public static boolean containsAggregate(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && isAggregate(call))
      return true;
    for (final Expression child : children(expression))
      if (containsAggregate(child))
        return true;
    return false;
  }

  /** The condition with these terms after it, {@code null} for none at all. */
  public static Expression and(final Expression condition, final List<Expression> terms) {
    Expression all = condition;
    for (final Expression term : terms)
      all = all == null ? term : new Expression.BinaryOp(term.position(), Expression.BinaryOperator.AND, all, term);
    return all;
  }

  /** The direct sub-expressions of an expression. */
  public static List<Expression> children(final Expression expression) {
    final List<Expression> out = new ArrayList<>();
    switch (expression) {
    case Expression.UnaryOp e -> out.add(e.operand());
    case Expression.BinaryOp e -> {
      out.add(e.left());
      out.add(e.right());
    }
    case Expression.Subscript e -> {
      out.add(e.base());
      if (e.index() != null)
        out.add(e.index());
      if (e.upper() != null)
        out.add(e.upper());
    }
    case Expression.IsNull e -> out.add(e.operand());
    case Expression.BooleanTest e -> out.add(e.operand());
    case Expression.InList e -> {
      out.add(e.operand());
      out.addAll(e.values());
    }
    case Expression.InSubquery e -> out.add(e.operand());
    case Expression.Quantified e -> {
      out.add(e.operand());
      out.add(e.array());
    }
    case Expression.Exists e -> collectReferences(e.query(), out);
    case Expression.Between e -> {
      out.add(e.operand());
      out.add(e.low());
      out.add(e.high());
    }
    case Expression.Like e -> {
      out.add(e.operand());
      out.add(e.pattern());
      if (e.escape() != null)
        out.add(e.escape());
    }
    case Expression.Case e -> {
      if (e.operand() != null)
        out.add(e.operand());
      for (final Expression.WhenClause when : e.whens()) {
        out.add(when.condition());
        out.add(when.result());
      }
      if (e.otherwise() != null)
        out.add(e.otherwise());
    }
    case Expression.Cast e -> out.add(e.operand());
    case Expression.FunctionCall e -> {
      out.addAll(e.args());
      for (final SortItem sort : e.orderBy())
        out.add(sort.expression());
      if (e.filter() != null)
        out.add(e.filter());
      // the window of OVER may hold aggregates of the query: rank() OVER (ORDER BY count(*))
      if (e.over() != null) {
        out.addAll(e.over().partitionBy());
        for (final SortItem sort : e.over().orderBy())
          out.add(sort.expression());
      }
    }
    case Expression.ArrayConstructor e -> out.addAll(e.elements());
    case Expression.SpecialFunction e -> out.addAll(e.args());
    default -> {
    }
    }
    return out;
  }

  /** Every column reference in a query, at any depth: the ones a correlated subquery can read from the query around it are among them. */
  private static void collectReferences(final Statement query, final List<Expression> out) {
    switch (query) {
    case SelectStatement select -> {
      for (final Expression key : select.distinctOn())
        collectReferences(key, out);
      for (final SelectItem item : select.items())
        if (item instanceof SelectItem.Projection projection)
          collectReferences(projection.expression(), out);
      for (final TableReference from : select.from())
        collectReferences(from, out);
      if (select.where() != null)
        collectReferences(select.where(), out);
      for (final Expression group : select.groupBy())
        collectReferences(group, out);
      if (select.having() != null)
        collectReferences(select.having(), out);
      for (final SortItem sort : select.orderBy())
        collectReferences(sort.expression(), out);
    }
    case SetOperationStatement set -> {
      collectReferences(set.left(), out);
      collectReferences(set.right(), out);
      for (final SortItem sort : set.orderBy())
        collectReferences(sort.expression(), out);
    }
    case WithStatement with -> {
      for (final WithStatement.Cte cte : with.ctes())
        collectReferences(cte.query(), out);
      collectReferences(with.body(), out);
    }
    default -> {
    }
    }
  }

  private static void collectReferences(final TableReference from, final List<Expression> out) {
    switch (from) {
    case TableReference.Join join -> {
      collectReferences(join.left(), out);
      collectReferences(join.right(), out);
      if (join.condition() != null)
        collectReferences(join.condition(), out);
    }
    case TableReference.Subquery subquery -> collectReferences(subquery.query(), out);
    case TableReference.Function function -> collectReferences((Expression) function.call(), out);
    default -> {
    }
    }
  }

  /** Whether an expression names a column or has a subquery, which may name one (fork issue #243). */
  public static boolean readsColumns(final Expression expression) {
    if (expression instanceof Expression.ColumnRef || expression instanceof Expression.Exists
        || expression instanceof Expression.ScalarSubquery || expression instanceof Expression.InSubquery)
      return true;
    for (final Expression child : children(expression))
      if (readsColumns(child))
        return true;
    return false;
  }

  private static void collectReferences(final Expression expression, final List<Expression> out) {
    if (expression instanceof Expression.ColumnRef)
      out.add(expression);
    else
      for (final Expression child : children(expression))
        collectReferences(child, out);
  }

  // ---- constants and parameters ----

  private Evaluable integerLiteral(final Expression.IntegerLiteral literal) {
    final BigInteger value = literal.value();
    if (value.bitLength() <= 31)
      return new Evaluable.Constant(PgType.INT4, value.intValue());
    if (value.bitLength() <= 63)
      return new Evaluable.Constant(PgType.INT8, value.longValue());
    return new Evaluable.Constant(PgType.NUMERIC, new BigDecimal(value));
  }

  private Evaluable parameter(final Expression.ParameterRef reference) {
    if (parameters.isDescribing())
      return parameters.describedParameter(reference.index());
    final Object value = parameters.get(reference.index());
    // a value of a parameter whose type the client did not declare is typed by the expression it is in, as a string literal is
    if (value instanceof UnknownText unknown)
      return new Evaluable.Constant(PgType.UNKNOWN, unknown.text());
    if (value instanceof VarcharText varchar)
      return new Evaluable.Constant(PgType.VARCHAR, varchar.text());
    if (value instanceof ObjectText object)
      return new Evaluable.Constant(PgType.TEXT, object.name(), null, object.typeName());
    if (value instanceof EnumArray labels) {
      final EnumTypes enumType = scope.enumType(labels.type());
      if (enumType == null)
        throw PostgreSQLEvaluationException.unsupported("The type " + labels.type() + "[] is not supported in this place");
      return new Evaluable.Constant(PgType.ARRAY, enumLabels(labels.value(), enumType), null, ValueInput.enumArrayType(enumType.name()));
    }
    final PgType type = PgType.ofJavaValue(value);
    if (type == null)
      throw PostgreSQLEvaluationException.unsupported("The postgresql language has no type for the value of parameter $"
          + reference.index() + missingType(value) + ": send it as text");
    return new Evaluable.Constant(type, Casts.fromEngine(value, type));
  }

  /** The name PostgreSQL gives the type of a value that the language has no type for, in parentheses, when it is known. */
  static String missingType(final Object value) {
    if (value instanceof java.time.LocalTime)
      return " (time)";
    if (value instanceof java.time.OffsetTime)
      return " (time with time zone)";
    if (value instanceof java.util.UUID)
      return " (uuid)";
    if (value instanceof java.time.temporal.TemporalAmount || value instanceof com.arcadedb.query.opencypher.temporal.CypherDuration)
      return " (interval)";
    return "";
  }

  // ---- implicit casts ----

  private static int rank(final PgType type) {
    return switch (type) {
      case INT2 -> 1;
      case INT4 -> 2;
      case INT8 -> 3;
      case NUMERIC -> 4;
      case FLOAT4 -> 5;
      case FLOAT8 -> 6;
      default -> 0;
    };
  }

  /** An untyped literal as a value of the type of the column it is compared with; any other expression as it is. */
  public static Evaluable untypedAs(final Evaluable expression, final PgType target) {
    return expression instanceof Evaluable.Constant constant && constant.type() == PgType.UNKNOWN && constant.value() instanceof String
        ? implicit(expression, target) : expression;
  }

  /** A constant that has an implicit cast to {@code target}, as a value of it. */
  public static Evaluable constantAs(final Evaluable constant, final PgType target) {
    return implicit(constant, target);
  }

  /** The expression converted to {@code target} by an implicit cast, or {@code null} when there is none. */
  private static Evaluable implicit(final Evaluable expression, final PgType target) {
    final PgType from = expression.type();
    if (from == target)
      return expression;
    if (from == PgType.UNKNOWN) {
      if (!(expression instanceof Evaluable.Constant constant))
        return null;
      inferParameter(constant, target);
      if (constant.value() == null)
        return new Evaluable.Constant(target, null);
      return new Evaluable.Constant(target, Casts.parse((String) constant.value(), target));
    }
    if (from.isString() && target.isString())
      return expression;
    if (from.isText() && target.isText()) {
      final Evaluable.RowFunction converted = row -> Casts.cast(expression.eval(row), from, target, null);
      return expression.isConstant() ? new Evaluable.Constant(target, converted.apply(null)) : Evaluable.Node.pure(target, converted, expression);
    }
    if (from.isNumber() && target.isNumber() && rank(from) < rank(target))
      return Evaluable.Node.pure(target, row -> Numbers.widen(expression.eval(row), target), expression);
    if (from == PgType.DATE && target == PgType.TIMESTAMP || target == PgType.TIMESTAMPTZ && from.isDateTime())
      // a timestamptz is read in the time zone of the session, which only the thread of the statement knows
      return target == PgType.TIMESTAMPTZ
          ? new Evaluable.Node(target, row -> Casts.cast(expression.eval(row), from, target, null), expression)
          : Evaluable.Node.pure(target, row -> Casts.cast(expression.eval(row), from, target, null), expression);
    return null;
  }

  private static Evaluable require(final Evaluable expression, final PgType target, final String function,
      final Evaluable... arguments) {
    final Evaluable converted = implicit(expression, target);
    if (converted == null)
      throw PostgreSQLEvaluationException.noFunction(function, types(arguments));
    return converted;
  }

  private static PgType[] types(final Evaluable... arguments) {
    final PgType[] types = new PgType[arguments.length];
    for (int i = 0; i < arguments.length; i++)
      types[i] = arguments[i].type();
    return types;
  }

  /** The type that {@code select_common_type} gives the branches of a {@code CASE} and the like. */
  private static PgType commonType(final List<Evaluable> items, final String what) {
    PgType result = null;
    String enumName = null;
    for (final Evaluable item : items) {
      final PgType type = item.type();
      if (type == PgType.UNKNOWN)
        continue;
      // a parameter known to be an enum and not of which one takes the type of the others
      if (type == PgType.ENUM && !isUnnamedEnum(item)) {
        // two enum types are two types: their positions say nothing about each other
        if (enumName != null && !enumName.equals(item.typeName()))
          throw new PostgreSQLEvaluationException("42846",
              what + " could not convert type " + item.typeName() + " to " + enumName);
        enumName = item.typeName();
      }
      if (result == null || result == type)
        result = type;
      else if (result.isNumber() && type.isNumber())
        result = rank(type) > rank(result) ? type : result;
      else if (result.isText() && type.isText())
        // a character(n) converts to the other two and back, so the first of them stays, as in PostgreSQL
        result = result == PgType.BPCHAR || type == PgType.BPCHAR ? result : PgType.TEXT;
      else if (result.isDateTime() && type.isDateTime())
        result = PgType.commonDateTime(result, type);
      else if (result == PgType.JSON && type == PgType.JSONB || result == PgType.JSONB && type == PgType.JSON)
        // one category in PostgreSQL, without an implicit cast between them
        throw new PostgreSQLEvaluationException("42846",
            what + " could not convert type " + type.displayName() + " to " + result.displayName());
      else
        throw PostgreSQLEvaluationException.mismatch(
            what + " types " + result.displayName() + " and " + type.displayName() + " cannot be matched");
    }
    return result == null ? PgType.TEXT : result;
  }

  private List<Evaluable> coerceAll(final List<Evaluable> items, final PgType type, final String what) {
    final PgType element = type == PgType.ARRAY ? elementOfArrays(items, what) : null;
    final EnumTypes arrayLabels = type != PgType.ARRAY || scope.legacyEnumSubscripts() ? null : items.stream()
        .filter(item -> item.type() == PgType.ARRAY && ValueInput.isEnumArray(item.typeName())).findFirst()
        .map(item -> scope.enumType(ValueInput.enumElement(item.typeName()))).orElse(null);
    // an untyped literal beside an enum is a label of that enum
    final EnumTypes enumType = type != PgType.ENUM ? null : items.stream()
        .filter(item -> item.type() == PgType.ENUM && !isUnnamedEnum(item)).findFirst()
        .map(item -> scope.enumType(item.typeName())).orElse(null);
    final List<Evaluable> out = new ArrayList<>(items.size());
    for (final Evaluable item : items) {
      if (enumType != null && item.type() == PgType.UNKNOWN && item instanceof Evaluable.Constant constant) {
        inferParameter(constant, PgType.ENUM);
        final Evaluable label = enumOf(constant, enumType);
        if (label != null) {
          out.add(label);
          continue;
        }
      }
      if (type == PgType.ARRAY && scope.legacyEnumSubscripts() && ValueInput.isEnumArray(item.typeName())) {
        // A stored CASE or COALESCE must give both the enum branch and an untyped fallback the old text[] type.
        out.add(new Evaluable.Node(PgType.ARRAY, "_text", row -> elements(item.eval(row), PgType.TEXT), item));
        continue;
      }
      // a literal among arrays is an array of the same elements, as in coalesce(array_agg(id), '{}')
      if (arrayLabels != null && item.type() == PgType.UNKNOWN) {
        out.add(enumArrayCast(item, arrayLabels));
        continue;
      }
      // Projecting an empty or all-null parameter leaves only the generic array type on the subquery slot.
      if (arrayLabels != null && item.type() == PgType.ARRAY && PgType.ARRAY.typeName().equals(item.typeName())) {
        out.add(new Evaluable.Node(PgType.ARRAY, ValueInput.enumArrayType(arrayLabels.name()),
            row -> enumLabels(item.eval(row), arrayLabels), item));
        continue;
      }
      final Evaluable converted = element != null && item.type() == PgType.UNKNOWN ? arrayOfUntyped(item, element)
          : implicit(item, type);
      if (converted == null)
        throw PostgreSQLEvaluationException.mismatch(
            what + " types " + type.displayName() + " and " + item.type().displayName() + " cannot be matched");
      out.add(converted);
    }
    return out;
  }

  /** The element type of the arrays among the branches, {@code null} when none says it; two that differ do not match. */
  private PgType elementOfArrays(final List<Evaluable> items, final String what) {
    PgType element = null;
    String name = null;
    for (final Evaluable item : items) {
      if (item.type() != PgType.ARRAY)
        continue;
      // A stored text[] slot lacks the catalog spelling _text. It still cannot supply EnumValues.
      final PgType found = ValueInput.elementType(item.typeName());
      if (found == null && (scope.legacyEnumSubscripts() || PgType.ARRAY.typeName().equals(item.typeName())))
        continue;
      if (name != null && differentEnumArrays(name, item.typeName()))
        throw PostgreSQLEvaluationException.mismatch(
            what + " types " + ValueInput.shownType(name) + " and " + ValueInput.shownType(item.typeName()) + " cannot be matched");
      name = item.typeName();
      if (found == null)
        continue;
      if (element != null && element != found && !(element.isString() && found.isString()))
        throw PostgreSQLEvaluationException.mismatch(what + " types " + element.displayName() + "[] and " + found.displayName()
            + "[] cannot be matched");
      if (element == null)
        element = found;
    }
    return element;
  }

  /** Whether one of the two names an array of enum labels and the other another type of array. */
  private static boolean differentEnumArrays(final String left, final String right) {
    return (ValueInput.isEnumArray(left) || ValueInput.isEnumArray(right)) && !left.equals(right);
  }

  /** The object type that every branch but a {@code NULL} has, {@code null} when there is none. */
  private static String sharedObjectKind(final List<Evaluable> branches) {
    String shared = null;
    for (final Evaluable branch : branches) {
      if (branch instanceof Evaluable.Constant constant && constant.value() == null && constant.parameter() == null)
        continue;
      final String kind = objectKind(branch);
      if (kind == null || shared != null && !shared.equals(kind))
        return null;
      shared = kind;
    }
    return shared;
  }

  /** The name of the type of a {@code CASE} or {@code COALESCE}, which for an array says the element type. */
  private String branchTypeName(final PgType type, final List<Evaluable> branches) {
    final String kind = sharedObjectKind(branches);
    if (kind != null)
      return kind;
    final PgType element = type == PgType.ARRAY ? elementOfArrays(branches, "CASE") : null;
    if (type == PgType.ENUM)
      return branches.stream().filter(branch -> branch.type() == PgType.ENUM && !isUnnamedEnum(branch)).map(Evaluable::typeName).findFirst().orElse("enum");
    if (type == PgType.ARRAY && !scope.legacyEnumSubscripts())
      for (final Evaluable branch : branches)
        if (branch.type() == PgType.ARRAY && ValueInput.isEnumArray(branch.typeName()))
          return branch.typeName();
    return element == null ? type.typeName() : "_" + element.typeName();
  }

  // ---- operators ----

  private Evaluable unary(final Expression.UnaryOp e) {
    final Evaluable operand = compile(e.operand());
    switch (e.operator()) {
    case NOT: {
      return negate(booleanOperand(operand, "NOT"));
    }
    case MINUS: {
      final PgType type = operand.type();
      if ("oid".equals(objectKind(operand)))
        throw new PostgreSQLEvaluationException("42883", "operator does not exist: - oid");
      if (type == PgType.INTERVAL)
        return intervalNode(operand, new Evaluable.Constant(PgType.INTERVAL, PgInterval.ZERO),
            (value, unused) -> ((PgInterval) value).opposite());
      if (!type.isNumber())
        throw PostgreSQLEvaluationException.noOperator("-", type);
      return Evaluable.Node.pure(type, row -> {
        final Object value = operand.eval(row);
        return value == null ? null : Numbers.negate(type, value);
      }, operand);
    }
    case COLLATE_C, COLLATE_POSIX, COLLATE_UCS_BASIC, COLLATE_DEFAULT: {
      // the value and the order are those of the operand: text has this order anyway (fork issue 924)
      final PgType type = operand.type();
      if (type == PgType.ARRAY)
        throw PostgreSQLEvaluationException.unsupported("COLLATE on an array is not supported");
      if (type != PgType.UNKNOWN && !type.isText())
        throw new PostgreSQLEvaluationException("42804", "collations are not supported by type " + type.displayName());
      return operand;
    }
    case BIT_NOT: {
      final PgType type = operand.type();
      if (!type.isInteger())
        throw PostgreSQLEvaluationException.noOperator("~", type);
      return new Evaluable.Node(type, row -> {
        final Object value = operand.eval(row);
        return value == null ? null : Numbers.bitNot(type, value);
      }, operand);
    }
    default: {
      if (!operand.type().isNumber())
        throw PostgreSQLEvaluationException.noOperator("+", operand.type());
      return operand;
    }
    }
  }

  /**
   * {@code &}, {@code |}, {@code #}, {@code <<} and {@code >>} of the integer types: both sides of a bit operator are made the
   * wider of the two types, as PostgreSQL's implicit casts make them; the left side of a shift keeps its type, and the count is an
   * {@code integer}.
   */
  private Evaluable bitwise(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final String symbol = operator.symbol();
    final boolean shift = operator == Expression.BinaryOperator.SHIFT_LEFT || operator == Expression.BinaryOperator.SHIFT_RIGHT;
    PgType a = left.type();
    PgType b = right.type();
    // a literal in quotes takes the type of the other side; a shift count is an integer
    if (a == PgType.UNKNOWN && b != PgType.UNKNOWN)
      a = shift ? PgType.INT4 : b;
    if (b == PgType.UNKNOWN && a != PgType.UNKNOWN)
      b = shift ? PgType.INT4 : a;
    if (!a.isInteger() || !b.isInteger() || shift && b == PgType.INT8)
      throw PostgreSQLEvaluationException.noOperator(symbol, left.type(), right.type());
    final PgType type = shift ? a : Numbers.common(a, b);
    final Evaluable x = implicit(left, type);
    final Evaluable y = implicit(right, shift ? PgType.INT4 : type);
    return new Evaluable.Node(type, row -> {
      final Object p = x.eval(row);
      if (p == null)
        return null;
      final Object q = y.eval(row);
      if (q == null)
        return null;
      return Numbers.bitwise(operator, type, p, q);
    }, x, y);
  }

  private static Evaluable booleanOperand(final Evaluable operand, final String operator) {
    final Evaluable converted = implicit(operand, PgType.BOOL);
    if (converted == null)
      throw PostgreSQLEvaluationException.mismatch(
          "argument of " + operator + " must be type boolean, not type " + operand.type().displayName());
    return converted;
  }

  private Evaluable binary(final Expression.BinaryOp e) {
    final Expression.BinaryOperator operator = e.operator();
    if (e.left() instanceof Expression.UnaryOp left && left.operator().isCollation() && e.right() instanceof Expression.UnaryOp right
        && right.operator().isCollation() && left.operator() != right.operator())
      throw new PostgreSQLEvaluationException("42P21", "collation mismatch between explicit collations");
    if (operator == Expression.BinaryOperator.REGEX_MATCH || operator == Expression.BinaryOperator.REGEX_IMATCH
        || operator == Expression.BinaryOperator.NOT_REGEX_MATCH || operator == Expression.BinaryOperator.NOT_REGEX_IMATCH)
      refuseCollatedLetters("The operator " + operator.symbol(), e);
    switch (operator) {
    case AND:
    case OR: {
      final Evaluable left = booleanOperand(compile(e.left()), operator.symbol());
      final Evaluable right = booleanOperand(compile(e.right()), operator.symbol());
      final boolean and = operator == Expression.BinaryOperator.AND;
      // a constant that decides the answer does so wherever it is written: PostgreSQL folds it before it runs the query
      if (!left.isConstant() && right instanceof Evaluable.Constant constant && Boolean.valueOf(!and).equals(constant.value()))
        return right;
      return and ? new Evaluable.And(left, right) : new Evaluable.Or(left, right);
    }
    case EQUAL:
    case NOT_EQUAL:
    case LESS:
    case LESS_OR_EQUAL:
    case GREATER:
    case GREATER_OR_EQUAL:
    case IS_DISTINCT_FROM:
    case IS_NOT_DISTINCT_FROM:
      final int before = lookingAhead.size();
      final Evaluable compared = comparison(operator, e.left(), compile(e.left()), e.right(), compile(e.right()));
      return lookingAhead.size() == before ? compared
          : new SubqueryComparison(compared, List.copyOf(lookingAhead.subList(before, lookingAhead.size())));
    case CONCAT:
      return concat(compile(e.left()), compile(e.right()));
    case CONTAINS:
    case CONTAINED_BY:
    case OVERLAPS: {
      final Evaluable left = compile(e.left());
      final Evaluable right = compile(e.right());
      if (operator != Expression.BinaryOperator.OVERLAPS && (left.type() == PgType.JSONB || right.type() == PgType.JSONB))
        return jsonbContainment(operator, left, right);
      return arrayContainment(operator, left, right);
    }
    case JSON_FIELD:
    case JSON_FIELD_TEXT:
    case JSON_PATH:
    case JSON_PATH_TEXT:
      return jsonbAccess(operator, compile(e.left()), compile(e.right()));
    case JSON_DELETE_PATH:
      return jsonbDeletePath(compile(e.left()), compile(e.right()));
    case REGEX_MATCH:
    case REGEX_IMATCH:
    case NOT_REGEX_MATCH:
    case NOT_REGEX_IMATCH:
      return regexMatch(operator, compile(e.left()), compile(e.right()));
    case JSON_EXISTS:
    case JSON_EXISTS_ANY:
    case JSON_EXISTS_ALL:
      return jsonbExists(operator, compile(e.left()), compile(e.right()));
    case L2_DISTANCE:
    case COSINE_DISTANCE:
    case NEGATIVE_INNER_PRODUCT:
      return VectorDistance.of(operator, compile(e.left()), compile(e.right()));
    case BIT_AND:
    case BIT_OR:
    case BIT_XOR:
    case SHIFT_LEFT:
    case SHIFT_RIGHT: {
      final Evaluable first = compile(e.left());
      final Evaluable second = compile(e.right());
      if ("oid".equals(objectKind(first)) || "oid".equals(objectKind(second)))
        throw noObjectOperator(operator.symbol(), first, second);
      return bitwise(operator, first, second);
    }
    case ADD:
    case SUBTRACT:
    case MULTIPLY:
    case DIVIDE:
    case MODULO:
    case POWER:
      final Evaluable first = compile(e.left());
      final Evaluable second = compile(e.right());
      // an oid is held as a bigint and has no arithmetic
      if ("oid".equals(objectKind(first)) || "oid".equals(objectKind(second)))
        throw noObjectOperator(operator.symbol(), first, second);
      return arithmetic(operator, first, second);
    default:
      throw PostgreSQLEvaluationException.unsupported(
          "The operator " + operator.symbol() + " is not supported by the postgresql language yet");
    }
  }

  private Unified unify(final String operator, final Evaluable left, final Evaluable right) {
    final PgType a = left.type();
    final PgType b = right.type();
    if (objectKind(left) != null || objectKind(right) != null)
      return unifyObject(operator, left, right);
    if (a == PgType.ENUM || b == PgType.ENUM)
      return unifyEnum(operator, left, right);
    final PgType common;
    if (a == PgType.UNKNOWN && b == PgType.UNKNOWN)
      common = PgType.TEXT;
    else if (a == PgType.UNKNOWN)
      common = textual(b);
    else if (b == PgType.UNKNOWN || a == b)
      common = textual(a);
    else if (a.isNumber() && b.isNumber())
      common = Numbers.common(a, b);
    else if (a.isText() && b.isText())
      common = PgType.commonText(a, b);
    else if (a.isDateTime() && b.isDateTime())
      common = PgType.commonDateTime(a, b);
    else
      throw PostgreSQLEvaluationException.noOperator(operator, a, b);
    // json has no comparison operator in PostgreSQL
    if (common == PgType.JSON)
      throw PostgreSQLEvaluationException.noOperator(operator, a, b);
    if (!Comparison.isComparable(common))
      throw PostgreSQLEvaluationException.unsupported(
          "The operator " + operator + " is not supported for type " + common.displayName());
    return new Unified(common, implicit(left, common), implicit(right, common));
  }

  /**
   * An enum value compares with a value of its own type, and with a string constant or a parameter, which the input function of
   * the type reads ({@code 22P02} for a label it has not). Any other pair has no operator ({@code 42883}), as in PostgreSQL: not
   * {@code mood = text}, not two enum types (fork issue #492).
   */
  private Unified unifyEnum(final String operator, final Evaluable left, final Evaluable right) {
    final PgType a = left.type();
    final PgType b = right.type();
    if (a == PgType.ENUM && b == PgType.ENUM) {
      if (!left.typeName().equals(right.typeName()))
        throw PostgreSQLEvaluationException.noOperator(operator, a, b);
      return new Unified(PgType.ENUM, left, right);
    }
    final Evaluable typed = a == PgType.ENUM ? left : right;
    final Evaluable other = a == PgType.ENUM ? right : left;
    if (other.type() != PgType.UNKNOWN)
      throw PostgreSQLEvaluationException.noOperator(operator, a, b);
    final EnumTypes enumType = scope.enumType(typed.typeName());
    final Evaluable converted = enumType == null ? null : enumOf(other, enumType);
    if (converted == null)
      throw PostgreSQLEvaluationException.noOperator(operator, a, b);
    return a == PgType.ENUM ? new Unified(PgType.ENUM, left, converted) : new Unified(PgType.ENUM, converted, right);
  }

  /** A string constant of unknown type, or a parameter, read as a value of the enum type; {@code null} for anything else. */
  private static Evaluable enumOf(final Evaluable operand, final EnumTypes enumType) {
    if (!(operand instanceof Evaluable.Constant constant))
      return null;
    if (constant.value() == null)
      return new Evaluable.Constant(PgType.ENUM, null, null, enumType.name());
    if (!(constant.value() instanceof String label))
      return null;
    if (enumType.indexOf(label) < 0)
      throw PostgreSQLEvaluationException.invalidEnumLabel(label, enumType.name());
    return new Evaluable.Constant(PgType.ENUM, enumType.valueOf(label), null, enumType.name());
  }

  private static PgType textual(final PgType type) {
    return type == PgType.VARCHAR ? PgType.TEXT : type;
  }

  /**
   * {@link #comparison(Expression.BinaryOperator, Evaluable, Evaluable)} of two expressions as written: when a column of record
   * ids is compared with a number, which no operator does, the hint says what to compare instead (fork issue #241), and a text
   * that is no record id is an error (fork issue #240).
   */
  public Evaluable comparison(final Expression.BinaryOperator operator, final Expression leftExpression, final Evaluable left,
      final Expression rightExpression, final Evaluable right) {
    try {
      final Evaluable compared = comparison(operator, left, right);
      requireRecordId(leftExpression, rightExpression, right);
      requireRecordId(rightExpression, leftExpression, left);
      return compared;
    } catch (final PostgreSQLEvaluationException e) {
      String hint = null;
      if ("42883".equals(e.getSqlState())) {
        if (right.type().isNumber())
          hint = scope.recordIdHint(leftExpression, rightExpression);
        else if (left.type().isNumber())
          hint = scope.recordIdHint(rightExpression, leftExpression);
      }
      if (hint == null)
        throw e;
      throw PostgreSQLEvaluationException.withHint("42883", PostgreSQLError.Text.of(e.getMessage()).message(), hint);
    }
  }

  // ---- record ids ----

  /** {@link Scope#recordIdColumn} of an expression, or of what it casts to a text. */
  public String recordIdColumn(final Expression expression) {
    Expression read = expression;
    while (read instanceof Expression.Cast cast && cast.type().arrayDimensions() == 0) {
      final PgType target = PgType.byName(cast.type().name());
      if (target == null || !target.isString())
        break;
      read = cast.operand();
    }
    return scope.recordIdColumn(read);
  }

  /**
   * A text that the statement writes or binds and that a column of record ids is compared with has to be a record id: any other
   * text would match no row and say nothing (fork issue #240). A value that is read from a row is compared as it is.
   *
   * @param ids      the expression that can be a column of record ids
   * @param written  the expression it is compared with
   * @param compiled that expression, compiled
   */
  private void requireRecordId(final Expression ids, final Expression written, final Evaluable compiled) {
    if (!isWritten(written) || !compiled.isConstant())
      return;
    final String column = recordIdColumn(ids);
    if (column != null && compiled.eval(NO_ROW) instanceof String text && !RID.is(text))
      throw notARecordId(column, text);
  }

  /** Whether the value of the expression is in the statement or in its parameters: a literal, a parameter, or a cast of one. */
  private static boolean isWritten(final Expression expression) {
    return switch (expression) {
      case Expression.StringLiteral e -> true;
      case Expression.ParameterRef e -> true;
      case Expression.Cast e -> isWritten(e.operand());
      case Expression.ArrayConstructor e -> e.elements().stream().allMatch(ExpressionCompiler::isWritten);
      default -> false;
    };
  }

  private static PostgreSQLEvaluationException notARecordId(final String column, final String text) {
    return PostgreSQLEvaluationException.withHint("22P02", "invalid input syntax for type record id: \"" + text + "\"",
        column + " holds record ids, which look like '#12:3' (bucket and position): compare it with a record id that a query"
            + " returned, or name the row by another column of its table");
  }

  /** The comparison of two expressions, {@code operator} one of the six comparison operators. */
  public Evaluable comparison(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    if (left.type() == PgType.JSONB || right.type() == PgType.JSONB)
      return jsonbEquality(operator, left, right);
    if (left.type() == PgType.ARRAY || right.type() == PgType.ARRAY)
      return arrayComparison(operator, left, right);
    final Unified unified = unify(operator.symbol(), left, right);
    final PgType type = unified.type();
    final Evaluable l = unified.left();
    final Evaluable r = unified.right();
    if (operator == Expression.BinaryOperator.IS_DISTINCT_FROM || operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM) {
      // two NULLs are the same, a NULL and a value are not, and the answer is never NULL
      final boolean wantSame = operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM;
      return Evaluable.Node.pure(PgType.BOOL, row -> {
        final Object x = l.eval(row);
        final Object y = r.eval(row);
        final boolean same = x == null || y == null ? x == null && y == null : Comparison.compare(type, x, y) == 0;
        return same == wantSame;
      }, l, r);
    }
    return Evaluable.Node.pure(PgType.BOOL, row -> {
      final Object x = l.eval(row);
      if (x == null)
        return null;
      final Object y = r.eval(row);
      if (y == null)
        return null;
      final int order = Comparison.compare(type, x, y);
      return switch (operator) {
        case EQUAL -> order == 0;
        case NOT_EQUAL -> order != 0;
        case LESS -> order < 0;
        case LESS_OR_EQUAL -> order <= 0;
        case GREATER -> order > 0;
        default -> order >= 0;
      };
    }, l, r);
  }

  // ---- jsonb ----

  /** An operand of an operator of two {@code jsonb} values: one, or an operand of no type, which is read as one. */
  private static Evaluable jsonbOperand(final Evaluable operand, final String operator, final Evaluable left, final Evaluable right) {
    if (operand.type() == PgType.JSONB)
      return operand;
    final Evaluable converted = operand.type() == PgType.UNKNOWN ? implicit(operand, PgType.JSONB) : null;
    if (converted == null)
      throw PostgreSQLEvaluationException.noOperator(operator, left.type(), right.type());
    return converted;
  }

  /**
   * {@code =}, {@code <>} and {@code IS [NOT] DISTINCT FROM} of two {@code jsonb} values, equal as PostgreSQL has them
   * ({@link Jsonb#key}). The order of {@code jsonb} values is refused.
   */
  private static Evaluable jsonbEquality(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final Evaluable l = jsonbOperand(left, operator.symbol(), left, right);
    final Evaluable r = jsonbOperand(right, operator.symbol(), left, right);
    final boolean distinctness = operator == Expression.BinaryOperator.IS_DISTINCT_FROM
        || operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM;
    if (!distinctness && operator != Expression.BinaryOperator.EQUAL && operator != Expression.BinaryOperator.NOT_EQUAL)
      throw PostgreSQLEvaluationException.unsupported("The operator " + operator.symbol() + " is not supported for type jsonb");
    final boolean whenSame = operator == Expression.BinaryOperator.EQUAL || operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM;
    return new Evaluable.Node(PgType.BOOL, row -> {
      final Object x = l.eval(row);
      final Object y = r.eval(row);
      if (x == null || y == null)
        return distinctness ? (Object) ((x == null && y == null) == whenSame) : null;
      return Jsonb.equal(x, y) == whenSame;
    }, l, r);
  }

  /** {@code @>} and {@code <@} of two {@code jsonb} values. */
  private static Evaluable jsonbContainment(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final Evaluable l = jsonbOperand(left, operator.symbol(), left, right);
    final Evaluable r = jsonbOperand(right, operator.symbol(), left, right);
    final boolean reversed = operator == Expression.BinaryOperator.CONTAINED_BY;
    return strictCall(PgType.BOOL, new Evaluable[] { l, r },
        v -> reversed ? Jsonb.contains(v[1], v[0]) : Jsonb.contains(v[0], v[1]));
  }

  /**
   * {@code base[index]}: a member or an element of a {@code jsonb} value, as {@code ->} reads it (fork issue #289). PostgreSQL
   * subscripts arrays too: {@code arr[i]} is the element at a position counted from 1 and {@code NULL} outside the array; a slice
   * ({@code arr[1:2]}) is the part between two positions, clipped to the array (fork issue #488).
   */
  private Evaluable subscript(final Expression.Subscript e) {
    // an array has at most 6 dimensions, so PostgreSQL refuses more subscripts before it looks at what they read
    int subscripts = 0;
    Expression root = e;
    while (root instanceof Expression.Subscript inner) {
      subscripts++;
      root = inner.base();
    }
    if (subscripts > 6 && root != longSubscriptRoot) {
      // the outermost subscript looks at the root once for all the ones below it
      longSubscriptRoot = root;
      if (compile(root).type() == PgType.ARRAY)
        throw new PostgreSQLEvaluationException("54000",
            "number of array dimensions (" + subscripts + ") exceeds the maximum allowed (6)");
    }
    final Evaluable base = compile(e.base());
    if (e.slice())
      return slice(e, base);
    if (base.type() == PgType.JSONB || base.type() == PgType.UNKNOWN) {
      final Evaluable index = compile(e.index());
      // unlike ->, a subscript of a value that is no array answers NULL for a position
      if (base.type() == PgType.JSONB && (index.type() == PgType.INT2 || index.type() == PgType.INT4))
        return strictCall(PgType.JSONB, new Evaluable[] { base, index },
            v -> Jsonb.subscriptElement(v[0], ((Number) v[1]).longValue()));
      // a text subscript names a member of an object, and for an array the element at the integer it spells (fork issue #567)
      if (base.type() == PgType.JSONB && (index.type().isText() || index.type() == PgType.UNKNOWN)) {
        final Evaluable name = implicit(index, PgType.TEXT);
        if (name != null)
          return strictCall(PgType.JSONB, new Evaluable[] { base, name }, v -> Jsonb.subscriptName(v[0], (String) v[1]));
      }
      // a subscript of jsonb is an integer or a text: PostgreSQL has no implicit cast to either from another type
      if (base.type() == PgType.JSONB && index.type() != PgType.INT2 && index.type() != PgType.INT4 && !index.type().isText()
          && index.type() != PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42804", "subscript type " + index.type().displayName()
            + " is not supported. Hint: jsonb subscript must be coercible to either integer or text.");
      return jsonbAccess(Expression.BinaryOperator.JSON_FIELD, base, index);
    }
    if (base.type() == PgType.ARRAY) {
      // arr[i]: the element at a position counted from 1, NULL outside the array or for a NULL position (fork issue #488)
      // Like unnest, keep an enum label as a value of its declared type so comparisons use declaration order.
      final boolean labels = ValueInput.isEnumArray(base.typeName()) && !scope.legacyEnumSubscripts();
      final PgType element = labels ? PgType.ENUM : ValueInput.elementType(base.typeName());
      if (element == null)
        throw new PostgreSQLFeatureNotSupportedException("A subscript of this array is not supported by the postgresql language ("
            + e.position() + ")", "Select the whole array and read the element in your program, or use unnest");
      final Evaluable position = implicit(compile(e.index()), PgType.INT4);
      if (position == null)
        throw new PostgreSQLEvaluationException("42804", "array subscript must have type integer");
      final String elementName = ValueInput.elementTypeName(base.typeName(), element);
      final EnumTypes enumType = labels ? scope.enumType(elementName) : null;
      return new Evaluable.Node(element, elementName, row -> {
        final Object array = base.eval(row);
        final Object at = position.eval(row);
        if (array == null || at == null)
          return null;
        final List<Object> items = oneDimension("subscript", array, element);
        final int index = ((Number) at).intValue();
        final Object item = index >= 1 && index <= items.size() ? items.get(index - 1) : null;
        // A set operation may have read a literal as an array of strings.
        if (labels && item instanceof String label) {
          if (enumType == null || enumType.indexOf(label) < 0)
            throw PostgreSQLEvaluationException.invalidEnumLabel(label, elementName);
          return enumType.valueOf(label);
        }
        return item;
      }, base, position);
    }
    throw new PostgreSQLEvaluationException("42804",
        "cannot subscript type " + base.type().displayName() + " because it does not support subscripting");
  }

  /**
   * {@code ->} and {@code ->>} with the name of a member ({@code text}) or the index of an element ({@code integer}), and
   * {@code #>} and {@code #>>} with a path ({@code text[]}). The operators with the second {@code >} give text.
   */
  private Evaluable jsonbAccess(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final String symbol = operator.symbol();
    final PgType a = left.type();
    final PgType b = right.type();
    // an untyped operand on the left could be json as well as jsonb: PostgreSQL does not choose either
    if (a == PgType.UNKNOWN)
      throw new PostgreSQLEvaluationException("42725", "operator is not unique: unknown " + symbol + " " + b.displayName());
    if (a != PgType.JSONB)
      throw PostgreSQLEvaluationException.noOperator(symbol, a, b);
    final boolean text = operator == Expression.BinaryOperator.JSON_FIELD_TEXT
        || operator == Expression.BinaryOperator.JSON_PATH_TEXT;
    final PgType result = text ? PgType.TEXT : PgType.JSONB;
    if (operator == Expression.BinaryOperator.JSON_PATH || operator == Expression.BinaryOperator.JSON_PATH_TEXT) {
      final Evaluable steps = jsonbTextArray(symbol, right);
      if (steps == null)
        throw PostgreSQLEvaluationException.noOperator(symbol, a, b);
      return strictCall(result, new Evaluable[] { left, steps }, v -> {
        final Object found = Jsonb.path(v[0], elements(v[1], PgType.TEXT));
        return text ? Jsonb.asText(found) : found;
      });
    }
    if (b == PgType.INT2 || b == PgType.INT4)
      return strictCall(result, new Evaluable[] { left, right }, v -> {
        final Object found = Jsonb.element(v[0], ((Number) v[1]).longValue());
        return text ? Jsonb.asText(found) : found;
      });
    final Evaluable name = b.isText() || b == PgType.UNKNOWN ? implicit(right, PgType.TEXT) : null;
    if (name == null)
      throw PostgreSQLEvaluationException.noOperator(symbol, a, b);
    return strictCall(result, new Evaluable[] { left, name }, v -> {
      final Object found = Jsonb.field(v[0], (String) v[1]);
      return text ? Jsonb.asText(found) : found;
    });
  }

  /** {@code jsonb - text}, {@code jsonb - text[]} and {@code jsonb - integer}. */
  private Evaluable jsonbDelete(final Evaluable left, final Evaluable right) {
    final PgType b = right.type();
    if (b == PgType.INT2 || b == PgType.INT4)
      return strictCall(PgType.JSONB, new Evaluable[] { left, right },
          v -> Jsonb.deleteElement(v[0], ((Number) v[1]).longValue()));
    if (b == PgType.ARRAY) {
      final Evaluable names = jsonbTextArray("-", right);
      if (names != null)
        return strictCall(PgType.JSONB, new Evaluable[] { left, names },
            v -> Jsonb.delete(v[0], elements(v[1], PgType.TEXT)));
    }
    // an operand of no type is a name, the string category being the one PostgreSQL prefers
    final Evaluable name = b.isText() || b == PgType.UNKNOWN ? implicit(right, PgType.TEXT) : null;
    if (name == null)
      throw PostgreSQLEvaluationException.noOperator("-", left.type(), b);
    return strictCall(PgType.JSONB, new Evaluable[] { left, name }, v -> Jsonb.delete(v[0], List.of(v[1])));
  }

  /** {@code jsonb #- text[]}. */
  private Evaluable jsonbDeletePath(final Evaluable left, final Evaluable right) {
    final String symbol = Expression.BinaryOperator.JSON_DELETE_PATH.symbol();
    final Evaluable target = jsonbOperand(left, symbol, left, right);
    final Evaluable steps = jsonbTextArray(symbol, right);
    if (steps == null)
      throw PostgreSQLEvaluationException.noOperator(symbol, left.type(), right.type());
    return strictCall(PgType.JSONB, new Evaluable[] { target, steps },
        v -> Jsonb.deletePath(v[0], elements(v[1], PgType.TEXT)));
  }

  /**
   * {@code jsonb ? text}, {@code jsonb ?| text[]} and {@code jsonb ?& text[]}, which PostgreSQL defines by {@code jsonb_exists},
   * {@code jsonb_exists_any} and {@code jsonb_exists_all}: a {@code NULL} among the names says nothing.
   */
  private Evaluable jsonbExists(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final String symbol = operator.symbol();
    final PgType b = right.type();
    final Evaluable target = jsonbOperand(left, symbol, left, right);
    if (operator == Expression.BinaryOperator.JSON_EXISTS) {
      // an operand of no type is a name, the string category being the one PostgreSQL prefers
      final Evaluable name = b.isText() || b == PgType.UNKNOWN ? implicit(right, PgType.TEXT) : null;
      if (name == null)
        throw PostgreSQLEvaluationException.noOperator(symbol, left.type(), b);
      return strictCall(PgType.BOOL, new Evaluable[] { target, name }, v -> Jsonb.exists(v[0], (String) v[1]));
    }
    final Evaluable names = jsonbTextArray(symbol, right);
    if (names == null) {
      // an array of another element type is no text[]: 42883 by the names of the types, as jsonb ?& integer[]
      final PgType element = b == PgType.ARRAY ? declaredElement(right) : null;
      if (element != null)
        throw PostgreSQLEvaluationException.noOperator(symbol, PgType.JSONB.displayName(), element.displayName() + "[]");
      throw PostgreSQLEvaluationException.noOperator(symbol, left.type(), b);
    }
    final boolean all = operator == Expression.BinaryOperator.JSON_EXISTS_ALL;
    return strictCall(PgType.BOOL, new Evaluable[] { target, names }, v -> {
      for (final Object key : elements(v[1], PgType.TEXT))
        if (key != null && Jsonb.exists(v[0], (String) key) != all)
          return !all;
      return all;
    });
  }

  /** An argument of a function that makes JSON of any value; one of no type is {@code text}. */
  private static Evaluable jsonInput(final String function, final Evaluable argument) {
    final Evaluable typed = argument.type() == PgType.UNKNOWN ? implicit(argument, PgType.TEXT) : argument;
    if (typed.type() == PgType.VECTOR)
      throw PostgreSQLEvaluationException.unsupported(
          "The function " + function + " is not supported for a value of type " + typed.type().displayName());
    return typed;
  }

  /** {@code jsonb_build_object} and {@code jsonb_build_array}: SQL {@code NULL} is the JSON {@code null}. */
  private static Evaluable jsonbBuild(final String name, final Evaluable[] args) {
    final boolean object = name.endsWith("object");
    if (object && args.length % 2 != 0)
      throw new PostgreSQLEvaluationException("22023", "argument list must have even number of elements");
    final Evaluable[] values = new Evaluable[args.length];
    for (int i = 0; i < values.length; i++) {
      values[i] = jsonInput(name, args[i]);
      if (object && i % 2 == 0 && Json.isNoKey(values[i].type()))
        throw new PostgreSQLEvaluationException("22023", "key value must be scalar, not array, composite, or json");
    }
    return new Evaluable.Node(PgType.JSONB, row -> {
      // each argument is evaluated once: a key that is volatile (nextval) must not be read again for its name (fork issue #650)
      final List<Object> items = new ArrayList<>(values.length);
      final Object[] raw = new Object[values.length];
      for (int i = 0; i < values.length; i++) {
        final Object found = values[i].eval(row);
        raw[i] = found;
        items.add(found == null ? null : Jsonb.of(found, values[i].type(), values[i].typeName()));
      }
      if (!object)
        return items;
      final Map<String, Object> out = new LinkedHashMap<>();
      for (int i = 0; i < values.length; i += 2) {
        final Object key = raw[i];
        if (key == null)
          throw new PostgreSQLEvaluationException("22023", "argument " + (i + 1) + ": key must not be null");
        final PgType type = values[i].type();
        // a number or a boolean is named by its text, a date or a time as JSON writes it
        out.put(type.isNumber() || type == PgType.BOOL ? Casts.toText(key, type) : String.valueOf(items.get(i)),
            items.get(i + 1));
      }
      return out;
    }, values);
  }

  /** {@code json_build_object} and {@code json_build_array}: the text that PostgreSQL writes, SQL {@code NULL} as {@code null}. */
  private static Evaluable jsonBuild(final String name, final Evaluable[] args) {
    final boolean object = name.endsWith("object");
    if (object && args.length % 2 != 0)
      throw new PostgreSQLEvaluationException("22023", "argument list must have even number of elements");
    final Evaluable[] values = new Evaluable[args.length];
    for (int i = 0; i < values.length; i++) {
      values[i] = jsonInput(name, args[i]);
      if (object && i % 2 == 0 && Json.isNoKey(values[i].type()))
        throw new PostgreSQLEvaluationException("22023", "key value must be scalar, not array, composite, or json");
    }
    return new Evaluable.Node(PgType.JSON, row -> {
      final StringBuilder out = new StringBuilder().append(object ? '{' : '[');
      for (int i = 0; i < values.length; i++) {
        final Object found = values[i].eval(row);
        final boolean key = object && i % 2 == 0;
        if (i > 0 && (key || !object))
          out.append(", ");
        if (key) {
          if (found == null)
            throw new PostgreSQLEvaluationException("22004", "null value not allowed for object key");
          Json.appendKey(out, found, values[i].type(), values[i].typeName());
          out.append(" : ");
        } else
          Json.append(out, found, values[i].type(), values[i].typeName());
      }
      return new Json.Value(out.append(object ? '}' : ']').toString());
    }, values);
  }

  private Evaluable jsonbTextArray(final String operator, final Evaluable right) {
    final Evaluable names = textArray(right);
    if (names == null && ValueInput.isEnumArray(right.typeName()))
      throw PostgreSQLEvaluationException.noOperator(operator, PgType.JSONB.displayName(), ValueInput.shownType(right.typeName()));
    return names;
  }

  /** The operand as a {@code text[]}, also one of no type, or {@code null} when it is something else. */
  private Evaluable textArray(final Evaluable operand) {
    if (operand.type() == PgType.UNKNOWN)
      return arrayOfUntyped(operand, PgType.TEXT);
    if (operand.type() != PgType.ARRAY || ValueInput.isEnumArray(operand.typeName()) && !scope.legacyEnumSubscripts())
      return null;
    final PgType element = declaredElement(operand);
    return element == null || element.isString() ? operand : null;
  }

  /**
   * The functions of the SQL/JSON path language (fork issue #390), and those that the operators {@code @?} and {@code @@} call,
   * which are silent. A constant path is read when the statement is planned, so a text that is no path fails with no row too.
   */
  private Evaluable jsonbPath(final String name, final Evaluable[] args) {
    final boolean operator = name.endsWith("_opr");
    if (args.length < 2 || args.length > (operator ? 2 : 4))
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final String function = operator ? name.substring(0, name.length() - "_opr".length()) : name;
    final PgType[] wanted = { PgType.JSONB, PgType.TEXT, PgType.JSONB, PgType.BOOL };
    final Evaluable[] a = new Evaluable[args.length];
    for (int i = 0; i < a.length; i++)
      a[i] = i == 1 && args[i].type() == PgType.JSONPATH ? args[i] : require(args[i], wanted[i], name, args);
    final Function<String, JsonPath> read = a[1].type() == PgType.JSONPATH ? JsonPath::parseStored : JsonPath::parse;
    final JsonPath constant = a[1] instanceof Evaluable.Constant fixed && fixed.value() instanceof String text ? read.apply(text)
        : null;
    final PgType type = function.endsWith("_array") || function.endsWith("_first") ? PgType.JSONB : PgType.BOOL;
    return strictCall(type, a, v -> {
      final JsonPath path = constant != null ? constant : read.apply((String) v[1]);
      final Object vars = v.length > 2 ? v[2] : null;
      final boolean silent = operator || v.length > 3 && (Boolean) v[3];
      return switch (function) {
        case "jsonb_path_exists" -> path.exists(v[0], vars, silent);
        case "jsonb_path_match" -> path.match(v[0], vars, silent);
        case "jsonb_path_query_array" -> path.queryArray(v[0], vars, silent);
        default -> path.queryFirst(v[0], vars, silent);
      };
    });
  }

  /** The functions of {@code jsonb} that the language has. */
  private Evaluable jsonbFunction(final String name, final Evaluable[] args) {
    switch (name) {
    case "jsonb_typeof": {
      final Evaluable[] a = arguments(name, args, PgType.JSONB);
      return strictCall(PgType.TEXT, a, v -> Jsonb.typeOf(v[0]));
    }
    case "jsonb_array_length": {
      final Evaluable[] a = arguments(name, args, PgType.JSONB);
      return strictCall(PgType.INT4, a, v -> Jsonb.arrayLength(v[0]));
    }
    case "jsonb_exists": {
      final Evaluable[] a = arguments(name, args, PgType.JSONB, PgType.TEXT);
      return strictCall(PgType.BOOL, a, v -> Jsonb.exists(v[0], (String) v[1]));
    }
    case "jsonb_exists_any":
    case "jsonb_exists_all": {
      final Evaluable names = args.length == 2 ? textArray(args[1]) : null;
      if (names == null)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final boolean all = name.endsWith("_all");
      return strictCall(PgType.BOOL, new Evaluable[] { require(args[0], PgType.JSONB, name, args), names }, v -> {
        for (final Object key : elements(v[1], PgType.TEXT))
          // a NULL name says nothing; one name that is there decides _any, one that is not decides _all
          if (key != null && Jsonb.exists(v[0], (String) key) != all)
            return !all;
        return all;
      });
    }
    case "jsonb_build_object":
    case "jsonb_build_array":
      return jsonbBuild(name, args);
    case "to_jsonb": {
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      if (args[0].type() == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42804", "could not determine polymorphic type because input has type unknown");
      final Evaluable value = jsonInput(name, args[0]);
      return strictCall(PgType.JSONB, new Evaluable[] { value },
          v -> Jsonb.wrap(Jsonb.of(v[0], value.type(), value.typeName())));
    }
    case "jsonb_strip_nulls": {
      final Evaluable[] a = args.length == 2 ? arguments(name, args, PgType.JSONB, PgType.BOOL)
          : arguments(name, args, PgType.JSONB);
      return strictCall(PgType.JSONB, a, v -> Jsonb.stripNulls(v[0], v.length > 1 && (Boolean) v[1]));
    }
    case "jsonb_pretty": {
      final Evaluable[] a = arguments(name, args, PgType.JSONB);
      return strictCall(PgType.TEXT, a, v -> Jsonb.pretty(v[0]));
    }
    case "jsonb_path_exists", "jsonb_path_match", "jsonb_path_query_array", "jsonb_path_query_first", "jsonb_path_exists_opr",
         "jsonb_path_match_opr":
      return jsonbPath(name, args);
    case "jsonb_set": {
      final Evaluable steps = args.length == 3 || args.length == 4 ? textArray(args[1]) : null;
      if (steps == null)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable[] a = { require(args[0], PgType.JSONB, name, args), steps, require(args[2], PgType.JSONB, name, args),
          args.length == 4 ? require(args[3], PgType.BOOL, name, args) : new Evaluable.Constant(PgType.BOOL, Boolean.TRUE) };
      return strictCall(PgType.JSONB, a, v -> Jsonb.set(v[0], elements(v[1], PgType.TEXT), v[2], (Boolean) v[3]));
    }
    default: {
      // jsonb_extract_path and jsonb_extract_path_text, VARIADIC text
      if (args.length < 2)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable[] a = new Evaluable[args.length];
      a[0] = require(args[0], PgType.JSONB, name, args);
      for (int i = 1; i < a.length; i++)
        a[i] = require(args[i], PgType.TEXT, name, args);
      final boolean text = name.endsWith("_text");
      return strictCall(text ? PgType.TEXT : PgType.JSONB, a, v -> {
        final Object found = Jsonb.path(v[0], Arrays.asList(v).subList(1, v.length));
        return text ? Jsonb.asText(found) : found;
      });
    }
    }
  }

  // ---- arrays ----

  /** Two array operands and the one element type that they have. */
  private record ArrayPair(PgType element, Evaluable left, Evaluable right) {
  }

  /**
   * The operands of an operator that PostgreSQL defines for two arrays of one element type ({@code anyarray}): an operand of no type
   * (a literal, a parameter with no declared type) is an array of the type of the other one.
   */
  private ArrayPair arrayPair(final String operator, final Evaluable left, final Evaluable right) {
    if (ValueInput.isEnumArray(left.typeName()) || ValueInput.isEnumArray(right.typeName())) {
      final String name = ValueInput.isEnumArray(left.typeName()) ? left.typeName() : right.typeName();
      final EnumTypes labels = scope.enumType(ValueInput.enumElement(name));
      final boolean inferLeft = left.type() == PgType.UNKNOWN || untypedArray(left);
      final boolean inferRight = right.type() == PgType.UNKNOWN || untypedArray(right);
      if (labels == null || !inferLeft && !name.equals(left.typeName()) || !inferRight && !name.equals(right.typeName()))
        throw PostgreSQLEvaluationException.noOperator(operator, PostgreSQLEvaluationException.nameOf(left),
            PostgreSQLEvaluationException.nameOf(right));
      return new ArrayPair(PgType.ENUM, inferLeft ? enumArrayCast(left, labels) : left, inferRight ? enumArrayCast(right, labels) : right);
    }
    return plainArrayPair(operator, left, right);
  }

  // Empty and all-null inputs can take the other operand's type unless SQL or the Java component type already gives one.
  private static boolean untypedArray(final Evaluable value) {
    if (!(value instanceof Evaluable.Constant constant) || constant.type() != PgType.ARRAY || constant.arrayName() != null)
      return false;
    final Object raw = constant.value();
    final Class<?> component = raw == null ? null : raw.getClass().getComponentType();
    if (component != null && (component.isPrimitive() || elementTypeOfClass(component) != null))
      return false;
    final List<?> items = ValueInput.asList(raw);
    return items != null && items.stream().allMatch(item -> item == null || item == JSONObject.NULL);
  }

  private static ArrayPair plainArrayPair(final String operator, final Evaluable left, final Evaluable right) {
    final PgType a = left.type();
    final PgType b = right.type();
    if (a != PgType.ARRAY && a != PgType.UNKNOWN || b != PgType.ARRAY && b != PgType.UNKNOWN)
      throw PostgreSQLEvaluationException.noOperator(operator, a, b);
    // A stored expression has the DDL spelling text[]. Resolve it here without retyping the column for JSON or assignment.
    final PgType first = a == PgType.ARRAY && "text[]".equals(left.typeName()) ? PgType.TEXT : declaredElement(left);
    final PgType second = b == PgType.ARRAY && "text[]".equals(right.typeName()) ? PgType.TEXT : declaredElement(right);
    if (first != null && second != null && textual(first) != textual(second))
      throw PostgreSQLEvaluationException.noOperator(operator, first.displayName() + "[]", second.displayName() + "[]");
    PgType element = first != null ? textual(first) : second != null ? textual(second) : null;
    if (element == null) {
      if (a == PgType.UNKNOWN && b == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42725", "operator is not unique: unknown " + operator + " unknown");
      element = PgType.TEXT;
    }
    if (!ValueInput.isElementType(element) || !Comparison.isComparable(element))
      throw PostgreSQLEvaluationException.unsupported(
          "The operator " + operator + " on arrays of " + element.displayName() + " is not supported");
    return new ArrayPair(element, a == PgType.UNKNOWN ? arrayOfUntyped(left, element) : left,
        b == PgType.UNKNOWN ? arrayOfUntyped(right, element) : right);
  }

  /** The element type that an array says it has, {@code null} for an operand of no type or an empty bound array. */
  static PgType declaredElement(final Evaluable array) {
    if (array.type() != PgType.ARRAY)
      return null;
    final PgType named = ValueInput.elementType(array.typeName());
    if (named != null)
      return named;
    if (array instanceof Evaluable.Constant constant)
      return elementTypeOfValues(constant.value());
    throw PostgreSQLEvaluationException.unsupported(
        "The element type of this array is not known to the language: cast it, as in x::text[]");
  }

  /**
   * The comparisons and {@code IS [NOT] DISTINCT FROM} of two arrays, in the order of PostgreSQL's {@code array_cmp}: the first
   * elements that differ decide, a {@code NULL} element is equal to a {@code NULL} element and above every value, and of two arrays
   * that agree as far as the shorter one goes, that one is first.
   */
  private Evaluable arrayComparison(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final boolean distinctness = operator == Expression.BinaryOperator.IS_DISTINCT_FROM
        || operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM;
    // The old compiler refused enum array comparisons. Its text fallback can return strings for slices, not EnumValues.
    if (scope.legacyEnumSubscripts() && (ValueInput.isEnumArray(left.typeName()) || ValueInput.isEnumArray(right.typeName())))
      throw PostgreSQLEvaluationException.unsupported(
          "An enum array comparison requires typed elements. Hint: Cast subscripts used as text to text explicitly");
    final ArrayPair pair = arrayPair(operator.symbol(), left, right);
    return new Evaluable.Node(PgType.BOOL, row -> {
      final List<Object> x = elements(pair.left().eval(row), pair.element());
      final List<Object> y = elements(pair.right().eval(row), pair.element());
      if (x == null || y == null)
        return distinctness ? (Object) ((x == null && y == null) == (operator == Expression.BinaryOperator.IS_NOT_DISTINCT_FROM))
            : null;
      final int order = pair.element() == PgType.ENUM ? enumArrayOrder(x, y) : order(x, y, pair.element());
      return switch (operator) {
        case EQUAL, IS_NOT_DISTINCT_FROM -> order == 0;
        case NOT_EQUAL, IS_DISTINCT_FROM -> order != 0;
        case LESS -> order < 0;
        case LESS_OR_EQUAL -> order <= 0;
        case GREATER -> order > 0;
        case GREATER_OR_EQUAL -> order >= 0;
        default -> throw new IllegalStateException("Not a comparison: " + operator);
      };
    }, pair.left(), pair.right());
  }

  /** PostgreSQL compares elements in storage order, then the number of dimensions, then their lengths. */
  private static int enumArrayOrder(final List<Object> x, final List<Object> y) {
    final boolean xNested = !x.isEmpty() && x.getFirst() instanceof List;
    final boolean yNested = !y.isEmpty() && y.getFirst() instanceof List;
    final int labels = order(xNested ? flattenLabels(x) : x, yNested ? flattenLabels(y) : y, PgType.ENUM);
    if (labels != 0)
      return labels;
    // At most two dimensions with lower bound one. Equal item counts and first lengths imply equal second lengths.
    return xNested != yNested ? Boolean.compare(xNested, yNested) : Integer.compare(x.size(), y.size());
  }

  private static int order(final List<Object> x, final List<Object> y, final PgType element) {
    for (int i = 0; i < Math.min(x.size(), y.size()); i++) {
      final Object p = x.get(i);
      final Object q = y.get(i);
      final int order = p == null || q == null ? Boolean.compare(p == null, q == null) : Comparison.compare(element, p, q);
      if (order != 0)
        return order;
    }
    return Integer.compare(x.size(), y.size());
  }

  /**
   * {@code @>}, {@code <@} and {@code &&} of two arrays: {@code NULL} when an array is {@code NULL}. A {@code NULL} element is
   * equal to nothing, so an array that has one is contained in no array.
   */
  private Evaluable arrayContainment(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    // Older stored predicates compared the labels as text for containment, independently of enum ordering.
    final ArrayPair pair = scope.legacyEnumSubscripts() ? plainArrayPair(operator.symbol(), left, right)
        : arrayPair(operator.symbol(), left, right);
    return new Evaluable.Node(PgType.BOOL, row -> {
      final List<Object> x = scalarElements(pair.left().eval(row), pair.element());
      final List<Object> y = scalarElements(pair.right().eval(row), pair.element());
      if (x == null || y == null)
        return null;
      final boolean reversed = operator == Expression.BinaryOperator.CONTAINED_BY;
      final List<Object> holder = reversed ? y : x;
      final List<Object> wanted = reversed ? x : y;
      final boolean overlap = operator == Expression.BinaryOperator.OVERLAPS;
      for (final Object item : wanted)
        // one element that is held decides &&, one that is not decides @> and <@
        if (holds(holder, item, pair.element()) == overlap)
          return overlap;
      return !overlap;
    }, pair.left(), pair.right());
  }

  private static boolean holds(final List<Object> array, final Object value, final PgType element) {
    if (value == null)
      return false;
    for (final Object item : array)
      if (item != null && Comparison.compare(element, item, value) == 0)
        return true;
    return false;
  }

  private Evaluable concat(final Evaluable left, final Evaluable right) {
    final PgType a = left.type();
    final PgType b = right.type();
    // two jsonb values, or one and an operand of no type, are not concatenated as text: PostgreSQL merges them
    if (a == PgType.JSONB && (b == PgType.JSONB || b == PgType.UNKNOWN) || b == PgType.JSONB && a == PgType.UNKNOWN) {
      final Evaluable first = jsonbOperand(left, "||", left, right);
      final Evaluable second = jsonbOperand(right, "||", left, right);
      return strictCall(PgType.JSONB, new Evaluable[] { first, second }, v -> Jsonb.concat(v[0], v[1]));
    }
    if (a == PgType.ARRAY || b == PgType.ARRAY)
      return arrayConcat(left, right);
    final boolean textLike = a.isText() || a == PgType.UNKNOWN || b.isText() || b == PgType.UNKNOWN;
    if (!textLike)
      throw PostgreSQLEvaluationException.noOperator("||", a, b);
    final Evaluable l = asText(left);
    final Evaluable r = asText(right);
    return new Evaluable.Node(PgType.TEXT, row -> {
      final Object x = l.eval(row);
      if (x == null)
        return null;
      final Object y = r.eval(row);
      return y == null ? null : (String) x + (String) y;
    }, l, r).asPure();
  }

  /**
   * {@code ||} with an array on a side: PostgreSQL's {@code array_cat}, {@code array_append} and {@code array_prepend}. An operand of
   * no type beside an array is an array too, so {@code tags || 'x'} is a malformed array literal there and here. A {@code NULL} array
   * adds nothing ({@code NULL} when both are), and a {@code NULL} element is appended as one. The element types are the one of the
   * result, as {@code integer[] || bigint} is a {@code bigint[]}.
   */
  private Evaluable arrayConcat(final Evaluable leftSide, final Evaluable rightSide) {
    // there is no array of character(n), so one that is added is a text (fork issue #872). PostgreSQL makes the array one of
    // character when it is on the left, which shows its spaces
    final Evaluable left = shown(leftSide);
    final Evaluable right = rightSide.type() == PgType.BPCHAR ? implicit(rightSide, PgType.TEXT) : rightSide;
    final PgType a = left.type();
    final PgType b = right.type();
    final boolean leftArray = a == PgType.ARRAY || a == PgType.UNKNOWN;
    final boolean rightArray = b == PgType.ARRAY || b == PgType.UNKNOWN;
    if (a == PgType.ARRAY && b == PgType.ENUM || a == PgType.ENUM && b == PgType.ARRAY) {
      final Evaluable array = a == PgType.ARRAY ? left : right;
      final Evaluable item = a == PgType.ENUM ? left : right;
      if (!ValueInput.enumArrayType(item.typeName()).equals(array.typeName()))
        throw PostgreSQLEvaluationException.noOperator("||", PostgreSQLEvaluationException.nameOf(left),
            PostgreSQLEvaluationException.nameOf(right));
      return arrayFunction(a == PgType.ARRAY ? "array_append" : "array_prepend", new Evaluable[] { left, right });
    }
    if (a == PgType.ARRAY && b == PgType.ARRAY && differentEnumArrays(left.typeName(), right.typeName()))
      throw PostgreSQLEvaluationException.noOperator("||", PostgreSQLEvaluationException.nameOf(left),
          PostgreSQLEvaluationException.nameOf(right));
    if (!scope.legacyEnumSubscripts() && leftArray && rightArray && (ValueInput.isEnumArray(left.typeName()) || ValueInput.isEnumArray(right.typeName())))
      return arrayFunction("array_cat", new Evaluable[] { left, right });
    final PgType first = leftArray ? declaredElement(left) : a;
    final PgType second = rightArray ? declaredElement(right) : b;
    final PgType element;
    if (first == null || second == null)
      // a side that says no element type takes the one of the other
      element = first != null ? first : second != null ? second : PgType.TEXT;
    else if (first == second || first.isString() && second.isString())
      // of text and character varying, which convert both ways, PostgreSQL keeps the one on the left
      element = first;
    else if (first.isNumber() && second.isNumber())
      // PostgreSQL takes real beside an integer or a numeric here, where arithmetic takes double precision
      element = first.isFloat() && !second.isFloat() ? first
          : second.isFloat() && !first.isFloat() ? second : Numbers.common(first, second);
    else if (first.isDateTime() && second.isDateTime())
      element = PgType.commonDateTime(first, second);
    else
      throw PostgreSQLEvaluationException.noOperator("||", a == PgType.ARRAY ? first.displayName() + "[]" : a.displayName(),
          b == PgType.ARRAY ? second.displayName() + "[]" : b.displayName());
    if (!ValueInput.isElementType(element))
      throw PostgreSQLEvaluationException.unsupported(
          "The operator || on arrays of " + element.displayName() + " is not supported");
    final Evaluable x = concatSide(left, leftArray, first, element);
    final Evaluable y = concatSide(right, rightArray, second, element);
    if (x == null || y == null)
      throw PostgreSQLEvaluationException.noOperator("||", a, b);
    return new Evaluable.Node(PgType.ARRAY, "_" + element.typeName(), row -> {
      final List<Object> head = leftArray ? converted(x.eval(row), first, element) : Arrays.asList(new Object[] { x.eval(row) });
      final List<Object> tail = rightArray ? converted(y.eval(row), second, element) : Arrays.asList(new Object[] { y.eval(row) });
      if (head == null)
        return tail;
      if (tail == null)
        return head;
      final List<Object> out = new ArrayList<>(head.size() + tail.size());
      out.addAll(head);
      out.addAll(tail);
      return out;
    }, x, y);
  }

  /** One side of an array {@code ||}: an array as it is, or an element converted to the element type of the result. */
  private static Evaluable concatSide(final Evaluable side, final boolean array, final PgType own, final PgType element) {
    if (!array)
      return implicit(side, element);
    return side.type() == PgType.UNKNOWN ? arrayOfUntyped(side, element) : side;
  }

  /**
   * The array argument of an array function. A literal beside an element of a known type is an array of that type, as PostgreSQL
   * resolves {@code anycompatiblearray}; the first literal of {@code array_cat} is one of the type of the second array, and of
   * {@code text} beside another literal.
   */
  private Evaluable literalArray(final String name, final Evaluable[] args, final int arrayAt) {
    final Evaluable array = args[arrayAt];
    if (array.type() == PgType.UNKNOWN && args.length == 2 && name.equals("array_cat")) {
      if (ValueInput.isEnumArray(args[1].typeName()))
        return enumArrayCast(array, scope.enumType(ValueInput.enumElement(args[1].typeName())));
      final PgType item = args[1].type() == PgType.UNKNOWN ? PgType.TEXT
          : args[1].type() == PgType.ARRAY ? ValueInput.elementType(args[1].typeName()) : null;
      return item == null ? array : arrayOfUntyped(array, item);
    }
    if (array.type() == PgType.UNKNOWN && args.length >= 2 && (name.equals("array_append") || name.equals("array_prepend")
        || name.equals("array_remove") || name.equals("array_position"))) {
      final PgType item = args[1 - arrayAt].type();
      if (item == PgType.ENUM) {
        final EnumTypes type = scope.enumType(args[1 - arrayAt].typeName());
        if (type != null)
          return enumArrayCast(array, type);
      }
      if (item != PgType.UNKNOWN && item != PgType.ARRAY && ValueInput.elementType("_" + item.typeName()) == item)
        return arrayOfUntyped(array, item);
    }
    return array;
  }

  /**
   * The functions of arrays of one dimension (fork issue #242). The array argument has to have a type: a string literal takes
   * it from the element beside it ({@link #literalArray}), and is {@code 42804} when nothing decides it. An array of two dimensions is refused when a row holds one.
   */
  private Evaluable arrayFunction(final String name, final Evaluable[] args) {
    final PgType text = PgType.TEXT;
    if (name.equals("string_to_array")) {
      if (args.length != 2 && args.length != 3)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable[] a = args.length == 2 ? arguments(name, args, text, text) : arguments(name, args, text, text, text);
      // the delimiter and the text of a NULL element may be NULL; the text may not
      return new Evaluable.Node(PgType.ARRAY, "_text", row -> {
        final String value = (String) a[0].eval(row);
        return value == null ? null
            : stringToArray(value, (String) a[1].eval(row), a.length > 2 ? (String) a[2].eval(row) : null);
      }, a);
    }
    final int arrayAt = name.equals("array_prepend") ? 1 : 0;
    if (args.length < 1 || arrayAt >= args.length)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable array = literalArray(name, args, arrayAt);
    if (array.type() == PgType.UNKNOWN)
      throw new PostgreSQLEvaluationException("42804", "could not determine polymorphic type because input has type unknown");
    if (array.type() != PgType.ARRAY)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final PgType element = ValueInput.elementType(array.typeName());
    if (element == null || element == PgType.ARRAY)
      throw PostgreSQLEvaluationException.unsupported("The function " + name + " of an array of " + array.typeName()
          + " is not supported by the postgresql language");
    final String arrayType = "_" + element.typeName();
    final PgType scalar = ValueInput.isEnumArray(array.typeName()) ? PgType.ENUM : element;
    switch (name) {
    case "cardinality": {
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return strictCall(PgType.INT4, args, v -> (scalar == PgType.ENUM ? scalarElements(v[0], scalar)
          : oneDimension(name, v[0], element)).size());
    }
    case "array_ndims": {
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return strictCall(PgType.INT4, args, v -> {
        final List<?> items = scalar == PgType.ENUM ? ValueInput.asList(v[0]) : oneDimension(name, v[0], element);
        return items.isEmpty() ? null : items.getFirst() instanceof List ? 2 : 1;
      });
    }
    case "array_dims": {
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return strictCall(PgType.TEXT, args, v -> {
        final List<?> items = scalar == PgType.ENUM ? ValueInput.asList(v[0]) : oneDimension(name, v[0], element);
        if (items.isEmpty())
          return null;
        return "[1:" + items.size() + "]" + (items.getFirst() instanceof List<?> nested ? "[1:" + nested.size() + "]" : "");
      });
    }
    case "array_length":
    case "array_upper":
    case "array_lower": {
      final Evaluable[] a = new Evaluable[] { array, args.length == 2 ? require(args[1], PgType.INT4, name, args) : null };
      if (args.length != 2)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return strictCall(PgType.INT4, a, v -> {
        final List<?> items = scalar == PgType.ENUM ? ValueInput.asList(v[0]) : oneDimension(name, v[0], element);
        final int dim = (Integer) v[1];
        if (items.isEmpty())
          return null;
        final int size = dim == 1 ? items.size() : dim == 2 && items.getFirst() instanceof List<?> nested ? nested.size() : 0;
        if (size == 0)
          return null;
        return name.equals("array_lower") ? 1 : size;
      });
    }
    case "array_to_string": {
      if (args.length != 2 && args.length != 3)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable separator = require(args[1], text, name, args);
      final Evaluable nulls = args.length == 3 ? require(args[2], text, name, args) : null;
      final Evaluable[] inputs = nulls == null ? new Evaluable[] { array, separator } : new Evaluable[] { array, separator, nulls };
      return new Evaluable.Node(text, row -> {
        final Object value = array.eval(row);
        final Object between = separator.eval(row);
        if (value == null || between == null)
          return null;
        final String forNull = nulls == null ? null : (String) nulls.eval(row);
        final StringBuilder out = new StringBuilder();
        boolean any = false;
        for (final Object item : scalar == PgType.ENUM ? scalarElements(value, scalar) : oneDimension(name, value, element)) {
          if (item == null && forNull == null)
            continue;
          if (any)
            out.append((String) between);
          out.append(item == null ? forNull : elementText(item, element));
          any = true;
        }
        return out.toString();
      }, inputs);
    }
    case "array_append":
    case "array_prepend":
    case "array_remove":
    case "array_position": {
      final int itemAt = arrayAt == 0 ? 1 : 0;
      if (args.length != 2 && !(name.equals("array_position") && args.length == 3))
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final EnumTypes labels = !scope.legacyEnumSubscripts() && ValueInput.isEnumArray(array.typeName())
          ? scope.enumType(ValueInput.enumElement(array.typeName())) : null;
      final Evaluable item;
      if (labels != null) {
        final Evaluable value = args[itemAt];
        if (isUnnamedEnum(value))
          item = new Evaluable.Constant(PgType.ENUM, null, null, labels.name());
        else if (value.type() == PgType.ENUM && labels.name().equals(value.typeName()))
          item = value;
        else if (value.type() == PgType.UNKNOWN && value instanceof Evaluable.Constant constant) {
          if (constant.parameter() != null)
            constant.parameter().inferObject(PgType.ENUM, labels.name());
          item = enumOf(value, labels);
        } else
          item = null;
        if (item == null)
          throw PostgreSQLEvaluationException.noCommonTypeFunction(name, args);
      } else
        item = require(args[itemAt], element, name, args);
      final Evaluable start = args.length == 3 ? require(args[2], PgType.INT4, name, args) : null;
      final Evaluable[] inputs = start == null ? new Evaluable[] { array, item } : new Evaluable[] { array, item, start };
      return new Evaluable.Node(name.equals("array_position") ? PgType.INT4 : PgType.ARRAY,
          name.equals("array_position") ? PgType.INT4.typeName() : labels != null ? array.typeName() : arrayType, row -> {
        final Object value = array.eval(row);
        final Object one = item.eval(row);
        if (value == null && !name.startsWith("array_append") && !name.equals("array_prepend"))
          return null;
        final List<Object> items = value == null ? new ArrayList<>()
            : labels != null ? enumLabels(value, labels) : new ArrayList<>(oneDimension(name, value, element));
        switch (name) {
        case "array_append" -> items.add(one);
        case "array_prepend" -> items.add(0, one);
        case "array_remove" -> items.removeIf(each -> sameElement(each, one));
        default -> {
          final Object from = start == null ? Integer.valueOf(1) : start.eval(row);
          if (from == null)
            throw new PostgreSQLEvaluationException("22004", "initial position must not be null");
          for (int i = Math.max((Integer) from, 1) - 1; i < items.size(); i++)
            if (sameElement(items.get(i), one))
              return i + 1;
          return null;
        }
        }
        return items;
      }, inputs);
    }
    case "array_cat": {
      if (args.length != 2)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final boolean labels = !scope.legacyEnumSubscripts() && ValueInput.isEnumArray(array.typeName());
      final Evaluable other = args[1].type() != PgType.UNKNOWN ? args[1] : labels
          ? enumArrayCast(args[1], scope.enumType(ValueInput.enumElement(array.typeName()))) : arrayOfUntyped(args[1], element);
      final PgType added = other.type() == PgType.ARRAY ? ValueInput.elementType(other.typeName()) : null;
      if (other.type() == PgType.ARRAY && differentEnumArrays(array.typeName(), other.typeName()))
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      if (added != element) {
        // anycompatiblearray: the elements take the type that || gives them
        if (added == null || !(element.isNumber() && added.isNumber() || element.isString() && added.isString()
            || element.isDateTime() && added.isDateTime()))
          throw PostgreSQLEvaluationException.noFunction(name, types(args));
        return arrayConcat(array, other);
      }
      final PgType itemType = labels ? PgType.ENUM : element;
      return new Evaluable.Node(PgType.ARRAY, labels ? array.typeName() : arrayType, row -> {
        final Object first = array.eval(row);
        final Object second = other.eval(row);
        if (first == null || second == null)
          return first == null ? second : first;
        final List<Object> items = new ArrayList<>(oneDimension(name, first, itemType));
        items.addAll(oneDimension(name, second, itemType));
        return items;
      }, array, other);
    }
    default:
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    }
  }

  /**
   * {@code string_to_array}: the parts of the text between the delimiters, each character for a {@code NULL} delimiter, the whole
   * text for an empty one, and no part of an empty text. A part equal to {@code nullText} is {@code NULL}.
   */
  private static List<Object> stringToArray(final String value, final String delimiter, final String nullText) {
    final List<Object> parts = new ArrayList<>();
    if (value.isEmpty())
      return parts;
    if (delimiter == null)
      value.codePoints().forEach(c -> parts.add(new String(Character.toChars(c))));
    else if (delimiter.isEmpty())
      parts.add(value);
    else
      for (int from = 0; ; ) {
        final int at = value.indexOf(delimiter, from);
        parts.add(value.substring(from, at < 0 ? value.length() : at));
        if (at < 0)
          break;
        from = at + delimiter.length();
      }
    if (nullText != null)
      parts.replaceAll(part -> nullText.equals(part) ? null : part);
    return parts;
  }

  /**
   * {@code arr[lower:upper]}: as PostgreSQL, positions count from 1 and both ends are included, a bound outside the array is cut to
   * it, an empty or reversed range gives the empty array, an omitted bound is the end of the array, and a NULL bound gives NULL.
   */
  private Evaluable slice(final Expression.Subscript e, final Evaluable base) {
    if (base.type() == PgType.JSONB)
      throw new PostgreSQLEvaluationException("42804", "jsonb subscript does not support slices");
    if (base.type() != PgType.ARRAY)
      throw new PostgreSQLEvaluationException("42804",
          "cannot subscript type " + base.type().displayName() + " because it does not support subscripting");
    if (e.base() instanceof Expression.Subscript)
      throw new PostgreSQLFeatureNotSupportedException("A subscript after a slice is not supported by the postgresql language ("
          + e.position() + ")", "Take the slice and the element in two steps, or use unnest");
    final PgType element = ValueInput.isEnumArray(base.typeName()) && !scope.legacyEnumSubscripts()
        ? PgType.ENUM : ValueInput.elementType(base.typeName());
    if (element == null)
      throw new PostgreSQLFeatureNotSupportedException("A slice of this array is not supported by the postgresql language ("
          + e.position() + ")", "Select the whole array and read the elements in your program, or use unnest");
    final Evaluable lower = e.index() == null ? null : implicit(compile(e.index()), PgType.INT4);
    final Evaluable upper = e.upper() == null ? null : implicit(compile(e.upper()), PgType.INT4);
    if (e.index() != null && lower == null || e.upper() != null && upper == null)
      throw new PostgreSQLEvaluationException("42804", "array subscript must have type integer");
    final List<Evaluable> children = new ArrayList<>();
    children.add(base);
    if (lower != null)
      children.add(lower);
    if (upper != null)
      children.add(upper);
    return new Evaluable.Node(PgType.ARRAY, base.typeName(), row -> {
      final Object array = base.eval(row);
      final Object from = lower == null ? Integer.valueOf(1) : lower.eval(row);
      final Object to = upper == null ? Integer.valueOf(Integer.MAX_VALUE) : upper.eval(row);
      if (array == null || from == null || to == null)
        return null;
      final List<Object> items = oneDimension("subscript", array, element);
      final long first = Math.max(1L, ((Number) from).longValue());
      final long last = Math.min(items.size(), ((Number) to).longValue());
      return first > last ? new ArrayList<Object>() : new ArrayList<>(items.subList((int) first - 1, (int) last));
    }, children.toArray(new Evaluable[0]));
  }

  /** The elements of an array of one dimension; an array of two dimensions is refused. */
  private static List<Object> oneDimension(final String function, final Object array, final PgType element) {
    final List<Object> items = elements(array, element);
    for (final Object item : items)
      if (item instanceof List)
        throw PostgreSQLEvaluationException.unsupported("The function " + function
            + " of an array of two dimensions is not supported by the postgresql language");
    return items;
  }

  /** Whether two elements are not distinct: two NULLs are the same, a number is compared by its value. */
  private static boolean sameElement(final Object a, final Object b) {
    if (a == null || b == null)
      return a == b;
    if (a instanceof Number x && b instanceof Number y)
      return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString())) == 0;
    return a.equals(b);
  }

  /**
   * The text of an array as {@code array_out} writes it: {@code NULL} for a null element, and an element in double quotes, with
   * a backslash before a quote or a backslash, when it is empty, the word {@code NULL} in any case, or holds a brace, a comma, a
   * double quote, a backslash, or white space.
   */
  public static String arrayText(final Object array, final PgType element) {
    final StringBuilder out = new StringBuilder("{");
    for (final Object item : ValueInput.asList(array)) {
      if (out.length() > 1)
        out.append(',');
      if (item == null || item == JSONObject.NULL) {
        out.append("NULL");
        continue;
      }
      if (item instanceof java.util.Collection<?>) {
        out.append(arrayText(item, element));
        continue;
      }
      final String text = elementText(Casts.fromEngine(item, element), element);
      boolean quoted = text.isEmpty() || text.equalsIgnoreCase("NULL");
      for (int i = 0; !quoted && i < text.length(); i++) {
        final char c = text.charAt(i);
        quoted = c == '{' || c == '}' || c == ',' || c == '"' || c == '\\' || c == ' ' || c >= '\t' && c <= '\r';
      }
      if (!quoted) {
        out.append(text);
        continue;
      }
      out.append('"');
      for (int i = 0; i < text.length(); i++) {
        final char c = text.charAt(i);
        if (c == '"' || c == '\\')
          out.append('\\');
        out.append(c);
      }
      out.append('"');
    }
    return out.append('}').toString();
  }

  /** The text of an element as the output function of its type writes it: a boolean is t or f. */
  private static String elementText(final Object item, final PgType element) {
    if (element == PgType.BOOL)
      return (Boolean) item ? "t" : "f";
    if (element == PgType.INTERVAL || element == PgType.JSONB)
      return item.toString();
    return element.isString() ? item.toString() : Casts.toText(item, element);
  }

  /** The elements of an array of {@code from} as elements of {@code to}; {@code from} is {@code null} when the array says no type. */
  private static List<Object> converted(final Object array, final PgType from, final PgType to) {
    final PgType source = from == null ? to : from;
    final List<Object> items = elements(array, source);
    if (items == null || source == to)
      return items;
    items.replaceAll(item -> item == null ? null : Casts.cast(item, source, to, null));
    return items;
  }

  /**
   * A value as text for {@code ||}: the output function of its type, but the cast to {@code text} for a {@code character(n)},
   * whose spaces at the end it drops.
   */
  private static Evaluable asText(final Evaluable expression) {
    final PgType type = expression.type();
    if (type.isString() || type == PgType.UNKNOWN)
      return implicit(expression, PgType.TEXT);
    if (type.isOpaque() && type != PgType.JSONB && type != PgType.JSON && type != PgType.JSONPATH)
      throw PostgreSQLEvaluationException.unsupported("The text form of a value of type " + type.displayName() + " is not supported");
    return new Evaluable.Node(PgType.TEXT, row -> {
      final Object value = expression.eval(row);
      return value == null ? null : Casts.toText(value, type);
    }, expression);
  }

  Evaluable arithmetic(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final String symbol = operator.symbol();
    if (operator == Expression.BinaryOperator.SUBTRACT && left.type() == PgType.JSONB)
      return jsonbDelete(left, right);
    if (left.type() == PgType.UNKNOWN && right.type() == PgType.UNKNOWN)
      throw new PostgreSQLEvaluationException("42725", "operator is not unique: unknown " + symbol + " unknown");
    Evaluable l = left;
    Evaluable r = right;
    // a string constant takes the type of a number it meets
    if (left.type() == PgType.UNKNOWN && right.type().isNumber())
      l = implicit(left, right.type());
    else if (right.type() == PgType.UNKNOWN && left.type().isNumber())
      r = implicit(right, left.type());
    final PgType a = l.type();
    final PgType b = r.type();
    if (a.isNumber() && b.isNumber())
      return numericArithmetic(operator, l, r);

    final boolean plus = operator == Expression.BinaryOperator.ADD;
    final boolean minus = operator == Expression.BinaryOperator.SUBTRACT;
    // a date or a timestamp minus a constant or a parameter of no type: the operator of the same type on both sides, as in
    // PostgreSQL (timestamp - timestamp, date - date)
    if (minus && a.isDateTime() && b == PgType.UNKNOWN && r instanceof Evaluable.Constant)
      return arithmetic(operator, l, implicit(r, a));
    if (minus && a == PgType.UNKNOWN && b.isDateTime() && l instanceof Evaluable.Constant)
      return arithmetic(operator, implicit(l, b), r);
    if (minus && a.isDateTime() && b.isDateTime() && !(a == PgType.DATE && b == PgType.DATE))
      return timestampDifference(l, r);
    final Evaluable x = l;
    final Evaluable y = r;
    if ((plus || minus) && a == PgType.DATE && (b == PgType.INT2 || b == PgType.INT4))
      return Evaluable.Node.pure(PgType.DATE, row -> {
        final Object date = x.eval(row);
        final Object days = y.eval(row);
        return date == null || days == null ? null : shift((LocalDate) date, minus ? -((Number) days).longValue()
            : ((Number) days).longValue());
      }, x, y);
    if (plus && (a == PgType.INT2 || a == PgType.INT4) && b == PgType.DATE)
      return Evaluable.Node.pure(PgType.DATE, row -> {
        final Object days = x.eval(row);
        final Object date = y.eval(row);
        return date == null || days == null ? null : shift((LocalDate) date, ((Number) days).longValue());
      }, x, y);
    if (minus && a == PgType.DATE && b == PgType.DATE)
      return Evaluable.Node.pure(PgType.INT4, row -> {
        final Object first = x.eval(row);
        final Object second = y.eval(row);
        if (first == null || second == null)
          return null;
        if (PgInfinity.isInfinite(first) || PgInfinity.isInfinite(second))
          throw new PostgreSQLEvaluationException("22008", "cannot subtract infinite dates");
        return (Object) (int) ChronoUnit.DAYS.between((LocalDate) second, (LocalDate) first);
      }, x, y);
    if (a == PgType.INTERVAL || b == PgType.INTERVAL)
      return intervalArithmetic(operator, x, y);
    if (a.isDateTime() || b.isDateTime())
      throw PostgreSQLEvaluationException.unsupported(
          "The operator " + symbol + " on " + a.displayName() + " and " + b.displayName() + " is not supported");
    throw PostgreSQLEvaluationException.noOperator(symbol, a, b);
  }

  /**
   * {@code date + interval}, {@code date - interval}, {@code timestamp + interval}, {@code timestamp - interval} and
   * {@code interval + date or timestamp}: the result is a {@code timestamp}, and a {@code timestamptz} for one, as in
   * PostgreSQL ({@code date '1998-12-01' - interval '90' day} is {@code 1998-09-02 00:00:00}); {@code interval + interval},
   * {@code interval - interval}, {@code number * interval}, {@code interval * number} and {@code interval / number} (fork issue #384).
   * Any other operator on an interval is {@code 42883}, as in PostgreSQL. An expression over constants is computed once.
   */
  private Evaluable intervalArithmetic(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final boolean plus = operator == Expression.BinaryOperator.ADD;
    final boolean minus = operator == Expression.BinaryOperator.SUBTRACT;
    final PgType a = left.type();
    final PgType b = right.type();
    if (a == PgType.UNKNOWN || b == PgType.UNKNOWN) {
      // the operand of no type is an interval beside + and -, and double precision beside * and /, as PostgreSQL resolves it
      final PgType other = plus || minus ? PgType.INTERVAL : PgType.FLOAT8;
      final Evaluable l = a == PgType.UNKNOWN ? implicit(left, other) : left;
      final Evaluable r = b == PgType.UNKNOWN ? implicit(right, other) : right;
      if (l == null || r == null)
        throw PostgreSQLEvaluationException.noOperator(operator.symbol(), a, b);
      return intervalArithmetic(operator, l, r);
    }
    if ((plus || minus) && a == PgType.INTERVAL && b == PgType.INTERVAL)
      return intervalNode(left, right, (p, q) -> ((PgInterval) p).plus((PgInterval) q, minus));
    if (operator == Expression.BinaryOperator.MULTIPLY && a == PgType.INTERVAL && b.isNumber())
      return intervalNode(left, right, (p, q) -> ((PgInterval) p).times(((Number) q).doubleValue()));
    if (operator == Expression.BinaryOperator.MULTIPLY && a.isNumber() && b == PgType.INTERVAL)
      return intervalNode(left, right, (p, q) -> ((PgInterval) q).times(((Number) p).doubleValue()));
    if (operator == Expression.BinaryOperator.DIVIDE && a == PgType.INTERVAL && b.isNumber())
      return intervalNode(left, right, (p, q) -> ((PgInterval) p).dividedBy(((Number) q).doubleValue()));
    final Evaluable moment;
    final Evaluable span;
    if ((plus || minus) && a.isDateTime() && b == PgType.INTERVAL) {
      moment = left;
      span = right;
    } else if (plus && a == PgType.INTERVAL && b.isDateTime()) {
      moment = right;
      span = left;
    } else
      throw PostgreSQLEvaluationException.noOperator(operator.symbol(), a, b);
    final boolean subtract = minus;
    final PgType type = moment.type() == PgType.TIMESTAMPTZ ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP;
    final Evaluable.Node result = new Evaluable.Node(type, row -> {
      final Object when = moment.eval(row);
      if (when == null)
        return null;
      final Object by = span.eval(row);
      if (by == null)
        return null;
      if (when instanceof OffsetDateTime instant)
        // months and days are counted on the calendar of the session, and the time is added to the instant
        return PgInterval.add(instant, (PgInterval) by, subtract);
      final LocalDateTime start = when instanceof LocalDate date
          ? PgInfinity.isInfinite(date) ? (LocalDateTime) PgInfinity.of(PgType.TIMESTAMP, PgInfinity.sign(date)) : date.atStartOfDay()
          : (LocalDateTime) when;
      return PgInterval.add(start, (PgInterval) by, subtract);
    }, moment, span);
    if (result.isConstant())
      return new Evaluable.Constant(type, result.eval(new Object[0]));
    return type == PgType.TIMESTAMPTZ ? result : result.asPure();
  }

  /** An interval of two operands that are not {@code NULL}, computed once when both are constants. */
  private static Evaluable intervalNode(final Evaluable left, final Evaluable right,
      final java.util.function.BinaryOperator<Object> function) {
    final Evaluable result = new Evaluable.Node(PgType.INTERVAL, row -> {
      final Object p = left.eval(row);
      if (p == null)
        return null;
      final Object q = right.eval(row);
      return q == null ? null : function.apply(p, q);
    }, left, right);
    return result.isConstant() ? new Evaluable.Constant(PgType.INTERVAL, result.eval(new Object[0])) : result;
  }

  /**
   * {@code timestamp - timestamp} and {@code timestamptz - timestamptz}, a date being the timestamp of its midnight and a timestamp
   * beside a {@code timestamptz} a time of the session, as the implicit casts of PostgreSQL make them (fork issue #384).
   */
  private Evaluable timestampDifference(final Evaluable left, final Evaluable right) {
    final PgType common = PgType.commonDateTime(left.type(), right.type());
    return intervalNode(implicit(left, common), implicit(right, common), (p, q) -> {
      final int first = PgInfinity.sign(p);
      final int second = PgInfinity.sign(q);
      if (first != 0 && first == second)
        throw new PostgreSQLEvaluationException("22008", "interval out of range");
      if (first != 0 || second != 0)
        throw PostgreSQLEvaluationException.unsupported("The difference of an infinite timestamp is an infinite interval, which is"
            + " not supported");
      return PgInterval.between(timestampMicros(p), timestampMicros(q));
    });
  }

  /** The time of a timestamp, and for a timestamptz the local time of the session. */
  private static LocalDateTime localOf(final Object value) {
    return value instanceof OffsetDateTime instant ? instant.atZoneSameInstant(SessionTimeZone.ofInstants()).toLocalDateTime()
        : (LocalDateTime) value;
  }

  /** The time of a timestamp, and for a timestamptz the time in UTC. */
  private static LocalDateTime utc(final Object value) {
    return value instanceof OffsetDateTime instant ? instant.atZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
        : (LocalDateTime) value;
  }

  private static long timestampMicros(final Object value) {
    // an infinity is the extreme count, which has no microseconds of its own to count (fork issue #670)
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0)
      return infinite > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
    return PgInterval.micros(value instanceof OffsetDateTime instant
        ? instant.atZoneSameInstant(ZoneOffset.UTC).toLocalDateTime() : (LocalDateTime) value);
  }

  private static LocalDate shift(final LocalDate date, final long days) {
    // an infinity stays one
    if (PgInfinity.isInfinite(date))
      return date;
    try {
      return date.plusDays(days);
    } catch (final DateTimeException e) {
      throw new PostgreSQLEvaluationException("22008", "date out of range");
    }
  }

  private Evaluable numericArithmetic(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    PgType common = Numbers.common(left.type(), right.type());
    if (operator == Expression.BinaryOperator.POWER && common != PgType.NUMERIC)
      common = PgType.FLOAT8;
    if (operator == Expression.BinaryOperator.MODULO && common.isFloat())
      throw PostgreSQLEvaluationException.noOperator("%", left.type(), right.type());
    final PgType type = common;
    final Evaluable x = implicit(left, type);
    final Evaluable y = implicit(right, type);
    return Evaluable.Node.pure(type, row -> {
      final Object p = x.eval(row);
      if (p == null)
        return null;
      final Object q = y.eval(row);
      if (q == null)
        return null;
      return switch (operator) {
        case ADD -> Numbers.add(type, p, q);
        case SUBTRACT -> Numbers.subtract(type, p, q);
        case MULTIPLY -> Numbers.multiply(type, p, q);
        case DIVIDE -> Numbers.divide(type, p, q);
        case MODULO -> Numbers.modulo(type, p, q);
        default -> Numbers.power(type, p, q);
      };
    }, x, y);
  }

  // ---- predicates ----

  private Evaluable isNull(final Expression.IsNull e) {
    final Evaluable operand = compile(e.operand());
    final boolean negated = e.negated();
    return Evaluable.Node.pure(PgType.BOOL, row -> (operand.eval(row) == null) != negated, operand);
  }

  private Evaluable booleanTest(final Expression.BooleanTest e) {
    final Evaluable operand = booleanOperand(compile(e.operand()), e.test());
    final Boolean truth = e.truth();
    final boolean negated = e.negated();
    return Evaluable.Node.pure(PgType.BOOL, row -> Objects.equals(operand.eval(row), truth) != negated, operand);
  }

  /**
   * The {@code OR} of the comparisons, as nodes that a negation turns into the terms of an {@code AND}, so that a filter stops at
   * the first {@code NULL} of a {@code NOT IN}. The tree is balanced, so that a long list is no deep recursion; it is still tested
   * from the first comparison to the last.
   */
  private static Evaluable anyOf(final List<Evaluable> comparisons) {
    if (comparisons.size() == 1)
      return comparisons.get(0);
    final int half = comparisons.size() / 2;
    return new Evaluable.Or(anyOf(comparisons.subList(0, half)), anyOf(comparisons.subList(half, comparisons.size())));
  }

  /**
   * {@code NOT condition}. As in PostgreSQL, {@code NOT (a OR b)} is {@code NOT a AND NOT b}, so that a filter tests one term after
   * the other, and {@code NOT EXISTS} stays a join that a filter can run as a step.
   */
  private static Evaluable negate(final Evaluable condition) {
    return switch (condition) {
      case SemiJoin join -> join.negated();
      case Evaluable.Not not -> not.condition();
      // not of NULL: a constant NULL is taken for a literal without a type where a value is stored
      case Evaluable.Constant constant when constant.parameter() == null && constant.value() != null ->
          new Evaluable.Constant(PgType.BOOL, Logic.not((Boolean) constant.value()));
      case Evaluable.Or or -> new Evaluable.And(negate(or.left()), negate(or.right()));
      default -> new Evaluable.Not(condition);
    };
  }

  private Subquery planSubquery(final com.arcadedb.query.postgresql.ast.Statement query) {
    final SubqueryPlanner planner = scope.subqueries();
    if (planner == null)
      throw new PostgreSQLFeatureNotSupportedException("A subquery is not supported in this clause");
    return planner.plan(query);
  }

  /**
   * {@code operand [NOT] IN (subquery)}. The subquery is run once, on the first row. The answer is the one of the list form:
   * true when a row is equal, else {@code NULL} when the operand or a row is {@code NULL}, else false; an empty subquery gives false
   * even for a {@code NULL} operand. {@code NOT IN} is the negation, so a {@code NULL} row in the subquery makes it {@code NULL}
   * for every operand that has no equal row.
   */
  private Evaluable inSubquery(final Expression.InSubquery e) {
    final Evaluable compiled = compile(e.operand());
    // a described parameter with no type yet waits for the column of the subquery, which is what types it
    final boolean untyped = compiled instanceof Evaluable.Constant constant && constant.parameter() != null;
    final Evaluable resolved = untyped ? compiled : resolveOutput(compiled);
    final SubqueryPlanner planner = scope.subqueries();
    final SubqueryPlanner.CorrelatedRows correlated = planner == null ? null : planner.correlated(e.query(), this);
    final Subquery subquery = correlated != null ? null : planSubquery(e.query());
    final List<PgType> columnTypes = correlated != null ? correlated.types() : subquery.types();
    final List<String> columnTypeNames = correlated != null ? correlated.typeNames() : subquery.typeNames();
    if (columnTypes.size() != 1)
      throw new PostgreSQLEvaluationException("42601", "subquery has too many columns");
    final PgType innerType = columnTypes.get(0);
    final Evaluable operand = untyped ? implicit(resolved, innerType) : resolved;
    final boolean negated = e.negated();
    if (e.comparison() != null)
      return quantifiedSubquery(e, operand, innerType, columnTypeNames.get(0), subquery, correlated);

    // the comparison of the operand with a row, typed as PostgreSQL types "operand = value"
    final Evaluable equal = comparison(Expression.BinaryOperator.EQUAL, new Evaluable.Slot(operand.type(), operand.typeName(), 0),
        new Evaluable.Slot(innerType, columnTypeNames.get(0), 1));

    final Function<Object, Object> key = sameHashDomain(operand, new Evaluable.Slot(innerType, columnTypeNames.get(0), 1))
        ? hashKey(operand.type(), innerType) : null;
    if (key != null && correlated == null) {
      final InSet set = new InSet(subquery, key);
      return new Evaluable.Node(PgType.BOOL, row -> {
        final Object value = operand.eval(row);
        set.load();
        if (set.empty)
          return negated;
        if (value == null)
          return null;
        if (set.keys.contains(key.apply(value)))
          return !negated;
        return set.hasNull ? null : (Object) negated;
      });
    }

    return new Evaluable.Node(PgType.BOOL, row -> {
      final Object value = operand.eval(row);
      final List<Object[]> rows = correlated != null ? correlated.rows(row) : subquery.rows();
      if (rows.isEmpty())
        return negated;
      boolean unknown = false;
      final Object[] pair = new Object[] { value, null };
      for (final Object[] inner : rows) {
        pair[1] = inner[0];
        final Object result = equal.eval(pair);
        if (Boolean.TRUE.equals(result))
          return !negated;
        if (result == null)
          unknown = true;
      }
      return unknown ? null : (Object) negated;
    });
  }

  /**
   * {@code operand op ANY (subquery)} and {@code operand op ALL (subquery)} for a comparison operator other than the ones that are
   * {@code IN} and {@code NOT IN} (fork issue #490), with the three-valued logic of PostgreSQL. {@code ANY}: true as soon as a row
   * compares true, else {@code NULL} when a comparison was {@code NULL}, else false; no row is false. {@code ALL}: false as soon as a
   * row compares false, else {@code NULL} when a comparison was {@code NULL}, else true; no row is true.
   */
  private Evaluable quantifiedSubquery(final Expression.InSubquery e, final Evaluable operand, final PgType innerType,
      final String innerTypeName, final Subquery subquery, final SubqueryPlanner.CorrelatedRows correlated) {
    final Evaluable compare = comparison(e.comparison(), new Evaluable.Slot(operand.type(), operand.typeName(), 0),
        new Evaluable.Slot(innerType, innerTypeName, 1));
    final boolean all = e.all();
    return new Evaluable.Node(PgType.BOOL, row -> {
      final Object value = operand.eval(row);
      final List<Object[]> rows = correlated != null ? correlated.rows(row) : subquery.rows();
      boolean unknown = false;
      final Object[] pair = new Object[] { value, null };
      for (final Object[] inner : rows) {
        pair[1] = inner[0];
        final Object result = compare.eval(pair);
        if (result == null)
          unknown = true;
        else if (Boolean.TRUE.equals(result) != all)
          return !all;
      }
      return unknown ? null : (Object) all;
    });
  }

  /** {@code EXISTS (subquery)}: never {@code NULL}. The planner decides how the rows are found (see {@link SubqueryPlanner#exists}). */
  private Evaluable exists(final Expression.Exists e) {
    final SubqueryPlanner planner = scope.subqueries();
    if (planner == null)
      throw new PostgreSQLFeatureNotSupportedException("A subquery is not supported in this clause");
    return planner.exists(e.query(), this);
  }

  /**
   * {@code (subquery)} as a value: the one column of its one row, {@code NULL} for no row, SQLSTATE {@code 21000} for more than one
   * row. It is run once, when the first row asks for it.
   */
  private Evaluable scalarSubquery(final Expression.ScalarSubquery e) {
    final SubqueryPlanner planner = scope.subqueries();
    final SubqueryPlanner.CorrelatedRows correlated = planner == null ? null : planner.correlated(e.query(), this);
    final List<PgType> types;
    final List<String> typeNames;
    final Function<Object[], List<Object[]>> rowsOf;
    if (correlated != null) {
      correlatedSubqueries.add(e);
      if (correlated.looksAhead())
        lookingAhead.add(correlated);
      types = correlated.types();
      typeNames = correlated.typeNames();
      rowsOf = correlated::rows;
    } else {
      final Subquery subquery = planSubquery(e.query());
      types = subquery.types();
      typeNames = subquery.typeNames();
      rowsOf = row -> subquery.rows();
    }
    if (types.size() != 1)
      throw new PostgreSQLEvaluationException("42601", "subquery must return only one column");
    final PgType column = types.get(0);
    if (e.array())
      return arraySubquery(column, typeNames.get(0), rowsOf);
    final String typeName = typeNames.get(0);
    return new Evaluable() {
      @Override
      public PgType type() {
        return column;
      }

      @Override
      public String typeName() {
        return typeName;
      }

      @Override
      public Object eval(final Object[] row) {
        final List<Object[]> rows = rowsOf.apply(row);
        if (rows.size() > 1)
          throw new PostgreSQLEvaluationException("21000", "more than one row returned by a subquery used as an expression");
        return rows.isEmpty() ? null : rows.get(0)[0];
      }
    };
  }

  /**
   * {@code ARRAY(select)}: the column of every row as one array, empty when there is no row (fork issue #389). A column of an
   * array type gives an array of arrays, whose arrays have to be of one length, as in PostgreSQL.
   */
  private static Evaluable arraySubquery(final PgType column, final String columnTypeName,
      final Function<Object[], List<Object[]>> rowsOf) {
    final boolean nested = column == PgType.ARRAY;
    final PgType element = column == PgType.UNKNOWN ? PgType.TEXT : column;
    if (!nested && element != PgType.ENUM && !ValueInput.isElementType(element))
      throw PostgreSQLEvaluationException.unsupported("ARRAY(SELECT ...) of a value of type " + column.displayName()
          + " is not supported: an array holds booleans, numbers, text, uuids, bytea, dates, timestamps, or arrays of them");
    final String typeName = nested ? columnTypeName : element == PgType.ENUM ? ValueInput.enumArrayType(columnTypeName) : "_" + element.typeName();
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> {
      final List<Object[]> rows = rowsOf.apply(row);
      final List<Object> out = new ArrayList<>(rows.size());
      for (final Object[] one : rows)
        out.add(one[0]);
      return nested ? ValueInput.arrayOfArrays(out) : out;
    });
  }

  /** Whether {@code left = ANY (array of right)} over an array that no row changes is a lookup in a set, and not a comparison with each element. */
  public static boolean looksUp(final PgType left, final PgType right) {
    return hashKey(left, right) != null;
  }

  /** The key under which two values of these types that are equal are the same, or {@code null} when equality needs a comparison. */
  private static Function<Object, Object> hashKey(final PgType left, final PgType right) {
    if (left.isInteger() && right.isInteger())
      return value -> ((Number) value).longValue();
    if (left.isString() && right.isString())
      return value -> value;
    if (left == right && (left.isDateTime() || left == PgType.BOOL || left == PgType.UUID || left == PgType.TIME || left == PgType.BPCHAR))
      return value -> value;
    return null;
  }

  /** The rows of a subquery as a hash set of keys, loaded on the first use. */
  private static final class InSet {
    private final Subquery                subquery;
    private final Function<Object, Object> key;
    private Set<Object>                    keys;
    private boolean                        hasNull;
    private boolean                        empty;

    InSet(final Subquery subquery, final Function<Object, Object> key) {
      this.subquery = subquery;
      this.key = key;
      subquery.onReset(this::forget);
    }

    private synchronized void forget() {
      keys = null;
      hasNull = false;
      empty = false;
    }

    synchronized void load() {
      if (keys != null)
        return;
      final Set<Object> loaded = new HashSet<>();
      final List<Object[]> rows = subquery.rows();
      empty = rows.isEmpty();
      for (final Object[] row : rows)
        if (row[0] == null)
          hasNull = true;
        else
          loaded.add(key.apply(row[0]));
      keys = loaded;
    }
  }

  /**
   * {@code x IN (a, b)} is {@code x = a OR x = b}, with the three-valued logic of those operators. As in PostgreSQL, when two or
   * more items read no column, those are compared before the other ones, whatever the order in the list.
   */
  private Evaluable inList(final Expression.InList e) {
    final Evaluable operand = compile(e.operand());
    final List<Evaluable> first = new ArrayList<>();
    final List<Evaluable> others = new ArrayList<>();
    final List<Evaluable> written = new ArrayList<>();
    // of two or more values that read no column PostgreSQL makes one array, whose literals are of the type of the operand
    final String kind = objectKind(operand);
    final boolean typed = kind != null && !"oid".equals(kind) && e.values().stream().filter(value -> !(value instanceof Expression.ColumnRef)).count() > 1;
    for (final Expression listed : e.values()) {
      final Expression value = typed && (listed instanceof Expression.StringLiteral || listed instanceof Expression.ParameterRef)
          ? new Expression.Cast(listed.position(), listed, new TypeName(listed.position(), List.of(kind), List.of(), null, 0))
          : listed;
      final Evaluable item = compile(value);
      final Evaluable compared = comparison(Expression.BinaryOperator.EQUAL, e.operand(), operand, value, item);
      written.add(compared);
      (readsAColumn(value) ? others : first).add(compared);
    }
    if (first.size() > 1) {
      written.clear();
      written.addAll(first);
      written.addAll(others);
    }
    final Evaluable any = anyOf(written);
    return e.negated() ? negate(any) : any;
  }

  /** Whether an expression that this compiler has compiled reads a column. A subquery as a value does when it reads the row around it. */
  private boolean readsAColumn(final Expression expression) {
    if (expression instanceof Expression.ScalarSubquery subquery)
      return readsRow(subquery);
    if (expression instanceof Expression.ColumnRef || expression instanceof Expression.Exists || expression instanceof Expression.InSubquery)
      return true;
    for (final Expression child : children(expression))
      if (readsAColumn(child))
        return true;
    return false;
  }

  /**
   * {@code x op ANY (array)} and {@code x op ALL (array)} with the three-valued logic of PostgreSQL. A {@code NULL} array gives
   * {@code NULL}; an empty one gives false for {@code ANY} and true for {@code ALL}, even for a {@code NULL} operand. Otherwise
   * one true comparison decides {@code ANY} and one false comparison decides {@code ALL}, and without one the answer is
   * {@code NULL} when a comparison was {@code NULL}. An array of no type (a literal, a parameter with no declared type) is one of
   * the type of the operand.
   */
  private Evaluable quantified(final Expression.Quantified e) {
    Evaluable compiledOperand = compile(e.operand());
    Evaluable compiled = compile(e.array());
    // a literal or a parameter beside a value of an enum type is an array of its labels, as in PostgreSQL (fork issue #999)
    if (compiledOperand.type() == PgType.ENUM && (compiled.type() == PgType.UNKNOWN || untypedArray(compiled))) {
      final EnumTypes enumType = scope.enumType(compiledOperand.typeName());
      if (enumType != null)
        compiled = enumArrayCast(compiled, enumType);
    }
    final PgType from = compiled.type();
    if (from != PgType.UNKNOWN && from != PgType.ARRAY)
      throw new PostgreSQLEvaluationException("42809", "op ANY/ALL (array) requires array on right side");

    final EnumTypes elements = from == PgType.ARRAY && ValueInput.isEnumArray(compiled.typeName())
        ? scope.enumType(ValueInput.enumElement(compiled.typeName())) : null;
    if (elements != null && compiledOperand.type() == PgType.UNKNOWN)
      if (compiledOperand instanceof Evaluable.Constant constant)
        compiledOperand = new Evaluable.Constant(PgType.ENUM, enumLabels(Arrays.asList(constant.value()), elements).get(0), null,
            elements.name());
    PgType element = elements != null ? PgType.ENUM : from == PgType.ARRAY ? ValueInput.elementType(compiled.typeName()) : null;
    // an array that a caller binds as a Java collection or array says what it holds with its values
    if (element == null && compiled instanceof Evaluable.Constant constant && from == PgType.ARRAY)
      element = elementTypeOfValues(constant.value());
    if (element == null) {
      // a literal or a parameter with no type, and an empty array that nothing else types
      if (from == PgType.ARRAY && !(compiled instanceof Evaluable.Constant))
        throw PostgreSQLEvaluationException.unsupported(
            "The element type of this array is not known to the language: cast it, as in x::text[]");
      element = compiledOperand.type() == PgType.UNKNOWN ? PgType.TEXT : textual(compiledOperand.type());
    }
    if (element != PgType.ENUM && !ValueInput.isElementType(element))
      throw PostgreSQLEvaluationException.unsupported("ANY and ALL over an array of " + element.displayName()
          + " are not supported: one dimension of booleans, numbers, text, uuids, dates or timestamps");

    final Evaluable operand = compiledOperand.type() == PgType.UNKNOWN ? implicit(compiledOperand, textual(element))
        : compiledOperand;
    if (operand == null)
      throw PostgreSQLEvaluationException.noOperator(e.operator().symbol(), compiledOperand.type(), element);
    final Evaluable array = from == PgType.UNKNOWN ? arrayOfUntyped(compiled, element) : compiled;
    // the comparison of the operand with an element, typed as PostgreSQL types "operand op element"
    final String kind = objectKind(operand);
    final boolean names = kind != null && !"oid".equals(kind) && element.isText();
    final Evaluable compare = comparison(e.operator(),
        new Evaluable.Slot(operand.type(), names ? operand.type().typeName() : operand.typeName(), 0),
        elements != null ? new Evaluable.Slot(element, elements.name(), 1) : new Evaluable.Slot(element, 1));
    // as for one value: a text of a written or bound array that a column of record ids is compared with is a record id
    if (isWritten(e.array()) && array.isConstant()) {
      final String ids = recordIdColumn(e.operand());
      final List<Object> items = ids == null ? null : elements(array.eval(NO_ROW), element);
      if (items != null)
        for (final Object item : items)
          if (item instanceof String text && !RID.is(text))
            throw notARecordId(ids, text);
    }

    final PgType elementType = element;
    final boolean all = e.all();
    // = ANY and <> ALL over an array that no row changes are a lookup in a set
    final boolean membership = e.operator() == (all ? Expression.BinaryOperator.NOT_EQUAL : Expression.BinaryOperator.EQUAL);
    // the number of a name is read by the comparison, not by a lookup of the value
    final Function<Object, Object> key = membership && array.isConstant() && (kind == null || "oid".equals(kind) || names)
        ? hashKey(operand.type(), elementType) : null;
    if (key != null) {
      final List<Object> items = scalarElements(array.eval(new Object[0]), elementType);
      final Set<Object> keys = new HashSet<>();
      boolean hasNull = false;
      if (items != null)
        for (final Object item : items)
          if (item == null)
            hasNull = true;
          else
            keys.add(key.apply(item));
      final boolean unknown = hasNull;
      return Evaluable.Node.pure(PgType.BOOL, row -> {
        if (items == null)
          return null;
        if (items.isEmpty())
          return all;
        final Object value = operand.eval(row);
        if (value == null)
          return null;
        if (keys.contains(key.apply(value)))
          return !all;
        return unknown ? null : (Object) all;
      }, operand, array);
    }

    return new Evaluable.Node(PgType.BOOL, row -> {
      final List<Object> items = scalarElements(array.eval(row), elementType);
      if (items == null)
        return null;
      if (items.isEmpty())
        return all;
      final Object[] pair = new Object[] { operand.eval(row), null };
      boolean unknown = false;
      for (final Object item : items) {
        pair[1] = item;
        final Object result = compare.eval(pair);
        if (result == null)
          unknown = true;
        else if ((Boolean) result != all)
          return !all;
      }
      return unknown ? null : (Object) all;
    }, operand, array);
  }

  /**
   * The elements of the array of {@code column = ANY (array)} as constants, for a lookup of them in an index; none for the array
   * {@code NULL}. {@code null} when the array is not known before the query runs, or nothing says the type of its elements.
   */
  public List<Evaluable> constantElements(final Expression array, final PgType column) {
    final Evaluable compiled = compile(array);
    final boolean typed = compiled.type() == PgType.ARRAY;
    if (!compiled.isConstant())
      return null;
    final PgType written = typed ? ValueInput.elementType(compiled.typeName()) : null;
    if (written == null && !(compiled instanceof Evaluable.Constant))
      return null;
    // no lookup of the labels of an enum type: the rows are compared one by one
    if (column == PgType.ENUM)
      return null;
    // as in quantified: a literal, a parameter with no type, and an empty array that nothing types have the type of the column
    final PgType element = written != null ? written : textual(column);
    final Object value = compiled.eval(NO_ROW);
    final List<Object> items = elements(typed ? value : ValueInput.toArray(value, element), element);
    return items == null ? List.of() : items.stream().<Evaluable>map(item -> new Evaluable.Constant(element, item)).toList();
  }

  /** A literal, a {@code NULL} or a parameter of no declared type as an array of {@code element}. */
  private static Evaluable arrayOfUntyped(final Evaluable expression, final PgType element) {
    if (!(expression instanceof Evaluable.Constant constant))
      throw PostgreSQLEvaluationException.unsupported(
          "The element type of this array is not known to the language: cast it, as in x::text[]");
    final String typeName = "_" + element.typeName();
    inferArrayParameter(constant, typeName);
    // a bad literal is an error before any row is read
    final Object value = ValueInput.toArray(constant.value(), element);
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> value, constant);
  }

  /** The elements of an array value in the canonical class of {@code element}, {@code null} for the array {@code NULL}. */
  static List<Object> elements(final Object array, final PgType element) {
    if (array == null)
      return null;
    final List<?> items = ValueInput.asList(array);
    if (items == null)
      throw PostgreSQLEvaluationException.mismatch("a value of class " + array.getClass().getName() + " is not an array");
    final List<Object> out = new ArrayList<>(items.size());
    for (final Object item : items)
      out.add(item == null || item == JSONObject.NULL ? null : Casts.fromEngine(item, element));
    return out;
  }

  /** ANY, ALL and unnest read scalar labels in storage order, even for an enum array with two dimensions. */
  static List<Object> scalarElements(final Object array, final PgType element) {
    final List<Object> items = elements(array, element);
    if (element != PgType.ENUM || items == null || items.isEmpty() || !(items.getFirst() instanceof List))
      return items;
    return flattenLabels(items);
  }

  private static List<Object> flattenLabels(final List<Object> items) {
    final List<Object> flat = new ArrayList<>();
    for (final Object row : items)
      flat.addAll(oneDimension("unnest", row, PgType.ENUM));
    return flat;
  }

  /** The element type that the class of a Java array says, as {@code String[]} does, {@code null} for a class that says none. */
  private static PgType elementTypeOfClass(final Class<?> element) {
    if (element == byte[].class)
      return PgType.BYTEA;
    if (element == String.class)
      return PgType.TEXT;
    if (element == Boolean.class)
      return PgType.BOOL;
    if (element == Short.class)
      return PgType.INT2;
    if (element == Integer.class)
      return PgType.INT4;
    if (element == Long.class)
      return PgType.INT8;
    if (element == java.math.BigDecimal.class)
      return PgType.NUMERIC;
    if (element == Float.class)
      return PgType.FLOAT4;
    if (element == Double.class)
      return PgType.FLOAT8;
    if (element == LocalDate.class)
      return PgType.DATE;
    if (element == java.time.LocalDateTime.class)
      return PgType.TIMESTAMP;
    if (element == java.util.UUID.class)
      return PgType.UUID;
    return element == java.time.OffsetDateTime.class ? PgType.TIMESTAMPTZ : null;
  }

  /** {@link #elementTypeOfValues}, {@code null} too for values that no array of the language holds. */
  static PgType boundElementType(final Object array) {
    try {
      final PgType element = elementTypeOfValues(array);
      return ValueInput.isElementType(element) ? element : null;
    } catch (final PostgreSQLEvaluationException e) {
      return null;
    }
  }

  /**
   * The type that the values of a bound array have in common; for a Java array with no value, the type that its class says;
   * {@code null} for an array that says none.
   */
  private static PgType elementTypeOfValues(final Object array) {
    final List<?> items = array == null ? null : ValueInput.asList(array);
    if (items == null)
      return null;
    final List<Evaluable> values = new ArrayList<>(items.size());
    for (final Object item : items) {
      if (item == null || item == JSONObject.NULL)
        continue;
      final PgType type = PgType.ofJavaValue(item);
      if (!ValueInput.isElementType(type))
        throw PostgreSQLEvaluationException.unsupported(
            "An element of a bound array has the unsupported class " + item.getClass().getName());
      values.add(new Evaluable.Constant(type, null));
    }
    if (!values.isEmpty())
      return commonType(values, "ARRAY");
    return array.getClass().isArray() ? elementTypeOfClass(array.getClass().getComponentType()) : null;
  }

  /** {@code x BETWEEN a AND b} is {@code x >= a AND x <= b}. */
  private Evaluable between(final Expression.Between e) {
    final Evaluable operand = compile(e.operand());
    final Evaluable low = comparison(Expression.BinaryOperator.GREATER_OR_EQUAL, e.operand(), operand, e.low(), compile(e.low()));
    final Evaluable high = comparison(Expression.BinaryOperator.LESS_OR_EQUAL, e.operand(), operand, e.high(), compile(e.high()));
    final Evaluable inside = new Evaluable.And(low, high);
    return e.negated() ? negate(inside) : inside;
  }

  /**
   * A {@code character(n)} as the text it is shown as, with its spaces: what {@code LIKE}, {@code ~}, {@code octet_length}, and the
   * functions of any type read, where every other text function reads it without them (fork issue #872). Any other expression as it is.
   */
  private static Evaluable shown(final Evaluable expression) {
    return expression.type() != PgType.BPCHAR ? expression : Evaluable.Node.pure(PgType.TEXT, row -> {
      final Object value = expression.eval(row);
      return value == null ? null : value.toString();
    }, expression);
  }

  /** The last pattern that a regular expression operator compiled, which a constant pattern keeps. */
  private record CompiledRegex(String text, Pattern pattern) {
  }

  /**
   * {@code ~}, {@code ~*}, {@code !~}, and {@code !~*} on text: whether the regular expression matches a part of the text (fork
   * issue #385). The pattern is translated to Java's, or refused where Java reads it differently ({@link Text#regex}).
   */
  private Evaluable regexMatch(final Expression.BinaryOperator operator, final Evaluable left, final Evaluable right) {
    final Evaluable operand = implicit(shown(left), PgType.TEXT);
    final Evaluable pattern = implicit(right, PgType.TEXT);
    if (operand == null || pattern == null)
      throw PostgreSQLEvaluationException.noOperator(operator.symbol(), left.type(), right.type());
    final boolean ignoreCase = operator == Expression.BinaryOperator.REGEX_IMATCH
        || operator == Expression.BinaryOperator.NOT_REGEX_IMATCH;
    final boolean negated = operator == Expression.BinaryOperator.NOT_REGEX_MATCH
        || operator == Expression.BinaryOperator.NOT_REGEX_IMATCH;
    final CompiledRegex[] last = new CompiledRegex[1];
    return new Evaluable.Node(PgType.BOOL, row -> {
      final Object text = operand.eval(row);
      if (text == null)
        return null;
      final Object regex = pattern.eval(row);
      if (regex == null)
        return null;
      CompiledRegex compiled = last[0];
      if (compiled == null || !compiled.text().equals(regex)) {
        compiled = new CompiledRegex((String) regex, Text.regex((String) regex, ignoreCase));
        last[0] = compiled;
      }
      return compiled.pattern().matcher((String) text).find() != negated;
    }, operand, pattern);
  }

  /**
   * {@code LIKE ANY (patterns)} and {@code LIKE ALL (patterns)}, and the same of {@code ILIKE} and of {@code NOT}: the match of
   * each pattern of a text array, with the three-valued logic of {@code ANY} and {@code ALL} (fork issue #385).
   */
  private Evaluable likeArray(final Expression.Like e, final String operator) {
    final Evaluable left = compile(e.operand());
    final Evaluable right = compile(e.pattern());
    final Evaluable operand = implicit(shown(left), PgType.TEXT);
    final boolean legacy = scope.legacyEnumSubscripts();
    final Evaluable patterns = textArray(right);
    if (operand == null || patterns == null)
      throw PostgreSQLEvaluationException.noOperator(operator, left.type(), right.type());
    final boolean negated = e.negated();
    final boolean ignoreCase = e.ignoreCase();
    final boolean all = e.all();
    return new Evaluable.Node(PgType.BOOL, row -> {
      final Object text = operand.eval(row);
      final Object array = patterns.eval(row);
      if (array == null)
        return null;
      final List<?> items = legacy ? elements(array, PgType.TEXT) : ValueInput.asList(array);
      if (items.isEmpty())
        return all;
      if (text == null)
        return null;
      boolean unknown = false;
      for (final Object item : items) {
        if (item == null) {
          unknown = true;
          continue;
        }
        final boolean match = Text.like((String) text, (String) item, null, ignoreCase) != negated;
        if (match != all)
          return match;
      }
      return unknown ? null : all;
    }, operand, patterns);
  }

  /**
   * Refuses {@code COLLATE} inside what reads letters by their kind: PostgreSQL then folds and classes the ASCII letters only, and
   * this language reads all letters (fork issue 924).
   */
  private static void refuseCollatedLetters(final String what, final Object read) {
    // the default collation is what everything has without COLLATE, so what is taken without it is taken with it
    if (Node.any(read, node -> node instanceof Expression.UnaryOp unary && unary.operator().isCollation()
        && unary.operator() != Expression.UnaryOperator.COLLATE_DEFAULT))
      throw PostgreSQLEvaluationException.unsupported(what + " with COLLATE is not supported: under this collation PostgreSQL reads"
          + " the ASCII letters only, and this language reads all letters");
  }

  private Evaluable like(final Expression.Like e) {
    if (e.ignoreCase())
      refuseCollatedLetters("ILIKE", e);
    final String operator = (e.negated() ? "!~~" : "~~") + (e.ignoreCase() ? "*" : "");
    if (e.array())
      return likeArray(e, operator);
    final Evaluable left = compile(e.operand());
    final Evaluable right = compile(e.pattern());
    final Evaluable operand = implicit(shown(left), PgType.TEXT);
    final Evaluable pattern = implicit(right, PgType.TEXT);
    // the error names both operands as they are: PostgreSQL has this operator for bytea, so the pair decides the code
    if (operand == null || pattern == null)
      throw PostgreSQLEvaluationException.noOperator(operator, left.type(), right.type());
    final Evaluable escape = e.escape() == null ? null : likeOperand(compile(e.escape()), operator);
    final boolean negated = e.negated();
    final boolean ignoreCase = e.ignoreCase();
    final Evaluable[] inputs = escape == null ? new Evaluable[] { operand, pattern } : new Evaluable[] { operand, pattern, escape };
    return Evaluable.Node.pure(PgType.BOOL, row -> {
      final Object text = operand.eval(row);
      if (text == null)
        return null;
      final Object regex = pattern.eval(row);
      if (regex == null)
        return null;
      String escapeText = null;
      if (escape != null) {
        final Object value = escape.eval(row);
        if (value == null)
          return null;
        escapeText = (String) value;
      }
      return Text.like((String) text, (String) regex, escapeText, ignoreCase) != negated;
    }, inputs);
  }

  private static Evaluable likeOperand(final Evaluable expression, final String operator) {
    final Evaluable text = implicit(expression, PgType.TEXT);
    if (text == null)
      throw PostgreSQLEvaluationException.noOperator(operator, expression.type(), PgType.TEXT);
    return text;
  }

  // ---- CASE ----

  private Evaluable caseExpression(final Expression.Case e) {
    final Evaluable compiled = e.operand() == null ? null : compile(e.operand());
    // the operand is evaluated once per row, not once per WHEN: nextval() or random() there must not run again (fork issue #650)
    final ThreadLocal<Object[]> operandValue = new ThreadLocal<>();
    final Evaluable operand = compiled == null || compiled.isConstant() ? compiled
        : new Evaluable.Node(compiled.type(), compiled.typeName(), row -> {
          final Object[] held = operandValue.get();
          if (held == null)
            return compiled.eval(row);
          if (held[0] == null) {
            held[1] = compiled.eval(row);
            held[0] = Boolean.TRUE;
          }
          return held[1];
        }, compiled).asPure();
    final List<Evaluable> conditions = new ArrayList<>();
    final List<Evaluable> results = new ArrayList<>();
    for (final Expression.WhenClause when : e.whens()) {
      final Evaluable condition = compile(when.condition());
      if (operand == null)
        conditions.add(booleanOperandOf(condition, "CASE/WHEN"));
      else
        conditions.add(comparison(Expression.BinaryOperator.EQUAL, e.operand(), operand, when.condition(), condition));
      results.add(compile(when.result()));
    }
    results.add(e.otherwise() == null ? new Evaluable.Constant(PgType.UNKNOWN, null) : compile(e.otherwise()));
    final PgType type = commonType(results, "CASE");
    final List<Evaluable> coerced = coerceAll(results, type, "CASE");
    final Evaluable[] whens = conditions.toArray(new Evaluable[0]);
    final Evaluable[] thens = coerced.toArray(new Evaluable[0]);
    final List<Evaluable> inputs = new ArrayList<>(conditions);
    inputs.addAll(coerced);
    return new Evaluable.Node(type, branchTypeName(type, coerced), row -> {
      final Object[] previous = operand != compiled ? operandValue.get() : null;
      if (operand != compiled)
        operandValue.set(new Object[2]);
      try {
        for (int i = 0; i < whens.length; i++)
          if (Boolean.TRUE.equals(whens[i].eval(row)))
            return thens[i].eval(row);
        return thens[thens.length - 1].eval(row);
      } finally {
        if (operand != compiled) {
          if (previous == null)
            operandValue.remove();
          else
            operandValue.set(previous);
        }
      }
    }, inputs.toArray(new Evaluable[0])).asPure();
  }

  private static Evaluable booleanOperandOf(final Evaluable condition, final String what) {
    final Evaluable converted = implicit(condition, PgType.BOOL);
    if (converted == null)
      throw PostgreSQLEvaluationException.mismatch(
          "argument of " + what + " must be type boolean, not type " + condition.type().displayName());
    return converted;
  }

  // ---- cast ----

  private Evaluable cast(final Expression.Cast e) {
    final TypeName name = e.type();
    for (final String kind : OBJECT_TYPES)
      if (isCatalogType(name, kind))
        return objectCast(e, kind);
    if (isCatalogType(name, "name"))
      return nameCast(compile(e.operand()));
    final EnumTypes enumType = enumTypeOf(name);
    if (enumType != null)
      return enumCast(e, enumType);
    final EnumTypes elementsType = enumArrayTypeOf(name);
    if (elementsType != null) {
      if (e.operand() instanceof Expression.ArrayConstructor array && array.elements().isEmpty())
        return new Evaluable.Node(PgType.ARRAY, ValueInput.enumArrayType(elementsType.name()), row -> List.of(),
            new Evaluable.Constant(PgType.UNKNOWN, null));
      return enumArrayCast(compile(e.operand()), elementsType);
    }
    final PgType target = PgType.byName(name.name());
    if (target == PgType.INTERVAL)
      return intervalCast(e);
    if (name.arrayDimensions() > 0)
      return arrayCast(e, target);
    if (target == null || name.intervalFields() != null)
      throw PostgreSQLEvaluationException.unsupported(
          "The type " + String.join(".", name.name()) + " is not supported by the postgresql language");
    final int[] typmod = typeModifiers(name, target);
    Evaluable operand = compile(e.operand());
    final String kind = objectKind(operand);
    if (kind != null && target.isNumber())
      operand = numberOfObject(kind, operand, target, target.typeName());
    // a Java value bound as a parameter takes the type of the cast, as a text parameter does
    if (e.operand() instanceof Expression.ParameterRef && operand instanceof Evaluable.Constant constant && constant.value() != null
        && (target == PgType.JSONB && constant.type() == PgType.ARRAY || target == PgType.VECTOR && constant.type() == PgType.ARRAY))
      return new Evaluable.Constant(target,
          target == PgType.JSONB ? ValueInput.toJson(constant.value()) : Casts.cast(constant.value(), PgType.ARRAY, target, typmod));
    final Evaluable read = operand;
    final PgType from = read.type();
    if (from == PgType.ARRAY && target.isText()) {
      // the text that array_out writes, of one or two dimensions (fork issue #417)
      final PgType element = ValueInput.elementType(read.typeName());
      if (element == null)
        throw new PostgreSQLEvaluationException("42846", "cannot cast type " + read.typeName() + " to " + target.displayName());
      return new Evaluable.Node(target, row -> {
        final Object value = read.eval(row);
        return value == null ? null : Casts.cast(arrayText(value, element), PgType.TEXT, target, typmod);
      }, read);
    }
    final boolean betweenJson = from == PgType.JSON && target == PgType.JSONB || from == PgType.JSONB && target == PgType.JSON;
    final boolean possible = from == target || (target == PgType.VECTOR && from == PgType.ARRAY) || from == PgType.UNKNOWN
        || (target.isText() && (!from.isOpaque() || from == PgType.JSONB || from == PgType.JSON || from == PgType.JSONPATH)) || from.isText()
        || betweenJson
        || (from == PgType.JSONB && (target.isNumber() || target == PgType.BOOL))
        || (from.isNumber() && target.isNumber()) || (from == PgType.BOOL && target == PgType.INT4)
        || (from == PgType.INT4 && target == PgType.BOOL) || (from.isDateTime() && target.isDateTime())
        || (target == PgType.TIME && (from == PgType.TIMESTAMP || from == PgType.TIMESTAMPTZ));
    // the casts between these types that PostgreSQL 18 has and the language lacks (fork issue #203)
    if (from.isInteger() && target == PgType.BYTEA)
      throw PostgreSQLEvaluationException.unsupported("A cast of an integer to bytea is not supported by the postgresql language");
    if (from == PgType.BYTEA && target.isInteger())
      throw PostgreSQLEvaluationException.unsupported("A cast of bytea to an integer is not supported by the postgresql language");
    // text, and a string literal, is read by the input function of any type; another type has no cast to jsonb or bytea
    if (!possible || (target.isOpaque() && from != target && from != PgType.UNKNOWN && !from.isText() && !betweenJson))
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + from.displayName() + " to " + target.displayName());
    inferParameter(read, target);
    if (read instanceof Evaluable.Constant constant)
      return new Evaluable.Constant(target, Casts.cast(constant.value(), from, target, typmod));
    final Evaluable.Node result = new Evaluable.Node(target, row -> Casts.cast(read.eval(row), from, target, typmod), read);
    // the text of a date, and a date in a text, can need the clock or a setting of the session
    final boolean plainFrom = from.isNumber() || from == PgType.BOOL || from.isText();
    final boolean plainTarget = target.isNumber() || target == PgType.BOOL || target.isText();
    final boolean dates = (from == PgType.DATE || from == PgType.TIMESTAMP) && (target == PgType.DATE || target == PgType.TIMESTAMP);
    return plainFrom && plainTarget || dates ? result.asPure() : result;
  }

  /** The enum type of this name that the scope knows (fork issue #492), {@code null} for none. */
  public EnumTypes enumType(final String name) {
    return scope.enumType(name);
  }

  /** The enum type that a type name names (fork issue #492), {@code null} for any other name. */
  private EnumTypes enumTypeOf(final TypeName name) {
    if (name.arrayDimensions() > 0 || name.name().isEmpty() || name.name().size() > 2
        || name.name().size() == 2 && !"public".equals(name.name().get(0)))
      return null;
    return scope.enumType(name.name().get(name.name().size() - 1));
  }

  /** The enum type whose array of one dimension a type name names, as {@code mood[]} does, {@code null} for any other name. */
  private EnumTypes enumArrayTypeOf(final TypeName name) {
    if (name.arrayDimensions() != 1 || !name.modifiers().isEmpty() || name.name().isEmpty() || name.name().size() > 2
        || name.name().size() == 2 && !"public".equals(name.name().get(0)))
      return null;
    return scope.enumType(name.name().get(name.name().size() - 1));
  }

  /**
   * An array of the labels of an enum type, from a literal, a parameter, or an array of texts (fork issue #999):
   * {@code '{sad,ok}'::mood[]}. It is a value only, the language has no column of one. A label that the type has not is
   * {@code 22P02}.
   */
  private Evaluable enumArrayCast(final Evaluable compiled, final EnumTypes enumType) {
    // During Describe an enum parameter can still lack the name needed to validate a literal on the other side.
    if (enumType == null)
      throw PostgreSQLEvaluationException.unsupported(
          "The element type of this enum array is unknown. Hint: Cast the parameter to its named enum type");
    final Evaluable operand = shown(compiled);
    final PgType from = operand.type();
    final String typeName = ValueInput.enumArrayType(enumType.name());
    if (from == PgType.ARRAY) {
      final PgType source = ValueInput.elementType(operand.typeName());
      if (!typeName.equals(operand.typeName()) && !untypedArray(operand)
          && (source == null || !source.isString() || ValueInput.isEnumArray(operand.typeName())))
        throw new PostgreSQLEvaluationException("42846", "cannot cast type " + ValueInput.shownType(operand.typeName()) + " to " + enumType.name() + "[]");
    } else if (from != PgType.UNKNOWN && !from.isString())
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + ValueInput.shownType(operand.typeName()) + " to " + enumType.name() + "[]");
    inferArrayParameter(operand, typeName);
    if (operand instanceof Evaluable.Constant constant) {
      // a bad literal is an error before any row is read
      final Object value = enumLabels(constant.value(), enumType);
      return new Evaluable.Node(PgType.ARRAY, typeName, row -> value, operand);
    }
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> enumLabels(operand.eval(row), enumType), operand);
  }

  /** The values of the enum type that an array of its labels holds, {@code null} for {@code null}. */
  public static List<Object> enumLabels(final Object array, final EnumTypes enumType) {
    if (enumType == null)
      throw PostgreSQLEvaluationException.unsupported(
          "The element type of this enum array is unknown. Hint: Cast the parameter to its named enum type");
    final List<Object> labels = ValueInput.toArray(array, PgType.TEXT);
    if (labels == null)
      return null;
    final List<Object> values = new ArrayList<>(labels.size());
    for (final Object label : labels) {
      if (label != null && enumType.indexOf(label.toString()) < 0)
        throw PostgreSQLEvaluationException.invalidEnumLabel(label.toString(), enumType.name());
      values.add(label == null ? null : enumType.valueOf(label.toString()));
    }
    return values;
  }

  /**
   * {@code 'sad'::mood}: the label read by the input function of the enum type ({@code 22P02} for a label it has not), from a
   * string constant or a text. Any other type has no cast to an enum type.
   */
  private Evaluable enumCast(final Expression.Cast e, final EnumTypes enumType) {
    if (!e.type().modifiers().isEmpty())
      throw new PostgreSQLEvaluationException("42601", "type modifier is not allowed for type \"" + enumType.name() + "\"");
    final Evaluable operand = shown(compile(e.operand()));
    final PgType from = operand.type();
    if (from != PgType.ENUM && from != PgType.UNKNOWN && !from.isString())
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + ValueInput.shownType(operand.typeName()) + " to " + enumType.name());
    if (from == PgType.ENUM && !enumType.name().equals(operand.typeName()))
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + ValueInput.shownType(operand.typeName()) + " to " + enumType.name());
    final Evaluable.RowFunction read = row -> {
      final Object value = operand.eval(row);
      if (value == null || value instanceof EnumValue)
        return value;
      final String label = value.toString();
      if (enumType.indexOf(label) < 0)
        throw PostgreSQLEvaluationException.invalidEnumLabel(label, enumType.name());
      return enumType.valueOf(label);
    };
    if (operand instanceof Evaluable.Constant constant)
      return new Evaluable.Constant(PgType.ENUM, read.apply(null), null, enumType.name()); // the name rides as typeName
    return new Evaluable.Node(PgType.ENUM, enumType.name(), read, operand);
  }

  /**
   * The type modifiers of a cast, and of a {@code varchar(n)} or {@code numeric(p,s)} column, checked as the {@code typmodin}
   * function of the type checks them, {@code null} for none. {@code numeric(p,s)}, {@code varchar(n)}, {@code char(n)}, {@code timestamp(p)},
   * {@code timestamptz(p)} and {@code vector(n)} take one, and {@link Casts#cast} applies it. Any other type with a modifier is
   * {@code 42601}, so none is accepted and then ignored. A timestamp precision above 6 is 6, as in PostgreSQL (which also warns).
   */
  public static int[] typeModifiers(final TypeName name, final PgType target) {
    if (name.modifiers().isEmpty())
      return null;
    if (target != PgType.NUMERIC && target != PgType.VARCHAR && target != PgType.BPCHAR && target != PgType.TIMESTAMP && target != PgType.TIMESTAMPTZ
        && target != PgType.TIME && target != PgType.VECTOR)
      throw new PostgreSQLEvaluationException("42601",
          "type modifier is not allowed for type \"" + String.join(".", name.name()) + "\"");
    final int[] values = new int[name.modifiers().size()];
    for (int i = 0; i < values.length; i++)
      values[i] = integerModifier(name.modifiers().get(i));
    if (values.length > (target == PgType.NUMERIC ? 2 : 1))
      throw invalidModifier(target == PgType.NUMERIC ? "invalid NUMERIC type modifier" : "invalid type modifier");
    final int first = values[0];
    switch (target) {
    case NUMERIC -> {
      if (first < 1 || first > 1000)
        throw invalidModifier("NUMERIC precision " + first + " must be between 1 and 1000");
      if (values.length == 2 && (values[1] < -1000 || values[1] > 1000))
        throw invalidModifier("NUMERIC scale " + values[1] + " must be between -1000 and 1000");
    }
    case VARCHAR, BPCHAR -> {
      final String type = target == PgType.BPCHAR ? "char" : "varchar";
      if (first < 1)
        throw invalidModifier("length for type " + type + " must be at least 1");
      if (first > MAX_VARCHAR_LENGTH)
        throw invalidModifier("length for type " + type + " cannot exceed " + MAX_VARCHAR_LENGTH);
    }
    case TIME -> {
      if (first < 0)
        throw invalidModifier("TIME(" + first + ") precision must not be negative");
      values[0] = Math.min(first, Casts.MAX_TIMESTAMP_PRECISION);
    }
    case TIMESTAMP, TIMESTAMPTZ -> {
      if (first < 0)
        throw invalidModifier("TIMESTAMP(" + first + ")" + (target == PgType.TIMESTAMPTZ ? " WITH TIME ZONE" : "")
            + " precision must not be negative");
      values[0] = Math.min(first, Casts.MAX_TIMESTAMP_PRECISION);
    }
    default -> {
      if (first < 1)
        throw invalidModifier("dimensions for type vector must be at least 1");
      if (first > VectorDistance.MAX_DIMENSIONS)
        throw invalidModifier("dimensions for type vector cannot exceed " + VectorDistance.MAX_DIMENSIONS);
    }
    }
    return values;
  }

  private static int integerModifier(final Expression modifier) {
    if (!(modifier instanceof Expression.IntegerLiteral literal) || literal.value().bitLength() > 31)
      throw PostgreSQLEvaluationException.unsupported("A type modifier has to be an integer constant");
    return literal.value().intValue();
  }

  private static PostgreSQLEvaluationException invalidModifier(final String message) {
    return new PostgreSQLEvaluationException("22023", message);
  }

  /**
   * A cast to an array of one dimension: {@code '{a,b}'::text[]}, {@code ARRAY[1,2]::float8[]}, {@code $1::int4[]}. The value is
   * a list, and the type name of the expression says its element type.
   */
  private Evaluable arrayCast(final Expression.Cast e, final PgType element) {
    final TypeName name = e.type();
    if (!ValueInput.isElementType(element) || name.arrayDimensions() > 1 || !name.modifiers().isEmpty()
        || name.intervalFields() != null)
      throw PostgreSQLEvaluationException.unsupported(
          "The type " + String.join(".", name.name()) + "[] is not supported by the postgresql language");
    final String typeName = "_" + element.typeName();
    if (e.operand() instanceof Expression.ArrayConstructor array && array.elements().isEmpty())
      return new Evaluable.Node(PgType.ARRAY, typeName, row -> List.of(), new Evaluable.Constant(PgType.UNKNOWN, null));
    final Evaluable operand = shown(compile(e.operand()));
    final PgType from = operand.type();
    if (from != PgType.UNKNOWN && !from.isString() && from != PgType.ARRAY && !(from == PgType.VECTOR && element == PgType.FLOAT4))
      throw new PostgreSQLEvaluationException("42846",
          "cannot cast type " + from.displayName() + " to " + element.displayName() + "[]");
    // a uuid casts to and from the text types only
    final PgType source = from == PgType.ARRAY ? ValueInput.elementType(operand.typeName()) : null;
    // a label of an enum type casts to the text types only
    if (from == PgType.ARRAY && ValueInput.isEnumArray(operand.typeName()) && !element.isString())
      throw new PostgreSQLEvaluationException("42846",
          "cannot cast type " + ValueInput.shownType(operand.typeName()) + " to " + element.displayName() + "[]");
    if (source != null && source != element
        && (element == PgType.UUID && !source.isString() || source == PgType.UUID && !element.isString()))
      throw new PostgreSQLEvaluationException("42846",
          "cannot cast type " + source.displayName() + "[] to " + element.displayName() + "[]");
    inferArrayParameter(operand, typeName);
    if (operand instanceof Evaluable.Constant constant) {
      // a bad literal is an error before any row is read
      final Object value = ValueInput.toArray(constant.value(), element);
      return new Evaluable.Node(PgType.ARRAY, typeName, row -> value, operand);
    }
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> ValueInput.toArray(operand.eval(row), element), operand);
  }

  /** {@code ARRAY[a, b]}: the elements take their common type, as the branches of a {@code CASE} do. */
  private Evaluable arrayConstructor(final Expression.ArrayConstructor e) {
    if (e.elements().isEmpty())
      throw new PostgreSQLEvaluationException("42P18",
          "cannot determine type of empty array. Hint: Explicitly cast to the desired type, for example ARRAY[]::integer[]");
    final List<Evaluable> items = new ArrayList<>(e.elements().size());
    for (final Expression element : e.elements())
      items.add(compile(element));
    final PgType element = commonType(items, "ARRAY");
    if (element == PgType.ARRAY)
      return arrayOfArrays(items);
    if (element != PgType.ENUM && !ValueInput.isElementType(element))
      throw PostgreSQLEvaluationException.unsupported("An array of " + element.displayName()
          + " is not supported: one dimension of booleans, numbers, text, bytea, dates or timestamps");
    final Evaluable[] converted = coerceAll(items, element, "ARRAY").toArray(new Evaluable[0]);
    final String typeName = element == PgType.ENUM ? ValueInput.enumArrayType(branchTypeName(element, items)) : "_" + element.typeName();
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> {
      final List<Object> out = new ArrayList<>(converted.length);
      for (final Evaluable item : converted)
        out.add(item.eval(row));
      return out;
    }, converted);
  }

  /**
   * {@code ARRAY[ARRAY[...], ...]}: an array of two dimensions, whose arrays have the element type of the first and one length
   * (fork issue #389). Arrays with no element give the empty array, as in PostgreSQL.
   */
  private Evaluable arrayOfArrays(final List<Evaluable> items) {
    final PgType declared = elementOfArrays(items, "ARRAY");
    if (declared == null || !ValueInput.isElementType(declared))
      throw PostgreSQLEvaluationException.unsupported("An array of arrays of this element type is not supported");
    final Evaluable[] arrays = items.toArray(new Evaluable[0]);
    final String typeName = branchTypeName(PgType.ARRAY, items);
    final EnumTypes labels = ValueInput.isEnumArray(typeName) ? scope.enumType(ValueInput.enumElement(typeName)) : null;
    return new Evaluable.Node(PgType.ARRAY, typeName, row -> {
      final List<Object> out = new ArrayList<>(arrays.length);
      for (final Evaluable array : arrays)
        out.add(labels == null ? ValueInput.toArray(array.eval(row), declared) : enumLabels(array.eval(row), labels));
      return ValueInput.matchingArrays(out);
    }, arrays);
  }

  /**
   * {@code interval 'text'}, {@code interval 'N' day} and {@code CAST('text' AS interval)}: a string read by the input function
   * of {@code interval}, with the single field restriction of the literal, if any. A precision, an array, a range of fields
   * ({@code day to second}) and any operand that is not a string are refused.
   */
  private Evaluable intervalCast(final Expression.Cast e) {
    final TypeName name = e.type();
    final String field = name.intervalFields();
    if (name.arrayDimensions() > 0 || !name.modifiers().isEmpty() || !PgInterval.isSupportedField(field))
      throw PostgreSQLEvaluationException.unsupported("The type interval"
          + (field != null ? " " + field : name.arrayDimensions() > 0 ? "[]" : "(p)")
          + " is not supported by the postgresql language: only a single field (year, month, day, hour, minute, second) is read");
    final Evaluable operand = shown(compile(e.operand()));
    final PgType from = operand.type();
    if (from == PgType.INTERVAL && field == null)
      return operand;
    if (from != PgType.UNKNOWN && !from.isString())
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + from.displayName() + " to interval");
    inferParameter(operand, PgType.INTERVAL);
    if (operand instanceof Evaluable.Constant constant)
      return new Evaluable.Constant(PgType.INTERVAL, constant.value() == null ? null : PgInterval.parse((String) constant.value(), field));
    return new Evaluable.Node(PgType.INTERVAL, row -> {
      final Object value = operand.eval(row);
      return value == null ? null : PgInterval.parse((String) value, field);
    }, operand);
  }

  // ---- functions ----

  /** The types of the arguments of a call, for the error of a call that the language cannot type. */
  public PgType[] argumentTypes(final Expression.FunctionCall call) {
    return types(compileArguments(call.args()));
  }

  /**
   * An argument of a function that takes a whole row ({@code to_jsonb(m)}, {@code row_to_json(m)}, {@code json_agg(m)}): the
   * value, or else, for the name of a relation that is no column, the row as the JSON object that {@code row_to_json} writes,
   * of the type {@link #RECORD} (fork issue #387). A row whose columns are all {@code NULL} is refused, because the row that an
   * outer join adds for no match is {@code NULL} itself in PostgreSQL and the language cannot tell the two apart.
   */
  public Evaluable rowOrValue(final Expression argument) {
    return rowOrValue(argument, false);
  }

  /**
   * As {@link #rowOrValue(Expression)}; with {@code jsonb}, for {@code to_jsonb} and {@code jsonb_agg}, a whole row is the
   * {@code jsonb} object of its typed columns, so that a {@code numeric} keeps its scale ({@code 10.50}) as in PostgreSQL, which
   * reading the JSON text again would not.
   */
  public Evaluable rowOrValue(final Expression argument, final boolean jsonb) {
    try {
      return compile(argument);
    } catch (final PostgreSQLReferenceException notAColumn) {
      if (!notAColumn.isWholeRow() || !(argument instanceof Expression.ColumnRef reference) || !reference.qualifier().isEmpty())
        throw notAColumn;
      final List<Name> columns = scope.rowColumns(reference.column());
      if (columns == null || columns.isEmpty())
        throw notAColumn;
      final Evaluable[] values = new Evaluable[columns.size()];
      for (int i = 0; i < values.length; i++)
        values[i] = compile(new Expression.ColumnRef(reference.position(), List.of(reference.column()), columns.get(i)));
      final String relation = reference.column().value();
      if (jsonb)
        return new Evaluable.Node(PgType.JSONB, row -> {
          final Map<Object, Object> out = new LinkedHashMap<>();
          boolean allNull = true;
          for (int i = 0; i < values.length; i++) {
            final Object value = values[i].eval(row);
            allNull &= value == null;
            // a member that is the JSON null is the Java null, as everywhere else in a jsonb value (fork issue #567)
            out.put(columns.get(i).value(), value == null ? null : Jsonb.of(value, values[i].type(), values[i].typeName()));
          }
          if (allNull)
            throw PostgreSQLEvaluationException.unsupported("A whole row of \"" + relation + "\" whose columns are all NULL is not"
                + " supported by the postgresql language, because the language cannot tell it from the NULL row of an outer join");
          return out;
        }, values);
      return new Evaluable.Node(PgType.JSON, RECORD, row -> {
        final StringBuilder out = new StringBuilder("{");
        boolean allNull = true;
        for (int i = 0; i < values.length; i++) {
          if (i > 0)
            out.append(',');
          Jsonb.quote(columns.get(i).value(), out);
          out.append(':');
          final Object value = values[i].eval(row);
          allNull &= value == null;
          Json.append(out, value, values[i].type(), values[i].typeName());
        }
        if (allNull)
          throw PostgreSQLEvaluationException.unsupported("A whole row of \"" + relation + "\" whose columns are all NULL is not"
              + " supported by the postgresql language, because the language cannot tell it from the NULL row of an outer join");
        return new Json.Value(out.append('}').toString());
      }, values);
    }
  }

  private Evaluable[] compileArguments(final List<Expression> arguments) {
    final Evaluable[] out = new Evaluable[arguments.size()];
    for (int i = 0; i < out.length; i++)
      out[i] = compile(arguments.get(i));
    return out;
  }

  /**
   * An advisory lock function of a {@code bigint} key or of two {@code integer} keys (fork issue #382). The lock functions are void
   * (a {@code void} column, fork issue #422), the others answer whether they took or released the lock. Strict, and evaluated each time: the node lists no
   * input, so a call of constants is never folded into one value.
   */
  private static Evaluable advisoryLock(final String name, final Evaluable[] args) {
    final boolean pair = args.length == 2;
    final Evaluable[] keys = pair ? arguments(name, args, PgType.INT4, PgType.INT4) : arguments(name, args, PgType.INT8);
    final boolean shared = name.endsWith("_shared");
    final boolean transaction = name.contains("_xact_");
    final boolean attempt = name.startsWith("pg_try_");
    final boolean unlock = name.startsWith("pg_advisory_unlock");
    return new Evaluable.Node(attempt || unlock ? PgType.BOOL : PgType.VOID, row -> {
      final Object first = keys[0].eval(row);
      final Object second = pair ? keys[1].eval(row) : null;
      if (first == null || pair && second == null)
        return null;
      final long key = pair ?
          ((long) ((Number) first).intValue() << 32) | (((Number) second).intValue() & 0xFFFFFFFFL) :
          ((Number) first).longValue();
      final int space = pair ? AdvisoryLocks.TWO_INTEGERS : AdvisoryLocks.BIGINT;
      final AdvisoryLocks.Session session = AdvisoryLocks.session(name);
      if (unlock)
        return session.unlock(key, space, shared);
      if (attempt)
        return session.tryLock(key, space, shared, transaction);
      session.lock(key, space, shared, transaction);
      return "";
    });
  }

  /** The function that the assignment of a member, {@code SET j['k'] = v}, stands for: the column, the value, and the subscripts. */
  public static final String SET_SUBSCRIPT = "set subscript";

  private Evaluable setSubscript(final Expression.FunctionCall call, final Evaluable[] args) {
    // a statement can write the name in quotes
    if (args.length < 3)
      throw PostgreSQLEvaluationException.noFunction(SET_SUBSCRIPT, args);
    final Evaluable target = args[0];
    if (target.type() == PgType.ARRAY)
      throw new PostgreSQLFeatureNotSupportedException("The assignment of one element of an array is not supported by the postgresql"
          + " language (" + call.position() + ")", "Write the whole array, as in SET a = ARRAY[1, 2] or SET a = array_replace(a, 1, 2)");
    if (target.type() != PgType.JSONB)
      throw new PostgreSQLEvaluationException("42804",
          "cannot subscript type " + target.type().displayName() + " because it does not support subscripting");
    final Evaluable value = implicit(args[1], PgType.JSONB);
    if (value == null) {
      Expression column = call;
      while (column instanceof Expression.FunctionCall inner)
        column = inner.args().getFirst();
      if (!(column instanceof Expression.ColumnRef))
        throw PostgreSQLEvaluationException.noFunction(SET_SUBSCRIPT, args);
      throw new PostgreSQLEvaluationException("42804", "subscripted assignment to \"" + ((Expression.ColumnRef) column).column().value()
          + "\" requires type jsonb but expression is of type " + args[1].type().displayName()
          + ". Hint: You will need to rewrite or cast the expression.");
    }
    final Evaluable[] steps = new Evaluable[args.length - 2];
    for (int i = 0; i < steps.length; i++) {
      final PgType type = args[i + 2].type();
      steps[i] = type == PgType.INT2 || type == PgType.INT4 ? args[i + 2] : implicit(args[i + 2], PgType.TEXT);
      if (steps[i] == null || type.isNumber() && steps[i] != args[i + 2])
        throw new PostgreSQLEvaluationException("42804", "subscript type " + type.displayName()
            + " is not supported. Hint: jsonb subscript must be coercible to either integer or text.");
    }
    final boolean integer = steps[0].type().isInteger();
    final Evaluable[] inputs = Arrays.copyOf(args, args.length);
    inputs[1] = value;
    System.arraycopy(steps, 0, inputs, 2, steps.length);
    return new Evaluable.Node(PgType.JSONB, row -> {
      final List<String> path = new ArrayList<>(steps.length);
      for (final Evaluable step : steps) {
        final Object at = step.eval(row);
        if (at == null)
          throw new PostgreSQLEvaluationException("22004", "jsonb subscript in assignment must not be null");
        path.add(at.toString());
      }
      return Jsonb.wrap(Jsonb.assign(target.eval(row), integer, path, value.eval(row)));
    }, inputs);
  }

  /** {@link #strictCall} with a type name that says more than the type: an array of text is {@code _text}. */
  private static Evaluable strictCall(final PgType type, final String typeName, final Evaluable[] arguments,
      final Function<Object[], Object> function) {
    return new Evaluable.Node(type, typeName == null ? type.typeName() : typeName, row -> {
      final Object[] values = new Object[arguments.length];
      for (int i = 0; i < values.length; i++) {
        values[i] = arguments[i].eval(row);
        if (values[i] == null)
          return null;
      }
      return function.apply(values);
    }, arguments);
  }

  /** A function that returns {@code NULL} when an argument is {@code NULL}. */
  private static Evaluable.Node strictCall(final PgType type, final Evaluable[] arguments, final Function<Object[], Object> function) {
    return new Evaluable.Node(type, row -> {
      final Object[] values = new Object[arguments.length];
      for (int i = 0; i < values.length; i++) {
        values[i] = arguments[i].eval(row);
        if (values[i] == null)
          return null;
      }
      return function.apply(values);
    }, arguments);
  }

  // ---- oid, regclass, regtype, and regnamespace ----

  /**
   * Whether equal values of the two sides are equal for {@code =}, so that a hash of them finds the pairs. Two different object
   * types that are held as names compare as their OIDs.
   */
  public static boolean sameHashDomain(final Evaluable left, final Evaluable right) {
    final String a = objectKind(left);
    final String b = objectKind(right);
    // an oid is held as a number, as an integer is
    return Objects.equals(a, b) || a == null && "oid".equals(b) || b == null && "oid".equals(a);
  }

  /**
   * The OID of each value of {@code side} where it is held as a name, {@code null} where it is not: a key that meets the OIDs of
   * another object type.
   */
  public Function<Object, Object> oidKey(final Evaluable side) {
    final String kind = objectKind(side);
    return kind == null || "oid".equals(kind) ? null : value -> value == null ? null : objectNumbers().oid(kind, (String) value);
  }

  /**
   * The types whose values name an object of the database. An {@code oid} is held as a {@code bigint}, a value of the other
   * three as the name that PostgreSQL prints; the type name of the expression tells them apart (fork issue #1011).
   */
  private static final String[] OBJECT_TYPES = { "oid", "regclass", "regtype", "regnamespace" };

  /** The type of {@link #OBJECT_TYPES} that the expression has, {@code null} for none. */
  private static String objectKind(final Evaluable expression) {
    final PgType type = expression.type();
    if (type != PgType.TEXT && type != PgType.INT8)
      return null;
    final String name = expression.typeName();
    return switch (name) {
      case "oid" -> type == PgType.INT8 ? name : null;
      case "regclass", "regtype", "regnamespace" -> type == PgType.TEXT ? name : null;
      default -> null;
    };
  }

  private ObjectNumbers objectNumbers() {
    if (objectNumbers == null)
      objectNumbers = new ObjectNumbers(scope.catalog());
    return objectNumbers;
  }

  private Evaluable objectCast(final Expression.Cast e, final String kind) {
    final boolean oid = "oid".equals(kind);
    final Evaluable operand = compile(e.operand());
    final PgType from = operand.type();
    if (operand instanceof Evaluable.Constant constant && constant.parameter() != null && from == PgType.UNKNOWN)
      constant.parameter().inferObject(oid ? PgType.INT8 : PgType.TEXT, kind);
    final String source = operand instanceof Evaluable.Constant constant && kind.equals(constant.arrayName()) ? kind
        : objectKind(operand);
    if (kind.equals(source))
      return operand;
    if (source != null) {
      if (oid)
        return numberOfObject(source, operand, PgType.INT8, "oid");
      if (!"oid".equals(source))
        throw new PostgreSQLEvaluationException("42846", "cannot cast type " + source + " to " + kind);
      return objectOfNumber(kind, operand);
    }
    if (from.isInteger())
      return objectOfNumber(kind, operand);
    if (from != PgType.UNKNOWN && !from.isText())
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + from.displayName() + " to " + kind);
    if (oid) {
      final Evaluable[] a = arguments(kind, new Evaluable[] { operand }, PgType.TEXT);
      return readNow(e, strictCall(PgType.INT8, kind, a, v -> oidOfText((String) v[0])));
    }
    final Evaluable[] a = arguments(kind, new Evaluable[] { operand }, PgType.TEXT);
    return switch (kind) {
      case "regclass" -> readNow(e, regclass("regclass", operand, true));
      case "regtype" -> readNow(e, strictCall(PgType.TEXT, kind, a, v -> {
        final String text = ((String) v[0]).strip();
        return "-".equals(text) ? "-" : ObjectNumbers.isNumber(text) ? objectNumbers().name(kind, oidOfText(text))
            : regtypeName((String) v[0]);
      }));
      default -> readNow(e, strictCall(PgType.TEXT, kind, a, v -> objectNumbers().namespaceName((String) v[0])));
    };
  }

  /** What {@code oidin} reads: a number from 0 to 4294967295, or one below zero, which wraps as in PostgreSQL. */
  private static long oidOfText(final String written) {
    final String text = written.strip();
    final boolean negative = text.startsWith("-");
    if (!ObjectNumbers.isNumber(negative ? text.substring(1) : text))
      throw new PostgreSQLEvaluationException("22P02", "invalid input syntax for type oid: \"" + written + "\"");
    final long number = Long.parseLong(text);
    if (number > 0xFFFF_FFFFL || number < Integer.MIN_VALUE)
      throw new PostgreSQLEvaluationException("22003", "value \"" + written + "\" is out of range for type oid");
    return number & 0xFFFF_FFFFL;
  }

  /** An integer as a value of an object type. */
  private Evaluable objectOfNumber(final String kind, final Evaluable operand) {
    final boolean oid = "oid".equals(kind);
    final boolean wide = operand.type() == PgType.INT8;
    return strictCall(oid ? PgType.INT8 : PgType.TEXT, kind, new Evaluable[] { operand }, v -> {
      long number = ((Number) v[0]).longValue();
      // an int2 or int4 below zero wraps, as PostgreSQL's cast of the four bytes does; a bigint has to be in range
      if (!wide)
        number &= 0xFFFF_FFFFL;
      else if (number < 0 || number > 0xFFFF_FFFFL)
        throw new PostgreSQLEvaluationException("22003", "OID out of range");
      return oid ? (Object) number : objectNumbers().name(kind, number);
    });
  }

  /** The number of a value of an object type, as {@code int4}, {@code int8}, or the {@code oid} that another such type casts to. */
  private Evaluable numberOfObject(final String kind, final Evaluable operand, final PgType target, final String typeName) {
    if (target != PgType.INT4 && target != PgType.INT8)
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + kind + " to " + target.displayName());
    final boolean named = !"oid".equals(kind);
    return new Evaluable.Node(target, typeName, row -> {
      final Object value = operand.eval(row);
      if (value == null)
        return null;
      final long number = named ? objectNumbers().oid(kind, (String) value) : ((Number) value).longValue();
      return target == PgType.INT4 ? (Object) (int) number : (Object) number;
    }, operand);
  }

  /** The {@code 42883} that names the object type, which the type that holds its value does not. */
  private static PostgreSQLEvaluationException noObjectOperator(final String operator, final Evaluable left, final Evaluable right) {
    final String a = objectKind(left);
    final String b = objectKind(right);
    return new PostgreSQLEvaluationException("42883", "operator does not exist: " + (a != null ? a : left.type().displayName()) + " "
        + operator + " " + (b != null ? b : right.type().displayName()));
  }

  /**
   * A comparison with an object type is one of OIDs, as in PostgreSQL, where {@code regclass} and its kind have no operators of
   * their own and are cast to {@code oid}: the other side is another object type, an integer, or a literal or a parameter that
   * is read as an {@code oid}. So {@code 'person'::regclass = 'person'} is {@code 22P02}, and text has no such operator.
   */
  private Unified unifyObject(final String operator, final Evaluable left, final Evaluable right) {
    return new Unified(PgType.INT8, oidSide(operator, left, left, right), oidSide(operator, right, left, right));
  }

  private Evaluable oidSide(final String operator, final Evaluable side, final Evaluable left, final Evaluable right) {
    final String kind = objectKind(side);
    if (kind != null)
      return "oid".equals(kind) ? side : numberOfObject(kind, side, PgType.INT8, "int8");
    if (side.type().isInteger())
      return implicit(side, PgType.INT8);
    if (side.type() != PgType.UNKNOWN || !(side instanceof Evaluable.Constant constant))
      throw noObjectOperator(operator, left, right);
    if (constant.parameter() != null)
      constant.parameter().inferObject(PgType.INT8, "oid");
    return new Evaluable.Constant(PgType.INT8, constant.value() == null ? null : oidOfText((String) constant.value()));
  }

  /** Whether a type name is this type of {@code pg_catalog}, written bare or with the schema, and no array of it. */
  private static boolean isCatalogType(final TypeName name, final String type) {
    final List<String> parts = name.name();
    return name.arrayDimensions() == 0 && type.equalsIgnoreCase(parts.get(parts.size() - 1))
        && (parts.size() == 1 || parts.size() == 2 && "pg_catalog".equals(parts.get(0)));
  }

  /** The longest {@code name} in bytes: PostgreSQL's NAMEDATALEN of 64 less the terminator. */
  private static final int NAME_BYTES = 63;

  /**
   * {@code x::name} (fork issue #560): the text, cut to 63 bytes at a character boundary as PostgreSQL's {@code namein} does. Only
   * text has a cast to {@code name}; any other type is {@code 42846}.
   */
  private Evaluable nameCast(final Evaluable operand) {
    if (operand.type() != PgType.UNKNOWN && !operand.type().isText())
      throw new PostgreSQLEvaluationException("42846", "cannot cast type " + operand.type().displayName() + " to name");
    final Evaluable[] a = arguments("name", new Evaluable[] { operand }, PgType.TEXT);
    return strictCall(PgType.TEXT, "name", a, v -> cutToNameLength((String) v[0]));
  }

  private static String cutToNameLength(final String text) {
    if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= NAME_BYTES)
      return text;
    int bytes = 0;
    int end = 0;
    while (end < text.length()) {
      final int point = text.codePointAt(end);
      final int width = new String(Character.toChars(point)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      if (bytes + width > NAME_BYTES)
        break;
      bytes += width;
      end += Character.charCount(point);
    }
    return text.substring(0, end);
  }

  /**
   * PostgreSQL reads a literal as it parses the statement, so the name of nothing is refused also where no row evaluates the cast
   * (fork issue #948). {@code cast} is that of {@code e}.
   */
  private static Evaluable readNow(final Expression.Cast e, final Evaluable cast) {
    // digits and a dash are an OID to PostgreSQL, not a name
    if (e.operand() instanceof Expression.StringLiteral literal && !literal.value().strip().matches("-|\\d+"))
      cast.eval(new Object[0]);
    return cast;
  }

  /** The types of PostgreSQL that the language lacks. */
  private static final Set<String> LACKING_TYPES = Set.of(("aclitem bit box char cid cidr circle datemultirange daterange gtsvector inet int2vector "
      + "int4multirange int4range int8multirange int8range jsonpath line lseg macaddr macaddr8 money nummultirange numrange oid oidvector path "
      + "point polygon refcursor regcollation regconfig regdictionary regnamespace regoper regoperator regproc regprocedure regrole tid timetz "
      + "tsmultirange tsquery tsrange tstzmultirange tstzrange tsvector txid_snapshot varbit xid xid8 xml").split(" "));

  private String regtypeName(final String written) {
    String text = written.trim().toLowerCase(Locale.ROOT);
    if (text.startsWith("pg_catalog."))
      text = text.substring("pg_catalog.".length());
    final boolean array = text.endsWith("[]");
    if (array)
      text = text.substring(0, text.length() - 2).trim();
    final String shown;
    switch (text) {
    case "name", "oid", "regtype", "regclass", "regnamespace", "double precision", "character varying", "timestamp without time zone",
        "timestamp with time zone":
      shown = text;
      break;
    default: {
      final PgType type = text.isEmpty() || text.contains(".") || text.contains(" ") ? null : PgType.byName(List.of(text));
      if (type == null || type == PgType.ARRAY) {
        String own = text.startsWith("public.") ? text.substring("public.".length()) : text;
        // a name in double quotes keeps its case
        final List<Identifier> parts = own.startsWith("\"") ? RegClass.parse(array ? written.substring(0, written.lastIndexOf('[')) : written)
            : null;
        if (parts != null)
          own = parts.get(parts.size() - 1).folded();
        final EnumTypes enumType = scope.enumType(own);
        if (enumType != null)
          return Format.quoteIdent(enumType.name()) + (array ? "[]" : "");
        // the row type of a table or of a view, and the array types under their own names (fork issue #952)
        final String rowType = rowType(written, array);
        if (rowType != null)
          return rowType;
        if (LACKING_TYPES.contains(text))
          throw PostgreSQLEvaluationException.unsupported("The type " + written.trim() + " is not supported by the postgresql language");
        throw new PostgreSQLEvaluationException("42704", "type \"" + written + "\" does not exist");
      }
      shown = type.displayName();
    }
    }
    return array ? shown + "[]" : shown;
  }

  /**
   * What {@code regtype} prints for the row type of a table or of a view, its array type, or the array type of an enum type under
   * its own name, {@code null} when the text names none. The name is read as {@code regclass} reads it, and found as a relation is
   * (fork issue #867): without a schema only when the {@code search_path} has that of the tables.
   */
  private String rowType(final String written, final boolean array) {
    String name = written.trim();
    if (array)
      name = name.substring(0, name.length() - 2);
    final List<Identifier> parts = RegClass.parse(name);
    if (parts == null || parts.size() > 2 || parts.size() == 2 && !RelationalCatalog.SCHEMA.equals(parts.get(0).folded()))
      return null;
    final Identifier identifier = parts.get(parts.size() - 1);
    final RelationalCatalog catalog = scope.catalog();
    if (catalog == null || catalog.database() == null) {
      final EnumTypes enumType = !array && identifier.folded().startsWith("_") ? scope.enumType(identifier.folded().substring(1)) : null;
      return enumType == null ? null : Format.quoteIdent(enumType.name()) + "[]";
    }
    final boolean skipped = RegClass.searchPathSkips(catalog);
    final boolean found = !skipped || parts.size() == 2;
    final String schema = skipped ? RelationalCatalog.SCHEMA + "." : "";
    final RelationalCatalog.TypeNames names = catalog.typeNames();
    final String relation = found ? Identifiers.resolve(identifier, names.relations(), PostgreSQLAmbiguousIdentifierException::table) :
        null;
    if (relation != null)
      return schema + Format.quoteIdent(relation) + (array ? "[]" : "");
    if (array || !identifier.folded().startsWith("_"))
      return null;
    final Set<String> enums = names.enums();
    final String element = Identifiers.resolve(identifier, names.byArrayName(), PostgreSQLAmbiguousIdentifierException::table);
    if (element == null || !enums.contains(element) && !found)
      return null;
    return (enums.contains(element) ? "" : schema) + Format.quoteIdent(element) + "[]";
  }

  /**
   * {@code to_regclass(text)} ({@code required} false) and the cast {@code ::regclass} (true) of a name, as {@link RegClass} reads it
   * (fork issue #247). The language has no OIDs: the value is the name as PostgreSQL prints a {@code regclass}.
   */
  private Evaluable regclass(final String name, final Evaluable operand, final boolean required) {
    final RelationalCatalog catalog = scope.catalog();
    if (catalog == null)
      throw PostgreSQLEvaluationException.unsupported((required ? "A regclass cast" : "to_regclass") + " in this place is not supported");
    if (operand.type() != PgType.UNKNOWN && !operand.type().isText())
      throw PostgreSQLEvaluationException.unsupported("A regclass of a " + operand.type().displayName()
          + " value is not supported: the language has no OIDs, write the name of the relation as text");
    final Evaluable[] a = arguments(name, new Evaluable[] { operand }, PgType.TEXT);
    return strictCall(PgType.TEXT, "regclass", a, v -> {
      final String text = ((String) v[0]).strip();
      return "-".equals(text) || ObjectNumbers.isNumber(text) ? objectNumbers().name("regclass", oidOfText(text.equals("-") ? "0" : text))
          : RegClass.lookup(catalog, (String) v[0], required);
    });
  }

  /**
   * {@code nextval(sequence)}, {@code setval(sequence, value [, is_called])} and {@code pg_get_serial_sequence(table, column)}
   * (fork issue #477): the counter of a {@code serial} or identity column. Strict, as in PostgreSQL, and never folded: each call
   * on each row takes a value or sets one, so the node has no input.
   */
  private Evaluable sequenceFunction(final String name, final Evaluable[] args) {
    final RelationalCatalog catalog = scope.catalog();
    if (catalog == null || catalog.database() == null)
      throw PostgreSQLEvaluationException.unsupported("The function " + name + " in this place is not supported");
    final Evaluable[] a = switch (name) {
      case "nextval", "currval" -> arguments(name, args, PgType.TEXT);
      case "lastval" -> arguments(name, args);
      case "pg_get_serial_sequence" -> arguments(name, args, PgType.TEXT, PgType.TEXT);
      default -> args.length == 3 ? arguments(name, args, PgType.TEXT, PgType.INT8, PgType.BOOL)
          : arguments(name, args, PgType.TEXT, PgType.INT8);
    };
    final PgType type = "pg_get_serial_sequence".equals(name) ? PgType.TEXT : PgType.INT8;
    return new Evaluable.Node(type, row -> {
      final Object[] values = new Object[a.length];
      for (int i = 0; i < values.length; i++) {
        values[i] = a[i].eval(row);
        if (values[i] == null)
          return null;
      }
      return switch (name) {
        case "nextval" -> SequenceFunctions.next(catalog, (String) values[0]);
        case "currval" -> SequenceFunctions.current(catalog, (String) values[0]);
        case "lastval" -> SequenceFunctions.lastValue(catalog);
        case "pg_get_serial_sequence" -> SequenceFunctions.serialSequence(catalog, (String) values[0], (String) values[1]);
        default -> SequenceFunctions.set(catalog, (String) values[0], ((Number) values[1]).longValue(),
            values.length < 3 || Boolean.TRUE.equals(values[2]));
      };
    });
  }

  /** The size of a relation or of the database in bytes, and a size as a text (fork issue #852). */
  private Evaluable sizeFunction(final String name, final Evaluable[] args) {
    if ("pg_size_pretty".equals(name)) {
      // of bigint and of numeric: PostgreSQL does not choose between them for an integer or a literal
      if (args.length == 1 && (args[0].type() == PgType.UNKNOWN || args[0].type() == PgType.INT2 || args[0].type() == PgType.INT4))
        throw new PostgreSQLEvaluationException("42725", "function pg_size_pretty(" + args[0].type().displayName() + ") is not unique."
            + " Hint: Could not choose a best candidate function. You might need to add explicit type casts.");
      final Evaluable[] a = arguments(name, args, PgType.NUMERIC);
      return strictCall(PgType.TEXT, a, v -> RelationSizes.pretty((BigDecimal) v[0]));
    }
    final RelationalCatalog catalog = scope.catalog();
    if (catalog == null || catalog.database() == null)
      throw PostgreSQLEvaluationException.unsupported("The function " + name + " in this place is not supported");
    final boolean fork = "pg_relation_size".equals(name) && args.length == 2;
    // a text is a regclass here, as in PostgreSQL
    final Evaluable[] a = fork ? arguments(name, args, PgType.TEXT, PgType.TEXT) : arguments(name, args, PgType.TEXT);
    // it reads the files each time, so it is never folded into a constant: no input is declared
    return new Evaluable.Node(PgType.INT8, row -> {
      final String written = (String) a[0].eval(row);
      final String part = fork ? (String) a[1].eval(row) : "main";
      if (written == null || part == null)
        return null;
      if ("pg_database_size".equals(name)) {
        if (!written.equals(SessionIdentity.database()))
          throw new PostgreSQLUndefinedDatabaseException(written, SessionIdentity.database());
        return RelationSizes.ofDatabase(catalog.database());
      }
      final long size = RegClass.size(catalog, name, written);
      return RelationSizes.isMainFork(part) ? size : 0L;
    });
  }

  /** The arguments converted to the given types, one each; a call with other arguments is no function of the language. */
  private static Evaluable[] arguments(final String name, final Evaluable[] arguments, final PgType... types) {
    if (arguments.length != types.length)
      throw PostgreSQLEvaluationException.noFunction(name, types(arguments));
    final Evaluable[] out = new Evaluable[arguments.length];
    for (int i = 0; i < out.length; i++)
      out[i] = require(arguments[i], types[i], name, arguments);
    return out;
  }

  /**
   * The functions whose value depends on nothing but their arguments, whatever the types of these are, so that the workers of a
   * parallel scan may compute them (fork issue #759). Not here: a function that reads the clock, the time zone, or another setting of
   * the session, the random seed, a sequence, or the schema, or that writes a value of any type as a text, for which it may need the
   * time zone; and {@code repeat}, {@code lpad}, and {@code rpad}, whose texts can be so large that one at a time is enough. {@code extract} and {@code date_trunc} decide by the type of their argument.
   */
  private static final Set<String> PURE_FUNCTIONS = Set.of("lower", "upper", "initcap", "reverse", "length", "char_length",
      "character_length", "octet_length", "bit_length", "strpos", "position", "btrim", "ltrim", "rtrim", "substring", "substr", "replace",
      "left", "right", "split_part", "starts_with", "translate", "ascii", "chr", "md5", "abs", "round",
      "trunc", "floor", "ceil", "ceiling", "sqrt", "mod", "power", "pow", "sign", "exp", "ln", "log", "log10", "cbrt", "degrees", "radians",
      "sin", "cos", "tan", "cot", "asin", "acos", "atan", "atan2", "sinh", "cosh", "tanh", "asinh", "acosh", "atanh", "div", "gcd", "lcm",
      "factorial", "width_bucket", "scale", "min_scale", "trim_scale", "to_hex");

  private static Evaluable pureFunction(final Expression.FunctionCall call, final Evaluable compiled) {
    return compiled instanceof Evaluable.Node node && PURE_FUNCTIONS.contains(
        call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT)) ? node.asPure() : compiled;
  }

  private Evaluable function(final Expression.FunctionCall call) {
    if (call.over() != null)
      throw new PostgreSQLEvaluationException("42P20", "window functions are not allowed in this context");
    if (call.name().size() > 2 || (call.name().size() == 2 && !"pg_catalog".equals(call.name().get(0).value())))
      throw PostgreSQLEvaluationException.unsupported("The function " + call.name().get(0).value() + "." + call.name().get(1).value()
          + " is not supported");
    final String name = call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT);
    if (READ_BY_LETTERS.contains(name) || name.startsWith("regexp_"))
      refuseCollatedLetters("The function " + name, call.args());
    if (isAggregate(call))
      throw new PostgreSQLEvaluationException("42803", "aggregate functions are not allowed in this context");
    if (UNSUPPORTED_AGGREGATES.contains(name))
      throw PostgreSQLEvaluationException.unsupported("The aggregate function " + name + " is not supported");
    if (!call.orderBy().isEmpty() || call.filter() != null) {
      // the call without them first, so that a function that does not exist answers as it would anyway
      function(new Expression.FunctionCall(call.position(), call.name(), call.args(), call.distinct(), call.star()));
      throw new PostgreSQLEvaluationException("42809", (call.orderBy().isEmpty() ? "FILTER" : "ORDER BY") + " specified, but "
          + name + " is not an aggregate function");
    }
    if (call.distinct() || call.star())
      throw PostgreSQLEvaluationException.noFunction(name, argumentTypes(call));
    final boolean takesRow = call.args().size() == 1 && ("to_jsonb".equals(name) || "to_json".equals(name)
        || "row_to_json".equals(name));
    final Evaluable[] args = takesRow ? new Evaluable[] { rowOrValue(call.args().get(0), "to_jsonb".equals(name)) } : compileArguments(call.args());
    if (takesRow && !"to_jsonb".equals(name) && RECORD.equals(args[0].typeName())) {
      // row_to_json and to_json of a whole row: the object that the row is already
      final Evaluable row = args[0];
      return new Evaluable.Node(PgType.JSON, values -> row.eval(values), row);
    }
    final PgType text = PgType.TEXT;
    final PgType int4 = PgType.INT4;
    switch (name) {
    case "current_schema":
      // the one schema that the language has its tables in, as its catalog says (fork issue #377)
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return new Evaluable.Node(PgType.TEXT, "name", row -> SessionSettings.currentSchema(RelationalCatalog.SCHEMA));
    case "current_schemas": {
      // the same schemas as current_schema reads, with the catalog that every session searches first if asked (fork issue #1004)
      final Evaluable[] a = arguments(name, args, PgType.BOOL);
      return strictCall(PgType.ARRAY, "_name", a, v -> {
        final List<String> schemas = new ArrayList<>(SessionSettings.currentSchemas(RelationalCatalog.SCHEMA));
        if ((Boolean) v[0] && !schemas.contains("pg_catalog"))
          schemas.addFirst("pg_catalog");
        return schemas;
      });
    }
    case "current_setting": {
      // the value SHOW answers on the connection, NULL for no such setting with missing_ok, else 42704 (fork issue #247)
      if (args.length == 1)
        return strictCall(text, arguments(name, args, text), v -> SessionSettings.value((String) v[0], false));
      final Evaluable[] a = arguments(name, args, text, PgType.BOOL);
      return strictCall(text, a, v -> SessionSettings.value((String) v[0], (Boolean) v[1]));
    }
    case "set_config": {
      // the setting kept for the session, or for the open transaction with is_local, and its value as the answer (fork issue #547)
      final Evaluable[] a = arguments(name, args, text, text, PgType.BOOL);
      return strictCall(text, a, v -> SessionSettings.assign((String) v[0], (String) v[1], (Boolean) v[2]));
    }
    case "current_user":
    case "session_user":
    case "user":
    case "current_role":
    case "current_database":
    case "current_catalog":
    case "version": {
      // the values that the wire answers for these alone: the user of the connection, the database, the server (fork issue #242)
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return switch (name) {
        // the identifiers are of the type name, as in PostgreSQL (fork issue #560)
        case "current_database", "current_catalog" -> new Evaluable.Node(PgType.TEXT, "name", row -> SessionIdentity.database());
        case "version" -> new Evaluable.Node(PgType.TEXT, row -> SessionIdentity.version());
        default -> new Evaluable.Node(PgType.TEXT, "name", row -> SessionIdentity.user(name));
      };
    }
    case "inet_server_addr":
      // the address of the server on the connection, as the text of the inet of one host; NULL without one (fork issue #242)
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return new Evaluable.Node(PgType.TEXT, row -> SessionIdentity.serverAddress());
    case "to_regclass":
      // the relation a name names, or NULL (fork issue #247)
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return regclass(name, args[0], false);
    case "nextval", "setval", "currval", "lastval", "pg_get_serial_sequence":
      return sequenceFunction(name, args);
    case "gen_random_uuid": {
      // a version 4 uuid. Not strict and not constant: one per row
      if (args.length != 0) {
        final PgType[] types = new PgType[args.length];
        for (int i = 0; i < types.length; i++)
          types[i] = args[i].type();
        throw PostgreSQLEvaluationException.noFunction(name, types);
      }
      return new Evaluable.Node(PgType.UUID, row -> java.util.UUID.randomUUID().toString());
    }
    case "random":
      // a double precision with 0 <= x < 1, a new one for each call and so for each row: a node with no input is never folded
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return new Evaluable.Node(PgType.FLOAT8, row -> SessionRandom.next());
    case "setseed": {
      // void, strict, and never folded (no input is declared): it seeds the generator of the session each time it runs
      final Evaluable[] seed = arguments(name, args, PgType.FLOAT8);
      return new Evaluable.Node(PgType.VOID, row -> {
        final Object value = seed[0].eval(row);
        if (value == null)
          return null;
        final double number = (Double) value;
        if (!(number >= -1.0 && number <= 1.0))
          throw new PostgreSQLEvaluationException("22023",
              "setseed parameter " + Casts.toText(number, PgType.FLOAT8) + " is out of allowed range [-1,1]");
        SessionRandom.setSeed(number);
        return "";
      });
    }
    case "lower": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> Text.lower((String) v[0]));
    }
    case "upper": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> Text.upper((String) v[0]));
    }
    case "similar_to_escape": {
      final Evaluable[] a = args.length == 2 ? arguments(name, args, text, text) : arguments(name, args, text);
      return strictCall(text, a, v -> Text.similarToRegex((String) v[0], v.length == 2 ? (String) v[1] : "\\"));
    }
    case "l2_distance", "cosine_distance", "inner_product", "l1_distance":
      return VectorDistance.function(name, args);
    case SET_SUBSCRIPT:
      return setSubscript(call, args);
    case "pg_relation_size", "pg_table_size", "pg_indexes_size", "pg_total_relation_size", "pg_database_size", "pg_size_pretty":
      return sizeFunction(name, args);
    case "obj_description", "col_description": {
      // the comment on a relation, or on the column with a number (fork issue #852)
      final boolean column = name.startsWith("col");
      final RelationalCatalog catalog = scope.catalog();
      if (catalog == null || catalog.database() == null || args.length != 2 && (column || args.length != 1)
          || !"regclass".equals(args[0].typeName()))
        throw PostgreSQLEvaluationException.noFunction(name, args);
      final Evaluable second = args.length == 1 ? new Evaluable.Constant(text, "pg_class")
          : require(args[1], column ? int4 : text, name, args);
      return new Evaluable.Node(text, row -> {
        final Object relation = args[0].eval(row);
        final Object of = second.eval(row);
        return relation == null || of == null || !column && !"pg_class".equals(of) ? null
            : RegClass.comment(catalog, (String) relation, column ? ((Number) of).intValue() : null);
      });
    }
    case "initcap": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> Text.initcap((String) v[0]));
    }
    case "reverse": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> Text.reverse((String) v[0]));
    }
    case "length":
    case "char_length":
    case "character_length": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(int4, a, v -> Text.length((String) v[0]));
    }
    case "octet_length": {
      final Evaluable[] a = arguments(name, args.length == 1 ? new Evaluable[] { shown(args[0]) } : args, text);
      return strictCall(int4, a, v -> Text.octetLength((String) v[0]));
    }
    case "strpos":
    case "position": {
      final Evaluable[] a = arguments(name, args, text, text);
      return strictCall(int4, a, v -> Text.position((String) v[0], (String) v[1]));
    }
    case "btrim":
    case "ltrim":
    case "rtrim": {
      final Evaluable[] a = args.length == 1 ? arguments(name, args, text) : arguments(name, args, text, text);
      final boolean leading = !name.equals("rtrim");
      final boolean trailing = !name.equals("ltrim");
      return strictCall(text, a, v -> Text.trim((String) v[0], v.length > 1 ? (String) v[1] : " ", leading, trailing));
    }
    case "substring":
    case "substr": {
      if (name.equals("substring") && args.length == 2 && (args[1].type().isText()
          || args[1].type() == PgType.UNKNOWN && args[1].isConstant()))
        return substringRegex(name, args);
      final Evaluable[] a = args.length == 3 ? arguments(name, args, text, int4, int4) : arguments(name, args, text, int4);
      return strictCall(text, a, v -> Text.substring((String) v[0], ((Number) v[1]).longValue(),
          v.length > 2 ? Long.valueOf(((Number) v[2]).longValue()) : null));
    }
    case "replace": {
      final Evaluable[] a = arguments(name, args, text, text, text);
      return strictCall(text, a, v -> Text.replace((String) v[0], (String) v[1], (String) v[2]));
    }
    case "left": {
      final Evaluable[] a = arguments(name, args, text, int4);
      return strictCall(text, a, v -> Text.left((String) v[0], (Integer) v[1]));
    }
    case "right": {
      final Evaluable[] a = arguments(name, args, text, int4);
      return strictCall(text, a, v -> Text.right((String) v[0], (Integer) v[1]));
    }
    case "repeat": {
      final Evaluable[] a = arguments(name, args, text, int4);
      return strictCall(text, a, v -> Text.repeat((String) v[0], (Integer) v[1]));
    }
    case "split_part": {
      final Evaluable[] a = arguments(name, args, text, text, int4);
      return strictCall(text, a, v -> Text.splitPart((String) v[0], (String) v[1], (Integer) v[2]));
    }
    case "lpad":
    case "rpad": {
      final Evaluable[] a = args.length == 2 ? arguments(name, args, text, int4) : arguments(name, args, text, int4, text);
      final boolean atStart = name.equals("lpad");
      return strictCall(text, a,
          v -> Text.pad((String) v[0], (Integer) v[1], v.length > 2 ? (String) v[2] : " ", atStart));
    }
    case "starts_with": {
      final Evaluable[] a = arguments(name, args, text, text);
      return strictCall(PgType.BOOL, a, v -> ((String) v[0]).startsWith((String) v[1]));
    }
    case "translate": {
      final Evaluable[] a = arguments(name, args, text, text, text);
      return strictCall(text, a, v -> Text.translate((String) v[0], (String) v[1], (String) v[2]));
    }
    case "ascii": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(int4, a, v -> Text.ascii((String) v[0]));
    }
    case "chr": {
      final Evaluable[] a = arguments(name, args, int4);
      return strictCall(text, a, v -> Text.chr((Integer) v[0]));
    }
    case "md5": {
      if (args.length == 1 && args[0].type() == PgType.BYTEA)
        return strictCall(text, args, v -> Text.md5((byte[]) v[0]));
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> Text.md5(((String) v[0]).getBytes(StandardCharsets.UTF_8)));
    }
    case "regexp_replace":
      return regexpReplace(name, args);
    case "regexp_match":
    case "regexp_count":
    case "regexp_instr":
    case "regexp_substr":
    case "regexp_split_to_array":
      return regexpFunction(name, args);
    case "overlay": {
      final Evaluable[] a = args.length == 4 ? arguments(name, args, text, text, int4, int4) : arguments(name, args, text, text, int4);
      return strictCall(text, a, v -> TextFunctions.overlay((String) v[0], (String) v[1], (Integer) v[2],
          v.length > 3 ? (Integer) v[3] : null));
    }
    case "quote_ident": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> TextFunctions.quoteIdent((String) v[0]));
    }
    case "quote_literal": {
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(text, a, v -> TextFunctions.quoteLiteral((String) v[0]));
    }
    case "quote_nullable": {
      // not strict: NULL is the text NULL
      final Evaluable[] a = arguments(name, args, text);
      return new Evaluable.Node(text, row -> {
        final Object value = a[0].eval(row);
        return value == null ? "NULL" : TextFunctions.quoteLiteral((String) value);
      }, a);
    }
    case "bit_length": {
      if (args.length == 1 && args[0].type() == PgType.BYTEA)
        return strictCall(int4, args, v -> ((byte[]) v[0]).length * 8);
      final Evaluable[] a = arguments(name, args, text);
      return strictCall(int4, a, v -> Text.octetLength((String) v[0]) * 8);
    }
    case "encode": {
      final Evaluable[] a = arguments(name, args, PgType.BYTEA, text);
      return strictCall(text, a, v -> TextFunctions.encode((byte[]) v[0], (String) v[1]));
    }
    case "decode": {
      final Evaluable[] a = arguments(name, args, text, text);
      return strictCall(PgType.BYTEA, a, v -> TextFunctions.decode((String) v[0], (String) v[1]));
    }
    case "convert_from": {
      final Evaluable[] a = arguments(name, args, PgType.BYTEA, text);
      return strictCall(text, a, v -> {
        TextFunctions.requireUtf8((String) v[1]);
        return TextFunctions.fromUtf8((byte[]) v[0]);
      });
    }
    case "convert_to": {
      final Evaluable[] a = arguments(name, args, text, text);
      return strictCall(PgType.BYTEA, a, v -> {
        TextFunctions.requireUtf8((String) v[1]);
        return ((String) v[0]).getBytes(StandardCharsets.UTF_8);
      });
    }
    case "sha256":
    case "sha512": {
      final Evaluable[] a = arguments(name, args, PgType.BYTEA);
      final String algorithm = name.equals("sha256") ? "SHA-256" : "SHA-512";
      return strictCall(PgType.BYTEA, a, v -> TextFunctions.sha(algorithm, (byte[]) v[0]));
    }
    case "string_to_array":
    case "array_to_string":
    case "array_length":
    case "array_ndims":
    case "array_dims":
    case "array_upper":
    case "array_lower":
    case "cardinality":
    case "array_append":
    case "array_prepend":
    case "array_cat":
    case "array_remove":
    case "array_position":
      return arrayFunction(name, args);
    case "date_trunc":
      return dateTrunc(name, args);
    case "to_char":
      return toChar(name, args);
    case "to_timestamp": {
      if (args.length == 2) {
        // the text read by a format, as a time of the session (fork issue #480)
        final Evaluable[] f = arguments(name, args, text, text);
        return strictCall(PgType.TIMESTAMPTZ, f, v -> SessionTimeZone.instant(DateTimeFunctions.parse((String) v[0], (String) v[1])));
      }
      // the seconds since 1970
      final Evaluable[] a = arguments(name, args, PgType.FLOAT8);
      return strictCall(PgType.TIMESTAMPTZ, a, v -> Functions.toTimestamp((Double) v[0]));
    }
    case "concat":
    case "concat_ws":
      return concatFunction(name, args);
    case "format":
      return formatFunction(name, args);
    case "abs": {
      if (args.length != 1 || !args[0].type().isNumber())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final PgType type = args[0].type();
      return strictCall(type, args, v -> Numbers.abs(type, v[0]));
    }
    case "round":
      return round(name, args);
    case "trunc": {
      // toward zero, for the double precision that date_part answers too
      if (args.length == 1 && args[0].type().isFloat()) {
        final Evaluable[] a = arguments(name, args, PgType.FLOAT8);
        return strictCall(PgType.FLOAT8, a, v -> (Double) v[0] < 0 ? Math.ceil((Double) v[0]) : Math.floor((Double) v[0]));
      }
      final Evaluable[] a = args.length == 1 ? arguments(name, args, PgType.NUMERIC) : arguments(name, args, PgType.NUMERIC, int4);
      return strictCall(PgType.NUMERIC, a,
          v -> Functions.truncate((BigDecimal) v[0], v.length > 1 ? (Integer) v[1] : 0));
    }
    case "floor":
    case "ceil":
    case "ceiling": {
      final boolean floor = name.equals("floor");
      if (args.length == 1 && args[0].type() == PgType.NUMERIC)
        return strictCall(PgType.NUMERIC, args, v -> floor ? Functions.floor((BigDecimal) v[0]) : Functions.ceil((BigDecimal) v[0]));
      final Evaluable[] a = arguments(name, args, PgType.FLOAT8);
      return strictCall(PgType.FLOAT8, a, v -> floor ? Math.floor((Double) v[0]) : Math.ceil((Double) v[0]));
    }
    case "sqrt": {
      // numeric has its own root; any other number takes the one of double precision
      if (args.length == 1 && args[0].type() == PgType.NUMERIC)
        return strictCall(PgType.NUMERIC, args, v -> Numbers.sqrt((BigDecimal) v[0]));
      final Evaluable[] a = arguments(name, args, PgType.FLOAT8);
      return strictCall(PgType.FLOAT8, a, v -> {
        if ((Double) v[0] < 0.0)
          throw new PostgreSQLEvaluationException("2201F", "cannot take square root of a negative number");
        return Math.sqrt((Double) v[0]);
      });
    }
    case "now":
    case "transaction_timestamp":
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return currentTimestamp(Casts.MAX_TIMESTAMP_PRECISION);
    case "mod":
      if (args.length != 2 || !args[0].type().isNumber() || !args[1].type().isNumber())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return numericArithmetic(Expression.BinaryOperator.MODULO, args[0], args[1]);
    case "power":
    case "pow":
      if (args.length != 2 || !args[0].type().isNumber() || !args[1].type().isNumber())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return numericArithmetic(Expression.BinaryOperator.POWER, args[0], args[1]);
    case "overlaps":
      return overlaps(name, args);
    case "justify_hours":
    case "justify_days":
    case "justify_interval": {
      final Evaluable[] a = arguments(name, args, PgType.INTERVAL);
      return strictCall(PgType.INTERVAL, a, v -> {
        final PgInterval interval = (PgInterval) v[0];
        return name.equals("justify_hours") ? interval.justifyHours()
            : name.equals("justify_days") ? interval.justifyDays() : interval.justifyInterval();
      });
    }
    case "make_interval": {
      // years, months, weeks, days, hours, mins (integers) and secs (double precision), each 0 when it is left out
      if (args.length > 7)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final PgType[] wanted = { int4, int4, int4, int4, int4, int4, PgType.FLOAT8 };
      final Evaluable[] a = new Evaluable[7];
      for (int i = 0; i < 7; i++)
        a[i] = i < args.length ? require(args[i], wanted[i], name, args) : new Evaluable.Constant(wanted[i], i == 6 ? (Object) 0.0 : (Object) 0);
      return strictCall(PgType.INTERVAL, a, v -> PgInterval.make((Integer) v[0], (Integer) v[1], (Integer) v[2], (Integer) v[3],
          (Integer) v[4], (Integer) v[5], (Double) v[6]));
    }
    case "isfinite": {
      // a date, a timestamp or a timestamptz is finite unless it is infinity or -infinity; an interval is never infinite
      if (args.length == 1 && args[0].type() == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42725", "function isfinite(unknown) is not unique. Hint: Could not choose a best"
            + " candidate function. You might need to add explicit type casts.");
      if (args.length != 1 || !args[0].type().isDateTime() && args[0].type() != PgType.INTERVAL)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return strictCall(PgType.BOOL, args, v -> !PgInfinity.isInfinite(v[0]));
    }
    case "pg_typeof": {
      // the name of the type of the argument, known when the statement is compiled; the value is not read
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final PgType given = args[0].type();
      final String typeName;
      if (given == PgType.ENUM)
        // quoted where it has to be, as regtype prints it
        typeName = Format.quoteIdent(args[0].typeName());
      else if (given == PgType.ARRAY && "_name".equals(args[0].typeName()))
        typeName = "name[]";
      else if (given == PgType.ARRAY) {
        final String element = args[0].typeName();
        final PgType elementType = element.startsWith("_") ? PgType.byName(List.of(element.substring(1))) : null;
        if (elementType == null && !ValueInput.isEnumArray(element))
          throw PostgreSQLEvaluationException.unsupported("pg_typeof of an array whose element type is not known is not supported"
              + " by the postgresql language. Hint: Cast the array to a type with its element type, as in pg_typeof(x::int[])");
        typeName = elementType == null ? ValueInput.shownType(element) : elementType.displayName() + "[]";
      } else if (Set.of("name", "oid", "regtype", "regclass", "regnamespace").contains(args[0].typeName()))
        typeName = args[0].typeName();
      else
        typeName = given.displayName();
      // the answer is of the type regtype, written as the name of the type (fork issue #560)
      return new Evaluable.Constant(text, typeName, null, "regtype");
    }
    case "to_date": {
      final Evaluable[] a = arguments(name, args, text, text);
      return strictCall(PgType.DATE, a, v -> DateTimeFunctions.parse((String) v[0], (String) v[1]).toLocalDate());
    }
    case "make_date": {
      final Evaluable[] a = arguments(name, args, int4, int4, int4);
      return strictCall(PgType.DATE, a, v -> DateTimeFunctions.makeDate((Integer) v[0], (Integer) v[1], (Integer) v[2]));
    }
    case "make_timestamp": {
      final Evaluable[] a = arguments(name, args, int4, int4, int4, int4, int4, PgType.FLOAT8);
      return strictCall(PgType.TIMESTAMP, a, v -> DateTimeFunctions.makeTimestamp((Integer) v[0], (Integer) v[1], (Integer) v[2],
          (Integer) v[3], (Integer) v[4], (Double) v[5]));
    }
    case "make_timestamptz": {
      final Evaluable[] a = args.length == 7 ? arguments(name, args, int4, int4, int4, int4, int4, PgType.FLOAT8, text)
          : arguments(name, args, int4, int4, int4, int4, int4, PgType.FLOAT8);
      return strictCall(PgType.TIMESTAMPTZ, a, v -> DateTimeFunctions.makeTimestamptz(DateTimeFunctions.makeTimestamp(
          (Integer) v[0], (Integer) v[1], (Integer) v[2], (Integer) v[3], (Integer) v[4], (Double) v[5]),
          v.length > 6 ? DateTimeFunctions.zone((String) v[6]) : SessionTimeZone.ofInstants()));
    }
    case "clock_timestamp":
    case "statement_timestamp": {
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      if (name.equals("statement_timestamp")) {
        final OffsetDateTime started = Casts.instant(LocalDateTime.ofInstant(parameters.statementTime(), ZoneOffset.UTC));
        return new Evaluable.Node(PgType.TIMESTAMPTZ, row -> started);
      }
      // read for each row: a node with no input is never folded
      return new Evaluable.Node(PgType.TIMESTAMPTZ, row -> Casts.instant(
          LocalDateTime.now(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
    }
    case "timezone": {
      if (args.length != 2 || args[0].type() != PgType.INTERVAL && args[0].type() != PgType.UNKNOWN && !args[0].type().isText())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final PgType valueType = args[1].type() == PgType.TIMESTAMP ? PgType.TIMESTAMP : PgType.TIMESTAMPTZ;
      if (!args[1].type().isDateTime() && args[1].type() != PgType.UNKNOWN)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable value = require(args[1], valueType, name, args);
      final boolean interval = args[0].type() == PgType.INTERVAL;
      final Evaluable zone = interval ? args[0] : require(args[0], text, name, args);
      return strictCall(valueType == PgType.TIMESTAMP ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP, new Evaluable[] { zone, value },
          v -> DateTimeFunctions.atTimeZone(v[1], interval ? DateTimeFunctions.zone((PgInterval) v[0]) : DateTimeFunctions.zone((String) v[0])));
    }
    case "age": {
      if (args.length < 1 || args.length > 2)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      for (final Evaluable arg : args)
        if (!arg.type().isDateTime() && arg.type() != PgType.UNKNOWN)
          throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final boolean zoned = args[0].type() == PgType.TIMESTAMPTZ || args.length == 2 && args[1].type() == PgType.TIMESTAMPTZ;
      final PgType moment = zoned ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP;
      final Evaluable second = args.length == 2 ? implicit(args[1], moment) : null;
      final Evaluable first = implicit(args[0], moment);
      final LocalDate today = localTime().toLocalDate();
      return new Evaluable.Node(PgType.INTERVAL, row -> {
        final Object x = first.eval(row);
        final Object y = second == null ? null : second.eval(row);
        if (x == null || second != null && y == null)
          return null;
        if (PgInfinity.sign(x) != 0 && PgInfinity.sign(x) == PgInfinity.sign(y))
          throw new PostgreSQLEvaluationException("22008", "interval out of range");
        if (PgInfinity.isInfinite(x) || PgInfinity.isInfinite(y))
          throw PostgreSQLEvaluationException.unsupported("The age of an infinite timestamp is an infinite interval, which is not"
              + " supported");
        if (second == null)
          return DateTimeFunctions.age(zoned ? today.atStartOfDay() : today.atStartOfDay(), localOf(x));
        return DateTimeFunctions.age(localOf(x), localOf(y));
      }, args.length == 2 ? new Evaluable[] { first, second } : new Evaluable[] { first });
    }
    case "date_bin": {
      if (args.length != 3 || !args[1].type().isDateTime() || !args[2].type().isDateTime())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final PgType moment = args[1].type() == PgType.TIMESTAMPTZ ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP;
      final Evaluable[] a = { require(args[0], PgType.INTERVAL, name, args), require(args[1], moment, name, args),
          require(args[2], moment, name, args) };
      return strictCall(moment, a, v -> {
        if (PgInfinity.isInfinite(v[1]))
          return v[1];
        if (PgInfinity.isInfinite(v[2]))
          throw new PostgreSQLEvaluationException("22008", "origin out of range");
        final LocalDateTime binned = DateTimeFunctions.dateBin((PgInterval) v[0], utc(v[1]), utc(v[2]));
        return moment == PgType.TIMESTAMPTZ ? (Object) Casts.instant(binned) : binned;
      });
    }
    case "sign":
    case "exp":
    case "ln":
    case "log":
    case "log10":
    case "cbrt":
    case "pi":
    case "degrees":
    case "radians":
    case "sin":
    case "cos":
    case "tan":
    case "cot":
    case "asin":
    case "acos":
    case "atan":
    case "atan2":
    case "sinh":
    case "cosh":
    case "tanh":
    case "asinh":
    case "acosh":
    case "atanh":
    case "div":
    case "gcd":
    case "lcm":
    case "factorial":
    case "width_bucket":
    case "scale":
    case "min_scale":
    case "trim_scale":
    case "to_hex":
      return mathFunction(name, args);
    case "extract":
    case "date_part":
      return extract(name, args);
    case "jsonb_typeof":
    case "jsonb_array_length":
    case "jsonb_exists":
    case "jsonb_exists_any":
    case "jsonb_exists_all":
    case "jsonb_extract_path":
    case "jsonb_extract_path_text":
    case "jsonb_build_object":
    case "jsonb_build_array":
    case "to_jsonb":
    case "jsonb_strip_nulls":
    case "jsonb_pretty":
    case "jsonb_path_exists":
    case "jsonb_path_match":
    case "jsonb_path_query_array":
    case "jsonb_path_query_first":
    case "jsonb_path_exists_opr":
    case "jsonb_path_match_opr":
    case "jsonb_set":
      return jsonbFunction(name, args);
    case "json_extract_path":
    case "json_extract_path_text": {
      if (args.length < 2)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final Evaluable[] a = new Evaluable[args.length];
      a[0] = require(args[0], PgType.JSON, name, args);
      for (int i = 1; i < a.length; i++)
        a[i] = require(args[i], PgType.TEXT, name, args);
      final boolean asText = name.endsWith("_text");
      return strictCall(asText ? PgType.TEXT : PgType.JSON, a, v -> {
        final String found = Json.path(((Json.Value) v[0]).text(), Arrays.asList(v).subList(1, v.length));
        if (found == null)
          return null;
        // a string is its characters and null is NULL; any other member is the text that the value has there
        return !asText ? new Json.Value(found) : found.charAt(0) == '"' || found.equals("null") ?
            Jsonb.asText(ValueInput.parseJson(found)) : found;
      });
    }
    case "json_build_object":
    case "json_build_array":
      return jsonBuild(name, args);
    case "to_json": {
      // the text that json_build_array writes for its one element (fork issue #388): of a jsonb, its text
      if (args.length != 1)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      if (args[0].type() == PgType.UNKNOWN)
        throw new PostgreSQLEvaluationException("42804", "could not determine polymorphic type because input has type unknown");
      final Evaluable value = jsonInput(name, args[0]);
      return strictCall(PgType.JSON, new Evaluable[] { value }, v -> {
        final StringBuilder out = new StringBuilder();
        Json.append(out, v[0], value.type(), value.typeName());
        return new Json.Value(out.toString());
      });
    }
    case "pg_advisory_lock":
    case "pg_advisory_lock_shared":
    case "pg_advisory_xact_lock":
    case "pg_advisory_xact_lock_shared":
    case "pg_try_advisory_lock":
    case "pg_try_advisory_lock_shared":
    case "pg_try_advisory_xact_lock":
    case "pg_try_advisory_xact_lock_shared":
    case "pg_advisory_unlock":
    case "pg_advisory_unlock_shared":
      return advisoryLock(name, args);
    case "pg_advisory_unlock_all":
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      // a void function, whose value is written as the empty text, as PostgreSQL writes a void. No input, so never folded
      return new Evaluable.Node(PgType.VOID, row -> {
        AdvisoryLocks.session(name).unlockAll();
        return "";
      });
    default:
      throw PostgreSQLEvaluationException.noFunction(name, args);
    }
  }

  /**
   * {@code regexp_replace(source, pattern, replacement [, flags])} and {@code regexp_replace(source, pattern, replacement, start
   * [, n [, flags]])} of PostgreSQL 18 (fork issue #242). A fourth argument that is a number is the start and any other the flags,
   * as PostgreSQL resolves the call. The pattern reads as {@code ~} reads it ({@link Text#regex}), the flags as
   * {@link Text#regexFlags} says. Without {@code n}, the flag {@code g} replaces every match and its absence the first.
   */
  /** {@code regexp_match}, {@code regexp_count}, {@code regexp_instr}, {@code regexp_substr} and {@code regexp_split_to_array}. */
  private static Evaluable regexpFunction(final String name, final Evaluable[] args) {
    final PgType text = PgType.TEXT;
    final PgType int4 = PgType.INT4;
    final PgType[] all = switch (name) {
      case "regexp_match", "regexp_split_to_array" -> new PgType[] { text, text, text };
      case "regexp_count" -> new PgType[] { text, text, int4, text };
      case "regexp_instr" -> new PgType[] { text, text, int4, int4, int4, text, int4 };
      default -> new PgType[] { text, text, int4, int4, text, int4 };
    };
    if (args.length < 2 || args.length > all.length)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable[] a = arguments(name, args, java.util.Arrays.copyOf(all, args.length));
    final int flagsAt = switch (name) {
      case "regexp_match", "regexp_split_to_array" -> 2;
      case "regexp_count" -> 3;
      case "regexp_instr" -> 5;
      default -> 4;
    };
    final boolean list = name.equals("regexp_match") || name.equals("regexp_split_to_array");
    final PgType result = list ? PgType.ARRAY : name.equals("regexp_substr") ? text : int4;
    final Function<Object[], Object> run = v -> {
      final String flags = v.length > flagsAt ? (String) v[flagsAt] : null;
      final Pattern pattern = TextFunctions.pattern((String) v[1], flags, !name.equals("regexp_match"), name);
      final String source = (String) v[0];
      return switch (name) {
        case "regexp_match" -> TextFunctions.match(source, pattern);
        case "regexp_split_to_array" -> TextFunctions.split(source, pattern);
        case "regexp_count" -> TextFunctions.count(source, pattern, v.length > 2 ? (Integer) v[2] : 1);
        case "regexp_instr" -> TextFunctions.instr(source, pattern, v.length > 2 ? (Integer) v[2] : 1, v.length > 3 ? (Integer) v[3] : 1,
            v.length > 4 ? (Integer) v[4] : 0, v.length > 6 ? (Integer) v[6] : 0);
        default -> TextFunctions.substr(source, pattern, v.length > 2 ? (Integer) v[2] : 1, v.length > 3 ? (Integer) v[3] : 1,
            v.length > 5 ? (Integer) v[5] : 0);
      };
    };
    return strictCall(result, list ? "_text" : null, a, run);
  }

  private static Evaluable regexpReplace(final String name, final Evaluable[] args) {
    final PgType text = PgType.TEXT;
    final PgType int4 = PgType.INT4;
    final boolean withStart = args.length >= 5 || args.length == 4 && args[3].type().isNumber();
    final Evaluable[] a = switch (args.length) {
      case 3 -> arguments(name, args, text, text, text);
      case 4 -> withStart ? arguments(name, args, text, text, text, int4) : arguments(name, args, text, text, text, text);
      case 5 -> arguments(name, args, text, text, text, int4, int4);
      case 6 -> arguments(name, args, text, text, text, int4, int4, text);
      default -> throw PostgreSQLEvaluationException.noFunction(name, types(args));
    };
    final int flagsAt = withStart ? (a.length == 6 ? 5 : -1) : (a.length == 4 ? 3 : -1);
    final CompiledRegex[] last = new CompiledRegex[1];
    return strictCall(text, a, v -> {
      final int start = withStart ? (Integer) v[3] : 1;
      if (start <= 0)
        throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"start\": " + start);
      final Integer n = v.length > 4 ? (Integer) v[4] : null;
      if (n != null && n < 0)
        throw new PostgreSQLEvaluationException("22023", "invalid value for parameter \"n\": " + n);
      final Text.RegexFlags flags = Text.regexFlags(flagsAt < 0 ? "" : (String) v[flagsAt], !withStart);
      final String key = (flags.ignoreCase() ? "i" : "c") + v[1];
      CompiledRegex compiled = last[0];
      if (compiled == null || !compiled.text().equals(key)) {
        compiled = new CompiledRegex(key, Text.regex((String) v[1], flags.ignoreCase()));
        last[0] = compiled;
      }
      return Text.regexpReplace((String) v[0], compiled.pattern(), (String) v[2], start,
          n != null ? n : flags.global() ? 0 : 1);
    });
  }

  /**
   * {@code substring(source, pattern)} and {@code substring(source FROM pattern)}: the part of the source that the POSIX regular
   * expression matches, the part that its first parenthesized group matches when it has one, NULL for no match (fork issue #476).
   */
  private static Evaluable substringRegex(final String name, final Evaluable[] args) {
    final PgType text = PgType.TEXT;
    final Evaluable[] a = arguments(name, args, text, text);
    // several threads may use it at once: each reads and writes one reference to an object that never changes
    final CompiledRegex[] last = new CompiledRegex[1];
    return strictCall(text, a, v -> {
      CompiledRegex compiled = last[0];
      if (compiled == null || !compiled.text().equals(v[1])) {
        compiled = new CompiledRegex((String) v[1], Text.regex((String) v[1], false));
        last[0] = compiled;
      }
      final Matcher matcher = compiled.pattern().matcher((String) v[0]);
      if (!matcher.find())
        return null;
      return matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
    });
  }

  /**
   * {@code (start1, end1) OVERLAPS (start2, end2)} as the call {@code overlaps(start1, end1, start2, end2)} (fork issue #499), on
   * dates and timestamps. Either end may be an interval, which is added to the start. The rules of {@code overlaps_timestamp}: the
   * two ends of a period are put in order, and a period that only touches the other does not overlap it, except when both start at the same
   * moment. A {@code NULL} gives {@code NULL} unless the other values already decide the answer.
   */
  private Evaluable overlaps(final String name, final Evaluable[] args) {
    if (args.length != 4)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    boolean zoned = false;
    for (int i = 0; i < 4; i++) {
      final PgType type = args[i].type();
      final boolean ok = type.isDateTime() || type == PgType.UNKNOWN || (i % 2 == 1 && type == PgType.INTERVAL);
      if (!ok)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      zoned |= type == PgType.TIMESTAMPTZ;
    }
    final PgType moment = zoned ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP;
    final Evaluable[] a = new Evaluable[4];
    final boolean[] interval = new boolean[4];
    for (int i = 0; i < 4; i++) {
      interval[i] = args[i].type() == PgType.INTERVAL;
      a[i] = interval[i] ? args[i] : require(args[i], moment, name, args);
    }
    return new Evaluable.Node(PgType.BOOL, row -> {
      final Long[] at = new Long[4];
      for (int pair = 0; pair < 4; pair += 2) {
        final Object start = a[pair].eval(row);
        final Object end = a[pair + 1].eval(row);
        at[pair] = start == null ? null : timestampMicros(start);
        if (end == null || interval[pair + 1] && start == null)
          at[pair + 1] = null;
        else if (interval[pair + 1]) {
          final PgInterval by = (PgInterval) end;
          at[pair + 1] = timestampMicros(start instanceof OffsetDateTime instant ? PgInterval.add(instant, by, false)
              : PgInterval.add((LocalDateTime) start, by, false));
        } else
          at[pair + 1] = timestampMicros(end);
      }
      return overlapsResult(at[0], at[1], at[2], at[3]);
    }, a);
  }

  /** {@code overlaps_timestamp} of {@code timestamp.c}, over the microseconds of the four values. */
  private static Boolean overlapsResult(Long ts1, Long te1, Long ts2, Long te2) {
    if (ts1 == null) {
      if (te1 == null)
        return null;
      ts1 = te1;
      te1 = null;
    } else if (te1 != null && ts1 > te1) {
      final Long swap = ts1;
      ts1 = te1;
      te1 = swap;
    }
    if (ts2 == null) {
      if (te2 == null)
        return null;
      ts2 = te2;
      te2 = null;
    } else if (te2 != null && ts2 > te2) {
      final Long swap = ts2;
      ts2 = te2;
      te2 = swap;
    }
    if (ts1 > ts2) {
      if (te2 == null)
        return null;
      if (ts1 < te2)
        return true;
      if (te1 == null)
        return null;
      return te1 < te2;
    }
    if (ts1 < ts2) {
      if (te1 == null)
        return null;
      if (ts2 < te1)
        return true;
      if (te2 == null)
        return null;
      return te2 < te1;
    }
    return te1 == null || te2 == null ? null : Boolean.TRUE;
  }

  /**
   * The mathematical functions of {@link MathFunctions} (fork issues #478 and #500). A one-argument function that has a {@code numeric}
   * form ({@code sign}, {@code exp}, {@code ln}, {@code log}, {@code log10}) takes it for a {@code numeric} argument and the
   * {@code float8} form for any other number, as PostgreSQL resolves the call.
   */
  private static Evaluable mathFunction(final String name, final Evaluable[] args) {
    final PgType float8 = PgType.FLOAT8;
    final PgType numeric = PgType.NUMERIC;
    final PgType int4 = PgType.INT4;
    final boolean oneNumeric = args.length == 1 && args[0].type() == numeric;
    switch (name) {
    case "pi":
      if (args.length != 0)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      return new Evaluable.Node(float8, row -> Math.PI);
    case "sign":
      if (oneNumeric)
        return strictCall(numeric, args, v -> MathFunctions.sign((BigDecimal) v[0]));
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.sign((Double) v[0]));
    case "exp":
      if (oneNumeric)
        return strictCall(numeric, args, v -> MathFunctions.exp((BigDecimal) v[0]));
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.exp((Double) v[0]));
    case "ln":
      if (oneNumeric)
        return strictCall(numeric, args, v -> MathFunctions.ln((BigDecimal) v[0]));
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.ln((Double) v[0]));
    case "log":
    case "log10":
      if (name.equals("log") && args.length == 2) {
        final Evaluable[] a = arguments(name, args, numeric, numeric);
        return strictCall(numeric, a, v -> MathFunctions.log((BigDecimal) v[0], (BigDecimal) v[1]));
      }
      if (oneNumeric)
        return strictCall(numeric, args, v -> MathFunctions.log10((BigDecimal) v[0]));
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.log10((Double) v[0]));
    case "cbrt":
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.cbrt((Double) v[0]));
    case "degrees":
      return strictCall(float8, arguments(name, args, float8), v -> (Double) v[0] / (Math.PI / 180.0));
    case "radians":
      return strictCall(float8, arguments(name, args, float8), v -> (Double) v[0] * (Math.PI / 180.0));
    case "atan2":
      return strictCall(float8, arguments(name, args, float8, float8), v -> MathFunctions.atan2((Double) v[0], (Double) v[1]));
    case "sin", "cos", "tan", "cot", "asin", "acos", "atan", "sinh", "cosh", "tanh", "asinh", "acosh", "atanh":
      return strictCall(float8, arguments(name, args, float8), v -> MathFunctions.trigonometric(name, (Double) v[0]));
    case "div":
      return strictCall(numeric, arguments(name, args, numeric, numeric),
          v -> MathFunctions.div((BigDecimal) v[0], (BigDecimal) v[1]));
    case "gcd":
    case "lcm": {
      if (args.length != 2 || !(args[0].type().isNumber() || args[0].type() == PgType.UNKNOWN)
          || !(args[1].type().isNumber() || args[1].type() == PgType.UNKNOWN) || args[0].type().isFloat() || args[1].type().isFloat())
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      final boolean gcd = name.equals("gcd");
      if (args[0].type() == numeric || args[1].type() == numeric) {
        final Evaluable[] a = arguments(name, args, numeric, numeric);
        return strictCall(numeric, a, v -> gcd ? MathFunctions.gcd((BigDecimal) v[0], (BigDecimal) v[1])
            : MathFunctions.lcm((BigDecimal) v[0], (BigDecimal) v[1]));
      }
      final boolean big = args[0].type() == PgType.INT8 || args[1].type() == PgType.INT8;
      final PgType type = big ? PgType.INT8 : int4;
      final Evaluable[] a = arguments(name, args, type, type);
      final int bits = big ? 64 : 32;
      return strictCall(type, a, v -> {
        final long x = ((Number) v[0]).longValue();
        final long y = ((Number) v[1]).longValue();
        final long result = gcd ? MathFunctions.gcd(x, y, bits) : MathFunctions.lcm(x, y, bits);
        return big ? (Object) result : (Object) (int) result;
      });
    }
    case "factorial":
      return strictCall(numeric, arguments(name, args, PgType.INT8), v -> MathFunctions.factorial(((Number) v[0]).longValue()));
    case "width_bucket": {
      if (args.length != 4)
        throw PostgreSQLEvaluationException.noFunction(name, types(args));
      for (int i = 0; i < 3; i++)
        if (!args[i].type().isNumber() && args[i].type() != PgType.UNKNOWN)
          throw PostgreSQLEvaluationException.noFunction(name, types(args));
      boolean floating = false;
      boolean exactNumber = false;
      for (int i = 0; i < 3; i++) {
        floating |= args[i].type().isFloat();
        exactNumber |= args[i].type() == numeric;
      }
      // a float8 among them takes the float8 form, as numeric converts to float8 and not the other way
      final boolean exact = exactNumber && !floating;
      if (exact) {
        final Evaluable[] a = arguments(name, args, numeric, numeric, numeric, int4);
        return strictCall(int4, a, v -> MathFunctions.widthBucket((BigDecimal) v[0], (BigDecimal) v[1], (BigDecimal) v[2],
            (Integer) v[3]));
      }
      final Evaluable[] a = arguments(name, args, float8, float8, float8, int4);
      return strictCall(int4, a, v -> MathFunctions.widthBucket((Double) v[0], (Double) v[1], (Double) v[2], (Integer) v[3]));
    }
    case "scale":
      return strictCall(int4, arguments(name, args, numeric), v -> MathFunctions.scale((BigDecimal) v[0]));
    case "min_scale":
      return strictCall(int4, arguments(name, args, numeric), v -> MathFunctions.minScale((BigDecimal) v[0]));
    case "trim_scale":
      return strictCall(numeric, arguments(name, args, numeric), v -> MathFunctions.trimScale((BigDecimal) v[0]));
    case "to_hex": {
      if (args.length == 1 && args[0].type() == PgType.INT8)
        return strictCall(PgType.TEXT, args, v -> Long.toHexString((Long) v[0]));
      return strictCall(PgType.TEXT, arguments(name, args, int4), v -> Integer.toHexString((Integer) v[0]));
    }
    default:
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    }
  }

  private Evaluable round(final String name, final Evaluable[] args) {
    if (args.length == 1) {
      if (args[0].type() == PgType.NUMERIC)
        return strictCall(PgType.NUMERIC, args, v -> Functions.round((BigDecimal) v[0], 0));
      // an integer or a float goes to float8, the preferred type of the numeric category, as in PostgreSQL
      final Evaluable[] a = arguments(name, args, PgType.FLOAT8);
      return strictCall(PgType.FLOAT8, a, v -> Functions.round((Double) v[0]));
    }
    final Evaluable[] a = arguments(name, args, PgType.NUMERIC, PgType.INT4);
    return strictCall(PgType.NUMERIC, a, v -> Functions.round((BigDecimal) v[0], (Integer) v[1]));
  }

  /**
   * {@code format(formatstr [, arg ...])} (fork issue #242): each argument as the output function of its type writes it, as
   * {@code concat} takes it; {@link Format} reads the format. A null format is a null; a null argument is not.
   */
  private static Evaluable formatFunction(final String name, final Evaluable[] args) {
    if (args.length == 0 || !(args[0].type().isText() || args[0].type() == PgType.UNKNOWN))
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable[] texts = new Evaluable[args.length];
    for (int i = 0; i < texts.length; i++)
      // the format itself is a text, the arguments are shown
      texts[i] = i == 0 ? asText(args[i]) : outputText(args[i]);
    return new Evaluable.Node(PgType.TEXT, row -> {
      final Object format = texts[0].eval(row);
      if (format == null)
        return null;
      final String[] values = new String[texts.length - 1];
      for (int i = 1; i < texts.length; i++)
        values[i - 1] = (String) texts[i].eval(row);
      return Format.format((String) format, values);
    }, texts);
  }

  /**
   * A value as the output function of its type writes it: {@code t} and {@code f} for a boolean, the text of {@code array_out}
   * for an array, else as {@link #asText}.
   */
  private static Evaluable outputText(final Evaluable expression) {
    final PgType type = expression.type();
    if (type == PgType.BOOL)
      return new Evaluable.Node(PgType.TEXT, row -> {
        final Object value = expression.eval(row);
        return value == null ? null : (Boolean) value ? "t" : "f";
      }, expression);
    if (type == PgType.ARRAY) {
      final PgType element = ValueInput.elementType(expression.typeName());
      if (element != null)
        return new Evaluable.Node(PgType.TEXT, row -> {
          final Object value = expression.eval(row);
          return value == null ? null : arrayText(value, element);
        }, expression);
    }
    return asText(shown(expression));
  }

  private static Evaluable boolOutput(final Evaluable expression) {
    return new Evaluable.Node(PgType.TEXT, row -> {
      final Object value = expression.eval(row);
      return value == null ? null : (Boolean) value ? "t" : "f";
    }, expression);
  }

  private Evaluable concatFunction(final String name, final Evaluable[] args) {
    final boolean withSeparator = name.equals("concat_ws");
    if (args.length < 1)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable[] texts = new Evaluable[args.length];
    for (int i = 0; i < texts.length; i++)
      // concat takes the output form of a value, not its cast to text: boolean is t and f
      texts[i] = args[i].type() == PgType.BOOL ? boolOutput(args[i]) : asText(i == 0 && withSeparator ? args[i] : shown(args[i]));
    return new Evaluable.Node(PgType.TEXT, row -> {
      final StringBuilder out = new StringBuilder();
      String separator = "";
      int first = 0;
      if (withSeparator) {
        final Object value = texts[0].eval(row);
        if (value == null)
          return null;
        separator = (String) value;
        first = 1;
      }
      boolean any = false;
      for (int i = first; i < texts.length; i++) {
        final Object value = texts[i].eval(row);
        if (value == null)
          continue;
        if (any)
          out.append(separator);
        out.append((String) value);
        any = true;
      }
      return out.toString();
    }, texts);
  }

  private Evaluable extract(final String name, final Evaluable[] args) {
    if (args.length != 2 || args[0].type() != PgType.UNKNOWN && !args[0].type().isText()
        || !args[1].type().isDateTime() && args[1].type() != PgType.INTERVAL)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable field = require(args[0], PgType.TEXT, name, args);
    final Evaluable value = args[1];
    // EXTRACT answers numeric, date_part the same value as double precision
    final boolean part = "date_part".equals(name);
    final Evaluable.Node result = new Evaluable.Node(part ? PgType.FLOAT8 : PgType.NUMERIC, row -> {
      final String unit = (String) field.eval(row);
      final Object v = value.eval(row);
      if (unit == null || v == null)
        return null;
      if (v instanceof PgInterval interval) {
        final String read = DateUnits.read(unit, "interval", false);
        return part ? (Object) interval.datePart(read) : interval.extract(read);
      }
      return part ? (Object) Functions.datePart(unit, v) : Functions.extract(unit, v);
    }, field, value);
    // a timestamptz is read in the time zone of the session, which only the thread of the statement knows
    return value.type() == PgType.TIMESTAMPTZ ? result : result.asPure();
  }

  /**
   * {@code date_trunc(field, value)} over a {@code timestamp} or a {@code timestamptz}. As in PostgreSQL, a {@code date} is read
   * as a {@code timestamptz}, and a value of unknown type fits both forms, so it is {@code 42725}. The form with a time zone as
   * third argument is not here.
   */
  private Evaluable dateTrunc(final String name, final Evaluable[] args) {
    if (args.length != 2)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable field = require(args[0], PgType.TEXT, name, args);
    final PgType given = args[1].type();
    if (given == PgType.UNKNOWN)
      throw new PostgreSQLEvaluationException("42725", "function date_trunc(" + args[0].type().displayName()
          + ", unknown) is not unique. Hint: Could not choose a best candidate function. You might need to add explicit type casts.");
    if (!given.isDateTime())
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final PgType type = given == PgType.TIMESTAMP ? PgType.TIMESTAMP : PgType.TIMESTAMPTZ;
    final Evaluable.Node result = strictCall(type, new Evaluable[] { field, args[1] }, v -> Functions.dateTrunc((String) v[0], v[1]));
    return type == PgType.TIMESTAMP ? result.asPure() : result;
  }

  /**
   * {@code to_char(value, format)} of a date, a timestamp, a timestamptz, or a number (fork issue #242). A value of unknown type
   * fits several forms, so it is {@code 42725}, as in PostgreSQL.
   */
  private Evaluable toChar(final String name, final Evaluable[] args) {
    if (args.length != 2)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final PgType given = args[0].type();
    if (given == PgType.UNKNOWN)
      throw new PostgreSQLEvaluationException("42725", "function to_char(unknown, " + args[1].type().displayName()
          + ") is not unique. Hint: Could not choose a best candidate function. You might need to add explicit type casts.");
    if (!given.isDateTime() && !given.isNumber() && given != PgType.INTERVAL)
      throw PostgreSQLEvaluationException.noFunction(name, types(args));
    final Evaluable format = require(args[1], PgType.TEXT, name, args);
    if (given.isNumber())
      return strictCall(PgType.TEXT, new Evaluable[] { args[0], format }, v -> ToChar.number(v[0], given, (String) v[1]));
    // an empty format is a null for a date, a time, and an interval, as in PostgreSQL; for a number it is an empty text
    // an infinity has no text in a format: NULL, as in PostgreSQL
    return strictCall(PgType.TEXT, new Evaluable[] { args[0], format }, v -> ((String) v[1]).isEmpty() ? null
        : given != PgType.INTERVAL && PgInfinity.isInfinite(v[0]) ? null : given == PgType.INTERVAL ? ToChar.interval((PgInterval) v[0], (String) v[1]) : ToChar.dateTime(v[0], (String) v[1]));
  }

  // ---- COALESCE and the other keyword functions ----

  private Evaluable special(final Expression.SpecialFunction call) {
    final Evaluable[] args = compileArguments(call.args());
    switch (call.kind()) {
    case COALESCE: {
      final List<Evaluable> all = List.of(args);
      final PgType type = commonType(all, "COALESCE");
      final Evaluable[] coerced = coerceAll(all, type, "COALESCE").toArray(new Evaluable[0]);
      return new Evaluable.Node(type, branchTypeName(type, List.of(coerced)), row -> {
        for (final Evaluable item : coerced) {
          final Object value = item.eval(row);
          if (value != null)
            return value;
        }
        return null;
      }, coerced).asPure();
    }
    case NULLIF: {
      if (args.length != 2)
        throw PostgreSQLEvaluationException.noFunction("nullif", types(args));
      final Unified unified = unify("=", args[0], args[1]);
      final PgType type = unified.type();
      final Evaluable a = unified.left();
      final Evaluable b = unified.right();
      // a comparison with an object type is one of OIDs, and the answer is still the first argument. Of any other two it is of the
      // type that "=" reads them as
      final boolean object = objectKind(args[0]) != null;
      final Evaluable first = object ? args[0] : a;
      return new Evaluable.Node(object ? first.type() : type, object ? first.typeName() : branchTypeName(type, List.of(a)), row -> {
        final Object x = a.eval(row);
        if (x == null)
          return null;
        final Object y = b.eval(row);
        return y != null && Comparison.compare(type, x, y) == 0 ? null : first.eval(row);
      }, a, b, first).asPure();
    }
    case GREATEST:
    case LEAST: {
      final List<Evaluable> all = List.of(args);
      final PgType type = commonType(all, call.kind().name());
      if (type == PgType.JSON)
        throw new PostgreSQLEvaluationException("42883", "could not identify a comparison function for type json");
      if (type == PgType.JSONB)
        throw PostgreSQLEvaluationException.unsupported("GREATEST and LEAST of jsonb are not supported");
      if (type == PgType.VECTOR)
        throw PostgreSQLEvaluationException.unsupported("GREATEST and LEAST of vector are not supported");
      if (type == PgType.BYTEA)
        throw PostgreSQLEvaluationException.unsupported("GREATEST and LEAST of bytea are not supported");
      if (!Comparison.isComparable(type))
        throw PostgreSQLEvaluationException.unsupported(call.kind().name() + " of type " + type.displayName() + " is not supported");
      final Evaluable[] coerced = coerceAll(all, type, call.kind().name()).toArray(new Evaluable[0]);
      final boolean greatest = call.kind() == Expression.SpecialFunctionKind.GREATEST;
      return new Evaluable.Node(type, branchTypeName(type, List.of(coerced)), row -> {
        Object best = null;
        for (final Evaluable item : coerced) {
          final Object value = item.eval(row);
          if (value == null)
            continue;
          if (best == null || (greatest ? Comparison.compare(type, value, best) > 0 : Comparison.compare(type, value, best) < 0))
            best = value;
        }
        return best;
      }, coerced).asPure();
    }
    // the clock is read once for a transaction, so every row of the statement has the same value (fork issues #222 and #190)
    case CURRENT_DATE: {
      final LocalDate today = localTime().toLocalDate();
      return new Evaluable.Node(PgType.DATE, row -> today);
    }
    case CURRENT_TIMESTAMP:
      return currentTimestamp(precision(call));
    case LOCALTIMESTAMP: {
      final LocalDateTime now = Casts.roundTimestamp(localTime(), precision(call));
      return new Evaluable.Node(PgType.TIMESTAMP, row -> now);
    }
    case LOCALTIME: {
      final java.time.LocalTime now = Casts.roundTime(localTime().toLocalTime().truncatedTo(ChronoUnit.MICROS), precision(call));
      return new Evaluable.Node(PgType.TIME, row -> now);
    }
    case CURRENT_TIME:
      throw PostgreSQLEvaluationException.unsupported("CURRENT_TIME is not supported by the postgresql language yet");
    default:
      throw new IllegalStateException("No evaluation of " + call.kind());
    }
  }

  /** The digits of a second that {@code CURRENT_TIMESTAMP(p)} and {@code LOCALTIMESTAMP(p)} keep. */
  private int precision(final Expression.SpecialFunction call) {
    return call.args().isEmpty() ? Casts.MAX_TIMESTAMP_PRECISION
        : Math.min(integerModifier(call.args().get(0)), Casts.MAX_TIMESTAMP_PRECISION);
  }

  /** The time of the transaction as a time of the session (fork issue #237). */
  private LocalDateTime localTime() {
    return LocalDateTime.ofInstant(parameters.time(), SessionTimeZone.ofClock());
  }

  /** {@code now()} and its other names: the time of the transaction as a {@code timestamptz}. */
  private Evaluable currentTimestamp(final int precision) {
    final OffsetDateTime now = Casts.instant(
        Casts.roundTimestamp(LocalDateTime.ofInstant(parameters.time(), ZoneOffset.UTC), precision));
    return new Evaluable.Node(PgType.TIMESTAMPTZ, row -> now);
  }
}

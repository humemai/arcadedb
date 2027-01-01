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

import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.database.Document;
import com.arcadedb.database.Identifiable;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedColumnException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.grammar.PostgreSQLLexer;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.GeneratedColumn;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.TypeModifier;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.Token;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The expression of a check constraint (fork issue #227), ready to run on a record. It reads the columns of one table, and its
 * answer depends on nothing else: not on the clock and not on the session, because every language checks it. What PostgreSQL
 * refuses in a check is refused with its SQLSTATE; what PostgreSQL accepts and depends on more than the record is
 * {@code 0A000}.
 */
public final class CheckExpression {
  private static final Set<String> AGGREGATES = Set.of("count", "sum", "avg", "min", "max", "array_agg", "string_agg",
      "bool_and", "bool_or", "every", "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg");

  /** Functions whose answer depends on when or where they run. */
  private static final Set<String> VOLATILE = Set.of("now", "transaction_timestamp", "statement_timestamp", "clock_timestamp",
      "random", "setseed", "gen_random_uuid", "uuidv4", "uuidv7", "nextval", "currval", "lastval", "timeofday");

  /** The functions whose answer depends on their arguments alone, which is all a check may call. */
  private static final Set<String> IMMUTABLE = Set.of("lower", "upper", "initcap", "reverse", "length", "char_length",
      "character_length", "octet_length", "strpos", "position", "btrim", "ltrim", "rtrim", "substring", "substr", "replace",
      "left", "right", "repeat", "concat", "concat_ws", "abs", "round", "trunc", "floor", "ceil", "ceiling", "sqrt", "mod",
      "power", "pow", "extract", "date_part", "jsonb_typeof", "jsonb_array_length", "jsonb_exists", "jsonb_exists_any",
      "jsonb_exists_all", "jsonb_extract_path", "jsonb_extract_path_text", "jsonb_build_object", "jsonb_build_array",
      "to_jsonb", "jsonb_strip_nulls", "jsonb_set");

  private static final Pattern MOVING_DAY  = Pattern.compile("\\b(now|today|tomorrow|yesterday)\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern UNREAD_TIME = Pattern.compile("for type (date|timestamp|time)\\b(?! with time zone).*#word");
  private static final Set<String> SYSTEM_COLUMNS = Set.of("tableoid", "xmin", "cmin", "xmax", "cmax", "ctid");

  /**
   * What the expression is: the condition of a check constraint, or that of a partial index (fork issue #380), which PostgreSQL
   * checks the same way with its own words. That of a unique index is run on every write ({@link #isTrueFor}); that of another index
   * is never run, because the engine indexes every row.
   */
  enum Purpose {
    CHECK, INDEX, GENERATED
  }

  /** Immutable for a check of this language, and only stable in PostgreSQL, which takes none of them in a generated column. */
  private static final Set<String> STABLE = Set.of("concat", "concat_ws", "to_jsonb", "jsonb_build_object", "jsonb_build_array");

  private final List<Column> columns;
  private final PgType[]     types;
  private final Evaluable    condition;

  // the column that a generated column expression gives its value to, else null
  private final Column     target;

  private CheckExpression(final List<Column> columns, final PgType[] types, final Evaluable condition, final Column target) {
    this.columns = columns;
    this.types = types;
    this.condition = condition;
    this.target = target;
  }

  /** The names of the columns that the expression reads, each once, in the order of their first use. */
  public List<String> columnNames() {
    return columns.stream().map(Column::name).toList();
  }

  /** Whether the expression is false for the record: true and unknown meet a check. */
  public boolean isViolatedBy(final Document record) {
    return Boolean.FALSE.equals(condition.eval(row(record)));
  }

  /** Whether the expression is true for the record, which is what a partial index asks of its condition. */
  public boolean isTrueFor(final Document record) {
    return Boolean.TRUE.equals(condition.eval(row(record)));
  }

  /** The value that a generated column has in the record, as the record holds it. */
  public Object valueFor(final Document record) {
    final Object value = Assignments.convert(condition.eval(row(record)), condition.type(), target);
    if (value instanceof OffsetDateTime instant)
      return instant.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    if (value instanceof EnumValue label)
      return label.label();
    if (value == null || !StoredValues.applies(target))
      return value;
    return StoredValues.of(record.getDatabase(), record.asDocument().getType(), target, value);
  }

  private Object[] row(final Document record) {
    final Object[] row = new Object[types.length];
    for (int i = 0; i < row.length; i++) {
      Object value = columns.get(i).read(record);
      if (value instanceof Identifiable link)
        value = link.getIdentity().toString();
      row[i] = Casts.fromColumn(value, columns.get(i).type(), types[i]);
    }
    return row;
  }

  /**
   * The expression of a generated column as the records of {@code type} compute it.
   *
   * @throws RuntimeException when the text is no expression that the type can compute
   */
  public static CheckExpression ofColumn(final DocumentType declaring, final DocumentType type, final GeneratedColumn column) {
    return ofColumn(declaring, type, column, declared(declaring, type).apply(column.property()));
  }

  /** As {@link #ofColumn(DocumentType, DocumentType, GeneratedColumn)}, for the column declared as {@code target}. */
  static CheckExpression ofColumn(final DocumentType declaring, final DocumentType type, final GeneratedColumn column,
      final Column target) {
    if (!(StatementParser.parse("SELECT " + column.expression()) instanceof SelectStatement select) || select.items().size() != 1
        || !(select.items().get(0) instanceof SelectItem.Projection projection))
      throw new IllegalArgumentException("not an expression: " + column.expression());
    if (target == null)
      throw new IllegalArgumentException("no column " + column.property());
    // the expression may name its table, which for an inherited column is the one that declares it
    final Set<String> generated = GeneratedColumn.of(type).stream().map(GeneratedColumn::property).collect(Collectors.toSet());
    try {
      return generation(declaring.getName(), projection.expression(), declared(declaring, type), target, generated, type.getSchema(), false);
    } catch (final PostgreSQLEvaluationException asEnum) {
      // The old expression may spell its array type as either mood[] or mood ARRAY.
      return generation(declaring.getName(), projection.expression(), declared(declaring, type), target, generated, type.getSchema(), true);
    }
  }

  /**
   * Compiles the expression of the generated column {@code target} of the table {@code table}, with PostgreSQL's refusals.
   *
   * @param generated the generated columns of the table, none of which an expression reads
   */
  static CheckExpression generation(final String table, final Expression expression, final Function<String, Column> declared,
      final Column target, final Set<String> generated, final Schema schema) {
    // Only check new declarations. When an existing expression is recompiled, a dropped property is missing,
    // even if its old name happens to be the name of the table.
    final List<Expression> inputs = nullTestInputs(expression);
    if (inputs.stream().anyMatch(input -> bareName(input, table)) && !SYSTEM_COLUMNS.contains(table)
        && !"rid".equals(table) && declared.apply(table) == null) {
      // Bind all arguments before reporting the first forbidden dependency in expression order.
      // PostgreSQL permits tableoid in a generation expression.
      final List<String> reads = new ArrayList<>();
      for (final Expression input : inputs)
        if (bareName(input, table))
          reads.add(table);
        else if (input instanceof Expression.ColumnRef ref && "tableoid".equals(ref.column().value()))
          checkQualifier(table, ref);
        else
          reads.addAll(compile(table, input, declared, Purpose.GENERATED, schema).columnNames());
      for (final String name : reads) {
        if (name.equals(table))
          throw new PostgreSQLEvaluationException("42P17", "cannot use whole-row variable in column generation expression");
        rejectGenerated(name, generated);
      }
    }
    return generation(table, expression, declared, target, generated, schema, false);
  }

  private static void checkQualifier(final String table, final Expression.ColumnRef reference) {
    final List<Name> qualifier = reference.qualifier();
    if (!qualifier.isEmpty() && (!qualifier.get(qualifier.size() - 1).value().equals(table)
        || qualifier.size() > 1 && !RelationalCatalog.SCHEMA.equals(qualifier.get(0).value())))
      throw new PostgreSQLUndefinedTableException(qualifier.get(qualifier.size() - 1).value());
  }

  private static boolean bareName(final Expression input, final String name) {
    return input instanceof Expression.ColumnRef ref && ref.qualifier().isEmpty() && ref.column().value().equals(name);
  }

  // A bare row or a null test accepts the row without resolving a function or operator overload on its type.
  // Leave casts, arithmetic and other calls to the compiler, including errors elsewhere in a larger expression.
  private static List<Expression> nullTestInputs(final Expression expression) {
    if (expression instanceof Expression.IsNull test)
      return List.of(test.operand());
    if (expression instanceof Expression.FunctionCall call && !call.distinct() && !call.star() && call.over() == null
        && call.orderBy().isEmpty() && call.filter() == null
        && (call.name().size() == 1 || call.name().size() == 2 && "pg_catalog".equals(call.name().getFirst().value()))
        && ("num_nulls".equals(call.name().getLast().value()) || "num_nonnulls".equals(call.name().getLast().value()))
        && call.args().stream().allMatch(Expression.ColumnRef.class::isInstance))
      return call.args();
    return List.of(expression);
  }

  private static void rejectGenerated(final String name, final Set<String> generated) {
    if (generated.contains(name))
      throw new PostgreSQLEvaluationException("42P17",
          "cannot use generated column \"" + name + "\" in column generation expression");
  }

  private static CheckExpression generation(final String table, final Expression expression, final Function<String, Column> declared,
      final Column target, final Set<String> generated, final Schema schema, final boolean legacyEnumSubscripts) {
    final CheckExpression compiled = compile(table, expression, name -> {
      rejectGenerated(name, generated);
      return declared.apply(name);
    }, Purpose.GENERATED, schema, legacyEnumSubscripts);
    final Evaluable value = compiled.condition;
    // a cast from or to timestamp with time zone follows the TimeZone of the session, so the expression is not immutable
    if (value.type() != PgType.UNKNOWN && (value.type() == PgType.TIMESTAMPTZ) != (target.type() == ColumnType.TIMESTAMPTZ))
      throw notImmutableColumn();
    try {
      Assignments.check(value.type(), value.typeName(), target);
    } catch (final PostgreSQLEvaluationException e) {
      throw PostgreSQLEvaluationException.mismatch("column \"" + target.name() + "\" is of type " + Assignments.typeOf(target).displayName()
          + " but default expression is of type " + value.type().displayName());
    }
    return new CheckExpression(compiled.columns, compiled.types, value, target);
  }

  /**
   * The constraint of the type {@code declaring} as the records of {@code type}, that type or a subtype of it, have to meet it.
   *
   * @throws RuntimeException when the text is no expression that the type can hold
   */
  public static CheckExpression of(final DocumentType declaring, final DocumentType type, final String text) {
    if (!(StatementParser.parse("SELECT " + text) instanceof SelectStatement select) || select.items().size() != 1
        || !(select.items().get(0) instanceof SelectItem.Projection projection))
      throw new IllegalArgumentException("not an expression: " + text);
    final Function<String, Column> declared = declared(declaring, type);
    try {
      return compile(declaring.getName(), projection.expression(), declared, type.getSchema());
    } catch (final PostgreSQLEvaluationException asEnum) {
      // Re-read a pre-existing text subscript without changing the order of other enum comparisons in the check.
      try {
        return compile(declaring.getName(), projection.expression(), declared, Purpose.CHECK, type.getSchema(), true);
      } catch (final PostgreSQLEvaluationException asLabel) {
        // The column itself may have been stored before enum columns were typed.
      }
      // a check added when an enum column was read as its text, such as length(mood) > 0, still holds as it did
      return compile(declaring.getName(), projection.expression(), declared.andThen(
          column -> column == null || column.enumType() == null ? column : Column.declaration(column.name(), ColumnType.VARCHAR)),
          Purpose.CHECK, type.getSchema(), true);
    }
  }

  /**
   * The text of a definition with its words {@code now}, {@code today}, {@code tomorrow}, and {@code yesterday} replaced by their
   * values, where they are read as a date or a time: PostgreSQL fixes such a word once, when it makes a constraint, a generated
   * column, or an index, and the text that is kept here is read again at every write. A word that is a text, and one that is
   * made by the statement, as in {@code ('to' || 'day')::date}, stays.
   *
   * @param text     an expression that has compiled over the same columns
   * @param declared the column of a name, as {@link #compile} takes it
   */
  static String withWordsFixed(final String text, final Function<String, Column> declared, final Schema schema) {
    final String select = "SELECT " + text;
    // by place, from the last one, so that the places of the others stay; a comparison of rows names a constant more than once
    final Map<Integer, Expression.StringLiteral> words = new TreeMap<>(Comparator.reverseOrder());
    final Set<Expression> readAsText = Collections.newSetFromMap(new IdentityHashMap<>());
    walk(expressionOf(select), node -> {
      if (node instanceof Expression.StringLiteral literal && MOVING_DAY.matcher(literal.value()).find())
        words.put(literal.position().offset(), literal);
      // 'today'::text::date converts a text, which PostgreSQL does not fix
      else if (node instanceof Expression.Cast cast && isTextType(cast.type()))
        readAsText.add(cast.operand());
    });
    words.values().removeIf(readAsText::contains);
    if (words.isEmpty())
      return text;
    final StringBuilder changed = new StringBuilder(select);
    for (final Expression.StringLiteral literal : words.values()) {
      // a position counts code points, and a string counts UTF-16 units
      final int start = select.offsetByCodePoints(0, literal.position().offset());
      final int end = endOfLiteral(select, literal.position().offset());
      final PgType type = typeReadFrom(select.substring(0, start), select.substring(end), literal.value(), declared, schema);
      if (type != null)
        changed.replace(start, end, "'" + valued(literal.value(), type).replace("'", "''") + "'");
    }
    return changed.substring("SELECT ".length());
  }

  private static Expression expressionOf(final String select) {
    return ((SelectItem.Projection) ((SelectStatement) StatementParser.parse(select)).items().get(0)).expression();
  }

  private static boolean isTextType(final TypeName type) {
    final String name = type.name().get(type.name().size() - 1).toLowerCase(Locale.ROOT);
    return name.equals("text") || name.equals("varchar") || name.equals("character varying") || name.equals("bpchar")
        || name.equals("character") || name.equals("char");
  }

  /**
   * The index after the string constant that starts at the code point {@code offset}, as the lexer ends it: segments on further
   * lines and the comments between them are one constant, and {@code UESCAPE '!'} is a part of a {@code U&'...'}.
   */
  private static int endOfLiteral(final String text, final int offset) {
    final PostgreSQLLexer lexer = new PostgreSQLLexer(CharStreams.fromString(text));
    lexer.removeErrorListeners();
    Token token = lexer.nextToken();
    while (token.getType() != Token.EOF && token.getStartIndex() < offset)
      token = lexer.nextToken();
    int last = token.getStopIndex();
    do
      token = lexer.nextToken();
    while (token.getType() != Token.EOF && token.getChannel() != Token.DEFAULT_CHANNEL);
    if (token.getType() == PostgreSQLLexer.UESCAPE) {
      do
        token = lexer.nextToken();
      while (token.getType() != Token.EOF && token.getChannel() != Token.DEFAULT_CHANNEL);
      last = token.getStopIndex();
    }
    return text.offsetByCodePoints(0, last + 1);
  }

  /**
   * The date or time type that the constant between {@code before} and {@code after} is read as, {@code null} for any other: the
   * expression is compiled with a text in its place that no such type reads, and the error names the type. So the answer is the
   * one of the compiler wherever the constant stands.
   */
  private static PgType typeReadFrom(final String before, final String after, final String value,
      final Function<String, Column> declared, final Schema schema) {
    final String probe = value.strip().startsWith("{") ? "{#word}" : "#word";
    final ExpressionCompiler compiler = compilerOver(declared, schema);
    try {
      compiler.compile(expressionOf(before + "'" + probe + "'" + after));
    } catch (final PostgreSQLEvaluationException e) {
      final Matcher named = UNREAD_TIME.matcher(e.getMessage());
      if (named.find())
        return switch (named.group(1)) {
          case "date" -> PgType.DATE;
          case "time" -> PgType.TIME;
          default -> PgType.TIMESTAMP;
        };
    }
    return null;
  }

  private static ExpressionCompiler compilerOver(final Function<String, Column> declared, final Schema schema) {
    return new ExpressionCompiler(new ExpressionCompiler.Scope() {
      @Override
      public Evaluable column(final Expression.ColumnRef reference) {
        final Column column = declared.apply(reference.column().value());
        // a column that is no property, as the end of a link table, is a text here
        return column == null ? new Evaluable.Slot(PgType.TEXT, "text", 0)
            : new Evaluable.Slot(PgType.of(column.type()), column.typeName(), 0);
      }

      @Override
      public EnumTypes enumType(final String name) {
        return EnumTypes.find(schema, name);
      }
    }, Parameters.NONE);
  }

  /**
   * Whether the text reads a text as a date or a time, as {@code d > 'today'::text::date} or a cast of a text column does. What
   * such a text says is known at the write only, so PostgreSQL does not take it in an index.
   *
   * @param text a condition that {@link #of} has compiled
   */
  static boolean readsATextAsATime(final String text, final Function<String, Column> declared, final Schema schema) {
    final ExpressionCompiler compiler = compilerOver(declared, schema);
    final List<Expression> found = new ArrayList<>();
    walk(expressionOf("SELECT " + text), node -> {
      if (node instanceof Expression.Cast cast && !(cast.operand() instanceof Expression.StringLiteral)
          && compiler.compile(cast.operand()).type().isText()) {
        final String type = compiler.compile(cast).type().name();
        if (type.startsWith("DATE") || type.startsWith("TIME"))
          found.add(node);
      }
    });
    return !found.isEmpty();
  }

  /** The constant with each word as the value that the type reads from it now. */
  private static String valued(final String value, final PgType type) {
    final Matcher word = MOVING_DAY.matcher(value);
    final StringBuilder out = new StringBuilder();
    while (word.find()) {
      String read = String.valueOf(Casts.cast(Casts.parse(word.group(), type), type, PgType.TEXT, null));
      // an element of an array literal that holds a space is written in double quotes
      if (value.strip().startsWith("{") && read.indexOf(' ') >= 0 && !value.startsWith("\"", word.start() - 1))
        read = '"' + read + '"';
      word.appendReplacement(out, Matcher.quoteReplacement(read));
    }
    word.appendTail(out);
    return out.toString();
  }

  /** The text of a check with every reference to the column {@code from} naming {@code to}, as a rename of the column leaves it. */
  static String renamed(final String text, final String from, final String to) {
    return rewritten(text, reference -> reference.column().value().equals(from) ? reference.column() : null, to);
  }

  /** The text with the name {@code to} where the table {@code from} is written before a column. */
  static String requalified(final String text, final String from, final String to) {
    return rewritten(text, reference -> reference.qualifier().isEmpty()
        || !reference.qualifier().get(reference.qualifier().size() - 1).value().equals(from) ? null
        : reference.qualifier().get(reference.qualifier().size() - 1), to);
  }

  /** Whether the text reads the column {@code column}. */
  public static boolean reads(final String text, final String column) {
    final SelectStatement statement = (SelectStatement) StatementParser.parse("SELECT " + text);
    final List<Expression> found = new ArrayList<>();
    walk(((SelectItem.Projection) statement.items().get(0)).expression(), node -> {
      if (node instanceof Expression.ColumnRef reference && reference.column().value().equals(column))
        found.add(node);
    });
    return !found.isEmpty();
  }

  /** Whether the text writes a table before a column. */
  static boolean qualifies(final String text) {
    final SelectStatement statement = (SelectStatement) StatementParser.parse("SELECT " + text);
    final List<Expression> found = new ArrayList<>();
    walk(((SelectItem.Projection) statement.items().get(0)).expression(), node -> {
      if (node instanceof Expression.ColumnRef reference && !reference.qualifier().isEmpty())
        found.add(node);
    });
    return !found.isEmpty();
  }

  /** The text with {@code to} in the place of every name that {@code replaced} picks from a column reference. */
  private static String rewritten(final String text, final Function<Expression.ColumnRef, Name> replaced, final String to) {
    final String select = "SELECT " + text;
    final SelectStatement statement = (SelectStatement) StatementParser.parse(select);
    final List<Name> found = new ArrayList<>();
    walk(((SelectItem.Projection) statement.items().get(0)).expression(), node -> {
      if (node instanceof Expression.ColumnRef reference && replaced.apply(reference) != null)
        found.add(replaced.apply(reference));
    });
    // from the last one, so that the places of the others stay
    found.sort(Comparator.comparingInt((Name name) -> name.position().offset()).reversed());
    final StringBuilder changed = new StringBuilder(select);
    for (final Name name : found) {
      final int start = select.offsetByCodePoints(0, name.position().offset());
      int end = start;
      if (select.charAt(start) == '"') {
        for (end = start + 1; end < select.length(); end++)
          if (select.charAt(end) == '"') {
            if (end + 1 < select.length() && select.charAt(end + 1) == '"')
              end++;
            else
              break;
          }
        end++;
      } else
        while (end < select.length() && (Character.isLetterOrDigit(select.charAt(end)) || select.charAt(end) == '_'
            || select.charAt(end) == '$'))
          end++;
      changed.replace(start, end, Identifier.written(to));
    }
    return changed.substring("SELECT ".length());
  }

  /** The columns that a check of the type {@code declaring} reads in the records of {@code type}, by name. */
  static Function<String, Column> declared(final DocumentType declaring, final DocumentType type) {
    return name -> {
      final Property property = type.getPolymorphicPropertyIfExists(name);
      if (property == null)
        return null;
      ColumnType columnType = ColumnType.of(property.getType(), property.getOfType());
      final TableDefinition definition = TableDefinition.ofColumn(declaring, name);
      if (definition != null) {
        if (columnType == ColumnType.VARCHAR && definition.textColumns().contains(name))
          columnType = ColumnType.TEXT;
        else if (columnType == ColumnType.VARCHAR && definition.uuidColumns().contains(name))
          columnType = ColumnType.UUID;
        else if (columnType == ColumnType.VARCHAR && definition.jsonColumns().contains(name))
          columnType = ColumnType.JSON;
        else if (columnType == ColumnType.VARCHAR && property.getCustomValue(Column.TIME_KEY) != null)
          columnType = ColumnType.TIME;
        else if (columnType == ColumnType.VARCHAR && property.getCustomValue(Column.INTERVAL_KEY) != null)
          columnType = ColumnType.INTERVAL;
        else if (columnType == ColumnType.TIMESTAMP && definition.timestamptzColumns().contains(name))
          columnType = ColumnType.TIMESTAMPTZ;
      }
      // fork issue #872: a char(n) is shown with its spaces, up to the length that the modifier says
      final TypeModifier modifier = columnType == ColumnType.VARCHAR ? TypeModifier.of(property) : null;
      if (modifier != null && modifier.blank())
        return Column.declaration(name, ColumnType.BPCHAR).withModifier(modifier);
      // an enum column compares and orders by its labels' places, not as the text that holds it
      final Object enumName = property.getType() == Type.STRING ? property.getCustomValue(Column.ENUM_KEY) : null;
      final EnumTypes enumType = enumName == null ? null : EnumTypes.find(type.getSchema(), enumName.toString());
      // the digits of a second that the property keeps, which a computed value is cut to (fork issue #1107)
      final Column column = Column.declaration(name, columnType).storedAs(property.getType());
      return enumType == null ? column : column.withEnum(enumType);
    };
  }

  /**
   * Compiles the expression of a check of the table {@code table}.
   *
   * @param declared the column of a name, {@code null} when the table has none that a check can read
   */
  static CheckExpression compile(final String table, final Expression expression, final Function<String, Column> declared,
      final Schema schema) {
    return compile(table, expression, declared, Purpose.CHECK, schema);
  }

  /**
   * Checks the condition of a partial index of the table {@code table} as PostgreSQL does: the columns are there, the answer is a
   * boolean, there is no aggregate, window function or subquery, and every function is immutable ({@code 42P17}).
   *
   * @param declared the column of a name, {@code null} when the table has none
   */
  static void checkIndexCondition(final String table, final Expression expression, final Function<String, Column> declared,
      final Schema schema) {
    compile(table, expression, declared, Purpose.INDEX, schema);
  }

  static void checkLegacyIndexCondition(final String table, final Expression expression, final Function<String, Column> declared,
      final Schema schema) {
    compile(table, expression, declared, Purpose.INDEX, schema, true);
  }

  private static CheckExpression compile(final String table, final Expression expression,
      final Function<String, Column> declared, final Purpose purpose, final Schema schema) {
    return compile(table, expression, declared, purpose, schema, false);
  }

  private static CheckExpression compile(final String table, final Expression expression,
      final Function<String, Column> declared, final Purpose purpose, final Schema schema, final boolean legacyEnumSubscripts) {
    walk(expression, node -> requireAllowed(node, purpose));

    final Map<String, Integer> slots = new LinkedHashMap<>();
    final List<Column> columns = new ArrayList<>();
    final Function<Expression.ColumnRef, Evaluable> read = reference -> {
      final String name = reference.column().value();
      checkQualifier(table, reference);
      Integer slot = slots.get(name);
      if (slot == null) {
        final Column column = declared.apply(name);
        if (column == null) {
          if (SYSTEM_COLUMNS.contains(name))
            throw purpose == Purpose.INDEX ? new PostgreSQLEvaluationException("0A000",
                "index creation on system columns is not supported") : new PostgreSQLEvaluationException("42P10",
                purpose == Purpose.GENERATED ? "cannot use system column \"" + name + "\" in column generation expression"
                    : "system column \"" + name + "\" reference in check constraint is invalid");
          if ("rid".equals(name))
            throw purpose == Purpose.GENERATED
                ? refused("A generated column that reads the record id", "read a column of the table", reference.position())
                : refused("A CHECK that reads the record id", "check a column of the table", reference.position());
          throw new PostgreSQLUndefinedColumnException(name, table, List.of(), false);
        }
        slot = columns.size();
        slots.put(name, slot);
        columns.add(column);
      }
      final int at = slot;
      final Column column = columns.get(at);
      return new Evaluable.Slot(PgType.of(column.type()), column.typeName(), at);
    };
    final ExpressionCompiler.Scope scope = new ExpressionCompiler.Scope() {
      @Override
      public Evaluable column(final Expression.ColumnRef reference) {
        return read.apply(reference);
      }

      @Override
      public boolean legacyEnumSubscripts() {
        return legacyEnumSubscripts;
      }

      @Override
      public EnumTypes enumType(final String name) {
        // of a column, or of a cast such as 'x'::mood where no column of that type is read
        return EnumTypes.find(schema, name);
      }
    };
    final ExpressionCompiler compiler = new ExpressionCompiler(scope, Parameters.NONE);
    final Evaluable condition = purpose == Purpose.GENERATED ? compiler.compile(expression)
        : compiler.compileCondition(expression, purpose == Purpose.INDEX ? "WHERE" : "CHECK");
    walk(expression, node -> {
      if (purpose == Purpose.GENERATED)
        requireImmutableInColumn(node, compiler);
      else if (purpose == Purpose.INDEX)
        requireImmutableInIndex(node, compiler);
      else
        requireImmutable(node, compiler);
    });
    final PgType[] types = columns.stream().map(column -> PgType.of(column.type())).toArray(PgType[]::new);
    return new CheckExpression(columns, types, condition, null);
  }

  /** What no check or condition of an index holds, whatever its types: PostgreSQL's refusals, and the clock. */
  private static void requireAllowed(final Expression node, final Purpose purpose) {
    final String where = switch (purpose) {
      case INDEX -> "index predicates";
      case CHECK -> "check constraints";
      case GENERATED -> "column generation expressions";
    };
    switch (node) {
    case Expression.ParameterRef parameter ->
        throw new PostgreSQLEvaluationException("42P02", "there is no parameter $" + parameter.index());
    case Expression.Exists exists -> throw subquery(purpose);
    case Expression.ScalarSubquery scalar -> throw subquery(purpose);
    case Expression.InSubquery in -> throw subquery(purpose);
    case Expression.FunctionCall call -> {
      if (call.over() != null)
        throw new PostgreSQLEvaluationException("42P20", "window functions are not allowed in " + where);
      final String name = functionName(call);
      if (AGGREGATES.contains(name))
        throw new PostgreSQLEvaluationException("42803", "aggregate functions are not allowed in " + where);
      if (purpose == Purpose.GENERATED && (VOLATILE.contains(name) || STABLE.contains(name)))
        throw notImmutableColumn();
      if (VOLATILE.contains(name))
        throw purpose == Purpose.INDEX ? notImmutable() : changing("The function " + name + "() in a CHECK", call.position());
    }
    case Expression.SpecialFunction special -> {
      switch (special.kind()) {
      case COALESCE, NULLIF, GREATEST, LEAST -> {
      }
      default -> throw purpose == Purpose.INDEX ? notImmutable() : purpose == Purpose.GENERATED ? notImmutableColumn() : changing(special.kind() + " in a CHECK", special.position());
      }
    }
    default -> {
    }
    }
  }

  /**
   * Once the types are known: a function the list does not name is refused, and so is a {@code timestamptz} value anywhere but in
   * a comparison of two columns, because every other use of one reads the time zone of a session.
   */
  private static void requireImmutable(final Expression node, final ExpressionCompiler compiler) {
    if (node instanceof Expression.FunctionCall call && !IMMUTABLE.contains(functionName(call)))
      throw changing("The function " + functionName(call) + "() in a CHECK", call.position());
    final List<Expression> children = children(node);
    if (children.stream().noneMatch(child -> compiler.compile(child).type() == PgType.TIMESTAMPTZ))
      return;
    final boolean comparison = node instanceof Expression.IsNull || node instanceof Expression.Between
        || node instanceof Expression.InList || node instanceof Expression.BinaryOp binary && isComparison(binary);
    if (!comparison || !(node instanceof Expression.IsNull) && !children.stream()
        .allMatch(child -> child instanceof Expression.ColumnRef && compiler.compile(child).type() == PgType.TIMESTAMPTZ))
      throw changing("A timestamptz value in a CHECK, other than a comparison of two timestamptz columns or IS NULL,",
          node.position());
  }

  /**
   * For the condition of an index: a function the list does not name is not immutable ({@code 42P17}), and so is every use of a
   * {@code timestamptz} value but a comparison with another one or with a constant, and {@code IS NULL}, because the others read
   * the time zone of a session.
   */
  private static void requireImmutableInIndex(final Expression node, final ExpressionCompiler compiler) {
    if (node instanceof Expression.FunctionCall call && !IMMUTABLE.contains(functionName(call)))
      throw notImmutable();
    final List<Expression> children = children(node);
    if (children.stream().noneMatch(child -> compiler.compile(child).type() == PgType.TIMESTAMPTZ))
      return;
    if (node instanceof Expression.IsNull)
      return;
    final boolean comparison = node instanceof Expression.Between || node instanceof Expression.InList
        || node instanceof Expression.BinaryOp binary && isComparison(binary);
    if (!comparison || !children.stream().allMatch(child -> child instanceof Expression.StringLiteral
        || child instanceof Expression.NullLiteral || compiler.compile(child).type() == PgType.TIMESTAMPTZ))
      throw notImmutable();
  }

  private static void requireImmutableInColumn(final Expression node, final ExpressionCompiler compiler) {
    if (node instanceof Expression.FunctionCall call && !IMMUTABLE.contains(functionName(call)))
      throw refused("The function " + functionName(call) + "() in a generated column",
          "compute it in the program that writes", call.position());
    final List<Expression> children = children(node);
    if (children.stream().anyMatch(child -> compiler.compile(child).type() == PgType.TIMESTAMPTZ)
        && !(node instanceof Expression.IsNull))
      throw notImmutableColumn();
  }

  private static PostgreSQLEvaluationException notImmutableColumn() {
    return new PostgreSQLEvaluationException("42P17", "generation expression is not immutable");
  }

  private static PostgreSQLEvaluationException notImmutable() {
    return new PostgreSQLEvaluationException("42P17", "functions in index predicate must be marked IMMUTABLE");
  }

  private static boolean isComparison(final Expression.BinaryOp binary) {
    return Set.of("=", "<>", "!=", "<", "<=", ">", ">=").contains(binary.operator().symbol());
  }

  private static String functionName(final Expression.FunctionCall call) {
    return call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT);
  }

  /** Whether a stored expression casts to the type of this name, as {@code 'x'::mood} does without reading a column of it. */
  static boolean castsTo(final String text, final String typeName) {
    final boolean[] found = { false };
    if (StatementParser.parse("SELECT " + text) instanceof SelectStatement select
        && select.items().get(0) instanceof SelectItem.Projection projection)
      walk(projection.expression(), node -> {
        if (node instanceof Expression.Cast cast && cast.type().name().get(cast.type().name().size() - 1).equals(typeName))
          found[0] = true;
      });
    return found[0];
  }

  static void walk(final Expression node, final Consumer<Expression> visit) {
    visit.accept(node);
    for (final Expression child : children(node))
      walk(child, visit);
  }

  /** The expressions directly inside an expression; a subquery has none here. */
  private static List<Expression> children(final Expression node) {
    final List<Expression> children = new ArrayList<>();
    switch (node) {
    case Expression.UnaryOp e -> children.add(e.operand());
    case Expression.BinaryOp e -> {
      children.add(e.left());
      children.add(e.right());
    }
    case Expression.Subscript e -> {
      children.add(e.base());
      if (e.index() != null)
        children.add(e.index());
      if (e.upper() != null)
        children.add(e.upper());
    }
    case Expression.IsNull e -> children.add(e.operand());
    case Expression.BooleanTest e -> children.add(e.operand());
    case Expression.InList e -> {
      children.add(e.operand());
      children.addAll(e.values());
    }
    case Expression.InSubquery e -> children.add(e.operand());
    case Expression.Quantified e -> {
      children.add(e.operand());
      children.add(e.array());
    }
    case Expression.Between e -> {
      children.add(e.operand());
      children.add(e.low());
      children.add(e.high());
    }
    case Expression.Like e -> {
      children.add(e.operand());
      children.add(e.pattern());
      if (e.escape() != null)
        children.add(e.escape());
    }
    case Expression.Case e -> {
      if (e.operand() != null)
        children.add(e.operand());
      for (final Expression.WhenClause when : e.whens()) {
        children.add(when.condition());
        children.add(when.result());
      }
      if (e.otherwise() != null)
        children.add(e.otherwise());
    }
    case Expression.Cast e -> children.add(e.operand());
    case Expression.FunctionCall e -> {
      children.addAll(e.args());
      for (final SortItem item : e.orderBy())
        children.add(item.expression());
      if (e.filter() != null)
        children.add(e.filter());
      if (e.over() != null) {
        children.addAll(e.over().partitionBy());
        for (final SortItem item : e.over().orderBy())
          children.add(item.expression());
      }
    }
    case Expression.ArrayConstructor e -> children.addAll(e.elements());
    case Expression.SpecialFunction e -> children.addAll(e.args());
    case Expression.IntegerLiteral e -> {
    }
    case Expression.DecimalLiteral e -> {
    }
    case Expression.StringLiteral e -> {
    }
    case Expression.BooleanLiteral e -> {
    }
    case Expression.NullLiteral e -> {
    }
    case Expression.ParameterRef e -> {
    }
    case Expression.ColumnRef e -> {
    }
    case Expression.Exists e -> {
    }
    case Expression.ScalarSubquery e -> {
    }
    }
    return children;
  }

  private static PostgreSQLEvaluationException subquery(final Purpose purpose) {
    return new PostgreSQLEvaluationException("0A000",
        "cannot use subquery in " + switch (purpose) {
          case INDEX -> "index predicate";
          case CHECK -> "check constraint";
          case GENERATED -> "column generation expression";
        });
  }

  private static PostgreSQLFeatureNotSupportedException changing(final String what, final SourcePosition position) {
    return refused(what, "leave it out of the CHECK, and check it in the program that writes: a CHECK is held for every"
        + " language, so its answer can depend on the row alone", position);
  }

  private static PostgreSQLFeatureNotSupportedException refused(final String what, final String instead,
      final SourcePosition position) {
    return new PostgreSQLFeatureNotSupportedException(what + " is not supported by the postgresql language (" + position + ")",
        Character.toUpperCase(instead.charAt(0)) + instead.substring(1));
  }
}

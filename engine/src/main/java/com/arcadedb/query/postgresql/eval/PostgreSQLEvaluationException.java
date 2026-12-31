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

import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.ForeignKeyException;
import com.arcadedb.exception.StatementErrorException;
import com.arcadedb.query.postgresql.PostgreSQLError;
import com.arcadedb.query.postgresql.PostgreSQLHints;

/**
 * An error that PostgreSQL would raise while it types or evaluates an expression, with the SQLSTATE PostgreSQL gives it, so a
 * client sees the same code. The catalog errors (unknown column or table) and the refusal of a statement outside the subset
 * have their own classes in {@code com.arcadedb.query.postgresql}; they carry a SQLSTATE the same way, through
 * {@link #getSqlState()}.
 * <p>
 * An error of this class is the statement's, a client error on every protocol ({@link com.arcadedb.exception.ErrorCategory}),
 * except a refusal for resources, see {@link #isStatementError()}. One that stands for an exception of the engine (a duplicate
 * key, a concurrent update, a violated constraint, a taken name) keeps it as its cause, so it is classified as that exception
 * is.
 *
 * <table>
 * <caption>The SQLSTATEs of this class</caption>
 * <tr><td>{@code 22003}</td><td>numeric_value_out_of_range: integer overflow, {@code numeric} field overflow, float overflow</td></tr>
 * <tr><td>{@code 22012}</td><td>division_by_zero</td></tr>
 * <tr><td>{@code 22P02}</td><td>invalid_text_representation: {@code 'abc'::integer}, {@code age = 'x'}</td></tr>
 * <tr><td>{@code 22007}, {@code 22008}</td><td>invalid_datetime_format, datetime_field_overflow</td></tr>
 * <tr><td>{@code 22011}, {@code 22019}, {@code 22025}</td><td>substring error, invalid escape character, invalid escape sequence</td></tr>
 * <tr><td>{@code 2201F}</td><td>invalid_argument_for_power_function</td></tr>
 * <tr><td>{@code 2201W}, {@code 2201X}</td><td>invalid_row_count_in_limit_clause, invalid_row_count_in_result_offset_clause</td></tr>
 * <tr><td>{@code 42883}</td><td>undefined_function: no operator or function takes these types, in PostgreSQL either</td></tr>
 * <tr><td>{@code 42804}</td><td>datatype_mismatch: a {@code WHERE} that is not boolean, a {@code CASE} with unmatched branches</td></tr>
 * <tr><td>{@code 42846}</td><td>cannot_coerce: no cast between the two types</td></tr>
 * <tr><td>{@code 42725}</td><td>ambiguous_function: {@code unknown + unknown}</td></tr>
 * <tr><td>{@code 42803}</td><td>grouping_error</td></tr>
 * <tr><td>{@code 42P02}</td><td>undefined_parameter: {@code $2} with one value bound</td></tr>
 * <tr><td>{@code 42P07}, {@code 42710}</td><td>duplicate_table, duplicate_object: a relation or a constraint under a taken
 * name</td></tr>
 * <tr><td>{@code 0A000}</td><td>feature_not_supported: a type, or a function or operator of PostgreSQL, outside the
 * subset</td></tr>
 * </table>
 */
public class PostgreSQLEvaluationException extends StatementErrorException implements PostgreSQLError {
  private final String sqlState;
  private       String hint;

  /** A message written with its hint is taken apart; a refusal ({@code 0A000}) without one takes {@link PostgreSQLHints#of}. */
  public PostgreSQLEvaluationException(final String sqlState, final String message) {
    super(PostgreSQLError.Text.of(message).message());
    this.sqlState = sqlState;
    this.hint = hintOf(sqlState, message);
  }

  /** A key value can contain the text {@code . Hint: }. Keep it in the message the engine supplied. */
  public PostgreSQLEvaluationException(final ForeignKeyException cause) {
    super(cause.getMessage(), cause);
    this.sqlState = cause.getSqlState();
  }

  /** An error that stands for an exception of the engine, kept as its cause. */
  public PostgreSQLEvaluationException(final String sqlState, final String message, final Throwable cause) {
    super(PostgreSQLError.Text.of(message).message(), cause);
    this.sqlState = sqlState;
    this.hint = hintOf(sqlState, message);
  }

  /** An error with a hint of its own: what the statement can write instead. */
  public static PostgreSQLEvaluationException withHint(final String sqlState, final String message, final String hint) {
    final PostgreSQLEvaluationException error = new PostgreSQLEvaluationException(sqlState, message);
    error.hint = hint;
    return error;
  }

  private static String hintOf(final String sqlState, final String message) {
    final PostgreSQLError.Text text = PostgreSQLError.Text.of(message);
    if (text.hint() != null)
      return text.hint();
    return "0A000".equals(sqlState) ? PostgreSQLHints.of(message) : null;
  }

  public String getSqlState() {
    return sqlState;
  }

  @Override
  public String getHint() {
    return hint;
  }

  @Override
  public String getMessage() {
    return new PostgreSQLError.Text(super.getMessage(), hint).joined();
  }

  /**
   * Whether the statement, or the data it was given, is at fault. Every state is, but those of the classes {@code 53}
   * (insufficient resources: a step over its memory cap) and {@code XX} (internal error), which keep the verdict of a server
   * fault, as a query of another language that alone needs more heap than there is does.
   */
  @Override
  public boolean isStatementError() {
    return !sqlState.startsWith("53") && !sqlState.startsWith("XX");
  }

  /** {@code 22003}: {@code integer out of range}, {@code bigint out of range}, {@code smallint out of range}. */
  public static PostgreSQLEvaluationException outOfRange(final PgType type) {
    return new PostgreSQLEvaluationException("22003", type.displayName() + " out of range");
  }

  public static PostgreSQLEvaluationException outOfRange(final String text, final PgType type) {
    return new PostgreSQLEvaluationException("22003",
        "value \"" + text + "\" is out of range for type " + type.displayName());
  }

  public static PostgreSQLEvaluationException divisionByZero() {
    return new PostgreSQLEvaluationException("22012", "division by zero");
  }

  /** {@code 22P02}: the text is not a value of the type. */
  public static PostgreSQLEvaluationException invalidText(final PgType type, final String text) {
    return new PostgreSQLEvaluationException("22P02", "invalid input syntax for type " + type.displayName() + ": \"" + text + "\"");
  }

  /** {@code 22P02}: the text is not a label of the enum type, {@code invalid input value for enum mood: "x"}. */
  public static PostgreSQLEvaluationException invalidEnumLabel(final String label, final String type) {
    return new PostgreSQLEvaluationException("22P02", "invalid input value for enum " + type + ": \"" + label + "\"");
  }

  /**
   * The language has no operator for these operands. {@code 42883}: {@code operator does not exist: integer = text}; or
   * {@code 0A000} when PostgreSQL has one, see {@link PostgreSQLBuiltins}.
   */
  public static PostgreSQLEvaluationException noOperator(final String operator, final PgType left, final PgType right) {
    final String call = left.displayName() + " " + operator + " " + right.displayName();
    if (PostgreSQLBuiltins.hasOperator(operator, left, right))
      return unsupported("The operator " + call + " is not supported by the postgresql language");
    return new PostgreSQLEvaluationException("42883", "operator does not exist: " + call
        + ". Hint: No operator matches the given name and argument types. You might need to add explicit type casts.");
  }

  /**
   * {@code 42883} for operands that PostgreSQL has no operator for either, by the names of their types: two arrays of two element
   * types ({@code text[] @> int4[]}), which {@link #noOperator(String, PgType, PgType)} sees as two arrays.
   */
  public static PostgreSQLEvaluationException noOperator(final String operator, final String left, final String right) {
    return new PostgreSQLEvaluationException("42883", "operator does not exist: " + left + " " + operator + " " + right
        + ". Hint: No operator matches the given name and argument types. You might need to add explicit type casts.");
  }

  /** {@link #noOperator(String, PgType, PgType)} of a prefix operator. */
  public static PostgreSQLEvaluationException noOperator(final String operator, final PgType operand) {
    final String call = operator + " " + operand.displayName();
    if (PostgreSQLBuiltins.hasOperator(operator, null, operand))
      return unsupported("The operator " + call + " is not supported by the postgresql language");
    return new PostgreSQLEvaluationException("42883", "operator does not exist: " + call
        + ". Hint: No operator matches the given name and argument types. You might need to add explicit type casts.");
  }

  /** {@code 42883}: a call that names a parameter that the function does not have, as {@code make_interval(foo => 1)}. */
  public static PostgreSQLEvaluationException noNamedParameter(final String function, final String parameter) {
    return new PostgreSQLEvaluationException("42883", "function " + function + "(" + parameter
        + " => integer) does not exist. Hint: No function matches the given name and argument types. You might need to add explicit"
        + " type casts.");
  }

  /**
   * The language has no function of this name for these arguments. {@code 42883}: {@code function sum(text) does not exist}; or
   * {@code 0A000} when PostgreSQL has one, see {@link PostgreSQLBuiltins}.
   */
  public static PostgreSQLEvaluationException noFunction(final String name, final PgType... arguments) {
    final String[] catalogTypes = new String[arguments.length];
    for (int i = 0; i < arguments.length; i++)
      catalogTypes[i] = arguments[i].typeName();
    return noFunction(name, arguments, catalogTypes, true);
  }

  /**
   * {@link #noFunction(String, PgType...)} of compiled arguments. The language has no OIDs and holds a {@code regclass}, a
   * {@code regtype}, and a {@code name} as text, so PostgreSQL's type of a text value is its type name (fork issue #616).
   */
  public static PostgreSQLEvaluationException noFunction(final String name, final Evaluable[] arguments) {
    final PgType[] types = new PgType[arguments.length];
    final String[] catalogTypes = new String[arguments.length];
    String enumType = null;
    boolean oneEnumType = true;
    for (int i = 0; i < arguments.length; i++) {
      types[i] = arguments[i].type();
      catalogTypes[i] = types[i] == PgType.TEXT ? arguments[i].typeName() : types[i].typeName();
      if (types[i] == PgType.ENUM) {
        oneEnumType &= enumType == null || enumType.equals(arguments[i].typeName());
        enumType = arguments[i].typeName();
      }
    }
    return noFunction(name, types, catalogTypes, oneEnumType);
  }

  /**
   * {@code 42883} for arguments that fit the types of a signature of PostgreSQL one by one but have no type in common, which an
   * {@code anycompatible} signature ({@code lag} with a default) needs.
   */
  public static PostgreSQLEvaluationException noCommonTypeFunction(final String name, final Evaluable[] arguments) {
    final StringBuilder call = new StringBuilder(name).append('(');
    for (int i = 0; i < arguments.length; i++)
      call.append(i > 0 ? ", " : "").append(nameOf(arguments[i]));
    return doesNotExist(call.append(')'));
  }

  static String nameOf(final Evaluable argument) {
    if (argument.type() == PgType.TEXT || argument.type() == PgType.ENUM)
      return argument.typeName();
    if (argument.type() == PgType.ARRAY && ValueInput.isEnumArray(argument.typeName()))
      return ValueInput.shownType(argument.typeName());
    final PgType element = argument.type() == PgType.ARRAY ? ValueInput.elementType(argument.typeName()) : null;
    return element != null ? element.displayName() + "[]" : argument.type().displayName();
  }

  private static PostgreSQLEvaluationException doesNotExist(final CharSequence call) {
    return new PostgreSQLEvaluationException("42883", "function " + call
        + " does not exist. Hint: No function matches the given name and argument types. You might need to add explicit type casts.");
  }

  private static PostgreSQLEvaluationException noFunction(final String name, final PgType[] arguments,
      final String[] catalogTypes, final boolean oneEnumType) {
    final StringBuilder call = new StringBuilder(name).append('(');
    for (int i = 0; i < arguments.length; i++)
      call.append(i > 0 ? ", " : "").append(
          catalogTypes[i].equals(arguments[i].typeName()) ? arguments[i].displayName() : catalogTypes[i]);
    call.append(')');
    if (PostgreSQLBuiltins.hasFunction(name, arguments, catalogTypes, oneEnumType))
      return unsupported("The function " + call + " is not supported by the postgresql language" + TableFunction.wayOut(name));
    return doesNotExist(call);
  }

  /**
   * {@code 42P07}: {@code relation "x" already exists}.
   *
   * @param holder the kind of object that holds the name
   */
  public static PostgreSQLEvaluationException duplicateRelation(final AlreadyExistsException.Kind holder, final String name) {
    return taken("42P07", new AlreadyExistsException(holder, "relation \"" + name + "\" already exists"));
  }

  /** {@code 42P07} for the name of a sequence, view, or type that a transaction has dropped and not yet committed (#918, #936). */
  public static PostgreSQLEvaluationException heldName(final String name) {
    return taken("42P07", new AlreadyExistsException(AlreadyExistsException.Kind.TYPE, "relation \"" + name + "\" already exists:"
        + " a transaction that has not ended dropped it, and the name is free when that one commits"));
  }

  /** {@code 42710}: {@code type "x" already exists} (fork issue #492): a table, a view, and an enum type share one name space. */
  public static PostgreSQLEvaluationException duplicateType(final String name) {
    return taken("42710", new AlreadyExistsException(AlreadyExistsException.Kind.TYPE, "type \"" + name + "\" already exists. Hint: A"
        + " relation has an associated type of the same name, so you must use a name that doesn't conflict with any existing type."));
  }

  /** {@code 42710}: {@code enum label "x" already exists} (fork issue #492). */
  public static PostgreSQLEvaluationException duplicateEnumLabel(final String label) {
    return taken("42710", new AlreadyExistsException(AlreadyExistsException.Kind.TYPE, "enum label \"" + label + "\" already exists"));
  }

  /** {@code 42701}: {@code column "x" of relation "y" already exists}. */
  public static PostgreSQLEvaluationException duplicateColumn(final String name, final String table) {
    return taken("42701", new AlreadyExistsException(AlreadyExistsException.Kind.PROPERTY,
        "column \"" + name + "\" of relation \"" + table + "\" already exists"));
  }

  /** {@code 42710}: {@code constraint "x" for relation "y" already exists}. */
  public static PostgreSQLEvaluationException duplicateConstraint(final String name, final String table) {
    return taken("42710", new AlreadyExistsException(AlreadyExistsException.Kind.CONSTRAINT,
        "constraint \"" + name + "\" for relation \"" + table + "\" already exists"));
  }

  /**
   * A name that a {@code NOT NULL} and a check of one new table have. PostgreSQL finds it only when it writes the two down, so
   * the SQLSTATE is that of a taken key.
   */
  public static PostgreSQLEvaluationException duplicateCheckAndNotNull(final String name, final String table) {
    return taken("23505", new AlreadyExistsException(AlreadyExistsException.Kind.CONSTRAINT,
        "a check and a NOT NULL of relation \"" + table + "\" both have the name \"" + name + "\""));
  }

  /** A taken name keeps the engine's exception for it as its cause: every protocol answers that one as a conflict. */
  private static PostgreSQLEvaluationException taken(final String sqlState, final AlreadyExistsException cause) {
    return new PostgreSQLEvaluationException(sqlState, cause.getMessage(), cause);
  }

  /** {@code 42804}. */
  public static PostgreSQLEvaluationException mismatch(final String message) {
    return new PostgreSQLEvaluationException("42804", message);
  }

  /** {@code 0A000}. */
  public static PostgreSQLEvaluationException unsupported(final String message) {
    return new PostgreSQLEvaluationException("0A000", message);
  }
}

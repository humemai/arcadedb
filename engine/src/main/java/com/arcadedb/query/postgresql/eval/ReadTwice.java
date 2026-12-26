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

import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.Statement;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** What an expression holds that a step must know before it reads the expression more often than PostgreSQL does. */
public final class ReadTwice {
  /**
   * The volatile functions of PostgreSQL that change something: a sequence, a setting, an advisory lock, or the generator that
   * {@code random()} draws from, whether the language has them or not.
   */
  private static final Set<String> CHANGING = Set.of("random", "setseed", "nextval", "setval", "set_config", "pg_advisory_lock",
      "pg_advisory_lock_shared", "pg_advisory_xact_lock", "pg_advisory_xact_lock_shared", "pg_try_advisory_lock",
      "pg_try_advisory_lock_shared", "pg_try_advisory_xact_lock", "pg_try_advisory_xact_lock_shared", "pg_advisory_unlock",
      "pg_advisory_unlock_shared", "pg_advisory_unlock_all");

  /**
   * The functions that PostgreSQL marks {@code VOLATILE} and that answer differently on each call or change something. Those that
   * only read what another call of the statement may change are in {@link #SESSION}.
   */
  private static final Set<String> VOLATILE = Stream.concat(CHANGING.stream(),
          Stream.of("gen_random_uuid", "uuid_generate_v4", "uuidv4", "uuidv7", "clock_timestamp", "timeofday"))
      .collect(Collectors.toUnmodifiableSet());

  /** The functions that read what {@code nextval}, {@code setval}, or {@code set_config} of the same statement may change. */
  private static final Set<String> SESSION = Set.of("currval", "lastval", "current_setting", "current_schema", "current_schemas");

  private static final Set<String> SEQUENCE_READS = Set.of("currval", "lastval");

  private ReadTwice() {
  }

  /** Whether a call of the function changes something; the name is taken as the compiler takes it, in any case. */
  public static boolean changesSomething(final String function) {
    return CHANGING.contains(function.toLowerCase(Locale.ROOT));
  }

  /** Whether the expression calls a volatile function, itself or in a part of it; the inside of a subquery is not looked at. */
  public static boolean callsVolatile(final Expression expression) {
    return calls(expression, VOLATILE);
  }

  /**
   * Whether reading the expression again later in the statement can give another value for the same row: it holds a subquery, or
   * reads a value of the session that the statement may have changed since.
   */
  public static boolean mayChange(final Expression expression) {
    return hasSubquery(expression) || readsSession(expression);
  }

  /** Whether the expression reads a value of the session that the statement may change, outside a subquery. */
  public static boolean readsSession(final Expression expression) {
    return calls(expression, SESSION);
  }

  /**
   * Whether PostgreSQL may evaluate a condition once, before it reads a row (its {@code One-Time Filter}): it calls nothing that
   * PostgreSQL marks {@code VOLATILE}, as it does {@code currval} and {@code lastval} too. It also has to read no column of its
   * query, which the caller knows: a subquery or a query around can be the reader.
   */
  public static boolean mayBeTestedOnce(final Expression condition) {
    return !callsVolatile(condition) && !calls(condition, SEQUENCE_READS);
  }

  /** Whether it matters when a query runs, or if it does: it calls a volatile function or reads a value of the session, at any depth. */
  public static boolean dependsOnItsTime(final Statement query) {
    return Node.any(query, node -> node instanceof Expression.FunctionCall call && (isOneOf(call, VOLATILE) || isOneOf(call, SESSION)));
  }

  private static boolean isOneOf(final Expression.FunctionCall call, final Set<String> functions) {
    return functions.contains(call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT));
  }

  private static boolean calls(final Expression expression, final Set<String> functions) {
    if (expression instanceof Expression.FunctionCall call && isOneOf(call, functions))
      return true;
    for (final Expression child : ExpressionCompiler.children(expression))
      if (calls(child, functions))
        return true;
    return false;
  }

  /** Whether the expression is or holds a subquery. */
  public static boolean hasSubquery(final Expression expression) {
    if (expression instanceof Expression.ScalarSubquery || expression instanceof Expression.Exists
        || expression instanceof Expression.InSubquery)
      return true;
    for (final Expression child : ExpressionCompiler.children(expression))
      if (hasSubquery(child))
        return true;
    return false;
  }
}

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

import java.util.List;
import java.util.stream.Stream;

/**
 * A typed expression, ready to run: the result of {@link ExpressionCompiler} for one syntax tree. The type is known before any
 * row is read, as in PostgreSQL, and {@link #eval(Object[])} takes one row as an array of values in the canonical Java classes
 * of {@link PgType}.
 */
public interface Evaluable {
  /** The type of every value this expression returns. */
  PgType type();

  /**
   * The name of the type as the client sees it ({@code int4}, {@code _text}): the same as {@code type().typeName()} except for
   * an array column.
   */
  default String typeName() {
    return type().typeName();
  }

  /** The value for one row, {@code null} for SQL {@code NULL}. */
  Object eval(Object[] row);

  /** True when the value does not depend on the row: a constant, or an expression over constants only. */
  default boolean isConstant() {
    return false;
  }

  /**
   * True when {@link #eval} reads nothing but the row and what it was built with, keeps no state, depends on nothing of the thread
   * that runs it, and so may run on several threads at once (fork issue #695). False unless an operation says so.
   */
  default boolean isPure() {
    return false;
  }

  /**
   * True when the value is the same on every thread, as {@link #isPure}, and several of them may also look into it at once, as those do
   * that make the key of a join or a group of it. A {@code jsonb} value or an array can hold a document of the engine, for a property that
   * does not declare what it holds. The engine reads the properties of a document from a buffer with one position, and the row of one side
   * of a join is part of many rows.
   */
  default boolean isPureKey() {
    return isPure() && type() != PgType.JSONB && type() != PgType.ARRAY;
  }

  /**
   * True for the condition of a filter that lets no row through, whatever the row is: the constant {@code false} or {@code NULL}.
   * Such a filter opens nothing, the {@code One-Time Filter: false} of PostgreSQL (fork issue #738).
   */
  default boolean isNeverTrue() {
    return false;
  }

  /** One row to value function. */
  @FunctionalInterface
  interface RowFunction {
    Object apply(Object[] row);
  }

  /**
   * A constant of a type.
   *
   * @param parameter set only for a parameter of a statement that is described and whose type nothing has decided yet: the context
   *                  that converts it tells the parameter which type that is ({@link Parameters.Untyped})
   */
  record Constant(PgType type, Object value, Parameters.Untyped parameter, String arrayName) implements Evaluable {
    public Constant(final PgType type, final Object value) {
      this(type, value, null);
    }

    public Constant(final PgType type, final Object value, final Parameters.Untyped parameter) {
      this(type, value, parameter, null);
    }

    /**
     * The name of an array carries its element type ({@code _int4}): the one a described parameter was declared with, else the
     * one that the values of a bound array have in common, {@code array} when they say none (fork issue #350).
     */
    @Override
    public String typeName() {
      if (arrayName != null)
        return arrayName;
      final PgType element = type == PgType.ARRAY ? ExpressionCompiler.boundElementType(value) : null;
      return element != null ? "_" + element.typeName() : type.typeName();
    }

    @Override
    public Object eval(final Object[] row) {
      return value;
    }

    @Override
    public boolean isNeverTrue() {
      return !Boolean.TRUE.equals(value);
    }

    @Override
    public boolean isConstant() {
      return true;
    }

    @Override
    public boolean isPure() {
      return true;
    }
  }

  /** A value read from a column of the row: {@code row[index]}. */
  record Slot(PgType type, String typeName, int index) implements Evaluable {
    public Slot(final PgType type, final int index) {
      this(type, type.typeName(), index);
    }

    @Override
    public Object eval(final Object[] row) {
      return row[index];
    }

    @Override
    public boolean isPure() {
      return true;
    }
  }

  /**
   * {@code left AND right}, three-valued: a false left operand needs no right one. A class of its own so that a filter can take the
   * semi joins of a condition out of it ({@link SemiJoin}).
   */
  record And(Evaluable left, Evaluable right) implements Evaluable {
    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public Object eval(final Object[] row) {
      final Boolean a = (Boolean) left.eval(row);
      if (Boolean.FALSE.equals(a))
        return a;
      return Logic.and(a, (Boolean) right.eval(row));
    }

    @Override
    public boolean isConstant() {
      return left.isConstant() && right.isConstant();
    }

    @Override
    public boolean isPure() {
      return left.isPure() && right.isPure();
    }
  }

  /** {@code left OR right}, with the three-valued logic; a true {@code left} needs no {@code right}. */
  record Or(Evaluable left, Evaluable right) implements Evaluable {
    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public Object eval(final Object[] row) {
      final Boolean a = (Boolean) left.eval(row);
      if (Boolean.TRUE.equals(a))
        return a;
      return Logic.or(a, (Boolean) right.eval(row));
    }

    @Override
    public boolean isConstant() {
      return left.isConstant() && right.isConstant();
    }

    @Override
    public boolean isPure() {
      return left.isPure() && right.isPure();
    }
  }

  /** {@code NOT condition}, with the three-valued logic. */
  record Not(Evaluable condition) implements Evaluable {
    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public Object eval(final Object[] row) {
      return Logic.not((Boolean) condition.eval(row));
    }

    @Override
    public boolean isConstant() {
      return condition.isConstant();
    }

    @Override
    public boolean isPure() {
      return condition.isPure();
    }
  }

  /** Whether every term is true; the terms after the first that is not are not evaluated. For the conditions of a filter. */
  record All(Evaluable[] terms) implements Evaluable {
    /**
     * The filter of these terms. A constant that is not true decides it before a row is read, as in PostgreSQL. Not behind a term
     * over constants that has no value, such as {@code 1 / 0 = 1}: PostgreSQL works from the left and fails there.
     */
    public static Evaluable of(final List<Evaluable> conditions) {
      // the terms of a filter that is a term itself are terms of this one: a constant among them decides too
      final List<Evaluable> terms = conditions.stream().flatMap(term -> term instanceof All all ? Stream.of(all.terms) : Stream.of(term)).toList();
      for (final Evaluable term : terms)
        if (term instanceof Constant constant) {
          if (!Boolean.TRUE.equals(constant.value()))
            return new Constant(PgType.BOOL, Boolean.FALSE);
        } else if (term.isConstant() && term.isPure())
          break;
      return terms.size() == 1 ? terms.get(0) : new All(terms.toArray(new Evaluable[0]));
    }

    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public Object eval(final Object[] row) {
      for (final Evaluable term : terms)
        if (!Boolean.TRUE.equals(term.eval(row)))
          return Boolean.FALSE;
      return Boolean.TRUE;
    }

    @Override
    public boolean isConstant() {
      for (final Evaluable term : terms)
        if (!term.isConstant())
          return false;
      return true;
    }

    @Override
    public boolean isPure() {
      for (final Evaluable term : terms)
        if (!term.isPure())
          return false;
      return true;
    }
  }

  /**
   * An operation over inputs. It is constant when every input is, so the planner can evaluate it once.
   */
  final class Node implements Evaluable {
    private final PgType      type;
    private final String      typeName;
    private final boolean     constant;
    private final RowFunction function;
    private final boolean     pure;
    private final boolean     pureInputs;

    public Node(final PgType type, final RowFunction function, final Evaluable... inputs) {
      this(type, type.typeName(), function, inputs);
    }

    /** A node whose type name says more than its type: an array, whose name carries the element type ({@code _int4}). */
    public Node(final PgType type, final String typeName, final RowFunction function, final Evaluable... inputs) {
      this(type, typeName, function, false, inputs);
    }

    /**
     * A node whose function is pure ({@link Evaluable#isPure()}) when its inputs are: it calls them and otherwise reads only values
     * that never change.
     */
    static Node pure(final PgType type, final RowFunction function, final Evaluable... inputs) {
      return new Node(type, type.typeName(), function, true, inputs);
    }

    /** This node as {@link #pure} makes it. A node without an input stays as it is: it may be a clock, or a value of the session. */
    Node asPure() {
      return pure || !pureInputs ? this : new Node(this);
    }

    private Node(final Node node) {
      type = node.type;
      typeName = node.typeName;
      function = node.function;
      constant = node.constant;
      pureInputs = true;
      pure = true;
    }

    private Node(final PgType type, final String typeName, final RowFunction function, final boolean pureFunction, final Evaluable[] inputs) {
      this.type = type;
      this.typeName = typeName;
      this.function = function;
      boolean allConstant = inputs.length > 0;
      boolean allPure = true;
      for (final Evaluable input : inputs) {
        allConstant &= input.isConstant();
        allPure &= input.isPure();
      }
      this.constant = allConstant;
      this.pureInputs = allPure && inputs.length > 0;
      this.pure = pureFunction && allPure;
    }

    @Override
    public PgType type() {
      return type;
    }

    @Override
    public String typeName() {
      return typeName;
    }

    @Override
    public Object eval(final Object[] row) {
      return function.apply(row);
    }

    @Override
    public boolean isConstant() {
      return constant;
    }

    @Override
    public boolean isPure() {
      return pure;
    }
  }
}

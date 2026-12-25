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

import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ReadTwice;
import com.arcadedb.query.postgresql.eval.SemiJoin;
import com.arcadedb.query.postgresql.plan.JoinKeys;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.RowSteps;
import com.arcadedb.query.postgresql.plan.TableSource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.StringJoiner;
import java.util.function.Supplier;

/**
 * A source with a condition applied to its rows before anything above reads them: a {@code WHERE} term pushed below a join (see
 * {@link Pushdown}) or an {@code ON} term that only one side of a join mentions. The condition is the conjunction of the pushed
 * terms: a row passes when every term is {@code true}, and {@code NULL} and {@code false} drop it, as in {@code WHERE}.
 */
public final class FilteredSource implements RelationSource {
  private final RelationSource inner;
  private final Evaluable      condition;
  private final Collection<String> relations;
  private final List<Expression>   terms;
  private final long           estimatedRows;
  /** The table when its scan tests the first terms of the condition, {@code null} for a source that gives all its rows. */
  private final TableSource    scan;
  /** What is left of the condition for the rows of {@link #scan}, {@code null} for nothing. */
  private final Evaluable      rest;

  /**
   * @param relations the relation names the condition is pushed to, for the plan line
   * @param terms     the terms of the condition as parsed, for the plan line
   */
  FilteredSource(final RelationSource inner, final Evaluable condition, final Collection<String> relations,
      final List<Expression> terms, final long estimatedRows) {
    this(inner, condition, relations, terms, estimatedRows, null, null);
  }

  /**
   * @param scan {@code inner} with a part of the condition as the filter of its scan, which the threads of a parallel scan can test (fork
   *             issue #771)
   * @param rest the other part, {@code null} for none
   */
  FilteredSource(final RelationSource inner, final Evaluable condition, final Collection<String> relations,
      final List<Expression> terms, final long estimatedRows, final TableSource scan, final Evaluable rest) {
    this.scan = scan;
    this.rest = rest;
    this.inner = inner;
    this.condition = condition;
    this.relations = relations;
    this.terms = terms;
    this.estimatedRows = estimatedRows;
  }

  RelationSource inner() {
    return inner;
  }

  /**
   * Whether the condition calls a volatile function, as {@code nextval()}, outside of a subquery: it is evaluated for the rows that have
   * no partner in a join above too.
   */
  boolean isVolatile() {
    return terms.stream().anyMatch(ReadTwice::callsVolatile);
  }

  Evaluable condition() {
    return condition;
  }

  long estimatedRows() {
    return estimatedRows;
  }

  /** The table with the terms that its scan tests, {@code null} when it tests none, and what is left for its rows (for the tests). */
  TableSource scan() {
    return scan;
  }

  Evaluable rest() {
    return rest;
  }

  @Override
  public List<Field> columns() {
    return inner.columns();
  }

  @Override
  public List<Output> outputs() {
    return inner.outputs();
  }

  @Override
  public String describe() {
    return inner.describe();
  }

  @Override
  public List<String> describeTree() {
    return planLines().get();
  }

  @Override
  public Supplier<List<String>> planLines() {
    return planLines(SemiJoin.planLines(condition));
  }

  /** The lines for a join that tests the condition for each row it reads: an {@code EXISTS} is no step there. */
  Supplier<List<String>> planLinesByRow() {
    return planLines(List.of());
  }

  private Supplier<List<String>> planLines(final List<String> joins) {
    final Supplier<List<String>> below = inner.planLines();
    final Collection<String> pushedTo = relations;
    final List<Expression> pushed = terms;
    return () -> {
      final List<String> lines = new ArrayList<>(below.get());
      final StringJoiner text = new StringJoiner(" AND ");
      for (final Expression term : pushed)
        text.add(AstPrinter.print(term));
      lines.add("FILTER pushed to " + String.join(", ", pushedTo) + ": " + text);
      lines.addAll(joins);
      return lines;
    };
  }

  @Override
  public Iterator<Object[]> open() {
    return open(List.of());
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted) {
    return open(wanted, RowSteps.NONE);
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted, final RowSteps steps) {
    if (condition.isNeverTrue())
      return RowSteps.over(Collections.emptyIterator(), steps);
    if (scan != null && rest == null)
      return scan.open(wanted, steps);
    final List<JoinKeys> below = wanted.isEmpty() || isVolatile() ? List.of() : wanted;
    final RelationSource read = scan == null ? inner : scan;
    final Evaluable tested = scan == null ? condition : rest;
    if (tested.isPure())
      return read.open(below, RowSteps.where(tested, steps));
    return RowSteps.over(SemiJoin.filtered(read.open(below), tested, this::types), steps);
  }
}

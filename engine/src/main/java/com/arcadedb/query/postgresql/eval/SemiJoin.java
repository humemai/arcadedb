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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A condition that can also be applied to a stream of rows as a whole: a correlated {@code EXISTS} or {@code NOT EXISTS} with a key
 * equality, which is a semi join or an anti join (fork issue #716). As an expression ({@link #eval}) it keeps what it probes in
 * memory. As a step over the rows ({@link #filter}) it writes temporary files when that does not fit.
 *
 * <p>Where a {@code WHERE} condition filters a stream of rows, {@link #filtered} applies the terms of it that are semi joins, the
 * ones that {@code AND} joins to the others, as steps after the other terms.
 */
public interface SemiJoin extends Evaluable {

  /** The same join, the other way round: what {@code NOT} makes of it. */
  SemiJoin negated();

  /**
   * The rows that pass.
   *
   * @param types gives the types of the columns of a row, for a step that keeps rows and counts their memory
   */
  Iterator<Object[]> filter(Iterator<Object[]> rows, Supplier<List<PgType>> types);

  /** The line of the step in a plan, {@code null} for none. */
  String planLine();

  /** A condition taken apart: the terms that are tested row by row ({@code null} for none), then the semi joins, in order. */
  record Parts(Evaluable plain, List<SemiJoin> joins) {
    public static Parts of(final Evaluable condition) {
      final List<SemiJoin> joins = new ArrayList<>(0);
      return new Parts(without(condition, joins), joins);
    }

    /** The condition without its semi joins, which are added to {@code joins}. */
    private static Evaluable without(final Evaluable condition, final List<SemiJoin> joins) {
      if (condition instanceof SemiJoin join) {
        joins.add(join);
        return null;
      }
      if (condition instanceof Evaluable.And and) {
        final Evaluable left = without(and.left(), joins);
        final Evaluable right = without(and.right(), joins);
        if (left == and.left() && right == and.right())
          return and;
        return left == null ? right : right == null ? left : new Evaluable.And(left, right);
      }
      if (condition instanceof Evaluable.All all) {
        final List<Evaluable> kept = new ArrayList<>(all.terms().length);
        boolean same = true;
        for (final Evaluable term : all.terms()) {
          final Evaluable rest = without(term, joins);
          same &= rest == term;
          if (rest != null)
            kept.add(rest);
        }
        if (same)
          return all;
        return kept.isEmpty() ? null : kept.size() == 1 ? kept.get(0) : new Evaluable.All(kept.toArray(new Evaluable[0]));
      }
      return condition;
    }
  }

  /** The lines of the semi joins of a condition ({@code null} for none): text, which keeps no row of them. */
  static List<String> planLines(final Evaluable condition) {
    return condition == null ? List.of() : Parts.of(condition).joins().stream().map(SemiJoin::planLine)
        .filter(Objects::nonNull).toList();
  }

  /** The lines of a plan with those of the semi joins of its {@code WHERE} clause, which run after the other terms of it. */
  static Supplier<List<String>> withPlanLines(final Supplier<List<String>> steps, final Evaluable where) {
    final List<String> joins = planLines(where);
    if (joins.isEmpty())
      return steps;
    return () -> {
      final List<String> lines = new ArrayList<>(steps.get());
      lines.addAll(lines.indexOf("FILTER WHERE") + 1, joins);
      return lines;
    };
  }

  /** The rows for which the condition is true, with {@code types} as for {@link #filter}. */
  static Iterator<Object[]> filtered(final Iterator<Object[]> rows, final Evaluable condition, final Supplier<List<PgType>> types) {
    final Parts parts = Parts.of(condition);
    Iterator<Object[]> passed = parts.plain() == null ? rows : matching(rows, parts.plain());
    for (final SemiJoin join : parts.joins())
      passed = join.filter(passed, types);
    return passed;
  }

  private static Iterator<Object[]> matching(final Iterator<Object[]> rows, final Evaluable condition) {
    return new Iterator<>() {
      private Object[] next;

      @Override
      public boolean hasNext() {
        while (next == null && rows.hasNext()) {
          final Object[] candidate = rows.next();
          if (Boolean.TRUE.equals(condition.eval(candidate)))
            next = candidate;
        }
        return next != null;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Object[] result = next;
        next = null;
        return result;
      }
    };
  }
}

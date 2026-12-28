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

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

/**
 * A comparison with a correlated subquery that can compute the answers of many rows at once, such as {@code quantity < (SELECT
 * 0.2 * avg(quantity) FROM item WHERE part = p.id)}. It is no semi join, but as one it is applied as a step after the other terms of
 * a condition, and there it lets the subquery look at the rows that come, see {@link SubqueryPlanner.CorrelatedRows#aheadOf} (fork
 * issue #762). As an expression it is the comparison.
 */
record SubqueryComparison(Evaluable comparison, List<SubqueryPlanner.CorrelatedRows> subqueries) implements SemiJoin {

  @Override
  public PgType type() {
    return PgType.BOOL;
  }

  @Override
  public Object eval(final Object[] row) {
    return comparison.eval(row);
  }

  @Override
  public SemiJoin negated() {
    return new SubqueryComparison(comparison instanceof Evaluable.Not not ? not.condition() : new Evaluable.Not(comparison), subqueries);
  }

  @Override
  public String planLine() {
    return null;
  }

  @Override
  public Iterator<Object[]> filter(final Iterator<Object[]> rows, final Supplier<List<PgType>> types) {
    return new Iterator<>() {
      private Iterator<Object[]> input = rows;
      private Object[]           next;

      @Override
      public boolean hasNext() {
        while (next == null && input.hasNext()) {
          final Object[] row = input.next();
          for (final SubqueryPlanner.CorrelatedRows subquery : subqueries)
            input = subquery.aheadOf(row, input);
          if (Boolean.TRUE.equals(comparison.eval(row)))
            next = row;
        }
        return next != null;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Object[] row = next;
        next = null;
        return row;
      }
    };
  }
}

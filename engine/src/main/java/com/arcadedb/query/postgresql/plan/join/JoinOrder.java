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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The order in which the inputs of a run of {@code INNER} joins are joined (fork issue #682). The inputs are the tables (and the
 * other things that are no part of the run: an outer join as a whole, a derived table), and the order is chosen greedily:
 * <ol>
 * <li>the start is the input with the fewest estimated rows among those that a condition links to another input (a greedy choice of the start by the sum of the estimates was tried and gave a worse Q8, as the estimates are too crude to compare two orders);</li>
 * <li>an input whose conditions are an index lookup that finds few rows (the number is counted, not estimated) starts instead when
 * the order that begins with it is expected to pass fewer rows through its joins: the table that a correlated subquery ties to the
 * outer row, or one that a constant ties to a few rows (fork issue #683);</li>
 * <li>an input linked through a key, its own or one of an input joined before, comes before one linked through no key: two tables
 * that only share a value (the suppliers and the customers of one nation) pair up many to many, which no estimate here sees;</li>
 * <li>the next input is, among those that a condition links to the inputs joined so far (and that the condition can be tested on,
 * that is, every other relation it mentions is joined too), the one expected to leave the fewest rows after the join. An input
 * whose key is fixed by the join (an equality on its primary key or a unique key, all the columns of it) leaves at most the rows of
 * the left side, scaled by the share of the table that its own conditions keep; an input that refers to a key of a table joined before
 * leaves the pairs of rows divided by the rows of that table; any other join leaves as many as the larger of the two sides;</li>
 * <li>only when no input is linked, the one with the fewest rows is taken, and that is a cross join;</li>
 * <li>a tie goes to the input written first, so a plan is the same for the same statement.</li>
 * </ol>
 * There are no stored statistics: the rows are the type counts of the schema API, with the share that the conditions of the input keep
 * from a sample of a large table and else guessed, and what is unique comes from the declared keys.
 */
final class JoinOrder {
  /**
   * One input of the run.
   *
   * @param relations the relation names (aliases) the input holds
   * @param rows      the estimated rows after its own conditions
   * @param fullRows  the rows it holds without them, for the share its conditions keep
   * @param counted   whether {@code rows} was counted in an index and is no estimate
   */
  record Input(Set<String> relations, long rows, long fullRows, boolean counted) {
    Input(final Set<String> relations, final long rows, final long fullRows) {
      this(relations, rows, fullRows, false);
    }
  }

  /** An order, and the sum of the rows expected after its start and after each join. */
  private record Candidate(int[] order, long rows) {
  }

  /** What the declared keys say about a join. */
  interface Keys {
    /** Whether the equalities between the input and the relations {@code joined} fix a primary key or a unique key of it. */
    boolean unique(int input, Set<String> joined);

    /** The position of an input among {@code joined} that the equalities with this input fix a key of, below 0 for none. */
    default int referred(final int input, final Set<String> joined) {
      return -1;
    }
  }

  private JoinOrder() {
  }

  /**
   * @param inputs the inputs in the order written
   * @param links  the relations each condition of two or more relations mentions
   * @return the positions of the inputs in the order to join them, the identity when no condition links two inputs
   */
  static int[] order(final List<Input> inputs, final List<Set<String>> links, final Keys keys) {
    final int n = inputs.size();
    int start = -1;
    for (int i = 0; i < n; i++) {
      if (!linked(inputs, links, i, null))
        continue;
      if (start < 0 || inputs.get(i).rows() < inputs.get(start).rows())
        start = i;
    }
    if (start < 0) {
      final int[] order = new int[n];
      for (int i = 0; i < n; i++)
        order[i] = i;
      return order;
    }
    Candidate best = from(start, inputs, links, keys);
    for (int i = 0; i < n; i++)
      if (i != start && inputs.get(i).counted() && linked(inputs, links, i, null)) {
        final Candidate other = from(i, inputs, links, keys);
        if (other.rows() < best.rows())
          best = other;
      }
    return best.order();
  }

  /** The greedy order that begins with {@code start}. */
  private static Candidate from(final int start, final List<Input> inputs, final List<Set<String>> links, final Keys keys) {
    final int n = inputs.size();
    final int[] order = new int[n];
    final boolean[] taken = new boolean[n];
    final Set<String> joined = new HashSet<>(inputs.get(start).relations());
    order[0] = start;
    taken[start] = true;
    long rows = inputs.get(start).rows();
    long sum = rows;
    for (int step = 1; step < n; step++) {
      int best = -1;
      long bestRows = Long.MAX_VALUE;
      // linked through a key, linked, and then anything that is left
      for (int pass = 0; pass < 3 && best < 0; pass++) {
        for (int i = 0; i < n; i++) {
          if (taken[i] || (pass < 2 && !linked(inputs, links, i, joined)))
            continue;
          if (pass == 0 && !keys.unique(i, joined) && keys.referred(i, joined) < 0)
            continue;
          final long estimate = pass < 2 ? after(inputs, i, rows, joined, keys) : inputs.get(i).rows();
          if (best < 0 || estimate < bestRows) {
            best = i;
            bestRows = estimate;
          }
        }
      }
      order[step] = best;
      taken[best] = true;
      joined.addAll(inputs.get(best).relations());
      rows = Math.max(1L, bestRows);
      sum = rows > Long.MAX_VALUE - sum ? Long.MAX_VALUE : sum + rows;
    }
    return new Candidate(order, sum);
  }

  /** The rows after joining the input to {@code rows} rows of the relations {@code joined}. */
  private static long after(final List<Input> inputs, final int position, final long rows, final Set<String> joined, final Keys keys) {
    final Input input = inputs.get(position);
    if (keys.unique(position, joined))
      return Math.min(Math.max(1L, rows), matches(rows, input.rows(), input.fullRows()));
    final int referred = keys.referred(position, joined);
    return referred < 0 ? Math.max(rows, input.rows()) : matches(rows, input.rows(), inputs.get(referred).fullRows());
  }

  /** The rows of a join on a key of a table: the pairs of rows, of which one in {@code keys}, the rows of that table, has the same key. */
  static long matches(final long left, final long right, final long keys) {
    final double rows = (double) left * right / Math.max(1L, keys);
    return rows >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1L, (long) rows);
  }

  /**
   * Whether a condition links the input to another input: to one of the relations {@code joined} (every other relation of the
   * condition joined too), or, with {@code joined} {@code null}, to any other input.
   */
  private static boolean linked(final List<Input> inputs, final List<Set<String>> links, final int position, final Set<String> joined) {
    final Set<String> own = inputs.get(position).relations();
    for (final Set<String> link : links) {
      boolean mine = false;
      boolean other = false;
      boolean open = false;
      for (final String relation : link) {
        if (own.contains(relation))
          mine = true;
        else if (joined == null || joined.contains(relation))
          other = true;
        else
          open = true;
      }
      if (mine && other && !open)
        return true;
    }
    return false;
  }

  /** Whether the order is the one written. */
  static boolean identity(final int[] order) {
    for (int i = 0; i < order.length; i++)
      if (order[i] != i)
        return false;
    return true;
  }

}

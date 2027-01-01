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
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

/**
 * The order in which the inputs of a run of {@code INNER} joins are joined (fork issue #682). The inputs are the tables (and the
 * other things that are no part of the run: an outer join as a whole, a derived table), and the order is chosen greedily:
 * <ol>
 * <li>when a walk can start at an input that a key names, the start is that input, one that an index lookup reads, or for a long
 * list of keys the smallest of the others, whichever is expected to cost the least by the records read (fork issue #834). The inputs that the walk reaches come next, as only a walk without a gap
 * reads the edges of the named vertex alone and not a whole table;</li>
 * <li>else the start is the input with the fewest estimated rows among those that a condition links to another input (a greedy choice of the start by the sum of the estimates was tried and gave a worse Q8, as the estimates are too crude to compare two orders);</li>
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
 * from a sample of a large table and else guessed, and what is unique comes from the declared keys and unique indexes.
 */
final class JoinOrder {
  /**
   * What an edge that a walk reads counts, against a record of a scan or a lookup. The edges of a vertex are known as an average only,
   * and one vertex can have very many, while the rows of a lookup are counted. A walk also reads its records one by one, each at its
   * own place, and a scan reads them page by page. It is a guess of the size of both, no measurement.
   */
  private static final long WALKED_EDGE = 10;

  /**
   * One input of the run.
   *
   * @param relations the relation names (aliases) the input holds
   * @param rows      the estimated rows after its own conditions
   * @param fullRows  the rows it holds without them, for the share its conditions keep
   * @param counted   whether {@code rows} was counted in an index and is no estimate
   * @param read      the records read to get its rows apart from the other inputs: those a lookup finds, else all it holds
   */
  record Input(Set<String> relations, long rows, long fullRows, boolean counted, long read) {
    Input(final Set<String> relations, final long rows, final long fullRows, final boolean counted) {
      this(relations, rows, fullRows, counted, counted ? rows : fullRows);
    }

    Input(final Set<String> relations, final long rows, final long fullRows) {
      this(relations, rows, fullRows, false);
    }
  }

  /**
   * An order.
   *
   * @param rows the sum of the rows expected after its start and after each join
   * @param cost    the records expected to be read, an edge of a walk counted {@link #WALKED_EDGE} times
   * @param records the same with each edge counted once, and each record that a walk reads again
   */
  private record Candidate(int[] order, long rows, long cost, long records) {
  }

  /** What the declared keys and the edges say about a join. */
  interface Keys {
    /** Whether the equalities between the input and the relations {@code joined} fix a primary key or a unique key of it. */
    boolean unique(int input, Set<String> joined);

    /** The position of an input among {@code joined} that the equalities with this input fix a key of, below 0 for none. */
    default int referred(final int input, final Set<String> joined) {
      return -1;
    }

    /** Whether a walk can start at the input: a key names its rows, and another input is the next step of a walk from there. */
    default boolean startsWalk(final int input) {
      return false;
    }

    /** Whether a scan of the edges can be better than the walk that starts at the input and goes to {@code first}. */
    default boolean mayScanInstead(final int input, final int first) {
      return false;
    }

    /** Whether that scan is taken only when it is expected to read fewer records than the walk, too (fork issue #878). */
    default boolean scanMustReadFewer() {
      return false;
    }

    /** Whether the input is the next step of a walk that has come to {@code joined}: the edges of a vertex, or the end of an edge. */
    default boolean walks(final int input, final Set<String> joined) {
      return false;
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
    if (IntStream.range(0, n).anyMatch(keys::startsWalk)) {
      Candidate least = null;
      for (int i = 0; i < n; i++)
        if (keys.startsWalk(i) || inputs.get(i).read() < inputs.get(i).fullRows() && linked(inputs, links, i, null)) {
          final Candidate other = from(i, inputs, links, keys);
          if (least == null || other.cost() < least.cost())
            least = other;
        }
      // the plan walks from a start that a key names, so the order without a walk starts at another input
      final int other = keys.mayScanInstead(least.order()[0], least.order()[1]) ? smallest(inputs, links, i -> !keys.startsWalk(i)) : -1;
      final Candidate scan = other < 0 ? least : from(other, inputs, links, keys);
      return (scan.cost() < least.cost() && (!keys.scanMustReadFewer() || scan.records() < least.records()) ? scan : least).order();
    }
    final int start = smallest(inputs, links, i -> true);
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

  /** The input with the fewest rows among those that a condition links to another one, below 0 for none. */
  private static int smallest(final List<Input> inputs, final List<Set<String>> links, final IntPredicate asked) {
    int smallest = -1;
    for (int i = 0; i < inputs.size(); i++)
      if (asked.test(i) && linked(inputs, links, i, null) && (smallest < 0 || inputs.get(i).rows() < inputs.get(smallest).rows()))
        smallest = i;
    return smallest;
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
    boolean walking = keys.startsWalk(start);
    long cost = inputs.get(start).read();
    long records = cost;
    for (int step = 1; step < n; step++) {
      int best = -1;
      long bestRows = Long.MAX_VALUE;
      // the next step of the walk, linked through a key, linked, and then anything that is left
      for (int pass = walking ? -1 : 0; pass < 3 && best < 0; pass++) {
        walking = pass < 0;
        for (int i = 0; i < n; i++) {
          if (taken[i] || (pass < 2 && !linked(inputs, links, i, joined)))
            continue;
          if (pass < 0 && !keys.walks(i, joined))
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
      final Input next = inputs.get(best);
      final int referred = keys.referred(best, joined);
      final long read;
      long weight = 1;
      if (keys.unique(best, joined))
        // one record for each row, by the edge or by an index, but an input with a lookup of its own is read by that
        read = walking || next.read() == next.fullRows() ? Math.min(rows, next.fullRows()) : next.read();
      else if (walking && referred >= 0) {
        // all edges of the vertices, before the conditions on them
        read = matches(rows, next.fullRows(), inputs.get(referred).fullRows());
        weight = WALKED_EDGE;
      } else
        read = next.read();
      // the record at the end of a walk counts once for each row: how many rows share one, and are read once then, is not known here
      records = plus(records, walking && keys.unique(best, joined) ? rows : read);
      cost = plus(cost, matches(read, weight, 1));
      order[step] = best;
      taken[best] = true;
      joined.addAll(inputs.get(best).relations());
      rows = Math.max(1L, bestRows);
      sum = plus(sum, rows);
    }
    return new Candidate(order, sum, cost, records);
  }

  private static long plus(final long a, final long b) {
    return b > Long.MAX_VALUE - a ? Long.MAX_VALUE : a + b;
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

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

import com.arcadedb.query.postgresql.eval.Evaluable;

import java.util.ArrayList;
import java.util.List;

/**
 * The terms of a condition that read no column of their query, so that each has one answer for all rows: they are tested when a
 * statement starts, and when one is not true nothing is read (the {@code One-Time Filter} of PostgreSQL, fork issue #797).
 *
 * @param terms the terms in the order in which they are tested; the first that is not true ends the test
 */
record OneTimeFilter(List<Evaluable> terms) {
  private static final Object[] NO_ROW = {};

  /**
   * The filter of these terms, {@code null} when none is tested once. The constants of the condition, which stay in its row filter,
   * come first: PostgreSQL folds them when it plans, so a false one runs no other term and {@code 1 / 0 = 1} fails.
   */
  static OneTimeFilter of(final List<Evaluable> constants, final List<Evaluable> once) {
    if (once.isEmpty())
      return null;
    final List<Evaluable> terms = new ArrayList<>(constants);
    terms.addAll(once);
    return new OneTimeFilter(terms);
  }

  boolean passes() {
    for (final Evaluable term : terms)
      if (!Boolean.TRUE.equals(term.eval(NO_ROW)))
        return false;
    return true;
  }
}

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
import com.arcadedb.query.postgresql.eval.SemiJoin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * The terms of a condition on one table, taken apart for its scan: the ones on plain values, which the threads of a parallel scan
 * can test, and what is left for the rows that pass them. A term after another one, such as a scalar subquery, stays after it, as
 * that one may guard it. The semi joins run after all other terms anyway.
 *
 * @param scanned what the scan tests, {@code null} for nothing
 * @param rest    what is tested on the rows of the scan, {@code null} for nothing
 */
public record ScanTerms(Evaluable scanned, Evaluable rest) {

  /**
   * @param conditions the terms in the order in which they are tested
   * @param again      compiles a term of the scan once more, by its place, for a scope that then knows which columns the scan tests
   */
  public static ScanTerms of(final List<Evaluable> conditions, final IntFunction<Evaluable> again) {
    final List<Evaluable> scanned = new ArrayList<>();
    final List<Evaluable> rest = new ArrayList<>();
    boolean before = true;
    for (int i = 0; i < conditions.size(); i++) {
      final Evaluable condition = conditions.get(i);
      before &= condition instanceof SemiJoin || condition.isPure();
      if (before && !(condition instanceof SemiJoin))
        scanned.add(again.apply(i));
      else
        rest.add(condition);
    }
    return new ScanTerms(allOf(scanned), allOf(rest));
  }

  private static Evaluable allOf(final List<Evaluable> conditions) {
    return conditions.isEmpty() ? null : Evaluable.All.of(conditions);
  }
}

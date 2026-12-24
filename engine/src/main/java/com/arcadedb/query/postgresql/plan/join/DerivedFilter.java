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

import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;

/**
 * A condition that was taken out of another one, which is tested on the rows of the join too ({@link Pushdown#partsOfOrs}). It only
 * drops rows early, so a row for which it raises an error passes: what the statement says beside it may drop that row without the
 * error, and otherwise the whole condition raises it. After some errors all rows pass, as an error costs more than a row.
 */
final class DerivedFilter implements Evaluable {
  private static final int MOST_ERRORS = 1000;

  private final Evaluable condition;
  /** Counted by the threads of a parallel scan without a lock: some more errors do no harm. */
  private int             errors;

  DerivedFilter(final Evaluable condition) {
    this.condition = condition;
  }

  @Override
  public PgType type() {
    return PgType.BOOL;
  }

  @Override
  public Object eval(final Object[] row) {
    if (errors >= MOST_ERRORS)
      return Boolean.TRUE;
    try {
      return condition.eval(row);
    } catch (final RuntimeException e) {
      ++errors;
      return Boolean.TRUE;
    }
  }

  @Override
  public boolean isPure() {
    return condition.isPure();
  }

  @Override
  public boolean isNeverTrue() {
    return condition.isNeverTrue();
  }
}

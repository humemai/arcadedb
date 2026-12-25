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
import com.arcadedb.query.postgresql.eval.PgType;

import java.util.ArrayList;
import java.util.List;

/**
 * The keys by which a {@code GROUP BY} finds the group of a row: two rows of one group have equal keys, as {@link SelectPlan#distinctKey}
 * says. For one column the key is the value itself, not a list of it, and a value whose type has one form for equal values is taken as it is
 * (fork issue #880).
 */
final class GroupKeys {
  /** The key of {@code NULL} in one column: a key is hashed, for the file that it goes to. */
  private record Null() {
  }

  private static final Null NULL = new Null();

  /** For each column whether equal values can differ, see {@link #hasForms}. */
  private final boolean[] forms;

  GroupKeys(final Evaluable[] keys) {
    this.forms = new boolean[keys.length];
    for (int i = 0; i < forms.length; i++)
      forms[i] = hasForms(keys[i].type());
  }

  /** The key of a row that begins with the values of the columns. */
  Object of(final Object[] row) {
    if (forms.length == 1)
      return row[0] == null ? NULL : of(row, 0);
    final List<Object> key = new ArrayList<>(forms.length);
    for (int i = 0; i < forms.length; i++)
      key.add(of(row, i));
    return key;
  }

  private Object of(final Object[] row, final int i) {
    return forms[i] ? SelectPlan.normalize(row[i]) : row[i];
  }

  /**
   * Whether two values of the type can be equal to PostgreSQL and not to {@link Object#equals}, as {@code 1.0} and {@code 1.00} or
   * {@code 0} and {@code -0} are, so that {@link SelectPlan#normalize} has to give them one form.
   */
  static boolean hasForms(final PgType type) {
    return switch (type) {
      case BOOL, INT2, INT4, INT8, TEXT, VARCHAR, BPCHAR, UUID, DATE, TIME, TIMESTAMP, TIMESTAMPTZ, INTERVAL, ENUM -> false;
      case UNKNOWN, NUMERIC, FLOAT4, FLOAT8, JSONB, BYTEA, ARRAY, VECTOR, JSON, JSONPATH, VOID -> true;
    };
  }
}

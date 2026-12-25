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

import java.util.Arrays;
import java.util.List;

/**
 * The estimated size of a row, {@link BuildMemory#sizeOf(Object[])}, for rows whose columns are known: what a value of a type of one size
 * takes is decided once, and only the others are looked at. To look at a value costs more than to add its size, as another thread has often
 * just made it and it is not in the cache of this one (fork issue #879).
 */
public final class RowSize {
  /** For rows of which nothing is known. */
  public static final RowSize ANY = new RowSize(new PgType[0]);

  /** What a value of each column takes, {@link BuildMemory#LOOK} when each is looked at. */
  private final int[] bytes;

  private RowSize(final PgType[] types) {
    this.bytes = Arrays.stream(types).mapToInt(BuildMemory::sizeOfEach).toArray();
  }

  public static RowSize of(final PgType... types) {
    return new RowSize(types);
  }

  public static RowSize of(final List<PgType> types) {
    return new RowSize(types.toArray(new PgType[0]));
  }

  public static RowSize ofValues(final Evaluable... values) {
    return new RowSize(Arrays.stream(values).map(Evaluable::type).toArray(PgType[]::new));
  }

  /** What {@link BuildMemory#sizeOf(Object[])} says of the row. */
  public long of(final Object[] row) {
    if (row.length != bytes.length)
      return BuildMemory.sizeOf(row);
    long size = BuildMemory.sizeOfEmpty(row.length);
    for (int i = 0; i < row.length; i++)
      if (row[i] != null)
        size += bytes[i] == BuildMemory.LOOK ? BuildMemory.sizeOf(row[i]) : bytes[i];
    return size;
  }
}

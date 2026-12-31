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

import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedColumnException;
import com.arcadedb.query.postgresql.SessionSequences;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;

import java.util.List;

/**
 * {@code nextval}, {@code setval} and {@code pg_get_serial_sequence} over the counters behind the {@code serial} and identity
 * columns (fork issue #477). The language has no sequence of its own: the sequence a name such as {@code users_id_seq} names is the
 * counter of one column ({@link Sequences}), and these functions are the ways an agent reaches it. The usual one is
 * {@code SELECT setval(pg_get_serial_sequence('users', 'id'), max(id)) FROM users} after rows were loaded with chosen ids.
 */
final class SequenceFunctions {
  private SequenceFunctions() {
  }

  /** {@code nextval(sequence)}: the next value, taken in a transaction of its own that commits at once. */
  static Long next(final RelationalCatalog catalog, final String written) {
    final String key = RegClass.sequence(catalog, written).key();
    checkWritable(catalog, "nextval");
    final long value = Sequences.next(catalog.database(), key);
    SessionSequences.given(key, value);
    return value;
  }

  /** {@code currval(sequence)}: the value {@code nextval} gave last in this session. */
  static Long current(final RelationalCatalog catalog, final String written) {
    final RegClass.Sequence sequence = RegClass.sequence(catalog, written);
    final Long value = SessionSequences.current(sequence.key());
    if (value == null)
      throw new PostgreSQLEvaluationException("55000", "currval of sequence \"" + sequence.name() + "\" is not yet defined in this session");
    return value;
  }

  /** {@code lastval()}: the value {@code nextval} gave last in this session, for any sequence. */
  static Long lastValue(final RelationalCatalog catalog) {
    final Long value = SessionSequences.last();
    // as PostgreSQL has it, a sequence that was dropped since is not defined any more
    if (value == null || !Sequences.exists(catalog.database(), SessionSequences.lastKey()))
      throw new PostgreSQLEvaluationException("55000", "lastval is not yet defined in this session");
    return value;
  }

  /** {@code setval(sequence, value [, is_called])}: the value. */
  static Long set(final RelationalCatalog catalog, final String written, final long value, final boolean called) {
    final RegClass.Sequence sequence = RegClass.sequence(catalog, written);
    checkWritable(catalog, "setval");
    final long set = Sequences.setValue(catalog.database(), sequence.key(), sequence.name(), value, called);
    // a value that is called is what currval of the sequence answers from now on (fork issue #643); lastval follows only when this
    // is the sequence that nextval used last
    if (called)
      SessionSequences.set(sequence.key(), set);
    return set;
  }

  // Resolve the sequence first, as PostgreSQL does, but refuse the write before bounds checks or a separate commit.
  private static void checkWritable(final RelationalCatalog catalog, final String function) {
    if (PostgreSQLQueryEngine.isReadOnlyTransaction(catalog.database()))
      throw new PostgreSQLEvaluationException("25006", "cannot execute " + function + "() in a read-only transaction");
  }

  /** {@code pg_get_serial_sequence(table, column)}: {@code public.users_id_seq}, or NULL for a column with no sequence. */
  static String serialSequence(final RelationalCatalog catalog, final String tableName, final String columnName) {
    final List<Identifier> parts = RegClass.parse(tableName);
    if (parts == null)
      throw new PostgreSQLEvaluationException("42602", "invalid name syntax");
    final Identifier relation = parts.get(parts.size() - 1);
    if (parts.size() > 2 || parts.size() == 2 && !catalog.isSchema(parts.get(0)))
      throw new PostgreSQLUndefinedTableException(tableName);
    final Table table = catalog.findTable(relation);
    if (table == null || parts.size() == 1 && RegClass.searchPathSkips(catalog))
      throw new PostgreSQLUndefinedTableException(tableName);
    if (table.listedColumns().stream().noneMatch(column -> column.name().equals(columnName)))
      throw new PostgreSQLUndefinedColumnException(columnName, table.name(),
          table.listedColumns().stream().map(column -> column.name()).toList(), false);
    final RegClass.Sequence sequence = RegClass.sequenceOf(table, columnName);
    // one that OWNED BY gave to the column belongs to it before a default reads it (fork issue #828)
    final Sequences.Named owned = sequence != null ? null
        : Sequences.owned(catalog.database(), table.documentType().getPolymorphicPropertyIfExists(columnName));
    final String name = sequence != null ? sequence.name() : owned != null ? owned.name() : null;
    return name == null ? null : RelationalCatalog.SCHEMA + "." + RegClass.printed(name);
  }
}

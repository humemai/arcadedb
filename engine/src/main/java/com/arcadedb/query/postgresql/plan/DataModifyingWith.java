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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@code WITH} with INSERT, UPDATE or DELETE in it (fork issue #381) or behind it (fork issue #719). In PostgreSQL every part reads the rows as they were before
 * the statement, each write runs once whether or not anything reads it, and its RETURNING rows are what the other parts see of it.
 * A transaction of ArcadeDB reads its own changes, so the parts run in an order in which none reads a change that it should not see,
 * all in one transaction:
 * <ol>
 * <li>the plain queries of the {@code WITH} that something reads and no write feeds, before any change;</li>
 * <li>the main query, when it reads no write: its rows are kept;</li>
 * <li>the writes, in the order written, each once;</li>
 * <li>the foreign keys, checked once for the statement;</li>
 * <li>the main query, when it reads a write: over its RETURNING rows.</li>
 * </ol>
 * A write behind the {@code WITH} is the main query of this list and the last of the writes: it runs after them, before the foreign
 * keys are checked.
 * A {@code WITH} whose queries lock rows (fork issue #854) runs like this without a write too: the locks are taken once, and before
 * anything else is read.
 * A part that runs after a write and reads the table it changes is refused before anything runs; a later write skips the rows that
 * an earlier one inserted, and a row that two writes change is {@code 21000} ({@link StatementChanges}).
 */
final class DataModifyingWith implements QueryPlan {
  /**
   * One name of the {@code WITH}.
   *
   * @param write  the write, {@code null} for a query
   * @param rows   the rows that its readers see
   * @param ctes   the names of the {@code WITH} that it reads
   * @param tables the tables that it reads, not counting the target of a write
   */
  record Part(String name, Write write, MaterializedSource.Materialization rows, Set<String> ctes, List<String> tables) {
  }

  /** A write of the {@code WITH}, which is the query of its RETURNING rows once it ran. */
  static final class Write implements QueryPlan {
    private final String         name;
    private final WritePlan      plan;
    private final String         target;
    private       List<Object[]> returned;

    Write(final String name, final WritePlan plan, final String target) {
      this.name = name;
      this.plan = plan;
      this.target = target;
    }

    String target() {
      return target;
    }

    void run(final Database database) {
      final PostgreSQLResultSet answer = plan.runInStatement(database);
      final List<Object[]> kept = new ArrayList<>();
      if (!plan.columns().isEmpty()) {
        final List<String> keys = PostgreSQLResultSet.uniqueKeys(plan.columns());
        while (answer.hasNext()) {
          final Result row = answer.next();
          final Object[] values = new Object[keys.size()];
          for (int i = 0; i < values.length; i++)
            values[i] = row.getProperty(keys.get(i));
          kept.add(values);
        }
      }
      returned = kept;
    }

    @Override
    public List<PostgreSQLResultSet.Column> columns() {
      return plan.columns();
    }

    @Override
    public List<String> steps() {
      return plan.steps();
    }

    @Override
    public List<String> warnings() {
      return List.of();
    }

    @Override
    public PostgreSQLResultSet execute(final Database database) {
      // the write behind the WITH (fork issue #719), whose answer is the answer of the statement
      return plan.runInStatement(database);
    }

    @Override
    public List<PgType> outputTypes() {
      final List<PgType> types = new ArrayList<>();
      for (final PostgreSQLResultSet.Column column : plan.columns()) {
        final PgType type = PgType.byName(List.of(column.typeName()));
        types.add(type != null ? type : PgType.ARRAY);
      }
      return types;
    }

    @Override
    public boolean holdsRecordIds(final int index) {
      return false;
    }

    @Override
    public void inferParameter(final int index, final PgType type, final String typeName) {
    }

    @Override
    public List<Object[]> rows(final BuildMemory memory) {
      if (returned == null)
        throw new IllegalStateException("WITH query \"" + name + "\" was read before its write ran");
      return returned;
    }
  }

  private final List<Part>  parts;
  private final QueryPlan   body;
  /** The names that the main query or a part reads: a query of the {@code WITH} that nothing reads does not run, as in PostgreSQL. */
  private final Set<String> read      = new HashSet<>();
  /** The names whose rows come from a write, directly or through a query of the {@code WITH} that reads one. */
  private final Set<String> fedByWrite = new HashSet<>();
  private final boolean     bodyReadsWrite;

  DataModifyingWith(final List<Part> parts, final QueryPlan body, final Set<String> bodyCtes, final List<String> bodyTables) {
    this.parts = List.copyOf(parts);
    this.body = body;
    // the tables that the writes change, each with the first write that changes it
    final Map<String, String> changed = new LinkedHashMap<>();
    for (final Part part : parts) {
      if (part.write() != null || part.ctes().stream().anyMatch(fedByWrite::contains))
        fedByWrite.add(part.name());
      if (part.write() != null) {
        for (final String table : part.tables())
          if (changed.containsKey(table))
            throw readsAChange("The write \"" + part.name() + "\"", table, changed.get(table));
        changed.putIfAbsent(part.write().target(), part.name());
      }
    }
    for (final Part part : parts)
      if (part.write() == null && fedByWrite.contains(part.name()) && part.rows().plan() instanceof LockRowsPlan)
        throw new PostgreSQLFeatureNotSupportedException("A locking clause of the WITH query \"" + part.name() + "\", which reads the"
            + " RETURNING rows of a write, is not supported by the postgresql language");
    for (final Part part : parts)
      if (part.write() == null && fedByWrite.contains(part.name()))
        for (final String table : part.tables())
          if (changed.containsKey(table))
            throw readsAChange("The WITH query \"" + part.name() + "\", which reads the RETURNING rows of a write,", table,
                changed.get(table));
    read.addAll(bodyCtes);
    // from the last to the first: a query reads only names before it, and one that nothing reads does not read them either
    for (final Part part : parts.reversed())
      if (part.write() != null || read.contains(part.name()))
        read.addAll(part.ctes());
    // a write behind the WITH runs after the writes in it, whether or not it reads their rows
    bodyReadsWrite = body instanceof Write || bodyCtes.stream().anyMatch(fedByWrite::contains);
    if (bodyReadsWrite)
      for (final String table : bodyTables)
        if (changed.containsKey(table))
          throw readsAChange(body instanceof Write ? "The write behind the WITH" : "A query that reads the RETURNING rows of a write",
              table, changed.get(table));
  }

  private static PostgreSQLFeatureNotSupportedException readsAChange(final String reader, final String table, final String write) {
    return new PostgreSQLFeatureNotSupportedException(reader + " reading the table \"" + table + "\" after the write \"" + write
        + "\" of the same WITH changed it is not supported by the postgresql language: PostgreSQL reads the rows as they were"
        + " before the statement", "Read the changed rows through RETURNING of the write, or run the read as a statement of its own"
        + " in the same transaction");
  }

  @Override
  public PostgreSQLResultSet execute(final Database database) {
    // a WITH that only locks rows (fork issue #854) needs no transaction, as a SELECT with a locking clause
    final boolean own = !database.isTransactionActive() && (body instanceof Write || !fedByWrite.isEmpty());
    // as for a write of its own: the wrapper of the database begins and commits, so that a cluster sees the commit
    final Database transactions = database instanceof DatabaseInternal internal ? internal.getWrappedDatabaseInstance() : database;
    if (own)
      transactions.begin();
    try {
      for (final Part part : parts)
        if (part.write() == null && !fedByWrite.contains(part.name()) && read.contains(part.name()))
          part.rows().read();
      PostgreSQLResultSet answer = bodyReadsWrite ? null : body.execute(database);
      for (final Part part : parts)
        if (part.write() != null)
          part.write().run(database);
      // a write behind the WITH is a part of the statement too: the keys it brings count for the writes before it
      if (body instanceof Write)
        answer = body.execute(database);
      // at the end of the statement, as PostgreSQL does (fork issue #228)
      if (database instanceof DatabaseInternal internal)
        internal.getTransaction().checkForeignKeys();
      if (answer == null)
        answer = body.execute(database);
      // the last moment to stop it: a short write may not have been asked before
      StatementGuard.current().check();
      if (own)
        transactions.commit();
      return answer;
    } catch (final RuntimeException e) {
      if (own && database.isTransactionActive()) {
        try {
          transactions.rollback();
        } catch (final RuntimeException suppressed) {
          e.addSuppressed(suppressed);
        }
      }
      throw WriteErrors.translate(e, database);
    }
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return body.columns();
  }

  @Override
  public List<String> steps() {
    final List<String> steps = new ArrayList<>();
    for (final Part part : parts) {
      steps.add((part.write() != null ? "WRITE " : "WITH ") + part.name());
      for (final String line : (part.write() != null ? part.write() : part.rows().plan()).steps())
        steps.add("  " + line);
    }
    steps.addAll(body.steps());
    return steps;
  }

  @Override
  public List<String> warnings() {
    return body.warnings();
  }

  @Override
  public List<PgType> outputTypes() {
    return body.outputTypes();
  }

  @Override
  public boolean holdsRecordIds(final int index) {
    return body.holdsRecordIds(index);
  }

  @Override
  public void inferParameter(final int index, final PgType type, final String typeName) {
    body.inferParameter(index, type, typeName);
  }

  @Override
  public List<Object[]> rows(final BuildMemory memory) {
    // the parser allows a data-modifying WITH only as the statement itself, which runs through execute
    throw new IllegalStateException("A data-modifying WITH is a statement of its own");
  }
}

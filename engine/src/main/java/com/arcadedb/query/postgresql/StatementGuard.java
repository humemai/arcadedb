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
package com.arcadedb.query.postgresql;

import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.exception.CauseChain;
import com.arcadedb.exception.QueryTerminatedException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.index.Index;
import com.arcadedb.query.RunningQuery;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.BasicCommandContext;
import com.arcadedb.query.sql.executor.CommandTimeoutOverride;
import com.arcadedb.query.sql.executor.WorkGuard;

import java.util.Comparator;
import java.util.Iterator;

/**
 * Stops the statement of this thread when its time is over or somebody cancels it (fork issue #875): the {@link WorkGuard} that the other
 * languages check, for a language whose steps have no command context. The time is {@code statement_timeout} of a connection over the
 * PostgreSQL protocol, else {@code arcadedb.command.timeout} of the database.
 * <p>
 * A loop whose length is that of the data calls {@link #tick} once per turn, on the guard that it takes with {@link #current} when it
 * begins, or reads its rows through {@link #over}. All loops of a statement count together, so a loop inside another one does not make the
 * checks rare. A thread that helps the statement has no guard: the workers of a scan check the context that they are given, see
 * {@link #limit}. What takes back a failed statement runs {@link #unstopped}, as the time is over then too.
 */
public final class StatementGuard {
  /** Between two checks: a turn can read a record, so 128 turns are short, and one clock reading for them costs nothing. */
  private static final int EVERY = 128;

  private static final StatementGuard              NONE    = new StatementGuard(null, Long.MAX_VALUE, 0, null);
  private static final ThreadLocal<StatementGuard> CURRENT = new ThreadLocal<>();

  /** {@code null} when nothing can stop the statement. */
  private final WorkGuard    work;
  private final long         deadline;
  /** The setting of the database that gives the time, in milliseconds, 0 when it is the {@code statement_timeout} of a session. */
  private final long         ofDatabase;
  private final RunningQuery running;
  private int                turns;

  private StatementGuard(final WorkGuard work, final long deadline, final long ofDatabase, final RunningQuery running) {
    this.work = work;
    this.deadline = deadline;
    this.ofDatabase = ofDatabase;
    this.running = running;
  }

  /**
   * The guard of a statement that this thread runs on {@code database} from now on.
   *
   * @param ranBefore for how many milliseconds of its time it has run already
   */
  public static StatementGuard of(final DatabaseInternal database, final long ranBefore) {
    final RunningQuery running = RunningQuery.current();
    final long timeout = CommandTimeoutOverride.effectiveTimeout(database);
    if (timeout <= 0 && running == null)
      return NONE;
    final long now = System.currentTimeMillis() - ranBefore;
    final long deadline = timeout <= 0 || timeout >= Long.MAX_VALUE - now ? Long.MAX_VALUE : now + timeout;
    return new StatementGuard(WorkGuard.forDeadline("the statement", deadline), deadline, CommandTimeoutOverride.get() > 0 ? 0 : timeout,
        running);
  }

  /** The guard of the statement that this thread runs; one that nothing stops when it runs none. */
  public static StatementGuard current() {
    final StatementGuard guard = CURRENT.get();
    return guard == null ? NONE : guard;
  }

  /**
   * Makes the guard of a statement the {@link #current} one, until {@link #end}. A statement that runs inside another, as from a trigger,
   * has the time that is left of that one.
   *
   * @return what {@link #end} is given
   */
  static StatementGuard begin(final DatabaseInternal database) {
    final StatementGuard outer = CURRENT.get();
    if (outer == null) {
      // a session's time runs from the arrival of the statement, also when it waited to be admitted or runs again after a conflict
      final RunningQuery running = CommandTimeoutOverride.get() > 0 ? RunningQuery.current() : null;
      final StatementGuard guard = of(database, running == null ? 0 : running.getElapsedMillis());
      if (guard != NONE)
        CURRENT.set(guard);
    }
    return outer;
  }

  static void end(final StatementGuard outer) {
    if (outer == null)
      CURRENT.remove();
  }

  /**
   * Runs what puts the schema back after a statement, or finishes a change that is made already: neither the time nor the cancel of the
   * statement stops it, nor the commits in it, or an index that the statement dropped would be lost.
   */
  public static void unstopped(final Runnable work) {
    final StatementGuard guard = CURRENT.get();
    CURRENT.set(NONE);
    try {
      RunningQuery.withoutCurrent(work);
    } finally {
      if (guard == null)
        CURRENT.remove();
      else
        CURRENT.set(guard);
    }
  }

  /** One turn of a loop: fails when the statement is to stop, which is looked at now and then. */
  public void tick() {
    if (work != null && ++turns % EVERY == 0)
      work.check();
  }

  /** Fails when the statement is to stop. */
  public void check() {
    if (work != null)
      work.check();
  }

  /** {@link #check} where an answer is sent, with the error that a client sees. */
  public void checkAnswer() {
    try {
      check();
    } catch (final RuntimeException e) {
      throw translate(e);
    }
  }

  /** For a search of the engine that takes a guard. */
  public WorkGuard work() {
    return work != null ? work : WorkGuard.forDeadline("the statement", Long.MAX_VALUE);
  }

  /** {@link #tick} for each record that the build of an index reads, {@code null} when nothing can stop the statement. */
  public Index.BuildIndexCallback perRecord() {
    return work == null ? null : (record, count) -> tick();
  }

  /** Gives a context, and so the workers that get it, what is left of the time of the statement, and not all of it again. */
  public void limit(final BasicCommandContext context) {
    if (work != null)
      context.setCommandDeadline(deadline, "time of the statement", false);
  }

  /** {@code rows}, with a turn for each. */
  public static <T> Iterator<T> over(final Iterator<T> rows) {
    final StatementGuard guard = current();
    if (guard.work == null)
      return rows;
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return rows.hasNext();
      }

      @Override
      public T next() {
        guard.tick();
        return rows.next();
      }
    };
  }

  /** {@code order}, with a turn for each comparison, for a sort of many rows. */
  public static <T> Comparator<T> over(final Comparator<T> order) {
    final StatementGuard guard = current();
    if (guard.work == null)
      return order;
    return (a, b) -> {
      guard.tick();
      return order.compare(a, b);
    };
  }

  /** The error that PostgreSQL gives for a statement that was stopped, and any other one as it is. */
  RuntimeException translate(final RuntimeException error) {
    if (work == null || PostgreSQLErrors.sqlState(error) != null)
      return error;
    if (running != null && running.isTerminated() && CauseChain.contains(error, QueryTerminatedException.class))
      return new PostgreSQLEvaluationException("57014", "canceling statement due to user request", error);
    if (System.currentTimeMillis() >= deadline && CauseChain.contains(error, TimeoutException.class))
      return new PostgreSQLEvaluationException("57014", "canceling statement due to statement timeout"
          + (ofDatabase > 0 ? " (arcadedb.command.timeout is " + ofDatabase + " ms)" : ""), error);
    return error;
  }
}

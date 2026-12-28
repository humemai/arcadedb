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
package com.arcadedb.postgres;

import com.arcadedb.database.RID;
import com.arcadedb.query.RunningQuery;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowLock;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.QueryAdmissionGate;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The advisory lock table of one database of one server (fork issue #382), as PostgreSQL 18 keeps it:
 * <ul>
 * <li>a lock is exclusive or shared; a session never conflicts with itself, and takes a lock it holds again as often as it
 * likes, releasing it as often as it took it;</li>
 * <li>a session-level lock lasts until it is released or the connection ends, also when the transaction it was taken in rolls
 * back; a transaction-level lock lasts until the transaction ends, and cannot be released before;</li>
 * <li>a request that conflicts with a holder, or with an earlier waiter, waits behind them in the order of arrival, unless the
 * session already holds the key;</li>
 * <li>a session that has waited {@code deadlock_timeout} (1 s) checks once whether its wait closes a cycle of waits, and fails
 * with {@code 40P01} if it does.</li>
 * </ul>
 * Every state change happens under the table's monitor. A waiting session wakes on every release and at least every 100 ms, to
 * notice a cancelled statement ({@code CancelRequest}, {@code pg_cancel_backend}), which fails it with {@code 57014}, and ends
 * its wait when the session's {@code lock_timeout} ({@code 55P03}) or {@code statement_timeout} ({@code 57014}) passes (fork
 * issue #422). It holds no slot of the {@link QueryAdmissionGate} while it waits.
 * <p>
 * A statement that the server runs again after a write conflict takes each lock once (fork issue #422): what a failed run took
 * stays held, the next run takes it over instead of taking it again, and what the last run did not take again is released when
 * the statement ends. An unlock of a failed run is counted for the unlock of the next run, as the lock it released cannot be
 * taken back: another session may hold it by then.
 * <p>
 * The rows that a transaction locks (fork issue #854) are keys of the same table, so that one queue, one set of timeouts, and one
 * deadlock check serve both. A shared advisory lock conflicts as {@link RowMode#SHARE} does, an exclusive one as
 * {@link RowMode#UPDATE}.
 * <p>
 * The table is the server's: sessions of another server of a cluster do not see it.
 */
final class PostgresAdvisoryLocks {
  /** PostgreSQL's default {@code deadlock_timeout}. */
  static final long DEADLOCK_TIMEOUT_MS = 1000;
  private static final long WAKE_MS = 100;

  private static final Map<String, PostgresAdvisoryLocks> TABLES = new ConcurrentHashMap<>();

  private record Key(int space, long value) {
    /** The key of a row. The key spaces of the functions are positive, so none of them can name it. */
    static Key of(final RID row) {
      return new Key(-1 - row.getBucketId(), row.getPosition());
    }
  }

  /** What one session holds of one key: how many times, in each mode and at each level. */
  private static final class Hold {
    int sessionExclusive;
    int sessionShared;
    int transactionExclusive;
    int transactionShared;
    /** The strongest mode of a row that the transaction locked, {@code null} for an advisory lock. */
    RowMode row;

    /** The strongest mode held. */
    RowMode mode() {
      return row != null ? row : modeOf(sessionExclusive + transactionExclusive == 0);
    }

    boolean empty() {
      return row == null && sessionExclusive + sessionShared + transactionExclusive + transactionShared == 0;
    }
  }

  private record Waiter(Session session, Key key, RowMode mode) {
  }

  /** One hold that a run of a statement took or released. */
  private record Taken(Key key, boolean shared, boolean transaction) {
  }

  private final Map<Key, Map<Session, Hold>> holders = new HashMap<>();
  private final Map<Key, List<Waiter>>        queues  = new HashMap<>();

  private PostgresAdvisoryLocks() {
  }

  /** The mode that an advisory lock conflicts as. */
  private static RowMode modeOf(final boolean shared) {
    return shared ? RowMode.SHARE : RowMode.UPDATE;
  }

  /** The table of a database of a server. */
  static PostgresAdvisoryLocks of(final String server, final String database) {
    return TABLES.computeIfAbsent(server + '\u0000' + database, name -> new PostgresAdvisoryLocks());
  }

  /**
   * A session of a new connection, whose waits end when {@code lockTimeout} or {@code statementTimeout} (milliseconds, {@code 0}
   * for none) passes. {@code leader} names the leader of the cluster, see {@link AdvisoryLocks.Session#leader()}.
   */
  Session newSession(final LongSupplier lockTimeout, final LongSupplier statementTimeout, final Supplier<String> leader) {
    return new Session(lockTimeout, statementTimeout, leader);
  }

  /** The advisory locks of one connection. */
  final class Session implements AdvisoryLocks.Session {
    /** The keys the session holds something of. */
    private final Set<Key>     keys = new HashSet<>();
    private final LongSupplier lockTimeout;
    private final LongSupplier statementTimeout;
    private final Supplier<String> leader;
    private       Waiter       waiting;
    /** How many of the keys are rows. */
    private       int          rows;
    /** The warnings not sent yet, {@code null} when there is none. */
    private       List<String> warnings;
    // takes what gives back a transaction-level lock, for a savepoint that is rolled back to; nothing without one
    private       Consumer<Supplier<Runnable>> savepointUndo = undo -> {
    };
    // A statement that may be run again (null otherwise): what this run took and released, what the failed runs before it took
    // and this run has not taken again, and what they released and this run has not released again
    private       List<Taken>  granted;
    private       List<Taken>  released;
    private       List<Taken>  kept;
    private       List<Taken>  credits;
    private       int          warningsBeforeRun;

    private Session(final LongSupplier lockTimeout, final LongSupplier statementTimeout, final Supplier<String> leader) {
      this.lockTimeout = lockTimeout;
      this.statementTimeout = statementTimeout;
      this.leader = leader;
    }

    void onSavepointUndo(final Consumer<Supplier<Runnable>> undoLog) {
      savepointUndo = undoLog;
    }

    private void undoable(final Taken taken) {
      if (taken.transaction())
        savepointUndo.accept(() -> () -> release(this, taken.key(), taken.shared(), true));
    }

    @Override
    public void lock(final long key, final int space, final boolean shared, final boolean transaction) {
      final Taken taken = new Taken(new Key(space, key), shared, transaction);
      if (takeOver(taken))
        return;
      acquire(this, taken.key(), shared, transaction, true);
      if (granted != null)
        granted.add(taken);
      else
        undoable(taken);
    }

    @Override
    public RowLock lockRow(final RID row, final RowMode mode, final boolean wait) {
      // not counted as the locks of the functions are: a statement that is run again keeps the row
      return acquireRow(this, Key.of(row), mode, wait);
    }

    @Override
    public String leader() {
      return leader.get();
    }

    @Override
    public boolean tryLock(final long key, final int space, final boolean shared, final boolean transaction) {
      final Taken taken = new Taken(new Key(space, key), shared, transaction);
      if (takeOver(taken))
        return true;
      if (!acquire(this, taken.key(), shared, transaction, false))
        return false;
      if (granted != null)
        granted.add(taken);
      else
        undoable(taken);
      return true;
    }

    @Override
    public boolean unlock(final long key, final int space, final boolean shared) {
      final Taken taken = new Taken(new Key(space, key), shared, false);
      if (credits != null && credits.remove(taken)) {
        released.add(taken);
        return true;
      }
      // a hold that only a failed run took is not one that this run has: PostgreSQL never ran that run
      if (kept != null && sessionHolds(this, taken.key(), shared) <= Collections.frequency(kept, taken)) {
        warnNotOwned(shared);
        return false;
      }
      if (release(this, taken.key(), shared, false)) {
        if (released != null)
          released.add(taken);
        return true;
      }
      warnNotOwned(shared);
      return false;
    }

    /** PostgreSQL's warning, SQLSTATE 01000. */
    private void warnNotOwned(final boolean shared) {
      if (warnings == null)
        warnings = new ArrayList<>(1);
      warnings.add("you don't own a lock of type " + (shared ? "ShareLock" : "ExclusiveLock"));
    }

    @Override
    public void unlockAll() {
      releaseAll(this, true, false);
      // the session-level holds of the failed runs went too; a run again releases them all again
      if (granted != null) {
        granted.removeIf(taken -> !taken.transaction());
        kept.removeIf(taken -> !taken.transaction());
        credits.clear();
      }
    }

    /** Whether a failed run of the statement took {@code taken}, which this run then takes over. */
    private boolean takeOver(final Taken taken) {
      if (kept == null || !kept.remove(taken))
        return false;
      granted.add(taken);
      return true;
    }

    /** The warnings to send, and none after: {@code null} when there is none. */
    List<String> takeWarnings() {
      final List<String> taken = warnings;
      warnings = null;
      return taken;
    }

    @Override
    public boolean startStatement() {
      if (granted != null)
        return false;
      granted = new ArrayList<>(2);
      released = new ArrayList<>(2);
      kept = new ArrayList<>(2);
      credits = new ArrayList<>(2);
      warningsBeforeRun = warnings == null ? 0 : warnings.size();
      return true;
    }

    @Override
    public void runAgain() {
      // a hold that the run took and released again is not held
      for (final Iterator<Taken> it = released.iterator(); it.hasNext(); )
        if (granted.remove(it.next()))
          it.remove();
      kept.addAll(granted);
      credits.addAll(released);
      granted.clear();
      released.clear();
      // the warnings of a failed run are the next run's to send
      if (warnings != null)
        warnings.subList(warningsBeforeRun, warnings.size()).clear();
    }

    @Override
    public void endStatement() {
      final List<Taken> left = kept;
      // what the statement holds in the end: what a run took and another run did not take again is released below
      if (granted != null)
        granted.forEach(this::undoable);
      granted = released = kept = credits = null;
      if (left != null)
        for (final Taken taken : left)
          release(this, taken.key(), taken.shared(), taken.transaction());
    }

    /** The transaction ended, committed or rolled back, or failed, so that it can only roll back: its transaction-level locks go. */
    void endTransaction() {
      releaseAll(this, false, true);
    }

    /** The connection ended: every lock goes. */
    void close() {
      releaseAll(this, true, true);
    }
  }

  private synchronized boolean acquire(final Session session, final Key key, final boolean shared, final boolean transaction,
      final boolean wait) {
    final RowMode mode = modeOf(shared);
    if (conflicts(session, key, mode, null)) {
      if (!wait)
        return false;
      await(session, key, mode, transaction ? "pg_advisory_xact_lock" : "pg_advisory_lock");
    }
    grant(session, key, shared, transaction);
    return true;
  }

  private synchronized RowLock acquireRow(final Session session, final Key key, final RowMode mode, final boolean wait) {
    final Map<Session, Hold> held = holders.get(key);
    final Hold own = held != null ? held.get(session) : null;
    if (own != null && own.row.compareTo(mode) >= 0)
      return RowLock.TAKEN;
    final boolean conflicts = conflicts(session, key, mode, null);
    if (conflicts && !wait)
      return RowLock.BUSY;
    if (own == null && session.rows >= AdvisoryLocks.MAX_ROW_LOCKS)
      return RowLock.FULL;
    if (conflicts)
      await(session, key, mode, "row lock");
    if (own == null) {
      session.keys.add(key);
      session.rows++;
    }
    final Hold hold = holders.computeIfAbsent(key, k -> new IdentityHashMap<>(4)).computeIfAbsent(session, s -> new Hold());
    final RowMode previous = hold.row;
    hold.row = mode;
    session.savepointUndo.accept(() -> () -> restoreRow(session, key, previous));
    return RowLock.TAKEN;
  }

  /** The row lock as the session held it before: none, or the weaker mode. */
  private synchronized void restoreRow(final Session session, final Key key, final RowMode previous) {
    final Map<Session, Hold> held = holders.get(key);
    final Hold hold = held != null ? held.get(session) : null;
    if (hold == null || hold.row == null)
      return;
    hold.row = previous;
    if (previous == null)
      session.rows--;
    if (hold.empty())
      forget(session, key, held);
    notifyAll();
  }

  /**
   * Waits until nothing conflicts with the request, which the caller then grants under the same monitor.
   *
   * @param what what a cancelled statement says that it was doing
   */
  private void await(final Session session, final Key key, final RowMode mode, final String what) {
    // read the timeouts before the waiter is queued: a value that cannot be read must not leave a waiter behind
    // lock_timeout counts from the start of the wait, statement_timeout from the start of the statement
    final long lockTimeout = session.lockTimeout.getAsLong();
    final long statementTimeout = session.statementTimeout.getAsLong();
    // the holder needs a slot for its next statement, which it does not get when the waiting ones have them all (fork issue #871)
    QueryAdmissionGate.getInstance().releaseCurrentSlot();
    final Waiter waiter = new Waiter(session, key, mode);
    queues.computeIfAbsent(key, k -> new ArrayList<>()).add(waiter);
    session.waiting = waiter;
    final RunningQuery statement = RunningQuery.current();
    final long ranBefore = statement != null ? statement.getElapsedMillis() : 0;
    try {
      final long start = System.nanoTime();
      boolean checked = false;
      while (true) {
        if (statement != null)
          statement.checkNotTerminated(what);
        if (!conflicts(session, key, mode, waiter))
          return;
        final long waited = (System.nanoTime() - start) / 1_000_000;
        final long lockLeft = lockTimeout > 0 ? lockTimeout - waited : Long.MAX_VALUE;
        final long statementLeft = statementTimeout > 0 ? statementTimeout - ranBefore - waited : Long.MAX_VALUE;
        if (statementLeft <= 0 && statementLeft <= lockLeft)
          throw new PostgreSQLEvaluationException("57014", "canceling statement due to statement timeout");
        if (lockLeft <= 0)
          throw new PostgreSQLEvaluationException("55P03", "canceling statement due to lock timeout");
        if (!checked && waited >= DEADLOCK_TIMEOUT_MS) {
          // once, as PostgreSQL runs the check once when deadlock_timeout expires
          checked = true;
          if (closesCycle(session))
            throw new PostgreSQLEvaluationException("40P01", "deadlock detected");
          continue;
        }
        final long deadlockLeft = checked ? Long.MAX_VALUE : DEADLOCK_TIMEOUT_MS - waited;
        wait(Math.max(1, Math.min(Math.min(WAKE_MS, deadlockLeft), Math.min(lockLeft, statementLeft))));
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PostgreSQLEvaluationException("57014", "canceling statement due to user request");
    } finally {
      final List<Waiter> queue = queues.get(key);
      if (queue != null) {
        queue.remove(waiter);
        if (queue.isEmpty())
          queues.remove(key);
      }
      session.waiting = null;
      // the queue moved: a waiter behind this one may go now
      notifyAll();
    }
  }

  /**
   * Whether a request of {@code session} conflicts with another session's hold of the key, or with an earlier waiter for it
   * when the session holds nothing of the key yet. {@code self} is the request's own place in the queue, {@code null} before it
   * has one.
   */
  private boolean conflicts(final Session session, final Key key, final RowMode mode, final Waiter self) {
    return !blockers(session, key, mode, self).isEmpty();
  }

  private List<Session> blockers(final Session session, final Key key, final RowMode mode, final Waiter self) {
    final List<Session> blocking = new ArrayList<>(2);
    boolean holdsIt = false;
    final Map<Session, Hold> held = holders.get(key);
    if (held != null)
      for (final Map.Entry<Session, Hold> entry : held.entrySet()) {
        if (entry.getKey() == session)
          holdsIt = true;
        else if (mode.conflictsWith(entry.getValue().mode()))
          blocking.add(entry.getKey());
      }
    if (!holdsIt) {
      final List<Waiter> queue = queues.get(key);
      if (queue != null)
        for (final Waiter earlier : queue) {
          if (earlier == self)
            break;
          if (earlier.session() != session && mode.conflictsWith(earlier.mode()))
            blocking.add(earlier.session());
        }
    }
    return blocking;
  }

  /** Whether the wait of {@code start} is part of a cycle of waits: then none of them can ever go on. */
  private boolean closesCycle(final Session start) {
    final Deque<Session> next = new ArrayDeque<>();
    final Set<Session> seen = new HashSet<>();
    next.push(start);
    while (!next.isEmpty()) {
      final Waiter waiter = next.pop().waiting;
      if (waiter == null)
        continue;
      for (final Session blocker : blockers(waiter.session(), waiter.key(), waiter.mode(), waiter)) {
        if (blocker == start)
          return true;
        if (seen.add(blocker))
          next.push(blocker);
      }
    }
    return false;
  }

  private void grant(final Session session, final Key key, final boolean shared, final boolean transaction) {
    final Hold hold = holders.computeIfAbsent(key, k -> new IdentityHashMap<>()).computeIfAbsent(session, s -> new Hold());
    if (transaction) {
      if (shared)
        hold.transactionShared++;
      else
        hold.transactionExclusive++;
    } else if (shared)
      hold.sessionShared++;
    else
      hold.sessionExclusive++;
    session.keys.add(key);
  }

  /** How many times the session holds the key in the mode at the session level. */
  private synchronized int sessionHolds(final Session session, final Key key, final boolean shared) {
    final Map<Session, Hold> held = holders.get(key);
    final Hold hold = held != null ? held.get(session) : null;
    return hold == null ? 0 : shared ? hold.sessionShared : hold.sessionExclusive;
  }

  /** Releases one hold of the key in the mode and at the level: {@code false} when the session has none. */
  private synchronized boolean release(final Session session, final Key key, final boolean shared, final boolean transaction) {
    final Map<Session, Hold> held = holders.get(key);
    final Hold hold = held != null ? held.get(session) : null;
    if (hold == null)
      return false;
    if (transaction) {
      if ((shared ? hold.transactionShared : hold.transactionExclusive) == 0)
        return false;
      if (shared)
        hold.transactionShared--;
      else
        hold.transactionExclusive--;
    } else {
      if ((shared ? hold.sessionShared : hold.sessionExclusive) == 0)
        return false;
      if (shared)
        hold.sessionShared--;
      else
        hold.sessionExclusive--;
    }
    if (hold.empty())
      forget(session, key, held);
    notifyAll();
    return true;
  }

  private synchronized void releaseAll(final Session session, final boolean sessionLevel, final boolean transactionLevel) {
    if (session.keys.isEmpty())
      return;
    for (final Iterator<Key> it = session.keys.iterator(); it.hasNext(); ) {
      final Key key = it.next();
      final Map<Session, Hold> held = holders.get(key);
      final Hold hold = held != null ? held.get(session) : null;
      if (hold == null) {
        it.remove();
        continue;
      }
      if (sessionLevel) {
        hold.sessionExclusive = 0;
        hold.sessionShared = 0;
      }
      if (transactionLevel) {
        hold.transactionExclusive = 0;
        hold.transactionShared = 0;
        if (hold.row != null) {
          hold.row = null;
          session.rows--;
        }
      }
      if (hold.empty()) {
        held.remove(session);
        if (held.isEmpty())
          holders.remove(key);
        it.remove();
      }
    }
    notifyAll();
  }

  private void forget(final Session session, final Key key, final Map<Session, Hold> held) {
    held.remove(session);
    if (held.isEmpty())
      holders.remove(key);
    session.keys.remove(key);
  }
}

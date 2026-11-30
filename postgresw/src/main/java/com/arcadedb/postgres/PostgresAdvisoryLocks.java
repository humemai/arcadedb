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

import com.arcadedb.query.RunningQuery;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
 * notice a cancelled statement ({@code CancelRequest}, {@code pg_cancel_backend}), which fails it with {@code 57014}.
 * <p>
 * The table is the server's: sessions of another server of a cluster do not see it.
 */
final class PostgresAdvisoryLocks {
  /** PostgreSQL's default {@code deadlock_timeout}. */
  static final long DEADLOCK_TIMEOUT_MS = 1000;
  private static final long WAKE_MS = 100;

  private static final Map<String, PostgresAdvisoryLocks> TABLES = new ConcurrentHashMap<>();

  private record Key(int space, long value) {
  }

  /** What one session holds of one key: how many times, in each mode and at each level. */
  private static final class Hold {
    int sessionExclusive;
    int sessionShared;
    int transactionExclusive;
    int transactionShared;

    boolean exclusive() {
      return sessionExclusive + transactionExclusive > 0;
    }

    boolean empty() {
      return sessionExclusive + sessionShared + transactionExclusive + transactionShared == 0;
    }
  }

  private record Waiter(Session session, Key key, boolean shared) {
  }

  private final Map<Key, Map<Session, Hold>> holders = new HashMap<>();
  private final Map<Key, List<Waiter>>        queues  = new HashMap<>();

  private PostgresAdvisoryLocks() {
  }

  /** The table of a database of a server. */
  static PostgresAdvisoryLocks of(final String server, final String database) {
    return TABLES.computeIfAbsent(server + '\u0000' + database, name -> new PostgresAdvisoryLocks());
  }

  /** A session of a new connection. */
  Session newSession() {
    return new Session();
  }

  /** The advisory locks of one connection. */
  final class Session implements AdvisoryLocks.Session {
    /** The keys the session holds something of. */
    private final Set<Key> keys = new HashSet<>();
    private       Waiter   waiting;

    @Override
    public void lock(final long key, final int space, final boolean shared, final boolean transaction) {
      acquire(this, new Key(space, key), shared, transaction, true);
    }

    @Override
    public boolean tryLock(final long key, final int space, final boolean shared, final boolean transaction) {
      return acquire(this, new Key(space, key), shared, transaction, false);
    }

    @Override
    public boolean unlock(final long key, final int space, final boolean shared) {
      return release(this, new Key(space, key), shared);
    }

    @Override
    public void unlockAll() {
      releaseAll(this, true, false);
    }

    /** The transaction ended, committed or rolled back: its transaction-level locks go. */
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
    if (!conflicts(session, key, shared, null)) {
      grant(session, key, shared, transaction);
      return true;
    }
    if (!wait)
      return false;

    final Waiter waiter = new Waiter(session, key, shared);
    queues.computeIfAbsent(key, k -> new ArrayList<>()).add(waiter);
    session.waiting = waiter;
    final RunningQuery statement = RunningQuery.current();
    final String function = transaction ? "pg_advisory_xact_lock" : "pg_advisory_lock";
    try {
      final long start = System.nanoTime();
      boolean checked = false;
      while (true) {
        if (statement != null)
          statement.checkNotTerminated(function);
        if (!conflicts(session, key, shared, waiter)) {
          grant(session, key, shared, transaction);
          return true;
        }
        final long waited = (System.nanoTime() - start) / 1_000_000;
        if (!checked && waited >= DEADLOCK_TIMEOUT_MS) {
          // once, as PostgreSQL runs the check once when deadlock_timeout expires
          checked = true;
          if (closesCycle(session))
            throw new PostgreSQLEvaluationException("40P01", "deadlock detected");
          continue;
        }
        wait(checked ? WAKE_MS : Math.max(1, Math.min(WAKE_MS, DEADLOCK_TIMEOUT_MS - waited)));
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
  private boolean conflicts(final Session session, final Key key, final boolean shared, final Waiter self) {
    return !blockers(session, key, shared, self).isEmpty();
  }

  private List<Session> blockers(final Session session, final Key key, final boolean shared, final Waiter self) {
    final List<Session> blocking = new ArrayList<>(2);
    boolean holdsIt = false;
    final Map<Session, Hold> held = holders.get(key);
    if (held != null)
      for (final Map.Entry<Session, Hold> entry : held.entrySet()) {
        if (entry.getKey() == session)
          holdsIt = true;
        else if (!shared || entry.getValue().exclusive())
          blocking.add(entry.getKey());
      }
    if (!holdsIt) {
      final List<Waiter> queue = queues.get(key);
      if (queue != null)
        for (final Waiter earlier : queue) {
          if (earlier == self)
            break;
          if (earlier.session() != session && (!shared || !earlier.shared()))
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
      for (final Session blocker : blockers(waiter.session(), waiter.key(), waiter.shared(), waiter)) {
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

  private synchronized boolean release(final Session session, final Key key, final boolean shared) {
    final Map<Session, Hold> held = holders.get(key);
    final Hold hold = held != null ? held.get(session) : null;
    if (hold == null || (shared ? hold.sessionShared : hold.sessionExclusive) == 0)
      return false;
    if (shared)
      hold.sessionShared--;
    else
      hold.sessionExclusive--;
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

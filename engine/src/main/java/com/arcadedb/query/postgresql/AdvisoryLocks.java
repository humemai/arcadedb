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

import com.arcadedb.database.RID;

/**
 * The advisory locks of the session that runs the statements of this thread (fork issue #382). The lock table belongs to the
 * server of the PostgreSQL protocol, which installs the session of each connection on the connection's thread; the language
 * only calls it. Without a session (the language called through the Java API or another protocol) an advisory lock is refused,
 * as there is no connection whose end would release it.
 * <p>
 * A key is a {@code bigint} ({@code space} 1) or two {@code integer} values ({@code space} 2, the first in the high 32 bits), which
 * are different locks even when their bits are the same, as in PostgreSQL.
 * <p>
 * The table holds the row locks of the language too (fork issue #854), under keys that the functions cannot name.
 */
public final class AdvisoryLocks {
  /** The key space of a {@code bigint} key. */
  public static final int BIGINT = 1;
  /** The key space of two {@code integer} keys. */
  public static final int TWO_INTEGERS = 2;

  /**
   * The most rows that one transaction locks. The table is in memory, so a transaction that changes a whole table would fill it.
   */
  public static final int MAX_ROW_LOCKS = 100_000;

  /**
   * How a transaction locks a row, from the weakest: {@code FOR KEY SHARE}, {@code FOR SHARE}, {@code FOR NO KEY UPDATE}, and
   * {@code FOR UPDATE}. Each conflicts with every mode that the one before it conflicts with.
   */
  public enum RowMode {
    KEY_SHARE("FOR KEY SHARE"), SHARE("FOR SHARE"), NO_KEY_UPDATE("FOR NO KEY UPDATE"), UPDATE("FOR UPDATE");

    private final String clause;

    RowMode(final String clause) {
      this.clause = clause;
    }

    /** The locking clause that asks for the mode. */
    public String clause() {
      return clause;
    }

    /**
     * Whether two transactions cannot hold the two modes of one row together: the table of PostgreSQL, where a key share conflicts
     * with an update only, a share with both kinds of update, and an update with everything.
     */
    public boolean conflictsWith(final RowMode other) {
      return ordinal() + other.ordinal() >= UPDATE.ordinal();
    }
  }

  /** What a locking clause does about a row that another transaction holds. Of two clauses the later one here decides, as in PostgreSQL. */
  public enum RowWait {
    WAIT(""), SKIP_LOCKED(" SKIP LOCKED"), NOWAIT(" NOWAIT");

    private final String clause;

    RowWait(final String clause) {
      this.clause = clause;
    }

    /** The words that ask for it, with a space before them. */
    public String clause() {
      return clause;
    }
  }

  /** What became of a request for a row. */
  public enum RowLock {
    TAKEN,
    /** Another transaction holds the row, or waits for it, in a conflicting mode, and the request does not wait. */
    BUSY,
    /** The transaction holds {@link #MAX_ROW_LOCKS} other rows already. */
    FULL
  }

  /** The advisory locks of one session. */
  public interface Session {
    /** Takes the lock, waiting while another session holds it in a conflicting mode. */
    void lock(long key, int space, boolean shared, boolean transaction);

    /** Takes the lock if no other session holds it in a conflicting mode, without waiting. */
    boolean tryLock(long key, int space, boolean shared, boolean transaction);

    /** Releases one session-level hold of the lock: {@code false} when the session holds none in that mode. */
    boolean unlock(long key, int space, boolean shared);

    /**
     * Locks a row until the transaction ends.
     *
     * @param wait whether to wait while another session holds it in a conflicting mode
     */
    RowLock lockRow(RID row, RowMode mode, boolean wait);

    /**
     * A statement that may be run again starts: each run takes over the advisory locks that the one before it took, so the statement
     * takes each once.
     *
     * @return {@code false} when it had started already: who started it ends it
     */
    boolean startStatement();

    /** The run of the statement is given up and it is run again: what the run took stays held for the next one. */
    void runAgain();

    /** The statement ended: what a run before the last one took and the last one did not take again is released. */
    void endStatement();

    /** The leader of the cluster, as a refusal names it: the only server that locks rows. {@code null} when none is known. */
    String leader();

    /** Releases every session-level lock of the session; its transaction-level ones stay until the transaction ends. */
    void unlockAll();
  }

  private static final ThreadLocal<Session> SESSION = new ThreadLocal<>();

  private AdvisoryLocks() {
  }

  /** The session of the statements of this thread from now on. */
  public static void set(final Session session) {
    SESSION.set(session);
  }

  /** The session of this thread, {@code null} when there is none. */
  public static Session current() {
    return SESSION.get();
  }

  /** No session. */
  public static void clear() {
    SESSION.remove();
  }

  /**
   * The session of this thread.
   *
   * @throws PostgreSQLFeatureNotSupportedException SQLSTATE {@code 0A000} without one
   */
  public static Session session(final String function) {
    final Session session = SESSION.get();
    if (session == null)
      throw new PostgreSQLFeatureNotSupportedException("The function " + function
          + " takes a lock of the session, which only a connection over the PostgreSQL protocol has");
    return session;
  }
}

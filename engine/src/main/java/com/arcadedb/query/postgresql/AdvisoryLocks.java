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

/**
 * The advisory locks of the session that runs the statements of this thread (fork issue #382). The lock table belongs to the
 * server of the PostgreSQL protocol, which installs the session of each connection on the connection's thread; the language
 * only calls it. Without a session (the language called through the Java API or another protocol) an advisory lock is refused,
 * as there is no connection whose end would release it.
 * <p>
 * A key is a {@code bigint} ({@code space} 1) or two {@code integer} values ({@code space} 2, the first in the high 32 bits), which
 * are different locks even when their bits are the same, as in PostgreSQL.
 */
public final class AdvisoryLocks {
  /** The key space of a {@code bigint} key. */
  public static final int BIGINT = 1;
  /** The key space of two {@code integer} keys. */
  public static final int TWO_INTEGERS = 2;

  /** The advisory locks of one session. */
  public interface Session {
    /** Takes the lock, waiting while another session holds it in a conflicting mode. */
    void lock(long key, int space, boolean shared, boolean transaction);

    /** Takes the lock if no other session holds it in a conflicting mode, without waiting. */
    boolean tryLock(long key, int space, boolean shared, boolean transaction);

    /** Releases one session-level hold of the lock: {@code false} when the session holds none in that mode. */
    boolean unlock(long key, int space, boolean shared);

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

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

import java.util.Map;
import java.util.WeakHashMap;

/**
 * What the {@code postgresql} language keeps for a session between its statements: the values of {@code currval} and
 * {@code lastval} ({@link SessionSequences}), the generator of {@code random()} ({@link SessionRandom}), and for each database the
 * transaction block with the cursors that outlive it.
 * <p>
 * A session is a thread, unless a server says otherwise: a connection of the PostgreSQL protocol has a thread of its own, and so
 * has an application that embeds the database. HTTP has not: any thread of the server may serve the next request of a session, and
 * the next request of a thread may be of somebody else. There the server names the session of each request with {@link #enter}, ends
 * the request with {@link #leave} (fork issue #749), and the session with {@link #close}. A call that belongs to no session (gRPC
 * outside a transaction, MCP) is followed by {@link #leave}, and a task of the asynchronous executor, which may run on the thread
 * that submitted it, runs between {@link #suspend} and {@link #resume} (fork issue #752).
 */
public final class SessionState {
  private static final ThreadLocal<SessionState> CURRENT = new ThreadLocal<>();

  SessionSequences.Values                                         sequences;
  SessionRandom.State                                             random;
  /** What tells this session apart in what it writes to the database, made when first asked for. */
  String                                                          token;
  /** A server named the session, and closes it. */
  private boolean                                                 entered;
  private final Map<PostgreSQLQueryEngine, PostgreSQLQueryEngine.Block> blocks = new WeakHashMap<>(4);

  /** The state of the session that this thread serves. */
  static SessionState current() {
    SessionState state = CURRENT.get();
    if (state == null) {
      state = new SessionState();
      CURRENT.set(state);
    }
    return state;
  }

  /**
   * Makes {@code session} the session of this thread until {@link #leave}. The caller sees to it that one thread at a time runs
   * the statements of a session.
   */
  public static void enter(final SessionState session) {
    session.entered = true;
    CURRENT.set(session);
  }

  /**
   * This thread serves no session any more: what it runs next begins with nothing. A session that began on this thread, and not with
   * {@link #enter}, ends here.
   */
  public static void leave() {
    end(CURRENT.get());
    CURRENT.remove();
  }

  /** The session has ended, and its transaction: its cursors are gone, with the files that hold their rows (fork issue #698). */
  public void close() {
    blocks.forEach((engine, block) -> engine.sessionEnded(block, true));
  }

  private static void end(final SessionState session) {
    if (session != null && !session.entered)
      session.blocks.forEach((engine, block) -> engine.sessionEnded(block, false));
  }

  /**
   * Takes the session of this thread away, so that what it runs next begins with nothing, and returns it for {@link #resume}: null
   * when there is none.
   */
  public static SessionState suspend() {
    final SessionState session = CURRENT.get();
    // no remove(): every asynchronous task comes here, and the next one would allocate the entry of the thread again
    if (session != null)
      CURRENT.set(null);
    return session;
  }

  /** Gives this thread back the session that {@link #suspend} took away, and drops what came in between. */
  public static void resume(final SessionState session) {
    final SessionState between = CURRENT.get();
    if (between != session)
      end(between);
    CURRENT.set(session);
  }

  /** Whether the session this thread serves has run a statement of the language, in this request or in an earlier one. */
  public static boolean ran() {
    final SessionState session = CURRENT.get();
    return session != null && !session.blocks.isEmpty();
  }

  /** Whether a server named the session, and keeps it from one request to the next. */
  boolean ofServer() {
    return entered;
  }

  /** The transaction block of this session in the database of {@code engine}. */
  PostgreSQLQueryEngine.Block blockOf(final PostgreSQLQueryEngine engine) {
    return blocks.computeIfAbsent(engine, each -> new PostgreSQLQueryEngine.Block());
  }
}

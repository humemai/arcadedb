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

import com.arcadedb.Constants;

/**
 * What the session functions of the {@code postgresql} language answer inside a query (fork issue #242): {@code current_user}
 * and the other names of the user, {@code current_database()}, and {@code version()}. The values are the ones that the wire
 * answers for these functions alone. Each statement sets them for its thread, so that an answer read later on that thread has
 * them still.
 */
public final class SessionIdentity {
  /** The version of PostgreSQL that the server says it is, so that tools send what the language answers. */
  public static final String SERVER_VERSION = "12.0";

  private record Session(String database, String user) {
  }

  private static final ThreadLocal<Session> SESSION = new ThreadLocal<>();

  private SessionIdentity() {
  }

  /** The database and the user of the statements of this thread from now on; {@code user} is {@code null} without one. */
  static void set(final String database, final String user) {
    SESSION.set(new Session(database, user));
  }

  /** The name of the database, which {@code current_database()} and {@code current_catalog} answer. */
  public static String database() {
    final Session session = SESSION.get();
    if (session == null)
      throw new PostgreSQLFeatureNotSupportedException("current_database() has no value outside a statement of a database");
    return session.database();
  }

  /** The user of the connection, which {@code current_user}, {@code session_user}, {@code user}, and {@code current_role} answer. */
  public static String user(final String function) {
    final Session session = SESSION.get();
    if (session == null || session.user() == null)
      throw new PostgreSQLFeatureNotSupportedException(
          function + " has no value here: the statement runs without a user, which a connection over the PostgreSQL protocol has");
    return session.user();
  }

  /** The text of {@code version()}. */
  public static String version() {
    return "PostgreSQL " + SERVER_VERSION + " (ArcadeDB " + Constants.getRawVersion() + ")";
  }
}

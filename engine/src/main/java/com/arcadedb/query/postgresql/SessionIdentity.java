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

import java.net.Inet6Address;
import java.net.InetAddress;

import com.arcadedb.Constants;

/**
 * What the session functions of the {@code postgresql} language answer inside a query (fork issue #242): {@code current_user}
 * and the other names of the user, {@code current_database()}, {@code version()}, and {@code inet_server_addr()}. The values are the ones that the wire
 * answers for these functions alone. Each statement sets them for its thread, so that an answer read later on that thread has
 * them still.
 */
public final class SessionIdentity {
  /** The version of PostgreSQL that the server says it is, so that tools send what the language answers. */
  public static final String SERVER_VERSION = "18.7";

  private record Session(String database, String user) {
  }

  private static final ThreadLocal<Session>     SESSION        = new ThreadLocal<>();
  private static final ThreadLocal<InetAddress> SERVER_ADDRESS = new ThreadLocal<>();

  private SessionIdentity() {
  }

  /** The database and the user of the statements of this thread from now on; {@code user} is {@code null} without one. */
  static void set(final String database, final String user) {
    SESSION.set(new Session(database, user));
  }

  /** The database of the session that runs the statement, {@code null} outside one. */
  public static String databaseOrNull() {
    final Session session = SESSION.get();
    return session == null ? null : session.database();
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

  /**
   * The address of the server on the connection whose statements this thread runs, which {@code inet_server_addr()} answers;
   * {@code null} for none.
   */
  public static void serverAddress(final InetAddress address) {
    if (address == null)
      SERVER_ADDRESS.remove();
    else
      SERVER_ADDRESS.set(address);
  }

  /** The address that {@link #serverAddress(InetAddress)} gave this thread. */
  static InetAddress address() {
    return SERVER_ADDRESS.get();
  }

  /**
   * The text of {@code inet_server_addr()}: the address as PostgreSQL writes the {@code inet} of one host, without {@code /32},
   * and {@code null} without a connection, as for a connection over a Unix socket.
   */
  public static String serverAddress() {
    final InetAddress address = SERVER_ADDRESS.get();
    if (address == null)
      return null;
    return address instanceof Inet6Address ? ipv6(address.getAddress()) : address.getHostAddress();
  }

  /** An IPv6 address in lower-case hexadecimal, with its longest run of two or more zero groups written as {@code ::}. */
  private static String ipv6(final byte[] bytes) {
    final int[] groups = new int[8];
    for (int i = 0; i < 8; i++)
      groups[i] = (bytes[2 * i] & 0xff) << 8 | bytes[2 * i + 1] & 0xff;
    int best = -1;
    int bestLength = 1;
    for (int i = 0; i < 8; ) {
      int j = i;
      while (j < 8 && groups[j] == 0)
        j++;
      if (j - i > bestLength) {
        best = i;
        bestLength = j - i;
      }
      i = Math.max(j, i + 1);
    }
    final StringBuilder out = new StringBuilder();
    for (int i = 0; i < 8; i++) {
      if (i == best) {
        out.append("::");
        i += bestLength - 1;
        continue;
      }
      if (!out.isEmpty() && out.charAt(out.length() - 1) != ':')
        out.append(':');
      out.append(Integer.toHexString(groups[i]));
    }
    return out.toString();
  }

  /** The text of {@code version()}. */
  public static String version() {
    return "PostgreSQL " + SERVER_VERSION + " (ArcadeDB " + Constants.getRawVersion() + ")";
  }
}

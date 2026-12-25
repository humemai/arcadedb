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

import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.serializer.json.JSONObject;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The session of a statement that a replica forwards to the leader: what {@code SHOW} answers on the connection of the replica,
 * which the leader evaluates the statement under, and no other one. It goes with the request under {@link #FIELD}, only with a
 * statement of the language {@link ForwardedAnswer#LANGUAGE}, which a leader that does not know it refuses before it runs.
 */
public final class ForwardedSession {
  /** The member of the request that holds the settings, by their names in lower case. */
  public static final String FIELD = "postgresqlSettings";
  // what inet_server_addr() answers is the address of the replica, and not a setting: it goes beside them, as its bytes
  private static final String ADDRESS = "inet_server_addr()";

  private ForwardedSession() {
  }

  /** The session of this thread as it is sent; {@code null} without one. */
  public static JSONObject ofThisThread() {
    final Map<String, String> settings = SessionSettings.all();
    if (settings == null)
      return null;
    final JSONObject sent = new JSONObject();
    settings.forEach(sent::put);
    final InetAddress address = SessionIdentity.address();
    if (address != null)
      sent.put(ADDRESS, HexFormat.of().formatHex(address.getAddress()));
    return sent;
  }

  /**
   * Runs the statements of this thread under the settings that a replica sent, until {@link #clear()}. {@code user} is the one of
   * the request: who a session belongs to is not taken from its settings.
   */
  public static void set(final Map<?, ?> sent, final String user) {
    final Map<String, String> settings = new LinkedHashMap<>();
    sent.forEach((name, value) -> settings.put(String.valueOf(name), String.valueOf(value)));
    final String address = settings.remove(ADDRESS);
    if (user != null)
      settings.put("session_authorization", user);

    final String zone = settings.get("timezone");
    if (zone != null)
      SessionTimeZone.set(zone);
    SessionSettings.set(new Settings(settings));
    if (address != null)
      try {
        // from the bytes of an address, so that nothing is looked up
        SessionIdentity.serverAddress(InetAddress.getByAddress(HexFormat.of().parseHex(address)));
      } catch (final UnknownHostException e) {
        throw new IllegalArgumentException("Invalid address in " + FIELD, e);
      }
  }

  /** No session. */
  public static void clear() {
    SessionTimeZone.clear();
    SessionSettings.clear();
    SessionIdentity.serverAddress(null);
  }

  private static final class Settings implements SessionSettings.Session {
    private final Map<String, String> all;
    // asked once per row by a function over a column, and the path of the statement does not change
    private       Boolean             leftOut;

    private Settings(final Map<String, String> all) {
      this.all = all;
    }

    @Override
    public Map<String, String> all() {
      return all;
    }

    @Override
    public String apply(final String name) {
      final String value = all.get(name.toLowerCase(Locale.ENGLISH));
      // a custom setting that was not sent was not set. Any other name may have a value on the replica: not to be guessed
      if (value == null && name.indexOf('.') < 0)
        throw new PostgreSQLEvaluationException("0A000",
            "current_setting(\'" + name + "\') has no value in a statement that a replica forwards to the leader");
      return value;
    }

    @Override
    public boolean searchPathLeavesOut(final String schema, final String alias) {
      if (leftOut == null) {
        final String path = all.get("search_path");
        leftOut = path != null && SessionSettings.leavesOut(path, schema, alias);
      }
      return leftOut;
    }
  }
}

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

import com.arcadedb.serializer.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * What {@code currval} and {@code lastval} answer (fork issue #477): the value that {@code nextval} gave last in this session, for
 * each sequence, and the value it gave last of all. What a session is, {@link SessionState} says. {@code setval} with the
 * value called (the default) sets what {@code currval} of its sequence answers, and with {@code false} sets nothing, as in
 * PostgreSQL.
 */
public final class SessionSequences {
  static final class Values {
    private final Map<String, Long> bySequence = new HashMap<>();
    private       String            lastKey;
  }

  private SessionSequences() {
  }

  /** Notes the value that {@code nextval} gave: the sequence is the one {@code lastval} reads from now on. */
  public static void given(final String key, final long value) {
    final Values values = values();
    values.bySequence.put(key, value);
    values.lastKey = key;
  }

  /**
   * Notes the value of {@code setval} with the value called: {@code currval} of that sequence answers it, and {@code lastval}
   * does only when that sequence is the one {@code nextval} used last, as in PostgreSQL.
   */
  public static void set(final String key, final long value) {
    values().bySequence.put(key, value);
  }

  /** The value of {@code nextval} last given for the sequence in this session, {@code null} when there is none. */
  public static Long current(final String key) {
    return values().bySequence.get(key);
  }

  /** What {@code lastval} answers: the value of the sequence that {@code nextval} used last, {@code null} when there is none. */
  public static Long last() {
    final Values values = values();
    return values.lastKey == null ? null : values.bySequence.get(values.lastKey);
  }

  /** The key of the sequence that {@code nextval} used last, {@code null} when none. */
  public static String lastKey() {
    return values().lastKey;
  }

  /** The values as they go with a forwarded statement and come back with its answer (fork issue #928). */
  public static JSONObject toJSON() {
    final Values values = values();
    final JSONObject bySequence = new JSONObject();
    values.bySequence.forEach(bySequence::put);
    final JSONObject sent = new JSONObject().put("values", bySequence);
    if (values.lastKey != null)
      sent.put("last", values.lastKey);
    return sent;
  }

  /** Makes {@code sent}, what {@link #toJSON} wrote on another server, the values of this session. */
  public static void restore(final Map<?, ?> sent) {
    final Values values = new Values();
    if (sent.get("values") instanceof Map<?, ?> bySequence)
      bySequence.forEach((key, value) -> values.bySequence.put(String.valueOf(key), ((Number) value).longValue()));
    values.lastKey = sent.get("last") instanceof String key ? key : null;
    SessionState.current().sequences = values;
  }

  /** The text that tells this session apart, under which its {@code setval} is noted on the counter. */
  public static String token() {
    final SessionState session = SessionState.current();
    if (session.token == null)
      session.token = UUID.randomUUID().toString();
    return session.token;
  }

  /** Forgets the values: the session ended. */
  public static void clear() {
    SessionState.current().sequences = null;
  }

  private static Values values() {
    final SessionState session = SessionState.current();
    if (session.sequences == null)
      session.sequences = new Values();
    return session.sequences;
  }
}

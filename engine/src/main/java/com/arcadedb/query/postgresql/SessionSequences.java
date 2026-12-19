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

import java.util.HashMap;
import java.util.Map;

/**
 * What {@code currval} and {@code lastval} answer (fork issue #477): the value that {@code nextval} gave last in this session, for
 * each sequence, and the value it gave last of all. A session is the thread that runs the statements of one connection, as for
 * {@link AdvisoryLocks}; a database that is used without a connection has one session for each thread. {@code setval} with the
 * value called (the default) sets it as {@code nextval} would, and with {@code false} does not, as in PostgreSQL.
 */
public final class SessionSequences {
  private static final class Values {
    private final Map<String, Long> bySequence = new HashMap<>();
    private       Long              last;
    private       String            lastKey;
  }

  private static final ThreadLocal<Values> SESSION = ThreadLocal.withInitial(Values::new);

  private SessionSequences() {
  }

  /** Notes the value that {@code nextval} gave. */
  public static void given(final String key, final long value) {
    final Values values = SESSION.get();
    values.bySequence.put(key, value);
    values.last = value;
    values.lastKey = key;
  }

  /** The value of {@code nextval} last given for the sequence in this session, {@code null} when there is none. */
  public static Long current(final String key) {
    return SESSION.get().bySequence.get(key);
  }

  /** The value of {@code nextval} last given for any sequence in this session, {@code null} when there is none. */
  public static Long last() {
    return SESSION.get().last;
  }

  /** The key of the sequence that {@code nextval} (or {@code setval} with its value called) used last, {@code null} when none. */
  public static String lastKey() {
    return SESSION.get().lastKey;
  }

  /** Forgets the values: the session ended. */
  public static void clear() {
    SESSION.remove();
  }
}

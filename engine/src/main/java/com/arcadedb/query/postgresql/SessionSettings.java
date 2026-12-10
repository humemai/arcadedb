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

import java.util.function.Function;

/**
 * The settings of the session that {@code current_setting} reads (fork issue #247): the wire hands over, before each statement of
 * the language, how to read a setting of its connection, as it does with {@link SessionTimeZone}. The value is the one that
 * {@code SHOW} answers on that connection, read when the statement runs, so a later {@code SET} changes it.
 */
public final class SessionSettings {
  /** undefined_object, which PostgreSQL gives for a name that no setting has */
  public static final String UNDEFINED_OBJECT = "42704";

  private static final ThreadLocal<Function<String, String>> SESSION = new ThreadLocal<>();
  private static final ThreadLocal<Setter>                   SETTER  = new ThreadLocal<>();

  /** How the connection applies {@code set_config(name, value, is_local)}: as {@code SET} or {@code SET LOCAL} does. */
  @FunctionalInterface
  public interface Setter {
    void apply(String name, String value, boolean local);
  }

  private SessionSettings() {
  }

  /**
   * How the statements of this thread read a setting from now on: the value {@code SHOW} answers, or {@code null} for a name that no
   * setting has.
   */
  public static void set(final Function<String, String> settings) {
    SESSION.set(settings);
  }

  /** How the statements of this thread apply {@code set_config} from now on (fork issue #547). */
  public static void setter(final Setter setter) {
    SETTER.set(setter);
  }

  /** No session. */
  public static void clear() {
    SESSION.remove();
    SETTER.remove();
  }

  /**
   * {@code set_config(name, value, is_local)}: the setting is kept for the session, or for the open transaction when {@code local},
   * as {@code SET} and {@code SET LOCAL} keep it, and the value is the answer.
   *
   * @throws PostgreSQLFeatureNotSupportedException outside a session of the PostgreSQL protocol, which holds the settings
   */
  public static String assign(final String name, final String value, final boolean local) {
    final Setter setter = SETTER.get();
    if (setter == null)
      throw new PostgreSQLFeatureNotSupportedException(
          "set_config has no effect here: the statement runs outside a connection over the PostgreSQL protocol, which holds the settings",
          "Connect over the PostgreSQL protocol to the server, or send SET name = value as a statement of its own");
    setter.apply(name, value, local);
    return value;
  }

  /**
   * {@code current_setting(name, missing_ok)}: the value of the setting, and for a name that no setting has {@code NULL} when
   * {@code missingOk}, else SQLSTATE {@code 42704} as in PostgreSQL.
   *
   * @throws PostgreSQLFeatureNotSupportedException outside a session of the PostgreSQL protocol, which holds the settings
   */
  public static String value(final String name, final boolean missingOk) {
    final Function<String, String> settings = SESSION.get();
    if (settings == null)
      throw new PostgreSQLFeatureNotSupportedException(
          "current_setting has no value here: the statement runs outside a connection over the PostgreSQL protocol, which holds the settings");
    final String value = settings.apply(name);
    if (value != null || missingOk)
      return value;
    throw new PostgreSQLEvaluationException(UNDEFINED_OBJECT, "unrecognized configuration parameter \"" + name + "\"");
  }
}

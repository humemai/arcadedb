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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

  /**
   * The settings of a session that keeps the verdict of {@link #searchPathLeavesOut} until its {@code search_path} changes, as
   * every statement asks for it, and a function over a column once per row.
   */
  public interface Session extends Function<String, String> {
    boolean searchPathLeavesOut(String schema, String alias);

    /** Every setting of the session by its name in lower case, which goes with a statement that a replica forwards. */
    Map<String, String> all();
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

  /** Every setting of the session of this thread; {@code null} without one. */
  static Map<String, String> all() {
    return SESSION.get() instanceof Session session ? session.all() : null;
  }

  /** No session. */
  public static void clear() {
    SESSION.remove();
    SETTER.remove();
  }

  /** The schemas that exist besides the one of the tables, which {@code current_schema} may answer. */
  private static final List<String> CATALOG_SCHEMAS = List.of("pg_catalog", "information_schema");

  /**
   * {@code current_schema} for the names of a {@code search_path}, as PostgreSQL answers it: the first name that is a schema which
   * exists, {@code NULL} when none is. The schema of the tables ({@code schema}, and the database name {@code alias} that stands
   * for it) and the two schemas of the catalog exist; {@code "$user"} and every other name do not.
   *
   * @return the schema, or {@code null}
   */
  public static String currentSchema(final List<String> names, final String schema, final String alias) {
    final List<String> schemas = currentSchemas(names, schema, alias);
    return schemas.isEmpty() ? null : schemas.getFirst();
  }

  /** {@code current_schemas(false)} for the names of a {@code search_path}: each of them that is a schema which exists, once. */
  public static List<String> currentSchemas(final List<String> names, final String schema, final String alias) {
    final Set<String> schemas = new LinkedHashSet<>();
    for (final String name : names)
      if (name.equals(schema) || alias != null && !alias.isEmpty() && name.equalsIgnoreCase(alias))
        schemas.add(schema);
      else if (CATALOG_SCHEMAS.contains(name))
        schemas.add(name);
    return List.copyOf(schemas);
  }

  /**
   * {@code current_schema} of the session that runs the statement, from the {@code search_path} that {@code SHOW} answers it, and
   * {@code schema} outside a session.
   */
  public static String currentSchema(final String schema) {
    final List<String> schemas = currentSchemas(schema);
    return schemas.isEmpty() ? null : schemas.getFirst();
  }

  /**
   * {@code current_schemas(false)} of the session that runs the statement, as {@link #currentSchema(String)}: {@code schema} alone
   * outside a session.
   */
  public static List<String> currentSchemas(final String schema) {
    final Function<String, String> settings = SESSION.get();
    final String path = settings == null ? null : settings.apply("search_path");
    if (path == null)
      return List.of(schema);
    final List<String> names = new ArrayList<>();
    final StringBuilder name = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i <= path.length(); i++) {
      final char c = i < path.length() ? path.charAt(i) : ',';
      if (c == '"') {
        if (quoted && i + 1 < path.length() && path.charAt(i + 1) == '"')
          name.append(path.charAt(++i));
        else
          quoted = !quoted;
      } else if (c == ',' && !quoted) {
        final String each = name.toString().strip();
        if (!each.isEmpty())
          names.add(each);
        name.setLength(0);
      } else
        name.append(c);
    }
    // the database name stands for the schema, as in the catalog of a connection
    return currentSchemas(names, schema, SessionIdentity.databaseOrNull());
  }

  /**
   * Whether the session that runs the statement has a {@code search_path} that names neither {@code schema} nor {@code alias}, the
   * database name that stands for it, so that no name without a schema is found (fork issue #720).
   */
  public static boolean searchPathLeavesOut(final String schema, final String alias) {
    final Function<String, String> settings = SESSION.get();
    if (settings instanceof Session session)
      return session.searchPathLeavesOut(schema, alias);
    final String path = settings == null ? null : settings.apply("search_path");
    return path != null && leavesOut(path, schema, alias);
  }

  /** {@link #searchPathLeavesOut} of the value of a {@code search_path} as it was written. */
  public static boolean leavesOut(final String path, final String schema, final String alias) {
    final List<String> names = SearchPath.names(path);
    if (names == null)
      return true;
    for (final String name : names)
      if (name.equals(schema) || name.equalsIgnoreCase(alias))
        return false;
    return true;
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

  /** The value of the setting in the session of the statement, {@code null} where there is no session or no such setting. */
  public static String valueInSession(final String name) {
    final Function<String, String> settings = SESSION.get();
    return settings == null ? null : settings.apply(name);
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

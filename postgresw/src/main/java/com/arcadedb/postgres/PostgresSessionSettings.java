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
package com.arcadedb.postgres;

import com.arcadedb.database.Database;
import com.arcadedb.log.LogManager;
import com.arcadedb.server.ErrorConcealment;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.TimeZoneSetting;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import com.arcadedb.query.postgresql.SearchPath;
import com.arcadedb.query.postgresql.SessionSettings;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The run-time parameters of ONE Postgres wire connection: what its {@code SET}/{@code RESET} commands and its startup
 * packet established, and what {@code SHOW} answers (issue #8217). A PostgreSQL {@code SET} is session-scoped, so
 * nothing here reaches the database, the schema or any other connection.
 * <p>
 * {@code SHOW} answers the value this connection set, else the value its startup packet named, else the server
 * default. A few parameters describe what this server actually does rather than a preference the client can change,
 * and {@code SHOW} always answers the truth for those:
 * <ul>
 *   <li>{@code server_version}, {@code server_encoding}, {@code integer_datetimes}, {@code is_superuser} are read-only
 *   in PostgreSQL too, and a {@code SET} of them is refused with {@code 55P02} as PostgreSQL refuses it;</li>
 *   <li>{@code client_encoding} is accepted - drivers send it routinely - but every text value leaves this server in
 *   UTF-8, so {@code SHOW} answers {@code UTF8};</li>
 *   <li>{@code standard_conforming_strings} is {@code on} unless the connection sets it {@code off}, and it is honoured
 *   either way (issue #10871): it decides whether a backslash in a plain {@code '...'} literal is an ordinary character
 *   or starts an escape, as it does in PostgreSQL, before the literal reaches the engine
 *   ({@link PostgresQuotedIdentifierRewriter#toEngineLiterals});</li>
 *   <li>{@code DateStyle} keeps the field order the client asks for, but its output style is always {@code ISO}: that
 *   is the only format {@code PostgresType} writes a date or timestamp in;</li>
 *   <li>{@code role} and {@code session_authorization} (also {@code SET ROLE}, {@code SET SESSION AUTHORIZATION}) are
 *   accepted only to reset them: a connection always runs with the privileges of the user it authenticated as, and a
 *   client told its role changed would believe it had dropped privileges it still holds (issue #8392);</li>
 *   <li>{@code transaction_isolation} and {@code default_transaction_isolation} (also {@code SET TRANSACTION} and
 *   {@code SET SESSION CHARACTERISTICS AS TRANSACTION}) are accepted for {@code read committed} and
 *   {@code repeatable read}, the first for the open block and the second for the transactions that begin after it (fork
 *   issue #873), and refused with {@code 0A000} for {@code serializable}; {@code transaction_read_only} and
 *   {@code default_transaction_read_only} are accepted only as {@code off}, since this server has no read-only transactions
 *   (issue #8392).</li>
 * </ul>
 * <p>
 * <b>Startup parameters</b>: the same parameters named by a startup packet, or by the {@code options} parameter of one,
 * are held to the same rule. The connection is refused with {@code 0A000} once the client is authenticated and the
 * database is open ({@link #checkStartupRequests()}), as PostgreSQL ends a connection whose startup parameter it cannot
 * apply; a request for the user the connection runs as is true, and accepted. Every other startup parameter is a
 * preference, ignored when it cannot be applied ({@link #setFromStartup}).
 * <p>
 * <b>Transaction scope</b> (issue #8242), as in PostgreSQL: a {@code SET} made inside a transaction that is then rolled
 * back is undone by the rollback, and a {@code SET LOCAL} lasts only until the end of the transaction it was made in,
 * committed or not. The executor reports the end of every transaction through {@link #commit()} and
 * {@link #rollback()}; the values as they stood before the first {@code SET} of the transaction are copied then, and
 * only then, so a transaction that sets nothing pays nothing. {@code SET x TO DEFAULT} and {@code RESET x} restore
 * what PostgreSQL calls the reset value: the one the startup packet named, else the server default.
 * <p>
 * <b>Reporting</b> (issue #8241): PostgreSQL announces every {@code GUC_REPORT} parameter in a {@code ParameterStatus}
 * message at startup and again whenever its value changes, and drivers cache those values instead of asking
 * ({@code DateStyle}, {@code TimeZone}, {@code client_encoding}, ...). {@link #reportChanges} hands the executor what
 * changed since the last report - the value {@code SHOW} answers, never the raw {@code SET} text, which is what keeps
 * pgjdbc's checks on a reported {@code DateStyle} and {@code client_encoding} satisfied.
 * <p>
 * <b>Names</b> (issue #8573): a name PostgreSQL does not know is refused with {@code 42704}, by {@code SET},
 * {@code SHOW} and {@code RESET} alike, instead of being invented: the recognized names are PostgreSQL 17's own
 * ({@code postgresql-parameters.txt}, generated from its {@code pg_settings}), plus any name the startup packet named.
 * A name qualified with a dot ({@code myapp.tenant}) is a custom placeholder, which PostgreSQL accepts for any prefix:
 * {@code SET} and {@code RESET} always accept it, and {@code SHOW} answers it once this connection has set it. A
 * parameter PostgreSQL only lets the server configuration change (its {@code internal}, {@code postmaster},
 * {@code sighup} and {@code backend} contexts) is refused with {@code 55P02} as PostgreSQL refuses it.
 * <p>
 * Not thread-safe: a connection is served by one thread.
 */
final class PostgresSessionSettings {
  static final String DATESTYLE         = "datestyle";
  static final String STATEMENT_TIMEOUT = "statement_timeout";
  static final String LOCK_TIMEOUT      = "lock_timeout";
  static final String DEFAULT_ISOLATION = "default_transaction_isolation";
  static final String SEARCH_PATH       = "search_path";
  static final String STANDARD_CONFORMING_STRINGS = "standard_conforming_strings";
  /**
   * The query language of the statements of this connection that carry no {@code {language}} marker (fork issue #12, decision 24
   * of #1): a custom setting, set by the startup parameter {@code options} ({@code -c arcadedb.language=postgresql}) or by
   * {@code SET arcadedb.language = 'postgresql'}, and read back by {@code SHOW}. Unset, or {@code sql}, it is SQL.
   */
  static final String LANGUAGE = "arcadedb.language";

  /**
   * The parameters PostgreSQL marks {@code GUC_REPORT} and this server answers, spelled as PostgreSQL spells them in
   * a {@code ParameterStatus} message.
   */
  static final String[] REPORTED_PARAMETERS = { "application_name", "client_encoding", "DateStyle", "integer_datetimes",
      "IntervalStyle", "is_superuser", "server_encoding", "server_version", "standard_conforming_strings", "TimeZone" };

  /**
   * The compile-time limits of a stock PostgreSQL build, which are read-only ({@code internal}) parameters there too and which
   * drivers read before they build a statement: pgjdbc's {@code getImportedKeys()} sizes its key arrays by
   * {@code max_index_keys} (issue #10591). An empty value would make it fail to parse the number.
   */
  private static final Map<String, String> SERVER_LIMITS = Map.of("max_index_keys", "32", "max_identifier_length", "63",
      "max_function_args", "100", "block_size", "8192");
  /** {@code server_version_num}: {@link PostgresNetworkExecutor#PG_SERVER_VERSION} as PostgreSQL 10+ spells it, major * 10000 + minor. */
  private static final String SERVER_VERSION_NUM = serverVersionNum(PostgresNetworkExecutor.PG_SERVER_VERSION);
  private static final String LANGUAGE_VERSION_NUM = serverVersionNum(PostgresNetworkExecutor.PG_LANGUAGE_VERSION);

  private static final String  PARAMETERS_RESOURCE = "postgresql-parameters.txt";
  // PostgreSQL's parameters by lower-cased name: canonical spelling and pg_settings context (issue #8573)
  private static final Map<String, String[]> KNOWN_PARAMETERS = loadKnownParameters();
  private static final String  DEFAULT_DATE_ORDER  = "MDY";
  private static final Pattern DURATION            = Pattern.compile("([+-]?\\d+(?:\\.\\d+)?)\\s*(\\D.*)?");
  private static final Pattern DATESTYLE_SEPARATOR = Pattern.compile("[,\\s]+");
  /** The most characters of one client text a log record shows, the mark of a cut included. */
  static final int MAX_LOGGED_TEXT = 256;
  private static final String TRUNCATED_MARK = "...";

  // The identity and transaction parameters the startup packet named, in its order, until checkStartupRequests() decides them;
  // null when it named none.
  private List<StartupRequest> startupRequests = null;

  /**
   * A parsed {@code SET [SESSION | LOCAL] <name> = <value>}, {@code RESET <name>} or {@code RESET ALL}. A null
   * {@code value} restores the reset value ({@code DEFAULT}, {@code RESET}); a null {@code name} is {@code RESET ALL}.
   */
  record Assignment(String name, String value, boolean local) {
    static final Assignment RESET_ALL = new Assignment(null, null, false);
    /**
     * A {@code SET} PostgreSQL accepts and that changes nothing here, as it changes nothing in PostgreSQL either (e.g.
     * {@code SET CONSTRAINTS ALL DEFERRED} with no deferrable constraint). Compared by identity.
     */
    static final Assignment NO_OP     = new Assignment("", null, false);
  }

  /** The name of the assignment of {@code SET TRANSACTION ... READ ONLY}, which no parameter has. */
  static final String READ_ONLY_BLOCK = "@read_only_block";

  /** The name of the assignment of {@code SET TRANSACTION ... READ WRITE}, which no parameter has either. */
  static final String READ_WRITE_BLOCK = "@read_write_block";

  /** pg_dump sets it to {@code view, foreign-table}: the language then reads no view. There is no foreign table. */
  private static final String RESTRICT_RELATION_KIND = "restrict_nonsystem_relation_kind";

  static final String SQLSTATE_FEATURE_NOT_SUPPORTED = "0A000";
  static final String SQLSTATE_INVALID_VALUE         = "22023";
  static final String SQLSTATE_UNDEFINED_OBJECT      = "42704";
  static final String SQLSTATE_CANT_CHANGE_RUNTIME   = "55P02";
  static final String SQLSTATE_ACTIVE_TRANSACTION    = "25001";
  static final String READ_ONLY_NOT_SUPPORTED        =
      "read-only transactions are not supported by this server: a transaction declared READ ONLY would still accept writes";

  /**
   * Thrown when a {@code SET} is refused, carrying the SQLSTATE PostgreSQL answers the same refusal with.
   */
  static final class SettingException extends RuntimeException {
    final String sqlState;
    /** {@code null} for none. */
    final String hint;

    SettingException(final String message, final String sqlState) {
      this(message, sqlState, null);
    }

    SettingException(final String message, final String sqlState, final String hint) {
      super(message);
      this.sqlState = sqlState;
      this.hint = hint;
    }
  }

  /**
   * An identity or transaction parameter the startup packet named, lower-cased, and the value it asked for.
   */
  private record StartupRequest(String key, String value) {
  }

  // True while a statement is only prepared or described, when set_config answers its value and changes nothing
  boolean preparing = false;
  // True inside a block that BEGIN READ ONLY opened (fork issue #236), which the executor reports
  boolean transactionReadOnly = false;
  // What the startup packet named: the value SET ... TO DEFAULT and RESET restore, as in PostgreSQL.
  private final Map<String, String> resetValues    = new HashMap<>();
  // What the session-scoped SETs established, including those of the transaction still open.
  private       Map<String, String> sessionValues  = new HashMap<>();
  // sessionValues as they stood before the first session-scoped SET of the open transaction; null when there was none.
  private       Map<String, String> rollbackValues = null;
  // SET LOCAL values of the open transaction; a null value is a SET LOCAL ... TO DEFAULT.
  private final Map<String, String> localValues    = new HashMap<>();
  // The custom (dotted) parameters this connection has set, which SHOW answers from then on, as PostgreSQL does once
  // a placeholder exists; null until the first one.
  private       Set<String>         placeholders   = null;
  // What refuses a value of arcadedb.language (a message, or null when it is a language this connection can use), set by the executor
  private       Function<String, String> languageCheck = value -> null;
  private       boolean             superuser      = false;
  private       String              sessionUser    = "";
  // The one namespace this server resolves names in, which search_path answers (issue #9329)
  private       String              currentSchema  = "";
  // The last statement_timeout text parsed and its value in milliseconds, compared by value
  private       String              timeoutText    = null;
  private       long                timeoutMillis  = 0L;
  // The same for lock_timeout (fork issue #422)
  private       String              lockTimeoutText   = null;
  private       long                lockTimeoutMillis = 0L;
  // The isolation level the open transaction runs at (the default one when none is open), and the level of a new transaction
  // of the database, which is the default of a session that set none. Read each time, because the database's can change while connected.
  private       Supplier<Database.TRANSACTION_ISOLATION_LEVEL> currentIsolation = () -> Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED;
  private       Supplier<Database.TRANSACTION_ISOLATION_LEVEL> defaultIsolation = () -> Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED;
  // What SET TRANSACTION ISOLATION LEVEL runs for a level other than the current one, set by the executor (fork issue #873)
  private       Runnable readOnlyBlock = () -> {
  };
  private       Consumer<Database.TRANSACTION_ISOLATION_LEVEL> blockIsolation = level -> {
    throw outsideABlock();
  };
  // Bumped on every change, so reportChanges() costs one int comparison on the statements that change nothing.
  private       int                 version        = 0;
  private       int                 reportedVersion = -1;
  private final String[]            reportedValues = new String[REPORTED_PARAMETERS.length];

  /**
   * The settings as a statement of the {@code postgresql} language reads them, which a connection of {@code sql} sends too, with
   * its {@code {postgresql}} marker: the {@code search_path} is the one the session asked for, and not the database name that
   * {@code sql} resolves names in (fork issue #720).
   */
  final SessionSettings.Session forLanguage = new SessionSettings.Session() {
    // the path the verdict is of. SET, RESET, the end of a transaction and the like all leave another string as the current one,
    // so the verdict follows them without being told
    private String  judged;
    private boolean leftOut;

    @Override
    public String apply(final String name) {
      return SEARCH_PATH.equalsIgnoreCase(name) ? postgreSqlSearchPath() : showOrNull(name);
    }

    @Override
    public Map<String, String> all() {
      final Map<String, String> all = new LinkedHashMap<>();
      for (final String[] row : showAll())
        all.put(row[0].toLowerCase(Locale.ENGLISH), row[1]);
      all.put(SEARCH_PATH, postgreSqlSearchPath());
      // SHOW ALL leaves it out until it is set, and current_setting answers it
      final String language = showOrNull(LANGUAGE);
      if (language != null)
        all.put(LANGUAGE, language);
      return all;
    }

    @Override
    public boolean searchPathLeavesOut(final String schema, final String alias) {
      final String path = requestedSearchPath();
      if (path == null)
        return false;
      if (path != judged) {
        leftOut = SessionSettings.leavesOut(path, schema, alias);
        judged = path;
      }
      return leftOut;
    }
  };

  /**
   * Applies a session-scoped {@code SET <name> = <value>}. A null value - the unquoted {@code DEFAULT} keyword, as
   * {@code PostgresNetworkExecutor.parseSetCommand()} returns it - restores the reset value.
   *
   * @throws SettingException if PostgreSQL would refuse the same {@code SET}; nothing changes then
   */
  void set(final String name, final String value) {
    set(name, value, false);
  }

  /**
   * Applies a parsed {@code SET}/{@code RESET}.
   *
   * @throws SettingException if PostgreSQL would refuse the same command; nothing changes then
   */
  void apply(final Assignment assignment) {
    if (assignment == Assignment.NO_OP)
      return;
    if (READ_ONLY_BLOCK.equals(assignment.name())) {
      // the level first, which begins the block again, and then the refusal of its writes
      if (assignment.value() != null)
        set("transaction_isolation", assignment.value(), false);
      readOnlyBlock.run();
      return;
    }
    if (READ_WRITE_BLOCK.equals(assignment.name())) {
      // PostgreSQL allows it before the first query of the block; this server cannot take the refusal of writes back
      if (transactionReadOnly)
        throw new SettingException("a read-only transaction cannot be made read-write again: send ROLLBACK, then BEGIN",
            SQLSTATE_FEATURE_NOT_SUPPORTED);
      if (assignment.value() != null)
        set("transaction_isolation", assignment.value(), false);
      return;
    }
    if (assignment.name() == null)
      resetAll();
    else
      set(assignment.name(), assignment.value(), assignment.local());
  }

  /**
   * Applies a {@code SET}, session-scoped or, with {@code local}, for the rest of the open transaction only.
   *
   * @throws SettingException if PostgreSQL would refuse the same {@code SET}; nothing changes then
   */
  void set(final String name, final String value, final boolean local) {
    final String key = name.toLowerCase(Locale.ENGLISH);
    if (LANGUAGE.equals(key) && value != null) {
      final String refusal = languageCheck.apply(value);
      if (refusal != null)
        throw new SettingException("invalid value for parameter \"" + LANGUAGE + "\": \"" + value + "\". " + refusal,
            SQLSTATE_INVALID_VALUE);
    }
    if (!isStored(key, value, false))
      return;
    if (isPlaceholder(key) && value != null) {
      if (placeholders == null)
        placeholders = new HashSet<>();
      placeholders.add(key);
    }
    // the postgresql language works in the zone, so its connections take only a value that names one (fork issue #270)
    final String normalized = "timezone".equals(key) && value != null && usesPostgreSqlLanguage() ? timeZoneName(value)
        : normalize(key, value);
    savepointUndo.accept(this::snapshot);
    if (local)
      localValues.put(key, normalized);
    else {
      saveForRollback();
      if (normalized == null)
        sessionValues.remove(key);
      else
        sessionValues.put(key, normalized);
      // A session-scoped SET after a SET LOCAL of the same parameter supersedes it, as in PostgreSQL
      localValues.remove(key);
    }
    ++version;
  }

  /**
   * {@code RESET ALL}: every parameter goes back to its reset value, the {@code SET LOCAL} ones included.
   */
  void resetAll() {
    savepointUndo.accept(this::snapshot);
    saveForRollback();
    sessionValues.clear();
    localValues.clear();
    ++version;
  }

  /**
   * Records a parameter the client sent in its startup packet, which is also what {@code RESET} restores it to. Unlike
   * {@link #set}, a value that would be refused is logged and ignored: failing the whole connection for a startup
   * preference would be harsher than PostgreSQL, which reports a bad one as a warning for most parameters.
   * <p>
   * The parameters that say who the connection runs as or what its transactions guarantee ({@code role},
   * {@code session_authorization}, the isolation level and the read-only mode) are not preferences: a connection that
   * cannot be given what was asked would run as something the client did not ask for. They are only recorded here,
   * because the packet is read before the user is authenticated and before the database is open, and are decided by
   * {@link #checkStartupRequests()}.
   */
  void setFromStartup(final String name, final String value) {
    final String key = name.toLowerCase(Locale.ENGLISH);
    if (isStartupRequest(key)) {
      if (startupRequests == null)
        startupRequests = new ArrayList<>(2);
      startupRequests.add(new StartupRequest(key, value));
      return;
    }
    try {
      if (!isStored(key, value, true))
        return;
      final String normalized = normalize(key, value);
      if (normalized != null)
        resetValues.put(key, normalized);
      ++version;
    } catch (final SettingException e) {
      logIgnoredStartupParameter(name, value, e);
    }
  }

  /**
   * Decides what the startup packet asked for about the identity and the transactions of the connection, once the user is
   * authenticated ({@link #setSessionUser}) and the database is open ({@link #setIsolationLevels}), which is when what has to
   * be compared with is known. A request this server cannot honour ends the connection, as in PostgreSQL, instead of
   * leaving a client with a connection that is not what it asked for: the same {@code SET} on an open connection is
   * refused with the same {@code 0A000}.
   * <p>
   * A request for the user the connection runs as, or for no role, is true and accepted. A value that is no Boolean and no
   * isolation level asks for nothing this server can fail to do, and is ignored like any other startup preference. The
   * requests are decided once, in the order the packet named them.
   *
   * @throws SettingException {@code 0A000} for the first request the connection cannot be given
   */
  void checkStartupRequests() {
    final List<StartupRequest> requests = startupRequests;
    if (requests == null)
      return;
    startupRequests = null;

    for (int i = 0; i < requests.size(); i++) {
      final StartupRequest request = requests.get(i);
      if (isSessionUserRequest(request))
        continue;
      try {
        if (isStored(request.key(), request.value(), true)) {
          // what RESET goes back to, like every other parameter of the packet
          resetValues.put(request.key(), normalize(request.key(), request.value()));
          ++version;
        }
      } catch (final SettingException e) {
        if (SQLSTATE_FEATURE_NOT_SUPPORTED.equals(e.sqlState))
          throw e;
        logIgnoredStartupParameter(request.key(), request.value(), e);
      }
    }
  }

  /**
   * True for the startup parameters {@link #isStored} can refuse with {@code 0A000}: the ones that are decided once the user
   * and the database are known ({@link #checkStartupRequests()}).
   */
  private static boolean isStartupRequest(final String key) {
    return switch (key) {
      case "role", "session_authorization", "transaction_isolation", "default_transaction_isolation", "transaction_read_only",
           "default_transaction_read_only" -> true;
      default -> false;
    };
  }

  /**
   * A {@code role} or {@code session_authorization} request that names the user the connection already runs as, which is
   * the identity the client asked for.
   */
  private boolean isSessionUserRequest(final StartupRequest request) {
    return !sessionUser.isEmpty() && ("role".equals(request.key()) || "session_authorization".equals(request.key()))
        && sessionUser.equals(request.value());
  }

  private void logIgnoredStartupParameter(final String name, final String value, final SettingException e) {
    if (LogManager.instance().isLoggable(this, Level.FINE))
      LogManager.instance()
          .log(this, Level.FINE, "Ignoring startup parameter %s='%s': %s", loggedText(name), loggedText(value), loggedText(e.getMessage()));
  }

  /**
   * A text the client sent as a log record shows it: on one line and no longer than {@link #MAX_LOGGED_TEXT} characters, the
   * cut marked. The same instance when there is nothing to change. Package-private so that a test states its limits.
   */
  static String loggedText(final String text) {
    if (text == null || text.length() <= MAX_LOGGED_TEXT)
      return ErrorConcealment.singleLine(text);

    final int kept = MAX_LOGGED_TEXT - TRUNCATED_MARK.length();
    // Never between the two halves of a surrogate pair
    final int end = Character.isHighSurrogate(text.charAt(kept - 1)) ? kept - 1 : kept;
    return ErrorConcealment.singleLine(text.substring(0, end)) + TRUNCATED_MARK;
  }

  /**
   * Reads the time zone that the startup packet named, once the whole packet is read and so the language of the connection is
   * known. A connection of the {@code postgresql} language takes it as PostgreSQL does (fork issue #270): {@code SHOW} answers
   * the zone's name as PostgreSQL spells it, and a value that names no zone fails the connection.
   *
   * @throws SettingException {@code 22023} for a value that names no zone, {@code 0A000} for a zone the language does not support
   */
  void readStartupTimeZone() {
    final String value = resetValues.get("timezone");
    if (value != null && usesPostgreSqlLanguage()) {
      resetValues.put("timezone", timeZoneName(value));
      ++version;
    }
  }

  private boolean usesPostgreSqlLanguage() {
    return PostgresQueryLanguages.POSTGRESQL.equals(language());
  }

  /** The name of the zone that {@code value} names, as PostgreSQL spells it. */
  private static String timeZoneName(final String value) {
    try {
      return TimeZoneSetting.read(value).name();
    } catch (final PostgreSQLEvaluationException e) {
      throw new SettingException(e.getMessage(), SQLSTATE_INVALID_VALUE);
    } catch (final PostgreSQLFeatureNotSupportedException e) {
      throw new SettingException(e.getMessage(), SQLSTATE_FEATURE_NOT_SUPPORTED);
    }
  }

  /**
   * Records the run-time parameters the {@code options} startup parameter names, as PostgreSQL reads it: command-line switches
   * separated by spaces (a backslash keeps the next character, a space included), of which {@code -c name=value},
   * {@code -cname=value} and {@code --name=value} set a parameter, a dash in its name standing for an underscore. This is how
   * libpq's {@code PGOPTIONS} and pgjdbc's {@code options} start a connection with, e.g.,
   * {@code standard_conforming_strings} off (issue #10871). Any other switch is ignored, as is a parameter that would be
   * refused, but for the identity and transaction ones, which are decided like those of the packet itself
   * ({@link #setFromStartup}, {@link #checkStartupRequests()}).
   */
  void setFromStartupOptions(final String options) {
    final List<String> switches = new ArrayList<>();
    final StringBuilder current = new StringBuilder();
    for (int i = 0; i < options.length(); i++) {
      final char c = options.charAt(i);
      if (c == '\\' && i + 1 < options.length())
        current.append(options.charAt(++i));
      else if (Character.isWhitespace(c)) {
        if (!current.isEmpty()) {
          switches.add(current.toString());
          current.setLength(0);
        }
      } else
        current.append(c);
    }
    if (!current.isEmpty())
      switches.add(current.toString());

    for (int i = 0; i < switches.size(); i++) {
      final String option = switches.get(i);
      final String assignment;
      if (option.equals("-c") && i + 1 < switches.size())
        assignment = switches.get(++i);
      else if (option.startsWith("-c") && option.length() > 2)
        assignment = option.substring(2);
      else if (option.startsWith("--") && option.length() > 2)
        assignment = option.substring(2);
      else
        continue;
      final int equals = assignment.indexOf('=');
      if (equals > 0)
        setFromStartup(assignment.substring(0, equals).replace('-', '_'), assignment.substring(equals + 1));
    }
  }

  /**
   * Sets what refuses a value of {@link #LANGUAGE} in a {@code SET}: the message of the refusal, or {@code null} for a language
   * the connection can use. The startup packet is not asked, the executor checks the language it ends with.
   */
  void setLanguageCheck(final Function<String, String> languageCheck) {
    this.languageCheck = languageCheck;
  }

  /**
   * The language of the statements that carry no marker, lower case: {@code null} when the connection chose none, which is SQL.
   */
  String language() {
    final String value = current(LANGUAGE);
    return value == null || value.isBlank() ? null : value;
  }

  /**
   * Whether the authenticated user is this server's superuser, which {@code is_superuser} answers.
   */
  void setSuperuser(final boolean superuser) {
    if (this.superuser != superuser) {
      this.superuser = superuser;
      ++version;
    }
  }

  /**
   * The user the connection authenticated as, which {@code session_authorization} answers.
   */
  void setSessionUser(final String sessionUser) {
    this.sessionUser = sessionUser != null ? sessionUser : "";
  }

  /**
   * The schema this connection resolves names in: the database it is connected to, which {@code search_path} answers
   * and {@code current_schema()} already answers (issue #9329).
   */
  void setCurrentSchema(final String currentSchema) {
    this.currentSchema = currentSchema != null ? currentSchema : "";
  }

  /**
   * The {@code statement_timeout} this connection runs its statements under, in milliseconds; {@code 0} when there is
   * none, which is PostgreSQL's default and what {@code 0} means there too (issue #9329).
   */
  long statementTimeoutMillis() {
    final String value = current(STATEMENT_TIMEOUT);
    if (value == null)
      return 0L;
    // The last parse is reused while the value is unchanged, so a statement costs no regex
    if (!value.equals(timeoutText)) {
      timeoutMillis = parseDurationMillis(STATEMENT_TIMEOUT, value);
      timeoutText = value;
    }
    return timeoutMillis;
  }

  /**
   * The {@code lock_timeout} of this connection in milliseconds, after which a wait for an advisory lock ends with
   * {@code 55P03}; {@code 0} when there is none, PostgreSQL's default (fork issue #422).
   */
  long lockTimeoutMillis() {
    final String value = current(LOCK_TIMEOUT);
    if (value == null)
      return 0L;
    if (!value.equals(lockTimeoutText)) {
      lockTimeoutMillis = parseDurationMillis(LOCK_TIMEOUT, value);
      lockTimeoutText = value;
    }
    return lockTimeoutMillis;
  }

  /**
   * Where the isolation levels come from that this connection did not set: the level of the open transaction (the default
   * one when none is open) and the default level of the database.
   */
  void setIsolationLevels(final Supplier<Database.TRANSACTION_ISOLATION_LEVEL> currentIsolation,
      final Supplier<Database.TRANSACTION_ISOLATION_LEVEL> defaultIsolation) {
    this.currentIsolation = currentIsolation;
    this.defaultIsolation = defaultIsolation;
  }

  /** Sets what gives the open block another isolation level, or refuses to with a {@link SettingException}. */
  void onReadOnlyBlock(final Runnable readOnlyBlock) {
    this.readOnlyBlock = readOnlyBlock;
  }

  void onBlockIsolation(final Consumer<Database.TRANSACTION_ISOLATION_LEVEL> blockIsolation) {
    this.blockIsolation = blockIsolation;
  }

  /**
   * The isolation level of a transaction that this connection begins without naming one: what
   * {@code default_transaction_isolation} says, else the default of the database.
   */
  Database.TRANSACTION_ISOLATION_LEVEL defaultIsolationLevel() {
    final String level = current(DEFAULT_ISOLATION);
    return level == null ? defaultIsolation.get() : isolationLevel(level);
  }

  /** The refusal of a {@code SET TRANSACTION} that PostgreSQL answers with a warning, as it changes nothing there. */
  static SettingException outsideABlock() {
    return new SettingException("SET TRANSACTION ISOLATION LEVEL sets the level of a transaction block and none is open: send BEGIN "
        + "first, or set the level of the session with SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL",
        SQLSTATE_FEATURE_NOT_SUPPORTED);
  }

  /** Takes what puts the values back as they are now, when a savepoint is set and they are about to change. */
  private Consumer<Supplier<Runnable>> savepointUndo = undo -> {
  };

  void onSavepointUndo(final Consumer<Supplier<Runnable>> undoLog) {
    savepointUndo = undoLog;
  }

  private Runnable snapshot() {
    final Map<String, String> session = new HashMap<>(sessionValues);
    final Map<String, String> before = rollbackValues == null ? null : new HashMap<>(rollbackValues);
    final Map<String, String> local = new HashMap<>(localValues);
    return () -> {
      sessionValues = new HashMap<>(session);
      rollbackValues = before == null ? null : new HashMap<>(before);
      localValues.clear();
      localValues.putAll(local);
      ++version;
    };
  }

  /** What else ends with every transaction of the connection: its transaction-level advisory locks (fork issue #382). */
  private Runnable transactionEnd = () -> {
  };

  /** Runs {@code listener} at the end of every transaction, where {@link #commit()} and {@link #rollback()} are called. */
  void onTransactionEnd(final Runnable listener) {
    transactionEnd = listener;
  }

  /**
   * The transaction the settings changes were made in committed: its session-scoped {@code SET}s stay, its
   * {@code SET LOCAL}s end. Called at the end of every transaction, so it returns at once when nothing was set.
   */
  void commit() {
    transactionEnd.run();
    rollbackValues = null;
    if (!localValues.isEmpty()) {
      localValues.clear();
      ++version;
    }
  }

  /**
   * The transaction the settings changes were made in rolled back: its session-scoped {@code SET}s are undone and its
   * {@code SET LOCAL}s end.
   */
  void rollback() {
    transactionEnd.run();
    if (rollbackValues != null) {
      sessionValues = rollbackValues;
      rollbackValues = null;
      ++version;
    }
    if (!localValues.isEmpty()) {
      localValues.clear();
      ++version;
    }
  }

  /**
   * The value {@code SHOW <name>} answers: what this connection set, else what its startup packet named, else the
   * server default, else an empty string.
   */
  String show(final String name) {
    final String key = name.toLowerCase(Locale.ENGLISH);
    if (!isKnown(key) && (placeholders == null || !placeholders.contains(key)))
      throw unrecognized(name);
    return answer(key);
  }

  /**
   * As {@link #show}, with {@code null} for a name that {@code SHOW} refuses: what {@code current_setting} reads in a statement of
   * the {@code postgresql} language, which answers such a name with NULL or {@code 42704} itself (fork issue #247).
   */
  String showOrNull(final String name) {
    final String key = name.toLowerCase(Locale.ENGLISH);
    if (!isKnown(key) && (placeholders == null || !placeholders.contains(key)))
      return null;
    return answer(key);
  }

  /**
   * The name PostgreSQL spells {@code name} with, which is also the column {@code SHOW} answers under (e.g.
   * {@code DateStyle}, {@code TimeZone}); the name as given when PostgreSQL does not know it.
   */
  static String canonicalName(final String name) {
    final String[] known = KNOWN_PARAMETERS.get(name.toLowerCase(Locale.ENGLISH));
    return known != null ? known[0] : name;
  }

  /**
   * {@code SHOW ALL}: name and value of every parameter this server answers for - the ones it reports or answers from
   * its own state, and every one this connection or its startup packet set - in name order.
   * <p>
   * Deliberately NOT PostgreSQL's full list: PostgreSQL lists every GUC with its actual value, and this server has no
   * actual value for most of them ({@code work_mem}, {@code shared_buffers}, ...), which nothing here implements. Listing
   * them with an empty value would be the "unset or nonexistent?" ambiguity issue #8573 removed; {@link #show} still
   * accepts every name PostgreSQL knows.
   */
  List<String[]> showAll() {
    final Set<String> names = new LinkedHashSet<>();
    for (final String reported : REPORTED_PARAMETERS)
      names.add(reported.toLowerCase(Locale.ENGLISH));
    names.addAll(List.of("role", "session_authorization", "transaction_isolation", "default_transaction_isolation",
        "transaction_read_only", "default_transaction_read_only", "server_version_num", SEARCH_PATH, STATEMENT_TIMEOUT,
        LOCK_TIMEOUT, RESTRICT_RELATION_KIND));
    names.addAll(SERVER_LIMITS.keySet());
    names.addAll(resetValues.keySet());
    names.addAll(sessionValues.keySet());
    for (final Map.Entry<String, String> local : localValues.entrySet())
      if (local.getValue() != null)
        names.add(local.getKey());
    if (placeholders != null)
      names.addAll(placeholders);
    final List<String[]> rows = new ArrayList<>(names.size());
    for (final String key : names)
      rows.add(new String[] { canonicalName(key), answer(key) });
    rows.sort((a, b) -> a[0].compareToIgnoreCase(b[0]));
    return rows;
  }

  private String answer(final String key) {
    return switch (key) {
      // Server facts: nothing a client sets changes them.
      case "server_version" -> usesPostgreSqlLanguage() ? PostgresNetworkExecutor.PG_LANGUAGE_VERSION : PostgresNetworkExecutor.PG_SERVER_VERSION;
      case "server_encoding", "client_encoding" -> "UTF8";
      case "integer_datetimes" -> "on";
      case STANDARD_CONFORMING_STRINGS -> standardConformingStrings() ? "on" : "off";
      case "is_superuser" -> superuser ? "on" : "off";
      case DATESTYLE -> "ISO, " + currentDateOrder();
      case "role" -> "none";
      case "session_authorization" -> sessionUser;
      case "transaction_isolation" -> isolationName(currentIsolation.get());
      case DEFAULT_ISOLATION -> {
        final String level = current(DEFAULT_ISOLATION);
        yield level != null ? level : isolationName(defaultIsolation.get());
      }
      case "transaction_read_only" -> transactionReadOnly ? "on" : "off";
      case "default_transaction_read_only" -> "off";
      // sql resolves names in the database whatever the client named (issue #9329); the postgresql language answers as PostgreSQL
      case SEARCH_PATH -> usesPostgreSqlLanguage() ? postgreSqlSearchPath() : currentSchema;
      case "server_version_num" -> usesPostgreSqlLanguage() ? LANGUAGE_VERSION_NUM : SERVER_VERSION_NUM;
      default -> {
        final String limit = SERVER_LIMITS.get(key);
        if (limit != null)
          yield limit;
        final String value = current(key);
        if (value != null)
          yield value;
        yield switch (key) {
          case "timezone" -> "UTC";
          case LANGUAGE -> PostgresQueryLanguages.SQL;
          case STATEMENT_TIMEOUT, LOCK_TIMEOUT -> "0";
          case "intervalstyle" -> "postgres";
          default -> "";
        };
      }
    };
  }

  /**
   * Hands {@code sink} every {@link #REPORTED_PARAMETERS reported parameter} whose value changed since the last call -
   * all of them on the first - with the value {@link #show} answers for it. PostgreSQL reports a change once, when the
   * statement that made it is over, however many times the value moved in between; a value that moved and came back
   * is not reported at all.
   */
  void reportChanges(final BiConsumer<String, String> sink) {
    if (version == reportedVersion)
      return;
    reportedVersion = version;
    for (int i = 0; i < REPORTED_PARAMETERS.length; i++) {
      final String value = answer(REPORTED_PARAMETERS[i].toLowerCase(Locale.ENGLISH));
      if (!value.equals(reportedValues[i])) {
        reportedValues[i] = value;
        sink.accept(REPORTED_PARAMETERS[i], value);
      }
    }
  }

  /**
   * False for the parameters a {@code SET} is accepted for but that are never stored, since {@code SHOW} answers what
   * the server really does; throws for the read-only ones, and for a value the server cannot honour: a {@code SET}
   * answered with success must have done what it asked (issue #8392). A null {@code value} is the reset value, which
   * is what these parameters already hold.
   */
  private boolean isStored(final String key, final String value, final boolean startup) {
    return switch (key) {
      case "server_version", "server_encoding", "integer_datetimes", "is_superuser" ->
          throw new SettingException("parameter \"" + key + "\" cannot be changed", SQLSTATE_CANT_CHANGE_RUNTIME);
      // Accepted, as drivers send them routinely, but not stored: show() answers what the server really does.
      case "client_encoding" -> false;
      // Accepted, as drivers and ORMs send it on connect: this server has one namespace per database and sql resolves names
      // in it whatever the client names, so SHOW answers that one, as current_schema() does (issue #9329). The value is kept
      // for the postgresql language, which refuses its statements when the path leaves its schema out (fork issue #237)
      case SEARCH_PATH -> true;
      case "role" -> {
        if (value != null && !"none".equalsIgnoreCase(value.trim()))
          throw new SettingException("SET ROLE is not supported by this server: the session keeps the privileges of the user it "
              + "authenticated as (\"" + sessionUser + "\")", SQLSTATE_FEATURE_NOT_SUPPORTED);
        yield false;
      }
      case "session_authorization" -> {
        if (value != null)
          throw new SettingException("SET SESSION AUTHORIZATION is not supported by this server: the session keeps the privileges "
              + "of the user it authenticated as (\"" + sessionUser + "\")", SQLSTATE_FEATURE_NOT_SUPPORTED);
        yield false;
      }
      case "transaction_isolation" -> {
        if (value != null) {
          final Database.TRANSACTION_ISOLATION_LEVEL level = isolationLevel(parseIsolation(key, value));
          if (level != currentIsolation.get())
            blockIsolation.accept(level);
        }
        yield false;
      }
      case DEFAULT_ISOLATION -> {
        // refused before it is kept
        if (value != null)
          parseIsolation(key, value);
        yield true;
      }
      case RESTRICT_RELATION_KIND -> {
        if (value != null && !value.isBlank())
          for (final String kind : value.split(",", -1))
            if (!"view".equalsIgnoreCase(kind.trim()) && !"foreign-table".equalsIgnoreCase(kind.trim()))
              throw new SettingException("invalid value for parameter \"" + key + "\": \"" + value + "\"", SQLSTATE_INVALID_VALUE);
        yield true;
      }
      case "transaction_read_only", "default_transaction_read_only" -> {
        if (value != null && parseBoolean(key, value))
          throw new SettingException(READ_ONLY_NOT_SUPPORTED, SQLSTATE_FEATURE_NOT_SUPPORTED);
        yield false;
      }
      default -> {
        final String[] known = KNOWN_PARAMETERS.get(key);
        if (known == null) {
          // A dotted name is a custom placeholder, and a name the startup packet named stays usable on the connection
          if (startup || isPlaceholder(key) || resetValues.containsKey(key))
            yield true;
          throw unrecognized(key);
        }
        checkContext(known, startup);
        yield true;
      }
    };
  }

  /**
   * Refuses a {@code SET} of a parameter PostgreSQL does not let a session change, with PostgreSQL's own message for
   * its context. The {@code backend} ones can still be named in the startup packet, as in PostgreSQL.
   */
  private static void checkContext(final String[] known, final boolean startup) {
    final String reason = switch (known[1]) {
      case "internal" -> "cannot be changed";
      case "postmaster" -> "cannot be changed without restarting the server";
      case "sighup" -> "cannot be changed now";
      case "backend", "superuser-backend" -> startup ? null : "cannot be set after connection start";
      default -> null;
    };
    if (reason != null)
      throw new SettingException("parameter \"" + known[0] + "\" " + reason, SQLSTATE_CANT_CHANGE_RUNTIME);
  }

  /**
   * True for a name {@code SHOW} can answer: one PostgreSQL knows, one this server adds, or one the startup packet
   * named. A custom placeholder is answered only once set, which {@link #show} checks separately.
   */
  private boolean isKnown(final String key) {
    return KNOWN_PARAMETERS.containsKey(key) || switch (key) {
      case "role", "session_authorization", "is_superuser", LANGUAGE -> true;
      default -> resetValues.containsKey(key);
    };
  }

  private static boolean isPlaceholder(final String key) {
    final int dot = key.indexOf('.');
    return dot > 0 && dot < key.length() - 1;
  }

  private static SettingException unrecognized(final String name) {
    return new SettingException("unrecognized configuration parameter \"" + name + "\"", SQLSTATE_UNDEFINED_OBJECT);
  }

  /**
   * The {@code pg_settings} context of a parameter PostgreSQL knows ({@code user}, {@code internal}, ...), null for one it does not:
   * a custom placeholder, or a name only the startup packet named.
   */
  static String contextOf(final String name) {
    final String[] known = KNOWN_PARAMETERS.get(name.toLowerCase(Locale.ENGLISH));
    return known != null ? known[1] : null;
  }

  /**
   * The leading {@code major[.minor]} digits of a version text, anything after them ignored, so a version spelled with a suffix
   * ({@code "16.4 (ArcadeDB)"}) cannot fail the class initialization. Digits that are not there count as 0.
   */
  static String serverVersionNum(final String version) {
    final int[] parts = new int[2];
    int part = 0;
    for (int i = 0; i < version.length() && part < parts.length; i++) {
      final char c = version.charAt(i);
      if (c >= '0' && c <= '9')
        parts[part] = Math.min(parts[part] * 10 + (c - '0'), 9999);
      else if (c == '.')
        ++part;
      else
        break;
    }
    return Integer.toString(parts[0] * 10000 + parts[1]);
  }

  private static Map<String, String[]> loadKnownParameters() {
    final Map<String, String[]> parameters = new HashMap<>(512);
    try (final InputStream in = PostgresSessionSettings.class.getResourceAsStream(PARAMETERS_RESOURCE)) {
      if (in == null)
        throw new IllegalStateException("Missing resource " + PARAMETERS_RESOURCE);
      final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
      for (String line; (line = reader.readLine()) != null; ) {
        line = line.trim();
        if (line.isEmpty() || line.charAt(0) == '#')
          continue;
        final int space = line.indexOf(' ');
        final String name = line.substring(0, space);
        parameters.put(name.toLowerCase(Locale.ENGLISH), new String[] { name, line.substring(space + 1).trim() });
      }
    } catch (final IOException e) {
      throw new IllegalStateException("Cannot read " + PARAMETERS_RESOURCE, e);
    }
    return parameters;
  }

  /**
   * The isolation level that {@code value} names, as PostgreSQL shows it.
   *
   * @throws SettingException {@code 22023} for a value that is no level, {@code 0A000} for {@code serializable}, which this
   *                          server does not have
   */
  private static String parseIsolation(final String key, final String value) {
    final String level = value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ENGLISH);
    return switch (level) {
      case "read uncommitted", "read committed", "repeatable read" -> level;
      case "serializable" -> throw new SettingException(
          "transaction isolation level \"serializable\" is not supported by this server: transactions run at \"read committed\" or "
              + "\"repeatable read\"",
          SQLSTATE_FEATURE_NOT_SUPPORTED);
      default -> throw new SettingException("invalid value for parameter \"" + key + "\": \"" + value + "\"", SQLSTATE_INVALID_VALUE);
    };
  }

  /**
   * The level transactions run at for a name of {@link #parseIsolation}. {@code read uncommitted} is {@code read committed}, as
   * in PostgreSQL, whose READ UNCOMMITTED behaves as READ COMMITTED.
   */
  private static Database.TRANSACTION_ISOLATION_LEVEL isolationLevel(final String name) {
    return "repeatable read".equals(name) ? Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ
        : Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED;
  }

  /**
   * A PostgreSQL duration parameter value in milliseconds: a number with an optional unit ({@code us}, {@code ms},
   * {@code s}, {@code min}, {@code h}, {@code d}), milliseconds when it has none, as {@code statement_timeout} reads it.
   * It rounds as PostgreSQL does, but for a positive value below one millisecond: that is one, so it never reads as "no timeout". A unit
   * may have capital letters, which PostgreSQL refuses.
   */
  static long parseDurationMillis(final String key, final String value) {
    final Matcher matcher = DURATION.matcher(value.trim());
    if (!matcher.matches())
      throw new SettingException("invalid value for parameter \"" + key + "\": \"" + value + "\"", SQLSTATE_INVALID_VALUE);
    final double amount = Double.parseDouble(matcher.group(1));
    final String unit = matcher.group(2);
    final double millis = Math.rint(switch (unit == null ? "ms" : unit.toLowerCase(Locale.ENGLISH)) {
      case "ms" -> amount;
      case "us" -> amount / 1000;
      case "s" -> amount * 1000;
      case "min" -> amount * 60_000;
      case "h" -> amount * 3_600_000;
      case "d" -> amount * 86_400_000;
      default -> throw new SettingException("invalid value for parameter \"" + key + "\": \"" + value + "\"", SQLSTATE_INVALID_VALUE,
          "Valid units for this parameter are \"us\", \"ms\", \"s\", \"min\", \"h\", and \"d\".");
    });
    if (Math.abs(millis) > Integer.MAX_VALUE)
      throw new SettingException("invalid value for parameter \"" + key + "\": \"" + value + "\"", SQLSTATE_INVALID_VALUE,
          "Value exceeds integer range.");
    if (millis < 0)
      throw new SettingException((long) millis + " ms is outside the valid range for parameter \"" + key + "\" (0 ms .. "
          + Integer.MAX_VALUE + " ms)", SQLSTATE_INVALID_VALUE);
    return amount > 0 ? Math.max(1L, (long) millis) : 0L;
  }

  /** A duration in milliseconds as PostgreSQL shows it: {@code 0}, or the largest of d, h, min, s and ms that divides it. */
  static String durationText(final long millis) {
    if (millis == 0)
      return "0";
    if (millis % 86_400_000L == 0)
      return millis / 86_400_000L + "d";
    if (millis % 3_600_000L == 0)
      return millis / 3_600_000L + "h";
    if (millis % 60_000L == 0)
      return millis / 60_000L + "min";
    if (millis % 1000L == 0)
      return millis / 1000L + "s";
    return millis + "ms";
  }

  /**
   * An isolation level spelled as PostgreSQL reports it, e.g. {@code read committed}.
   */
  static String isolationName(final Database.TRANSACTION_ISOLATION_LEVEL level) {
    return level.name().replace('_', ' ').toLowerCase(Locale.ENGLISH);
  }

  /**
   * A PostgreSQL boolean parameter value: {@code on}/{@code off}, {@code true}/{@code false}, {@code yes}/{@code no},
   * {@code 1}/{@code 0}, or an unambiguous prefix of one of the words.
   */
  private static boolean parseBoolean(final String key, final String value) {
    final String v = value.trim().toLowerCase(Locale.ENGLISH);
    if (v.equals("1") || v.equals("on") || (!v.isEmpty() && ("true".startsWith(v) || "yes".startsWith(v))))
      return true;
    if (v.equals("0") || v.equals("of") || v.equals("off") || (!v.isEmpty() && ("false".startsWith(v) || "no".startsWith(v))))
      return false;
    throw new SettingException("parameter \"" + key + "\" requires a Boolean value", SQLSTATE_INVALID_VALUE);
  }

  /**
   * The form a value is stored in, null for the reset value. {@code DateStyle} is stored as its field order alone.
   */
  private String normalize(final String key, final String value) {
    if (value == null)
      return null;
    return switch (key) {
      case DATESTYLE -> parseDateOrder(value);
      case "intervalstyle" -> parseIntervalStyle(value);
      case STANDARD_CONFORMING_STRINGS -> parseBoolean(key, value) ? "on" : "off";
      case LANGUAGE -> value.trim().toLowerCase(Locale.ENGLISH);
      case DEFAULT_ISOLATION -> parseIsolation(key, value);
      // shown as PostgreSQL shows a millisecond setting: in the largest unit that holds it exactly (1500 is 1500ms, 60s is 1min)
      case STATEMENT_TIMEOUT, LOCK_TIMEOUT -> durationText(parseDurationMillis(key, value));
      default -> value;
    };
  }

  /**
   * Whether a backslash in a plain {@code '...'} literal is an ordinary character ({@code on}, the default) or starts an
   * escape as in an {@code E'...'} literal ({@code off}): what {@code standard_conforming_strings} answers, and how the
   * literals of this connection's statements are read (issue #10871).
   */
  boolean standardConformingStrings() {
    return !"off".equals(current(STANDARD_CONFORMING_STRINGS));
  }

  /** The {@code search_path} the session asked for, or null when it asked for none, as it is kept. */
  String requestedSearchPath() {
    return current(SEARCH_PATH);
  }

  /**
   * {@code current_schema} of the connection: the first schema of its {@code search_path} that exists, {@code null} when none
   * does, and {@code schema} when the session asked for no path (see {@link SessionSettings#currentSchema}).
   */
  String currentSchema(final String schema) {
    final List<String> schemas = currentSchemas(schema);
    return schemas.isEmpty() ? null : schemas.getFirst();
  }

  /** {@code current_schemas(false)} of the connection: the schemas of its {@code search_path} that exist. */
  List<String> currentSchemas(final String schema) {
    final String path = requestedSearchPath();
    if (path == null)
      return List.of(schema);
    final List<String> names = searchPathNames(path);
    return names == null ? List.of() : SessionSettings.currentSchemas(names, schema, currentSchema);
  }

  /**
   * What {@code SHOW search_path} answers a connection of the {@code postgresql} language, as PostgreSQL does: the names that
   * the session set, each quoted where it has to be, else the default of PostgreSQL.
   */
  private String postgreSqlSearchPath() {
    final String path = requestedSearchPath();
    final List<String> names = path == null ? null : searchPathNames(path);
    if (names == null)
      return path == null ? "\"$user\", public" : path;
    if (names.isEmpty())
      return "\"\"";
    return names.stream().map(PostgresCatalogIndexes::quoteIdentifier).collect(Collectors.joining(", "));
  }

  /** The schema names of a {@code search_path} as it was written, see {@link SearchPath#names}. */
  static List<String> searchPathNames(final String value) {
    return SearchPath.names(value);
  }

  private String current(final String key) {
    if (!localValues.isEmpty() && localValues.containsKey(key)) {
      final String local = localValues.get(key);
      return local != null ? local : resetValues.get(key);
    }
    final String value = sessionValues.get(key);
    return value != null ? value : resetValues.get(key);
  }

  private String currentDateOrder() {
    final String order = current(DATESTYLE);
    return order != null ? order : DEFAULT_DATE_ORDER;
  }

  private void saveForRollback() {
    if (rollbackValues == null)
      rollbackValues = new HashMap<>(sessionValues);
  }

  /**
   * The field order a {@code DateStyle} value selects - the current one when the value names only an output style, as
   * in PostgreSQL. An output style other than {@code ISO} is accepted but not applied, since dates only ever travel as
   * ISO on this server; {@code German} still implies the {@code DMY} order unless the value names one, as in PostgreSQL.
   */
  private String parseDateOrder(final String value) {
    String order = null;
    boolean german = false;
    // The first output style that is not applied: noted once for the whole value, whatever the number of its tokens
    String unsupportedOutput = null;
    for (final String token : DATESTYLE_SEPARATOR.split(value.trim())) {
      final String style = token.toUpperCase(Locale.ENGLISH);
      switch (style) {
      case "ISO" -> {
      }
      case "SQL", "POSTGRES", "GERMAN" -> {
        german |= "GERMAN".equals(style);
        if (unsupportedOutput == null)
          unsupportedOutput = style;
      }
      case "MDY", "US", "NONEURO", "NONEUROPEAN" -> order = "MDY";
      case "DMY", "EURO", "EUROPEAN" -> order = "DMY";
      case "YMD" -> order = "YMD";
      default -> throw new SettingException("invalid value for parameter \"DateStyle\": \"" + value + "\"", "22023"); // invalid_parameter_value
      }
    }
    if (unsupportedOutput != null && LogManager.instance().isLoggable(this, Level.FINE))
      LogManager.instance().log(this, Level.FINE, "DateStyle output '%s' not supported, dates are sent as ISO", unsupportedOutput);
    if (order != null)
      return order;
    return german ? "DMY" : currentDateOrder();
  }

  /**
   * An {@code IntervalStyle} value, lower-cased as PostgreSQL reports it; refused with {@code 22023} unless it is one of
   * the four PostgreSQL knows.
   */
  private static String parseIntervalStyle(final String value) {
    final String style = value.trim().toLowerCase(Locale.ENGLISH);
    return switch (style) {
      case "postgres", "postgres_verbose", "sql_standard", "iso_8601" -> style;
      default -> throw new SettingException("invalid value for parameter \"IntervalStyle\": \"" + value + "\"", "22023");
    };
  }
}

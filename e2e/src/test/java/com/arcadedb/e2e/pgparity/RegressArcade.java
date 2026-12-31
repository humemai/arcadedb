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
package com.arcadedb.e2e.pgparity;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.Record;
import com.arcadedb.event.AfterRecordCreateListener;
import com.arcadedb.event.AfterRecordDeleteListener;
import com.arcadedb.event.AfterRecordUpdateListener;
import com.arcadedb.graph.MutableVertex;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.SearchPath;
import com.arcadedb.query.postgresql.SessionSequences;
import com.arcadedb.query.postgresql.SessionSettings;
import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.corpus.Values;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.schema.VertexType;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * ArcadeDB's {@code postgresql} language on the side under test of the regression harness (fork issue #119), embedded.
 * <p>
 * Only the statements that are judged go through the language. The tables the reference has and this database has not, or has
 * otherwise, are copied from PostgreSQL through the engine's own API, never through the language: a type, its properties and
 * unique indexes, and its records. A copy is checked: its {@code information_schema} and its rows must equal the reference's, or
 * the table is blocked, with the reason, and a statement that uses it is not judged. A table with a constraint the copy does
 * not carry is blocked for writes only.
 * <p>
 * The language keeps its transaction block by thread, so everything runs on one thread, which also bounds the time of a
 * statement. The block follows the one of the reference. The harness changes the schema outside of a transaction: when a table
 * has to be made again while a block is open, the block is rolled back, the table is made, and a new block gets the rows that
 * the reference sees inside its own.
 */
final class RegressArcade implements RegressSubject {
  private static final String LANGUAGE = "postgresql";
  private static final int    MAX_ROWS = 200_000;
  /** The longest the harness waits for its own work on the engine thread. */
  private static final long   HARNESS_SECONDS = 600;

  private final long                timeoutSeconds;
  /** Tables that cannot be held, with the reason. */
  private final Map<String, String> blocked       = new LinkedHashMap<>();
  /** The state of the reference table at the time it was blocked: it is tried again when that changes. */
  private final Map<String, String> blockedState  = new HashMap<>();
  /** For a table that a write is not judged against, the reason. */
  private final Map<String, String> writeLimits   = new HashMap<>();
  /** Tables whose copy lacks something that the reference table has. */
  private static final long       ENGINE_STACK_BYTES = 4L * 1024 * 1024;
  private final Set<String>         lacking       = new HashSet<>();
  /** The definition of the reference table that this database holds. */
  private final Map<String, String> mirrored      = new HashMap<>();
  private final Set<String>         copied        = new HashSet<>();
  /** Tables whose records the open transaction changed. */
  private final Set<String>         inBlock       = new LinkedHashSet<>();
  /** Tables that the harness made again during the block of the reference: a rollback of the language leaves them. */
  private final Set<String>         rebuilt       = new LinkedHashSet<>();
  private final Set<String>         pending       = new LinkedHashSet<>();
  private final Set<String>         touched       = ConcurrentHashMap.newKeySet();
  private       ExecutorService     engine;
  private       ArcadeSide          side;
  private       boolean             everything    = true;

  RegressArcade(final long timeoutSeconds) {
    this.timeoutSeconds = timeoutSeconds;
    open();
  }

  private void open() {
    engine = Executors.newSingleThreadExecutor(task -> {
      // An explicit stack: with too little of it a statement of nesting depth 10000 (jsonb:57) overflowed the stack and was
      // reported as a crash, while the engine itself refuses at depth 1000 with SQLSTATE 54001 (humemai/arcadedb#603).
      final Thread thread = new Thread(null, task, "pgregress-engine", ENGINE_STACK_BYTES);
      thread.setDaemon(true);
      return thread;
    });
    call(() -> {
      side = new ArcadeSide(RegressDatabase.NAME);
      database().getEvents().registerListener((AfterRecordCreateListener) this::note);
      database().getEvents().registerListener((AfterRecordUpdateListener) this::note);
      database().getEvents().registerListener((AfterRecordDeleteListener) this::note);
      return null;
    });
  }

  /** The {@code TimeZone} of the session of the server, {@code null} while the file has not set one. */
  private volatile String timeZone;
  private volatile String searchPath;
  private static final String NO_LOCAL = new String("default");
  private volatile String localSearchPath;
  private volatile String searchPathAtBegin;
  private volatile boolean inSearchPathBlock;

  private Database database() {
    return side.database();
  }

  private void note(final Record record) {
    if (record instanceof Document document && isTable(document.getTypeName()))
      touched.add(document.getTypeName());
  }

  /**
   * Whether the language shows the type as a table: every type but the hidden ones that hold what PostgreSQL keeps elsewhere, the
   * counters of the serial and identity columns (sequences), the definitions of views, the definitions of enum types, and the
   * tables a {@code DROP TABLE} set aside. None of them is a table of the language (the catalog skips them), so none is a
   * difference between the sides (fork issue #553).
   */
  private static boolean isTable(final String typeName) {
    return !Sequences.TYPE_NAME.equals(typeName) && !Views.TYPE_NAME.equals(typeName) && !EnumTypes.TYPE_NAME.equals(typeName)
        && !TablesSetAside.isSetAside(typeName);
  }

  /** Runs work of the harness on the engine thread. */
  private <T> T call(final Callable<T> work) {
    try {
      return engine.submit(work).get(HARNESS_SECONDS, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (final ExecutionException e) {
      throw new IllegalStateException("The harness failed on ArcadeDB: " + e.getCause(), e.getCause());
    } catch (final TimeoutException e) {
      throw new IllegalStateException("The harness got no answer from ArcadeDB", e);
    }
  }

  @Override
  public void connect(final String user) {
    call(() -> {
      if (database().isTransactionActive())
        database().rollback();
      return null;
    });
  }

  @Override
  public Answer execute(final RegressPsql.Send send, final Supplier<String> copyData) {
    final Set<String> before = call(this::typeNames);
    touched.clear();
    final Future<Answer> future = engine.submit(() -> run(send));
    final Answer answer;
    try {
      answer = future.get(timeoutSeconds, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (final ExecutionException e) {
      return Answer.crash(null, String.valueOf(e.getCause()));
    } catch (final TimeoutException e) {
      future.cancel(true);
      restart();
      return Answer.crash(null, "no answer after " + timeoutSeconds + " seconds");
    }
    final Set<String> after = call(this::typeNames);
    for (final String name : before)
      if (!after.contains(name))
        touched.add(name);
    for (final String name : after)
      if (!before.contains(name))
        touched.add(name);
    if (call(() -> database().isTransactionActive()))
      inBlock.addAll(touched);
    return answer;
  }

  /** A statement that does not end keeps its thread and its database: both are left behind, and new ones are filled again. */
  private void restart() {
    engine.shutdownNow();
    blocked.clear();
    blockedState.clear();
    writeLimits.clear();
    lacking.clear();
    mirrored.clear();
    copied.clear();
    inBlock.clear();
    rebuilt.clear();
    pending.clear();
    touched.clear();
    everything = true;
    open();
  }

  @Override
  public void timeZone(final String value) {
    timeZone = value;
  }

  /**
   * The {@code search_path} of this side, kept from the statements that it runs itself, by the rule of the wire
   * ({@link SearchPath}): a {@code SET} or {@code RESET} of it, a {@code SET LOCAL} until the block ends, the value of the block
   * given back by a {@code ROLLBACK}, and {@code DISCARD ALL} or {@code RESET ALL}. Nothing is read from the reference.
   */
  private void followSearchPath(final String sql) {
    final String text = sql.strip().replaceAll(";+$", "").strip().toLowerCase(java.util.Locale.ROOT);
    final SearchPath.Assignment set = SearchPath.parse(sql);
    if (set != null) {
      if (set.local()) {
        if (inSearchPathBlock)
          localSearchPath = set.value() == null ? NO_LOCAL : set.value();
      } else {
        searchPath = set.value();
        localSearchPath = null;
      }
    } else if (SearchPath.resets(sql) || text.equals("discard all") || text.equals("reset all")) {
      searchPath = null;
      localSearchPath = null;
    } else if (text.startsWith("begin") || text.startsWith("start transaction")) {
      if (!inSearchPathBlock) {
        inSearchPathBlock = true;
        searchPathAtBegin = searchPath;
      }
    } else if (text.equals("commit") || text.equals("end") || text.startsWith("commit ") || text.startsWith("end ")) {
      inSearchPathBlock = false;
      localSearchPath = null;
    } else if (text.equals("rollback") || text.equals("abort") || text.startsWith("rollback ") && !text.contains(" to ")
        || text.startsWith("abort ")) {
      // outside a block a ROLLBACK changes nothing
      if (inSearchPathBlock)
        searchPath = searchPathAtBegin;
      inSearchPathBlock = false;
      localSearchPath = null;
      searchPathAtBegin = null;
    }
  }

  /** The text that {@code SHOW search_path} would answer here, which {@code current_schema} reads. */
  private String searchPathShown() {
    final String value = localSearchPath != null ? (localSearchPath == NO_LOCAL ? null : localSearchPath) : searchPath;
    if (value == null)
      return "\"$user\", public";
    final List<String> names = SearchPath.names(value);
    return names == null ? value : String.join(", ", names.stream().map(n -> '"' + n.replace("\"", "\"\"") + '"').toList());
  }

  private Answer run(final RegressPsql.Send send) {
    // as the Postgres wire does before each statement: the time zone of the session is a setting of the thread (fork issue #614)
    try {
      if (timeZone == null)
        SessionTimeZone.clear();
      else
        SessionTimeZone.set(timeZone);
    } catch (final Throwable t) {
      return failure(t);
    }
    followSearchPath(send.sql());
    // current_schema reads the search_path of the session. Only a statement that names it gets a session, because a session answers
    // every other setting as unknown (42704), where the language without a session refuses current_setting and set_config (0A000)
    if (send.sql().toLowerCase(java.util.Locale.ROOT).contains("current_schema")) {
      final String shown = searchPathShown();
      SessionSettings.set(name -> "search_path".equals(name) ? shown : null);
    } else
      SessionSettings.clear();
    final Object[] parameters = send.parameters() == null ? new Object[0] : send.parameters().toArray();
    // The values of \bind travel in a Bind, and one with another number of values than the statement has parameters is refused
    // before anything runs. The wire does that (fork issue #204), and the harness calls the engine without it
    if (send.parameters() != null)
      try {
        // planned first, as the statement is parsed before it is bound: an error of the statement itself comes before the count
        final int required = ((PostgreSQLQueryEngine) ((DatabaseInternal) database()).getQueryEngine(LANGUAGE))
            .describeStatement(send.sql()).parameterTypes().size();
        if (required != parameters.length)
          return Answer.error("08P01", "bind message supplies " + parameters.length
              + " parameters, but prepared statement \"\" requires " + required);
      } catch (final Throwable t) {
        return failure(t);
      }
    try (final ResultSet result = database().command(LANGUAGE, send.sql(), parameters)) {
      if (!(result instanceof PostgreSQLResultSet answer))
        return Answer.crash(null, "the answer is a " + result.getClass().getSimpleName());
      final List<String> keys = PostgreSQLResultSet.uniqueKeys(answer.columns());
      final List<List<Object>> rows = new ArrayList<>();
      while (answer.hasNext()) {
        final Result next = answer.next();
        final List<Object> row = new ArrayList<>(keys.size());
        for (final String key : keys) {
          final Object value = next.getProperty(key);
          row.add(Values.normalize(value));
        }
        rows.add(row);
      }
      if (!answer.returnsRows() || answer.columns().isEmpty() && rows.isEmpty())
        return new Answer(null, null, List.of(), answer.affectedRows(), null, null, false);
      final List<String> names = new ArrayList<>(keys.size());
      final List<String> types = new ArrayList<>(keys.size());
      for (final PostgreSQLResultSet.Column column : answer.columns()) {
        names.add(column.name());
        // Convert the evaluator's enum array marker to the same spelling as other arrays before comparing pg_type names.
        final String type = ValueInput.shownType(column.typeName());
        types.add(type.endsWith("[]") ? "_" + type.substring(0, type.length() - 2) : type);
      }
      // The embedded API returns serialized text for json but plain values for jsonb (#943).
      // Parsing a jsonb string again turns, for example, the string "2" into a number (#1034).
      for (int i = 0; i < types.size(); i++)
        if (types.get(i).equals("json"))
          for (final List<Object> row : rows)
            if (row.get(i) instanceof String text)
              row.set(i, RegressValues.fromServer(types.get(i), text, null));
      for (int i = 0; i < types.size(); i++)
        if (types.get(i).equals("timestamptz"))
          for (final List<Object> row : rows)
            if (row.get(i) instanceof String text)
              row.set(i, RegressValues.instantOfEngine(text));
      return new Answer(names, types, rows, answer.affectedRows(), null, null, false);
    } catch (final Throwable t) {
      return failure(t);
    }
  }

  private static Answer failure(final Throwable t) {
    final String state = PostgreSQLErrors.sqlState(t);
    if (state == null || state.equals("XX000"))
      return Answer.crash(state, t.getClass().getSimpleName() + ": " + t.getMessage());
    return Answer.error(state, t.getMessage());
  }

  private Set<String> typeNames() {
    final Set<String> names = new HashSet<>();
    for (final DocumentType type : database().getSchema().getTypes())
      if (isTable(type.getName()))
        names.add(type.getName());
    return names;
  }

  @Override
  public Set<String> touched() {
    return new LinkedHashSet<>(touched);
  }

  @Override
  public Shape shape(final RegressDatabase.Table table) {
    return call(() -> engineShape(table.key()));
  }

  private Shape engineShape(final String name) {
    if (!database().getSchema().existsType(name))
      return null;
    try {
      return Shape.read(this::query, RelationalCatalog.SCHEMA, name);
    } catch (final RuntimeException e) {
      return new Shape(List.of("information_schema cannot be read: " + e.getMessage()), List.of());
    }
  }

  private List<String[]> query(final String sql) {
    try (final ResultSet result = database().query(LANGUAGE, sql)) {
      final PostgreSQLResultSet answer = (PostgreSQLResultSet) result;
      final List<String> keys = PostgreSQLResultSet.uniqueKeys(answer.columns());
      final List<String[]> rows = new ArrayList<>();
      while (answer.hasNext()) {
        final Result next = answer.next();
        final String[] row = new String[keys.size()];
        for (int i = 0; i < row.length; i++) {
          final Object value = next.getProperty(keys.get(i));
          row[i] = value == null ? null : value.toString();
        }
        rows.add(row);
      }
      return rows;
    }
  }

  @Override
  public List<List<Object>> rows(final RegressDatabase.Table table) {
    return call(() -> engineRows(table));
  }

  private List<List<Object>> engineRows(final RegressDatabase.Table table) {
    if (!database().getSchema().existsType(table.key()))
      return null;
    final Set<String> columns = new HashSet<>();
    for (final RegressDatabase.Column column : table.columns())
      columns.add(column.name());
    final List<List<Object>> rows = new ArrayList<>();
    final Iterator<Record> records = database().iterateType(table.key(), false);
    while (records.hasNext()) {
      final Document document = records.next().asDocument();
      final List<Object> row = new ArrayList<>(columns.size());
      for (final RegressDatabase.Column column : table.columns()) {
        final Object value = padded(document.getType().getPolymorphicPropertyIfExists(column.name()), document.get(column.name()));
        // the engine API holds a timestamptz as the local time of UTC; the reference's side is the instant it names
        row.add(column.type().equals("timestamptz") && value instanceof java.time.LocalDateTime local && !PgInfinity.isInfinite(local)
            ? local.toInstant(java.time.ZoneOffset.UTC).toString() : Values.normalize(value));
      }
      // a property that is no column of the reference is a difference too
      for (final String property : document.getPropertyNames())
        if (!columns.contains(property) && !property.startsWith("@") && document.get(property) != null)
          row.add("also " + property);
      rows.add(row);
    }
    return rows;
  }

  /** The text of a {@code char(n)} with the spaces that the language shows and the record does not keep (fork issue #872). */
  private static Object padded(final Property property, final Object value) {
    final TypeModifier modifier = property == null ? null : TypeModifier.of(property);
    return modifier != null && modifier.blank() && value instanceof String text
        ? text + " ".repeat(Math.max(0, modifier.size() - text.codePointCount(0, text.length()))) : value;
  }

  @Override
  public void sync(final RegressDatabase reference, final Set<String> changed) {
    call(() -> {
      synchronize(reference, changed);
      return null;
    });
  }

  private void synchronize(final RegressDatabase reference, final Set<String> changed) {
    final char wanted = reference.transactionState();
    final Set<String> work = new LinkedHashSet<>(changed);
    work.addAll(touched);
    touched.clear();
    if (wanted == 'E') {
      // the reference can read nothing in a failed block: the tables are looked at when it has ended
      pending.addAll(work);
      fail();
      return;
    }
    work.addAll(pending);
    pending.clear();
    if (everything) {
      work.addAll(reference.tables().keySet());
      everything = false;
    }
    // A refused statement (for example a call on an unsupported temporary sequence) may force us to
    // reopen the block. Restore only this side's outer mode, since the savepoints are gone.
    final boolean readOnly = wanted == 'T' && PostgreSQLQueryEngine.isOuterBlockReadOnly(database());
    if (database().isTransactionActive()
        && (wanted == 'I' || failed() || work.stream().anyMatch(key -> needsSchemaChange(reference, key)))) {
      database().rollback();
      work.addAll(inBlock);
      inBlock.clear();
    }
    if (wanted == 'I') {
      inBlock.clear();
      rebuilt.clear();
    }
    final List<String> data = new ArrayList<>();
    for (final String key : work)
      if (needsSchemaChange(reference, key))
        rebuild(reference, key, wanted == 'T');
      else
        data.add(key);
    if (wanted == 'T')
      openBlock(reference, readOnly);
    for (final String key : data)
      refresh(reference, key, wanted == 'T');
  }

  private static String state(final RegressDatabase.Table table) {
    return table.signature() + " " + table.fingerprint();
  }

  private boolean needsSchemaChange(final RegressDatabase reference, final String key) {
    final RegressDatabase.Table table = reference.tables().get(key);
    if (table == null)
      return blocked.containsKey(key) || mirrored.containsKey(key) || database().getSchema().existsType(key);
    if (blocked.containsKey(key))
      return !state(table).equals(blockedState.get(key));
    return !database().getSchema().existsType(key) || !table.signature().equals(mirrored.get(key));
  }

  private void rebuild(final RegressDatabase reference, final String key, final boolean duringBlock) {
    final RegressDatabase.Table table = reference.tables().get(key);
    final Schema schema = database().getSchema();
    // a table that the language made itself stays when it equals the reference, the defaults of its columns included: they are
    // no part of the shape, and a refused ALTER COLUMN SET DEFAULT leaves the old one here (fork issue #673)
    if (table != null && !blocked.containsKey(key) && !mirrored.containsKey(key) && schema.existsType(key)
        && difference(reference, table) == null && sameDefaults(reference, table)) {
      mirrored.put(key, table.signature());
      // what decides a write counts for every table, not only for a copy (fork issue #182)
      if (!table.writeLimits().isEmpty())
        writeLimits.put(key, "a write is not judged: the table has " + String.join(", ", table.writeLimits()));
      return;
    }
    blocked.remove(key);
    blockedState.remove(key);
    writeLimits.remove(key);
    lacking.remove(key);
    mirrored.remove(key);
    copied.remove(key);
    try {
      if (schema.existsType(key))
        schema.dropType(key);
      if (duringBlock)
        rebuilt.add(key);
      if (table == null)
        return;
      copy(reference, table);
      final String difference = difference(reference, table);
      if (difference != null)
        throw new RegressValues.Unsupported(difference);
      mirrored.put(key, table.signature());
      copied.add(key);
      if (!table.writeLimits().isEmpty()) {
        writeLimits.put(key, "the copy does not carry " + String.join(", ", table.writeLimits()));
        lacking.add(key);
      }
    } catch (final RuntimeException e) {
      block(table, key, e);
      drop(key);
    }
  }

  /** Removes a type that must not stay; one that cannot be removed stays, and its table is blocked all the same. */
  private void drop(final String key) {
    try {
      if (database().getSchema().existsType(key))
        database().getSchema().dropType(key);
    } catch (final RuntimeException e) {
      blocked.putIfAbsent(key, "its type cannot be removed: " + e.getMessage());
    }
  }

  private void block(final RegressDatabase.Table table, final String key, final RuntimeException e) {
    blocked.put(key, e instanceof RegressValues.Unsupported ? e.getMessage()
        : e.getClass().getSimpleName() + ": " + e.getMessage());
    if (table != null)
      blockedState.put(key, state(table));
  }

  private void copy(final RegressDatabase reference, final RegressDatabase.Table table) {
    if (!table.key().equals(table.name()))
      throw new RegressValues.Unsupported("only tables of public and temporary tables are copied");
    if (table.nested())
      throw new RegressValues.Unsupported("inheritance, partitions and typed tables (CREATE TABLE ... OF, which the language refuses) are not copied");
    if (table.rowCount() < 0)
      throw new RegressValues.Unsupported("its rows cannot be read");
    if (table.rowCount() > MAX_ROWS)
      throw new RegressValues.Unsupported("it has more than " + MAX_ROWS + " rows");
    final List<RegressValues.Holder> holders = new ArrayList<>();
    for (final RegressDatabase.Column column : table.columns()) {
      final RegressValues.Holder holder = RegressValues.holder(column.type());
      if (holder == null)
        throw new RegressValues.Unsupported("column " + column.name() + " of type " + column.formatted() + " cannot be held");
      if (column.type().equals("bpchar"))
        RegressValues.length(column); // refuses a bpchar without a length before the type is made
      holders.add(holder);
    }
    final List<Object[]> values = values(table, reference.textRows(table));

    final VertexType type = database().getSchema().createVertexType(table.name());
    for (int i = 0; i < holders.size(); i++) {
      final RegressDatabase.Column column = table.columns().get(i);
      final RegressValues.Holder holder = holders.get(i);
      final Property property = holder.ofType() == null ? type.createProperty(column.name(), holder.type())
          : type.createProperty(column.name(), holder.type(), holder.ofType());
      if (column.notNull()) {
        property.setNotNull(true);
        property.setMandatory(true);
      }
      if (column.type().equals("bpchar"))
        property.setCustomValue(TypeModifier.CUSTOM_KEY, TypeModifier.blankPadded(RegressValues.length(column)).declaration());
    }
    final List<List<String>> keys = new ArrayList<>(table.uniqueKeys());
    if (!table.primaryKey().isEmpty())
      keys.add(table.primaryKey());
    for (final List<String> key : keys)
      database().getSchema().createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, table.name(), key.toArray(new String[0]));
    type.setCustomValue(TableDefinition.CUSTOM_KEY, definition(table).toJson());
    // the comments too: a table is copied again after a statement that is not judged, and would lose those that both sides took
    reference.comments(table).forEach((column, comment) -> {
      if (column.isEmpty())
        Comments.setTable(type, comment);
      else
        Comments.setColumn(type.getProperty(column), comment);
    });
    database().transaction(() -> insert(table, values));
  }

  /**
   * What a table made by {@code CREATE TABLE} of the language keeps beside its schema (fork issue #118), so that a copy is shown
   * as such a table: the columns in their order, the text columns, and the keys. No default: a table that has one is copied
   * without it and blocked for writes.
   */
  private static TableDefinition definition(final RegressDatabase.Table table) {
    final List<String> columns = new ArrayList<>();
    final Set<String> text = new LinkedHashSet<>();
    for (final RegressDatabase.Column column : table.columns()) {
      columns.add(column.name());
      if (column.type().equals("text"))
        text.add(column.name());
    }
    final Table.Key primaryKey = table.primaryKey().isEmpty() ? null : new Table.Key(table.name() + "_pkey", table.primaryKey());
    final List<Table.Key> uniqueKeys = new ArrayList<>();
    for (final List<String> key : table.uniqueKeys())
      uniqueKeys.add(new Table.Key(table.name() + "_" + String.join("_", key) + "_key", key));
    return new TableDefinition(columns, text, primaryKey, uniqueKeys, Map.of(), Map.of());
  }

  private static List<Object[]> values(final RegressDatabase.Table table, final List<String[]> textRows) {
    final List<Object[]> values = new ArrayList<>();
    for (final String[] text : textRows) {
      final Object[] row = new Object[text.length];
      for (int i = 0; i < text.length; i++)
        row[i] = RegressValues.toEngine(table.columns().get(i).type(), text[i]);
      values.add(row);
    }
    return values;
  }

  private void insert(final RegressDatabase.Table table, final List<Object[]> rows) {
    // a table of the language can have defaults: a NULL of the reference is written, or the engine would fill the default in
    final Set<String> defaults = database().getSchema().getType(table.name()).getPolymorphicPropertiesWithDefaultDefined();
    for (final Object[] row : rows) {
      final MutableVertex vertex = database().newVertex(table.name());
      for (int i = 0; i < row.length; i++)
        if (row[i] != null || defaults.contains(table.columns().get(i).name()))
          vertex.set(table.columns().get(i).name(), row[i]);
      vertex.save();
    }
  }

  /** Whether the columns of the table of this database have the defaults that the reference's have, in the text of information_schema. */
  private boolean sameDefaults(final RegressDatabase reference, final RegressDatabase.Table table) {
    try {
      // the default of a serial column is the call of its sequence, which the two sides do not write alike
      final Map<String, String> expected = reference.defaults(table);
      final Map<String, String> actual = RegressSubject.Shape.defaults(this::query, RelationalCatalog.SCHEMA, table.key());
      expected.values().removeIf(text -> text.startsWith("nextval("));
      actual.values().removeIf(text -> text.startsWith("nextval("));
      return expected.equals(actual);
    } catch (final RuntimeException e) {
      return false;
    }
  }

  /** @return how the table of this database differs from the reference's, {@code null} when it does not */
  private String difference(final RegressDatabase reference, final RegressDatabase.Table table) {
    final Shape expected = reference.shape(table);
    final Shape actual = engineShape(table.key());
    if (!expected.equals(actual))
      return "its information_schema differs: PostgreSQL " + expected + ", ArcadeDB " + actual;
    return RegressJudge.rows(reference.rows(table), engineRows(table));
  }

  /** Replaces the records of a table whose definition is the same when they differ. */
  private void refresh(final RegressDatabase reference, final String key, final boolean duringBlock) {
    final RegressDatabase.Table table = reference.tables().get(key);
    if (table == null || blocked.containsKey(key))
      return;
    try {
      // the harness writes rows that a blocked insert gave the reference, and the insert advanced its counters (fork issue #561)
      setCounters(reference, table);
      // one read for the comparison and for the rows to write: PostgreSQL fixes no order between two reads
      final List<String[]> read = reference.textRows(table);
      final List<List<Object>> wanted = RegressDatabase.rows(table, read);
      final List<List<Object>> held = engineRows(table);
      if (RegressJudge.rows(wanted, held) == null)
        return;
      final List<Object[]> values = values(table, read);
      // rows that the reference only added are added here too. Writing all of them again would change the order of a scan, which a
      // LIMIT without ORDER BY shows
      if (held != null && RegressJudge.startsWith(wanted, held))
        database().transaction(() -> insert(table, values.subList(held.size(), values.size())));
      else
        database().transaction(() -> {
          final List<Record> old = new ArrayList<>();
          database().iterateType(table.name(), false).forEachRemaining(record -> old.add((Record) record));
          old.forEach(record -> record.asDocument().delete());
          insert(table, values);
        });
      copied.add(key);
      if (duringBlock)
        inBlock.add(key);
      final String difference = RegressJudge.rows(reference.rows(table), engineRows(table));
      if (difference != null)
        throw new RegressValues.Unsupported(difference);
      touched.clear();
    } catch (final RuntimeException e) {
      block(table, key, e);
    }
  }

  /**
   * Sets each counter of a serial or identity column of the language to where the sequence of the reference stands: the last
   * value it gave, or the one it starts at while it has given none.
   */
  private void setCounters(final RegressDatabase reference, final RegressDatabase.Table table) {
    // a sequence of its own that a default of the table reads stands where the blocked insert left it on the reference. The
    // session values follow only for a sequence whose counter moved, and in the order of the names: an approximation of the
    // session of the reference, which holds no call order (a cycle that returns to its value is not seen)
    for (final String[] value : reference.sequenceValues()) {
      final Sequences.Named named = Sequences.named(database(), value[0]);
      final long last = Long.parseLong(value[1]);
      if (named != null && (!named.called() || named.last() != last))
      {
        Sequences.setValue(database(), named.key(), named.name(), last, true);
        // the blocked insert called nextval in the session of the reference, and currval and lastval answer what it gave
        SessionSequences.given(named.key(), last);
      }
    }
    final DocumentType type = database().getSchema().getType(table.name());
    for (final String[] counter : reference.counters(table)) {
      final Property property = type.getPropertyIfExists(counter[0]);
      final String key = property == null ? null : Sequences.keyOf(property.getDefaultValueDefinition());
      if (key != null) {
        final boolean called = counter[2] != null;
        Sequences.setValue(database(), key, table.name() + "_" + counter[0] + "_seq",
            Long.parseLong(called ? counter[2] : counter[1]), called);
      }
    }
  }

  private void command(final String sql) {
    try (final ResultSet result = database().command(LANGUAGE, sql)) {
      // a statement about the session: nothing to read
    }
  }

  private boolean failed() {
    if (!database().isTransactionActive())
      return false;
    try (final ResultSet result = database().query(LANGUAGE, "SELECT 1")) {
      return false;
    } catch (final RuntimeException e) {
      return "25P02".equals(PostgreSQLErrors.sqlState(e));
    }
  }

  /** An open block of the language that has not failed. */
  private void openBlock(final RegressDatabase reference, final boolean readOnly) {
    if (database().isTransactionActive()) {
      if (!failed())
        return;
      database().rollback();
    }
    // The failed statement itself may have switched the reference back to READ WRITE.
    command(readOnly && reference.transactionReadOnly() ? "BEGIN READ ONLY" : "BEGIN");
  }

  /** A failed block of the language, as the reference has one. */
  private void fail() {
    if (!database().isTransactionActive())
      command("BEGIN");
    if (!failed())
      try {
        command("SELECT 1/0");
      } catch (final RuntimeException expected) {
        // the error is what fails the block
      }
  }

  @Override
  public void forget(final Set<String> tables) {
    call(() -> {
      mirrored.keySet().removeAll(tables);
      pending.addAll(tables);
      return null;
    });
  }

  @Override
  public String blocked(final String table, final boolean write) {
    final String reason = blocked.get(table);
    if (reason != null)
      return reason;
    return write ? writeLimits.get(table) : null;
  }

  @Override
  public String blocked(final RegressDatabase.OtherRelation relation) {
    // a sequence that CREATE SEQUENCE made on this side too is held (fork issue #643); one it refused is not
    if ("a sequence".equals(relation.kind()) && "public".equals(relation.schema())
        && Sequences.named(database(), relation.name()) != null)
      return null;
    return "the other side cannot hold " + relation.kind();
  }

  @Override
  public boolean holds(final RegressDatabase.OtherRelation relation) {
    return call(() -> "a sequence".equals(relation.kind()) && "public".equals(relation.schema())
        && Sequences.named(database(), relation.name()) != null);
  }

  @Override
  public String misplaced(final RegressDatabase.Table table) {
    return "the search path puts it outside of public, and only tables of public and temporary tables are held";
  }

  @Override
  public Set<String> differing(final RegressDatabase reference) {
    final Set<String> names = new HashSet<>(reference.schemas());
    for (final RegressDatabase.OtherRelation relation : reference.others().values())
      names.add(relation.name());
    for (final RegressDatabase.Table table : reference.tables().values())
      if (blocked.containsKey(table.key()) || lacking.contains(table.key()) || table.schema().startsWith("pg_temp"))
        names.add(table.name());
    return names;
  }

  @Override
  public boolean copied(final String table) {
    return copied.contains(table);
  }

  @Override
  public Set<String> rebuiltByHarness() {
    return rebuilt;
  }

  @Override
  public void close() {
    try {
      call(() -> {
        if (database().isTransactionActive())
          database().rollback();
        try {
          side.close();
        } catch (final IOException e) {
          System.out.println("pgregress: the temporary database was not removed: " + e);
        }
        return null;
      });
    } finally {
      engine.shutdownNow();
    }
  }
}

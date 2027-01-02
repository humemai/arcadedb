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
package com.arcadedb.query.postgresql.catalog;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.exception.DatabaseIsReadOnlyException;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.graph.Edge;
import com.arcadedb.engine.Bucket;
import com.arcadedb.engine.ComponentFile;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.TableSource;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.LocalDocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TimeSeriesType;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.security.SecurityHelper;
import com.arcadedb.serializer.BinaryTypes;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.utility.IntHashSet;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * The properties that a type does not declare and that its records have, as the columns of its table (fork issue #1096). Nothing is
 * tracked when a record is written: the records of a type are read once, when the language first needs its columns, and again only
 * by {@code ANALYZE}. What was read is the custom value {@value #CUSTOM_KEY} of the type, so it survives a restart and reaches
 * every replica as any schema change does. A type that has no record is not listed, and so is read again the next time.
 * <p>
 * The value is JSON: {@code columns}, each name with the kinds of value under it, one bit {@code 1L << binary type} each, and
 * {@code recordId}, true when a view reads the table and {@code id} has to stay the record id. An edge type has {@code from} and
 * {@code to} too, read from the same records (fork issue #1098): the ids of the buckets of the vertices its edges start and end
 * at, {@code -1} for a vertex of a linked database. Ids and no names: {@code sql} shows the custom values of a type to whoever
 * reads it, and a renamed type keeps its buckets.
 */
public final class UndeclaredColumns {
  private static final String CUSTOM_KEY = "postgresql_undeclared";
  private static final String COLUMNS    = "columns";
  private static final String RECORD_ID  = "recordId";
  private static final String FROM       = "from";
  private static final String TO         = "to";

  private static final long TEXTS     = kinds(BinaryTypes.TYPE_STRING, BinaryTypes.TYPE_COMPRESSED_STRING);
  private static final long INT2S     = kinds(BinaryTypes.TYPE_BYTE, BinaryTypes.TYPE_SHORT);
  private static final long INT4S     = INT2S | kinds(BinaryTypes.TYPE_INT);
  private static final long INT8S     = INT4S | kinds(BinaryTypes.TYPE_LONG);
  private static final long DATETIMES = kinds(BinaryTypes.TYPE_DATETIME, BinaryTypes.TYPE_DATETIME_MICROS,
      BinaryTypes.TYPE_DATETIME_NANOS, BinaryTypes.TYPE_DATETIME_SECOND, BinaryTypes.TYPE_LOCAL_DATETIME);
  private static final long LINKS     = kinds(BinaryTypes.TYPE_RID, BinaryTypes.TYPE_COMPRESSED_RID);

  private UndeclaredColumns() {
  }

  /**
   * Refuses a change of the table that needs the property of the column to be declared.
   *
   * @throws PostgreSQLEvaluationException ({@code 0A000}) for a column of a property that the type does not declare
   */
  public static void requireDeclared(final Table table, final Column column) {
    if (column != null && column.undeclaredKinds() != 0)
      throw PostgreSQLEvaluationException.unsupported("The column \"" + column.name() + "\" of table \"" + table.name()
          + "\" is a property that its type does not declare, so it takes no change, constraint or index. Hint: Declare it first,"
          + " in ArcadeDB sql: CREATE PROPERTY `" + table.name() + "`.`" + column.property() + "` <type>");
  }

  /**
   * Reads the records of the tables again: {@code ANALYZE}. Every type whose columns one of the tables shows or inherits is read,
   * its supertypes and its subtypes. A list that the user may not refresh ({@link #mayAnalyze}) stays as it is.
   */
  public static void analyze(final Database database, final List<Table> tables) {
    final Map<String, DocumentType> types = new LinkedHashMap<>();
    for (final Table table : tables)
      if (mayAnalyze(database, table.documentType()))
        for (final DocumentType type : family(table.documentType()))
          if (mayAnalyze(database, type))
            types.put(type.getName(), type);
    read((DatabaseInternal) database, new ArrayList<>(types.values()), true);
  }

  /**
   * Whether the user may refresh the list of the type, which every user of the database is shown: one who may read its records,
   * or change the schema.
   */
  public static boolean mayAnalyze(final Database database, final DocumentType type) {
    final SecurityDatabaseUser user = SecurityHelper.currentUser(database);
    return user == null || user.requestAccessOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA)
        || SecurityHelper.canReadTable((DatabaseInternal) database, type, false);
  }

  /**
   * What the catalog could not take from the schema.
   *
   * @param uncommitted the lists that may hold what an open transaction wrote, which are for this catalog only
   * @param empty       the types that have no record, whose catalog stands only while that is so
   * @param failed      whether a type could not be read
   */
  record Read(Map<DocumentType, JSONObject> uncommitted, List<DocumentType> empty, boolean failed) {
    /** Whether the catalog that is built with this one is to be kept. */
    boolean stands() {
      return uncommitted.isEmpty() && !failed;
    }
  }

  /** Reads the records of the types that have no list yet. */
  static Read readUnlisted(final Database database, final List<DocumentType> types) {
    final List<DocumentType> unlisted = new ArrayList<>();
    for (final DocumentType type : types)
      if (listed(type) && (!list(type).has(COLUMNS) || type instanceof EdgeType && !list(type).has(FROM)))
        unlisted.add(type);
    return read((DatabaseInternal) database, unlisted, false);
  }

  /** Whether a type that had no record still has none. */
  static boolean stillEmpty(final Database database, final List<DocumentType> types) {
    return types.isEmpty() || asEngine((DatabaseInternal) database, () -> {
      for (final DocumentType type : types)
        for (final Bucket bucket : type.getBuckets(false))
          if (bucket.count() != 0)
            return false;
      return true;
    });
  }

  /** Whether the properties that the records of the type have and it does not declare are columns. */
  private static boolean listed(final DocumentType type) {
    return type instanceof LocalDocumentType && !(type instanceof TimeSeriesType) && TableDefinition.of(type) == null;
  }

  private static Read read(final DatabaseInternal database, final List<DocumentType> types, final boolean again) {
    if (types.isEmpty())
      return new Read(Map.of(), List.of(), false);
    final SecurityDatabaseUser caller = SecurityHelper.currentUser((Database) database);
    return asEngine(database, () -> {
      final List<Views> views = Views.all(database);
      // asked of every type before the first list is saved
      final Map<DocumentType, Boolean> recordIds = new HashMap<>();
      for (final DocumentType type : types)
        if (listed(type))
          recordIds.put(type, staysRecordId(views, type));

      final StatementGuard guard = StatementGuard.current();
      final Map<DocumentType, JSONObject> uncommitted = new HashMap<>();
      final List<DocumentType> empty = new ArrayList<>();
      boolean failed = false;
      for (final DocumentType type : types) {
        if (!listed(type))
          continue;
        final boolean committed;
        final JSONObject list = new JSONObject();
        try {
          guard.check();
          committed = !hasPendingChanges(database, type);
          final Map<String, Long> columns = new LinkedHashMap<>();
          final Set<Integer> from = new LinkedHashSet<>();
          final Set<Integer> to = new LinkedHashSet<>();
          final JSONObject before = list(type);
          // what a transaction of this thread deleted is not seen here, and a rollback brings it back: ANALYZE then drops no name
          if (again && !committed) {
            forEachColumn(before, (name, kinds) -> columns.merge(name, kinds, (a, b) -> a | b));
            addBuckets(before, FROM, from);
            addBuckets(before, TO, to);
          }
          final boolean records = readAsCaller(database, caller, (LocalDocumentType) type, columns, from, to);
          keepViewedId(views, type, before, columns);

          if (recordIds.get(type))
            list.put(RECORD_ID, true);
          if (records || !columns.isEmpty()) {
            final JSONObject names = new JSONObject();
            columns.forEach(names::put);
            list.put(COLUMNS, names);
            if (type instanceof EdgeType) {
              list.put(FROM, new JSONArray(from));
              list.put(TO, new JSONArray(to));
            }
          } else
            empty.add(type);
        } catch (final RuntimeException e) {
          // a statement whose time is over or that is cancelled ends here
          guard.check();
          if (again)
            throw e;
          // dropped meanwhile, or not readable now: the next catalog tries again
          LogManager.instance().log(UndeclaredColumns.class, Level.WARNING, "The columns of type '%s' cannot be read", e,
              type.getName());
          failed = true;
          continue;
        }
        // what an open transaction wrote is kept only when ANALYZE asks for it
        if (committed || again)
          save(database, (LocalDocumentType) type, list.length() == 0 ? null : list.toString());
        else
          uncommitted.put(type, list);
      }
      return new Read(uncommitted, empty, failed);
    });
  }

  /**
   * {@link #readRecords} of a type that the caller may read is a read of theirs: their read triggers and record listeners run as
   * for any other. The list is for every user, so the records of any other type are read too, but no read event fires for them.
   */
  private static boolean readAsCaller(final DatabaseInternal database, final SecurityDatabaseUser caller,
      final LocalDocumentType type, final Map<String, Long> columns, final Set<Integer> from, final Set<Integer> to) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final SecurityDatabaseUser engine = context.getCurrentUser();
    final boolean silent = context.isFiringReadEvents();
    context.setCurrentUser(caller);
    try {
      if (!SecurityHelper.canReadTable(database, type, false)) {
        context.setCurrentUser(null);
        context.setFiringReadEvents(true);
      }
      return readRecords(database, type, columns, from, to);
    } finally {
      context.setCurrentUser(engine);
      context.setFiringReadEvents(silent);
    }
  }

  /**
   * Adds the names that the records of the type hold and it does not declare, and for edges the types of their ends; true when it
   * has a record.
   */
  private static boolean readRecords(final DatabaseInternal database, final LocalDocumentType type,
      final Map<String, Long> columns, final Set<Integer> from, final Set<Integer> to) {
    final StatementGuard guard = StatementGuard.current();
    boolean records = false;
    for (final Iterator<Record> iterator = database.iterateType(type.getName(), false); iterator.hasNext(); ) {
      guard.tick();
      final Document record = iterator.next().asDocument(true);
      records = true;
      if (record instanceof Edge edge) {
        from.add(bucketAt(edge.getOut()));
        to.add(bucketAt(edge.getIn()));
      }
      for (final Map.Entry<String, Object> property : record.toMap(false).entrySet())
        if (type.getPolymorphicPropertyIfExists(property.getKey()) == null) {
          final byte kind = BinaryTypes.getTypeFromValueOrUnknown(property.getValue(), null);
          if (kind != -1)
            columns.merge(property.getKey(), bit(kind), (x, y) -> x | y);
        }
    }
    return records;
  }

  /** The id of the bucket of the record at an end, {@code -1} for a record of a linked database. */
  private static int bucketAt(final RID end) {
    return TableSource.isLocal(end) ? end.getBucketId() : -1;
  }

  private static void addBuckets(final JSONObject list, final String end, final Set<Integer> buckets) {
    final JSONArray saved = list.getJSONArray(end, null);
    if (saved != null)
      for (int i = 0; i < saved.length(); i++)
        buckets.add(saved.getInt(i));
  }

  /**
   * The one type at an end of the edges of a table.
   *
   * @param table  the name of that type
   * @param onlyIn the subtypes whose edges alone say so, {@code null} when the type of the table has edges itself
   */
  record Connected(String table, Set<String> onlyIn) {
  }

  /**
   * The type that every edge in the table of an edge type starts at ({@code source}) or ends at: the edges of the type and of its
   * subtypes, which are its rows. {@code null} when they are of several types, of a linked database, unknown, or there are none.
   */
  static Connected endOf(final Schema schema, final DocumentType type, final boolean source, final Read read) {
    final List<DocumentType> rows = new ArrayList<>(List.of(type));
    rows.addAll(descendants(type));
    final Set<String> names = new HashSet<>();
    final Set<String> holders = new HashSet<>();
    for (final DocumentType each : rows) {
      // a table of CREATE TABLE below this one has no list
      if (!listed(each))
        return null;
      final Set<Integer> buckets = new HashSet<>();
      addBuckets(read.uncommitted().containsKey(each) ? read.uncommitted().get(each) : list(each), source ? FROM : TO, buckets);
      if (!buckets.isEmpty())
        holders.add(each.getName());
      for (final int bucket : buckets) {
        // empty for a bucket of no type of this database, which leaves the end without a table
        final DocumentType at = bucket < 0 ? null : schema.getTypeByBucketId(bucket);
        names.add(at == null ? "" : at.getName());
      }
    }
    if (names.size() != 1)
      return null;
    return new Connected(names.iterator().next(), holders.contains(type.getName()) ? null : holders);
  }

  /**
   * A property {@code id} that a view may read stays a column, of NULL, when no record has it any more: the view does not start to
   * answer the record id.
   */
  private static void keepViewedId(final List<Views> views, final DocumentType type, final JSONObject before,
      final Map<String, Long> columns) {
    if (family(type).stream().anyMatch(each -> views.stream().anyMatch(view -> view.depends().contains(each.getName()))))
      forEachColumn(before, (name, kinds) -> {
        if (Column.ID.equals(name.toLowerCase(Locale.ROOT)))
          columns.putIfAbsent(name, kinds);
      });
  }

  /**
   * A view that reads a table keeps the meaning of {@code id}: where no record had a property {@code id}, it was the record id, and
   * stays so.
   */
  private static boolean staysRecordId(final List<Views> views, final DocumentType type) {
    if (list(type).getBoolean(RECORD_ID, false))
      return true;
    if (views.stream().noneMatch(view -> view.depends().contains(type.getName())))
      return false;
    final boolean[] hadId = new boolean[1];
    for (final DocumentType each : family(type))
      forEachColumn(list(each), (name, kinds) -> hadId[0] |= Column.ID.equals(name.toLowerCase(Locale.ROOT)));
    return !hadId[0];
  }

  /**
   * Saves the list in the schema. Where that cannot be done, as in a read-only database, on a replica, or under a lock, the list is
   * used from memory until the one of the schema changes.
   */
  private static void save(final DatabaseInternal database, final LocalDocumentType type, final String list) {
    final Object saved = type.getCustomValue(CUSTOM_KEY);
    type.setUnsavedColumns(null, null);
    if (list == null ? saved == null : list.equals(saved))
      return;
    if (database.getMode() == ComponentFile.MODE.READ_WRITE && database.getEmbedded() instanceof LocalDatabase local
        && local.isSchemaChangeAllowedHere())
      try {
        type.setCustomValue(CUSTOM_KEY, list);
        return;
      } catch (final DatabaseIsReadOnlyException | SecurityException e) {
        notSaved(type, e);
      } catch (final SchemaException | NeedRetryException e) {
        // a refusal, as of a replica or of a schema that has no room, leaves the value: one after the change is a failure
        if (!Objects.equals(type.getCustomValue(CUSTOM_KEY), saved))
          throw e;
        notSaved(type, e);
      }
    type.setUnsavedColumns(saved, list == null ? "{}" : list);
  }

  private static void notSaved(final DocumentType type, final RuntimeException refusal) {
    LogManager.instance().log(UndeclaredColumns.class, Level.FINE, "The columns of type '%s' are not saved", refusal,
        type.getName());
  }

  /** What was read of the records of the type, an empty object when nothing was. */
  private static JSONObject list(final DocumentType type) {
    if (!(type instanceof LocalDocumentType local))
      return new JSONObject();
    final Object value = local.currentColumns(local.getCustomValue(CUSTOM_KEY));
    if (value != null)
      try {
        return new JSONObject(value.toString());
      } catch (final RuntimeException e) {
        // changed by hand: the records are read again
        LogManager.instance().log(UndeclaredColumns.class, Level.WARNING, "The custom value %s of type '%s' is ignored", e,
            CUSTOM_KEY, type.getName());
      }
    return new JSONObject();
  }

  private static void forEachColumn(final JSONObject list, final ObjLongConsumer<String> column) {
    final JSONObject columns = list.getJSONObject(COLUMNS, null);
    if (columns != null)
      for (final String name : columns.keySet())
        column.accept(name, columns.getLong(name));
  }

  /** The columns of a table are the same for every user, whatever the one who asks may read or change. */
  private static <T> T asEngine(final DatabaseInternal database, final Supplier<T> work) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final SecurityDatabaseUser user = context.getCurrentUser();
    context.setCurrentUser(null);
    try {
      return work.get();
    } finally {
      context.setCurrentUser(user);
    }
  }

  private static boolean hasPendingChanges(final DatabaseInternal database, final DocumentType type) {
    final IntHashSet files = new IntHashSet();
    for (final Bucket bucket : type.getBuckets(false))
      files.add(bucket.getFileId());
    for (final TransactionContext transaction : DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).transactions)
      if (transaction.hasChangesInFiles(files))
        return true;
    return false;
  }

  /** The type, its supertypes, the farthest first, and its subtypes. */
  private static List<DocumentType> family(final DocumentType type) {
    // every ancestor first, then the farthest ones in front: a list that grows at its front cannot be walked
    final List<DocumentType> above = new ArrayList<>(List.of(type));
    for (int i = 0; i < above.size(); i++)
      for (final DocumentType superType : above.get(i).getSuperTypes())
        if (!above.contains(superType))
          above.add(superType);
    final List<DocumentType> family = new ArrayList<>(above.reversed());
    family.addAll(descendants(type));
    return family;
  }

  /** The subtypes of the type, at every depth. */
  private static List<DocumentType> descendants(final DocumentType type) {
    final List<DocumentType> below = new ArrayList<>(List.of(type));
    for (int i = 0; i < below.size(); i++)
      for (final DocumentType subType : below.get(i).getSubTypes())
        if (!below.contains(subType))
          below.add(subType);
    return below.subList(1, below.size());
  }

  /**
   * An undeclared property of a table.
   *
   * @param kinds  the kinds of value under it
   * @param onlyIn the supertypes and subtypes whose records alone have it, for a user who may read none of them not to be told
   *               of it; {@code null} when the type of the table has it
   */
  record Inferred(long kinds, Set<String> onlyIn) {
  }

  /**
   * The undeclared properties of the table of a type, with their kinds: those of its records and of those of its subtypes, which are
   * its rows, and of its supertypes, whose columns it inherits. Those of the supertypes come first.
   */
  static Map<String, Inferred> of(final DocumentType type, final Map<String, ?> declared, final Read read) {
    if (!listed(type))
      return Map.of();
    final List<DocumentType> below = descendants(type);
    final Map<String, Long> kindsOf = new LinkedHashMap<>();
    final Map<String, Set<String>> othersOf = new HashMap<>();
    final Set<String> own = new HashSet<>();
    for (final DocumentType each : family(type))
      forEachColumn(read.uncommitted().containsKey(each) ? read.uncommitted().get(each) : list(each), (name, kinds) -> {
        if (!declared.containsKey(name) && !name.startsWith("@")) {
          kindsOf.merge(name, kinds, (a, b) -> a | b);
          if (each == type)
            own.add(name);
          else
            othersOf.computeIfAbsent(name, key -> new HashSet<>()).add(each.getName());
        }
      });
    final Map<String, Inferred> columns = new LinkedHashMap<>();
    kindsOf.forEach((name, kinds) -> {
      long all = kinds;
      // the rows of a subtype that declares the property hold values of its type, which its list does not say
      for (final DocumentType subType : below) {
        final Property property = subType.getPolymorphicPropertyIfExists(name);
        if (property != null)
          all |= bit(property.getType().getBinaryType());
      }
      columns.put(name, new Inferred(all, own.contains(name) ? null : othersOf.get(name)));
    });
    return columns;
  }

  /** Whether {@code id} stays the record id of the table of the type, whatever its records hold. */
  static boolean keepsRecordId(final Database database, final DocumentType type, final Read read) {
    if (!listed(type))
      return false;
    final JSONObject list = read.uncommitted().containsKey(type) ? read.uncommitted().get(type) : list(type);
    return list.getBoolean(RECORD_ID, false)
        // a type that has no record is not listed
        || !list.has(COLUMNS) && staysRecordId(Views.all(database), type);
  }

  /**
   * The type of the column of a property with these kinds of value. Integers of several widths are the widest; every other mix is
   * {@code jsonb}, which shows each value as what it is. A kind that PostgreSQL has no type for is {@code text}.
   */
  static ColumnType typeOf(final long mask) {
    // a NULL says nothing of the type
    final long kinds = mask & ~1L;
    if (kinds == 0 || only(kinds, TEXTS))
      return ColumnType.TEXT;
    if (only(kinds, INT2S))
      return ColumnType.INT2;
    if (only(kinds, INT4S))
      return ColumnType.INT4;
    if (only(kinds, INT8S))
      return ColumnType.INT8;
    if (only(kinds, DATETIMES))
      return ColumnType.TIMESTAMP;
    if (only(kinds, LINKS))
      return ColumnType.TEXT;
    if (Long.bitCount(kinds) != 1)
      return ColumnType.JSONB;
    return switch ((byte) Long.numberOfTrailingZeros(kinds)) {
      case BinaryTypes.TYPE_BOOLEAN -> ColumnType.BOOL;
      case BinaryTypes.TYPE_FLOAT -> ColumnType.FLOAT4;
      case BinaryTypes.TYPE_DOUBLE -> ColumnType.FLOAT8;
      case BinaryTypes.TYPE_DECIMAL -> ColumnType.NUMERIC;
      case BinaryTypes.TYPE_DATE -> ColumnType.DATE;
      case BinaryTypes.TYPE_ZONED_DATETIME -> ColumnType.TIMESTAMPTZ;
      case BinaryTypes.TYPE_LOCAL_TIME -> ColumnType.TIME;
      case BinaryTypes.TYPE_BINARY -> ColumnType.BYTEA;
      case BinaryTypes.TYPE_UUID -> ColumnType.UUID;
      case BinaryTypes.TYPE_OFFSET_TIME, BinaryTypes.TYPE_DURATION, BinaryTypes.TYPE_COMPRESSED_GEOMETRY -> ColumnType.TEXT;
      default -> ColumnType.JSONB;
    };
  }

  /**
   * The type that a column shows for a value of a record that no property declares, {@code null} for a link, a duration, a
   * geometry, a time with a zone, and a value of no kind of the engine, which this language reads and does not write.
   */
  public static ColumnType typeOfValue(final Object value) {
    final byte kind = BinaryTypes.getTypeFromValueOrUnknown(value, null);
    if (kind == -1 || (bit(kind) & (LINKS | kinds(BinaryTypes.TYPE_OFFSET_TIME, BinaryTypes.TYPE_DURATION,
        BinaryTypes.TYPE_COMPRESSED_GEOMETRY))) != 0)
      return null;
    return typeOf(bit(kind));
  }

  /**
   * Refuses a value that the type of its column cannot show: one of another kind, written since the records were read.
   *
   * @throws PostgreSQLEvaluationException ({@code 42804})
   */
  static void requireFits(final Document record, final Column column, final Object value) {
    final long kinds = column.undeclaredKinds();
    final ColumnType type = column.type();
    if (value == null || type == ColumnType.JSONB)
      return;
    // the settings of the database say what a date decodes to
    if (type == ColumnType.DATE && (value instanceof LocalDate || value instanceof Date || value instanceof Calendar))
      return;
    if (type == ColumnType.TIMESTAMP && (value instanceof Date || value instanceof Calendar))
      return;
    final byte kind = BinaryTypes.getTypeFromValueOrUnknown(value, null);
    if (kind == -1 || typeOf(kinds | bit(kind)) == type && (!column.isLink() || (bit(kind) & LINKS) != 0))
      return;
    throw new PostgreSQLEvaluationException("42804", "a record holds a value of another type in column \"" + column.name()
        + "\" than was read of table \"" + record.getTypeName() + "\". Hint: Run ANALYZE " + record.getTypeName());
  }

  /** Whether every value is a link, which is shown as the text of its record id. */
  static boolean isLink(final long mask) {
    return (mask & ~1L) != 0 && only(mask & ~1L, LINKS);
  }

  private static boolean only(final long kinds, final long of) {
    return (kinds & ~of) == 0;
  }

  /** Bit 0 is NULL, which says nothing of the kind. */
  private static long bit(final byte type) {
    return 1L << (type > 0 && type < Long.SIZE ? type : 0);
  }

  private static long kinds(final byte... types) {
    long mask = 0;
    for (final byte type : types)
      mask |= bit(type);
    return mask;
  }
}

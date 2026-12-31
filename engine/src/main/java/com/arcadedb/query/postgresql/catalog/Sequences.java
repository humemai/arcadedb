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

import com.arcadedb.database.BasicDatabase;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.query.postgresql.SessionSequences;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The counters behind the {@code serial} and identity columns of the {@code postgresql} language (fork issue #221). The engine
 * has no sequence, so each such column has one record of the document type {@value #TYPE_NAME}: the last value given and the
 * largest that the column holds. The default of its property is {@code postgresql_nextval('key')}, which the engine reads for
 * every record that is created without the property, so an insert of {@code sql} or openCypher that leaves the column out takes
 * the next value too. The text is no function of the {@code sql} language: only a default of a property is read as one.
 * <p>
 * A value is taken in a transaction of its own that commits at once. A rollback of the transaction that asked does not give it
 * back, so values increase and have gaps. In one server process a lock for each database puts those commits in a row, so two
 * sessions take different values and neither fails because of the other.
 */
public final class Sequences {
  /** The document type of the counters. The relational view does not show it as a table. */
  public static final String TYPE_NAME = "_postgresql_sequences";

  /**
   * The custom value of a property that holds the key of the sequence that {@code OWNED BY} gave to its column while no default
   * reads it (fork issue #828). Once {@code SET DEFAULT nextval(...)} does, the sequence is the counter of the column, as that of
   * a {@code serial} column, and the default alone says so.
   */
  public static final String OWNED_KEY = "postgresql_owned_sequence";

  /**
   * The custom value of a property that holds the name of the sequence of its identity column, numbered when the name was taken (fork
   * issue #822). A serial column says the name in its default.
   */
  public static final String IDENTITY_NAME_KEY = "postgresql_identity_sequence";

  private static final String  KEY       = "key";
  private static final String  LAST      = "last";
  private static final String  MAXIMUM   = "maximum";
  private static final String  NAME      = "name";
  private static final String  SEQTYPE   = "seqtype";
  /** A new text with each restart, so that the rollback of one sees a later restart of another session (fork issue #935). */
  private static final String  RESTARTED = "restarted";
  /** The session of the last {@code setval} and a text of that call, so that the rollback of a restart sees one of another session. */
  private static final String  SET_BY    = "setBy";
  private static final String  FUNCTION  = "postgresql_nextval(";
  private static final Pattern DEFAULT   = Pattern.compile("postgresql_nextval\\('([0-9a-f]{32})'\\)");
  private static final int     ATTEMPTS  = 10;
  /** The largest value of the sequence that became the counter of a column ({@link #toCounter}); the counter of a serial has none. */
  private static final String  OWN_MAXIMUM = "own_maximum";
  /** The largest value that the sequence of a {@code serial} column was made with, kept once the column changes its type. */
  private static final String  DECLARED_MAXIMUM = "declared_maximum";

  /** By database path: held while a counter is read and committed. */
  private static final ConcurrentHashMap<String, ReentrantLock> LOCKS    = new ConcurrentHashMap<>();
  /** Held while the type of the counters is made. A thread that holds a database lock never asks for it. */
  private static final Object                                   NEW_TYPE = new Object();

  private Sequences() {
  }

  /** The name of the sequence of an identity column; one that was made before the name was stored is called after table and column. */
  public static String identityName(final Property property, final String table, final String column) {
    return property != null && property.getCustomValue(IDENTITY_NAME_KEY) instanceof String name ? name : table + "_" + column + "_seq";
  }

  /** The default of a property that the counter {@code key} fills. */
  public static String defaultDefinition(final String key) {
    return FUNCTION + "'" + key + "')";
  }

  /** The key of the counter that the definition of a default reads, {@code null} for any other definition. */
  public static String keyOf(final Object definition) {
    if (!(definition instanceof String text) || !text.startsWith(FUNCTION))
      return null;
    final Matcher matcher = DEFAULT.matcher(text);
    return matcher.matches() ? matcher.group(1) : null;
  }

  /**
   * A new counter, which gives 1 first, committed at once. Makes the type of the counters when there is none.
   *
   * @param table   the table of the column, kept to tell the records apart; nothing reads it
   * @param column  the column, as {@code table}
   * @param maximum the largest value of the column
   *
   * @return the key of the counter
   */
  public static String create(final Database database, final String table, final String column, final long maximum,
      final long start) {
    makeType(database);
    final String key = UUID.randomUUID().toString().replace("-", "");
    committed(database, () -> {
      final MutableDocument counter = database.newDocument(TYPE_NAME).set(KEY, key).set(LAST, start - 1).set(MAXIMUM, maximum)
          .set("table_name", table).set("column_name", column);
      // the counter of a column that starts at 1 holds no start
      if (start != 1)
        counter.set("start", start);
      counter.save();
    });
    return key;
  }

  private static long startOf(final Document counter) {
    final Long start = counter.getLong("start");
    return start == null ? 1 : start;
  }

  /** The first value of the counter that the default of a column reads, 1 when it reads none. */
  public static long columnStart(final Database database, final Object definition) {
    final String key = keyOf(definition);
    return key == null ? 1 : startOf(counter(database, key));
  }

  /** The sequence that the counter of a column is, as the catalog describes it: {@code property} is of an integer type. */
  public static Named ofColumn(final Database database, final Property property, final String name) {
    final String key = keyOf(property.getDefaultValueDefinition());
    final Document counter = counter(database, key);
    final String own = counter.getString(SEQTYPE);
    // a sequence that became the counter keeps its own largest value, whatever the column it fills holds
    final Long ownMaximum = counter.getLong(OWN_MAXIMUM);
    final Long declared = counter.getLong(DECLARED_MAXIMUM);
    final long maximum = ownMaximum != null ? ownMaximum : declared != null ? declared : counter.getLong(MAXIMUM);
    // the range, not the column: a serial column that is widened keeps the type of its sequence, an identity one raises the range
    final String type = own != null ? own : maximum <= Short.MAX_VALUE ? "smallint" : maximum <= Integer.MAX_VALUE ? "integer" : "bigint";
    final long start = startOf(counter);
    return new Named(key, name, type, start, 1, 1, maximum, false, counter.getLong(LAST), true);
  }

  /** The keys of the counters that belong to the columns of the type, which go with it. */
  public static List<String> keysOf(final DocumentType type) {
    final List<String> keys = new ArrayList<>();
    for (final Property property : type.getProperties())
      keys.addAll(keysOf(property));
    return keys;
  }

  /** The keys of the counters that belong to the column: that of its default, and that of a sequence it owns. */
  public static List<String> keysOf(final Property property) {
    final List<String> keys = new ArrayList<>();
    final String key = keyOf(property.getDefaultValueDefinition());
    if (key != null)
      keys.add(key);
    if (property.getCustomValue(OWNED_KEY) instanceof String owned)
      keys.add(owned);
    return keys;
  }

  /** The sequence that {@code OWNED BY} gave to the column and no default reads yet, {@code null} when there is none. */
  public static Named owned(final Database database, final Property property) {
    return property != null && property.getCustomValue(OWNED_KEY) instanceof String key && exists(database, key)
        ? Named.of(counter(database, key)) : null;
  }

  /**
   * Makes a sequence of its own the counter of a column, the record that {@link #create} makes for a {@code serial} one, which
   * goes on after the values the sequence has given. Only for a sequence that counts from 1 in steps of 1.
   *
   * @return the sequence as it was, for {@link #toNamed}
   */
  public static Named toCounter(final Database database, final String key, final String table, final String column,
      final long maximum) {
    final Named[] was = new Named[1];
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      was[0] = Named.of(counter);
      Named.FIELDS.forEach(counter::remove);
      // its type and largest value stay, for a column that is widened and for a default that is dropped
      counter.set(LAST, was[0].called() ? was[0].last() : was[0].last() - 1).set(MAXIMUM, Math.min(maximum, was[0].maximum()))
          .set(SEQTYPE, was[0].type()).set(OWN_MAXIMUM, was[0].maximum())
          .set("table_name", table).set("column_name", column).save();
    });
    return was[0];
  }

  /**
   * The sequence of its own that {@link #toCounter} made the counter of a column, to give to {@link #toNamed}; {@code null} for the
   * counter that {@link #create} made.
   */
  public static Named converted(final Database database, final String key, final String name) {
    if (name == null || !exists(database, key))
      return null;
    final Document counter = counter(database, key);
    final String type = counter.getString(SEQTYPE);
    return type == null ? null : new Named(key, name, type, 1, 1, 1, counter.getLong(OWN_MAXIMUM), false, 1, false);
  }

  /**
   * Takes {@link #toCounter} back; a value that was given since is not given again.
   *
   * @return the largest value the counter had
   */
  public static long toNamed(final Database database, final Named was) {
    final long[] maximum = new long[1];
    committed(database, () -> {
      final MutableDocument counter = counter(database, was.key()).modify();
      maximum[0] = counter.getLong(MAXIMUM);
      final long last = counter.getLong(LAST);
      Named.write(counter, new Named(was.key(), was.name(), was.type(), was.start(), was.increment(), was.minimum(), was.maximum(),
          was.cycle(), last == 0 ? was.start() : last, last != 0));
      counter.remove(OWN_MAXIMUM);
      counter.remove(DECLARED_MAXIMUM);
      counter.remove("table_name");
      counter.remove("column_name");
      counter.save();
    });
    return maximum[0];
  }

  /**
   * Sets the largest value that the counter gives, to {@code maximum} when {@code raise} is set and to the smaller of it and the
   * one the counter has otherwise, or that of the sequence that became the counter.
   *
   * @return the largest value the counter had
   */
  public static long limit(final Database database, final String key, final long maximum, final boolean raise) {
    final long[] previous = new long[1];
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      previous[0] = counter.getLong(MAXIMUM);
      final Long own = counter.getLong(OWN_MAXIMUM);
      if (!raise && counter.getLong(DECLARED_MAXIMUM) == null)
        counter.set(DECLARED_MAXIMUM, previous[0]);
      counter.set(MAXIMUM, raise ? maximum : Math.min(maximum, own == null ? previous[0] : own)).save();
    });
    return previous[0];
  }

  /** Removes the counters of a table that is taken back. */
  public static void drop(final Database database, final Collection<String> keys) {
    if (keys.isEmpty() || !database.getSchema().existsType(TYPE_NAME))
      return;
    committed(database, () -> {
      for (final String key : keys) {
        final IndexCursor found = database.lookupByKey(TYPE_NAME, KEY, key);
        if (found.hasNext())
          database.deleteRecord(found.next().asDocument());
      }
    });
    // and the comment of each goes with it (fork issue #994)
    if (Comments.hasSequenceComments(database))
      for (final String key : keys)
        if (Comments.ofSequence(database, key) != null)
          Comments.setSequence(database, key, null);
  }

  /**
   * {@code RESTART IDENTITY} of {@code TRUNCATE}, committed at once: the next value is the first one.
   *
   * @return what gives the counter back the value it had, for a transaction that does not commit (fork issue #386). Other statements
   * may have taken values since, in other sessions too: none of those is given again, so the counter stays where it is once it has
   * given a value past the old one (fork issues #864 and #897). After a later restart it stays too (fork issue #935)
   */
  public static Runnable restart(final Database database, final String key) {
    return restart(database, key, null);
  }

  /**
   * As {@link #restart(Database, String)}, with the next value {@code from}, the first one when it is {@code null}: also
   * {@code ALTER SEQUENCE ... RESTART} of the sequence of a column (fork issue #857).
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 22023} when {@code from} is below 1 or above the largest of the column
   */
  public static Runnable restart(final Database database, final String key, final Long from) {
    final Object[] before = new Object[5];
    final String stamp = newKey();
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      before[0] = counter.get(LAST);
      before[1] = counter.get("called");
      before[3] = counter.getString(RESTARTED);
      before[4] = counter.getString(SET_BY);
      counter.set(RESTARTED, stamp);
      if (counter.getString(NAME) == null) {
        final long next = from != null ? from : startOf(counter);
        final long maximum = counter.getLong(MAXIMUM);
        if (next < 1)
          throw new PostgreSQLEvaluationException("22023", "RESTART value (" + next + ") cannot be less than MINVALUE (1)");
        if (next > maximum)
          throw new PostgreSQLEvaluationException("22023",
              "RESTART value (" + next + ") cannot be greater than MAXVALUE (" + maximum + ")");
        before[2] = next - 1;
        counter.set(LAST, next - 1).save();
      } else
        counter.set(LAST, from == null ? counter.getLong("start") : from.longValue()).set("called", false).save();
    });
    return () -> committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      final long last = ((Number) before[0]).longValue();
      // the counter of a column that is as the restart left it has given nothing, however high it was set
      if (!stamp.equals(counter.getString(RESTARTED)) || setByAnother(counter, (String) before[4])
          || (counter.getString(NAME) == null ? counter.getLong(LAST) > last && !counter.getLong(LAST).equals(before[2])
          : Named.of(counter).isPast(last, Boolean.TRUE.equals(before[1]))))
        return;
      restoreRestarted(counter, (String) before[3]);
      counter.set(LAST, last);
      if (before[1] != null)
        counter.set("called", before[1]);
      counter.save();
    });
  }

  private static void restoreRestarted(final MutableDocument counter, final String stamp) {
    if (stamp == null)
      counter.remove(RESTARTED);
    else
      counter.set(RESTARTED, stamp);
  }

  /** Whether another session has run {@code setval} since the counter held {@code seen} as its last one (fork issue #949). */
  private static boolean setByAnother(final MutableDocument counter, final String seen) {
    final String now = counter.getString(SET_BY);
    return now != null && !now.equals(seen) && !now.startsWith(SessionSequences.token());
  }

  /**
   * The mark of a restart of a sequence of its own, that of the restart before it, and that of the last {@code setval} before it,
   * {@code null} for none.
   */
  public record Restart(String stamp, String before, String setBy) {
  }

  /** As {@link #update}, for {@code ALTER SEQUENCE ... RESTART}: the answer is what {@link #undoRestart} needs. */
  public static Restart restartNamed(final Database database, final String key, final UnaryOperator<Named> change) {
    final String stamp = newKey();
    final String[] before = new String[2];
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      before[0] = counter.getString(RESTARTED);
      before[1] = counter.getString(SET_BY);
      Named.write(counter, change.apply(Named.of(counter)));
      counter.set(RESTARTED, stamp).save();
    });
    return new Restart(stamp, before[0], before[1]);
  }

  /**
   * As {@link #update}, for the rollback of {@link #restartNamed}. {@code back} is told whether no
   * later restart was made (fork issue #935) and no {@code setval} of another session; after no later restart, the one before
   * counts as the last one again.
   */
  public static void undoRestart(final Database database, final String key, final Restart restart,
      final BiFunction<Named, Boolean, Named> back) {
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      final boolean latest = restart.stamp().equals(counter.getString(RESTARTED));
      Named.write(counter, back.apply(Named.of(counter), latest && !setByAnother(counter, restart.setBy())));
      if (latest)
        restoreRestarted(counter, restart.before());
      counter.save();
    });
  }

  /**
   * The next value of the counter, committed before it is given.
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 2200H} when the counter has given the largest value of its column
   * @throws SchemaException               when the record of the counter is gone
   */
  public static long next(final Database database, final String key) {
    final long[] value = new long[1];
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      if (counter.getString(NAME) != null) {
        value[0] = Named.advance(counter);
        counter.save();
        return;
      }
      final long last = counter.getLong(LAST);
      final long maximum = counter.getLong(MAXIMUM);
      if (last >= maximum)
        throw new PostgreSQLEvaluationException("2200H", "nextval: reached maximum value of the sequence of column "
            + counter.getString("table_name") + "." + counter.getString("column_name") + " (" + maximum + ")");
      value[0] = last + 1;
      counter.set(LAST, value[0]).save();
    });
    return value[0];
  }

  /**
   * {@code setval}: the counter has given {@code value} when {@code called}, else the next value it gives is {@code value}.
   *
   * @param name the name of the sequence, as the error of a value out of bounds names it
   *
   * @return {@code value}
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 22003} when the value is below 1 or above the largest of the column
   */
  public static long setValue(final Database database, final String key, final String name, final long value, final boolean called) {
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      counter.set(SET_BY, SessionSequences.token() + newKey());
      if (counter.getString(NAME) != null) {
        Named.set(counter, value, called);
        counter.save();
        return;
      }
      final long maximum = counter.getLong(MAXIMUM);
      if (value < 1 || value > maximum)
        throw new PostgreSQLEvaluationException("22003",
            "setval: value " + value + " is out of bounds for sequence \"" + name + "\" (1.." + maximum + ")");
      counter.set(LAST, called ? value : value - 1).save();
    });
    return value;
  }

  // ------------------------------------------------------------------------------------------------ sequences of their own

  /**
   * A sequence made by {@code CREATE SEQUENCE} (fork issue #477): the record of a counter that has a name. Its values follow
   * PostgreSQL: the first {@code nextval} gives {@code start}, the next ones add {@code increment}, and a bound that is passed
   * ends in an error, or in the other bound with {@code cycle}.
   *
   * @param key       the key of the counter
   * @param name      the name, as written ({@code s1}) or unquoted-folded
   * @param type      {@code smallint}, {@code integer} or {@code bigint}
   * @param last      the last value given, or the value that comes next when {@code called} is false
   * @param called    whether a value was given since the last restart or {@code setval} with {@code false}
   */
  public record Named(String key, String name, String type, long start, long increment, long minimum, long maximum,
                      boolean cycle, long last, boolean called) {
    /** What the record of a sequence of its own holds and the counter of a column does not. */
    private static final List<String> FIELDS = List.of(NAME, "seqtype", "start", "increment", "minimum", "cycle", "called");

    /** The smallest value of the type of a sequence. */
    public static long lowest(final String type) {
      return switch (type) {
        case "smallint" -> Short.MIN_VALUE;
        case "integer" -> Integer.MIN_VALUE;
        default -> Long.MIN_VALUE;
      };
    }

    /** The largest value of the type of a sequence. */
    public static long highest(final String type) {
      return switch (type) {
        case "smallint" -> Short.MAX_VALUE;
        case "integer" -> Integer.MAX_VALUE;
        default -> Long.MAX_VALUE;
      };
    }

    /** Whether the sequence has given a value that {@code old} has still to give. */
    public boolean isPast(final Named old) {
      return isPast(old.last(), old.called());
    }

    /** @param given whether {@code value} itself was given, and is not the next one */
    boolean isPast(final long value, final boolean given) {
      return called && (increment > 0 ? last > value : last < value) || called && !given && last == value;
    }

    static Named of(final Document document) {
      return new Named(document.getString(KEY), document.getString(NAME), document.getString("seqtype"), document.getLong("start"),
          document.getLong("increment"), document.getLong("minimum"), document.getLong("maximum"),
          Boolean.TRUE.equals(document.getBoolean("cycle")), document.getLong(LAST), Boolean.TRUE.equals(document.getBoolean("called")));
    }

    private static void write(final MutableDocument document, final Named named) {
      document.set(KEY, named.key()).set(NAME, named.name()).set("seqtype", named.type()).set("start", named.start())
          .set("increment", named.increment()).set("minimum", named.minimum()).set(MAXIMUM, named.maximum())
          .set("cycle", named.cycle()).set(LAST, named.last()).set("called", named.called());
    }

    /** The next value, which the record then holds as its last. */
    static long advance(final MutableDocument counter) {
      final Named named = of(counter);
      long next;
      if (!named.called())
        next = named.last();
      else {
        final long step = named.increment();
        final long last = named.last();
        final boolean over = step > 0 ? last > named.maximum() - step : last < named.minimum() - step;
        next = last + step;
        if (over || step > 0 && next > named.maximum() || step < 0 && next < named.minimum()) {
          if (!named.cycle())
            throw new PostgreSQLEvaluationException("2200H", "nextval: reached " + (step > 0 ? "maximum" : "minimum")
                + " value of sequence \"" + named.name() + "\" (" + (step > 0 ? named.maximum() : named.minimum()) + ")");
          next = step > 0 ? named.minimum() : named.maximum();
        }
      }
      counter.set(LAST, next).set("called", true);
      return next;
    }

    /** {@code setval}: {@code value} is the last value given when {@code called}, else the next one. */
    static void set(final MutableDocument counter, final long value, final boolean called) {
      final Named named = of(counter);
      if (value < named.minimum() || value > named.maximum())
        throw new PostgreSQLEvaluationException("22003", "setval: value " + value + " is out of bounds for sequence \""
            + named.name() + "\" (" + named.minimum() + ".." + named.maximum() + ")");
      counter.set(LAST, value).set("called", called);
    }
  }

  /** Every sequence of its own, in name order. */
  public static List<Named> named(final Database database) {
    final List<Named> out = new ArrayList<>();
    if (database == null || !database.getSchema().existsType(TYPE_NAME))
      return out;
    final var iterator = database.iterateType(TYPE_NAME, false);
    while (iterator.hasNext()) {
      final Document document = iterator.next().asDocument();
      if (document.getString(NAME) != null)
        out.add(Named.of(document));
    }
    out.sort(java.util.Comparator.comparing(Named::name));
    return out;
  }

  /** The sequence of its own with this name, {@code null} when there is none. */
  public static Named named(final Database database, final String name) {
    for (final Named each : named(database))
      if (each.name().equals(name))
        return each;
    return null;
  }

  /** Makes the sequence, committed at once. */
  public static void put(final Database database, final Named named) {
    makeType(database);
    committed(database, () -> {
      final IndexCursor found = database.lookupByKey(TYPE_NAME, KEY, named.key());
      final MutableDocument document = found.hasNext() ? found.next().asDocument().modify() : database.newDocument(TYPE_NAME);
      Named.write(document, named);
      document.save();
    });
  }

  /**
   * Replaces the sequence of this key by what {@code change} makes of it, read and written while no {@code nextval} can take a
   * value in between.
   */
  public static void update(final Database database, final String key, final UnaryOperator<Named> change) {
    committed(database, () -> {
      final MutableDocument counter = counter(database, key).modify();
      Named.write(counter, change.apply(Named.of(counter)));
      counter.save();
    });
  }

  /** The mark that {@link #restartNamed} left on the sequence, {@code null} for none. */
  public static String restartMark(final Database database, final String key) {
    return counter(database, key).getString(RESTARTED);
  }

  /**
   * As {@link #put}, for a sequence that comes back after a drop: with the mark it had, so that the rollback of a restart of
   * before the drop still knows its own (fork issue #935).
   */
  public static void putBack(final Database database, final Named named, final String restartMark) {
    put(database, named);
    if (restartMark != null)
      committed(database, () -> counter(database, named.key()).modify().set(RESTARTED, restartMark).save());
  }

  /** Takes the sequence away. */
  public static void remove(final Database database, final String key) {
    drop(database, List.of(key));
  }

  /** A key for a new sequence of its own. */
  public static String newKey() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  /** Whether a counter of this key exists. */
  public static boolean exists(final Database database, final String key) {
    return key != null && database.getSchema().existsType(TYPE_NAME) && database.lookupByKey(TYPE_NAME, KEY, key).hasNext();
  }

  /** The value {@code lastval}-state needs: the last value of the record, read now. */
  public static Named reread(final Database database, final String key) {
    return Named.of(counter(database, key));
  }

  private static Document counter(final Database database, final String key) {
    if (database.getSchema().existsType(TYPE_NAME)) {
      final IndexCursor found = database.lookupByKey(TYPE_NAME, KEY, key);
      if (found.hasNext())
        return found.next().asDocument();
    }
    throw new SchemaException(
        "The counter " + key + " of a serial or identity column is missing from the type " + TYPE_NAME);
  }

  private static void makeType(final Database database) {
    synchronized (NEW_TYPE) {
      final Schema schema = database.getSchema();
      final DocumentType type = schema.existsType(TYPE_NAME) ? schema.getType(TYPE_NAME)
          : schema.buildDocumentType().withName(TYPE_NAME).withTotalBuckets(1).create();
      type.getOrCreateProperty(KEY, Type.STRING);
      type.getOrCreateProperty(LAST, Type.LONG);
      type.getOrCreateProperty(MAXIMUM, Type.LONG);
      type.getOrCreateTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, KEY);
    }
  }

  /**
   * Runs {@code work} in a transaction of its own, nested in the one of the caller when there is one, and commits it. The read
   * lock of the database is taken before the lock of the counters, so that a schema change that waits for the database cannot
   * come between a thread that holds the one and asks for the other.
   */
  private static void committed(final Database database, final BasicDatabase.TransactionScope work) {
    database.executeInReadLock(() -> {
      final ReentrantLock lock = LOCKS.computeIfAbsent(database.getDatabasePath(), path -> new ReentrantLock());
      lock.lock();
      try {
        // two levels more than the caller has, also where the caller used all that a thread may nest: one for the work, and one
        // for the dictionary when a record gets a property that the database has not seen
        final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
        final int allowed = context == null ? 0 : context.getMaxNested();
        final boolean full = context != null && database.getNestedTransactions() + 1 >= allowed;
        if (full)
          context.setMaxNested(allowed + 2);
        try {
          database.transaction(work, false, ATTEMPTS);
        } finally {
          if (full)
            context.setMaxNested(allowed);
        }
      } finally {
        lock.unlock();
      }
      return null;
    });
  }
}

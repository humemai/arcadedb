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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.AlterSequenceStatement;
import com.arcadedb.query.postgresql.ast.CreateSequenceStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SequenceOptions;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.logging.Level;

/**
 * {@code CREATE SEQUENCE}, {@code ALTER SEQUENCE} and {@code DROP SEQUENCE} (fork issue #477): a sequence of its own is a record of
 * {@link Sequences}, with a name that no table, view or enum type has. The values and errors are those of PostgreSQL 18: an
 * option that does not fit is {@code 22023}, a name that is taken {@code 42P07}, one that is missing {@code 42P01}.
 * <p>
 * A definition is a change of the schema, which a rollback takes back: the plan hands the caller what to run for that.
 */
public final class SequencePlan {
  private final Database          database;
  private final RelationalCatalog catalog;
  /** what takes the statement back, empty before it ran */
  private final List<Runnable>    takeBack = new ArrayList<>();

  public SequencePlan(final Database database, final RelationalCatalog catalog) {
    this.database = database;
    this.catalog = catalog;
  }

  /** What takes the statement back, the last one first. Other sessions may have used the sequence since, which stays. */
  public List<Runnable> takeBack() {
    return takeBack;
  }

  public PostgreSQLResultSet create(final CreateSequenceStatement statement) {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = nameOf(statement.name(), statement.position().toString());
    final Sequences.Named before = Sequences.named(database, name);
    // not left out by IF NOT EXISTS: the drop may commit, and then there is no sequence
    PostgreSQLQueryEngine.requireNameNotHeld(database, name);
    if (before != null || taken(statement.name().get(statement.name().size() - 1))) {
      if (statement.ifNotExists())
        return answer("CREATE SEQUENCE " + name + ": relation already exists, nothing to do");
      throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.TYPE, name);
    }
    final SequenceOptions o = statement.options();
    if (o.restart())
      throw new PostgreSQLEvaluationException("42601", "syntax error at or near \"RESTART\"");
    final String type = o.type() == null ? "bigint" : o.type();
    final long increment = o.increment() == null ? 1 : o.increment();
    if (increment == 0)
      throw invalid("INCREMENT must not be zero");
    final long lowest = Sequences.Named.lowest(type);
    final long highest = Sequences.Named.highest(type);
    final long minimum = o.minimum() != null ? o.minimum() : increment > 0 ? 1 : lowest;
    final long maximum = o.maximum() != null ? o.maximum() : increment > 0 ? highest : -1;
    checkBounds(type, minimum, maximum, o.minimum() != null, o.maximum() != null);
    final long start = o.start() != null ? o.start() : increment > 0 ? minimum : maximum;
    checkStart(start, minimum, maximum);
    checkCache(o.cache());
    final Sequences.Named made = new Sequences.Named(Sequences.newKey(), name, type, start, increment, minimum, maximum,
        Boolean.TRUE.equals(o.cycle()), start, false);
    Sequences.put(database, made);
    takeBack.add(() -> unmake(made.key()));
    return answer("CREATE SEQUENCE " + name);
  }

  /**
   * Takes a {@code CREATE SEQUENCE} back. Another session sees the sequence at once and may have given it to a column since: a column
   * that only owns it (fork issue #857) lets go of it, and one whose default reads it keeps it, or every insert would fail.
   */
  private void unmake(final String key) {
    for (final DocumentType type : database.getSchema().getTypes())
      for (final Property property : type.getProperties())
        if (key.equals(Sequences.keyOf(property.getDefaultValueDefinition())))
          return;
        else if (key.equals(property.getCustomValue(Sequences.OWNED_KEY)))
          property.setCustomValue(Sequences.OWNED_KEY, null);
    Sequences.remove(database, key);
  }

  public PostgreSQLResultSet alter(final AlterSequenceStatement statement) {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = nameOf(statement.name(), statement.position().toString());
    if (statement.skipped())
      return answer("ALTER SEQUENCE " + name + ": no such sequence, nothing to do");
    final Sequences.Named before = Sequences.named(database, name);
    if (statement.ownedBy() != null && (before != null || isColumnSequence(name))) {
      if (before == null && !columnOf(RegClass.columnSequence(catalog, name)).isSerial())
        throw new PostgreSQLFeatureNotSupportedException("cannot change ownership of identity sequence");
      return own(statement, name, before);
    }
    if (before == null) {
      final RegClass.Sequence ofColumn = RegClass.columnSequence(catalog, name);
      if (ofColumn != null)
        return alterOfColumn(statement, name, ofColumn);
      notASequence(statement.name().get(statement.name().size() - 1), name);
      if (statement.ifExists())
        return answer("ALTER SEQUENCE " + name + ": no such sequence, nothing to do");
      throw missing(name, statement.name().get(statement.name().size() - 1));
    }
    if (statement.rename() != null) {
      final String renamed = statement.rename().value();
      if (Sequences.named(database, renamed) != null || taken(statement.rename()))
        throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.TYPE, renamed);
    }
    // what the sequence was and what the statement made of it, both read while no nextval runs
    final Sequences.Named[] was = new Sequences.Named[1];
    final Sequences.Named[] made = new Sequences.Named[1];
    final UnaryOperator<Sequences.Named> change = current -> {
      was[0] = current;
      return made[0] = altered(current, statement);
    };
    final boolean restarted = statement.rename() == null && statement.options().restart();
    final Sequences.Restart restart = restarted ? Sequences.restartNamed(database, before.key(), change) : null;
    if (!restarted)
      Sequences.update(database, before.key(), change);
    final Name written = statement.name().get(statement.name().size() - 1);
    takeBack.add(() -> {
      // another session has dropped it: there is nothing to put back
      if (!Sequences.exists(database, before.key()))
        return;
      // only a rename gives the name back, and only while it is free
      final boolean renamedBack = statement.rename() != null && isStillFree(written);
      final BiFunction<Sequences.Named, Boolean, Sequences.Named> undo = (current, latest) -> {
        final Sequences.Named old = was[0];
        // a value taken after the statement is never given again (fork issue #897): only an untouched counter goes back, or a
        // restarted one that has given no value the old one has still to give. A later restart stays (fork issue #935)
        final boolean back = latest && (restarted && !current.isPast(old)
            || current.last() == made[0].last() && current.called() == made[0].called());
        // each option goes back only while it is as the statement made it: what another session set since stays (fork issue #899)
        final Sequences.Named mine = made[0];
        final String type = restored(current.type(), mine.type(), old.type());
        final long start = restored(current.start(), mine.start(), old.start());
        final long minimum = restored(current.minimum(), mine.minimum(), old.minimum());
        final long maximum = restored(current.maximum(), mine.maximum(), old.maximum());
        // the type, the bounds, and the start have to fit together: where the ones that would go back do not fit what another session
        // set, all four stay
        final boolean fit = minimum < maximum && minimum <= start && start <= maximum && minimum >= Sequences.Named.lowest(type)
            && maximum <= Sequences.Named.highest(type);
        return new Sequences.Named(old.key(), renamedBack ? restored(current.name(), mine.name(), old.name()) : current.name(),
            fit ? type : current.type(), fit ? start : current.start(),
            restored(current.increment(), mine.increment(), old.increment()), fit ? minimum : current.minimum(),
            fit ? maximum : current.maximum(), restored(current.cycle(), mine.cycle(), old.cycle()),
            back ? old.last() : current.last(), back ? old.called() : current.called());
      };
      if (restarted)
        Sequences.undoRestart(database, before.key(), restart, undo);
      else
        Sequences.update(database, before.key(), current -> undo.apply(current, true));
    });
    return answer("ALTER SEQUENCE " + name);
  }

  /**
   * {@code ALTER SEQUENCE} of the sequence of a {@code serial} or identity column (fork issue #857), which is the counter of the column:
   * {@code RESTART} and {@code RENAME TO}, and no other option.
   */
  private PostgreSQLResultSet alterOfColumn(final AlterSequenceStatement statement, final String name, final RegClass.Sequence sequence) {
    if (statement.rename() != null)
      return renameOfColumn(statement, name, sequence);
    final SequenceOptions o = statement.options();
    if (!o.equals(new SequenceOptions(null, null, null, null, false, null, false, null, null, true, o.restartValue())))
      throw refused("An option other than RESTART for the sequence of a serial or identity column", statement,
          "Write ALTER SEQUENCE " + name + " RESTART WITH n, in a statement of its own");
    takeBack.add(Sequences.restart(database, sequence.key(), o.restartValue()));
    return answer("ALTER SEQUENCE " + name);
  }

  private PostgreSQLResultSet renameOfColumn(final AlterSequenceStatement statement, final String name,
      final RegClass.Sequence sequence) {
    final String renamed = statement.rename().value();
    if (Sequences.named(database, renamed) != null || taken(statement.rename()))
      throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.TYPE, renamed);
    final Table table = tableOf(sequence);
    final Column column = columnOf(sequence);
    final String type = table.documentType().getName();
    final String property = column.property();
    final Name written = statement.name().get(statement.name().size() - 1);
    // a serial column says the name in its default, an identity column beside it
    if (column.isSerial()) {
      setDefaultText(type, property, CreateTablePlan.nextvalOf(renamed));
      takeBack.add(() -> {
        final TableDefinition now = TableDefinition.declared(database.getSchema().getType(type));
        if (CreateTablePlan.nextvalOf(renamed).equals(now.defaults().get(property)) && isStillFree(written))
          setDefaultText(type, property, CreateTablePlan.nextvalOf(name));
      });
    } else {
      final Property counted = database.getSchema().getType(type).getProperty(property);
      final Object before = counted.getCustomValue(Sequences.IDENTITY_NAME_KEY);
      counted.setCustomValue(Sequences.IDENTITY_NAME_KEY, renamed);
      takeBack.add(() -> {
        final Property now = database.getSchema().getType(type).getProperty(property);
        if (renamed.equals(now.getCustomValue(Sequences.IDENTITY_NAME_KEY)) && isStillFree(written))
          now.setCustomValue(Sequences.IDENTITY_NAME_KEY, before);
      });
    }
    return answer("ALTER SEQUENCE " + name);
  }

  /** What a rollback leaves: {@code old} while the value is still the one the statement made, else what it is now. */
  private static <T> T restored(final T current, final T made, final T old) {
    return Objects.equals(current, made) ? old : current;
  }

  /**
   * Whether the name that the rollback of {@code RENAME TO} would give back is still free. Another session sees the rename at once and
   * may have taken the name since: the sequence then keeps its new name, as two must not have one (fork issue #897).
   */
  private boolean isStillFree(final Name old) {
    // a catalog of its own: that of the statement is older than the rename
    if (Sequences.named(database, old.value()) == null && !new SequencePlan(database, RelationalCatalog.of(database)).taken(old))
      return true;
    LogManager.instance().log(this, Level.WARNING,
        "A rolled back ALTER SEQUENCE ... RENAME TO does not give back the name %s, which is taken since: the sequence keeps its new one",
        old.value());
    return false;
  }

  /** Writes one default text into the definition as it is now: what another session changed beside it since stays. */
  private void setDefaultText(final String type, final String property, final String text) {
    final DocumentType declaring = database.getSchema().getType(type);
    final TableDefinition definition = TableDefinition.declared(declaring);
    final Map<String, String> defaults = new LinkedHashMap<>(definition.defaults());
    defaults.put(property, text);
    declaring.setCustomValue(TableDefinition.keyOf(declaring), new TableDefinition(definition.columns(), definition.textColumns(),
        definition.primaryKey(), definition.uniqueKeys(), defaults, definition.foreignKeys(), definition.timestamptzColumns(),
        definition.identity(), definition.uuidColumns(), definition.jsonColumns()).toJson());
  }

  private Table tableOf(final RegClass.Sequence sequence) {
    return catalog.tables().stream().filter(each -> each.name().equals(sequence.table())).findFirst().orElseThrow();
  }

  private Column columnOf(final RegClass.Sequence sequence) {
    return tableOf(sequence).listedColumns().stream().filter(each -> each.name().equals(sequence.column())).findFirst().orElseThrow();
  }

  /**
   * {@code OWNED BY} (fork issue #828): the sequence goes with the column, or with its table. The property keeps the key until
   * {@code SET DEFAULT nextval(...)} makes the sequence the counter of the column ({@link Sequences#OWNED_KEY}).
   *
   * @param named the sequence, {@code null} for one that is the counter of a column
   */
  private PostgreSQLResultSet own(final AlterSequenceStatement statement, final String name, final Sequences.Named named) {
    final List<Name> written = statement.ownedBy();
    if (written.size() == 1) {
      if ("none".equals(written.getFirst().value()))
        throw refused("OWNED BY NONE", statement, "Drop the sequence and make it again, for one that no column owns");
      throw new PostgreSQLEvaluationException("42601",
          "invalid OWNED BY option. Hint: Specify OWNED BY table.column or OWNED BY NONE.");
    }
    final List<Name> relation = written.subList(0, written.size() - 1);
    if (relation.size() > 2)
      throw refused("A name of four parts", statement, "Write OWNED BY table.column");
    final String tableName = new CreateTablePlan(database, catalog, null).tableName(relation, statement.position());
    if (Views.find(database, tableName) != null)
      throw new PostgreSQLEvaluationException("42809", "sequence cannot be owned by relation \"" + tableName + "\"");
    final Table table = catalog.findTable(CreateTablePlan.identifier(relation.getLast()));
    if (table == null)
      throw missing(tableName, relation.getLast());
    return ReadPermission.withoutDescribing(database, table.name(), relation.getLast().value(), "",
        () -> own(statement, name, named, table));
  }

  private PostgreSQLResultSet own(final AlterSequenceStatement statement, final String name, final Sequences.Named named,
      final Table table) {
    final Name written = statement.ownedBy().getLast();
    final Column column = table.findColumn(CreateTablePlan.identifier(written));
    if (column == null)
      throw new PostgreSQLEvaluationException("42703",
          "column \"" + written.value() + "\" of relation \"" + table.name() + "\" does not exist");
    final DocumentType type = table.documentType();
    if (TableDefinition.of(type) == null || column.kind() != Column.Kind.PROPERTY || type.getPropertyIfExists(column.property()) == null)
      throw refused("OWNED BY a column that CREATE TABLE of this language did not make", statement,
          "Leave the statement out, and drop the sequence yourself");
    if (named == null) {
      if (!readsSequence(column, name))
        throw refused("OWNED BY another column than the one whose default reads the sequence", statement,
            "Make a sequence of its own for each column");
      return answer("ALTER SEQUENCE " + name + ": the column owns it already, nothing to do");
    }
    final List<String> owned = Sequences.keysOf(type.getPropertyIfExists(column.property()));
    if (owned.contains(named.key()))
      return answer("ALTER SEQUENCE " + name + ": the column owns it already, nothing to do");
    if (!owned.isEmpty() || column.identityGeneration() != null)
      throw refused("OWNED BY a column that has a sequence already", statement,
          "Drop the default of the column first, and then the sequence if it is still there");
    disown(named.key());
    setOwned(type.getName(), column.property(), null, named.key());
    return answer("ALTER SEQUENCE " + name);
  }

  /** Takes the sequence from the column that owns it, if there is one. */
  private void disown(final String key) {
    for (final DocumentType type : database.getSchema().getTypes())
      for (final Property property : type.getProperties())
        if (key.equals(property.getCustomValue(Sequences.OWNED_KEY)))
          setOwned(type.getName(), property.getName(), key, null);
  }

  private void setOwned(final String type, final String property, final String before, final String key) {
    database.getSchema().getType(type).getProperty(property).setCustomValue(Sequences.OWNED_KEY, key);
    takeBack.add(() -> {
      // another session has dropped the column or its table
      if (!database.getSchema().existsType(type) || !database.getSchema().getType(type).existsProperty(property))
        return;
      final Property now = database.getSchema().getType(type).getProperty(property);
      // neither over an owner set since, nor a second owner for a sequence that another column has by now
      if (Objects.equals(now.getCustomValue(Sequences.OWNED_KEY), key) && (before == null || !isOwned(before)))
        now.setCustomValue(Sequences.OWNED_KEY, before);
    });
  }

  private boolean isOwned(final String key) {
    for (final DocumentType type : database.getSchema().getTypes())
      for (final Property property : type.getProperties())
        if (key.equals(property.getCustomValue(Sequences.OWNED_KEY)))
          return true;
    return false;
  }

  /** What {@code ALTER SEQUENCE} makes of a sequence. */
  private static Sequences.Named altered(final Sequences.Named before, final AlterSequenceStatement statement) {
    if (statement.rename() != null)
      return new Sequences.Named(before.key(), statement.rename().value(), before.type(), before.start(), before.increment(),
          before.minimum(), before.maximum(), before.cycle(), before.last(), before.called());
    final SequenceOptions o = statement.options();
    String type = before.type();
    long minimum = before.minimum();
    long maximum = before.maximum();
    if (o.type() != null && !o.type().equals(type)) {
      // as PostgreSQL does: a bound that is the limit of the old type moves to the limit of the new one
      if (maximum == Sequences.Named.highest(type) && o.maximum() == null && !o.noMaximum())
        maximum = Sequences.Named.highest(o.type());
      if (minimum == Sequences.Named.lowest(type) && o.minimum() == null && !o.noMinimum())
        minimum = Sequences.Named.lowest(o.type());
      type = o.type();
    }
    final long increment = o.increment() == null ? before.increment() : o.increment();
    if (increment == 0)
      throw invalid("INCREMENT must not be zero");
    if (o.noMinimum())
      minimum = increment > 0 ? 1 : Sequences.Named.lowest(type);
    else if (o.minimum() != null)
      minimum = o.minimum();
    if (o.noMaximum())
      maximum = increment > 0 ? Sequences.Named.highest(type) : -1;
    else if (o.maximum() != null)
      maximum = o.maximum();
    checkBounds(type, minimum, maximum, o.minimum() != null || minimum != before.minimum(),
        o.maximum() != null || maximum != before.maximum());
    final long start = o.start() != null ? o.start() : before.start();
    checkStart(start, minimum, maximum);
    checkCache(o.cache());
    long last = before.last();
    boolean called = before.called();
    if (o.restart()) {
      last = o.restartValue() != null ? o.restartValue() : start;
      called = false;
      if (last < minimum)
        throw invalid("RESTART value (" + last + ") cannot be less than MINVALUE (" + minimum + ")");
      if (last > maximum)
        throw invalid("RESTART value (" + last + ") cannot be greater than MAXVALUE (" + maximum + ")");
    } else if (called && (last < minimum || last > maximum)) {
      // the value that was given is out of the new bounds: the next call reports it, as in PostgreSQL
      last = Math.max(minimum, Math.min(maximum, last));
    }
    return new Sequences.Named(before.key(), before.name(), type, start, increment, minimum, maximum,
        o.cycle() == null ? before.cycle() : o.cycle(), last, called);
  }

  public PostgreSQLResultSet drop(final DropStatement statement) {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    // every name is checked before any sequence is dropped, as one statement does all or nothing
    for (final List<Name> written : statement.names()) {
      final String name = nameOf(written, statement.position().toString());
      if (Sequences.named(database, name) != null)
        continue;
      if (isColumnSequence(name))
        throw new PostgreSQLEvaluationException("2BP01", "cannot drop sequence " + name
            + " because other objects depend on it. Hint: it belongs to a serial or identity column: drop the column or the table");
      notASequence(written.get(written.size() - 1), name);
      if (!statement.ifExists())
        throw missing(name, written.get(written.size() - 1));
    }
    final List<String> dropped = new ArrayList<>();
    for (final List<Name> written : statement.names()) {
      final String name = nameOf(written, statement.position().toString());
      final Sequences.Named found = Sequences.named(database, name);
      if (found == null)
        continue;
      // ahead of the drop, so that the name is never free in between
      PostgreSQLQueryEngine.holdName(database, name);
      disown(found.key());
      final String restartMark = Sequences.restartMark(database, found.key());
      final String comment = Comments.ofSequence(database, found.key());
      Sequences.remove(database, found.key());
      takeBack.add(() -> {
        Sequences.putBack(database, found, restartMark);
        if (comment != null)
          Comments.setSequence(database, found.key(), comment);
      });
      dropped.add(name);
    }
    return answer(dropped.isEmpty() ? "DROP SEQUENCE: no such sequence, nothing to do" : "DROP SEQUENCE " + String.join(", ", dropped));
  }

  /** A table, a view or an index of this name is no sequence: {@code 42809}, also with {@code IF EXISTS} (fork issue #643). */
  private void notASequence(final Name written, final String name) {
    final boolean relation;
    try {
      relation = catalog.findTable(CreateTablePlan.identifier(written)) != null || Views.find(database, written.value()) != null
          || AlterTablePlan.relationThere(database, written.value());
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return;
    }
    if (relation)
      throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a sequence");
  }

  /** Whether a {@code serial} or identity column has a sequence of this name. */
  private boolean isColumnSequence(final String name) {
    return RegClass.columnSequence(catalog, name) != null;
  }

  private static boolean readsSequence(final Column column, final String name) {
    return CreateTablePlan.nextvalOf(name).equals(column.defaultText());
  }

  private String nameOf(final List<Name> written, final String position) {
    if (written.size() > 2)
      throw new PostgreSQLFeatureNotSupportedException("A name of three parts is not supported by the postgresql language ("
          + position + ")", "Write the name without a schema");
    if (written.size() == 2) {
      final String schema = written.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw new PostgreSQLFeatureNotSupportedException("A sequence in the schema " + schema + " is not supported by the postgresql"
            + " language (" + position + ")", "Write the name without a schema");
      catalog.requireSchema(CreateTablePlan.identifier(written.get(0)));
    }
    final String name = written.get(written.size() - 1).value();
    if (Sequences.TYPE_NAME.equals(name) || Views.TYPE_NAME.equals(name) || EnumTypes.TYPE_NAME.equals(name)
        || CommitWitnesses.TYPE_NAME.equals(name))
      throw new PostgreSQLFeatureNotSupportedException("A sequence named " + name + ", which the language keeps its own data in, is"
          + " not supported by the postgresql language (" + position + ")", "Give the sequence another name");
    return name;
  }

  /** Whether a relation, an enum type or any type has the name, or a sequence of a serial column. */
  private boolean taken(final Name name) {
    try {
      return catalog.findTable(CreateTablePlan.identifier(name)) != null || database.getSchema().existsType(name.value())
          || Views.find(database, name.value()) != null || EnumTypes.find(database, name.value()) != null
          || isColumnSequence(name.value()) || AlterTablePlan.relationNamed(database, name.value());
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return true;
    }
  }

  private static void checkBounds(final String type, final long minimum, final long maximum, final boolean minimumWritten,
      final boolean maximumWritten) {
    final long highest = Sequences.Named.highest(type);
    final long lowest = Sequences.Named.lowest(type);
    if (maximumWritten && maximum > highest)
      throw invalid("MAXVALUE (" + maximum + ") is out of range for sequence data type " + type);
    if (minimumWritten && minimum < lowest)
      throw invalid("MINVALUE (" + minimum + ") is out of range for sequence data type " + type);
    if (maximum > highest || minimum < lowest)
      throw invalid("bounds are out of range for sequence data type " + type);
    if (minimum >= maximum)
      throw invalid("MINVALUE (" + minimum + ") must be less than MAXVALUE (" + maximum + ")");
  }

  private static void checkStart(final long start, final long minimum, final long maximum) {
    if (start < minimum)
      throw invalid("START value (" + start + ") cannot be less than MINVALUE (" + minimum + ")");
    if (start > maximum)
      throw invalid("START value (" + start + ") cannot be greater than MAXVALUE (" + maximum + ")");
  }

  private static void checkCache(final Long cache) {
    if (cache != null && cache < 1)
      throw invalid("CACHE (" + cache + ") must be greater than zero");
  }

  private static PostgreSQLEvaluationException invalid(final String message) {
    return new PostgreSQLEvaluationException("22023", message);
  }

  private static PostgreSQLFeatureNotSupportedException refused(final String what, final AlterSequenceStatement statement,
      final String hint) {
    return new PostgreSQLFeatureNotSupportedException(
        what + " is not supported by the postgresql language (" + statement.position() + ")", hint);
  }

  private static RuntimeException missing(final String name, final Name written) {
    return new PostgreSQLUndefinedTableException(name);
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}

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
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.AlterSequenceStatement;
import com.arcadedb.query.postgresql.ast.CreateSequenceStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SequenceOptions;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.List;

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

  /** Runs these, in order, to take back what the statement did. */
  public List<Runnable> takeBack() {
    return takeBack;
  }

  public PostgreSQLResultSet create(final CreateSequenceStatement statement) {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = nameOf(statement.name(), statement.position().toString());
    final Sequences.Named before = Sequences.named(database, name);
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
    takeBack.add(() -> Sequences.remove(database, made.key()));
    return answer("CREATE SEQUENCE " + name);
  }

  public PostgreSQLResultSet alter(final AlterSequenceStatement statement) {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = nameOf(statement.name(), statement.position().toString());
    if (statement.skipped())
      return answer("ALTER SEQUENCE " + name + ": no such sequence, nothing to do");
    final Sequences.Named before = Sequences.named(database, name);
    if (before == null) {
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
    Sequences.update(database, before.key(), current -> {
      was[0] = current;
      return made[0] = altered(current, statement);
    });
    final boolean restarted = statement.rename() == null && statement.options().restart();
    takeBack.add(() -> Sequences.update(database, before.key(), current -> {
      // a value taken after the statement is never given again: only an untouched or restarted counter goes back
      final boolean back = restarted || current.last() == made[0].last() && current.called() == made[0].called();
      final Sequences.Named old = was[0];
      return new Sequences.Named(old.key(), old.name(), old.type(), old.start(), old.increment(), old.minimum(), old.maximum(),
          old.cycle(), back ? old.last() : current.last(), back ? old.called() : current.called());
    }));
    return answer("ALTER SEQUENCE " + name);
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
    // a table among the names is refused before any sequence is dropped, as one statement does all or nothing
    for (final List<Name> written : statement.names()) {
      final String name = nameOf(written, statement.position().toString());
      if (Sequences.named(database, name) == null)
        notASequence(written.get(written.size() - 1), name);
    }
    final List<String> dropped = new ArrayList<>();
    for (final List<Name> written : statement.names()) {
      final String name = nameOf(written, statement.position().toString());
      final Sequences.Named found = Sequences.named(database, name);
      if (found == null) {
        if (isSerialSequence(name))
          throw new PostgreSQLEvaluationException("2BP01", "cannot drop sequence " + name
              + " because other objects depend on it. Hint: it belongs to a serial or identity column: drop the column or the table");
        notASequence(written.get(written.size() - 1), name);
        if (statement.ifExists())
          continue;
        throw missing(name, written.get(written.size() - 1));
      }
      Sequences.remove(database, found.key());
      takeBack.add(() -> Sequences.put(database, found));
      dropped.add(name);
    }
    return answer(dropped.isEmpty() ? "DROP SEQUENCE: no such sequence, nothing to do" : "DROP SEQUENCE " + String.join(", ", dropped));
  }

  /** A table or a view of this name is no sequence: {@code 42809}, also with {@code IF EXISTS} (fork issue #643). */
  private void notASequence(final Name written, final String name) {
    final boolean relation;
    try {
      relation = catalog.findTable(CreateTablePlan.identifier(written)) != null || Views.find(database, written.value()) != null;
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return;
    }
    if (relation)
      throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a sequence");
  }

  private boolean isSerialSequence(final String name) {
    return catalog.tables().stream().anyMatch(table -> table.listedColumns().stream().anyMatch(column ->
        column.isSerial() && column.defaultText() != null && column.defaultText().startsWith("nextval('" + name + "'")));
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
    if (Sequences.TYPE_NAME.equals(name) || Views.TYPE_NAME.equals(name) || EnumTypes.TYPE_NAME.equals(name))
      throw new PostgreSQLFeatureNotSupportedException("A sequence named " + name + ", which the language keeps its own data in, is"
          + " not supported by the postgresql language (" + position + ")", "Give the sequence another name");
    return name;
  }

  /** Whether a relation, an enum type or any type has the name, or a sequence of a serial column. */
  private boolean taken(final Name name) {
    try {
      return catalog.findTable(CreateTablePlan.identifier(name)) != null || database.getSchema().existsType(name.value())
          || Views.find(database, name.value()) != null || EnumTypes.find(database, name.value()) != null
          || isSerialSequence(name.value()) || AlterTablePlan.relationNamed(database, name.value());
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

  private static RuntimeException missing(final String name, final Name written) {
    return new PostgreSQLUndefinedTableException(name);
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}
